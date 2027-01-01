// 【模块职责】验证 Gjk 相对尺度 ULP 收敛容差与 ConservativeAdvancement 零角速 NaN 阻断及微米切触守卫。
// 【上游入口与下游输出】独立回归测试入口，直接调用 Gjk 与 ConservativeAdvancement 验证边界场景。
// 【线程模型与不变量】无共享状态与外部依赖；确定性断言零 NaN、零异常、保守性与毫秒级耗时。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例需保持确定性，不得放宽保守停点或隐藏异常。

package org.jfzr.zenith;

import org.jfzr.physics.geometry.ConservativeAdvancement;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Gjk;
import org.jfzr.physics.geometry.Vec3;

/** Deterministic regressions for GJK relative ULP tolerance and CA NaN / micron-graze guards. */
public final class L038GjkCaToleranceTest {
    private static final Vec3 Z = new Vec3(0, 0, 1);
    private static final Vec3 DIAG = new Vec3(1, 1, 1);

    private L038GjkCaToleranceTest() {
    }

    public static void main(String[] args) {
        long startNanos = System.nanoTime();
        verifyLargeDistanceRotatedBoxesGjk();
        verifySmallScalePrecisionPreserved();
        verifyZeroAngularSpeedInfiniteRadius();
        verifyNonZeroAngularSpeedInfiniteRadius();
        verifyRotatingMicronGraze();
        verifyMicroScaleRotatingCapsuleAdvancement();
        double elapsedMs = (System.nanoTime() - startNanos) / 1e6;
        if (elapsedMs > 2000.0) {
            throw new AssertionError("regression suite too slow: " + elapsedMs + " ms");
        }
        System.out.printf("L038GjkCaToleranceTest passed in %.3f ms%n", elapsedMs);
    }

    private static void verifyLargeDistanceRotatedBoxesGjk() {
        Convex box = new Convex.Box(new Vec3(1.0, 1.5, 0.75));
        Motion first = new Motion(box, Vec3.ZERO, Vec3.ZERO, DIAG, 0.65, 0);
        Motion second = new Motion(box, new Vec3(1e5, 0, 0), Vec3.ZERO, Z, 0.45, 0);
        Gjk.Support support = Gjk.difference(first, second, 0);

        for (double tolerance : new double[] {4e-13, 1e-12}) {
            Gjk.Result result = Gjk.distance(support, tolerance);
            if (result.state() != Gjk.State.SEPARATED) {
                throw new AssertionError("expected SEPARATED at 1e5 scale for tol="
                        + tolerance + ", got " + result);
            }
            if (!Double.isFinite(result.distance()) || !Double.isFinite(result.lowerBound())) {
                throw new AssertionError("non-finite GJK bounds: " + result);
            }
            if (result.lowerBound() <= 0 || result.distance() < result.lowerBound()) {
                throw new AssertionError("invalid GJK bracket: " + result);
            }
            if (result.distance() < 9.999e4 || result.distance() > 1.0001e5) {
                throw new AssertionError("unexpected 1e5 distance: " + result.distance());
            }
        }
    }

    private static void verifySmallScalePrecisionPreserved() {
        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        Motion first = Motion.fixed(box, Vec3.ZERO);
        Motion second = Motion.fixed(box, new Vec3(2 + 2e-9, 0.25, 0));
        Gjk.Result result = Gjk.distance(Gjk.difference(first, second, 0), 4e-13);
        if (result.state() != Gjk.State.SEPARATED) {
            throw new AssertionError("small-scale GJK failed to separate: " + result);
        }
        if (Math.abs(result.distance() - 2e-9) >= 1e-12) {
            throw new AssertionError("small-scale distance drift: " + result);
        }
    }

