import java.util.ArrayList;
import java.util.List;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Event;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.fluid.LiveWaterPatches;
import org.jfzr.physics.fluid.NavTerrain;
import org.jfzr.physics.fluid.WaterInteraction;

/** Directly exercises the same bounded production adapter used by the opt-in movement service. */
public final class Phase10FluidLiveRegression {
    private static final long START = 500_000_000L;

    private Phase10FluidLiveRegression() {
    }

    public static void main(String[] args) {
        List<Zone> zones = makeZones();
        LiveWaterPatches live = new LiveWaterPatches(NavTerrain.fromZones(zones), 2);
        testContactAndSamples(live, zones);
        testCapacityAndClock(live, zones);
        testMinimumResidencyProtection(zones);
        testSampleDoesNotPerturbEviction(zones);
        testZeroSpeedAndDryCellDoNotEvict(zones);
        testOverflowSafeImpulseClamping(zones);
        System.out.println("{\"case\":\"live_patch_adapter\",\"passed\":true,\"patch_cap\":2,"
                + "\"max_substeps_per_patch_per_advance\":4,\"snapshot_sample_cap\":256}");
    }

    private static List<Zone> makeZones() {
        List<Zone> zones = new ArrayList<>();
        for (int start : new int[] {0, 64, 128}) {
            for (int y = 0; y < 3; y++) {
                for (int x = start; x < start + 3; x++) {
                    zones.add(zone("real-release-shape-fixture", x, y));
                }
            }
        }
        return zones;
    }

    private static Zone zone(String map, int x, int y) {
        return zone(map, x, y, 0.4);
    }

    private static Zone zone(String map, int x, int y, double depth) {
        return new Zone(map, List.of(new Vec(x, depth, y), new Vec(x + 1, depth, y),
                new Vec(x + 1, depth, y + 1), new Vec(x, depth, y + 1)), 0.0, 1.2, 0.3);
    }

    private static void testContactAndSamples(LiveWaterPatches live, List<Zone> zones) {
        Zone start = zones.get(0);
        Vec point = point(start);
        Event enter = new Event(1, "enter", "splash", point, 0.4, 5.0);
        Event exit = new Event(1, "exit", "", point, 0.4, 0.0);
        check(live.sample(start, point).isEmpty(), "read path must not allocate");
        check(live.onEvent(exit, start, new Vec(5.0, 0.0, 1.0), START).isEmpty(), "exit must not allocate");
        check(live.stats().residentPatches() == 0, "initial capacity");
        live.advance(START);
        LiveWaterPatches.ContactResult splash = live.onEvent(enter, start, new Vec(5.0, 0.0, 1.0), START)
                .orElseThrow();
        check(splash.exchange().reactionX() < 0.0, "opposite reaction");
        check(splash.exchange().splash().x() == point.x(), "world-space splash");
        check(live.snapshot(0).isEmpty(), "zero snapshot budget");
        check(live.snapshot(3).size() == 3, "bounded snapshot");
        check(live.sample(start, point).isPresent(), "direct sample");
        check(live.stats().totalSubsteps() == 0, "contact must not silently advance a frame");
        live.advance(START + 16_666_666L);
        check(live.stats().totalSubsteps() == 0, "too-early clock event");
        live.advance(START + 20_000_000L);
        check(live.stats().totalSubsteps() > 0, "accepted movement clock");
        Vec elevated = new Vec(point.x(), 30.0, point.z());
        check(live.contact(start, elevated, new Vec(5.0, 0.0, 1.0), WaterInteraction.Action.AREA_SKILL, START)
                .isEmpty(), "contact requires authoritative wade envelope");
    }

    private static void testCapacityAndClock(LiveWaterPatches live, List<Zone> zones) {
        Zone second = zones.get(9);
        Zone third = zones.get(18);
        Vec velocity = new Vec(8.0, 0.0, -1.0);
        live.contact(second, point(second), velocity, WaterInteraction.Action.AREA_SKILL, START).orElseThrow();
        live.contact(third, point(third), velocity, WaterInteraction.Action.STEP, START).orElseThrow();
        check(live.stats().residentPatches() == 2 && live.stats().evictions() == 1, "bounded patch LRU");
        check(live.sample(zones.get(0), point(zones.get(0))).isEmpty(), "eviction removes lookup");
        check(live.sample(second, point(second)).isPresent(), "other resident remains");
        long previousSteps = live.stats().totalSubsteps();
        live.advance(START + 2_000_000_000L);
        long usedSteps = live.stats().totalSubsteps() - previousSteps;
        check(usedSteps > 0 && usedSteps <= 8, "two patches must not exceed four CFL substeps each");
        check(live.stats().discardedPatchSeconds() > 0.0, "time discarded explicitly");
        live.advance(START + 2_000_000_000L);
        check(live.stats().totalSubsteps() == previousSteps + usedSteps, "equal time must not double step");
        live.advance(START + 2_000_000_001L);
        check(live.stats().totalSubsteps() == previousSteps + usedSteps, "sub-frame updates must not double step");
        live.advance(START + 4_000_000_000L);
        check(live.stats().residentPatches() == 0 && live.stats().evictions() == 3, "idle eviction");
        live.clear();
        check(live.stats().totalSubsteps() == 0 && live.stats().discardedPatchSeconds() == 0.0, "room reset");
    }

