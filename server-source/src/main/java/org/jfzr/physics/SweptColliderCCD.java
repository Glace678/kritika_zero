// 【模块职责】求移动轴对齐盒与障碍首次相交。
// 【上游入口与下游输出】ServerPhysicsWorld 和 LegacySweptScene 提交原点、位移、半径与 Box 列表。
// 【线程模型与不变量】纯查询；命中含时间和法向，候选索引不能取代此判决。
// 【安全修改指南（供人类与轻量 AI 阅读）】改容差先测跨越、切边和出边起步。

package org.jfzr.physics;

import java.util.List;

public final class SweptColliderCCD {
  public record Box(int id, Vec min, Vec max) {
    public Box {
      for (int i = 0; i < 3; i++) {
        if (min.at(i) > max.at(i)) {
          throw new IllegalArgumentException("bounds");
        }
      }
    }
  }

  public record Hit(int id, double t, Vec normal) {}

  private SweptColliderCCD() {}

  public static Hit first(Vec origin, Vec delta, Vec half, List<Box> obstacles) {
    if (half.x() < 0 || half.y() < 0 || half.z() < 0) {
      throw new IllegalArgumentException("extent");
    }

    Hit best = null;
    for (var box : obstacles) {
      var hit = against(origin, delta, half, box);
      if (hit != null
          && (best == null || hit.t < best.t || (hit.t == best.t && hit.id < best.id))) {
        best = hit;
      }
    }
    return best;
  }

  private static Hit against(Vec p, Vec d, Vec half, Box box) {
    double enter = Double.NEGATIVE_INFINITY, exit = Double.POSITIVE_INFINITY;
    Vec normal = Vec.ZERO;
    for (int i = 0; i < 3; i++) {
      double a = box.min.at(i) - half.at(i) - p.at(i), end = box.max.at(i) + half.at(i) - p.at(i);
      double v = d.at(i);
      if (Math.abs(v) < 1e-12) {
        if (a > 0 || end < 0) {
          return null;
        }

        continue;
      }
      double near = Math.min(a / v, end / v), far = Math.max(a / v, end / v);
      if (near > enter) {
        enter = near;
        double n = -Math.signum(v);
        double normalX = i == 0 ? n : 0;
        double normalY = i == 1 ? n : 0;
        double normalZ = i == 2 ? n : 0;
        normal = new Vec(normalX, normalY, normalZ);
      }
      exit = Math.min(exit, far);
      if (exit < enter) {
        return null;
      }
    }
    if (exit <= 0 || enter > 1) {
      return null;
    }

    return new Hit(box.id, Math.max(enter, 0), normal);
  }
}
