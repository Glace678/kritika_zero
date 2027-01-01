// 【模块职责】验证 LiveWaterPatches 的只读 sample 隔离、单调时间戳保护与极值速度归一化边界。
// 【上游入口与下游输出】直接构造 NavTerrain 与 LiveWaterPatches，断言驻留驱逐、回拨时钟与反冲结果。
// 【线程模型与不变量】单线程隔离测试夹具，不依赖数据库或外部网络，断言全部显式校验。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅覆盖 L040 生命周期与数值边界，不改动既有回归基线。

package org.jfzr.zenith;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.fluid.LiveWaterPatches;
import org.jfzr.physics.fluid.NavTerrain;
import org.jfzr.physics.fluid.ShallowWater;
import org.jfzr.physics.fluid.WaterInteraction;

public final class L040LiveWaterPatchesLifecycleTest {
    private static final long START = 1_000_000_000L;
    private static final long MIN_RESIDENCY_NANOS = 250_000_000L;
    private static final double MAX_CONTACT_SPEED = 12.0;
    private static int assertions;

    private L040LiveWaterPatchesLifecycleTest() {
    }

    public static void main(String[] args) throws Exception {
        testReadOnlySampleDoesNotPerturbEvictionOrder();
        testContactRefreshUpdatesOldestByLastContact();
        testRolledBackTimestampDoesNotRewindOrPrematurelyEvict();
        testRolledBackTimestampDoesNotLockResidencyAfterAdvance();
        testExtremeVelocityHypotOverflowProducesBoundedNonZeroReaction();
        testDamagedPatchEvictedImmediatelyAndReopenedCleanly();
        System.out.println("L040LiveWaterPatchesLifecycleTest PASS assertions=" + assertions);
    }

    private static List<Zone> makeWindowZones() {
        List<Zone> zones = new ArrayList<>();
        for (int start : new int[] {0, 64, 128}) {
            for (int z = 0; z < 3; z++) {
                for (int x = start; x < start + 3; x++) {
                    zones.add(unitZone("l040-water-test", x, z));
                }
            }
        }
        return zones;
    }

    private static Zone unitZone(String map, int x, int z) {
        double depth = 0.5;
        return new Zone(map, List.of(
                new Vec(x, depth, z),
                new Vec(x + 1, depth, z),
                new Vec(x + 1, depth, z + 1),
                new Vec(x, depth, z + 1)), 0.0, 1.2, 0.3);
    }

    private static Vec center(Zone zone) {
        Vec sw = zone.vertices().get(0);
        return new Vec(sw.x() + 0.5, 0.0, sw.z() + 0.5);
    }

    private static void testReadOnlySampleDoesNotPerturbEvictionOrder() {
        List<Zone> zones = makeWindowZones();
        Zone z1 = zones.get(0);
        Zone z2 = zones.get(9);
        Zone z3 = zones.get(18);
        LiveWaterPatches live = new LiveWaterPatches(NavTerrain.fromZones(zones), 2, MIN_RESIDENCY_NANOS);
        Vec vel = new Vec(4.0, 0.0, 0.0);

        live.advance(START);
        check(live.contact(z1, center(z1), vel, WaterInteraction.Action.STEP, START).isPresent(),
                "z1 admitted at START");
        check(live.contact(z2, center(z2), vel, WaterInteraction.Action.STEP, START + 200_000_000L).isPresent(),
                "z2 admitted at START+200ms");

        // z1 has now passed minResidencyNanos (250ms), while z2 has only been resident for 60ms.
        // A read-only sample(z1) must NOT refresh z1's LRU order or block z3 admission.
        check(live.sample(z1, center(z1)).isPresent(), "read-only sample(z1) succeeds");
        check(live.contact(z3, center(z3), vel, WaterInteraction.Action.STEP, START + 260_000_000L).isPresent(),
                "z3 admitted after z1 residency elapsed despite sample(z1)");
        check(live.stats().evictions() == 1 && live.stats().residentPatches() == 2,
                "exactly one eviction occurred");
        check(live.sample(z1, center(z1)).isEmpty(), "z1 evicted as true oldest resident");
        check(live.sample(z2, center(z2)).isPresent(), "z2 remains resident");
        check(live.sample(z3, center(z3)).isPresent(), "z3 is now resident");
    }

