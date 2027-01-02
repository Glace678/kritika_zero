// 【模块职责】按时间及涉水长度在采样门户图求非支配路线。
// 【上游入口与下游输出】TerrainNavigation 供网格及深水材料；PathSafety 核查正半径净空。
// 【线程模型与不变量】结果只保证采样图，地速、阻尼和最大深度须单位一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】改权重或采样后复核非支配性，勿宣称连续全局最优。

package org.jfzr.physics.navigation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;

/**
 * Time and wetted length search on the portal-sampled dual graph. Per-face depth
 * uses map units, base speed uses map units/second, and drag uses 1/map unit.
 * The result is exactly nondominated in the sampled graph, not the continuous
 * refraction problem. Positive radius is a conservatively certified subset.
 */
public final class WaterNavigation {
    private WaterNavigation() {
    }

    public record Policy(double landSpeed, double drag, double maximumDepth, double radius) {
        public Policy {
            if (!Double.isFinite(landSpeed) || landSpeed <= 0 || !Double.isFinite(drag) || drag < 0
                || !Double.isFinite(maximumDepth) || maximumDepth < 0 || !Double.isFinite(radius) || radius < 0) {
                throw new IllegalArgumentException("Invalid land speed or navigation policy limit");
            }
        }

    }

    /** Conservative depth bound and per-face water movement data. */
    public record Surface(double depth, double drag, double depthLimit) {
        public Surface {
            if (!Double.isFinite(depth) || depth < 0 || !Double.isFinite(drag) || drag < 0
                || !Double.isFinite(depthLimit) || depthLimit < 0) {
                throw new IllegalArgumentException("Invalid depth, drag coefficient, or surface wading limit");
            }
        }

        boolean canWade(double limit) {
            return depth <= Math.min(limit, depthLimit);
        }

        double speed(double landSpeed) {
            return landSpeed / (1 + drag * depth);
        }
    }

    public record Route(List<Point2> path, List<Triangle> corridor, double time, double wettedLength) {
        public Route {
            path = List.copyOf(path);
            corridor = List.copyOf(corridor);
        }
    }

    /** Deterministic upper bounds on per-state frontier size, label expansions, and completed routes. */
    public record SearchBudget(int maxLabelsPerState, int maxExpandedLabels, int maxCompletedRoutes) {
        public static final SearchBudget DEFAULT = new SearchBudget(64, 100_000, 32);

        public SearchBudget {
            if (maxLabelsPerState < 1 || maxExpandedLabels < 1 || maxCompletedRoutes < 1) {
                throw new IllegalArgumentException("Search budget limits must be positive");
            }
        }
    }

    public static List<Route> pareto(NavigationMesh mesh, Point2 start, Point2 finish, Policy policy,
                                     ToDoubleFunction<Triangle> depthFunction) {
        return paretoWithSurfaces(mesh, start, finish, policy, triangle ->
            new Surface(depthFunction.applyAsDouble(triangle), policy.drag, policy.maximumDepth));
    }

    public static List<Route> paretoWithSurfaces(NavigationMesh mesh, Point2 start, Point2 finish, Policy policy,
                                                  Function<Triangle, Surface> profile) {
        return paretoWithSurfaces(mesh, start, finish, policy, profile, SearchBudget.DEFAULT);
    }

    public static List<Route> paretoWithSurfaces(NavigationMesh mesh, Point2 start, Point2 finish, Policy policy,
                                                  Function<Triangle, Surface> profile, SearchBudget budget) {
        Objects.requireNonNull(budget, "Search budget");
        Map<Triangle, Surface> surfaces = new HashMap<>();
        NavigationMesh allowed = mesh.keepFaces(triangle -> {
            Surface surface = profile.apply(triangle);
            surfaces.put(triangle, surface);
            return surface.canWade(policy.maximumDepth);
        });
        if (!PathSafety.clearsWalls(allowed, start, start, policy.radius)
            || !PathSafety.clearsWalls(allowed, finish, finish, policy.radius)) {
            return List.of();
        }
        List<Triangle> startTriangles = allowed.locate(start);
        if (startTriangles.isEmpty()) {
            return List.of();
        }
        if (start.equals(finish)) {
            return List.of(new Route(List.of(start), List.of(startTriangles.getFirst()), 0.0, 0.0));
        }
        Search search = new Search(allowed, finish, policy, surfaces, budget);
        for (Triangle triangle : startTriangles) {
            search.offer(search.createLabel(new State(triangle, start), 0.0, 0.0, null, false));
        }
        return search.run();
    }

