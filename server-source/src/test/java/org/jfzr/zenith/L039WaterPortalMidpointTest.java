// 【模块职责】回归验证 WaterNavigation 内部门户中点在非二进坐标斜边上的并集接纳与域内线段守卫。
// 【上游入口与下游输出】直接调用 TerrainNavigation、BilinearWaterTile、ConstrainedDelaunay、WaterNavigation 与 PathSafety。
// 【线程模型与不变量】纯内存精确几何断言，确保合法正半径通路不误拒、凹角零半径不越界、窄通道不误放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后以 org.jfzr.zenith.L039WaterPortalMidpointTest 运行全部用例。

package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.List;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.navigation.BilinearWaterTile;
import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;
import org.jfzr.physics.navigation.WaterNavigation;
import org.jfzr.physics.navigation.WaterNavigation.Policy;
import org.jfzr.physics.navigation.WaterNavigation.Route;
import org.jfzr.physics.navigation.WaterNavigation.Surface;

/** WaterNavigation 非二进坐标内部门户中点采样与域内线段守卫回归测试。 */
public final class L039WaterPortalMidpointTest {
    private static final Surface DRY = new Surface(0.0, 0.0, 1.0);

    private L039WaterPortalMidpointTest() {
    }

    public static void main(String[] args) {
        verifySingleDecimalCellPositiveRadius();
        verifyBilinearSubdivideCorridorPositiveRadius(3);
        verifyBilinearSubdivideCorridorPositiveRadius(7);
        verifyConstrainedDelaunayDecimalRectangle();
        verifyConcaveObstacleZeroAndPositiveRadius();
        verifyNarrowCorridorRejected();
        System.out.println("L039WaterPortalMidpointTest passed: all 6 checks verified");
    }

    /** 场景 1：单 TerrainNavigation 格 [0.1,0.3]x[0.1,0.4] 在 radius=0.01 返回非空路径且通过净空认证。 */
    private static void verifySingleDecimalCellPositiveRadius() {
        TerrainNavigation nav = TerrainNavigation.fromCells(List.of(
            new Cell(new Tile(point(0.1, 0.1), point(0.3, 0.4)), DRY)));
        Point2 start = point(0.15, 0.35);
        Point2 finish = point(0.25, 0.15);
        double radius = 0.01;
        List<Route> routes = nav.route(start, finish, 4.0, 1.0, radius);
        require(!routes.isEmpty(), "单格 [0.1,0.3]x[0.1,0.4] 在 radius=0.01 应返回非空路径");
        verifyAllRoutesClear(nav.mesh(), routes, radius, "单格十进制坐标");
    }

    /** 场景 2：BilinearWaterTile.subdivide(3/7) 生成的单列通道在 radius=0.1 返回合法非空路径。 */
    private static void verifyBilinearSubdivideCorridorPositiveRadius(int divisions) {
        Zone zone = new Zone("water-corridor", List.of(
            new Vec(0.0, 0.1, 0.0),
            new Vec(10.0, 0.2, 0.0),
            new Vec(10.0, 0.3, 10.0),
            new Vec(0.0, 0.2, 10.0)), 0.5, 1.0, 0.5);
        List<Cell> allCells = new BilinearWaterTile(zone).subdivide(divisions);
        double columnMinX = allCells.get(1).tile().minimum().x();
        List<Cell> column = new ArrayList<>();
        for (Cell cell : allCells) {
            if (cell.tile().minimum().x() == columnMinX) {
                column.add(cell);
            }
        }
        require(column.size() == divisions, "单列通道应包含 " + divisions + " 个子格");
        TerrainNavigation nav = TerrainNavigation.fromCells(column);
        double midX = column.getFirst().tile().minimum().x() * 0.5
            + column.getFirst().tile().maximum().x() * 0.5;
        Point2 start = point(midX, 0.5);
        Point2 finish = point(midX, 9.5);
        double radius = 0.1;
        List<Route> routes = nav.route(start, finish, 4.0, 1.0, radius);
        require(!routes.isEmpty(), "BilinearWaterTile.subdivide(" + divisions + ") 单列通道在 radius=0.1 应返回非空路径");
        verifyAllRoutesClear(nav.mesh(), routes, radius, "subdivide(" + divisions + ")");
    }

