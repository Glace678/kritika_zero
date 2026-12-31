// 【模块职责】回归验证 MonsterAiBrain.rebaseClock 同步重置 lastSkillMs 后的技能冷却与打断窗口。
// 【上游入口与下游输出】直接驱动 MonsterAiBrain 与 MonsterAiScheduler，复现 PROBE-5 跨时钟域注册场景。
// 【线程模型与不变量】单线程手动 tickOnce，不启动后台线程池，不读写数据库或外部文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 rebaseClock 或 startTelegraph 冷却判定后须重跑本回归。
package org.jfzr.zenith;

import java.util.List;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;

public final class L043ClockRebaseSkillCooldownTest {
  private static final long WALL_CLOCK_BASE_MS = 1_750_000_000_000L;
  private static int assertions;

  private static void check(boolean ok, String label) {
    assertions++;
    if (!ok) {
      throw new AssertionError("L043ClockRebaseSkillCooldownTest failed: " + label);
    }
  }

  public static void main(String[] args) {
    verifyBossAoeAndInterruptAfterClockRebase();
    verifyEliteCleaveAfterClockRebase();
    verifyNoTimestampSentinelAvoidsOverflow();
    System.out.println("PASS L043ClockRebaseSkillCooldownTest (" + assertions + " assertions)");
  }

  private static void verifyBossAoeAndInterruptAfterClockRebase() {
    MonsterAiBrain boss =
        new MonsterAiBrain(1001, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 2000.0, WALL_CLOCK_BASE_MS);

    // Cast boss_aoe_p1 on wall-clock domain so lastSkillMs is recorded as an epoch timestamp.
    boss.tick(WALL_CLOCK_BASE_MS + 100L, 180.0, 0.0, true);
    boss.tick(WALL_CLOCK_BASE_MS + 400L, 180.0, 0.0, true);
    MonsterAiBrain.AiEvent wallTelegraph = boss.tick(WALL_CLOCK_BASE_MS + 500L, 180.0, 0.0, true);
    check(
        wallTelegraph != null
            && wallTelegraph.toState() == MonsterAiBrain.State.TELEGRAPH
            && "boss_aoe_p1".equals(boss.currentSkillId())
            && boss.isAoeTelegraph()
            && boss.isInterruptWindow(),
        "boss casts boss_aoe_p1 on wall clock before rebase");

    // Interrupt and recover back to APPROACH while still on wall clock.
    MonsterAiBrain.AiEvent wallInterrupt = boss.tryInterrupt(WALL_CLOCK_BASE_MS + 600L);
    check(
        wallInterrupt != null && wallInterrupt.toState() == MonsterAiBrain.State.RECOVER,
        "boss interrupted on wall clock");
    MonsterAiBrain.AiEvent wallApproach = boss.tick(WALL_CLOCK_BASE_MS + 1900L, 180.0, 0.0, true);
    check(
        wallApproach != null && wallApproach.toState() == MonsterAiBrain.State.APPROACH,
        "boss returned to APPROACH before rebase");

    // Register into a 0L-based scheduler, triggering rebaseClock(0L).
    try (MonsterAiScheduler scheduler =
        new MonsterAiScheduler(
            () -> new MonsterAiScheduler.TargetSnapshot(1, 180.0, 0.0, true), null, null)) {
      scheduler.register(boss);

      // Immediately after rebase (within 3500ms), boss must be able to trigger boss_aoe_p1.
      List<MonsterAiBrain.AiEvent> firstRebased = scheduler.tickOnce(100L);
      check(
          !firstRebased.isEmpty()
              && boss.state() == MonsterAiBrain.State.TELEGRAPH
              && "boss_aoe_p1".equals(boss.currentSkillId())
              && boss.isAoeTelegraph()
              && boss.isInterruptWindow(),
          "boss triggers boss_aoe_p1, aoeTelegraph, and interruptWindow after clock rebase");

      // Interrupt and re-enter telegraph within skillCooldownMs (3500ms): must use basic_strike.
      MonsterAiBrain.AiEvent rebasedInterrupt = scheduler.tryInterrupt(1001, 200L);
      check(
          rebasedInterrupt != null && rebasedInterrupt.toState() == MonsterAiBrain.State.RECOVER,
          "rebased boss interrupt enters RECOVER");
      scheduler.tickOnce(1400L);
      check(boss.state() == MonsterAiBrain.State.APPROACH, "rebased boss exits RECOVER to APPROACH");

      scheduler.tickOnce(1500L);
      check(
          boss.state() == MonsterAiBrain.State.TELEGRAPH
              && "basic_strike".equals(boss.currentSkillId())
              && !boss.isAoeTelegraph()
              && !boss.isInterruptWindow(),
          "boss respects 3500ms skillCooldownMs inside new clock domain");

      // Advance past 100L + 3500L = 3600L so skillCooldownMs has elapsed in the new clock domain.
      long nowMs = 1500L;
      boolean triggeredAfterCooldown = false;
      for (int step = 0; step < 40; step++) {
        nowMs += 200L;
        scheduler.tickOnce(nowMs);
        if (nowMs >= 3600L
            && boss.state() == MonsterAiBrain.State.TELEGRAPH
            && "boss_aoe_p1".equals(boss.currentSkillId())
            && boss.isAoeTelegraph()
            && boss.isInterruptWindow()) {
          triggeredAfterCooldown = true;
          break;
        }
      }
      check(
          triggeredAfterCooldown,
          "boss triggers boss_aoe_p1 again after 3500ms cooldown in rebased clock domain");
    }
  }

