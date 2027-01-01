// 【模块职责】验证 Epa 空单纯形前置校验与大尺度/退化拓扑空安全守卫的确定性回归测试。
// 【上游入口与下游输出】直接驱动 org.jfzr.physics.geometry.Epa.penetration，校验状态枚举与结果字段不变量。
// 【线程模型与不变量】单线程确定性断言；所有异常输入均不得抛出 NPE/IOOBE/IAE，且不得产生 NaN。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 Epa 播种或拓扑守卫后运行本测试与 p10_geometry_verify.sh。

package org.jfzr.zenith;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Epa;
import org.jfzr.physics.geometry.Gjk;
import org.jfzr.physics.geometry.Vec3;

/** Deterministic crash-guard regression suite for Epa empty simplex and degenerate topology paths. */
public final class L038EpaCrashGuardTest {
    private static final double TOLERANCE = 1e-6;

    private L038EpaCrashGuardTest() {
    }

    public static void main(String[] args) {
        testEmptySimplexReturnsNoInteriorSeed();
        testDegenerateSinglePointCollinearCoplanarSimplices();
        testPartialSimplexWithValidOverlapConverges();
        testHugeScale1e80OverlapNoNpe();
        testExtremeScale1e155To1e200OverlapNoException();
        testMidExpansionTopologyDegradationRollsBackCleanly();
        testNormalOverlapStillConvergesAccurately();
        System.out.println("L038EpaCrashGuardTest OK");
    }

    private static void testEmptySimplexReturnsNoInteriorSeed() {
        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        Gjk.Support support = Gjk.difference(Motion.fixed(box, Vec3.ZERO), Motion.fixed(box, new Vec3(0.5, 0, 0)), 0);
        Gjk.Result emptyGjk = new Gjk.Result(Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, List.of(), 1);
        Epa.Result result = Epa.penetration(support, emptyGjk, TOLERANCE);
        assertResultContract(result, "empty-simplex");
        require(result.state() == Epa.State.NO_INTERIOR_SEED,
                "empty simplex must return NO_INTERIOR_SEED, got " + result.state());
        require(result.lowerDepth() == 0, "empty simplex lowerDepth must be 0");
    }

    private static void testDegenerateSinglePointCollinearCoplanarSimplices() {
        Gjk.Support pointSupport = direction -> Vec3.ZERO;
        Gjk.Result singlePoint = new Gjk.Result(
                Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, List.of(Vec3.ZERO), 1);
        Epa.Result rPoint = Epa.penetration(pointSupport, singlePoint, TOLERANCE);
        assertResultContract(rPoint, "single-point");
        require(rPoint.state() == Epa.State.NO_INTERIOR_SEED, "single point must return NO_INTERIOR_SEED");

        Convex line = new Convex.Hull(List.of(new Vec3(-1, 0, 0), new Vec3(1, 0, 0)));
        Gjk.Support lineSupport = Gjk.difference(Motion.fixed(line, Vec3.ZERO), Motion.fixed(line, Vec3.ZERO), 0);
        Gjk.Result collinear = new Gjk.Result(Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO,
                List.of(new Vec3(-1, 0, 0), new Vec3(1, 0, 0)), 1);
        Epa.Result rLine = Epa.penetration(lineSupport, collinear, TOLERANCE);
        assertResultContract(rLine, "collinear");
        require(rLine.state() == Epa.State.NO_INTERIOR_SEED, "collinear hull must return NO_INTERIOR_SEED");

        Convex quad = new Convex.Hull(List.of(
                new Vec3(-1, -1, 0), new Vec3(1, -1, 0), new Vec3(1, 1, 0), new Vec3(-1, 1, 0)));
        Gjk.Support planeSupport = Gjk.difference(Motion.fixed(quad, Vec3.ZERO), Motion.fixed(quad, Vec3.ZERO), 0);
        Gjk.Result coplanar = new Gjk.Result(Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO,
                List.of(new Vec3(-1, -1, 0), new Vec3(1, -1, 0), new Vec3(0, 1, 0)), 1);
        Epa.Result rPlane = Epa.penetration(planeSupport, coplanar, TOLERANCE);
        assertResultContract(rPlane, "coplanar");
        require(rPlane.state() == Epa.State.NO_INTERIOR_SEED, "coplanar hull must return NO_INTERIOR_SEED");
    }

