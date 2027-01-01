// 【模块职责】核对路径在线段域内部及与障碍的净空距离。
// 【上游入口与下游输出】ShortestPath 和 WaterNavigation 用网格、候选线段及半径做验证。
// 【线程模型与不变量】精确有理算术判覆盖；恰切允许，不将其当额外余量。
// 【安全修改指南（供人类与轻量 AI 阅读）】改判定须测试切边和跨孔线段，勿用采样近似取代。

package org.jfzr.physics.navigation;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;

/**
 * Exact binary64 clearance certificates using decimal integers/rationals without
 * rounding. Tangency at distance R is permitted; callers can add extra margin.
 * Point visibility checks that an internal-edge-connected chain of overlapping
 * closed triangle intervals covers [0,1].
 */
public final class PathSafety {
    private PathSafety() {
    }

    public static boolean segmentInDomain(NavigationMesh mesh, Point2 start, Point2 finish) {
        return !reachableFinishFaces(mesh, start, finish, null).isEmpty();
    }

    static Set<Triangle> reachableFinishFaces(NavigationMesh mesh, Point2 start, Point2 finish,
                                              Set<Triangle> allowedStartFaces) {
        Map<Triangle, Interval> intervals = collectFaceIntervals(mesh, start, finish);
        List<Triangle> startFaces = facesAtEndpoint(intervals, Fraction.ZERO);
        List<Triangle> finishFaces = facesAtEndpoint(intervals, Fraction.ONE);
        if (startFaces.isEmpty() || finishFaces.isEmpty()) {
            return Set.of();
        }
        Set<Triangle> seeds = filterStartFaces(startFaces, allowedStartFaces);
        if (seeds.isEmpty()) {
            return Set.of();
        }
        Set<Triangle> reachable = reachableFaces(mesh, intervals, seeds);
        Set<Triangle> reachedFinish = new HashSet<>();
        for (Triangle face : finishFaces) {
            if (reachable.contains(face)) {
                reachedFinish.add(face);
            }
        }
        return reachedFinish;
    }

    static List<Set<Triangle>> localFaceComponents(NavigationMesh mesh, Point2 point) {
        List<Triangle> containing = mesh.locate(point);
        if (containing.isEmpty()) {
            return List.of();
        }
        Set<Triangle> remaining = new HashSet<>(containing);
        List<Set<Triangle>> components = new ArrayList<>();
        for (Triangle seed : containing) {
            if (!remaining.contains(seed)) {
                continue;
            }
            components.add(Set.copyOf(collectLocalComponent(mesh, seed, remaining)));
        }
        return components;
    }

    private static Set<Triangle> filterStartFaces(List<Triangle> startFaces, Set<Triangle> allowedStartFaces) {
        if (allowedStartFaces == null) {
            return new HashSet<>(startFaces);
        }
        Set<Triangle> seeds = new HashSet<>();
        for (Triangle face : startFaces) {
            if (allowedStartFaces.contains(face)) {
                seeds.add(face);
            }
        }
        return seeds;
    }

    private static Set<Triangle> collectLocalComponent(NavigationMesh mesh, Triangle seed, Set<Triangle> remaining) {
        Set<Triangle> component = new HashSet<>();
        ArrayDeque<Triangle> queue = new ArrayDeque<>();
        remaining.remove(seed);
        component.add(seed);
        queue.add(seed);
        while (!queue.isEmpty()) {
            enqueueLocalNeighbors(mesh, queue.removeFirst(), remaining, component, queue);
        }
        return component;
    }

