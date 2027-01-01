// 【模块职责】验证击退发射解算器的滞空边界、质量防溢出守卫与离散步进参数契约。
// 【上游入口与下游输出】直接调用 KnockbackLaunchSolver 的 Motion、impact 与 tick 公开入口。
// 【线程模型与不变量】单线程隔离测试，断言空参抛出 NullPointerException、越界数值抛出 IllegalArgumentException，合法区间保持速度上限与动量守恒。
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

  private static void expectNullPointer(Runnable action, String expectedMessage, String label) {
    assertions++;
    try {
      action.run();
    } catch (NullPointerException ex) {
      if (!expectedMessage.equals(ex.getMessage())) {
        throw new AssertionError(
            label + ": expected message '" + expectedMessage + "' got '" + ex.getMessage() + "'");
      }
      return;
    }
    throw new AssertionError(label + ": expected NullPointerException");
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
    expectNullPointer(
        () -> new Motion(null, velocity, 0.0, false), "position", "null position");
    expectNullPointer(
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
    expectNullPointer(
        () -> KnockbackLaunchSolver.impact(null, 10.0, false, false),
        "momentum",
        "null momentum");

    var extremeOverflow =
        KnockbackLaunchSolver.impact(new Vec(1e308, 0.0, 0.0), 1e-6, false, false);
    close(
        extremeOverflow.deltaVelocity().length(),
        KnockbackLaunchSolver.MAX_LAUNCH_SPEED,
        "scaled momentum overflow speed cap");
    close(
        extremeOverflow.deltaVelocity().x(),
        KnockbackLaunchSolver.MAX_LAUNCH_SPEED,
        "scaled momentum overflow x");
    close(extremeOverflow.deltaVelocity().y(), 0.0, "scaled momentum overflow y");
    close(extremeOverflow.deltaVelocity().z(), 0.0, "scaled momentum overflow z");
    check(
        Double.isFinite(extremeOverflow.absorbed().x())
            && Double.isFinite(extremeOverflow.absorbed().y())
            && Double.isFinite(extremeOverflow.absorbed().z()),
        "scaled momentum overflow absorbed components remain finite");
  }

  private static void impactMinMassAndConservation() {
    Vec minBoundaryMomentum = new Vec(1.0, 0.0, -2.0);
    var minBoundary = KnockbackLaunchSolver.impact(minBoundaryMomentum, 1e-6, false, false);
    double invSqrt5 = 1.0 / Math.sqrt(5.0);
    close(
        minBoundary.deltaVelocity().length(),
        KnockbackLaunchSolver.MAX_LAUNCH_SPEED,
        "mass = 1e-6 boundary speed cap");
    close(
        minBoundary.deltaVelocity().x(),
        KnockbackLaunchSolver.MAX_LAUNCH_SPEED * invSqrt5,
        "mass = 1e-6 boundary clamped x");
    close(minBoundary.deltaVelocity().y(), 0.0, "mass = 1e-6 boundary clamped y");
    close(
        minBoundary.deltaVelocity().z(),
        -2.0 * KnockbackLaunchSolver.MAX_LAUNCH_SPEED * invSqrt5,
        "mass = 1e-6 boundary clamped z");
    Vec minBoundaryReconstructed =
        minBoundary.deltaVelocity().scale(1e-6).add(minBoundary.absorbed());
    close(
        minBoundaryReconstructed.minus(minBoundaryMomentum).length(),
        0.0,
        "mass = 1e-6 boundary momentum conservation");

    Vec minBoundaryUnclampedMomentum = new Vec(1e-5, 0.0, -2e-5);
    var minBoundaryUnclamped =
        KnockbackLaunchSolver.impact(minBoundaryUnclampedMomentum, 1e-6, false, false);
    close(minBoundaryUnclamped.deltaVelocity().x(), 10.0, "mass = 1e-6 unclamped x");
    close(minBoundaryUnclamped.deltaVelocity().y(), 0.0, "mass = 1e-6 unclamped y");
    close(minBoundaryUnclamped.deltaVelocity().z(), -20.0, "mass = 1e-6 unclamped z");
    Vec minBoundaryUnclampedReconstructed =
        minBoundaryUnclamped.deltaVelocity().scale(1e-6).add(minBoundaryUnclamped.absorbed());
    close(
        minBoundaryUnclampedReconstructed.minus(minBoundaryUnclampedMomentum).length(),
        0.0,
        "mass = 1e-6 unclamped momentum conservation");

    Vec regular = new Vec(35.0, 70.0, -20.0);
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

    expectNullPointer(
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

  public static void main(String[] args) {
    motionHoldAndNullGuards();
    impactMassAndOverflowGuards();
    impactMinMassAndConservation();
    tickBoundaryGuards();
    System.out.println("L037KnockbackBoundaryTest PASS assertions=" + assertions);
  }
}
