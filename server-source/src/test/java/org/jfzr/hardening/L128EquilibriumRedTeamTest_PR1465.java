package org.jfzr.hardening;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.balance.equilibrium.RevisedSimplex;

/**
 * L128 红队单纯形回归测试：验证 RevisedSimplex 终态有限化、按尺度缩放容差、
 * 空引用与非有限输入防御，以及 Beale 退化循环与原版经济均衡解一致性。
 */
public final class L128EquilibriumRedTeamTest_PR1465 {
    private static int assertions;

    private L128EquilibriumRedTeamTest_PR1465() {
    }

    public static void main(String[] arguments) throws Exception {
        testInfeasibleFiniteTerminal();
        testUnboundedFiniteTerminal();
        testSmallScaleInfeasibleAndFeasible();
        testExtremeAndMixedRowScaling();
        testBealeDegenerateCycling();
        testNonFiniteInputRejection();
        testNullInputRejection();
        testSolutionCompactConstructorGuards();
        testOriginalEconomyEquilibriumCertificate();
        System.out.printf("PASS L128EquilibriumRedTeamTest assertions=%d%n", assertions);
    }

    private static void testInfeasibleFiniteTerminal() {
        RevisedSimplex.Solution solution = RevisedSimplex.maximize(
            new double[][]{{1.0}, {-1.0}},
            new double[]{1.0, -2.0},
            new double[]{1.0});
        check(solution.status() == RevisedSimplex.Status.INFEASIBLE, "标准冲突约束必须返回 INFEASIBLE");
        assertAllFieldsFinite(solution, "标准不可行终态");
        check(solution.primal().length == 0 && solution.dual().length == 0, "不可行终态向量应为空");
    }

    private static void testUnboundedFiniteTerminal() {
        RevisedSimplex.Solution solution = RevisedSimplex.maximize(
            new double[][]{{-1.0}},
            new double[]{-1.0},
            new double[]{1.0});
        check(solution.status() == RevisedSimplex.Status.UNBOUNDED, "无上界约束必须返回 UNBOUNDED");
        assertAllFieldsFinite(solution, "无界终态");
        check(solution.primal().length == 0 && solution.dual().length == 0, "无界终态向量应为空");
    }

    private static void testSmallScaleInfeasibleAndFeasible() {
        RevisedSimplex.Solution tinyConflict = RevisedSimplex.maximize(
            new double[][]{{1.0}, {-1.0}},
            new double[]{1e-13, -2e-13},
            new double[]{1.0});
        check(tinyConflict.status() == RevisedSimplex.Status.INFEASIBLE,
            "小尺度冲突 x <= 1e-13 && x >= 2e-13 必须返回 INFEASIBLE");
        assertAllFieldsFinite(tinyConflict, "小尺度不可行终态");

        RevisedSimplex.Solution reversedConflict = RevisedSimplex.maximize(
            new double[][]{{-1.0}, {1.0}},
            new double[]{-2e-13, 1e-13},
            new double[]{1.0});
        check(reversedConflict.status() == RevisedSimplex.Status.INFEASIBLE,
            "反序小尺度冲突 x >= 2e-13 && x <= 1e-13 必须返回 INFEASIBLE");
        assertAllFieldsFinite(reversedConflict, "反序小尺度不可行终态");

        RevisedSimplex.Solution tinyMatrixConflict = RevisedSimplex.maximize(
            new double[][]{{1e-13}, {-1e-13}},
            new double[]{1e-13, -2e-13},
            new double[]{1.0});
        check(tinyMatrixConflict.status() == RevisedSimplex.Status.INFEASIBLE,
            "小系数矩阵冲突 1e-13*x <= 1e-13 && 1e-13*x >= 2e-13 必须返回 INFEASIBLE");
        assertAllFieldsFinite(tinyMatrixConflict, "小系数矩阵不可行终态");

        RevisedSimplex.Solution tinyFeasible = RevisedSimplex.maximize(
            new double[][]{{1.0}, {-1.0}},
            new double[]{2e-13, -1e-13},
            new double[]{1.0});
        check(tinyFeasible.status() == RevisedSimplex.Status.OPTIMAL,
            "小尺度可行约束 x <= 2e-13 && x >= 1e-13 应返回 OPTIMAL");
        assertAllFieldsFinite(tinyFeasible, "小尺度可行终态");
        check(Math.abs(tinyFeasible.objective() - 2e-13) <= 1e-22,
            "小尺度可行最优目标应接近 2e-13，实际=" + tinyFeasible.objective());

        RevisedSimplex.Solution tinyObjective = RevisedSimplex.maximize(
            new double[][]{{1.0}},
            new double[]{1.0},
            new double[]{1e-13});
        check(tinyObjective.status() == RevisedSimplex.Status.OPTIMAL, "小尺度目标函数应返回 OPTIMAL");
        assertAllFieldsFinite(tinyObjective, "小尺度目标终态");
        check(Math.abs(tinyObjective.primal()[0] - 1.0) <= 1e-12,
            "小尺度目标应推进至 x=1，实际=" + tinyObjective.primal()[0]);
    }

