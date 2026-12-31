// 【模块职责】L066 红队商店模糊与并发靶场，覆盖溢出边界、负购强卖、回购重放、随机状态机、并发双花与审计桥接。
// 【上游入口与下游输出】可由 CLI/CI 直接运行或经 ShopBuyBackSellFuzzTest 调用，在隔离 SQLite 夹具上输出结构化通过摘要。
// 【线程模型与不变量】固定种子确定性执行且限时 < 15s；并发阶段以 CountDownLatch 对齐 8 线程，强制净金币增量 <= 0 与账本零偏差。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿弱化不变量或放宽种子/超时；改动商店、回购或点券逻辑后务必复跑本套件。

package org.jfzr.redteam.fuzz;

import static org.jfzr.redteam.fuzz.L066_ShopFuzzFixture.*;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.economy.BuyBackService;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L066_ShopAuditBridgeGuard;

public final class L066_ShopBuyBackSellFuzzTest_PR1181 {
  static final long SEED = 0x4C303636L;
  static final int FUZZ_STEPS = 2_000;
  static final int CONCURRENT_THREADS = 8;
  static final int CONCURRENT_ROUNDS = 5;
  static final long MAX_RUNTIME_MS = 15_000L;

  private record SlotRow(int tab, int slot, int stack, long sellUnit) {}

  private L066_ShopBuyBackSellFuzzTest_PR1181() {}

  public static void main(String[] args) throws Exception {
    long startNs = System.nanoTime();
    int overflowRejected;
    int matrixRejected;
    int buybackRejected;
    int fuzzStepsDone;
    int concurrentRoundsDone;
    int auditChecks;

    try (var fx = new L066_ShopFuzzFixture()) {
      overflowRejected = runOverflowBoundaryMatrix(fx);
      matrixRejected = runNegativeZeroAndForceSellMatrix(fx);
      buybackRejected = runBuyBackReplayAndCrossRoleMatrix(fx);
      fuzzStepsDone = runDeterministicFuzzStateMachine(fx);
      concurrentRoundsDone = runConcurrentDoubleSpendStress(fx);
      auditChecks = runAuditBridgeGuardChecks(fx);
    }

    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    need(elapsedMs < MAX_RUNTIME_MS, "L066 fuzz suite exceeded 15s budget: " + elapsedMs + "ms");
    System.out.printf(
        "PASS L066_ShopBuyBackSellFuzzTest seed=0x%X elapsedMs=%d overflowRejected=%d "
            + "matrixRejected=%d buybackRejected=%d fuzzSteps=%d concurrentRounds=%d auditChecks=%d%n",
        SEED, elapsedMs, overflowRejected, matrixRejected, buybackRejected,
        fuzzStepsDone, concurrentRoundsDone, auditChecks);
  }

  private static int runOverflowBoundaryMatrix(L066_ShopFuzzFixture fx) throws Exception {
    int rejected = 0;
    fx.clearInventoryAndSales(1);
    fx.setGold(1, INITIAL_GOLD);
    fx.insertItem(1001L, 1, 203, ITEM_OVERFLOW_32, 3, 0, 10001L, 3000, 0, null);
    fx.insertItem(1002L, 1, 204, ITEM_OVERFLOW_LONG, 3, 1, 10002L, 5, 0, null);
    fx.insertItem(1003L, 1, 201, ITEM_MAT_A, 3, 2, 10003L, 5, 0, null);

    int[][] buyMatrix = {
        {OFFER_OVERFLOW_32, 2148},
        {OFFER_OVERFLOW_INT_MAX, 2},
        {OFFER_OVERFLOW_LONG_HALF, 2}
    };
    for (int[] pair : buyMatrix) {
      String before = fx.snapshot(1);
      fx.handler.onPacket(fx.sessionA, buyPacket(pair[0], pair[1]));
      assertRejectedPacket(fx.drainA(), "buy overflow offer=" + pair[0] + " qty=" + pair[1]);
      need(before.equals(fx.snapshot(1)), "buy overflow mutated state");
      rejected++;
    }
    rejected += verifyLongMaxOfferFailClosed(fx);

    int[][] sellMatrix = {{3, 0, 2148}, {3, 1, 2}, {3, 1, Integer.MAX_VALUE}, {3, 1, Integer.MIN_VALUE}};
    for (int[] req : sellMatrix) {
      String before = fx.snapshot(1);
      fx.handler.onPacket(fx.sessionA, sellPacket(req[0], req[1], req[2]));
      assertRejectedPacket(fx.drainA(), "sell overflow slot=" + req[1] + " qty=" + req[2]);
      need(before.equals(fx.snapshot(1)), "sell overflow mutated state");
      rejected++;
    }

    rejected += verifyWalletAndRememberOverflow(fx);
    fx.assertBalancedJournal();
    return rejected;
  }