    private static void verifyZeroAngularSpeedInfiniteRadius() {
        Convex hugeCapsule = new Convex.Capsule(new Vec3(-1.5e308, 1.5e308, 0), Vec3.ZERO, 0.5);
        if (!Double.isInfinite(hugeCapsule.radius())) {
            throw new AssertionError("expected overflowing Capsule radius");
        }
        Convex unitBox = new Convex.Box(new Vec3(1, 1, 1));
        Motion stationaryHuge = new Motion(hugeCapsule, Vec3.ZERO, Vec3.ZERO, Z, 0, 0.0);
        Motion movingAway = new Motion(unitBox, new Vec3(10.0, 0, 0),
                new Vec3(5.0, 0, 0), Z, 0, 0.0);
        ConservativeAdvancement.Result clear = ConservativeAdvancement.firstContact(
                stationaryHuge, movingAway, 1.0, 1e-9, 1e-12);
        assertFiniteResult(clear);
        if (clear.state() != ConservativeAdvancement.State.CLEAR) {
            throw new AssertionError("expected CLEAR for zero angular speed moving away: " + clear);
        }

        Motion approaching = new Motion(unitBox, new Vec3(10.0, 0, 0),
                new Vec3(-20.0, 0, 0), Z, 0, -0.0);
        ConservativeAdvancement.Result hit = ConservativeAdvancement.firstContact(
                stationaryHuge, approaching, 1.0, 1e-9, 1e-12);
        assertFiniteResult(hit);
        if (!hit.mayContact()) {
            throw new AssertionError("expected contact/potential for approaching body: " + hit);
        }
        double expectedTime = (10.0 - 1.5 - 1e-9) / 20.0;
        if (Math.abs(hit.time() - expectedTime) > 1e-7) {
            throw new AssertionError("wrong TOI for zero angular speed infinite radius: " + hit);
        }
    }

    private static void verifyNonZeroAngularSpeedInfiniteRadius() {
        Convex hugeCapsule = new Convex.Capsule(new Vec3(-1.5e308, 1.5e308, 0), Vec3.ZERO, 0.5);
        Convex unitBox = new Convex.Box(new Vec3(1, 1, 1));
        Motion spinningHuge = new Motion(hugeCapsule, Vec3.ZERO, Vec3.ZERO, Z, 0, 1.0);
        Motion separated = Motion.fixed(unitBox, new Vec3(10.0, 0, 0));
        ConservativeAdvancement.Result result = ConservativeAdvancement.firstContact(
                spinningHuge, separated, 1.0, 1e-9, 1e-12);
        assertFiniteResult(result);
        if (result.state() != ConservativeAdvancement.State.POTENTIAL_CONTACT) {
            throw new AssertionError("expected fail-closed POTENTIAL_CONTACT for infinite tip speed: " + result);
        }
    }

