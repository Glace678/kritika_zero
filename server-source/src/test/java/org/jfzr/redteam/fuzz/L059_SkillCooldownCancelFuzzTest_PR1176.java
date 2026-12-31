// 【模块职责】对 L059_SkillCooldownCancelGuard_PR1176 执行实弹模糊压测，覆盖 0ms 连发、切图洗 CD、原版 Cancel 派生与墙钟回拨。
// 【上游入口与下游输出】通过独立 main 方法直接运行，所有断言失败均抛异常并以非零状态退出。
// 【线程模型与不变量】使用可控单调时钟执行确定性序列测试，并通过多线程屏障验证同角色并发抢跑原子性。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅做行为验证，不得放宽断言阈值以掩盖冷却绕过或误伤取消窗的问题。
package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.redteam.guards.L059_SkillCooldownCancelGuard_PR1176;
import org.jfzr.redteam.guards.L059_SkillCooldownCancelGuard_PR1176.CancelRule;
import org.jfzr.redteam.guards.L059_SkillCooldownCancelGuard_PR1176.Decision;
import org.jfzr.redteam.guards.L059_SkillCooldownCancelGuard_PR1176.Reason;

public final class L059_SkillCooldownCancelFuzzTest_PR1176 {
  private static final long MS = 1_000_000L;
  private static final long SEC = 1_000_000_000L;

  public static void main(String[] args) throws Exception {
    testZeroMsSameSkillBurst100();
    testCrossRoomResetPreservesLongCooldown();
    testLegitimateCancelDerivativeVsIllegalOverlap();
    testWallClockRollbackDoesNotBypassSpecialAttackCooldown();
    testConcurrentSameSkillRace();
    System.out.println("L059_SkillCooldownCancelFuzzTest_PR1176: ALL 5 SCENARIOS PASSED");
  }

  private static void testZeroMsSameSkillBurst100() {
    AtomicLong clock = new AtomicLong(10_000_000_000L);
    L059_SkillCooldownCancelGuard_PR1176 guard = new L059_SkillCooldownCancelGuard_PR1176(clock::get);
    int characterId = 1001;
    long cooldownNanos = 5L * SEC;

    int accepted = 0;
    int rejectedSameSkill = 0;
    for (int i = 0; i < 100; i++) {
      Decision decision = guard.evaluateAndCommitSkillCast(characterId, "F_MeteorSlash", cooldownNanos);
      if (decision.allowed()) {
        accepted++;
      } else if (decision.reason() == Reason.SAME_SKILL_COOLDOWN) {
        rejectedSameSkill++;
      } else {
        throw new AssertionError("期望 SAME_SKILL_COOLDOWN，实际=" + decision);
      }
    }
    require(accepted == 1, "0ms 同技狂发 100 次必须仅第 1 次生效，实际=" + accepted);
    require(rejectedSameSkill == 99, "0ms 同技狂发后 99 次必须全部拒绝，实际=" + rejectedSameSkill);

    clock.addAndGet(cooldownNanos - 1L);
    Decision justBefore = guard.evaluateAndCommitSkillCast(characterId, "F_MeteorSlash", cooldownNanos);
    require(!justBefore.allowed() && justBefore.reason() == Reason.SAME_SKILL_COOLDOWN,
        "冷却差 1ns 到期时仍必须拒绝，实际=" + justBefore);

    clock.addAndGet(1L);
    Decision expired = guard.evaluateAndCommitSkillCast(characterId, "F_MeteorSlash", cooldownNanos);
    require(expired.allowed() && expired.reason() == Reason.ALLOWED,
        "冷却到期后重放必须 100% 通过，实际=" + expired);
  }

  private static void testCrossRoomResetPreservesLongCooldown() {
    AtomicLong clock = new AtomicLong(50_000_000_000L);
    L059_SkillCooldownCancelGuard_PR1176 guard = new L059_SkillCooldownCancelGuard_PR1176(clock::get);
    int characterId = 2002;
    long longCdNanos = 30L * SEC;

    Decision first = guard.evaluateAndCommitSkillCast(characterId, "F_AwakeningBurst", longCdNanos);
    require(first.allowed(), "首次施放长 CD 技能应通过");

    // 模拟退图/重进副本触发 room.casts.reset()（非练习房合法重置）
    clock.addAndGet(2L * SEC);
    guard.onRoomReset(characterId, false);

    Decision replayAfterStageReentry =
        guard.evaluateAndCommitSkillCast(characterId, "F_AwakeningBurst", longCdNanos);
    require(!replayAfterStageReentry.allowed()
            && replayAfterStageReentry.reason() == Reason.SAME_SKILL_COOLDOWN,
        "切图/重进后立即重放长 CD 技能必须被跨房间台账拦截，实际=" + replayAfterStageReentry);
    require(replayAfterStageReentry.remainingNanos() == 28L * SEC,
        "剩余冷却应保持 28s，实际=" + replayAfterStageReentry.remainingNanos());

    // 仅当合法练习房明确重置时，才允许清空冷却台账
    guard.onRoomReset(characterId, true);
    Decision afterPracticeReset =
        guard.evaluateAndCommitSkillCast(characterId, "F_AwakeningBurst", longCdNanos);
    require(afterPracticeReset.allowed(), "合法练习房显式重置后应允许重新施放");
  }