  private static int verifyLongMaxOfferFailClosed(L066_ShopFuzzFixture fx) throws Exception {
    try (var conn = fx.db.open(); var st = conn.createStatement()) {
      st.execute("INSERT INTO SellItem(row_id, RowKind, Shop_row_id, Id, OutputItemId, "
          + "Price_Gold, OutputItemStackCount) VALUES(6, 'GOODS', 10, '" + OFFER_OVERFLOW_LONG_MAX
          + "', '" + ITEM_MAT_A + "', " + Long.MAX_VALUE + ", 1)");
    }
    P12EconomyService.clearArbitrageCache(fx.db);
    try {
      String before = fx.snapshot(1);
      fx.handler.onPacket(fx.sessionA, buyPacket(OFFER_OVERFLOW_LONG_MAX, 2));
      assertRejectedPacket(fx.drainA(), "buy Long.MAX_VALUE offer fail-closed");
      need(before.equals(fx.snapshot(1)), "buy Long.MAX_VALUE mutated state");
      return 1;
    } finally {
      try (var conn = fx.db.open(); var st = conn.createStatement()) {
        st.execute("DELETE FROM SellItem WHERE row_id=6");
      }
      P12EconomyService.clearArbitrageCache(fx.db);
    }
  }

  private static int verifyWalletAndRememberOverflow(L066_ShopFuzzFixture fx) throws Exception {
    int rejected = 0;
    long[] capWallets = {Integer.MAX_VALUE - 50L, Long.MAX_VALUE - 50L};
    for (long wallet : capWallets) {
      fx.setGold(1, wallet);
      String before = fx.snapshot(1);
      fx.handler.onPacket(fx.sessionA, sellPacket(3, 2, 1));
      assertRejectedPacket(fx.drainA(), "wallet cap overflow wallet=" + wallet);
      need(before.equals(fx.snapshot(1)), "wallet cap overflow mutated state");
      rejected++;
    }
    fx.setGold(1, INITIAL_GOLD);

    try (var conn = fx.db.open()) {
      expectThrows(ArithmeticException.class,
          () -> BuyBackService.remember(conn, 1L, VENDOR, 1002L, 2, (Long.MAX_VALUE / 2L) + 17L),
          "remember 64-bit overflow");
      expectThrows(IllegalArgumentException.class,
          () -> BuyBackService.remember(conn, 1L, VENDOR, 1001L, Integer.MIN_VALUE, 1_000_000L),
          "remember Integer.MIN_VALUE qty");
      expectThrows(IllegalArgumentException.class,
          () -> BuyBackService.remember(conn, 1L, VENDOR, 1001L, 1, Integer.MIN_VALUE),
          "remember negative unit price");
      rejected += 3;
    }
    return rejected;
  }

