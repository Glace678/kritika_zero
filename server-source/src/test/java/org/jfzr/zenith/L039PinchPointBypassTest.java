// 【模块职责】回归验证导航网格在零宽对角夹点处的边邻接拦截与合法顶点穿越语义。
// 【上游入口与下游输出】直接调用 PathSafety、ShortestPath、TerrainNavigation 与 ConstrainedDelaunay。
// 【线程模型与不变量】纯内存精确几何断言，零浮点容差，确保夹点不可穿行且合法扇形与切边保持连通。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后以 org.jfzr.zenith.L039PinchPointBypassTest 运行全部用例。

package org.jfzr.zenith;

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
import org.jfzr.physics.navigation.WaterNavigation;
import org.jfzr.physics.navigation.WaterNavigation.Policy;
import org.jfzr.physics.navigation.WaterNavigation.Surface;

/** 零宽对角夹点越界绕过与合法内部顶点扇形穿越回归测试。 */
public final class L039PinchPointBypassTest {
    private static final Surface DRY = new Surface(0, 0, 0);
    private static final Surface DEEP_WATER = new Surface(2.0, 1.0, 0.5);

    private L039PinchPointBypassTest() {
    }

    public static void main(String[] args) {
        verifyCheckerboardPinchPointBlocked();
        verifyDeepWaterIslandEscapeBlocked();
        verifyNonCollinearPinchPointSqueezeBlocked();
        verifyConstrainedDelaunayKeepFacesPinchBlocked();
        verifyLegitimateInteriorVertexFanAndBoundaryTangency();
        verifyDetourAvoidsPinchPoint();
        verifyPinchPointEndpointsAllowedInSameSector();
        verifySameSectorBounceAllowedAndCrossSectorBlocked();
        verifyPinchPointStartDetoursAroundHoleInSameSector();
        System.out.println("L039PinchPointBypassTest passed: all 9 scenarios verified");
    }

    /** 用例 1：2x2 棋盘格对角穿越必须被拦截。 */
    private static void verifyCheckerboardPinchPointBlocked() {
        NavigationMesh mesh = checkerboardMesh();
        Point2 start = point(0.25, 0.25);
        Point2 finish = point(1.75, 1.75);
        Point2 pinch = point(1.0, 1.0);
        require(!PathSafety.segmentInDomain(mesh, start, finish), "2x2 棋盘格对角直连不应通过 segmentInDomain");
        require(ShortestPath.find(mesh, start, finish).isEmpty(), "2x2 棋盘格对角寻路必须返回空路径");
        require(!PathSafety.hasClearance(mesh, List.of(start, finish), 0), "零半径净空不应允许直穿棋盘格夹点");
        require(!PathSafety.hasClearance(mesh, List.of(start, pinch, finish), 0), "零半径净空不应允许经夹点两段折返穿越");
    }

    /** 用例 2：3x3 深水围困孤岛逃逸必须被拦截，与 WaterNavigation 保持一致。 */
    private static void verifyDeepWaterIslandEscapeBlocked() {
        List<Cell> cells = new ArrayList<>();
        for (int x = 0; x < 3; x++) {
            for (int y = 0; y < 3; y++) {
                boolean walkable = (x == 1 && y == 1) || (x != 1 && y != 1);
                cells.add(new Cell(new Tile(point(x, y), point(x + 1, y + 1)), walkable ? DRY : DEEP_WATER));
            }
        }
        TerrainNavigation terrain = TerrainNavigation.fromCells(cells);
        NavigationMesh walkableMesh = terrain.mesh().keepFaces(triangle -> {
            Point2 c = triangle.centroid();
            int gx = (int) Math.floor(c.x());
            int gy = (int) Math.floor(c.y());
            return (gx == 1 && gy == 1) || (gx != 1 && gy != 1);
        });
        Point2 island = point(1.5, 1.5);
        Point2 corner = point(0.5, 0.5);
        require(!PathSafety.segmentInDomain(walkableMesh, island, corner), "3x3 深水孤岛对角逃逸必须被拒绝");
        require(ShortestPath.find(walkableMesh, island, corner).isEmpty(), "3x3 深水孤岛 ShortestPath 必须返回空路径");
        Policy policy = new Policy(4.0, 1.0, 0.5, 0.0);
        List<WaterNavigation.Route> waterRoutes = WaterNavigation.paretoWithSurfaces(
            terrain.mesh(), island, corner, policy, triangle -> {
                Point2 c = triangle.centroid();
                int gx = (int) Math.floor(c.x());
                int gy = (int) Math.floor(c.y());
                return ((gx == 1 && gy == 1) || (gx != 1 && gy != 1)) ? DRY : DEEP_WATER;
            });
        require(waterRoutes.isEmpty(), "WaterNavigation 对 3x3 深水孤岛应返回空路径");
    }

