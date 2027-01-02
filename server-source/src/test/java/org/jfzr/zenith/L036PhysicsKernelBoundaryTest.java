// 【模块职责】验证 Java Bounds3/SahBvh 与原生 C++ BVH 边界输入契约一致。
// 【上游入口与下游输出】独立回归入口调用 Java 几何类并经 ProcessBuilder 编译运行原生 boundary_test。
// 【线程模型与不变量】单线程隔离临时目录编译与清理；不触碰服务端持久化状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】同步更新 Java/C++ 边界用例后执行 build.py 与本类 main。

package org.jfzr.zenith;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Epa;
import org.jfzr.physics.geometry.Gjk;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.Vec3;

public final class L036PhysicsKernelBoundaryTest {
    private L036PhysicsKernelBoundaryTest() {
    }

    public static void main(String[] args) throws Exception {
        verifyJavaInvalidInputs();
        verifyJavaValidEdgeCases();
        verifyJavaExtremeScaleContracts();
        verifyNativeBoundaryContract();
        System.out.println("L036_PHYSICS_KERNEL_BOUNDARY_OK");
    }

    private static void verifyJavaInvalidInputs() {
        expectIllegalArg(() -> new Vec3(Double.NaN, 0, 0), "Vec3 NaN");
        expectIllegalArg(() -> new Vec3(0, Double.POSITIVE_INFINITY, 0), "Vec3 +Inf");
        expectIllegalArg(() -> new Vec3(0, 0, Double.NEGATIVE_INFINITY), "Vec3 -Inf");
        expectIllegalArg(() -> new Bounds3(new Vec3(2, 0, 0), new Vec3(1, 1, 1)), "inverted X");
        expectIllegalArg(() -> new Bounds3(new Vec3(0, 2, 0), new Vec3(1, 1, 1)), "inverted Y");
        expectIllegalArg(() -> new Bounds3(new Vec3(0, 0, 2), new Vec3(1, 1, 1)), "inverted Z");
        expectIllegalArg(() -> new Sweep(Vec3.ZERO, Vec3.X, Vec3.ZERO, -0.01), "negative duration");
        expectIllegalArg(() -> new Sweep(Vec3.ZERO, Vec3.X, Vec3.ZERO, Double.NaN), "NaN duration");
        expectIllegalArg(() -> new Sweep(Vec3.ZERO, Vec3.X, Vec3.ZERO, Double.POSITIVE_INFINITY), "Inf duration");
        expectIllegalArg(() -> new Sweep(Vec3.ZERO, Vec3.X, new Vec3(-0.1, 0, 0), 1.0), "negative halfExtent X");
        expectIllegalArg(() -> new Sweep(Vec3.ZERO, Vec3.X, new Vec3(0, -0.1, 0), 1.0), "negative halfExtent Y");
        expectIllegalArg(() -> new Sweep(Vec3.ZERO, Vec3.X, new Vec3(0, 0, -0.1), 1.0), "negative halfExtent Z");
    }

    private static void verifyJavaValidEdgeCases() {
        SahBvh empty = new SahBvh(List.of());
        SahBvh.Workspace emptyWs = empty.workspace();
        Sweep validSweep = new Sweep(Vec3.ZERO, Vec3.X, Vec3.ZERO, 3.5);
        SahBvh.Hit emptyHit = empty.nearest(validSweep, emptyWs);
        SahBvh.Hit emptyLinear = empty.nearestLinear(validSweep);
        require(emptyHit.id() == -1 && emptyHit.time() == 3.5, "empty BVH hit mismatch");
        require(emptyLinear.id() == -1 && emptyLinear.time() == 3.5, "empty linear hit mismatch");

        List<Bounds3> degenerate = List.of(
                new Bounds3(new Vec3(2, 0, 0), new Vec3(2, 0, 0)),
                new Bounds3(new Vec3(0, 0, 0), new Vec3(0, 0, 0)));
        SahBvh tree = new SahBvh(degenerate);
        SahBvh.Workspace ws = tree.workspace();
        Sweep staticOverlap = new Sweep(Vec3.ZERO, Vec3.ZERO, Vec3.ZERO, 0.0);
        SahBvh.Hit hit = tree.nearest(staticOverlap, ws);
        SahBvh.Hit linear = tree.nearestLinear(staticOverlap);
        require(hit.id() == 1 && hit.time() == 0.0, "degenerate static overlap failed");
        require(linear.id() == hit.id() && linear.time() == hit.time(), "degenerate linear equivalence failed");
    }

