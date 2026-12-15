// 【模块职责】在局部翻边停滞时生成已有平面约束的离线三角化。
// 【上游入口与下游输出】ConstrainedDelaunay 提供排序顶点和必留边；返回网格构建体。
// 【线程模型与不变量】保护已有边并用有向半边追踪面；代价不适合普通在线路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】改候选枚举核对最大平面图和洞边可追踪性。

package org.jfzr.physics.navigation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;

/**
 * Finite, offline fallback for PSLGs whose local edge-flip insertion stalls.
 * Extend protected edges to a maximal straight-line planar graph, then walk oriented
 * half-edges to recover faces. Cost O(V³), so the normal build uses local flips.
 */
final class ExhaustiveTriangulation {
    private ExhaustiveTriangulation() {
    }

    static MutableTriangulation build(List<Point2> sorted, Set<Edge> required) {
        Set<Edge> planar = new LinkedHashSet<>(required);
        for (int firstIndex = 0; firstIndex < sorted.size(); firstIndex++) {
            Point2 first = sorted.get(firstIndex);
            for (int secondIndex = firstIndex + 1; secondIndex < sorted.size(); secondIndex++) {
                Point2 second = sorted.get(secondIndex);
                Edge candidate = new Edge(first, second);
                if (!planar.contains(candidate) && canInsert(sorted, firstIndex, secondIndex, candidate, planar)) {
                    planar.add(candidate);
                }
            }
        }
        return extractTriangles(planar);
    }

    private static boolean canInsert(List<Point2> sorted, int firstIndex, int secondIndex,
                                     Edge candidate, Set<Edge> planar) {
        // A point on an open segment must lie strictly between its endpoints in lexicographic order.
        for (int index = firstIndex + 1; index < secondIndex; index++) {
            if (Planar.onSegment(sorted.get(index), candidate.first(), candidate.second())) {
                return false;
            }
        }
        for (Edge edge : planar) {
            if (Planar.crossProperly(edge.first(), edge.second(), candidate.first(), candidate.second())) {
                return false;
            }
        }
        return true;
    }

    private record HalfEdge(Point2 tail, Point2 head) {
    }

    private static MutableTriangulation extractTriangles(Set<Edge> planar) {
        Map<Point2, List<Point2>> neighbors = neighborOrder(planar);
        Set<HalfEdge> visited = new HashSet<>();
        MutableTriangulation mesh = new MutableTriangulation();
        for (Edge edge : planar) {
            recoverFace(new HalfEdge(edge.first(), edge.second()), neighbors, visited, mesh);
            recoverFace(new HalfEdge(edge.second(), edge.first()), neighbors, visited, mesh);
        }
        return mesh;
    }

    private static Map<Point2, List<Point2>> neighborOrder(Set<Edge> planar) {
        Map<Point2, List<Point2>> neighbors = new LinkedHashMap<>();
        for (Edge edge : planar) {
            neighbors.computeIfAbsent(edge.first(), unused -> new ArrayList<>()).add(edge.second());
            neighbors.computeIfAbsent(edge.second(), unused -> new ArrayList<>()).add(edge.first());
        }
        neighbors.forEach((origin, around) -> around.sort((first, second) -> compareRays(origin, first, second)));
        return neighbors;
    }

    private static int compareRays(Point2 origin, Point2 first, Point2 second) {
        int firstHalf = halfPlane(origin, first);
        int secondHalf = halfPlane(origin, second);
        if (firstHalf != secondHalf) {
            return Integer.compare(firstHalf, secondHalf);
        }
        return -ExactPredicates.orient2d(origin, first, second);
    }

    private static int halfPlane(Point2 origin, Point2 target) {
        if (target.y() > origin.y() || (target.y() == origin.y() && target.x() > origin.x())) {
            return 0;
        }
        return 1;
    }

    private static void recoverFace(HalfEdge start, Map<Point2, List<Point2>> neighbors,
                                    Set<HalfEdge> visited, MutableTriangulation mesh) {
        if (visited.contains(start)) {
            return;
        }
        List<Point2> ring = new ArrayList<>();
        HalfEdge edge = start;
        do {
            if (!visited.add(edge)) {
                throw new IllegalStateException("Invalid half-edge face closure");
            }
            ring.add(edge.tail);
            List<Point2> around = neighbors.get(edge.head);
            int reverseIndex = around.indexOf(edge.tail);
            Point2 next = around.get((reverseIndex + around.size() - 1) % around.size());
            edge = new HalfEdge(edge.head, next);
        } while (!edge.equals(start));
        addBoundedFace(ring, mesh);
    }

    private static void addBoundedFace(List<Point2> ring, MutableTriangulation mesh) {
        Point2 extreme = ring.stream().min(Planar.POINT_ORDER).orElseThrow();
        int index = ring.indexOf(extreme);
        Point2 previous = ring.get((index + ring.size() - 1) % ring.size());
        Point2 next = ring.get((index + 1) % ring.size());
        if (ExactPredicates.orient2d(previous, extreme, next) <= 0) {
            return;
        }
        if (ring.size() != 3) {
            throw new IllegalStateException("A maximal planar graph contains a non-triangular bounded face");
        }
        mesh.add(new Triangle(ring.get(0), ring.get(1), ring.get(2)));
    }
}