    private static void testContactRefreshUpdatesOldestByLastContact() {
        List<Zone> zones = makeWindowZones();
        Zone z1 = zones.get(0);
        Zone z2 = zones.get(9);
        Zone z3 = zones.get(18);
        LiveWaterPatches live = new LiveWaterPatches(NavTerrain.fromZones(zones), 2, MIN_RESIDENCY_NANOS);
        Vec vel = new Vec(4.0, 0.0, 0.0);

        live.advance(START);
        check(live.contact(z1, center(z1), vel, WaterInteraction.Action.STEP, START).isPresent(),
                "z1 admitted");
        check(live.contact(z2, center(z2), vel, WaterInteraction.Action.STEP, START + 50_000_000L).isPresent(),
                "z2 admitted");
        // Refresh z1 via real contact so z2 becomes the oldest resident by lastContact.
        check(live.contact(z1, center(z1), vel, WaterInteraction.Action.STEP, START + 200_000_000L).isPresent(),
                "z1 refreshed by contact");
        // At START+300ms, z2 has elapsed 250ms (>= minResidencyNanos) while z1 has elapsed 100ms.
        check(live.contact(z3, center(z3), vel, WaterInteraction.Action.STEP, START + 300_000_000L).isPresent(),
                "z3 admitted when refreshed z1 leaves z2 as oldest");
        check(live.sample(z2, center(z2)).isEmpty(), "z2 evicted as oldest by lastContact");
        check(live.sample(z1, center(z1)).isPresent(), "refreshed z1 retained");
        check(live.sample(z3, center(z3)).isPresent(), "z3 admitted");
    }

    private static void testRolledBackTimestampDoesNotRewindOrPrematurelyEvict() {
        List<Zone> zones = makeWindowZones();
        Zone z1 = zones.get(0);
        LiveWaterPatches live = new LiveWaterPatches(NavTerrain.fromZones(zones), 2, MIN_RESIDENCY_NANOS);
        Vec vel = new Vec(5.0, 0.0, 0.0);

        live.advance(START);
        check(live.contact(z1, center(z1), vel, WaterInteraction.Action.STEP, START + 1_000_000_000L).isPresent(),
                "z1 admitted at START+1s");
        // Contact with a rolled-back timestamp 10 seconds earlier must not rewind lastContact.
        check(live.contact(z1, center(z1), vel, WaterInteraction.Action.STEP, START - 9_000_000_000L).isPresent(),
                "rolled-back contact still processes on resident patch");

        live.advance(START + 1_100_000_000L);
        check(live.stats().evictions() == 0 && live.stats().residentPatches() == 1,
                "active patch not prematurely evicted on next advance after rolled-back contact");
        check(live.sample(z1, center(z1)).isPresent(), "z1 remains resident after advance");
    }

    private static void testRolledBackTimestampDoesNotLockResidencyAfterAdvance() {
        List<Zone> zones = makeWindowZones();
        Zone z1 = zones.get(0);
        Zone z2 = zones.get(9);
        Zone z3 = zones.get(18);
        LiveWaterPatches live = new LiveWaterPatches(NavTerrain.fromZones(zones), 2, MIN_RESIDENCY_NANOS);
        Vec vel = new Vec(4.0, 0.0, 0.0);

        live.advance(START);
        check(live.contact(z1, center(z1), vel, WaterInteraction.Action.STEP, START).isPresent(),
                "z1 admitted");
        check(live.contact(z2, center(z2), vel, WaterInteraction.Action.STEP, START + 50_000_000L).isPresent(),
                "z2 admitted");
        // Advance room clock past z1's minimum residency window.
        live.advance(START + 300_000_000L);
        // Even if a contact arrives with an older timestamp, monotonic baseline prevents protection lock-up.
        check(live.contact(z3, center(z3), vel, WaterInteraction.Action.STEP, START + 100_000_000L).isPresent(),
                "z3 admitted after advance elapsed minResidencyNanos despite rolled-back timestamp");
        check(live.sample(z1, center(z1)).isEmpty() && live.sample(z3, center(z3)).isPresent(),
                "z1 evicted and z3 admitted");
    }

