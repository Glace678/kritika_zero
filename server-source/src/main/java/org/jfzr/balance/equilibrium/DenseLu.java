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
        int best = column;
        for (int row = column + 1; row < factors.length; row++) {
            if (Math.abs(factors[row][column]) > Math.abs(factors[best][column])) {
                best = row;
            }
        }
        if (Math.abs(factors[best][column]) <= scale * MIN_RELATIVE_PIVOT) {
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
            factors[row][column] = multiplier;
            for (int trailingColumn = column + 1; trailingColumn < factors.length; trailingColumn++) {
                factors[row][trailingColumn] -= multiplier * factors[column][trailingColumn];
            }
        }
    }

    public double[] solve(double[] rhs) {
        int size = factors.length;
        if (rhs.length != size) {
            throw new IllegalArgumentException("RHS dimension mismatch");
        }
        double[] solution = new double[size];
        for (int row = 0; row < size; row++) {
            double value = rhs[permutation[row]];
            for (int column = 0; column < row; column++) {
                value -= factors[row][column] * solution[column];
            }
            solution[row] = value;
        }
        for (int row = size - 1; row >= 0; row--) {
            double value = solution[row];
            for (int column = row + 1; column < size; column++) {
                value -= factors[row][column] * solution[column];
            }
            solution[row] = value / factors[row][row];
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
