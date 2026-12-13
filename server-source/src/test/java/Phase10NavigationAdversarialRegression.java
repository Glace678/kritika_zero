import java.util.ArrayList;
import java.util.List;

import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.ShortestPath;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;
import org.jfzr.physics.navigation.WaterNavigation.Surface;

/** Invalid PSLGs, T junctions, adversarial orthogonal holes and single-ulp radius changes. */
public final class Phase10NavigationAdversarialRegression {
    private Phase10NavigationAdversarialRegression() {
    }

    public static void main(String[] args) {
        rejectInvalidRings();
        verifyExplicitConstraintNode();
        rejectIncompleteConstraints();
        verifyOneUlpClearance();
        verifyDeepAndUnknownTilesAreWalls();
        System.out.println("Invalid PSLG, noded constraints, ulp clearance and depth masks passed");
    }

    private static void rejectInvalidRings() {
        List<Point2> exterior = rectangle(0, 0, 12, 12);
        reject(() -> ConstrainedDelaunay.build(exterior,
            List.of(rectangle(1, 1, 8, 8), rectangle(2, 2, 3, 3)), List.of()));
        reject(() -> ConstrainedDelaunay.build(exterior, List.of(rectangle(0, 2, 2, 4)), List.of()));
        reject(() -> ConstrainedDelaunay.build(exterior, List.of(rectangle(13, 2, 15, 5)), List.of()));
        reject(() -> ConstrainedDelaunay.build(
            List.of(point(0, 0), point(3, 3), point(0, 3), point(3, 0)), List.of(), List.of()));
        reject(() -> ConstrainedDelaunay.build(
            List.of(point(0, 0), point(4, 0), point(1, 0), point(4, 4), point(0, 4)), List.of(), List.of()));
    }

    private static void verifyExplicitConstraintNode() {
        Point2 crossing = point(5, 5);
        Point2 below = point(5, 0);
        Point2 left = point(0, 5);
        Point2 right = point(10, 5);
        Point2 above = point(5, 10);
        Edge horizontal = new Edge(left, right);
        NavigationMesh mesh = ConstrainedDelaunay.build(rectangle(0, 0, 10, 10), List.of(),
            List.of(horizontal, new Edge(below, crossing), new Edge(crossing, above)));
        for (Point2 end : List.of(left, right, below, above)) {
            require(mesh.constraints().contains(new Edge(crossing, end)), "Interior node was not preserved");
        }
        require(!mesh.adjacency().containsKey(horizontal), "Noded edge survived as an overlapping long segment");
        Phase10NavigationRegression.verifyMesh(mesh);
    }

    private static void rejectIncompleteConstraints() {
        List<Point2> exterior = rectangle(0, 0, 10, 10);
        Edge horizontal = new Edge(point(0, 5), point(10, 5));
        Edge vertical = new Edge(point(5, 0), point(5, 10));
        reject(() -> ConstrainedDelaunay.build(exterior, List.of(), List.of(horizontal, vertical)));
        List<Point2> hole = rectangle(3, 3, 7, 7);
        Edge outsideDomain = new Edge(point(3, 3), point(7, 7));
        reject(() -> ConstrainedDelaunay.build(exterior, List.of(hole), List.of(outsideDomain)));
    }

    private static void verifyOneUlpClearance() {
        NavigationMesh holeMesh = ConstrainedDelaunay.build(rectangle(0, 0, 10, 10),
            List.of(rectangle(2, 4, 8, 6)), List.of());
        List<Point2> tangent = List.of(point(1, 3), point(9, 3));
        List<Point2> intrudes = List.of(point(1, Math.nextUp(3.0)), point(9, 3));
        require(PathSafety.hasClearance(holeMesh, tangent, 1), "Exact tangency must pass");
        require(!PathSafety.hasClearance(holeMesh, intrudes, 1), "One-ulp intrusion must fail");
        require(!PathSafety.segmentInDomain(holeMesh, point(1, 5), point(9, 5)), "Segment crossed a hole");
        double expected = 6 + 2 * Math.sqrt(2);
        List<Point2> path = ShortestPath.find(holeMesh, point(1, 5), point(9, 5));
        double observed = Phase10NavigationRegression.length(path);
        require(Math.abs(expected - observed) < 1e-12, "Hole avoidance did not find the analytic point optimum");
    }

    private static void verifyDeepAndUnknownTilesAreWalls() {
        List<Cell> cells = new ArrayList<>();
        for (int x = 0; x < 4; x++) {
            cells.add(new Cell(new Tile(point(x, 0), point(x + 1, 1)), new Surface(0, 0, 0)));
        }
        // Same permitted depth policy, different per-zone maximum; uncovered column 3 remains unknown and blocked.
        cells.add(new Cell(new Tile(point(1, 1), point(2, 2)), new Surface(0.75, 0.72, 0.5)));
        cells.add(new Cell(new Tile(point(2, 1), point(3, 2)), new Surface(0.75, 0.72, 1.0)));
        TerrainNavigation terrain = TerrainNavigation.fromCells(cells);
        require(terrain.route(point(1.5, 0.9), point(2.5, 0.9), 4, 1.2, 0.125).isEmpty(),
            "Actor started within radius of a class-specific deep obstacle");
        require(terrain.route(point(0.9, 0.5), point(3.6, 1.4), 4, 1.2, 0).isEmpty(),
            "Unknown tile was guessed to be safe");
        require(!terrain.route(point(1.5, 0.8), point(2.5, 0.9), 4, 1.2, 0.125).isEmpty(),
            "Actor with certified clearance should still be able to pass");
    }

    private static void reject(Runnable operation) {
        try {
            operation.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Invalid polygon or constraints were accepted");
    }

    private static Point2 point(double x, double y) {
        return Phase10NavigationRegression.point(x, y);
    }

    private static List<Point2> rectangle(double minX, double minY, double maxX, double maxY) {
        return Phase10NavigationRegression.rectangle(minX, minY, maxX, maxY);
    }

    private static void require(boolean condition, String message) {
        Phase10NavigationRegression.require(condition, message);
    }
}
