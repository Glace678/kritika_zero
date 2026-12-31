// 【模块职责】验证 WaveMarketOrders 入参校验与状态机终态防回滚守卫。
// 【上游入口与下游输出】在隔离临时 SQLite 上调用 P12WaveStateDao 市场与托管写入接口。
// 【线程模型与不变量】单线程独立临时库，不依赖生产资源或线上存档。
// 【安全修改指南】运行 WaveMarketOrdersGuardRegression，断言非法参数抛异常且终态不可覆写。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

public final class WaveMarketOrdersGuardRegression {
  private static int passed = 0;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("wave-market-orders-guard-");
    Path dbPath = tempDir.resolve("guard.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyCashExchangeInsertGuards(db, dao);
      verifyCashExchangeStatusTransitions(db, dao);
      verifyTradeEscrowGuardsAndTerminalStates(db, dao);
    } finally {
      deleteTree(tempDir);
    }
    System.out.println("WaveMarketOrdersGuardRegression PASSED (" + passed + " checks)");
  }

  private static void verifyCashExchangeInsertGuards(Database db, P12WaveStateDao dao)
      throws Exception {
    expectIllegalArg(
        () -> dao.insertCashExchangeOrder(101, -500L, 10.0f, "LISTED"),
        "negative gold rejected");
    expectIllegalArg(
        () -> dao.insertCashExchangeOrder(101, 0L, 10.0f, "LISTED"),
        "zero gold rejected");
    expectIllegalArg(
        () -> dao.insertCashExchangeOrder(101, 500L, -1.0f, "LISTED"),
        "negative rate rejected");
    expectIllegalArg(
        () -> dao.insertCashExchangeOrder(101, 500L, 0.0f, "LISTED"),
        "zero rate rejected");
    expectIllegalArg(
        () -> dao.insertCashExchangeOrder(101, 500L, Float.NaN, "LISTED"),
        "NaN rate rejected");
    expectIllegalArg(
        () -> dao.insertCashExchangeOrder(101, 500L, Float.POSITIVE_INFINITY, "LISTED"),
        "+Inf rate rejected");
    expectIllegalArg(
        () -> dao.insertCashExchangeOrder(101, 500L, Float.NEGATIVE_INFINITY, "LISTED"),
        "-Inf rate rejected");
    expectIllegalArg(
        () -> dao.insertCashExchangeOrder(0, 500L, 10.0f, "LISTED"),
        "non-positive characterId rejected");
    expectIllegalArg(
        () -> dao.insertCashExchangeOrder(101, 500L, 10.0f, " "),
        "blank status rejected");
    check(
        dao.countTableRows("p12_cash_exchange_order", 101) == 0,
        "no invalid cash exchange rows persisted");
    long validOrderId = dao.insertCashExchangeOrder(101, 1000L, 12.5f, "LISTED");
    check(validOrderId > 0L, "valid cash exchange order inserted");
    double[] summary = dao.loadCashExchangeSummary(101, false);
    check(summary[0] == 1.0 && summary[1] == 1000.0, "summary reflects valid listed order");
    check(
        "LISTED".equals(queryOrderStatus(db, validOrderId)),
        "valid order stored with LISTED status");
  }

  private static void verifyCashExchangeStatusTransitions(Database db, P12WaveStateDao dao)
      throws Exception {
    long matchedOrder = dao.insertCashExchangeOrder(201, 800L, 5.0f, "LISTED");
    check(
        !dao.updateCashExchangeStatus(matchedOrder, 201, "LISTED"),
        "LISTED to LISTED no-op rejected");
    check(
        dao.updateCashExchangeStatus(matchedOrder, 201, "MATCHED"),
        "LISTED transitions to MATCHED");
    check(
        "MATCHED".equals(queryOrderStatus(db, matchedOrder)),
        "order status is MATCHED");
    check(
        !dao.updateCashExchangeStatus(matchedOrder, 201, "LISTED"),
        "MATCHED order cannot revert to LISTED");
    check(
        !dao.updateCashExchangeStatus(matchedOrder, 201, "CANCELLED"),
        "MATCHED order cannot transition to CANCELLED");
    check(
        "MATCHED".equals(queryOrderStatus(db, matchedOrder)),
        "MATCHED status remains unchanged after rejected updates");

    long cancelledOrder = dao.insertCashExchangeOrder(202, 600L, 4.0f, "LISTED");
    check(
        dao.updateCashExchangeStatus(cancelledOrder, 202, "CANCELLED"),
        "LISTED transitions to CANCELLED");
    check(
        !dao.updateCashExchangeStatus(cancelledOrder, 202, "LISTED"),
        "CANCELLED order cannot revert to LISTED");

    long expiredOrder = dao.insertCashExchangeOrder(203, 700L, 3.0f, "LISTED");
    check(
        dao.updateCashExchangeStatus(expiredOrder, 203, "EXPIRED"),
        "LISTED transitions to EXPIRED");
    check(
        !dao.updateCashExchangeStatus(expiredOrder, 203, "LISTED"),
        "EXPIRED order cannot revert to LISTED");

    expectIllegalArg(
        () -> dao.updateCashExchangeStatus(0L, 201, "CANCELLED"),
        "non-positive orderId rejected");
    expectIllegalArg(
        () -> dao.updateCashExchangeStatus(matchedOrder, 0, "CANCELLED"),
        "non-positive characterId rejected");
    expectIllegalArg(
        () -> dao.updateCashExchangeStatus(matchedOrder, 201, ""),
        "blank newStatus rejected");
  }

  private static void verifyTradeEscrowGuardsAndTerminalStates(Database db, P12WaveStateDao dao)
      throws Exception {
    expectIllegalArg(
        () -> dao.upsertTradeEscrow("", 1, 2, 0, 0, 0, 0, "", "", "OPEN"),
        "blank tradeId rejected");
    expectIllegalArg(
        () -> dao.upsertTradeEscrow("tr-neg-ga", 1, 2, -1, 0, 0, 0, "", "", "OPEN"),
        "negative goldA rejected");
    expectIllegalArg(
        () -> dao.upsertTradeEscrow("tr-neg-gb", 1, 2, 0, -1, 0, 0, "", "", "OPEN"),
        "negative goldB rejected");
    expectIllegalArg(
        () -> dao.upsertTradeEscrow("tr-neg-da", 1, 2, 0, 0, -1, 0, "", "", "OPEN"),
        "negative diaA rejected");
    expectIllegalArg(
        () -> dao.upsertTradeEscrow("tr-neg-db", 1, 2, 0, 0, 0, -1, "", "", "OPEN"),
        "negative diaB rejected");
    expectIllegalArg(
        () -> dao.upsertTradeEscrow("tr-blank-state", 1, 2, 0, 0, 0, 0, "", "", " "),
        "blank escrow state rejected");

    String committedId = "tr-commit-guard";
    dao.upsertTradeEscrow(committedId, 1, 0, 0, 0, 0, 0, "", "", "OPEN");
    dao.upsertTradeEscrow(committedId, 1, 2, 100, 50, 10, 5, "1001", "2001", "ESCROW");
    dao.upsertTradeEscrow(committedId, 1, 2, 100, 50, 10, 5, "1001", "2001", "LOCKED");
    dao.upsertTradeEscrow(committedId, 1, 2, 50, 100, 5, 10, "2001", "1001", "COMMITTED");
    check("COMMITTED".equals(dao.loadTradeEscrowState(committedId)), "escrow reaches COMMITTED");

    expectIllegalState(
        () -> dao.upsertTradeEscrow(committedId, 1, 2, 999, 999, 999, 999, "", "", "OPEN"),
        committedId,
        "COMMITTED escrow overwrite rejected with IllegalStateException");
    check(
        "COMMITTED".equals(dao.loadTradeEscrowState(committedId)),
        "COMMITTED escrow cannot be overwritten to OPEN");
    check(queryEscrowGoldA(db, committedId) == 50L, "COMMITTED escrow gold_a preserved");

    String rolledBackId = "tr-rollback-guard";
    dao.upsertTradeEscrow(rolledBackId, 1, 2, 10, 20, 0, 0, "", "", "LOCKED");
    dao.upsertTradeEscrow(rolledBackId, 1, 2, 0, 0, 0, 0, "", "", "ROLLED_BACK");
    expectIllegalState(
        () -> dao.upsertTradeEscrow(rolledBackId, 1, 2, 77, 88, 0, 0, "", "", "LOCKED"),
        rolledBackId,
        "ROLLED_BACK escrow overwrite rejected with IllegalStateException");
    check(
        "ROLLED_BACK".equals(dao.loadTradeEscrowState(rolledBackId)),
        "ROLLED_BACK escrow cannot be overwritten to LOCKED");

    String conservationErrId = "tr-conservation-err-guard";
    dao.upsertTradeEscrow(conservationErrId, 1, 2, 15, 25, 0, 0, "", "", "LOCKED");
    dao.upsertTradeEscrow(conservationErrId, 1, 2, 15, 25, 0, 0, "", "", "CONSERVATION_ERROR");
    expectIllegalState(
        () -> dao.upsertTradeEscrow(conservationErrId, 1, 2, 1, 2, 0, 0, "", "", "OPEN"),
        conservationErrId,
        "CONSERVATION_ERROR escrow overwrite rejected with IllegalStateException");
    check(
        "CONSERVATION_ERROR".equals(dao.loadTradeEscrowState(conservationErrId)),
        "CONSERVATION_ERROR escrow cannot be overwritten to OPEN");
  }

  private static String queryOrderStatus(Database db, long orderId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT status FROM p12_cash_exchange_order WHERE order_id = ?")) {
      ps.setLong(1, orderId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static long queryEscrowGoldA(Database db, String tradeId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold_a FROM p12_trade_escrow WHERE trade_id = ?")) {
      ps.setString(1, tradeId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void expectIllegalArg(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      passed++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void expectIllegalState(Runnable action, String expectedToken, String label) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      String msg = expected.getMessage();
      if (msg == null || !msg.contains(expectedToken)) {
        throw new AssertionError("Unexpected IllegalStateException message (" + msg + "): " + label);
      }
      passed++;
      return;
    }
    throw new AssertionError("Expected IllegalStateException: " + label);
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Check failed: " + label);
    }
    passed++;
  }

  private static void deleteTree(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup for temporary test directory.
        }
      });
    } catch (Exception ignored) {
      // Best-effort cleanup for temporary test directory.
    }
  }
}
