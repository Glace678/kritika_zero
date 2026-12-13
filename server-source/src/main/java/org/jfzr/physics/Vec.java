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
