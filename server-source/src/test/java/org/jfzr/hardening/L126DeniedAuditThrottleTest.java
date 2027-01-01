// 【模块职责】验证 DeniedAuditThrottle 主体配额隔离、保底槽位及 6 处拒绝审计非加急限流。
// 【上游入口与下游输出】通过隔离临时 SQLite 库驱动 LiveGmOperator 与 DeniedAuditThrottle，核对审计表与批写提交数。
// 【线程模型与不变量】每次运行使用独立临时目录并在结束清理；不触碰生产库、配置或外部网络。
// 【修改后的验证入口】编译 server-source 后运行 org.jfzr.hardening.L126DeniedAuditThrottleTest。
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L126DeniedAuditThrottleTest {
  private static final long WINDOW_NS = 60_000_000_000L;
  private static int passed;

  private L126DeniedAuditThrottleTest() {}

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static Class<?> adminClass(String simpleName) throws Exception {
    return Class.forName("org.jfzr.admin." + simpleName);
  }

  private static Object login(String user, String roleName) throws Exception {
    Class<?> roleClass = adminClass("AdminAuth$Role");
    Object role = Enum.valueOf(roleClass.asSubclass(Enum.class), roleName);
    Class<?> loginClass = adminClass("AdminAuth$Login");
    Constructor<?> ctor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    ctor.setAccessible(true);
    return ctor.newInstance(
        user, role, "", System.currentTimeMillis() / 1000L + 3600L, "127.0.0.1");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> invokeExecute(
      LiveGmOperator gm, Object userLogin, Map<String, String> args) throws Exception {
    Class<?> loginClass = adminClass("AdminAuth$Login");
    Method m = LiveGmOperator.class.getDeclaredMethod("execute", loginClass, Map.class);
    m.setAccessible(true);
    try {
      return (Map<String, Object>) m.invoke(gm, userLogin, args);
    } catch (InvocationTargetException ex) {
      if (ex.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw ex;
    }
  }

  private static void expectException(
      Class<?> expectedType, RunnableWithException action, String label) {
    try {
      action.run();
    } catch (Exception ex) {
      check(
          expectedType.isInstance(ex),
          label + " expected=" + expectedType.getSimpleName() + " got=" + ex);
      return;
    }
    throw new AssertionError("FAIL: " + label + " did not throw " + expectedType.getSimpleName());
  }

  @FunctionalInterface
  private interface RunnableWithException {
    void run() throws Exception;
  }

  private static void seedBaseData(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id,login,password_hash,cash_point) "
              + "VALUES(1,'admin','',1000),(2,'opA','',1000),(3,'opB','',1000),(4,'player1','',1000)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) "
              + "VALUES(101,1,0,'AdminChar',1,70,0,1000),(102,4,0,'PlayerChar',2,50,0,1000)");
    }
    LiveGmOperator.grantGmRole(db, "admin", "SUPER_ADMIN", "bootstrap");
    LiveGmOperator.grantGmRole(db, "opA", "GM_OPERATOR", "admin");
    LiveGmOperator.grantGmRole(db, "opB", "GM_OPERATOR", "admin");
  }

  private static void testR207OpABanSpamCannotBlindOpBUnban(Path dir) throws Exception {
    Path dbFile = dir.resolve("r207-blinding.db");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2)) {
      seedBaseData(db);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      try {
        long superAdminBanId;
        try (Connection conn = db.open()) {
          superAdminBanId =
              FairPlayBanStore.ban(conn, "ACCOUNT", "player1", 3600, "sa_ban", "admin");
        }
        Object opA = login("opA", "GM_OPERATOR");
        Object opB = login("opB", "GM_OPERATOR");
        Class<?> deniedClass = adminClass("AdminAuth$Denied");

        // opA rotates 30 distinct reserved IPs to trigger ban_denied
        for (int i = 1; i <= 30; i++) {
          String ip = "127.0.0." + i;
          expectException(
              IllegalArgumentException.class,
              () ->
                  invokeExecute(
                      gm,
                      opA,
                      Map.of(
                          "action", "ban",
                          "target_type", "IP",
                          "target_value", ip,
                          "duration", "3600",
                          "reason", "r207_spam")),
              "opA reserved IP ban " + ip);
        }
        long opABanDenied =
            scalar(
                db,
                "SELECT COUNT(*) FROM p9_admin_audit_log WHERE actor='opA' AND action='ban_denied'");
        check(
            opABanDenied >= 1L && opABanDenied <= 3L,
            "opA 30 distinct-IP ban_denied throttled to <= 3 rows, got=" + opABanDenied);

        // opB immediately attempts unauthorized unban of SUPER_ADMIN ban
        expectException(
            deniedClass,
            () ->
                invokeExecute(
                    gm,
                    opB,
                    Map.of("action", "unban", "ban_id", String.valueOf(superAdminBanId))),
            "opB unauthorized unban rejected 403");
        long opBUnbanDenied =
            scalar(
                db,
                "SELECT COUNT(*) FROM p9_admin_audit_log "
                    + "WHERE actor='opB' AND action='unban_denied'");
        check(opBUnbanDenied == 1L, "opB unban_denied persisted (not blinded), got=" + opBUnbanDenied);

        try (Connection conn = db.open()) {
          check(LiveGmOperator.verifyAuditChain(conn), "R2_07 audit chain intact");
        }
      } finally {
        gm.close();
      }
    }
  }

  private static void testDeniedAuditThrottleReservedPoolAndSuppressed() throws Exception {
    Class<?> throttleClass = Class.forName("org.jfzr.admin.GmDataOperations$DeniedAuditThrottle");
    Constructor<?> ctor2 = throttleClass.getDeclaredConstructor(int.class, int.class);
    ctor2.setAccessible(true);
    Method acquire3 =
        throttleClass.getDeclaredMethod("acquire", String.class, String.class, long.class);
    acquire3.setAccessible(true);

    // Small globalLimit=6, perKeyLimit=3 => perPrincipalLimit=3, reservedFirstSlotLimit=3
    Object throttle = ctor2.newInstance(3, 6);
    long t0 = 1_000_000_000L;
    for (int i = 0; i < 3; i++) {
      check((long) acquire3.invoke(throttle, "p1", "p1:ban_denied", t0 + i) == 0L, "p1 slot " + i);
      check((long) acquire3.invoke(throttle, "p2", "p2:ban_denied", t0 + i) == 0L, "p2 slot " + i);
    }
    // Global pool (6/6) is now full; p1's 4th call is suppressed
    check((long) acquire3.invoke(throttle, "p1", "p1:ban_denied", t0 + 10) == -1L, "p1 4th suppressed");

    // New principal p3 gets 1 guaranteed slot from reserved pool even when global pool is full
    check(
        (long) acquire3.invoke(throttle, "p3", "p3:unban_denied", t0 + 20) == 0L,
        "fresh principal p3 acquires reserved first slot");
    // p3's 2nd attempt cannot drain reserved pool
    check(
        (long) acquire3.invoke(throttle, "p3", "p3:unban_denied", t0 + 21) == -1L,
        "p3 second attempt throttled while global pool full");

    // After 60s window expires, p1 receives suppressed=1
    long suppressedAfterWindow =
        (long) acquire3.invoke(throttle, "p1", "p1:ban_denied", t0 + WINDOW_NS + 100);
    check(suppressedAfterWindow == 1L, "suppressed count preserved across window, got=" + suppressedAfterWindow);

    // Per-principal quota prevents one actor across 10 actions from filling default globalLimit=30
    Object defaultThrottle = ctor2.newInstance(3, 30);
    int noisyAllowed = 0;
    for (int a = 0; a < 10; a++) {
      for (int k = 0; k < 3; k++) {
        long res = (long) acquire3.invoke(defaultThrottle, "noisy", "noisy:act" + a, t0 + a * 10L + k);
        if (res >= 0L) {
          noisyAllowed++;
        }
      }
    }
    check(noisyAllowed <= 15, "single principal capped below globalLimit, got=" + noisyAllowed);
    check(
        (long) acquire3.invoke(defaultThrottle, "victim", "victim:unban_denied", t0 + 500) == 0L,
        "other principal unaffected by noisy actor");
  }

  private static void testGmAuditCooldownBurstThrottledAndNonUrgent(Path dir) throws Exception {
    Path dbFile = dir.resolve("audit-cooldown-burst.db");
    String prevProp = System.getProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP);
    System.clearProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP);
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2)) {
      seedBaseData(db);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      try {
        Session sender = new Session("s-opA", null, Stage.GAME);
        sender.account("opA");
        sender.characterId(102);

        Map<String, Object> first = gm.executeInGameCommand(sender, "/gm audit");
        check(Boolean.TRUE.equals(first.get("ok")), "first /gm audit succeeds");

        long commitsBefore = sql.commits();
        for (int i = 0; i < 20; i++) {
          Map<String, Object> denied = gm.executeInGameCommand(sender, "/gm audit");
          check(
              Boolean.FALSE.equals(denied.get("ok"))
                  && "audit_cooldown".equals(denied.get("error")),
              "cooldown burst " + i + " returns audit_cooldown");
        }
        long commitsDelta = sql.commits() - commitsBefore;
        long deniedRows =
            scalar(
                db,
                "SELECT COUNT(*) FROM p9_admin_audit_log "
                    + "WHERE actor='opA' AND action='gm_audit_denied'");
        check(
            deniedRows >= 1L && deniedRows <= 3L,
            "20 /gm audit cooldown denials throttled to <= 3 rows, got=" + deniedRows);
        check(
            commitsDelta <= 3L,
            "20 /gm audit cooldown denials caused <= 3 SQLite commits, got=" + commitsDelta);
        try (Connection conn = db.open()) {
          check(LiveGmOperator.verifyAuditChain(conn), "audit chain intact after cooldown burst");
        }
      } finally {
        gm.close();
      }
    } finally {
      if (prevProp == null) {
        System.clearProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP);
      } else {
        System.setProperty(LiveGmOperator.AUDIT_COOLDOWN_MS_PROP, prevProp);
      }
    }
  }

  private static void verifyProtectedBanAndRateDenials(
      Database db, LiveGmOperator gm, Object opA, Class<?> deniedClass) throws Exception {
    for (int i = 0; i < 8; i++) {
      expectException(
          deniedClass,
          () ->
              invokeExecute(
                  gm,
                  opA,
                  Map.of(
                      "action", "ban",
                      "target_type", "ACCOUNT",
                      "target_value", "admin",
                      "duration", "3600")),
          "protected ban attempt " + i);
      expectException(
          deniedClass,
          () ->
              invokeExecute(
                  gm, opA, Map.of("action", "rates", "key", "enforce", "value", "0")),
          "security rate denied " + i);
    }
    long banDenied =
        scalar(db, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='ban_denied'");
    check(banDenied >= 1L && banDenied <= 3L, "persistBanOrDeny throttled <= 3, got=" + banDenied);
    long rateDenied =
        scalar(db, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='gm_denied'");
    check(rateDenied >= 1L && rateDenied <= 3L, "updateRate denial throttled <= 3, got=" + rateDenied);
  }

  private static void verifyKickAndEditDenials(
      Database db, LiveGmOperator gm, Object opA, Object superAdmin, Class<?> deniedClass)
      throws Exception {
    for (int i = 0; i < 4; i++) {
      expectException(
          IllegalArgumentException.class,
          () ->
              invokeExecute(
                  gm, opA, Map.of("action", "kick", "target_type", "IP", "target_value", "127.0.0.1")),
          "reserved IP kick denied " + i);
      expectException(
          deniedClass,
          () ->
              invokeExecute(
                  gm, opA, Map.of("action", "kick", "target_type", "ACCOUNT", "target_value", "admin")),
          "protected account kick denied " + i);
    }
    long kickDenied =
        scalar(db, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='kick_denied'");
    check(kickDenied >= 1L && kickDenied <= 3L, "kick_denied throttled <= 3, got=" + kickDenied);

    for (int i = 0; i < 8; i++) {
      expectException(
          IllegalArgumentException.class,
          () ->
              invokeExecute(
                  gm,
                  superAdmin,
                  Map.of("action", "edit_character", "id", "102", "gold", "1500000000")),
          "edit quota denied " + i);
    }
    long editDenied =
        scalar(db, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='edit_character_denied'");
    check(
        editDenied >= 1L && editDenied <= 3L,
        "edit_character_denied throttled <= 3, got=" + editDenied);
  }

  private static void testUnifiedSixDenialPathsAndSuccessIntact(Path dir) throws Exception {
    Path dbFile = dir.resolve("six-paths.db");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2)) {
      seedBaseData(db);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      try {
        Object opA = login("opA", "GM_OPERATOR");
        Object superAdmin = login("admin", "SUPER_ADMIN");
        Class<?> deniedClass = adminClass("AdminAuth$Denied");
        verifyProtectedBanAndRateDenials(db, gm, opA, deniedClass);
        verifyKickAndEditDenials(db, gm, opA, superAdmin, deniedClass);

        Map<String, Object> banOk =
            invokeExecute(
                gm,
                opA,
                Map.of(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "player1",
                    "duration", "600"));
        check(Boolean.TRUE.equals(banOk.get("ok")), "normal ban still succeeds");
        check(
            scalar(db, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='ban'") == 1L,
            "normal ban wrote same-txn audit");
        try (Connection conn = db.open()) {
          check(LiveGmOperator.verifyAuditChain(conn), "audit chain intact after all 6 paths");
        }
      } finally {
        gm.close();
      }
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-denied-audit-throttle-");
    try {
      testR207OpABanSpamCannotBlindOpBUnban(dir);
      testDeniedAuditThrottleReservedPoolAndSuppressed();
      testGmAuditCooldownBurstThrottledAndNonUrgent(dir);
      testUnifiedSixDenialPathsAndSuccessIntact(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126DeniedAuditThrottleTest PASS assertions=" + passed);
  }
}
