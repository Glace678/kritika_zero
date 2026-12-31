// 【模块职责】验证 ShallowWater 极值水深/静水压拒绝、initializeLake 原子性、法线防 NaN 及墙压防溢出护栏。
// 【上游入口与下游输出】直接驱动 ShallowWater、ShallowWaterFlux 与 WaterInteraction，断言异常与有限数值不变量。
// 【线程模型与不变量】单线程隔离测试夹具；拒绝非法极值输入且不污染状态，梯度与单位法线永不产生 NaN。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅追加边界用例，修改浅水护栏后必须重跑本测试与既有水体回归。

package org.jfzr.zenith;

import java.lang.reflect.Method;
import org.jfzr.physics.fluid.ShallowWater;
import org.jfzr.physics.fluid.WaterInteraction;

public final class L040ShallowWaterStabilityTest {
    private static int assertions;

    private L040ShallowWaterStabilityTest() {
    }

    public static void main(String[] args) throws Exception {
        testInitializeLakeExtremeOverflowRejectedAtomically();
        testSetCellExtremeDepthAndHydrostaticOverflowRejected();
        testExtremeBedGradientAndNormalReturnFiniteUnitNormal();
        testWallPressureGuardPreventsOverflowPollution();
        System.out.println("L040ShallowWaterStabilityTest PASS assertions=" + assertions);
    }

    private static void testInitializeLakeExtremeOverflowRejectedAtomically() {
        double[] extremeBed = new double[] {-1e308, 0.0};
        ShallowWater patch = new ShallowWater(2, 1, 1.0, 1.0, extremeBed);
        patch.setCell(1, 0, 2.5, 1.0, -0.5);

        expectIllegalArgument(
                () -> patch.initializeLake(1e308),
                "initializeLake(1e308) with bed=-1e308 must be rejected");
        check(patch.cell(0, 0).depth() == 0.0, "cell 0 depth unchanged after rejected initializeLake");
        check(patch.cell(1, 0).depth() == 2.5 && patch.cell(1, 0).qx() == 1.0 && patch.cell(1, 0).qy() == -0.5,
                "cell 1 state unchanged after rejected initializeLake");

        // Cell 0 is valid (level - bed[0] == 0.0), cell 1 overflows (1e308 - (-1e308) == +Infinity).
        double[] partialBed = new double[] {1e308, -1e308};
        ShallowWater atomicPatch = new ShallowWater(2, 1, 1.0, 1.0, partialBed);
        atomicPatch.setCell(0, 0, 1.5, 0.25, 0.0);
        expectIllegalArgument(
                () -> atomicPatch.initializeLake(1e308),
                "initializeLake must fail atomically when later cell overflows");
        check(atomicPatch.cell(0, 0).depth() == 1.5 && atomicPatch.cell(0, 0).qx() == 0.25,
                "atomic initializeLake preserves cell 0 when cell 1 overflows");

        ShallowWater flatPatch = new ShallowWater(2, 1, 1.0, 1.0, new double[] {0.0, 0.0});
        flatPatch.setCell(0, 0, 3.0, 0.5, 0.0);
        expectIllegalArgument(
                () -> flatPatch.initializeLake(1e155),
                "initializeLake(1e155) must be rejected due to hydrostatic pressure overflow");
        check(flatPatch.cell(0, 0).depth() == 3.0 && flatPatch.cell(0, 0).qx() == 0.5,
                "rejected hydrostatic initializeLake preserves existing state");
    }

    private static void testSetCellExtremeDepthAndHydrostaticOverflowRejected() {
        ShallowWater patch = new ShallowWater(2, 2, 1.0, 1.0, new double[] {0.0, 1e308, 0.0, 0.0});
        patch.setCell(0, 0, 1.0, 0.2, 0.3);

        expectIllegalArgument(
                () -> patch.setCell(0, 0, 1e155, 0.0, 0.0),
                "setCell rejects depth=1e155 due to hydrostatic pressure overflow");
        expectIllegalArgument(
                () -> patch.setCell(0, 0, 1e308, 0.0, 0.0),
                "setCell rejects depth=1e308");
        expectIllegalArgument(
                () -> patch.setCell(1, 0, 1e308, 0.0, 0.0),
                "setCell rejects bed=1e308 + depth=1e308 surface overflow");
        check(patch.cell(0, 0).depth() == 1.0 && patch.cell(0, 0).qx() == 0.2 && patch.cell(0, 0).qy() == 0.3,
                "rejected setCell calls leave existing cell untouched");
        check(patch.cell(1, 0).depth() == 0.0,
                "rejected surface-overflow setCell leaves target cell untouched");
    }

