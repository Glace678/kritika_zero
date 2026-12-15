// 【模块职责】将已证地形和水格转换为带表面的导航网。
// 【上游入口与下游输出】ServerPhysicsWorld 等按地图输入 Zone 与已验证干地，供导航查询。
// 【线程模型与不变量】在内存构建，缺水区不能默认是干地。
// 【安全修改指南（供人类与轻量 AI 阅读）】改取格来源须验证多格水面及缺样不连通。

package org.jfzr.physics.navigation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;

/**
 * Pure in-memory bridge from authored XZ terrain tiles and existing water-zone records.
 * Both horizontal coordinates and depth use native world units. O(N log N) regular-grid
 * build; each square or rectangle is cyclic, so its unconstrained diagonal is Delaunay.
 * Only a caller-verified dry cell is land. An omitted water zone is not evidence of land.
 */
public final class TerrainNavigation {
    private final NavigationMesh mesh;
    private final Map<Triangle, WaterNavigation.Surface> surfaces;

    private TerrainNavigation(NavigationMesh mesh, Map<Triangle, WaterNavigation.Surface> surfaces) {
        this.mesh = mesh;
        this.surfaces = Map.copyOf(surfaces);
    }

    public record Tile(Point2 minimum, Point2 maximum) {
        public Tile {
            if (minimum.x() >= maximum.x() || minimum.y() >= maximum.y()) {
                throw new IllegalArgumentException("Tile must have a positive-area XZ rectangle");
            }
        }

        Point2 southeast() {
            return new Point2(maximum.x(), minimum.y());
        }

        Point2 northwest() {
            return new Point2(minimum.x(), maximum.y());
        }
    }

    public record Cell(Tile tile, WaterNavigation.Surface surface) {
        public Cell {
            Objects.requireNonNull(tile, "Tile");
            Objects.requireNonNull(surface, "Surface");
        }
    }

    public static TerrainNavigation fromCells(List<Cell> cells) {
        Map<Tile, WaterNavigation.Surface> byTile = new LinkedHashMap<>();
        for (Cell cell : cells) {
            if (byTile.putIfAbsent(cell.tile, cell.surface) != null) {
                throw new IllegalArgumentException("Duplicate tile " + cell.tile);
            }
        }
        return build(byTile);
    }

    public static TerrainNavigation fromWaterZones(String map, List<Zone> zones, List<Tile> verifiedDryTiles) {
        Map<Tile, WaterNavigation.Surface> byTile = new LinkedHashMap<>();
        for (Tile tile : verifiedDryTiles) {
            byTile.put(tile, new WaterNavigation.Surface(0, 0, 0));
        }
        for (Zone zone : zones) {
            if (zone.map().equals(map)) {
                mergeZone(byTile, zone);
            }
        }
        return build(byTile);
    }

    private static void mergeZone(Map<Tile, WaterNavigation.Surface> byTile, Zone zone) {
        List<Vec> corners = zone.vertices();
        if (corners.size() != 4) {
            throw new IllegalArgumentException("Need a grid-aligned four-corner water cell");
        }
        Tile tile = new Tile(planar(corners.getFirst()), planar(corners.get(2)));
        if (!planar(corners.get(1)).equals(tile.southeast())
            || !planar(corners.getLast()).equals(tile.northwest())) {
            throw new IllegalArgumentException("Water cell corner order must be SW, SE, NE, NW");
        }
        double maximumDepth = 0;
        for (Vec corner : corners) {
            maximumDepth = Math.max(maximumDepth, corner.y());
        }
        WaterNavigation.Surface surface = new WaterNavigation.Surface(maximumDepth, zone.drag(), zone.limit());
        byTile.merge(tile, surface, TerrainNavigation::conservativeOverlap);
    }

    private static WaterNavigation.Surface conservativeOverlap(WaterNavigation.Surface first,
                                                               WaterNavigation.Surface second) {
        // Explicit water observations take precedence over a dry claim for the same tile.
        if (first.depth() == 0) {
            return second;
        }
        if (second.depth() == 0) {
            return first;
        }
        return new WaterNavigation.Surface(Math.max(first.depth(), second.depth()),
            Math.max(first.drag(), second.drag()), Math.min(first.depthLimit(), second.depthLimit()));
    }

    private static Point2 planar(Vec world) {
        return new Point2(world.x(), world.z());
    }

