import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.navigation.BilinearWaterTile;
import org.jfzr.physics.navigation.BilinearWaterTile.DepthBounds;
import org.jfzr.physics.navigation.Funnel;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;
import org.jfzr.physics.navigation.WaterNavigation.Route;

/** Path witness crossing two independently bounded shallow subcells in each real resource map. */
public final class Phase10NavigationAdaptiveResourceRegression {
    private Phase10NavigationAdaptiveResourceRegression() {
    }

    public static void main(String[] args) throws IOException, SQLException {
        List<Zone> zones = WaterZoneInteractionService.load(Path.of(args[1])).stream()
            .filter(zone -> zone.map().equals(args[0]))
            .sorted(Comparator.comparingDouble(Phase10NavigationAdaptiveResourceRegression::maximumDepth))
            .toList();
        Witness witness = findWitness(zones);
        Phase10NavigationRegression.require(witness != null, "No certified adaptive route on " + args[0]);
        emit(witness);
    }

    private static double maximumDepth(Zone zone) {
        return zone.vertices().stream().mapToDouble(Vec::y).max().orElseThrow();
    }

    private static Witness findWitness(List<Zone> zones) {
        for (int resolution : List.of(8, 16, 32, 64)) {
            for (Zone zone : zones) {
                BilinearWaterTile source = new BilinearWaterTile(zone);
                List<Cell> cells = source.subdivide(resolution);
                Witness witness = neighboringRoute(source, cells, resolution);
                if (witness != null) {
                    return witness;
                }
            }
        }
        return null;
    }

    private static Witness neighboringRoute(BilinearWaterTile source, List<Cell> cells, int resolution) {
        for (int index = 0; index < cells.size(); index++) {
            Cell here = cells.get(index);
            if (!usable(here)) {
                continue;
            }
            Witness witness = adjacent(source, cells, index, resolution);
            if (witness != null) {
                return witness;
            }
        }
        return null;
    }

    private static Witness adjacent(BilinearWaterTile source, List<Cell> cells, int index, int resolution) {
        Cell here = cells.get(index);
        if (index % resolution + 1 < resolution) {
            Witness witness = connect(source, cells, here, cells.get(index + 1), true, resolution);
            if (witness != null) {
                return witness;
            }
        }
        if (index + resolution < cells.size()) {
            return connect(source, cells, here, cells.get(index + resolution), false, resolution);
        }
        return null;
    }

    private static boolean usable(Cell cell) {
        return cell.surface().depth() > 0 && cell.surface().depth() <= cell.surface().depthLimit();
    }

    private static Witness connect(BilinearWaterTile source, List<Cell> cells, Cell first, Cell second,
                                    boolean horizontal, int resolution) {
        if (!usable(second)) {
            return null;
        }
        Point2 start = point(first.tile(), 0.25, 0.75);
        Point2 goal = point(second.tile(), 0.75, 0.25);
        if (horizontal) {
            start = point(first.tile(), 0.75, 0.25);
            goal = point(second.tile(), 0.25, 0.75);
        }
        DepthBounds startDepth = source.depthAt(start);
        DepthBounds goalDepth = source.depthAt(goal);
        if (startDepth.lower() <= 0 || goalDepth.lower() <= 0
            || startDepth.upper() > source.limit() || goalDepth.upper() > source.limit()) {
            return null;
        }
        double radius = 0.03125 * minimumSpan(first.tile(), second.tile());
        TerrainNavigation local = TerrainNavigation.fromCells(cells);
        List<Route> routes = local.route(start, goal, 4, source.limit(), radius);
        if (routes.isEmpty()) {
            return null;
        }
        Route route = routes.getFirst();
        double analyticError = certify(local, route, source.limit(), radius, start, goal);
        List<Point2> pulled = Funnel.pull(route.corridor(), start, goal);
        boolean pulledSafe = PathSafety.hasClearance(local.traversableMesh(source.limit()), pulled, 0);
        Phase10NavigationRegression.require(pulledSafe, "Funnel witness left proved subcell domain");
        return new Witness(source.bounds(), route, pulled, startDepth, goalDepth, radius, resolution, cells,
            analyticError);
    }