    private static void testExtremeBedGradientAndNormalReturnFiniteUnitNormal() {
        // Adjacent extreme bed elevations cause surface difference overflow in gradient().
        double[] overflowBed = new double[] {
            -1e308, 1e308,
            1e308, -1e308
        };
        ShallowWater overflowPatch = new ShallowWater(2, 2, 1.0, 1.0, overflowBed);
        ShallowWater.Gradient g = overflowPatch.gradient(0, 0);
        check(Double.isFinite(g.x()) && Double.isFinite(g.y()),
                "gradient returns finite slopes even when surface difference overflows");
        check(g.x() == 0.0 && g.y() == 0.0,
                "non-finite surface difference slopes are zeroed in gradient");

        WaterInteraction.Normal n = WaterInteraction.normal(overflowPatch, 0, 0);
        assertUnitFiniteNormal(n, "overflow bed normal");
        check(n.x() == 0.0 && n.vertical() == 1.0 && n.y() == 0.0,
                "overflow bed falls back to flat unit normal (0, 1, 0)");

        // Finite slopes on both axes whose hypot overflows to +Infinity.
        double[] hypotOverflowBed = new double[] {
            0.0, Double.MAX_VALUE,
            Double.MAX_VALUE, 0.0
        };
        ShallowWater hypotPatch = new ShallowWater(2, 2, 1.0, 1.0, hypotOverflowBed);
        WaterInteraction.Normal hypotNormal = WaterInteraction.normal(hypotPatch, 0, 0);
        assertUnitFiniteNormal(hypotNormal, "hypot overflow normal");
        check(hypotNormal.x() == 0.0 && hypotNormal.vertical() == 1.0 && hypotNormal.y() == 0.0,
                "hypot overflow falls back to flat unit normal (0, 1, 0)");
    }

    private static void testWallPressureGuardPreventsOverflowPollution() throws Exception {
        Class<?> fluxClass = Class.forName("org.jfzr.physics.fluid.ShallowWaterFlux");
        Method wallPressure = fluxClass.getDeclaredMethod("wallPressure", double.class, double.class, double.class);
        wallPressure.setAccessible(true);

        double extremeDepth = (double) wallPressure.invoke(null, 1e308, 10.0, 0.01);
        check(Double.isFinite(extremeDepth) && extremeDepth == 0.0,
                "wallPressure returns 0.0 when depth=1e308 overflows waveSpeed/pressure");

        double extremeVelocity = (double) wallPressure.invoke(null, 1.0, 1e200, 0.01);
        check(Double.isFinite(extremeVelocity) && extremeVelocity == 0.0,
                "wallPressure returns 0.0 when outwardVelocity=1e200 overflows pressure");

        double negativeDepth = (double) wallPressure.invoke(null, -1.0, 5.0, 0.01);
        check(Double.isFinite(negativeDepth) && negativeDepth == 0.0,
                "wallPressure returns 0.0 for negative depth instead of NaN");

        double normal = (double) wallPressure.invoke(null, 1.0, 2.0, 0.01);
        check(Double.isFinite(normal) && normal > 0.0,
                "wallPressure preserves finite positive result for normal inputs");
    }

    private static void assertUnitFiniteNormal(WaterInteraction.Normal normal, String label) {
        check(Double.isFinite(normal.x()) && Double.isFinite(normal.vertical()) && Double.isFinite(normal.y()),
                label + " components must be finite");
        double len = Math.sqrt(normal.x() * normal.x()
                + normal.vertical() * normal.vertical()
                + normal.y() * normal.y());
        check(Double.isFinite(len) && Math.abs(len - 1.0) < 1e-12,
                label + " must have unit length");
    }

    private static void expectIllegalArgument(Runnable action, String label) {
        assertions++;
        try {
            action.run();
        } catch (IllegalArgumentException ex) {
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