    private static void testPartialSimplexWithValidOverlapConverges() {
        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        Gjk.Support support = Gjk.difference(
                Motion.fixed(box, Vec3.ZERO), Motion.fixed(box, new Vec3(1.5, 0, 0)), 0);
        Gjk.Result onePointGjk = new Gjk.Result(
                Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, List.of(new Vec3(0.5, 0, 0)), 1);
        Epa.Result result = Epa.penetration(support, onePointGjk, TOLERANCE);
        assertResultContract(result, "partial-simplex-valid-overlap");
        require(result.state() == Epa.State.CONVERGED,
                "1-point simplex on overlapping boxes must converge, got " + result.state());
        require(Math.abs(result.lowerDepth() - 0.5) < 1e-5,
                "expected penetration depth ~0.5, got " + result.lowerDepth());
    }

    private static void testHugeScale1e80OverlapNoNpe() {
        double scale = 1e80;
        Convex box = new Convex.Box(new Vec3(scale, scale, scale));
        Motion first = Motion.fixed(box, Vec3.ZERO);
        Motion second = Motion.fixed(box, new Vec3(0.5 * scale, 0, 0));
        Gjk.Support support = Gjk.difference(first, second, 0);

        List<Vec3> tetra = List.of(
                new Vec3(scale, scale, scale),
                new Vec3(-scale, -scale, scale),
                new Vec3(-scale, scale, -scale),
                new Vec3(scale, -scale, -scale));
        Gjk.Result hugeGjk = new Gjk.Result(Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, tetra, 1);
        Epa.Result directResult = Epa.penetration(support, hugeGjk, TOLERANCE);
        assertResultContract(directResult, "1e80-direct-tetra");
        assertHugeScaleState(directResult, "1e80-direct-tetra");

        Gjk.Result seededGjk = new Gjk.Result(
                Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, List.of(new Vec3(scale, 0, 0)), 1);
        Epa.Result seededResult = Epa.penetration(support, seededGjk, TOLERANCE);
        assertResultContract(seededResult, "1e80-seeded");
        assertHugeScaleState(seededResult, "1e80-seeded");
    }

    private static void testExtremeScale1e155To1e200OverlapNoException() {
        double[] scales = {1e155, 1e160, 1e200};
        for (double scale : scales) {
            String tag = String.format("scale-%.0e", scale);
            Convex box = new Convex.Box(new Vec3(scale, scale, scale));
            Motion first = Motion.fixed(box, Vec3.ZERO);
            Motion second = Motion.fixed(box, new Vec3(0.5 * scale, 0, 0));
            Gjk.Support support = Gjk.difference(first, second, 0);

            List<Vec3> tetra = List.of(
                    new Vec3(scale, scale, scale),
                    new Vec3(-scale, -scale, scale),
                    new Vec3(-scale, scale, -scale),
                    new Vec3(scale, -scale, -scale));
            Gjk.Result directGjk = new Gjk.Result(Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, tetra, 1);
            Epa.Result directResult = Epa.penetration(support, directGjk, TOLERANCE);
            assertResultContract(directResult, tag + "-direct-tetra");
            assertHugeScaleState(directResult, tag + "-direct-tetra");

            Gjk.Result seededGjk = new Gjk.Result(
                    Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, List.of(new Vec3(scale, 0, 0)), 1);
            Epa.Result seededResult = Epa.penetration(support, seededGjk, TOLERANCE);
            assertResultContract(seededResult, tag + "-seeded-1pt");
            assertHugeScaleState(seededResult, tag + "-seeded-1pt");

            List<Vec3> tri = List.of(
                    new Vec3(scale, scale, scale),
                    new Vec3(-scale, -scale, scale),
                    new Vec3(-scale, scale, -scale));
            Gjk.Result triGjk = new Gjk.Result(Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, tri, 1);
            Epa.Result triResult = Epa.penetration(support, triGjk, TOLERANCE);
            assertResultContract(triResult, tag + "-seeded-3pt");
            assertHugeScaleState(triResult, tag + "-seeded-3pt");
        }

        double maxScale = 1.5e308;
        List<Vec3> overflowDotTetra = List.of(
                new Vec3(1.6e308, 1.5e308, 1.4e308),
                new Vec3(1.4e308, 1.6e308, 1.5e308),
                new Vec3(1.5e308, 1.4e308, 1.6e308),
                new Vec3(-maxScale, -maxScale, -maxScale));
        Gjk.Support maxSupport = direction -> new Vec3(
                direction.x() >= 0 ? maxScale : -maxScale,
                direction.y() >= 0 ? maxScale : -maxScale,
                direction.z() >= 0 ? maxScale : -maxScale);
        Gjk.Result maxGjk = new Gjk.Result(Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, overflowDotTetra, 1);
        Epa.Result maxResult = Epa.penetration(maxSupport, maxGjk, TOLERANCE);
        assertResultContract(maxResult, "1.5e308-overflow-dot");
        require(maxResult.state() == Epa.State.NO_INTERIOR_SEED,
                "1.5e308 overflow dot must return NO_INTERIOR_SEED, got " + maxResult.state());
    }