  private static int runNegativeZeroAndForceSellMatrix(L066_ShopFuzzFixture fx) throws Exception {
    int rejected = 0;
    fx.clearInventoryAndSales(1);
    fx.setGold(1, INITIAL_GOLD);
    fx.insertItem(2001L, 1, 201, ITEM_MAT_A, 3, 0, 20001L, 10, 0, null);
    fx.insertItem(2002L, 1, 205, ITEM_QUEST, 4, 0, 20002L, 2, 0, null);
    fx.insertItem(2003L, 1, 210, ITEM_EQUIP, 0, 0, 20003L, 1, 1, null);
    fx.insertItem(2004L, 1, 201, ITEM_MAT_A, 3, 1, 20004L, 2, 0, "2020-01-01 00:00:00");
    fx.insertItem(2005L, 1, 201, ITEM_MAT_A, 3, 2, 20005L, 2, 0, "not-a-timestamp");
    fx.insertItem(2006L, 1, 206, ITEM_NOSELL_N, 3, 3, 20006L, 2, 0, null);
    fx.insertItem(2007L, 1, 207, ITEM_NOSELL_SPACED, 3, 4, 20007L, 2, 0, null);
    fx.insertItem(2008L, 1, 208, ITEM_NOSELL_FALSE, 3, 5, 20008L, 2, 0, null);
    fx.insertItem(2009L, 1, 209, ITEM_NOSELL_ZERO, 3, 6, 20009L, 2, 0, null);

    for (int qty : new int[] {0, 1001, 65535}) {
      String before = fx.snapshot(1);
      fx.handler.onPacket(fx.sessionA, buyPacket(OFFER_MAT_A, qty));
      assertRejectedPacket(fx.drainA(), "illegal buy qty=" + qty);
      need(before.equals(fx.snapshot(1)), "illegal buy qty mutated state");
      rejected++;
    }
    for (int qty : new int[] {Integer.MIN_VALUE, -1000, -1, 0, 1001, Integer.MAX_VALUE}) {
      String before = fx.snapshot(1);
      fx.handler.onPacket(fx.sessionA, sellPacket(3, 0, qty));
      assertRejectedPacket(fx.drainA(), "illegal sell qty=" + qty);
      need(before.equals(fx.snapshot(1)), "illegal sell qty mutated state");
      rejected++;
    }

    int[][] forceSellSlots = {{4, 0}, {0, 0}, {3, 1}, {3, 2}, {3, 3}, {3, 4}, {3, 5}, {3, 6}};
    for (int[] target : forceSellSlots) {
      String before = fx.snapshot(1);
      fx.handler.onPacket(fx.sessionA, sellPacket(target[0], target[1], 1));
      assertRejectedPacket(fx.drainA(), "force sell tab=" + target[0] + " slot=" + target[1]);
      need(before.equals(fx.snapshot(1)), "force sell mutated state");
      rejected++;
    }
    fx.assertBalancedJournal();
    return rejected;
  }

  private static int runBuyBackReplayAndCrossRoleMatrix(L066_ShopFuzzFixture fx) throws Exception {
    int rejected = 0;
    fx.clearInventoryAndSales(1);
    fx.setGold(1, INITIAL_GOLD);
    fx.insertItem(3001L, 1, 201, ITEM_MAT_A, 3, 0, 30001L, 4, 0, null);
    fx.insertItem(3002L, 1, 201, ITEM_MAT_A, 3, 1, 30002L, 2, 0, "2099-01-01 00:00:00");

    TownShopSync.sell(fx.db, 1L, VENDOR, 3, 0, 4);
    var buyBack = new BuyBackService(fx.db);
    long ticket = buyBack.list(1L, VENDOR).get(0).ticket();

    expectThrows(IllegalArgumentException.class,
        () -> buyBack.restore(2L, VENDOR, ticket), "cross-role buyback");
    expectThrows(IllegalArgumentException.class,
        () -> buyBack.restore(1L, OTHER_VENDOR, ticket), "wrong-vendor buyback");
    rejected += 2;

    buyBack.restore(1L, VENDOR, ticket);
    expectThrows(IllegalArgumentException.class,
        () -> buyBack.restore(1L, VENDOR, ticket), "duplicate buyback replay");
    rejected++;

    TownShopSync.sell(fx.db, 1L, VENDOR, 3, 1, 2);
    long timedTicket = buyBack.list(1L, VENDOR).get(0).ticket();
    try (var conn = fx.db.open();
        var ps = conn.prepareStatement("UPDATE track2_merchant_sale SET expire_time='2020-01-01 00:00:00' WHERE id=?")) {
      ps.setLong(1, timedTicket);
      need(ps.executeUpdate() == 1, "failed to expire ticket");
    }
    need(buyBack.list(1L, VENDOR).stream().noneMatch(o -> o.ticket() == timedTicket),
        "expired ticket must be hidden from list");
    expectThrows(IllegalArgumentException.class,
        () -> buyBack.restore(1L, VENDOR, timedTicket), "expired ticket buyback");
    rejected++;
    fx.assertBalancedJournal();
    return rejected;
  }