    private static TerrainNavigation build(Map<Tile, WaterNavigation.Surface> byTile) {
        Grid grid = new Grid(byTile.keySet());
        MutableTriangulation mesh = new MutableTriangulation();
        Map<Triangle, WaterNavigation.Surface> surfaces = new LinkedHashMap<>();
        Set<Edge> constraints = new LinkedHashSet<>();
        for (var entry : byTile.entrySet()) {
            addTile(mesh, grid, entry.getKey(), entry.getValue(), surfaces, constraints);
        }
        Set<Edge> boundaries = new LinkedHashSet<>();
        for (var entry : mesh.edges().entrySet()) {
            if (entry.getValue().size() == 1) {
                boundaries.add(entry.getKey());
            }
        }
        return new TerrainNavigation(mesh.snapshot(mesh.faces(), boundaries, constraints), surfaces);
    }

    private static void addTile(MutableTriangulation mesh, Grid grid, Tile tile, WaterNavigation.Surface surface,
                                Map<Triangle, WaterNavigation.Surface> surfaces, Set<Edge> constraints) {
        grid.requireConforming(tile);
        Point2 southeast = tile.southeast();
        Point2 northwest = tile.northwest();
        Triangle lower = new Triangle(tile.minimum, southeast, tile.maximum);
        Triangle upper = new Triangle(tile.minimum, tile.maximum, northwest);
        mesh.add(lower);
        mesh.add(upper);
        surfaces.put(lower, surface);
        surfaces.put(upper, surface);
        constraints.addAll(List.of(new Edge(tile.minimum, southeast), new Edge(southeast, tile.maximum),
            new Edge(tile.maximum, northwest), new Edge(northwest, tile.minimum)));
    }

    public NavigationMesh mesh() {
        return mesh;
    }

    /**
     * Form an explicitly bounded local subdomain. Only complete contained cells
     * remain; paths cannot leave/reenter this window and omitted faces become walls.
     */
    public TerrainNavigation window(Tile bounds) {
        NavigationMesh local = mesh.keepFaces(face -> contains(bounds, face.first())
            && contains(bounds, face.second()) && contains(bounds, face.third()));
        Map<Triangle, WaterNavigation.Surface> localSurfaces = new LinkedHashMap<>();
        for (Triangle face : local.triangles()) {
            localSurfaces.put(face, surfaces.get(face));
        }
        return new TerrainNavigation(local, localSurfaces);
    }

    private static boolean contains(Tile bounds, Point2 point) {
        return point.x() >= bounds.minimum.x() && point.x() <= bounds.maximum.x()
            && point.y() >= bounds.minimum.y() && point.y() <= bounds.maximum.y();
    }

    public NavigationMesh traversableMesh(double maximumDepth) {
        if (!Double.isFinite(maximumDepth) || maximumDepth < 0) {
            throw new IllegalArgumentException("Wading depth limit must be finite and nonnegative");
        }
        return mesh.keepFaces(triangle -> surfaces.get(triangle).canWade(maximumDepth));
    }

    public List<WaterNavigation.Route> route(Point2 start, Point2 finish, double speed,
                                                    double depth, double radius) {
        return WaterNavigation.paretoWithSurfaces(mesh, start, finish,
            new WaterNavigation.Policy(speed, 0, depth, radius), surfaces::get);
    }

    public List<Point2> shortestHomogeneous(Point2 start, Point2 finish, double maximumDepth) {
        return ShortestPath.find(traversableMesh(maximumDepth), start, finish);
    }

    private static final class Grid {
        private final TreeSet<Double> xCoordinates = new TreeSet<>();
        private final TreeSet<Double> zCoordinates = new TreeSet<>();

        Grid(Set<Tile> tiles) {
            for (Tile tile : tiles) {
                xCoordinates.add(tile.minimum.x());
                xCoordinates.add(tile.maximum.x());
                zCoordinates.add(tile.minimum.y());
                zCoordinates.add(tile.maximum.y());
            }
        }

        void requireConforming(Tile tile) {
            if (xCoordinates.higher(tile.minimum.x()) != tile.maximum.x()
                || zCoordinates.higher(tile.minimum.y()) != tile.maximum.y()) {
                throw new IllegalArgumentException("Input is not a conforming terrain grid: " + tile);
            }
        }
    }
}
