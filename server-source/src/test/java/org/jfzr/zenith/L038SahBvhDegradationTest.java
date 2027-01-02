// 【模块职责】验证 Bounds3 面积防 NaN、SahBvhBuilder 极端跨度分桶与不均衡中位回退的确定性回归测试。
// 【上游入口与下游输出】直接调用 Bounds3 与 SahBvh 构造和查询接口，核对命中结果与遍历开销上界。
// 【线程模型与不变量】单线程确定性夹具，无外部状态依赖；查询结果必须与线性扫描逐项一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 javac -Xlint:all -Werror 与 java org.jfzr.zenith.L038SahBvhDegradationTest。

package org.jfzr.zenith;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.Vec3;

/**
 * 覆盖 I12（大平面盒 area NaN 坍缩）、I13（跨 1e308 无限跨度坍缩）、
 * I14（指数偏斜树深退化）、10 万重合图元迭代建树与正常场景一致性的回归测试。
 */
public final class L038SahBvhDegradationTest {
    private L038SahBvhDegradationTest() {
    }

    public static void main(String[] args) {
        verifyBoundsAreaNoNaN();
        verifyI12AreaNaNNoCollapse();
        verifyI13SpanInfNoCollapse();
        verifyI14SkewedDepthBound();
        verifyCoincidentHundredThousandNoStackOverflow();
        verifyCollinear1DNoCollapse();
        verifyMicroScale1e200NoCollapse();
        verifyCoincidentZeroAreaHundredThousandSingleLeaf();
        verifyNormalSceneConsistency();
        System.out.println("L038SahBvhDegradationTest PASSED");
    }

    private static void verifyBoundsAreaNoNaN() {
        Bounds3 hugePlane = new Bounds3(new Vec3(-1e308, -1e308, 0), new Vec3(1e308, 1e308, 0));
        double planeArea = hugePlane.area();
        check(!Double.isNaN(planeArea) && planeArea > 0, "超大平面盒面积不得为 NaN: " + planeArea);

        Bounds3 hugeLine = new Bounds3(new Vec3(-1e308, 0, 0), new Vec3(1e308, 0, 0));
        double lineArea = hugeLine.area();
        check(lineArea == 0.0, "一维极限线段面积必须为 0.0: " + lineArea);

        Bounds3 thinLargePlane = new Bounds3(new Vec3(-1e308, -0.1, 0), new Vec3(1e308, 0.1, 0));
        double thinArea = thinLargePlane.area();
        check(Double.isFinite(thinArea) && thinArea > 0, "可表示大平面面积应保持有限正值: " + thinArea);

        Bounds3 normal = new Bounds3(new Vec3(0, 0, 0), new Vec3(2, 3, 4));
        check(normal.area() == 52.0, "正常盒表面积应保持 52.0: " + normal.area());
    }

    private static void verifyI12AreaNaNNoCollapse() {
        verifyPlanarGridNoCollapse(10_000, 1e200, 1e196, "I12_1e200");
        verifyPlanarGridNoCollapse(10_000, 1e308, 1e303, "I12_1e308");
    }

