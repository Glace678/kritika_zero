// 【模块职责】验证 Epa.Hull.refine 与 Gjk.distance 在大尺度点积溢出时的有限性守卫与缩放点积正确性。
// 【上游入口与下游输出】直接调用 Epa.penetration 与 Gjk.distance，校验状态枚举、深度/距离上下界不变量。
// 【线程模型与不变量】单线程确定性回归测试；CONVERGED 必有有限 upperDepth，SEPARATED 必满足 lowerBound <= trueDot <= distance。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 Epa.Hull.refine、Gjk.distance 或 dotUnitSafe 后必须运行本测试。

package org.jfzr.zenith;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Epa;
import org.jfzr.physics.geometry.Gjk;
import org.jfzr.physics.geometry.Vec3;

/** Deterministic regression suite for Epa.Hull.refine and Gjk.distance dot-product overflow hardening. */
public final class L038GjkEpaDotOverflowTest {
    private static final double TOLERANCE = 1e-6;

    private L038GjkEpaDotOverflowTest() {
    }

    public static void main(String[] args) {
        testEpaOverflowSupportNeverConvergesWithInfiniteUpper();
        testEpaMixedSignPartialSumOverflowUsesScaledDot();
        testGjkMixedSignPartialSumDoesNotFalselySeparateOnFirstIter();
        testGjkMixedSignTwoPointHullConvergesAfterIterationOne();
        testGjkTrueDotOverflowFailsClosedUnresolved();
        testOrdinaryScaleGjkAndEpaParity();
        System.out.println("L038GjkEpaDotOverflowTest OK");
    }

    private static void testEpaOverflowSupportNeverConvergesWithInfiniteUpper() {
        List<Vec3> unitTetra = List.of(
                new Vec3(1, 1, 1),
                new Vec3(-1, -1, 1),
                new Vec3(-1, 1, -1),
                new Vec3(1, -1, -1));
        Gjk.Result seedGjk = new Gjk.Result(
                Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, unitTetra, 1);
        double huge = 1.5e308;
        Gjk.Support hugeBoxSupport = dir -> new Vec3(
                dir.x() >= 0 ? huge : -huge,
                dir.y() >= 0 ? huge : -huge,
                dir.z() >= 0 ? huge : -huge);

        Epa.Result result = Epa.penetration(hugeBoxSupport, seedGjk, TOLERANCE);
        require(result.state() != Epa.State.CONVERGED,
                "EPA must not return CONVERGED on +Infinity supportProjection, got " + result);
        require(result.state() == Epa.State.UNRESOLVED,
                "EPA must fail-closed to UNRESOLVED on +Infinity supportProjection, got " + result);
        require(Double.isFinite(result.lowerDepth()) && result.lowerDepth() > 0,
                "EPA lowerDepth must remain finite and positive, got " + result.lowerDepth());
        require(result.upperDepth() == Double.POSITIVE_INFINITY,
                "EPA UNRESOLVED overflow upperDepth must be +Infinity, got " + result.upperDepth());
        assertEpaConvergedFiniteContract(result, "epa-overflow-1.5e308");
    }

    private static void testEpaMixedSignPartialSumOverflowUsesScaledDot() {
        List<Vec3> unitTetra = List.of(
                new Vec3(1, 1, 1),
                new Vec3(-1, -1, 1),
                new Vec3(-1, 1, -1),
                new Vec3(1, -1, -1));
        Gjk.Result seedGjk = new Gjk.Result(
                Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, unitTetra, 1);
        // Along (+1,+1,+1)/sqrt(3), naive (x*nx + y*ny) overflows +Infinity, while true dot is ~8.14064e307.
        Gjk.Support mixedSignSupport = dir -> new Vec3(
                dir.x() >= 0 ? 1.6e308 : -1.6e308,
                dir.y() >= 0 ? 1.6e308 : -1.6e308,
                dir.z() >= 0 ? -1.79e308 : 1.79e308);

        Epa.Result result = Epa.penetration(mixedSignSupport, seedGjk, TOLERANCE);
        require(result.state() != Epa.State.CONVERGED,
                "EPA must not falsely converge on mixed-sign 1e308 support, got " + result);
        require(Double.isFinite(result.upperDepth()) && result.upperDepth() <= 8.15e307,
                "scaled dot must yield finite upperDepth <= 8.15e307, got " + result.upperDepth());
        assertEpaConvergedFiniteContract(result, "epa-mixed-sign-scaled");
    }

