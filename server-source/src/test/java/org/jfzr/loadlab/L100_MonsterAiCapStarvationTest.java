// 【模块职责】实弹复现 MonsterAiScheduler 512 上限死亡占槽拒服缺陷，并验证 L100 防饥饿胶囊与满载保护。
// 【上游入口与下游输出】独立 main 执行；覆盖基线复现、万轮/十万轮刷新、512 活体保护、并发幂等与 Boss AI 接管断言。
// 【线程模型与不变量】所有调度器与测试线程池均在 try-with-resources / finally 内关闭，退出零线程泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 MonsterAiScheduler 上限或 L100_MonsterAiCapStarvationGuard 后须重跑本套件。
package org.jfzr.loadlab;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.redteam.guards.L100_MonsterAiCapStarvationGuard;
import org.jfzr.redteam.guards.L100_MonsterAiCapStarvationGuard.SlotBudgetSnapshot;

/**
 * Live regression suite for {@link L100_MonsterAiCapStarvationGuard}.
 * Reproduces baseline cap starvation at {@code DEFAULT_MAX_ACTORS = 512} and
 * verifies guarded zero-rejection kill/respawn cycles, living-cap protection,
 * and concurrent eviction safety.
 */
public final class L100_MonsterAiCapStarvationTest {
  private static final int DEFAULT_CAP = MonsterAiScheduler.DEFAULT_MAX_ACTORS;
  private static final int TEN_THOUSAND_ROUNDS = 10_000;
  private static final int HUNDRED_THOUSAND_ROUNDS = 100_000;
  private static final int TEST_ROOM_ID = 1001;

  private L100_MonsterAiCapStarvationTest() {}

  public static void main(String[] args) throws Exception {
    verifyBaselineCapStarvation();
    verifyGuardedTenThousandRounds();
    verifyGuardedHundredThousandRoundSoak();
    verifyLivingFullCapacityProtection();
    verifyConcurrentEvictionAndTickSafety();
    verifyNullAndIdempotentBoundaries();
    System.out.println("PASS L100_MonsterAiCapStarvationTest: all 6 verification suites passed");
  }

  private static void verifyBaselineCapStarvation() {
    try (MonsterAiScheduler scheduler = newTestScheduler()) {
      int accepted = 0;
      for (int serial = 1; serial <= DEFAULT_CAP; serial++) {
        MonsterAiBrain mob = newMob(serial, MonsterAiBrain.Tier.NORMAL, 0L);
        if (scheduler.register(mob)) {
          accepted++;
        }
        scheduler.applyDamage(serial, Integer.MAX_VALUE, 100L);
      }
      SlotBudgetSnapshot budget = L100_MonsterAiCapStarvationGuard.inspectSlotBudget(scheduler);
      require(accepted == DEFAULT_CAP, "expected 512 baseline accepted, got " + accepted);
      require(budget.maxActors() == DEFAULT_CAP, "expected maxActors=512, got " + budget.maxActors());
      require(budget.deadBrains() == DEFAULT_CAP, "expected deadBrains=512, got " + budget.deadBrains());
      require(budget.livingBrains() == 0, "expected livingBrains=0, got " + budget.livingBrains());
      require(budget.availableSlots() == 0, "expected availableSlots=0, got " + budget.availableSlots());

      MonsterAiBrain freshBoss = newMob(DEFAULT_CAP + 1, MonsterAiBrain.Tier.BOSS, 200L);
      boolean bossAccepted = scheduler.register(freshBoss);
      require(!bossAccepted, "baseline bare register must reject 513th fresh Boss");
      require(scheduler.brain(freshBoss.serial()) == null, "rejected Boss must not be in scheduler");
      require(scheduler.tickOnce(300L).isEmpty(), "starved baseline room must emit 0 AI events");

      System.out.printf(
          "PASS baseline starvation repro: maxActors=%d accepted=%d deadBrains=%d livingBrains=%d freshBossAccepted=%s%n",
          budget.maxActors(), accepted, budget.deadBrains(), budget.livingBrains(), bossAccepted);
    }
  }

