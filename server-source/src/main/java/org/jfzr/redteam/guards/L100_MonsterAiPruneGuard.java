// 【模块职责】提供零冲突死亡怪物 AI 收割胶囊，清理 MonsterAiScheduler.brains 中已死亡的残余条目。
// 【上游入口与下游输出】供解冻后的房间休眠退休与击杀回调调用；下游仅调用 MonsterAiScheduler 公开查询与 unregister API。
// 【线程模型与不变量】先在单怪锁内读取 isDead() 再释放锁调用 unregister，绝不与调度器 attackers 锁交叉嵌套；仅注销死亡且身份匹配的条目。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后须运行 L100_MonsterAiPruneGuard 自带单测与 LongRunHeapThreadFdLeakSoakTest 确认 0 残余与 <1ms 延迟。
package org.jfzr.redteam.guards;

import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;

/**
 * Zero-conflict dead-monster reaping guard for {@link MonsterAiScheduler}.
 * Removes terminal {@link MonsterAiBrain} entries so {@code brains} never grows unbounded
 * across long-running dungeon waves and inactive room retirements.
 */
public final class L100_MonsterAiPruneGuard {
  private static final int SELF_TEST_MONSTER_COUNT = 10_000;
  private static final long TICK_LATENCY_BUDGET_NS = 1_000_000L;

  private L100_MonsterAiPruneGuard() {}

  /**
   * Scans {@code scheduler.allBrains()} and unregisters every dead brain.
   *
   * @param scheduler target AI scheduler (null-safe)
   * @return number of dead brains unregistered in this pass
   */
  public static int pruneDeadBrains(MonsterAiScheduler scheduler) {
    if (scheduler == null) {
      return 0;
    }
    int pruned = 0;
    for (MonsterAiBrain brain : scheduler.allBrains()) {
      if (brain == null || !isBrainDead(brain)) {
        continue;
      }
      int serial = brain.serial();
      if (scheduler.brain(serial) != brain) {
        continue;
      }
      if (scheduler.unregister(serial) != null) {
        pruned++;
      }
    }
    return pruned;
  }

  /**
   * Verifies whether the registered brain for {@code serial} is dead and unregisters it immediately.
   *
   * @param scheduler target AI scheduler (null-safe)
   * @param serial monster serial identifier
   * @return {@code true} if a dead brain was unregistered, {@code false} otherwise
   */
  public static boolean unregisterIfDead(MonsterAiScheduler scheduler, int serial) {
    if (scheduler == null) {
      return false;
    }
    MonsterAiBrain brain = scheduler.brain(serial);
    if (brain == null || !isBrainDead(brain)) {
      return false;
    }
    return scheduler.unregister(serial) != null;
  }

  private static boolean isBrainDead(MonsterAiBrain brain) {
    synchronized (brain) {
      return brain.isDead();
    }
  }

  /**
   * Self-contained unit test verifying single-kill reaping, mixed-population pruning,
   * and 10,000-monster kill/prune latency compliance ({@code tickOnce < 1 ms}).
   */
  public static void runSelfTest() {
    verifySingleKillUnregisterIfDead();
    verifyMixedPopulationPrune();
    verifyTenThousandDeadBrainsPruneAndLatency();
  }

  private static void verifySingleKillUnregisterIfDead() {
    try (var scheduler = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(1, 50.0, 0.0, true), null, null)) {
      var mob = new MonsterAiBrain(101, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 300.0, 0L);
      scheduler.register(mob);
      require(!unregisterIfDead(scheduler, 101), "living monster must not be unregistered");
      require(scheduler.brain(101) == mob, "living monster must remain registered");
      scheduler.applyDamage(101, 500.0, 100L);
      require(mob.isDead(), "monster must be dead after lethal damage");
      require(unregisterIfDead(scheduler, 101), "dead monster must be unregistered");
      require(scheduler.brain(101) == null, "unregistered dead monster must be absent");
      require(!unregisterIfDead(scheduler, 101), "second unregisterIfDead must return false");
      require(!unregisterIfDead(null, 101), "null scheduler must return false");
    }
  }

  private static void verifyMixedPopulationPrune() {
    try (var scheduler = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(1, 50.0, 0.0, true), null, null)) {
      var survivor = new MonsterAiBrain(1, MonsterAiBrain.Tier.ELITE, 0.0, 0.0, 500.0, 0L);
      scheduler.register(survivor);
      for (int serial = 2; serial <= 101; serial++) {
        scheduler.register(new MonsterAiBrain(serial, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 100.0, 0L));
        scheduler.applyDamage(serial, 200.0, 50L);
      }
      int pruned = pruneDeadBrains(scheduler);
      require(pruned == 100, "expected 100 dead brains pruned, got " + pruned);
      require(scheduler.allBrains().size() == 1, "expected 1 surviving brain");
      require(scheduler.brain(1) == survivor, "surviving brain identity mismatch");
    }
  }

  private static void verifyTenThousandDeadBrainsPruneAndLatency() {
    try (var scheduler = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(1, 50.0, 0.0, true), null, null)) {
      // Warm up tickOnce path before latency measurement.
      scheduler.tickOnce(10L);
      for (int serial = 1; serial <= SELF_TEST_MONSTER_COUNT; serial++) {
        var tier = MonsterAiBrain.Tier.values()[serial % 3];
        scheduler.register(new MonsterAiBrain(serial, tier, 0.0, 0.0, 100.0, 20L));
        scheduler.applyDamage(serial, 250.0, 30L);
      }
      int pruned = pruneDeadBrains(scheduler);
      require(pruned == SELF_TEST_MONSTER_COUNT,
          "expected " + SELF_TEST_MONSTER_COUNT + " pruned, got " + pruned);
      require(scheduler.allBrains().isEmpty(),
          "allBrains() must be empty after pruning, remaining=" + scheduler.allBrains().size());

      long startNs = System.nanoTime();
      var events = scheduler.tickOnce(130L);
      long elapsedNs = System.nanoTime() - startNs;
      require(events.isEmpty(), "empty scheduler tickOnce must emit no events");
      require(elapsedNs < TICK_LATENCY_BUDGET_NS,
          String.format("tickOnce latency %.4f ms exceeded 1.0 ms budget", elapsedNs / 1_000_000.0));
      System.out.printf(
          "PASS L100_MonsterAiPruneGuard self-test: pruned=%d remaining=%d tickOnceMs=%.4f%n",
          pruned, scheduler.allBrains().size(), elapsedNs / 1_000_000.0);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L100_MonsterAiPruneGuard self-test failed: " + message);
    }
  }

  public static void main(String[] args) {
    runSelfTest();
  }
}
