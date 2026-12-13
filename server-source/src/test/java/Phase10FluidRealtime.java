import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.locks.LockSupport;

import org.jfzr.physics.fluid.ShallowWater;

public final class Phase10FluidRealtime {
    private static final int HERTZ = 60;
    private static final long SECOND_NS = 1_000_000_000L;
    private static final int WARMUP_TICKS = 4000;

    private Phase10FluidRealtime() {
    }

    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        int ticks = args.length == 0 ? 600 : Integer.parseInt(args[0]);
        if (ticks < 60 || ticks > 3600) {
            throw new IllegalArgumentException("Specify 60–3600 measured ticks");
        }
        ShallowWater patch = Phase10FluidRegression.benchmarkPatch();
        double initialMass = patch.volume();
        for (int tick = -WARMUP_TICKS; tick < 0; tick++) {
            update(patch, tick);
        }
        run(patch, ticks, initialMass);
    }

    private static void run(ShallowWater patch, int ticks, double initialMass) {
        long[] service = new long[ticks];
        long[] releaseToComplete = new long[ticks];
        long[] releaseJitter = new long[ticks];
        long origin = System.nanoTime() + 5_000_000L;
        double checksum = 0.0;
        long finished = origin;
        int missed = 0;
        for (int tick = 0; tick < ticks; tick++) {
            long release = origin + tick * SECOND_NS / HERTZ;
            long deadline = origin + (tick + 1L) * SECOND_NS / HERTZ;
            await(release);
            long start = System.nanoTime();
            checksum += update(patch, tick);
            finished = System.nanoTime();
            service[tick] = finished - start;
            releaseToComplete[tick] = finished - release;
            releaseJitter[tick] = start - release;
            if (finished > deadline) {
                missed++;
            }
        }
        double massDrift = Math.abs(patch.volume() - initialMass) / initialMass;
        if (!Double.isFinite(checksum) || massDrift > 1e-12) {
            throw new AssertionError("Nonfinite snapshot or mass regression: " + massDrift);
        }
        double elapsed = (finished - origin) / (double) SECOND_NS;
        String format = "{\"case\":\"64x64_paced_60hz\",\"warmup\":%d,\"samples\":%d,"
                + "\"elapsed_to_final_completion_s\":%.9f,\"wall_ticks_per_s\":%.9f,"
                + "\"completion_span_ticks_per_s\":%.9f,\"missed_deadlines\":%d,"
                + "\"mass_drift\":%.17g,\"snapshot_checksum\":%.17g,%s,%s,%s}%n";
        double completionSpan = (finished - origin - releaseToComplete[0]) / (double) SECOND_NS;
        System.out.printf(format, WARMUP_TICKS, ticks, elapsed, ticks / elapsed,
                (ticks - 1) / completionSpan, missed, massDrift, checksum, stats("service", service),
                stats("release_to_complete", releaseToComplete), stats("release_jitter", releaseJitter));
    }

    private static void await(long time) {
        long remaining;
        while ((remaining = time - System.nanoTime()) > 0L) {
            LockSupport.parkNanos(remaining);
        }
    }

    private static double update(ShallowWater patch, int tick) {
        if (tick % 8 == 0) {
            patch.impulse(8 + Math.floorMod(tick, 48), 29, 0.0008, 0.0012);
        }
        Phase10FluidRegression.advanceBenchmark(patch, true);
        double checksum = 0.0;
        for (int y = 0; y < 64; y += 4) {
            for (int x = 0; x < 64; x += 4) {
                ShallowWater.Gradient gradient = patch.gradient(x, y);
                checksum += gradient.x() * (x + 1) + gradient.y() * (y + 1);
            }
        }
        return checksum;
    }

    private static String stats(String label, long[] samples) {
        double mean = Arrays.stream(samples).average().orElseThrow() / 1000.0;
        Arrays.sort(samples);
        int p50 = (int) Math.ceil(samples.length * 0.50) - 1;
        int p99 = (int) Math.ceil(samples.length * 0.99) - 1;
        return String.format("\"%s_us\":{\"mean\":%.6f,\"p50\":%.6f,\"p99\":%.6f,\"max\":%.6f}",
                label, mean, samples[p50] / 1000.0, samples[p99] / 1000.0, samples[samples.length - 1] / 1000.0);
    }
}
