// 【模块职责】表示服务器物理三维位置、速度或位移。
// 【上游入口与下游输出】击退、流体与碰撞通过本值类型做加减和缩放。
// 【线程模型与不变量】值不可变；调用方自行保证单位与坐标轴一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要在运算里混入归一化或隐式单位转换。

package org.jfzr.physics;

public record Vec(double x, double y, double z) {
  public static final Vec ZERO = new Vec(0, 0, 0);

  public Vec {
    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
      throw new IllegalArgumentException("non-finite vector");
    }
  }

  public Vec add(Vec b) {
    return new Vec(x + b.x, y + b.y, z + b.z);
  }

  public Vec minus(Vec b) {
    return new Vec(x - b.x, y - b.y, z - b.z);
  }

  public Vec scale(double k) {
    return new Vec(x * k, y * k, z * k);
  }

  public double length() {
    return Math.hypot(Math.hypot(x, y), z);
  }

  public double planar() {
    return Math.hypot(x, z);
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
