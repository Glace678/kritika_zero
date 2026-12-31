// 【模块职责】实弹验证 L057_VerticalRatchetGuard 对遁地、棘轮爬升、原地悬浮及冲刺/击飞超时浮空的 100% 检出与正常玩法 0 误杀。
// 【上游入口与下游输出】独立 main 入口驱动 L057_VerticalRatchetGuard 静态与实例校验，输出各攻防场景与模糊测试断言汇总。
// 【线程模型与不变量】纯内存单线程确定性种子执行，不依赖外部网络或数据库，所有用例独立构造守卫实例。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例需保持确定性种子并同步覆盖正常对照，不得放宽任何越界断言。

package org.jfzr.redteam.fuzz;

import java.util.SplittableRandom;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.Signal.Kind;
import org.jfzr.physics.Vec;
import org.jfzr.redteam.guards.L057_VerticalRatchetGuard;
import org.jfzr.redteam.guards.L057_VerticalRatchetGuard.GroundState;

public final class L057_VerticalBypassFuzzTest {
  private static final Authority LEGACY_DASH_AUTHORITY =
      new Authority(600.0, 1.5, 1.2, 2400.0, 600.0, 1000L);
  private static final Authority LEGACY_KNOCKBACK_AUTHORITY =
      new Authority(600.0, 1.5, 1.2, 2400.0, 1800.0, 3000L);
  private static final Authority STANDARD_JUMP_AUTHORITY =
      new Authority(600.0, 1.0, 1.0, 0.0, 600.0, 0L, L057_VerticalRatchetGuard.GRAVITY_CM_S2);

  private static int assertions;

  public static void main(String[] args) {
    testInstantUndergroundClip1msMinus9999();
    testGradualUndergroundClipAndSceneMinFloor();
    testAlternatingPlus2AndFlatStepRatchetToY80();
    testInPlacePlus005HoverToY20();
    testDashAndKnockbackOvertimeFloatDetection();
    testStaticWiringHelpers();
    testLegitimateNormalJumpZeroFalsePositive();
    testLegitimateContinuousStairsAndDownhillZeroFalsePositive();
    testLegitimateKnockbackLaunchAndFreeFallZeroFalsePositive();
    testDeterministicFuzzMatrix();
    System.out.println(
        "ALL L057_VerticalBypassFuzzTest CASES PASSED (" + assertions + " assertions)");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
  }

  private static L057_VerticalRatchetGuard freshGuard() {
    L057_VerticalRatchetGuard guard = new L057_VerticalRatchetGuard();
    Signal init =
        guard.observe(
            0L, Vec.ZERO, L057_VerticalRatchetGuard.DEFAULT_AUTHORITY_CM, Transition.STAGE_ENTRY);
    check(init.allowedEvent(), "stage entry anchor");
    return guard;
  }

  private static void testInstantUndergroundClip1msMinus9999() {
    L057_VerticalRatchetGuard guard = freshGuard();
    Signal sig =
        guard.observe(
            1L,
            new Vec(0.0, -9999.0, 0.0),
            L057_VerticalRatchetGuard.DEFAULT_AUTHORITY_CM,
            Transition.NONE);
    check(!sig.allowedEvent(), "1ms instant drop to -9999 must be rejected");
    check(sig.kind() == Kind.GEOMETRY && sig.weight() == 85, "-9999 returns GEOMETRY(85)");
    check(guard.lastAccepted().equals(Vec.ZERO), "rejected -9999 must not commit position");
    check(guard.lastGroundedY() == 0.0, "rejected -9999 must not mutate lastGroundedY");
    System.out.println("PASS [T09-1]: 1ms -9999 instant underground clip 100% blocked");
  }

