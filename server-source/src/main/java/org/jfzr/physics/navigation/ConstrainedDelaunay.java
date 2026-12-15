// 【模块职责】对外环、洞及内部约束构建受限 Delaunay 网格。
// 【上游入口与下游输出】TerrainNavigation 或几何调用方提交环边；返回 NavigationMesh。
// 【线程模型与不变量】输入交点必须明确分段，内外靠跨边奇偶判断。
// 【安全修改指南（供人类与轻量 AI 阅读）】改插入或筛域时保留孔洞与共线约束回归。

package org.jfzr.physics.navigation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;

/**
 * Builds a constrained Delaunay triangulation of a simple outside ring and disjoint
 * simple hole rings. Input may include collinear points and internal constraints.
 * Crossings must be noded explicitly, and vertex coordinates must be finite.
 * Domain selection uses parity across ring edges, not rounded triangle barycentres.
 */
public final class ConstrainedDelaunay {
    private ConstrainedDelaunay() {
    }

    public static NavigationMesh build(List<Point2> outside, List<List<Point2>> holes, List<Edge> internal) {
        return build(outside, holes, internal, false);
    }

    static NavigationMesh build(List<Point2> outside, List<List<Point2>> holes, List<Edge> internal,
                                boolean useExhaustiveBuilder) {
        Set<Edge> rawBoundaries = RingValidation.boundaries(outside, holes);
        List<Point2> points = collectPoints(rawBoundaries, internal);
        Set<Edge> boundaries = splitEdges(rawBoundaries, points);
        Set<Edge> required = new LinkedHashSet<>(boundaries);
        required.addAll(splitEdges(internal, points));
        validateCrossings(required);
        MutableTriangulation mesh = buildPlanar(points, required, useExhaustiveBuilder);
        mesh.legalize(required);
        Set<Triangle> inside = classify(mesh, boundaries);
        NavigationMesh result = mesh.snapshot(inside, boundaries, required);
        if (!result.adjacency().keySet().containsAll(required)) {
            throw new IllegalArgumentException("Boundary/constraint lies outside navigable domain");
        }
        return result;
    }

    private static MutableTriangulation buildPlanar(List<Point2> points, Set<Edge> required,
                                                     boolean useExhaustiveBuilder) {
        if (useExhaustiveBuilder) {
            return ExhaustiveTriangulation.build(points, required);
        }
        MutableTriangulation mesh = seed(points);
        Set<Edge> protectedEdges = new LinkedHashSet<>();
        for (Edge edge : required) {
            if (!ConstraintRecovery.recover(mesh, edge, protectedEdges)) {
                return ExhaustiveTriangulation.build(points, required);
            }
            protectedEdges.add(edge);
        }
        return mesh;
    }

    private static List<Point2> collectPoints(Set<Edge> boundaries, List<Edge> internal) {
        Set<Point2> points = new LinkedHashSet<>();
        addEndpoints(boundaries, points);
        addEndpoints(internal, points);
        return points.stream().sorted(Planar.POINT_ORDER).toList();
    }

    private static void addEndpoints(Iterable<Edge> edges, Set<Point2> points) {
        for (Edge edge : edges) {
            points.add(edge.first());
            points.add(edge.second());
        }
    }

    private static Set<Edge> splitEdges(Iterable<Edge> input, List<Point2> sortedPoints) {
        Set<Edge> split = new LinkedHashSet<>();
        for (Edge edge : input) {
            Point2 previous = edge.first();
            for (Point2 point : sortedPoints) {
                if (!point.equals(previous) && Planar.POINT_ORDER.compare(previous, point) < 0
                    && Planar.onSegment(point, edge.first(), edge.second())) {
                    split.add(new Edge(previous, point));
                    previous = point;
                }
            }
        }
        return split;
    }

    private static void validateCrossings(Set<Edge> edges) {
        List<Edge> indexed = List.copyOf(edges);
        for (int left = 0; left < indexed.size(); left++) {
            for (int right = left + 1; right < indexed.size(); right++) {
                Edge first = indexed.get(left);
                Edge second = indexed.get(right);
                if (Planar.crossProperly(first.first(), first.second(), second.first(), second.second())) {
                    throw new IllegalArgumentException("Constraints cross without a shared vertex");
                }
            }
        }
    }

    private static MutableTriangulation seed(List<Point2> points) {
        List<Point2> hull = convexHull(points);
        if (hull.size() < 3) {
            throw new IllegalArgumentException("Input does not surround an area");
        }
        MutableTriangulation mesh = new MutableTriangulation();
        for (int index = 1; index < hull.size() - 1; index++) {
            mesh.add(new Triangle(hull.getFirst(), hull.get(index), hull.get(index + 1)));
        }
        Set<Point2> hullPoints = Set.copyOf(hull);
        for (Point2 point : points) {
            if (!hullPoints.contains(point)) {
                mesh.insert(point);
            }
        }
        return mesh;
    }

    private static List<Point2> convexHull(List<Point2> sortedPoints) {
        List<Point2> lower = hullChain(sortedPoints);
        List<Point2> upper = hullChain(sortedPoints.reversed());
        lower.removeLast();
        upper.removeLast();
        lower.addAll(upper);
        return lower;
    }

    private static List<Point2> hullChain(List<Point2> points) {
        List<Point2> chain = new ArrayList<>();
        for (Point2 point : points) {
            while (chain.size() > 1 && ExactPredicates.orient2d(
                chain.get(chain.size() - 2), chain.getLast(), point) <= 0) {
                chain.removeLast();
            }
            chain.add(point);
        }
        return chain;
    }

    private static Set<Triangle> classify(MutableTriangulation mesh, Set<Edge> boundaries) {
        Map<Triangle, Boolean> filled = new LinkedHashMap<>();
        ArrayDeque<Triangle> queue = new ArrayDeque<>();
        for (var entry : mesh.edges().entrySet()) {
            if (entry.getValue().size() == 1) {
                mark(filled, queue, entry.getValue().getFirst(), boundaries.contains(entry.getKey()));
            }
        }
        while (!queue.isEmpty()) {
            Triangle triangle = queue.removeFirst();
            visitNeighbors(mesh, boundaries, filled, queue, triangle);
        }
        Set<Triangle> inside = new LinkedHashSet<>();
        for (var entry : filled.entrySet()) {
            if (entry.getValue()) {
                inside.add(entry.getKey());
            }
        }
        return inside;
    }

    private static void visitNeighbors(MutableTriangulation mesh, Set<Edge> boundaries,
                                       Map<Triangle, Boolean> filled, ArrayDeque<Triangle> queue,
                                       Triangle triangle) {
        for (Edge edge : triangle.edges()) {
            for (Triangle neighbor : mesh.edges().get(edge)) {
                if (!neighbor.equals(triangle)) {
                    mark(filled, queue, neighbor, filled.get(triangle) ^ boundaries.contains(edge));
                }
            }
        }
    }

    private static void mark(Map<Triangle, Boolean> filled, ArrayDeque<Triangle> queue,
                             Triangle triangle, boolean isInside) {
        Boolean old = filled.putIfAbsent(triangle, isInside);
        if (old == null) {
            queue.addLast(triangle);
        } else if (old != isInside) {
            throw new IllegalArgumentException("Inconsistent ring parity");
        }
    }
}
