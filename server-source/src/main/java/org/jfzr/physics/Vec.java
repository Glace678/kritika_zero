// 【模块职责】表示服务器物理三维位置、速度或位移。
// 【上游入口与下游输出】击退、流体与碰撞通过本值类型做加减和缩放。
// 【线程模型与不变量】值不可变；调用方自行保证单位与坐标轴一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要在运算里混入归一化或隐式单位转换。

package org.jfzr.physics;

import java.util.Objects;

public record Vec(double x, double y, double z) {
  public static final Vec ZERO = new Vec(0, 0, 0);

  public Vec {
    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
      throw new IllegalArgumentException("non-finite vector");
    }
  }

  public static Vec sanitize(double x, double y, double z) {
    double cx = sanitizeComponent(x);
    double cy = sanitizeComponent(y);
    double cz = sanitizeComponent(z);
    if (cx == 0.0 && cy == 0.0 && cz == 0.0) {
      return ZERO;
    }
    return new Vec(cx, cy, cz);
  }

  private static double sanitizeComponent(double value) {
    if (!Double.isFinite(value) || value == 0.0) {
      return 0.0;
    }
    return value;
  }

  public Vec add(Vec b) {
    Objects.requireNonNull(b, "vector");
    return new Vec(x + b.x, y + b.y, z + b.z);
  }

  public Vec minus(Vec b) {
    Objects.requireNonNull(b, "vector");
    return new Vec(x - b.x, y - b.y, z - b.z);
  }

  public Vec scale(double k) {
    return new Vec(x * k, y * k, z * k);
  }

  public double length() {
    double max = maxAbs();
    if (max == 0.0) {
      return 0.0;
    }
    double sx = x / max;
    double sy = y / max;
    double sz = z / max;
    double result = max * Math.sqrt(sx * sx + sy * sy + sz * sz);
    if (!Double.isFinite(result)) {
      return Double.MAX_VALUE;
    }
    return result;
  }

  public Vec normalizeOrZero() {
    double max = maxAbs();
    if (max == 0.0) {
      return ZERO;
    }
    double sx = x / max;
    double sy = y / max;
    double sz = z / max;
    double scaledLen = Math.sqrt(sx * sx + sy * sy + sz * sz);
    if (!Double.isFinite(scaledLen) || scaledLen == 0.0) {
      return ZERO;
    }
    return new Vec(sx / scaledLen, sy / scaledLen, sz / scaledLen);
  }

  public Vec clampMagnitude(double maxLen) {
    if (!(maxLen > 0.0)) {
      return ZERO;
    }
    double max = maxAbs();
    if (max == 0.0) {
      return ZERO;
    }
    double sx = x / max;
    double sy = y / max;
    double sz = z / max;
    double scaledLen = Math.sqrt(sx * sx + sy * sy + sz * sz);
    if (!Double.isFinite(scaledLen) || scaledLen == 0.0) {
      return ZERO;
    }
    if (scaledLen <= maxLen / max) {
      return this;
    }
    return new Vec(
        (sx / scaledLen) * maxLen,
        (sy / scaledLen) * maxLen,
        (sz / scaledLen) * maxLen);
  }

  private double maxAbs() {
    return Math.max(Math.abs(x), Math.max(Math.abs(y), Math.abs(z)));
  }

  public double planar() {
    double max = Math.max(Math.abs(x), Math.abs(z));
    if (max == 0.0) {
      return 0.0;
    }
    double sx = x / max;
    double sz = z / max;
    double result = max * Math.sqrt(sx * sx + sz * sz);
    if (!Double.isFinite(result)) {
      return Double.MAX_VALUE;
    }
    return result;
  }

  public double at(int i) {
    return switch (i) {
      case 0 -> x;
      case 1 -> y;
      case 2 -> z;
      default -> throw new IllegalArgumentException();
    };
  }
}
