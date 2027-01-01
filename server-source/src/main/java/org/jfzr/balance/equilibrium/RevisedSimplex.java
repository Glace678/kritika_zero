// 【模块职责】用两阶段修正单纯形求非负约束下的线性最大化。
// 【上游入口与下游输出】EconomyPlan 提交矩阵、边界与目标；调用 DenseLu，返回原始解、对偶与残差。
// 【线程模型与不变量】索引跨阶段保持，遵守最小索引选元；可行、有界与最优必须分别判断。
// 【安全修改指南（供人类与轻量 AI 阅读）】改容差后检查原始单位下的可行性、互补和对偶间隙，不只看收敛状态。

package org.jfzr.balance.equilibrium;

import java.util.Arrays;

/**
 * Maximizes c'x subject to Ax <= b, x >= 0, with an explicit Phase I feasible basis search.
 * Solves B x_B = b, B^T y = c_B, and B d = a_j instead of pivoting a full tableau.
 * Variable indices are permanent across phases so Bland's minimum-index ordering is preserved.
 * Rescale poorly conditioned inputs before solving; the certificate checks the original units.
 */
public final class RevisedSimplex {
    private static final double TOLERANCE = 1e-12;
    private static final double RELATIVE_TOLERANCE = 1e-9;
    private static final int ITERATION_LIMIT = 20_000;

    public enum Status {
        OPTIMAL, INFEASIBLE, UNBOUNDED
    }

    public record Solution(Status status, double[] primal, double[] dual, double objective,
                           double primalResidual, double dualResidual, double complementarity,
                           double dualityGap, int phaseOnePivots, int phaseTwoPivots) {
        public Solution {
            if (status == null || primal == null || dual == null) {
                throw new IllegalArgumentException("LP solution status and vectors must not be null");
            }
            // 非最优终态强制保证所有诊断标量与向量有限；OPTIMAL 由 certify 严格校验有限性，
            // 同时保留外部测试构造合成非有限 OPTIMAL 样本以验证 EconomyPlan 验收门禁。
            if (status != Status.OPTIMAL) {
                requireFiniteSolutionFields(primal, dual, objective, primalResidual, dualResidual,
                    complementarity, dualityGap);
            }
        }

        public double kkt() {
            return Math.max(Math.max(primalResidual, dualResidual), Math.max(complementarity, dualityGap));
        }
    }

    private record StandardForm(double[][] matrix, double[] rhs, double[] signs, double[] rowScales,
                                int[] basis, int ordinaryColumns) {
    }

    private record BasisState(DenseLu factor, double[] values, double[] dual) {
    }

    private record Iteration(Status status, BasisState state, int pivots) {
    }

    private RevisedSimplex() {
    }

    public static Solution maximize(double[][] matrix, double[] rhs, double[] objective) {
        StandardForm form = standardForm(matrix, rhs, objective);
        int totalColumns = form.matrix()[0].length;
        double[] phaseOneCost = new double[totalColumns];
        Arrays.fill(phaseOneCost, form.ordinaryColumns(), totalColumns, -1.0);
        Iteration phaseOne = optimize(form, phaseOneCost, totalColumns);
        if (phaseOne.status() != Status.OPTIMAL) {
            throw new ArithmeticException("Phase I auxiliary objective unexpectedly unbounded");
        }
        double feasibilityTolerance = scaledTolerance(maxAbs(form.rhs()));
        if (artificialMass(form, phaseOne.state()) > feasibilityTolerance) {
            return terminal(Status.INFEASIBLE, phaseOne.pivots(), 0);
        }
        int cleanupPivots = clearArtificialBasis(form, phaseOneCost);
        double[] phaseTwoCost = Arrays.copyOf(objective, totalColumns);
        Iteration phaseTwo = optimize(form, phaseTwoCost, form.ordinaryColumns());
        int phaseOnePivots = phaseOne.pivots() + cleanupPivots;
        if (phaseTwo.status() != Status.OPTIMAL) {
            return terminal(phaseTwo.status(), phaseOnePivots, phaseTwo.pivots());
        }
        return certify(form, phaseTwo, matrix, rhs, objective, phaseOnePivots);
    }

