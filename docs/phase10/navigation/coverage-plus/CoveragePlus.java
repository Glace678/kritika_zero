import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.navigation.BilinearWaterTile;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;
import org.jfzr.physics.navigation.WaterNavigation.Surface;

/** Offline witnessed routes through immutable exported terrain footprints. */
public final class CoveragePlus {
    private static final double LIMIT = 1.2;
    private static final int MAX_ROUTE_CELLS = 16;

    private CoveragePlus() {
    }

    public static void main(String[] args) throws IOException, SQLException {
        Locale.setDefault(Locale.ROOT);
        List<Zone> source = WaterZoneInteractionService.load(Path.of(args[0]));
        Map<String, List<Zone>> byMap = new TreeMap<>();
        for (Zone zone : source) {
            byMap.computeIfAbsent(zone.map(), unused -> new ArrayList<>()).add(zone);
        }
        for (var map : byMap.entrySet()) {
            verify(map.getKey(), map.getValue());
        }
    }

    private static void verify(String name, List<Zone> zones) {
        List<ObservedCell> coarseCells = coarse(zones);
        List<ObservedCell> path = preferredPath(coarseCells);
        int divisions = 1;
        if (!includesDryAndWet(selectWitness(path))) {
            List<ObservedCell> refined = chooseRefinedPath(zones, 8);
            if (includesDryAndWet(selectWitness(refined)) && refined.size() >= 7) {
                path = refined;
                divisions = 8;
            }
        }
        if (path.size() < 4) {
            path = chooseRefinedPath(zones, 8);
            divisions = 8;
        }
        if (path.size() < 4) {
            path = chooseRefinedPath(zones, 16);
            divisions = 16;
        }
        if (path.size() < 4) {
            System.out.printf("missing %s %d%n", name, zones.size());
            return;
        }
        List<ObservedCell> witness = selectWitness(path);
        certifyAndWrite(name, zones.size(), divisions, witness);
    }

    private static List<ObservedCell> coarse(List<Zone> zones) {
        List<ObservedCell> grid = new ArrayList<>();
        for (Zone zone : zones) {
            double depth = maximumDepth(zone);
            if (depth <= zone.limit() && depth <= LIMIT) {
                BilinearWaterTile observed = new BilinearWaterTile(zone);
                Surface surface = new Surface(Math.max(0, depth), zone.drag(), zone.limit());
                grid.add(new ObservedCell(new Cell(observed.bounds(), surface), observed));
            }
        }
        return grid;
    }

    private static double maximumDepth(Zone zone) {
        return zone.vertices().stream().mapToDouble(Vec::y).max().orElseThrow();
    }

    private static List<ObservedCell> chooseRefinedPath(List<Zone> zones, int divisions) {
        List<Zone> candidates = zones.stream()
            .sorted(Comparator.comparingDouble(CoveragePlus::maximumDepth)).toList();
        List<ObservedCell> winner = List.of();
        for (Zone candidate : candidates.subList(0, Math.min(candidates.size(), 8))) {
            List<ObservedCell> sample = refineWindow(zones, candidate, divisions);
            List<ObservedCell> path = preferredPath(sample);
            if (preferMixed(path, winner)) {
                winner = path;
            }
        }
        return winner;
    }

    private static boolean preferMixed(List<ObservedCell> candidate, List<ObservedCell> existing) {
        boolean candidateMixed = candidate.size() >= 7 && includesDryAndWet(selectWitness(candidate));
        boolean existingMixed = existing.size() >= 7 && includesDryAndWet(selectWitness(existing));
        if (candidateMixed != existingMixed) {
            return candidateMixed;
        }
        return prefer(candidate, existing);
    }

    private static List<ObservedCell> preferredPath(List<ObservedCell> cells) {
        List<ObservedCell> normal = longestPath(cells);
        if (includesDryAndWet(selectWitness(normal))) {
            return normal;
        }
        int[] wetDry = cells.stream().mapToInt(CoveragePlus::centerDepthSign).toArray();
        List<Integer> sources = new ArrayList<>();
        for (int index = 0; index < wetDry.length; index++) {
            if (wetDry[index] > 0) {
                sources.add(index);
            }
        }
        List<List<Integer>> links = graph(cells);
        List<ObservedCell> result = normal;
        int stride = Math.max(1, sources.size() / 16);
        for (int index = 0; index < sources.size(); index += stride) {
            Search flooded = bfs(links, sources.get(index));
            int dry = furthestDry(flooded.order, wetDry);
            if (dry >= 0) {
                List<ObservedCell> candidate = unwind(cells, new Search(flooded.parents, dry, flooded.order));
                if (preferMixed(candidate, result)) {
                    result = candidate;
                }
            }
        }
        return result;
    }

