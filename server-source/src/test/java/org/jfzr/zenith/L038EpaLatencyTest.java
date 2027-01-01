// 【模块职责】验证 EPA 最小堆选面、增量地平线重构与相对尺度容差的性能与正确性。
// 【上游入口与下游输出】直接驱动 Gjk/Epa 接口，输出热态延迟与拓扑/精度断言结果。
// 【线程模型与不变量】单线程离线测试；每次收敛必须满足欧拉公式 V-E+F=2 且无退化法线。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先构建 server-source 或编译 geometry 源码。

package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Epa;
import org.jfzr.physics.geometry.Gjk;
import org.jfzr.physics.geometry.Vec3;

/** L038 EPA 延迟、拓扑完整性与 P10 核心回归测试。 */
public final class L038EpaLatencyTest {
    private static final double STRICT_TOL = 1e-12;
    private static final double P10_TOL = 5e-8;
    private static final double MAX_WARM_LATENCY_MS = 10.0;
    private static final int WARMUP_RUNS = 20;
    private static final int BENCH_RUNS = 60;

    private L038EpaLatencyTest() {
    }

    public static void main(String[] args) {
        verifyOverlappingSpheres();
        verifyLargeOverlappingCapsules();
        verifyCoplanarZeroPenetrationBoxes();
        verifyPhase10CoreRegressions();
        System.out.println("L038EpaLatencyTest passed");
    }

    private static void verifyOverlappingSpheres() {
        Convex sphere = new Convex.Capsule(Vec3.ZERO, Vec3.ZERO, 1.0);
        checkTimedCase("sphere-axis-aligned", sphere, Vec3.ZERO,
                sphere, new Vec3(1.5, 0.0, 0.0), STRICT_TOL, 0.5, new Vec3(1.0, 0.0, 0.0));
        Vec3 offAxis = new Vec3(0.7, 0.5, 0.3);
        checkTimedCase("sphere-off-axis", sphere, Vec3.ZERO,
                sphere, offAxis, STRICT_TOL, 2.0 - offAxis.norm(), offAxis.normalized());
        Vec3 nearConcentric = new Vec3(0.05, 0.02, 0.01);
        checkTimedBracketCase("sphere-near-concentric", sphere, Vec3.ZERO,
                sphere, nearConcentric, STRICT_TOL, 2.0 - nearConcentric.norm());
        Vec3 i09Offset = new Vec3(0.01, 0.02, 0.03);
        checkTimedBracketCase("sphere-i09-near-concentric", sphere, Vec3.ZERO,
                sphere, i09Offset, STRICT_TOL, 2.0 - i09Offset.norm());
    }

    private static void verifyLargeOverlappingCapsules() {
        Convex largeCapsule = new Convex.Capsule(new Vec3(0, -100, 0), new Vec3(0, 100, 0), 50.0);
        checkTimedCase("large-capsule-aligned", largeCapsule, Vec3.ZERO,
                largeCapsule, new Vec3(60.0, 0.0, 0.0), STRICT_TOL, 40.0, new Vec3(1.0, 0.0, 0.0));
        Vec3 diagOffset = new Vec3(60.0, 20.0, 30.0);
        double radial = Math.hypot(diagOffset.x(), diagOffset.z());
        Vec3 radialDir = new Vec3(diagOffset.x() / radial, 0.0, diagOffset.z() / radial);
        checkTimedCase("large-capsule-offset", largeCapsule, Vec3.ZERO,
                largeCapsule, diagOffset, STRICT_TOL, 100.0 - radial, radialDir);
    }

