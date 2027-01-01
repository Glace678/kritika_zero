// 【模块职责】计算单机强化升级、失败与保底的吸收链及成本分布。
// 【上游入口与下游输出】从 SoloEconomy 获取概率和费用；给 EconomyPlan 和 CareerMonteCarlo 返回矩与分布。
// 【线程模型与不变量】成功推进并清失败数，失败保留当前强化级；概率统一为万分单位。
// 【安全修改指南（供人类与轻量 AI 阅读）】若改降级或销毁，先扩状态空间，并重算尾部概率与解析矩。

package org.jfzr.balance.equilibrium;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.balance.SoloEconomy;

/**
 * Absorbing Markov chain for an earned, ordinary solo weapon going from +0 to +15.
 * All transition values are basis points, all rewards are gold or earned binding stones.
 * Failure preserves the enhancement level; progress resets misses. Do not substitute native
 * probabilities with downgrade/destruction without extending the state and tail computation.
 */
public final class EnhancementChain {
    public static final int BASIS_POINTS = 10_000;
    public static final int TARGET_LEVEL = 15;
    public static final int UNFORCED_PITY = 11;
    private static final double PMF_SUM_TOLERANCE = 1e-6;
    private static final double VARIANCE_CLAMP_TOLERANCE = 1e-12;
    private final List<State> states = new ArrayList<>();
    private final int[] firstState;
    private final int[] fees;

    public record State(int level, int misses, int chance) {
    }

    public record Moments(
        double attempts, double attemptVariance, double gold, double goldVariance,
        double inverseResidual, double condition, double absorptionResidual
    ) {
    }

    public record Distribution(double[] attempts, double[] gold) {
    }

    public EnhancementChain(int itemLevel, int pity) {
        this(itemLevel, TARGET_LEVEL, pity);
    }

    public EnhancementChain(int itemLevel, int target, int pity) {
        if (itemLevel < 1 || itemLevel > 150 || pity < 1 || pity > UNFORCED_PITY || target < 1
            || target > TARGET_LEVEL) {
            throw new IllegalArgumentException("Unsupported equipment level or pity");
        }
        firstState = new int[target + 1];
        fees = new int[target];
        for (int level = 0; level < target; level++) {
            firstState[level] = states.size();
            fees[level] = SoloEconomy.enhanceFee(itemLevel, level);
            addReachableStates(pity, level);
        }
        firstState[target] = states.size();
    }

    private void addReachableStates(int pity, int level) {
        for (int misses = 0; misses < pity; misses++) {
            int chance = SoloEconomy.enhanceChance(level, misses);
            if (misses + 1 == pity) {
                chance = BASIS_POINTS;
            }
            states.add(new State(level, misses, chance));
            if (chance == BASIS_POINTS) {
                return;
            }
        }
    }

    public List<State> states() {
        return List.copyOf(states);
    }

    public int target() {
        return fees.length;
    }

    public int fee(int level) {
        return fees[level];
    }

    private double success(State state) {
        return state.chance() / (double) BASIS_POINTS;
    }

    public double[][] transitionMatrix() {
        int absorbing = states.size();
        double[][] matrix = new double[absorbing + 1][absorbing + 1];
        for (int row = 0; row < absorbing; row++) {
            State state = states.get(row);
            matrix[row][firstState[state.level() + 1]] = success(state);
            if (state.chance() < BASIS_POINTS) {
                matrix[row][row + 1] = 1.0 - success(state);
            }
        }
        matrix[absorbing][absorbing] = 1;
        return matrix;
    }

    public double[][] transientSystem() {
        double[][] transition = transitionMatrix();
        int size = states.size();
        double[][] system = new double[size][size];
        for (int row = 0; row < size; row++) {
            for (int column = 0; column < size; column++) {
                system[row][column] = -transition[row][column];
            }
            system[row][row] += 1.0;
        }
        return system;
    }

    public Moments analyze() {
        double[][] system = transientSystem();
        DenseLu factor = new DenseLu(system);
        double[][] inverse = factor.inverse();
        double[] unitReward = new double[states.size()];
        double[] goldReward = new double[states.size()];
        double[] absorption = new double[states.size()];
        double[][] transition = transitionMatrix();
        Arrays.fill(unitReward, 1.0);
        for (int row = 0; row < states.size(); row++) {
            goldReward[row] = fee(states.get(row).level());
            absorption[row] = transition[row][states.size()];
        }
        double[] attempts = factor.solve(unitReward);
        double[] gold = factor.solve(goldReward);
        double absorptionResidual = 0;
        for (double value : factor.solve(absorption)) {
            absorptionResidual = Math.max(absorptionResidual, Math.abs(value - 1.0));
        }
        return new Moments(
            attempts[0], variance(factor, unitReward, attempts),
            gold[0], variance(factor, goldReward, gold),
            inverseResidual(system, inverse), infinityNorm(system) * infinityNorm(inverse), absorptionResidual
        );
    }

