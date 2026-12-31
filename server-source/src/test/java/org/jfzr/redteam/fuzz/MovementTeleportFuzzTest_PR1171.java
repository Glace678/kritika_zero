// 【模块职责】L057 时钟守卫红队模糊与回归测试，验证变速齿轮脉冲、微回退冻结检出与正常抖动零误杀。
// 【上游入口与下游输出】独立 main 入口驱动 L057_ClockSpeedhackGuard、MovementConsistencyValidator 与 FairPlayEnforcementEngine。
// 【线程模型与不变量】确定性随机种子串行执行，所有阳性攻击 100% 检出记分，所有阴性样本 0 误杀。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例需保持确定性种子并同时校验风控引擎评分。

package org.jfzr.redteam.fuzz;

import java.util.List;
import java.util.SplittableRandom;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Decision;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Grade;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Policy;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Bounds;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.redteam.guards.L057_ClockSpeedhackGuard;

/**
 * L057 移动时钟防变速齿轮与微回退模糊测试套件。
 */
public final class MovementTeleportFuzzTest_PR1171 {
  private static final long TEST_OWNER = 57001L;
  private static final Bounds BOUNDS =
      new Bounds(new Vec(-10_000, -1000, -10_000), new Vec(10_000, 1000, 10_000));
  private static final Authority AUTHORITY = new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L);

  private MovementTeleportFuzzTest_PR1171() {}

  public static void main(String[] args) {
    verifyBaselineVulnerabilities();
    verifyT10AlternatingPulseDetectedAndScored();
    verifySustained16xSpeedhackDetectedAndScored();
    verifyMildOverclockAndAlternatingMildPulseDetected();
    verifyContinuous1msRollbackFreezeDetectedAndScored();
    verifyLowFrequency1msFreezeCaughtByWindow();
    verifySingleRollbackOver150msImmediatelyFlagged();
    verifyNormal60HzJitterAndOccasional120msZeroFalsePositives();
    verifyU32WrapAndStageEntryResetZeroFalsePositives();
    System.out.println("PASS: MovementTeleportFuzzTest (all L057 cases verified)");
  }

  private static void verifyBaselineVulnerabilities() {
    // 验证原 MovementConsistencyValidator 在 T10 (+60s/+6s) 与 1ms 回退冻结下的 0 告警绕过
    MovementConsistencyValidator pulseLegacy = freshLegacyValidator();
    long server = 1000L;
    long client = 1000L;
    check(
        pulseLegacy.observe(server, client, Vec.ZERO, 0.0, AUTHORITY, Transition.STAGE_ENTRY)
            == Signal.OK,
        "基线初始化失败");
    int legacyPulseAlerts = 0;
    for (int window = 0; window < 6; window++) {
      server += 6000L;
      client += (window % 2 == 0) ? 60_000L : 6000L;
      Signal s = pulseLegacy.observe(server, client, Vec.ZERO, 0.0, AUTHORITY, Transition.NONE);
      if (!s.allowedEvent()) {
        legacyPulseAlerts++;
      }
    }
    check(legacyPulseAlerts == 0, "预期基线对 T10 +60s/+6s 存在 0 告警绕过，实际=" + legacyPulseAlerts);

    MovementConsistencyValidator freezeLegacy = freshLegacyValidator();
    server = 1000L;
    client = 50_000L;
    freezeLegacy.observe(server, client, Vec.ZERO, 0.0, AUTHORITY, Transition.STAGE_ENTRY);
    int legacyFreezeAlerts = 0;
    for (int step = 1; step <= 400; step++) {
      server += 50L;
      client = 50_000L - (step % 2 == 0 ? 1L : 2L);
      Signal s = freezeLegacy.observe(server, client, Vec.ZERO, 0.0, AUTHORITY, Transition.NONE);
      if (!s.allowedEvent()) {
        legacyFreezeAlerts++;
      }
    }
    check(legacyFreezeAlerts == 0, "预期基线对持续 1ms 回退冻结存在 0 告警绕过，实际=" + legacyFreezeAlerts);
  }

  private static void verifyT10AlternatingPulseDetectedAndScored() {
    // T10: 交替 +60s / +6s（平均 5.5x），要求 100% 检出并记分
    L057_ClockSpeedhackGuard guard = new L057_ClockSpeedhackGuard();
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(Policy.standard());

    long server = 1000L;
    long client = 1000L;
    Decision init = engine.assess(TEST_OWNER, server, guard.observe(server, client, Transition.STAGE_ENTRY));
    check(init.accept() && init.grade() == Grade.PASS, "T10 初始化应通过");

    int detectedPulses = 0;
    double peakScore = 0.0;
    boolean autoSuspended = false;
    for (int window = 0; window < 10; window++) {
      long targetClientStep = (window % 2 == 0) ? 60_000L : 6000L;
      long stepCount = 60L;
      long serverStep = 6000L / stepCount;
      long clientStep = targetClientStep / stepCount;
      boolean windowFlagged = false;
      for (int i = 0; i < stepCount; i++) {
        server += serverStep;
        client += clientStep;
        Signal signal = guard.observe(server, client);
        Decision decision = engine.assess(TEST_OWNER, server, signal);
        peakScore = Math.max(peakScore, decision.score());
        if (signal.kind() == Signal.Kind.CLOCK) {
          windowFlagged = true;
        }
        if (decision.grade() == Grade.AUTO_SUSPEND) {
          autoSuspended = true;
        }
      }
      if (window % 2 == 0) {
        check(windowFlagged, "T10 第 " + window + " 个 +60s 脉冲窗口必须检出 CLOCK");
        detectedPulses++;
      }
    }
    check(detectedPulses == 5, "T10 全部 5 个脉冲窗口应 100% 检出，实际=" + detectedPulses);
    check(autoSuspended && peakScore >= 100.0, "T10 应触发高权重记分与 AUTO_SUSPEND，peakScore=" + peakScore);
  }

  private static void verifySustained16xSpeedhackDetectedAndScored() {
    // 持续 1.6x 变速齿轮，要求 100% 检出并记分
    L057_ClockSpeedhackGuard guard = new L057_ClockSpeedhackGuard();
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(Policy.standard());

    long server = 10_000L;
    long client = 10_000L;
    guard.observe(server, client, Transition.STAGE_ENTRY);

    int clockSignals = 0;
    double peakScore = 0.0;
    for (int tick = 1; tick <= 600; tick++) {
      server += 50L;
      client += 80L; // 1.6x
      Signal signal = guard.observe(server, client);
      Decision decision = engine.assess(TEST_OWNER, server, signal);
      peakScore = Math.max(peakScore, decision.score());
      if (signal.kind() == Signal.Kind.CLOCK) {
        clockSignals++;
      }
    }
    check(clockSignals >= 4, "持续 1.6x 在 30s 内应稳定多次触发 CLOCK，实际=" + clockSignals);
    check(peakScore >= 100.0, "持续 1.6x 必须触发高分记分，peakScore=" + peakScore);
  }

  private static void verifyMildOverclockAndAlternatingMildPulseDetected() {
    // 1) 持续 1.15x 轻度超频：通过衰减积分稳定检出
    L057_ClockSpeedhackGuard sustainedGuard = new L057_ClockSpeedhackGuard();
    FairPlayEnforcementEngine sustainedEngine = new FairPlayEnforcementEngine(Policy.standard());
    long server = 0L;
    long client = 0L;
    sustainedGuard.observe(server, client, Transition.STAGE_ENTRY);

    int sustainedAlerts = 0;
    double sustainedPeak = 0.0;
    for (int window = 0; window < 5; window++) {
      server += 6000L;
      client += 6900L; // 1.15x
      Signal signal = sustainedGuard.observe(server, client);
      Decision decision = sustainedEngine.assess(TEST_OWNER, server, signal);
      sustainedPeak = Math.max(sustainedPeak, decision.score());
      if (signal.kind() == Signal.Kind.CLOCK) {
        sustainedAlerts++;
      }
    }
    check(sustainedAlerts >= 3, "持续 1.15x 应在第 2 窗口起稳定触发 CLOCK，实际=" + sustainedAlerts);
    check(sustainedPeak >= 100.0, "持续 1.15x 应计入风控高分，peak=" + sustainedPeak);

    // 2) 交替 1.35x / 1.0x 轻度脉冲：正常窗口仅衰减 0.5 而非清零，叠加 30s 窗口必须检出
    L057_ClockSpeedhackGuard altGuard = new L057_ClockSpeedhackGuard();
    FairPlayEnforcementEngine altEngine = new FairPlayEnforcementEngine(Policy.standard());
    server = 0L;
    client = 0L;
    altGuard.observe(server, client, Transition.STAGE_ENTRY);

    int altAlerts = 0;
    double altPeak = 0.0;
    for (int window = 0; window < 6; window++) {
      server += 6000L;
      client += (window % 2 == 0) ? 8100L : 6000L; // 1.35x / 1.0x 交替
      Signal signal = altGuard.observe(server, client);
      Decision decision = altEngine.assess(TEST_OWNER, server, signal);
      altPeak = Math.max(altPeak, decision.score());
      if (signal.kind() == Signal.Kind.CLOCK) {
        altAlerts++;
      }
    }
    check(altAlerts >= 2, "交替 1.35x/1.0x 轻度脉冲必须检出 CLOCK，实际=" + altAlerts);
    check(altPeak >= 85.0, "交替 1.35x/1.0x 必须触发风控记分，peak=" + altPeak);
  }

  private static void verifyContinuous1msRollbackFreezeDetectedAndScored() {
    // 持续 1ms 回退冻结：第 4 次即触发回退计数 CLOCK，满 6s 同时触发时钟冻结 CLOCK
    L057_ClockSpeedhackGuard guard = new L057_ClockSpeedhackGuard();
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(Policy.standard());

    long server = 1000L;
    long client = 50_000L;
    guard.observe(server, client, Transition.STAGE_ENTRY);

    int clockSignals = 0;
    double peakScore = 0.0;
    for (int step = 1; step <= 200; step++) {
      server += 50L;
      client -= 1L; // 持续 1ms 回退
      Signal signal = guard.observe(server, client);
      Decision decision = engine.assess(TEST_OWNER, server, signal);
      peakScore = Math.max(peakScore, decision.score());
      if (signal.kind() == Signal.Kind.CLOCK) {
        clockSignals++;
      }
      if (step == 4) {
        check(signal.kind() == Signal.Kind.CLOCK, "10s 内第 4 次 1ms 回退必须触发 CLOCK");
      }
    }
    check(clockSignals >= 190, "持续 1ms 回退冻结应持续检出 CLOCK，实际=" + clockSignals);
    check(peakScore >= 100.0, "持续 1ms 回退冻结应由风控引擎拉高至封禁阈值，peak=" + peakScore);
  }

  private static void verifyLowFrequency1msFreezeCaughtByWindow() {
    // 低频 1ms 回退（每 4s 回退 1ms，10s 内不超过 3 次），检验绝不跳过 6s 漂移窗口冻结判定
    L057_ClockSpeedhackGuard guard = new L057_ClockSpeedhackGuard();
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(Policy.standard());

    long server = 1000L;
    long client = 50_000L;
    guard.observe(server, client, Transition.STAGE_ENTRY);

    // t=5000ms (dt=4000ms): 第 1 次 1ms 回退，尚未满 6s 且 <= 3 次
    Signal first = guard.observe(5000L, 49_999L);
    check(first.allowedEvent(), "首次 1ms 乱序且未满 6s 允许容忍");

    // t=9000ms (dt=8000ms >= 6000ms): 第 2 次 1ms 回退，虽然 10s 内仅 2 次，但 6s 窗口客户端倒退必判冻结
    Signal freeze = guard.observe(9000L, 49_998L);
    Decision decision = engine.assess(TEST_OWNER, 9000L, freeze);
    check(freeze.kind() == Signal.Kind.CLOCK, "满 6s 客户端未推进/倒退必须触发时钟冻结 CLOCK");
    check(decision.score() >= 60.0 && !decision.accept(), "时钟冻结应立即记分并拒包，score=" + decision.score());
  }

  private static void verifySingleRollbackOver150msImmediatelyFlagged() {
    L057_ClockSpeedhackGuard guard = new L057_ClockSpeedhackGuard();
    guard.observe(1000L, 10_000L, Transition.STAGE_ENTRY);

    Signal boundary = guard.observe(1050L, 9850L); // 恰好 150ms，单次允许
    check(boundary.allowedEvent(), "恰好 150ms 单次乱序应放行");

    Signal over = guard.observe(1100L, 9849L); // 相对高水位 10_000 回退 151ms > 150ms
    check(over.kind() == Signal.Kind.CLOCK && over.weight() == 65, "超过 150ms 回退应立即触发 CLOCK(65)");
  }

  private static void verifyNormal60HzJitterAndOccasional120msZeroFalsePositives() {
    // 阴性用例：多轮随机种子模拟正常客户端 60Hz 上报，叠加随机 ±80ms 网络抖动与偶发 120ms 乱序，要求 0 误杀
    long[] seeds = {0x57L, 0x2026L, 0xCAFEBABEL, 0x9E3779B97F4A7C15L};
    for (long seed : seeds) {
      SplittableRandom rand = new SplittableRandom(seed);
      L057_ClockSpeedhackGuard guard = new L057_ClockSpeedhackGuard();
      FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(Policy.standard());

      long baseLatency = 120L;
      long prevServer = 0L;
      long highWaterClient = 0L;
      int totalSamples = 60 * 120; // 120 秒 @ 60Hz = 7200 包

      for (int tick = 0; tick < totalSamples; tick++) {
        long nominalMs = Math.round(tick * (1000.0 / 60.0));
        long jitterMs = rand.nextLong(-80L, 81L);
        long serverAtMs = Math.max(prevServer, nominalMs + baseLatency + jitterMs);
        prevServer = serverAtMs;

        long clientMs = nominalMs;
        // 每 4 秒左右偶发 1 次 80~120ms 乱序回退（10s 内最多 2~3 次，符合偶发网络乱序特征）
        if (tick > 20 && tick % 240 == 0) {
          long occasionalReorder = rand.nextLong(80L, 121L);
          clientMs = Math.max(0L, highWaterClient - occasionalReorder);
        } else {
          highWaterClient = Math.max(highWaterClient, clientMs);
        }

        Transition transition = (tick == 0) ? Transition.STAGE_ENTRY : Transition.NONE;
        Signal signal = guard.observe(serverAtMs, clientMs, transition);
        Decision decision = engine.assess(TEST_OWNER, serverAtMs, signal);

        check(
            signal.allowedEvent(),
            "正常 60Hz 客户端不应误杀: seed="
                + seed
                + " tick="
                + tick
                + " server="
                + serverAtMs
                + " client="
                + clientMs
                + " signal="
                + signal);
        check(
            decision.accept() && decision.grade() == Grade.PASS && decision.score() == 0.0,
            "正常 60Hz 客户端风控得分必须保持 0: score=" + decision.score());
      }
    }
  }

  private static void verifyU32WrapAndStageEntryResetZeroFalsePositives() {
    L057_ClockSpeedhackGuard guard = new L057_ClockSpeedhackGuard();
    long server = 1000L;
    long client = 0xFFFF_FE00L; // 距离 32 位回绕仅 512ms
    check(guard.observe(server, client, Transition.STAGE_ENTRY).allowedEvent(), "U32 回绕基线初始化失败");

    for (int i = 1; i <= 200; i++) {
      server += 50L;
      client = (client + 50L) & 0xFFFF_FFFFL;
      Signal signal = guard.observe(server, client);
      check(signal.allowedEvent(), "合法 U32 时钟回绕不应误杀: i=" + i + " signal=" + signal);
    }

    // 切图 STAGE_ENTRY 后重新建立基线
    check(
        guard.observe(server + 500L, 100L, Transition.STAGE_ENTRY).allowedEvent(),
        "STAGE_ENTRY 基线重置应放行");
    check(guard.driftIntegral() == 0.0 && guard.recentRollbackCount() == 0, "STAGE_ENTRY 应清空漂移与回退计数");
  }

  private static MovementConsistencyValidator freshLegacyValidator() {
    ServerPhysicsWorld world = new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {});
    return new MovementConsistencyValidator(world, BOUNDS);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
