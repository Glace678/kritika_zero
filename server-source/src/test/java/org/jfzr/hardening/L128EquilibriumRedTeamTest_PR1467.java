package org.jfzr.hardening;

import org.jfzr.balance.equilibrium.CareerInputs;
import org.jfzr.balance.equilibrium.EconomyPlan;
import org.jfzr.balance.equilibrium.EnhancementChain;

/**
 * L128 离线经济模型公开记录不变式与边界守卫红队回归测试。
 */
public final class L128EquilibriumRedTeamTest_PR1467 {
    private static int assertions;

    private L128EquilibriumRedTeamTest_PR1467() {
    }

    public static void main(String[] arguments) {
        testCareerInputsBandOfGuards();
        testCareerInputsNullTextGuards();
        testEconomyPlanAnchorAndBandInvariants();
        testEconomyPlanMultiplierZeroAndOverflowGuards();
        testEconomyPlanUpperExpectedNetShareGuards();
        System.out.printf("PASS L128EquilibriumRedTeamTest assertions=%d%n", assertions);
    }

    private static void testCareerInputsBandOfGuards() {
        fails(IllegalArgumentException.class, () -> CareerInputs.bandOf(0), "bandOf(0) 必须拒绝");
        fails(IllegalArgumentException.class, () -> CareerInputs.bandOf(-10), "bandOf(-10) 必须拒绝");
        fails(IllegalArgumentException.class, () -> CareerInputs.bandOf(Integer.MIN_VALUE),
            "bandOf(Integer.MIN_VALUE) 必须拒绝");
        fails(IllegalArgumentException.class, () -> CareerInputs.bandOf(71), "bandOf(71) 必须拒绝");

        check(CareerInputs.bandOf(1) == 0, "bandOf(1) 应映射至段位 0");
        check(CareerInputs.bandOf(15) == 0, "bandOf(15) 应映射至段位 0");
        check(CareerInputs.bandOf(16) == 1, "bandOf(16) 应映射至段位 1");
        check(CareerInputs.bandOf(35) == 1, "bandOf(35) 应映射至段位 1");
        check(CareerInputs.bandOf(36) == 2, "bandOf(36) 应映射至段位 2");
        check(CareerInputs.bandOf(55) == 2, "bandOf(55) 应映射至段位 2");
        check(CareerInputs.bandOf(56) == 3, "bandOf(56) 应映射至段位 3");
        check(CareerInputs.bandOf(70) == 3, "bandOf(70) 应映射至段位 3");
    }

    private static void testCareerInputsNullTextGuards() {
        fails(IllegalArgumentException.class,
            () -> new CareerInputs.Clear(1, 2, null, 1, 100L, 10, 20, 0.5, 1, 10, 1, 60),
            "Clear(stage=null) 必须抛出 IllegalArgumentException 而非 NPE");
        fails(IllegalArgumentException.class,
            () -> new CareerInputs.Clear(1, 2, "   ", 1, 100L, 10, 20, 0.5, 1, 10, 1, 60),
            "Clear(stage=blank) 必须抛出 IllegalArgumentException");

        fails(IllegalArgumentException.class,
            () -> new CareerInputs.Gear(15, 1, null, "TEST_WEAPON", 1, 10, 10, 1),
            "Gear(grade=null) 必须抛出 IllegalArgumentException 而非 NPE");
        fails(IllegalArgumentException.class,
            () -> new CareerInputs.Gear(15, 1, "RARE", null, 1, 10, 10, 1),
            "Gear(item=null) 必须抛出 IllegalArgumentException 而非 NPE");
        fails(IllegalArgumentException.class,
            () -> new CareerInputs.Gear(15, 1, "RARE", " ", 1, 10, 10, 1),
            "Gear(item=blank) 必须抛出 IllegalArgumentException");
    }

