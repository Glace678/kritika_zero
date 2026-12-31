// 【模块职责】32 线程并发压测与 SQLite 实库验证 L088_RankingConcurrencyGuard 节流唯一性与阶梯水位单调性。
// 【上游入口与下游输出】独立 main 入口；直接驱动 L088_RankingConcurrencyGuard 与临时 SQLite P12WaveStateDao 验证 Check 4/Check 8 闭环。
// 【线程模型与不变量】32 线程 CyclicBarrier 25 轮齐射每轮严格放行 1 路；乱序先领 5 档后领 3 档水位恒为 5。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L088_RankingConcurrencyGuard 后必须全量运行本测试确保零断言失败。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.redteam.guards.L088_RankingConcurrencyGuard;

public final class L088_PvpBettingRankingRaceTest {
  private static final int CONCURRENCY_THREADS = 32;
  private static final int THROTTLE_ROUNDS = 25;
  private static final long THROTTLE_WINDOW_MS = 1_000L;
  private static final String STAGE_ID = "ARENA_GRADED";

  private static int assertions = 0;

  private L088_PvpBettingRankingRaceTest() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    testThrottle32Threads25RoundsStrictSinglePass();
    testThrottleEdgeCases();
    testThrottleCapacityEvictionWithoutThunderingHerd();
    testMonotonicTierPureFunction();
    testMonotonicTierSqliteOutOfOrderAndConcurrent();
    System.out.println(
        "L088_PvpBettingRankingRaceTest PASSED (" + assertions + " assertions)");
  }

  private static void testThrottle32Threads25RoundsStrictSinglePass() throws Exception {
    L088_RankingConcurrencyGuard.resetDefaultThrottleForTest();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
    try {
      int characterId = 88001;
      long baseNowMs = 1_700_000_000_000L;
      for (int round = 0; round < THROTTLE_ROUNDS; round++) {
        long roundNowMs = baseNowMs + round * THROTTLE_WINDOW_MS;
        int passed = runBurstRound(pool, characterId, roundNowMs, THROTTLE_WINDOW_MS);
        check(
            passed == 1,
            "round " + round + " must allow strictly 1 of 32 threads, got " + passed);

        int midWindowPassed =
            runBurstRound(pool, characterId, roundNowMs + THROTTLE_WINDOW_MS - 1L, THROTTLE_WINDOW_MS);
        check(
            midWindowPassed == 0,
            "round " + round + " mid-window burst must allow 0, got " + midWindowPassed);
      }
    } finally {
      pool.shutdownNow();
      L088_RankingConcurrencyGuard.resetDefaultThrottleForTest();
    }
  }

  private static int runBurstRound(
      ExecutorService pool, int characterId, long nowMs, long windowMs) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY_THREADS);
    AtomicInteger passed = new AtomicInteger(0);
    List<Callable<Void>> tasks = new ArrayList<>(CONCURRENCY_THREADS);
    for (int t = 0; t < CONCURRENCY_THREADS; t++) {
      tasks.add(
          () -> {
            barrier.await();
            if (L088_RankingConcurrencyGuard.tryAcquireCombatReportSlot(
                characterId, nowMs, windowMs)) {
              passed.incrementAndGet();
            }
            return null;
          });
    }
    List<Future<Void>> futures = pool.invokeAll(tasks);
    for (Future<Void> future : futures) {
      future.get();
    }
    return passed.get();
  }

  private static void testThrottleEdgeCases() {
    L088_RankingConcurrencyGuard guard = new L088_RankingConcurrencyGuard(64);
    check(!guard.tryAcquireSlot(0, 10_000L, 1_000L), "characterId == 0 rejected");
    check(!guard.tryAcquireSlot(-5, 10_000L, 1_000L), "negative characterId rejected");

    check(guard.tryAcquireSlot(101, 10_000L, 0L), "windowMs == 0 allows first");
    check(guard.tryAcquireSlot(101, 10_000L, 0L), "windowMs == 0 allows repeated");
    check(guard.tryAcquireSlot(101, 10_000L, -500L), "windowMs < 0 allows repeated");

    check(guard.tryAcquireSlot(202, 50_000L, 1_000L), "first slot in window allowed");
    check(!guard.tryAcquireSlot(202, 50_500L, 1_000L), "within window rejected");
    check(!guard.tryAcquireSlot(202, 49_000L, 1_000L), "clock rollback rejected");
    check(!guard.tryAcquireSlot(202, 50_999L, 1_000L), "watermark preserved after rollback");
    check(guard.tryAcquireSlot(202, 51_000L, 1_000L), "exact window boundary allowed");

    check(guard.tryAcquireSlot(203, 50_500L, 1_000L), "distinct character not blocked");
  }

  private static void testThrottleCapacityEvictionWithoutThunderingHerd() {
    L088_RankingConcurrencyGuard guard = new L088_RankingConcurrencyGuard(8);
    for (int id = 1; id <= 6; id++) {
      check(guard.tryAcquireSlot(id, 1_000L, 1_000L), "seed expired char " + id);
    }
    check(guard.tryAcquireSlot(100, 1_900L, 1_000L), "seed active char 100");
    check(guard.tryAcquireSlot(101, 1_950L, 1_000L), "seed active char 101");
    check(guard.trackedCharacterCount() == 8, "cache at capacity before eviction");

    check(guard.tryAcquireSlot(200, 2_100L, 1_000L), "new char triggers expired eviction");
    check(guard.trackedCharacterCount() == 3, "only unexpired chars + new char remain");
    check(!guard.tryAcquireSlot(100, 2_100L, 1_000L), "active char 100 still throttled");
    check(!guard.tryAcquireSlot(101, 2_100L, 1_000L), "active char 101 still throttled");
  }

  private static void testMonotonicTierPureFunction() {
    check(L088_RankingConcurrencyGuard.computeMonotonicTier(0, 3) == 3, "first claim from 0");
    check(L088_RankingConcurrencyGuard.computeMonotonicTier(-1, 5) == 5, "first claim from -1");
    check(L088_RankingConcurrencyGuard.computeMonotonicTier(5, 3) == 5, "5 then 3 stays 5");
    check(L088_RankingConcurrencyGuard.computeMonotonicTier(5, 5) == 5, "5 then 5 stays 5");
    check(L088_RankingConcurrencyGuard.computeMonotonicTier(5, 7) == 7, "5 then 7 advances to 7");
    check(L088_RankingConcurrencyGuard.computeMonotonicTier(-2, -1) == 0, "negative clamped to 0");
  }

  private static void testMonotonicTierSqliteOutOfOrderAndConcurrent() throws Exception {
    Path tempDir = Files.createTempDirectory("l088-ranking-guard-test-");
    Path dbPath = tempDir.resolve("l088.db");
    try {
      Database db = new Database(dbPath.toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);

      int charId = 99001;
      int afterTier5 =
          L088_RankingConcurrencyGuard.upsertMonotonicGradedRewardTier(dao, charId, STAGE_ID, 5);
      check(afterTier5 == 5, "claim tier 5 sets watermark to 5");

      int afterTier3 =
          L088_RankingConcurrencyGuard.upsertMonotonicGradedRewardTier(dao, charId, STAGE_ID, 3);
      check(afterTier3 == 5, "out-of-order claim tier 3 keeps watermark at 5");

      int storedAfterOutOfOrder =
          dao.loadProgressionLevel(
              charId, L088_RankingConcurrencyGuard.GRADED_REWARD_LAST_TIER_KEY, 0);
      check(storedAfterOutOfOrder == 5, "SQLite stored watermark remains 5 after tier 3 claim");

      int afterTier7 =
          L088_RankingConcurrencyGuard.upsertMonotonicGradedRewardTier(dao, charId, STAGE_ID, 7);
      check(afterTier7 == 7, "claim tier 7 advances watermark to 7");

      verifyConcurrentScrambledTierWrites(dao, 99002);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyConcurrentScrambledTierWrites(P12WaveStateDao dao, int charId)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
    try {
      CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY_THREADS);
      int maxTier = 10;
      List<Callable<Integer>> tasks = new ArrayList<>(CONCURRENCY_THREADS);
      for (int i = 0; i < CONCURRENCY_THREADS; i++) {
        int tier = ((i * 7) % maxTier) + 1;
        tasks.add(
            () -> {
              barrier.await();
              return L088_RankingConcurrencyGuard.upsertMonotonicGradedRewardTier(
                  dao, charId, STAGE_ID, tier);
            });
      }
      List<Future<Integer>> futures = pool.invokeAll(tasks);
      for (Future<Integer> future : futures) {
        int returned = future.get();
        check(returned >= 1 && returned <= maxTier, "concurrent returned tier in [1, 10]");
      }
      int finalStored =
          dao.loadProgressionLevel(
              charId, L088_RankingConcurrencyGuard.GRADED_REWARD_LAST_TIER_KEY, 0);
      check(
          finalStored == maxTier,
          "32-thread scrambled tier writes converge to max tier " + maxTier + ", got " + finalStored);
    } finally {
      pool.shutdownNow();
    }
  }
}
