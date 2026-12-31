// 【模块职责】验证 L076 内存回退交易守卫的状态机拦截、1000ms 冷却防双花与 16 线程并发 CAS 索引一致性。
// 【上游入口与下游输出】直接调用 L076FallbackEscrowStateGuard 公共契约，不依赖外部数据库或网络进程。
// 【线程模型与不变量】16 线程并发压测同 UID 独占与重连角色索引清理，任何异常路径均在 finally 释放 UID。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整守卫逻辑后通过 javac 与 java 直接运行本类验证全部断言。

package org.jfzr.redteam.race;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L076FallbackEscrowStateGuard;

public final class TradeDoubleSpendRaceTest {
  private static final int CONCURRENCY = 16;

  private TradeDoubleSpendRaceTest() {}

  public static void main(String[] args) throws Exception {
    verifyPutItemStateTransitionGuard();
    verifyZeroCooldownClamp();
    verifySameUidDoubleSpendBlock();
    verifyFinallyReleaseAllowsReuseAfterAbort();
    verifyConcurrent16ThreadUidReservationRace();
    verifyConcurrent16ThreadCasCharIndexConsistency();
    verifyTerminalStatusBlocksDelayedTradeDaoTracking();
    System.out.println("PASS: TradeDoubleSpendRaceTest (all 7 L076 fallback guard scenarios)");
  }

  private static void verifyPutItemStateTransitionGuard() {
    check(
        L076FallbackEscrowStateGuard.validatePutItemTransition("OPEN", true),
        "合法参与者在 OPEN 态应允许放物");
    check(
        L076FallbackEscrowStateGuard.validatePutItemTransition("ESCROW", true),
        "合法参与者在 ESCROW 态应允许放物");
    check(
        !L076FallbackEscrowStateGuard.validatePutItemTransition("PENDING", true),
        "PENDING 态放物必须被拦截，防止绕过答复直接覆写为 ESCROW");
    check(
        !L076FallbackEscrowStateGuard.validatePutItemTransition("LOCKED", true),
        "LOCKED 态放物必须被拦截");
    check(
        !L076FallbackEscrowStateGuard.validatePutItemTransition("COMMITTED", true),
        "COMMITTED 终态放物必须被拦截");
    check(
        !L076FallbackEscrowStateGuard.validatePutItemTransition("ROLLED_BACK", true),
        "ROLLED_BACK 终态放物必须被拦截");
    check(
        !L076FallbackEscrowStateGuard.validatePutItemTransition("OPEN", false),
        "非参与者在 OPEN 态放物必须被拦截");
    check(
        !L076FallbackEscrowStateGuard.validatePutItemTransition("ESCROW", false),
        "非参与者在 ESCROW 态放物必须被拦截");
    check(
        !L076FallbackEscrowStateGuard.validatePutItemTransition(null, true),
        "空状态必须被拦截");
    check(
        !L076FallbackEscrowStateGuard.validatePutItemTransition("UNKNOWN", true),
        "未知状态必须被拦截");
  }

  private static void verifyZeroCooldownClamp() {
    long minExpected = TradeTransactionService.MIN_CONFIRM_COOLDOWN_MS;
    check(minExpected == 1000L, "主路径最小确认冷却应为 1000ms");
    check(
        L076FallbackEscrowStateGuard.clampConfirmCooldownMs(0L) == minExpected,
        "0ms 冷却必须被钳位到 1000ms");
    check(
        L076FallbackEscrowStateGuard.clampConfirmCooldownMs(-500L) == minExpected,
        "负数冷却必须被钳位到 1000ms");
    check(
        L076FallbackEscrowStateGuard.clampConfirmCooldownMs(999L) == minExpected,
        "999ms 冷却必须被钳位到 1000ms");
    check(
        L076FallbackEscrowStateGuard.clampConfirmCooldownMs(3000L) == 3000L,
        "高于下限的 3000ms 冷却应原样保留");

    long offerUpdatedAt = 10_000L;
    long remaining = L076FallbackEscrowStateGuard.remainingConfirmCooldownMs(
        offerUpdatedAt, 10_050L, 0L);
    check(remaining == 950L, "0ms 配置下 50ms 后立即确认应剩余 950ms 冷却");
    long remainingAfter = L076FallbackEscrowStateGuard.remainingConfirmCooldownMs(
        offerUpdatedAt, 11_000L, 0L);
    check(remainingAfter == 0L, "满 1000ms 后冷却应归零");
  }

