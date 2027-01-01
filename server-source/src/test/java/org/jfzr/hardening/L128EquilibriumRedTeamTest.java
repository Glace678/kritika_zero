package org.jfzr.hardening;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.balance.equilibrium.CareerInputs;
import org.jfzr.balance.equilibrium.CareerMonteCarlo;
import org.jfzr.balance.equilibrium.EconomyPlan;
import org.jfzr.balance.equilibrium.EnhancementChain;

/**
 * L128 红队回归测试：验证 EnhancementChain 的脏 PMF 拒绝、分位数概率边界及 990 组原版参数吸收态与非负方差守卫。
 */
public final class L128EquilibriumRedTeamTest {
    private static final int[] ITEM_LEVELS = {1, 15, 35, 55, 70, 150};
    private static int assertions;

    private L128EquilibriumRedTeamTest() {
    }

    public static void main(String[] arguments) {
        testDirtyPmfRejection();
        testProbabilityBoundsAndTolerance();
        int parameterCases = testNativeParameterGrid();
        testStoneLiquidityAndLedgerOverflowRegression();
        testStoneShortageAndBaselineRegression();
        System.out.printf("PASS L128EquilibriumRedTeamTest cases=%d assertions=%d%n",
            parameterCases, assertions);
    }

    private static void testDirtyPmfRejection() {
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.quantile(new double[]{1.0, Double.NaN}, 0.5),
            "quantile 必须在提前命中前扫描并拒绝尾部 NaN");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.quantile(new double[]{1.0, 1.0}, 0.9),
            "quantile 必须拒绝总概率和超过 1 的脏分布");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.cdf(new double[]{-0.5, Double.POSITIVE_INFINITY}),
            "cdf 必须拒绝包含负值与 +Infinity 的脏分布");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.cdf(new double[]{0.5, Double.POSITIVE_INFINITY}),
            "cdf 必须拒绝包含 +Infinity 的脏分布");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.cdf(new double[]{0.5, Double.NEGATIVE_INFINITY}),
            "cdf 必须拒绝包含 -Infinity 的脏分布");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.cdf(new double[]{0.5, Double.NaN}),
            "cdf 必须拒绝包含 NaN 的脏分布");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.cdf(new double[]{0.5, 0.4}),
            "cdf 必须拒绝总概率和明显小于 1 的分布");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.cdf(new double[]{1.5, -0.5}),
            "cdf 必须拒绝负概率项即使总和为 1");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.cdf(null),
            "cdf 必须拒绝 null");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.cdf(new double[0]),
            "cdf 必须拒绝空数组");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.quantile(null, 0.5),
            "quantile 必须拒绝 null");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.quantile(new double[0], 0.5),
            "quantile 必须拒绝空数组");
    }

    private static void testProbabilityBoundsAndTolerance() {
        double[] validPmf = {0.25, 0.5, 0.25};
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.quantile(validPmf, Double.NaN),
            "quantile 必须拒绝 NaN 概率");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.quantile(validPmf, Double.POSITIVE_INFINITY),
            "quantile 必须拒绝 +Infinity 概率");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.quantile(validPmf, -0.1),
            "quantile 必须拒绝负数概率");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.quantile(validPmf, 0.0),
            "quantile 必须拒绝 0.0 概率");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.quantile(validPmf, 1.0),
            "quantile 必须拒绝 1.0 概率");
        fails(IllegalArgumentException.class,
            () -> EnhancementChain.quantile(validPmf, 1.1),
            "quantile 必须拒绝大于 1 的概率");

        double[] slightlyTruncated = {0.5, 0.5 - 5e-7};
        double[] cdf = EnhancementChain.cdf(slightlyTruncated);
        check(cdf.length == 2 && Double.isFinite(cdf[1]) && Math.abs(cdf[1] - 1.0) <= 1e-6,
            "允许浮点截断误差在 1e-6 以内的合法 PMF");
        check(EnhancementChain.quantile(slightlyTruncated, 0.5) == 0,
            "1e-6 容差内合法 PMF 应正确返回分位数");
    }

    private static int testNativeParameterGrid() {
        int cases = 0;
        for (int itemLevel : ITEM_LEVELS) {
            for (int target = 1; target <= EnhancementChain.TARGET_LEVEL; target++) {
                for (int pity = 1; pity <= EnhancementChain.UNFORCED_PITY; pity++) {
                    verifyParameterCase(itemLevel, target, pity);
                    cases++;
                }
            }
        }
        check(cases == 990, "应覆盖全部 990 组原版合法参数组合");
        return cases;
    }

    private static void verifyParameterCase(int itemLevel, int target, int pity) {
        EnhancementChain chain = new EnhancementChain(itemLevel, target, pity);
        EnhancementChain.Moments moments = chain.analyze();
        String tag = "itemLevel=" + itemLevel + ",target=" + target + ",pity=" + pity;
        check(Double.isFinite(moments.inverseResidual()) && moments.inverseResidual() < 1e-12,
            "逆矩阵残差超限: " + tag);
        check(Double.isFinite(moments.absorptionResidual()) && moments.absorptionResidual() < 1e-12,
            "吸收态残差超限: " + tag);
        check(Double.isFinite(moments.attempts()) && moments.attempts() >= target,
            "期望次数非法: " + tag);
        check(Double.isFinite(moments.attemptVariance()) && moments.attemptVariance() >= 0.0,
            "次数方差必须有限且非负: " + tag);
        check(Double.isFinite(Math.sqrt(moments.attemptVariance())),
            "次数标准差必须有限: " + tag);
        check(Double.isFinite(moments.gold()) && moments.gold() > 0.0,
            "期望金币非法: " + tag);
        check(Double.isFinite(moments.goldVariance()) && moments.goldVariance() >= 0.0,
            "金币方差必须有限且非负: " + tag);
        check(Double.isFinite(Math.sqrt(moments.goldVariance())),
            "金币标准差必须有限: " + tag);
        if (target == EnhancementChain.TARGET_LEVEL && (pity == 1 || pity == EnhancementChain.UNFORCED_PITY)) {
            EnhancementChain.Distribution dist = chain.distributions();
            double[] attemptCdf = EnhancementChain.cdf(dist.attempts());
            double[] goldCdf = EnhancementChain.cdf(dist.gold());
            check(Math.abs(attemptCdf[attemptCdf.length - 1] - 1.0) <= 1e-6,
                "次数 CDF 尾值应接近 1: " + tag);
            check(Math.abs(goldCdf[goldCdf.length - 1] - 1.0) <= 1e-6,
                "金币 CDF 尾值应接近 1: " + tag);
            int p50 = EnhancementChain.quantile(dist.attempts(), 0.50);
            int p95 = EnhancementChain.quantile(dist.attempts(), 0.95);
            check(p50 >= target && p50 <= p95, "次数分位数应有序: " + tag);
        }
    }

    private static void testStoneLiquidityAndLedgerOverflowRegression() {
        CareerInputs band0Large = buildStoneScenario(
            new int[]{1_500_000_000, 100, 100, 100},
            new int[]{1_500_000_000, 2, 2, 2});
        EconomyPlan.Plan band0Plan = EconomyPlan.solve(band0Large, 12, 75);
        check(band0Plan.bands().size() == CareerInputs.BRACKETS,
            "Band 0 配置 1.5B + 1.5B 强化石时 EconomyPlan.solve 应正常求解而非误报缺石");

        CareerInputs band1Large = buildStoneScenario(
            new int[]{1_500_000_000, 1_500_000_000, 100, 100},
            new int[]{2, 1_500_000_000, 2, 2});
        EconomyPlan.Plan band1Plan = EconomyPlan.solve(band1Large, 12, 75);
        CareerMonteCarlo.Report band1Report = CareerMonteCarlo.run(band1Large, band1Plan, 200, 20260417L);
        check(band1Report.completed() == 200 && band1Report.insolvencies() == 0,
            "Band 1 大额强化石场景所有模拟生涯应完整通关且无破产");
        CareerMonteCarlo.BandMetrics band1Metrics = band1Report.bands().get(1);
        double expectedBand1 = 4_500_000_002.0
            - band1Plan.bands().get(0).anchor().moments().attempts()
            - band1Plan.bands().get(1).anchor().moments().attempts();
        check(Math.abs(band1Metrics.meanStonesRemaining() - expectedBand1) < 1e-3,
            "Band 1 期望剩余强化石应为约 4.50E9，实际=" + band1Metrics.meanStonesRemaining());
        check(Math.abs(band1Metrics.averageStonesRemaining() - expectedBand1) < 10.0,
            "Band 1 模拟平均剩余强化石应与 4.50E9 理论期望一致，实际=" + band1Metrics.averageStonesRemaining());
        check(Math.abs(band1Report.averageRemainingStones() - band1Report.bands().getLast().meanStonesRemaining()) < 10.0
                && band1Report.averageRemainingStones() > 4_499_000_000.0,
            "总报表剩余强化石不得发生 2^32 回绕，实际=" + band1Report.averageRemainingStones());
    }

    private static void testStoneShortageAndBaselineRegression() {
        CareerInputs shortage = buildStoneScenario(
            new int[]{0, 100, 100, 100},
            new int[]{0, 2, 2, 2});
        fails(IllegalArgumentException.class, () -> EconomyPlan.solve(shortage, 12, 75),
            "真实强化石储备不足时必须继续拒绝求解");

        CareerInputs baseline = buildStoneScenario(
            new int[]{120, 120, 120, 120},
            new int[]{2, 2, 2, 2});
        EconomyPlan.Plan baselinePlan = EconomyPlan.solve(baseline, 12, 75);
        CareerMonteCarlo.Report baselineReport = CareerMonteCarlo.run(baseline, baselinePlan, 200, 20260417L);
        double expectedBaseline = 0.0;
        for (EconomyPlan.Band band : baselinePlan.bands()) {
            expectedBaseline += (long) band.anchor().stones()
                + band.anchor().gear().salvageStones()
                - band.anchor().moments().attempts();
        }
        check(baselineReport.completed() == 200 && baselineReport.insolvencies() == 0,
            "常规小额配置下模拟结果应稳定通关");
        check(Math.abs(baselineReport.bands().getLast().meanStonesRemaining() - expectedBaseline) < 1e-6,
            "常规小额配置下理论期望强化石应与基线一致");
        check(Math.abs(baselineReport.averageRemainingStones() - expectedBaseline) < 10.0,
            "常规小额配置下模拟剩余强化石应与基线一致");
    }

    private static CareerInputs buildStoneScenario(int[] bandClearStones, int[] salvageStones) {
        int[][] segments = {
            {1, 3}, {3, 6}, {6, 9}, {9, 12}, {12, 14}, {14, 16},
            {16, 19}, {19, 22}, {22, 25}, {25, 28}, {28, 32}, {32, 36},
            {36, 39}, {39, 42}, {42, 45}, {45, 48}, {48, 52}, {52, 56},
            {56, 58}, {58, 60}, {60, 62}, {62, 64}, {64, 67}, {67, 70}
        };
        List<CareerInputs.Clear> route = new ArrayList<>();
        for (int index = 0; index < segments.length; index++) {
            int band = index / 6;
            int stones = (index % 6 == 0) ? bandClearStones[band] : 0;
            route.add(new CareerInputs.Clear(
                segments[index][0], segments[index][1], "STAGE_" + index, segments[index][0],
                1000L, 1000, 1000, 0.5, 2, 1000, stones, 2000));
        }
        List<CareerInputs.Gear> gear = List.of(
            new CareerInputs.Gear(15, 1, "RARE", "GEAR_15", 1, 10, 5, salvageStones[0]),
            new CareerInputs.Gear(35, 1, "RARE", "GEAR_35", 1, 10, 5, salvageStones[1]),
            new CareerInputs.Gear(55, 1, "RARE", "GEAR_55", 1, 10, 5, salvageStones[2]),
            new CareerInputs.Gear(70, 1, "RARE", "GEAR_70", 1, 10, 5, salvageStones[3]));
        return new CareerInputs(route, gear);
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
        if (!condition) {
            throw new AssertionError(message);
        }
        assertions++;
    }
}