    /** 场景 3：ConstrainedDelaunay 矩形 [0.1,3.3]x[0.1,1.4] 在 radius=0.05 返回合法路径。 */
    private static void verifyConstrainedDelaunayDecimalRectangle() {
        NavigationMesh mesh = ConstrainedDelaunay.build(
            List.of(point(0.1, 0.1), point(3.3, 0.1), point(3.3, 1.4), point(0.1, 1.4)),
            List.of(),
            List.of());
        double radius = 0.05;
        Policy policy = new Policy(4.0, 0.5, 1.0, radius);
        List<Route> nwToSe = WaterNavigation.pareto(mesh, point(0.3, 1.1), point(3.1, 0.3), policy, t -> 0.2);
        List<Route> swToNe = WaterNavigation.pareto(mesh, point(0.3, 0.3), point(3.1, 1.1), policy, t -> 0.2);
        require(!nwToSe.isEmpty(), "ConstrainedDelaunay 矩形 NW->SE 在 radius=0.05 应返回非空路径");
        require(!swToNe.isEmpty(), "ConstrainedDelaunay 矩形 SW->NE 在 radius=0.05 应返回非空路径");
        verifyAllRoutesClear(mesh, nwToSe, radius, "ConstrainedDelaunay NW->SE");
        verifyAllRoutesClear(mesh, swToNe, radius, "ConstrainedDelaunay SW->NE");
    }

    /** 场景 4：含凹角障碍的 ConstrainedDelaunay 网格在 radius=0 与 radius>0 下输出路径每段满足净空且不穿障碍。 */
    private static void verifyConcaveObstacleZeroAndPositiveRadius() {
        List<Point2> exterior = List.of(
            point(0.1, 0.1), point(10.3, 0.1), point(10.3, 6.7), point(0.1, 6.7));
        List<Point2> obstacle = List.of(
            point(3.1, 1.7), point(7.3, 1.7), point(7.3, 4.9), point(5.7, 4.9),
            point(5.7, 2.9), point(4.3, 2.9), point(4.3, 4.9), point(3.1, 4.9));
        NavigationMesh mesh = ConstrainedDelaunay.build(exterior, List.of(obstacle), List.of());
        Point2 start = point(1.1, 3.3);
        Point2 finish = point(9.1, 3.3);

        Policy zeroPolicy = new Policy(4.0, 0.5, 1.0, 0.0);
        List<Route> zeroRoutes = WaterNavigation.pareto(mesh, start, finish, zeroPolicy, t -> 0.1);
        require(!zeroRoutes.isEmpty(), "含凹角障碍网格在 radius=0 应返回非空路径");
        verifyAllRoutesClear(mesh, zeroRoutes, 0.0, "凹角障碍 radius=0");

        double positiveRadius = 0.2;
        Policy posPolicy = new Policy(4.0, 0.5, 1.0, positiveRadius);
        List<Route> posRoutes = WaterNavigation.pareto(mesh, start, finish, posPolicy, t -> 0.1);
        require(!posRoutes.isEmpty(), "含凹角障碍网格在 radius=0.2 应返回非空路径");
        verifyAllRoutesClear(mesh, posRoutes, positiveRadius, "凹角障碍 radius=0.2");
    }

    /** 场景 5：通道宽度小于 2*radius 时仍正确返回空列表不误放行。 */
    private static void verifyNarrowCorridorRejected() {
        TerrainNavigation narrowCell = TerrainNavigation.fromCells(List.of(
            new Cell(new Tile(point(0.1, 0.1), point(0.3, 1.4)), DRY)));
        List<Route> directRejected = narrowCell.route(point(0.2, 0.3), point(0.2, 1.2), 4.0, 1.0, 0.11);
        require(directRejected.isEmpty(), "宽 0.2 的通道在 radius=0.11 (2r=0.22) 下必须返回空列表");

        // 两端宽敞但中间瓶颈宽 0.2 的哑铃形通道，确保拦截发生在门户转移而非起终点检查
        List<Point2> dumbbell = List.of(
            point(0.1, 0.1), point(1.1, 0.1), point(1.1, 0.5),
            point(1.9, 0.5), point(1.9, 0.1), point(2.9, 0.1),
            point(2.9, 1.1), point(1.9, 1.1), point(1.9, 0.7),
            point(1.1, 0.7), point(1.1, 1.1), point(0.1, 1.1));
        NavigationMesh bottleneckMesh = ConstrainedDelaunay.build(dumbbell, List.of(), List.of());
        Policy policy = new Policy(4.0, 0.0, 1.0, 0.12);
        List<Route> bottleneckRoutes = WaterNavigation.pareto(
            bottleneckMesh, point(0.6, 0.6), point(2.4, 0.6), policy, t -> 0.0);
        require(bottleneckRoutes.isEmpty(), "瓶颈宽 0.2 的哑铃通道在 radius=0.12 (2r=0.24) 下必须返回空列表");
    }

    private static void verifyAllRoutesClear(NavigationMesh mesh, List<Route> routes, double radius, String label) {
        for (Route route : routes) {
            List<Point2> path = route.path();
            require(path.size() >= 2, label + " 路径至少包含起终点");
            require(PathSafety.hasClearance(mesh, path, radius), label + " 路径未通过 PathSafety.hasClearance");
            for (int index = 1; index < path.size(); index++) {
                require(PathSafety.segmentInDomain(mesh, path.get(index - 1), path.get(index)),
                    label + " 第 " + index + " 段未通过 PathSafety.segmentInDomain");
            }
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