    private record State(Triangle triangle, Point2 position) {
    }

    private static final class Label {
        private final State state;
        private final double time;
        private final double wet;
        private final Label parent;
        private final long sequence;
        private final boolean offEdge;
        private boolean dominated;

        Label(State state, double time, double wet, Label parent, long sequence, boolean offEdge) {
            this.state = state;
            this.time = time;
            this.wet = wet;
            this.parent = parent;
            this.sequence = sequence;
            this.offEdge = offEdge;
        }
    }

    /** Ordered Pareto front with strictly increasing time and strictly decreasing wetted length. */
    private static final class LabelFront {
        private final TreeMap<Double, Label> byTime = new TreeMap<>();

        boolean dominatesOrEquals(Label candidate) {
            Map.Entry<Double, Label> floor = byTime.floorEntry(candidate.time);
            return floor != null && floor.getValue().wet <= candidate.wet;
        }

        boolean insert(Label candidate, int maxSize) {
            if (dominatesOrEquals(candidate)) {
                return false;
            }
            removeDominated(candidate);
            byTime.put(candidate.time, candidate);
            if (byTime.size() > maxSize) {
                evictOne();
            }
            return !candidate.dominated;
        }

        private void removeDominated(Label candidate) {
            Iterator<Map.Entry<Double, Label>> iterator = byTime.tailMap(candidate.time, true).entrySet().iterator();
            while (iterator.hasNext()) {
                Label existing = iterator.next().getValue();
                if (candidate.wet > existing.wet) {
                    break;
                }
                existing.dominated = true;
                iterator.remove();
            }
        }

        private void evictOne() {
            if (byTime.size() <= 2) {
                Map.Entry<Double, Label> removed = byTime.pollLastEntry();
                if (removed != null) {
                    removed.getValue().dominated = true;
                }
                return;
            }
            Label victim = selectThinningVictim();
            byTime.remove(victim.time);
            victim.dominated = true;
        }

        private Label selectThinningVictim() {
            Label previous = null;
            Label middle = null;
            Label victim = null;
            double smallestGap = Double.POSITIVE_INFINITY;
            double smallestSpan = Double.POSITIVE_INFINITY;
            for (Label next : byTime.values()) {
                if (previous != null && middle != null) {
                    double gap = Math.min(middle.time - previous.time, next.time - middle.time);
                    double span = next.time - previous.time;
                    if (gap < smallestGap || (gap == smallestGap && span < smallestSpan)) {
                        smallestGap = gap;
                        smallestSpan = span;
                        victim = middle;
                    }
                }
                previous = middle;
                middle = next;
            }
            return victim;
        }

        int size() {
            return byTime.size();
        }

        double minTime() {
            return byTime.firstEntry().getValue().time;
        }

        double minWet() {
            return byTime.lastEntry().getValue().wet;
        }

        List<Label> orderedLabels() {
            return new ArrayList<>(byTime.values());
        }
    }

    private record Portal(Triangle neighbor, Point2 sample, boolean offEdge) {
    }

    private static final class Search {
        private final NavigationMesh mesh;
        private final Point2 goal;
        private final Policy policy;
        private final Map<Triangle, Surface> surfaces;
        private final SearchBudget budget;
        private final Map<State, LabelFront> labels = new HashMap<>();
        private final Map<Triangle, List<Portal>> portalCache = new HashMap<>();
        private final LabelFront completed = new LabelFront();
        private final PriorityQueue<Label> pending;
        private long nextSequence;

        Search(NavigationMesh mesh, Point2 goal, Policy policy, Map<Triangle, Surface> surfaces, SearchBudget budget) {
            this.mesh = mesh;
            this.goal = goal;
            this.policy = policy;
            this.surfaces = surfaces;
            this.budget = budget;
            pending = new PriorityQueue<>(Comparator.comparingDouble(this::priority)
                .thenComparingDouble(label -> label.time)
                .thenComparingDouble(label -> label.wet)
                .thenComparingLong(label -> label.sequence));
        }

        Label createLabel(State state, double time, double wet, Label parent, boolean offEdge) {
            return new Label(state, time, wet, parent, nextSequence++, offEdge);
        }

        List<Route> run() {
            int expandedLabels = 0;
            boolean expansionStopped = false;
            while (!pending.isEmpty()) {
                Label current = pending.remove();
                if (current.dominated || completed.dominatesOrEquals(current)) {
                    continue;
                }
                if (current.state.triangle.contains(goal) && permitted(current, goal)) {
                    completed.insert(transition(current, current.state.triangle, goal, false), budget.maxCompletedRoutes);
                }
                if (expansionStopped || expandedLabels >= budget.maxExpandedLabels || completedSaturated(current)) {
                    expansionStopped = true;
                    continue;
                }
                expandedLabels++;
                visitNeighbors(current);
            }
            return completed.orderedLabels().stream().map(Search::trace).toList();
        }

