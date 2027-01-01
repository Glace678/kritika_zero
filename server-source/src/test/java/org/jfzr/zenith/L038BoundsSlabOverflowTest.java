// 【模块职责】验证 Bounds3 与 SahBvh 在极大坐标跨零相减溢出时的防穿墙回归。
// 【上游入口与下游输出】直接测试 Bounds3.entryTime、SahBvh.nearest、nearestLinear 与 visitCandidates。
// 【线程模型与不变量】单线程确定性断言；覆盖正反向单轴、多轴斜向、零速静止与常规坐标路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 Bounds3 或 SahBvh 后独立编译运行本类确认零漏检。

package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.Vec3;

/** 确定性回归测试：覆盖正负 1e308 跨零扫掠溢出防穿墙及常规坐标等价性。 */
public final class L038BoundsSlabOverflowTest {
    private static final double EPS = 1e-12;

    private L038BoundsSlabOverflowTest() {}

    public static void main(String[] args) {
        testPositiveSingleAxisCrossZero();
        testNegativeSingleAxisCrossZero();
        testYAndZSingleAxisCrossZero();
        testMultiAxisDiagonalCrossZero();
        testExtremeMaxValueAndHalfExtent();
        testStationaryZeroVelocityCases();
        testSubnormalSpeedWithOverflow();
        testRegularCoordinatesAndParity();
        testServerPhysicsWorld16ObstacleDiagonalXzParity();
        System.out.println("L038BoundsSlabOverflowTest passed");
    }

    private static void testPositiveSingleAxisCrossZero() {
        Bounds3 wall = new Bounds3(new Vec3(9e307, -1, -1), new Vec3(1e308, 1, 1));
        Sweep sweep = new Sweep(new Vec3(-1e308, 0, 0), new Vec3(1.5e308, 0, 0), Vec3.ZERO, 2.0);
        double expected = 19.0 / 15.0; // (9e307 - (-1e308)) / 1.5e308 = 1.2666666666666666
        assertHit(List.of(wall), sweep, 0, expected, "正向 X 轴跨零 1e308 扫掠");
    }

    private static void testNegativeSingleAxisCrossZero() {
        Bounds3 wall = new Bounds3(new Vec3(-1e308, -1, -1), new Vec3(-9e307, 1, 1));
        Sweep sweep = new Sweep(new Vec3(1e308, 0, 0), new Vec3(-1.5e308, 0, 0), Vec3.ZERO, 2.0);
        double expected = 19.0 / 15.0;
        assertHit(List.of(wall), sweep, 0, expected, "反向 X 轴跨零 1e308 扫掠");
    }

    private static void testYAndZSingleAxisCrossZero() {
        Bounds3 wallY = new Bounds3(new Vec3(-1, 9e307, -1), new Vec3(1, 1e308, 1));
        Sweep sweepY = new Sweep(new Vec3(0, -1e308, 0), new Vec3(0, 1.5e308, 0), Vec3.ZERO, 2.0);
        assertHit(List.of(wallY), sweepY, 0, 19.0 / 15.0, "正向 Y 轴跨零 1e308 扫掠");

        Bounds3 wallZ = new Bounds3(new Vec3(-1, -1, -1e308), new Vec3(1, 1, -9e307));
        Sweep sweepZ = new Sweep(new Vec3(0, 0, 1e308), new Vec3(0, 0, -1.5e308), Vec3.ZERO, 2.0);
        assertHit(List.of(wallZ), sweepZ, 0, 19.0 / 15.0, "反向 Z 轴跨零 1e308 扫掠");
    }