  private static void verifySameUidDoubleSpendBlock() {
    String tradeOne = "tr-l076-ds-1";
    String tradeTwo = "tr-l076-ds-2";
    long sharedItemUid = 76_000_001L;
    try {
      check(
          L076FallbackEscrowStateGuard.tryReserveFallbackItemUid(tradeOne, sharedItemUid),
          "首笔回退交易应成功占用目标 UID");
      check(
          !L076FallbackEscrowStateGuard.tryReserveFallbackItemUid(tradeTwo, sharedItemUid),
          "第二笔回退交易试图重复占用同一 UID 必须被拒绝，阻断双花");
      check(
          !L076FallbackEscrowStateGuard.tryReserveFallbackItemUid(tradeOne, sharedItemUid),
          "同一交易重复占用同一 UID 也应被幂等拒绝");
      check(
          tradeOne.equals(L076FallbackEscrowStateGuard.reservedTradeIdForUid(sharedItemUid)),
          "UID 占用归属必须保持为首笔交易");
    } finally {
      int released = L076FallbackEscrowStateGuard.releaseFallbackTradeUids(tradeOne);
      check(released == 1, "释放首笔交易应准确释放 1 个 UID");
      L076FallbackEscrowStateGuard.releaseFallbackTradeUids(tradeTwo);
    }
    check(
        !L076FallbackEscrowStateGuard.isFallbackItemUidReserved(sharedItemUid),
        "finally 释放后 UID 占用标记必须清空");
  }

  private static void verifyFinallyReleaseAllowsReuseAfterAbort() {
    String abortedTrade = "tr-l076-abort-1";
    String retryTrade = "tr-l076-retry-2";
    long itemUid = 76_000_002L;
    try {
      check(
          L076FallbackEscrowStateGuard.tryReserveFallbackItemUid(abortedTrade, itemUid),
          "中止前交易应成功占用 UID");
      simulateAbortedSettlement();
    } catch (IllegalStateException expected) {
      check("simulated_disconnect".equals(expected.getMessage()), "应捕获模拟断线异常");
    } finally {
      L076FallbackEscrowStateGuard.releaseFallbackTradeUids(abortedTrade);
    }

    try {
      check(
          L076FallbackEscrowStateGuard.tryReserveFallbackItemUid(retryTrade, itemUid),
          "异常中止并在 finally 释放后，同一物品应可被新交易正常再次占用");
    } finally {
      L076FallbackEscrowStateGuard.releaseFallbackTradeUids(retryTrade);
    }
  }

  private static void simulateAbortedSettlement() {
    throw new IllegalStateException("simulated_disconnect");
  }

