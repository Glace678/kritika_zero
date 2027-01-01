// 【模块职责】计算受击后的动量分配、浮空连击衰减、滞空、重力递增与受身保底推进。
// 【上游入口与下游输出】impact/applyAirHit 接收动量与质量输出受限速度/姿态，tick 离散推进 Motion。
// 【线程模型与不变量】输入输出均为不可变值对象，不共享房间状态；速度不超过 MAX_LAUNCH_SPEED，浮空高度受 MAX_AIR_HEIGHT 与受身保底约束。
// 【安全修改指南（供人类与轻量 AI 阅读）】改步长或上限前先验证 PhysicsAuthorityRegressionTest 与 L037KnockbackJuggleTest。

package org.jfzr.physics;

import java.util.Objects;

public final class KnockbackLaunchSolver {
  public static final double MAX_LAUNCH_SPEED = 100.0;
  public static final double MAX_AIR_HEIGHT = 6.0;
  public static final int MAX_JUGGLE_COUNT = 8;
  public static final double JUGGLE_DECAY_BASE = 0.75;
  public static final double BASE_RISE_GRAVITY = 12.0;
  public static final double BASE_FALL_GRAVITY = 18.0;
  public static final double FALL_GRAVITY_JUGGLE_STEP = 0.25;
  public static final double BASE_APEX_HOLD = 0.036;

  public record Motion(
      Vec position,
      Vec velocity,
      double hold,
      boolean apexReached,
      int juggleCount,
      boolean recoveryProtected) {
    public Motion {
      Objects.requireNonNull(position, "position");
      Objects.requireNonNull(velocity, "velocity");
      if (!Double.isFinite(hold) || hold < 0.0 || hold > 1.0) {
        throw new IllegalArgumentException("hold");
      }
      if (juggleCount < 0) {
        throw new IllegalArgumentException("juggleCount");
      }
      juggleCount = Math.min(juggleCount, MAX_JUGGLE_COUNT);
    }

    public Motion(Vec position, Vec velocity, double hold, boolean apexReached) {
      this(position, velocity, hold, apexReached, 0, false);
    }
  }

  public record Exchange(Vec deltaVelocity, Vec absorbed) {}

  private static final double MIN_MASS = 1e-6;

  private KnockbackLaunchSolver() {}

  public static Exchange impact(Vec momentum, double mass, boolean armored, boolean broken) {
    Objects.requireNonNull(momentum, "momentum");
    if (!Double.isFinite(mass) || mass < MIN_MASS) {
      throw new IllegalArgumentException("mass");
    }

    double share = armored && !broken ? 0.12 : 1.0;
    double momentumLen = momentum.length();
    if (momentumLen == 0.0) {
      return new Exchange(Vec.ZERO, Vec.ZERO);
    }

    double rawSpeed = (momentumLen * share) / mass;
    if (rawSpeed <= MAX_LAUNCH_SPEED) {
      double factor = share / mass;
      double dx = momentum.x() * factor, dy = momentum.y() * factor, dz = momentum.z() * factor;
      if (!Double.isFinite(factor) || !Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)) {
        throw new IllegalArgumentException("mass");
      }
      return new Exchange(new Vec(dx, dy, dz), momentum.scale(1.0 - share));
    }

