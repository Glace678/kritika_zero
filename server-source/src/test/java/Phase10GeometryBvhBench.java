import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;
import org.jfzr.physics.geometry.Bounds3;
import org.jfzr.physics.geometry.Bounds3.Sweep;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.geometry.Vec3;

/** Reproducible mixed ray and finite AABB sweep scaling benchmark with a linear oracle. */
public final class Phase10GeometryBvhBench {
    private static final int QUERY_COUNT = 768;
    private static final int MEASURED_ROUNDS = 5;
    private static long checksum;

    private Phase10GeometryBvhBench() {
    }

    private record Workload(List<Bounds3> bounds, Sweep[] queries) {
    }

    private record Timings(long[] tree, long[] linear, long nodeTests, long leafTests, int hits) {
    }

    public static void main(String[] args) {
        runInvariants();
        boolean local = Arrays.asList(args).contains("local");
        LongSupplier timer = selectTimer(Arrays.asList(args).contains("cpu"));
        for (int size : new int[] {100, 1_000, 10_000, 50_000}) {
            Workload workload = workload(size, local);
            long before = System.nanoTime();
            SahBvh tree = new SahBvh(workload.bounds);
            long buildNanos = System.nanoTime() - before;
            SahBvh.Workspace workspace = tree.workspace();
            if (size == 100) {
                warmUpJit(tree, workspace, workload.queries);
            }
            for (int round = 0; round < 3; round++) {
                exercise(tree, workspace, workload.queries);
            }
            Timings timings = measure(tree, workspace, workload.queries, timer);
            print(size, buildNanos, timings);
        }
        if (checksum == 0) {
            throw new AssertionError("empty benchmark checksum");
        }
    }

    private static LongSupplier selectTimer(boolean cpu) {
        if (cpu) {
            var bean = ManagementFactory.getThreadMXBean();
            if (!bean.isCurrentThreadCpuTimeSupported()) {
                throw new UnsupportedOperationException("current-thread CPU clock is unavailable");
            }
            bean.setThreadCpuTimeEnabled(true);
            return bean::getCurrentThreadCpuTime;
        }
        return System::nanoTime;
    }

    private static void runInvariants() {
        Bounds3 repeated = new Bounds3(new Vec3(1, -1, -1), new Vec3(2, 1, 1));
        SahBvh tree = new SahBvh(java.util.Collections.nCopies(100, repeated));
        Sweep grazes = new Sweep(new Vec3(0, 1, 1), Vec3.X, Vec3.ZERO, 1);
        checkEquivalent(tree.nearest(grazes, tree.workspace()), tree.nearestLinear(grazes));
        if (tree.nearest(grazes, tree.workspace()).id() != 0) {
            throw new AssertionError("wrong tie resolution");
        }
        Sweep reverse = new Sweep(new Vec3(3, 1, 1), Vec3.X.times(-1), Vec3.ZERO, 1);
        if (tree.nearest(reverse, tree.workspace()).time() != 1) {
            throw new AssertionError("closed negative-direction slab");
        }
        SahBvh empty = new SahBvh(List.of());
        if (empty.nearest(grazes, empty.workspace()).found()) {
            throw new AssertionError("empty scene");
        }
    }

    private static Workload workload(int size, boolean local) {
        int width = 1;
        while (width * width * width < size) {
            width++;
        }
        List<Bounds3> bounds = new ArrayList<>(size);
        for (int index = 0; index < size; index++) {
            double x = (index % width) * 3 + jitter(index, 0);
            double y = ((index / width) % width) * 3 + jitter(index, 1);
            double z = (index / (width * width)) * 3 + jitter(index, 2);
            bounds.add(new Bounds3(new Vec3(x, y, z), new Vec3(x + 1, y + 1.3, z + 1.1)));
        }
        Sweep[] queries = new Sweep[QUERY_COUNT];
        for (int index = 0; index < queries.length; index++) {
            Bounds3 target = bounds.get((int) ((index * 57_667L + 17) % size));
            if (local) {
                queries[index] = makeLocalQuery(target, index);
            } else {
                queries[index] = makeQuery(target, index);
            }
        }
        return new Workload(bounds, queries);
    }

    private static double jitter(int index, int axis) {
        long value = (index * 48_271L + axis * 6_973L + 113) % 1_009;
        return value / 4_000.0;
    }

