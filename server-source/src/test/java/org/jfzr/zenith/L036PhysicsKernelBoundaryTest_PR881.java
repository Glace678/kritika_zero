// 【模块职责】验证 Java 权威几何核边界契约，以及与 C++ geometry-cases 的对拍与 CLI 容错回归。
// 【上游入口与下游输出】调用 org.jfzr.physics.geometry.* 与可选本地 geometry-cases 二进制完成 GEO-01~GEO-08 验证。
// 【线程模型与不变量】单线程独立可执行测试；无外部网络/数据库依赖。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整几何异常语义或对拍格式时需同步更新断言。

package org.jfzr.zenith;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jfzr.physics.geometry.ConservativeAdvancement;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Epa;
import org.jfzr.physics.geometry.Gjk;
import org.jfzr.physics.geometry.Vec3;

public final class L036PhysicsKernelBoundaryTest_PR881 {
    private static final double GJK_TOL = 4e-13;
    private static final double CLEARANCE = 1e-11;

    private L036PhysicsKernelBoundaryTest_PR881() {
    }

    public static void main(String[] args) throws Exception {
        verifyJavaBoundaryContracts();
        String nativeCasesBin = resolveNativeBinary(args);
        if (nativeCasesBin != null && !nativeCasesBin.isEmpty()) {
            verifyNativeParityAndCliFaults(nativeCasesBin);
            System.out.println("L036PhysicsKernelBoundaryTest_PR881 passed (Java boundary + C++ parity & CLI faults)");
        } else {
            System.out.println("L036PhysicsKernelBoundaryTest_PR881 passed (Java boundary contracts)");
        }
    }

    private static String resolveNativeBinary(String[] args) {
        if (args != null && args.length > 0 && args[0] != null && !args[0].isBlank()) {
            return args[0];
        }
        return System.getProperty("jfzr.geometry.cases.bin", "");
    }

    private static void verifyJavaBoundaryContracts() {
        requireThrows(IllegalArgumentException.class, () -> new Vec3(Double.NaN, 0, 0), "GEO-01 Vec3 NaN");
        requireThrows(IllegalArgumentException.class, () -> new Vec3(0, Double.POSITIVE_INFINITY, 0), "GEO-01 Vec3 Inf");
        requireThrows(IllegalArgumentException.class, () -> new Convex.Box(new Vec3(-1, 0, 0)), "GEO-01 negative box");
        requireThrows(IllegalArgumentException.class,
                () -> new Convex.Capsule(Vec3.ZERO, Vec3.X, Double.NaN), "GEO-01 capsule NaN radius");
        requireThrows(IllegalArgumentException.class, () -> new Convex.Hull(List.of()), "GEO-01 empty hull");

        // 合法退化有限形状须放行
        Convex zeroBox = new Convex.Box(Vec3.ZERO);
        require(zeroBox.support(Vec3.X).equals(Vec3.ZERO), "GEO-01 zero box support");
        Convex pointCapsule = new Convex.Capsule(new Vec3(1, 2, 3), new Vec3(1, 2, 3), 0);
        require(pointCapsule.support(Vec3.X).equals(new Vec3(1, 2, 3)), "GEO-01 degenerate capsule");

        // GJK/EPA/CCD 边界
        requireThrows(IllegalArgumentException.class,
                () -> Gjk.distance(d -> Vec3.ZERO, Double.NaN), "GEO-04 GJK NaN tolerance");
        requireThrows(IllegalArgumentException.class,
                () -> Epa.penetration(d -> Vec3.ZERO,
                        new Gjk.Result(Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, List.of(Vec3.ZERO), 1),
                        Double.NaN),
                "GEO-06 EPA NaN tolerance");

        Gjk.Result zeroGjk = new Gjk.Result(
                Gjk.State.NEAR_OR_INTERSECTING, 0, 0, Vec3.ZERO, List.of(Vec3.ZERO), 1);
        Epa.Result noSeed = Epa.penetration(d -> Vec3.ZERO, zeroGjk, 1e-8);
        require(noSeed.state() == Epa.State.NO_INTERIOR_SEED, "GEO-06 degenerate seed returns NO_INTERIOR_SEED");

        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        Motion m1 = Motion.fixed(box, Vec3.ZERO);
        Motion m2 = Motion.fixed(box, new Vec3(0.5, 0, 0));
        Gjk.Support diff = Gjk.difference(m1, m2, 0);
        Gjk.Result gjk = Gjk.distance(diff, GJK_TOL);
        Epa.Result epa = Epa.penetration(diff, gjk, 5e-8);
        require(epa.state() == Epa.State.CONVERGED, "GEO-06 Java EPA converged");
        require(Math.abs(epa.lowerDepth() - 1.5) < 1e-6, "GEO-06 Java EPA depth");

        requireThrows(IllegalArgumentException.class,
                () -> ConservativeAdvancement.firstContact(m1, m2, Double.NaN, CLEARANCE, GJK_TOL),
                "GEO-05 CCD NaN duration");
    }