    private static void verifyRotatingMicronGraze() {
        Convex rotor = new Convex.Box(new Vec3(0.25, 1.0, 0.35));
        Convex wall = new Convex.Box(new Vec3(0.5, 4.0, 4.0));
        double reach = Math.hypot(0.25, 1.0);
        double peakAngle = Math.atan2(1.0, 0.25);

        // Case 1: rotating near-tangent micron graze at large coordinate offset.
        double startTime = System.nanoTime();
        Motion rotating = new Motion(rotor, new Vec3(1e5, 0, 0), Vec3.ZERO, Z, peakAngle - 1e-4, 2.0);
        Motion staticWall = Motion.fixed(wall, new Vec3(1e5 + reach + 0.5 + 1e-6, 0, 0));
        ConservativeAdvancement.Result graze = ConservativeAdvancement.firstContact(
                rotating, staticWall, 1.0, 1e-11, 4e-13);
        double elapsedMs = (System.nanoTime() - startTime) / 1e6;
        assertFiniteResult(graze);
        if (elapsedMs > 50.0) {
            throw new AssertionError("rotating micron graze too slow: " + elapsedMs + " ms");
        }

        // Case 2: rotating micron penetration must remain conservative (never skip first contact).
        double contactAngle = 0.4;
        double wallMin = 1.0 * Math.sin(contactAngle) + 0.25 * Math.cos(contactAngle);
        double expectedTime = contactAngle / 2.0;
        Motion hitter = new Motion(rotor, Vec3.ZERO, Vec3.ZERO, Z, 0.0, 2.0);
        Motion hitWall = Motion.fixed(wall, new Vec3(wallMin + 0.5, 0, 0));
        ConservativeAdvancement.Result hit = ConservativeAdvancement.firstContact(
                hitter, hitWall, 1.0, 1e-11, 4e-13);
        assertFiniteResult(hit);
        if (!hit.mayContact()) {
            throw new AssertionError("rotating contact missed: " + hit);
        }
        if (hit.time() > expectedTime + 1e-9 || Math.abs(hit.time() - expectedTime) > 1e-6) {
            throw new AssertionError("rotating contact time inaccurate: " + hit + " expected=" + expectedTime);
        }

        // Case 3: fast-rotating micron gap where step falls below relative ULP guard must not spin 160 iterations.
        Motion fastSpin = new Motion(rotor, Vec3.ZERO, Vec3.ZERO, Z, peakAngle, 1e6);
        Motion microWall = Motion.fixed(wall, new Vec3(reach + 0.5 + 1e-9, 0, 0));
        ConservativeAdvancement.Result stalled = ConservativeAdvancement.firstContact(
                fastSpin, microWall, 1.0, 1e-11, 4e-13);
        assertFiniteResult(stalled);
        if (stalled.state() != ConservativeAdvancement.State.POTENTIAL_CONTACT) {
            throw new AssertionError("expected conservative POTENTIAL_CONTACT: " + stalled);
        }
        if (stalled.iterations() >= 160) {
            throw new AssertionError("expected early stagnation guard before 160 iterations: " + stalled);
        }
    }

    private static void verifyMicroScaleRotatingCapsuleAdvancement() {
        double scale = 1e-16;
        double thickness = 0.25 * scale;
        double contactAngle = 0.5;
        double angularSpeed = 1.0;
        double expectedTime = contactAngle / angularSpeed;
        double wallY = scale + scale * Math.sin(contactAngle) + thickness;

        Convex capsule = new Convex.Capsule(new Vec3(-scale, 0, 0), new Vec3(scale, 0, 0), thickness);
        Convex wall = new Convex.Box(new Vec3(4 * scale, scale, 4 * scale));
        Motion rotatingCapsule = new Motion(capsule, Vec3.ZERO, Vec3.ZERO, Z, 0.0, angularSpeed);
        Motion staticWall = Motion.fixed(wall, new Vec3(0, wallY, 0));

        double clearance = 1e-19;
        double distanceTolerance = 1e-21;
        ConservativeAdvancement.Result hit = ConservativeAdvancement.firstContact(
                rotatingCapsule, staticWall, 1.0, clearance, distanceTolerance);
        assertFiniteResult(hit);
        if (!hit.mayContact()) {
            throw new AssertionError("micro-scale rotating capsule missed contact: " + hit);
        }
        if (hit.time() <= 0.0) {
            throw new AssertionError("micro-scale rotating capsule falsely stalled at t=0: " + hit);
        }
        if (hit.time() > expectedTime + 1e-9 || Math.abs(hit.time() - expectedTime) > 5e-3) {
            throw new AssertionError("micro-scale rotating capsule time inaccurate: "
                    + hit + " expected=" + expectedTime);
        }
    }

    private static void assertFiniteResult(ConservativeAdvancement.Result result) {
        if (!Double.isFinite(result.time()) || !Double.isFinite(result.distance())) {
            throw new AssertionError("non-finite ConservativeAdvancement result: " + result);
        }
        if (result.time() < 0) {
            throw new AssertionError("negative ConservativeAdvancement time: " + result);
        }
    }
}