    private static void testMultiAxisDiagonalCrossZero() {
        Bounds3 target = new Bounds3(
                new Vec3(9e307, 9e307, 9e307),
                new Vec3(1e308, 1e308, 1e308));
        Bounds3 distractor = new Bounds3(
                new Vec3(-5e307, -5e307, -5e307),
                new Vec3(-4e307, -4e307, -4e307));
        // 含多个图元以同时触发 SahBvh 内部节点与叶子节点的 multi-axis 路径
        List<Bounds3> scene = List.of(
                new Bounds3(new Vec3(9e307, -1e308, -1e308), new Vec3(1e308, -9e307, -9e307)),
                target,
                distractor,
                new Bounds3(new Vec3(-1e308, 9e307, -1e308), new Vec3(-9e307, 1e308, -9e307)),
                new Bounds3(new Vec3(-1e308, -1e308, 9e307), new Vec3(-9e307, -9e307, 1e308)));
        Sweep forward = new Sweep(
                new Vec3(-1e308, -1e308, -1e308),
                new Vec3(1.5e308, 1.5e308, 1.5e308),
                Vec3.ZERO,
                2.0);
        // distractor 在 t = (-5e307 - (-1e308)) / 1.5e308 = 1/3 处更先命中
        assertHit(scene, forward, 2, 1.0 / 3.0, "三轴斜向跨零先命中近处目标");

        // 仅含远端 target 的场景验证斜向必中 target 且 t ≈ 1.2667
        assertHit(List.of(target), forward, 0, 19.0 / 15.0, "三轴斜向跨零 1e308 扫掠");

        // 反向斜向扫掠
        Bounds3 negTarget = new Bounds3(
                new Vec3(-1e308, -1e308, -1e308),
                new Vec3(-9e307, -9e307, -9e307));
        Sweep backward = new Sweep(
                new Vec3(1e308, 1e308, 1e308),
                new Vec3(-1.5e308, -1.5e308, -1.5e308),
                Vec3.ZERO,
                2.0);
        assertHit(List.of(negTarget), backward, 0, 19.0 / 15.0, "三轴反向斜向跨零 1e308 扫掠");
    }

    private static void testExtremeMaxValueAndHalfExtent() {
        Bounds3 maxBox = new Bounds3(
                new Vec3(Double.MAX_VALUE, -1, -1),
                new Vec3(Double.MAX_VALUE, 1, 1));
        Sweep maxSweep = new Sweep(
                new Vec3(-Double.MAX_VALUE, 0, 0),
                new Vec3(Double.MAX_VALUE, 0, 0),
                Vec3.ZERO,
                3.0);
        assertHit(List.of(maxBox), maxSweep, 0, 2.0, "Double.MAX_VALUE 跨零扫掠");

        // 三个操作数同时接近 MAX_VALUE：验证 0.25 缩放不二次溢出
        Bounds3 wideBox = new Bounds3(
                new Vec3(Double.MAX_VALUE, -1, -1),
                new Vec3(Double.MAX_VALUE, 1, 1));
        Sweep wideSweep = new Sweep(
                new Vec3(-Double.MAX_VALUE, 0, 0),
                new Vec3(Double.MAX_VALUE, 0, 0),
                new Vec3(Double.MAX_VALUE, 0, 0),
                2.0);
        assertHit(List.of(wideBox), wideSweep, 0, 1.0, "含极大 halfExtent 的 Double.MAX_VALUE 扫掠");
    }

    private static void testStationaryZeroVelocityCases() {
        Bounds3 wall = new Bounds3(new Vec3(9e307, -1, -1), new Vec3(1e308, 1, 1));
        // 静止分离（跨零溢出）
        Sweep separated = new Sweep(new Vec3(-1e308, 0, 0), Vec3.ZERO, Vec3.ZERO, 2.0);
        assertMiss(List.of(wall), separated, "零速度跨零静止分离");

        // 静止包含（起点落于盒内）
        Sweep inside = new Sweep(new Vec3(9.5e307, 0, 0), Vec3.ZERO, Vec3.ZERO, 2.0);
        assertHit(List.of(wall), inside, 0, 0.0, "零速度极大坐标静止包含");

        // 静止边界切触
        Sweep touching = new Sweep(new Vec3(9e307, 1, -1), Vec3.ZERO, Vec3.ZERO, 2.0);
        assertHit(List.of(wall), touching, 0, 0.0, "零速度极大坐标边界切触");

        // 单轴移动但静止轴跨零分离
        Sweep statAxisMiss = new Sweep(new Vec3(-1e308, 0, 0), new Vec3(0, 1.0, 0), Vec3.ZERO, 2.0);
        assertMiss(List.of(wall), statAxisMiss, "静止轴跨零分离");
    }

