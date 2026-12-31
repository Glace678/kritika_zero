// 【模块职责】给出凸体穿透深度夹界与分离方向。
// 【上游入口与下游输出】消费 Gjk 支持映射及单纯形，产出 EPA 收敛或未证状态。
// 【线程模型与不变量】扩展凸包需维护单一轮廓及有向边拓扑。
// 【安全修改指南（供人类与轻量 AI 阅读）】播种失败和迭代耗尽不记零侵入；验证共面与尖角。

package org.jfzr.physics.geometry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * EPA brackets penetration depth in metres by the nearest inner face and parallel
 * support plane. Normal is outward for A-B; use -normal * upperDepth for separation.
 * Every hull update checks the single silhouette loop, manifold edge orientation and Euler.
 * Never turn a seeding failure or exhausted refinement budget into a zero-depth result.
 */
public final class Epa {
    private static final int MAX_EXPANSIONS = 256;
    private static final double SEED_MARGIN = 1e-14;
    private static final List<Vec3> GRID_DIRECTIONS = gridDirections();

    public enum State {
        CONVERGED, SEPARATED, NO_INTERIOR_SEED, UNRESOLVED
    }

    public record Result(State state, double lowerDepth, double upperDepth, Vec3 normal,
                         int expansions, int vertexCount, int edgeCount, int faceCount) {
    }

    private record Edge(int from, int to) {
        Edge reverse() {
            return new Edge(to, from);
        }
    }

    private record Face(int first, int second, int third, Vec3 normal, double distance) {
        List<Edge> edges() {
            return List.of(new Edge(first, second), new Edge(second, third), new Edge(third, first));
        }
    }

    private record Topology(int vertices, int edges, int faces) {
    }

    private Epa() {
    }

    public static Result penetration(Gjk.Support support, Gjk.Result gjk, double tolerance) {
        if (!(tolerance > 0) || !Double.isFinite(tolerance)) {
            throw new IllegalArgumentException("invalid penetration tolerance");
        }
        if (gjk.lowerBound() > 0) {
            return new Result(State.SEPARATED, 0, 0, gjk.normal(), 0, 0, 0, 0);
        }
        List<Vec3> simplex = gjk.simplex();
        if (simplex == null || simplex.isEmpty()) {
            return noInteriorSeed();
        }
        List<Vec3> seed = seed(support, simplex);
        if (seed == null) {
            return noInteriorSeed();
        }
        Hull hull = Hull.create(seed);
        if (hull == null) {
            return noInteriorSeed();
        }
        return hull.refine(support, tolerance);
    }

    private static Result noInteriorSeed() {
        return new Result(State.NO_INTERIOR_SEED, 0, Double.POSITIVE_INFINITY, Vec3.ZERO, 0, 0, 0, 0);
    }

