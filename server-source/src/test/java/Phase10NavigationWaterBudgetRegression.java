import java.util.ArrayList;
import java.util.List;

import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.WaterNavigation;
import org.jfzr.physics.navigation.WaterNavigation.Policy;
import org.jfzr.physics.navigation.WaterNavigation.Route;
import org.jfzr.physics.navigation.WaterNavigation.SearchBudget;
import org.jfzr.physics.navigation.WaterNavigation.Surface;

/** Regression tests for WaterNavigation Pareto search budgets, determinism, and zero-length transitions. */
public final class Phase10NavigationWaterBudgetRegression {
    private static final int STAGES = 12;

    private Phase10NavigationWaterBudgetRegression() {
    }

    public static void main(String[] args) {
        verifyBoundedAlternatingGrid();
        verifyCustomBudgetDeterminism();
        verifyZeroLengthHighDragShortCircuit();
        verifyPositiveLengthOverflowStillThrows();
        verifyOutOfDomainFinishFastFails();
        verifyDeepWaterFinishFastFails();
        verifyBoundaryAndCoincidentEndpoints();
        System.out.println("WaterNavigation Pareto budget, determinism, finish-guard, and zero-length checks passed");
    }

    private static void verifyBoundedAlternatingGrid() {
        AlternatingFixture fixture = buildAlternatingFixture(STAGES);
        Policy policy = new Policy(4.0, 0.1, 2.0, 0.0);
        // Warm up JIT once on a tiny 2-stage fixture so timing measures search, not class loading.
        AlternatingFixture warmup = buildAlternatingFixture(2);
        WaterNavigation.paretoWithSurfaces(warmup.mesh, warmup.start, warmup.finish, policy, warmup::surface);

        long started = System.nanoTime();
        List<Route> routes = WaterNavigation.paretoWithSurfaces(
            fixture.mesh, fixture.start, fixture.finish, policy, fixture::surface);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;

        require(fixture.mesh.triangles().size() == 98,
            "Expected 98 triangles in 12-stage fixture, got: " + fixture.mesh.triangles().size());
        require(!routes.isEmpty(), "Expected at least one feasible route on 12-stage mesh");
        require(routes.size() <= SearchBudget.DEFAULT.maxCompletedRoutes(),
            "Returned routes exceeded default completed budget: " + routes.size());
        require(elapsedMs < 200, "12-stage search exceeded 200ms budget: " + elapsedMs + "ms");
        verifyParetoFrontInvariants(fixture.mesh, routes);
        System.out.printf(java.util.Locale.ROOT,
            "12-stage mesh (%d triangles): %d routes in %d ms%n",
            fixture.mesh.triangles().size(), routes.size(), elapsedMs);
    }

    private static void verifyCustomBudgetDeterminism() {
        AlternatingFixture fixture = buildAlternatingFixture(STAGES);
        Policy policy = new Policy(4.0, 0.1, 2.0, 0.0);
        SearchBudget tight = new SearchBudget(4, 2_000, 4);
        List<Route> first = WaterNavigation.paretoWithSurfaces(
            fixture.mesh, fixture.start, fixture.finish, policy, fixture::surface, tight);
        List<Route> second = WaterNavigation.paretoWithSurfaces(
            fixture.mesh, fixture.start, fixture.finish, policy, fixture::surface, tight);

        require(!first.isEmpty(), "Expected at least one feasible route under tight budget");
        require(first.size() <= tight.maxCompletedRoutes(),
            "Returned routes exceeded custom completed budget: " + first.size());
        require(first.equals(second), "Custom budget search results were not deterministic");
        verifyParetoFrontInvariants(fixture.mesh, first);
    }

    private static void verifyZeroLengthHighDragShortCircuit() {
        NavigationMesh mesh = ConstrainedDelaunay.build(
            List.of(point(0, 0), point(4, 0), point(0, 4)), List.of(), List.of());
        Point2 start = point(1, 1);
        Surface extreme = new Surface(1e200, 1e200, 1e200);
        Policy policy = new Policy(4.0, 1e200, 1e200, 0.0);
        List<Route> routes = WaterNavigation.paretoWithSurfaces(
            mesh, start, start, policy, unused -> extreme);

        require(routes.size() == 1, "Expected single zero-cost route for start == finish");
        Route route = routes.getFirst();
        require(route.time() == 0.0, "Expected 0.0 time for zero-length route: " + route.time());
        require(route.wettedLength() == 0.0,
            "Expected 0.0 wetted length for zero-length route: " + route.wettedLength());
        require(route.path().equals(List.of(start)),
            "Expected single-point path equal to start: " + route.path());
    }

