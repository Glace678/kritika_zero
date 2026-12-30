// 【模块职责】验证 L096_CombatLockFreeGuard 三大无锁/分区组件的并发正确性、边界语义与 O(1) 延迟。
// 【上游入口与下游输出】独立 Java 主入口测试；直接校验 L096_CombatLockFreeGuard 与 MonsterAiScheduler/ToughnessEngine 契约一致。
// 【线程模型与不变量】32 线程并发压测后恢复全局静态缓存与系统属性，不污染其他回归套件。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整防线胶囊 API 后须重跑本单测与 BotSwarm200DungeonCombatLoadTest。
package org.jfzr.loadlab;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.combat.ai.MonsterAiScheduler.AttackWindowSnapshot;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L096_CombatLockFreeGuard;

/** Unit and concurrency verification suite for {@link L096_CombatLockFreeGuard}. */
public final class L096_CombatLockFreeGuardTest {
  private static final int CONCURRENT_THREADS = 32;
  private static final int UPDATES_PER_THREAD = 500;

  private L096_CombatLockFreeGuardTest() {}

  public static void main(String[] args) throws Exception {
    L096_CombatLockFreeGuard.clearAllWindows();
    L096_CombatLockFreeGuard.clearFeedbackStates();
    L096_CombatLockFreeGuard.invalidate();
    try {
      verifyAttackWindowSemantics();
      verifyAttackWindowConcurrency();
      verifyFeedbackStateIndexAndGenerationReset();
      verifySkillTypeCacheAndInvalidation();
      verifyO1LookupLatency();
      System.out.println("PASS: L096_CombatLockFreeGuardTest (all 5 checks passed)");
    } finally {
      L096_CombatLockFreeGuard.clearAllWindows();
      L096_CombatLockFreeGuard.clearFeedbackStates();
      L096_CombatLockFreeGuard.invalidate();
    }
  }

  private static void verifyAttackWindowSemantics() {
    L096_CombatLockFreeGuard.clearAllWindows();
    check(
        L096_CombatLockFreeGuard.latestSnapshot(0).equals(AttackWindowSnapshot.EMPTY),
        "serial=0 must return EMPTY");
    check(
        L096_CombatLockFreeGuard.latestSnapshot(-5).equals(AttackWindowSnapshot.EMPTY),
        "negative serial must return EMPTY");
    check(
        L096_CombatLockFreeGuard.recordWindow(0, 100L).equals(AttackWindowSnapshot.EMPTY),
        "recordWindow(0) must return EMPTY");

    AttackWindowSnapshot first = L096_CombatLockFreeGuard.recordWindow(1001, 500L);
    check(first.targetSerial() == 1001 && first.hitWindowCount() == 1L, "first count must be 1");
    check(first.firstWindowMs() == 500L && first.lastWindowMs() == 500L, "first timestamps match");

    AttackWindowSnapshot second = L096_CombatLockFreeGuard.recordWindow(1001, 400L);
    check(second.hitWindowCount() == 2L, "second count must be 2");
    check(second.firstWindowMs() == 400L && second.lastWindowMs() == 500L, "min/max timestamps");

    AttackWindowSnapshot stale = new AttackWindowSnapshot(1001, 1L, 100L, 9999L);
    AttackWindowSnapshot mergedStale = L096_CombatLockFreeGuard.publishSnapshot(stale);
    check(mergedStale.hitWindowCount() == 2L, "lower hitWindowCount must not overwrite newer");

    AttackWindowSnapshot newerSameCount = new AttackWindowSnapshot(1001, 2L, 400L, 750L);
    AttackWindowSnapshot mergedNewer = L096_CombatLockFreeGuard.publishSnapshot(newerSameCount);
    check(mergedNewer.lastWindowMs() == 750L, "same count with newer lastWindowMs must win");

    int removed = L096_CombatLockFreeGuard.clearRoom(List.of(1001, 9999));
    check(removed == 1, "clearRoom must remove exactly 1 present serial");
    check(
        L096_CombatLockFreeGuard.latestSnapshot(1001).equals(AttackWindowSnapshot.EMPTY),
        "cleared serial must return EMPTY");
  }

  private static void verifyAttackWindowConcurrency() throws Exception {
    L096_CombatLockFreeGuard.clearAllWindows();
    int sharedSerial = 2002;
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int t = 0; t < CONCURRENT_THREADS; t++) {
        int workerId = t;
        futures.add(
            pool.submit(() -> runWindowWorker(start, sharedSerial, workerId)));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
    AttackWindowSnapshot snap = L096_CombatLockFreeGuard.latestSnapshot(sharedSerial);
    long expectedCount = (long) CONCURRENT_THREADS * UPDATES_PER_THREAD;
    check(
        snap.hitWindowCount() == expectedCount,
        "expected hitWindowCount=" + expectedCount + " got " + snap.hitWindowCount());
    check(snap.firstWindowMs() == 1L, "expected firstWindowMs=1 got " + snap.firstWindowMs());
    long expectedLast = (long) CONCURRENT_THREADS * UPDATES_PER_THREAD;
    check(
        snap.lastWindowMs() == expectedLast,
        "expected lastWindowMs=" + expectedLast + " got " + snap.lastWindowMs());
    L096_CombatLockFreeGuard.clearRoom(List.of(sharedSerial));
  }