    private static double certify(TerrainNavigation local, Route route, double limit, double radius,
                                  Point2 start, Point2 goal) {
        Phase10NavigationRegression.require(radius > 0 && route.corridor().size() >= 2 && route.wettedLength() > 0,
            "Witness must cross a portal at positive radius and genuinely use a water profile");
        var walkable = local.traversableMesh(limit);
        boolean safe = PathSafety.hasClearance(walkable, route.path(), radius);
        Phase10NavigationRegression.require(safe, "Adaptive route failed exact positive radius certificate");
        boolean straightSafe = PathSafety.hasClearance(walkable, List.of(start, goal), radius);
        Phase10NavigationRegression.require(straightSafe, "Analytic straight route is not feasible");
        double error = Math.abs(Phase10NavigationRegression.length(route.path()) - start.distance(goal));
        Phase10NavigationRegression.require(error <= 1e-12, "Route exceeds its analytic Euclidean length witness");
        return error;
    }

    private static double minimumSpan(Tile first, Tile second) {
        double firstSpan = Math.min(first.maximum().x() - first.minimum().x(),
            first.maximum().y() - first.minimum().y());
        double secondSpan = Math.min(second.maximum().x() - second.minimum().x(),
            second.maximum().y() - second.minimum().y());
        return Math.min(firstSpan, secondSpan);
    }

    private static Point2 point(Tile tile, double x, double z) {
        return new Point2(Math.fma(tile.maximum().x() - tile.minimum().x(), x, tile.minimum().x()),
            Math.fma(tile.maximum().y() - tile.minimum().y(), z, tile.minimum().y()));
    }

    private static void emit(Witness witness) {
        Tile tile = witness.source;
        List<Cell> cells = witness.cells;
        System.out.printf(Locale.ROOT, """
            {"sourceTile":[%.17g,%.17g,%.17g,%.17g],"resolution":%d,
             "radius":%.17g,"startDepthBounds":[%.17g,%.17g],"finishDepthBounds":[%.17g,%.17g],
             "timeSeconds":%.17g,"wettedWorldUnits":%.17g,"route":%s,"funnel":%s,
             "upperDepthGrid":%s,"axisX":%s,"axisZ":%s,"straightLengthError":%.17g}
            """,
            tile.minimum().x(), tile.minimum().y(), tile.maximum().x(), tile.maximum().y(), witness.resolution,
            witness.radius, witness.start.lower(), witness.start.upper(),
            witness.goal.lower(), witness.goal.upper(),
            witness.route.time(), witness.route.wettedLength(),
            points(witness.route.path()), points(witness.funnel), gridDepths(cells),
            axis(cells, true), axis(cells, false), witness.analyticError);
    }

    private static List<List<Double>> points(List<Point2> path) {
        return path.stream().map(point -> List.of(point.x(), point.y())).toList();
    }

    private static List<Double> gridDepths(List<Cell> cells) {
        List<Double> upper = new ArrayList<>(cells.size());
        for (Cell cell : cells) {
            upper.add(cell.surface().depth());
        }
        return upper;
    }

    private static List<Double> axis(List<Cell> cells, boolean horizontal) {
        return cells.stream().flatMap(cell -> List.of(cell.tile().minimum(), cell.tile().maximum()).stream())
            .map(point -> coordinate(point, horizontal)).distinct().sorted().toList();
    }

    private static double coordinate(Point2 point, boolean horizontal) {
        if (horizontal) {
            return point.x();
        }
        return point.y();
    }

    private record Witness(Tile source, Route route, List<Point2> funnel, DepthBounds start, DepthBounds goal,
                           double radius, int resolution, List<Cell> cells, double analyticError) {
    }
}
