// 【模块职责】验证薄水高动量防溢出、大步长干湿陡坡稳定性及 LiveWaterPatches 单水块 CFL 异常隔离。
// 【上游入口与下游输出】直接驱动 ShallowWater、ShallowWaterFlux 与 LiveWaterPatches，输出断言结果。
// 【线程模型与不变量】单线程隔离夹具；验证零未捕获 ArithmeticException、零 NaN、水深非负与质量守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅追加边界用例，不得放宽既有守恒与非负断言。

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

public final class L040ShallowWaterCflStabilityTest {
    private static int assertions;

    private L040ShallowWaterCflStabilityTest() {
    }

    public static void main(String[] args) throws Exception {
        testThinWaterExtremeMomentumRejected();
        testThinWaterFluxOverflowRegularized();
        testLargeMomentumEnergyAndDissipate();
        testLargeDtAndSteepSlopeBoundaries();
        testSafeDepthAndLakeBounds();
        testExtremeGradientNormalFallback();
        testLiveWaterPatchCflExceptionIsolation();
        System.out.println("L040ShallowWaterCflStabilityTest PASS assertions=" + assertions);
    }

    private static void testThinWaterExtremeMomentumRejected() {
        ShallowWater patch = new ShallowWater(3, 3, 0.5, 0.5, new double[9]);
        expectIllegalArgument(
                () -> patch.setCell(1, 1, 1e-9, 1e300, 0.0),
                "Extreme momentum in thin water cell",
                "setCell rejects h=1e-9 qx=1e300");
        check(patch.cell(1, 1).depth() == 0.0 && patch.cell(1, 1).qx() == 0.0,
                "rejected setCell leaves cell unchanged");

        patch.setCell(1, 1, 1e-9, 0.0, 0.0);
        expectIllegalArgument(
                () -> patch.impulse(1, 1, 1e300, 0.0),
                "Nonfinite fluid input",
                "impulse rejects extreme thin-water momentum");
        check(patch.cell(1, 1).qx() == 0.0 && patch.cell(1, 1).qy() == 0.0,
                "rejected impulse leaves momentum unchanged");
    }

    private static void testThinWaterFluxOverflowRegularized() throws Exception {
        for (boolean symmetric : new boolean[] {true, false}) {
            ShallowWater patch = new ShallowWater(4, 4, 0.5, 0.5, new double[16], null, symmetric);
            patch.initializeLake(0.2);
            injectCellState(patch, 5, 1e-9, 1e300, -1e300);
            double dt = patch.step(1.0 / 60.0);
            check(Double.isFinite(dt) && dt > 0.0, "step succeeds after flux regularization");
            assertGridFiniteAndNonNegative(patch, "thin-water flux regularization symmetric=" + symmetric);
        }
    }

    private static void testLargeMomentumEnergyAndDissipate() throws Exception {
        ShallowWater thin = new ShallowWater(2, 2, 0.5, 0.5, new double[4]);
        expectIllegalArgument(
                () -> thin.setCell(0, 0, 1.0, 1e200, 0.0),
                "Extreme momentum in thin water cell",
                "setCell rejects kinetic overflow for depth=1.0 qx=1e200");

        ShallowWater deep = new ShallowWater(2, 2, 0.5, 0.5, new double[4]);
        expectIllegalArgument(
                () -> deep.setCell(0, 0, 1e100, 1e200, 0.0),
                "Depth or surface elevation exceeds safe limit",
                "setCell rejects depth=1e100 above MAX_SAFE_DEPTH");
        injectCellState(deep, 0, 1e100, 1e200, 0.0);
        double deepEnergy = deep.energy(0.0);
        check(Double.isFinite(deepEnergy) && deepEnergy > 0.0,
                "energy finite when qx=1e200 depth=1e100 without intermediate qx*qx overflow");
        double zeroDragLoss = deep.dissipate(0.0, 0.1);
        check(zeroDragLoss == 0.0, "zero drag returns 0 without NaN");
        double dragLoss = deep.dissipate(0.5, 0.1);
        check(Double.isFinite(dragLoss) && dragLoss > 0.0, "dissipate finite for qx=1e200 depth=1e100");

        ShallowWater injected = new ShallowWater(2, 2, 0.5, 0.5, new double[4]);
        injectCellState(injected, 0, 1.0, 1e200, 0.0);
        double injectedEnergy = injected.energy(0.0);
        check(Double.isFinite(injectedEnergy) && !Double.isNaN(injectedEnergy),
                "energy finite without NaN for injected qx=1e200");
        double noDrag = injected.dissipate(0.0, 0.1);
        check(noDrag == 0.0 && !Double.isNaN(noDrag), "dissipate(0, dt) avoids Infinity*0 NaN");
        double fullDamp = injected.dissipate(1e6, 1.0);
        check(Double.isFinite(fullDamp) && !Double.isNaN(fullDamp), "forced dissipate finite without NaN");
        check(injected.cell(0, 0).qx() == 0.0 && injected.cell(0, 0).qy() == 0.0,
                "forced dissipate zeroes momentum");
    }

