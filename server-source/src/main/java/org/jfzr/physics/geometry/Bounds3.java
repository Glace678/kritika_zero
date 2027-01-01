// 【模块职责】为闭合三维包围盒给出合并、表面积和扫掠进入时刻。
// 【上游入口与下游输出】SahBvh 与 StaticConvexScene 用它做宽相筛选。
// 【线程模型与不变量】不可变；扩盒用移动半长，未交时返回无穷。
// 【安全修改指南（供人类与轻量 AI 阅读）】边界接触不能被当成不入盒，覆盖静止轴和切边。

package org.jfzr.physics.geometry;

/**
 * Closed AABB in metres. Slab queries return an included ray time in seconds or +infinity.
 * A swept axis-aligned box is tested by expanding the target by the moving box half extents.
 */
public record Bounds3(Vec3 min, Vec3 max) {
    public Bounds3 {
        if (min.x() > max.x() || min.y() > max.y() || min.z() > max.z()) {
            throw new IllegalArgumentException("inverted bounds");
        }
    }

    public Bounds3 merge(Bounds3 other) {
        return new Bounds3(
                new Vec3(Math.min(min.x(), other.min.x()),
                        Math.min(min.y(), other.min.y()), Math.min(min.z(), other.min.z())),
                new Vec3(Math.max(max.x(), other.max.x()),
                        Math.max(max.y(), other.max.y()), Math.max(max.z(), other.max.z())));
    }

    public double area() {
        double x = max.x() - min.x();
        double y = max.y() - min.y();
        double z = max.z() - min.z();
        double area = 2 * ((x * y + y * z) + z * x);
        if (Double.isFinite(area)) {
            return area;
        }
        return overflowSafeArea();
    }

    private double overflowSafeArea() {
        double hx = max.x() * 0.5 - min.x() * 0.5;
        double hy = max.y() * 0.5 - min.y() * 0.5;
        double hz = max.z() * 0.5 - min.z() * 0.5;
        int positiveAxes = 0;
        if (hx > 0) {
            positiveAxes++;
        }
        if (hy > 0) {
            positiveAxes++;
        }
        if (hz > 0) {
            positiveAxes++;
        }
        if (positiveAxes < 2) {
            return 0.0;
        }
        double quarterArea = 2 * ((hx * hy + hy * hz) + hz * hx);
        if (Double.isFinite(quarterArea)) {
            return quarterArea * 4.0;
        }
        return Double.POSITIVE_INFINITY;
    }

    double maxHalfExtent() {
        double hx = max.x() * 0.5 - min.x() * 0.5;
        double hy = max.y() * 0.5 - min.y() * 0.5;
        double hz = max.z() * 0.5 - min.z() * 0.5;
        return Math.max(hx, Math.max(hy, hz));
    }

    double normalizedArea(double halfScale) {
        double nx = (max.x() * 0.5 - min.x() * 0.5) / halfScale;
        double ny = (max.y() * 0.5 - min.y() * 0.5) / halfScale;
        double nz = (max.z() * 0.5 - min.z() * 0.5) / halfScale;
        return 2 * ((nx * ny + ny * nz) + nz * nx);
    }

    public double centroid(int axis) {
        return min.coordinate(axis) * 0.5 + max.coordinate(axis) * 0.5;
    }

