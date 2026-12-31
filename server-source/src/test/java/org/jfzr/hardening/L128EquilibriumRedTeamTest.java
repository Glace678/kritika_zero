package org.jfzr.hardening;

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
