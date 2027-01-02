// 【模块职责】验证 Bounds3 与 SahBvh 在极大坐标跨零相减溢出时的防穿墙回归。
// 【上游入口与下游输出】直接测试 Bounds3.entryTime、SahBvh.nearest、nearestLinear 与 visitCandidates。
// 【线程模型与不变量】单线程确定性断言；覆盖正反向单轴、多轴斜向、零速静止与常规坐标路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 Bounds3 或 SahBvh 后独立编译运行本类确认零漏检。

package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.List;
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
        Bounds3 wallPosX = new Bounds3(new Vec3(9e307, -1, -1), new Vec3(1e308, 1, 1));
        // PROBE 5 等价用例：远距 [0.9e308, 1e308] 盒，次正规正向速度下溢不可误判为 t=0 假命中
        Sweep probe5 = new Sweep(new Vec3(-9e307, 0, 0), new Vec3(Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertSubnormalMiss(wallPosX, probe5, "PROBE 5 次正规正向速度 X 轴远盒");

        Sweep slowPos = new Sweep(new Vec3(-1e308, 0, 0), new Vec3(Double.MIN_VALUE, 0, 0), Vec3.ZERO, 2.0);
        assertSubnormalMiss(wallPosX, slowPos, "次正规速度跨零未命中");

        // 负向次正规速度：朝向远盒与远离远盒均应返回 +Infinity
        Bounds3 wallNegX = new Bounds3(new Vec3(-1e308, -1, -1), new Vec3(-9e307, 1, 1));
        Sweep negToward = new Sweep(new Vec3(9e307, 0, 0), new Vec3(-Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertSubnormalMiss(wallNegX, negToward, "次正规负向速度朝向 X 轴负向远盒");

        Sweep negAway = new Sweep(new Vec3(-9e307, 0, 0), new Vec3(-Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertSubnormalMiss(wallPosX, negAway, "次正规负向速度远离 X 轴正向远盒");

        Sweep posAway = new Sweep(new Vec3(9e307, 0, 0), new Vec3(Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertSubnormalMiss(wallNegX, posAway, "次正规正向速度远离 X 轴负向远盒");

        testSubnormalSpeedYAndZAxes();
        testSubnormalSpeedTouchingAndInside();
    }

    private static void testSubnormalSpeedYAndZAxes() {
        Bounds3 wallPosY = new Bounds3(new Vec3(-1, 9e307, -1), new Vec3(1, 1e308, 1));
        Sweep posY = new Sweep(new Vec3(0, -9e307, 0), new Vec3(0, Double.MIN_VALUE, 0), Vec3.ZERO, 1.0);
        assertSubnormalMiss(wallPosY, posY, "次正规正向速度 Y 轴远盒");

        Bounds3 wallNegY = new Bounds3(new Vec3(-1, -1e308, -1), new Vec3(1, -9e307, 1));
        Sweep negY = new Sweep(new Vec3(0, 9e307, 0), new Vec3(0, -Double.MIN_VALUE, 0), Vec3.ZERO, 1.0);
        assertSubnormalMiss(wallNegY, negY, "次正规负向速度 Y 轴远盒");

        Bounds3 wallPosZ = new Bounds3(new Vec3(-1, -1, 9e307), new Vec3(1, 1, 1e308));
        Sweep posZ = new Sweep(new Vec3(0, 0, -9e307), new Vec3(0, 0, Double.MIN_VALUE), Vec3.ZERO, 1.0);
        assertSubnormalMiss(wallPosZ, posZ, "次正规正向速度 Z 轴远盒");

        Bounds3 wallNegZ = new Bounds3(new Vec3(-1, -1, -1e308), new Vec3(1, 1, -9e307));
        Sweep negZ = new Sweep(new Vec3(0, 0, 9e307), new Vec3(0, 0, -Double.MIN_VALUE), Vec3.ZERO, 1.0);
        assertSubnormalMiss(wallNegZ, negZ, "次正规负向速度 Z 轴远盒");
    }

    private static void testSubnormalSpeedTouchingAndInside() {
        // 起点恰好贴边（diff == 0.0）且另一端溢出，正负次正规速度均应返回 0.0
        Bounds3 wideBox = new Bounds3(new Vec3(-1e308, -1, -1), new Vec3(1e308, 1, 1));
        Sweep touchMin = new Sweep(new Vec3(-1e308, 0, 0), new Vec3(Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertHit(List.of(wideBox), touchMin, 0, 0.0, "次正规正向速度大盒左边界贴边");

        Sweep touchMax = new Sweep(new Vec3(1e308, 0, 0), new Vec3(-Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertHit(List.of(wideBox), touchMax, 0, 0.0, "次正规负向速度大盒右边界贴边");

        Sweep insideHuge = new Sweep(new Vec3(9e307, 0, 0), new Vec3(-Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertHit(List.of(wideBox), insideHuge, 0, 0.0, "次正规负向速度大盒内部起点");
    }

    private static void assertSubnormalMiss(Bounds3 box, Sweep sweep, String label) {
        double entry = box.entryTime(sweep, sweep.duration());
        if (entry != Double.POSITIVE_INFINITY) {
            throw new AssertionError(label + " Bounds3.entryTime 应返回 +Infinity，实际=" + entry);
        }
        assertMiss(List.of(box), sweep, label);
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
