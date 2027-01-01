// 【模块职责】给出凸体穿透深度夹界与分离方向。
// 【上游入口与下游输出】消费 Gjk 支持映射及单纯形，产出 EPA 收敛或未证状态。
// 【线程模型与不变量】扩展凸包需维护单一轮廓及有向边拓扑。
// 【安全修改指南（供人类与轻量 AI 阅读）】播种失败和迭代耗尽不记零侵入；验证共面与尖角。

package org.jfzr.physics.geometry;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.PriorityQueue;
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
    private static final double REL_EPS = 1e-9;
    private static final double STAGNATION_EPS = 0x1p-48;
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

    private static final class Face {
        final int first;
        final int second;
        final int third;
        final Vec3 normal;
        final double distance;
        boolean active = true;
        int listIndex = -1;
        int visitStamp = 0;
        Face adj0;
        Face adj1;
        Face adj2;

        Face(int first, int second, int third, Vec3 normal, double distance) {
            this.first = first;
            this.second = second;
            this.third = third;
            this.normal = normal;
            this.distance = distance;
        }

        int edgeFrom(int edge) {
            return switch (edge) {
                case 0 -> first;
                case 1 -> second;
                default -> third;
            };
        }

        int edgeTo(int edge) {
            return switch (edge) {
                case 0 -> second;
                case 1 -> third;
                default -> first;
            };
        }

        Face neighbor(int edge) {
            return switch (edge) {
                case 0 -> adj0;
                case 1 -> adj1;
                default -> adj2;
            };
        }

        void setNeighbor(int edge, Face neighbor) {
            if (edge == 0) {
                adj0 = neighbor;
            } else if (edge == 1) {
                adj1 = neighbor;
            } else {
                adj2 = neighbor;
            }
        }

        int edgeIndex(int from, int to) {
            if (first == from && second == to) return 0;
            if (second == from && third == to) return 1;
            if (third == from && first == to) return 2;
            return -1;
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
        List<Vec3> seed = seed(support, gjk.simplex());
        if (seed == null) {
            return new Result(State.NO_INTERIOR_SEED, 0, Double.POSITIVE_INFINITY, Vec3.ZERO, 0, 0, 0, 0);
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
        if (!(normal.normSquared() > 0)) {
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
        private final Set<Vec3> vertexSet;
        private final List<Face> activeFaces;
        private final PriorityQueue<Face> heap;
        private final int[] vertexFaceCount;
        private final List<Face> visibleScratch;
        private final int[] horizonEdgeByFrom;
        private final int[] horizonFromStamp;
        private final int[] horizonToStamp;
        private int[] horizonFrom;
        private int[] horizonTo;
        private Face[] horizonOutsideFace;
        private int[] horizonOutsideEdge;
        private int[] orderedHorizon;
        private int bfsStamp;
        private int activeVertexCount;
        private int activeEdgeCount;
        private int activeFaceCount;
        private int expansions;

        static Hull create(List<Vec3> seed) {
            if (seed == null || seed.size() != 4) return null;
            Hull hull = new Hull(seed);
            return hull.initialized ? hull : null;
        }

        private final boolean initialized;

        private Hull(List<Vec3> seed) {
            int maxVertices = 4 + MAX_EXPANSIONS;
            vertices = new ArrayList<>(maxVertices);
            vertices.addAll(seed);
            vertexSet = new HashSet<>(seed);
            activeFaces = new ArrayList<>(64);
            heap = new PriorityQueue<>(64, Comparator.comparingDouble(face -> face.distance));
            vertexFaceCount = new int[maxVertices];
            visibleScratch = new ArrayList<>(32);
            horizonEdgeByFrom = new int[maxVertices];
            horizonFromStamp = new int[maxVertices];
            horizonToStamp = new int[maxVertices];
            horizonFrom = new int[32];
            horizonTo = new int[32];
            horizonOutsideFace = new Face[32];
            horizonOutsideEdge = new int[32];
            orderedHorizon = new int[32];
            Face f0 = outwardFace(0, 1, 2);
            Face f1 = outwardFace(0, 1, 3);
            Face f2 = outwardFace(0, 2, 3);
            Face f3 = outwardFace(1, 2, 3);
            if (f0 == null || f1 == null || f2 == null || f3 == null) { initialized = false; return; }
            activateFace(f0); activateFace(f1); activateFace(f2); activateFace(f3);
            Topology initial = verifyTopology(activeFaces);
            if (initial == null || !linkInitialAdjacency(activeFaces)) { initialized = false; return; }
            activeVertexCount = initial.vertices;
            activeEdgeCount = initial.edges;
            activeFaceCount = initial.faces;
            initialized = true;
        }

        Result refine(Gjk.Support support, double tolerance) {
            for (int iteration = 0; iteration <= MAX_EXPANSIONS; iteration++) {
                Face nearest = nearestFace();
                Vec3 point = support.sample(nearest.normal);
                double supportProjection = point.dot(nearest.normal);
                if (Double.isNaN(supportProjection)) {
                    return result(State.UNRESOLVED, nearest, Double.POSITIVE_INFINITY);
                }
                double upper = Math.max(nearest.distance, supportProjection);
                double scale = Math.max(1.0, upper);
                double effectiveTolerance = Math.max(tolerance, REL_EPS * scale);
                if (upper - nearest.distance <= effectiveTolerance
                        || supportProjection - nearest.distance <= STAGNATION_EPS * scale) {
                    return result(State.CONVERGED, nearest, upper);
                }
                if (iteration == MAX_EXPANSIONS || vertexSet.contains(point) || !expand(point, nearest)) {
                    return result(State.UNRESOLVED, nearest, upper);
                }
            }
            throw new AssertionError("unreachable EPA iteration guard");
        }

        private Face nearestFace() {
            while (!heap.isEmpty() && !heap.peek().active) {
                heap.poll();
            }
            Face face = heap.peek();
            if (face == null) {
                throw new IllegalStateException("no active EPA face");
            }
            return face;
        }

        private boolean expand(Vec3 point, Face seedFace) {
            if (!isVisible(seedFace, point)) {
                return false;
            }
            int horizonCount = collectVisibleAndHorizon(point, seedFace);
            if (horizonCount < 3 || visibleScratch.size() == activeFaces.size()) {
                return false;
            }
            if (!orderHorizonSingleLoop(horizonCount)) {
                return false;
            }
            int tip = vertices.size();
            vertices.add(point);
            List<Face> added = buildFanFaces(horizonCount, tip);
            if (added == null || !commitExpansion(visibleScratch, horizonCount, added, point)) {
                vertices.removeLast();
                return false;
            }
            expansions++;
            return true;
        }

        private int collectVisibleAndHorizon(Vec3 point, Face seedFace) {
            visibleScratch.clear();
            bfsStamp += 2;
            int visStamp = bfsStamp;
            int invisStamp = visStamp - 1;
            seedFace.visitStamp = visStamp;
            visibleScratch.add(seedFace);
            int horizonCount = 0;
            for (int qi = 0; qi < visibleScratch.size(); qi++) {
                Face current = visibleScratch.get(qi);
                for (int edge = 0; edge < 3; edge++) {
                    Face neighbor = current.neighbor(edge);
                    if (neighbor == null || !neighbor.active) {
                        return -1;
                    }
                    if (neighbor.visitStamp == visStamp) {
                        continue;
                    }
                    if (neighbor.visitStamp != invisStamp && isVisible(neighbor, point)) {
                        neighbor.visitStamp = visStamp;
                        visibleScratch.add(neighbor);
                        continue;
                    }
                    neighbor.visitStamp = invisStamp;
                    int from = current.edgeFrom(edge);
                    int to = current.edgeTo(edge);
                    int outsideEdge = neighbor.edgeIndex(to, from);
                    if (outsideEdge < 0) {
                        return -1;
                    }
                    ensureHorizonCapacity(horizonCount + 1);
                    horizonFrom[horizonCount] = from;
                    horizonTo[horizonCount] = to;
                    horizonOutsideFace[horizonCount] = neighbor;
                    horizonOutsideEdge[horizonCount] = outsideEdge;
                    horizonCount++;
                }
            }
            return horizonCount;
        }

        private void ensureHorizonCapacity(int needed) {
            if (needed <= horizonFrom.length) {
                return;
            }
            int nextSize = horizonFrom.length * 2;
            horizonFrom = Arrays.copyOf(horizonFrom, nextSize);
            horizonTo = Arrays.copyOf(horizonTo, nextSize);
            horizonOutsideFace = Arrays.copyOf(horizonOutsideFace, nextSize);
            horizonOutsideEdge = Arrays.copyOf(horizonOutsideEdge, nextSize);
            orderedHorizon = Arrays.copyOf(orderedHorizon, nextSize);
        }

        private boolean orderHorizonSingleLoop(int horizonCount) {
            int stamp = bfsStamp;
            for (int i = 0; i < horizonCount; i++) {
                int from = horizonFrom[i];
                int to = horizonTo[i];
                if (horizonFromStamp[from] == stamp || horizonToStamp[to] == stamp) {
                    return false;
                }
                horizonFromStamp[from] = stamp;
                horizonToStamp[to] = stamp;
                horizonEdgeByFrom[from] = i;
            }
            int start = horizonFrom[0];
            int cursor = start;
            for (int step = 0; step < horizonCount; step++) {
                if (horizonFromStamp[cursor] != stamp) {
                    return false;
                }
                int edgeIdx = horizonEdgeByFrom[cursor];
                orderedHorizon[step] = edgeIdx;
                cursor = horizonTo[edgeIdx];
                if (cursor == start) {
                    return step + 1 == horizonCount;
                }
            }
            return false;
        }

        private List<Face> buildFanFaces(int horizonCount, int tip) {
            List<Face> added = new ArrayList<>(horizonCount);
            for (int i = 0; i < horizonCount; i++) {
                int idx = orderedHorizon[i];
                Face fan = face(horizonFrom[idx], horizonTo[idx], tip);
                if (fan == null || !Double.isFinite(fan.distance) || fan.distance <= 0) {
                    return null;
                }
                added.add(fan);
            }
            return added;
        }

        private boolean commitExpansion(List<Face> visible, int horizonCount, List<Face> added, Vec3 point) {
            int nextFaces = activeFaceCount - visible.size() + added.size();
            if (nextFaces < 4 || (3 * nextFaces) % 2 != 0) {
                return false;
            }
            int nextEdges = (3 * nextFaces) / 2;
            int removedVertices = decrementVisibleVertices(visible);
            int nextVertices = activeVertexCount - removedVertices + 1;
            if (!horizonVerticesLive(horizonCount) || nextVertices - nextEdges + nextFaces != 2) {
                restoreVisibleVertices(visible);
                return false;
            }
            linkFanAdjacency(horizonCount, added);
            for (Face face : visible) {
                deactivateFace(face);
            }
            for (Face fan : added) {
                activateFace(fan);
            }
            vertexSet.add(point);
            activeVertexCount = nextVertices;
            activeEdgeCount = nextEdges;
            activeFaceCount = nextFaces;
            return true;
        }

        private void linkFanAdjacency(int horizonCount, List<Face> added) {
            for (int i = 0; i < horizonCount; i++) {
                int idx = orderedHorizon[i];
                Face fan = added.get(i);
                Face outside = horizonOutsideFace[idx];
                fan.adj0 = outside;
                fan.adj1 = added.get((i + 1) % horizonCount);
                fan.adj2 = added.get((i + horizonCount - 1) % horizonCount);
                outside.setNeighbor(horizonOutsideEdge[idx], fan);
            }
        }

        private int decrementVisibleVertices(List<Face> visible) {
            int removed = 0;
            for (Face face : visible) {
                if (--vertexFaceCount[face.first] == 0) {
                    removed++;
                }
                if (--vertexFaceCount[face.second] == 0) {
                    removed++;
                }
                if (--vertexFaceCount[face.third] == 0) {
                    removed++;
                }
            }
            return removed;
        }

        private void restoreVisibleVertices(List<Face> visible) {
            for (Face face : visible) {
                vertexFaceCount[face.first]++;
                vertexFaceCount[face.second]++;
                vertexFaceCount[face.third]++;
            }
        }

        private boolean horizonVerticesLive(int horizonCount) {
            for (int i = 0; i < horizonCount; i++) {
                int idx = orderedHorizon[i];
                if (vertexFaceCount[horizonFrom[idx]] <= 0 || vertexFaceCount[horizonTo[idx]] <= 0) {
                    return false;
                }
            }
            return true;
        }

        private void activateFace(Face face) {
            face.active = true;
            face.listIndex = activeFaces.size();
            activeFaces.add(face);
            heap.offer(face);
            vertexFaceCount[face.first]++;
            vertexFaceCount[face.second]++;
            vertexFaceCount[face.third]++;
        }

        private void deactivateFace(Face face) {
            face.active = false;
            int index = face.listIndex;
            int lastIndex = activeFaces.size() - 1;
            if (index != lastIndex) {
                Face moved = activeFaces.get(lastIndex);
                activeFaces.set(index, moved);
                moved.listIndex = index;
            }
            activeFaces.remove(lastIndex);
            face.listIndex = -1;
        }

        private boolean isVisible(Face face, Vec3 point) {
            return Orient3.sign(vertices.get(face.first), vertices.get(face.second), vertices.get(face.third),
                    point) > 0;
        }

        private Face outwardFace(int first, int second, int third) {
            Face face = face(first, second, third);
            if (face == null) {
                throw new IllegalArgumentException("degenerate EPA seed");
            }
            if (face.distance < 0) {
                return face(first, third, second);
            }
            return face;
        }

        private Face face(int first, int second, int third) {
            Vec3 anchor = vertices.get(first);
            Vec3 normal = vertices.get(second).minus(anchor).cross(vertices.get(third).minus(anchor));
            if (!(normal.normSquared() > 0)) {
                return null;
            }
            Vec3 unit = normal.normalized();
            return new Face(first, second, third, unit, unit.dot(anchor));
        }

        private Result result(State state, Face face, double upper) {
            assert verifyTopology(activeFaces) != null : "EPA final topology invariant violated";
            assert verifyAdjacency(activeFaces) : "EPA final adjacency invariant violated";
            return new Result(state, face.distance, upper, face.normal,
                    expansions, activeVertexCount, activeEdgeCount, activeFaceCount);
        }
    }

    private static boolean linkInitialAdjacency(List<Face> faces) {
        for (Face face : faces) {
            for (int edge = 0; edge < 3; edge++) {
                Face twin = findTwinFace(faces, face, face.edgeTo(edge), face.edgeFrom(edge));
                if (twin == null) {
                    return false;
                }
                face.setNeighbor(edge, twin);
            }
        }
        return true;
    }

    private static Face findTwinFace(List<Face> faces, Face self, int from, int to) {
        for (Face candidate : faces) {
            if (candidate != self && candidate.edgeIndex(from, to) >= 0) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean verifyAdjacency(List<Face> faces) {
        for (Face face : faces) {
            for (int edge = 0; edge < 3; edge++) {
                Face neighbor = face.neighbor(edge);
                if (neighbor == null || !neighbor.active) {
                    return false;
                }
                int twinEdge = neighbor.edgeIndex(face.edgeTo(edge), face.edgeFrom(edge));
                if (twinEdge < 0 || neighbor.neighbor(twinEdge) != face) {
                    return false;
                }
            }
        }
        return true;
    }

    private static Topology verifyTopology(List<Face> faces) {
        Set<Integer> vertices = new HashSet<>();
        Set<Edge> directed = new HashSet<>();
        for (Face face : faces) {
            if (!addCheckedEdge(directed, vertices, face.first, face.second)
                    || !addCheckedEdge(directed, vertices, face.second, face.third)
                    || !addCheckedEdge(directed, vertices, face.third, face.first)) {
                return null;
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

    private static boolean addCheckedEdge(Set<Edge> directed, Set<Integer> vertices, int from, int to) {
        if (!directed.add(new Edge(from, to))) {
            return false;
        }
        vertices.add(from);
        return true;
    }

    private static double maxComponentAbs(Vec3 v) {
        return Math.max(Math.abs(v.x()), Math.max(Math.abs(v.y()), Math.abs(v.z())));
    }
    private static Vec3 scaleVector(Vec3 v, int shift) {
        return new Vec3(Math.scalb(v.x(), shift), Math.scalb(v.y(), shift), Math.scalb(v.z(), shift));
    }
    private static Vec3 normalizeScaled(Vec3 v) {
        double m = maxComponentAbs(v);
        if (!(m > 0)) return null;
        Vec3 s = scaleVector(v, -Math.getExponent(m));
        double len = s.norm();
        return (len > 0 && Double.isFinite(len)) ? s.times(1.0 / len) : null;
    }
}