    private static void verifyPositiveLengthOverflowStillThrows() {
        NavigationMesh mesh = ConstrainedDelaunay.build(
            List.of(point(0, 0), point(4, 0), point(0, 4)), List.of(), List.of());
        Point2 start = point(1, 1);
        Point2 finish = point(2, 1);
        Surface extreme = new Surface(1e200, 1e200, 1e200);
        Policy policy = new Policy(4.0, 1e200, 1e200, 0.0);
        try {
            WaterNavigation.paretoWithSurfaces(mesh, start, finish, policy, unused -> extreme);
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage() != null
                    && expected.getMessage().contains("Route cost outside finite binary64 range"),
                "Unexpected exception message: " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException for positive-length overflow");
    }

    private static void verifyOutOfDomainFinishFastFails() {
        TerrainNavigation terrain = buildGridTerrain(16, 16, false);
        Point2 start = point(0.5, 0.5);
        Point2 outsideZeroRadius = point(100.0, 100.0);
        Point2 outsidePositiveRadius = point(200.0, 200.0);
        Policy zeroRadius = new Policy(4.0, 0.1, 2.0, 0.0);
        Policy positiveRadius = new Policy(4.0, 0.1, 2.0, 0.25);

        // Warm up both radius=0 and radius>0 paths before timing on the 16x16 grid (512 triangles).
        WaterNavigation.pareto(terrain.mesh(), start, outsideZeroRadius, zeroRadius, unused -> 0.0);
        WaterNavigation.pareto(terrain.mesh(), start, outsidePositiveRadius, positiveRadius, unused -> 0.0);

        long started = System.nanoTime();
        for (int i = 0; i < 5; i++) {
            require(WaterNavigation.pareto(terrain.mesh(), start, outsideZeroRadius, zeroRadius, unused -> 0.0).isEmpty(),
                "Expected empty routes for radius=0 out-of-domain finish");
            require(WaterNavigation.pareto(terrain.mesh(), start, outsidePositiveRadius, positiveRadius, unused -> 0.0)
                .isEmpty(), "Expected empty routes for radius>0 far out-of-domain finish");
            require(terrain.route(start, outsideZeroRadius, 4.0, 2.0, 0.0).isEmpty(),
                "Expected empty routes from TerrainNavigation.route for out-of-domain finish");
        }
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        require(elapsedMs < 150, "Out-of-domain finish fast-fail exceeded 150ms for 15 calls: " + elapsedMs + "ms");
        System.out.printf(java.util.Locale.ROOT,
            "Out-of-domain finish guard (15 calls on 16x16 grid): %d ms%n", elapsedMs);

        // Deterministic proof that Search.run() is skipped: extreme drag throws on any positive transition.
        Surface extreme = new Surface(1e200, 1e200, 1e200);
        Policy extremePolicy = new Policy(4.0, 1e200, 1e200, 0.0);
        require(WaterNavigation.paretoWithSurfaces(terrain.mesh(), start, outsideZeroRadius, extremePolicy,
            unused -> extreme).isEmpty(),
            "Expected out-of-domain finish to short-circuit before Search.run() transitions");
    }

    private static void verifyDeepWaterFinishFastFails() {
        TerrainNavigation terrain = buildGridTerrain(16, 16, true);
        Point2 start = point(0.5, 0.5);
        // Deep-water region occupies [12, 16] x [12, 16]; (14.5, 14.5) is far (> 0.25) from allowed boundaries.
        Point2 deepFinish = point(14.5, 14.5);

        // Warm up before timing.
        terrain.route(start, deepFinish, 4.0, 2.0, 0.0);
        terrain.route(start, deepFinish, 4.0, 2.0, 0.25);

        long started = System.nanoTime();
        for (int i = 0; i < 5; i++) {
            require(terrain.route(start, deepFinish, 4.0, 2.0, 0.0).isEmpty(),
                "Expected empty routes for radius=0 deep-water finish");
            require(terrain.route(start, deepFinish, 4.0, 2.0, 0.25).isEmpty(),
                "Expected empty routes for radius>0 deep-water finish");
        }
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        require(elapsedMs < 150, "Deep-water finish fast-fail exceeded 150ms for 10 calls: " + elapsedMs + "ms");
        System.out.printf(java.util.Locale.ROOT,
            "Deep-water finish guard (10 calls on 16x16 grid): %d ms%n", elapsedMs);
    }

    private static void verifyBoundaryAndCoincidentEndpoints() {
        TerrainNavigation terrain = buildGridTerrain(4, 4, true);
        Point2 start = point(0.5, 0.5);
        Point2 boundaryEdgeFinish = point(2.0, 0.0);
        Point2 boundaryVertexFinish = point(0.0, 4.0);
        Point2 interiorFinish = point(1.5, 1.5);

        List<Route> edgeRoutes = terrain.route(start, boundaryEdgeFinish, 4.0, 2.0, 0.0);
        require(!edgeRoutes.isEmpty(), "Expected valid route to boundary-edge finish");
        require(edgeRoutes.getFirst().path().getLast().equals(boundaryEdgeFinish),
            "Expected boundary-edge route to end at finish");

        List<Route> vertexRoutes = terrain.route(start, boundaryVertexFinish, 4.0, 2.0, 0.0);
        require(!vertexRoutes.isEmpty(), "Expected valid route to boundary-vertex finish");
        require(vertexRoutes.getFirst().path().getLast().equals(boundaryVertexFinish),
            "Expected boundary-vertex route to end at finish");

        List<Route> samePoint = terrain.route(interiorFinish, interiorFinish, 4.0, 2.0, 0.0);
        require(samePoint.size() == 1 && samePoint.getFirst().path().equals(List.of(interiorFinish)),
            "Expected single-point route when start equals valid finish");

        Point2 outside = point(50.0, 50.0);
        require(terrain.route(outside, outside, 4.0, 2.0, 0.0).isEmpty(),
            "Expected empty routes when coincident start/finish are out-of-domain");
    }

    private static TerrainNavigation buildGridTerrain(int cols, int rows, boolean withDeepCorner) {
        List<TerrainNavigation.Cell> cells = new ArrayList<>(cols * rows);
        int deepStartX = Math.max(2, cols - 4);
        int deepStartY = Math.max(2, rows - 4);
        for (int x = 0; x < cols; x++) {
            for (int y = 0; y < rows; y++) {
                TerrainNavigation.Tile tile = new TerrainNavigation.Tile(point(x, y), point(x + 1, y + 1));
                boolean deep = withDeepCorner && x >= deepStartX && y >= deepStartY;
                Surface surface = deep ? new Surface(5.0, 0.2, 2.0) : new Surface(0.25, 0.1, 2.0);
                cells.add(new TerrainNavigation.Cell(tile, surface));
            }
        }
        return TerrainNavigation.fromCells(cells);
    }

    private static void verifyParetoFrontInvariants(NavigationMesh mesh, List<Route> routes) {
        double previousTime = Double.NEGATIVE_INFINITY;
        double previousWet = Double.POSITIVE_INFINITY;
        for (Route route : routes) {
            require(route.time() > previousTime, "Routes must be strictly ascending in time");
            require(route.wettedLength() < previousWet, "Routes must be mutually nondominated (strictly decreasing wet)");
            require(PathSafety.hasClearance(mesh, route.path(), 0.0), "Route failed PathSafety clearance check");
            previousTime = route.time();
            previousWet = route.wettedLength();
        }
    }

    private static AlternatingFixture buildAlternatingFixture(int stages) {
        List<Point2> outer = new ArrayList<>();
        List<Edge> shores = new ArrayList<>();
        double x = 0.0;
        outer.add(point(0.0, 0.0));
        double[] stageStarts = new double[stages];
        double[] stageEnds = new double[stages];
        for (int s = 0; s < stages; s++) {
            double width = 3.0 + 0.125 * s;
            stageStarts[s] = x + 0.5;
            stageEnds[s] = x + width - 0.5;
            outer.add(point(stageStarts[s], 0.0));
            outer.add(point(stageEnds[s], 0.0));
            outer.add(point(x + width, 0.0));
            x += width;
        }
        double totalWidth = x;
        outer.add(point(totalWidth, 0.5));
        for (int s = stages - 1; s >= 0; s--) {
            double left = stageStarts[s] - 0.5;
            double right = stageEnds[s] + 0.5;
            double mid = (left + right) * 0.5;
            outer.add(point(right, 1.0));
            outer.add(point(mid + 0.5, 4.0));
            outer.add(point(mid - 0.5, 4.0));
            if (s == 0) {
                outer.add(point(left, 1.0));
                outer.add(point(0.0, 0.5));
            }
            Point2 wetLeft = point(stageStarts[s], 0.0);
            Point2 wetRight = point(stageEnds[s], 0.0);
            Point2 wetTop = point(mid, 2.0);
            shores.add(new Edge(wetLeft, wetTop));
            shores.add(new Edge(wetTop, wetRight));
        }
        NavigationMesh mesh = ConstrainedDelaunay.build(outer, List.of(), shores);
        return new AlternatingFixture(mesh, point(0.25, 0.5), point(totalWidth - 0.25, 0.5), stageStarts, stageEnds);
    }

    private record AlternatingFixture(NavigationMesh mesh, Point2 start, Point2 finish,
                                      double[] stageStarts, double[] stageEnds) {
        Surface surface(Triangle triangle) {
            Point2 c = triangle.centroid();
            for (int s = 0; s < stageStarts.length; s++) {
                if (c.x() > stageStarts[s] && c.x() < stageEnds[s] && c.y() < 1.5) {
                    return new Surface(0.5, 0.05 + 0.015 * s, 2.0);
                }
            }
            return new Surface(0.0, 0.0, 0.0);
        }
    }

    private static Point2 point(double x, double y) {
        return new Point2(x, y);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
