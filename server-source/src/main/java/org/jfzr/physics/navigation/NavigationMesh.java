// 【模块职责】保存供查询使用的不可变三角网和约束边。
// 【上游入口与下游输出】构建器发布三角与邻接；ShortestPath 等读取边界和约束。
// 【线程模型与不变量】三角逆时针；外边界阻止穿行，内部约束维护表面分界。
// 【安全修改指南（供人类与轻量 AI 阅读）】改拓扑索引需区分外边界、内洞及内部约束。

package org.jfzr.physics.navigation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Immutable counterclockwise navigation triangles. Positions and depths use map units.
 * Boundary edges stop traversal; internal constraints preserve geometric interfaces.
 */
public final class NavigationMesh {
    private final List<Triangle> triangles;
    private final Map<Edge, List<Triangle>> adjacency;
    private final Set<Edge> boundaries;
    private final Set<Edge> constraints;

    NavigationMesh(List<Triangle> triangles, Map<Edge, List<Triangle>> adjacency, Set<Edge> boundaries,
                   Set<Edge> constraints) {
        this.triangles = List.copyOf(triangles);
        Map<Edge, List<Triangle>> copiedAdjacency = new LinkedHashMap<>();
        adjacency.forEach((edge, faces) -> copiedAdjacency.put(edge, List.copyOf(faces)));
        this.adjacency = Collections.unmodifiableMap(copiedAdjacency);
        this.boundaries = Collections.unmodifiableSet(new LinkedHashSet<>(boundaries));
        this.constraints = Collections.unmodifiableSet(new LinkedHashSet<>(constraints));
    }

    public List<Triangle> triangles() {
        return triangles;
    }

    public Map<Edge, List<Triangle>> adjacency() {
        return adjacency;
    }

    public Set<Edge> boundaries() {
        return boundaries;
    }

    public Set<Edge> constraints() {
        return constraints;
    }

    public record Edge(Point2 first, Point2 second) {
        public Edge {
            if (first.equals(second)) {
                throw new IllegalArgumentException("Zero-length edge: " + first);
            }
            if (Planar.POINT_ORDER.compare(first, second) > 0) {
                Point2 oldFirst = first;
                first = second;
                second = oldFirst;
            }
        }

        Point2 other(Point2 point) {
            if (point.equals(first)) {
                return second;
            }
            if (point.equals(second)) {
                return first;
            }
            throw new IllegalArgumentException("Point is not an edge endpoint");
        }

        boolean has(Point2 point) {
            return first.equals(point) || second.equals(point);
        }
    }

    public record Triangle(Point2 first, Point2 second, Point2 third) {
        public Triangle {
            int turn = ExactPredicates.orient2d(first, second, third);
            if (turn == 0) {
                throw new IllegalArgumentException("Degenerate triangle");
            }
            if (turn < 0) {
                Point2 oldSecond = second;
                second = third;
                third = oldSecond;
            }
        }

        public List<Edge> edges() {
            return List.of(new Edge(first, second), new Edge(second, third), new Edge(third, first));
        }

        public boolean contains(Point2 point) {
            return ExactPredicates.orient2d(first, second, point) >= 0
                && ExactPredicates.orient2d(second, third, point) >= 0
                && ExactPredicates.orient2d(third, first, point) >= 0;
        }

        public Point2 opposite(Edge edge) {
            for (Point2 point : List.of(first, second, third)) {
                if (!edge.has(point)) {
                    return point;
                }
            }
            throw new IllegalArgumentException("Edge has no opposite vertex");
        }

        public Point2 centroid() {
            return new Point2(first.x() / 3 + second.x() / 3 + third.x() / 3,
                first.y() / 3 + second.y() / 3 + third.y() / 3);
        }
    }

    /**
     * Treat removed faces (for example, deep water) as physical walls. Retains
     * original vertex coordinates and records newly exposed obstacle edges.
     */
    public NavigationMesh keepFaces(Predicate<Triangle> allowed) {
        List<Triangle> retained = triangles.stream().filter(allowed).toList();
        Map<Edge, List<Triangle>> keptAdjacency = new LinkedHashMap<>();
        for (Triangle face : retained) {
            for (Edge edge : face.edges()) {
                keptAdjacency.computeIfAbsent(edge, unused -> new ArrayList<>(2)).add(face);
            }
        }
        Set<Edge> keptBoundaries = new LinkedHashSet<>();
        for (var entry : keptAdjacency.entrySet()) {
            if (entry.getValue().size() == 1) {
                keptBoundaries.add(entry.getKey());
            }
        }
        Set<Edge> keptConstraints = new LinkedHashSet<>(constraints);
        keptConstraints.retainAll(keptAdjacency.keySet());
        keptConstraints.addAll(keptBoundaries);
        return new NavigationMesh(retained, keptAdjacency, keptBoundaries, keptConstraints);
    }

    public List<Triangle> locate(Point2 point) {
        List<Triangle> containing = new ArrayList<>();
        for (Triangle triangle : triangles) {
            if (triangle.contains(point)) {
                containing.add(triangle);
            }
        }
        return List.copyOf(containing);
    }
}
