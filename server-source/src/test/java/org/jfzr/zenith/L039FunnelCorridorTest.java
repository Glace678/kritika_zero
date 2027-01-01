// 【模块职责】对抗验证 Funnel.pull 强制执行简单三角走廊与非空契约。
// 【上游入口与下游输出】独立测试 main 构造自相邻、折返、绕洞闭环、空值与合法简单走廊并调用 Funnel.pull。
// 【线程模型与不变量】纯内存几何测试；无外部文件或全局状态副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 Funnel 门户或校验逻辑后运行本测试及 Phase10NavigationRegression。

package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.Funnel;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;
import org.jfzr.physics.navigation.TerrainNavigation;
import org.jfzr.physics.navigation.TerrainNavigation.Cell;
import org.jfzr.physics.navigation.TerrainNavigation.Tile;
import org.jfzr.physics.navigation.WaterNavigation;
import org.jfzr.physics.navigation.WaterNavigation.Route;
import org.jfzr.physics.navigation.WaterNavigation.Surface;

public final class L039FunnelCorridorTest {
    private L039FunnelCorridorTest() {
    }

    public static void main(String[] args) {
        rejectSelfAdjacentCorridor();
        rejectBacktrackingCorridor();
        rejectHoleCycleCorridor();
        rejectNullAndExistingInvalidCorridors();
        verifySingleTriangleCorridor();
        verifySimpleMultiSegmentAndDoglegCorridors();
        verifyWaterNavigationSimpleCorridorMatrix();
        System.out.println("L039FunnelCorridorTest PASS");
    }

    private static void rejectSelfAdjacentCorridor() {
        Triangle t0 = new Triangle(point(0, 0), point(6, 0), point(3, 6));
        Triangle t0Rotated = new Triangle(point(6, 0), point(3, 6), point(0, 0));
        Point2 start = point(1, 1);
        Point2 goal = point(5, 1);
        reject(() -> Funnel.pull(List.of(t0, t0), start, goal),
            "Self-adjacent corridor [T0, T0] must be rejected");
        reject(() -> Funnel.pull(List.of(t0, t0Rotated), start, goal),
            "Self-adjacent corridor with rotated vertices must be rejected");
    }

    private static void rejectBacktrackingCorridor() {
        Triangle t0 = new Triangle(point(0, 0), point(4, 0), point(2, 4));
        Triangle t1 = new Triangle(point(4, 0), point(6, 4), point(2, 4));
        Point2 start = point(1, 1);
        Point2 goal = point(3, 1);
        reject(() -> Funnel.pull(List.of(t0, t1, t0), start, goal),
            "Backtracking corridor [T0, T1, T0] must be rejected");
    }

    private static void rejectHoleCycleCorridor() {
        List<Point2> outer = rectangle(0, 0, 10, 10);
        List<Point2> hole = rectangle(3, 3, 7, 7);
        NavigationMesh mesh = ConstrainedDelaunay.build(outer, List.of(hole), List.of());
        List<Triangle> cycle = buildHoleCycle(mesh);
        require(cycle.size() == 9, "Expected closed hole cycle of length 9, got " + cycle.size());
        require(cycle.getFirst().equals(cycle.getLast()), "Cycle must start and end on the same triangle");
        Point2 start = cycle.getFirst().centroid();
        Point2 goal = cycle.getLast().centroid();
        reject(() -> Funnel.pull(cycle, start, goal),
            "Closed hole cycle corridor (cycleLen=9) must be rejected");
    }

    private static List<Triangle> buildHoleCycle(NavigationMesh mesh) {
        Triangle start = mesh.triangles().getFirst();
        List<Triangle> cycle = new ArrayList<>();
        cycle.add(start);
        Triangle previous = null;
        Triangle current = start;
        for (int step = 0; step < mesh.triangles().size(); step++) {
            Triangle next = nextNeighbor(mesh, current, previous);
            cycle.add(next);
            if (next.equals(start)) {
                return cycle;
            }
            previous = current;
            current = next;
        }
        throw new AssertionError("Failed to close triangle cycle around hole");
    }