    private static int furthestDry(List<Integer> order, int[] signs) {
        for (int cell : order.reversed()) {
            if (signs[cell] < 0) {
                return cell;
            }
        }
        return -1;
    }

    private static int centerDepthSign(ObservedCell cell) {
        Tile tile = cell.derived.tile();
        var depth = cell.source.depthAt(middle(tile.minimum(), tile.maximum()));
        if (depth.lower() > 0) {
            return 1;
        }
        if (depth.upper() < 0) {
            return -1;
        }
        return 0;
    }

    private static boolean includesDryAndWet(List<ObservedCell> cells) {
        boolean dry = false;
        boolean wet = false;
        for (ObservedCell cell : cells) {
            int sign = centerDepthSign(cell);
            dry |= sign < 0;
            wet |= sign > 0;
            if (dry && wet) {
                return true;
            }
        }
        return false;
    }

    private static boolean prefer(List<ObservedCell> candidate, List<ObservedCell> old) {
        if (candidate.size() >= 4 && old.size() >= 4 && parentCount(candidate) != parentCount(old)) {
            return parentCount(candidate) > parentCount(old);
        }
        return candidate.size() > old.size();
    }

    private static List<ObservedCell> refineWindow(List<Zone> zones, Zone candidate, int divisions) {
        Tile anchor = new BilinearWaterTile(candidate).bounds();
        double width = anchor.maximum().x() - anchor.minimum().x();
        double height = anchor.maximum().y() - anchor.minimum().y();
        List<ObservedCell> result = new ArrayList<>();
        for (Zone zone : zones) {
            Vec origin = zone.vertices().getFirst();
            if (Math.abs(origin.x() - anchor.minimum().x()) <= 2.5 * width
                && Math.abs(origin.z() - anchor.minimum().y()) <= 2.5 * height) {
                refineOne(result, zone, divisions);
            }
        }
        return result;
    }

    private static void refineOne(List<ObservedCell> result, Zone zone, int divisions) {
        BilinearWaterTile tile = new BilinearWaterTile(zone);
        for (Cell cell : tile.subdivide(divisions)) {
            if (cell.surface().depth() <= Math.min(LIMIT, cell.surface().depthLimit())) {
                result.add(new ObservedCell(cell, tile));
            }
        }
    }

    private static List<ObservedCell> longestPath(List<ObservedCell> tiles) {
        List<List<Integer>> graph = graph(tiles);
        Set<Integer> examined = new HashSet<>();
        List<ObservedCell> best = List.of();
        for (int index = 0; index < tiles.size(); index++) {
            if (!examined.contains(index)) {
                Search first = bfs(graph, index);
                examined.addAll(first.parents.keySet());
                Search second = bfs(graph, first.last);
                List<ObservedCell> path = unwind(tiles, second);
                if (prefer(path, best)) {
                    best = path;
                }
            }
        }
        return best;
    }

    private static List<List<Integer>> graph(List<ObservedCell> tiles) {
        List<List<Integer>> adjacent = new ArrayList<>();
        Map<Edge, Integer> seen = new HashMap<>();
        for (int index = 0; index < tiles.size(); index++) {
            adjacent.add(new ArrayList<>());
            for (Edge edge : edges(tiles.get(index).derived.tile())) {
                Integer other = seen.putIfAbsent(edge, index);
                if (other != null) {
                    adjacent.get(index).add(other);
                    adjacent.get(other).add(index);
                }
            }
        }
        return adjacent;
    }

    private static List<Edge> edges(Tile tile) {
        Point2 minimum = tile.minimum();
        Point2 maximum = tile.maximum();
        Point2 southeast = new Point2(maximum.x(), minimum.y());
        Point2 northwest = new Point2(minimum.x(), maximum.y());
        return List.of(new Edge(minimum, southeast), new Edge(southeast, maximum),
            new Edge(maximum, northwest), new Edge(northwest, minimum));
    }

    private static Search bfs(List<List<Integer>> graph, int start) {
        Map<Integer, Integer> parent = new HashMap<>();
        ArrayDeque<Integer> pending = new ArrayDeque<>();
        parent.put(start, -1);
        pending.add(start);
        List<Integer> order = new ArrayList<>();
        int furthest = start;
        while (!pending.isEmpty()) {
            furthest = pending.removeFirst();
            order.add(furthest);
            for (int neighbor : graph.get(furthest)) {
                if (parent.putIfAbsent(neighbor, furthest) == null) {
                    pending.addLast(neighbor);
                }
            }
        }
        return new Search(parent, furthest, order);
    }

