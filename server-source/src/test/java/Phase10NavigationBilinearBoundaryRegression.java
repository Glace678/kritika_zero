import java.util.List;
import java.util.TreeSet;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.navigation.BilinearWaterTile;
import org.jfzr.physics.navigation.BilinearWaterTile.DepthBounds;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;

/** BilinearWaterTile 数值边界回归：Double.MAX_VALUE 深度钳位、极宽区间防上溢、极窄区间去重。 */
public final class Phase10NavigationBilinearBoundaryRegression {
    private Phase10NavigationBilinearBoundaryRegression() {
    }

    public static void main(String[] args) {
        verifyMaxDoubleDepthClamping();
        verifyExtremeWideZoneAxisSubdivision();
        verifyOneUlpNarrowZoneDeduplication();
        verifyTwoUlpNarrowZoneDeduplication();
        verifyRegularTileInvariant();
        System.out.println("BilinearWaterTile boundary regression passed");
    }

    private static void verifyMaxDoubleDepthClamping() {
        Zone allMax = zone(0.0, 0.0, 3.0, 3.0,
            Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE);
        BilinearWaterTile allMaxTile = new BilinearWaterTile(allMax);
        for (Point2 sample : List.of(new Point2(0.0, 0.0), new Point2(1.0, 1.0), new Point2(3.0, 3.0))) {
            DepthBounds bounds = allMaxTile.depthAt(sample);
            require(Double.isFinite(bounds.lower()) && Double.isFinite(bounds.upper()),
                "全 Double.MAX_VALUE 水格深度上界不得泄漏非有限值");
            require(bounds.lower() <= bounds.upper() && bounds.upper() == Double.MAX_VALUE,
                "全 Double.MAX_VALUE 水格深度上界应精确钳位为 Double.MAX_VALUE");
        }
        List<Cell> allMaxCells = allMaxTile.subdivide(3);
        require(allMaxCells.size() == 9, "常规尺寸高水深水格 subdivide(3) 应输出 9 个子格");
        for (Cell cell : allMaxCells) {
            double depth = cell.surface().depth();
            require(Double.isFinite(depth) && depth == Double.MAX_VALUE,
                "高水深子格 Surface 深度必须有限且等于 Double.MAX_VALUE");
        }
        TerrainNavigation.fromCells(allMaxCells);

        Zone mixedMax = zone(0.0, 0.0, 3.0, 3.0, 0.0, Double.MAX_VALUE, Double.MAX_VALUE, 0.5);
        BilinearWaterTile mixedTile = new BilinearWaterTile(mixedMax);
        DepthBounds cornerMax = mixedTile.depthAt(new Point2(3.0, 3.0));
        DepthBounds cornerZero = mixedTile.depthAt(new Point2(0.0, 0.0));
        DepthBounds interior = mixedTile.depthAt(new Point2(1.0, 2.0));
        require(Double.isFinite(cornerMax.upper()) && cornerMax.upper() == Double.MAX_VALUE,
            "混合水深极大角点上界应有限且等于 Double.MAX_VALUE");
        require(cornerZero.lower() == 0.0 && cornerZero.upper() >= 0.0,
            "零水深角点下界不得因 FLOOR 进位变为负值");
        require(Double.isFinite(interior.lower()) && Double.isFinite(interior.upper())
            && interior.lower() <= interior.upper() && interior.upper() <= Double.MAX_VALUE,
            "混合高水深内部点深度上下界必须有限且有序");
        List<Cell> mixedCells = mixedTile.subdivide(3);
        require(mixedCells.size() == 9, "混合高水深水格 subdivide(3) 应输出 9 个子格");
        TerrainNavigation.fromCells(mixedCells);
    }

    private static void verifyExtremeWideZoneAxisSubdivision() {
        double edge = 1.0e308;
        Zone wide = zone(-edge, -edge, edge, edge, 0.2, 0.4, 0.8, 0.6);
        BilinearWaterTile tile = new BilinearWaterTile(wide);
        List<Cell> cells = tile.subdivide(2);
        require(cells.size() == 4, "极宽区间 subdivide(2) 应输出 4 个子格");

        TreeSet<Double> xs = new TreeSet<>();
        TreeSet<Double> zs = new TreeSet<>();
        for (Cell cell : cells) {
            Tile t = cell.tile();
            require(t.minimum().x() < t.maximum().x() && t.minimum().y() < t.maximum().y(),
                "极宽区间子格必须具有严格正面积");
            require(Double.isFinite(cell.surface().depth()), "极宽区间子格深度必须有限");
            xs.add(t.minimum().x());
            xs.add(t.maximum().x());
            zs.add(t.minimum().y());
            zs.add(t.maximum().y());
        }
        require(List.copyOf(xs).equals(List.of(-edge, 0.0, edge)),
            "极宽区间 [-1e308, 1e308] 的 X 轴 2 等分点应为 [-1e308, 0.0, 1e308]");
        require(List.copyOf(zs).equals(List.of(-edge, 0.0, edge)),
            "极宽区间 [-1e308, 1e308] 的 Z 轴 2 等分点应为 [-1e308, 0.0, 1e308]");

        List<Cell> cells3 = tile.subdivide(3);
        require(cells3.size() == 9, "极宽区间 subdivide(3) 应输出 9 个子格");
        verifyExactCoverage(cells3, -edge, -edge, edge, edge);
    }