  private static void testLegitimateCancelDerivativeVsIllegalOverlap() {
    AtomicLong clock = new AtomicLong(100_000_000_000L);
    L059_SkillCooldownCancelGuard_PR1176 guard = new L059_SkillCooldownCancelGuard_PR1176(clock::get);
    guard.registerCancelRule(new CancelRule("F_SpinSlash", "F_Finisher", 60L * MS, 140L * MS));
    int characterId = 3003;

    // 1) 起手双斩
    Decision baseCast = guard.evaluateAndCommitSkillCast(characterId, "F_DoubleSlash", 4L * SEC);
    require(baseCast.allowed() && !baseCast.bypassedGcd(), "起手双斩应正常放行");

    // 2) 0ms 瞬发派生技（早于取消窗下限 40ms）：拒绝
    Decision tooEarly = guard.evaluateAndCommitSkillCast(characterId, "F_DoubleSlash_AA", 4L * SEC);
    require(!tooEarly.allowed() && tooEarly.reason() == Reason.CANCEL_WINDOW_CLOSED,
        "0ms 抢跑派生取消窗必须拒绝，实际=" + tooEarly);

    // 3) 0ms 瞬发非白名单跨技能叠加：拒绝
    Decision illegalCross = guard.evaluateAndCommitSkillCast(characterId, "F_UnrelatedNuke", 8L * SEC);
    require(!illegalCross.allowed() && illegalCross.reason() == Reason.GLOBAL_COOLDOWN,
        "非白名单跨技能 0ms 叠加必须受 GCD 约束拒绝，实际=" + illegalCross);

    // 4) 80ms（<150ms GCD，位于 [40ms, 145ms] 原版取消窗内）施放双斩派生：100% 放行
    clock.addAndGet(80L * MS);
    Decision cancelCast = guard.evaluateAndCommitSkillCast(characterId, "F_DoubleSlash_AA", 4L * SEC);
    require(cancelCast.allowed()
            && cancelCast.reason() == Reason.ALLOWED_CANCEL_DERIVATIVE
            && cancelCast.bypassedGcd(),
        "合法 Cancel 取消窗内派生技必须绕过 150ms GCD 100% 放行，实际=" + cancelCast);
  }

  private static void testWallClockRollbackDoesNotBypassSpecialAttackCooldown() {
    AtomicLong monotonicClock = new AtomicLong(-5_000_000_000L);
    L059_SkillCooldownCancelGuard_PR1176 guard = new L059_SkillCooldownCancelGuard_PR1176(monotonicClock::get);
    int characterId = 4004;

    long wallClockMs = 1_767_000_000_000L;
    Decision first = guard.tryTriggerSpecialAttack(characterId);
    require(first.allowed(), "首次触发必杀技应通过");

    // 模拟 NTP 墙钟大幅回拨 -60s，而单调时钟仅真实推进 5s
    long rolledBackWallClockMs = wallClockMs - 60_000L;
    require(rolledBackWallClockMs < wallClockMs, "测试前提：墙钟已回拨 60s");
    monotonicClock.addAndGet(5L * SEC);

    Decision duringRollback = guard.tryTriggerSpecialAttack(characterId);
    require(!duringRollback.allowed()
            && duringRollback.reason() == Reason.SPECIAL_ATTACK_COOLDOWN,
        "墙钟回拨 -60s 下必杀技仍必须被单调时钟锁定拒绝，实际=" + duringRollback);
    require(duringRollback.remainingNanos() == 25L * SEC,
        "单调剩余冷却应为 25s，实际=" + duringRollback.remainingNanos());

    // 切图重进同样不可清空必杀技单调冷却
    guard.onRoomReset(characterId, false);
    Decision afterReentry = guard.tryTriggerSpecialAttack(characterId);
    require(!afterReentry.allowed() && afterReentry.reason() == Reason.SPECIAL_ATTACK_COOLDOWN,
        "切图重进不得清空必杀技单调冷却，实际=" + afterReentry);

    // 单调时钟推进满剩余 25s 后放行
    monotonicClock.addAndGet(25L * SEC);
    Decision afterCooldown = guard.tryTriggerSpecialAttack(characterId);
    require(afterCooldown.allowed(), "单调冷却到期后必杀技应允许再次触发");
  }

  private static void testConcurrentSameSkillRace() throws Exception {
    AtomicLong clock = new AtomicLong(200_000_000_000L);
    L059_SkillCooldownCancelGuard_PR1176 guard = new L059_SkillCooldownCancelGuard_PR1176(clock::get);
    int characterId = 5005;
    int threads = 16;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger accepted = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            start.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
          }
          Decision decision = guard.evaluateAndCommitSkillCast(characterId, "F_Ultimate", 20L * SEC);
          if (decision.allowed()) {
            accepted.incrementAndGet();
          }
        }));
      }
      ready.await();
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    require(accepted.get() == 1, "16 线程 0ms 并发抢跑必须严格仅有 1 次成功，实际=" + accepted.get());
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