    Vec deltaVelocity =
        new Vec(
            (momentum.x() / momentumLen) * MAX_LAUNCH_SPEED,
            (momentum.y() / momentumLen) * MAX_LAUNCH_SPEED,
            (momentum.z() / momentumLen) * MAX_LAUNCH_SPEED);
    Vec absorbed = momentum.minus(deltaVelocity.scale(mass));
    return new Exchange(deltaVelocity, absorbed);
  }

  public static Motion applyAirHit(
      Motion current, Vec momentum, double mass, boolean armored, boolean broken) {
    Objects.requireNonNull(current, "current");
    Vec dv = impact(momentum, mass, armored, broken).deltaVelocity();

    if (current.recoveryProtected()) {
      return protectMotion(current, Math.min(current.juggleCount(), MAX_JUGGLE_COUNT));
    }

    if (dv.y() <= 0.0) {
      Vec nextVelocity = clampSpeed(current.velocity().add(dv), MAX_LAUNCH_SPEED);
      boolean apex = current.apexReached() || nextVelocity.y() <= 0.0;
      double hold = dv.y() < 0.0 ? 0.0 : current.hold();
      return new Motion(
          current.position(), nextVelocity, hold, apex, current.juggleCount(), false);
    }

    int nextJuggle =
        current.juggleCount() >= MAX_JUGGLE_COUNT ? MAX_JUGGLE_COUNT : current.juggleCount() + 1;
    if (nextJuggle >= MAX_JUGGLE_COUNT || current.position().y() >= MAX_AIR_HEIGHT) {
      return protectMotion(current, nextJuggle);
    }

    double decay = Math.pow(JUGGLE_DECAY_BASE, nextJuggle);
    double nextVy = Math.max(0.0, current.velocity().y()) + dv.y() * decay;
    Vec combined =
        new Vec(current.velocity().x() + dv.x(), nextVy, current.velocity().z() + dv.z());
    Vec nextVelocity = clampSpeed(combined, MAX_LAUNCH_SPEED);
    return new Motion(current.position(), nextVelocity, 0.0, false, nextJuggle, false);
  }

  private record RiseStep(
      double dy, double up, double hold, double move, boolean apex, boolean recovery) {}

  public static Motion tick(Motion motion, double dt) {
    Objects.requireNonNull(motion, "motion");
    if (!(dt > 0.0 && dt <= 0.1)) {
      throw new IllegalArgumentException("physics step");
    }

    Vec v = motion.velocity();
    int juggleCount = motion.juggleCount();
    boolean recovery =
        motion.recoveryProtected()
            || juggleCount >= MAX_JUGGLE_COUNT
            || motion.position().y() >= MAX_AIR_HEIGHT;
    boolean apex = recovery || motion.apexReached();
    double hold = recovery ? 0.0 : motion.hold();
    double up = recovery ? Math.min(v.y(), 0.0) : v.y();

    RiseStep step =
        !apex && up > 0.0
            ? advanceRise(motion.position().y(), up, hold, dt, juggleCount)
            : new RiseStep(0.0, up, hold, dt, apex, recovery);

    double still = Math.min(step.hold(), step.move());
    double nextHold = step.hold() - still;
    double fallTime = step.move() - still;
    double fallGravity = fallGravityFor(juggleCount);
    double dy = step.dy() + step.up() * fallTime - 0.5 * fallGravity * fallTime * fallTime;
    double nextUp = step.up() - fallGravity * fallTime;

    double attenuation = Math.exp(-4.5 * dt);
    Vec dp =
        new Vec(v.x() * (1.0 - attenuation) / 4.5, dy, v.z() * (1.0 - attenuation) / 4.5);
    Vec nextVelocity = new Vec(v.x() * attenuation, nextUp, v.z() * attenuation);
    return new Motion(
        motion.position().add(dp), nextVelocity, nextHold, step.apex(), juggleCount, step.recovery());
  }

  private static RiseStep advanceRise(
      double startY, double up, double hold, double dt, int juggleCount) {
    double rise = Math.min(dt, up / BASE_RISE_GRAVITY);
    double riseDy = up * rise - 0.5 * BASE_RISE_GRAVITY * rise * rise;
    if (startY + riseDy >= MAX_AIR_HEIGHT) {
      double remainingHeight = Math.max(0.0, MAX_AIR_HEIGHT - startY);
      double ratio = ((2.0 * BASE_RISE_GRAVITY * remainingHeight) / up) / up;
      double denom = 1.0 + Math.sqrt(Math.max(0.0, 1.0 - ratio));
      double rawTCap = (2.0 * remainingHeight / up) / denom;
      double tCap = Math.max(0.0, Math.min(rise, rawTCap));
      return new RiseStep(remainingHeight, 0.0, 0.0, dt - tCap, true, true);
    }

    double nextUp = up - rise * BASE_RISE_GRAVITY;
    double remainingMove = dt - rise;
    if (nextUp <= 1e-8) {
      return new RiseStep(riseDy, 0.0, apexHoldFor(juggleCount), remainingMove, true, false);
    }
    return new RiseStep(riseDy, nextUp, hold, remainingMove, false, false);
  }

  private static Motion protectMotion(Motion current, int juggleCount) {
    Vec clampedVelocity =
        new Vec(
            current.velocity().x(),
            Math.min(current.velocity().y(), 0.0),
            current.velocity().z());
    return new Motion(current.position(), clampedVelocity, 0.0, true, juggleCount, true);
  }

  private static double apexHoldFor(int juggleCount) {
    if (juggleCount >= MAX_JUGGLE_COUNT) {
      return 0.0;
    }
    return BASE_APEX_HOLD * (1.0 - (double) juggleCount / MAX_JUGGLE_COUNT);
  }

  private static double fallGravityFor(int juggleCount) {
    int effectiveJuggle = Math.min(Math.max(juggleCount, 0), MAX_JUGGLE_COUNT);
    return BASE_FALL_GRAVITY * (1.0 + FALL_GRAVITY_JUGGLE_STEP * effectiveJuggle);
  }

  private static Vec clampSpeed(Vec velocity, double maxSpeed) {
    double speed = velocity.length();
    if (speed <= maxSpeed || speed == 0.0) {
      return velocity;
    }
    return velocity.scale(maxSpeed / speed);
  }
}