  private static int runDeterministicFuzzStateMachine(L066_ShopFuzzFixture fx) throws Exception {
    fx.clearInventoryAndSales(1);
    fx.setGold(1, INITIAL_GOLD);
    var rng = new SplittableRandom(SEED);
    var buyBack = new BuyBackService(fx.db);
    var activeTickets = new ArrayDeque<Long>();
    long expectedItems = 0L;
    int buys = 0;
    int sells = 0;
    int buybacks = 0;
    int evictedVerified = 0;

    try (var readConn = fx.db.open()) {
      for (int step = 0; step < FUZZ_STEPS; step++) {
        int action = rng.nextInt(100);
        if (action < 20) {
          long next = fuzzBuyStep(fx, rng, expectedItems);
          if (next > expectedItems) {
            buys++;
          }
          expectedItems = next;
        } else if (action < 52) {
          long next = fuzzSellStep(fx, readConn, rng, activeTickets, expectedItems);
          if (next < expectedItems) {
            sells++;
          } else if (next > expectedItems) {
            buys++;
          }
          expectedItems = next;
        } else if (action < 64) {
          long next = fuzzBuyBackStep(fx, readConn, rng, buyBack, activeTickets, expectedItems);
          if (next > expectedItems) {
            buybacks++;
          }
          expectedItems = next;
        } else {
          evictedVerified += fuzzEdgeAndEvictStep(fx, readConn, rng, buyBack, activeTickets);
        }
        long[] inv = fx.readFuzzInvariants(readConn, 1L);
        long netGoldDelta = inv[0] - INITIAL_GOLD;
        need(netGoldDelta <= 0L, "arbitrage detected at step " + step + ": netGoldDelta=" + netGoldDelta);
        need(inv[1] == expectedItems,
            "item conservation failed at step " + step + ": expected=" + expectedItems + " got=" + inv[1]);
        need(inv[2] <= BuyBackService.LIMIT, "buyback FIFO limit exceeded at step " + step);
      }
    }
    need(buys > 100 && sells > 100 && buybacks > 20 && evictedVerified > 0,
        "insufficient fuzz coverage: buys=" + buys + " sells=" + sells
            + " buybacks=" + buybacks + " evicted=" + evictedVerified);
    fx.assertBalancedJournal();
    return FUZZ_STEPS;
  }

  private static long fuzzBuyStep(
      L066_ShopFuzzFixture fx, SplittableRandom rng, long expectedItems) throws Exception {
    int offer = rng.nextBoolean() ? OFFER_MAT_A : OFFER_MAT_B;
    int qty = rng.nextInt(1, 5);
    fx.handler.onPacket(fx.sessionA, buyPacket(offer, qty));
    List<Packet> frames = fx.drainA();
    boolean ok = frames.stream().anyMatch(p -> p.opcode() == 0x40DF);
    return ok ? expectedItems + qty : expectedItems;
  }

  private static long fuzzSellStep(
      L066_ShopFuzzFixture fx,
      java.sql.Connection readConn,
      SplittableRandom rng,
      ArrayDeque<Long> activeTickets,
      long expectedItems) throws Exception {
    List<SlotRow> slots = readOwnedSlots(readConn);
    if (slots.isEmpty()) {
      return fuzzBuyStep(fx, rng, expectedItems);
    }
    SlotRow pick = slots.get(rng.nextInt(slots.size()));
    int qty = (pick.stack() == 1 || rng.nextInt(4) == 0) ? pick.stack() : 1;
    TownShopSync.sell(fx.db, 1L, VENDOR, pick.tab(), pick.slot(), qty);
    long latestTicket = latestSaleTicket(readConn);
    if (latestTicket > 0L) {
      activeTickets.addLast(latestTicket);
    }
    return expectedItems - qty;
  }