    private static void testLargeDtAndSteepSlopeBoundaries() {
        double[] bed = new double[36];
        for (int y = 0; y < 6; y++) {
            for (int x = 0; x < 6; x++) {
                bed[y * 6 + x] = x * 2.5 + (y == 3 ? 4.0 : 0.0);
            }
        }
        for (boolean symmetric : new boolean[] {true, false}) {
            ShallowWater patch = new ShallowWater(6, 6, 0.4, 0.4, bed, null, symmetric);
            patch.initializeLake(5.5);
            patch.setCell(0, 1, 5.5, 12.0, -3.0);
            double startVolume = patch.volume();
            for (double cap : new double[] {10.0, 1000.0}) {
                for (int i = 0; i < 16; i++) {
                    double dt = patch.step(cap);
                    check(Double.isFinite(dt) && dt > 0.0, "large dt step positive finite");
                }
            }
            assertGridFiniteAndNonNegative(patch, "steep slope symmetric=" + symmetric);
            double drift = Math.abs(patch.volume() - startVolume) / startVolume;
            check(drift < 1e-10, "mass conserved on steep dry/wet boundary symmetric=" + symmetric);
        }
    }

    private static void testSafeDepthAndLakeBounds() {
        ShallowWater extreme = new ShallowWater(2, 2, 0.5, 0.5, new double[] {Double.MAX_VALUE, 0.0, 0.0, 0.0});
        expectIllegalArgument(
                () -> extreme.setCell(1, 0, 1e160, 0.0, 0.0),
                "Depth or surface elevation exceeds safe limit",
                "setCell rejects 1e160 pressure-overflow depth");
        expectIllegalArgument(
                () -> extreme.setCell(0, 0, 1e300, 0.0, 0.0),
                "Depth or surface elevation exceeds safe limit",
                "setCell rejects bed+depth overflow");
        expectIllegalArgument(
                () -> extreme.setCell(1, 0, 1e6 + 1.0, 0.0, 0.0),
                "Depth or surface elevation exceeds safe limit",
                "setCell rejects depth above MAX_SAFE_DEPTH");
        check(extreme.cell(0, 0).depth() == 0.0 && extreme.cell(1, 0).depth() == 0.0,
                "rejected setCell calls leave grid state intact");

        ShallowWater lake = new ShallowWater(2, 2, 0.5, 0.5, new double[] {0.0, -1e308, 0.0, 0.0});
        lake.setCell(0, 0, 1.25, 0.5, -0.25);
        expectIllegalArgument(
                () -> lake.initializeLake(1e308),
                "Lake depth exceeds safe limit",
                "initializeLake(1e308) with bed=-1e308 rejects Infinity depth");
        check(lake.cell(0, 0).depth() == 1.25 && lake.cell(0, 0).qx() == 0.5 && lake.cell(0, 0).qy() == -0.25,
                "failed initializeLake preserves pre-existing cell depth and momentum");
        check(lake.cell(1, 0).depth() == 0.0 && lake.cell(0, 1).depth() == 0.0,
                "failed initializeLake does not partially write other cells");
    }

