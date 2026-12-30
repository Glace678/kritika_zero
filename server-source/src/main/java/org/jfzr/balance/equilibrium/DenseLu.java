// 【模块职责】以部分主元 LU 分解求解稠密线性系统。
// 【上游入口与下游输出】EnhancementChain 与 RevisedSimplex 提供矩阵及右侧向量；返回解或逆矩阵。
// 【线程模型与不变量】构造复制输入矩阵，解向量与调用者原数组分离；近奇异时拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】改主元阈值后对原方程复算残差，不以分解成功代替稳定性证明。

package org.jfzr.balance.equilibrium;

/**
 * Solves dense square systems using PA = LU and partial row pivoting.
 * Values use the input system's units; the factorization does not mutate the caller's matrix.
 * Always check the residual on the original system. A small pivot is not reliable at arbitrary scales.
 */
public final class DenseLu {
    private static final double MIN_RELATIVE_PIVOT = 1e-15;
    private final double[][] factors;
    private final int[] permutation;

    public DenseLu(double[][] matrix) {
        int size = matrix.length;
        if (size == 0) {
            throw new IllegalArgumentException("Empty system");
        }
        factors = new double[size][];
        permutation = new int[size];
        double scale = 0.0;
        for (int row = 0; row < size; row++) {
            if (matrix[row].length != size) {
                throw new IllegalArgumentException("Matrix must be square");
            }
            factors[row] = matrix[row].clone();
            permutation[row] = row;
            for (double value : factors[row]) {
                if (!Double.isFinite(value)) {
                    throw new IllegalArgumentException("Non-finite matrix value");
                }
                scale = Math.max(scale, Math.abs(value));
            }
        }
        for (int column = 0; column < size; column++) {
            pivot(column, scale);
            eliminate(column);
        }
    }

    private void pivot(int column, double scale) {
        if (!Double.isFinite(factors[column][column])) {
            throw new ArithmeticException("Non-finite pivot candidate");
        }
        int best = column;
        for (int row = column + 1; row < factors.length; row++) {
            double candidate = factors[row][column];
            if (!Double.isFinite(candidate)) {
                throw new ArithmeticException("Non-finite pivot candidate");
            }
            if (Math.abs(candidate) > Math.abs(factors[best][column])) {
                best = row;
            }
        }
        double pivotAbs = Math.abs(factors[best][column]);
        if (!Double.isFinite(pivotAbs) || !(pivotAbs > scale * MIN_RELATIVE_PIVOT)) {
            throw new ArithmeticException("Singular or numerically rank-deficient basis");
        }
        double[] savedRow = factors[column];
        factors[column] = factors[best];
        factors[best] = savedRow;
        int savedRowIndex = permutation[column];
        permutation[column] = permutation[best];
        permutation[best] = savedRowIndex;
    }

    private void eliminate(int column) {
        for (int row = column + 1; row < factors.length; row++) {
            double multiplier = factors[row][column] / factors[column][column];
            if (!Double.isFinite(multiplier)) {
                throw new ArithmeticException("Non-finite LU elimination factor");
            }
            factors[row][column] = multiplier;
            for (int trailingColumn = column + 1; trailingColumn < factors.length; trailingColumn++) {
                double updated = factors[row][trailingColumn] - multiplier * factors[column][trailingColumn];
                if (!Double.isFinite(updated)) {
                    throw new ArithmeticException("Non-finite LU elimination factor");
                }
                factors[row][trailingColumn] = updated;
            }
        }
    }

    public double[] solve(double[] rhs) {
        int size = factors.length;
        if (rhs.length != size) {
            throw new IllegalArgumentException("RHS dimension mismatch");
        }
        for (double entry : rhs) {
            if (!Double.isFinite(entry)) {
                throw new IllegalArgumentException("Non-finite RHS value");
            }
        }
        double[] solution = new double[size];
        for (int row = 0; row < size; row++) {
            double value = rhs[permutation[row]];
            for (int column = 0; column < row; column++) {
                value -= factors[row][column] * solution[column];
            }
            if (!Double.isFinite(value)) {
                throw new ArithmeticException("Non-finite linear system solution");
            }
            solution[row] = value;
        }
        for (int row = size - 1; row >= 0; row--) {
            double value = solution[row];
            for (int column = row + 1; column < size; column++) {
                value -= factors[row][column] * solution[column];
            }
            double solved = value / factors[row][row];
            if (!Double.isFinite(solved)) {
                throw new ArithmeticException("Non-finite linear system solution");
            }
            solution[row] = solved;
        }
        return solution;
    }

    public double[][] inverse() {
        int size = factors.length;
        double[][] inverse = new double[size][size];
        double[] rhs = new double[size];
        for (int column = 0; column < size; column++) {
            rhs[column] = 1.0;
            double[] solution = solve(rhs);
            rhs[column] = 0.0;
            for (int row = 0; row < size; row++) {
                inverse[row][column] = solution[row];
            }
        }
        return inverse;
    }
}
