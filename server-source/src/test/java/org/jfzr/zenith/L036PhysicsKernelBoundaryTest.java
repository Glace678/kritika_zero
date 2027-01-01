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
import org.jfzr.physics.fluid.ShallowWater;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.Vec3;

public final class L036PhysicsKernelBoundaryTest {
    private L036PhysicsKernelBoundaryTest() {
    }

    public static void main(String[] args) throws Exception {
        verifyJavaInvalidInputs();
        verifyJavaValidEdgeCases();
        verifyNativeBoundaryContract();
        double[] javaHighMomentum = verifyJavaFluidBoundaries();
        verifyNativeFluidBoundaryContract(javaHighMomentum);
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

    private static double[] verifyJavaFluidBoundaries() {
        double[] bed = new double[4];
        ShallowWater thin = new ShallowWater(2, 2, 0.5, 0.5, bed);
        expectIllegalArg(() -> thin.setCell(0, 0, 1e-5, 1e305, 0.0), "Java thin water extreme qx");
        expectIllegalArg(() -> thin.setCell(0, 0, 1e-5, 0.0, 1e305), "Java thin water extreme qy");
        expectIllegalArg(() -> thin.setCell(0, 0, 1e-5, 1e200, 0.0), "Java thin water kinetic overflow");
        thin.setCell(0, 0, 1e-5, 0.0, 0.0);
        expectIllegalArg(() -> thin.impulse(0, 0, 1e305, 0.0), "Java thin water impulse overflow");
        expectIllegalArg(() -> thin.impulse(0, 0, 1e200, 0.0), "Java thin water impulse kinetic overflow");

        ShallowWater high = new ShallowWater(2, 2, 0.5, 0.5, bed);
        high.setCell(0, 0, 1e100, 1e160, 0.0);
        double energy = high.energy(0.0);
        double work = high.impulse(0, 0, 1e155, 0.0);
        double lost = high.dissipate(1.0, 0.5);
        require(Double.isFinite(energy) && energy > 0.0, "Java high momentum energy must be finite positive");
        require(Double.isFinite(work) && work > 0.0, "Java high momentum impulse must be finite positive");
        require(Double.isFinite(lost) && lost > 0.0, "Java high momentum dissipate must be finite positive");
        require(high.dissipate(0.0, 1.0) == 0.0, "Java dissipate factor==1 must return 0");
        double extremeLost = high.dissipate(1e10, 1.0);
        require(Double.isFinite(extremeLost) && extremeLost > 0.0, "Java dissipate factor==0 must be finite");
        require(high.cell(0, 0).qx() == 0.0 && high.cell(0, 0).qy() == 0.0, "Java dissipate factor==0 zeroes q");
        return new double[] {energy, work, lost};
    }

    private static void verifyNativeFluidBoundaryContract(double[] javaHighMomentum) throws Exception {
        Path repoRoot = resolveRepoRoot();
        Path fluidSource = repoRoot.resolve("physics_kernel/fluid/boundary_test.cpp");
        Path tempDir = Files.createTempDirectory("l036-fluid-boundary-");
        try {
            Path binary = tempDir.resolve("fluid-boundary-test");
            List<String> compileCmd = buildFluidCompileCommand(fluidSource, binary);
            String compileOut = runProcess(compileCmd, repoRoot);
            require(Files.isExecutable(binary), "native fluid binary not created: " + compileOut);

            String runOut = runProcess(List.of(binary.toString()), repoRoot);
            require(runOut.contains("shallow_water boundary_test PASS"), "unexpected native fluid output: " + runOut);
            double[] cppHighMomentum = parseHighMomentumLine(runOut);
            verifyUlpParity("energy", javaHighMomentum[0], cppHighMomentum[0]);
            verifyUlpParity("impulse", javaHighMomentum[1], cppHighMomentum[1]);
            verifyUlpParity("dissipate", javaHighMomentum[2], cppHighMomentum[2]);
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static List<String> buildFluidCompileCommand(Path fluidSource, Path binary) {
        String cxx = System.getenv("CXX");
        String compiler = (cxx == null || cxx.isBlank()) ? "g++" : cxx;
        return List.of(
                compiler,
                "-std=c++20",
                "-O1",
                "-fsanitize=address,undefined",
                "-Wall",
                "-Wextra",
                "-Werror",
                fluidSource.toString(),
                "-o",
                binary.toString());
    }

    private static double[] parseHighMomentumLine(String runOut) {
        for (String line : runOut.split("\\R")) {
            if (!line.startsWith("shallow_water high_momentum ")) {
                continue;
            }
            String[] tokens = line.trim().split("\\s+");
            double energy = parseTaggedDouble(tokens, "energy=");
            double impulse = parseTaggedDouble(tokens, "impulse=");
            double dissipate = parseTaggedDouble(tokens, "dissipate=");
            return new double[] {energy, impulse, dissipate};
        }
        throw new AssertionError("Missing shallow_water high_momentum summary line in:\n" + runOut);
    }

    private static double parseTaggedDouble(String[] tokens, String prefix) {
        for (String token : tokens) {
            if (token.startsWith(prefix)) {
                return Double.parseDouble(token.substring(prefix.length()));
            }
        }
        throw new AssertionError("Missing token with prefix: " + prefix);
    }

    private static void verifyUlpParity(String label, double javaValue, double cppValue) {
        double tolerance = 4.0 * Math.ulp(javaValue);
        double diff = Math.abs(javaValue - cppValue);
        require(Double.isFinite(cppValue) && diff <= tolerance,
                label + " ULP mismatch: java=" + javaValue + " cpp=" + cppValue + " diff=" + diff);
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
