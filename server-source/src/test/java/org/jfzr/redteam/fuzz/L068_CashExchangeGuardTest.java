// 【模块职责】验证 L068 点券过期 fail-closed 守卫与孤儿托管双向巡检胶囊，复现 VECTOR_5 与 VECTOR_6 阻断/检出效果。
// 【上游入口与下游输出】在隔离临时 SQLite 上独立运行，对比基线 P12CashExchange/P12MarketAudit 与 L068_CashExchangeExpiryGuard 行为。
// 【线程模型与不变量】单测独占临时目录并在结束后清理，不触碰正式数据库，校验巡检全程只读无副作用。
// 【安全修改指南】编译后以 java -ea org.jfzr.redteam.fuzz.L068_CashExchangeGuardTest 运行。

package org.jfzr.redteam.fuzz;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.redteam.guards.L068_CashExchangeExpiryGuard;
import org.jfzr.redteam.guards.L068_CashExchangeExpiryGuard.OrphanEscrowPatrolResult;
import org.jfzr.redteam.guards.L068_CashExchangeExpiryGuard.OrphanEscrowViolation;

public final class L068_CashExchangeGuardTest {
  private static int assertions;

  private L068_CashExchangeGuardTest() {}

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L068_CashExchangeGuardTest failed: " + label);
    }
  }

  private static <T extends Throwable> T expectThrows(
      Class<T> expected, ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return expected.cast(caught);
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for [" + label + "] but got " + caught,
          caught);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + label + "]");
  }

  private static void exec(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void createCashExchangeTables(Connection conn, boolean includeMeta)
      throws Exception {
    exec(
        conn,
        "CREATE TABLE IF NOT EXISTS p12_cash_exchange_order ("
            + "order_id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "gold_amount INTEGER NOT NULL CHECK(gold_amount >= 0),"
            + "exchange_rate REAL NOT NULL DEFAULT 1.0,"
            + "status TEXT NOT NULL,"
            + "updated_at INTEGER NOT NULL)");
    exec(
        conn,
        "CREATE TABLE IF NOT EXISTS economy_cash_escrow ("
            + "order_id INTEGER PRIMARY KEY,"
            + "seller INTEGER NOT NULL,"
            + "gold INTEGER NOT NULL CHECK(gold BETWEEN 1 AND 2147483647),"
            + "dia INTEGER NOT NULL CHECK(dia BETWEEN 1 AND 2147483647)) STRICT");
    if (includeMeta) {
      exec(
          conn,
          "CREATE TABLE IF NOT EXISTS p12_cash_exchange_meta ("
              + "order_id INTEGER PRIMARY KEY,"
              + "seller_id INTEGER NOT NULL,"
              + "initial_gold INTEGER NOT NULL,"
              + "remaining_gold INTEGER NOT NULL,"
              + "initial_dia INTEGER NOT NULL,"
              + "remaining_dia INTEGER NOT NULL,"
              + "expires_at INTEGER NOT NULL,"
              + "status TEXT NOT NULL,"
              + "updated_at INTEGER NOT NULL)");
    }
  }

  private static void insertMeta(
      Connection conn, long orderId, long expiresAt, String status, long nowMillis)
      throws Exception {
    String sql =
        "INSERT INTO p12_cash_exchange_meta"
            + "(order_id, seller_id, initial_gold, remaining_gold, initial_dia, remaining_dia,"
            + " expires_at, status, updated_at) VALUES (?, 101, 1000, 1000, 100, 100, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, orderId);
      ps.setLong(2, expiresAt);
      ps.setString(3, status);
      ps.setLong(4, nowMillis);
      ps.executeUpdate();
    }
  }

  private static boolean baselineAllowsMissingMeta(Connection conn, long orderId, long nowMillis)
      throws Exception {
    Method method =
        Class.forName("org.jfzr.feature.P12CashExchange")
            .getDeclaredMethod(
                "assertOrderNotExpiredInTx", Connection.class, long.class, long.class);
    method.setAccessible(true);
    try {
      method.invoke(null, conn, orderId, nowMillis);
      return true;
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof BusinessRejectionException) {
        return false;
      }
      throw wrapped;
    }
  }

  private static void testVector5MissingMetaBypassBlocked(Path dir) throws Exception {
    Path dbPath = dir.resolve("vector5-missing-meta.db");
    long now = 1_700_000_000_000L;
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      createCashExchangeTables(conn, true);
      exec(
          conn,
          "INSERT INTO p12_cash_exchange_order(order_id, character_id, gold_amount, exchange_rate,"
              + " status, updated_at) VALUES (5001, 101, 1000, 10.0, 'LISTED', "
              + now
              + ")");
      exec(conn, "INSERT INTO economy_cash_escrow(order_id, seller, gold, dia) VALUES (5001, 101, 1000, 100)");

      boolean baselineAllowed = baselineAllowsMissingMeta(conn, 5001L, now);
      check(baselineAllowed, "基线 P12CashExchange.assertOrderNotExpiredInTx 在缺行时确实静默放行");

      BusinessRejectionException rejected =
          expectThrows(
              BusinessRejectionException.class,
              () -> L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 5001L, now),
              "VECTOR_5 缺行订单必须被 fail-closed 拦截");
      check(
          rejected.getMessage().contains("missing expiry metadata"),
          "拒单异常需明确提示元数据缺失原因");
    }

    Path noTablePath = dir.resolve("vector5-missing-table.db");
    try (Database db = new Database(noTablePath.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      createCashExchangeTables(conn, false);
      expectThrows(
          BusinessRejectionException.class,
          () -> L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 5002L, now),
          "p12_cash_exchange_meta 表缺失时同样必须 fail-closed 拦截");
    }
    System.out.println("VECTOR_5_CASH_EXCHANGE_MISSING_META_BYPASS: guardBlocked=true => BLOCKED");
  }

  private static void testValidActiveOrdersAllowed(Path dir) throws Exception {
    Path dbPath = dir.resolve("valid-active-orders.db");
    long now = 1_700_000_000_000L;
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      createCashExchangeTables(conn, true);
      insertMeta(conn, 6001L, now + 60_000L, "LISTED", now);
      insertMeta(conn, 6002L, now + 1L, "PARTIAL", now);

      L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 6001L, now);
      L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 6002L, now);
      check(true, "正常未过期的 LISTED 与 PARTIAL 订单（含 expires_at - 1 临界点）100% 放行");
    }
  }

  private static void testExpiryBoundaryAndInvalidStatusBlocked(Path dir) throws Exception {
    Path dbPath = dir.resolve("expiry-boundary.db");
    long now = 1_700_000_000_000L;
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      createCashExchangeTables(conn, true);
      insertMeta(conn, 7001L, now, "LISTED", now - 10_000L);
      insertMeta(conn, 7002L, now - 1L, "PARTIAL", now - 10_000L);
      insertMeta(conn, 7003L, 0L, "LISTED", now - 10_000L);
      insertMeta(conn, 7004L, -100L, "LISTED", now - 10_000L);
      insertMeta(conn, 7005L, now + 60_000L, "CANCELLED", now);
      insertMeta(conn, 7006L, now + 60_000L, "MATCHED", now);
      insertMeta(conn, 7007L, now + 60_000L, "EXPIRED", now);

      expectThrows(
          BusinessRejectionException.class,
          () -> L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 7001L, now),
          "nowMillis == expires_at 临界点必须阻断");
      expectThrows(
          BusinessRejectionException.class,
          () -> L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 7002L, now),
          "nowMillis > expires_at 过期订单必须阻断");
      expectThrows(
          BusinessRejectionException.class,
          () -> L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 7003L, now),
          "expires_at == 0 非法到期时间必须阻断");
      expectThrows(
          BusinessRejectionException.class,
          () -> L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 7004L, now),
          "expires_at < 0 非法到期时间必须阻断");
      expectThrows(
          BusinessRejectionException.class,
          () -> L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 7005L, now),
          "CANCELLED 状态订单必须阻断");
      expectThrows(
          BusinessRejectionException.class,
          () -> L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 7006L, now),
          "MATCHED 状态订单必须阻断");
      expectThrows(
          BusinessRejectionException.class,
          () -> L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 7007L, now),
          "EXPIRED 状态订单必须阻断");
      expectThrows(
          BusinessRejectionException.class,
          () -> L068_CashExchangeExpiryGuard.assertOrderNotExpiredFailClosed(conn, 0L, now),
          "非法 orderId <= 0 必须阻断");
    }
  }

  private static void testVector6CancelledOrphanEscrowDetected(Path dir) throws Exception {
    Path dbPath = dir.resolve("vector6-orphan-escrow.db");
    long now = 1_700_000_000_000L;
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      try (Connection conn = db.open()) {
        createCashExchangeTables(conn, true);
        // CANCELLED 终态订单仍残留 5000 金托管（VECTOR_6 复现载荷）
        exec(
            conn,
            "INSERT INTO p12_cash_exchange_order(order_id, character_id, gold_amount, exchange_rate,"
                + " status, updated_at) VALUES (8001, 101, 5000, 10.0, 'CANCELLED', "
                + now
                + ")");
        exec(
            conn,
            "INSERT INTO economy_cash_escrow(order_id, seller, gold, dia) VALUES (8001, 101, 5000, 500)");
      }

      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12MarketAudit.ConservationPatrolReport baselineReport =
          P12MarketAudit.runConservationPatrol(dao);
      check(
          baselineReport.passed()
              && baselineReport.cashOrdersChecked() == 0
              && baselineReport.violations() == 0,
          "基线 P12MarketAudit 确实漏报 CANCELLED 残留 5000 金孤儿托管");

      OrphanEscrowPatrolResult guardReport = L068_CashExchangeExpiryGuard.inspectOrphanEscrows(dao);
      check(!guardReport.passed(), "胶囊巡检必须判定失败");
      check(guardReport.scannedEscrows() == 1, "胶囊巡检应扫描 1 条托管记录");
      check(guardReport.violations().size() == 1, "胶囊巡检应检出 1 条孤儿托管违规");

      OrphanEscrowViolation v = guardReport.violations().get(0);
      check(v.orderId() == 8001L, "违规订单号应为 8001");
      check(v.sellerId() == 101, "违规卖家应为 101");
      check("CANCELLED".equals(v.orderStatus()), "违规订单状态应为 CANCELLED");
      check(v.gold() == 5000L && v.dia() == 500L, "违规滞留金额应为 gold=5000, dia=500");
      check("NON_LISTED_ORDER_ESCROW".equals(v.reason()), "违规原因应为 NON_LISTED_ORDER_ESCROW");
    }
    System.out.println(
        "VECTOR_6_CONSERVATION_PATROL_ORPHAN_ESCROW_BLINDSPOT: guardDetected=true => DETECTED");
  }

  private static void testMixedOrphansAndReadOnlyInvariant(Path dir) throws Exception {
    Path dbPath = dir.resolve("mixed-orphans-readonly.db");
    long now = 1_700_000_000_000L;
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      createCashExchangeTables(conn, true);
      // 正常 LISTED 订单（不应误报）
      exec(
          conn,
          "INSERT INTO p12_cash_exchange_order(order_id, character_id, gold_amount, exchange_rate,"
              + " status, updated_at) VALUES (9001, 201, 1000, 10.0, 'LISTED', "
              + now
              + ")");
      exec(conn, "INSERT INTO economy_cash_escrow(order_id, seller, gold, dia) VALUES (9001, 201, 1000, 100)");

      // SETTLED 终态订单残留托管（应检出）
      exec(
          conn,
          "INSERT INTO p12_cash_exchange_order(order_id, character_id, gold_amount, exchange_rate,"
              + " status, updated_at) VALUES (9002, 202, 2500, 10.0, 'SETTLED', "
              + now
              + ")");
      exec(conn, "INSERT INTO economy_cash_escrow(order_id, seller, gold, dia) VALUES (9002, 202, 2500, 250)");

      // 无主孤儿托管（p12_cash_exchange_order 无对应行，应检出）
      exec(conn, "INSERT INTO economy_cash_escrow(order_id, seller, gold, dia) VALUES (9003, 203, 3000, 300)");

      OrphanEscrowPatrolResult result = L068_CashExchangeExpiryGuard.inspectOrphanEscrows(conn);
      check(!result.passed(), "存在 SETTLED 残留与无主托管时必须判定失败");
      check(result.scannedEscrows() == 3, "应扫描 3 条非零托管行");
      check(result.violations().size() == 2, "正常 LISTED 不误报，仅检出 2 条孤儿托管");
      check(
          L068_CashExchangeExpiryGuard.countOrphanEscrowViolations(conn) == 2,
          "便捷计数接口应返回 2 条违规");

      OrphanEscrowViolation settled = result.violations().get(0);
      OrphanEscrowViolation missing = result.violations().get(1);
      check(settled.orderId() == 9002L && "SETTLED".equals(settled.orderStatus()), "检出 9002 SETTLED");
      check(
          missing.orderId() == 9003L
              && "MISSING".equals(missing.orderStatus())
              && "ORPHAN_NO_ORDER".equals(missing.reason()),
          "检出 9003 无主孤儿托管");

      // 验证只读无副作用：巡检前后托管总行与总金额完全一致
      try (PreparedStatement ps =
              conn.prepareStatement("SELECT COUNT(*), SUM(gold), SUM(dia) FROM economy_cash_escrow");
          ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "托管汇总行存在");
        check(
            rs.getInt(1) == 3 && rs.getLong(2) == 6500L && rs.getLong(3) == 650L,
            "巡检严格只读，未篡改任何托管资金行");
      }

      OrphanEscrowPatrolResult nullDaoResult =
          L068_CashExchangeExpiryGuard.inspectOrphanEscrows((P12WaveStateDao) null);
      check(!nullDaoResult.passed() && !nullDaoResult.violations().isEmpty(), "空 stateDao 巡检应 fail-closed");
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // 临时目录清理失败不影响单测断言结果
                }
              });
    } catch (Exception ignored) {
      // 临时目录遍历失败不影响单测断言结果
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l068-cash-exchange-guard-");
    try {
      testVector5MissingMetaBypassBlocked(dir);
      testValidActiveOrdersAllowed(dir);
      testExpiryBoundaryAndInvalidStatusBlocked(dir);
      testVector6CancelledOrphanEscrowDetected(dir);
      testMixedOrphansAndReadOnlyInvariant(dir);
      System.out.println("PASS L068_CashExchangeGuardTest assertions=" + assertions);
    } finally {
      deleteTree(dir);
    }
  }
}