  private static void testGradualUndergroundClipAndSceneMinFloor() {
    L057_VerticalRatchetGuard guard = freshGuard();
    boolean blocked = false;
    for (int step = 1; step <= 25; step++) {
      long atMs = step * 50L;
      Vec next = new Vec(0.0, -step * 25.0, 0.0);
      Signal sig =
          guard.observe(
              atMs, next, L057_VerticalRatchetGuard.DEFAULT_AUTHORITY_CM, Transition.NONE);
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.GEOMETRY && sig.weight() == 85, "gradual clip returns GEOMETRY");
        blocked = true;
        break;
      }
    }
    check(blocked, "gradual underground clip below ground/sceneMinY blocked");

    // Non-finite coordinate injection must also be blocked safely via static negative-Y guard
    Signal nanSig = L057_VerticalRatchetGuard.validateNegativeY(0.0, Double.NaN, 0.0, 0.05, -500.0);
    check(!nanSig.allowedEvent() && nanSig.kind() == Kind.GEOMETRY, "NaN Y rejected as GEOMETRY");
    Signal infSig =
        L057_VerticalRatchetGuard.validateNegativeY(
            0.0, Double.NEGATIVE_INFINITY, 0.0, 0.05, -500.0);
    check(!infSig.allowedEvent() && infSig.kind() == Kind.GEOMETRY, "-Inf Y rejected as GEOMETRY");
    System.out.println("PASS [T09-2]: gradual underground clip & sceneMinY lower bound 100% blocked");
  }

  private static void testAlternatingPlus2AndFlatStepRatchetToY80() {
    for (long stepMs : new long[] {50L, 10L}) {
      L057_VerticalRatchetGuard guard = freshGuard();
      double x = 0.0;
      double y = 0.0;
      long t = 0L;
      boolean detected = false;
      for (int cycle = 1; cycle <= 40; cycle++) {
        // +2.0 slope packet with planar=4.0
        x += 4.0;
        y += 2.0;
        t += stepMs;
        Signal climb =
            guard.observe(
                t,
                new Vec(x, y, 0.0),
                L057_VerticalRatchetGuard.DEFAULT_AUTHORITY_CM,
                Transition.NONE);
        if (!climb.allowedEvent()) {
          check(climb.kind() == Kind.FLIGHT, "ratchet climb triggers FLIGHT at y=" + y);
          detected = true;
          break;
        }
        // Flat step (stepDy = 0.0) attempting to clear continuousSlopeGainY
        x += 4.0;
        t += stepMs;
        Signal flat =
            guard.observe(
                t,
                new Vec(x, y, 0.0),
                L057_VerticalRatchetGuard.DEFAULT_AUTHORITY_CM,
                Transition.NONE);
        if (!flat.allowedEvent()) {
          check(flat.kind() == Kind.FLIGHT, "ratchet flat-step triggers FLIGHT at y=" + y);
          detected = true;
          break;
        }
        check(
            guard.continuousSlopeGainY() > 0.0,
            "flat step must never clear continuousSlopeGainY (cycle=" + cycle + ")");
      }
      check(detected, "alternating +2.0 + flat-step ratchet to y=80 detected (dt=" + stepMs + "ms)");
      check(
          guard.lastGroundedY() <= L057_VerticalRatchetGuard.MAX_CONTINUOUS_SLOPE_GAIN_Y + 1e-6,
          "lastGroundedY capped at MAX_CONTINUOUS_SLOPE_GAIN_Y");
    }
    System.out.println("PASS [T09-3]: alternating +2.0 + flat-step ratchet (target y=80) 100% blocked");
  }

  private static void testInPlacePlus005HoverToY20() {
    L057_VerticalRatchetGuard guard = freshGuard();
    boolean detected = false;
    double y = 0.0;
    for (int step = 1; step <= 400; step++) {
      y = step * 0.05;
      long atMs = step * 50L;
      Signal sig =
          guard.observe(
              atMs,
              new Vec(0.0, y, 0.0),
              L057_VerticalRatchetGuard.DEFAULT_AUTHORITY_CM,
              Transition.NONE);
      check(
          guard.lastGroundedY() == 0.0,
          "in-place +0.05 hover must never raise lastGroundedY (step=" + step + ")");
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.FLIGHT, "in-place +0.05 hover returns FLIGHT");
        detected = true;
        break;
      }
    }
    check(detected, "in-place +0.05 hover targeting y=20 must be detected");
    System.out.println("PASS [T09-4]: in-place +0.05 hover (target y=20) 100% blocked");
  }

  private static void testDashAndKnockbackOvertimeFloatDetection() {
    L057_VerticalRatchetGuard dashGuard = freshGuard();
    double dashMaxAir = dashGuard.maxAllowedAirSeconds(LEGACY_DASH_AUTHORITY);
    check(
        dashMaxAir > 2.55 && dashMaxAir < 2.65,
        "legacy 6-arg DASH_AUTHORITY normalized to ~2.60s, got " + dashMaxAir);

    boolean dashCaught = false;
    for (int step = 1; step <= 80; step++) {
      long atMs = step * 50L;
      Signal sig = dashGuard.observe(atMs, new Vec(0.0, 100.0, 0.0), LEGACY_DASH_AUTHORITY, Transition.NONE);
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.FLIGHT && atMs <= 2750L, "DASH hover caught near 2.60s");
        dashCaught = true;
        break;
      }
    }
    check(dashCaught, "DASH overtime float detected");

    L057_VerticalRatchetGuard kbGuard = freshGuard();
    double kbMaxAir = kbGuard.maxAllowedAirSeconds(LEGACY_KNOCKBACK_AUTHORITY);
    check(
        kbMaxAir > 7.00 && kbMaxAir < 7.10,
        "legacy 6-arg KNOCKBACK_AUTHORITY normalized to ~7.05s, got " + kbMaxAir);

    boolean kbCaught = false;
    for (int step = 1; step <= 180; step++) {
      long atMs = step * 50L;
      Signal sig =
          kbGuard.observe(atMs, new Vec(0.0, 500.0, 0.0), LEGACY_KNOCKBACK_AUTHORITY, Transition.NONE);
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.FLIGHT && atMs <= 7200L, "KNOCKBACK hover caught near 7.05s");
        kbCaught = true;
        break;
      }
    }
    check(kbCaught, "KNOCKBACK overtime float detected (no longer 370.35s)");
    System.out.println("PASS [T09-5]: DASH (2.60s) & KNOCKBACK (7.05s) overtime float 100% blocked");
  }

  private static void testStaticWiringHelpers() {
    Signal neg = L057_VerticalRatchetGuard.validateNegativeY(0.0, -9999.0, 0.0, 0.001, -500.0);
    check(!neg.allowedEvent() && neg.kind() == Kind.GEOMETRY, "static validateNegativeY blocks -9999");

    Signal stairDown = L057_VerticalRatchetGuard.validateNegativeY(20.0, 0.0, 20.0, 0.05, -500.0);
    check(stairDown.allowedEvent(), "static validateNegativeY allows normal stair step down");

    // Verify nextGroundState blocks +0.05 hover and forbids stepDy=0 reset
    GroundState hover =
        L057_VerticalRatchetGuard.nextGroundState(
            0.0, 0.0, new Vec(0.0, 0.0, 0.0), new Vec(0.0, 0.05, 0.0), 0.0, false);
    check(hover.lastGroundedY() == 0.0, "nextGroundState blocks +0.05 ground raise");

    GroundState climbed =
        L057_VerticalRatchetGuard.nextGroundState(
            0.0, 0.0, new Vec(0.0, 0.0, 0.0), new Vec(4.0, 2.0, 0.0), 0.0, false);
    check(climbed.lastGroundedY() == 2.0 && climbed.continuousSlopeGainY() == 2.0, "valid slope step");

    GroundState flatAfterClimb =
        L057_VerticalRatchetGuard.nextGroundState(
            climbed.lastGroundedY(),
            climbed.continuousSlopeGainY(),
            new Vec(4.0, 2.0, 0.0),
            new Vec(8.0, 2.0, 0.0),
            2.0,
            false);
    check(
        flatAfterClimb.continuousSlopeGainY() == 2.0,
        "nextGroundState forbids stepDy=0 from clearing continuousSlopeGainY");

    GroundState descended =
        L057_VerticalRatchetGuard.nextGroundState(
            flatAfterClimb.lastGroundedY(),
            flatAfterClimb.continuousSlopeGainY(),
            new Vec(8.0, 2.0, 0.0),
            new Vec(12.0, 0.0, 0.0),
            2.0,
            false);
    check(descended.continuousSlopeGainY() == 0.0, "genuine descent decays continuousSlopeGainY");
    System.out.println("PASS [Wiring]: static 1-line wiring helpers verified");
  }

  private static void testLegitimateNormalJumpZeroFalsePositive() {
    L057_VerticalRatchetGuard guard = freshGuard();
    double v0 = 600.0;
    double g = L057_VerticalRatchetGuard.GRAVITY_CM_S2;
    for (int step = 1; step <= 26; step++) {
      long atMs = step * 50L;
      double t = atMs / 1000.0;
      double y = Math.max(0.0, v0 * t - 0.5 * g * t * t);
      Signal sig =
          guard.observe(atMs, new Vec(step * 15.0, y, 0.0), STANDARD_JUMP_AUTHORITY, Transition.NONE);
      check(sig.allowedEvent(), "normal parabolic jump step=" + step + " y=" + y);
    }
    check(guard.airStartMs() < 0L, "landed cleanly after normal jump");
    System.out.println("PASS [Control-1]: normal parabolic jump 0 false positives");
  }

  private static void testLegitimateContinuousStairsAndDownhillZeroFalsePositive() {
    L057_VerticalRatchetGuard guard = freshGuard();
    double x = 0.0;
    double y = 0.0;
    long t = 0L;
    // Climb 12 steps of +2.0 (total +24.0) with valid slope planar=5.0 >= 2*2.0
    for (int step = 1; step <= 12; step++) {
      x += 5.0;
      y += 2.0;
      t += 50L;
      Signal sig =
          guard.observe(
              t,
              new Vec(x, y, 0.0),
              L057_VerticalRatchetGuard.DEFAULT_AUTHORITY_CM,
              Transition.NONE);
      check(sig.allowedEvent(), "legitimate uphill stair step=" + step);
    }
    // Authoritative landing confirmation enables second flight of stairs
    guard.confirmGround(y);
    for (int step = 1; step <= 10; step++) {
      x += 5.0;
      y += 2.0;
      t += 50L;
      Signal sig =
          guard.observe(
              t,
              new Vec(x, y, 0.0),
              L057_VerticalRatchetGuard.DEFAULT_AUTHORITY_CM,
              Transition.NONE);
      check(sig.allowedEvent(), "second stair flight after confirmGround step=" + step);
    }
    // Walk down stairs / gentle downhill back to y = -100.0
    for (int step = 1; step <= 18; step++) {
      x += 20.0;
      y -= 8.0;
      t += 50L;
      Signal sig =
          guard.observe(
              t,
              new Vec(x, y, 0.0),
              L057_VerticalRatchetGuard.DEFAULT_AUTHORITY_CM,
              Transition.NONE);
      check(sig.allowedEvent(), "legitimate downhill stair step=" + step);
    }
    System.out.println("PASS [Control-2]: legitimate uphill stairs & downhill 0 false positives");
  }

  private static void testLegitimateKnockbackLaunchAndFreeFallZeroFalsePositive() {
    L057_VerticalRatchetGuard guard = freshGuard();
    double v0 = 1800.0;
    double g = L057_VerticalRatchetGuard.GRAVITY_CM_S2;
    double tApex = v0 / g;
    double hApex = (v0 * v0) / (2.0 * g);
    double floatSec = 2.5;
    long tMs = 0L;
    for (int step = 1; step <= 130; step++) {
      tMs = step * 50L;
      double t = tMs / 1000.0;
      double y;
      if (t <= tApex) {
        y = v0 * t - 0.5 * g * t * t;
      } else if (t <= tApex + floatSec) {
        y = hApex;
      } else {
        double tf = t - tApex - floatSec;
        y = Math.max(0.0, hApex - 0.5 * g * tf * tf);
      }
      Signal sig =
          guard.observe(
              tMs,
              new Vec(step * 12.0, y, 0.0),
              L057_VerticalRatchetGuard.KNOCKBACK_AUTHORITY_CM,
              Transition.NONE);
      check(sig.allowedEvent(), "legitimate knockback arc step=" + step + " t=" + t + " y=" + y);
    }
    check(guard.airStartMs() < 0L, "landed cleanly after knockback arc");
    System.out.println("PASS [Control-3]: knockback launch + float + free-fall landing 0 false positives");
  }

  private static void testDeterministicFuzzMatrix() {
    SplittableRandom rng = new SplittableRandom(2026057L);
    for (int trial = 0; trial < 200; trial++) {
      L057_VerticalRatchetGuard guard = freshGuard();
      double badY = -501.0 - rng.nextDouble(10_000.0);
      long dt = 1L + rng.nextLong(50L);
      Signal drop =
          guard.observe(
              dt,
              new Vec(0.0, badY, 0.0),
              L057_VerticalRatchetGuard.DEFAULT_AUTHORITY_CM,
              Transition.NONE);
      check(!drop.allowedEvent() && drop.kind() == Kind.GEOMETRY, "fuzz drop rejected trial=" + trial);

      double microDy = 0.01 + rng.nextDouble(0.045);
      GroundState gs =
          L057_VerticalRatchetGuard.nextGroundState(
              0.0, 0.0, Vec.ZERO, new Vec(0.0, microDy, 0.0), 0.0, false);
      check(gs.lastGroundedY() == 0.0, "fuzz micro-hover rejected trial=" + trial);
    }
    System.out.println("PASS [Fuzz]: 200 deterministic vertical exploit fuzz trials passed");
  }
}
