// 【模块职责】把地图水区和格点地床转换为浅水计算窗口。
// 【上游入口与下游输出】WaterZoneInteractionService 加载导航地形，LiveWaterPatches 取层及格窗口。
// 【线程模型与不变量】缺格作为反射固体；同图不同水面高程独立分层。
// 【安全修改指南（供人类与轻量 AI 阅读）】不从缺格推断干地，核对同图分层和缺格边界。

package org.jfzr.physics.fluid;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;

/**
 * Adapts Phase 9 nav-v2 cells to finite volumes in world x/z metres. A rectangular nav zone is
 * a terrain tile; its cell-average bed is the mean of its four sampled bed elevations, exact
 * for bilinear terrain. Missing tiles become reflecting solid cells, not invented bed or water.
 * Separate water elevations on the same map are independent layers.
 */
public final class NavTerrain {
    private static final double GRID_ALIGNMENT_TOLERANCE = 1e-7;
    private static final int MAX_GRID_INDEX = 100_000_000;
    private final Map<LayerKey, Layer> layers;
    private final int zoneCount;

    public record LayerKey(String map, double level) {
    }

    public record Patch(ShallowWater water, double x, double z, LayerKey layer, int activeCells) {
    }

    public record Window(LayerKey layer, int firstColumn, int firstRow, int width, int height) {
    }

    public record LocatedCell(Window window, int localX, int localY) {
    }

    private record Tile(int column, int row) {
    }

    private record Rectangle(double x, double z, double dx, double dz, double bed) {
    }

    private static final class Layer {
        final double dx;
        final double dz;
        final Map<Tile, Double> beds = new HashMap<>();

        Layer(double dx, double dz) {
            this.dx = dx;
            this.dz = dz;
        }

        void add(Rectangle tile) {
            if (!sameSpacing(tile.dx(), dx) || !sameSpacing(tile.dz(), dz)) {
                throw new IllegalArgumentException("Inconsistent tile spacing within a water layer");
            }
            Tile key = new Tile(alignedIndex(tile.x(), dx), alignedIndex(tile.z(), dz));
            Double previous = beds.putIfAbsent(key, tile.bed());
            if (previous != null) {
                throw new IllegalArgumentException("Duplicated nav tile within a water layer");
            }
        }
    }

    private NavTerrain(Map<LayerKey, Layer> layers, int zoneCount) {
        this.layers = layers;
        this.zoneCount = zoneCount;
    }

    public static NavTerrain load(Path navFile) throws IOException, SQLException {
        return fromZones(WaterZoneInteractionService.load(navFile));
    }

    public static NavTerrain fromZones(List<WaterZoneInteractionService.Zone> zones) {
        Map<LayerKey, Layer> layers = new LinkedHashMap<>();
        for (WaterZoneInteractionService.Zone zone : zones) {
            LayerKey key = new LayerKey(zone.map(), zone.y());
            Rectangle tile = rectangle(zone);
            Layer layer = layers.computeIfAbsent(key, ignored -> new Layer(tile.dx(), tile.dz()));
            layer.add(tile);
        }
        return new NavTerrain(layers, zones.size());
    }

    public int zoneCount() {
        return zoneCount;
    }

    public List<LayerKey> layers() {
        return List.copyOf(layers.keySet());
    }

    public boolean hasLayer(LayerKey key) {
        return layers.containsKey(key);
    }

    /** Returns a stable tile key, independent of the sequence of actor positions in the window. */
    public Window locate(LayerKey key, double worldX, double worldZ, int width, int height) {
        Layer layer = layer(key);
        validateShape(width, height);
        int column = floorIndex(worldX, layer.dx);
        int row = floorIndex(worldZ, layer.dz);
        int firstColumn = Math.floorDiv(column, width) * width;
        int firstRow = Math.floorDiv(row, height) * height;
        return new Window(key, firstColumn, firstRow, width, height);
    }

    /** Locates an already-matched rectangular nav zone using the same aligned grid contract as Layer.add. */
    public Optional<LocatedCell> locateZone(WaterZoneInteractionService.Zone zone, int width, int height) {
        validateShape(width, height);
        if (zone == null) {
            return Optional.empty();
        }
        LayerKey key = new LayerKey(zone.map(), zone.y());
        Layer layer = layers.get(key);
        Rectangle tile = layer == null ? null : tryRectangle(zone);
        if (tile == null || !sameSpacing(tile.dx(), layer.dx) || !sameSpacing(tile.dz(), layer.dz)) {
            return Optional.empty();
        }
        Integer column = tryAlignedIndex(tile.x(), layer.dx);
        Integer row = tryAlignedIndex(tile.z(), layer.dz);
        if (column == null || row == null || !layer.beds.containsKey(new Tile(column, row))) {
            return Optional.empty();
        }
        int firstColumn = Math.floorDiv(column, width) * width;
        int firstRow = Math.floorDiv(row, height) * height;
        Window window = new Window(key, firstColumn, firstRow, width, height);
        return Optional.of(new LocatedCell(window, column - firstColumn, row - firstRow));
    }

    public Patch open(Window window) {
        if (window == null) {
            throw new IllegalArgumentException("Window required");
        }
        validateShape(window.width(), window.height());
        Layer layer = layer(window.layer());
        return createPatch(window.layer(), layer, window.firstColumn(), window.firstRow(),
                window.width(), window.height());
    }