    private static Triangle nextNeighbor(NavigationMesh mesh, Triangle current, Triangle previous) {
        for (Edge edge : current.edges()) {
            List<Triangle> faces = mesh.adjacency().get(edge);
            if (faces == null || faces.size() != 2) {
                continue;
            }
            Triangle candidate = faces.getFirst().equals(current) ? faces.getLast() : faces.getFirst();
            if (!candidate.equals(previous)) {
                return candidate;
            }
        }
        throw new AssertionError("Hole ring face has no next neighbor");
    }

    private static void rejectNullAndExistingInvalidCorridors() {
        Triangle t0 = new Triangle(point(0, 0), point(4, 0), point(2, 4));
        Triangle t1 = new Triangle(point(4, 0), point(6, 4), point(2, 4));
        Triangle t2 = new Triangle(point(10, 0), point(14, 0), point(12, 4));
        Point2 start = point(1, 1);
        Point2 goal = point(12, 1);

        reject(() -> Funnel.pull(null, start, goal), "Null corridor must be rejected");
        reject(() -> Funnel.pull(List.of(t0), null, point(2, 1)), "Null start must be rejected");
        reject(() -> Funnel.pull(List.of(t0), start, null), "Null finish must be rejected");
        reject(() -> Funnel.pull(Arrays.asList(null, t0), start, point(2, 1)),
            "Corridor with leading null must be rejected");
        reject(() -> Funnel.pull(Arrays.asList(t0, null, t1), start, point(4, 2)),
            "Corridor with middle null must be rejected");
        reject(() -> Funnel.pull(Arrays.asList(t0, null), start, point(2, 1)),
            "Corridor with trailing null must be rejected");

        reject(() -> Funnel.pull(List.of(), start, goal), "Empty corridor must be rejected");
        reject(() -> Funnel.pull(List.of(t0), point(-1, -1), point(2, 1)),
            "Start outside first triangle must be rejected");
        reject(() -> Funnel.pull(List.of(t0), start, point(10, 10)),
            "Goal outside last triangle must be rejected");
        reject(() -> Funnel.pull(List.of(t0, t2), start, goal),
            "Non-adjacent corridor faces must be rejected");
    }

    private static void verifySingleTriangleCorridor() {
        Triangle t0 = new Triangle(point(0, 0), point(6, 0), point(3, 6));
        Point2 start = point(1, 1);
        Point2 goal = point(5, 1);
        List<Point2> direct = Funnel.pull(List.of(t0), start, goal);
        require(direct.equals(List.of(start, goal)), "Single triangle corridor must return [start, goal]: " + direct);
        List<Point2> degenerate = Funnel.pull(List.of(t0), start, start);
        require(degenerate.equals(List.of(start)), "Identical endpoints must return [start]: " + degenerate);
    }

    private static void verifySimpleMultiSegmentAndDoglegCorridors() {
        Triangle t0 = new Triangle(point(0, 0), point(4, 0), point(2, 4));
        Triangle t1 = new Triangle(point(4, 0), point(6, 4), point(2, 4));
        Triangle t2 = new Triangle(point(4, 0), point(8, 0), point(6, 4));
        Point2 start = point(1, 1);
        Point2 goal = point(7, 1);
        List<Point2> straight = Funnel.pull(List.of(t0, t1, t2), start, goal);
        require(straight.equals(List.of(start, goal)),
            "Straight simple 3-triangle corridor must pull directly: " + straight);

        List<Point2> doglegOuter = List.of(
            point(0, 0), point(6, 0), point(6, 2), point(2, 2), point(2, 6), point(0, 6));
        NavigationMesh doglegMesh = ConstrainedDelaunay.build(doglegOuter, List.of(), List.of());
        Point2 doglegStart = point(5, 1);
        Point2 doglegGoal = point(1, 5);
        WaterNavigation.Route route = WaterNavigation.pareto(doglegMesh, doglegStart, doglegGoal,
            new WaterNavigation.Policy(1, 0, 0, 0), triangle -> 0).getFirst();
        List<Point2> pulled = Funnel.pull(route.corridor(), doglegStart, doglegGoal);
        require(pulled.equals(List.of(doglegStart, point(2, 2), doglegGoal)),
            "Dogleg corridor must turn at reflex corner (2, 2): " + pulled);
        require(PathSafety.hasClearance(doglegMesh, pulled, 0),
            "Pulled dogleg path must remain inside walkable domain");
    }

