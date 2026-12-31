// 【模块职责】求整域可见图上的同质度量点路径。
// 【上游入口与下游输出】TerrainNavigation 提供网格边界，PathSafety 检验可见边。
// 【线程模型与不变量】可见性与 Euclidean 权重不同；离线式复杂度，不冒充局部实时引导。
// 【安全修改指南（供人类与轻量 AI 阅读）】改搜索前复测跨洞不可达及多走廊竞争。

package org.jfzr.physics.navigation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

import org.jfzr.physics.navigation.NavigationMesh.Edge;

/**
 * Homogeneous point-shortest route in the entire polygon, not only in a chosen
 * dual-graph corridor. Obstacles are hard boundaries. Visibility is exact; queue
 * costs use binary64 Euclidean lengths. Complexity is intentionally offline-class.
 */
public final class ShortestPath {
    private ShortestPath() {
    }

    public static List<Point2> find(NavigationMesh mesh, Point2 start, Point2 finish) {
        if (mesh.locate(start).isEmpty() || mesh.locate(finish).isEmpty()) {
            return List.of();
        }
        if (PathSafety.segmentInDomain(mesh, start, finish)) {
            if (start.equals(finish)) {
                return List.of(start);
            }
            return List.of(start, finish);
        }
        return runVisibilitySearch(mesh, start, finish);
    }

    private static List<Point2> runVisibilitySearch(NavigationMesh mesh, Point2 start, Point2 finish) {
        Set<Point2> vertices = new LinkedHashSet<>();
        vertices.add(finish);
        for (Edge boundary : mesh.boundaries()) {
            vertices.add(boundary.first());
            vertices.add(boundary.second());
        }
        Search search = new Search(mesh, vertices, finish);
        search.costs.put(start, 0.0);
        search.pending.add(new Entry(start, 0.0, start.distance(finish)));
        while (!search.pending.isEmpty()) {
            Entry current = search.pending.remove();
            if (current.cost != search.costs.get(current.point)) {
                continue;
            }
            // The heuristic orders work, but rounded length estimates do not decide correctness.
            double bestGoal = search.costs.getOrDefault(finish, Double.POSITIVE_INFINITY);
            if (!current.point.equals(finish) && current.cost < bestGoal) {
                search.expand(current);
            }
        }
        if (search.costs.containsKey(finish)) {
            return trace(search.parents, finish);
        }
        return List.of();
    }

    private static List<Point2> trace(Map<Point2, Point2> parents, Point2 finish) {
        List<Point2> path = new ArrayList<>();
        Point2 point = finish;
        while (point != null) {
            path.add(point);
            point = parents.get(point);
        }
        Collections.reverse(path);
        return List.copyOf(path);
    }

    private record Entry(Point2 point, double cost, double priority) implements Comparable<Entry> {
        @Override
        public int compareTo(Entry other) {
            return Double.compare(priority, other.priority);
        }
    }

    private static final class Search {
        private final NavigationMesh mesh;
        private final Set<Point2> vertices;
        private final Point2 goal;
        private final Map<Point2, Double> costs = new HashMap<>();
        private final Map<Point2, Point2> parents = new HashMap<>();
        private final PriorityQueue<Entry> pending = new PriorityQueue<>();

        Search(NavigationMesh mesh, Set<Point2> vertices, Point2 goal) {
            this.mesh = mesh;
            this.vertices = vertices;
            this.goal = goal;
        }

        void expand(Entry current) {
            for (Point2 next : vertices) {
                if (next.equals(current.point)) {
                    continue;
                }
                double nextCost = current.cost + current.point.distance(next);
                if (!Double.isFinite(nextCost) && PathSafety.segmentInDomain(mesh, current.point, next)) {
                    throw new IllegalArgumentException("Route cost outside finite binary64 range");
                }
                if (nextCost < costs.getOrDefault(next, Double.POSITIVE_INFINITY)
                    && PathSafety.segmentInDomain(mesh, current.point, next)) {
                    costs.put(next, nextCost);
                    parents.put(next, current.point);
                    pending.add(new Entry(next, nextCost, nextCost + next.distance(goal)));
                }
            }
        }
    }
}
