// 【模块职责】回归验证 TerrainNavigation 干地占位与显式零深水区重叠时的保守合并语义。
// 【上游入口与下游输出】直接构造 Zone 与已验证干地调用 TerrainNavigation，核验可通行网格与路线耗时。
// 【线程模型与不变量】纯内存单线程确定性断言；同格任意顺序重叠显式水区均取最大水深、最大阻力、最小上限。
// 【安全修改指南（供人类与轻量 AI 阅读）】使用 javac + java 直接运行本类，并同步回归既有 Phase10Navigation 测试。

package org.jfzr.zenith;

import java.util.List;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;
import org.jfzr.physics.navigation.WaterNavigation;
import org.jfzr.physics.navigation.WaterNavigation.Route;
import org.jfzr.physics.navigation.WaterNavigation.Surface;

/**
 * 对抗回归：验证干地占位与显式零深水区严格区分，且重叠显式水区无条件执行保守合并。
 */
public final class L039TerrainOverlapTest {
    private static final String MAP = "overlap_test_map";
    private static final double EPS = 1e-9;

    private L039TerrainOverlapTest() {
    }

    public static void main(String[] args) {
        verifyZeroDepthStrictLimitOverlapBothOrders();
        verifyZeroDepthHighDragOverlapBothOrders();
        verifyShallowWaterOverlapConservativeMerge();
        verifyDryTileAndSingleExplicitZoneCoverage();
        verifyFromCellsPreservesExplicitSurfaceAndRejectsDuplicate();
        System.out.println("L039TerrainOverlapTest: 全部 5 组地形重叠保守合并回归断言通过");
    }

    /**
     * 同格叠加 Zone(depth=0.5, limit=1.0, drag=0.1) 与 Zone(depth=0.0, limit=0.2, drag=5.0)，
     * 无论输入正反顺序、也无论是否同时在 verifiedDryTiles 中声明，合并后 depth=0.5 > limit=0.2，
     * 必须被 traversableMesh 剔除且不可涉水通行。
     */
    private static void verifyZeroDepthStrictLimitOverlapBothOrders() {
        Tile startTile = tile(0, 0, 1, 1);
        Tile overlapTile = tile(1, 0, 2, 1);
        Tile endTile = tile(2, 0, 3, 1);
        Zone deepZone = zone(MAP, 1, 0, 2, 1, 0.5, 1.0, 0.1);
        Zone zeroDepthStrict = zone(MAP, 1, 0, 2, 1, 0.0, 0.2, 5.0);

        List<List<Zone>> orders = List.of(
            List.of(deepZone, zeroDepthStrict),
            List.of(zeroDepthStrict, deepZone));
        List<List<Tile>> dryVariants = List.of(
            List.of(startTile, endTile),
            List.of(startTile, overlapTile, endTile));

        for (List<Zone> zones : orders) {
            for (List<Tile> dryTiles : dryVariants) {
                TerrainNavigation nav = TerrainNavigation.fromWaterZones(MAP, zones, dryTiles);
                NavigationMesh traversable = nav.traversableMesh(1.0);
                require(traversable.triangles().size() == 4,
                    "重叠格合并后 depth=0.5 > limit=0.2，traversableMesh 应仅保留两端干地 4 个三角形");
                require(traversable.locate(new Point2(1.5, 0.5)).isEmpty(),
                    "重叠格中心不应出现在可涉水网格中");
                List<Route> routes = nav.route(new Point2(0.5, 0.5), new Point2(2.5, 0.5), 1.0, 1.0, 0.0);
                require(routes.isEmpty(), "不可涉水的重叠格应完全阻断通行路线");
            }
        }
    }

    /**
     * 同格叠加可涉水浅水区 Zone(depth=0.2, limit=1.0, drag=0.1) 与零深高阻区 Zone(depth=0.0, limit=0.4, drag=5.0)，
     * 验证正反顺序均保留 max(drag)=5.0，使涉水速度从 1/(1+0.1*0.2) 降为 1/(1+5.0*0.2)=0.5。
     */
    private static void verifyZeroDepthHighDragOverlapBothOrders() {
        Tile overlapTile = tile(0, 0, 1, 1);
        Zone shallow = zone(MAP, 0, 0, 1, 1, 0.2, 1.0, 0.1);
        Zone zeroDepthHighDrag = zone(MAP, 0, 0, 1, 1, 0.0, 0.4, 5.0);

        for (List<Zone> zones : List.of(List.of(shallow, zeroDepthHighDrag), List.of(zeroDepthHighDrag, shallow))) {
            TerrainNavigation nav = TerrainNavigation.fromWaterZones(MAP, zones, List.of(overlapTile));
            NavigationMesh traversable = nav.traversableMesh(1.0);
            require(traversable.triangles().size() == 2, "合并后 depth=0.2 <= limit=0.4，应保持可涉水");
            List<Route> routes = nav.route(new Point2(0.1, 0.5), new Point2(0.9, 0.5), 1.0, 1.0, 0.0);
            require(!routes.isEmpty(), "浅水叠加零深高阻区在上限内仍应可通行");
            double expectedTime = 0.8 * (1.0 + 5.0 * 0.2);
            requireClose(routes.getFirst().time(), expectedTime, "零深水区的高阻力 drag=5.0 被丢弃");
        }
    }