    private static void testExtremeAndMixedRowScaling() {
        RevisedSimplex.Solution tinyCoeffFeasible = RevisedSimplex.maximize(
            new double[][]{{1e-13}, {-1e-13}},
            new double[]{2e-13, -1e-13},
            new double[]{1.0});
        check(tinyCoeffFeasible.status() == RevisedSimplex.Status.OPTIMAL,
            "1e-13 极小系数可行 LP 应返回 OPTIMAL");
        assertAllFieldsFinite(tinyCoeffFeasible, "1e-13 极小系数可行终态");
        check(Math.abs(tinyCoeffFeasible.objective() - 2.0) <= 1e-10,
            "1e-13 极小系数可行 LP 最优目标应为 2.0，实际=" + tinyCoeffFeasible.objective());
        check(Math.abs(tinyCoeffFeasible.dual()[0] - 1e13) <= 1e3,
            "1e-13 极小系数可行 LP 原始单位对偶应还原至 1e13，实际=" + tinyCoeffFeasible.dual()[0]);
        check(tinyCoeffFeasible.kkt() < 1e-10,
            "1e-13 极小系数可行 LP KKT 残差应 < 1e-10，实际=" + tinyCoeffFeasible.kkt());

        RevisedSimplex.Solution hugeCoeffFeasible = RevisedSimplex.maximize(
            new double[][]{{1e13}, {-1e13}},
            new double[]{2e13, -1e13},
            new double[]{1.0});
        check(hugeCoeffFeasible.status() == RevisedSimplex.Status.OPTIMAL,
            "1e13 极大系数可行 LP 应返回 OPTIMAL");
        assertAllFieldsFinite(hugeCoeffFeasible, "1e13 极大系数可行终态");
        check(Math.abs(hugeCoeffFeasible.objective() - 2.0) <= 1e-10,
            "1e13 极大系数可行 LP 最优目标应为 2.0，实际=" + hugeCoeffFeasible.objective());
        check(Math.abs(hugeCoeffFeasible.dual()[0] - 1e-13) <= 1e-22,
            "1e13 极大系数可行 LP 原始单位对偶应还原至 1e-13，实际=" + hugeCoeffFeasible.dual()[0]);
        check(hugeCoeffFeasible.kkt() < 1e-10,
            "1e13 极大系数可行 LP KKT 残差应 < 1e-10，实际=" + hugeCoeffFeasible.kkt());

        RevisedSimplex.Solution hugeCoeffInfeasible = RevisedSimplex.maximize(
            new double[][]{{1e13}, {-1e13}},
            new double[]{1e13, -2e13},
            new double[]{1.0});
        check(hugeCoeffInfeasible.status() == RevisedSimplex.Status.INFEASIBLE,
            "1e13 极大系数冲突 LP 必须返回 INFEASIBLE");
        assertAllFieldsFinite(hugeCoeffInfeasible, "1e13 极大系数不可行终态");

        RevisedSimplex.Solution mixedFeasible = RevisedSimplex.maximize(
            new double[][]{{1e6, 0.0}, {0.0, 1e-7}, {1e6, 1e6}},
            new double[]{2e6, 3e-7, 4e6},
            new double[]{1.0, 2.0});
        check(mixedFeasible.status() == RevisedSimplex.Status.OPTIMAL,
            "1e6 与 1e-7 混尺度可行 LP 应返回 OPTIMAL");
        assertAllFieldsFinite(mixedFeasible, "1e6/1e-7 混尺度可行终态");
        check(Math.abs(mixedFeasible.objective() - 7.0) <= 1e-10,
            "1e6/1e-7 混尺度可行 LP 最优目标应为 7.0，实际=" + mixedFeasible.objective());
        check(mixedFeasible.kkt() < 1e-10,
            "1e6/1e-7 混尺度可行 LP KKT 残差应 < 1e-10，实际=" + mixedFeasible.kkt());

        RevisedSimplex.Solution mixedInfeasible = RevisedSimplex.maximize(
            new double[][]{{1e6}, {-1e-7}},
            new double[]{1e6, -2e-7},
            new double[]{1.0});
        check(mixedInfeasible.status() == RevisedSimplex.Status.INFEASIBLE,
            "1e6 与 1e-7 混尺度冲突 LP 必须返回 INFEASIBLE");
        assertAllFieldsFinite(mixedInfeasible, "1e6/1e-7 混尺度不可行终态");

        RevisedSimplex.Solution zeroRowInfeasible = RevisedSimplex.maximize(
            new double[][]{{0.0}, {1.0}},
            new double[]{-1.0, 2.0},
            new double[]{1.0});
        check(zeroRowInfeasible.status() == RevisedSimplex.Status.INFEASIBLE,
            "全零行冲突 0 <= -1 必须返回 INFEASIBLE");
        assertAllFieldsFinite(zeroRowInfeasible, "全零行不可行终态");

        fails(ArithmeticException.class, () -> RevisedSimplex.maximize(
            new double[][]{{1e-300}},
            new double[]{1e300},
            new double[]{1.0}),
            "缩放后 RHS 溢出为 Infinity 时必须抛出 ArithmeticException");
    }