    private static void verifyCoplanarZeroPenetrationBoxes() {
        Convex box = new Convex.Box(new Vec3(1.0, 1.0, 1.0));
        Gjk.Support support = Gjk.difference(
                Motion.fixed(box, Vec3.ZERO), Motion.fixed(box, new Vec3(2.0, 0.0, 0.0)), 0.0);
        Gjk.Result gjk = Gjk.distance(support, STRICT_TOL);
        Epa.Result epa = Epa.penetration(support, gjk, STRICT_TOL);
        if (epa.state() == Epa.State.CONVERGED) {
            assertEuler(epa, "coplanar-zero-penetration");
            if (epa.lowerDepth() < 0 || epa.upperDepth() > 1e-6) {
                throw new AssertionError("共面零穿透深度异常: " + epa);
            }
            return;
        }
        if (epa.state() != Epa.State.NO_INTERIOR_SEED && epa.state() != Epa.State.SEPARATED) {
            throw new AssertionError("共面零穿透返回了非预期状态: " + epa);
        }
    }

    private static void verifyPhase10CoreRegressions() {
        Convex box = new Convex.Box(new Vec3(1.0, 1.0, 1.0));
        Convex hull = boxHull(0.5, 0.8, 0.7);
        checkAccuracy("p10-box-hull", Motion.fixed(box, Vec3.ZERO),
                Motion.fixed(hull, new Vec3(1.35, 0.1, 0.1)), P10_TOL, 0.15, Vec3.X);

        Convex capA = new Convex.Capsule(new Vec3(0, -0.75, 0), new Vec3(0, 0.75, 0), 0.375);
        Convex capB = new Convex.Capsule(new Vec3(0, -0.5, 0), new Vec3(0, 0.5, 0), 0.525);
        checkAccuracy("p10-parallel-capsules", Motion.fixed(capA, Vec3.ZERO),
                Motion.fixed(capB, new Vec3(0.78, 0.2, 0.0)), P10_TOL, 0.12, Vec3.X);

        Convex rotBox = new Convex.Box(new Vec3(0.8, 1.2, 0.6));
        Motion first = new Motion(rotBox, Vec3.ZERO, Vec3.ZERO, new Vec3(0, 0, 1), 0.45, 0.0);
        Convex capC = new Convex.Capsule(new Vec3(0, -0.5, 0), new Vec3(0, 0.5, 0), 0.3);
        checkAccuracy("p10-rotated-box-capsule", first,
                Motion.fixed(capC, new Vec3(0, 0, 0.72)), P10_TOL, 0.18, new Vec3(0, 0, 1));
    }

    private static void checkTimedCase(String label, Convex first, Vec3 firstPos,
                                       Convex second, Vec3 secondPos, double tolerance,
                                       double expectedDepth, Vec3 expectedNormal) {
        Gjk.Support support = Gjk.difference(
                Motion.fixed(first, firstPos), Motion.fixed(second, secondPos), 0.0);
        Gjk.Result gjk = Gjk.distance(support, tolerance);
        Epa.Result result = null;
        for (int i = 0; i < WARMUP_RUNS; i++) {
            result = Epa.penetration(support, gjk, tolerance);
        }
        long startNs = System.nanoTime();
        for (int i = 0; i < BENCH_RUNS; i++) {
            result = Epa.penetration(support, gjk, tolerance);
        }
        double avgMs = (System.nanoTime() - startNs) / 1e6 / BENCH_RUNS;
        verifyConvergedResult(label, result, expectedDepth, expectedNormal);
        System.out.printf("%s: avg=%.3f ms, exp=%d, faces=%d, depth=[%.9f, %.9f]%n",
                label, avgMs, result.expansions(), result.faceCount(),
                result.lowerDepth(), result.upperDepth());
        if (avgMs >= MAX_WARM_LATENCY_MS) {
            throw new AssertionError(label + " 热态平均耗时超标: " + avgMs + " ms >= " + MAX_WARM_LATENCY_MS + " ms");
        }
    }

