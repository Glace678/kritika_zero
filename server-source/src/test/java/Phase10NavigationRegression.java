import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.ExactPredicates;
import org.jfzr.physics.navigation.Funnel;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Planar;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.ShortestPath;
import org.jfzr.physics.navigation.WaterNavigation;

/** Phase 10 verified independently from server sessions, SQLite, and Windows binaries. */
public final class Phase10NavigationRegression {
    private static final long POLYGON_SEED = 0x2CD8A4E2L;

    private Phase10NavigationRegression() {
    }

    public static void main(String[] arguments) {
        long started = System.nanoTime();
        Phase10NavigationPredicateOracle.verify(10_000);
        Phase10NavigationPredicateOracle.verifyWideExponents(400);
        long predicatesDone = System.nanoTime();
        SplittableRandom random = new SplittableRandom(POLYGON_SEED);
        double maxError = 0;
        for (int index = 0; index < 1_000; index++) {
            maxError = Math.max(maxError, verifyNonConvex(random));
        }
        for (int index = 0; index < 200; index++) {
            verifyIrregular(random);
        }
        int frontSize = verifyWater();
        long ended = System.nanoTime();
        System.out.printf(java.util.Locale.ROOT, """
            {
              "adversarialPointSets": 10000,
              "wideExponentSets": 400,
              "independentlyVerifiedSigns": 40800,
              "predicateSignMismatches": 0,
              "verifiedOrthogonalNonConvexPolygons": 1000,
              "additionalIrregularPolygons": 200,
              "topologyFailures": 0,
              "maximumAnalyticPathError": %.17g,
              "knownTradeoffParetoSize": %d,
              "predicateOracleElapsedMs": %.3f,
              "meshAndPathElapsedMs": %.3f
            }
            """, maxError, frontSize, (predicatesDone - started) / 1e6, (ended - predicatesDone) / 1e6);
    }

    private static double verifyNonConvex(SplittableRandom random) {
        double halfWidth = random.nextInt(2, 13) * 0.25;
        double halfHeight = random.nextInt(1, 13) * 0.25;
        double width = random.nextInt(15, 23);
        double height = random.nextInt(10, 15);
        List<Point2> outside = List.of(point(-width, -height), point(0, -height), point(width, -height),
            point(width, height), point(7, height), point(7, height - 2), point(5, height - 2),
            point(5, height), point(-width, height));
        List<Point2> centerHole = rectangle(-halfWidth, -halfHeight, halfWidth, halfHeight);
        List<Point2> topHole = rectangle(-7, height - 3, -4, height - 1);
        List<Point2> topRightHole = rectangle(9, height - 3, 11, height - 1);
        Edge shore = new Edge(point(-width, -height + 1), point(width, -height + 1));
        NavigationMesh mesh = ConstrainedDelaunay.build(outside, List.of(centerHole, topHole, topRightHole),
            List.of(shore));
        verifyMesh(mesh);
        Point2 start = point(-width + 1.375, 0.03125);
        Point2 finish = point(width - 1.25, -0.0625);
        double optimum = Math.min(viaObstacle(start, finish, halfWidth, halfHeight),
            viaObstacle(start, finish, halfWidth, -halfHeight));
        List<Point2> path = ShortestPath.find(mesh, start, finish);
        require(!path.isEmpty() && PathSafety.hasClearance(mesh, path, 0), "Global route certificate failed");
        double error = Math.abs(length(path) - optimum);
        require(error <= 1e-12, "Route disagrees with analytic rectangle-detour optimum");
        return error;
    }

    private static void verifyIrregular(SplittableRandom random) {
        List<Point2> outside = radialRing(random, 0, 0, 38, 55, 17);
        List<Point2> left = radialRing(random, -12, 0, 5, 8, 9);
        List<Point2> right = radialRing(random, 12, 0, 4, 8, 10);
        NavigationMesh mesh = ConstrainedDelaunay.build(outside, List.of(left, right), List.of());
        verifyMesh(mesh);
        List<Point2> path = ShortestPath.find(mesh, point(-27, 1), point(26, -1));
        require(!path.isEmpty() && PathSafety.hasClearance(mesh, path, 0), "Irregular path must stay in domain");
    }

