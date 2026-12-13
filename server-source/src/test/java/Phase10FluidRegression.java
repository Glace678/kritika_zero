import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

import org.jfzr.physics.fluid.ShallowWater;
import org.jfzr.physics.fluid.WaterInteraction;

/**
 * Independent acceptance harness for the server kernel: balanced lake, dry shoreline, paired
 * action reaction, mass budget, small-signal analytic wave, and a live two-dimensional benchmark.
 */
public final class Phase10FluidRegression {
    private static final int PROOF_STEPS = 10_000;
    private static final int LAKE_SIZE = 32;
    private static final int COAST_SIZE = 48;

    private Phase10FluidRegression() {
    }

    public static void main(String[] args) throws IOException {
        Locale.setDefault(Locale.ROOT);
        if (args.length == 1 && (args[0].equals("bench") || args[0].equals("bench-frame"))) {
            benchmark(args[0].equals("bench-frame"));
            return;
        }
        if (args.length != 1) {
            throw new IllegalArgumentException("Pass bench or an output directory");
        }
        Path output = Path.of(args[0]);
        Files.createDirectories(output);
        testLake(output);
        testCoast(output);
        testSmallSignalWave();
        testDamBreak(output);
        testContactAndGradient();
        testTangentialDiffusion();
        testNearDryCases();
    }

    private static void testLake(Path output) throws IOException {
        double[] bed = new double[LAKE_SIZE * LAKE_SIZE];
        for (int y = 0; y < LAKE_SIZE; y++) {
            for (int x = 0; x < LAKE_SIZE; x++) {
                int index = y * LAKE_SIZE + x;
                double uneven = 0.45 * Math.sin(0.9 * x) * Math.cos(0.7 * y);
                bed[index] = -0.4 + uneven;
                if (Math.hypot(x - 18.0, y - 17.0) <= 5.0 || x <= 1) {
                    bed[index] += 1.8;
                }
            }
        }
        double level = 0.65;
        ShallowWater patch = new ShallowWater(LAKE_SIZE, LAKE_SIZE, 0.3, 0.2, bed);
        patch.initializeLake(level);
        for (int step = 0; step < PROOF_STEPS; step++) {
            patch.step(1.0 / 60.0);
        }
        double maxError = 0.0;
        double maxVelocity = 0.0;
        try (PrintWriter sink = writer(output.resolve("lake.csv"))) {
            sink.println("x,y,bed_m,depth_m,equilibrium_depth_error_m,speed_linf_mps");
            for (int y = 0; y < LAKE_SIZE; y++) {
                for (int x = 0; x < LAKE_SIZE; x++) {
                    ShallowWater.Cell cell = patch.cell(x, y);
                    double error = lakeError(cell, level);
                    double velocity = speedLInfinity(cell);
                    maxError = Math.max(maxError, Math.abs(error));
                    maxVelocity = Math.max(maxVelocity, velocity);
                    sink.println(x + "," + y + "," + cell.elevation() + "," + cell.depth() + ","
                            + error + "," + velocity);
                }
            }
            check(!sink.checkError(), "failed to write lake CSV");
        }
        check(maxError < 1e-12 && maxVelocity < 1e-12, "lake at rest");
        System.out.printf("{\"case\":\"lake\",\"steps\":%d,\"error_m\":%.17g,\"speed_mps\":%.17g}%n",
                PROOF_STEPS, maxError, maxVelocity);
    }

    private static double lakeError(ShallowWater.Cell cell, double level) {
        return cell.depth() - Math.max(0.0, level - cell.elevation());
    }

    private static double speedLInfinity(ShallowWater.Cell cell) {
        if (cell.depth() == 0.0) {
            return 0.0;
        }
        return Math.max(Math.abs(cell.qx()), Math.abs(cell.qy())) / cell.depth();
    }

    private static ShallowWater coast() {
        double[] bed = new double[COAST_SIZE * COAST_SIZE];
        for (int y = 0; y < COAST_SIZE; y++) {
            for (int x = 0; x < COAST_SIZE; x++) {
                double beach = 0.025 * (x - 30) + 0.025 * Math.sin(y * 0.22);
                double island = 0.48 * Math.exp(-Math.pow((x - 19.0) / 3.0, 2)
                        - Math.pow((y - 29.0) / 4.5, 2));
                bed[y * COAST_SIZE + x] = beach + island;
            }
        }
        ShallowWater patch = new ShallowWater(COAST_SIZE, COAST_SIZE, 0.18, 0.18, bed);
        patch.initializeLake(0.0);
        return patch;
    }

    private static final class CoastStats {
        double seconds;
        double relativeDrift;
        double minDepth = Double.POSITIVE_INFINITY;
        double inputWork;
        double dragLoss;
        double maximumUnforcedIncrease;
        int wetAndDry;
        final byte[] evolution = new byte[COAST_SIZE * COAST_SIZE];
    }

