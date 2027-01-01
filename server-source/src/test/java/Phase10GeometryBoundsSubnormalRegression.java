// 【模块职责】验证 Bounds3.entryTime 在极大坐标与次正规速度组合下不因下溢触发假命中。
// 【上游入口与下游输出】直接覆盖 Bounds3.entryTime 的次正规速度远离/朝向、静止盒内外、正常大坐标命中及常规小坐标扫掠。
// 【线程模型与不变量】单线程确定性回归断言；不修改全局状态，零 NaN，闭合边界接触返回 0.0。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 Bounds3.entryTime 或 slabTime 后独立编译运行本类确认零回归。

import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.Vec3;

/** 确定性回归测试：覆盖次正规速度在极大坐标跨零溢出时的符号保留与防假命中。 */
public final class Phase10GeometryBoundsSubnormalRegression {
    private static final double EPS = 1e-12;

    private Phase10GeometryBoundsSubnormalRegression() {
    }

    public static void main(String[] args) {
        verifyProbe4SubnormalAwayAndToward();
        verifySubnormalYAndZAxes();
        verifySubnormalInsideAndBoundaryContact();
        verifyStationaryLargeCoordinateCases();
        verifyNormalLargeCoordinateHitControl();
        verifyRegularSmallCoordinateSweeps();
        System.out.println("Phase10GeometryBoundsSubnormalRegression passed");
    }

