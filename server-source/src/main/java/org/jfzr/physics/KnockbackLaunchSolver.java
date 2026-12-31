// 【模块职责】计算受击后的动量分配、滞空与速度推进。
// 【上游入口与下游输出】impact 接收质量和破韧状态，tick 对 Motion 进行离散推进。
// 【线程模型与不变量】输入输出是值对象，不共享房间状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】改步长先验证时间、护甲吸收和顶点边界。

package org.jfzr.physics;

public final class KnockbackLaunchSolver {
  public record Motion(Vec position, Vec velocity, double hold, boolean apexReached) {
    public Motion {
      if (position == null) {
        throw new IllegalArgumentException("position");
      }
      if (velocity == null) {
        throw new IllegalArgumentException("velocity");
      }
      if (!Double.isFinite(hold) || hold < 0.0 || hold > 1.0) {
        throw new IllegalArgumentException("hold");
      }
    }
  }

  public record Exchange(Vec deltaVelocity, Vec absorbed) {}

  private static final double MIN_MASS = 1e-6;

  private KnockbackLaunchSolver() {}

  public static Exchange impact(Vec momentum, double mass, boolean armored, boolean broken) {
    if (momentum == null) {
      throw new IllegalArgumentException("momentum");
    }
    if (!Double.isFinite(mass) || mass < MIN_MASS) {
      throw new IllegalArgumentException("mass");
    }

    double share = armored && !broken ? .12 : 1;
    double factor = share / mass;
    double dx = momentum.x() * factor;
    double dy = momentum.y() * factor;
    double dz = momentum.z() * factor;
    if (!Double.isFinite(factor)
        || !Double.isFinite(dx)
        || !Double.isFinite(dy)
        || !Double.isFinite(dz)) {
      throw new IllegalArgumentException("mass");
    }
    return new Exchange(new Vec(dx, dy, dz), momentum.scale(1 - share));
  }

  public static Motion tick(Motion motion, double dt) {
    if (motion == null) {
      throw new IllegalArgumentException("motion");
    }
    if (!(dt > 0 && dt <= .1)) {
      throw new IllegalArgumentException("physics step");
    }

    Vec v = motion.velocity;
    double up = v.y(), hold = motion.hold, move = dt, dy = 0;
    boolean apex = motion.apexReached;
    if (!apex && up > 0) {
      double rise = Math.min(move, up / 12.);
      dy = up * rise - 6 * rise * rise;
      up -= rise * 12;
      move -= rise;
      if (up <= 1e-8) {
        apex = true;
        hold = .036;
        up = 0;
      }
    }
    double still = Math.min(hold, move);
    hold -= still;
    move -= still;
    dy += up * move - 9 * move * move;
    up -= 18 * move;
    double attenuation = Math.exp(-4.5 * dt);
    Vec dp = new Vec(v.x() * (1 - attenuation) / 4.5, dy, v.z() * (1 - attenuation) / 4.5);
    return new Motion(
        motion.position.add(dp), new Vec(v.x() * attenuation, up, v.z() * attenuation), hold, apex);
  }
}