    private static void testMinimumResidencyProtection(List<Zone> zones) {
        NavTerrain terrain = NavTerrain.fromZones(zones);
        boolean rejectedNegative = false;
        try {
            new LiveWaterPatches(terrain, 2, -1L);
        } catch (IllegalArgumentException expected) {
            rejectedNegative = true;
        }
        check(rejectedNegative, "negative minResidencyNanos must be rejected");

        LiveWaterPatches guarded = new LiveWaterPatches(terrain, 2, 250_000_000L);
        Zone first = zones.get(0);
        Zone second = zones.get(9);
        Zone third = zones.get(18);
        Vec velocity = new Vec(8.0, 0.0, -1.0);
        guarded.advance(START);
        check(guarded.contact(first, point(first), velocity, WaterInteraction.Action.STEP, START).isPresent(),
                "first window admitted");
        check(guarded.contact(second, point(second), velocity, WaterInteraction.Action.STEP, START + 10_000_000L)
                .isPresent(), "second window admitted");
        check(guarded.contact(third, point(third), velocity, WaterInteraction.Action.AREA_SKILL, START + 100_000_000L)
                .isEmpty(), "third window blocked while oldest resident is hot");
        check(guarded.contact(third, point(third), velocity, WaterInteraction.Action.STEP, START - 50_000_000L)
                .isEmpty(), "out-of-order timestamp cannot bypass residency protection");
        check(guarded.stats().evictions() == 0 && guarded.stats().residentPatches() == 2,
                "zero evictions during residency window");
        check(guarded.sample(third, point(third)).isEmpty(), "blocked window not allocated");

        check(guarded.contact(third, point(third), velocity, WaterInteraction.Action.STEP, START + 250_000_000L)
                .isPresent(), "third window admitted once residency elapses");
        check(guarded.stats().evictions() == 1 && guarded.stats().residentPatches() == 2,
                "oldest resident evicted after minResidencyNanos");
        check(guarded.sample(first, point(first)).isEmpty() && guarded.sample(third, point(third)).isPresent(),
                "eviction replaced oldest window with third window");

        guarded.advance(START + 4_000_000_000L);
        check(guarded.stats().residentPatches() == 0 && guarded.stats().evictions() == 3,
                "idle expiry frees capacity");
        check(guarded.contact(first, point(first), velocity, WaterInteraction.Action.STEP, START + 4_000_000_000L)
                .isPresent(), "new window admits immediately after idle expiry");
        check(guarded.stats().evictions() == 3 && guarded.stats().residentPatches() == 1,
                "no eviction needed when capacity is available");
    }

    private static void testSampleDoesNotPerturbEviction(List<Zone> zones) {
        NavTerrain terrain = NavTerrain.fromZones(zones);
        LiveWaterPatches guarded = new LiveWaterPatches(terrain, 2, 250_000_000L);
        Zone first = zones.get(0);
        Zone second = zones.get(9);
        Zone third = zones.get(18);
        Vec velocity = new Vec(3.0, 0.0, 0.0);

        check(guarded.contact(first, point(first), velocity, WaterInteraction.Action.STEP, START).isPresent(),
                "first window admitted");
        check(guarded.contact(second, point(second), velocity, WaterInteraction.Action.STEP, START + 100_000_000L)
                .isPresent(), "second window admitted");
        check(guarded.sample(first, point(first)).isPresent(),
                "sampling oldest resident must succeed");
        check(guarded.contact(second, point(second), velocity, WaterInteraction.Action.STEP, START + 50_000_000L)
                .isPresent(), "non-monotonic contact timestamp still interacts");

        check(guarded.contact(third, point(third), velocity, WaterInteraction.Action.STEP, START + 250_000_000L)
                .isPresent(), "sample() on oldest patch must not block admission once minResidencyNanos elapses");
        check(guarded.stats().evictions() == 1 && guarded.stats().residentPatches() == 2,
                "exactly one eviction after residency elapses");
        check(guarded.sample(first, point(first)).isEmpty(),
                "true oldest lastContact patch must be evicted despite prior sample()");
        check(guarded.sample(second, point(second)).isPresent() && guarded.sample(third, point(third)).isPresent(),
                "newer resident and newly admitted patch must remain");
    }