  private static long latestSaleTicket(java.sql.Connection readConn) throws SQLException {
    try (var st = readConn.createStatement();
        var rs = st.executeQuery(
            "SELECT id FROM track2_merchant_sale WHERE owner=1 ORDER BY id DESC LIMIT 1")) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static long fuzzBuyBackStep(
      L066_ShopFuzzFixture fx,
      java.sql.Connection readConn,
      SplittableRandom rng,
      BuyBackService buyBack,
      ArrayDeque<Long> activeTickets,
      long expectedItems) throws Exception {
    List<long[]> offers = readActiveOffers(readConn);
    if (offers.isEmpty()) {
      return expectedItems;
    }
    long[] pick = offers.get(rng.nextInt(offers.size()));
    try {
      buyBack.restore(1L, VENDOR, pick[0]);
      activeTickets.remove(pick[0]);
      return expectedItems + pick[1];
    } catch (IllegalArgumentException rejected) {
      String msg = rejected.getMessage();
      need("Backpack is full".equals(msg) || "Instance identity conflict".equals(msg),
          "unexpected buyback rejection: " + msg);
      return expectedItems;
    }
  }

  private static List<long[]> readActiveOffers(java.sql.Connection readConn) throws SQLException {
    var out = new ArrayList<long[]>();
    try (var st = readConn.createStatement();
        var rs = st.executeQuery(
            "SELECT id, amount FROM track2_merchant_sale WHERE owner=1 ORDER BY id DESC LIMIT 16")) {
      while (rs.next()) {
        out.add(new long[] {rs.getLong(1), rs.getInt(2)});
      }
    }
    return out;
  }

  private static int fuzzEdgeAndEvictStep(
      L066_ShopFuzzFixture fx,
      java.sql.Connection readConn,
      SplittableRandom rng,
      BuyBackService buyBack,
      ArrayDeque<Long> activeTickets) throws Exception {
    if (rng.nextInt(5) == 0 && activeTickets.size() > BuyBackService.LIMIT) {
      long oldest = activeTickets.removeFirst();
      boolean stillListed = readActiveOffers(readConn).stream().anyMatch(o -> o[0] == oldest);
      if (!stillListed) {
        expectThrows(IllegalArgumentException.class,
            () -> buyBack.restore(1L, VENDOR, oldest), "FIFO evicted ticket must be rejected");
        return 1;
      }
      return 0;
    }
    int[] badQtys = {0, -1, 2148};
    int badQty = badQtys[rng.nextInt(badQtys.length)];
    Packet probe = badQty == 2148 ? buyPacket(OFFER_OVERFLOW_32, badQty) : sellPacket(3, 0, badQty);
    fx.handler.onPacket(fx.sessionA, probe);
    assertRejectedPacket(fx.drainA(), "fuzz injected illegal qty=" + badQty);
    return 0;
  }

  private static List<SlotRow> readOwnedSlots(java.sql.Connection readConn) throws SQLException {
    var out = new ArrayList<SlotRow>();
    try (var st = readConn.createStatement();
        var rs = st.executeQuery(
            "SELECT tab, slot_index, stack_count, item_row_id FROM character_inventory "
                + "WHERE character_id=1 AND equipped=0 ORDER BY id")) {
      while (rs.next()) {
        long unit = rs.getInt(4) == 202 ? 250L : 100L;
        out.add(new SlotRow(rs.getInt(1), rs.getInt(2), rs.getInt(3), unit));
      }
    }
    return out;
  }

  private static int runConcurrentDoubleSpendStress(L066_ShopFuzzFixture fx) throws Exception {
    fx.clearInventoryAndSales(1);
    fx.setGold(1, INITIAL_GOLD);
    var buyBack = new BuyBackService(fx.db);

    for (int round = 0; round < CONCURRENT_ROUNDS; round++) {
      long itemId = 50_000L + round;
      fx.insertItem(itemId, 1, 201, ITEM_MAT_A, 3, 0, 50_000L + round, 5, 0, null);
      long goldBeforeSell = fx.gold(1);
      long sellTxBefore = fx.txCount(0xBE87);

      int sellWins = runConcurrentCalls(CONCURRENT_THREADS,
          () -> TownShopSync.sell(fx.db, 1L, VENDOR, 3, 0, 5));
      need(sellWins == 1, "concurrent sell round " + round + " wins=" + sellWins);
      need(fx.gold(1) == goldBeforeSell + 500L, "concurrent sell gold mismatch");
      need(fx.totalStack(1) == 0L, "concurrent sell left duplicated item");
      need(fx.txCount(0xBE87) == sellTxBefore + 1L, "concurrent sell ledger tx mismatch");

      long ticket = buyBack.list(1L, VENDOR).get(0).ticket();
      long goldBeforeRebuy = fx.gold(1);
      long rebuyTxBefore = fx.txCount(0xBF00);

      int rebuyWins = runConcurrentCalls(CONCURRENT_THREADS,
          () -> buyBack.restore(1L, VENDOR, ticket));
      need(rebuyWins == 1, "concurrent buyback round " + round + " wins=" + rebuyWins);
      need(fx.gold(1) == goldBeforeRebuy - 500L, "concurrent buyback gold mismatch");
      need(fx.totalStack(1) == 5L, "concurrent buyback duplicated stack");
      need(fx.txCount(0xBF00) == rebuyTxBefore + 1L, "concurrent buyback ledger tx mismatch");
      fx.clearInventoryAndSales(1);
    }
    fx.assertBalancedJournal();
    return CONCURRENT_ROUNDS;
  }

  private static int runConcurrentCalls(int threads, ThrowingTask task) throws Exception {
    var ready = new CountDownLatch(threads);
    var start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Boolean>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          try {
            task.run();
            return true;
          } catch (Exception rejected) {
            return false;
          }
        }));
      }
      ready.await();
      start.countDown();
      int wins = 0;
      for (Future<Boolean> f : futures) {
        if (f.get()) {
          wins++;
        }
      }
      return wins;
    } finally {
      pool.shutdownNow();
    }
  }

  private static int runAuditBridgeGuardChecks(L066_ShopFuzzFixture fx) {
    int checks = 0;
    Signal nullSig = L066_ShopAuditBridgeGuard.recordShopCurrencyDelta(fx.db, null, 100L, -20L, 80L);
    need(nullSig.allowedEvent(), "null session must return Signal.OK");
    checks++;

    Signal okSig = L066_ShopAuditBridgeGuard.recordShopCurrencyDelta(
        fx.db, fx.sessionA, 1_000L, EconomyAndProtocolValidator.Source.SHOP, 1_000L, -200L, 800L);
    need(okSig.allowedEvent(), "consistent shop delta must return Signal.OK");
    checks++;

    Signal badSig = L066_ShopAuditBridgeGuard.recordShopCurrencyDelta(
        fx.db, fx.sessionA, 2_000L, EconomyAndProtocolValidator.Source.SHOP, 1_000L, -200L, 9_999L);
    need(!badSig.allowedEvent() && badSig.kind() == Signal.Kind.CURRENCY,
        "tampered balance must emit CURRENCY signal");
    checks++;

    Signal negSig = L066_ShopAuditBridgeGuard.recordShopCurrencyDelta(
        fx.db, fx.sessionA, 3_000L, null, 100L, -200L, -100L);
    need(!negSig.allowedEvent() && negSig.kind() == Signal.Kind.CURRENCY,
        "negative balance must emit CURRENCY signal");
    checks++;

    Signal ovfSig = L066_ShopAuditBridgeGuard.recordShopBalanceTransition(
        fx.db, fx.sessionA, -10L, Long.MAX_VALUE);
    need(!ovfSig.allowedEvent() && ovfSig.kind() == Signal.Kind.CURRENCY,
        "balance transition overflow must emit CURRENCY signal");
    checks++;

    Signal nullDbSig = L066_ShopAuditBridgeGuard.recordShopCurrencyDelta(
        null, fx.sessionA, 4_000L, EconomyAndProtocolValidator.Source.SHOP, 500L, 100L, 600L);
    need(nullDbSig.allowedEvent(), "null db must be safely isolated");
    checks++;
    return checks;
  }

  @FunctionalInterface
  private interface ThrowingTask {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingTask task, String label) throws Exception {
    try {
      task.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(label + ": expected " + expected.getName() + ", got " + t, t);
    }
    throw new AssertionError(label + ": expected " + expected.getName() + " but succeeded");
  }
}
