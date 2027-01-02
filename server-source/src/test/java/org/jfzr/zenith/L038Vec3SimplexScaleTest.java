// 【模块职责】验证 Vec3 与 SimplexProjection 在极端大坐标、次正规坐标与常规尺度下的数值稳健性。
// 【上游入口与下游输出】独立回归入口，覆盖 I01-I05、Convex 半径、StaticConvexScene 与常规逐比特一致性。
// 【线程模型与不变量】纯确定性内存计算，不依赖外部状态；所有断言须在毫秒级内以 0 退出码通过。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 Vec3、SimplexProjection、Gjk 或 Convex 尺度逻辑后必须运行本测试。

package org.jfzr.zenith;

import java.util.List;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Gjk;
import org.jfzr.physics.geometry.StaticConvexScene;
import org.jfzr.physics.geometry.Vec3;

/** Deterministic scale-normalization regression for Vec3, SimplexProjection, Gjk, and Convex. */
public final class L038Vec3SimplexScaleTest {
    private L038Vec3SimplexScaleTest() {
    }

    public static void main(String[] args) {
        long startNanos = System.nanoTime();
        testI01LargeNorm();
        testI02TinyAndSubnormalNorm();
        testI03Gjk1e80Plane();
        testI04Gjk1e160Norm();
        testI05GjkSubnormalLine();
        testDegenerateSubnormalEdgeOnUnitScale();
        testConvexRadiiAndStaticScene();
        testLargeOppositeEndpointCapsuleSupport();
        testZeroAndNonFiniteGuards();
        testOrdinaryScaleBitExactParity();
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        System.out.println("L038Vec3SimplexScaleTest passed (I01-I05 + guards + parity) in " + elapsedMs + " ms");
    }

    private static void testI01LargeNorm() {
        assertScaledNormAndUnit(new Vec3(3e160, 4e160, 0), 5e160, 0.6, 0.8, 0.0, 1e-14);
        assertScaledNormAndUnit(new Vec3(3e200, 4e200, 0), 5e200, 0.6, 0.8, 0.0, 1e-14);
        assertScaledNormAndUnit(new Vec3(0, -1e308, 0), 1e308, 0.0, -1.0, 0.0, 1e-14);
        Vec3 nearMax = new Vec3(1.5e308, 1.5e308, 1.5e308);
        Vec3 unit = nearMax.normalized();
        assertNear(unit.norm(), 1.0, 1e-14, "I01 near-MAX_VALUE unit norm");
        assertNear(unit.x(), 1.0 / Math.sqrt(3.0), 1e-14, "I01 near-MAX_VALUE unit.x");
    }

    private static void testI02TinyAndSubnormalNorm() {
        assertScaledNormAndUnit(new Vec3(3e-160, 4e-160, 0), 5e-160, 0.6, 0.8, 0.0, 1e-14);
        assertScaledNormAndUnit(new Vec3(3e-200, 4e-200, 0), 5e-200, 0.6, 0.8, 0.0, 1e-14);
        assertScaledNormAndUnit(new Vec3(3e-315, 4e-315, 0), 5e-315, 0.6, 0.8, 0.0, 1e-8);
        assertScaledNormAndUnit(new Vec3(Double.MIN_VALUE, 0, 0), Double.MIN_VALUE, 1.0, 0.0, 0.0, 1e-14);
    }

    private static void testI03Gjk1e80Plane() {
        double s = 1e80;
        Convex triangle = new Convex.Hull(List.of(
                new Vec3(s, s, s),
                new Vec3(-s, s, s),
                new Vec3(0, -s, s)));
        Convex point = new Convex.Box(Vec3.ZERO);
        Gjk.Support support = Gjk.difference(Motion.fixed(triangle, Vec3.ZERO), Motion.fixed(point, Vec3.ZERO), 0);
        Gjk.Result result = Gjk.distance(support, 1e66);
        assertTrue(result.state() == Gjk.State.SEPARATED, "I03 expected SEPARATED, got " + result);
        assertRelativeNear(result.distance(), s, 1e-12, "I03 distance");
        assertRelativeNear(result.lowerBound(), s, 1e-12, "I03 lowerBound");
        assertNear(result.normal().norm(), 1.0, 1e-12, "I03 normal unit");
        assertNear(result.normal().z(), 1.0, 1e-12, "I03 normal z");
    }

