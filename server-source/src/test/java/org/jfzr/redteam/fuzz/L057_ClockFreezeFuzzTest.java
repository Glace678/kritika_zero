// 【模块职责】L057 显式时间戳静态冻结守卫实弹回归测试，验证冻结/极慢速检出、衰减阻断与转身/挂机零误杀。
// 【上游入口与下游输出】独立 main 入口驱动 L057_ClockFreezeGuard、MovementConsistencyValidator 与 FairPlayEnforcementEngine。
// 【线程模型与不变量】确定性序列串行执行，所有阳性攻击 100% 检出记分，所有阴性样本 0 误杀。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例需保持确定性种子并校验风控引擎评分与衰减阻断行为。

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
import org.jfzr.redteam.guards.L057_ClockFreezeGuard;

/**
 * L057 显式时间戳静态冻结守卫实弹回归测试套件。
 */
public final class L057_ClockFreezeFuzzTest {
  private static final long TEST_OWNER = 57057L;
  private static final Bounds BOUNDS =
      new Bounds(new Vec(-10_000, -1000, -10_000), new Vec(10_000, 1000, 10_000));
  private static final Authority AUTHORITY = new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L);

  private L057_ClockFreezeFuzzTest() {}

  public static void main(String[] args) {
    verifyBaselineN06StaticFreezeBypass();
    verify12sStaticFrozenClientTsDetectedAndScored();
    verifyUltraSlow01xClientClockDetected();
    verifyInterleavedDirectionSyncCannotEvadeFreeze();
    verifyCleanWindowDecayBlockedOnFreeze();
    verifyNormal10xMovementAndU32WrapZeroFalsePositives();
    verify15sDirectionSyncTurnInPlaceZeroFalsePositives();
    verifyVillageAfk10sSingleMovePacketZeroFalsePositives();
    verifyBoundaryThresholdAndReset();
    System.out.println("PASS: L057_ClockFreezeFuzzTest (all 9 N06 cases verified)");
  }

  private static void verifyBaselineN06StaticFreezeBypass() {
    // 复现 N06：原 MovementConsistencyValidator 在 12s 恒定 clientTs (client == lastClient) 下告警为 0
    ServerPhysicsWorld world =
        new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {});
    MovementConsistencyValidator legacy = new MovementConsistencyValidator(world, BOUNDS);
    long server = 1000L;
    long frozenClient = 50_000L;
    check(
        legacy.observe(server, frozenClient, Vec.ZERO, 0.0, AUTHORITY, Transition.STAGE_ENTRY)
            == Signal.OK,
        "N06 基线初始化应返回 OK");

    int alerts = 0;
    double x = 0.0;
    for (int step = 1; step <= 120; step++) {
      server += 100L;
      x += 10.0;
      Signal s =
          legacy.observe(server, frozenClient, new Vec(x, 0.0, 0.0), 0.0, AUTHORITY, Transition.NONE);
      if (!s.allowedEvent()) {
        alerts++;
      }
    }
    check(alerts == 0, "预期基线 N06 在 12s 静态冻结下 0 告警，实际=" + alerts);
  }

  private static void verify12sStaticFrozenClientTsDetectedAndScored() {
    // 12 秒静态冻结 clientTs (advanced == 0)，两个 6s 窗口必须 100% 检出 CLOCK 并记分
    L057_ClockFreezeGuard guard = new L057_ClockFreezeGuard();
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(Policy.standard());

    long server = 1000L;
    long frozenClient = 50_000L;
    check(guard.evaluateFreeze(true, server, frozenClient, 1).allowedEvent(), "首包初始化应通过");

    int clockAlerts = 0;
    double peakScore = 0.0;
    int movedInWindow = 0;
    for (int step = 1; step <= 120; step++) {
      server += 100L;
      movedInWindow++;
      Signal signal = guard.evaluateFreeze(true, server, frozenClient, movedInWindow);
      Decision decision = engine.assess(TEST_OWNER, server, signal);
      peakScore = Math.max(peakScore, decision.score());
      if (signal.kind() == Signal.Kind.CLOCK) {
        clockAlerts++;
        check(guard.shouldBlockCleanWindowDecay(), "冻结告警窗口必须阻断 drift/clockDebtMs 干净窗衰减");
        check(guard.lastWindowRatio() == 0.0, "静态冻结推进比应为 0.0");
        movedInWindow = 0;
      }
    }
    check(clockAlerts == 2, "12s 静态冻结必须在两个 6s 窗口 100% 检出 CLOCK，实际=" + clockAlerts);
    check(guard.freezeViolationCount() == 2, "freezeViolationCount 应为 2");
    check(peakScore >= 100.0, "12s 静态冻结应经风控引擎累计至高风险分，peakScore=" + peakScore);
  }

  private static void verifyUltraSlow01xClientClockDetected() {
    // 0.1x 极慢速时间轴（每 100ms 服务端仅推进 10ms 客户端）持续 12s，必须 100% 检出 CLOCK
    L057_ClockFreezeGuard guard = new L057_ClockFreezeGuard();
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(Policy.standard());

    long server = 5000L;
    long client = 20_000L;
    guard.evaluateFreeze(true, server, client, 1);

    int clockAlerts = 0;
    double peakScore = 0.0;
    int movedInWindow = 0;
    for (int step = 1; step <= 120; step++) {
      server += 100L;
      client += 10L; // 0.1x
      movedInWindow++;
      Signal signal = guard.evaluateFreeze(true, server, client, movedInWindow);
      Decision decision = engine.assess(TEST_OWNER + 1, server, signal);
      peakScore = Math.max(peakScore, decision.score());
      if (signal.kind() == Signal.Kind.CLOCK) {
        clockAlerts++;
        check(guard.lastWindowRatio() < L057_ClockFreezeGuard.MIN_ADVANCE_RATIO, "0.1x 推进比应 < 0.25");
        check(guard.shouldBlockCleanWindowDecay(), "0.1x 极慢速窗口必须阻断干净窗衰减");
        movedInWindow = 0;
      }
    }
    check(clockAlerts == 2, "12s 0.1x 极慢速时间轴必须 100% 检出 CLOCK，实际=" + clockAlerts);
    check(peakScore >= 100.0, "0.1x 极慢速时间轴必须触发风控记分，peakScore=" + peakScore);
  }

  private static void verifyInterleavedDirectionSyncCannotEvadeFreeze() {
    // 外挂在冻结移动包之间穿插 OP_DIRECTION_SYNC(clientTs=-1L)，不得重置或绕过 6s 冻结判定
    L057_ClockFreezeGuard guard = new L057_ClockFreezeGuard();
    long server = 2000L;
    long frozenClient = 88_000L;
    guard.evaluateFreeze(true, server, frozenClient, 1);

    int clockAlerts = 0;
    int movedInWindow = 0;
    for (int step = 1; step <= 120; step++) {
      server += 100L;
      Signal dirSignal = guard.evaluateFreeze(false, server - 20L, -1L, movedInWindow);
      check(dirSignal.allowedEvent(), "穿插 OP_DIRECTION_SYNC 本身应直接跳过返回 OK");
      movedInWindow++;
      Signal moveSignal = guard.evaluateFreeze(true, server, frozenClient, movedInWindow);
      if (moveSignal.kind() == Signal.Kind.CLOCK) {
        clockAlerts++;
        movedInWindow = 0;
      }
    }
    check(clockAlerts == 2, "穿插 OP_DIRECTION_SYNC 不得绕过 12s 静态冻结检出，实际=" + clockAlerts);
  }

  private static void verifyCleanWindowDecayBlockedOnFreeze() {
    // 模拟 drift=1, clockDebtMs=600.0 在经历 6s 冻结窗时，因守卫拦截而不得触发干净窗衰减
    L057_ClockFreezeGuard guard = new L057_ClockFreezeGuard();
    int drift = 1;
    double clockDebtMs = 600.0;

    long server = 0L;
    long frozenClient = 10_000L;
    guard.evaluateFreeze(true, server, frozenClient, 1);
    for (int step = 1; step <= 60; step++) {
      server += 100L;
      Signal s = guard.evaluateFreeze(true, server, frozenClient, step);
      if (step == 60) {
        check(s.kind() == Signal.Kind.CLOCK, "6s 冻结窗必须返回 CLOCK");
        if (s.allowedEvent() && !guard.shouldBlockCleanWindowDecay()) {
          drift = Math.max(0, drift - 1);
          clockDebtMs = Math.max(0.0, clockDebtMs - 180.0);
        }
      }
    }
    check(guard.shouldBlockCleanWindowDecay(), "冻结窗后 shouldBlockCleanWindowDecay 应为 true");
    check(drift == 1 && clockDebtMs == 600.0, "冻结窗必须阻止 drift/clockDebtMs 干净窗衰减");
  }

  private static void verifyNormal10xMovementAndU32WrapZeroFalsePositives() {
    // 正常 1.0x 移动（60s + 确定性 ±80ms 抖动）以及 U32 回绕，全部 0 误杀
    L057_ClockFreezeGuard guard = new L057_ClockFreezeGuard();
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(Policy.standard());
    SplittableRandom rng = new SplittableRandom(2026057L);

    long server = 10_000L;
    long baseClient = (1L << 32) - 5_000L; // 5s 后触发 32-bit 无符号回绕
    guard.evaluateFreeze(true, server, baseClient, 1);

    int movedInWindow = 0;
    long windowStart = server;
    for (int step = 1; step <= 600; step++) {
      server += 100L;
      long jitter = rng.nextLong(-80L, 81L);
      long rawClient = (baseClient + step * 100L + jitter) & 0xFFFF_FFFFL;
      movedInWindow++;
      Signal signal = guard.evaluateFreeze(true, server, rawClient, movedInWindow);
      Decision decision = engine.assess(TEST_OWNER + 2, server, signal);
      check(signal.allowedEvent(), "正常 1.0x 移动与 U32 回绕不得误杀，step=" + step);
      check(decision.grade() == Grade.PASS && decision.score() == 0.0, "正常移动风控得分应恒为 0");
      if (server - windowStart >= L057_ClockFreezeGuard.FREEZE_WINDOW_MS) {
        check(!guard.shouldBlockCleanWindowDecay(), "正常 1.0x 窗口不得阻断干净窗衰减");
        windowStart = server;
        movedInWindow = 0;
      }
    }
    check(guard.freezeViolationCount() == 0, "正常 1.0x 移动 freezeViolationCount 应为 0");
  }

  private static void verify15sDirectionSyncTurnInPlaceZeroFalsePositives() {
    // 持续 15 秒 OP_DIRECTION_SYNC(clientTs=-1L) 原地转身，0 误杀
    L057_ClockFreezeGuard guard = new L057_ClockFreezeGuard();
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(Policy.standard());

    long server = 1000L;
    // 先有一帧正常移动初始化基线，再原地转身 15 秒
    check(guard.evaluateFreeze(true, server, 1000L, 1).allowedEvent(), "基线移动应通过");

    for (int step = 1; step <= 300; step++) {
      server += 50L; // 共 15,000ms
      Signal signal = guard.evaluateFreeze(false, server, -1L, 0);
      Decision decision = engine.assess(TEST_OWNER + 3, server, signal);
      check(signal.allowedEvent(), "OP_DIRECTION_SYNC(clientTs=-1L) 原地转身必须 0 误杀，step=" + step);
      check(decision.grade() == Grade.PASS && decision.score() == 0.0, "原地转身风控得分应为 0");
    }
    check(guard.freezeViolationCount() == 0, "15s 原地转身 freezeViolationCount 应为 0");
  }

  private static void verifyVillageAfk10sSingleMovePacketZeroFalsePositives() {
    // 玩家在村庄静止挂机 10 秒后首次移动（movedPacketsInWindow = 1..3 < 4），0 误杀
    L057_ClockFreezeGuard guard = new L057_ClockFreezeGuard();
    long server = 1000L;
    long client = 10_000L;
    check(guard.evaluateFreeze(true, server, client, 1).allowedEvent(), "入村初始化应通过");

    // 静止挂机 10 秒后发送首包（即使首包客户端时间戳尚未推进）
    server += 10_000L;
    Signal firstAfterAfk = guard.evaluateFreeze(true, server, client, 1);
    check(firstAfterAfk.allowedEvent(), "村庄挂机 10s 后首包移动必须 0 误杀");
    check(!guard.shouldBlockCleanWindowDecay(), "挂机低包量窗口不应标记冻结阻断");

    // 再次间隔 7 秒仅发送 3 个移动包（< 4），仍不误杀
    server += 7_000L;
    Signal threePackets = guard.evaluateFreeze(true, server, client, 3);
    check(threePackets.allowedEvent(), "窗口内仅 3 个移动包（<4）不应触发冻结误杀");
    check(guard.freezeViolationCount() == 0, "挂机低包量场景 freezeViolationCount 应为 0");
  }

  private static void verifyBoundaryThresholdAndReset() {
    // 精确边界：0.25 放行，0.24 检出；reset 后状态清空
    Signal passAtBoundary = L057_ClockFreezeGuard.evaluateWindowFreeze(true, 6000L, 1500L, 4);
    check(passAtBoundary.allowedEvent(), "推进比恰好 0.25 应放行");

    Signal failBelowBoundary = L057_ClockFreezeGuard.evaluateWindowFreeze(true, 6000L, 1440L, 4);
    check(failBelowBoundary.kind() == Signal.Kind.CLOCK, "推进比 0.24 (<0.25) 应检出 CLOCK");

    Signal skipNoExplicit = L057_ClockFreezeGuard.evaluateWindowFreeze(false, 6000L, 0L, 60);
    check(skipNoExplicit.allowedEvent(), "无显式时间戳窗口应直接放行");

    L057_ClockFreezeGuard guard = new L057_ClockFreezeGuard();
    guard.evaluateFreeze(true, 0L, 1000L, 1);
    guard.evaluateFreeze(true, 6000L, 1000L, 4);
    check(guard.freezeViolationCount() == 1, "触发一次冻结后计数应为 1");
    guard.reset();
    check(guard.freezeViolationCount() == 0 && !guard.shouldBlockCleanWindowDecay(), "reset 后状态应清零");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