    private static void verifyPlanarGridNoCollapse(int count, double halfY, double stepX, String tag) {
        List<Bounds3> boxes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            double x0 = -0.5 * count * stepX + i * stepX;
            double x1 = x0 + stepX * 0.5;
            boxes.add(new Bounds3(new Vec3(x0, -halfY, 0), new Vec3(x1, halfY, 0)));
        }
        SahBvh bvh = new SahBvh(boxes);
        SahBvh.Workspace work = bvh.workspace();
        int[] targets = {0, count / 4, count / 2, count - 1};
        for (int target : targets) {
            Bounds3 box = boxes.get(target);
            double cx = box.centroid(0);
            Sweep sweep = new Sweep(new Vec3(cx, 0, -10), new Vec3(0, 0, 1), Vec3.ZERO, 20);
            SahBvh.Hit hit = bvh.nearest(sweep, work);
            SahBvh.Hit oracle = bvh.nearestLinear(sweep);
            assertHitMatches(tag + " target=" + target, hit, oracle);
            check(hit.primitiveTests() <= 64,
                    tag + " 发生单叶坍缩: primTests=" + hit.primitiveTests());
            check(hit.nodeTests() <= 64,
                    tag + " 遍历节点数异常: nodeTests=" + hit.nodeTests());
        }
    }

    private static void verifyI13SpanInfNoCollapse() {
        int count = 1_000;
        double step = 2e305;
        double width = 5e304;
        List<Bounds3> boxes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            double x0 = (i - count / 2) * step;
            double x1 = x0 + width;
            boxes.add(new Bounds3(new Vec3(x0, -10, -10), new Vec3(x1, 10, 10)));
        }
        SahBvh bvh = new SahBvh(boxes);
        SahBvh.Workspace work = bvh.workspace();
        int[] targets = {0, 17, count / 2, count - 1};
        for (int target : targets) {
            double cx = boxes.get(target).centroid(0);
            Sweep sweep = new Sweep(new Vec3(cx, 0, -20), new Vec3(0, 0, 1), Vec3.ZERO, 40);
            SahBvh.Hit hit = bvh.nearest(sweep, work);
            SahBvh.Hit oracle = bvh.nearestLinear(sweep);
            assertHitMatches("I13 target=" + target, hit, oracle);
            check(hit.primitiveTests() <= 64,
                    "I13 跨 1e308 发生单叶坍缩: primTests=" + hit.primitiveTests());
            check(hit.nodeTests() <= 64,
                    "I13 跨 1e308 遍历节点数异常: nodeTests=" + hit.nodeTests());
        }
    }

    private static void verifyI14SkewedDepthBound() {
        verifySkewedDistribution(2_000, true, "I14_proportional");
        verifySkewedDistribution(2_000, false, "I14_unit_width");
    }

    private static void verifySkewedDistribution(int count, boolean proportionalWidth, String tag) {
        List<Bounds3> boxes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            double x0 = Math.pow(1.35, i);
            double width = proportionalWidth ? Math.max(0.1, x0 * 0.1) : 1.0;
            boxes.add(new Bounds3(new Vec3(x0, -1, -1), new Vec3(x0 + width, 1, 1)));
        }
        SahBvh bvh = new SahBvh(boxes);
        SahBvh.Workspace work = bvh.workspace();
        int[] targets = {0, 1, 10, 100, 500, 1000, 1500, 1990, 1999};
        int maxNodeTests = 0;
        for (int target : targets) {
            double cx = boxes.get(target).centroid(0);
            Sweep sweep = new Sweep(new Vec3(cx, 0, -5), new Vec3(0, 0, 1), Vec3.ZERO, 10);
            SahBvh.Hit hit = bvh.nearest(sweep, work);
            SahBvh.Hit oracle = bvh.nearestLinear(sweep);
            assertHitMatches(tag + " target=" + target, hit, oracle);
            maxNodeTests = Math.max(maxNodeTests, hit.nodeTests());
            check(hit.nodeTests() <= 64,
                    tag + " 指数偏斜树深退化 target=" + target + " nodeTests=" + hit.nodeTests());
        }
        System.out.println(tag + " maxNodeTests=" + maxNodeTests);
    }

    private static void verifyCoincidentHundredThousandNoStackOverflow() {
        int count = 100_000;
        Bounds3 unit = new Bounds3(new Vec3(0, 0, 0), new Vec3(1, 1, 1));
        List<Bounds3> boxes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            boxes.add(unit);
        }
        long startNs = System.nanoTime();
        SahBvh bvh = new SahBvh(boxes);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        check(elapsedMs < 2_000L, "100,000 重合图元建树耗时过长: " + elapsedMs + "ms");

        SahBvh.Workspace work = bvh.workspace();
        Sweep sweep = new Sweep(new Vec3(0.5, 0.5, -2), new Vec3(0, 0, 1), Vec3.ZERO, 5);
        SahBvh.Hit hit = bvh.nearest(sweep, work);
        check(hit.id() == 0 && hit.time() == 2.0, "重合图元并列应选中最小原始 ID 0: " + hit);
        System.out.println("Coincident 100k buildMs=" + elapsedMs);
    }

    private static void verifyCollinear1DNoCollapse() {
        int count = 10_000;
        List<Bounds3> boxes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            double x0 = i * 2.0;
            boxes.add(new Bounds3(new Vec3(x0, 0, 0), new Vec3(x0 + 1.0, 0, 0)));
        }
        SahBvh bvh = new SahBvh(boxes);
        int depth = readStackCapacity(bvh);
        int maxAllowedDepth = (int) Math.ceil(Math.log(count) / Math.log(2.0)) + 2;
        check(depth <= maxAllowedDepth,
                "一维共线 10,000 图元树深超限: depth=" + depth + " limit=" + maxAllowedDepth);
        SahBvh.Workspace work = bvh.workspace();
        int[] targets = {0, 1, count / 4, count / 2, count - 2, count - 1};
        int maxPrimTests = 0;
        for (int target : targets) {
            double cx = boxes.get(target).centroid(0);
            Sweep sweep = new Sweep(new Vec3(cx, 0, -5), new Vec3(0, 0, 1), Vec3.ZERO, 10);
            SahBvh.Hit hit = bvh.nearest(sweep, work);
            SahBvh.Hit oracle = bvh.nearestLinear(sweep);
            assertHitMatches("collinear1D target=" + target, hit, oracle);
            maxPrimTests = Math.max(maxPrimTests, hit.primitiveTests());
            check(hit.primitiveTests() <= 32,
                    "一维共线发生单叶坍缩: primTests=" + hit.primitiveTests());
        }
        System.out.println("Collinear1D depth=" + depth + " maxPrimTests=" + maxPrimTests);
    }

    private static void verifyMicroScale1e200NoCollapse() {
        int count = 2_000;
        double unit = 1e-200;
        List<Bounds3> boxes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            double x0 = i * 2.0 * unit;
            boxes.add(new Bounds3(
                    new Vec3(x0, 0.0, 0.0),
                    new Vec3(x0 + unit, unit, unit)));
        }
        SahBvh bvh = new SahBvh(boxes);
        int depth = readStackCapacity(bvh);
        check(depth > 1, "微尺度 1e-200 分离盒坍缩为单叶: depth=" + depth);
        SahBvh.Workspace work = bvh.workspace();
        int[] targets = {0, 1, count / 4, count / 2, count - 2, count - 1};
        int maxPrimTests = 0;
        for (int target : targets) {
            double cx = boxes.get(target).centroid(0);
            Sweep sweep = new Sweep(
                    new Vec3(cx, 0.5 * unit, -10.0 * unit),
                    new Vec3(0, 0, 10.0 * unit),
                    Vec3.ZERO,
                    5.0);
            SahBvh.Hit hit = bvh.nearest(sweep, work);
            SahBvh.Hit oracle = bvh.nearestLinear(sweep);
            assertHitMatches("micro1e-200 target=" + target, hit, oracle);
            maxPrimTests = Math.max(maxPrimTests, hit.primitiveTests());
            check(hit.primitiveTests() <= 32,
                    "微尺度 1e-200 发生单叶坍缩: primTests=" + hit.primitiveTests());
        }
        System.out.println("Micro1e-200 depth=" + depth + " maxPrimTests=" + maxPrimTests);
    }

    private static void verifyCoincidentZeroAreaHundredThousandSingleLeaf() {
        int count = 100_000;
        Bounds3 point = new Bounds3(Vec3.ZERO, Vec3.ZERO);
        List<Bounds3> boxes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            boxes.add(point);
        }
        long startNs = System.nanoTime();
        SahBvh bvh = new SahBvh(boxes);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        int depth = readStackCapacity(bvh);
        check(depth == 1, "100,000 零面积重合图元应收敛为单叶: depth=" + depth);
        check(elapsedMs < 2_000L, "100,000 零面积重合图元建树耗时过长: " + elapsedMs + "ms");

        SahBvh.Workspace work = bvh.workspace();
        Sweep sweep = new Sweep(new Vec3(0, 0, -2), new Vec3(0, 0, 1), Vec3.ZERO, 5);
        SahBvh.Hit hit = bvh.nearest(sweep, work);
        SahBvh.Hit oracle = bvh.nearestLinear(sweep);
        assertHitMatches("coincidentZeroArea", hit, oracle);
        System.out.println("CoincidentZeroArea 100k depth=" + depth + " buildMs=" + elapsedMs);
    }

    private static int readStackCapacity(SahBvh bvh) {
        try {
            Field field = SahBvh.class.getDeclaredField("stackCapacity");
            field.setAccessible(true);
            return field.getInt(bvh);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("无法读取 SahBvh.stackCapacity", e);
        }
    }

    private static void verifyNormalSceneConsistency() {
        Random rng = new Random(0x20260401L);
        List<Bounds3> boxes = new ArrayList<>(300);
        for (int i = 0; i < 300; i++) {
            double x = rng.nextDouble() * 40 - 20;
            double y = rng.nextDouble() * 40 - 20;
            double z = rng.nextDouble() * 40 - 20;
            double dx = rng.nextDouble() * 3;
            double dy = rng.nextDouble() * 3;
            double dz = rng.nextDouble() * 3;
            boxes.add(new Bounds3(new Vec3(x, y, z), new Vec3(x + dx, y + dy, z + dz)));
        }
        SahBvh bvh = new SahBvh(boxes);
        SahBvh.Workspace work = bvh.workspace();
        for (int q = 0; q < 200; q++) {
            Vec3 origin = new Vec3(rng.nextDouble() * 40 - 20,
                    rng.nextDouble() * 40 - 20, rng.nextDouble() * 40 - 20);
            Vec3 vel = new Vec3(rng.nextDouble() * 4 - 2,
                    rng.nextDouble() * 4 - 2, rng.nextDouble() * 4 - 2);
            Sweep sweep = new Sweep(origin, vel, new Vec3(0.25, 0.25, 0.25), 15.0);
            assertHitMatches("normal q=" + q, bvh.nearest(sweep, work), bvh.nearestLinear(sweep));
        }
    }

    private static void assertHitMatches(String label, SahBvh.Hit actual, SahBvh.Hit expected) {
        boolean idMatch = actual.id() == expected.id();
        boolean timeMatch = Double.doubleToRawLongBits(actual.time())
                == Double.doubleToRawLongBits(expected.time());
        check(idMatch && timeMatch, label + " 命中不一致: actual=" + actual + " expected=" + expected);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