    /** Builds a closed local water patch around an authoritative world coordinate. */
    public Patch patchNear(LayerKey key, double worldX, double worldZ, int width, int height) {
        Layer layer = layer(key);
        validateShape(width, height);
        int centerColumn = floorIndex(worldX, layer.dx);
        int centerRow = floorIndex(worldZ, layer.dz);
        return createPatch(key, layer, centerColumn - width / 2, centerRow - height / 2, width, height);
    }

    /** Non-overlapping closed windows that cover every valid nav cell exactly once. */
    public List<Patch> cover(LayerKey key, int width, int height) {
        Layer layer = layer(key);
        validateShape(width, height);
        Map<Tile, Integer> origins = new HashMap<>();
        for (Tile tile : layer.beds.keySet()) {
            int column = Math.floorDiv(tile.column(), width) * width;
            int row = Math.floorDiv(tile.row(), height) * height;
            origins.merge(new Tile(column, row), 1, Integer::sum);
        }
        List<Patch> patches = new ArrayList<>();
        for (Tile origin : origins.keySet()) {
            patches.add(createPatch(key, layer, origin.column(), origin.row(), width, height));
        }
        return List.copyOf(patches);
    }

    private static Patch createPatch(LayerKey key, Layer layer, int firstColumn, int firstRow,
            int width, int height) {
        int size = Math.multiplyExact(width, height);
        boolean[] active = new boolean[size];
        double[] elevations = new double[size];
        int activeCount = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                Double elevation = layer.beds.get(new Tile(firstColumn + x, firstRow + y));
                int flat = y * width + x;
                if (elevation != null) {
                    elevations[flat] = elevation;
                    active[flat] = true;
                    activeCount++;
                }
            }
        }
        if (activeCount == 0) {
            throw new IllegalArgumentException("Water patch has no surveyed terrain cells");
        }
        ShallowWater water = new ShallowWater(width, height, layer.dx, layer.dz, elevations, active);
        water.initializeLake(key.level());
        return new Patch(water, firstColumn * layer.dx, firstRow * layer.dz, key, activeCount);
    }

    private Layer layer(LayerKey key) {
        Layer layer = layers.get(key);
        if (layer == null) {
            throw new IllegalArgumentException("Unknown water layer: " + key);
        }
        return layer;
    }

    private static Rectangle rectangle(WaterZoneInteractionService.Zone zone) {
        Rectangle tile = tryRectangle(zone);
        if (tile == null) {
            String message = zone.vertices().size() != 4
                    ? "Expected rectangular nav-v2 terrain tile"
                    : "Malformed rectangular nav-v2 terrain tile";
            throw new IllegalArgumentException(message);
        }
        return tile;
    }

    private static Rectangle tryRectangle(WaterZoneInteractionService.Zone zone) {
        List<Vec> corners = zone.vertices();
        if (corners.size() != 4) {
            return null;
        }
        Vec southwest = corners.get(0);
        Vec southeast = corners.get(1);
        Vec northeast = corners.get(2);
        Vec northwest = corners.get(3);
        boolean aligned = southwest.z() == southeast.z() && southeast.x() == northeast.x()
                && northeast.z() == northwest.z() && northwest.x() == southwest.x();
        double dx = northeast.x() - southwest.x();
        double dz = northeast.z() - southwest.z();
        if (!aligned || !ShallowWater.isValidCellSpacing(dx, dz)) {
            return null;
        }
        // The legacy parser exposes depth as Vec.y; convert back to bed elevation after averaging.
        double meanDepth = 0.25 * southwest.y() + 0.25 * southeast.y()
                + 0.25 * northeast.y() + 0.25 * northwest.y();
        double bed = zone.y() - meanDepth;
        if (!Double.isFinite(meanDepth) || !Double.isFinite(bed)) {
            return null;
        }
        return new Rectangle(southwest.x(), southwest.z(), dx, dz, bed);
    }

    private static boolean sameSpacing(double a, double b) {
        return Math.abs(a - b) <= GRID_ALIGNMENT_TOLERANCE * Math.max(1.0, Math.max(Math.abs(a), Math.abs(b)));
    }

    private static int alignedIndex(double world, double spacing) {
        double index = world / spacing;
        double rounded = Math.rint(index);
        if (Math.abs(index - rounded) > GRID_ALIGNMENT_TOLERANCE) {
            throw new IllegalArgumentException("Nav tile is not on the map's world-aligned grid");
        }
        return checkedIndex(rounded);
    }

    private static Integer tryAlignedIndex(double world, double spacing) {
        double index = world / spacing;
        double rounded = Math.rint(index);
        if (!Double.isFinite(rounded) || Math.abs(rounded) > MAX_GRID_INDEX
                || Math.abs(index - rounded) > GRID_ALIGNMENT_TOLERANCE) {
            return null;
        }
        return (int) rounded;
    }

    private static int floorIndex(double world, double spacing) {
        double index = world / spacing;
        double floored = Math.floor(index);
        double rounded = Math.rint(index);
        if (rounded > floored && Math.abs(index - rounded) <= GRID_ALIGNMENT_TOLERANCE) {
            return checkedIndex(rounded);
        }
        return checkedIndex(floored);
    }

    private static int checkedIndex(double index) {
        if (!Double.isFinite(index) || Math.abs(index) > MAX_GRID_INDEX) {
            throw new IllegalArgumentException("Nav tile outside supported grid");
        }
        return (int) index;
    }

    private static void validateShape(int width, int height) {
        if (width < 1 || height < 1 || width > 64 || height > 64) {
            throw new IllegalArgumentException("Use a positive patch at most 64 by 64");
        }
    }
}