    private static List<Point2> radialRing(SplittableRandom random, double x, double y, double inner,
                                           double outer, int count) {
        List<Point2> ring = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            double angle = 2 * Math.PI * index / count;
            double distance = random.nextDouble(inner, outer);
            ring.add(point(x + distance * Math.cos(angle), y + distance * Math.sin(angle)));
        }
        return ring;
    }

    static void verifyMesh(NavigationMesh mesh) {
        List<Edge> edges = new ArrayList<>(mesh.adjacency().keySet());
        require(!mesh.triangles().isEmpty(), "Expected at least one walkable face");
        for (Triangle triangle : mesh.triangles()) {
            require(ExactPredicates.orient2d(triangle.first(), triangle.second(), triangle.third()) > 0,
                "All faces must have positive area");
        }
        for (int index = 0; index < edges.size(); index++) {
            Edge edge = edges.get(index);
            verifyEdge(mesh, edge);
            for (int earlier = 0; earlier < index; earlier++) {
                Edge other = edges.get(earlier);
                require(!invalidIntersection(edge, other), "Crossing mesh edges or unstitched T junction");
            }
        }
    }

    private static boolean invalidIntersection(Edge left, Edge right) {
        if (Planar.crossProperly(left.first(), left.second(), right.first(), right.second())) {
            return true;
        }
        return interior(left.first(), right) || interior(left.second(), right)
            || interior(right.first(), left) || interior(right.second(), left);
    }

    private static boolean interior(Point2 point, Edge edge) {
        if (point.equals(edge.first()) || point.equals(edge.second())) {
            return false;
        }
        return Planar.onSegment(point, edge.first(), edge.second());
    }

    private static void verifyEdge(NavigationMesh mesh, Edge edge) {
        List<Triangle> owners = mesh.adjacency().get(edge);
        if (mesh.boundaries().contains(edge)) {
            require(owners.size() == 1, "Boundary must have one face");
            return;
        }
        require(owners.size() == 2, "Interior edge must have two faces");
        if (!mesh.constraints().contains(edge)) {
            Triangle first = owners.getFirst();
            Triangle second = owners.getLast();
            int legality = ExactPredicates.incircle(
                first.first(), first.second(), first.third(), second.opposite(edge));
            require(legality <= 0,
                "Unconstrained edge violates local Delaunay");
        }
    }

    private static int verifyWater() {
        NavigationMesh mesh = waterMesh();
        Point2 start = point(4, 5);
        Point2 goal = point(8, 5);
        WaterNavigation.Policy policy = new WaterNavigation.Policy(4, 0.05, 2, 0);
        List<WaterNavigation.Route> routes = WaterNavigation.pareto(mesh, start, goal, policy,
            triangle -> squareDepth(triangle.centroid()));
        require(routes.size() >= 2, "Expected multiple dry/wet Pareto routes: " + routes);
        require(routes.getFirst().wettedLength() > 0, "Fastest test route must wade");
        require(routes.getLast().wettedLength() == 0, "A dry route must remain available");
        double wet = Double.POSITIVE_INFINITY;
        for (WaterNavigation.Route route : routes) {
            require(route.wettedLength() < wet, "Pareto front returned a dominated route");
            wet = route.wettedLength();
            require(PathSafety.hasClearance(mesh, route.path(), 0), "Invalid sampled water path");
            List<Point2> pulled = Funnel.pull(route.corridor(), start, goal);
            require(PathSafety.hasClearance(mesh, pulled, 0), "Invalid funnel path");
            require(length(pulled) <= length(route.path()) + 1e-12, "Funnel must not lengthen its own corridor");
        }
        verifyRadius(mesh, start, goal);
        verifyDoglegFunnel();
        return routes.size();
    }

    private static void verifyRadius(NavigationMesh mesh, Point2 start, Point2 goal) {
        double radius = 0.25;
        WaterNavigation.Policy padded = new WaterNavigation.Policy(4, 0.05, 2, radius);
        List<WaterNavigation.Route> routes = WaterNavigation.pareto(mesh, start, goal, padded,
            triangle -> squareDepth(triangle.centroid()));
        require(!routes.isEmpty(), "Radius test must produce a route");
        for (WaterNavigation.Route route : routes) {
            require(PathSafety.hasClearance(mesh, route.path(), radius), "Positive-radius certificate failed");
        }
        require(!PathSafety.hasClearance(mesh, List.of(point(0.25, 5), point(11.9, 5)), radius),
            "Unsafe wall proximity was accepted");
    }

    private static void verifyDoglegFunnel() {
        List<Point2> outer = List.of(point(0, 0), point(6, 0), point(6, 2), point(2, 2), point(2, 6), point(0, 6));
        NavigationMesh mesh = ConstrainedDelaunay.build(outer, List.of(), List.of());
        Point2 start = point(5, 1);
        Point2 goal = point(1, 5);
        WaterNavigation.Route route = WaterNavigation.pareto(mesh, start, goal,
            new WaterNavigation.Policy(1, 0, 0, 0), triangle -> 0).getFirst();
        List<Point2> path = Funnel.pull(route.corridor(), start, goal);
        require(path.equals(List.of(start, point(2, 2), goal)), "Dogleg must turn at the reflex corner: " + path);
    }

    static NavigationMesh waterMesh() {
        List<Point2> ring = rectangle(4, 3, 8, 7);
        List<Edge> shores = new ArrayList<>();
        for (int index = 0; index < ring.size(); index++) {
            shores.add(new Edge(ring.get(index), ring.get((index + 1) % ring.size())));
        }
        return ConstrainedDelaunay.build(rectangle(0, 0, 12, 10), List.of(), shores);
    }

    private static double squareDepth(Point2 point) {
        if (point.x() > 4 && point.x() < 8 && point.y() > 3 && point.y() < 7) {
            return 0.5;
        }
        return 0;
    }

    private static double viaObstacle(Point2 start, Point2 finish, double halfWidth, double y) {
        return start.distance(point(-halfWidth, y)) + 2 * halfWidth + finish.distance(point(halfWidth, y));
    }

    static List<Point2> rectangle(double minX, double minY, double maxX, double maxY) {
        return List.of(point(minX, minY), point(maxX, minY), point(maxX, maxY), point(minX, maxY));
    }

    static Point2 point(double x, double y) {
        return new Point2(x, y);
    }

    static double length(List<Point2> path) {
        double total = 0;
        for (int index = 1; index < path.size(); index++) {
            total += path.get(index - 1).distance(path.get(index));
        }
        return total;
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
