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
        return 2 * ((x * y + y * z) + z * x);
    }

    public double centroid(int axis) {
        return min.coordinate(axis) * 0.5 + max.coordinate(axis) * 0.5;
    }

    public double entryTime(Sweep sweep, double limit) {
        // Test the stationary slabs first: a parallel miss needs no divisions.
        double xLow = min.x() - sweep.halfExtent.x() - sweep.origin.x();
        double xHigh = max.x() + sweep.halfExtent.x() - sweep.origin.x();
        double yLow = min.y() - sweep.halfExtent.y() - sweep.origin.y();
        double yHigh = max.y() + sweep.halfExtent.y() - sweep.origin.y();
        double zLow = min.z() - sweep.halfExtent.z() - sweep.origin.z();
        double zHigh = max.z() + sweep.halfExtent.z() - sweep.origin.z();
        double vx = sweep.velocity.x();
        double vy = sweep.velocity.y();
        double vz = sweep.velocity.z();
        if (outsideStationary(xLow, xHigh, vx) || outsideStationary(yLow, yHigh, vy)
                || outsideStationary(zLow, zHigh, vz)) {
            return Double.POSITIVE_INFINITY;
        }
        double entry = Math.max(0, Math.max(entryAxis(xLow, xHigh, vx),
                Math.max(entryAxis(yLow, yHigh, vy), entryAxis(zLow, zHigh, vz))));
        double exit = Math.min(limit, Math.min(exitAxis(xLow, xHigh, vx),
                Math.min(exitAxis(yLow, yHigh, vy), exitAxis(zLow, zHigh, vz))));
        if (entry > exit) {
            return Double.POSITIVE_INFINITY;
        }
        return entry;
    }

    private static boolean outsideStationary(double low, double high, double speed) {
        return speed == 0 && (low > 0 || high < 0);
    }

    private static double entryAxis(double low, double high, double speed) {
        if (speed > 0) {
            return low / speed;
        }
        if (speed < 0) {
            return high / speed;
        }
        return Double.NEGATIVE_INFINITY;
    }

    private static double exitAxis(double low, double high, double speed) {
        if (speed > 0) {
            return high / speed;
        }
        if (speed < 0) {
            return low / speed;
        }
        return Double.POSITIVE_INFINITY;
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
