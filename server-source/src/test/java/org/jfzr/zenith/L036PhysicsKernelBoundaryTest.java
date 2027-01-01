// 【模块职责】验证 Java Bounds3/SahBvh 与原生 C++ BVH 边界输入契约一致。
// 【上游入口与下游输出】独立回归入口调用 Java 几何类并经 ProcessBuilder 编译运行原生 boundary_test。
// 【线程模型与不变量】单线程隔离临时目录编译与清理；不触碰服务端持久化状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】同步更新 Java/C++ 边界用例后执行 build.py 与本类 main。

package org.jfzr.zenith;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.ConservativeAdvancement;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.Vec3;

public final class L036PhysicsKernelBoundaryTest {
    private L036PhysicsKernelBoundaryTest() {
    }

    public static void main(String[] args) throws Exception {
        verifyJavaInvalidInputs();
        verifyJavaValidEdgeCases();
        verifyJavaOverflowContracts();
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

    private static void verifyJavaOverflowContracts() {
        Vec3 huge = new Vec3(1e200, 0, 0);
        require(huge.norm() == 1e200 && huge.normalized().equals(Vec3.X), "Java huge Vec3 norm/normalized");
        Vec3 tiny = new Vec3(1e-200, 0, 0);
        require(tiny.norm() == 1e-200 && tiny.normalized().equals(Vec3.X), "Java tiny Vec3 norm/normalized");
        expectIllegalArg(Vec3.ZERO::normalized, "Java zero Vec3 normalized");

        List<Bounds3> largeBoxes = new ArrayList<>(32);
        for (int i = 0; i < 32; i++) {
            double base = i * 1e160;
            largeBoxes.add(new Bounds3(new Vec3(base, 0, 0), new Vec3(base + 1e155, 1e155, 1e155)));
        }
        SahBvh largeTree = new SahBvh(largeBoxes);
        SahBvh.Workspace largeWs = largeTree.workspace();
        Sweep largeSweep = new Sweep(new Vec3(-1e155, 5e154, 5e154), new Vec3(1e155, 0, 0), Vec3.ZERO, 5.0);
        SahBvh.Hit bvhHit = largeTree.nearest(largeSweep, largeWs);
        SahBvh.Hit linHit = largeTree.nearestLinear(largeSweep);
        require(bvhHit.id() == 0 && bvhHit.time() == 1.0, "Java large-scale BVH hit");
        require(bvhHit.id() == linHit.id() && bvhHit.time() == linHit.time(), "Java large-scale BVH/linear parity");
        require(bvhHit.nodeTests() > 1 && bvhHit.primitiveTests() < 32, "Java large-scale BVH hierarchy");

        Bounds3 extremeBox = new Bounds3(new Vec3(1e308, -1, -1), new Vec3(1.5e308, 1, 1));
        Sweep extremeSweep = new Sweep(new Vec3(-1e308, 0, 0), new Vec3(1e308, 0, 0), Vec3.ZERO, 5.0);
        require(extremeBox.entryTime(extremeSweep, 5.0) == 2.0, "Java extreme entryTime == 2.0");

        Convex unitBox = new Convex.Box(new Vec3(1, 1, 1));
        Convex.Motion m1 = new Convex.Motion(unitBox, Vec3.ZERO, new Vec3(1e308, 0, 0), Vec3.X, 0, 0);
        Convex.Motion m2 = new Convex.Motion(unitBox, new Vec3(10, 0, 0), new Vec3(-1e308, 0, 0), Vec3.X, 0, 0);
        ConservativeAdvancement.Result ccd = ConservativeAdvancement.firstContact(m1, m2, 1.0, 1e-6, 1e-9);
        require(ccd.state() == ConservativeAdvancement.State.POTENTIAL_CONTACT && ccd.time() == 0.0,
                "Java CCD velocity overflow potentialContact");
    }

    private static void verifyNativeBoundaryContract() throws Exception {
        Path repoRoot = resolveRepoRoot();
        Path geometryDir = repoRoot.resolve("physics_kernel/geometry");
        Path tempDir = Files.createTempDirectory("l036-bvh-boundary-");
        try {
            Path binary = tempDir.resolve("boundary-test");
            List<String> compileCmd = buildCompileCommand(geometryDir, binary);
            String compileOut = runProcess(compileCmd, repoRoot);
            require(Files.isExecutable(binary), "native binary not created: " + compileOut);

            String runOut = runProcess(List.of(binary.toString()), repoRoot);
            require(runOut.contains("BVH_BOUNDARY_OK"), "unexpected native output: " + runOut);
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static List<String> buildCompileCommand(Path geometryDir, Path binary) {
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
        cmd.add(geometryDir.resolve("epa.cpp").toString());
        cmd.add(geometryDir.resolve("orient3.cpp").toString());
        cmd.add(geometryDir.resolve("boundary_test.cpp").toString());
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

    private static String runProcess(List<String> command, Path workDir) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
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