    private static Sweep makeLocalQuery(Bounds3 target, int index) {
        Vec3 center = target.min().plus(new Vec3(.5, .5, .5));
        Vec3 halfExtent = Vec3.ZERO;
        if ((index & 1) != 0) {
            halfExtent = new Vec3(.18, .21, .16);
        }
        return switch (index % 5) {
            case 0 -> new Sweep(center.plus(new Vec3(0, 0, -1.7)), new Vec3(0, 0, 1), halfExtent, 3);
            case 1 -> new Sweep(center.plus(new Vec3(-1.7, 0, 0)), Vec3.X, halfExtent, 3);
            case 2 -> new Sweep(center.plus(new Vec3(-.2, -.3, -1.7)), new Vec3(.15, .2, 1), halfExtent, 3);
            case 3 -> new Sweep(center.plus(new Vec3(-1.7, 1.4, 0)), Vec3.X, halfExtent, 3);
            default -> new Sweep(center.plus(new Vec3(0, -1.7, 0)), new Vec3(0, 1, 0), halfExtent, .7);
        };
    }

    private static Sweep makeQuery(Bounds3 target, int index) {
        Vec3 center = target.min().plus(new Vec3(.5, .5, .5));
        Vec3 halfExtent = Vec3.ZERO;
        if ((index & 1) != 0) {
            halfExtent = new Vec3(.18, .21, .16);
        }
        return switch (index % 5) {
            case 0 -> new Sweep(new Vec3(center.x(), center.y(), -3), new Vec3(0, 0, 1), halfExtent, 120);
            case 1 -> new Sweep(new Vec3(-3, center.y(), center.z()), Vec3.X, halfExtent, 120);
            case 2 -> new Sweep(new Vec3(center.x(), center.y(), -3), new Vec3(.15, .2, 1), halfExtent, 70);
            case 3 -> new Sweep(new Vec3(-3, center.y() + 1.3, center.z()), Vec3.X, halfExtent, 120);
            default -> new Sweep(new Vec3(center.x(), -3, center.z()), new Vec3(0, 1, 0), halfExtent, 4);
        };
    }

    private static void warmUpJit(SahBvh tree, SahBvh.Workspace workspace, Sweep[] queries) {
        for (int round = 0; round < 30; round++) {
            exercise(tree, workspace, queries);
        }
    }

    private static void exercise(SahBvh tree, SahBvh.Workspace workspace, Sweep[] queries) {
        for (Sweep query : queries) {
            SahBvh.Hit accelerated = tree.nearest(query, workspace);
            SahBvh.Hit linear = tree.nearestLinear(query);
            checkEquivalent(accelerated, linear);
            checksum += accelerated.id();
        }
    }

    private static Timings measure(SahBvh tree, SahBvh.Workspace workspace,
                                   Sweep[] queries, LongSupplier timer) {
        long[] treeSamples = new long[MEASURED_ROUNDS * queries.length];
        long[] linearSamples = new long[treeSamples.length];
        long nodeTests = 0;
        long leafTests = 0;
        int hits = 0;
        for (int round = 0; round < MEASURED_ROUNDS; round++) {
            for (int index = 0; index < queries.length; index++) {
                Sweep query = queries[(index + 53 * round) % queries.length];
                int sample = index + round * queries.length;
                long start = timer.getAsLong();
                SahBvh.Hit accelerated = tree.nearest(query, workspace);
                long middle = timer.getAsLong();
                SahBvh.Hit linear = tree.nearestLinear(query);
                long end = timer.getAsLong();
                treeSamples[sample] = middle - start;
                linearSamples[sample] = end - middle;
                checkEquivalent(accelerated, linear);
                nodeTests += accelerated.nodeTests();
                leafTests += accelerated.primitiveTests();
                if (accelerated.found()) {
                    hits++;
                }
            }
        }
        return new Timings(treeSamples, linearSamples, nodeTests, leafTests, hits);
    }

    private static void checkEquivalent(SahBvh.Hit accelerated, SahBvh.Hit linear) {
        if (accelerated.id() != linear.id() || accelerated.time() != linear.time()) {
            throw new AssertionError("BVH differs from linear oracle: " + accelerated + " / " + linear);
        }
    }

    private static void print(int size, long buildNanos, Timings timings) {
        int count = timings.tree.length;
        Arrays.sort(timings.tree);
        Arrays.sort(timings.linear);
        int p99 = (int) Math.ceil(count * .99) - 1;
        double treeMicros = timings.tree[p99] / 1000.0;
        double linearMicros = timings.linear[p99] / 1000.0;
        System.out.printf(Locale.ROOT, "%d,%d,%d,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f%n",
                size, count, timings.hits, buildNanos / 1e6, timings.nodeTests / (double) count,
                timings.leafTests / (double) count, treeMicros, linearMicros, linearMicros / treeMicros);
    }
}
