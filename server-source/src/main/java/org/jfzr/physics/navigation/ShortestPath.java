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
import org.jfzr.physics.navigation.NavigationMesh.Triangle;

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
        for (Set<Triangle> component : PathSafety.localFaceComponents(mesh, start)) {
            Node startNode = new Node(start, component);
            search.costs.put(startNode, 0.0);
            search.pending.add(new Entry(startNode, 0.0, start.distance(finish)));
        }
        while (!search.pending.isEmpty()) {
            Entry current = search.pending.remove();
            if (current.cost != search.costs.get(current.node)) {
                continue;
            }
            // The heuristic orders work, but rounded length estimates do not decide correctness.
            if (!current.node.point.equals(finish) && current.cost < search.bestGoalCost) {
                search.expand(current);
            }
        }
        if (search.bestGoalNode != null) {
            return trace(search.parents, search.bestGoalNode);
        }
        return List.of();
    }

    private static List<Point2> trace(Map<Node, Node> parents, Node finish) {
        List<Point2> path = new ArrayList<>();
        Node node = finish;
        while (node != null) {
            path.add(node.point);
            node = parents.get(node);
        }
        Collections.reverse(path);
        return List.copyOf(path);
    }

    private record Node(Point2 point, Set<Triangle> faces) {
    }

    private record Entry(Node node, double cost, double priority) implements Comparable<Entry> {
        @Override
        public int compareTo(Entry other) {
            return Double.compare(priority, other.priority);
        }
    }

    private static final class Search {
        private final NavigationMesh mesh;
        private final Set<Point2> vertices;
        private final Point2 goal;
        private final Map<Node, Double> costs = new HashMap<>();
        private final Map<Node, Node> parents = new HashMap<>();
        private final PriorityQueue<Entry> pending = new PriorityQueue<>();
        private Node bestGoalNode;
        private double bestGoalCost = Double.POSITIVE_INFINITY;

        Search(NavigationMesh mesh, Set<Point2> vertices, Point2 goal) {
            this.mesh = mesh;
            this.vertices = vertices;
            this.goal = goal;
        }

        void expand(Entry current) {
            for (Point2 next : vertices) {
                if (next.equals(current.node.point)) {
                    continue;
                }
                double nextCost = current.cost + current.node.point.distance(next);
                if (Double.isFinite(nextCost) && nextCost >= bestGoalCost) {
                    continue;
                }
                Set<Triangle> nextFaces = PathSafety.reachableFinishFaces(
                    mesh, current.node.point, next, current.node.faces);
                if (nextFaces.isEmpty()) {
                    continue;
                }
                if (!Double.isFinite(nextCost)) {
                    throw new IllegalArgumentException("Route cost outside finite binary64 range");
                }
                relax(current.node, new Node(next, Set.copyOf(nextFaces)), nextCost);
            }
        }

        private void relax(Node currentNode, Node nextNode, double nextCost) {
            if (nextCost >= costs.getOrDefault(nextNode, Double.POSITIVE_INFINITY)) {
                return;
            }
            costs.put(nextNode, nextCost);
            parents.put(nextNode, currentNode);
            pending.add(new Entry(nextNode, nextCost, nextCost + nextNode.point.distance(goal)));
            if (nextNode.point.equals(goal) && nextCost < bestGoalCost) {
                bestGoalCost = nextCost;
                bestGoalNode = nextNode;
            }
        }
    }
}