  private static void verifyGuardedTenThousandRounds() {
    try (MonsterAiScheduler scheduler = newTestScheduler()) {
      int rejected = 0;
      long clockMs = 100L;
      for (int serial = 1; serial <= TEN_THOUSAND_ROUNDS; serial++) {
        MonsterAiBrain.Tier tier = MonsterAiBrain.Tier.values()[serial % 3];
        MonsterAiBrain mob = newMob(serial, tier, clockMs);
        if (!L100_MonsterAiCapStarvationGuard.registerWithDeadEviction(scheduler, mob)) {
          rejected++;
        }
        scheduler.applyDamage(serial, Integer.MAX_VALUE, clockMs + 10L);
        clockMs += 20L;
      }
      require(rejected == 0, "guarded 10k rounds must have rejected=0, got " + rejected);

      L100_MonsterAiCapStarvationGuard.pruneDeadAndRetireRoom(scheduler, TEST_ROOM_ID);
      SlotBudgetSnapshot afterPrune = L100_MonsterAiCapStarvationGuard.inspectSlotBudget(scheduler);
      require(afterPrune.deadBrains() == 0, "expected deadBrains=0, got " + afterPrune.deadBrains());
      require(afterPrune.totalBrains() == 0, "expected totalBrains=0, got " + afterPrune.totalBrains());
      require(afterPrune.availableSlots() == DEFAULT_CAP, "expected availableSlots=512");

      int bossSerial = TEN_THOUSAND_ROUNDS + 1;
      MonsterAiBrain freshBoss = newMob(bossSerial, MonsterAiBrain.Tier.BOSS, clockMs);
      boolean bossAccepted =
          L100_MonsterAiCapStarvationGuard.registerWithDeadEviction(scheduler, freshBoss);
      require(bossAccepted, "fresh Boss must be accepted after 10k guarded rounds");
      require(scheduler.brain(bossSerial) == freshBoss, "fresh Boss must be registered in scheduler");

      List<MonsterAiBrain.AiEvent> events = scheduler.tickOnce(clockMs + 100L);
      require(hasEventForSerial(events, bossSerial),
          "fresh Boss must take over AI tick and emit transition event");

      System.out.printf(
          "PASS guarded 10k rounds: rounds=%d rejected=%d deadBrains=%d bossAccepted=%s bossEvents=%d%n",
          TEN_THOUSAND_ROUNDS, rejected, afterPrune.deadBrains(), bossAccepted, events.size());
    }
  }

  private static void verifyGuardedHundredThousandRoundSoak() {
    long startNs = System.nanoTime();
    try (MonsterAiScheduler scheduler = newTestScheduler()) {
      int rejected = 0;
      long clockMs = 100L;
      for (int serial = 1; serial <= HUNDRED_THOUSAND_ROUNDS; serial++) {
        MonsterAiBrain mob = newMob(serial, MonsterAiBrain.Tier.NORMAL, clockMs);
        if (!L100_MonsterAiCapStarvationGuard.registerWithDeadEviction(scheduler, mob)) {
          rejected++;
        }
        scheduler.applyDamage(serial, Integer.MAX_VALUE, clockMs + 5L);
        clockMs += 10L;
      }
      L100_MonsterAiCapStarvationGuard.pruneDeadAndRetireRoom(scheduler, TEST_ROOM_ID);
      SlotBudgetSnapshot budget = L100_MonsterAiCapStarvationGuard.inspectSlotBudget(scheduler);
      require(rejected == 0, "guarded 100k soak must have rejected=0, got " + rejected);
      require(budget.deadBrains() == 0, "expected deadBrains=0 after 100k soak, got " + budget.deadBrains());
      require(budget.availableSlots() == DEFAULT_CAP, "expected availableSlots=512 after 100k soak");

      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
      System.out.printf(
          "PASS guarded 100k soak: rounds=%d rejected=%d deadBrains=%d availableSlots=%d elapsedMs=%d%n",
          HUNDRED_THOUSAND_ROUNDS, rejected, budget.deadBrains(), budget.availableSlots(), elapsedMs);
    }
  }

