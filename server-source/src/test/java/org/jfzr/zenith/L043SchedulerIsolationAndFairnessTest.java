// 【模块职责】验证 MonsterAiScheduler 单怪异常隔离、目标提供者降级、注册上限与时间片公平轮转。
// 【上游入口与下游输出】直接驱动 MonsterAiScheduler 与 MonsterAiBrain，校验事件、封包与调度状态。
// 【线程模型与不变量】所有守护线程池均经 try-with-resources 关闭；千怪压测与异常隔离不依赖外部数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更调度器隔离或预算逻辑后须重跑本测试及 PhaseCCombatAiRegression。
package org.jfzr.zenith;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.protocol.P12ConditionalS2cCodec;

public final class L043SchedulerIsolationAndFairnessTest {
  private static int assertions;

  private static void check(boolean ok, String label) {
    assertions++;
    if (!ok) {
      throw new AssertionError("L043 校验失败: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyTargetSupplierExceptionIsolation();
    verifySingleMonsterExceptionIsolation();
    verifyRegistrationCap();
    verifyDeadMonstersDoNotBlockWave2BossOrConsumeBudget();
    verifyTimeSliceBudgetAndThousandMonsterFairness();
    System.out.println("{\"status\":\"PASS\",\"assertions\":" + assertions + "}");
  }

  private static void verifyTargetSupplierExceptionIsolation() throws Exception {
    AtomicBoolean shouldThrow = new AtomicBoolean(false);
    MonsterAiScheduler.TargetSnapshot alive =
        new MonsterAiScheduler.TargetSnapshot(10, 80.0, 0.0, true);
    try (MonsterAiScheduler scheduler = new MonsterAiScheduler(
        () -> {
          if (shouldThrow.get()) {
            throw new IllegalStateException("模拟 targetSupplier 运行时异常");
          }
          return alive;
        },
        null,
        null)) {
      MonsterAiBrain mob = new MonsterAiBrain(101, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0);
      check(scheduler.register(mob), "正常注册怪物成功");
      scheduler.tickOnce(100L);
      scheduler.tickOnce(400L);
      check(mob.state() == MonsterAiBrain.State.APPROACH, "正常目标下进入 APPROACH");

      shouldThrow.set(true);
      List<MonsterAiBrain.AiEvent> degradedEvents = scheduler.tickOnce(500L);
      check(!degradedEvents.isEmpty() && mob.state() == MonsterAiBrain.State.IDLE,
          "targetSupplier 抛异常时应安全降级为 TargetSnapshot.NONE 且不中断 tickOnce");

      shouldThrow.set(false);
      List<MonsterAiBrain.AiEvent> recoveredEvents = scheduler.tickOnce(600L);
      check(!recoveredEvents.isEmpty() && mob.state() == MonsterAiBrain.State.AGGRO,
          "targetSupplier 恢复后怪物可正常重新进入 AGGRO");
    }

    AtomicInteger failCount = new AtomicInteger();
    CountDownLatch recoveredLatch = new CountDownLatch(1);
    try (MonsterAiScheduler scheduled = new MonsterAiScheduler(
        20L,
        1,
        () -> {
          if (failCount.getAndIncrement() < 3) {
            throw new RuntimeException("后台调度线程 targetSupplier 瞬时故障");
          }
          return alive;
        },
        event -> {
          if (event.serial() == 102 && event.toState() == MonsterAiBrain.State.AGGRO) {
            recoveredLatch.countDown();
          }
        },
        null)) {
      scheduled.start();
      scheduled.register(new MonsterAiBrain(102, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0));
      check(recoveredLatch.await(3L, TimeUnit.SECONDS),
          "targetSupplier 连续抛 RuntimeException 后后台调度线程仍保持存活并恢复");
    }
  }

  private static void verifySingleMonsterExceptionIsolation() {
    MonsterAiScheduler.TargetSnapshot alive =
        new MonsterAiScheduler.TargetSnapshot(20, 80.0, 0.0, true);
    Set<Integer> packetSerials = new HashSet<>();
    try (MonsterAiScheduler scheduler = new MonsterAiScheduler(
        () -> alive,
        event -> {
          if (event.serial() == 201) {
            throw new IllegalStateException("首怪观察者抛 RuntimeException");
          }
        },
        packet -> packetSerials.add(
            P12ConditionalS2cCodec.decodeActionSync(packet.opcode(), packet.body()).serial()))) {
      MonsterAiBrain first = new MonsterAiBrain(201, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0);
      MonsterAiBrain second = new MonsterAiBrain(202, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0);
      scheduler.register(first);
      scheduler.register(second);
      List<MonsterAiBrain.AiEvent> events = scheduler.tickOnce(100L);
      check(events.size() == 2, "观察者抛 RuntimeException 时同房两怪均产出事件");
      check(second.state() == MonsterAiBrain.State.AGGRO && packetSerials.contains(202),
          "首怪观察者异常不得阻断次怪状态推进与发包");
    }

    Set<Integer> emittedAfterEmitterError = new HashSet<>();
    try (MonsterAiScheduler scheduler = new MonsterAiScheduler(
        () -> alive,
        null,
        packet -> {
          int serial =
              P12ConditionalS2cCodec.decodeActionSync(packet.opcode(), packet.body()).serial();
          if (serial == 211) {
            throw new RuntimeException("首怪发包器抛 RuntimeException");
          }
          emittedAfterEmitterError.add(serial);
        })) {
      MonsterAiBrain first = new MonsterAiBrain(211, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0);
      MonsterAiBrain second = new MonsterAiBrain(212, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0);
      scheduler.register(first);
      scheduler.register(second);
      scheduler.tickOnce(100L);
      check(second.state() == MonsterAiBrain.State.AGGRO && emittedAfterEmitterError.contains(212),
          "首怪发包器抛 RuntimeException 不得阻断次怪");
    }

    AtomicReference<MonsterAiBrain> secondRef = new AtomicReference<>();
    try (MonsterAiScheduler scheduler = new MonsterAiScheduler(
        () -> alive,
        event -> {
          if (event.serial() == 221) {
            throw new AssertionError("首怪观察者抛 AssertionError");
          }
        },
        null)) {
      MonsterAiBrain first = new MonsterAiBrain(221, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0);
      MonsterAiBrain second = new MonsterAiBrain(222, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0);
      secondRef.set(second);
      scheduler.register(first);
      scheduler.register(second);
      boolean propagated = false;
      try {
        scheduler.tickOnce(100L);
      } catch (AssertionError expected) {
        propagated = true;
      }
      check(propagated, "首怪观察者抛出 AssertionError 必须按既有契约向外传播");
      check(secondRef.get().state() == MonsterAiBrain.State.AGGRO,
          "即使首怪抛出 AssertionError，同帧次怪仍须完成推进而不被饿死");
    }
  }

  private static void verifyRegistrationCap() {
    checkThrowsIae(
        () -> new MonsterAiScheduler(100L, 1, 0, 1_000L, null, null, null),
        "maxActors <= 0 应抛 IllegalArgumentException");
    checkThrowsIae(
        () -> new MonsterAiScheduler(100L, 1, 16, -1L, null, null, null),
        "tickBudgetNanos < 0 应抛 IllegalArgumentException");

    try (MonsterAiScheduler scheduler = new MonsterAiScheduler(
        () -> MonsterAiScheduler.TargetSnapshot.NONE, null, null)) {
      check(scheduler.maxActors() == MonsterAiScheduler.DEFAULT_MAX_ACTORS,
          "默认最大注册数应为 DEFAULT_MAX_ACTORS(512)");
      check(!scheduler.register(null), "register(null) 应返回 false");

      int accepted = 0;
      int rejected = 0;
      for (int serial = 1; serial <= 2000; serial++) {
        boolean ok = scheduler.register(
            new MonsterAiBrain(serial, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0));
        if (ok) {
          accepted++;
        } else {
          rejected++;
        }
      }
      check(accepted == MonsterAiScheduler.DEFAULT_MAX_ACTORS
          && rejected == 2000 - MonsterAiScheduler.DEFAULT_MAX_ACTORS,
          "超额注册应精准拦截在 512 上限 (accepted=" + accepted + ", rejected=" + rejected + ")");
      check(scheduler.allBrains().size() == MonsterAiScheduler.DEFAULT_MAX_ACTORS,
          "已注册总数不得超过默认上限");
      check(scheduler.brain(513) == null, "超限怪物不得写入调度表");

      MonsterAiBrain replacement = new MonsterAiBrain(1, MonsterAiBrain.Tier.ELITE, 0, 0, 900, 0);
      check(scheduler.register(replacement) && scheduler.brain(1) == replacement,
          "满载时允许替换已有 serial 的怪物");
      check(scheduler.allBrains().size() == MonsterAiScheduler.DEFAULT_MAX_ACTORS,
          "替换已有 serial 不增加总数");

      check(scheduler.unregister(2) != null, "注销怪物成功释放名额");
      check(scheduler.register(new MonsterAiBrain(513, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0)),
          "释放名额后新怪物可正常注册");
      check(scheduler.allBrains().size() == MonsterAiScheduler.DEFAULT_MAX_ACTORS,
          "补位后总数回到上限");

      scheduler.clear();
      check(scheduler.allBrains().isEmpty(), "clear 后清空注册表");
      check(scheduler.register(new MonsterAiBrain(9999, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0)),
          "clear 后可重新注册");
    }
  }

  private static void verifyDeadMonstersDoNotBlockWave2BossOrConsumeBudget() {
    MonsterAiScheduler.TargetSnapshot alive =
        new MonsterAiScheduler.TargetSnapshot(40, 80.0, 0.0, true);
    try (MonsterAiScheduler scheduler = new MonsterAiScheduler(() -> alive, null, null)) {
      int cap = MonsterAiScheduler.DEFAULT_MAX_ACTORS;
      for (int serial = 1; serial <= cap; serial++) {
        check(scheduler.register(
            new MonsterAiBrain(serial, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0)),
            "注册第一波小怪 " + serial);
      }
      check(!scheduler.register(
          new MonsterAiBrain(cap + 1, MonsterAiBrain.Tier.BOSS, 0, 0, 2000, 0)),
          "512 只小怪全部存活时应拒绝第 513 号注册");

      for (int serial = 1; serial <= cap; serial++) {
        MonsterAiBrain.AiEvent death = scheduler.applyDamage(serial, 9999.0, 1000L);
        check(death != null && death.toState() == MonsterAiBrain.State.DEAD,
            "第一波小怪应正常击杀进入 DEAD: " + serial);
      }
      check(scheduler.brain(1) != null && scheduler.brain(1).isDead(),
          "未触发容量淘汰前终态死怪仍应可查询");

      MonsterAiBrain wave2Boss =
          new MonsterAiBrain(cap + 1, MonsterAiBrain.Tier.BOSS, 0, 0, 5000, 1000L);
      check(scheduler.register(wave2Boss),
          "512 死怪后注册第 513 号第二波 Boss 应成功返回 true");
      check(scheduler.brain(cap + 1) == wave2Boss, "第二波 Boss 应写入调度表");
      check(scheduler.brain(1) == null, "满载按需淘汰应优先移除最旧死怪(serial=1)");
      check(scheduler.allBrains().size() == cap,
          "淘汰死怪后总条目数应保持受限于 DEFAULT_MAX_ACTORS");

      List<MonsterAiBrain.AiEvent> wave2Events = scheduler.tickOnce(2000L);
      check(wave2Events.size() == 1 && wave2Boss.state() == MonsterAiBrain.State.AGGRO,
          "第二波 Boss 应正常参与调度并进入 AGGRO");
    }
    verifyDeadActorsSkipTickBudget(alive);
  }

  private static void verifyDeadActorsSkipTickBudget(MonsterAiScheduler.TargetSnapshot alive) {
    try (MonsterAiScheduler tight = new MonsterAiScheduler(
        100L, 1, MonsterAiScheduler.DEFAULT_MAX_ACTORS, 1_000L, () -> alive, null, null)) {
      int deadCount = MonsterAiScheduler.DEFAULT_MAX_ACTORS - 1;
      for (int serial = 1; serial <= deadCount; serial++) {
        check(tight.register(new MonsterAiBrain(serial, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0)),
            "注册紧预算死怪 " + serial);
        tight.applyDamage(serial, 9999.0, 1000L);
      }
      MonsterAiBrain survivorBoss =
          new MonsterAiBrain(deadCount + 1, MonsterAiBrain.Tier.BOSS, 0, 0, 5000, 1000L);
      check(tight.register(survivorBoss), "注册紧预算唯一存活 Boss");

      List<MonsterAiBrain.AiEvent> events = tight.tickOnce(2000L);
      check(events.size() == 1 && survivorBoss.state() == MonsterAiBrain.State.AGGRO,
          "511 只前置死怪不得消耗时间片预算阻断末尾存活 Boss 首帧推进");
    }
  }

  private static void verifyTimeSliceBudgetAndThousandMonsterFairness() {
    int totalActors = 1000;
    long tightBudgetNanos = 1_000L; // 1 微秒时间片，强制触发跨帧轮转
    MonsterAiScheduler.TargetSnapshot alive =
        new MonsterAiScheduler.TargetSnapshot(30, 80.0, 0.0, true);
    try (MonsterAiScheduler scheduler = new MonsterAiScheduler(
        100L, 1, 1200, tightBudgetNanos, () -> alive, null, null)) {
      check(scheduler.maxActors() == 1200 && scheduler.tickBudgetNanos() == tightBudgetNanos,
          "自定义上限与时间片预算配置生效");
      for (int serial = 1; serial <= totalActors; serial++) {
        check(scheduler.register(
            new MonsterAiBrain(serial, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0)),
            "注册千怪序列 " + serial);
      }

      Set<Integer> aggroReached = new HashSet<>();
      int firstTickEvents = -1;
      long nowMs = 1000L;
      for (int step = 0; step < 2000 && aggroReached.size() < totalActors; step++) {
        nowMs += 1L;
        List<MonsterAiBrain.AiEvent> events = scheduler.tickOnce(nowMs);
        if (step == 0) {
          firstTickEvents = events.size();
        }
        for (MonsterAiBrain.AiEvent event : events) {
          if (event.toState() == MonsterAiBrain.State.AGGRO) {
            aggroReached.add(event.serial());
          }
        }
      }
      check(firstTickEvents >= 1 && firstTickEvents < totalActors,
          "紧预算下单帧须在时间片内暂停而非一次扫完全量 (firstTickEvents=" + firstTickEvents + ")");
      check(aggroReached.size() == totalActors,
          "千怪在时间片轮转下须 100% 公平进入 AGGRO (reached=" + aggroReached.size() + ")");

      Set<Integer> approachReached = new HashSet<>();
      int peakAttackers = 0;
      nowMs += 300L; // 越过 AGGRO_HOLD_MS (250ms)
      for (int step = 0; step < 2000 && approachReached.size() < totalActors; step++) {
        nowMs += 1L;
        List<MonsterAiBrain.AiEvent> events = scheduler.tickOnce(nowMs);
        for (MonsterAiBrain.AiEvent event : events) {
          if (event.toState() == MonsterAiBrain.State.APPROACH) {
            approachReached.add(event.serial());
          }
        }
        peakAttackers = Math.max(peakAttackers, countAttacking(scheduler));
      }
      check(approachReached.size() == totalActors,
          "千怪跨轮回卷后仍须 100% 公平进入 APPROACH (reached=" + approachReached.size() + ")");
      check(peakAttackers <= 4,
          "千怪并发下仍须严守 MAX_ATTACKERS=4 攻击槽上限 (peak=" + peakAttackers + ")");
    }
  }

  private static int countAttacking(MonsterAiScheduler scheduler) {
    int count = 0;
    for (MonsterAiBrain brain : scheduler.allBrains()) {
      MonsterAiBrain.State state = brain.state();
      if (state == MonsterAiBrain.State.TELEGRAPH
          || state == MonsterAiBrain.State.ATTACK
          || state == MonsterAiBrain.State.COMBO) {
        count++;
      }
    }
    return count;
  }

  private static void checkThrowsIae(Runnable action, String label) {
    boolean threw = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, label);
  }
}
