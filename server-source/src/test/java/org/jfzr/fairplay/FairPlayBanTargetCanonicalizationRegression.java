// 【模块职责】验证封禁目标写入期规范化、超管数字账号反查守卫与历史数字封禁行兼容。
// 【上游入口与下游输出】独立回归入口，使用临时 SQLite 库与 EmbeddedChannel 验证 GM 与 FairPlay 边界。
// 【线程模型与不变量】所有资源（Database、SqliteWriteBatchEngine、LiveGmOperator、Channel）在 finally 回收。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 FairPlayBanStore/GmEnforcementGuards/LiveGmOperator 后必跑本回归。
package org.jfzr.fairplay;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

/** 针对封禁目标规范化与超管数字账号 ID 保护守卫的定向回归测试。 */
public final class FairPlayBanTargetCanonicalizationRegression {
  private static int assertions;

  private FairPlayBanTargetCanonicalizationRegression() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    verifySuperAdminNumericIdProtection();
    verifyOrdinaryAccountNumericIdCanonicalizationEndToEnd();
    verifyCharacterNonCanonicalTargetsAndInvalidRejection();
    verifyLegacyNumericAccountBanCompatibilityAndNoAccountTableFallback();
    System.out.println(
        "FairPlayBanTargetCanonicalizationRegression PASS assertions=" + assertions);
  }

  private static void verifySuperAdminNumericIdProtection() throws Exception {
    Path dir = Files.createTempDirectory("fp-superadmin-guard-");
    Path dbPath = dir.resolve("guard.sqlite");
    SessionManager sessions = new SessionManager();
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 15, 1)) {
      seedAccountAndRoleTables(db);
      LiveGmOperator gm = new LiveGmOperator(db, sessions, sql);
      try {
        Object operatorLogin = newLogin("gm1", "GM_OPERATOR");
        for (String target : List.of("admin", "1", "0001", "+1")) {
          int deniedStatus =
              expectDeniedStatus(
                  gm,
                  operatorLogin,
                  Map.of(
                      "action", "ban",
                      "target_type", "ACCOUNT",
                      "target_value", target,
                      "duration", "3600",
                      "reason", "bypass-test"));
          check(deniedStatus == 403, "GM_OPERATOR ban ACCOUNT:" + target + " returns 403");
        }
        try (Connection conn = db.open()) {
          long activeCount =
              AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans WHERE active=1");
          check(activeCount == 0L, "p9_fairplay_bans has no active rows after denied attempts");
          long deniedAudits =
              AdminSupport.scalar(
                  conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='ban_denied'");
          check(deniedAudits == 4L, "all 4 denied super-admin ban attempts recorded in audit");
        }
        check(
            FairPlayBanStore.activeBan(db, "admin", 0L, "") == null,
            "GatewayHandler login lookup for admin remains null");
        check(
            FairPlayBanStore.activeBan(db, "1", 0L, "") == null,
            "GatewayHandler numeric accountId lookup for 1 remains null");
      } finally {
        gm.close();
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyOrdinaryAccountNumericIdCanonicalizationEndToEnd() throws Exception {
    Path dir = Files.createTempDirectory("fp-account-canon-");
    Path dbPath = dir.resolve("canon.sqlite");
    SessionManager sessions = new SessionManager();
    EmbeddedChannel channel = new EmbeddedChannel();
    List<String> notified = new CopyOnWriteArrayList<>();
    Consumer<String> listener = notified::add;
    FairPlayBanStore.addAccountBanListener(listener);
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 15, 1)) {
      seedAccountAndRoleTables(db);
      Session online = newSession("s-cheater", 3L, 301, "cheater", channel);
      sessions.add(online);

      FairPlayEnforcementEngine riskEngine =
          FairPlayRiskRegistry.engineFor(
              db, "cheater", 301L, FairPlayEnforcementEngine.Policy.standard());
      riskEngine.assessMonotonic(301L, 1_000L, Signal.issue(Signal.Kind.SPEED, 80, 50.0, 6.0));
      check(riskEngine.hasActiveViolations(1_500L), "cheater risk engine seeded before ban");

      LiveGmOperator gm = new LiveGmOperator(db, sessions, sql);
      try {
        Object operatorLogin = newLogin("gm1", "GM_OPERATOR");
        Map<String, Object> result =
            invokeExecute(
                gm,
                operatorLogin,
                Map.of(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "3",
                    "duration", "3600",
                    "reason", "numeric-id-ban"));
        long banId = ((Number) result.get("banId")).longValue();
        check(banId > 0L, "ordinary account numeric ban created");
        check("cheater".equals(result.get("targetValue")), "response targetValue canonicalized");
        check(((Number) result.get("kicked")).intValue() == 1, "online session kicked == 1");
        check(online.isRevoked(), "online session revoked");
        check(!channel.isOpen(), "online channel closed");
        check(
            notified.contains("cheater") && !notified.contains("3"),
            "notifyAccountBanned received canonical login 'cheater'");

        try (Connection conn = db.open()) {
          var row =
              AdminSupport.rows(conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", banId)
                  .getFirst();
          check("cheater".equals(row.get("target_value")), "DB stored canonical 'cheater'");
        }

        EmbeddedChannel recheckCh = new EmbeddedChannel();
        Session recheckSession = newSession("s-recheck", 3L, 301, "cheater", recheckCh);
        try {
          check(
              FairPlayBanStore.checkLiveSessionBan(db, recheckSession) != null,
              "checkLiveSessionBan hits canonical account ban");
        } finally {
          FairPlayBanStore.clearSessionRecheck(recheckSession);
          recheckCh.close();
        }

        boolean unbanned = FairPlayBanStore.unban(db, banId, "admin");
        check(unbanned, "unban succeeds");
        check(
            FairPlayBanStore.activeBan(db, "cheater", 0L, "") == null,
            "activeBan cleared after unban");
        check(!riskEngine.hasActiveViolations(2_000L), "risk state cleared after unban");
      } finally {
        gm.close();
      }
    } finally {
      FairPlayBanStore.removeAccountBanListener(listener);
      channel.close();
      deleteTree(dir);
    }
  }

  private static void verifyCharacterNonCanonicalTargetsAndInvalidRejection() throws Exception {
    Path dir = Files.createTempDirectory("fp-char-canon-");
    Path dbPath = dir.resolve("char.sqlite");
    SessionManager sessions = new SessionManager();
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 15, 1)) {
      seedAccountAndRoleTables(db);
      Session s1 = newSession("s-char-1", 3L, 4201, "cheater", ch1);
      sessions.add(s1);

      LiveGmOperator gm = new LiveGmOperator(db, sessions, sql);
      try {
        Object operatorLogin = newLogin("gm1", "GM_OPERATOR");
        Map<String, Object> result =
            invokeExecute(
                gm,
                operatorLogin,
                Map.of(
                    "action", "ban",
                    "target_type", "CHARACTER",
                    "target_value", "04201",
                    "duration", "3600",
                    "reason", "leading-zero-char"));
        long banId = ((Number) result.get("banId")).longValue();
        check("4201".equals(result.get("targetValue")), "CHARACTER '04201' canonicalized to 4201");
        check(((Number) result.get("kicked")).intValue() == 1, "CHARACTER '04201' kicked 1");
        check(
            FairPlayBanStore.activeBan(db, "", 4201L, "") != null,
            "activeBan hits canonical CHARACTER 4201");
        try (Connection conn = db.open()) {
          var row =
              AdminSupport.rows(conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", banId)
                  .getFirst();
          check("4201".equals(row.get("target_value")), "DB stored canonical '4201'");
        }
        check(FairPlayBanStore.unban(db, banId, "admin"), "unban 4201 succeeds");

        Session s2 = newSession("s-char-2", 3L, 4201, "cheater", ch2);
        SessionManager sessions2 = new SessionManager();
        sessions2.add(s2);
        try (Connection conn = db.open()) {
          long plusBanId =
              FairPlayBanStore.ban(conn, "CHARACTER", "+4201", 3600, "plus-char", "gm1");
          var row =
              AdminSupport.rows(
                      conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", plusBanId)
                  .getFirst();
          check("4201".equals(row.get("target_value")), "CHARACTER '+4201' stored as '4201'");
          check(
              FairPlayBanStore.kickMatching(sessions2, "CHARACTER", "04201") == 1,
              "kickMatching matches non-canonical CHARACTER '04201'");
          for (String invalid : List.of("0", "-1", "not_a_num")) {
            boolean rejected = false;
            try {
              FairPlayBanStore.ban(conn, "CHARACTER", invalid, 3600, "bad-char", "gm1");
            } catch (IllegalArgumentException ex) {
              rejected = "ban_target_value".equals(ex.getMessage());
            }
            check(rejected, "invalid CHARACTER target '" + invalid + "' rejected");
          }
        }
      } finally {
        gm.close();
      }
    } finally {
      ch1.close();
      ch2.close();
      deleteTree(dir);
    }
  }

  private static void verifyLegacyNumericAccountBanCompatibilityAndNoAccountTableFallback()
      throws Exception {
    Path dir = Files.createTempDirectory("fp-legacy-compat-");
    Path dbPath = dir.resolve("legacy.sqlite");
    Path minimalDbPath = dir.resolve("minimal-no-account.sqlite");
    EmbeddedChannel liveCh = new EmbeddedChannel();
    EmbeddedChannel kickCh = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString());
        Database minimalDb = new Database(minimalDbPath.toString())) {
      seedAccountAndRoleTables(db);
      long legacyBanId;
      try (Connection conn = db.open()) {
        FairPlayBanStore.ensureSchema(conn);
        AdminSupport.update(
            conn,
            "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,"
                + "actor,active) VALUES(?,0,'ACCOUNT','3','legacy-row','admin',1)",
            AdminSupport.now());
        legacyBanId = AdminSupport.scalar(conn, "SELECT last_insert_rowid()");
        AdminSupport.update(
            conn,
            "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,"
                + "actor,active) VALUES(?,0,'ACCOUNT','cheater','dup-row','admin',1)",
            AdminSupport.now());
      }

      check(
          FairPlayBanStore.activeBan(db, "cheater", 0L, "") != null,
          "activeBan(login) hits legacy numeric ACCOUNT row");
      Session liveSession = newSession("s-legacy-live", 3L, 301, "cheater", liveCh);
      try {
        check(
            FairPlayBanStore.checkLiveSessionBan(db, liveSession) != null,
            "checkLiveSessionBan hits legacy numeric ACCOUNT row");
      } finally {
        FairPlayBanStore.clearSessionRecheck(liveSession);
      }

      SessionManager kickSessions = new SessionManager();
      kickSessions.add(newSession("s-legacy-kick", 3L, 301, "cheater", kickCh));
      check(
          FairPlayBanStore.kickMatching(kickSessions, "ACCOUNT", "3") == 1,
          "kickMatching matches session.accountId() for numeric ACCOUNT target");

      check(FairPlayBanStore.unban(db, legacyBanId, "admin"), "unban legacy numeric row succeeds");
      try (Connection conn = db.open()) {
        long remaining =
            AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans WHERE active=1");
        check(remaining == 0L, "unban deactivates both numeric and login active rows");
      }

      // Lightweight DB without `account` table must safely fall back without throwing.
      try (Connection conn = minimalDb.open()) {
        FairPlayBanStore.ensureSchema(conn);
        long id = FairPlayBanStore.ban(conn, "ACCOUNT", "42", 600, "minimal-db", "admin");
        check(id > 0L, "ban without account table succeeds");
        check(
            FairPlayBanStore.activeBan(minimalDb, "42", 0L, "") != null,
            "activeBan hits literal value without account table");
        check(
            FairPlayBanStore.activeBan(minimalDb, "unknown_user", 0L, "") == null,
            "activeBan miss returns null without account table");
        check(FairPlayBanStore.unban(minimalDb, id, "admin"), "unban works without account table");
      }
    } finally {
      liveCh.close();
      kickCh.close();
      deleteTree(dir);
    }
  }

  private static void seedAccountAndRoleTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS account("
              + "id INTEGER PRIMARY KEY, login TEXT NOT NULL)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p9_gm_roles("
              + "account TEXT PRIMARY KEY, role TEXT NOT NULL,"
              + " granted_at INTEGER NOT NULL DEFAULT 0,"
              + " granted_by TEXT NOT NULL DEFAULT 'system')");
      stmt.execute("INSERT INTO account(id, login) VALUES(1, 'admin')");
      stmt.execute("INSERT INTO account(id, login) VALUES(2, 'gm1')");
      stmt.execute("INSERT INTO account(id, login) VALUES(3, 'cheater')");
      stmt.execute("INSERT INTO account(id, login) VALUES(99, '0001')");
      stmt.execute("INSERT INTO p9_gm_roles(account, role) VALUES('admin', 'SUPER_ADMIN')");
      stmt.execute("INSERT INTO p9_gm_roles(account, role) VALUES('gm1', 'GM_OPERATOR')");
      FairPlayBanStore.ensureSchema(conn);
    }
  }

  private static Session newSession(
      String id, long accountId, int charId, String account, EmbeddedChannel channel) {
    Session session = new Session(id, channel, org.jfzr.session.Stage.GAME);
    session.accountId(accountId);
    session.characterId(charId);
    session.account(account);
    return session;
  }

  private static Object newLogin(String user, String roleName) throws Exception {
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    @SuppressWarnings({"unchecked", "rawtypes"})
    Object role = Enum.valueOf((Class<Enum>) roleClass, roleName);
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Constructor<?> ctor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    ctor.setAccessible(true);
    return ctor.newInstance(user, role, "csrf", System.currentTimeMillis() + 60_000L, "127.0.0.1");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> invokeExecute(
      LiveGmOperator gm, Object login, Map<String, String> args) throws Exception {
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Method execute = LiveGmOperator.class.getDeclaredMethod("execute", loginClass, Map.class);
    execute.setAccessible(true);
    try {
      return (Map<String, Object>) execute.invoke(gm, login, args);
    } catch (InvocationTargetException ex) {
      if (ex.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw ex;
    }
  }

  private static int expectDeniedStatus(
      LiveGmOperator gm, Object login, Map<String, String> args) throws Exception {
    try {
      invokeExecute(gm, login, args);
      return -1;
    } catch (RuntimeException ex) {
      if ("org.jfzr.admin.AdminAuth$Denied".equals(ex.getClass().getName())) {
        Field statusField = ex.getClass().getDeclaredField("status");
        statusField.setAccessible(true);
        return statusField.getInt(ex);
      }
      throw ex;
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }
}
