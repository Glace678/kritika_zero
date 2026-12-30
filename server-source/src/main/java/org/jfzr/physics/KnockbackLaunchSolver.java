// 【模块职责】计算受击后的动量分配、滞空与速度推进。
// 【上游入口与下游输出】impact 接收质量和破韧状态，tick 对 Motion 进行离散推进。
// 【线程模型与不变量】输入输出是值对象，不共享房间状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】改步长先验证时间、护甲吸收和顶点边界。

package org.jfzr.physics;

public final class KnockbackLaunchSolver {
  public record Motion(Vec position, Vec velocity, double hold, boolean apexReached) {
    public Motion {
      if (position == null || velocity == null || !Double.isFinite(hold) || hold < 0.0) {
        throw new IllegalArgumentException("motion");
      }
    }
  }

  public record Exchange(Vec deltaVelocity, Vec absorbed) {}

  private KnockbackLaunchSolver() {}

  public static Exchange impact(Vec momentum, double mass, boolean armored, boolean broken) {
    if (momentum == null) {
      throw new IllegalArgumentException("momentum");
    }
    if (!(mass > 0.0) || !Double.isFinite(mass) || !Double.isFinite(1.0 / mass)) {
      throw new IllegalArgumentException("mass");
    }

    double share = armored && !broken ? .12 : 1;
    return new Exchange(momentum.scale(share / mass), momentum.scale(1 - share));
  }

  public static Motion tick(Motion motion, double dt) {
    if (motion == null || !(dt > 0 && dt <= .1)) {
      throw new IllegalArgumentException(motion == null ? "motion" : "physics step");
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
