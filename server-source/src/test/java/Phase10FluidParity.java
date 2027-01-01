// 【职责】核对浅水网格边界与 Java/C++ 双精度水流的完整二进制快照。
// 【入口】无参数按原协议写标准输出；--check-native 另建临时目录编译并验两端。
// 【不变量】仍用 12 个网格、每个 480 步；严格浮点编译标志和所有原断言都保留。
// 【修改指南】分别跑原始二进制适配器与普通 MinGW 回归；文字不得混入快照。
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import org.jfzr.physics.fluid.ShallowWater;

/**
 * Binary parity workload for Java and independently compiled C++. Each snapshot writes IEEE-754
 * binary64 in big-endian order. All initial data and impulses use exactly representable dyadics.
 */
public final class Phase10FluidParity {
    private static final int WIDTH = 19;
    private static final int HEIGHT = 13;
    private static final int FIXTURES = 12;
    private static final int STEPS = 480;

    private Phase10FluidParity() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--check-native")) {
            verifyNativeParity();
            return;
        }
        try (DataOutputStream out = new DataOutputStream(System.out)) {
            for (int caseIndex = 0; caseIndex < FIXTURES; caseIndex++) {
                caseRun(caseIndex, out);
            }
        }
    }

    private static void caseRun(int caseIndex, DataOutputStream out) throws IOException {
        ShallowWater water = create(caseIndex);
        snapshot(water, out, 0.0);
        for (int step = 1; step <= STEPS; step++) {
            if (step % 37 == 0) {
                int x = 2 + step % 15;
                int y = 1 + (step / 3) % 10;
                water.impulse(x, y, 0x1.4p-7, -0x1.8p-8);
            }
            double dt = water.step(0x1.0p-6);
            if (step % 20 == 0) {
                snapshot(water, out, dt);
            }
        }
    }

    private static ShallowWater create(int caseIndex) {
        double[] bed = new double[WIDTH * HEIGHT];
        boolean[] mask = new boolean[bed.length];
        for (int index = 0; index < bed.length; index++) {
            int mixed = Math.floorMod(index * 7919 + caseIndex * 5693 + index * index, 513);
            bed[index] = (mixed - 256) * 0x1.0p-9;
            mask[index] = caseIndex % 2 == 0 || (index + caseIndex) % 11 != 0;
        }
        ShallowWater water = new ShallowWater(WIDTH, HEIGHT, 0x1.0p-2, 0x1.8p-2, bed, mask, caseIndex % 3 != 1);
        water.initializeLake(0x1.0p-3);
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                ShallowWater.Cell cell = water.cell(x, y);
                if (cell.depth() > 0x1.0p-5 && (x + y + caseIndex) % 3 == 0) {
                    water.setCell(x, y, cell.depth(), (y - 6) * 0x1.0p-11, (9 - x) * 0x1.0p-12);
                }
            }
        }
        return water;
    }

    private static void snapshot(ShallowWater water, DataOutputStream out, double dt) throws IOException {
        out.writeDouble(dt);
        out.writeDouble(water.volume());
        out.writeDouble(water.energy(0x1.0p-2));
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                ShallowWater.Cell cell = water.cell(x, y);
                out.writeDouble(cell.depth());
                out.writeDouble(cell.qx());
                out.writeDouble(cell.qy());
                if (water.active(x, y)) {
                    ShallowWater.Gradient gradient = water.gradient(x, y);
                    out.writeDouble(gradient.x());
                    out.writeDouble(gradient.y());
                }
            }
        }
    }

    private static int assertions;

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


    private static void verifyNativeParity() throws Exception {
        verifyJavaBoundaries();
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("physics_kernel/fluid/shallow_water.hpp"))) {
            root = root.getParent();
        }
        if (root == null) {
            throw new AssertionError("Cannot locate the fluid kernel");
        }
        Path work = Files.createTempDirectory("l036-physics-kernel-");
        try {
            verifyCompiledSources(root, work);
        } finally {
            try (var paths = Files.walk(work)) {
                for (Path entry : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(entry);
                }
            }
        }
        System.out.println("L036PhysicsKernelBoundaryTest PASS assertions=" + assertions);
    }

    private static void verifyCompiledSources(Path root, Path work) throws Exception {
        String compiler = System.getenv("CXX");
        if (compiler == null || compiler.isBlank()) {
            compiler = "g++";
        }
        Path nativeRoot = root.resolve("physics_kernel/fluid");
        String suffix = System.getProperty("os.name").startsWith("Windows") ? ".exe" : "";
        Path boundaries = work.resolve("fluid-boundaries" + suffix);
        Path parity = work.resolve("fluid-parity" + suffix);
        compile(compiler, nativeRoot.resolve("boundary_test.cpp"), boundaries);
        checked(List.of(boundaries.toString()), null);
        compile(compiler, nativeRoot.resolve("parity.cpp"), parity);

        Path classes = Files.createDirectory(work.resolve("classes"));
        String classpath = System.getProperty("java.class.path");
        Path source = root.resolve("server-source/src/test/java/Phase10FluidParity.java");
        checked(List.of("javac", "--release", "21", "-encoding", "UTF-8", "-cp", classpath,
                "-d", classes.toString(), source.toString()), null);
        Path javaOutput = work.resolve("java.bin");
        Path nativeOutput = work.resolve("cpp.bin");
        String freshClasspath = classes + java.io.File.pathSeparator + classpath;
        checked(List.of("java", "-XX:+PerfDisableSharedMem", "-Xmx384m", "-cp", freshClasspath,
                "Phase10FluidParity"), javaOutput);
        checked(List.of(parity.toString()), nativeOutput);
        check(Files.size(javaOutput) > 0 && Files.size(javaOutput) == Files.size(nativeOutput),
                "Java and C++ fluid output byte lengths differ or empty");
        check(Files.mismatch(javaOutput, nativeOutput) == -1, "Java and C++ fluid output differs");
    }

    private static void compile(String cxx, Path source, Path output) throws Exception {
        checked(List.of(cxx, "-std=c++20", "-O3", "-Wall", "-Wextra", "-Werror",
                "-ffp-contract=off", "-fno-fast-math", source.toString(), "-o", output.toString()), null);
    }

    private static void checked(List<String> command, Path output) throws Exception {
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT);
        if (output == null) {
            process.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        } else {
            process.redirectOutput(output.toFile());
        }
        int exit = process.start().waitFor();
        check(exit == 0, command.get(0) + " exited " + exit);
    }
}