    private static void testExtremeGradientNormalFallback() {
        double[] overflowBed = new double[] {-1e308, 1e308, 0.0, 0.0};
        ShallowWater overflowPatch = new ShallowWater(2, 2, 1e-3, 1e-3, overflowBed);
        WaterInteraction.Normal fallback = WaterInteraction.normal(overflowPatch, 0, 0);
        check(fallback.equals(new WaterInteraction.Normal(0.0, 1.0, 0.0)),
                "non-finite gradient falls back to vertical unit normal");

        ShallowWater steepPatch = new ShallowWater(2, 2, 1e-3, 1e-3, new double[] {0.0, 50.0, 0.0, 0.0});
        steepPatch.initializeLake(60.0);
        WaterInteraction.Normal steepNormal = WaterInteraction.normal(steepPatch, 0, 0);
        double norm = Math.hypot(steepNormal.x(), Math.hypot(steepNormal.vertical(), steepNormal.y()));
        check(Double.isFinite(steepNormal.x()) && Double.isFinite(steepNormal.vertical())
                && Double.isFinite(steepNormal.y()) && Math.abs(norm - 1.0) < 1e-9,
                "steep finite gradient at dx=1e-3 produces finite unit normal");

        ShallowWater solidPatch = new ShallowWater(2, 2, 0.5, 0.5, new double[4],
                new boolean[] {false, true, true, true});
        expectIllegalArgument(
                () -> WaterInteraction.normal(solidPatch, 0, 0),
                "A solid cell has no water normal",
                "solid cell still throws IllegalArgumentException");
    }

    private static void testLiveWaterPatchCflExceptionIsolation() throws Exception {
        List<Zone> zones = new ArrayList<>();
        for (int start : new int[] {0, 64}) {
            for (int y = 0; y < 2; y++) {
                for (int x = start; x < start + 2; x++) {
                    zones.add(new Zone("cfl-test", List.of(
                            new Vec(x, 0.5, y), new Vec(x + 1, 0.5, y),
                            new Vec(x + 1, 0.5, y + 1), new Vec(x, 0.5, y + 1)),
                            0.0, 1.2, 0.3));
                }
            }
        }
        LiveWaterPatches live = new LiveWaterPatches(NavTerrain.fromZones(zones), 2);
        long t0 = 1_000_000_000L;
        live.advance(t0);
        Zone first = zones.get(0);
        Zone second = zones.get(4);
        live.contact(first, new Vec(0.5, 0.0, 0.5), new Vec(6.0, 0.0, 1.0),
                WaterInteraction.Action.SLIDE, t0).orElseThrow();
        live.contact(second, new Vec(64.5, 0.0, 0.5), new Vec(6.0, 0.0, 1.0),
                WaterInteraction.Action.SLIDE, t0).orElseThrow();

        ShallowWater brokenWater = residentWater(live, 0);
        injectCellState(brokenWater, 0, -1.0, 0.0, 0.0);
        double beforeDiscarded = live.stats().discardedPatchSeconds();
        long beforeSubsteps = live.stats().totalSubsteps();

        live.advance(t0 + 50_000_000L);

        LiveWaterPatches.RuntimeStats after = live.stats();
        check(after.discardedPatchSeconds() > beforeDiscarded,
                "failed patch remaining time accounted in discardedSeconds");
        check(after.totalSubsteps() > beforeSubsteps,
                "healthy sibling patch still advances when another patch fails CFL");
        check(after.residentPatches() == 1 && after.evictions() == 1,
                "failed patch is evicted immediately while healthy sibling remains resident");
        assertAllMomentumZero(brokenWater);
    }

    private static void assertAllMomentumZero(ShallowWater water) {
        for (int y = 0; y < water.height(); y++) {
            for (int x = 0; x < water.width(); x++) {
                ShallowWater.Cell cell = water.cell(x, y);
                check(cell.qx() == 0.0 && cell.qy() == 0.0, "damped patch has zero momentum");
            }
        }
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

    private static void assertGridFiniteAndNonNegative(ShallowWater patch, String label) {
        for (int y = 0; y < patch.height(); y++) {
            for (int x = 0; x < patch.width(); x++) {
                ShallowWater.Cell cell = patch.cell(x, y);
                check(Double.isFinite(cell.depth()) && cell.depth() >= 0.0, label + " depth >= 0");
                check(Double.isFinite(cell.qx()) && Double.isFinite(cell.qy()), label + " momentum finite");
            }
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

    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
