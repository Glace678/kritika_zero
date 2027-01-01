// 【模块职责】验证击退发射解算器的滞空边界、质量防溢出守卫与离散步进参数契约。
// 【上游入口与下游输出】直接调用 KnockbackLaunchSolver 的 Motion、impact 与 tick 公开入口。
// 【线程模型与不变量】单线程隔离测试，断言非法输入抛出明确 IllegalArgumentException，合法区间保持动量守恒与有限输出。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅覆盖边界与回归契约，不弱化既有物理不变量断言。

package org.jfzr.zenith;

import org.jfzr.physics.KnockbackLaunchSolver;
import org.jfzr.physics.KnockbackLaunchSolver.Motion;
import org.jfzr.physics.Vec;

public final class L037KnockbackBoundaryTest {
  private static int assertions;

  private L037KnockbackBoundaryTest() {}

  private static void check(boolean valid, String label) {
    assertions++;
    if (!valid) {
      throw new AssertionError(label);
    }
  }

  private static void close(double actual, double expected, String label) {
    check(
        Double.isFinite(actual) && Math.abs(actual - expected) < 1e-7,
        label + ": expected " + expected + " got " + actual);
  }

  private static void expectIllegalArgument(Runnable action, String expectedMessage, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      if (!expectedMessage.equals(ex.getMessage())) {
        throw new AssertionError(
            label + ": expected message '" + expectedMessage + "' got '" + ex.getMessage() + "'");
      }
      return;
    }
    throw new AssertionError(label + ": expected IllegalArgumentException");
  }

  private static void motionHoldAndNullGuards() {
    Vec origin = Vec.ZERO;
    Vec velocity = new Vec(3, 5, -2);

    expectIllegalArgument(
        () -> new Motion(origin, velocity, -100.0, false), "hold", "negative hold -100");
    expectIllegalArgument(
        () -> new Motion(origin, velocity, -1e-9, false), "hold", "slightly negative hold");
    expectIllegalArgument(
        () -> new Motion(origin, velocity, Double.POSITIVE_INFINITY, false),
        "hold",
        "positive infinity hold");
    expectIllegalArgument(
        () -> new Motion(origin, velocity, Double.NEGATIVE_INFINITY, false),
        "hold",
        "negative infinity hold");
    expectIllegalArgument(
        () -> new Motion(origin, velocity, Double.NaN, false), "hold", "NaN hold");
    expectIllegalArgument(
        () -> new Motion(origin, velocity, 1.0001, false), "hold", "hold above upper bound");
    expectIllegalArgument(
        () -> new Motion(null, velocity, 0.0, false), "position", "null position");
    expectIllegalArgument(
        () -> new Motion(origin, null, 0.0, false), "velocity", "null velocity");

    Motion zeroHold = new Motion(origin, velocity, 0.0, false);
    check(zeroHold.hold() == 0.0, "hold = 0.0 allowed");
    Motion apexHold = new Motion(origin, velocity, 0.036, true);
    close(apexHold.hold(), 0.036, "hold = 0.036 allowed");
    Motion maxHold = new Motion(origin, velocity, 1.0, true);
    close(maxHold.hold(), 1.0, "hold = 1.0 allowed");
  }

  private static void impactMassAndOverflowGuards() {
    Vec withZeroComponent = new Vec(10.0, 0.0, -5.0);
    Vec regular = new Vec(35.0, 70.0, -20.0);

    expectIllegalArgument(
        () -> KnockbackLaunchSolver.impact(withZeroComponent, Double.MIN_VALUE, false, false),
        "mass",
        "Double.MIN_VALUE unarmored with zero component");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.impact(withZeroComponent, Double.MIN_VALUE, true, false),
        "mass",
        "Double.MIN_VALUE armored with zero component");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.impact(regular, 0.0, false, false), "mass", "mass = 0");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.impact(regular, -1.0, false, false), "mass", "mass = -1");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.impact(regular, Double.NaN, false, false),
        "mass",
        "mass = NaN");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.impact(regular, Double.POSITIVE_INFINITY, false, false),
        "mass",
        "mass = +Infinity");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.impact(regular, Double.NEGATIVE_INFINITY, false, false),
        "mass",
        "mass = -Infinity");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.impact(regular, 1e-7, false, false),
        "mass",
        "mass below 1e-6 threshold");
    var hugeAxis = KnockbackLaunchSolver.impact(new Vec(1e308, 0.0, 0.0), 1e-6, false, false);
    close(hugeAxis.deltaVelocity().x(), KnockbackLaunchSolver.MAX_LAUNCH_SPEED, "1e308 momentum x clamped to MAX_LAUNCH_SPEED");
    close(hugeAxis.deltaVelocity().y(), 0.0, "1e308 momentum y stays 0");
    close(hugeAxis.deltaVelocity().z(), 0.0, "1e308 momentum z stays 0");
    check(
        hugeAxis.deltaVelocity().length() <= KnockbackLaunchSolver.MAX_LAUNCH_SPEED + 1e-9,
        "1e308 momentum speed capped <= 100.0");

    var saturatedDiag =
        KnockbackLaunchSolver.impact(new Vec(1.5e308, 1.5e308, 1.5e308), 1.0, false, false);
    double diagExpected = KnockbackLaunchSolver.MAX_LAUNCH_SPEED / Math.sqrt(3.0);
    close(saturatedDiag.deltaVelocity().x(), diagExpected, "saturated diagonal x capped");
    close(saturatedDiag.deltaVelocity().y(), diagExpected, "saturated diagonal y capped");
    close(saturatedDiag.deltaVelocity().z(), diagExpected, "saturated diagonal z capped");
    check(
        saturatedDiag.deltaVelocity().length() <= KnockbackLaunchSolver.MAX_LAUNCH_SPEED + 1e-9,
        "saturated (1.5e308,1.5e308,1.5e308) speed capped <= 100.0");

    expectIllegalArgument(
        () -> KnockbackLaunchSolver.impact(null, 10.0, false, false),
        "momentum",
        "null momentum");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.applyAirHit(null, regular, 10.0, false, false),
        "current",
        "null current in applyAirHit");

    Vec minBoundaryMomentum = new Vec(1.0, 0.0, -2.0);
    var minBoundary = KnockbackLaunchSolver.impact(minBoundaryMomentum, 1e-6, false, false);
    double minBoundaryScale = KnockbackLaunchSolver.MAX_LAUNCH_SPEED / Math.sqrt(5.0);
    close(minBoundary.deltaVelocity().x(), minBoundaryScale, "mass = 1e-6 boundary x clamped");
    close(minBoundary.deltaVelocity().y(), 0.0, "mass = 1e-6 boundary y clamped");
    close(minBoundary.deltaVelocity().z(), -2.0 * minBoundaryScale, "mass = 1e-6 boundary z clamped");
    check(
        minBoundary.deltaVelocity().length() <= KnockbackLaunchSolver.MAX_LAUNCH_SPEED + 1e-9,
        "mass = 1e-6 boundary speed capped <= 100.0");
    Vec minBoundaryReconstructed =
        minBoundary.deltaVelocity().scale(1e-6).add(minBoundary.absorbed());
    close(
        minBoundaryReconstructed.minus(minBoundaryMomentum).length(),
        0.0,
        "mass = 1e-6 momentum conservation");

    for (double mass : new double[] {1.0, 10.0, 35.0, 70.0, 120.0}) {
      for (boolean armored : new boolean[] {false, true}) {
        for (boolean broken : new boolean[] {false, true}) {
          var exchange = KnockbackLaunchSolver.impact(regular, mass, armored, broken);
          double share = armored && !broken ? 0.12 : 1.0;
          close(exchange.deltaVelocity().x(), 35.0 * share / mass, "deltaVelocity.x mass=" + mass);
          close(exchange.deltaVelocity().y(), 70.0 * share / mass, "deltaVelocity.y mass=" + mass);
          close(exchange.deltaVelocity().z(), -20.0 * share / mass, "deltaVelocity.z mass=" + mass);
          Vec reconstructed = exchange.deltaVelocity().scale(mass).add(exchange.absorbed());
          close(reconstructed.minus(regular).length(), 0.0, "momentum conservation mass=" + mass);
        }
      }
    }
  }

  private static void tickBoundaryGuards() {
    Motion valid = new Motion(Vec.ZERO, new Vec(6.0, 3.0, 0.0), 0.0, false);

    expectIllegalArgument(
        () -> KnockbackLaunchSolver.tick(null, 0.01), "motion", "null motion in tick");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.tick(valid, 0.0), "physics step", "dt = 0");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.tick(valid, -0.01), "physics step", "dt < 0");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.tick(valid, 0.11), "physics step", "dt > 0.1");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.tick(valid, Double.NaN), "physics step", "dt = NaN");
    expectIllegalArgument(
        () -> KnockbackLaunchSolver.tick(valid, Double.POSITIVE_INFINITY),
        "physics step",
        "dt = +Infinity");

    Motion held = new Motion(Vec.ZERO, new Vec(2.0, 0.0, 0.0), 1.0, true);
    Motion stepped = KnockbackLaunchSolver.tick(held, 0.1);
    close(stepped.hold(), 0.9, "max hold decrements cleanly by dt");
    close(stepped.position().y(), 0.0, "held entity does not fall while hold > dt");
    check(stepped.hold() >= 0.0 && stepped.hold() <= 1.0, "hold remains within [0, 1]");
  }

  private static void extremeRiseAndJuggleOverflowGuards() {
    Motion hugeRise = new Motion(Vec.ZERO, new Vec(0.0, 1e200, 0.0), 0.0, false);
    Motion steppedRise = KnockbackLaunchSolver.tick(hugeRise, 0.01);
    check(steppedRise.apexReached(), "up = 1e200 triggers apex");
    check(steppedRise.recoveryProtected(), "up = 1e200 triggers recovery protection");
    check(
        steppedRise.position().y() <= KnockbackLaunchSolver.MAX_AIR_HEIGHT + 1e-9,
        "up = 1e200 stays within MAX_AIR_HEIGHT");
    check(steppedRise.velocity().y() <= 0.0, "up = 1e200 stops upward velocity");

    Motion extremePos =
        new Motion(new Vec(Double.MAX_VALUE, 0.0, 0.0), new Vec(1e308, 0.0, 0.0), 0.0, true);
    Motion steppedExtremePos = KnockbackLaunchSolver.tick(extremePos, 0.01);
    check(
        Double.isFinite(steppedExtremePos.position().x())
            && Double.isFinite(steppedExtremePos.velocity().x()),
        "extreme position + horizontal velocity saturates finitely");

    Motion maxJuggleFall =
        new Motion(new Vec(0.0, 3.0, 0.0), Vec.ZERO, 0.0, true, Integer.MAX_VALUE, false);
    Motion capJuggleFall =
        new Motion(
            new Vec(0.0, 3.0, 0.0),
            Vec.ZERO,
            0.0,
            true,
            KnockbackLaunchSolver.MAX_JUGGLE_COUNT,
            false);
    Motion steppedMaxJuggle = KnockbackLaunchSolver.tick(maxJuggleFall, 0.01);
    Motion steppedCapJuggle = KnockbackLaunchSolver.tick(capJuggleFall, 0.01);
    close(
        steppedMaxJuggle.velocity().y(),
        steppedCapJuggle.velocity().y(),
        "Integer.MAX_VALUE juggleCount fall velocity capped at MAX_JUGGLE_COUNT");
    close(
        steppedMaxJuggle.position().y(),
        steppedCapJuggle.position().y(),
        "Integer.MAX_VALUE juggleCount fall position capped at MAX_JUGGLE_COUNT");
    close(steppedMaxJuggle.velocity().y(), -54.0 * 0.01, "fall gravity capped at 54.0 m/s^2");

    Motion maxJuggleAir =
        new Motion(Vec.ZERO, Vec.ZERO, 0.0, false, Integer.MAX_VALUE, false);
    Motion afterHit =
        KnockbackLaunchSolver.applyAirHit(
            maxJuggleAir, new Vec(0.0, 100.0, 0.0), 10.0, false, false);
    check(afterHit.recoveryProtected(), "applyAirHit at Integer.MAX_VALUE triggers recovery");
    check(
        afterHit.juggleCount() == KnockbackLaunchSolver.MAX_JUGGLE_COUNT,
        "applyAirHit saturates juggleCount at MAX_JUGGLE_COUNT without int wraparound");
  }

  public static void main(String[] args) {
    motionHoldAndNullGuards();
    impactMassAndOverflowGuards();
    tickBoundaryGuards();
    extremeRiseAndJuggleOverflowGuards();
    System.out.println("L037KnockbackBoundaryTest PASS assertions=" + assertions);
  }
}
