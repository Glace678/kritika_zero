// 【模块职责】求移动轴对齐盒与障碍首次相交。
// 【上游入口与下游输出】ServerPhysicsWorld 和 LegacySweptScene 提交原点、位移、半径与 Box 列表。
// 【线程模型与不变量】纯查询；命中含时间和法向，候选索引不能取代此判决。
// 【安全修改指南（供人类与轻量 AI 阅读）】改容差先测跨越、切边和出边起步。

package org.jfzr.physics;

import java.util.List;
import java.util.Objects;

public final class SweptColliderCCD {
  public record Box(int id, Vec min, Vec max) {
    public Box {
      Objects.requireNonNull(min, "min");
      Objects.requireNonNull(max, "max");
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
    Objects.requireNonNull(origin, "origin");
    Objects.requireNonNull(delta, "delta");
    Objects.requireNonNull(half, "half");
    Objects.requireNonNull(obstacles, "obstacles");
    if (half.x() < 0 || half.y() < 0 || half.z() < 0) {
      throw new IllegalArgumentException("extent");
    }

    Hit best = null;
    for (var box : obstacles) {
      Objects.requireNonNull(box, "obstacle");
      var hit = against(origin, delta, half, box);
      if (hit != null
          && (best == null || hit.t < best.t || (hit.t == best.t && hit.id < best.id))) {
        best = hit;
      }
    }
    return best;
  }

  private static Hit against(Vec p, Vec d, Vec half, Box box) {
    double enter = Double.NEGATIVE_INFINITY;
    double exit = Double.POSITIVE_INFINITY;
    Vec normal = Vec.ZERO;
    boolean degenerateAxis = false;
    for (int i = 0; i < 3; i++) {
      double a = box.min.at(i) - half.at(i) - p.at(i);
      double end = box.max.at(i) + half.at(i) - p.at(i);
      double rawV = d.at(i);
      double v = rawV;
      if (!Double.isFinite(a) || !Double.isFinite(end)) {
        a = box.min.at(i) * 0.25 - half.at(i) * 0.25 - p.at(i) * 0.25;
        end = box.max.at(i) * 0.25 + half.at(i) * 0.25 - p.at(i) * 0.25;
        v = rawV * 0.25;
      }
      if (rawV == 0.0) {
        if (a > 0 || end < 0 || ((a == 0.0 || end == 0.0) && a != end)) {
          return null;
        }
        continue;
      }
      if (a == end) {
        degenerateAxis = true;
      }
      double t0 = safeDivide(a, v, rawV);
      double t1 = safeDivide(end, v, rawV);
      double near = Math.min(t0, t1);
      double far = Math.max(t0, t1);
      if (near > enter) {
        enter = near;
        normal = axisNormal(i, -Math.signum(rawV));
      }
      exit = Math.min(exit, far);
      if (exit < enter) {
        return null;
      }
    }
    if (exit < 0 || enter > 1 || (exit == 0 && !(enter == 0 && degenerateAxis))) {
      return null;
    }
    if (enter < 0 || normal.equals(Vec.ZERO)) {
      normal = mtvNormal(p, half, box);
    }

    return new Hit(box.id, Math.max(enter, 0), normal);
  }

  private static Vec mtvNormal(Vec p, Vec half, Box box) {
    double bestDepth = Double.POSITIVE_INFINITY;
    int bestAxis = 0;
    double bestSign = -1.0;
    for (int i = 0; i < 3; i++) {
      double a = box.min.at(i) - half.at(i) - p.at(i);
      double end = box.max.at(i) + half.at(i) - p.at(i);
      if (!Double.isFinite(a) || !Double.isFinite(end)) {
        a = box.min.at(i) * 0.25 - half.at(i) * 0.25 - p.at(i) * 0.25;
        end = box.max.at(i) * 0.25 + half.at(i) * 0.25 - p.at(i) * 0.25;
      }
      double distMin = Math.abs(a);
      double distMax = Math.abs(end);
      double depth = distMin <= distMax ? distMin : distMax;
      double sign = distMin <= distMax ? -1.0 : 1.0;
      if (depth < bestDepth) {
        bestDepth = depth;
        bestAxis = i;
        bestSign = sign;
      }
    }
    return axisNormal(bestAxis, bestSign);
  }

  private static double safeDivide(double num, double den, double rawDen) {
    if (den != 0.0) {
      return num / den;
    }
    if (num == 0.0) {
      return 0.0;
    }
    return (num > 0.0) == (rawDen > 0.0) ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
  }

  private static Vec axisNormal(int axis, double n) {
    double normalX = axis == 0 ? n : 0;
    double normalY = axis == 1 ? n : 0;
    double normalZ = axis == 2 ? n : 0;
    return new Vec(normalX, normalY, normalZ);
  }
}
