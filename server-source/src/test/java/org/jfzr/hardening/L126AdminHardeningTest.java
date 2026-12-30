// 【模块职责】验证 GM 角色编辑配额非负校验、防溢出及孤儿账号点券更新原子回滚。
// 【上游入口与下游输出】直接以独立测试类运行，通过隔离临时 SQLite 库验证 admin 模块行为。
// 【线程模型与不变量】每个用例创建并清理独立临时库，不污染仓库目录或全局运行态。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例时保持独立隔离库并在 finally 中关闭资源。
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126AdminHardeningTest {
  private L126AdminHardeningTest() {}

  public static void main(String[] args) throws Exception {
    testQuotaRejectsNegativeDelta();
    testQuotaPreventsLongOverflow();
    testOrphanAccountCashUpdateRollsBackWithoutAudit();
    testEditCharacterGoldOnlyAndValidAccountCashUpdate();
    System.out.println("L126_ADMIN_HARDENING_OK");
  }

  private static void testQuotaRejectsNegativeDelta() throws Exception {
    Object quota = newQuota();
    Object operator = newLogin("gm_op", "GM_OPERATOR");
    long nowNs = 1_000_000L;

    invokeQuotaRecord(quota, operator, 40_000_000L, 80_000L, nowNs);

    assertThrowsIae(
        "negative_quota_delta",
        () -> invokeQuotaCheck(quota, operator, -30_000_000L, 0L, nowNs + 1L));
    assertThrowsIae(
        "negative_quota_delta",
        () -> invokeQuotaCheck(quota, operator, 0L, -50_000L, nowNs + 2L));
    assertThrowsIae(
        "negative_quota_delta",
        () -> invokeQuotaRecord(quota, operator, -30_000_000L, 0L, nowNs + 3L));
    assertThrowsIae(
        "negative_quota_delta",
        () -> invokeQuotaRecord(quota, operator, 0L, -50_000L, nowNs + 4L));

    String goldReject = invokeQuotaCheck(quota, operator, 15_000_000L, 0L, nowNs + 5L);
    if (!"gold_delta".equals(goldReject)) {
      throw new AssertionError("期望 gold_delta 超限拒绝，实际: " + goldReject);
    }
    String cashReject = invokeQuotaCheck(quota, operator, 0L, 25_000L, nowNs + 6L);
    if (!"cash_delta".equals(cashReject)) {
      throw new AssertionError("期望 cash_delta 超限拒绝，实际: " + cashReject);
    }
  }

  private static void testQuotaPreventsLongOverflow() throws Exception {
    Object quota = newQuota();
    Object operator = newLogin("gm_overflow", "GM_OPERATOR");
    long nowNs = 2_000_000L;

    invokeQuotaRecord(quota, operator, 100L, 100L, nowNs);

    String goldReject = invokeQuotaCheck(quota, operator, Long.MAX_VALUE, 0L, nowNs + 1L);
    if (!"gold_delta".equals(goldReject)) {
      throw new AssertionError("期望 Long.MAX_VALUE 金币差值被 gold_delta 拒绝，实际: " + goldReject);
    }
    String cashReject = invokeQuotaCheck(quota, operator, 0L, Long.MAX_VALUE, nowNs + 2L);
    if (!"cash_delta".equals(cashReject)) {
      throw new AssertionError("期望 Long.MAX_VALUE 点券差值被 cash_delta 拒绝，实际: " + cashReject);
    }

    assertThrowsArithmetic(
        () -> invokeQuotaRecord(quota, operator, Long.MAX_VALUE, 0L, nowNs + 3L));
    assertThrowsArithmetic(
        () -> invokeQuotaRecord(quota, operator, 0L, Long.MAX_VALUE, nowNs + 4L));

    String afterOverflow = invokeQuotaCheck(quota, operator, 1_000L, 1_000L, nowNs + 5L);
    if (afterOverflow != null) {
      throw new AssertionError("溢出失败后不应污染既有窗口状态，实际: " + afterOverflow);
    }
  }

  private static void testOrphanAccountCashUpdateRollsBackWithoutAudit() throws Exception {
    Path dbPath = Files.createTempFile("l126-orphan-cash-", ".db");
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 5, 1)) {
      initSchemaAndSeed(sql);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      try {
        Object superAdmin = newLogin("admin", "SUPER_ADMIN");
        Map<String, String> args =
            Map.of(
                "action", "edit_character",
                "id", "101",
                "gold", "5000",
                "cash_point", "888");
        assertThrowsIae("account_not_found", () -> invokeExecute(gm, superAdmin, args));

        long goldAfter = queryLong(sql, "SELECT gold FROM game_character WHERE id=101");
        long auditCount = queryLong(sql, "SELECT COUNT(*) FROM p9_admin_audit_log");
        if (goldAfter != 1000L) {
          throw new AssertionError("孤儿账号失败时角色金币未回滚，实际 gold=" + goldAfter);
        }
        if (auditCount != 0L) {
          throw new AssertionError("孤儿账号失败时不应写入审计日志，实际行数=" + auditCount);
        }
      } finally {
        gm.close();
      }
    } finally {
      deleteSqliteFiles(dbPath);
    }
  }

  private static void testEditCharacterGoldOnlyAndValidAccountCashUpdate() throws Exception {
    Path dbPath = Files.createTempFile("l126-edit-edge-", ".db");
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 5, 1)) {
      initSchemaAndSeed(sql);
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      try {
        Object superAdmin = newLogin("admin", "SUPER_ADMIN");
        Map<String, String> goldOnlyArgs =
            Map.of("action", "edit_character", "id", "101", "gold", "2500");
        Map<?, ?> goldOnlyRes = invokeExecute(gm, superAdmin, goldOnlyArgs);
        if (!Boolean.TRUE.equals(goldOnlyRes.get("ok"))) {
          throw new AssertionError("孤儿账号仅修改金币应成功，实际: " + goldOnlyRes);
        }
        if (queryLong(sql, "SELECT gold FROM game_character WHERE id=101") != 2500L) {
          throw new AssertionError("仅修改金币未正确落盘");
        }

        Map<String, String> validCashArgs =
            Map.of("action", "edit_character", "id", "102", "cash_point", "777");
        Map<?, ?> validCashRes = invokeExecute(gm, superAdmin, validCashArgs);
        if (!Boolean.TRUE.equals(validCashRes.get("ok"))) {
          throw new AssertionError("有效账号修改点券应成功，实际: " + validCashRes);
        }
        if (queryLong(sql, "SELECT cash_point FROM account WHERE id=1001") != 777L) {
          throw new AssertionError("有效账号点券未正确更新");
        }
        if (queryLong(sql, "SELECT COUNT(*) FROM p9_admin_audit_log") != 2L) {
          throw new AssertionError("两次成功编辑应写入 2 条审计日志");
        }
      } finally {
        gm.close();
      }
    } finally {
      deleteSqliteFiles(dbPath);
    }
  }

  private static void initSchemaAndSeed(SqliteWriteBatchEngine sql) throws Exception {
    sql.write(
        true,
        conn -> {
          executeSql(
              conn,
              "CREATE TABLE IF NOT EXISTS account ("
                  + "id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL DEFAULT 0)");
          executeSql(
              conn,
              "CREATE TABLE IF NOT EXISTS game_character ("
                  + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
                  + "level INTEGER NOT NULL, exp INTEGER NOT NULL, gold INTEGER NOT NULL, "
                  + "delete_at INTEGER)");
          executeSql(conn, "INSERT INTO account(id, cash_point) VALUES (1001, 50)");
          executeSql(
              conn,
              "INSERT INTO game_character(id, account_id, name, level, exp, gold, delete_at) "
                  + "VALUES (101, 9999, 'orphan_char', 10, 100, 1000, NULL)");
          executeSql(
              conn,
              "INSERT INTO game_character(id, account_id, name, level, exp, gold, delete_at) "
                  + "VALUES (102, 1001, 'valid_char', 10, 100, 1000, NULL)");
          return 0;
        });
  }

  private static void executeSql(Connection conn, String ddlOrDml) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(ddlOrDml);
    }
  }

  private static long queryLong(SqliteWriteBatchEngine sql, String query) throws Exception {
    return sql.read(
        conn -> {
          try (Statement st = conn.createStatement();
              var rs = st.executeQuery(query)) {
            if (!rs.next()) {
              throw new AssertionError("查询无结果: " + query);
            }
            return rs.getLong(1);
          }
        });
  }

  private static Object newQuota() throws Exception {
    Class<?> quotaClass = Class.forName("org.jfzr.admin.GmCharacterEditQuota");
    Constructor<?> ctor = quotaClass.getDeclaredConstructor();
    ctor.setAccessible(true);
    return ctor.newInstance();
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static Object newLogin(String user, String roleName) throws Exception {
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Object role = Enum.valueOf((Class<Enum>) roleClass, roleName);
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Constructor<?> ctor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    ctor.setAccessible(true);
    return ctor.newInstance(user, role, "csrf_tok", Long.MAX_VALUE, "127.0.0.1");
  }

  private static String invokeQuotaCheck(
      Object quota, Object login, long goldDelta, long cashDelta, long nowNs) throws Exception {
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Method method =
        quota
            .getClass()
            .getDeclaredMethod("checkRejection", loginClass, long.class, long.class, long.class);
    method.setAccessible(true);
    return (String) invokeUnwrapped(method, quota, login, goldDelta, cashDelta, nowNs);
  }

  private static void invokeQuotaRecord(
      Object quota, Object login, long goldDelta, long cashDelta, long nowNs) throws Exception {
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Method method =
        quota
            .getClass()
            .getDeclaredMethod("record", loginClass, long.class, long.class, long.class);
    method.setAccessible(true);
    invokeUnwrapped(method, quota, login, goldDelta, cashDelta, nowNs);
  }

  private static Map<?, ?> invokeExecute(
      LiveGmOperator gm, Object login, Map<String, String> args) throws Exception {
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Method method = LiveGmOperator.class.getDeclaredMethod("execute", loginClass, Map.class);
    method.setAccessible(true);
    return (Map<?, ?>) invokeUnwrapped(method, gm, login, args);
  }

  private static Object invokeUnwrapped(Method method, Object target, Object... args)
      throws Exception {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getTargetException();
      if (cause instanceof Exception e) {
        throw e;
      }
      if (cause instanceof Error err) {
        throw err;
      }
      throw new RuntimeException(cause);
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void assertThrowsIae(String expectedMessage, ThrowingAction action)
      throws Exception {
    try {
      action.run();
      throw new AssertionError("期望抛出 IllegalArgumentException(" + expectedMessage + ") 但未抛出");
    } catch (IllegalArgumentException ex) {
      if (!expectedMessage.equals(ex.getMessage())) {
        throw new AssertionError(
            "期望异常信息=" + expectedMessage + "，实际=" + ex.getMessage(), ex);
      }
    }
  }

  private static void assertThrowsArithmetic(ThrowingAction action) throws Exception {
    try {
      action.run();
      throw new AssertionError("期望抛出 ArithmeticException 但未抛出");
    } catch (ArithmeticException expected) {
      // 预期溢出异常
    }
  }

  private static void deleteSqliteFiles(Path dbPath) throws Exception {
    for (String suffix : new String[] {"", "-wal", "-shm"}) {
      Files.deleteIfExists(Path.of(dbPath.toString() + suffix));
    }
  }
}