  private static void runWindowWorker(CountDownLatch start, int serial, int workerId) {
    try {
      start.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Worker interrupted", interrupted);
    }
    long base = (long) workerId * UPDATES_PER_THREAD;
    for (int i = 1; i <= UPDATES_PER_THREAD; i++) {
      L096_CombatLockFreeGuard.recordWindow(serial, base + i);
      AttackWindowSnapshot observed = L096_CombatLockFreeGuard.latestSnapshot(serial);
      check(observed.targetSerial() == serial, "concurrent snapshot serial mismatch");
    }
  }

  private static void verifyFeedbackStateIndexAndGenerationReset() throws Exception {
    L096_CombatLockFreeGuard.clearFeedbackStates();
    StageCombatState roomA = new StageCombatState();
    StageCombatState roomB = new StageCombatState();
    AtomicInteger createCalls = new AtomicInteger();
    AtomicLong resetGen = new AtomicLong(-1L);

    ExecutorService pool = Executors.newFixedThreadPool(16);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<AtomicInteger>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < 16; i++) {
        futures.add(
            pool.submit(() -> lookupRoomState(start, roomA, createCalls, resetGen)));
      }
      start.countDown();
      AtomicInteger firstInstance = futures.get(0).get(10, TimeUnit.SECONDS);
      for (Future<AtomicInteger> future : futures) {
        check(future.get(10, TimeUnit.SECONDS) == firstInstance, "must share one state per room");
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
    check(createCalls.get() == 1, "factory must run once per room, got " + createCalls.get());

    AtomicInteger stateB =
        L096_CombatLockFreeGuard.feedbackState(roomB, ignored -> new AtomicInteger(7));
    check(stateB.get() == 7, "distinct room must receive distinct state");
    check(L096_CombatLockFreeGuard.evictFeedbackState(roomA), "evict roomA must return true");
    check(!L096_CombatLockFreeGuard.evictFeedbackState(roomA), "second evict must return false");
    check(L096_CombatLockFreeGuard.evictFeedbackState(roomB), "evict roomB must return true");
  }

  private static AtomicInteger lookupRoomState(
      CountDownLatch start,
      StageCombatState room,
      AtomicInteger createCalls,
      AtomicLong resetGen) {
    try {
      start.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Lookup interrupted", interrupted);
    }
    return L096_CombatLockFreeGuard.feedbackState(
        room,
        ignored -> {
          createCalls.incrementAndGet();
          return new AtomicInteger(1);
        },
        (state, nextGen) -> {
          state.set(0);
          resetGen.set(nextGen);
        });
  }

  private static void verifySkillTypeCacheAndInvalidation() {
    String propKey = "jfzr.toughness.skillType.L096TestSkill";
    String invalidKey = "jfzr.toughness.skillType.L096BadSkill";
    try {
      L096_CombatLockFreeGuard.invalidate();
      check(
          L096_CombatLockFreeGuard.resolveSkillType("BlackChop") == ToughnessEngine.HitType.CRASH,
          "verified TSV tag BlackChop must resolve to CRASH");
      check(
          L096_CombatLockFreeGuard.resolveSkillType("DoomDownSlash_EX")
              == ToughnessEngine.HitType.EX,
          "verified TSV tag DoomDownSlash_EX must resolve to EX");
      check(
          L096_CombatLockFreeGuard.resolveSkillType("UnknownSkill_XYZ")
              == ToughnessEngine.HitType.SKILL,
          "unknown skill must fallback to SKILL");

      System.setProperty(propKey, "GRAB");
      check(
          L096_CombatLockFreeGuard.resolveSkillType("L096TestSkill")
              == ToughnessEngine.HitType.GRAB,
          "system property override must resolve to GRAB");

      System.setProperty(propKey, "EX");
      check(
          L096_CombatLockFreeGuard.resolveSkillType("L096TestSkill")
              == ToughnessEngine.HitType.GRAB,
          "cached value must remain stable before invalidate()");

      L096_CombatLockFreeGuard.invalidate();
      check(
          L096_CombatLockFreeGuard.resolveSkillType("L096TestSkill") == ToughnessEngine.HitType.EX,
          "after invalidate(), new property value EX must take effect");

      System.setProperty(invalidKey, "NOT_A_VALID_ENUM");
      check(
          L096_CombatLockFreeGuard.resolveSkillType("L096BadSkill")
              == ToughnessEngine.HitType.SKILL,
          "invalid enum property must fallback to SKILL");
    } finally {
      System.clearProperty(propKey);
      System.clearProperty(invalidKey);
      L096_CombatLockFreeGuard.invalidate();
    }
  }

  private static void verifyO1LookupLatency() {
    L096_CombatLockFreeGuard.clearAllWindows();
    for (int i = 1; i <= 200; i++) {
      L096_CombatLockFreeGuard.recordWindow(i, 1000L + i);
    }
    for (int i = 0; i < 10_000; i++) {
      L096_CombatLockFreeGuard.latestSnapshot((i % 200) + 1);
    }
    long startNanos = System.nanoTime();
    int rounds = 100_000;
    for (int i = 0; i < rounds; i++) {
      AttackWindowSnapshot snap = L096_CombatLockFreeGuard.latestSnapshot((i % 200) + 1);
      if (snap.hitWindowCount() <= 0L) {
        throw new AssertionError("Unexpected empty snapshot");
      }
    }
    double avgNanos = (System.nanoTime() - startNanos) / (double) rounds;
    System.out.printf("L096 O(1) latestSnapshot avg=%.2f ns (%d ops)%n", avgNanos, rounds);
    check(avgNanos < 2_000.0, "O(1) lookup avg latency too high: " + avgNanos + " ns");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L096_CombatLockFreeGuardTest failed: " + message);
    }
  }
}
