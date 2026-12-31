import java.util.ArrayList;
import java.util.List;

import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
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
        System.out.println("WaterNavigation Pareto budget, determinism, and zero-length checks passed");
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