    private static StandardForm standardForm(double[][] matrix, double[] rhs, double[] objective) {
        if (matrix == null || rhs == null || objective == null) {
            throw new IllegalArgumentException("LP input must not be null");
        }
        if (matrix.length == 0 || matrix.length != rhs.length || objective.length == 0) {
            throw new IllegalArgumentException("Wrong linear program dimensions");
        }
        requireFinite(objective);
        requireFinite(rhs);
        int rows = rhs.length;
        int originalColumns = objective.length;
        int ordinaryColumns = originalColumns + rows;
        int artificialCount = 0;
        for (double bound : rhs) {
            if (bound < 0) {
                artificialCount++;
            }
        }
        double[][] standardMatrix = new double[rows][ordinaryColumns + artificialCount];
        double[] signs = new double[rows];
        double[] rowScales = new double[rows];
        double[] positiveRhs = new double[rows];
        int[] basis = new int[rows];
        int nextArtificialColumn = ordinaryColumns;
        for (int row = 0; row < rows; row++) {
            if (matrix[row] == null || matrix[row].length != originalColumns) {
                throw new IllegalArgumentException("Wrong matrix row width");
            }
            requireFinite(matrix[row]);
            signs[row] = rhs[row] < 0 ? -1.0 : 1.0;
            rowScales[row] = rowInfinityNorm(matrix[row]);
            populateScaledRow(standardMatrix[row], matrix[row], rhs[row], signs[row], rowScales[row],
                positiveRhs, row, originalColumns);
            basis[row] = originalColumns + row;
            if (rhs[row] < 0) {
                standardMatrix[row][nextArtificialColumn] = 1.0;
                basis[row] = nextArtificialColumn++;
            }
        }
        return new StandardForm(standardMatrix, positiveRhs, signs, rowScales, basis, ordinaryColumns);
    }

    private static double rowInfinityNorm(double[] row) {
        double max = 0.0;
        for (double value : row) {
            max = Math.max(max, Math.abs(value));
        }
        return max > 0.0 ? max : 1.0;
    }

    private static void populateScaledRow(double[] standardRow, double[] originalRow, double bound,
                                          double sign, double rowScale, double[] positiveRhs,
                                          int row, int originalColumns) {
        double scaledRhs = (sign * bound) / rowScale;
        if (!Double.isFinite(scaledRhs)) {
            throw new ArithmeticException("Non-finite scaled RHS");
        }
        positiveRhs[row] = scaledRhs;
        for (int column = 0; column < originalColumns; column++) {
            double scaledEntry = (sign * originalRow[column]) / rowScale;
            if (!Double.isFinite(scaledEntry)) {
                throw new ArithmeticException("Non-finite scaled constraint coefficient");
            }
            standardRow[column] = scaledEntry;
        }
        standardRow[originalColumns + row] = sign;
    }

    private static void requireFinite(double[] values) {
        for (double value : values) {
            if (!Double.isFinite(value)) {
                throw new IllegalArgumentException("LP input must be finite");
            }
        }
    }

    private static BasisState evaluate(StandardForm form, double[] cost) {
        int rows = form.basis().length;
        double[][] matrix = new double[rows][rows];
        double[][] transpose = new double[rows][rows];
        double[] basicCosts = new double[rows];
        for (int column = 0; column < rows; column++) {
            int variable = form.basis()[column];
            basicCosts[column] = cost[variable];
            for (int row = 0; row < rows; row++) {
                double value = form.matrix()[row][variable];
                matrix[row][column] = value;
                transpose[column][row] = value;
            }
        }
        DenseLu factor = new DenseLu(matrix);
        double[] values = factor.solve(form.rhs());
        double valuesScale = maxAbs(form.rhs());
        for (double value : values) {
            if (!Double.isFinite(value)) {
                throw new ArithmeticException("Basis lost numerical primal feasibility");
            }
            valuesScale = Math.max(valuesScale, Math.abs(value));
        }
        double primalTolerance = scaledTolerance(valuesScale);
        for (int row = 0; row < values.length; row++) {
            if (values[row] < -64 * primalTolerance) {
                throw new ArithmeticException("Basis lost numerical primal feasibility");
            }
            values[row] = Math.max(0.0, values[row]);
        }
        double[] dual = new DenseLu(transpose).solve(basicCosts);
        for (double dualValue : dual) {
            if (!Double.isFinite(dualValue)) {
                throw new ArithmeticException("Basis lost numerical dual feasibility");
            }
        }
        return new BasisState(factor, values, dual);
    }

    private static boolean[] membership(StandardForm form, int columns) {
        boolean[] basic = new boolean[columns];
        for (int variable : form.basis()) {
            basic[variable] = true;
        }
        return basic;
    }

