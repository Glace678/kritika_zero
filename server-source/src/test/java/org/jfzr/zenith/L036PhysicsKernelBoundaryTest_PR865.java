// 【模块职责】校验 Java 与 C++ ShallowWater 边界拒绝契约及常规流场逐比特一致性。
// 【上游入口与下游输出】直接驱动 org.jfzr.physics.fluid.ShallowWater 并编译运行 physics_kernel/fluid 核。
// 【线程模型与不变量】单线程隔离测试，临时编译产物写入系统临时目录并在结束时清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅校验双核边界与 parity 契约，不改动生产求解器。

package org.jfzr.zenith;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import org.jfzr.physics.fluid.ShallowWater;

public final class L036PhysicsKernelBoundaryTest_PR865 {
  private static int assertions;

  private L036PhysicsKernelBoundaryTest_PR865() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError(label);
    }
  }

  private static void expectIllegalArgument(Runnable action, String expectedMessage, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      if (!expectedMessage.equals(ex.getMessage())) {
        throw new AssertionError(
            label + ": expected '" + expectedMessage + "' got '" + ex.getMessage() + "'");
      }
      return;
    }
    throw new AssertionError(label + ": expected IllegalArgumentException");
  }

  private static void expectDimensionOverflow(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (ArithmeticException | IllegalArgumentException ex) {
      return;
    }
    throw new AssertionError(label + ": expected dimension overflow rejection");
  }

  private static void verifyJavaBoundaries() {
    double[] bed = {0.0, 0.0, 0.0, 0.0};
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, 5e-4, 0.5, bed), "Invalid patch geometry", "java dx=5e-4");
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, 0.5, 5e-4, bed), "Invalid patch geometry", "java dy=5e-4");
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, 1e-200, 1e-200, bed),
        "Invalid patch geometry",
        "java dx=dy=1e-200");
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, 1e200, 1e200, bed),
        "Invalid patch geometry",
        "java dx=dy=1e200");
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, Double.NaN, 1.0, bed),
        "Invalid patch geometry",
        "java dx=NaN");
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, Double.POSITIVE_INFINITY, 1.0, bed),
        "Invalid patch geometry",
        "java dx=+Inf");
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, 0.0, 1.0, bed), "Invalid patch geometry", "java dx=0.0");
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, -1.0, 1.0, bed), "Invalid patch geometry", "java dx=-1.0");
    expectIllegalArgument(
        () -> new ShallowWater(0, 2, 0.5, 0.5, bed), "Invalid patch geometry", "java width=0");
    expectDimensionOverflow(
        () -> new ShallowWater(Integer.MAX_VALUE, 2, 0.5, 0.5, bed),
        "java width=INT_MAX height=2");

    ShallowWater patch = new ShallowWater(2, 2, 0.5, 0.5, bed);
    expectIllegalArgument(
        () -> patch.setCell(0, 0, -0.1, 0.0, 0.0),
        "Negative depth or nonzero momentum in a numerically dry cell",
        "java negative depth");
    expectIllegalArgument(
        () -> patch.setCell(0, 0, 0.0, 0.1, 0.0),
        "Negative depth or nonzero momentum in a numerically dry cell",
        "java dry zero depth qx!=0");
    expectIllegalArgument(
        () -> patch.setCell(0, 0, 1e-10, 0.0, 0.1),
        "Negative depth or nonzero momentum in a numerically dry cell",
        "java dry tol depth qy!=0");

    ShallowWater minPatch = new ShallowWater(2, 2, 1e-3, 1e-3, bed);
    minPatch.initializeLake(0.5);
    check(
        Double.isFinite(minPatch.volume()) && minPatch.volume() > 0.0,
        "java dx=dy=1e-3 volume finite positive");

    ShallowWater widePatch = new ShallowWater(2, 2, 1e-3, 1e308, bed);
    widePatch.initializeLake(0.5);
    check(
        Double.isFinite(widePatch.volume()) && widePatch.volume() > 0.0,
        "java dx=1e-3 dy=1e308 volume finite positive");
  }

  private static Path locateRepoRoot() {
    Path current = Path.of("").toAbsolutePath();
    for (int depth = 0; depth < 6 && current != null; depth++) {
      if (Files.isRegularFile(current.resolve("physics_kernel/fluid/shallow_water.hpp"))) {
        return current;
      }
      current = current.getParent();
    }
    throw new AssertionError("Cannot locate repository root containing physics_kernel/fluid");
  }

  private static String resolveCompiler() {
    String env = System.getenv("CXX");
    if (env != null && !env.isBlank()) {
      return env;
    }
    return "g++";
  }

  private static void runChecked(List<String> command, Path stdoutTarget, String label)
      throws IOException, InterruptedException {
    ProcessBuilder pb = new ProcessBuilder(command);
    if (stdoutTarget != null) {
      pb.redirectOutput(stdoutTarget.toFile());
    }
    Path stderrFile = Files.createTempFile("l036-stderr-", ".log");
    pb.redirectError(stderrFile.toFile());
    try {
      Process process = pb.start();
      int exit = process.waitFor();
      if (exit != 0) {
        String err = Files.readString(stderrFile, StandardCharsets.UTF_8);
        throw new AssertionError(label + " failed with exit=" + exit + ": " + err);
      }
    } finally {
      Files.deleteIfExists(stderrFile);
    }
    assertions++;
  }

  private static List<String> cppCompileCommand(String cxx, Path source, Path output) {
    return List.of(
        cxx,
        "-std=c++20",
        "-O3",
        "-Wall",
        "-Wextra",
        "-Werror",
        "-ffp-contract=off",
        "-fno-fast-math",
        source.toString(),
        "-o",
        output.toString());
  }

  private static void verifyCppBoundaries(Path repoRoot, Path workDir, String cxx)
      throws IOException, InterruptedException {
    Path boundaryExe = workDir.resolve("boundary_test");
    runChecked(
        cppCompileCommand(
            cxx, repoRoot.resolve("physics_kernel/fluid/boundary_test.cpp"), boundaryExe),
        null,
        "compile C++ boundary_test.cpp");
    runChecked(List.of(boundaryExe.toString()), null, "run C++ boundary_test");
  }

  private static void verifyFluidParity(Path repoRoot, Path workDir, String cxx)
      throws IOException, InterruptedException {
    Path parityExe = workDir.resolve("parity");
    runChecked(
        cppCompileCommand(cxx, repoRoot.resolve("physics_kernel/fluid/parity.cpp"), parityExe),
        null,
        "compile C++ parity.cpp");

    Path parityClasses = Files.createDirectories(workDir.resolve("parity-classes"));
    String classpath = System.getProperty("java.class.path");
    runChecked(
        List.of(
            "javac",
            "--release",
            "21",
            "-encoding",
            "UTF-8",
            "-cp",
            classpath,
            "-d",
            parityClasses.toString(),
            repoRoot.resolve("server-source/src/test/java/Phase10FluidParity.java").toString()),
        null,
        "compile Phase10FluidParity.java");

    Path javaBin = workDir.resolve("java.bin");
    Path cppBin = workDir.resolve("cpp.bin");
    String combinedCp = parityClasses + System.getProperty("path.separator") + classpath;
    runChecked(
        List.of("java", "-XX:+PerfDisableSharedMem", "-Xmx384m", "-cp", combinedCp, "Phase10FluidParity"),
        javaBin,
        "run Phase10FluidParity");
    runChecked(List.of(parityExe.toString()), cppBin, "run C++ parity");

    long javaBytes = Files.size(javaBin);
    long cppBytes = Files.size(cppBin);
    check(javaBytes > 0 && javaBytes == cppBytes, "parity binary sizes match: " + javaBytes);
    long mismatch = Files.mismatch(javaBin, cppBin);
    check(mismatch == -1L, "Java Phase10FluidParity and C++ parity.cpp bit-exact mismatch=" + mismatch);
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    verifyJavaBoundaries();
    Path repoRoot = locateRepoRoot();
    String cxx = resolveCompiler();
    Path workDir = Files.createTempDirectory("l036-physics-kernel-");
    try {
      verifyCppBoundaries(repoRoot, workDir, cxx);
      verifyFluidParity(repoRoot, workDir, cxx);
    } finally {
      deleteTree(workDir);
    }
    System.out.println("L036PhysicsKernelBoundaryTest PASS assertions=" + assertions);
  }
}