    public double entryTime(Sweep sweep, double limit) {
        // Test the stationary slabs first: a parallel miss needs no divisions.
        double xLow = min.x() - sweep.halfExtent.x() - sweep.origin.x();
        double xHigh = max.x() + sweep.halfExtent.x() - sweep.origin.x();
        double vx = sweep.velocity.x();
        if (outsideStationary(xLow, xHigh, min.x(), max.x(), sweep.halfExtent.x(), sweep.origin.x(), vx)) {
            return Double.POSITIVE_INFINITY;
        }
        double yLow = min.y() - sweep.halfExtent.y() - sweep.origin.y();
        double yHigh = max.y() + sweep.halfExtent.y() - sweep.origin.y();
        double vy = sweep.velocity.y();
        if (outsideStationary(yLow, yHigh, min.y(), max.y(), sweep.halfExtent.y(), sweep.origin.y(), vy)) {
            return Double.POSITIVE_INFINITY;
        }
        double zLow = min.z() - sweep.halfExtent.z() - sweep.origin.z();
        double zHigh = max.z() + sweep.halfExtent.z() - sweep.origin.z();
        double vz = sweep.velocity.z();
        if (outsideStationary(zLow, zHigh, min.z(), max.z(), sweep.halfExtent.z(), sweep.origin.z(), vz)) {
            return Double.POSITIVE_INFINITY;
        }
        double entry = Math.max(0, Math.max(
                entryAxis(xLow, xHigh, min.x(), max.x(), sweep.halfExtent.x(), sweep.origin.x(), vx),
                Math.max(
                        entryAxis(yLow, yHigh, min.y(), max.y(), sweep.halfExtent.y(), sweep.origin.y(), vy),
                        entryAxis(zLow, zHigh, min.z(), max.z(), sweep.halfExtent.z(), sweep.origin.z(), vz))));
        double exit = Math.min(limit, Math.min(
                exitAxis(xLow, xHigh, min.x(), max.x(), sweep.halfExtent.x(), sweep.origin.x(), vx),
                Math.min(
                        exitAxis(yLow, yHigh, min.y(), max.y(), sweep.halfExtent.y(), sweep.origin.y(), vy),
                        exitAxis(zLow, zHigh, min.z(), max.z(), sweep.halfExtent.z(), sweep.origin.z(), vz))));
        if (entry > exit) {
            return Double.POSITIVE_INFINITY;
        }
        return entry;
    }

    private static boolean outsideStationary(double low, double high, double minBound, double maxBound,
                                             double half, double origin, double speed) {
        if (speed != 0.0) {
            return false;
        }
        if (!Double.isFinite(low) || !Double.isFinite(high)) {
            low = minBound * 0.25 - half * 0.25 - origin * 0.25;
            high = maxBound * 0.25 + half * 0.25 - origin * 0.25;
        }
        return low > 0.0 || high < 0.0;
    }

    private static double entryAxis(double low, double high, double minBound, double maxBound,
                                    double half, double origin, double speed) {
        if (speed > 0) {
            return slabTime(low, minBound, -half, origin, speed);
        }
        if (speed < 0) {
            return slabTime(high, maxBound, half, origin, speed);
        }
        return Double.NEGATIVE_INFINITY;
    }

    private static double exitAxis(double low, double high, double minBound, double maxBound,
                                   double half, double origin, double speed) {
        if (speed > 0) {
            return slabTime(high, maxBound, half, origin, speed);
        }
        if (speed < 0) {
            return slabTime(low, minBound, -half, origin, speed);
        }
        return Double.POSITIVE_INFINITY;
    }

    static double slabTime(double diff, double bound, double signedHalf, double origin, double speed) {
        if (Double.isFinite(diff)) {
            return diff / speed;
        }
        // 三个有限操作数按精确 2 的幂 0.25 缩放，确保 |scaledDiff| <= 0.75 * Double.MAX_VALUE 不溢出。
        double scaledDiff = bound * 0.25 + signedHalf * 0.25 - origin * 0.25;
        double scaledSpeed = speed * 0.25;
        if (scaledSpeed != 0.0) {
            return scaledDiff / scaledSpeed;
        }
        if (scaledDiff == 0.0) {
            return 0.0;
        }
        return (scaledDiff > 0.0) == (speed > 0.0)
                ? Double.POSITIVE_INFINITY
                : Double.NEGATIVE_INFINITY;
    }

    static double safeDivide(double numerator, double denominator, double rawDenominator) {
        if (denominator != 0.0) {
            return numerator / denominator;
        }
        if (numerator == 0.0) {
            return 0.0;
        }
        return (numerator > 0.0) == (rawDenominator > 0.0)
                ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
    }

    public record Sweep(Vec3 origin, Vec3 velocity, Vec3 halfExtent, double duration) {
        public Sweep {
            if (!Double.isFinite(duration) || duration < 0
                    || halfExtent.x() < 0 || halfExtent.y() < 0 || halfExtent.z() < 0) {
                throw new IllegalArgumentException("invalid sweep");
            }
        }
    }
}