    private static void checkTimedBracketCase(String label, Convex first, Vec3 firstPos,
                                              Convex second, Vec3 secondPos, double tolerance,
                                              double expectedDepth) {
        Gjk.Support support = Gjk.difference(
                Motion.fixed(first, firstPos), Motion.fixed(second, secondPos), 0.0);
        Gjk.Result gjk = Gjk.distance(support, tolerance);
        Epa.Result result = null;
        for (int i = 0; i < WARMUP_RUNS; i++) {
            result = Epa.penetration(support, gjk, tolerance);
        }
        long startNs = System.nanoTime();
        for (int i = 0; i < BENCH_RUNS; i++) {
            result = Epa.penetration(support, gjk, tolerance);
        }
        double avgMs = (System.nanoTime() - startNs) / 1e6 / BENCH_RUNS;
        if (result == null
                || (result.state() != Epa.State.CONVERGED && result.state() != Epa.State.UNRESOLVED)) {
            throw new AssertionError(label + " 状态异常: " + result);
        }
        assertEuler(result, label);
        if (result.lowerDepth() - 1e-7 > expectedDepth || result.upperDepth() + 1e-7 < expectedDepth) {
            throw new AssertionError(label + " 穿透深度夹界偏差: expected=" + expectedDepth + ", got=" + result);
        }
        if (Math.abs(1.0 - result.normal().norm()) > 1e-12) {
            throw new AssertionError(label + " 法线未归一化: " + result.normal());
        }
        System.out.printf("%s: avg=%.3f ms, state=%s, exp=%d, faces=%d, depth=[%.9f, %.9f]%n",
                label, avgMs, result.state(), result.expansions(), result.faceCount(),
                result.lowerDepth(), result.upperDepth());
        if (avgMs >= MAX_WARM_LATENCY_MS) {
            throw new AssertionError(label + " 热态平均耗时超标: " + avgMs + " ms >= " + MAX_WARM_LATENCY_MS + " ms");
        }
    }

    private static void checkAccuracy(String label, Motion first, Motion second, double tolerance,
                                      double expectedDepth, Vec3 expectedNormal) {
        Gjk.Support support = Gjk.difference(first, second, 0.0);
        Gjk.Result gjk = Gjk.distance(support, 4e-13);
        Epa.Result result = Epa.penetration(support, gjk, tolerance);
        verifyConvergedResult(label, result, expectedDepth, expectedNormal);
    }

    private static void verifyConvergedResult(String label, Epa.Result result,
                                              double expectedDepth, Vec3 expectedNormal) {
        if (result == null || result.state() != Epa.State.CONVERGED) {
            throw new AssertionError(label + " 未收敛: " + result);
        }
        assertEuler(result, label);
        double depthSlack = Math.max(1e-7, 1e-7 * Math.max(1.0, expectedDepth));
        if (result.lowerDepth() - depthSlack > expectedDepth
                || result.upperDepth() + depthSlack < expectedDepth) {
            throw new AssertionError(label + " 穿透深度夹界偏差: expected=" + expectedDepth + ", got=" + result);
        }
        if (Math.abs(1.0 - result.normal().norm()) > 1e-12) {
            throw new AssertionError(label + " 法线未归一化: " + result.normal());
        }
        double alignment = Math.abs(result.normal().dot(expectedNormal));
        if (alignment <= 1.0 - 1e-5) {
            throw new AssertionError(label + " 法线方向偏差: alignment=" + alignment + ", got=" + result.normal());
        }
    }

    private static void assertEuler(Epa.Result result, String label) {
        int euler = result.vertexCount() - result.edgeCount() + result.faceCount();
        if (euler != 2 || result.faceCount() < 4) {
            throw new AssertionError(label + " 拓扑欧拉不变量破坏: euler=" + euler + ", result=" + result);
        }
    }

    private static Convex boxHull(double halfX, double halfY, double halfZ) {
        List<Vec3> corners = new ArrayList<>(8);
        for (int x = 1; x >= -1; x -= 2) {
            for (int y = 1; y >= -1; y -= 2) {
                for (int z = 1; z >= -1; z -= 2) {
                    corners.add(new Vec3(x * halfX, y * halfY, z * halfZ));
                }
            }
        }
        return new Convex.Hull(corners);
    }
}
