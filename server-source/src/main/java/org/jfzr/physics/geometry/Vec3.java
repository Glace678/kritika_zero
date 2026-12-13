package org.jfzr.physics.geometry;

/** Three-vector arithmetic. Positions use metres; unit directions are dimensionless. */
public record Vec3(double x, double y, double z) {
    public static final Vec3 ZERO = new Vec3(0, 0, 0);
    public static final Vec3 X = new Vec3(1, 0, 0);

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

    public double norm() {
        return Math.sqrt(normSquared());
    }

    public Vec3 normalized() {
        double length = norm();
        if (!(length > 0)) {
            throw new IllegalArgumentException("zero direction");
        }
        return times(1 / length);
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
