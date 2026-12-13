package org.jfzr.physics.navigation;

/** Planar navigation coordinate, in the same units as the input map. */
public record Point2(double x, double y) {
    public Point2 {
        if (!Double.isFinite(x) || !Double.isFinite(y)) {
            throw new IllegalArgumentException("Non-finite navigation coordinate");
        }
        if (x == 0.0) {
            x = 0.0;
        }
        if (y == 0.0) {
            y = 0.0;
        }
    }

    public double distance(Point2 other) {
        return Math.hypot(x - other.x, y - other.y);
    }
}