    private static void testBealeDegenerateCycling() {
        RevisedSimplex.Solution beale = RevisedSimplex.maximize(
            new double[][]{{0.5, -5.5, -2.5, 9.0}, {0.5, -1.5, -0.5, 1.0}, {1.0, 0.0, 0.0, 0.0}},
            new double[]{0.0, 0.0, 1.0},
            new double[]{10.0, -57.0, -9.0, -24.0});
        check(beale.status() == RevisedSimplex.Status.OPTIMAL, "Beale 退化问题必须收敛到 OPTIMAL");
        assertAllFieldsFinite(beale, "Beale 终态");
        check(Math.abs(beale.objective() - 1.0) <= 1e-10, "Beale 最优目标应为 1.0");
        check(beale.kkt() < 1e-10, "Beale KKT 残差应小于 1e-10");
        check(beale.phaseTwoPivots() < 12, "Bland 规则应在有限步内打破 Beale 循环");
    }

    private static void testNonFiniteInputRejection() {
        fails(IllegalArgumentException.class, () -> RevisedSimplex.maximize(
            new double[][]{{1.0}}, new double[]{Double.NaN}, new double[]{1.0}),
            "NaN RHS 必须抛出 IllegalArgumentException");
        fails(IllegalArgumentException.class, () -> RevisedSimplex.maximize(
            new double[][]{{1.0}}, new double[]{Double.POSITIVE_INFINITY}, new double[]{1.0}),
            "+Infinity RHS 必须抛出 IllegalArgumentException");
        fails(IllegalArgumentException.class, () -> RevisedSimplex.maximize(
            new double[][]{{Double.NaN}}, new double[]{1.0}, new double[]{1.0}),
            "NaN 矩阵元素必须抛出 IllegalArgumentException");
        fails(IllegalArgumentException.class, () -> RevisedSimplex.maximize(
            new double[][]{{1.0}}, new double[]{1.0}, new double[]{Double.NEGATIVE_INFINITY}),
            "-Infinity 目标系数必须抛出 IllegalArgumentException");
    }

    private static void testNullInputRejection() {
        fails(IllegalArgumentException.class, () -> RevisedSimplex.maximize(
            null, new double[]{1.0}, new double[]{1.0}),
            "null 矩阵必须抛出 IllegalArgumentException");
        fails(IllegalArgumentException.class, () -> RevisedSimplex.maximize(
            new double[][]{null}, new double[]{1.0}, new double[]{1.0}),
            "含 null 行的矩阵必须抛出 IllegalArgumentException");
        fails(IllegalArgumentException.class, () -> RevisedSimplex.maximize(
            new double[][]{{1.0}}, null, new double[]{1.0}),
            "null RHS 必须抛出 IllegalArgumentException");
        fails(IllegalArgumentException.class, () -> RevisedSimplex.maximize(
            new double[][]{{1.0}}, new double[]{1.0}, null),
            "null 目标向量必须抛出 IllegalArgumentException");
    }