    private static void testSubnormalSpeedWithOverflow() {
        Bounds3 wall = new Bounds3(new Vec3(9e307, -1, -1), new Vec3(1e308, 1, 1));
        // 次正规速度下 scaledSpeed 下溢为 0.0，必须返回 +Infinity 而非 NaN
        Sweep slowPos = new Sweep(new Vec3(-1e308, 0, 0), new Vec3(Double.MIN_VALUE, 0, 0), Vec3.ZERO, 2.0);
        double entry = wall.entryTime(slowPos, 2.0);
        if (Double.isNaN(entry) || !Double.isInfinite(entry)) {
            throw new AssertionError("次正规正向速度跨零应返回 +Infinity，实际=" + entry);
        }
        assertMiss(List.of(wall), slowPos, "次正规速度跨零未命中");

        // 多轴次正规速度跨零（XZ / XYZ）同样不得下溢为 0 误命中
        Sweep slowDiagXz = new Sweep(
                new Vec3(-1e308, 0, -1e308),
                new Vec3(Double.MIN_VALUE, 0, Double.MIN_VALUE),
                Vec3.ZERO,
                2.0);
        double diagEntry = wall.entryTime(slowDiagXz, 2.0);
        if (diagEntry != Double.POSITIVE_INFINITY) {
            throw new AssertionError("次正规 XZ 多轴速度跨零应返回 +Infinity，实际=" + diagEntry);
        }
        assertMiss(List.of(wall), slowDiagXz, "次正规 XZ 多轴速度跨零未命中");
    }

    private static void testServerPhysicsWorld16ObstacleDiagonalXzParity() {
        int wallId = 100;
        SweptColliderCCD.Box targetWall = new SweptColliderCCD.Box(
                wallId, new Vec(2.0, 0.0, -5.0), new Vec(3.0, 3.0, 5.0));
        List<SweptColliderCCD.Box> scalarBoxes = buildRoomObstacles(targetWall, 14);
        List<SweptColliderCCD.Box> bvhBoxes = buildRoomObstacles(targetWall, 15);
        ServerPhysicsWorld scalarWorld = new ServerPhysicsWorld(true, scalarBoxes, List.of(), false, e -> {});
        ServerPhysicsWorld bvhWorld = new ServerPhysicsWorld(true, bvhBoxes, List.of(), false, e -> {});
        Vec start = new Vec(0.0, 1.0, 0.0);
        Vec end = new Vec(5.0, 1.0, 5.0);
        if (!scalarWorld.blocked(start, end) || !bvhWorld.blocked(start, end)) {
            throw new AssertionError("15/16 障碍物房间水平 XZ 斜向移动应被墙体阻挡");
        }
        scalarWorld.observe(1, "room", start, 1_000_000L);
        bvhWorld.observe(1, "room", start, 1_000_000L);
        ServerPhysicsWorld.Response scalarResp = scalarWorld.observe(1, "room", end, 2_000_000L);
        ServerPhysicsWorld.Response bvhResp = bvhWorld.observe(1, "room", end, 2_000_000L);
        if (scalarResp.hit() != wallId || bvhResp.hit() != wallId) {
            throw new AssertionError("16 障碍物房间水平 XZ 斜向命中不符: scalar=" + scalarResp + " bvh=" + bvhResp);
        }
        if (bvhResp.position().x() >= 2.0
                || Math.abs(bvhResp.position().x() - scalarResp.position().x()) > EPS
                || Math.abs(bvhResp.position().z() - scalarResp.position().z()) > EPS) {
            throw new AssertionError("16 障碍物房间水平 XZ 停位与标量路径不一致: scalar="
                    + scalarResp.position() + " bvh=" + bvhResp.position());
        }
    }