    private static void testExtremeVelocityHypotOverflowProducesBoundedNonZeroReaction() {
        List<Zone> zones = makeWindowZones();
        Zone z1 = zones.get(0);
        LiveWaterPatches live = new LiveWaterPatches(NavTerrain.fromZones(zones), 2, 0L);
        live.advance(START);

        Vec diagonalExtreme = new Vec(Double.MAX_VALUE, 0.0, Double.MAX_VALUE);
        Optional<LiveWaterPatches.ContactResult> resultOpt = live.contact(
                z1, center(z1), diagonalExtreme, WaterInteraction.Action.SLIDE, START);
        check(resultOpt.isPresent(), "extreme diagonal velocity produces contact result");
        LiveWaterPatches.ContactResult result = resultOpt.orElseThrow();
        WaterInteraction.Exchange ex = result.exchange();
        check(Double.isFinite(ex.reactionX()) && Double.isFinite(ex.reactionY()),
                "extreme diagonal reaction is finite");
        check(ex.reactionX() < 0.0 && ex.reactionY() < 0.0,
                "extreme diagonal reaction is non-zero and opposes positive velocity");
        check(Math.abs(ex.reactionX() - ex.reactionY()) < 1e-9,
                "equal extreme components produce symmetric reaction");
        check(Double.isFinite(ex.fluidWorkJoules()) && ex.fluidWorkJoules() > 0.0,
                "extreme diagonal contact injects finite positive fluid work");

        // Splash velocity is 0.5 * clampedVelocity, so hypot(splash.vx, splash.vy) == 0.5 * MAX_CONTACT_SPEED.
        double splashSpeed = Math.hypot(ex.splash().vx(), ex.splash().vy());
        check(Double.isFinite(splashSpeed) && Math.abs(splashSpeed - 0.5 * MAX_CONTACT_SPEED) < 1e-9,
                "extreme diagonal velocity normalized to MAX_CONTACT_SPEED");

        // Also test negative single-axis extreme velocity and diagonal exceeding MAX_CONTACT_SPEED with maxAbs <= 12.
        live.clear();
        live.advance(START);
        Vec axisExtreme = new Vec(-Double.MAX_VALUE, 0.0, 0.0);
        LiveWaterPatches.ContactResult axisResult = live.contact(
                z1, center(z1), axisExtreme, WaterInteraction.Action.STEP, START).orElseThrow();
        check(Double.isFinite(axisResult.exchange().reactionX()) && axisResult.exchange().reactionX() > 0.0,
                "negative extreme x velocity produces finite positive reactionX");
        check(Math.abs(axisResult.exchange().reactionY()) < 1e-12,
                "zero z velocity produces zero reactionY");
        check(Math.abs(axisResult.exchange().splash().vx() + 0.5 * MAX_CONTACT_SPEED) < 1e-9,
                "negative extreme x velocity clamped to -MAX_CONTACT_SPEED");

        live.clear();
        live.advance(START);
        Vec moderateDiagonal = new Vec(10.0, 0.0, 10.0);
        LiveWaterPatches.ContactResult modResult = live.contact(
                z1, center(z1), moderateDiagonal, WaterInteraction.Action.STEP, START).orElseThrow();
        double modSplashSpeed = Math.hypot(modResult.exchange().splash().vx(), modResult.exchange().splash().vy());
        check(Math.abs(modSplashSpeed - 0.5 * MAX_CONTACT_SPEED) < 1e-9,
                "moderate diagonal (10, 10) with hypot > 12 is still clamped to MAX_CONTACT_SPEED");
    }

    private static void testDamagedPatchEvictedImmediatelyAndReopenedCleanly() throws Exception {
        List<Zone> zones = makeWindowZones();
        Zone z1 = zones.get(0);
        LiveWaterPatches live = new LiveWaterPatches(NavTerrain.fromZones(zones), 2, 0L);
        Vec vel = new Vec(5.0, 0.0, 1.0);
        live.advance(START);
        check(live.contact(z1, center(z1), vel, WaterInteraction.Action.SLIDE, START).isPresent(),
                "z1 admitted before fault injection");

        corruptResidentDepth(live, 0, Double.POSITIVE_INFINITY);
        live.advance(START + 50_000_000L);
        LiveWaterPatches.RuntimeStats afterEvict = live.stats();
        check(afterEvict.residentPatches() == 0 && afterEvict.evictions() == 1,
                "damaged patch is evicted immediately after ArithmeticException");
        check(live.sample(z1, center(z1)).isEmpty(), "evicted damaged patch is no longer sampled");

        long substepsAfterEvict = afterEvict.totalSubsteps();
        double discardedAfterEvict = afterEvict.discardedPatchSeconds();
        live.advance(START + 100_000_000L);
        LiveWaterPatches.RuntimeStats afterIdle = live.stats();
        check(afterIdle.residentPatches() == 0 && afterIdle.evictions() == 1
                && afterIdle.totalSubsteps() == substepsAfterEvict
                && afterIdle.discardedPatchSeconds() == discardedAfterEvict,
                "subsequent frames do not retry or discard time for evicted patch");

        check(live.contact(z1, center(z1), vel, WaterInteraction.Action.STEP, START + 120_000_000L).isPresent(),
                "fresh contact reopens a healthy patch for the same window");
        live.advance(START + 170_000_000L);
        check(live.stats().residentPatches() == 1 && live.stats().evictions() == 1
                && live.stats().totalSubsteps() > substepsAfterEvict,
                "reopened patch advances normally without eviction");
    }

    private static void corruptResidentDepth(LiveWaterPatches live, int residentIndex, double depth) throws Exception {
        Field residentsField = LiveWaterPatches.class.getDeclaredField("residents");
        residentsField.setAccessible(true);
        Map<?, ?> map = (Map<?, ?>) residentsField.get(live);
        Object resident = new ArrayList<>(map.values()).get(residentIndex);
        Field patchField = resident.getClass().getDeclaredField("patch");
        patchField.setAccessible(true);
        ShallowWater water = ((NavTerrain.Patch) patchField.get(resident)).water();
        Field currentField = ShallowWater.class.getDeclaredField("current");
        currentField.setAccessible(true);
        Object state = currentField.get(water);
        Field depthField = state.getClass().getDeclaredField("depth");
        depthField.setAccessible(true);
        ((double[]) depthField.get(state))[0] = depth;
    }

    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