    /**
     * 两浅水区叠加：Zone(depth=0.2, limit=0.9, drag=1.0) 与 Zone(depth=0.35, limit=0.5, drag=4.0)，
     * 验证取 max(depth)=0.35、max(drag)=4.0、min(limit)=0.5 且正反顺序结果一致。
     */
    private static void verifyShallowWaterOverlapConservativeMerge() {
        Zone first = zone(MAP, 0, 0, 1, 1, 0.2, 0.9, 1.0);
        Zone second = zone(MAP, 0, 0, 1, 1, 0.35, 0.5, 4.0);

        for (List<Zone> zones : List.of(List.of(first, second), List.of(second, first))) {
            TerrainNavigation nav = TerrainNavigation.fromWaterZones(MAP, zones, List.of());
            require(nav.traversableMesh(1.0).triangles().size() == 2, "depth=0.35 <= limit=0.5 应可通行");
            require(nav.traversableMesh(0.3).triangles().isEmpty(), "角色涉水上限 0.3 < depth=0.35 应不可通行");
            List<Route> routes = nav.route(new Point2(0.1, 0.5), new Point2(0.9, 0.5), 2.0, 1.0, 0.0);
            require(!routes.isEmpty(), "上限内双浅水区应存在有效路线");
            double expectedTime = (0.8 / 2.0) * (1.0 + 4.0 * 0.35);
            requireClose(routes.getFirst().time(), expectedTime, "双浅水区叠加未取 max(depth) 与 max(drag)");
        }
    }

    /**
     * 验证纯干地格保持 Surface(0, 0, 0)，以及干地格被单个显式水区（含 depth=0.0 与 depth=0.1）覆盖时，
     * 保留显式水区属性而不被干地占位的 limit=0 污染导致误封禁。
     */
    private static void verifyDryTileAndSingleExplicitZoneCoverage() {
        Tile pureDry = tile(0, 0, 1, 1);
        Tile coveredShallow = tile(1, 0, 2, 1);
        Tile coveredZeroDepth = tile(2, 0, 3, 1);
        Zone shallowZone = zone(MAP, 1, 0, 2, 1, 0.1, 0.2, 5.0);
        Zone zeroDepthZone = zone(MAP, 2, 0, 3, 1, 0.0, 0.2, 5.0);
        Zone otherMapZone = zone("other_map", 0, 0, 1, 1, 0.9, 0.1, 9.0);

        TerrainNavigation nav = TerrainNavigation.fromWaterZones(
            MAP,
            List.of(shallowZone, zeroDepthZone, otherMapZone),
            List.of(pureDry, coveredShallow, coveredZeroDepth));

        NavigationMesh traversable = nav.traversableMesh(1.0);
        require(traversable.triangles().size() == 6, "干地格与单水区覆盖格均应可通行，不得被干地 limit=0 误封禁");
        require(nav.traversableMesh(0.0).locate(new Point2(0.5, 0.5)).size() > 0, "纯干地格在上限 0 时仍应可通行");

        List<Route> dryRoute = nav.route(new Point2(0.1, 0.5), new Point2(0.9, 0.5), 2.0, 0.0, 0.0);
        require(!dryRoute.isEmpty(), "纯干地格应可正常寻路");
        requireClose(dryRoute.getFirst().time(), 0.4, "纯干地格不应产生额外水阻");

        List<Route> shallowRoute = nav.route(new Point2(1.1, 0.5), new Point2(1.9, 0.5), 1.0, 1.0, 0.0);
        require(!shallowRoute.isEmpty(), "干地格被单个 depth=0.1, limit=0.2 水区覆盖后应可涉水");
        requireClose(shallowRoute.getFirst().time(), 0.8 * (1.0 + 5.0 * 0.1), "单水区覆盖干地格后应保留其 drag");
    }

    /**
     * 核查 fromCells 不混用干地占位，且对重复格仍严格抛出 IllegalArgumentException。
     */
    private static void verifyFromCellsPreservesExplicitSurfaceAndRejectsDuplicate() {
        Tile first = tile(0, 0, 1, 1);
        Tile second = tile(1, 0, 2, 1);
        TerrainNavigation nav = TerrainNavigation.fromCells(List.of(
            new Cell(first, new Surface(0, 0, 0)),
            new Cell(second, new Surface(0.0, 5.0, 0.2))));
        require(nav.traversableMesh(1.0).triangles().size() == 4, "fromCells 应完整保留干地与显式零深格");

        boolean rejected = false;
        try {
            TerrainNavigation.fromCells(List.of(
                new Cell(first, new Surface(0, 0, 0)),
                new Cell(first, new Surface(0.1, 1.0, 0.5))));
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        require(rejected, "fromCells 必须继续拒绝重复 Tile");
    }

    private static Tile tile(double minX, double minZ, double maxX, double maxZ) {
        return new Tile(new Point2(minX, minZ), new Point2(maxX, maxZ));
    }

    private static Zone zone(String map, double minX, double minZ, double maxX, double maxZ,
                             double depth, double limit, double drag) {
        List<Vec> corners = List.of(
            new Vec(minX, depth, minZ),
            new Vec(maxX, depth, minZ),
            new Vec(maxX, depth, maxZ),
            new Vec(minX, depth, maxZ));
        return new Zone(map, corners, depth, limit, drag);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void requireClose(double actual, double expected, String message) {
        if (Math.abs(actual - expected) > EPS) {
            throw new AssertionError(message + " (actual=" + actual + ", expected=" + expected + ")");
        }
    }
}