    /** 用例 3：非共线夹点挤出 (0.2, 0.8) -> (1.8, 1.2) 经过 (1, 1) 必须被拦截。 */
    private static void verifyNonCollinearPinchPointSqueezeBlocked() {
        NavigationMesh mesh = checkerboardMesh();
        Point2 start = point(0.2, 0.8);
        Point2 finish = point(1.8, 1.2);
        require(!PathSafety.segmentInDomain(mesh, start, finish), "非共线夹点挤出不应通过 segmentInDomain");
        require(ShortestPath.find(mesh, start, finish).isEmpty(), "非共线夹点挤出 ShortestPath 必须返回空路径");
    }

    /** 用例 4：ConstrainedDelaunay.build + keepFaces 构造的对角缝隙夹点必须被拦截。 */
    private static void verifyConstrainedDelaunayKeepFacesPinchBlocked() {
        List<Point2> exterior = List.of(point(0, 0), point(2, 0), point(2, 2), point(0, 2));
        Point2 center = point(1, 1);
        List<Edge> crossConstraints = List.of(
            new Edge(point(0, 1), center),
            new Edge(center, point(2, 1)),
            new Edge(point(1, 0), center),
            new Edge(center, point(1, 2)));
        NavigationMesh full = ConstrainedDelaunay.build(exterior, List.of(), crossConstraints);
        NavigationMesh pinched = full.keepFaces(triangle -> {
            Point2 c = triangle.centroid();
            return (c.x() < 1.0 && c.y() < 1.0) || (c.x() > 1.0 && c.y() > 1.0);
        });
        Point2 start = point(0.3, 0.3);
        Point2 finish = point(1.7, 1.7);
        require(!PathSafety.segmentInDomain(pinched, start, finish), "ConstrainedDelaunay + keepFaces 夹点必须返回 false");
        require(ShortestPath.find(pinched, start, finish).isEmpty(), "ConstrainedDelaunay + keepFaces 夹点寻路必须为空");
    }

    /** 用例 5：合法内部顶点全扇形穿越与合法洞口边界切线必须保持返回 true。 */
    private static void verifyLegitimateInteriorVertexFanAndBoundaryTangency() {
        List<Point2> exterior = List.of(point(0, 0), point(2, 0), point(2, 2), point(0, 2));
        Point2 center = point(1, 1);
        List<Edge> crossConstraints = List.of(
            new Edge(point(0, 1), center),
            new Edge(center, point(2, 1)),
            new Edge(point(1, 0), center),
            new Edge(center, point(1, 2)));
        NavigationMesh fullFan = ConstrainedDelaunay.build(exterior, List.of(), crossConstraints);
        require(PathSafety.segmentInDomain(fullFan, point(0.2, 0.2), point(1.8, 1.8)),
            "合法内部顶点全扇形对角穿越必须返回 true");
        require(PathSafety.segmentInDomain(fullFan, point(0.2, 0.8), point(1.8, 1.2)),
            "合法内部顶点全扇形非共线穿越必须返回 true");
        require(ShortestPath.find(fullFan, point(0.2, 0.2), point(1.8, 1.8)).size() == 2,
            "合法内部顶点全扇形应允许直线直达");

        NavigationMesh holeMesh = ConstrainedDelaunay.build(
            List.of(point(0, 0), point(10, 0), point(10, 10), point(0, 10)),
            List.of(List.of(point(2, 4), point(8, 4), point(8, 6), point(2, 6))),
            List.of());
        require(PathSafety.segmentInDomain(holeMesh, point(1, 6), point(9, 6)),
            "沿洞口顶边及凹角切线移动必须返回 true");
        List<Point2> detour = ShortestPath.find(holeMesh, point(1, 5), point(9, 5));
        require(!detour.isEmpty() && PathSafety.hasClearance(holeMesh, detour, 0),
            "绕过矩形障碍的标准切边最短路必须有效");
    }