    private static void testEconomyPlanAnchorAndBandInvariants() {
        CareerInputs.Gear gear = sampleGear();
        EnhancementChain chain = new EnhancementChain(15, 1, 1);
        EnhancementChain.Moments validMoments = sampleMoments(500.0);

        EconomyPlan.Anchor zeroRepairAnchor = new EconomyPlan.Anchor(
            0, gear, chain, validMoments, 1000.0, 0.95, 0.95, 10, 20, 3600, 1, 500, 0.0, 300.0);
        EconomyPlan.Band zeroRepairBand = new EconomyPlan.Band(
            zeroRepairAnchor, 1000.0, 300.0, 500.0, 0.0, 0.20, 6);
        check(zeroRepairBand.repair() == 0.0, "合法零修理费夹具应允许构造");

        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Anchor(-1, gear, chain, validMoments, 1000.0, 0.95, 0.95, 10, 20, 3600, 1, 500,
                160.0, 300.0),
            "Anchor(band=-1) 必须拒绝");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Anchor(0, null, chain, validMoments, 1000.0, 0.95, 0.95, 10, 20, 3600, 1, 500,
                160.0, 300.0),
            "Anchor(gear=null) 必须拒绝");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Anchor(0, gear, chain, validMoments, Double.NaN, 0.95, 0.95, 10, 20, 3600, 1, 500,
                160.0, 300.0),
            "Anchor(sourceGold=NaN) 必须拒绝");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Anchor(0, gear, chain, validMoments, 1000.0, 1.5, 0.95, 10, 20, 3600, 1, 500,
                160.0, 300.0),
            "Anchor(minimumPayoutRatio>1) 必须拒绝");

        EconomyPlan.Anchor healthyAnchor = sampleAnchor(1000.0, 500.0);
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(null, 1000.0, 300.0, 500.0, 160.0, 0.20, 6),
            "Band(anchor=null) 必须拒绝");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(healthyAnchor, 0.0, 300.0, 500.0, 160.0, 0.20, 6),
            "Band(inflow=0) 必须拒绝，拦截 upperExpectedNetShare(inflow=0)");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(healthyAnchor, -10.0, 300.0, 500.0, 160.0, 0.20, 6),
            "Band(inflow<0) 必须拒绝");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(healthyAnchor, 1000.0, 300.0, 500.0, -1.0, 0.20, 6),
            "Band(repair<0) 必须拒绝");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(healthyAnchor, 1000.0, 300.0, 500.0, 160.0, 1.1, 6),
            "Band(dropRate>1) 必须拒绝");
        fails(IllegalArgumentException.class,
            () -> new EconomyPlan.Band(healthyAnchor, 1000.0, 300.0, 500.0, 160.0, 0.20, 0),
            "Band(lootPity<1) 必须拒绝");
    }

    private static void testEconomyPlanMultiplierZeroAndOverflowGuards() {
        fails(IllegalArgumentException.class, () -> sampleAnchor(0.0, 500.0),
            "payoutMultiplier(src=0) 必须在 Anchor 构造时拒绝零 sourceGold");
        fails(IllegalArgumentException.class, () -> sampleAnchor(1000.0, 0.0),
            "feeMultiplier(plannedSink=0) 必须在 Anchor 构造时拒绝零强化期望金");

        EconomyPlan.Anchor tinySourceAnchor = sampleAnchor(1e-308, 500.0);
        EconomyPlan.Band overflowPayoutBand = new EconomyPlan.Band(
            tinySourceAnchor, 1e308, 300.0, 500.0, 160.0, 0.20, 6);
        fails(IllegalArgumentException.class, overflowPayoutBand::payoutMultiplier,
            "payoutMultiplier 溢出为 Infinity 时必须抛出 IllegalArgumentException");

        EconomyPlan.Anchor tinySinkAnchor = sampleAnchor(1000.0, 1e-308);
        EconomyPlan.Band overflowFeeBand = new EconomyPlan.Band(
            tinySinkAnchor, 1000.0, 300.0, 1e308, 160.0, 0.20, 6);
        fails(IllegalArgumentException.class, overflowFeeBand::feeMultiplier,
            "feeMultiplier 溢出为 Infinity 时必须抛出 IllegalArgumentException");

        EconomyPlan.Anchor healthyAnchor = sampleAnchor(1000.0, 500.0);
        EconomyPlan.Band healthyBand = new EconomyPlan.Band(
            healthyAnchor, 1200.0, 300.0, 750.0, 160.0, 0.20, 6);
        check(Math.abs(healthyBand.payoutMultiplier() - 1.2) < 1e-12, "payoutMultiplier 应返回正确有限值");
        check(Math.abs(healthyBand.feeMultiplier() - 1.5) < 1e-12, "feeMultiplier 应返回正确有限值");
    }

    private static void testEconomyPlanUpperExpectedNetShareGuards() {
        EconomyPlan.Anchor anchor = sampleAnchor(1000.0, 500.0);
        EconomyPlan.Band band = new EconomyPlan.Band(anchor, 1000.0, 300.0, 500.0, 160.0, 0.20, 6);

        fails(IllegalArgumentException.class, () -> EconomyPlan.upperExpectedNetShare(null, new double[]{1.0}),
            "upperExpectedNetShare(band=null) 必须拒绝");
        fails(IllegalArgumentException.class, () -> EconomyPlan.upperExpectedNetShare(band, null),
            "upperExpectedNetShare(pmf=null) 必须拒绝");
        fails(IllegalArgumentException.class, () -> EconomyPlan.upperExpectedNetShare(band, new double[0]),
            "upperExpectedNetShare(pmf=empty) 必须拒绝");
        fails(IllegalArgumentException.class,
            () -> EconomyPlan.upperExpectedNetShare(band, new double[]{Double.NaN, 1.0}),
            "upperExpectedNetShare 必须拒绝含 NaN 的 PMF（即使落在非激活项）");
        fails(IllegalArgumentException.class,
            () -> EconomyPlan.upperExpectedNetShare(band, new double[]{0.5, Double.NaN, 0.5}),
            "upperExpectedNetShare 必须拒绝中间含 NaN 的 PMF");
        fails(IllegalArgumentException.class,
            () -> EconomyPlan.upperExpectedNetShare(band, new double[]{Double.POSITIVE_INFINITY}),
            "upperExpectedNetShare 必须拒绝含 Infinity 的 PMF");
        fails(IllegalArgumentException.class,
            () -> EconomyPlan.upperExpectedNetShare(band, new double[]{-0.1, 1.1}),
            "upperExpectedNetShare 必须拒绝含负概率的 PMF");
        fails(IllegalArgumentException.class,
            () -> EconomyPlan.upperExpectedNetShare(band, new double[]{0.4, 0.4}),
            "upperExpectedNetShare 必须拒绝概率和不接近 1.0 的 PMF");

        double healthyShare = EconomyPlan.upperExpectedNetShare(band, new double[]{0.4, 0.6});
        check(Double.isFinite(healthyShare), "合法 PMF 应返回有限 upperExpectedNetShare");
    }

    private static CareerInputs.Gear sampleGear() {
        return new CareerInputs.Gear(15, 1, "RARE", "TEST_WEAPON", 1, 10, 10, 1);
    }

    private static EnhancementChain.Moments sampleMoments(double expectedGold) {
        return new EnhancementChain.Moments(1.0, 0.0, expectedGold, 0.0, 0.0, 1.0, 0.0);
    }

    private static EconomyPlan.Anchor sampleAnchor(double sourceGold, double expectedEnhancementGold) {
        return new EconomyPlan.Anchor(
            0, sampleGear(), new EnhancementChain(15, 1, 1), sampleMoments(expectedEnhancementGold),
            sourceGold, 0.95, 0.95, 10, 20, 3600, 1, 500, 160.0, 300.0);
    }

    private static void fails(Class<? extends RuntimeException> kind, Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            check(kind.isInstance(failure), message + "，实际异常: " + failure);
            return;
        }
        throw new AssertionError(message + "（未抛出 " + kind.getSimpleName() + "）");
    }

    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