    private static List<SweptColliderCCD.Box> buildRoomObstacles(SweptColliderCCD.Box targetWall, int fillers) {
        List<SweptColliderCCD.Box> list = new ArrayList<>(fillers + 1);
        list.add(targetWall);
        for (int i = 0; i < fillers; i++) {
            double base = 20.0 + i * 3.0;
            list.add(new SweptColliderCCD.Box(200 + i, new Vec(base, 0.0, base), new Vec(base + 1.0, 2.0, base + 1.0)));
        }
        return list;
    }

    private static void testRegularCoordinatesAndParity() {
        List<Bounds3> boxes = List.of(
                new Bounds3(new Vec3(2, -1, -1), new Vec3(4, 1, 1)),
                new Bounds3(new Vec3(6, -1, -1), new Vec3(8, 1, 1)),
                new Bounds3(new Vec3(-5, 2, -1), new Vec3(-3, 4, 1)));
        Sweep hitSweep = new Sweep(new Vec3(0, 0, 0), new Vec3(2, 0, 0), new Vec3(0.5, 0.5, 0.5), 5.0);
        assertHit(boxes, hitSweep, 0, 0.75, "常规坐标单轴命中");

        Sweep diagSweep = new Sweep(new Vec3(0, 0, 0), new Vec3(1, 0.1, 0.05), new Vec3(0.2, 0.2, 0.2), 10.0);
        assertHit(boxes, diagSweep, 0, 1.8, "常规坐标斜向命中");

        Sweep missSweep = new Sweep(new Vec3(0, 5, 0), new Vec3(2, 0, 0), new Vec3(0.2, 0.2, 0.2), 10.0);
        assertMiss(boxes, missSweep, "常规坐标未命中");
    }

    private static void assertHit(List<Bounds3> boxes, Sweep sweep, int expectedId, double expectedTime, String label) {
        double directEntry = boxes.get(expectedId).entryTime(sweep, sweep.duration());
        if (!Double.isFinite(directEntry) || Math.abs(directEntry - expectedTime) > EPS) {
            throw new AssertionError(label + " Bounds3.entryTime 不符: expected=" + expectedTime + " actual=" + directEntry);
        }
        SahBvh bvh = new SahBvh(boxes);
        SahBvh.Workspace workspace = bvh.workspace();
        SahBvh.Hit hit = bvh.nearest(sweep, workspace);
        SahBvh.Hit linear = bvh.nearestLinear(sweep);
        if (!hit.found() || hit.id() != expectedId || Math.abs(hit.time() - expectedTime) > EPS) {
            throw new AssertionError(label + " SahBvh.nearest 不符: " + hit + " expectedId=" + expectedId + " expectedTime=" + expectedTime);
        }
        if (hit.id() != linear.id()
                || Double.doubleToRawLongBits(hit.time()) != Double.doubleToRawLongBits(linear.time())) {
            throw new AssertionError(label + " nearest 与 nearestLinear 比特不一致: " + hit + " vs " + linear);
        }
        List<Integer> visited = new ArrayList<>();
        bvh.visitCandidates(sweep, workspace, visited::add);
        if (!visited.contains(expectedId)) {
            throw new AssertionError(label + " visitCandidates 漏检目标 id=" + expectedId + " visited=" + visited);
        }
    }

    private static void assertMiss(List<Bounds3> boxes, Sweep sweep, String label) {
        SahBvh bvh = new SahBvh(boxes);
        SahBvh.Workspace workspace = bvh.workspace();
        SahBvh.Hit hit = bvh.nearest(sweep, workspace);
        SahBvh.Hit linear = bvh.nearestLinear(sweep);
        if (hit.found() || linear.found()) {
            throw new AssertionError(label + " 不应命中: nearest=" + hit + " linear=" + linear);
        }
        List<Integer> visited = new ArrayList<>();
        bvh.visitCandidates(sweep, workspace, visited::add);
        if (!visited.isEmpty()) {
            throw new AssertionError(label + " visitCandidates 应为空，实际=" + visited);
        }
    }
}
