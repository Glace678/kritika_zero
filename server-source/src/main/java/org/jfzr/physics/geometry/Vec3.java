// 【模块职责】提供连续凸体算法所用的不可变三维向量。
// 【上游入口与下游输出】Gjk、Bounds3、Convex 与协议坐标适配调用基本运算。
// 【线程模型与不变量】具体读数和单位由调用方保留，不携带角色身份。
// 【安全修改指南（供人类与轻量 AI 阅读）】改归一化先核验零向量与退化面处理。

package org.jfzr.physics.geometry;

/** Three-vector arithmetic. Positions use metres; unit directions are dimensionless. */
public record Vec3(double x, double y, double z) {
    public static final Vec3 ZERO = new Vec3(0, 0, 0);
    public static final Vec3 X = new Vec3(1, 0, 0);
    private static final double SAFE_NORM_SQ_MIN = 1e-150;
    private static final double SAFE_NORM_SQ_MAX = 1e150;

    public Vec3 {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            throw new IllegalArgumentException("non-finite vector");
        }
    }

    public Vec3 plus(Vec3 other) {
        return new Vec3(x + other.x, y + other.y, z + other.z);
    }

    public Vec3 minus(Vec3 other) {
        return new Vec3(x - other.x, y - other.y, z - other.z);
    }

    public Vec3 times(double scalar) {
        return new Vec3(x * scalar, y * scalar, z * scalar);
    }

    public double dot(Vec3 other) {
        return (x * other.x + y * other.y) + z * other.z;
    }

    public Vec3 cross(Vec3 other) {
        return new Vec3(y * other.z - z * other.y, z * other.x - x * other.z, x * other.y - y * other.x);
    }

    public double normSquared() {
        return dot(this);
    }

    double maxAbsComponent() {
        return Math.max(Math.abs(x), Math.max(Math.abs(y), Math.abs(z)));
    }

    public double norm() {
        double squared = normSquared();
        if (squared >= SAFE_NORM_SQ_MIN && squared <= SAFE_NORM_SQ_MAX) {
            return Math.sqrt(squared);
        }
        double maxAbs = maxAbsComponent();
        if (maxAbs == 0) {
            return 0.0;
        }
        int shift = -Math.getExponent(maxAbs);
        double sx = Math.scalb(x, shift);
        double sy = Math.scalb(y, shift);
        double sz = Math.scalb(z, shift);
        double scaledNorm = Math.sqrt((sx * sx + sy * sy) + sz * sz);
        return Math.scalb(scaledNorm, -shift);
    }

    public Vec3 normalized() {
        double squared = normSquared();
        if (squared >= SAFE_NORM_SQ_MIN && squared <= SAFE_NORM_SQ_MAX) {
            return times(1 / Math.sqrt(squared));
        }
        double maxAbs = maxAbsComponent();
        if (maxAbs == 0) {
            throw new IllegalArgumentException("zero direction");
        }
        int shift = -Math.getExponent(maxAbs);
        double sx = Math.scalb(x, shift);
        double sy = Math.scalb(y, shift);
        double sz = Math.scalb(z, shift);
        double scaledNorm = Math.sqrt((sx * sx + sy * sy) + sz * sz);
        return new Vec3(sx / scaledNorm, sy / scaledNorm, sz / scaledNorm);
    }

    public double coordinate(int axis) {
        return switch (axis) {
            case 0 -> x;
            case 1 -> y;
            case 2 -> z;
            default -> throw new IllegalArgumentException("axis");
        };
    }
}