    private static int entering(StandardForm form, double[] cost, double[] dual, int enteringLimit) {
        boolean[] basic = membership(form, cost.length);
        double dualScale = maxAbs(dual);
        for (int column = 0; column < enteringLimit; column++) {
            if (basic[column]) {
                continue;
            }
            double[] columnValues = column(form.matrix(), column);
            double reducedCost = cost[column] - dot(dual, columnValues);
            if (!Double.isFinite(reducedCost)) {
                throw new ArithmeticException("Non-finite reduced cost");
            }
            double columnScale = Math.max(absDot(dual, columnValues), dualScale * maxAbs(columnValues));
            double reducedCostScale = Math.max(Math.abs(cost[column]), columnScale);
            if (reducedCost > scaledTolerance(reducedCostScale)) {
                return column;
            }
        }
        return -1;
    }

    private static int leaving(int[] basis, double[] values, double[] direction) {
        int selected = -1;
        double smallestRatio = Double.POSITIVE_INFINITY;
        double directionScale = 0.0;
        for (double component : direction) {
            if (!Double.isFinite(component)) {
                throw new ArithmeticException("Non-finite pivot direction");
            }
            directionScale = Math.max(directionScale, Math.abs(component));
        }
        double directionTolerance = scaledTolerance(directionScale);
        for (int row = 0; row < basis.length; row++) {
            if (direction[row] <= directionTolerance) {
                continue;
            }
            double ratio = values[row] / direction[row];
            if (!Double.isFinite(ratio)) {
                throw new ArithmeticException("Non-finite ratio test");
            }
            if (selected < 0) {
                smallestRatio = ratio;
                selected = row;
                continue;
            }
            double ratioTolerance = scaledTolerance(Math.max(ratio, smallestRatio));
            boolean tied = Math.abs(ratio - smallestRatio) <= ratioTolerance;
            if (ratio < smallestRatio - ratioTolerance || (tied && basis[row] < basis[selected])) {
                smallestRatio = ratio;
                selected = row;
            }
        }
        return selected;
    }

    private static Iteration optimize(StandardForm form, double[] cost, int enteringLimit) {
        for (int iteration = 0; iteration < ITERATION_LIMIT; iteration++) {
            BasisState state = evaluate(form, cost);
            int entering = entering(form, cost, state.dual(), enteringLimit);
            if (entering < 0) {
                return new Iteration(Status.OPTIMAL, state, iteration);
            }
            double[] direction = state.factor().solve(column(form.matrix(), entering));
            int leaving = leaving(form.basis(), state.values(), direction);
            if (leaving < 0) {
                return new Iteration(Status.UNBOUNDED, state, iteration);
            }
            form.basis()[leaving] = entering;
        }
        throw new ArithmeticException("Iteration guard reached; try rescaling or exact arithmetic");
    }

    private static double artificialMass(StandardForm form, BasisState state) {
        double mass = 0;
        for (int row = 0; row < form.basis().length; row++) {
            if (form.basis()[row] >= form.ordinaryColumns()) {
                mass += state.values()[row];
                if (!Double.isFinite(mass)) {
                    throw new ArithmeticException("Non-finite artificial mass");
                }
            }
        }
        return mass;
    }

    private static int clearArtificialBasis(StandardForm form, double[] phaseOneCost) {
        int pivots = 0;
        for (int row = 0; row < form.basis().length; row++) {
            if (form.basis()[row] < form.ordinaryColumns()) {
                continue;
            }
            BasisState state = evaluate(form, phaseOneCost);
            boolean[] basic = membership(form, phaseOneCost.length);
            int replacement = redundantRowReplacement(form, state, basic, row);
            if (replacement >= 0) {
                form.basis()[row] = replacement;
                pivots++;
            }
            // No ordinary pivot means this transformed equation is redundant at a = 0.
        }
        return pivots;
    }

    private static int redundantRowReplacement(StandardForm form, BasisState state, boolean[] basic, int row) {
        for (int column = 0; column < form.ordinaryColumns(); column++) {
            if (basic[column]) {
                continue;
            }
            double[] direction = state.factor().solve(column(form.matrix(), column));
            if (!Double.isFinite(direction[row])) {
                throw new ArithmeticException("Non-finite redundant row replacement direction");
            }
            if (Math.abs(direction[row]) > scaledTolerance(maxAbs(direction))) {
                return column;
            }
        }
        return -1;
    }