    private static List<ObservedCell> unwind(List<ObservedCell> tiles, Search result) {
        List<ObservedCell> path = new ArrayList<>();
        int cell = result.last;
        while (cell >= 0) {
            path.add(tiles.get(cell));
            cell = result.parents.get(cell);
        }
        return path;
    }

    private static List<ObservedCell> selectWitness(List<ObservedCell> path) {
        if (path.size() <= MAX_ROUTE_CELLS) {
            return path;
        }
        List<ObservedCell> best = path.subList(0, MAX_ROUTE_CELLS);
        for (int index = 1; index <= path.size() - MAX_ROUTE_CELLS; index++) {
            List<ObservedCell> candidate = path.subList(index, index + MAX_ROUTE_CELLS);
            if (preferWindow(candidate, best)) {
                best = candidate;
            }
        }
        return List.copyOf(best);
    }

    private static boolean preferWindow(List<ObservedCell> candidate, List<ObservedCell> best) {
        boolean candidateMixed = includesDryAndWet(candidate);
        boolean bestMixed = includesDryAndWet(best);
        if (candidateMixed != bestMixed) {
            return candidateMixed;
        }
        return parentCount(candidate) > parentCount(best);
    }

    private static long parentCount(List<ObservedCell> path) {
        return path.stream().map(ObservedCell::parent).distinct().count();
    }

    private static void certifyAndWrite(String name, int zones, int divisions, List<ObservedCell> path) {
        List<Cell> cells = path.stream().map(ObservedCell::derived).toList();
        TerrainNavigation terrain = TerrainNavigation.fromCells(cells);
        NavigationMesh mesh = terrain.traversableMesh(LIMIT);
        List<Point2> centerline = centerline(cells);
        double radius = cells.stream().map(Cell::tile).mapToDouble(CoveragePlus::smallestSide)
            .min().orElseThrow() * 0.2;
        require(radius > 0 && PathSafety.hasClearance(mesh, centerline, radius), "Swept disk failed");
        List<Point2> homogeneous = terrain.shortestHomogeneous(centerline.getFirst(), centerline.getLast(), LIMIT);
        require(!homogeneous.isEmpty() && PathSafety.hasClearance(mesh, homogeneous, 0), "Point route failed");
        double observed = length(centerline);
        double bound = length(homogeneous);
        require(bound <= observed + 1e-10, "Homogeneous length exceeded a valid path");
        double distance = centerline.getFirst().distance(centerline.getLast());
        require(bound + 1e-10 >= distance, "Homogeneous length fell below Euclidean bound");
        System.out.printf("map %s %d %d %d %.17g %.17g %.17g %.17g%n",
            name, zones, divisions, path.size(), radius, observed, bound, distance);
        for (ObservedCell cell : path) {
            emitCell(cell);
        }
        for (Point2 point : centerline) {
            System.out.println("point " + point.x() + " " + point.y());
        }
        for (Point2 point : homogeneous) {
            System.out.println("optimum " + point.x() + " " + point.y());
        }
    }

    private static List<Point2> centerline(List<Cell> cells) {
        List<Point2> points = new ArrayList<>();
        for (int index = 0; index < cells.size(); index++) {
            Tile tile = cells.get(index).tile();
            if (index > 0) {
                Tile previous = cells.get(index - 1).tile();
                Edge portal = edges(previous).stream().filter(edges(tile)::contains).findFirst().orElseThrow();
                points.add(middle(portal.first(), portal.second()));
            }
            points.add(middle(tile.minimum(), tile.maximum()));
        }
        return points;
    }

    private static Point2 middle(Point2 first, Point2 second) {
        return new Point2(first.x() * 0.5 + second.x() * 0.5, first.y() * 0.5 + second.y() * 0.5);
    }

    private static double smallestSide(Tile tile) {
        return Math.min(tile.maximum().x() - tile.minimum().x(), tile.maximum().y() - tile.minimum().y());
    }

    private static double length(List<Point2> points) {
        double total = 0;
        for (int index = 1; index < points.size(); index++) {
            total += points.get(index - 1).distance(points.get(index));
        }
        return total;
    }

    private static void emitCell(ObservedCell observation) {
        Cell cell = observation.derived;
        System.out.printf("cell %s %s %.17g %.17g %.17g%n", coordinates(cell.tile()),
            coordinates(observation.parent()), cell.surface().depth(), cell.surface().drag(),
            cell.surface().depthLimit());
    }

    private static String coordinates(Tile tile) {
        return tile.minimum().x() + " " + tile.minimum().y() + " " + tile.maximum().x() + " " + tile.maximum().y();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private record ObservedCell(Cell derived, BilinearWaterTile source) {
        Tile parent() {
            return source.bounds();
        }
    }

    private record Search(Map<Integer, Integer> parents, int last, List<Integer> order) {
    }
}
