// 【模块职责】拒绝影响三角化的无效多边形边界与洞环。
// 【上游入口与下游输出】ConstrainedDelaunay 调用，输出可保护的边界边集合。
// 【线程模型与不变量】外环简单，洞不能接触、嵌套或越界。
// 【安全修改指南（供人类与轻量 AI 阅读）】改验证必须保留精确相交判定和非法套洞测试。

package org.jfzr.physics.navigation;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.jfzr.physics.navigation.NavigationMesh.Edge;

/**
 * Validates the polygon contract before incremental triangulation. A ring is simple,
 * holes cannot touch each other or the exterior, and nested hole rings are invalid.
 * Do not replace exact segment predicates with tolerances or rounded ray crossings.
 */
final class RingValidation {
    private RingValidation() {
    }

    static Set<Edge> boundaries(List<Point2> outside, List<List<Point2>> holes) {
        List<Ring> rings = new ArrayList<>();
        rings.add(new Ring(outside));
        for (List<Point2> hole : holes) {
            Ring ring = new Ring(hole);
            checkInside(rings.getFirst(), ring);
            for (int index = 1; index < rings.size(); index++) {
                checkSeparate(rings.get(index), ring);
            }
            rings.add(ring);
        }
        Set<Edge> boundaries = new LinkedHashSet<>();
        for (Ring ring : rings) {
            boundaries.addAll(ring.edges);
        }
        return boundaries;
    }

    private static void checkInside(Ring outside, Ring hole) {
        checkDisjointEdges(outside, hole);
        if (!outside.contains(hole.points.getFirst())) {
            throw new IllegalArgumentException("Hole is outside the exterior ring");
        }
    }

    private static void checkSeparate(Ring first, Ring second) {
        checkDisjointEdges(first, second);
        if (first.contains(second.points.getFirst()) || second.contains(first.points.getFirst())) {
            throw new IllegalArgumentException("Hole rings may not be nested");
        }
    }

    private static void checkDisjointEdges(Ring first, Ring second) {
        for (Edge left : first.edges) {
            for (Edge right : second.edges) {
                if (intersects(left, right)) {
                    throw new IllegalArgumentException("Distinct rings may not touch, overlap or cross");
                }
            }
        }
    }

    private static boolean intersects(Edge first, Edge second) {
        return Planar.crossProperly(first.first(), first.second(), second.first(), second.second())
            || Planar.onSegment(first.first(), second.first(), second.second())
            || Planar.onSegment(first.second(), second.first(), second.second())
            || Planar.onSegment(second.first(), first.first(), first.second())
            || Planar.onSegment(second.second(), first.first(), first.second());
    }

    private static final class Ring {
        private final List<Point2> points;
        private final List<Edge> edges = new ArrayList<>();

        Ring(List<Point2> points) {
            this.points = List.copyOf(points);
            if (points.size() < 3 || new LinkedHashSet<>(points).size() != points.size()) {
                throw new IllegalArgumentException("A polygon ring needs at least three distinct vertices");
            }
            for (int index = 0; index < points.size(); index++) {
                edges.add(new Edge(points.get(index), points.get((index + 1) % points.size())));
            }
            validateSimple();
        }

        private void validateSimple() {
            for (int index = 0; index < edges.size(); index++) {
                for (int earlier = 0; earlier < index; earlier++) {
                    checkSameRingPair(earlier, index);
                }
            }
        }

        private void checkSameRingPair(int earlier, int later) {
            Edge first = edges.get(earlier);
            Edge second = edges.get(later);
            if (earlier + 1 == later) {
                checkAdjacent(first, second, points.get(later));
            } else if (earlier == 0 && later == edges.size() - 1) {
                checkAdjacent(first, second, points.getFirst());
            } else if (intersects(first, second)) {
                throw new IllegalArgumentException("Ring edges intersect without adjacency");
            }
        }

        private static void checkAdjacent(Edge first, Edge second, Point2 shared) {
            Point2 left = first.other(shared);
            Point2 right = second.other(shared);
            if (Planar.onSegment(left, shared, right) || Planar.onSegment(right, shared, left)) {
                throw new IllegalArgumentException("Adjacent ring edges overlap");
            }
        }

        boolean contains(Point2 query) {
            boolean inside = false;
            for (int index = 0; index < points.size(); index++) {
                Point2 first = points.get(index);
                Point2 second = points.get((index + 1) % points.size());
                if (crossesRay(first, second, query)) {
                    inside = !inside;
                }
            }
            return inside;
        }

        private static boolean crossesRay(Point2 first, Point2 second, Point2 query) {
            // Half-open y interval counts a vertex exactly once at a transverse crossing.
            if (first.y() <= query.y() && query.y() < second.y()) {
                return ExactPredicates.orient2d(first, second, query) > 0;
            }
            if (second.y() <= query.y() && query.y() < first.y()) {
                return ExactPredicates.orient2d(second, first, query) > 0;
            }
            return false;
        }
    }
}