    private static void testCoast(Path output) throws IOException {
        ShallowWater patch = coast();
        CoastStats stats = new CoastStats();
        double startMass = patch.volume();
        inspectCoast(patch, stats, true);
        try (PrintWriter series = writer(output.resolve("budget.csv"));
                PrintWriter snapshots = writer(output.resolve("coast.csv"))) {
            series.println("step,time_s,mass_m3,relative_drift,energy_per_density,actor_work,drag_loss");
            snapshots.println("step,x,y,wet,depth_m,surface_m,qx_m2ps,qy_m2ps");
            recordBudget(series, 0, patch, stats, startMass);
            recordCoast(snapshots, 0, patch);
            for (int step = 1; step <= PROOF_STEPS; step++) {
                simulateCoastStep(patch, stats, step);
                inspectCoast(patch, stats, false);
                double relativeDrift = Math.abs(patch.volume() - startMass) / startMass;
                stats.relativeDrift = Math.max(stats.relativeDrift, relativeDrift);
                if (step % 10 == 0) {
                    recordBudget(series, step, patch, stats, startMass);
                }
                if (step == 36 || step == 100 || step == 380) {
                    recordCoast(snapshots, step, patch);
                }
            }
            check(!series.checkError() && !snapshots.checkError(), "failed to write dynamics CSV");
        }
        check(stats.wetAndDry > 0, "shoreline must undergo both wetting and drying");
        check(stats.minDepth >= 0.0, "negative depth");
        check(stats.relativeDrift < 1e-10, "closed mass budget");
        check(stats.dragLoss > 0.0, "drag must dissipate measurable energy");
        check(stats.maximumUnforcedIncrease < 1e-9, "no resolved unforced discrete energy increase");
        printCoastResult(stats);
    }

    private static void printCoastResult(CoastStats stats) {
        String summary = "{\"case\":\"coast\",\"steps\":%d,\"max_relative_mass_drift\":%.17g,"
                + "\"minimum_depth_m\":%.17g,\"rewet_and_dried_cells\":%d,\"time_s\":%.17g,"
                + "\"drag_loss\":%.17g,\"input_work\":%.17g,\"max_unforced_energy_increase\":%.17g}%n";
        System.out.printf(summary, PROOF_STEPS, stats.relativeDrift, stats.minDepth, stats.wetAndDry,
                stats.seconds, stats.dragLoss, stats.inputWork, stats.maximumUnforcedIncrease);
    }

    private static void simulateCoastStep(ShallowWater patch, CoastStats stats, int step) {
        double initialEnergy = patch.energy(0.0);
        double stepWork = 0.0;
        if (step <= 40 || step % 280 == 0) {
            int x = 20 + step % 5;
            int y = 15 + step % 12;
            WaterInteraction.Exchange exchange = WaterInteraction.contact(patch, x, y,
                    WaterInteraction.Action.SLIDE, 80.0, 9.0, 2.0 * Math.sin(step), 1000.0);
            stepWork = exchange.fluidWorkJoules() / 1000.0;
            stats.inputWork += stepWork;
        }
        double dt = patch.step(1.0 / 60.0);
        stats.seconds += dt;
        stats.dragLoss += patch.dissipate(0.13, dt);
        if (stepWork == 0.0) {
            double increase = patch.energy(0.0) - initialEnergy;
            stats.maximumUnforcedIncrease = Math.max(stats.maximumUnforcedIncrease, increase);
        }
    }

    private static void inspectCoast(ShallowWater patch, CoastStats stats, boolean initial) {
        for (int y = 0; y < COAST_SIZE; y++) {
            for (int x = 0; x < COAST_SIZE; x++) {
                ShallowWater.Cell cell = patch.cell(x, y);
                check(Double.isFinite(cell.depth()) && Double.isFinite(cell.qx()) && Double.isFinite(cell.qy()),
                        "nonfinite shoreline state");
                stats.minDepth = Math.min(stats.minDepth, cell.depth());
                int index = y * COAST_SIZE + x;
                if (initial && cell.depth() <= 1e-8) {
                    stats.evolution[index] = 1;
                } else if (stats.evolution[index] == 1 && cell.depth() > 1e-5) {
                    stats.evolution[index] = 2;
                } else if (stats.evolution[index] == 2 && cell.depth() <= 1e-5) {
                    stats.evolution[index] = 3;
                    stats.wetAndDry++;
                }
            }
        }
    }

