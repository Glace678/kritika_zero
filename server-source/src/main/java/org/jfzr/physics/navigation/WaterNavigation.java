// 【模块职责】按时间及涉水长度在采样门户图求非支配路线。
// 【上游入口与下游输出】TerrainNavigation 供网格及深水材料；PathSafety 核查正半径净空。
// 【线程模型与不变量】结果只保证采样图，地速、阻尼和最大深度须单位一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】改权重或采样后复核非支配性，勿宣称连续全局最优。

package org.jfzr.physics.navigation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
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

    public static List<Route> pareto(NavigationMesh mesh, Point2 start, Point2 finish, Policy policy,
                                     ToDoubleFunction<Triangle> depthFunction) {
        return paretoWithSurfaces(mesh, start, finish, policy, triangle ->
            new Surface(depthFunction.applyAsDouble(triangle), policy.drag, policy.maximumDepth));
    }

    public static List<Route> paretoWithSurfaces(NavigationMesh mesh, Point2 start, Point2 finish, Policy policy,
                                                  Function<Triangle, Surface> profile) {
        Map<Triangle, Surface> surfaces = new HashMap<>();
        NavigationMesh allowed = mesh.keepFaces(triangle -> {
            Surface surface = profile.apply(triangle);
            surfaces.put(triangle, surface);
            return surface.canWade(policy.maximumDepth);
        });
        Search search = new Search(allowed, finish, policy, surfaces);
        if (!PathSafety.clearsWalls(allowed, start, start, policy.radius)
            || !PathSafety.clearsWalls(allowed, finish, finish, policy.radius)) {
            return List.of();
        }
        for (Triangle triangle : allowed.locate(start)) {
            search.offer(new Label(new State(triangle, start), 0, 0, null));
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

        Label(State state, double time, double wet, Label parent) {
            this.state = state;
            this.time = time;
            this.wet = wet;
            this.parent = parent;
        }

        boolean dominatesOrEquals(Label other) {
            return time <= other.time && wet <= other.wet;
        }
    }

    private static final class Search {
        private final NavigationMesh mesh;
        private final Point2 goal;
        private final Policy policy;
        private final Map<Triangle, Surface> surfaces;
        private final Map<State, List<Label>> labels = new HashMap<>();
        private final List<Label> completed = new ArrayList<>();
        private final PriorityQueue<Label> pending;

        Search(NavigationMesh mesh, Point2 goal, Policy policy, Map<Triangle, Surface> surfaces) {
            this.mesh = mesh;
            this.goal = goal;
            this.policy = policy;
            this.surfaces = surfaces;
            pending = new PriorityQueue<>(Comparator.comparingDouble(this::priority));
        }

        List<Route> run() {
            while (!pending.isEmpty()) {
                Label current = pending.remove();
                if (!labels.get(current.state).contains(current) || boundedByCompleted(current)) {
                    continue;
                }
                if (current.state.triangle.contains(goal) && permitted(current, goal)) {
                    insert(completed, transition(current, current.state.triangle, goal));
                }
                visitNeighbors(current);
            }
            return completed.stream().sorted(Comparator.comparingDouble(label -> label.time))
                .map(Search::trace).toList();
        }

        private boolean boundedByCompleted(Label current) {
            // Adding nonnegative rounded costs is monotone. Do not use an approximate
            // floating heuristic to prune a route that might only differ by one ulp.
            for (Label finish : completed) {
                if (finish.time <= current.time && finish.wet <= current.wet) {
                    return true;
                }
            }
            return false;
        }

        private double priority(Label label) {
            return label.time + label.state.position.distance(goal) / policy.landSpeed;
        }

        private void visitNeighbors(Label current) {
            for (Edge edge : current.state.triangle.edges()) {
                if (mesh.boundaries().contains(edge)) {
                    continue;
                }
                for (Triangle neighbor : mesh.adjacency().get(edge)) {
                    if (!neighbor.equals(current.state.triangle)) {
                        visitPortal(current, edge, neighbor);
                    }
                }
            }
        }

        private void visitPortal(Label current, Edge edge, Triangle neighbor) {
            Point2 midpoint = new Point2(edge.first().x() * 0.5 + edge.second().x() * 0.5,
                edge.first().y() * 0.5 + edge.second().y() * 0.5);
            for (Point2 sample : List.of(edge.first(), midpoint, edge.second())) {
                // Rounded midpoint can leave the actual segment; reject rather than trust a tiny tolerance.
                if (Planar.onSegment(sample, edge.first(), edge.second()) && permitted(current, sample)) {
                    offer(transition(current, neighbor, sample));
                }
            }
        }

        private boolean permitted(Label current, Point2 next) {
            return current.state.triangle.contains(next)
                && PathSafety.clearsWalls(mesh, current.state.position, next, policy.radius);
        }

        private Label transition(Label from, Triangle next, Point2 point) {
            double length = from.state.position.distance(point);
            Surface surface = surfaces.get(from.state.triangle);
            double time = from.time + length / surface.speed(policy.landSpeed);
            double wet = from.wet;
            if (surface.depth > 0) {
                wet += length;
            }
            if (!Double.isFinite(time) || !Double.isFinite(wet)) {
                throw new IllegalArgumentException("Route cost outside finite binary64 range");
            }
            return new Label(new State(next, point), time, wet, from);
        }

        void offer(Label candidate) {
            List<Label> bucket = labels.computeIfAbsent(candidate.state, unused -> new ArrayList<>());
            if (insert(bucket, candidate)) {
                pending.add(candidate);
            }
        }

        private static boolean insert(List<Label> bucket, Label candidate) {
            for (Label earlier : bucket) {
                if (earlier.dominatesOrEquals(candidate)) {
                    return false;
                }
            }
            bucket.removeIf(candidate::dominatesOrEquals);
            bucket.add(candidate);
            return true;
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
