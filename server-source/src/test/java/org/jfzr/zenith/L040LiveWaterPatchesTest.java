// 【模块职责】验证 LiveWaterPatches 在常驻水块发生不可恢复步进异常时自动驱逐并支持后续干净重建。
// 【上游入口与下游输出】构造 NavTerrain 与 LiveWaterPatches，注入受损水块并断言驱逐计数、隔离与重建推进。
// 【线程模型与不变量】单线程隔离测试夹具；受损水块被立即移除且 evictions 递增，健康水块与重入接触不受影响。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅追加边界用例，修改水块推进与驱逐逻辑后必须重跑本测试。

package org.jfzr.zenith;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.fluid.LiveWaterPatches;
import org.jfzr.physics.fluid.NavTerrain;
import org.jfzr.physics.fluid.ShallowWater;
import org.jfzr.physics.fluid.WaterInteraction;

public final class L040LiveWaterPatchesTest {
    private static int assertions;

    private L040LiveWaterPatchesTest() {
    }

    public static void main(String[] args) throws Exception {
        testCorruptedResidentPatchEvictedAndCleanlyReopened();
        System.out.println("L040LiveWaterPatchesTest PASS assertions=" + assertions);
    }

    private static void testCorruptedResidentPatchEvictedAndCleanlyReopened() throws Exception {
        List<Zone> zones = makeTwoWindowZones();
        Zone firstZone = zones.get(0);
        Zone secondZone = zones.get(4);
        LiveWaterPatches live = new LiveWaterPatches(NavTerrain.fromZones(zones), 2);
        long t0 = 1_000_000_000L;
        live.advance(t0);

        live.contact(firstZone, new Vec(0.5, 0.0, 0.5), new Vec(5.0, 0.0, 1.0),
                WaterInteraction.Action.SLIDE, t0).orElseThrow();
        live.contact(secondZone, new Vec(64.5, 0.0, 0.5), new Vec(5.0, 0.0, 1.0),
                WaterInteraction.Action.SLIDE, t0).orElseThrow();
        check(live.stats().residentPatches() == 2 && live.stats().evictions() == 0,
                "both water patches initially resident with zero evictions");

        // Corrupt the first resident patch so water.step() throws ArithmeticException.
        ShallowWater brokenWater = residentWater(live, 0);
        injectCellState(brokenWater, 0, -1.0, 0.0, 0.0);

        live.advance(t0 + 50_000_000L);
        LiveWaterPatches.RuntimeStats afterEvict = live.stats();
        check(afterEvict.evictions() == 1,
                "corrupted resident patch triggers eviction increment");
        check(afterEvict.residentPatches() == 1,
                "corrupted resident patch removed from resident map");
        check(afterEvict.totalSubsteps() > 0,
                "healthy sibling patch still advances during corrupted patch eviction");
        check(live.sample(firstZone, new Vec(0.5, 0.0, 0.5)).isEmpty(),
                "evicted zone is no longer resident");
        check(live.sample(secondZone, new Vec(64.5, 0.0, 0.5)).isPresent(),
                "healthy sibling zone remains resident");

        // Re-contacting the previously evicted zone must open a fresh, healthy patch and advance cleanly.
        long t1 = t0 + 100_000_000L;
        LiveWaterPatches.ContactResult reopened = live.contact(
                firstZone, new Vec(0.5, 0.0, 0.5), new Vec(4.0, 0.0, 0.0),
                WaterInteraction.Action.STEP, t1).orElseThrow();
        WaterInteraction.Normal normal = reopened.sample().normal();
        check(Double.isFinite(normal.x()) && Double.isFinite(normal.vertical()) && Double.isFinite(normal.y()),
                "reopened patch produces finite surface normal");
        check(live.stats().residentPatches() == 2,
                "reopened patch admitted back into residents");

        long substepsBeforeReopenAdvance = live.stats().totalSubsteps();
        live.advance(t1 + 50_000_000L);
        LiveWaterPatches.RuntimeStats afterReopenAdvance = live.stats();
        check(afterReopenAdvance.evictions() == 1,
                "reopened healthy patch does not trigger further evictions");
        check(afterReopenAdvance.residentPatches() == 2,
                "both patches remain resident after healthy advance");
        check(afterReopenAdvance.totalSubsteps() > substepsBeforeReopenAdvance,
                "reopened patch advances normally with positive substeps");
    }

    private static List<Zone> makeTwoWindowZones() {
        List<Zone> zones = new ArrayList<>();
        for (int start : new int[] {0, 64}) {
            for (int y = 0; y < 2; y++) {
                for (int x = start; x < start + 2; x++) {
                    zones.add(new Zone("l040-evict-test", List.of(
                            new Vec(x, 0.5, y), new Vec(x + 1, 0.5, y),
                            new Vec(x + 1, 0.5, y + 1), new Vec(x, 0.5, y + 1)),
                            0.0, 1.2, 0.3));
                }
            }
        }
        return zones;
    }

    private static ShallowWater residentWater(LiveWaterPatches live, int residentIndex) throws Exception {
        Field residentsField = LiveWaterPatches.class.getDeclaredField("residents");
        residentsField.setAccessible(true);
        Map<?, ?> map = (Map<?, ?>) residentsField.get(live);
        Object resident = new ArrayList<>(map.values()).get(residentIndex);
        Field patchField = resident.getClass().getDeclaredField("patch");
        patchField.setAccessible(true);
        NavTerrain.Patch patch = (NavTerrain.Patch) patchField.get(resident);
        return patch.water();
    }

    private static void injectCellState(ShallowWater water, int index, double depth, double qx, double qy)
            throws Exception {
        Field currentField = ShallowWater.class.getDeclaredField("current");
        currentField.setAccessible(true);
        Object state = currentField.get(water);
        Field depthField = state.getClass().getDeclaredField("depth");
        Field qxField = state.getClass().getDeclaredField("qx");
        Field qyField = state.getClass().getDeclaredField("qy");
        depthField.setAccessible(true);
        qxField.setAccessible(true);
        qyField.setAccessible(true);
        ((double[]) depthField.get(state))[index] = depth;
        ((double[]) qxField.get(state))[index] = qx;
        ((double[]) qyField.get(state))[index] = qy;
    }

    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