    /** 用例 6：存在外部绕行走廊时，夹点直连仍应拒绝且 ShortestPath 必须走合法绕行走廊。 */
    private static void verifyDetourAvoidsPinchPoint() {
        List<Cell> cells = List.of(
            new Cell(new Tile(point(0, 0), point(1, 1)), DRY),
            new Cell(new Tile(point(0, -1), point(1, 0)), DRY),
            new Cell(new Tile(point(1, -1), point(2, 0)), DRY),
            new Cell(new Tile(point(2, -1), point(3, 0)), DRY),
            new Cell(new Tile(point(2, 0), point(3, 1)), DRY),
            new Cell(new Tile(point(2, 1), point(3, 2)), DRY),
            new Cell(new Tile(point(1, 1), point(2, 2)), DRY));
        NavigationMesh mesh = TerrainNavigation.fromCells(cells).mesh();
        Point2 start = point(0.5, 0.5);
        Point2 finish = point(1.5, 1.5);
        require(!PathSafety.segmentInDomain(mesh, start, finish), "有外部走廊时夹点直连仍必须返回 false");
        List<Point2> path = ShortestPath.find(mesh, start, finish);
        require(path.size() > 2, "有外部走廊时 ShortestPath 必须绕行而非直穿夹点");
        require(!path.contains(point(1, 1)), "绕行路径不得借夹点顶点偷渡");
        require(PathSafety.hasClearance(mesh, path, 0), "合法绕行路径必须通过零半径净空校验");
    }

    /** 用例 7：2x2 棋盘格左下格贴夹点进入、离开与原地停驻必须全部放行。 */
    private static void verifyPinchPointEndpointsAllowedInSameSector() {
        NavigationMesh mesh = checkerboardMesh();
        Point2 insideSw = point(0.2, 0.2);
        Point2 pinch = point(1.0, 1.0);

        require(PathSafety.segmentInDomain(mesh, insideSw, pinch), "左下格贴夹点进入应通过 segmentInDomain");
        require(PathSafety.segmentInDomain(mesh, pinch, insideSw), "从夹点离开进入左下格应通过 segmentInDomain");
        require(PathSafety.segmentInDomain(mesh, pinch, pinch), "夹点原地停驻应通过 segmentInDomain");

        require(PathSafety.hasClearance(mesh, List.of(insideSw, pinch), 0), "左下格贴夹点进入应通过 hasClearance");
        require(PathSafety.hasClearance(mesh, List.of(pinch, insideSw), 0), "从夹点离开进入左下格应通过 hasClearance");
        require(PathSafety.hasClearance(mesh, List.of(pinch, pinch), 0), "夹点原地停驻应通过 hasClearance");

        require(ShortestPath.find(mesh, insideSw, pinch).equals(List.of(insideSw, pinch)),
            "左下格贴夹点进入 ShortestPath 应返回 2 点路径");
        require(ShortestPath.find(mesh, pinch, insideSw).equals(List.of(pinch, insideSw)),
            "从夹点离开进入左下格 ShortestPath 应返回 2 点路径");
        require(ShortestPath.find(mesh, pinch, pinch).equals(List.of(pinch)),
            "夹点原地停驻 ShortestPath 应返回 1 点路径");
    }