    private static void testGjkMixedSignPartialSumDoesNotFalselySeparateOnFirstIter() {
        Vec3 first = new Vec3(1e308, 1e308, 1e308);
        Vec3 second = new Vec3(1.6e308, 1.6e308, -1.79e308);
        AtomicInteger calls = new AtomicInteger(0);
        Gjk.Support support = dir -> {
            int step = calls.incrementAndGet();
            if (step == 1) {
                return first;
            }
            if (step == 2) {
                return second;
            }
            // Third sample stalls on origin so GJK cannot legitimately separate on iter 1.
            return Vec3.ZERO;
        };

        Gjk.Result result = Gjk.distance(support, TOLERANCE);
        require(result.state() != Gjk.State.SEPARATED,
                "GJK must not falsely return SEPARATED on iteration 1, got " + result);
        require(result.iterations() > 1,
                "GJK must advance past iteration 1, got " + result);
        require(Double.isFinite(result.lowerBound()) && result.lowerBound() <= 8.15e307,
                "GJK lowerBound must be <= 8.15e307, got " + result);

        // Variant that halts as UNRESOLVED with the iteration-1 separating plane lower bound preserved.
        AtomicInteger unresolvedCalls = new AtomicInteger(0);
        Gjk.Support unresolvedSupport = dir -> {
            int step = unresolvedCalls.incrementAndGet();
            if (step == 1) {
                return first;
            }
            if (step == 2) {
                return second;
            }
            return first;
        };
        // On iteration 2, SimplexProjection finds closest point c on [first, second] (|c| ~ 1.644e308 < 1.732e308),
        // and if next is instead a point behind origin that repeats, check iteration-1 lowerBound directly.
        AtomicInteger stallCalls = new AtomicInteger(0);
        Vec3 behindOrigin = new Vec3(-1e308, -1e308, -1e308);
        Gjk.Support stallSupport = dir -> {
            int step = stallCalls.incrementAndGet();
            if (step == 1) {
                return first;
            }
            if (step == 2) {
                return second;
            }
            return behindOrigin;
        };
        Gjk.Result stallResult = Gjk.distance(stallSupport, TOLERANCE);
        require(stallResult.state() != Gjk.State.SEPARATED,
                "GJK with origin-crossing support must not return SEPARATED, got " + stallResult);
        require(stallResult.iterations() > 1,
                "GJK must not stop at iteration 1, got " + stallResult);
        require(Double.isFinite(stallResult.lowerBound()) && stallResult.lowerBound() <= 8.15e307,
                "GJK lowerBound must be <= 8.15e307, got " + stallResult);
        // Also ensure unresolvedSupport does not stop on iteration 1 with unsound lowerBound 1.732e308.
        Gjk.Result twoPointResult = Gjk.distance(unresolvedSupport, TOLERANCE);
        require(twoPointResult.iterations() > 1,
                "2-point GJK must not falsely separate on iteration 1, got " + twoPointResult);
    }

    private static void testGjkMixedSignTwoPointHullConvergesAfterIterationOne() {
        Vec3 first = new Vec3(1e308, 1e308, 1e308);
        Vec3 second = new Vec3(1.6e308, 1.6e308, -1.79e308);
        AtomicInteger calls = new AtomicInteger(0);
        Gjk.Support support = dir -> {
            int step = calls.incrementAndGet();
            if (step == 1) {
                return first;
            }
            return second;
        };

        Gjk.Result result = Gjk.distance(support, TOLERANCE);
        require(result.iterations() >= 2,
                "must not terminate falsely on iteration 1, got " + result);
        require(Double.isFinite(result.distance()) && Double.isFinite(result.lowerBound()),
                "bounds must be finite, got " + result);
        require(result.lowerBound() <= result.distance(),
                "lowerBound must be <= distance, got " + result);
    }

    private static void testGjkTrueDotOverflowFailsClosedUnresolved() {
        Vec3 first = new Vec3(1e308, 1e308, 1e308);
        Vec3 overflowNext = new Vec3(1.5e308, 1.5e308, 1.5e308);
        AtomicInteger calls = new AtomicInteger(0);
        Gjk.Support support = dir -> calls.incrementAndGet() == 1 ? first : overflowNext;

        Gjk.Result result = Gjk.distance(support, TOLERANCE);
        require(result.state() == Gjk.State.UNRESOLVED,
                "true +Infinity dot in GJK must fail-closed to UNRESOLVED, got " + result);
        require(Double.isFinite(result.lowerBound()) && result.lowerBound() == 0.0,
                "overflowed gap must not update bestLower, got " + result);
        require(Double.isFinite(result.distance()),
                "upper distance must remain finite, got " + result);
    }

    private static void testOrdinaryScaleGjkAndEpaParity() {
        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        Gjk.Support separated = Gjk.difference(
                Motion.fixed(box, Vec3.ZERO), Motion.fixed(box, new Vec3(3.5, 0, 0)), 0);
        Gjk.Result sepResult = Gjk.distance(separated, 1e-12);
        require(sepResult.state() == Gjk.State.SEPARATED, "ordinary GJK must separate");
        require(Math.abs(sepResult.distance() - 1.5) < 1e-12, "ordinary GJK distance");
        require(Math.abs(sepResult.lowerBound() - 1.5) < 1e-12, "ordinary GJK lowerBound");

        Gjk.Support overlap = Gjk.difference(
                Motion.fixed(box, Vec3.ZERO), Motion.fixed(box, new Vec3(1.4, 0.1, -0.05)), 0);
        Gjk.Result overlapGjk = Gjk.distance(overlap, 1e-12);
        Epa.Result epaResult = Epa.penetration(overlap, overlapGjk, 1e-8);
        assertEpaConvergedFiniteContract(epaResult, "ordinary-overlap");
        require(epaResult.state() == Epa.State.CONVERGED, "ordinary EPA must converge");
        require(Math.abs(epaResult.lowerDepth() - 0.6) < 1e-6, "ordinary EPA depth");
    }

    private static void assertEpaConvergedFiniteContract(Epa.Result result, String label) {
        if (result.state() == Epa.State.CONVERGED) {
            require(Double.isFinite(result.upperDepth()),
                    label + ": CONVERGED must have finite upperDepth, got " + result.upperDepth());
            require(Double.isFinite(result.lowerDepth()),
                    label + ": CONVERGED must have finite lowerDepth, got " + result.lowerDepth());
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