        private boolean completedSaturated(Label current) {
            return completed.size() >= budget.maxCompletedRoutes
                && completed.minTime() <= priority(current)
                && completed.minWet() == 0.0;
        }

        private double priority(Label label) {
            return label.time + label.state.position.distance(goal) / policy.landSpeed;
        }

        private void visitNeighbors(Label current) {
            List<Portal> portals = portalCache.computeIfAbsent(current.state.triangle, this::buildPortals);
            for (Portal portal : portals) {
                if (PathSafety.clearsWalls(mesh, current.state.position, portal.sample, policy.radius)
                    && (!(portal.offEdge || current.offEdge)
                        || PathSafety.segmentInDomain(mesh, current.state.position, portal.sample))) {
                    offer(transition(current, portal.neighbor, portal.sample, portal.offEdge));
                }
            }
        }

        private List<Portal> buildPortals(Triangle triangle) {
            List<Portal> result = new ArrayList<>();
            for (Edge edge : triangle.edges()) {
                if (mesh.boundaries().contains(edge)) {
                    continue;
                }
                for (Triangle neighbor : mesh.adjacency().get(edge)) {
                    if (!neighbor.equals(triangle)) {
                        appendPortalSamples(triangle, edge, neighbor, result);
                    }
                }
            }
            return List.copyOf(result);
        }

        private static void appendPortalSamples(Triangle triangle, Edge edge, Triangle neighbor, List<Portal> out) {
            Point2 first = edge.first();
            Point2 second = edge.second();
            Point2 midpoint = new Point2(first.x() * 0.5 + second.x() * 0.5,
                first.y() * 0.5 + second.y() * 0.5);
            if (Planar.onSegment(first, first, second) && triangle.contains(first)) {
                out.add(new Portal(neighbor, first, false));
            }
            if (!midpoint.equals(first) && !midpoint.equals(second)) {
                boolean onEdge = Planar.onSegment(midpoint, first, second) && triangle.contains(midpoint);
                if (onEdge) {
                    out.add(new Portal(neighbor, midpoint, false));
                } else if (triangle.contains(midpoint) || neighbor.contains(midpoint)) {
                    out.add(new Portal(neighbor, midpoint, true));
                }
            }
            if (Planar.onSegment(second, first, second) && triangle.contains(second)) {
                out.add(new Portal(neighbor, second, false));
            }
        }

        private boolean permitted(Label current, Point2 next) {
            return current.state.triangle.contains(next)
                && PathSafety.clearsWalls(mesh, current.state.position, next, policy.radius)
                && (!current.offEdge || PathSafety.segmentInDomain(mesh, current.state.position, next));
        }

        private Label transition(Label from, Triangle next, Point2 point, boolean offEdge) {
            double length = from.state.position.distance(point);
            if (length == 0.0) {
                return createLabel(new State(next, point), from.time, from.wet, from, offEdge);
            }
            Surface surface = surfaces.get(from.state.triangle);
            double time = from.time + length / surface.speed(policy.landSpeed);
            double wet = from.wet;
            if (surface.depth > 0) {
                wet += length;
            }
            if (!Double.isFinite(time) || !Double.isFinite(wet)) {
                throw new IllegalArgumentException("Route cost outside finite binary64 range");
            }
            return createLabel(new State(next, point), time, wet, from, offEdge);
        }

        void offer(Label candidate) {
            LabelFront front = labels.computeIfAbsent(candidate.state, unused -> new LabelFront());
            if (front.insert(candidate, budget.maxLabelsPerState)) {
                pending.add(candidate);
            }
        }

        private static Route trace(Label goal) {
            List<Point2> path = new ArrayList<>();
            List<Triangle> corridor = new ArrayList<>();
            for (Label current = goal; current != null; current = current.parent) {
                if (path.isEmpty() || !path.getLast().equals(current.state.position)) {
                    path.add(current.state.position);
                }
                if (corridor.isEmpty() || !corridor.getLast().equals(current.state.triangle)) {
                    corridor.add(current.state.triangle);
                }
            }
            Collections.reverse(path);
            Collections.reverse(corridor);
            return new Route(path, corridor, goal.time, goal.wet);
        }
    }
}
