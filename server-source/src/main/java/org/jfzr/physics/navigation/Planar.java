package org.jfzr.physics.navigation;

import java.util.Comparator;

/** Exact-sign planar intersection helpers shared by the mesh and path diagnostics. */
public final class Planar {
    static final Comparator<Point2> POINT_ORDER = Comparator.comparingDouble(Point2::x)
        .thenComparingDouble(Point2::y);

    private Planar() {
    }

    public static boolean onSegment(Point2 point, Point2 start, Point2 end) {
        return ExactPredicates.orient2d(start, end, point) == 0
            && point.x() >= Math.min(start.x(), end.x())
            && point.x() <= Math.max(start.x(), end.x())
            && point.y() >= Math.min(start.y(), end.y())
            && point.y() <= Math.max(start.y(), end.y());
    }

    public static boolean crossProperly(Point2 first, Point2 second, Point2 third, Point2 fourth) {
        return ExactPredicates.orient2d(first, second, third)
            * ExactPredicates.orient2d(first, second, fourth) < 0
            && ExactPredicates.orient2d(third, fourth, first)
            * ExactPredicates.orient2d(third, fourth, second) < 0;
    }
}