    /** 用例 8：同扇区经夹点折返必须放行，跨扇区两段及停驻后再跨扇区偷渡必须继续拦截。 */
    private static void verifySameSectorBounceAllowedAndCrossSectorBlocked() {
        NavigationMesh mesh = checkerboardMesh();
        Point2 swA = point(0.2, 0.2);
        Point2 swB = point(0.8, 0.2);
        Point2 pinch = point(1.0, 1.0);
        Point2 ne = point(1.8, 1.8);

        require(PathSafety.hasClearance(mesh, List.of(swA, pinch, swB), 0),
            "同扇区经夹点折返应通过 hasClearance");
        require(!PathSafety.hasClearance(mesh, List.of(swA, pinch, ne), 0),
            "跨扇区经夹点两段折线偷渡必须被 hasClearance 拒绝");
        require(!PathSafety.hasClearance(mesh, List.of(pinch, swA, pinch, ne), 0),
            "夹点起点进入左下格后再经夹点跨扇区偷渡必须被 hasClearance 拒绝");
        require(!PathSafety.hasClearance(mesh, List.of(swA, pinch, pinch, ne), 0),
            "进入夹点原地停驻后再跨扇区偷渡必须被 hasClearance 拒绝");
    }

    /** 用例 9：从夹点出发绕过洞口到达同扇区非直视终点的 ShortestPath 必须可达且通过净空校验。 */
    private static void verifyPinchPointStartDetoursAroundHoleInSameSector() {
        List<Point2> exterior = List.of(point(0, 0), point(10, 0), point(10, 10), point(0, 10));
        List<Point2> hole = List.of(point(2, 2), point(4, 2), point(4, 4), point(2, 4));
        Point2 pinch = point(5, 5);
        List<Edge> crossConstraints = List.of(
            new Edge(point(0, 5), pinch),
            new Edge(pinch, point(10, 5)),
            new Edge(point(5, 0), pinch),
            new Edge(pinch, point(5, 10)));
        NavigationMesh full = ConstrainedDelaunay.build(exterior, List.of(hole), crossConstraints);
        NavigationMesh pinchedWithHole = full.keepFaces(triangle -> {
            Point2 c = triangle.centroid();
            return (c.x() < 5.0 && c.y() < 5.0) || (c.x() > 5.0 && c.y() > 5.0);
        });
        Point2 swHiddenTarget = point(1, 1);
        Point2 neTarget = point(8, 8);

        require(!PathSafety.segmentInDomain(pinchedWithHole, pinch, swHiddenTarget),
            "夹点到洞口对侧目标不应直线可见");
        List<Point2> detour = ShortestPath.find(pinchedWithHole, pinch, swHiddenTarget);
        require(detour.size() > 2, "从夹点出发绕过洞口到达同扇区非直视终点应返回多段绕行路径");
        require(detour.getFirst().equals(pinch) && detour.getLast().equals(swHiddenTarget),
            "绕行路径起终点必须与查询一致");
        require(PathSafety.hasClearance(pinchedWithHole, detour, 0),
            "夹点出发绕洞路径必须通过零半径净空校验");
        require(ShortestPath.find(pinchedWithHole, swHiddenTarget, neTarget).isEmpty(),
            "存在洞口的双扇区夹点仍不得允许跨扇区寻路");
    }

    private static NavigationMesh checkerboardMesh() {
        List<Cell> cells = List.of(
            new Cell(new Tile(point(0, 0), point(1, 1)), DRY),
            new Cell(new Tile(point(1, 1), point(2, 2)), DRY));
        return TerrainNavigation.fromCells(cells).mesh();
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
