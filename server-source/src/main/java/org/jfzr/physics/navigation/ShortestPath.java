// 【模块职责】求整域可见图上的同质度量点路径。
// 【上游入口与下游输出】TerrainNavigation 提供网格边界，PathSafety 检验可见边。
// 【线程模型与不变量】可见性与 Euclidean 权重不同；离线式复杂度，不冒充局部实时引导。
// 【安全修改指南（供人类与轻量 AI 阅读）】改搜索前复测跨洞不可达及多走廊竞争。

package org.jfzr.physics.navigation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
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
        List<Triangle> startTriangles = mesh.locate(start);
        List<Triangle> finishTriangles = mesh.locate(finish);
        if (startTriangles.isEmpty() || finishTriangles.isEmpty()) {
            return List.of();
        }
        if (PathSafety.segmentInDomain(mesh, start, finish)) {
            if (start.equals(finish)) {
                return List.of(start);
            }
            return List.of(start, finish);
        }
        return runVisibilitySearch(mesh, start, startTriangles, finish, finishTriangles);
    }

    private static List<Point2> runVisibilitySearch(NavigationMesh mesh, Point2 start, List<Triangle> startTriangles,
                                                    Point2 finish, List<Triangle> finishTriangles) {
        Set<Point2> vertices = collectSearchVertices(mesh, finish);
        Map<Point2, List<Set<Triangle>>> sectorsByPoint = buildVertexSectors(mesh, vertices, finish, finishTriangles);
        Search search = new Search(mesh, vertices, sectorsByPoint, finish);
        for (Set<Triangle> sector : sectorComponents(mesh, startTriangles)) {
            State initial = new State(start, sector);
            search.costs.put(initial, 0.0);
            search.pending.add(new Entry(initial, 0.0, start.distance(finish)));
        }
        while (!search.pending.isEmpty()) {
            Entry current = search.pending.remove();
            if (current.cost != search.costs.get(current.state)) {
                continue;
            }
            // The heuristic orders work, but rounded length estimates do not decide correctness.
            if (!current.state.point().equals(finish) && current.cost < search.bestGoalCost) {
                search.expand(current);
            }
        }
        if (search.bestGoalState != null) {
            return trace(search.parents, search.bestGoalState);
        }
        return List.of();
    }

    private static Set<Point2> collectSearchVertices(NavigationMesh mesh, Point2 finish) {
        Set<Point2> vertices = new LinkedHashSet<>();
        vertices.add(finish);
        for (Edge boundary : mesh.boundaries()) {
            vertices.add(boundary.first());
            vertices.add(boundary.second());
        }
        return vertices;
    }

    private static Map<Point2, List<Set<Triangle>>> buildVertexSectors(NavigationMesh mesh, Set<Point2> vertices,
                                                                      Point2 finish, List<Triangle> finishTriangles) {
        Map<Point2, List<Triangle>> incidentByVertex = new HashMap<>();
        for (Triangle triangle : mesh.triangles()) {
            incidentByVertex.computeIfAbsent(triangle.first(), unused -> new ArrayList<>()).add(triangle);
            incidentByVertex.computeIfAbsent(triangle.second(), unused -> new ArrayList<>()).add(triangle);
            incidentByVertex.computeIfAbsent(triangle.third(), unused -> new ArrayList<>()).add(triangle);
        }
        Map<Point2, List<Set<Triangle>>> sectorsByPoint = new HashMap<>();
        for (Point2 vertex : vertices) {
            List<Triangle> faces = vertex.equals(finish)
                ? finishTriangles
                : incidentByVertex.getOrDefault(vertex, List.of());
            sectorsByPoint.put(vertex, sectorComponents(mesh, faces));
        }
        return sectorsByPoint;
    }

    private static List<Set<Triangle>> sectorComponents(NavigationMesh mesh, Collection<Triangle> faces) {
        Set<Triangle> remaining = new LinkedHashSet<>(faces);
        List<Set<Triangle>> components = new ArrayList<>();
        while (!remaining.isEmpty()) {
            Triangle seed = remaining.iterator().next();
            components.add(Set.copyOf(collectSector(mesh, remaining, seed)));
        }
        return components;
    }

    private static Set<Triangle> collectSector(NavigationMesh mesh, Set<Triangle> remaining, Triangle seed) {
        Set<Triangle> component = new LinkedHashSet<>();
        ArrayDeque<Triangle> queue = new ArrayDeque<>();
        remaining.remove(seed);
        component.add(seed);
        queue.addLast(seed);
        while (!queue.isEmpty()) {
            enqueueSectorNeighbors(mesh, remaining, queue.removeFirst(), component, queue);
        }
        return component;
    }

    private static void enqueueSectorNeighbors(NavigationMesh mesh, Set<Triangle> remaining, Triangle current,
                                               Set<Triangle> component, ArrayDeque<Triangle> queue) {
        for (Edge edge : current.edges()) {
            if (mesh.boundaries().contains(edge)) {
                continue;
            }
            List<Triangle> incident = mesh.adjacency().get(edge);
            if (incident == null) {
                continue;
            }
            for (Triangle neighbor : incident) {
                if (remaining.remove(neighbor)) {
                    component.add(neighbor);
                    queue.addLast(neighbor);
                }
            }
        }
    }

    private static List<Point2> trace(Map<State, State> parents, State finishState) {
        List<Point2> path = new ArrayList<>();
        State state = finishState;
        while (state != null) {
            path.add(state.point());
            state = parents.get(state);
        }
        Collections.reverse(path);
        return List.copyOf(path);
    }

    private record State(Point2 point, Set<Triangle> sectorFaces) {
    }

    private record Entry(State state, double cost, double priority) implements Comparable<Entry> {
        @Override
        public int compareTo(Entry other) {
            return Double.compare(priority, other.priority);
        }
    }

    private static final class Search {
        private final NavigationMesh mesh;
        private final Set<Point2> vertices;
        private final Map<Point2, List<Set<Triangle>>> sectorsByPoint;
        private final Point2 goal;
        private final Map<State, Double> costs = new HashMap<>();
        private final Map<State, State> parents = new HashMap<>();
        private final PriorityQueue<Entry> pending = new PriorityQueue<>();
        private double bestGoalCost = Double.POSITIVE_INFINITY;
        private State bestGoalState;

        Search(NavigationMesh mesh, Set<Point2> vertices, Map<Point2, List<Set<Triangle>>> sectorsByPoint,
               Point2 goal) {
            this.mesh = mesh;
            this.vertices = vertices;
            this.sectorsByPoint = sectorsByPoint;
            this.goal = goal;
        }

        void expand(Entry current) {
            Point2 origin = current.state.point();
            for (Point2 next : vertices) {
                if (next.equals(origin)) {
                    continue;
                }
                expandEdge(current, origin, next);
            }
        }

        private void expandEdge(Entry current, Point2 origin, Point2 next) {
            double nextCost = current.cost + origin.distance(next);
            if (!Double.isFinite(nextCost)) {
                if (!PathSafety.reachableFinishFaces(mesh, origin, next, current.state.sectorFaces()).isEmpty()) {
                    throw new IllegalArgumentException("Route cost outside finite binary64 range");
                }
                return;
            }
            if (!canImprove(next, nextCost)) {
                return;
            }
            Set<Triangle> reached = PathSafety.reachableFinishFaces(mesh, origin, next, current.state.sectorFaces());
            if (reached.isEmpty()) {
                return;
            }
            for (Set<Triangle> sector : sectorComponents(mesh, reached)) {
                relax(current.state, new State(next, sector), nextCost);
            }
        }

        private boolean canImprove(Point2 next, double nextCost) {
            if (nextCost >= bestGoalCost) {
                return false;
            }
            List<Set<Triangle>> sectors = sectorsByPoint.get(next);
            if (sectors == null || sectors.isEmpty()) {
                return true;
            }
            for (Set<Triangle> sector : sectors) {
                if (nextCost < costs.getOrDefault(new State(next, sector), Double.POSITIVE_INFINITY)) {
                    return true;
                }
            }
            return false;
        }

        private void relax(State previous, State target, double nextCost) {
            if (nextCost >= costs.getOrDefault(target, Double.POSITIVE_INFINITY)) {
                return;
            }
            costs.put(target, nextCost);
            parents.put(target, previous);
            if (target.point().equals(goal) && nextCost < bestGoalCost) {
                bestGoalCost = nextCost;
                bestGoalState = target;
            }
            pending.add(new Entry(target, nextCost, nextCost + target.point().distance(goal)));
        }
    }
}