    private static void recordBudget(PrintWriter series, int step, ShallowWater patch, CoastStats stats,
            double initial) {
        double mass = patch.volume();
        series.println(step + "," + stats.seconds + "," + mass + "," + ((mass - initial) / initial)
                + "," + patch.energy(0.0) + "," + stats.inputWork + "," + stats.dragLoss);
    }

    private static void recordCoast(PrintWriter sink, int step, ShallowWater patch) {
        for (int y = 0; y < COAST_SIZE; y++) {
            for (int x = 0; x < COAST_SIZE; x++) {
                ShallowWater.Cell cell = patch.cell(x, y);
                sink.println(step + "," + x + "," + y + "," + (cell.depth() > 1e-6) + "," + cell.depth() + ","
                        + (cell.elevation() + cell.depth()) + "," + cell.qx() + "," + cell.qy());
            }
        }
    }

    private static void testSmallSignalWave() {
        double coarse = waveError(64);
        double fine = waveError(128);
        check(fine < 0.06 && fine < 0.64 * coarse, "linear standing wave solution / refinement");
        System.out.printf("{\"case\":\"linear_wave\",\"coarse_amplitude_relative_rms\":%.17g,"
                + "\"fine_amplitude_relative_rms\":%.17g}%n", coarse, fine);
    }

    private static double waveError(int width) {
        double dx = 1.0 / width;
        double amplitude = 1e-6;
        double stop = 0.35;
        double celerity = Math.sqrt(ShallowWater.GRAVITY);
        ShallowWater patch = new ShallowWater(width, 1, dx, dx, new double[width]);
        for (int x = 0; x < width; x++) {
            patch.setCell(x, 0, 1.0 + amplitude * Math.cos(Math.PI * (x + 0.5) * dx), 0.0, 0.0);
        }
        double time = 0.0;
        while (time < stop) {
            time += patch.step(stop - time);
        }
        double squared = 0.0;
        for (int x = 0; x < width; x++) {
            double exact = 1.0 + amplitude * Math.cos(Math.PI * (x + 0.5) * dx)
                    * Math.cos(Math.PI * celerity * stop);
            double difference = (patch.cell(x, 0).depth() - exact) / amplitude;
            squared += difference * difference;
        }
        return Math.sqrt(squared / width);
    }

    private static void testDamBreak(Path output) throws IOException {
        double stop = 0.12;
        try (PrintWriter numerical = writer(output.resolve("dam_break.csv"))) {
            numerical.println("count,x_m,time_s,h_m,q_m2ps");
            simulateDamBreak(160, stop, numerical);
            simulateDamBreak(320, stop, numerical);
            check(!numerical.checkError(), "failed to write dam-break CSV");
        }
    }

    private static void simulateDamBreak(int count, double stop, PrintWriter numerical) {
        double dx = 6.0 / count;
        ShallowWater patch = new ShallowWater(count, 1, dx, dx, new double[count]);
        for (int index = 0; index < count / 2; index++) {
            patch.setCell(index, 0, 1.0, 0.0, 0.0);
        }
        double time = 0.0;
        while (time < stop) {
            time += patch.step(stop - time);
        }
        for (int index = 0; index < count; index++) {
            ShallowWater.Cell cell = patch.cell(index, 0);
            double x = (index + 0.5) * dx - 3.0;
            numerical.println(count + "," + x + "," + time + "," + cell.depth() + "," + cell.qx());
        }
    }

    private static void testContactAndGradient() {
        ShallowWater patch = new ShallowWater(3, 3, 0.4, 0.6, new double[9]);
        for (int y = 0; y < patch.height(); y++) {
            for (int x = 0; x < patch.width(); x++) {
                patch.setCell(x, y, 0.4 + 0.09 * x - 0.12 * y, 0.0, 0.0);
            }
        }
        ShallowWater.Gradient gradient = patch.gradient(1, 1);
        check(Math.abs(gradient.x() - 0.225) < 1e-14, "normal x slope");
        check(Math.abs(gradient.y() + 0.2) < 1e-14, "normal y slope");
        double mass = patch.volume();
        double kineticBefore = 40.0 * 16.0;
        for (WaterInteraction.Action action : WaterInteraction.Action.values()) {
            patch.setCell(1, 1, 0.37, 0.0, 0.0);
            WaterInteraction.Exchange exchange = WaterInteraction.contact(patch, 1, 1, action,
                    80.0, 4.0, 0.0, 1000.0);
            double impulse = patch.cell(1, 1).qx() * 0.4 * 0.6 * 1000.0;
            check(Math.abs(exchange.reactionX() + impulse) < 1e-12, "action/reaction balance");
            double afterVelocity = 4.0 + exchange.reactionX() / 80.0;
            double kineticAfter = 40.0 * afterVelocity * afterVelocity + exchange.fluidWorkJoules();
            check(kineticAfter < kineticBefore, "inelastic exchange lost total kinetic energy");
            check(exchange.splash().position(0.07).vertical() > exchange.splash().vertical(),
                    "upward ballistic splash");
        }
        check(Math.abs(patch.volume() - mass) < 1e-14, "action or splash added mass");
        double before = patch.energy(0.0);
        double loss = patch.dissipate(0.5, 0.1);
        check(Math.abs((before - patch.energy(0.0)) - loss) < 1e-13, "drag work");
        System.out.println("{\"case\":\"coupling\",\"actions_verified\":3,\"passed\":true}");
    }

