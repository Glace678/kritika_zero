// 【模块职责】验证 L057 垂直包络守卫对 T09 遁地/浮空/棘轮与 T12 击飞异常参数的 100% 拒收及合法动作 0 误杀。
// 【上游入口与下游输出】独立 main 入口运行全部红队对抗、模糊测试与阴性回归用例并输出断言统计。
// 【线程模型与不变量】纯内存单线程确定性种子执行，不依赖外部网络或数据库状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持确定性随机种子，新增用例后用 javac/java 直接运行验证全绿。

package org.jfzr.redteam.fuzz;

import java.util.SplittableRandom;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.Signal.Kind;
import org.jfzr.physics.KnockbackLaunchSolver;
import org.jfzr.physics.Vec;
import org.jfzr.redteam.guards.L057_VerticalEnvelopeGuard;

public final class MovementTeleportFuzzTest_PR1188 {
  private static final Authority DEFAULT_SCENE_AUTH =
      new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L);
  private static final Authority STANDARD_JUMP_AUTH =
      new Authority(600.0, 1.0, 1.0, 0.0, 600.0, 0L);

  private static int assertions;

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
  }

  private static L057_VerticalEnvelopeGuard freshAtOrigin() {
    L057_VerticalEnvelopeGuard guard = new L057_VerticalEnvelopeGuard();
    Signal start = guard.observe(0L, Vec.ZERO, DEFAULT_SCENE_AUTH, Transition.STAGE_ENTRY);
    check(start.allowedEvent(), "stage entry anchor");
    return guard;
  }

  private static void testT09SingleFrameUndergroundClip() {
    L057_VerticalEnvelopeGuard guard = freshAtOrigin();
    Signal sig = guard.observe(50L, new Vec(0.0, -9999.0, 0.0), DEFAULT_SCENE_AUTH, Transition.NONE);
    check(!sig.allowedEvent(), "T09 single-frame -9999 rejected");
    check(sig.kind() == Kind.GEOMETRY && sig.weight() == 85, "T09 -9999 returns GEOMETRY(85)");
    check(guard.lastAccepted().equals(Vec.ZERO), "T09 -9999 does not commit position");
  }

  private static void testT09GradualUndergroundClip() {
    L057_VerticalEnvelopeGuard guard = freshAtOrigin();
    boolean rejected = false;
    for (int step = 1; step <= 10; step++) {
      long atMs = step * 50L;
      Vec next = new Vec(0.0, -step * 50.0, 0.0);
      Signal sig = guard.observe(atMs, next, DEFAULT_SCENE_AUTH, Transition.NONE);
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.GEOMETRY && sig.weight() == 85, "gradual drop returns GEOMETRY(85)");
        rejected = true;
        break;
      }
    }
    check(rejected, "T09 gradual vertical drop below -350 rejected");
  }

  private static void testT09SkyFloatAndExtendedHover() {
    L057_VerticalEnvelopeGuard guard = freshAtOrigin();
    double maxAir = guard.maxAllowedAirSeconds(DEFAULT_SCENE_AUTH);
    check(maxAir > 2.55 && maxAir < 2.65, "max air time converged near 2.60s");
    double peakCap = guard.peakHeightCap(0.0, DEFAULT_SCENE_AUTH);
    check(peakCap > 183.5 && peakCap < 220.0, "peak cap converged near 183.5 + margin");

    // 20s +9000 sky float
    Signal skyHit =
        guard.observe(100L, new Vec(0.0, 9000.0, 0.0), DEFAULT_SCENE_AUTH, Transition.NONE);
    check(!skyHit.allowedEvent() && skyHit.kind() == Kind.FLIGHT, "T09 instant +9000 rejected");

    // Sustained 20s hover at +9000
    for (int s = 1; s <= 20; s++) {
      Signal holdSky =
          guard.observe(s * 1000L, new Vec(0.0, 9000.0, 0.0), DEFAULT_SCENE_AUTH, Transition.NONE);
      check(!holdSky.allowedEvent() && holdSky.kind() == Kind.FLIGHT, "T09 20s +9000 rejected");
    }

    // Low-altitude hover past 2.60s
    L057_VerticalEnvelopeGuard hoverGuard = freshAtOrigin();
    boolean hoverRejected = false;
    for (int step = 1; step <= 60; step++) {
      long atMs = step * 50L;
      Signal sig =
          hoverGuard.observe(atMs, new Vec(0.0, 80.0, 0.0), DEFAULT_SCENE_AUTH, Transition.NONE);
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.FLIGHT && atMs <= 2700L, "hover rejected by 2.60s bound");
        hoverRejected = true;
        break;
      }
    }
    check(hoverRejected, "T09 prolonged hover rejected");
  }

  private static void testT09AerialSpiralRatchet50Steps() {
    L057_VerticalEnvelopeGuard guard = freshAtOrigin();
    double radius = 12.0;
    double y = 0.0;
    int rejectedCount = 0;
    for (int step = 1; step <= 50; step++) {
      double angle = step * 0.35;
      double x = radius * Math.cos(angle) - radius;
      double z = radius * Math.sin(angle);
      y += 2.0;
      Signal sig = guard.observe(step * 50L, new Vec(x, y, z), DEFAULT_SCENE_AUTH, Transition.NONE);
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.FLIGHT, "spiral ratchet triggers FLIGHT");
        rejectedCount++;
      }
    }
    check(rejectedCount > 0, "T09 50-step aerial spiral ratchet blocked");
    check(
        guard.lastGroundedY() <= L057_VerticalEnvelopeGuard.MAX_UNCONFIRMED_CLIMB_Y + 1e-6,
        "lastGroundedY capped against spiral ratchet");
  }

  private static void testT12KnockbackHoldValidation() {
    double[] badHolds = {-1.0, -0.001, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    for (double badHold : badHolds) {
      boolean threw = false;
      try {
        L057_VerticalEnvelopeGuard.safeMotion(300.0, badHold, 100.0);
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      check(threw, "T12 safeMotion rejects hold=" + badHold);
    }

    boolean badUp = false;
    try {
      L057_VerticalEnvelopeGuard.safeMotion(Double.NaN, 0.036, 100.0);
    } catch (IllegalArgumentException expected) {
      badUp = true;
    }
    check(badUp, "T12 safeMotion rejects NaN up velocity");

    boolean badBack = false;
    try {
      L057_VerticalEnvelopeGuard.safeMotion(300.0, 0.036, Double.POSITIVE_INFINITY);
    } catch (IllegalArgumentException expected) {
      badBack = true;
    }
    check(badBack, "T12 safeMotion rejects infinite back velocity");

    boolean rawNegativeRejected = false;
    try {
      var raw = new KnockbackLaunchSolver.Motion(Vec.ZERO, new Vec(6.0, 3.0, 0.0), -1.0, false);
      L057_VerticalEnvelopeGuard.safeTick(raw, 0.01);
    } catch (IllegalArgumentException expected) {
      rawNegativeRejected = true;
    }
    check(rawNegativeRejected, "T12 safeTick rejects raw negative hold");

    boolean rawNanRejected = false;
    try {
      var raw = new KnockbackLaunchSolver.Motion(Vec.ZERO, new Vec(6.0, 3.0, 0.0), Double.NaN, false);
      L057_VerticalEnvelopeGuard.safeTick(raw, 0.01);
    } catch (IllegalArgumentException expected) {
      rawNanRejected = true;
    }
    check(rawNanRejected, "T12 safeTick rejects raw NaN hold");
  }

  private static void testNegativeStandardJump() {
    L057_VerticalEnvelopeGuard guard = freshAtOrigin();
    double v0 = 600.0;
    double g = L057_VerticalEnvelopeGuard.GRAVITY_SCENE;
    double totalAir = 2.0 * v0 / g; // ~1.223s
    for (int ms = 50; ms <= 1200; ms += 50) {
      double t = ms / 1000.0;
      double y = Math.max(0.0, v0 * t - 0.5 * g * t * t);
      Signal sig = guard.observe(ms, new Vec(t * 200.0, y, 0.0), STANDARD_JUMP_AUTH, Transition.NONE);
      check(sig.allowedEvent(), "standard jump allowed at t=" + t + " y=" + y);
    }
    Signal land =
        guard.observe(
            (long) Math.ceil(totalAir * 1000.0) + 50L,
            new Vec(260.0, 0.0, 0.0),
            STANDARD_JUMP_AUTH,
            Transition.NONE);
    check(land.allowedEvent(), "standard jump landing allowed");
    check(guard.airStartMs() < 0L, "air state cleared on landing");
  }

  private static void testNegativeAerialComboFloat() {
    L057_VerticalEnvelopeGuard guard = freshAtOrigin();
    double v0 = 600.0;
    double g = L057_VerticalEnvelopeGuard.GRAVITY_SCENE;
    double tApex = v0 / g;
    double hApex = (v0 * v0) / (2.0 * g);
    double floatSec = 1.0;

    for (int ms = 50; ms <= 2200; ms += 50) {
      double t = ms / 1000.0;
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
          guard.observe(ms, new Vec(t * 150.0, y, 0.0), DEFAULT_SCENE_AUTH, Transition.NONE);
      check(sig.allowedEvent(), "combo float allowed at t=" + t + " y=" + y);
    }
    Signal land =
        guard.observe(2300L, new Vec(350.0, 0.0, 0.0), DEFAULT_SCENE_AUTH, Transition.NONE);
    check(land.allowedEvent(), "combo float landing allowed");
  }

  private static void testNegativeNormalDownhillAndAuthorizedDrop() {
    L057_VerticalEnvelopeGuard guard = freshAtOrigin();
    double x = 0.0;
    double y = 0.0;
    // Walk down a 450-unit gentle slope (~21.8 deg: dy = -10, dx = 25 per 50ms)
    for (int step = 1; step <= 45; step++) {
      x += 25.0;
      y -= 10.0;
      Signal sig =
          guard.observe(step * 50L, new Vec(x, y, 0.0), DEFAULT_SCENE_AUTH, Transition.NONE);
      check(sig.allowedEvent(), "normal downhill step " + step + " allowed");
    }
    check(Math.abs(guard.lastGroundedY() - (-450.0)) < 1e-6, "downhill updates ground baseline");

    // Authorized stair/drop-platform transition exceeding 350 units
    Signal dropOk =
        guard.observe(
            2300L, new Vec(x + 20.0, -900.0, 0.0), DEFAULT_SCENE_AUTH, Transition.NONE, true);
    check(dropOk.allowedEvent(), "authorized drop transition allowed");
  }

  private static void testNegativeLegitimateKnockback() {
    KnockbackLaunchSolver.Motion motion = L057_VerticalEnvelopeGuard.safeMotion(3.0, 0.0, 6.0);
    int heldTicks = 0;
    for (int i = 0; i < 80; i++) {
      motion = L057_VerticalEnvelopeGuard.safeTick(motion, 0.01);
      if (motion.apexReached() && motion.hold() > 0.0) {
        heldTicks++;
      }
    }
    check(heldTicks >= 3, "legitimate knockback hangs at apex");
    check(motion.velocity().y() < -8.0, "legitimate knockback falls after apex");
  }

  private static void testFuzzExploitCorpus() {
    SplittableRandom rng = new SplittableRandom(0x0057BEEFL);
    for (int trial = 0; trial < 100; trial++) {
      L057_VerticalEnvelopeGuard guard = freshAtOrigin();
      double badUnderground = -(L057_VerticalEnvelopeGuard.MAX_DROP_BELOW_GROUND + 10.0 + rng.nextDouble(10_000.0));
      Signal under =
          guard.observe(50L, new Vec(0.0, badUnderground, 0.0), DEFAULT_SCENE_AUTH, Transition.NONE);
      check(!under.allowedEvent() && under.kind() == Kind.GEOMETRY, "fuzz underground rejected");

      double badSky = 300.0 + rng.nextDouble(9500.0);
      Signal sky = guard.observe(50L, new Vec(0.0, badSky, 0.0), DEFAULT_SCENE_AUTH, Transition.NONE);
      check(!sky.allowedEvent() && sky.kind() == Kind.FLIGHT, "fuzz sky teleport rejected");
    }
  }

  public static void main(String[] args) {
    testT09SingleFrameUndergroundClip();
    testT09GradualUndergroundClip();
    testT09SkyFloatAndExtendedHover();
    testT09AerialSpiralRatchet50Steps();
    testT12KnockbackHoldValidation();
    testNegativeStandardJump();
    testNegativeAerialComboFloat();
    testNegativeNormalDownhillAndAuthorizedDrop();
    testNegativeLegitimateKnockback();
    testFuzzExploitCorpus();
    System.out.println("MovementTeleportFuzzTest PASS assertions=" + assertions);
  }
}
