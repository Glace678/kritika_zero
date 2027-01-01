// 【模块职责】针对 DenseLu 选主元、次正规下溢、条件数门禁与空指针守卫的 L128 红队回归测试。
// 【上游入口与下游输出】独立 main 入口直接调用 DenseLu、EnhancementChain 与 RevisedSimplex 验证边界拦截与良态一致性。
// 【线程模型与不变量】纯内存无状态断言，不依赖数据库或外部资源，所有非法输入不得返回失真解或抛出 NPE。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 DenseLu 门禁后运行本测试、EquilibriumNanGuardRegression 与 Phase10EconomyRegression。

package org.jfzr.hardening;

import org.jfzr.balance.equilibrium.DenseLu;
import org.jfzr.balance.equilibrium.EnhancementChain;
import org.jfzr.balance.equilibrium.RevisedSimplex;

/**
 * DenseLu 红队边界与条件数门禁定向回归测试。
 */
public final class L128EquilibriumRedTeamTest_PR1459 {
    private static int assertions;

    private L128EquilibriumRedTeamTest_PR1459() {
    }

    public static void main(String[] arguments) {
        testNullAndDimensionGuards();
        testZeroAndSubnormalGuards();
        testRankDeficientAndIllConditionedGuards();
        testZeroRhsAndWellConditionedConsistency();
        System.out.printf("PASS L128EquilibriumRedTeamTest assertions=%d%n", assertions);
    }

    private static void testNullAndDimensionGuards() {
        fails(IllegalArgumentException.class, () -> new DenseLu(null),
            "DenseLu 构造器必须以 IllegalArgumentException 拒绝 null 矩阵");
        fails(IllegalArgumentException.class, () -> new DenseLu(new double[0][]),
            "DenseLu 构造器必须拒绝空矩阵");
        fails(IllegalArgumentException.class, () -> new DenseLu(new double[][]{null}),
            "DenseLu 构造器必须以 IllegalArgumentException 拒绝 null 行");
        fails(IllegalArgumentException.class, () -> new DenseLu(new double[][]{{1.0, 0.0}, null}),
            "DenseLu 构造器必须以 IllegalArgumentException 拒绝后续 null 行");
        fails(IllegalArgumentException.class, () -> new DenseLu(new double[][]{{1.0, 2.0}}),
            "DenseLu 构造器必须拒绝非方阵");

        DenseLu identity = new DenseLu(new double[][]{{1.0, 0.0}, {0.0, 1.0}});
        fails(IllegalArgumentException.class, () -> identity.solve(null),
            "DenseLu.solve 必须以 IllegalArgumentException 拒绝 null 右侧向量");
        fails(IllegalArgumentException.class, () -> identity.solve(new double[]{1.0}),
            "DenseLu.solve 必须拒绝维度不匹配的右侧向量");
    }

    private static void testZeroAndSubnormalGuards() {
        double[][] allZero = {{0.0, 0.0}, {0.0, 0.0}};
        fails(IllegalArgumentException.class, () -> new DenseLu(allZero),
            "全零矩阵必须在分解前被拦截并抛出 IllegalArgumentException");

        double[][] subnormalSingle = {{1e-320}};
        fails(IllegalArgumentException.class, () -> new DenseLu(subnormalSingle),
            "次正规 1e-320 标量矩阵必须被拦截而非下溢绕过");

        double[][] subnormalMatrix = {{1e-320, 0.0}, {0.0, 1e-320}};
        fails(IllegalArgumentException.class, () -> new DenseLu(subnormalMatrix),
            "次正规 1e-320 二阶矩阵必须被拦截而非下溢绕过");
    }

    private static void testRankDeficientAndIllConditionedGuards() {
        double[][] rankDeficient = {{1.0, 2.0}, {2.0, 4.0}};
        fails(ArithmeticException.class, () -> new DenseLu(rankDeficient),
            "秩亏矩阵必须被主元门禁拦截");

        double[][] cond4e14 = {{1.0, 1.0}, {1.0, 1.0 + 1e-14}};
        fails(ArithmeticException.class, () -> new DenseLu(cond4e14),
            "条件数约 4e14 的病态矩阵必须被拦截");

        double[][] cond3p6e15 = {{1.0, 1.0}, {1.0, 1.0 + 1e-15}};
        fails(ArithmeticException.class, () -> new DenseLu(cond3p6e15),
            "条件数约 3.6e15 的病态矩阵必须被拦截");

        double[][] chainedIllConditioned = {
            {1e-4, 1.0, 0.0, 0.0},
            {0.0, 1e-4, 1.0, 0.0},
            {0.0, 0.0, 1e-4, 1.0},
            {0.0, 0.0, 0.0, 1e-4}
        };
        fails(IllegalArgumentException.class, () -> new DenseLu(chainedIllConditioned),
            "单步主元未触发阈值但条件数超过 1e12 的病态系统必须在构造期被拦截");

        double[][] cond2e12 = {{1.0, 1.0}, {1.0, 1.0 + 2e-12}};
        fails(IllegalArgumentException.class, () -> new DenseLu(cond2e12),
            "条件数约 2.0e12 的 2×2 病态矩阵必须在构造期被拦截");

        int size = 48;
        double[][] kahanUnitPivot = new double[size][size];
        for (int row = 0; row < size; row++) {
            kahanUnitPivot[row][row] = 1.0;
            for (int column = row + 1; column < size; column++) {
                kahanUnitPivot[row][column] = -1.0;
            }
        }
        fails(IllegalArgumentException.class, () -> new DenseLu(kahanUnitPivot),
            "48×48 全 1 主元上三角 Kahan 类病态矩阵（κ_∞ ≈ 6.7e15）必须在构造期被拦截");
    }

    private static void testZeroRhsAndWellConditionedConsistency() {
        double[][] wellConditioned = {{0.0, 2.0, 1.0}, {3.0, 4.0, 2.0}, {1.0, 0.0, 4.0}};
        DenseLu lu = new DenseLu(wellConditioned);

        double[] zeroSolution = lu.solve(new double[]{0.0, 0.0, 0.0});
        check(zeroSolution.length == 3, "全零右侧向量应返回同维解向量");
        for (double entry : zeroSolution) {
            check(Double.isFinite(entry) && entry == 0.0, "全零右侧向量应返回有限零解");
        }

        double[] rhs = {7.0, 21.0, 13.0};
        double[] solution = lu.solve(rhs);
        for (int row = 0; row < rhs.length; row++) {
            double recovered = wellConditioned[row][0] * solution[0]
                + wellConditioned[row][1] * solution[1]
                + wellConditioned[row][2] * solution[2];
            check(Math.abs(recovered - rhs[row]) <= 1e-12, "良态矩阵求解残差必须保持 <= 1e-12");
        }

        EnhancementChain.Moments moments = new EnhancementChain(70, 5).analyze();
        check(Double.isFinite(moments.attempts()) && moments.inverseResidual() < 1e-12,
            "EnhancementChain 良态分析必须保持数值一致");

        RevisedSimplex.Solution lp = RevisedSimplex.maximize(
            new double[][]{{1.0, 1.0}, {-1.0, 0.0}, {0.0, 1.0}},
            new double[]{4.0, -1.0, 2.0},
            new double[]{1.0, 3.0});
        check(lp.status() == RevisedSimplex.Status.OPTIMAL && Math.abs(lp.objective() - 8.0) <= 1e-10,
            "RevisedSimplex 良态线性规划必须保持原版最优值");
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
