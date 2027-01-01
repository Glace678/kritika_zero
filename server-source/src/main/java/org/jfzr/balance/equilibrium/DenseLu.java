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
    private static final double MIN_RELATIVE_PIVOT = 1e-12;
    private static final double MAX_RELATIVE_RESIDUAL = 1e-10;
    private static final double MAX_CONDITION_NUMBER = 1e12;
    private static final int CONDITION_ESTIMATE_ITERATIONS = 5;
    private final double[][] original;
    private final double[][] factors;
    private final int[] permutation;
    private final double matrixInfNorm;

    public DenseLu(double[][] matrix) {
        if (matrix == null) {
            throw new IllegalArgumentException("Matrix must not be null");
        }
        int size = matrix.length;
        if (size == 0) {
            throw new IllegalArgumentException("Empty system");
        }
        original = new double[size][];
        factors = new double[size][];
        permutation = new int[size];
        double scale = copyAndMeasureScale(matrix, size);
        if (!Double.isFinite(scale) || scale < Double.MIN_NORMAL) {
            throw new IllegalArgumentException("Matrix scale is zero or subnormal");
        }
        for (int column = 0; column < size; column++) {
            pivot(column, scale);
            eliminate(column);
        }
        matrixInfNorm = infinityNorm(original);
        validateConditionNumber();
    }

    private double copyAndMeasureScale(double[][] matrix, int size) {
        double scale = 0.0;
        for (int row = 0; row < size; row++) {
            if (matrix[row] == null) {
                throw new IllegalArgumentException("Matrix row must not be null");
            }
            if (matrix[row].length != size) {
                throw new IllegalArgumentException("Matrix must be square");
            }
            original[row] = matrix[row].clone();
            factors[row] = matrix[row].clone();
            permutation[row] = row;
            scale = Math.max(scale, maxAbsFinite(factors[row], "Non-finite matrix value"));
        }
        return scale;
    }

    private static double maxAbsFinite(double[] values, String errorMessage) {
        double maxAbs = 0.0;
        for (double value : values) {
            if (!Double.isFinite(value)) {
                throw new IllegalArgumentException(errorMessage);
            }
            maxAbs = Math.max(maxAbs, Math.abs(value));
        }
        return maxAbs;
    }

    private static double infinityNorm(double[][] matrix) {
        double maxRowSum = 0.0;
        for (double[] row : matrix) {
            double rowSum = 0.0;
            for (double value : row) {
                rowSum += Math.abs(value);
            }
            maxRowSum = Math.max(maxRowSum, rowSum);
        }
        return maxRowSum;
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
        double pivotFloor = Math.max(scale * MIN_RELATIVE_PIVOT, Double.MIN_NORMAL);
        if (!Double.isFinite(pivotAbs) || !(pivotAbs > pivotFloor)) {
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
        if (rhs == null) {
            throw new IllegalArgumentException("RHS must not be null");
        }
        int size = factors.length;
        if (rhs.length != size) {
            throw new IllegalArgumentException("RHS dimension mismatch");
        }
        double rhsNorm = maxAbsFinite(rhs, "Non-finite RHS value");
        double[] solution = solveRaw(rhs);
        verifySolution(rhs, solution, rhsNorm);
        return solution;
    }

    private double[] solveRaw(double[] rhs) {
        int size = factors.length;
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

    private double[] solveTransposeRaw(double[] rhs) {
        int size = factors.length;
        double[] intermediate = new double[size];
        for (int row = 0; row < size; row++) {
            double value = rhs[row];
            for (int column = 0; column < row; column++) {
                value -= factors[column][row] * intermediate[column];
            }
            double solved = value / factors[row][row];
            if (!Double.isFinite(solved)) {
                throw new ArithmeticException("Non-finite transpose linear system solution");
            }
            intermediate[row] = solved;
        }
        for (int row = size - 1; row >= 0; row--) {
            double value = intermediate[row];
            for (int column = row + 1; column < size; column++) {
                value -= factors[column][row] * intermediate[column];
            }
            if (!Double.isFinite(value)) {
                throw new ArithmeticException("Non-finite transpose linear system solution");
            }
            intermediate[row] = value;
        }
        double[] solution = new double[size];
        for (int row = 0; row < size; row++) {
            solution[permutation[row]] = intermediate[row];
        }
        return solution;
    }

    private void validateConditionNumber() {
        int size = factors.length;
        if (size == 1) {
            return;
        }
        double invInfNormEstimate;
        try {
            invInfNormEstimate = estimateInverseInfNorm(size);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Linear system condition number exceeded threshold", overflow);
        }
        double estimatedCondition = matrixInfNorm * invInfNormEstimate;
        if (!Double.isFinite(estimatedCondition) || estimatedCondition > MAX_CONDITION_NUMBER) {
            throw new IllegalArgumentException("Linear system condition number exceeded threshold");
        }
    }

    private double estimateInverseInfNorm(int size) {
        double[] probe = new double[size];
        double initialWeight = 1.0 / size;
        for (int index = 0; index < size; index++) {
            probe[index] = initialWeight;
        }
        double[] x = solveTransposeRaw(probe);
        double bestEstimate = oneNorm(x);
        if (!Double.isFinite(bestEstimate)) {
            return Double.POSITIVE_INFINITY;
        }
        for (int iteration = 0; iteration < CONDITION_ESTIMATE_ITERATIONS; iteration++) {
            double[] signs = signVector(x);
            double[] z = solveRaw(signs);
            int maxIndex = argMaxAbs(z);
            double zMax = Math.abs(z[maxIndex]);
            double zDotProbe = dot(z, probe);
            if (!Double.isFinite(zMax) || !Double.isFinite(zDotProbe)) {
                return Double.POSITIVE_INFINITY;
            }
            if (zMax <= zDotProbe) {
                break;
            }
            probe = unitBasis(size, maxIndex);
            x = solveTransposeRaw(probe);
            double candidate = oneNorm(x);
            if (!Double.isFinite(candidate)) {
                return Double.POSITIVE_INFINITY;
            }
            if (candidate <= bestEstimate) {
                break;
            }
            bestEstimate = candidate;
        }
        return Math.max(bestEstimate, alternatingProbeEstimate(size));
    }

    private double alternatingProbeEstimate(int size) {
        double[] probe = new double[size];
        double probeNorm = 0.0;
        double denom = size - 1.0;
        for (int index = 0; index < size; index++) {
            double sign = (index & 1) == 0 ? 1.0 : -1.0;
            double entry = sign * (1.0 + index / denom);
            probe[index] = entry;
            probeNorm += Math.abs(entry);
        }
        double[] x = solveTransposeRaw(probe);
        double xNorm = oneNorm(x);
        if (!Double.isFinite(xNorm)) {
            return Double.POSITIVE_INFINITY;
        }
        return xNorm / probeNorm;
    }

    private static double oneNorm(double[] values) {
        double sum = 0.0;
        for (double value : values) {
            sum += Math.abs(value);
        }
        return sum;
    }

    private static double[] signVector(double[] values) {
        double[] signs = new double[values.length];
        for (int index = 0; index < values.length; index++) {
            signs[index] = values[index] >= 0.0 ? 1.0 : -1.0;
        }
        return signs;
    }

    private static int argMaxAbs(double[] values) {
        int bestIndex = 0;
        double bestAbs = Math.abs(values[0]);
        for (int index = 1; index < values.length; index++) {
            double candidate = Math.abs(values[index]);
            if (candidate > bestAbs) {
                bestAbs = candidate;
                bestIndex = index;
            }
        }
        return bestIndex;
    }

    private static double dot(double[] left, double[] right) {
        double sum = 0.0;
        for (int index = 0; index < left.length; index++) {
            sum += left[index] * right[index];
        }
        return sum;
    }

    private static double[] unitBasis(int size, int index) {
        double[] basis = new double[size];
        basis[index] = 1.0;
        return basis;
    }

    private void verifySolution(double[] rhs, double[] solution, double rhsNorm) {
        double solutionNorm = maxAbsFinite(solution, "Non-finite linear system solution");
        double residualNorm = maxResidual(rhs, solution);
        if (!Double.isFinite(residualNorm)) {
            throw new IllegalArgumentException("Linear system residual is non-finite");
        }
        double denominator = matrixInfNorm * solutionNorm + rhsNorm;
        if (residualNorm > 0.0 && denominator > 0.0) {
            if (!Double.isFinite(denominator) || residualNorm / denominator > MAX_RELATIVE_RESIDUAL) {
                throw new IllegalArgumentException("Linear system relative residual exceeded threshold");
            }
        }
        if (rhsNorm > 0.0) {
            double amplification = matrixInfNorm * (solutionNorm / rhsNorm);
            if (!Double.isFinite(amplification) || amplification > MAX_CONDITION_NUMBER) {
                throw new IllegalArgumentException("Linear system condition number exceeded threshold");
            }
        }
    }

    private double maxResidual(double[] rhs, double[] solution) {
        double maxResidual = 0.0;
        for (int row = 0; row < original.length; row++) {
            double product = 0.0;
            for (int column = 0; column < original.length; column++) {
                product += original[row][column] * solution[column];
            }
            maxResidual = Math.max(maxResidual, Math.abs(product - rhs[row]));
        }
        return maxResidual;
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