    private static void verifyProbe4SubnormalAwayAndToward() {
        Bounds3 negativeBox = new Bounds3(new Vec3(-1e308, -1, -1), new Vec3(-0.9e308, 1, 1));
        Sweep away = new Sweep(new Vec3(1e308, 0, 0), new Vec3(Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertInfinity(negativeBox.entryTime(away, 1.0), "PROBE-4 远离包围盒 (+Double.MIN_VALUE)");

        Sweep toward = new Sweep(new Vec3(1e308, 0, 0), new Vec3(-Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertInfinity(negativeBox.entryTime(toward, 1.0), "PROBE-4 朝向包围盒但 limit 内远未到达 (-Double.MIN_VALUE)");

        Bounds3 positiveBox = new Bounds3(new Vec3(0.9e308, -1, -1), new Vec3(1e308, 1, 1));
        Sweep posAway = new Sweep(new Vec3(-1e308, 0, 0), new Vec3(-Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertInfinity(positiveBox.entryTime(posAway, 1.0), "正侧镜像远离包围盒 (-Double.MIN_VALUE)");

        Sweep posToward = new Sweep(new Vec3(-1e308, 0, 0), new Vec3(Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertInfinity(positiveBox.entryTime(posToward, 1.0), "正侧镜像朝向包围盒但未到达 (+Double.MIN_VALUE)");
    }

    private static void verifySubnormalYAndZAxes() {
        Bounds3 yBox = new Bounds3(new Vec3(-1, -1e308, -1), new Vec3(1, -0.9e308, 1));
        Sweep yAway = new Sweep(new Vec3(0, 1e308, 0), new Vec3(0, Double.MIN_VALUE, 0), Vec3.ZERO, 1.0);
        assertInfinity(yBox.entryTime(yAway, 1.0), "Y 轴次正规速度远离包围盒");
        Sweep yToward = new Sweep(new Vec3(0, 1e308, 0), new Vec3(0, -Double.MIN_VALUE, 0), Vec3.ZERO, 1.0);
        assertInfinity(yBox.entryTime(yToward, 1.0), "Y 轴次正规速度朝向包围盒但未到达");

        Bounds3 zBox = new Bounds3(new Vec3(-1, -1, -1e308), new Vec3(1, 1, -0.9e308));
        Sweep zAway = new Sweep(new Vec3(0, 0, 1e308), new Vec3(0, 0, Double.MIN_VALUE), Vec3.ZERO, 1.0);
        assertInfinity(zBox.entryTime(zAway, 1.0), "Z 轴次正规速度远离包围盒");
        Sweep zToward = new Sweep(new Vec3(0, 0, 1e308), new Vec3(0, 0, -Double.MIN_VALUE), Vec3.ZERO, 1.0);
        assertInfinity(zBox.entryTime(zToward, 1.0), "Z 轴次正规速度朝向包围盒但未到达");
    }

    private static void verifySubnormalInsideAndBoundaryContact() {
        Bounds3 spanningBox = new Bounds3(new Vec3(-1e308, -1, -1), new Vec3(1e308, 1, 1));
        Sweep onMaxBoundary = new Sweep(
                new Vec3(1e308, 0, 0), new Vec3(-Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertExactTime(spanningBox.entryTime(onMaxBoundary, 1.0), 0.0, "极大包围盒右边界切触并向内次正规移动");

        Sweep onMinBoundary = new Sweep(
                new Vec3(-1e308, 0, 0), new Vec3(Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertExactTime(spanningBox.entryTime(onMinBoundary, 1.0), 0.0, "极大包围盒左边界切触并向内次正规移动");

        Sweep insideHuge = new Sweep(
                new Vec3(0.5e308, 0, 0), new Vec3(Double.MIN_VALUE, 0, 0), Vec3.ZERO, 1.0);
        assertExactTime(spanningBox.entryTime(insideHuge, 1.0), 0.0, "极大包围盒内部次正规移动");
    }

    private static void verifyStationaryLargeCoordinateCases() {
        Bounds3 negativeBox = new Bounds3(new Vec3(-1e308, -1, -1), new Vec3(-0.9e308, 1, 1));
        Sweep outside = new Sweep(new Vec3(1e308, 0, 0), Vec3.ZERO, Vec3.ZERO, 1.0);
        assertInfinity(negativeBox.entryTime(outside, 1.0), "大坐标静止在盒外应返回 +Infinity");

        Sweep inside = new Sweep(new Vec3(-0.95e308, 0, 0), Vec3.ZERO, Vec3.ZERO, 1.0);
        assertExactTime(negativeBox.entryTime(inside, 1.0), 0.0, "大坐标静止在盒内应返回 0.0");

        Sweep touching = new Sweep(new Vec3(-0.9e308, 1, -1), Vec3.ZERO, Vec3.ZERO, 1.0);
        assertExactTime(negativeBox.entryTime(touching, 1.0), 0.0, "大坐标静止边界切触应返回 0.0");
    }

    private static void verifyNormalLargeCoordinateHitControl() {
        Bounds3 negativeBox = new Bounds3(new Vec3(-1e308, -1, -1), new Vec3(-0.9e308, 1, 1));
        Sweep normalHit = new Sweep(new Vec3(1e308, 0, 0), new Vec3(-1.5e308, 0, 0), Vec3.ZERO, 2.0);
        assertExactTime(negativeBox.entryTime(normalHit, 2.0), 19.0 / 15.0, "正常大坐标跨零命中对照");

        Bounds3 positiveBox = new Bounds3(new Vec3(0.9e308, -1, -1), new Vec3(1e308, 1, 1));
        Sweep posHit = new Sweep(new Vec3(-1e308, 0, 0), new Vec3(1.5e308, 0, 0), Vec3.ZERO, 2.0);
        assertExactTime(positiveBox.entryTime(posHit, 2.0), 19.0 / 15.0, "正向大坐标跨零命中对照");
    }

    private static void verifyRegularSmallCoordinateSweeps() {
        Bounds3 box = new Bounds3(new Vec3(2, -1, -1), new Vec3(4, 1, 1));
        Sweep hit = new Sweep(new Vec3(0, 0, 0), new Vec3(2, 0, 0), new Vec3(0.5, 0.5, 0.5), 5.0);
        assertExactTime(box.entryTime(hit, 5.0), 0.75, "常规小坐标单轴命中");

        Sweep diagHit = new Sweep(new Vec3(0, 0, 0), new Vec3(1, 0.1, 0.05), new Vec3(0.2, 0.2, 0.2), 10.0);
        assertExactTime(box.entryTime(diagHit, 10.0), 1.8, "常规小坐标斜向命中");

        Sweep miss = new Sweep(new Vec3(0, 5, 0), new Vec3(2, 0, 0), new Vec3(0.2, 0.2, 0.2), 10.0);
        assertInfinity(box.entryTime(miss, 10.0), "常规小坐标静止轴分离未命中");
    }

    private static void assertInfinity(double actual, String label) {
        if (Double.isNaN(actual) || actual != Double.POSITIVE_INFINITY) {
            throw new AssertionError(label + " 预期 +Infinity，实际=" + actual);
        }
    }

    private static void assertExactTime(double actual, double expected, String label) {
        if (!Double.isFinite(actual) || Math.abs(actual - expected) > EPS) {
            throw new AssertionError(label + " 预期=" + expected + " 实际=" + actual);
        }
    }
}
