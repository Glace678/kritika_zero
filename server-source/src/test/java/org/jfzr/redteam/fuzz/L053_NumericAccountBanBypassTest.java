// 【模块职责】只读实弹打靶测试，复现数字 accountId 封禁漏检与超管数字 ID 越权，并验证 L053_NumericAccountBanGuard 全链路阻断。
// 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 上构造真实 Database、SessionManager 与 LauncherAccounts；全部断言通过后退出码为 0。
// 【线程模型与不变量】单线程确定性执行，不触碰生产库、不监听外部端口；测试结束后在 finally 中清理所有临时数据库文件与监听器。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 [BASELINE] 复现段与 [GUARDED] 防线验证段对称覆盖全部 6 类场景，禁止跳过基线复现断言。
package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.redteam.guards.L053_NumericAccountBanGuard;
import org.jfzr.redteam.guards.L053_NumericAccountBanGuard.CanonicalBanTarget;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L053_NumericAccountBanBypassTest {
  private static final long PLAYER_ID = 42L;
  private static final String PLAYER_LOGIN = "player_a";
  private static final String PLAYER_PASS = "SecretPass123";
  private static final long SUPER_ADMIN_ID = 7L;
  private static final String SUPER_ADMIN_LOGIN = "super_gm";
  private static final long BUILTIN_ADMIN_ID = 1L;
  private static final String BUILTIN_ADMIN_LOGIN = "admin";
  private static final long COLLISION_OWNER_ID = 100L;
  private static final long COLLISION_TARGET_ID = 12345L;
  private static final String COLLISION_NUMERIC_LOGIN = "12345";
  private static final String COLLISION_OTHER_LOGIN = "victim_12345";

  private static int assertions;

  private L053_NumericAccountBanBypassTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l053-numeric-ban-");
    Path dbPath = tempDir.resolve("test.sqlite");
    List<String> receivedBanKeys = new ArrayList<>();
    Consumer<String> banListener = receivedBanKeys::add;
    FairPlayBanStore.addAccountBanListener(banListener);

    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedFixtureAccounts(db);

      SessionManager sessions = new SessionManager();
      Session onlineSession = createOnlineSession(sessions, "s-player-a", PLAYER_LOGIN, PLAYER_ID);

      verifyBaselineNumericBanBypass(db, sessions, onlineSession, receivedBanKeys);
      verifyBaselineSuperAdminNumericBypass(db);

      verifyGuardedCanonicalNormalizationAndCollision(db);
      verifyGuardedSuperAdminProtection(db);
      verifyGuardedDualKeyEnforcementAndNotification(db, sessions, onlineSession);
      verifyGuardParsingEdgeCases();
    } finally {
      FairPlayBanStore.removeAccountBanListener(banListener);
      cleanupTempDir(tempDir);
    }

    System.out.println(
        "L053_NumericAccountBanBypassTest PASS: " + assertions + " assertions verified.");
  }

  private static void seedFixtureAccounts(Database db) throws Exception {
    LauncherAccounts launcherAccounts = new LauncherAccounts(db);
    launcherAccounts.register(PLAYER_LOGIN, PLAYER_PASS);

    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p9_gm_roles ("
              + "account TEXT NOT NULL, role TEXT NOT NULL)");
      stmt.executeUpdate(
          "UPDATE account SET id=" + PLAYER_ID + " WHERE LOWER(login)='" + PLAYER_LOGIN + "'");
      insertAccount(conn, BUILTIN_ADMIN_ID, BUILTIN_ADMIN_LOGIN);
      insertAccount(conn, SUPER_ADMIN_ID, SUPER_ADMIN_LOGIN);
      insertAccount(conn, COLLISION_OWNER_ID, COLLISION_NUMERIC_LOGIN);
      insertAccount(conn, COLLISION_TARGET_ID, COLLISION_OTHER_LOGIN);
      try (PreparedStatement insertRole =
          conn.prepareStatement("INSERT INTO p9_gm_roles(account, role) VALUES(?, ?)")) {
        insertRole.setString(1, SUPER_ADMIN_LOGIN);
        insertRole.setString(2, "SUPER_ADMIN");
        insertRole.executeUpdate();
      }
    }
  }

  private static void insertAccount(Connection conn, long id, String login) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO account(id, login, password_hash, publisher) "
                + "VALUES(?, ?, 'sha256$stub', 'tencent')")) {
      ps.setLong(1, id);
      ps.setString(2, login);
      ps.executeUpdate();
    }
  }

  private static Session createOnlineSession(
      SessionManager sessions, String sessionId, String login, long accountId) {
    Session session = new Session(sessionId, null, Stage.GAME);
    session.account(login);
    session.accountId(accountId);
    sessions.add(session);
    return session;
  }

  private static void verifyBaselineNumericBanBypass(
      Database db, SessionManager sessions, Session onlineSession, List<String> receivedBanKeys)
      throws Exception {
    try (Connection conn = db.open()) {
      long banId =
          FairPlayBanStore.ban(
              conn, "ACCOUNT", Long.toString(PLAYER_ID), 3600L, "numeric-ban-test", "gm1");
      check(banId > 0L, "baseline numeric ACCOUNT ban persisted");
    }

    int kicked = FairPlayBanStore.kickMatching(sessions, "ACCOUNT", Long.toString(PLAYER_ID));
    check(kicked == 0, "baseline kickMatching misses online session by numeric accountId");
    check(!onlineSession.isRevoked(), "baseline online session remains unrevoked");

    Map<String, Object> recheck = FairPlayBanStore.checkLiveSessionBan(db, onlineSession);
    check(recheck == null, "baseline checkLiveSessionBan misses numeric accountId ban");

    LauncherAccounts launcherAccounts = new LauncherAccounts(db);
    LauncherAccounts.AuthOutcome auth =
        launcherAccounts.authenticateDetailed(PLAYER_LOGIN, PLAYER_PASS);
    check(
        auth.status() == LauncherAccounts.AuthStatus.OK,
        "baseline LauncherAccounts.authenticateDetailed allows banned player_a");

    Map<String, Object> switchOrRoleBan = FairPlayBanStore.activeBan(db, PLAYER_LOGIN, 0L, "");
    check(
        switchOrRoleBan == null,
        "baseline activeBan by login misses numeric ban (LoginBusinessFrames/GameHandler/RoleSelection)");

    check(
        receivedBanKeys.contains(Long.toString(PLAYER_ID))
            && !receivedBanKeys.contains(PLAYER_LOGIN),
        "baseline ban listener receives only numeric '42' instead of 'player_a'");

    System.out.println(
        "[BASELINE] Confirmed: numeric ACCOUNT ban '42' bypassed kickMatching (kicked=0), "
            + "checkLiveSessionBan (null), LauncherAccounts (OK), credential revoke (key='42'), "
            + "and switch/role activeBan (null)");
  }

  private static void verifyBaselineSuperAdminNumericBypass(Database db) throws Exception {
    Class<?> guardsClass = Class.forName("org.jfzr.admin.GmEnforcementGuards");
    Method isProtectedAccount =
        guardsClass.getDeclaredMethod("isProtectedAccount", Connection.class, String.class);
    isProtectedAccount.setAccessible(true);

    try (Connection conn = db.open()) {
      boolean byLogin = (boolean) isProtectedAccount.invoke(null, conn, SUPER_ADMIN_LOGIN);
      boolean byNumericId =
          (boolean) isProtectedAccount.invoke(null, conn, Long.toString(SUPER_ADMIN_ID));
      boolean builtinByNumericId =
          (boolean) isProtectedAccount.invoke(null, conn, Long.toString(BUILTIN_ADMIN_ID));

      check(byLogin, "baseline GmEnforcementGuards protects 'super_gm' by login");
      check(!byNumericId, "baseline GmEnforcementGuards misses SUPER_ADMIN numeric ID '7'");
      check(!builtinByNumericId, "baseline GmEnforcementGuards misses built-in admin numeric ID '1'");
    }

    System.out.println(
        "[BASELINE] Confirmed: GmEnforcementGuards.isProtectedAccount protected 'super_gm' "
            + "but bypassed numeric SUPER_ADMIN ID '7' and built-in admin ID '1'");
  }

  private static void verifyGuardedCanonicalNormalizationAndCollision(Database db) throws Exception {
    try (Connection conn = db.open()) {
      CanonicalBanTarget fromNumeric =
          L053_NumericAccountBanGuard.resolveCanonicalBanTarget(
              conn, "ACCOUNT", Long.toString(PLAYER_ID));
      check(fromNumeric.allowed(), "guarded numeric '42' allowed");
      check(
          PLAYER_LOGIN.equals(fromNumeric.canonicalTargetValue()),
          "guarded numeric '42' normalized to 'player_a'");
      check(fromNumeric.resolvedAccountId() == PLAYER_ID, "guarded resolvedAccountId == 42");
      check(PLAYER_LOGIN.equals(fromNumeric.resolvedLogin()), "guarded resolvedLogin == 'player_a'");

      CanonicalBanTarget fromUpperLogin =
          L053_NumericAccountBanGuard.resolveCanonicalBanTarget(conn, "ACCOUNT", "  PLAYER_A  ");
      check(fromUpperLogin.allowed(), "guarded uppercase login allowed");
      check(
          PLAYER_LOGIN.equals(fromUpperLogin.canonicalTargetValue()),
          "guarded uppercase login normalized to 'player_a'");
      check(fromUpperLogin.resolvedAccountId() == PLAYER_ID, "guarded login resolved id == 42");

      CanonicalBanTarget collision =
          L053_NumericAccountBanGuard.resolveCanonicalBanTarget(
              conn, "ACCOUNT", COLLISION_NUMERIC_LOGIN);
      check(!collision.allowed(), "guarded colliding numeric login/id must be rejected");
      check(
          L053_NumericAccountBanGuard.REJECTION_AMBIGUOUS_NUMERIC_TARGET.equals(
              collision.rejectionReason()),
          "guarded collision returns ambiguous_numeric_account_target");

      CanonicalBanTarget unknownAccount =
          L053_NumericAccountBanGuard.resolveCanonicalBanTarget(conn, "ACCOUNT", "Ghost_User");
      check(unknownAccount.allowed(), "guarded unknown account keeps compatibility");
      check(
          "ghost_user".equals(unknownAccount.canonicalTargetValue()),
          "guarded unknown account preserves lowercase input");

      CanonicalBanTarget ipPassThrough =
          L053_NumericAccountBanGuard.resolveCanonicalBanTarget(conn, "IP", "10.0.0.8");
      check(ipPassThrough.allowed(), "guarded non-ACCOUNT passes through");
      check("10.0.0.8".equals(ipPassThrough.canonicalTargetValue()), "guarded IP unchanged");
    }

    System.out.println(
        "[GUARDED] Verified: resolveCanonicalBanTarget normalizes '42' -> 'player_a' "
            + "and rejects numeric login/id collision with ambiguous_numeric_account_target");
  }

  private static void verifyGuardedSuperAdminProtection(Database db) throws Exception {
    try (Connection conn = db.open()) {
      check(
          L053_NumericAccountBanGuard.isProtectedAccountOrId(conn, SUPER_ADMIN_LOGIN),
          "guarded protects SUPER_ADMIN by login");
      check(
          L053_NumericAccountBanGuard.isProtectedAccountOrId(conn, Long.toString(SUPER_ADMIN_ID)),
          "guarded protects SUPER_ADMIN by numeric '7'");
      check(
          L053_NumericAccountBanGuard.isProtectedAccountOrId(
              conn, "  " + SUPER_ADMIN_ID + "  "),
          "guarded protects SUPER_ADMIN by padded ' 7 '");
      check(
          L053_NumericAccountBanGuard.isProtectedAccountOrId(conn, Long.toString(BUILTIN_ADMIN_ID)),
          "guarded protects built-in admin by numeric '1'");
      check(
          L053_NumericAccountBanGuard.isProtectedAccountOrId(conn, "ADMIN"),
          "guarded protects built-in admin by case-variant login");
      check(
          !L053_NumericAccountBanGuard.isProtectedAccountOrId(conn, Long.toString(PLAYER_ID)),
          "guarded does not falsely protect regular account '42'");
      check(
          !L053_NumericAccountBanGuard.isProtectedAccountOrId(conn, PLAYER_LOGIN),
          "guarded does not falsely protect regular login 'player_a'");
    }

    System.out.println(
        "[GUARDED] Verified: isProtectedAccountOrId blocks '7', ' 7 ', and built-in admin ID '1' "
            + "while allowing regular account '42'");
  }

  private static void verifyGuardedDualKeyEnforcementAndNotification(
      Database db, SessionManager sessions, Session onlineSession) throws Exception {
    Map<String, Object> dualBan =
        L053_NumericAccountBanGuard.activeBanDualKey(db, PLAYER_LOGIN, PLAYER_ID, 0L, "");
    check(
        dualBan != null && Long.toString(PLAYER_ID).equals(String.valueOf(dualBan.get("target_value"))),
        "guarded activeBanDualKey detects legacy numeric ban '42' for login 'player_a'");

    Map<String, Object> liveRecheck =
        L053_NumericAccountBanGuard.checkLiveSessionBanDualKey(db, onlineSession);
    check(
        liveRecheck != null
            && Long.toString(PLAYER_ID).equals(String.valueOf(liveRecheck.get("target_value"))),
        "guarded checkLiveSessionBanDualKey detects legacy numeric ban on live session");

    int kicked =
        L053_NumericAccountBanGuard.kickMatchingDualKey(
            sessions, "ACCOUNT", Long.toString(PLAYER_ID), PLAYER_ID);
    check(kicked == 1, "guarded kickMatchingDualKey kicks online session exactly once");
    check(onlineSession.isRevoked(), "guarded online session is revoked after dual-key kick");

    Session secondSession = createOnlineSession(sessions, "s-player-a-2", PLAYER_LOGIN, PLAYER_ID);
    int kickedByCanonical =
        L053_NumericAccountBanGuard.kickMatchingDualKey(
            sessions, "ACCOUNT", PLAYER_LOGIN, PLAYER_ID);
    check(
        kickedByCanonical == 1,
        "guarded kickMatchingDualKey counts session matching both login and accountId once");
    check(secondSession.isRevoked(), "guarded second session revoked by canonical name");

    try (Connection conn = db.open()) {
      Set<String> keysFromId =
          L053_NumericAccountBanGuard.resolveNotificationKeys(
              conn, "ACCOUNT", Long.toString(PLAYER_ID));
      check(
          keysFromId.contains(PLAYER_LOGIN) && keysFromId.contains(Long.toString(PLAYER_ID)),
          "guarded resolveNotificationKeys('42') includes both 'player_a' and '42'");

      Set<String> keysFromLogin =
          L053_NumericAccountBanGuard.resolveNotificationKeys(conn, "ACCOUNT", "PLAYER_A");
      check(
          keysFromLogin.contains(PLAYER_LOGIN) && keysFromLogin.contains(Long.toString(PLAYER_ID)),
          "guarded resolveNotificationKeys('PLAYER_A') includes both 'player_a' and '42'");
    }

    System.out.println(
        "[GUARDED] Verified: activeBanDualKey, checkLiveSessionBanDualKey, kickMatchingDualKey, "
            + "and resolveNotificationKeys close all 6 numeric-ban bypass paths");
  }

  private static void verifyGuardParsingEdgeCases() {
    check(L053_NumericAccountBanGuard.parsePositiveAccountId("42") == 42L, "parse '42'");
    check(L053_NumericAccountBanGuard.parsePositiveAccountId("  7\t") == 7L, "parse '  7\\t'");
    check(
        L053_NumericAccountBanGuard.parsePositiveAccountId(Long.toString(Long.MAX_VALUE))
            == Long.MAX_VALUE,
        "parse Long.MAX_VALUE");
    check(L053_NumericAccountBanGuard.parsePositiveAccountId(null) == -1L, "reject null");
    check(L053_NumericAccountBanGuard.parsePositiveAccountId("") == -1L, "reject empty");
    check(L053_NumericAccountBanGuard.parsePositiveAccountId("0") == -1L, "reject zero");
    check(L053_NumericAccountBanGuard.parsePositiveAccountId("-7") == -1L, "reject negative");
    check(L053_NumericAccountBanGuard.parsePositiveAccountId("+7") == -1L, "reject leading plus");
    check(L053_NumericAccountBanGuard.parsePositiveAccountId("7.0") == -1L, "reject decimal");
    check(
        L053_NumericAccountBanGuard.parsePositiveAccountId("9223372036854775808") == -1L,
        "reject Long overflow");
  }

  private static void cleanupTempDir(Path tempDir) {
    try (var stream = Files.walk(tempDir)) {
      stream
          .sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort cleanup of temporary SQLite test artifacts.
                }
              });
    } catch (Exception ignored) {
      // Best-effort cleanup of temporary directory.
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L053 numeric ban check failed: " + label);
    }
  }
}