    private static void verifyWaterNavigationSimpleCorridorMatrix() {
        TerrainNavigation grid3x3 = buildWaterGrid(3, 4.0, (x, y) -> (x + y) % 2 == 1, 0.05);
        List<Point2> points3x3 = List.of(
            point(1, 1), point(11, 1), point(11, 11), point(1, 11), point(6, 6));
        int routes3x3 = verifyAllPairsSimpleCorridorAndFunnel(grid3x3, points3x3);
        require(routes3x3 >= 25, "3x3 涉水网格 25 组起终点应产出有效路线: " + routes3x3);

        TerrainNavigation grid4x4 = buildWaterGrid(4, 4.0, (x, y) -> x >= 1 && x <= 2 && y >= 1 && y <= 2, 0.1);
        List<Point2> points4x4 = List.of(
            point(2, 2), point(14, 2), point(14, 14), point(2, 14), point(8, 2));
        int routes4x4 = verifyAllPairsSimpleCorridorAndFunnel(grid4x4, points4x4);
        require(routes4x4 >= 25, "4x4 涉水网格 25 组起终点应产出有效路线: " + routes4x4);

        List<Route> tradeoff = grid4x4.route(point(2, 8), point(14, 8), 4.0, 2.0, 0.0);
        require(tradeoff.size() >= 2, "4x4 涉水网格干湿权衡应保留多条非支配路线: " + tradeoff.size());
        require(tradeoff.getFirst().wettedLength() > 0.0, "最快路线应涉水穿越");
        require(tradeoff.getLast().wettedLength() == 0.0, "干地绕行路线应保持可达");
        for (Route route : tradeoff) {
            verifyRouteCorridorAndFunnel(grid4x4.mesh(), route, point(2, 8), point(14, 8));
        }
    }

    private static TerrainNavigation buildWaterGrid(int size, double cellSize, java.util.function.BiPredicate<Integer, Integer> isWet,
                                                    double drag) {
        Surface dry = new Surface(0.0, 0.0, 2.0);
        Surface wet = new Surface(0.5, drag, 2.0);
        List<Cell> cells = new ArrayList<>(size * size);
        for (int x = 0; x < size; x++) {
            for (int y = 0; y < size; y++) {
                Tile tile = new Tile(point(x * cellSize, y * cellSize), point((x + 1) * cellSize, (y + 1) * cellSize));
                cells.add(new Cell(tile, isWet.test(x, y) ? wet : dry));
            }
        }
        return TerrainNavigation.fromCells(cells);
    }

    private static int verifyAllPairsSimpleCorridorAndFunnel(TerrainNavigation terrain, List<Point2> endpoints) {
        int routeCount = 0;
        for (Point2 start : endpoints) {
            for (Point2 finish : endpoints) {
                List<Route> routes = terrain.route(start, finish, 4.0, 2.0, 0.0);
                require(!routes.isEmpty(), "连通涉水网格起终点应至少返回一条路线: " + start + " -> " + finish);
                for (Route route : routes) {
                    verifyRouteCorridorAndFunnel(terrain.mesh(), route, start, finish);
                    routeCount++;
                }
            }
        }
        return routeCount;
    }

    private static void verifyRouteCorridorAndFunnel(NavigationMesh mesh, Route route, Point2 start, Point2 finish) {
        List<Triangle> corridor = route.corridor();
        require(!corridor.isEmpty(), "Route corridor must not be empty");
        Set<Triangle> unique = new HashSet<>(corridor);
        require(unique.size() == corridor.size(),
            "WaterNavigation 产出含重复三角形的走廊: corridor=" + corridor.size() + ", unique=" + unique.size());
        List<Point2> pulled = Funnel.pull(corridor, start, finish);
        require(PathSafety.hasClearance(mesh, pulled, 0.0),
            "Funnel.pull 产出的拉直路径必须保持在可行域内");
    }

    private static void reject(Runnable operation, String message) {
        try {
            operation.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static List<Point2> rectangle(double minX, double minY, double maxX, double maxY) {
        return List.of(point(minX, minY), point(maxX, minY), point(maxX, maxY), point(minX, maxY));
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