    private static void testZeroSpeedAndDryCellDoNotEvict(List<Zone> zones) {
        List<Zone> withDry = new ArrayList<>(zones);
        Zone dry = zone("real-release-shape-fixture", 192, 0, 0.0);
        withDry.add(dry);
        LiveWaterPatches live = new LiveWaterPatches(NavTerrain.fromZones(withDry), 2);
        Zone first = withDry.get(0);
        Zone second = withDry.get(9);
        Zone third = withDry.get(18);

        check(live.contact(first, point(first), Vec.ZERO, WaterInteraction.Action.STEP, START).isEmpty(),
                "zero velocity must return empty");
        check(live.stats().residentPatches() == 0 && live.stats().evictions() == 0,
                "zero velocity must not allocate a resident patch");
        check(live.contact(dry, point(dry), new Vec(3.0, 0.0, 0.0), WaterInteraction.Action.STEP, START).isEmpty(),
                "dry cell must return empty");
        check(live.stats().residentPatches() == 0 && live.stats().evictions() == 0,
                "dry cell must not allocate a resident patch");

        Vec velocity = new Vec(3.0, 0.0, 0.0);
        check(live.contact(first, point(first), velocity, WaterInteraction.Action.STEP, START).isPresent(),
                "admit first wet patch");
        check(live.contact(second, point(second), velocity, WaterInteraction.Action.STEP, START + 10_000_000L)
                .isPresent(), "admit second wet patch");

        check(live.contact(third, point(third), Vec.ZERO, WaterInteraction.Action.STEP, START + 20_000_000L)
                .isEmpty(), "zero velocity on third window must return empty");
        check(live.contact(third, point(third), new Vec(0.0, 5.0, 0.0), WaterInteraction.Action.STEP,
                START + 25_000_000L).isEmpty(), "vertical-only velocity must return empty");
        check(live.contact(dry, point(dry), velocity, WaterInteraction.Action.STEP, START + 30_000_000L)
                .isEmpty(), "dry window contact must return empty");
        check(live.stats().residentPatches() == 2 && live.stats().evictions() == 0,
                "zero-speed and dry-cell contacts must not evict active residents");
        check(live.sample(first, point(first)).isPresent() && live.sample(second, point(second)).isPresent(),
                "both active wet patches remain resident");
    }

    private static void testOverflowSafeImpulseClamping(List<Zone> zones) {
        NavTerrain terrain = NavTerrain.fromZones(zones);
        Zone start = zones.get(0);
        Vec point = point(start);

        LiveWaterPatches overflowPatches = new LiveWaterPatches(terrain, 2);
        LiveWaterPatches.ContactResult extreme = overflowPatches.contact(start, point,
                new Vec(Double.MAX_VALUE, 0.0, Double.MAX_VALUE), WaterInteraction.Action.SLIDE, START)
                .orElseThrow();
        double extremeWork = extreme.exchange().fluidWorkJoules();
        check(Double.isFinite(extremeWork) && extremeWork > 0.0,
                "Double.MAX_VALUE diagonal impulse must produce finite positive fluid work");

        LiveWaterPatches referencePatches = new LiveWaterPatches(terrain, 2);
        double diag = 12.0 / Math.sqrt(2.0);
        LiveWaterPatches.ContactResult reference = referencePatches.contact(start, point,
                new Vec(diag, 0.0, diag), WaterInteraction.Action.SLIDE, START)
                .orElseThrow();
        double refWork = reference.exchange().fluidWorkJoules();
        check(Math.abs(extremeWork - refWork) <= 1e-9 * Math.max(1.0, refWork),
                "Double.MAX_VALUE diagonal impulse must match 12.0 m/s diagonal fluid work");
        check(Math.abs(extreme.exchange().reactionX() - reference.exchange().reactionX()) <= 1e-9,
                "Double.MAX_VALUE diagonal reactionX must match 12.0 m/s diagonal reactionX");
        check(Math.abs(extreme.exchange().reactionY() - reference.exchange().reactionY()) <= 1e-9,
                "Double.MAX_VALUE diagonal reactionY must match 12.0 m/s diagonal reactionY");

        LiveWaterPatches normalPatches = new LiveWaterPatches(terrain, 2);
        LiveWaterPatches.ContactResult normalStep = normalPatches.contact(start, point,
                new Vec(3.0, 0.0, 0.0), WaterInteraction.Action.STEP, START)
                .orElseThrow();
        check(Double.isFinite(normalStep.exchange().fluidWorkJoules())
                && normalStep.exchange().fluidWorkJoules() > 0.0
                && normalStep.exchange().reactionX() < 0.0,
                "normal 3.0 m/s step must produce positive work and opposite reaction");
    }

    private static Vec point(Zone zone) {
        Vec southwest = zone.vertices().get(0);
        return new Vec(southwest.x() + 0.5, 0.0, southwest.z() + 0.5);
    }

    private static void check(boolean found, String message) {
        if (!found) {
            throw new AssertionError(message);
        }
    }
}