    private static void testTangentialDiffusion() {
        ShallowWater patch = new ShallowWater(2, 1, 1.0, 1.0, new double[2]);
        patch.setCell(0, 0, 1.0, 0.0, 1.0);
        patch.setCell(1, 0, 1.0, 0.0, -1.0);
        patch.step(0.01);
        check(patch.cell(0, 0).qy() < 1.0 && patch.cell(1, 0).qy() > -1.0,
                "equal depth, zero-normal-velocity face must still diffuse tangential shear");
        check(patch.volume() == 2.0, "closed box mass");
    }

    private static void testNearDryCases() {
        ShallowWater patch = new ShallowWater(3, 2, 0.12, 0.27, new double[] {0, 0, 0, -1, 1, 4});
        patch.setCell(0, 0, 1e-20, 0.0, 0.0);
        patch.setCell(0, 1, 1.0, 3.0, 0.5);
        double start = patch.volume();
        for (int sample = 0; sample < 120; sample++) {
            patch.step(0.02);
        }
        check(Math.abs(patch.volume() - start) < 1e-13, "mass at strongly near-dry interface");
        check(patch.cell(2, 1).depth() == 0.0, "very high island should stay dry");
        System.out.println("{\"case\":\"dry_edges_and_shear\",\"passed\":true}");
    }

    private static PrintWriter writer(Path file) throws IOException {
        return new PrintWriter(Files.newBufferedWriter(file));
    }

    static ShallowWater benchmarkPatch() {
        int count = 64 * 64;
        double[] bed = new double[count];
        for (int cell = 0; cell < count; cell++) {
            int x = cell % 64;
            int y = cell / 64;
            bed[cell] = 0.025 * Math.sin(y * 0.125) + 0.03 * Math.cos(x * 0.175);
        }
        ShallowWater patch = new ShallowWater(64, 64, 0.12, 0.12, bed);
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                double depth = 0.16 - bed[y * 64 + x] + 0.025 * Math.sin(0.23 * x + 0.19 * y);
                patch.setCell(x, y, depth, 0.03 * Math.sin(0.14 * x), 0.025 * Math.cos(0.23 * y));
            }
        }
        return patch;
    }

    private static void benchmark(boolean fullFrame) {
        ShallowWater patch = benchmarkPatch();
        double volume = patch.volume();
        int warmups = 4000;
        int iterations = 8000;
        double[] microseconds = new double[iterations];
        int sampledSubsteps = 0;
        for (int index = -warmups; index < iterations; index++) {
            if (index % 8 == 0) {
                int x = 8 + Math.floorMod(index, 48);
                patch.impulse(x, 29, 0.0008, 0.0012);
            }
            long start = System.nanoTime();
            int substeps = advanceBenchmark(patch, fullFrame);
            long nanos = System.nanoTime() - start;
            if (index >= 0) {
                microseconds[index] = nanos / 1000.0;
                sampledSubsteps += substeps;
            }
        }
        double average = Arrays.stream(microseconds).average().orElseThrow();
        Arrays.sort(microseconds);
        String workload = "64x64_forced_java";
        if (fullFrame) {
            workload = "64x64_forced_java_60hz_frame";
        }
        String format = "{\"case\":\"%s\",\"warmup\":%d,\"samples\":%d,\"substeps\":%d,"
                + "\"mean_us\":%.9g,\"p50_us\":%.9g,\"p95_us\":%.9g,\"p99_us\":%.9g,"
                + "\"max_us\":%.9g,\"mass_drift\":%.17g}%n";
        System.out.printf(format, workload, warmups, iterations, sampledSubsteps, average,
                microseconds[iterations / 2],
                microseconds[(int) (iterations * 0.95)], microseconds[(int) (iterations * 0.99)],
                microseconds[iterations - 1], Math.abs(patch.volume() - volume) / volume);
    }

    static int advanceBenchmark(ShallowWater patch, boolean fullFrame) {
        double remaining = 1.0 / 60.0;
        int substeps = 0;
        do {
            double dt = patch.step(remaining);
            check(dt > 0.0, "benchmark step must advance time");
            remaining -= dt;
            substeps++;
        } while (fullFrame && remaining > 1e-12);
        return substeps;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