    private static void verifyNativeParityAndCliFaults(String bin) throws Exception {
        // 1. 合法几何对拍：场景 0 (分离盒) 与场景 1 (重叠盒)
        String validInput = "0 0.25 0.1 0\n1 0.2 0.05 0\n";
        ProcessResult okRun = runProcess(List.of(bin), validInput);
        require(okRun.exitCode == 0, "GEO-08 valid cases exit 0, got " + okRun.exitCode);
        String[] lines = okRun.stdout.trim().split("\\R");
        require(lines.length == 2, "GEO-08 expected 2 output lines");
        verifyBoxGapParity(lines[0]);

        // 2. 合法共面四点 --orient 精确返回 0
        String coplanarInput = "0 0 0 1 0 0 0 1 0 0.5 0.5 0\n0 0 0 1 0 0 0 1 0 0 0 1\n";
        ProcessResult orientOk = runProcess(List.of(bin, "--orient"), coplanarInput);
        require(orientOk.exitCode == 0, "GEO-03 valid --orient exit 0");
        require("0\n1".equals(orientOk.stdout.trim()), "GEO-03 --orient expected 0 and 1, got: " + orientOk.stdout);

        // 3. CLI 容错：非有限参数、未知场景、非有限 --orient 坐标均须非零退出且不崩溃 (非信号中止)
        assertCleanNonZeroExit(runProcess(List.of(bin), "99 0 0 0\n"), "GEO-08 unknown scenario");
        assertCleanNonZeroExit(runProcess(List.of(bin), "0 nan 0 0\n"), "GEO-08 NaN parameter");
        assertCleanNonZeroExit(runProcess(List.of(bin), "0 0 inf 0\n"), "GEO-08 Inf variation");
        assertCleanNonZeroExit(runProcess(List.of(bin, "--orient"), "nan 0 0 1 0 0 0 1 0 0 0 1\n"),
                "GEO-03/08 --orient NaN");
        assertCleanNonZeroExit(runProcess(List.of(bin, "--orient"), "0 0 0 1 0 0 0 1 0 0 0 inf\n"),
                "GEO-03/08 --orient Inf");
    }

    private static void verifyBoxGapParity(String cppLine) {
        Convex box = new Convex.Box(new Vec3(1, 1, 1));
        Motion m1 = Motion.fixed(box, Vec3.ZERO);
        Motion m2 = Motion.fixed(box, new Vec3(2.25, 0.1, 0));
        Gjk.Result javaGjk = Gjk.distance(Gjk.difference(m1, m2, 0), GJK_TOL);
        String[] cols = cppLine.trim().split("\\s+");
        double cppDistance = Double.parseDouble(cols[1]);
        require(Math.abs(javaGjk.distance() - cppDistance) < 1e-12,
                "Java/C++ GJK distance parity mismatch: java=" + javaGjk.distance() + " cpp=" + cppDistance);
    }

    private static void assertCleanNonZeroExit(ProcessResult result, String label) {
        require(result.exitCode != 0 && result.exitCode < 128,
                label + " must exit cleanly with non-zero code (not signal), got " + result.exitCode);
    }

    private record ProcessResult(int exitCode, String stdout, String stderr) {
    }

    private static ProcessResult runProcess(List<String> cmd, String stdin) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(cmd).start();
        try (OutputStreamWriter writer = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8)) {
            writer.write(stdin);
        }
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = process.waitFor(30, TimeUnit.SECONDS);
        require(finished, "process timed out: " + cmd);
        return new ProcessResult(process.exitValue(), stdout, stderr);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void requireThrows(Class<? extends Throwable> expected, Runnable action, String label) {
        try {
            action.run();
        } catch (Throwable error) {
            if (expected.isInstance(error)) {
                return;
            }
            throw new AssertionError(label + " threw unexpected " + error.getClass().getName(), error);
        }
        throw new AssertionError(label + " did not throw " + expected.getSimpleName());
    }
}