  private static void verifyLivingFullCapacityProtection() {
    try (MonsterAiScheduler scheduler = newTestScheduler()) {
      for (int serial = 1; serial <= DEFAULT_CAP; serial++) {
        MonsterAiBrain living = newMob(serial, MonsterAiBrain.Tier.NORMAL, 0L);
        boolean ok = L100_MonsterAiCapStarvationGuard.registerWithDeadEviction(scheduler, living);
        require(ok, "living mob " + serial + " must be accepted below cap");
      }
      MonsterAiBrain overflowBoss = newMob(DEFAULT_CAP + 1, MonsterAiBrain.Tier.BOSS, 100L);
      boolean accepted =
          L100_MonsterAiCapStarvationGuard.registerWithDeadEviction(scheduler, overflowBoss);
      require(!accepted, "must reject 513th monster when all 512 slots hold living monsters");

      int pruned = L100_MonsterAiCapStarvationGuard.pruneDeadAndRetireRoom(scheduler, TEST_ROOM_ID);
      require(pruned == 0, "pruneDeadAndRetireRoom must not evict any living monster, got " + pruned);

      SlotBudgetSnapshot budget = L100_MonsterAiCapStarvationGuard.inspectSlotBudget(scheduler);
      require(budget.livingBrains() == DEFAULT_CAP, "all 512 living monsters must remain registered");
      require(budget.deadBrains() == 0, "deadBrains must be 0");
      require(budget.availableSlots() == 0, "availableSlots must be 0");
      require(budget.reclaimableSlots() == 0, "reclaimableSlots must be 0");

      System.out.printf(
          "PASS living cap protection: livingBrains=%d deadBrains=%d overflowAccepted=%s pruned=%d%n",
          budget.livingBrains(), budget.deadBrains(), accepted, pruned);
    }
  }

  private static void verifyConcurrentEvictionAndTickSafety() throws Exception {
    int workerCount = 4;
    int perWorkerRounds = 600;
    try (MonsterAiScheduler scheduler = newTestScheduler()) {
      ExecutorService pool = Executors.newFixedThreadPool(workerCount + 2);
      CountDownLatch startGate = new CountDownLatch(1);
      CountDownLatch doneGate = new CountDownLatch(workerCount + 2);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicInteger serialSeq = new AtomicInteger(1);
      try {
        for (int worker = 0; worker < workerCount; worker++) {
          pool.execute(() -> runSpawnKillWorker(
              scheduler, serialSeq, perWorkerRounds, startGate, doneGate, failure));
        }
        pool.execute(() -> runTickerWorker(scheduler, startGate, doneGate, failure));
        pool.execute(() -> runPrunerWorker(scheduler, startGate, doneGate, failure));

        startGate.countDown();
        require(doneGate.await(15L, TimeUnit.SECONDS), "concurrent workers timed out");
      } finally {
        pool.shutdownNow();
        pool.awaitTermination(5L, TimeUnit.SECONDS);
      }
      if (failure.get() != null) {
        throw new AssertionError("Concurrent eviction/tick worker failed", failure.get());
      }
      L100_MonsterAiCapStarvationGuard.pruneDeadAndRetireRoom(scheduler, TEST_ROOM_ID);
      SlotBudgetSnapshot budget = L100_MonsterAiCapStarvationGuard.inspectSlotBudget(scheduler);
      require(budget.deadBrains() == 0, "expected deadBrains=0 after concurrent soak, got " + budget.deadBrains());
      System.out.printf(
          "PASS concurrent safety: totalSpawned=%d remainingLiving=%d deadBrains=%d%n",
          serialSeq.get() - 1, budget.livingBrains(), budget.deadBrains());
    }
  }