    private static Solution certify(StandardForm form, Iteration result, double[][] matrix, double[] rhs,
                                    double[] objective, int phaseOnePivots) {
        double[] primal = new double[objective.length];
        double[] dual = result.state().dual().clone();
        for (int row = 0; row < rhs.length; row++) {
            int variable = form.basis()[row];
            if (variable < primal.length) {
                primal[variable] = result.state().values()[row];
            }
            dual[row] = (form.signs()[row] * dual[row]) / form.rowScales()[row];
        }
        double primalResidual = 0;
        double dualResidual = 0;
        double complementarity = 0;
        for (int row = 0; row < rhs.length; row++) {
            double slack = rhs[row] - dot(matrix[row], primal);
            primalResidual = Math.max(primalResidual, -slack);
            dualResidual = Math.max(dualResidual, -dual[row]);
            complementarity = Math.max(complementarity, Math.abs(dual[row] * slack));
        }
        for (int column = 0; column < primal.length; column++) {
            double reducedSlack = dot(column(matrix, column), dual) - objective[column];
            primalResidual = Math.max(primalResidual, -primal[column]);
            dualResidual = Math.max(dualResidual, -reducedSlack);
            complementarity = Math.max(complementarity, Math.abs(primal[column] * reducedSlack));
        }
        double value = dot(primal, objective);
        double gap = Math.abs(dot(dual, rhs) - value);
        requireFiniteCertificate(primal, dual, value, primalResidual, dualResidual, complementarity, gap);
        return new Solution(Status.OPTIMAL, primal, dual, value, primalResidual, dualResidual,
            complementarity, gap, phaseOnePivots, result.pivots());
    }

    private static void requireFiniteCertificate(double[] primal, double[] dual, double value,
                                                 double primalResidual, double dualResidual,
                                                 double complementarity, double dualityGap) {
        if (!Double.isFinite(value) || !Double.isFinite(primalResidual) || !Double.isFinite(dualResidual)
            || !Double.isFinite(complementarity) || !Double.isFinite(dualityGap)) {
            throw new ArithmeticException("Non-finite KKT certificate");
        }
        for (double coordinate : primal) {
            if (!Double.isFinite(coordinate)) {
                throw new ArithmeticException("Non-finite KKT certificate");
            }
        }
        for (double coordinate : dual) {
            if (!Double.isFinite(coordinate)) {
                throw new ArithmeticException("Non-finite KKT certificate");
            }
        }
    }

    private static void requireFiniteSolutionFields(double[] primal, double[] dual, double value,
                                                    double primalResidual, double dualResidual,
                                                    double complementarity, double dualityGap) {
        if (!Double.isFinite(value) || !Double.isFinite(primalResidual) || !Double.isFinite(dualResidual)
            || !Double.isFinite(complementarity) || !Double.isFinite(dualityGap)) {
            throw new IllegalArgumentException("LP solution scalars must be finite");
        }
        requireFinite(primal);
        requireFinite(dual);
    }

    private static Solution terminal(Status status, int phaseOnePivots, int phaseTwoPivots) {
        return new Solution(status, new double[0], new double[0], 0.0, 0.0, 0.0,
            0.0, 0.0, phaseOnePivots, phaseTwoPivots);
    }

    private static double scaledTolerance(double scale) {
        if (!Double.isFinite(scale) || scale <= 0.0) {
            return TOLERANCE;
        }
        return Math.min(TOLERANCE, Math.max(Double.MIN_NORMAL, scale * RELATIVE_TOLERANCE));
    }

    private static double maxAbs(double[] values) {
        double max = 0.0;
        for (double value : values) {
            if (Double.isFinite(value)) {
                max = Math.max(max, Math.abs(value));
            }
        }
        return max;
    }

    private static double absDot(double[] lhs, double[] rhs) {
        double sum = 0.0;
        for (int index = 0; index < lhs.length; index++) {
            sum += Math.abs(lhs[index] * rhs[index]);
        }
        return sum;
    }

    private static double[] column(double[][] matrix, int column) {
        double[] values = new double[matrix.length];
        for (int row = 0; row < matrix.length; row++) {
            values[row] = matrix[row][column];
        }
        return values;
    }

    private static double dot(double[] lhs, double[] rhs) {
        double sum = 0;
        for (int index = 0; index < lhs.length; index++) {
            sum += lhs[index] * rhs[index];
        }
        return sum;
    }
}