    private static double variance(DenseLu factor, double[] reward, double[] mean) {
        // Given immediate deterministic r, E[(r + X)^2] = 2 r E[r + X] - r^2 + E[X^2].
        double[] momentRhs = new double[reward.length];
        for (int row = 0; row < reward.length; row++) {
            momentRhs[row] = reward[row] * (2.0 * mean[row] - reward[row]);
        }
        double secondMoment = factor.solve(momentRhs)[0];
        double rawVariance = secondMoment - mean[0] * mean[0];
        return guardVariance(rawVariance);
    }

    private static double guardVariance(double rawVariance) {
        if (!Double.isFinite(rawVariance)) {
            throw new IllegalStateException("Non-finite variance: " + rawVariance);
        }
        if (rawVariance < -VARIANCE_CLAMP_TOLERANCE) {
            throw new IllegalStateException("Negative variance beyond tolerance: " + rawVariance);
        }
        return rawVariance <= 0.0 ? 0.0 : rawVariance;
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

    private static double inverseResidual(double[][] system, double[][] inverse) {
        double[][] residual = new double[system.length][system.length];
        for (int row = 0; row < system.length; row++) {
            residual[row][row] = -1.0;
            for (int inner = 0; inner < system.length; inner++) {
                double coefficient = system[row][inner];
                if (coefficient != 0) {
                    accumulateRow(residual[row], inverse[inner], coefficient);
                }
            }
        }
        return infinityNorm(residual);
    }

    private static void accumulateRow(double[] destination, double[] source, double coefficient) {
        for (int column = 0; column < source.length; column++) {
            destination[column] += coefficient * source[column];
        }
    }

    /** One-based PMF for attempts required to gain one enhancement level. */
    public double[] levelPmf(int level) {
        int start = firstState[level];
        double[] pmf = new double[firstState[level + 1] - start + 1];
        double survival = 1.0;
        for (int attempt = 1; attempt < pmf.length; attempt++) {
            double chance = success(states.get(start + attempt - 1));
            pmf[attempt] = survival * chance;
            survival *= 1.0 - chance;
        }
        return pmf;
    }

    public Distribution distributions() {
        double[] attempts = {1.0};
        double[] gold = {1.0};
        for (int level = 0; level < fees.length; level++) {
            double[] levelPmf = levelPmf(level);
            attempts = convolve(attempts, levelPmf, 1);
            gold = convolve(gold, levelPmf, fee(level));
        }
        return new Distribution(attempts, gold);
    }

    private static void validatePmf(double[] pmf) {
        if (pmf == null || pmf.length == 0) {
            throw new IllegalArgumentException("PMF must be non-null and non-empty");
        }
        double sum = 0.0;
        double correction = 0.0;
        for (double p : pmf) {
            if (!Double.isFinite(p) || p < 0.0) {
                throw new IllegalArgumentException("PMF entries must be finite and non-negative");
            }
            double correctedValue = p - correction;
            double nextSum = sum + correctedValue;
            correction = (nextSum - sum) - correctedValue;
            sum = nextSum;
        }
        if (!Double.isFinite(sum) || Math.abs(sum - 1.0) > PMF_SUM_TOLERANCE) {
            throw new IllegalArgumentException("PMF total probability must be within 1e-6 of 1.0: " + sum);
        }
    }

    private static double[] computeCdf(double[] pmf) {
        double[] cumulative = new double[pmf.length];
        double sum = 0.0;
        double correction = 0.0;
        for (int cost = 0; cost < pmf.length; cost++) {
            double correctedValue = pmf[cost] - correction;
            double nextSum = sum + correctedValue;
            correction = (nextSum - sum) - correctedValue;
            sum = nextSum;
            cumulative[cost] = sum;
        }
        return cumulative;
    }

    public static double[] cdf(double[] pmf) {
        validatePmf(pmf);
        return computeCdf(pmf);
    }

    public static int quantile(double[] pmf, double probability) {
        validatePmf(pmf);
        if (!Double.isFinite(probability) || probability <= 0.0 || probability >= 1.0) {
            throw new IllegalArgumentException("Quantile probability must lie strictly between 0 and 1");
        }
        double[] cumulative = computeCdf(pmf);
        int lastPositiveCost = -1;
        for (int cost = 0; cost < cumulative.length; cost++) {
            if (pmf[cost] > 0.0) {
                lastPositiveCost = cost;
            }
            if (cumulative[cost] >= probability) {
                return cost;
            }
        }
        if (lastPositiveCost >= 0 && cumulative[cumulative.length - 1] >= 1.0 - PMF_SUM_TOLERANCE) {
            return lastPositiveCost;
        }
        throw new ArithmeticException("Missing probability mass");
    }

    static double[] convolve(double[] accumulated, double[] level, int unitCost) {
        double[] result = new double[accumulated.length + (level.length - 1) * unitCost];
        for (int cost = 0; cost < accumulated.length; cost++) {
            if (accumulated[cost] != 0.0) {
                for (int attempt = 1; attempt < level.length; attempt++) {
                    result[cost + attempt * unitCost] += accumulated[cost] * level[attempt];
                }
            }
        }
        return result;
    }
}