  private static void verifyConcurrent16ThreadUidReservationRace() throws Exception {
    long contestedUid = 76_000_100L;
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
    CountDownLatch ready = new CountDownLatch(CONCURRENCY);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger successCount = new AtomicInteger(0);
    List<String> tradeIds = new ArrayList<>(CONCURRENCY);
    List<Future<?>> futures = new ArrayList<>(CONCURRENCY);

    try {
      for (int i = 0; i < CONCURRENCY; i++) {
        String tradeId = "tr-l076-race-uid-" + i;
        tradeIds.add(tradeId);
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  awaitLatch(start);
                  if (L076FallbackEscrowStateGuard.tryReserveFallbackItemUid(
                      tradeId, contestedUid)) {
                    successCount.incrementAndGet();
                  }
                }));
      }
      check(ready.await(5, TimeUnit.SECONDS), "16 个并发抢占线程未按时就绪");
      start.countDown();
      for (Future<?> future : futures) {
        future.get(5, TimeUnit.SECONDS);
      }
      check(
          successCount.get() == 1,
          "16 线程并发抢占同一 UID 时必须恰好只有 1 笔交易成功，实际=" + successCount.get());
    } finally {
      for (String tradeId : tradeIds) {
        L076FallbackEscrowStateGuard.releaseFallbackTradeUids(tradeId);
      }
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
    check(
        !L076FallbackEscrowStateGuard.isFallbackItemUidReserved(contestedUid),
        "压测结束后 UID 占用表必须无残留");
  }

  private static void verifyConcurrent16ThreadCasCharIndexConsistency() throws Exception {
    ConcurrentMap<Long, String> charToTrade = new ConcurrentHashMap<>();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
    try {
      for (int round = 0; round < 64; round++) {
        runSingleCasIndexRound(pool, charToTrade, round);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
    ConcurrentMap<Integer, String> intCharToTrade = new ConcurrentHashMap<>();
    intCharToTrade.put(2001, "tr-int-new");
    check(
        !L076FallbackEscrowStateGuard.safeRemoveCharIndex(intCharToTrade, 2001, "tr-int-old"),
        "Integer 键重载也不得误删重连新交易");
    check(
        L076FallbackEscrowStateGuard.safeRemoveCharIndex(intCharToTrade, 2001, "tr-int-new"),
        "Integer 键重载在 tradeId 匹配时应准确移除");
  }

  private static void runSingleCasIndexRound(
      ExecutorService pool, ConcurrentMap<Long, String> charToTrade, int round) throws Exception {
    long charId = 10_000L + round;
    String oldTradeId = "tr-old-" + round;
    String newTradeId = "tr-new-" + round;
    charToTrade.put(charId, newTradeId);
    CountDownLatch ready = new CountDownLatch(CONCURRENCY);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger staleRemoved = new AtomicInteger(0);
    List<Future<?>> futures = new ArrayList<>(CONCURRENCY);
    for (int t = 0; t < CONCURRENCY; t++) {
      boolean remover = (t % 2 == 0);
      futures.add(pool.submit(() -> runCasIndexWorker(
          ready, start, remover, charToTrade, charId, oldTradeId, newTradeId, staleRemoved)));
    }
    check(ready.await(5, TimeUnit.SECONDS), "16 个 CAS 索引线程未按时就绪");
    start.countDown();
    for (Future<?> future : futures) {
      future.get(5, TimeUnit.SECONDS);
    }
    check(staleRemoved.get() == 0, "旧交易断线清理绝不允许误删重连后的新交易映射");
    check(newTradeId.equals(charToTrade.get(charId)), "重连新交易索引映射必须保持完整");
    check(
        L076FallbackEscrowStateGuard.safeRemoveCharIndex(charToTrade, charId, newTradeId),
        "使用正确 expectedTradeId 执行 CAS 清理必须成功");
    check(!charToTrade.containsKey(charId), "CAS 清理成功后角色索引应移除");
  }

  private static void runCasIndexWorker(
      CountDownLatch ready,
      CountDownLatch start,
      boolean remover,
      ConcurrentMap<Long, String> charToTrade,
      long charId,
      String oldTradeId,
      String newTradeId,
      AtomicInteger staleRemoved) {
    ready.countDown();
    awaitLatch(start);
    if (!remover) {
      charToTrade.put(charId, newTradeId);
      return;
    }
    if (L076FallbackEscrowStateGuard.safeRemoveCharIndex(charToTrade, charId, oldTradeId)) {
      staleRemoved.incrementAndGet();
    }
  }

  private static void verifyTerminalStatusBlocksDelayedTradeDaoTracking() {
    check(
        L076FallbackEscrowStateGuard.isTerminalStatus("COMMITTED"),
        "COMMITTED 应识别为终态");
    check(
        L076FallbackEscrowStateGuard.isTerminalStatus("ROLLED_BACK"),
        "ROLLED_BACK 应识别为终态");
    check(
        !L076FallbackEscrowStateGuard.canTrackTradeDao("COMMITTED", true),
        "COMMITTED 终态禁止回填 TRADE_DAOS");
    check(
        !L076FallbackEscrowStateGuard.canTrackTradeDao("ROLLED_BACK", true),
        "ROLLED_BACK 终态禁止回填 TRADE_DAOS");
    check(
        !L076FallbackEscrowStateGuard.canTrackTradeDao("ESCROW", false),
        "已从活跃交易簿移除的交易禁止延迟回填 TRADE_DAOS");
    check(
        L076FallbackEscrowStateGuard.canTrackTradeDao("ESCROW", true),
        "活跃中的 ESCROW 交易允许追踪 TRADE_DAOS");
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
