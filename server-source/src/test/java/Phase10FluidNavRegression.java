import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import org.jfzr.physics.fluid.NavTerrain;
import org.jfzr.physics.fluid.ShallowWater;
import org.jfzr.physics.fluid.WaterInteraction;

/**
 * Uses the server's unmodified navigation parser and verifies every surveyed cell in explicitly
 * closed windows. Missing maps are not implied by the inventory and cannot increase this count.
 */
public final class Phase10FluidNavRegression {
    private static final int REST_STEPS = 10_000;
    private static final int FORCED_STEPS = 500;

    private Phase10FluidNavRegression() {
    }

    private static final class Metrics {
        int patches;
        int cells;
        int forcedPatches;
        double maxRestDepthError;
        double maxRestSpeed;
        double maxDrift;
        double minForcedDepth = Double.POSITIVE_INFINITY;
    }

    private record Contact(int x, int y, double depth) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1 && args.length != 3) {
            throw new IllegalArgumentException("NAV_JSON [REQUIRED_MAPS REQUIRED_ZONES]");
        }
        Locale.setDefault(Locale.ROOT);
        NavTerrain terrain = NavTerrain.load(Path.of(args[0]));
        Map<String, Metrics> maps = new HashMap<>();
        for (NavTerrain.LayerKey key : terrain.layers()) {
            Metrics metrics = maps.computeIfAbsent(key.map(), ignored -> new Metrics());
            for (NavTerrain.Patch patch : terrain.cover(key, 32, 32)) {
                examine(patch, metrics);
            }
        }
        int totalCells = maps.values().stream().mapToInt(metrics -> metrics.cells).sum();
        if (totalCells != terrain.zoneCount() || maps.isEmpty()) {
            throw new AssertionError("Cover did not include every supplied tile once");
        }
        maps.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(Phase10FluidNavRegression::report);
        System.out.printf("{\"case\":\"real_nav_summary\",\"maps\":%d,\"zones\":%d,\"layers\":%d}%n",
                maps.size(), totalCells, terrain.layers().size());
        if (args.length == 3 && (maps.size() != Integer.parseInt(args[1])
                || totalCells != Integer.parseInt(args[2]))) {
            throw new AssertionError("Required complete real-map corpus is unavailable");
        }
    }

    private static void examine(NavTerrain.Patch patch, Metrics metrics) {
        ShallowWater water = patch.water();
        double initial = water.volume();
        metrics.patches++;
        metrics.cells += patch.activeCells();
        for (int step = 0; step < REST_STEPS; step++) {
            water.step(1.0 / 60.0);
        }
        Contact contact = inspectRest(water, patch.layer().level(), metrics);
        if (contact.depth() <= 1e-10) {
            return;
        }
        metrics.forcedPatches++;
        for (int step = 1; step <= FORCED_STEPS; step++) {
            if (step % 100 == 1) {
                WaterInteraction.contact(water, contact.x(), contact.y(), WaterInteraction.Action.SLIDE,
                        80.0, 7.0, 3.0, 1000.0);
            }
            double dt = water.step(1.0 / 60.0);
            water.dissipate(0.1, dt);
            double relative = Math.abs(water.volume() - initial) / initial;
            metrics.maxDrift = Math.max(metrics.maxDrift, relative);
            double minimum = verifyCells(water);
            metrics.minForcedDepth = Math.min(metrics.minForcedDepth, minimum);
        }
        if (!(metrics.maxDrift < 1e-10) || !(metrics.minForcedDepth >= 0.0)) {
            throw new AssertionError("Real terrain mass/positivity regression: " + patch.layer());
        }
    }

    private static Contact inspectRest(ShallowWater water, double level, Metrics metrics) {
        Contact contact = new Contact(0, 0, 0.0);
        for (int y = 0; y < water.height(); y++) {
            for (int x = 0; x < water.width(); x++) {
                if (water.active(x, y)) {
                    ShallowWater.Cell cell = water.cell(x, y);
                    recordRest(cell, level, metrics);
                    if (cell.depth() > contact.depth()) {
                        contact = new Contact(x, y, cell.depth());
                    }
                }
            }
        }
        if (!(metrics.maxRestDepthError < 1e-12) || !(metrics.maxRestSpeed < 1e-12)) {
            throw new AssertionError("Real terrain resting lake regression");
        }
        return contact;
    }

    private static void recordRest(ShallowWater.Cell cell, double level, Metrics metrics) {
        double error = Math.abs(cell.depth() - Math.max(0.0, level - cell.elevation()));
        metrics.maxRestDepthError = Math.max(metrics.maxRestDepthError, error);
        if (cell.depth() > 0.0) {
            double speed = Math.max(Math.abs(cell.qx()), Math.abs(cell.qy())) / cell.depth();
            metrics.maxRestSpeed = Math.max(metrics.maxRestSpeed, speed);
        }
    }

    private static double verifyCells(ShallowWater water) {
        double minimum = Double.POSITIVE_INFINITY;
        for (int y = 0; y < water.height(); y++) {
            for (int x = 0; x < water.width(); x++) {
                ShallowWater.Cell cell = water.cell(x, y);
                boolean inactiveWithWater = !water.active(x, y)
                        && (cell.depth() != 0.0 || cell.qx() != 0.0 || cell.qy() != 0.0);
                if (!Double.isFinite(cell.depth()) || !Double.isFinite(cell.qx())
                        || !Double.isFinite(cell.qy()) || inactiveWithWater) {
                    throw new AssertionError("Invalid water state on real terrain");
                }
                if (water.active(x, y)) {
                    minimum = Math.min(minimum, cell.depth());
                }
            }
        }
        return minimum;
    }

    private static void report(Map.Entry<String, Metrics> entry) {
        Metrics metrics = entry.getValue();
        if (metrics.forcedPatches == 0) {
            throw new AssertionError("No wet patch in " + entry.getKey());
        }
        String format = "{\"case\":\"real_nav\",\"map\":\"%s\",\"patches\":%d,\"zones\":%d,"
                + "\"forced_patches\":%d,\"rest_steps_per_patch\":%d,\"forced_steps_per_patch\":%d,"
                + "\"depth_error_m\":%.17g,\"speed_mps\":%.17g,\"mass_drift\":%.17g,\"min_depth_m\":%.17g}%n";
        String map = entry.getKey();
        if (!map.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Unexpected map name for JSON output");
        }
        System.out.printf(format, map, metrics.patches, metrics.cells, metrics.forcedPatches,
                REST_STEPS, FORCED_STEPS, metrics.maxRestDepthError, metrics.maxRestSpeed,
                metrics.maxDrift, metrics.minForcedDepth);
    }
}