    private static void verifyJavaExtremeScaleContracts() {
        Convex sepBoxLarge = new Convex.Box(new Vec3(1e155, 1e155, 1e155));
        Gjk.Result sepLarge = Gjk.distance(Gjk.difference(
                Motion.fixed(sepBoxLarge, Vec3.ZERO), Motion.fixed(sepBoxLarge, new Vec3(1e160, 0, 0)), 0), 4e-13);
        require(sepLarge.state() == Gjk.State.SEPARATED
                && Math.abs(sepLarge.distance() - 9.9998e159) <= 1e147, "Java GJK 1e160 separated mismatch");

        Convex hugeBox = new Convex.Box(new Vec3(1e160, 1e160, 1e160));
        Gjk.Result ovLarge = Gjk.distance(Gjk.difference(
                Motion.fixed(hugeBox, Vec3.ZERO), Motion.fixed(hugeBox, new Vec3(0.5e160, 0, 0)), 0), 4e-13);
        require(ovLarge.state() == Gjk.State.NEAR_OR_INTERSECTING, "Java GJK 1e160 overlap mismatch");

        Convex tinyBox = new Convex.Box(new Vec3(1e-175, 1e-175, 1e-175));
        Gjk.Result sepTiny = Gjk.distance(Gjk.difference(
                Motion.fixed(tinyBox, Vec3.ZERO), Motion.fixed(tinyBox, new Vec3(1e-170, 0, 0)), 0), 1e-180);
        require(sepTiny.state() == Gjk.State.SEPARATED
                && Math.abs(sepTiny.distance() - 9.9998e-171) <= 1e-182, "Java GJK 1e-170 separated mismatch");

        Convex box120 = new Convex.Box(new Vec3(1e120, 1e120, 1e120));
        Gjk.Support sup120 = Gjk.difference(
                Motion.fixed(box120, Vec3.ZERO), Motion.fixed(box120, new Vec3(0.5e120, 0, 0)), 0);
        Gjk.Result gjk120 = Gjk.distance(sup120, 4e-13);
        Epa.Result epa120 = Epa.penetration(sup120, gjk120, 5e-8);
        require(epa120.state() == Epa.State.CONVERGED
                && Math.abs(epa120.lowerDepth() - 1.5e120) <= 1e108
                && Math.abs(epa120.normal().x() - 1.0) < 1e-9, "Java EPA 1e120 overlap mismatch");
    }

    private static void verifyNativeBoundaryContract() throws Exception {
        Path repoRoot = resolveRepoRoot();
        Path geometryDir = repoRoot.resolve("physics_kernel/geometry");
        Path tempDir = Files.createTempDirectory("l036-bvh-boundary-");
        try {
            Path binary = tempDir.resolve("boundary-test");
            String compileOut = runProcess(buildCompileCommand(geometryDir, binary, "boundary_test.cpp"), repoRoot, null);
            require(Files.isExecutable(binary), "native binary not created: " + compileOut);

            String runOut = runProcess(List.of(binary.toString()), repoRoot, null);
            require(runOut.contains("BVH_BOUNDARY_OK"), "unexpected native output: " + runOut);

            Path casesBin = tempDir.resolve("geometry-cases");
            String casesOut = runProcess(buildCompileCommand(geometryDir, casesBin, "cases.cpp"), repoRoot, null);
            require(Files.isExecutable(casesBin), "cases binary not created: " + casesOut);

            String orientInput = "0 0 0 1e120 0 0 0 1e120 0 0 0 1e120\n"
                    + "0 0 0 1e-120 0 0 0 1e-120 0 0 0 1e-120\n"
                    + "0 0 0 1e160 0 0 0 1e160 0 0 0 1e160\n"
                    + "0 0 0 1e150 0 0 0 1e-150 0 0 0 1e-150\n"
                    + "0 0 0 1e120 0 0 0 1e120 0 0.5e120 0.5e120 0\n";
            String orientOut = runProcess(List.of(casesBin.toString(), "--orient"), repoRoot, orientInput).trim();
            require("1\n1\n1\n1\n0".equals(orientOut.replace("\r\n", "\n")),
                    "native --orient extreme-scale parity mismatch: " + orientOut);
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static List<String> buildCompileCommand(Path geometryDir, Path binary, String entryFile) {
        String cxx = System.getenv("CXX");
        String compiler = (cxx == null || cxx.isBlank()) ? "g++" : cxx;
        List<String> cmd = new ArrayList<>();
        cmd.add(compiler);
        cmd.add("-std=c++20");
        cmd.add("-O1");
        cmd.add("-fsanitize=address,undefined");
        cmd.add("-Wall");
        cmd.add("-Wextra");
        cmd.add("-Werror");
        cmd.add(geometryDir.resolve("geometry.cpp").toString());
        cmd.add(geometryDir.resolve("bvh.cpp").toString());
        cmd.add(geometryDir.resolve("orient3.cpp").toString());
        cmd.add(geometryDir.resolve("epa.cpp").toString());
        cmd.add(geometryDir.resolve(entryFile).toString());
        cmd.add("-o");
        cmd.add(binary.toString());
        return cmd;
    }

    private static Path resolveRepoRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.isRegularFile(cwd.resolve("physics_kernel/geometry/boundary_test.cpp"))) {
            return cwd;
        }
        Path parent = cwd.getParent();
        if (parent != null && Files.isRegularFile(parent.resolve("physics_kernel/geometry/boundary_test.cpp"))) {
            return parent;
        }
        throw new AssertionError("Cannot locate physics_kernel/geometry/boundary_test.cpp from " + cwd);
    }

    private static String runProcess(List<String> command, Path workDir, String stdin)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        if (stdin != null) {
            try (OutputStreamWriter writer = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8)) {
                writer.write(stdin);
            }
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = process.waitFor();
        if (code != 0) {
            throw new AssertionError("Command failed (exit=" + code + "): " + command + "\n" + output);
        }
        return output;
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void expectIllegalArg(Runnable action, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException for: " + label);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