    private static void assertHugeScaleState(Epa.Result result, String label) {
        boolean allowed = result.state() == Epa.State.CONVERGED
                || result.state() == Epa.State.NO_INTERIOR_SEED
                || result.state() == Epa.State.UNRESOLVED;
        require(allowed, label + ": unexpected state " + result.state());
        if (result.state() == Epa.State.CONVERGED) {
            int euler = result.vertexCount() - result.edgeCount() + result.faceCount();
            require(euler == 2, label + ": converged hull must satisfy Euler V-E+F=2, got " + euler);
            require(Math.abs(result.normal().norm() - 1.0) < 1e-12,
                    label + ": converged normal must be unit length, got " + result.normal().norm());
        }
    }

    private static void testMidExpansionTopologyDegradationRollsBackCleanly() {
        List<Vec3> initialTetra = List.of(
                new Vec3(1, 1, 1),
                new Vec3(-1, -1, 1),
                new Vec3(-1, 1, -1),
                new Vec3(1, -1, -1));
        Gjk.Result gjk = new Gjk.Result(Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, initialTetra, 1);
        AtomicInteger calls = new AtomicInteger(0);
        Gjk.Support degradingSupport = direction -> {
            int step = calls.incrementAndGet();
            if (step == 1) {
                return direction.normalized().times(1e80);
            }
            return direction.normalized().times(2.0);
        };
        Epa.Result result = Epa.penetration(degradingSupport, gjk, TOLERANCE);
        assertResultContract(result, "mid-expansion-degradation");
        require(result.state() == Epa.State.UNRESOLVED,
                "mid-expansion topology degradation must return UNRESOLVED, got " + result.state());
        require(Double.isFinite(result.lowerDepth()) && Double.isFinite(result.upperDepth()),
                "rollback result depths must be finite");
        require(Math.abs(result.normal().norm() - 1.0) < 1e-12,
                "rollback normal must remain unit length, got " + result.normal().norm());
        int euler = result.vertexCount() - result.edgeCount() + result.faceCount();
        require(euler == 2, "rollback hull must preserve Euler characteristic 2, got " + euler);
    }

    private static void testNormalOverlapStillConvergesAccurately() {
        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        Motion first = Motion.fixed(box, Vec3.ZERO);
        Motion second = Motion.fixed(box, new Vec3(1.75, 0.1, -0.05));
        Gjk.Support support = Gjk.difference(first, second, 0);
        Gjk.Result gjk = Gjk.distance(support, 1e-12);
        Epa.Result result = Epa.penetration(support, gjk, 1e-8);
        assertResultContract(result, "normal-overlap");
        require(result.state() == Epa.State.CONVERGED, "normal overlap must converge");
        require(Math.abs(result.lowerDepth() - 0.25) < 1e-6, "expected depth 0.25, got " + result.lowerDepth());
        require(Math.abs(result.normal().norm() - 1.0) < 1e-12, "normal must be unit length");
    }

    private static void assertResultContract(Epa.Result result, String label) {
        require(result != null, label + ": result must not be null");
        require(result.state() != null, label + ": state must not be null");
        require(result.normal() != null, label + ": normal must not be null");
        require(Double.isFinite(result.lowerDepth()) && result.lowerDepth() >= 0,
                label + ": lowerDepth must be finite and >= 0, got " + result.lowerDepth());
        require(!Double.isNaN(result.upperDepth()) && result.upperDepth() >= result.lowerDepth(),
                label + ": upperDepth must not be NaN and must be >= lowerDepth, got " + result.upperDepth());
        if (result.state() != Epa.State.NO_INTERIOR_SEED) {
            require(Double.isFinite(result.upperDepth()),
                    label + ": upperDepth must be finite for state " + result.state());
        }
        require(Double.isFinite(result.normal().x())
                        && Double.isFinite(result.normal().y())
                        && Double.isFinite(result.normal().z()),
                label + ": normal components must be finite");
        require(result.expansions() >= 0 && result.vertexCount() >= 0
                        && result.edgeCount() >= 0 && result.faceCount() >= 0,
                label + ": counts must be non-negative");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