    private static List<Vec3> seed(Gjk.Support support, List<Vec3> gjkSimplex) {
        List<Vec3> vertices = new ArrayList<>(gjkSimplex);
        List<Vec3> found = tetraWithNewTip(vertices);
        if (found != null) {
            return found;
        }
        for (Vec3 direction : seedDirections(gjkSimplex)) {
            Vec3 corner = support.sample(direction);
            if (vertices.contains(corner)) {
                continue;
            }
            vertices.add(corner);
            found = tetraWithNewTip(vertices);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static List<Vec3> seedDirections(List<Vec3> simplex) {
        if (simplex.size() < 3) {
            return GRID_DIRECTIONS;
        }
        Vec3 anchor = simplex.getFirst();
        Vec3 normal = simplex.get(1).minus(anchor).cross(simplex.get(2).minus(anchor));
        double normSq = normal.normSquared();
        if (!(normSq > 0) || !Double.isFinite(normSq)) {
            return GRID_DIRECTIONS;
        }
        List<Vec3> directions = new ArrayList<>(2 + GRID_DIRECTIONS.size());
        directions.add(normal);
        directions.add(normal.times(-1));
        directions.addAll(GRID_DIRECTIONS);
        return directions;
    }

    private static List<Vec3> gridDirections() {
        List<Vec3> directions = new ArrayList<>(26);
        for (int x = -1; x <= 1; x++) {
            for (int y = -1; y <= 1; y++) {
                directions.add(new Vec3(x, y, -1));
                if (x != 0 || y != 0) {
                    directions.add(new Vec3(x, y, 0));
                }
                directions.add(new Vec3(x, y, 1));
            }
        }
        return List.copyOf(directions);
    }

    private static List<Vec3> tetraWithNewTip(List<Vec3> vertices) {
        if (vertices == null || vertices.size() < 4) {
            return null;
        }
        int tip = vertices.size() - 1;
        Vec3 fourth = vertices.get(tip);
        for (int first = 0; first < tip - 2; first++) {
            Vec3 anchor = vertices.get(first);
            for (int second = first + 1; second < tip - 1; second++) {
                List<Vec3> result = tryThirdPoint(vertices, anchor, second, tip, fourth);
                if (result != null) {
                    return result;
                }
            }
        }
        return null;
    }

    private static List<Vec3> tryThirdPoint(List<Vec3> vertices, Vec3 anchor, int second, int tip, Vec3 fourth) {
        Vec3 secondPoint = vertices.get(second);
        for (int third = second + 1; third < tip; third++) {
            Vec3 thirdPoint = vertices.get(third);
            double margin = SimplexProjection.interiorMargin(anchor, secondPoint, thirdPoint, fourth);
            if (margin > SEED_MARGIN
                    && SimplexProjection.containsOriginStrictly(anchor, secondPoint, thirdPoint, fourth)) {
                return List.of(anchor, secondPoint, thirdPoint, fourth);
            }
        }
        return null;
    }

    private static final class Hull {
        private final List<Vec3> vertices;
        private List<Face> faces;
        private Topology topology;
        private int expansions;

        private Hull(List<Vec3> vertices, List<Face> faces, Topology topology) {
            this.vertices = vertices;
            this.faces = faces;
            this.topology = topology;
        }

        static Hull create(List<Vec3> seed) {
            if (seed == null || seed.size() != 4) {
                return null;
            }
            List<Vec3> vertices = new ArrayList<>(seed);
            Face f0 = outwardFace(vertices, 0, 1, 2);
            Face f1 = outwardFace(vertices, 0, 1, 3);
            Face f2 = outwardFace(vertices, 0, 2, 3);
            Face f3 = outwardFace(vertices, 1, 2, 3);
            if (f0 == null || f1 == null || f2 == null || f3 == null) {
                return null;
            }
            List<Face> faces = List.of(f0, f1, f2, f3);
            Topology topology = verifyTopology(faces);
            if (topology == null) {
                return null;
            }
            return new Hull(vertices, faces, topology);
        }

        Result refine(Gjk.Support support, double tolerance) {
            for (int iteration = 0; iteration <= MAX_EXPANSIONS; iteration++) {
                Face nearest = faces.stream().min(Comparator.comparingDouble(Face::distance)).orElseThrow();
                Vec3 point = support.sample(nearest.normal);
                double dot = point.dot(nearest.normal);
                if (Double.isNaN(dot)) {
                    return result(State.UNRESOLVED, nearest, Double.POSITIVE_INFINITY);
                }
                double upper = Math.max(nearest.distance, dot);
                if (upper - nearest.distance <= tolerance) {
                    return result(State.CONVERGED, nearest, upper);
                }
                if (iteration == MAX_EXPANSIONS || vertices.contains(point) || !expand(point)) {
                    return result(State.UNRESOLVED, nearest, upper);
                }
            }
            throw new AssertionError("unreachable EPA iteration guard");
        }

        private boolean expand(Vec3 point) {
            Set<Edge> horizon = new LinkedHashSet<>();
            List<Face> kept = new ArrayList<>();
            for (Face face : faces) {
                if (isVisible(face, point)) {
                    addBoundary(horizon, face);
                } else {
                    kept.add(face);
                }
            }
            if (!isSingleLoop(horizon)) {
                return false;
            }
            int tip = vertices.size();
            vertices.add(point);
            if (!completeExpansion(horizon, kept, tip)) {
                vertices.removeLast();
                return false;
            }
            expansions++;
            return true;
        }

        private boolean isVisible(Face face, Vec3 point) {
            return Orient3.sign(vertices.get(face.first), vertices.get(face.second), vertices.get(face.third),
                    point) > 0;
        }

        private boolean completeExpansion(Set<Edge> horizon, List<Face> kept, int tip) {
            for (Edge edge : horizon) {
                Face added = face(vertices, edge.from, edge.to, tip);
                if (added == null || !(added.distance > 0) || !Double.isFinite(added.distance)) {
                    return false;
                }
                kept.add(added);
            }
            Topology candidate = verifyTopology(kept);
            if (candidate == null) {
                return false;
            }
            topology = candidate;
            faces = kept;
            return true;
        }

        private static Face outwardFace(List<Vec3> vertices, int first, int second, int third) {
            Face face = face(vertices, first, second, third);
            if (face == null) {
                return null;
            }
            if (face.distance < 0) {
                face = face(vertices, first, third, second);
            }
            if (face == null || !(face.distance > 0) || !Double.isFinite(face.distance)) {
                return null;
            }
            return face;
        }

        private static Face face(List<Vec3> vertices, int first, int second, int third) {
            Vec3 anchor = vertices.get(first);
            Vec3 firstEdge = vertices.get(second).minus(anchor);
            Vec3 secondEdge = vertices.get(third).minus(anchor);
            double maxAbs = Math.max(maxComponentAbs(firstEdge), maxComponentAbs(secondEdge));
            if (!(maxAbs > 0)) {
                return null;
            }
            int shift = -Math.getExponent(maxAbs);
            Vec3 normal = scaleVector(firstEdge, shift).cross(scaleVector(secondEdge, shift));
            Vec3 unit = normalizeScaled(normal);
            if (unit == null) {
                return null;
            }
            double distance = unit.dot(anchor);
            if (!Double.isFinite(distance)) {
                return null;
            }
            return new Face(first, second, third, unit, distance);
        }

        private static double maxComponentAbs(Vec3 vector) {
            return Math.max(Math.abs(vector.x()), Math.max(Math.abs(vector.y()), Math.abs(vector.z())));
        }

        private static Vec3 scaleVector(Vec3 vector, int shift) {
            return new Vec3(
                    Math.scalb(vector.x(), shift),
                    Math.scalb(vector.y(), shift),
                    Math.scalb(vector.z(), shift));
        }

        private static Vec3 normalizeScaled(Vec3 vector) {
            double maxAbs = maxComponentAbs(vector);
            if (!(maxAbs > 0)) {
                return null;
            }
            Vec3 scaled = scaleVector(vector, -Math.getExponent(maxAbs));
            double length = scaled.norm();
            if (!(length > 0) || !Double.isFinite(length)) {
                return null;
            }
            return scaled.times(1.0 / length);
        }

        private Result result(State state, Face face, double upper) {
            return new Result(state, face.distance, upper, face.normal,
                    expansions, topology.vertices, topology.edges, topology.faces);
        }
    }

    private static void addBoundary(Set<Edge> horizon, Face face) {
        for (Edge edge : face.edges()) {
            if (!horizon.remove(edge.reverse())) {
                horizon.add(edge);
            }
        }
    }

    private static boolean isSingleLoop(Set<Edge> horizon) {
        if (horizon.size() < 3) {
            return false;
        }
        Map<Integer, Integer> edges = new HashMap<>();
        Set<Integer> ends = new HashSet<>();
        for (Edge edge : horizon) {
            if (edges.put(edge.from, edge.to) != null || !ends.add(edge.to)) {
                return false;
            }
        }
        int start = horizon.iterator().next().from;
        int cursor = start;
        for (int visited = 1; visited <= horizon.size(); visited++) {
            Integer next = edges.get(cursor);
            if (next == null) {
                return false;
            }
            cursor = next;
            if (cursor == start) {
                return visited == horizon.size();
            }
        }
        return false;
    }

    private static Topology verifyTopology(List<Face> faces) {
        Set<Integer> vertices = new HashSet<>();
        Set<Edge> directed = new HashSet<>();
        for (Face face : faces) {
            for (Edge edge : face.edges()) {
                if (!directed.add(edge)) {
                    return null;
                }
                vertices.add(edge.from);
            }
        }
        for (Edge edge : directed) {
            if (!directed.contains(edge.reverse())) {
                return null;
            }
        }
        int edges = directed.size() / 2;
        if (vertices.size() - edges + faces.size() != 2) {
            return null;
        }
        return new Topology(vertices.size(), edges, faces.size());
    }
}
