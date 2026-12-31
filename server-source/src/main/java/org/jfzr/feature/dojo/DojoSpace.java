// 【模块职责】计算独立道场三维位置、可读墙面遮挡和小步移动。
// 【上下游】只接收道场所有者已提交的位置；返回新坐标，不创建实体或伤害。
// 【线程模型与不变量】不可变向量；离开练习范围或穿过可见墙体的移动不成立。
// 【修改指南】所有数值是教学地图的世界单位，不把它们当作原版模型或判定盒。
package org.jfzr.feature.dojo;

final class DojoSpace {
  record Point(double x, double y, double z) {
    Point {
      if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
        throw new IllegalArgumentException("finite practice coordinates required");
      }
    }

    Point add(Point b) {
      return new Point(x + b.x, y + b.y, z + b.z);
    }

    Point minus(Point b) {
      return new Point(x - b.x, y - b.y, z - b.z);
    }

    Point times(double n) {
      return new Point(x * n, y * n, z * n);
    }

    double norm() {
      double ax = Math.abs(x);
      double ay = Math.abs(y);
      double az = Math.abs(z);
      double max = Math.max(ax, Math.max(ay, az));
      if (max == 0) {
        return 0;
      }
      double sx = ax / max;
      double sy = ay / max;
      double sz = az / max;
      return max * Math.sqrt(sx * sx + sy * sy + sz * sz);
    }

    double distance(Point b) {
      return minus(b).norm();
    }

    Point limited(double maximum) {
      if (!Double.isFinite(maximum) || maximum < 0) {
        throw new IllegalArgumentException("finite non-negative limit required");
      }
      double max = Math.max(Math.abs(x), Math.max(Math.abs(y), Math.abs(z)));
      if (max == 0) {
        return this;
      }
      double sx = x / max;
      double sy = y / max;
      double sz = z / max;
      double unitNorm = Math.sqrt(sx * sx + sy * sy + sz * sz);
      if (max <= maximum / unitNorm) {
        return this;
      }
      return new Point(
          (sx / unitNorm) * maximum, (sy / unitNorm) * maximum, (sz / unitNorm) * maximum);
    }

    Point floorUnit() {
      double len = Math.hypot(x, z);
      if (len == 0) {
        return new Point(1, 0, 0);
      }
      return new Point(x / len, 0, z / len);
    }
  }

  static final Point ZERO = new Point(0, 0, 0);
  private boolean wall;

  boolean hasWall() {
    return wall;
  }

  void wall(boolean enabled) {
    wall = enabled;
  }

  boolean sight(Point a, Point b) {
    if (a == null || b == null) {
      return false;
    }
    if (!inBounds(a, 0) || !inBounds(b, 0)) {
      return false;
    }
    return !wall || !blocked(a, b, 0);
  }

  boolean free(Point from, Point to, double radius) {
    if (from == null || to == null || !Double.isFinite(radius) || radius < 0) {
      return false;
    }
    if (!inBounds(from, radius) || !inBounds(to, radius)) {
      return false;
    }
    return !wall || !blocked(from, to, radius);
  }

  private static boolean inBounds(Point p, double radius) {
    return Math.abs(p.x()) + radius <= 16
        && Math.abs(p.z()) + radius <= 16
        && p.y() >= 0
        && p.y() <= 6;
  }

  // 教学墙体是 x=[2,2.35]、z=[-1.1,1.1]、y=[0,2]，线段正好穿墙才挡住。
  private static boolean blocked(Point a, Point b, double pad) {
    double[] time = {0, 1};
    return slab(a.x, b.x, 2 - pad, 2.35 + pad, time)
        && slab(a.y, b.y, 0, 2 + pad, time)
        && slab(a.z, b.z, -1.1 - pad, 1.1 + pad, time);
  }

  private static boolean slab(double start, double stop, double low, double high, double[] time) {
    double delta = stop - start;
    if (Math.abs(delta) < 1e-10) {
      return start >= low && start <= high;
    }
    double a = (low - start) / delta, b = (high - start) / delta;
    time[0] = Math.max(time[0], Math.min(a, b));
    time[1] = Math.min(time[1], Math.max(a, b));
    return time[0] <= time[1];
  }
}