    private static void testI04Gjk1e160Norm() {
        double s = 1e160;
        Convex boxA = new Convex.Box(new Vec3(s, s, s));
        Convex boxB = new Convex.Box(new Vec3(s, s, s));
        Gjk.Support support = Gjk.difference(
                Motion.fixed(boxA, new Vec3(5 * s, 0, 0)),
                Motion.fixed(boxB, Vec3.ZERO),
                0);
        Gjk.Result result = Gjk.distance(support, 1e146);
        assertTrue(result.state() == Gjk.State.SEPARATED, "I04 expected SEPARATED, got " + result);
        assertRelativeNear(result.distance(), 3 * s, 1e-12, "I04 distance");
        assertRelativeNear(result.lowerBound(), 3 * s, 1e-12, "I04 lowerBound");
        assertNear(result.normal().norm(), 1.0, 1e-12, "I04 normal unit");
        assertNear(result.normal().x(), 1.0, 1e-12, "I04 normal x");
    }

    private static void testI05GjkSubnormalLine() {
        verifySubnormalLineAtScale(1e-156, 1e-170, 1e-12);
        verifySubnormalLineAtScale(1e-315, Double.MIN_VALUE, 1e-6);
    }

    private static void verifySubnormalLineAtScale(double s, double tolerance, double relTol) {
        Convex segment = new Convex.Hull(List.of(
                new Vec3(-3 * s, 4 * s, 0),
                new Vec3(3 * s, 4 * s, 0)));
        Convex point = new Convex.Box(Vec3.ZERO);
        Gjk.Support support = Gjk.difference(Motion.fixed(segment, Vec3.ZERO), Motion.fixed(point, Vec3.ZERO), 0);
        Gjk.Result result = Gjk.distance(support, tolerance);
        assertTrue(result.state() == Gjk.State.SEPARATED, "I05 expected SEPARATED at " + s + ", got " + result);
        assertRelativeNear(result.distance(), 4 * s, relTol, "I05 distance at " + s);
        assertRelativeNear(result.lowerBound(), 4 * s, relTol, "I05 lowerBound at " + s);
        assertNear(result.normal().norm(), 1.0, relTol, "I05 normal unit at " + s);
        assertNear(result.normal().y(), 1.0, relTol, "I05 normal y at " + s);
    }

    private static void testDegenerateSubnormalEdgeOnUnitScale() {
        Convex microEdge = new Convex.Hull(List.of(
                new Vec3(1.0, 0.0, 0.0),
                new Vec3(1.0, 1e-160, 0.0)));
        Convex point = new Convex.Box(Vec3.ZERO);
        Gjk.Support support = Gjk.difference(Motion.fixed(microEdge, Vec3.ZERO), Motion.fixed(point, Vec3.ZERO), 0);
        Gjk.Result result = Gjk.distance(support, 1e-12);
        assertTrue(Double.isFinite(result.distance()), "degenerate edge distance must be finite");
        assertNear(result.distance(), 1.0, 1e-12, "degenerate edge distance");
    }

