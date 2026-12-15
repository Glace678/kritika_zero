// 【模块职责】维护构建时三角面与边的双向关联。
// 【上游入口与下游输出】ConstraintRecovery、ExhaustiveTriangulation 与构建器执行局部拓扑更新。
// 【线程模型与不变量】面正向，每边至多两邻面；任何修改必须更新两侧索引。
// 【安全修改指南（供人类与轻量 AI 阅读）】改翻边和删面须检查关联一致与重边。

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
 * Internal triangle/edge incidence index. Coordinates belong to a validated planar
 * straight-line graph. Every stored face has positive orientation and at most two
 * faces own each edge. All local surgery must update both incidence directions.
 */
final class MutableTriangulation {
    private final Set<Triangle> faces = new LinkedHashSet<>();
    private final Map<Edge, List<Triangle>> edges = new LinkedHashMap<>();

    Set<Triangle> faces() {
        return faces;
    }

    Map<Edge, List<Triangle>> edges() {
        return edges;
    }

    void add(Triangle triangle) {
        if (!faces.add(triangle)) {
            throw new IllegalStateException("Duplicate triangle");
        }
        for (Edge edge : triangle.edges()) {
            List<Triangle> owners = edges.computeIfAbsent(edge, unused -> new ArrayList<>(2));
            owners.add(triangle);
            if (owners.size() > 2) {
                throw new IllegalStateException("Nonmanifold edge " + edge);
            }
        }
    }

    void remove(Triangle triangle) {
        faces.remove(triangle);
        for (Edge edge : triangle.edges()) {
            List<Triangle> owners = edges.get(edge);
            owners.remove(triangle);
            if (owners.isEmpty()) {
                edges.remove(edge);
            }
        }
    }

    void insert(Point2 point) {
        Triangle containing = locate(point);
        for (Edge edge : containing.edges()) {
            if (Planar.onSegment(point, edge.first(), edge.second())) {
                splitEdge(edge, point);
                return;
            }
        }
        remove(containing);
        for (Edge edge : containing.edges()) {
            add(new Triangle(edge.first(), edge.second(), point));
        }
    }

    private Triangle locate(Point2 point) {
        for (Triangle triangle : faces) {
            if (triangle.contains(point)) {
                return triangle;
            }
        }
        throw new IllegalStateException("Point outside convex hull: " + point);
    }

    private void splitEdge(Edge edge, Point2 point) {
        List<Triangle> owners = List.copyOf(edges.get(edge));
        owners.forEach(this::remove);
        for (Triangle triangle : owners) {
            Point2 opposite = triangle.opposite(edge);
            add(new Triangle(edge.first(), point, opposite));
            add(new Triangle(point, edge.second(), opposite));
        }
    }

    void legalize(Set<Edge> constraints) {
        ArrayDeque<Edge> pending = new ArrayDeque<>(edges.keySet());
        while (!pending.isEmpty()) {
            Edge edge = pending.removeFirst();
            List<Triangle> owners = edges.get(edge);
            if (owners == null || owners.size() != 2 || constraints.contains(edge)) {
                continue;
            }
            Triangle first = owners.getFirst();
            Triangle second = owners.getLast();
            Point2 firstOpposite = first.opposite(edge);
            Point2 secondOpposite = second.opposite(edge);
            if (illegal(edge, first, firstOpposite, secondOpposite)) {
                flip(first, second, edge, firstOpposite, secondOpposite, pending);
            }
        }
    }

    private static boolean illegal(Edge edge, Triangle triangle, Point2 firstOpposite, Point2 secondOpposite) {
        return Planar.crossProperly(edge.first(), edge.second(), firstOpposite, secondOpposite)
            && ExactPredicates.incircle(triangle.first(), triangle.second(), triangle.third(), secondOpposite) > 0;
    }

    private void flip(Triangle first, Triangle second, Edge edge, Point2 firstOpposite,
                      Point2 secondOpposite, ArrayDeque<Edge> pending) {
        remove(first);
        remove(second);
        Triangle firstReplacement = new Triangle(firstOpposite, secondOpposite, edge.first());
        Triangle secondReplacement = new Triangle(firstOpposite, secondOpposite, edge.second());
        add(firstReplacement);
        add(secondReplacement);
        pending.addAll(firstReplacement.edges());
        pending.addAll(secondReplacement.edges());
    }

    NavigationMesh snapshot(Set<Triangle> selected, Set<Edge> boundaries, Set<Edge> constraints) {
        Map<Edge, List<Triangle>> selectedEdges = new LinkedHashMap<>();
        for (Triangle triangle : selected) {
            for (Edge edge : triangle.edges()) {
                selectedEdges.computeIfAbsent(edge, unused -> new ArrayList<>(2)).add(triangle);
            }
        }
        selectedEdges.replaceAll((edge, owners) -> List.copyOf(owners));
        return new NavigationMesh(List.copyOf(selected), selectedEdges, boundaries, constraints);
    }
}