    private static void testSolutionCompactConstructorGuards() {
        fails(IllegalArgumentException.class, () -> new RevisedSimplex.Solution(
            null, new double[0], new double[0], 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0),
            "null 状态必须被 Solution 构造器拒绝");
        fails(IllegalArgumentException.class, () -> new RevisedSimplex.Solution(
            RevisedSimplex.Status.INFEASIBLE, null, new double[0], 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0),
            "null primal 向量必须被 Solution 构造器拒绝");
        fails(IllegalArgumentException.class, () -> new RevisedSimplex.Solution(
            RevisedSimplex.Status.INFEASIBLE, new double[0], null, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0),
            "null dual 向量必须被 Solution 构造器拒绝");
        fails(IllegalArgumentException.class, () -> new RevisedSimplex.Solution(
            RevisedSimplex.Status.INFEASIBLE, new double[0], new double[0],
            Double.NaN, 0.0, 0.0, 0.0, 0.0, 0, 0),
            "非最优终态 NaN objective 必须被 Solution 构造器拒绝");
        fails(IllegalArgumentException.class, () -> new RevisedSimplex.Solution(
            RevisedSimplex.Status.UNBOUNDED, new double[]{Double.POSITIVE_INFINITY}, new double[0],
            0.0, 0.0, 0.0, 0.0, 0.0, 0, 0),
            "非最优终态 Infinity primal 必须被 Solution 构造器拒绝");
    }

    private static void testOriginalEconomyEquilibriumCertificate() throws IOException {
        Path certificatePath = Path.of("docs/phase10/economy/economy_lp_certificate.tsv");
        if (!Files.isRegularFile(certificatePath)) {
            return;
        }
        double[] objective = null;
        double[] expectedPrimal = null;
        double[] bounds = null;
        List<double[]> rows = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(certificatePath)) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.split("\t");
                double[] values = parseDoubles(parts, 1);
                if ("objective".equals(parts[0])) {
                    objective = values;
                } else if ("primal".equals(parts[0])) {
                    expectedPrimal = values;
                } else if ("bounds".equals(parts[0])) {
                    bounds = values;
                } else if ("constraint".equals(parts[0])) {
                    rows.add(values);
                }
            }
        }
        check(objective != null && expectedPrimal != null && bounds != null && !rows.isEmpty(),
            "经济均衡基线证书 TSV 结构必须完整");
        RevisedSimplex.Solution solved = RevisedSimplex.maximize(
            rows.toArray(double[][]::new), bounds, objective);
        check(solved.status() == RevisedSimplex.Status.OPTIMAL, "原版经济均衡 LP 必须返回 OPTIMAL");
        assertAllFieldsFinite(solved, "原版经济均衡终态");
        check(solved.kkt() < 1e-10, "原版经济均衡 KKT 残差应保持 < 1e-10，实际=" + solved.kkt());
        double maxDiff = 0.0;
        for (int index = 0; index < expectedPrimal.length; index++) {
            maxDiff = Math.max(maxDiff, Math.abs(solved.primal()[index] - expectedPrimal[index]));
        }
        check(maxDiff <= 1e-10, "原版经济均衡原始解误差不应偏移，maxDiff=" + maxDiff);
    }

    private static double[] parseDoubles(String[] cells, int startIndex) {
        double[] values = new double[cells.length - startIndex];
        for (int index = startIndex; index < cells.length; index++) {
            values[index - startIndex] = Double.parseDouble(cells[index]);
        }
        return values;
    }

    private static void assertAllFieldsFinite(RevisedSimplex.Solution solution, String label) {
        check(Double.isFinite(solution.objective()), label + ": objective 必须有限");
        check(Double.isFinite(solution.primalResidual()), label + ": primalResidual 必须有限");
        check(Double.isFinite(solution.dualResidual()), label + ": dualResidual 必须有限");
        check(Double.isFinite(solution.complementarity()), label + ": complementarity 必须有限");
        check(Double.isFinite(solution.dualityGap()), label + ": dualityGap 必须有限");
        check(Double.isFinite(solution.kkt()), label + ": kkt 必须有限");
        for (double value : solution.primal()) {
            check(Double.isFinite(value), label + ": primal 元素必须有限");
        }
        for (double value : solution.dual()) {
            check(Double.isFinite(value), label + ": dual 元素必须有限");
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
        assertions++;
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