  private static void verifyEliteCleaveAfterClockRebase() {
    MonsterAiBrain elite =
        new MonsterAiBrain(1002, MonsterAiBrain.Tier.ELITE, 0.0, 0.0, 1000.0, WALL_CLOCK_BASE_MS);

    elite.tick(WALL_CLOCK_BASE_MS + 100L, 140.0, 0.0, true);
    elite.tick(WALL_CLOCK_BASE_MS + 400L, 140.0, 0.0, true);
    elite.tick(WALL_CLOCK_BASE_MS + 500L, 140.0, 0.0, true);
    check(
        elite.state() == MonsterAiBrain.State.TELEGRAPH
            && "elite_cleave".equals(elite.currentSkillId()),
        "elite casts elite_cleave on wall clock before rebase");

    // Lose target so elite returns to IDLE cleanly before registering into 0L scheduler.
    elite.tick(WALL_CLOCK_BASE_MS + 600L, 140.0, 0.0, false);
    check(elite.state() == MonsterAiBrain.State.IDLE, "elite returned to IDLE before rebase");

    try (MonsterAiScheduler scheduler =
        new MonsterAiScheduler(
            () -> new MonsterAiScheduler.TargetSnapshot(2, 140.0, 0.0, true), null, null)) {
      scheduler.register(elite);
      scheduler.tickOnce(100L);
      scheduler.tickOnce(400L);
      scheduler.tickOnce(500L);
      check(
          elite.state() == MonsterAiBrain.State.TELEGRAPH
              && "elite_cleave".equals(elite.currentSkillId()),
          "elite triggers elite_cleave after clock rebase");
    }
  }

  private static void verifyNoTimestampSentinelAvoidsOverflow() {
    long extremeNowMs = Long.MAX_VALUE - 10_000L;
    MonsterAiBrain boss =
        new MonsterAiBrain(1003, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 2000.0, extremeNowMs);
    boss.tick(extremeNowMs + 100L, 180.0, 0.0, true);
    boss.tick(extremeNowMs + 400L, 180.0, 0.0, true);
    boss.tick(extremeNowMs + 500L, 180.0, 0.0, true);
    check(
        boss.state() == MonsterAiBrain.State.TELEGRAPH
            && "boss_aoe_p1".equals(boss.currentSkillId())
            && boss.isAoeTelegraph()
            && boss.isInterruptWindow(),
        "NO_TIMESTAMP_MS sentinel does not overflow signed long subtraction at extreme nowMs");
  }
}