    private static void testConvexRadiiAndStaticScene() {
        double large = 1e160;
        Convex.Box largeBox = new Convex.Box(new Vec3(3 * large, 4 * large, 0));
        assertRelativeNear(largeBox.radius(), 5 * large, 1e-14, "Box.radius at 1e160");

        Convex.Capsule largeCapsule = new Convex.Capsule(new Vec3(3 * large, 4 * large, 0), Vec3.ZERO, large);
        assertRelativeNear(largeCapsule.radius(), 6 * large, 1e-14, "Capsule.radius at 1e160");

        Convex.Hull largeHull = new Convex.Hull(List.of(new Vec3(3 * large, 4 * large, 0), Vec3.ZERO));
        assertRelativeNear(largeHull.radius(), 5 * large, 1e-14, "Hull.radius at 1e160");

        Motion wall = Motion.fixed(largeBox, new Vec3(20 * large, 0, 0));
        StaticConvexScene scene = new StaticConvexScene(List.of(wall));
        Motion mover = new Motion(largeBox, Vec3.ZERO, new Vec3(large, 0, 0), Vec3.X, 0, 0);
        StaticConvexScene.Contact contact = scene.firstContact(mover, 1.0, 1e150, 1e146, scene.workspace());
        assertTrue(!contact.found(), "distant 1e160 mover should not falsely hit");

        double tiny = 1e-200;
        Convex.Capsule tinyCapsule = new Convex.Capsule(Vec3.ZERO, Vec3.ZERO, tiny);
        Vec3 supportPoint = tinyCapsule.support(new Vec3(3e-200, 4e-200, 0));
        assertRelativeNear(supportPoint.x(), 0.6 * tiny, 1e-14, "Capsule.support tiny dir x");
        assertRelativeNear(supportPoint.y(), 0.8 * tiny, 1e-14, "Capsule.support tiny dir y");
    }

    private static void testLargeOppositeEndpointCapsuleSupport() {
        Vec3 start = new Vec3(-1e308, 0, 0);
        Vec3 end = new Vec3(1e308, 0, 0);
        Convex.Capsule capsule = new Convex.Capsule(start, end, 1.0);

        Vec3 posX = capsule.support(Vec3.X);
        assertBitExact(posX.x(), 1e308, "large capsule support +X x");
        assertBitExact(posX.y(), 0.0, "large capsule support +X y");
        assertBitExact(posX.z(), 0.0, "large capsule support +X z");

        Vec3 negX = capsule.support(new Vec3(-1, 0, 0));
        assertBitExact(negX.x(), -1e308, "large capsule support -X x");
        assertBitExact(negX.y(), 0.0, "large capsule support -X y");
        assertBitExact(negX.z(), 0.0, "large capsule support -X z");

        double invSqrt3 = 1.0 / Math.sqrt(3.0);
        Vec3 diag = capsule.support(new Vec3(1e300, 1e300, 1e300));
        assertBitExact(diag.x(), 1e308, "large capsule support diag x");
        assertNear(diag.y(), invSqrt3, 1e-14, "large capsule support diag y");
        assertNear(diag.z(), invSqrt3, 1e-14, "large capsule support diag z");

        Vec3 zero = capsule.support(Vec3.ZERO);
        assertBitExact(zero.x(), start.x(), "large capsule support ZERO x");
        assertBitExact(zero.y(), start.y(), "large capsule support ZERO y");
        assertBitExact(zero.z(), start.z(), "large capsule support ZERO z");

        Vec3 maxNeg = new Vec3(-Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE);
        Vec3 maxPos = new Vec3(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE);
        Convex.Capsule maxCapsule = new Convex.Capsule(maxNeg, maxPos, 0.0);
        Vec3 maxDiagPos = maxCapsule.support(new Vec3(1e300, 1e300, 1e300));
        assertBitExact(maxDiagPos.x(), Double.MAX_VALUE, "MAX_VALUE capsule support +diag x");
        assertBitExact(maxDiagPos.y(), Double.MAX_VALUE, "MAX_VALUE capsule support +diag y");
        assertBitExact(maxDiagPos.z(), Double.MAX_VALUE, "MAX_VALUE capsule support +diag z");
        Vec3 maxDiagNeg = maxCapsule.support(new Vec3(-1e300, -1e300, -1e300));
        assertBitExact(maxDiagNeg.x(), -Double.MAX_VALUE, "MAX_VALUE capsule support -diag x");
        assertBitExact(maxDiagNeg.y(), -Double.MAX_VALUE, "MAX_VALUE capsule support -diag y");
        assertBitExact(maxDiagNeg.z(), -Double.MAX_VALUE, "MAX_VALUE capsule support -diag z");

        Convex.Capsule subnormalCapsule = new Convex.Capsule(Vec3.ZERO, new Vec3(Double.MIN_VALUE, 0, 0), 0.0);
        Vec3 subPos = subnormalCapsule.support(Vec3.X);
        assertBitExact(subPos.x(), Double.MIN_VALUE, "subnormal capsule support +X x");
        Vec3 subNeg = subnormalCapsule.support(new Vec3(-1, 0, 0));
        assertBitExact(subNeg.x(), 0.0, "subnormal capsule support -X x");
    }