    private static void enqueueLocalNeighbors(NavigationMesh mesh, Triangle current, Set<Triangle> remaining,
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

    private static Map<Triangle, Interval> collectFaceIntervals(NavigationMesh mesh, Point2 start, Point2 finish) {
        Map<Triangle, Interval> intervals = new LinkedHashMap<>();
        for (Triangle triangle : mesh.triangles()) {
            if (!boundsOverlap(triangle, start, finish)) {
                continue;
            }
            Interval interval = faceInterval(triangle, start, finish);
            if (interval != null) {
                intervals.put(triangle, interval);
            }
        }
        return intervals;
    }

    private static List<Triangle> facesAtEndpoint(Map<Triangle, Interval> intervals, Fraction parameter) {
        List<Triangle> matches = new ArrayList<>();
        for (Map.Entry<Triangle, Interval> entry : intervals.entrySet()) {
            if (entry.getValue().contains(parameter)) {
                matches.add(entry.getKey());
            }
        }
        return matches;
    }

    private static Set<Triangle> reachableFaces(NavigationMesh mesh, Map<Triangle, Interval> intervals,
                                                Set<Triangle> seeds) {
        Set<Triangle> visited = new HashSet<>(seeds);
        ArrayDeque<Triangle> queue = new ArrayDeque<>(seeds);
        while (!queue.isEmpty()) {
            enqueueAdjacentFaces(mesh, intervals, queue.removeFirst(), visited, queue);
        }
        return visited;
    }

    private static void enqueueAdjacentFaces(NavigationMesh mesh, Map<Triangle, Interval> intervals,
                                             Triangle current, Set<Triangle> visited, ArrayDeque<Triangle> queue) {
        Interval currentInterval = intervals.get(current);
        for (Edge edge : current.edges()) {
            if (mesh.boundaries().contains(edge)) {
                continue;
            }
            enqueueSharedEdgeNeighbors(mesh.adjacency().get(edge), intervals, currentInterval, visited, queue);
        }
    }

    private static void enqueueSharedEdgeNeighbors(List<Triangle> incident, Map<Triangle, Interval> intervals,
                                                   Interval currentInterval, Set<Triangle> visited,
                                                   ArrayDeque<Triangle> queue) {
        if (incident == null) {
            return;
        }
        for (Triangle neighbor : incident) {
            Interval neighborInterval = intervals.get(neighbor);
            if (neighborInterval != null && !visited.contains(neighbor) && currentInterval.overlaps(neighborInterval)) {
                visited.add(neighbor);
                queue.addLast(neighbor);
            }
        }
    }

    private static boolean boundsOverlap(Triangle triangle, Point2 start, Point2 finish) {
        double minX = Math.min(triangle.first().x(), Math.min(triangle.second().x(), triangle.third().x()));
        double maxX = Math.max(triangle.first().x(), Math.max(triangle.second().x(), triangle.third().x()));
        double minY = Math.min(triangle.first().y(), Math.min(triangle.second().y(), triangle.third().y()));
        double maxY = Math.max(triangle.first().y(), Math.max(triangle.second().y(), triangle.third().y()));
        return Math.min(start.x(), finish.x()) <= maxX && Math.max(start.x(), finish.x()) >= minX
            && Math.min(start.y(), finish.y()) <= maxY && Math.max(start.y(), finish.y()) >= minY;
    }

    private record Interval(Fraction minimum, Fraction maximum) {
        boolean contains(Fraction value) {
            return minimum.compareTo(value) <= 0 && maximum.compareTo(value) >= 0;
        }

        boolean overlaps(Interval other) {
            return minimum.compareTo(other.maximum) <= 0 && other.minimum.compareTo(maximum) <= 0;
        }
    }

    private static Interval faceInterval(Triangle triangle, Point2 start, Point2 finish) {
        Fraction minimum = Fraction.ZERO;
        Fraction maximum = Fraction.ONE;
        List<Point2> ring = List.of(triangle.first(), triangle.second(), triangle.third());
        for (int index = 0; index < 3; index++) {
            Point2 left = ring.get(index);
            Point2 right = ring.get((index + 1) % 3);
            int startSign = ExactPredicates.orient2d(left, right, start);
            int finishSign = ExactPredicates.orient2d(left, right, finish);
            if (startSign < 0 && finishSign < 0) {
                return null;
            }
            if (startSign < 0) {
                minimum = minimum.max(crossing(left, right, start, finish));
            } else if (finishSign < 0) {
                maximum = maximum.min(crossing(left, right, start, finish));
            }
        }
        if (minimum.compareTo(maximum) > 0) {
            return null;
        }
        return new Interval(minimum, maximum);
    }

    private static Fraction crossing(Point2 left, Point2 right, Point2 start, Point2 finish) {
        Vector direction = new Vector(right, left);
        BigDecimal startSide = direction.cross(new Vector(start, left)).abs();
        BigDecimal finishSide = direction.cross(new Vector(finish, left)).abs();
        return new Fraction(startSide, startSide.add(finishSide));
    }

    public static boolean hasClearance(NavigationMesh mesh, List<Point2> path, double radius) {
        if (!Double.isFinite(radius) || radius < 0 || path.isEmpty()) {
            throw new IllegalArgumentException("Radius and path must be valid");
        }
        Set<Triangle> activeFaces = null;
        for (int index = 0; index < path.size(); index++) {
            Point2 start = path.get(Math.max(0, index - 1));
            Point2 finish = path.get(index);
            Set<Triangle> nextFaces = reachableFinishFaces(mesh, start, finish, activeFaces);
            if (nextFaces.isEmpty() || !clearsWalls(mesh, start, finish, radius)) {
                return false;
            }
            activeFaces = nextFaces;
        }
        return true;
    }

    static boolean clearsWalls(NavigationMesh mesh, Point2 start, Point2 finish, double radius) {
        if (radius == 0) {
            return true;
        }
        BigDecimal radiusSquared = new BigDecimal(radius).pow(2);
        for (Edge wall : mesh.boundaries()) {
            if (withinExpandedBounds(start, finish, wall, radius)
                && !clearsWall(start, finish, wall, radiusSquared)) {
                return false;
            }
        }
        return true;
    }

    private static boolean withinExpandedBounds(Point2 start, Point2 finish, Edge wall, double radius) {
        // Round every bound outwards; a discarded wall is provably at least radius away.
        double minX = Math.nextDown(Math.min(start.x(), finish.x()) - radius);
        double minY = Math.nextDown(Math.min(start.y(), finish.y()) - radius);
        double maxX = Math.nextUp(Math.max(start.x(), finish.x()) + radius);
        double maxY = Math.nextUp(Math.max(start.y(), finish.y()) + radius);
        return Math.min(wall.first().x(), wall.second().x()) <= maxX
            && Math.max(wall.first().x(), wall.second().x()) >= minX
            && Math.min(wall.first().y(), wall.second().y()) <= maxY
            && Math.max(wall.first().y(), wall.second().y()) >= minY;
    }

    private static boolean clearsWall(Point2 start, Point2 finish, Edge wall, BigDecimal radiusSquared) {
        return !Planar.crossProperly(start, finish, wall.first(), wall.second())
            && distanceAtLeast(start, wall.first(), wall.second(), radiusSquared)
            && distanceAtLeast(finish, wall.first(), wall.second(), radiusSquared)
            && distanceAtLeast(wall.first(), start, finish, radiusSquared)
            && distanceAtLeast(wall.second(), start, finish, radiusSquared);
    }

    private static boolean distanceAtLeast(Point2 query, Point2 start, Point2 finish, BigDecimal radiusSquared) {
        Vector axis = new Vector(finish, start);
        Vector offset = new Vector(query, start);
        BigDecimal projectionNumerator = axis.dot(offset);
        BigDecimal lengthSquared = axis.dot(axis);
        if (projectionNumerator.signum() <= 0) {
            return offset.dot(offset).compareTo(radiusSquared) >= 0;
        }
        if (projectionNumerator.compareTo(lengthSquared) >= 0) {
            Vector endOffset = new Vector(query, finish);
            return endOffset.dot(endOffset).compareTo(radiusSquared) >= 0;
        }
        return axis.cross(offset).pow(2).compareTo(radiusSquared.multiply(lengthSquared)) >= 0;
    }

    private record Vector(BigDecimal x, BigDecimal y) {
        Vector(Point2 point, Point2 origin) {
            this(new BigDecimal(point.x()).subtract(new BigDecimal(origin.x())),
                new BigDecimal(point.y()).subtract(new BigDecimal(origin.y())));
        }

        BigDecimal cross(Vector other) {
            return x.multiply(other.y).subtract(y.multiply(other.x));
        }

        BigDecimal dot(Vector other) {
            return x.multiply(other.x).add(y.multiply(other.y));
        }
    }

    private record Fraction(BigDecimal numerator, BigDecimal denominator) implements Comparable<Fraction> {
        private static final Fraction ZERO = new Fraction(BigDecimal.ZERO, BigDecimal.ONE);
        private static final Fraction ONE = new Fraction(BigDecimal.ONE, BigDecimal.ONE);

        @Override
        public int compareTo(Fraction other) {
            return numerator.multiply(other.denominator).compareTo(other.numerator.multiply(denominator));
        }

        Fraction min(Fraction other) {
            if (compareTo(other) <= 0) {
                return this;
            }
            return other;
        }

        Fraction max(Fraction other) {
            if (compareTo(other) >= 0) {
                return this;
            }
            return other;
        }
    }
}
