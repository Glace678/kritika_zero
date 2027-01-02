// 【模块职责】回归验证 MonsterAiScheduler 启动前注册超前时间戳时的时钟重基准与运行中/手动步进语义。
// 【上游入口与下游输出】直接驱动 MonsterAiBrain 与 MonsterAiScheduler，复现并验收 Probe 2 启动前站桩冻结问题。
// 【线程模型与不变量】每个用例使用 try-with-resources 关闭调度器守护线程，不读写数据库或外部文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 MonsterAiScheduler.register 或时钟归一化逻辑后须重跑本测试与 PhaseCCombatAiRegression。
package org.jfzr.combat.ai;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class MonsterAiSchedulerPreStartClockRebaseTest {
  private static final long WALL_CLOCK_EPOCH_MS = 1_750_000_000_000L;
  private static int assertions;

  private static void check(boolean ok, String label) {
    assertions++;
    if (!ok) {
      throw new AssertionError("MonsterAiSchedulerPreStartClockRebaseTest failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyPreStartForwardSkewReachesTelegraph(0L, "control@0ms");
    verifyPreStartForwardSkewReachesTelegraph(50_000L, "probe2@50000ms");
    verifyPreStartForwardSkewReachesTelegraph(60_000L, "boundary@60000ms");
    verifyMultipleStaggeredPreStartBrainsAdvanceTogether();
    verifyPreStartRegistrationRespectsPriorTickFloor();
    verifyRunningRegistrationPreservesOlderAndRebasesFuture();
    verifyManualExternalTickSteppingUnaffected();
    System.out.println(
        "PASS MonsterAiSchedulerPreStartClockRebaseTest (" + assertions + " assertions)");
  }

  private static void verifyPreStartForwardSkewReachesTelegraph(long createdAtMs, String label)
      throws Exception {
    var target = new MonsterAiScheduler.TargetSnapshot(1, 100.0, 0.0, true);
    var reachedTelegraph = new CountDownLatch(1);
    var eventCount = new AtomicInteger();
    try (var scheduler = new MonsterAiScheduler(
        20L,
        1,
        () -> target,
        event -> {
          eventCount.incrementAndGet();
          if (event.serial() == 1001 && event.toState() == MonsterAiBrain.State.TELEGRAPH) {
            reachedTelegraph.countDown();
          }
        },
        null)) {
      var brain = new MonsterAiBrain(1001, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 500.0, createdAtMs);
      scheduler.register(brain);
      check(brain.stateEnteredMs() == 0L,
          label + " rebased to floor 0L before start (got=" + brain.stateEnteredMs() + ")");
      scheduler.start();
      check(reachedTelegraph.await(1500L, TimeUnit.MILLISECONDS),
          label + " reached TELEGRAPH after start() (state=" + brain.state()
              + ", events=" + eventCount.get() + ")");
      check(eventCount.get() > 0 && brain.state() != MonsterAiBrain.State.IDLE,
          label + " left IDLE and produced events=" + eventCount.get());
    }
  }

  private static void verifyMultipleStaggeredPreStartBrainsAdvanceTogether() throws Exception {
    var target = new MonsterAiScheduler.TargetSnapshot(2, 100.0, 0.0, true);
    long[] createdTimestamps = {0L, 50_000L, 60_000L, WALL_CLOCK_EPOCH_MS};
    var allTelegraphed = new CountDownLatch(createdTimestamps.length);
    var seen = java.util.concurrent.ConcurrentHashMap.<Integer>newKeySet();
    var eventsBySerial = new java.util.concurrent.ConcurrentHashMap<Integer, AtomicInteger>();
    try (var scheduler = new MonsterAiScheduler(
        20L,
        1,
        () -> target,
        event -> {
          eventsBySerial.computeIfAbsent(event.serial(), ignored -> new AtomicInteger())
              .incrementAndGet();
          if (event.toState() == MonsterAiBrain.State.TELEGRAPH && seen.add(event.serial())) {
            allTelegraphed.countDown();
          }
        },
        null)) {
      for (int i = 0; i < createdTimestamps.length; i++) {
        int serial = 2001 + i;
        var brain = new MonsterAiBrain(
            serial, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 500.0, createdTimestamps[i]);
        scheduler.register(brain);
        check(brain.stateEnteredMs() == 0L,
            "staggered brain " + serial + " rebased to 0L (got=" + brain.stateEnteredMs() + ")");
      }
      scheduler.start();
      check(allTelegraphed.await(2000L, TimeUnit.MILLISECONDS),
          "all staggered pre-start brains reached TELEGRAPH (reached=" + seen.size() + ")");
      for (int i = 0; i < createdTimestamps.length; i++) {
        int serial = 2001 + i;
        int count = eventsBySerial.getOrDefault(serial, new AtomicInteger()).get();
        check(count > 0, "staggered brain " + serial + " emitted events > 0 (got=" + count + ")");
      }
    }
  }

  private static void verifyPreStartRegistrationRespectsPriorTickFloor() throws Exception {
    var target = new AtomicReference<>(MonsterAiScheduler.TargetSnapshot.NONE);
    var lateTelegraph = new CountDownLatch(1);
    try (var scheduler = new MonsterAiScheduler(
        20L,
        1,
        target::get,
        event -> {
          if (event.serial() == 3002 && event.toState() == MonsterAiBrain.State.TELEGRAPH) {
            lateTelegraph.countDown();
          }
        },
        null)) {
      var seed = new MonsterAiBrain(3001, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 500.0, 0L);
      scheduler.register(seed);
      scheduler.tickOnce(50_000L);

      var futureBrain =
          new MonsterAiBrain(3002, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 500.0, 60_000L);
      var olderBrain =
          new MonsterAiBrain(3003, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 500.0, 30_000L);
      scheduler.register(futureBrain);
      scheduler.register(olderBrain);
      check(futureBrain.stateEnteredMs() == 50_000L,
          "future pre-start brain clamped to monotonic floor 50_000L (got="
              + futureBrain.stateEnteredMs() + ")");
      check(olderBrain.stateEnteredMs() == 30_000L,
          "older pre-start brain below floor preserved (got=" + olderBrain.stateEnteredMs() + ")");

      target.set(new MonsterAiScheduler.TargetSnapshot(3, 100.0, 0.0, true));
      scheduler.start();
      check(lateTelegraph.await(1500L, TimeUnit.MILLISECONDS),
          "brain clamped to prior floor reached TELEGRAPH after start()");
    }
  }

  private static void verifyRunningRegistrationPreservesOlderAndRebasesFuture() throws Exception {
    var target = new MonsterAiScheduler.TargetSnapshot(4, 100.0, 0.0, true);
    var futureTelegraph = new CountDownLatch(1);
    try (var scheduler = new MonsterAiScheduler(
        20L,
        1,
        () -> target,
        event -> {
          if (event.serial() == 4002 && event.toState() == MonsterAiBrain.State.TELEGRAPH) {
            futureTelegraph.countDown();
          }
        },
        null)) {
      scheduler.start();
      Thread.sleep(30L);
      var older = new MonsterAiBrain(4001, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 500.0, 0L);
      scheduler.register(older);
      check(older.stateEnteredMs() == 0L,
          "running registration preserves older enteredMs <= scheduledNowMs");

      var future = new MonsterAiBrain(4002, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 500.0, 50_000L);
      scheduler.register(future);
      check(future.stateEnteredMs() < 50_000L,
          "running registration rebases future enteredMs > scheduledNowMs (got="
              + future.stateEnteredMs() + ")");
      check(futureTelegraph.await(1500L, TimeUnit.MILLISECONDS),
          "running future-registered brain reaches TELEGRAPH promptly");
    }
  }

  private static void verifyManualExternalTickSteppingUnaffected() {
    var target = new MonsterAiScheduler.TargetSnapshot(5, 100.0, 0.0, true);
    try (var scheduler = new MonsterAiScheduler(() -> target, null, null)) {
      var brain = new MonsterAiBrain(5001, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 500.0, 0L);
      scheduler.register(brain);
      List<MonsterAiBrain.AiEvent> aggro = scheduler.tickOnce(1_000L);
      check(aggro.size() == 1 && brain.state() == MonsterAiBrain.State.AGGRO
          && aggro.getFirst().timestampMs() == 1_000L,
          "manual tickOnce(1000) enters AGGRO at 1000ms");
      List<MonsterAiBrain.AiEvent> approach = scheduler.tickOnce(2_000L);
      check(approach.size() == 1 && brain.state() == MonsterAiBrain.State.APPROACH
          && approach.getFirst().timestampMs() == 2_000L,
          "manual tickOnce(2000) enters APPROACH at 2000ms");
      List<MonsterAiBrain.AiEvent> telegraph = scheduler.tickOnce(2_100L);
      check(telegraph.size() == 1 && brain.state() == MonsterAiBrain.State.TELEGRAPH
          && telegraph.getFirst().timestampMs() == 2_100L,
          "manual tickOnce(2100) enters TELEGRAPH at 2100ms");
    }
  }
}