    private static void testZeroAndNonFiniteGuards() {
        assertTrue(Vec3.ZERO.norm() == 0.0, "ZERO.norm() must be 0.0");
        assertTrue(new Vec3(-0.0, 0.0, -0.0).norm() == 0.0, "signed zero norm must be 0.0");
        assertThrowsIllegalArgument(() -> Vec3.ZERO.normalized(), "ZERO.normalized()");
        assertThrowsIllegalArgument(() -> new Vec3(Double.NaN, 0, 0), "NaN Vec3");
        assertThrowsIllegalArgument(() -> new Vec3(0, Double.POSITIVE_INFINITY, 0), "+Inf Vec3");
        assertThrowsIllegalArgument(() -> new Vec3(0, 0, Double.NEGATIVE_INFINITY), "-Inf Vec3");
    }

    private static void testOrdinaryScaleBitExactParity() {
        double[] scales = {1e-50, 1e-20, 1e-6, 0.25, 1.0, 123.456, 1e20, 1e50};
        for (double s : scales) {
            Vec3 v = new Vec3(1.25 * s, -2.5 * s, 3.75 * s);
            double expectedNorm = Math.sqrt(v.dot(v));
            Vec3 expectedUnit = v.times(1 / expectedNorm);
            assertBitExact(v.norm(), expectedNorm, "norm bit parity at " + s);
            Vec3 actualUnit = v.normalized();
            assertBitExact(actualUnit.x(), expectedUnit.x(), "unit.x bit parity at " + s);
            assertBitExact(actualUnit.y(), expectedUnit.y(), "unit.y bit parity at " + s);
            assertBitExact(actualUnit.z(), expectedUnit.z(), "unit.z bit parity at " + s);
        }
    }

    private static void assertScaledNormAndUnit(
            Vec3 vector, double expectedNorm, double ux, double uy, double uz, double relTol) {
        double actualNorm = vector.norm();
        assertTrue(Double.isFinite(actualNorm), "norm must be finite for " + vector);
        assertRelativeNear(actualNorm, expectedNorm, relTol, "norm of " + vector);
        Vec3 unit = vector.normalized();
        assertNear(unit.norm(), 1.0, relTol, "unit.norm() of " + vector);
        assertNear(unit.x(), ux, relTol, "unit.x of " + vector);
        assertNear(unit.y(), uy, relTol, "unit.y of " + vector);
        assertNear(unit.z(), uz, relTol, "unit.z of " + vector);
    }

    private static void assertBitExact(double actual, double expected, String label) {
        if (Double.doubleToRawLongBits(actual) != Double.doubleToRawLongBits(expected)) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
    }

    private static void assertNear(double actual, double expected, double tolerance, String label) {
        if (!Double.isFinite(actual) || Math.abs(actual - expected) > tolerance) {
            throw new AssertionError(label + ": expected " + expected + " +/- " + tolerance + ", got " + actual);
        }
    }

    private static void assertRelativeNear(double actual, double expected, double relTol, String label) {
        if (!Double.isFinite(actual) || Math.abs(actual - expected) > Math.abs(expected) * relTol) {
            throw new AssertionError(label + ": expected " + expected + " (relTol=" + relTol + "), got " + actual);
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertThrowsIllegalArgument(Runnable action, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(label + " must throw IllegalArgumentException");
    }
}
