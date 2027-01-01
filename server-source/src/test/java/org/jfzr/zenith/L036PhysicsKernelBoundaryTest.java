// 【模块职责】核对 Java/C++ 的 BVH、GJK、EPA、方向与相交几何契约。
// 【入口】默认编译原生几何边界；传入 geometry-cases 可执行文件时另跑完整双端数值与 CLI 对照。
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
import java.util.concurrent.TimeUnit;
import org.jfzr.physics.geometry.ConservativeAdvancement;
import org.jfzr.physics.geometry.Convex;
import org.jfzr.physics.geometry.Convex.Motion;
import org.jfzr.physics.geometry.Epa;
import org.jfzr.physics.geometry.Gjk;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.Vec3;

public final class L036PhysicsKernelBoundaryTest {
    private static final double GJK_TOL = 4e-13;
    private static final double CLEARANCE = 1e-11;

    private L036PhysicsKernelBoundaryTest() {
    }

    public static void main(String[] args) throws Exception {
        verifyJavaInvalidInputs();
        verifyJavaValidEdgeCases();
        verifyJavaBoundaryContracts();
        verifyNativeBoundaryContract();
        String cases = resolveNativeBinary(args);
        if (!cases.isEmpty()) {
            verifyNativeParityAndCliFaults(cases);
        }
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

    private static void verifyNativeBoundaryContract() throws Exception {
        Path repoRoot = resolveRepoRoot();
        Path geometryDir = repoRoot.resolve("physics_kernel/geometry");
        Path tempDir = Files.createTempDirectory("l036-bvh-boundary-");
        try {
            boolean windows = System.getProperty("os.name").startsWith("Windows");
            Path binary = tempDir.resolve(windows ? "boundary-test.exe" : "boundary-test");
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
        List<String> cmd = new ArrayList<>(List.of(compiler, "-std=c++20", "-O1",
                "-fsanitize=address,undefined", "-Wall", "-Wextra", "-Werror"));
        for (String source : List.of("geometry.cpp", "bvh.cpp", "orient3.cpp", "epa.cpp", "boundary_test.cpp")) {
            cmd.add(geometryDir.resolve(source).toString());
        }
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
        ProcessResult okRun = runCases(List.of(bin), validInput);
        require(okRun.exitCode == 0, "GEO-08 valid cases exit 0, got " + okRun.exitCode);
        String[] lines = okRun.stdout.trim().split("\\R");
        require(lines.length == 2, "GEO-08 expected 2 output lines");
        verifyBoxGapParity(lines[0]);

        // 2. 合法共面四点 --orient 精确返回 0
        String coplanarInput = "0 0 0 1 0 0 0 1 0 0.5 0.5 0\n0 0 0 1 0 0 0 1 0 0 0 1\n";
        ProcessResult orientOk = runCases(List.of(bin, "--orient"), coplanarInput);
        require(orientOk.exitCode == 0, "GEO-03 valid --orient exit 0");
        require(orientOk.stdout.lines().toList().equals(List.of("0", "1")), "GEO-03 --orient expected 0 and 1, got: " + orientOk.stdout);

        // 3. CLI 容错：非有限参数、未知场景、非有限 --orient 坐标均须非零退出且不崩溃 (非信号中止)
        assertCleanNonZeroExit(runCases(List.of(bin), "99 0 0 0\n"), "GEO-08 unknown scenario");
        assertCleanNonZeroExit(runCases(List.of(bin), "0 nan 0 0\n"), "GEO-08 NaN parameter");
        assertCleanNonZeroExit(runCases(List.of(bin), "0 0 inf 0\n"), "GEO-08 Inf variation");
        assertCleanNonZeroExit(runCases(List.of(bin, "--orient"), "nan 0 0 1 0 0 0 1 0 0 0 1\n"),
                "GEO-03/08 --orient NaN");
        assertCleanNonZeroExit(runCases(List.of(bin, "--orient"), "0 0 0 1 0 0 0 1 0 0 0 inf\n"),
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

    private static ProcessResult runCases(List<String> cmd, String stdin) throws IOException, InterruptedException {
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
