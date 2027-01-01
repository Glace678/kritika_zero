// 【模块职责】验证 GM 拒绝审计统一接入 5 秒节流器与非紧急批写，防止高频必败请求放大为写队列拥塞。
// 【上游入口与下游输出】直接调用 LiveGmOperator 与 GmDataOperations.DeniedAuditThrottle，校验 SQLite 审计表与 SHA-256 链。
// 【线程模型与不变量】每个用例使用独立临时库并在 finally 关闭引擎，保证零跨用例污染。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行独立 main 复验 5 类拒绝分支节流计数与正常写事务不受影响。
package org.jfzr.admin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class GmDenialAuditThrottleRegression {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("gm-denial-throttle-reg-");
    try {
      verifyFiveSecondThrottleWindow();
      verifyAllFiveBypassBranchesThrottled(dir);
      System.out.println("GmDenialAuditThrottleRegression PASS assertions=" + assertions);
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyFiveSecondThrottleWindow() {
    var throttle = new GmDataOperations.DeniedAuditThrottle(1, 30, 5_000_000_000L);
    check(throttle.acquire("op:gm_denied:enforce", 1_000L) == 0L, "first acquire allowed");
    for (int i = 1; i <= 9; i++) {
      long ts = 1_000L + i * 500_000_000L;
      check(
          throttle.acquire("op:gm_denied:enforce", ts) == -1L,
          "attempt " + (i + 1) + " within 5s window throttled");
    }
    check(
        throttle.acquire("op:gm_denied:enforce", 1_000L + 5_000_000_000L) == 9L,
        "after 5s window expires, acquire succeeds and reports 9 suppressed");
  }

  private static void verifyAllFiveBypassBranchesThrottled(Path dir) throws Exception {
    Path dbFile = dir.resolve("gm-denial-throttle.db");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2)) {
      seedAccountAndCharacter(db);
      SessionManager sessions = new SessionManager();
      LiveGmOperator gm = new LiveGmOperator(db, sessions, sql);
      try {
        LiveGmOperator.grantGmRole(db, "root_gm", "SUPER_ADMIN", "system");
        LiveGmOperator.grantGmRole(db, "gmop", "GM_OPERATOR", "root_gm");
        AdminAuth.Login opLogin =
            new AdminAuth.Login("gmop", AdminAuth.Role.GM_OPERATOR, "", System.currentTimeMillis() / 1000L + 60, "127.0.0.1");
        AdminAuth.Login rootLogin =
            new AdminAuth.Login("root_gm", AdminAuth.Role.SUPER_ADMIN, "", System.currentTimeMillis() / 1000L + 60, "127.0.0.1");

        verifyRatePolicyDenialThrottled(db, gm, opLogin);
        verifyReservedIpKickDenialThrottled(db, gm, opLogin);
        verifyProtectedBanAndKickDenialThrottled(db, gm, opLogin);
        verifyEditCharacterQuotaDenialThrottled(db, gm, rootLogin);
        verifyAuditCooldownDenialThrottled(db, gm, sessions);

        Map<String, Object> normalRate =
            gm.execute(opLogin, Map.of("action", "rates", "key", "gold", "value", "1.5"));
        check(Boolean.TRUE.equals(normalRate.get("ok")), "normal rate update still succeeds");

        try (Connection conn = db.open()) {
          check(LiveGmOperator.verifyAuditChain(conn), "audit SHA-256 chain remains intact");
        }
      } finally {
        gm.close();
      }
    }
  }

  private static void verifyRatePolicyDenialThrottled(
      Database db, LiveGmOperator gm, AdminAuth.Login opLogin) throws Exception {
    for (int i = 0; i < 10; i++) {
      boolean denied = false;
      try {
        gm.execute(opLogin, Map.of("action", "rates", "key", "enforce", "value", "0"));
      } catch (AdminAuth.Denied ex) {
        denied = ex.status == 403;
      }
      check(denied, "rates(enforce) denied 403 at i=" + i);
    }
    long count = countAudit(db, "gmop", "gm_denied", "enforce");
    check(count == 1L, "10 denied rates(enforce) persisted exactly 1 row, got=" + count);
  }

  private static void verifyReservedIpKickDenialThrottled(
      Database db, LiveGmOperator gm, AdminAuth.Login opLogin) throws Exception {
    for (int i = 0; i < 10; i++) {
      boolean rejected = false;
      try {
        gm.execute(
            opLogin,
            Map.of("action", "kick", "target_type", "IP", "target_value", "127.0.0.1"));
      } catch (IllegalArgumentException ex) {
        rejected = true;
      }
      check(rejected, "kick(IP:127.0.0.1) rejected at i=" + i);
    }
    long count = countAudit(db, "gmop", "kick_denied", "IP:127.0.0.1");
    check(count == 1L, "10 denied kick(127.0.0.1) persisted exactly 1 row, got=" + count);
  }

  private static void verifyProtectedBanAndKickDenialThrottled(
      Database db, LiveGmOperator gm, AdminAuth.Login opLogin) throws Exception {
    for (int i = 0; i < 10; i++) {
      boolean banDenied = false;
      try {
        gm.execute(
            opLogin,
            Map.of(
                "action", "ban",
                "target_type", "ACCOUNT",
                "target_value", "root_gm",
                "duration", "3600",
                "reason", "test"));
      } catch (AdminAuth.Denied ex) {
        banDenied = ex.status == 403;
      }
      check(banDenied, "ban protected SUPER_ADMIN denied 403 at i=" + i);

      boolean kickDenied = false;
      try {
        gm.execute(
            opLogin,
            Map.of("action", "kick", "target_type", "ACCOUNT", "target_value", "root_gm"));
      } catch (AdminAuth.Denied ex) {
        kickDenied = ex.status == 403;
      }
      check(kickDenied, "kick protected SUPER_ADMIN denied 403 at i=" + i);
    }
    long banCount = countAudit(db, "gmop", "ban_denied", "ACCOUNT:root_gm");
    long kickCount = countAudit(db, "gmop", "kick_denied", "ACCOUNT:root_gm");
    check(banCount == 1L, "10 denied protected ban persisted 1 row, got=" + banCount);
    check(kickCount == 1L, "10 denied protected kick persisted 1 row, got=" + kickCount);
  }

  private static void verifyEditCharacterQuotaDenialThrottled(
      Database db, LiveGmOperator gm, AdminAuth.Login rootLogin) throws Exception {
    for (int i = 0; i < 10; i++) {
      boolean rejected = false;
      try {
        gm.execute(
            rootLogin,
            Map.of("action", "edit_character", "id", "101", "gold", "2000000000"));
      } catch (IllegalArgumentException ex) {
        rejected = "edit_quota_exceeded".equals(ex.getMessage());
      }
      check(rejected, "over-quota edit_character rejected at i=" + i);
    }
    long count = countAudit(db, "root_gm", "edit_character_denied", "char:101");
    check(count == 1L, "10 denied edit_character persisted 1 row, got=" + count);
  }

  private static void verifyAuditCooldownDenialThrottled(
      Database db, LiveGmOperator gm, SessionManager sessions) throws Exception {
    Session sender = new Session(sessions.nextId(), null, Stage.GAME);
    sender.account("gmop");
    sender.characterId(101);
    Map<String, Object> first = gm.executeInGameCommand(sender, "/gm audit");
    check(Boolean.TRUE.equals(first.get("ok")), "first /gm audit succeeds");
    for (int i = 0; i < 10; i++) {
      Map<String, Object> replay = gm.executeInGameCommand(sender, "/gm audit");
      check(
          Boolean.FALSE.equals(replay.get("ok")) && "audit_cooldown".equals(replay.get("error")),
          "cooldown replay rejected at i=" + i);
    }
    long count = countAudit(db, "gmop", "gm_audit_denied", "inventory_snapshot");
    check(count == 1L, "10 denied /gm audit persisted 1 row, got=" + count);
  }

  private static void seedAccountAndCharacter(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS account("
              + "id INTEGER PRIMARY KEY, username TEXT, cash_point INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, "
              + "level INTEGER DEFAULT 1, exp INTEGER DEFAULT 0, gold INTEGER DEFAULT 0, "
              + "delete_at INTEGER)");
      st.execute("INSERT OR REPLACE INTO account(id,username,cash_point) VALUES(1,'player1',0)");
      st.execute(
          "INSERT OR REPLACE INTO game_character(id,account_id,name,level,exp,gold,delete_at) "
              + "VALUES(101,1,'HeroOne',10,100,1000,NULL)");
    }
  }

  private static long countAudit(Database db, String actor, String action, String target)
      throws Exception {
    try (Connection conn = db.open()) {
      return AdminSupport.scalar(
          conn,
          "SELECT COUNT(*) FROM p9_admin_audit_log WHERE actor=? AND action=? AND target=?",
          actor,
          action,
          target);
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void deleteRecursively(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception err) {
      System.err.println("Failed to clean temp dir " + root + ": " + err.getMessage());
    }
  }
}
