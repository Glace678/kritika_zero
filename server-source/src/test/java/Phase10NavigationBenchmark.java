import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;
import org.jfzr.physics.navigation.WaterNavigation;
import org.jfzr.physics.navigation.WaterNavigation.Surface;

/** Reproducible warm standalone timing; not a server-tick or hardware claim. */
public final class Phase10NavigationBenchmark {
    private static final int WARMUP_BUILDS = 10;
    private static final int MEASURED_BUILDS = 40;
    private static final int WARMUP_ROUTES = 40;
    private static final int MEASURED_ROUTES = 100;

    private Phase10NavigationBenchmark() {
    }

    public static void main(String[] args) {
        List<Cell> cells = terrain();
        long[] build = new long[MEASURED_BUILDS];
        long[] queries = new long[MEASURED_ROUTES];
        TerrainNavigation graph = buildGraph(cells, build);
        TerrainNavigation local = graph.window(new Tile(new Point2(1, 4), new Point2(12, 12)));
        timeRoutes(local, queries);
        System.out.printf(Locale.ROOT, """
            {
              "scenario": "64x64 structured grid; wet rows, deep rectangle; route in 11x8 local window",
              "meshCells": %d,
              "meshFaces": %d,
              "localWindowFaces": %d,
              "warmupBuilds": %d,
              "measuredBuilds": %d,
              "warmupRoutes": %d,
              "measuredRoutes": %d,
              "structuredBuildP50Ms": %.6f,
              "structuredBuildP99Ms": %.6f,
              "radiusRouteP50Ms": %.6f,
              "radiusRouteP99Ms": %.6f
            }
            """, cells.size(), graph.mesh().triangles().size(), local.mesh().triangles().size(),
            WARMUP_BUILDS, MEASURED_BUILDS, WARMUP_ROUTES,
            MEASURED_ROUTES, quantile(build, 0.5), quantile(build, 0.99), quantile(queries, 0.5),
            quantile(queries, 0.99));
    }

    private static TerrainNavigation buildGraph(List<Cell> cells, long[] elapsed) {
        TerrainNavigation graph = null;
        for (int index = -WARMUP_BUILDS; index < elapsed.length; index++) {
            long started = System.nanoTime();
            graph = TerrainNavigation.fromCells(cells);
            long duration = System.nanoTime() - started;
            if (index >= 0) {
                elapsed[index] = duration;
            }
        }
        return graph;
    }

    private static void timeRoutes(TerrainNavigation graph, long[] elapsed) {
        for (int index = -WARMUP_ROUTES; index < elapsed.length; index++) {
            Point2 start = new Point2(4.3, 8.4 + 0.05 * Math.floorMod(index, 7));
            Point2 finish = new Point2(8.3, 8.6 + 0.05 * Math.floorMod(index, 7));
            long started = System.nanoTime();
            List<WaterNavigation.Route> paths = graph.route(start, finish, 4, 1.2, 0.15);
            long duration = System.nanoTime() - started;
            Phase10NavigationRegression.require(!paths.isEmpty(), "Benchmark route failed");
            if (index >= 0) {
                elapsed[index] = duration;
            }
            if (index == 0 || index == elapsed.length - 1) {
                Phase10NavigationRegression.require(
                    PathSafety.hasClearance(graph.traversableMesh(1.2), paths.getFirst().path(), 0.15),
                    "Benchmark route missed safety certificate");
            }
        }
    }

    private static List<Cell> terrain() {
        List<Cell> cells = new ArrayList<>();
        for (int z = 0; z < 64; z++) {
            for (int x = 0; x < 64; x++) {
                Tile tile = new Tile(new Point2(x, z), new Point2(x + 1, z + 1));
                cells.add(new Cell(tile, surface(x, z)));
            }
        }
        return cells;
    }

    private static Surface surface(int x, int z) {
        if (x >= 20 && x < 38 && z >= 19 && z <= 41) {
            return new Surface(2.4, 0.72, 1.2);
        }
        if (z % 7 == 0) {
            return new Surface(0.35, 0.72, 1.2);
        }
        return new Surface(0, 0, 0);
    }

    private static double quantile(long[] samples, double probability) {
        Arrays.sort(samples);
        int index = Math.max(0, (int) Math.ceil(samples.length * probability) - 1);
        return samples[index] / 1e6;
    }
}
