// 【模块职责】计算受击后的动量分配、浮空连击衰减、滞空、重力递增与受身保底推进。
// 【上游入口与下游输出】impact/applyAirHit 接收动量与质量输出受限速度/姿态，tick 离散推进 Motion。
// 【线程模型与不变量】输入输出均为不可变值对象，不共享房间状态；速度不超过 MAX_LAUNCH_SPEED，浮空高度受 MAX_AIR_HEIGHT 与受身保底约束。
// 【安全修改指南（供人类与轻量 AI 阅读）】改步长或上限前先验证 PhysicsAuthorityRegressionTest 与 L037KnockbackJuggleTest。

package org.jfzr.physics;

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
      requireNonNullArg(position, "position");
      requireNonNullArg(velocity, "velocity");
      if (!Double.isFinite(hold) || hold < 0.0 || hold > 1.0) {
        throw new IllegalArgumentException("hold");
      }
      if (juggleCount < 0) {
        throw new IllegalArgumentException("juggleCount");
      }
    }

    public Motion(Vec position, Vec velocity, double hold, boolean apexReached) {
      this(position, velocity, hold, apexReached, 0, false);
    }
  }

  public record Exchange(Vec deltaVelocity, Vec absorbed) {}

  private static final double MIN_MASS = 1e-6;

  private KnockbackLaunchSolver() {}

  public static Exchange impact(Vec momentum, double mass, boolean armored, boolean broken) {
    requireNonNullArg(momentum, "momentum");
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
      Vec candidate = new Vec(dx, dy, dz);
      if (candidate.length() <= MAX_LAUNCH_SPEED) {
        return new Exchange(candidate, momentum.scale(1.0 - share));
      }
    }

    Vec deltaVelocity =
        momentum.normalizeOrZero().scale(MAX_LAUNCH_SPEED).clampMagnitude(MAX_LAUNCH_SPEED);
    Vec absorbed = momentum.minus(deltaVelocity.scale(mass));
    return new Exchange(deltaVelocity, absorbed);
  }

  public static Motion applyAirHit(
      Motion current, Vec momentum, double mass, boolean armored, boolean broken) {
    requireNonNullArg(current, "current");
    Vec dv = impact(momentum, mass, armored, broken).deltaVelocity();

    if (current.recoveryProtected()) {
      return protectMotion(current, current.juggleCount());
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
    requireNonNullArg(motion, "motion");
    if (!(dt > 0.0 && dt <= 0.1)) {
      throw new IllegalArgumentException("physics step");
    }

    Vec pos = motion.position();
    Vec v = motion.velocity();
    int juggleCount = motion.juggleCount();
    boolean recovery =
        motion.recoveryProtected()
            || juggleCount >= MAX_JUGGLE_COUNT
            || pos.y() >= MAX_AIR_HEIGHT;
    boolean apex = recovery || motion.apexReached();
    double hold = recovery ? 0.0 : motion.hold();
    double up = recovery ? Math.min(v.y(), 0.0) : v.y();

    RiseStep step =
        !apex && up > 0.0
            ? advanceRise(pos.y(), up, hold, dt, juggleCount)
            : new RiseStep(0.0, up, hold, dt, apex, recovery);

    double still = Math.min(step.hold(), step.move());
    double nextHold = step.hold() - still;
    double fallTime = step.move() - still;
    double fallGravity = fallGravityFor(juggleCount);
    double dy = finiteClamp(step.dy() + step.up() * fallTime - 0.5 * fallGravity * fallTime * fallTime);
    double nextUp = finiteClamp(step.up() - fallGravity * fallTime);

    double attenuation = Math.exp(-4.5 * dt);
    double horizFactor = (1.0 - attenuation) / 4.5;
    double dx = finiteClamp(v.x() * horizFactor);
    double dz = finiteClamp(v.z() * horizFactor);
    Vec nextPosition =
        new Vec(saturateAdd(pos.x(), dx), saturateAdd(pos.y(), dy), saturateAdd(pos.z(), dz));
    Vec nextVelocity =
        new Vec(finiteClamp(v.x() * attenuation), nextUp, finiteClamp(v.z() * attenuation));
    return new Motion(
        nextPosition, nextVelocity, nextHold, step.apex(), juggleCount, step.recovery());
  }

  private static RiseStep advanceRise(
      double startY, double up, double hold, double dt, int juggleCount) {
    double rise = Math.min(dt, up / BASE_RISE_GRAVITY);
    double riseDy = up * rise - 0.5 * BASE_RISE_GRAVITY * rise * rise;
    if (startY + riseDy >= MAX_AIR_HEIGHT) {
      double remainingHeight = Math.max(0.0, MAX_AIR_HEIGHT - startY);
      double ratio = (2.0 * BASE_RISE_GRAVITY * remainingHeight) / up;
      double q = ratio / up;
      double root = q >= 1.0 ? 0.0 : Math.sqrt(1.0 - q);
      double tCap = (2.0 * remainingHeight) / (up * (1.0 + root));
      if (!Double.isFinite(tCap)) {
        tCap = 0.0;
      }
      tCap = Math.min(rise, Math.max(0.0, tCap));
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
    int clampedJuggle = Math.min(Math.max(0, juggleCount), MAX_JUGGLE_COUNT);
    Vec clampedVelocity =
        new Vec(
            current.velocity().x(),
            Math.min(current.velocity().y(), 0.0),
            current.velocity().z());
    return new Motion(current.position(), clampedVelocity, 0.0, true, clampedJuggle, true);
  }

  private static double apexHoldFor(int juggleCount) {
    if (juggleCount >= MAX_JUGGLE_COUNT) {
      return 0.0;
    }
    return BASE_APEX_HOLD * (1.0 - (double) juggleCount / MAX_JUGGLE_COUNT);
  }

  private static double fallGravityFor(int juggleCount) {
    int effective = Math.min(Math.max(0, juggleCount), MAX_JUGGLE_COUNT);
    return BASE_FALL_GRAVITY * (1.0 + FALL_GRAVITY_JUGGLE_STEP * effective);
  }

  private static Vec clampSpeed(Vec velocity, double maxSpeed) {
    return velocity.clampMagnitude(maxSpeed);
  }

  private static <T> T requireNonNullArg(T value, String name) {
    if (value == null) {
      throw new IllegalArgumentException(name);
    }
    return value;
  }

  private static double finiteClamp(double value) {
    if (Double.isFinite(value)) {
      return value;
    }
    if (Double.isNaN(value)) {
      return 0.0;
    }
    return value > 0.0 ? Double.MAX_VALUE : -Double.MAX_VALUE;
  }

  private static double saturateAdd(double a, double b) {
    return finiteClamp(a + b);
  }
}
