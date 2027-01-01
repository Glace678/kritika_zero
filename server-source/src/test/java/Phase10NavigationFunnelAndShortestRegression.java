import java.util.List;

import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.Funnel;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.ShortestPath;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;
import org.jfzr.physics.navigation.WaterNavigation;
import org.jfzr.physics.navigation.WaterNavigation.Surface;

/**
 * 回归验证 Funnel 拒绝连续重复面与 ShortestPath 显式抛出距离上溢异常。
 */
public final class Phase10NavigationFunnelAndShortestRegression {
    private Phase10NavigationFunnelAndShortestRegression() {
    }

    public static void main(String[] args) {
        verifyFunnelRejectsConsecutiveDuplicateFaces();
        verifyFunnelPreservesSingleAndValidCorridors();
        verifyShortestPathThrowsOnVisibleCostOverflow();
        verifyShortestPathReturnsEmptyForDisconnectedLargeScaleMesh();
        verifyShortestPathPreservesDirectVisibleFastPath();
        System.out.println("Funnel duplicate-face rejection and ShortestPath overflow checks passed");
    }

    private static void verifyFunnelRejectsConsecutiveDuplicateFaces() {
        Triangle face = new Triangle(point(0, 0), point(10, 0), point(0, 10));
        Triangle rotatedSameFace = new Triangle(point(10, 0), point(0, 10), point(0, 0));
        Point2 start = point(1, 1);
        Point2 finish = point(2, 2);

        rejectWithMessage(() -> Funnel.pull(List.of(face, face), start, finish),
            "Funnel corridor must be simple without repeated triangles");
        rejectWithMessage(() -> Funnel.pull(List.of(face, rotatedSameFace), start, finish),
            "Funnel corridor must be simple without repeated triangles");
    }

    private static void verifyFunnelPreservesSingleAndValidCorridors() {
        Triangle face = new Triangle(point(0, 0), point(10, 0), point(0, 10));
        Point2 start = point(1, 1);
        Point2 finish = point(2, 2);

        List<Point2> singlePath = Funnel.pull(List.of(face), start, finish);
        require(singlePath.equals(List.of(start, finish)), "单面走廊应保持直线路径: " + singlePath);

        List<Point2> coincidentPath = Funnel.pull(List.of(face), start, start);
        require(coincidentPath.equals(List.of(start)), "起终点重合的单面走廊应返回单点: " + coincidentPath);

        List<Point2> outer = List.of(point(0, 0), point(6, 0), point(6, 2), point(2, 2), point(2, 6), point(0, 6));
        NavigationMesh mesh = ConstrainedDelaunay.build(outer, List.of(), List.of());
        Point2 doglegStart = point(5, 1);
        Point2 doglegFinish = point(1, 5);
        WaterNavigation.Route route = WaterNavigation.pareto(mesh, doglegStart, doglegFinish,
            new WaterNavigation.Policy(1, 0, 0, 0), triangle -> 0).getFirst();
        List<Point2> pulled = Funnel.pull(route.corridor(), doglegStart, doglegFinish);
        require(pulled.equals(List.of(doglegStart, point(2, 2), doglegFinish)),
            "合法多面 L 形走廊应保持绕反射角拉直: " + pulled);
    }

    private static void verifyShortestPathThrowsOnVisibleCostOverflow() {
        double scale = 1.2e308;
        double arm = 0.2e308;
        List<Point2> lShape = List.of(
            point(0, 0),
            point(scale, 0),
            point(scale, arm),
            point(arm, arm),
            point(arm, scale),
            point(0, scale)
        );
        NavigationMesh mesh = ConstrainedDelaunay.build(lShape, List.of(), List.of());
        Point2 start = point(scale - 0.1e308, 0.1e308);
        Point2 finish = point(0.1e308, scale - 0.1e308);
        require(!PathSafety.segmentInDomain(mesh, start, finish), "L 形域起终点不应直接可见");

        rejectWithMessage(() -> ShortestPath.find(mesh, start, finish),
            "Route cost outside finite binary64 range");
    }

    private static void verifyShortestPathReturnsEmptyForDisconnectedLargeScaleMesh() {
        Surface dry = new Surface(0, 0, 0);
        TerrainNavigation terrain = TerrainNavigation.fromCells(List.of(
            new Cell(new Tile(point(-1.2e308, 0), point(-1.0e308, 0.2e308)), dry),
            new Cell(new Tile(point(1.0e308, 0), point(1.2e308, 0.2e308)), dry)
        ));
        Point2 start = point(-1.1e308, 0.1e308);
        Point2 finish = point(1.1e308, 0.1e308);
        List<Point2> path = ShortestPath.find(terrain.mesh(), start, finish);
        require(path.isEmpty(), "跨障碍不可达的大坐标网格应返回空路径而非抛异常: " + path);
    }

    private static void verifyShortestPathPreservesDirectVisibleFastPath() {
        NavigationMesh mesh = ConstrainedDelaunay.build(
            List.of(point(-1.2e308, 0), point(1.2e308, 0), point(1.2e308, 0.2e308), point(-1.2e308, 0.2e308)),
            List.of(), List.of());
        Point2 start = point(-1.1e308, 0.1e308);
        Point2 finish = point(1.1e308, 0.1e308);
        List<Point2> path = ShortestPath.find(mesh, start, finish);
        require(path.equals(List.of(start, finish)), "起终点直接可见的大坐标线段应保持快速路径: " + path);
    }

    private static void rejectWithMessage(Runnable operation, String expectedMessage) {
        try {
            operation.run();
        } catch (IllegalArgumentException expected) {
            require(expectedMessage.equals(expected.getMessage()),
                "异常信息不匹配: expected=" + expectedMessage + ", actual=" + expected.getMessage());
            return;
        }
        throw new AssertionError("预期抛出 IllegalArgumentException: " + expectedMessage);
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