  private static void runSpawnKillWorker(
      MonsterAiScheduler scheduler,
      AtomicInteger serialSeq,
      int rounds,
      CountDownLatch startGate,
      CountDownLatch doneGate,
      AtomicReference<Throwable> failure) {
    try {
      startGate.await();
      for (int i = 0; i < rounds; i++) {
        int serial = serialSeq.getAndIncrement();
        long nowMs = serial * 10L;
        MonsterAiBrain mob = newMob(serial, MonsterAiBrain.Tier.NORMAL, nowMs);
        L100_MonsterAiCapStarvationGuard.registerWithDeadEviction(scheduler, mob);
        scheduler.applyDamage(serial, Integer.MAX_VALUE, nowMs + 5L);
      }
    } catch (Throwable error) {
      failure.compareAndSet(null, error);
    } finally {
      doneGate.countDown();
    }
  }

  private static void runTickerWorker(
      MonsterAiScheduler scheduler,
      CountDownLatch startGate,
      CountDownLatch doneGate,
      AtomicReference<Throwable> failure) {
    try {
      startGate.await();
      for (int i = 1; i <= 300; i++) {
        scheduler.tickOnce(i * 50L);
        Thread.yield();
      }
    } catch (Throwable error) {
      failure.compareAndSet(null, error);
    } finally {
      doneGate.countDown();
    }
  }

  private static void runPrunerWorker(
      MonsterAiScheduler scheduler,
      CountDownLatch startGate,
      CountDownLatch doneGate,
      AtomicReference<Throwable> failure) {
    try {
      startGate.await();
      for (int i = 0; i < 300; i++) {
        L100_MonsterAiCapStarvationGuard.pruneDeadAndRetireRoom(scheduler, TEST_ROOM_ID);
        L100_MonsterAiCapStarvationGuard.inspectSlotBudget(scheduler);
        Thread.yield();
      }
    } catch (Throwable error) {
      failure.compareAndSet(null, error);
    } finally {
      doneGate.countDown();
    }
  }

  private static void verifyNullAndIdempotentBoundaries() {
    MonsterAiBrain mob = newMob(999, MonsterAiBrain.Tier.NORMAL, 0L);
    require(!L100_MonsterAiCapStarvationGuard.registerWithDeadEviction(null, mob),
        "null scheduler must return false");
    require(L100_MonsterAiCapStarvationGuard.pruneDeadAndRetireRoom(null, TEST_ROOM_ID) == 0,
        "null scheduler prune must return 0");
    require(L100_MonsterAiCapStarvationGuard.inspectSlotBudget(null).equals(SlotBudgetSnapshot.EMPTY),
        "null scheduler snapshot must be EMPTY");

    try (MonsterAiScheduler scheduler = newTestScheduler()) {
      require(!L100_MonsterAiCapStarvationGuard.registerWithDeadEviction(scheduler, null),
          "null brain must return false");
      require(L100_MonsterAiCapStarvationGuard.pruneDeadAndRetireRoom(scheduler, TEST_ROOM_ID) == 0,
          "empty scheduler prune must return 0");
      require(L100_MonsterAiCapStarvationGuard.pruneDeadAndRetireRoom(scheduler, TEST_ROOM_ID) == 0,
          "repeated empty scheduler prune must be idempotent");
    }
  }

  private static MonsterAiScheduler newTestScheduler() {
    return new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(1, 50.0, 0.0, true), null, null);
  }

  private static MonsterAiBrain newMob(int serial, MonsterAiBrain.Tier tier, long nowMs) {
    return new MonsterAiBrain(serial, tier, 0.0, 0.0, 100.0, nowMs);
  }

  private static boolean hasEventForSerial(List<MonsterAiBrain.AiEvent> events, int serial) {
    for (MonsterAiBrain.AiEvent event : events) {
      if (event.serial() == serial) {
        return true;
      }
    }
    return false;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L100_MonsterAiCapStarvationTest failed: " + message);
    }
  }
}
