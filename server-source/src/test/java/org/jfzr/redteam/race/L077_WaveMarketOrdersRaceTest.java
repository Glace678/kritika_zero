// 【模块职责】复现 L077 Scenario 8 与 Probe D 缺陷并验证 L077_WaveMarketOrdersGuard 状态机防线。
// 【上游入口与下游输出】在隔离临时 SQLite 上对比基线 P12WaveStateDao 与守卫胶囊的汇总、撤单及托管单调写行为。
// 【线程模型与不变量】包含单线程边界校验与多线程并发竞态校验；不依赖线上存档或生产资源。
// 【安全修改指南】编译并运行 org.jfzr.redteam.race.L077_WaveMarketOrdersRaceTest，确认全部断言通过。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.redteam.guards.L077_WaveMarketOrdersGuard;

public final class L077_WaveMarketOrdersRaceTest {
  private static int passed = 0;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l077-wave-market-orders-race-");
    Path dbPath = tempDir.resolve("l077.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyScenario8BaselineBugAndGuardFix(db, dao);
      verifyProbeDBaselineBugAndGuardFix(db, dao);
      verifyEscrowMonotonicMatrixAndInputGuards(db, dao);
      verifyConcurrentPartialCancelRace(db, dao);
      verifyConcurrentLockedVsStaleOpenRace(db, dao);
    } finally {
      deleteTree(tempDir);
    }
    System.out.println("L077_WaveMarketOrdersRaceTest PASSED (" + passed + " checks)");
  }

  private static void verifyScenario8BaselineBugAndGuardFix(Database db, P12WaveStateDao dao)
      throws Exception {
    long listedId = dao.insertCashExchangeOrder(1001, 1000L, 2.0f, "LISTED");
    long partialId = dao.insertCashExchangeOrder(1001, 600L, 4.0f, "PARTIAL");
    long otherPartialId = dao.insertCashExchangeOrder(1002, 400L, 6.0f, "PARTIAL");
    long filledId = dao.insertCashExchangeOrder(1001, 900L, 9.0f, "FILLED");

    // Baseline reproduction (Scenario 8): WaveMarketOrders misses PARTIAL in summary & cancel.
    double[] baseCharSummary = dao.loadCashExchangeSummary(1001, false);
    check(baseCharSummary[0] == 1.0 && baseCharSummary[1] == 1000.0,
        "baseline loadCashExchangeSummary misses PARTIAL order");
    check(!dao.updateCashExchangeStatus(partialId, 1001, "CANCELLED"),
        "baseline updateCashExchangeStatus fails to cancel PARTIAL order");

    // Guard fix: summary covers both LISTED and PARTIAL, excluding terminal FILLED.
    double[] guardCharSummary =
        L077_WaveMarketOrdersGuard.loadActiveCashExchangeSummary(dao, 1001, false);
    check(guardCharSummary[0] == 2.0 && guardCharSummary[1] == 1600.0,
        "guard char summary includes LISTED and PARTIAL");
    check(Math.abs(guardCharSummary[2] - 2.0) < 1e-6 && Math.abs(guardCharSummary[3] - 4.0) < 1e-6,
        "guard char summary min/max rates cover LISTED and PARTIAL");

    double[] guardAllSummary =
        L077_WaveMarketOrdersGuard.loadActiveCashExchangeSummary(dao, 0, true);
    check(guardAllSummary[0] == 3.0 && guardAllSummary[1] == 2000.0,
        "guard all-character summary includes all LISTED and PARTIAL orders");
    check(Math.abs(guardAllSummary[4] - 4.0) < 1e-6,
        "guard all-character summary avg rate is accurate");

    // Guard fix: PARTIAL cannot revert to LISTED, can transition to CANCELLED, and terminal stays immutable.
    check(!L077_WaveMarketOrdersGuard.updateActiveCashExchangeStatus(dao, partialId, 1001, "LISTED"),
        "guard rejects PARTIAL -> LISTED revert");
    check(L077_WaveMarketOrdersGuard.updateActiveCashExchangeStatus(dao, partialId, 1001, "CANCELLED"),
        "guard cancels PARTIAL order");
    check("CANCELLED".equals(queryOrderStatus(db, partialId)),
        "PARTIAL order persisted as CANCELLED");
    check(!L077_WaveMarketOrdersGuard.updateActiveCashExchangeStatus(dao, partialId, 1001, "FILLED"),
        "cancelled order remains immutable");
    check(!L077_WaveMarketOrdersGuard.updateActiveCashExchangeStatus(dao, filledId, 1001, "CANCELLED"),
        "terminal FILLED order cannot be cancelled");
    check(L077_WaveMarketOrdersGuard.updateActiveCashExchangeStatus(dao, listedId, 1001, "PARTIAL"),
        "guard allows LISTED -> PARTIAL transition");
    check(L077_WaveMarketOrdersGuard.updateActiveCashExchangeStatus(dao, otherPartialId, 1002, "EXPIRED"),
        "guard allows PARTIAL -> EXPIRED transition");
  }

  private static void verifyProbeDBaselineBugAndGuardFix(Database db, P12WaveStateDao dao)
      throws Exception {
    // Baseline reproduction (Probe D): WaveMarketOrders allows LOCKED -> OPEN regression.
    String baselineTrade = "l077-probe-d-baseline";
    dao.upsertTradeEscrow(baselineTrade, 10, 20, 500, 300, 10, 5, "101", "202", "LOCKED");
    dao.upsertTradeEscrow(baselineTrade, 10, 20, 1, 0, 0, 0, "", "", "OPEN");
    check("OPEN".equals(dao.loadTradeEscrowState(baselineTrade)),
        "baseline upsertTradeEscrow regresses LOCKED back to OPEN");
    check(queryEscrowGoldA(db, baselineTrade) == 1L,
        "baseline upsertTradeEscrow overwrites locked gold_a with stale OPEN write");

    // Guard fix: OPEN -> OPEN allowed, LOCKED -> OPEN / LOCKED tamper blocked, LOCKED -> terminal allowed.
    String guardedTrade = "l077-probe-d-guarded";
    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, guardedTrade, 10, 20, 100, 50, 1, 0, "101", "", "OPEN"),
        "guard inserts initial OPEN escrow");
    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, guardedTrade, 10, 20, 500, 300, 10, 5, "101", "202", "OPEN"),
        "guard allows legitimate OPEN -> OPEN pre-lock amount update");
    check(queryEscrowGoldA(db, guardedTrade) == 500L,
        "OPEN -> OPEN updated gold_a");
    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, guardedTrade, 10, 20, 500, 300, 10, 5, "101", "202", "LOCKED"),
        "guard advances OPEN -> LOCKED");

    check(!L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, guardedTrade, 10, 20, 1, 0, 0, 0, "", "", "OPEN"),
        "guard rejects stale LOCKED -> OPEN regression");
    check(!L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, guardedTrade, 10, 20, 9999, 0, 0, 0, "", "", "LOCKED"),
        "guard rejects same-state LOCKED -> LOCKED amount tampering");
    check(!L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, guardedTrade, 10, 20, 2, 0, 0, 0, "", "", "ESCROW"),
        "guard rejects LOCKED -> ESCROW regression");
    check("LOCKED".equals(dao.loadTradeEscrowState(guardedTrade)),
        "guarded escrow remains LOCKED after stale writes");
    check(queryEscrowGoldA(db, guardedTrade) == 500L,
        "guarded escrow preserves locked gold_a");

    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, guardedTrade, 10, 20, 300, 500, 5, 10, "202", "101", "COMMITTED"),
        "guard allows LOCKED -> COMMITTED");
    check(!L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, guardedTrade, 10, 20, 0, 0, 0, 0, "", "", "ROLLED_BACK"),
        "guard keeps COMMITTED terminal state immutable");
    check("COMMITTED".equals(dao.loadTradeEscrowState(guardedTrade)),
        "guarded escrow stays COMMITTED");
  }

  private static void verifyEscrowMonotonicMatrixAndInputGuards(Database db, P12WaveStateDao dao)
      throws Exception {
    String tradeRollback = "l077-matrix-rollback";
    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, tradeRollback, 1, 0, 0, 0, 0, 0, "", "", "PENDING"),
        "insert PENDING escrow");
    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, tradeRollback, 1, 2, 10, 20, 0, 0, "", "", "ESCROW"),
        "PENDING -> ESCROW allowed");
    check(!L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, tradeRollback, 1, 2, 1, 1, 0, 0, "", "", "OPEN"),
        "ESCROW -> OPEN regression rejected");
    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, tradeRollback, 1, 2, 30, 40, 0, 0, null, null, "ESCROW"),
        "ESCROW -> ESCROW pre-lock edit allowed with null-safe items");
    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, tradeRollback, 1, 2, 30, 40, 0, 0, "", "", "LOCKED"),
        "ESCROW -> LOCKED allowed");
    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, tradeRollback, 1, 2, 0, 0, 0, 0, "", "", "ROLLED_BACK"),
        "LOCKED -> ROLLED_BACK allowed");
    check(!L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, tradeRollback, 1, 2, 99, 99, 0, 0, "", "", "COMMITTED"),
        "ROLLED_BACK remains immutable");

    String tradeErr = "l077-matrix-conservation";
    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, tradeErr, 1, 2, 50, 50, 0, 0, "", "", "LOCKED"),
        "insert LOCKED escrow");
    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, tradeErr, 1, 2, 50, 50, 0, 0, "", "", "CONSERVATION_ERROR"),
        "LOCKED -> CONSERVATION_ERROR allowed");
    check(!L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, tradeErr, 1, 2, 0, 0, 0, 0, "", "", "OPEN"),
        "CONSERVATION_ERROR remains immutable");
    check("CONSERVATION_ERROR".equals(dao.loadTradeEscrowState(tradeErr)),
        "CONSERVATION_ERROR state persisted");

    expectIllegalArg(
        () -> L077_WaveMarketOrdersGuard.loadActiveCashExchangeSummary(null, 1, false),
        "null storage rejected in summary");
    expectIllegalArg(
        () -> L077_WaveMarketOrdersGuard.updateActiveCashExchangeStatus(dao, 0L, 1, "CANCELLED"),
        "non-positive orderId rejected");
    expectIllegalArg(
        () -> L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
            dao, " ", 1, 2, 0, 0, 0, 0, "", "", "OPEN"),
        "blank tradeId rejected");
    expectIllegalArg(
        () -> L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
            dao, "tr-neg", 1, 2, -1, 0, 0, 0, "", "", "OPEN"),
        "negative goldA rejected");
  }

  private static void verifyConcurrentPartialCancelRace(Database db, P12WaveStateDao dao)
      throws Exception {
    long orderId = dao.insertCashExchangeOrder(2001, 1200L, 3.5f, "PARTIAL");
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger winners = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        String targetStatus = (i % 2 == 0) ? "CANCELLED" : "FILLED";
        futures.add(pool.submit(() -> {
          awaitLatch(start);
          if (L077_WaveMarketOrdersGuard.updateActiveCashExchangeStatus(
              dao, orderId, 2001, targetStatus)) {
            winners.incrementAndGet();
          }
        }));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(winners.get() == 1, "exactly one thread wins concurrent PARTIAL terminal transition");
    String finalStatus = queryOrderStatus(db, orderId);
    check("CANCELLED".equals(finalStatus) || "FILLED".equals(finalStatus),
        "PARTIAL order settles in a single terminal state");
  }

  private static void verifyConcurrentLockedVsStaleOpenRace(Database db, P12WaveStateDao dao)
      throws Exception {
    String tradeId = "l077-concurrent-probe-d";
    check(L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
        dao, tradeId, 301, 302, 777, 888, 7, 8, "A1", "B1", "LOCKED"),
        "seed LOCKED escrow for race test");

    int attackers = 8;
    ExecutorService pool = Executors.newFixedThreadPool(attackers + 1);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger staleAccepted = new AtomicInteger();
    AtomicInteger commitAccepted = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < attackers; i++) {
        long spoofGold = 10L + i;
        String spoofState = (i % 2 == 0) ? "OPEN" : "LOCKED";
        futures.add(pool.submit(() -> {
          awaitLatch(start);
          if (L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
              dao, tradeId, 301, 302, spoofGold, 0, 0, 0, "", "", spoofState)) {
            staleAccepted.incrementAndGet();
          }
        }));
      }
      futures.add(pool.submit(() -> {
        awaitLatch(start);
        if (L077_WaveMarketOrdersGuard.upsertTradeEscrowMonotonic(
            dao, tradeId, 301, 302, 888, 777, 8, 7, "B1", "A1", "COMMITTED")) {
          commitAccepted.incrementAndGet();
        }
      }));
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(staleAccepted.get() == 0, "zero stale OPEN or tampered LOCKED writes accepted under race");
    check(commitAccepted.get() == 1, "exactly one COMMITTED transition succeeds");
    check("COMMITTED".equals(dao.loadTradeEscrowState(tradeId)), "race escrow ends in COMMITTED");
    check(queryEscrowGoldA(db, tradeId) == 888L, "race escrow preserves committed gold_a");
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("race latch interrupted", interrupted);
    }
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

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Check failed: " + label);
    }
    passed++;
  }

  private static void deleteTree(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(L077_WaveMarketOrdersRaceTest::deleteQuietly);
    } catch (Exception cleanupFailure) {
      System.err.println("Temp dir cleanup warning: " + cleanupFailure.getMessage());
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception cleanupFailure) {
      System.err.println("Temp file cleanup warning: " + cleanupFailure.getMessage());
    }
  }
}