    private static void verifyOneUlpNarrowZoneDeduplication() {
        double minX = 1000.0;
        double maxX = Math.nextUp(minX);
        Zone narrowX = zone(minX, 0.0, maxX, 4.0, 0.1, 0.3, 0.5, 0.2);
        BilinearWaterTile tileX = new BilinearWaterTile(narrowX);
        List<Cell> cellsX = tileX.subdivide(2);
        require(cellsX.size() == 2, "X 轴 1 ULP 极窄格 subdivide(2) 应退化为 1×2=2 个正面积子格");
        verifyExactCoverage(cellsX, minX, 0.0, maxX, 4.0);
        TerrainNavigation.fromCells(cellsX);

        double minZ = 1000.0;
        double maxZ = Math.nextUp(minZ);
        Zone narrowBoth = zone(minX, minZ, maxX, maxZ, 0.1, 0.3, 0.5, 0.2);
        BilinearWaterTile tileBoth = new BilinearWaterTile(narrowBoth);
        List<Cell> cellsBoth = tileBoth.subdivide(4);
        require(cellsBoth.size() == 1, "双轴 1 ULP 极窄格 subdivide(4) 应退化为 1×1=1 个正面积子格");
        verifyExactCoverage(cellsBoth, minX, minZ, maxX, maxZ);
        TerrainNavigation.fromCells(cellsBoth);
    }

    private static void verifyTwoUlpNarrowZoneDeduplication() {
        double minX = 1000.0;
        double midX = Math.nextUp(minX);
        double maxX = Math.nextUp(midX);
        Zone narrowTwoUlp = zone(minX, 0.0, maxX, 2.0, 0.2, 0.4, 0.6, 0.3);
        BilinearWaterTile tile = new BilinearWaterTile(narrowTwoUlp);
        List<Cell> cells = tile.subdivide(4);
        require(cells.size() == 8, "X 轴 2 ULP 窄格 subdivide(4) 应退化为 2×4=8 个正面积子格");
        verifyExactCoverage(cells, minX, 0.0, maxX, 2.0);
        TerrainNavigation.fromCells(cells);
    }

    private static void verifyRegularTileInvariant() {
        Zone regular = zone(0.0, 0.0, 4.0, 4.0, 0.1, 0.5, 0.9, 0.3);
        BilinearWaterTile tile = new BilinearWaterTile(regular);
        DepthBounds center = tile.depthAt(new Point2(2.0, 2.0));
        require(center.lower() <= 0.45 && center.upper() >= 0.45,
            "常规水格中心点应保持向外舍入保守性 (lower <= 0.45 <= upper)");
        List<Cell> cells = tile.subdivide(4);
        require(cells.size() == 16, "常规水格 subdivide(4) 应严格输出 16 个子格");
        verifyExactCoverage(cells, 0.0, 0.0, 4.0, 4.0);
        TerrainNavigation.fromCells(cells);
    }

    private static void verifyExactCoverage(List<Cell> cells, double minX, double minZ, double maxX, double maxZ) {
        TreeSet<Double> xs = new TreeSet<>();
        TreeSet<Double> zs = new TreeSet<>();
        for (Cell cell : cells) {
            Tile t = cell.tile();
            require(t.minimum().x() < t.maximum().x() && t.minimum().y() < t.maximum().y(),
                "子格必须严格正面积");
            xs.add(t.minimum().x());
            xs.add(t.maximum().x());
            zs.add(t.minimum().y());
            zs.add(t.maximum().y());
        }
        require(xs.first() == minX && xs.last() == maxX, "X 轴必须精确覆盖原始边界");
        require(zs.first() == minZ && zs.last() == maxZ, "Z 轴必须精确覆盖原始边界");
        require(cells.size() == (xs.size() - 1) * (zs.size() - 1), "子格数必须等于完整规则网格单元数");
    }

    private static Zone zone(double minX, double minZ, double maxX, double maxZ,
                             double sw, double se, double ne, double nw) {
        return new Zone("test-bilinear-boundary", List.of(
            new Vec(minX, sw, minZ),
            new Vec(maxX, se, minZ),
            new Vec(maxX, ne, maxZ),
            new Vec(minX, nw, maxZ)), 0.0, 1.0, 0.5);
    }

    private static void require(boolean condition, String message) {
        Phase10NavigationRegression.require(condition, message);
    }
}
