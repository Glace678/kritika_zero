// 【模块职责】累积游戏养成仿真的配对均值、方差和分位数误差。
// 【上游入口与下游输出】CareerMonteCarlo 提供每次正常养成成本，输出原有 Metric 和 Quantile。
// 【线程模型与不变量】每次模拟独享累加器；不改变随机数消费顺序、种子及经济参数。
// 【安全修改指南（供人类与轻量 AI 阅读）】用同一完整生涯种子核对全部统计位值，不用采样结果替代真实账本。

package org.jfzr.balance.equilibrium;

import org.jfzr.balance.equilibrium.CareerMonteCarlo.Metric;
import org.jfzr.balance.equilibrium.CareerMonteCarlo.Quantile;
import java.util.List;
import java.util.ArrayList;

final class CareerEstimators {
    private static final double ZERO_REFERENCE_TOLERANCE = 1e-12;
    private static final double MAX_FINITE_RATIO = 1e12;

    private CareerEstimators() {}

    static final class Running {
        private long count;
        private double mean;
        private double squared;

        void add(double value) {
            requireFinite(value, "Sample value");
            long nextCount = count + 1;
            double difference = value - mean;
            requireFinite(difference, "Sample difference");
            double nextMean = mean + difference / nextCount;
            requireFinite(nextMean, "Running mean");
            double nextSquared = squared + difference * (value - nextMean);
            requireFinite(nextSquared, "Running squared deviation");
            count = nextCount;
            mean = nextMean;
            squared = nextSquared;
        }

        private double previewMean(double value) {
            requireFinite(value, "Sample value");
            long nextCount = count + 1;
            double difference = value - mean;
            requireFinite(difference, "Sample difference");
            double nextMean = mean + difference / nextCount;
            requireFinite(nextMean, "Running mean");
            double nextSquared = squared + difference * (value - nextMean);
            requireFinite(nextSquared, "Running squared deviation");
            return nextMean;
        }

        double mean() {
            return mean;
        }

        double variance() {
            if (count < 2) {
                return 0.0;
            }
            double sampleVariance = squared / (count - 1);
            requireFinite(sampleVariance, "Running variance");
            return Math.max(0.0, sampleVariance);
        }

        double varianceOfMean() {
            if (count < 2) {
                throw new IllegalStateException("At least two samples are required to estimate variance of mean");
            }
            return Math.max(0.0, variance() / count);
        }
    }

    private static final class CrossMoment {
        private final Running x = new Running();
        private final Running y = new Running();
        private double crossProduct;

        void add(double xValue, double yValue) {
            requireFinite(xValue, "Cross-moment x value");
            requireFinite(yValue, "Cross-moment y value");
            double delta = xValue - x.mean;
            requireFinite(delta, "Cross-moment x delta");
            x.previewMean(xValue);
            double nextYMean = y.previewMean(yValue);
            double nextCrossProduct = crossProduct + delta * (yValue - nextYMean);
            requireFinite(nextCrossProduct, "Cross-moment product");
            x.add(xValue);
            y.add(yValue);
            crossProduct = nextCrossProduct;
        }

        double influenceVariance(double center) {
            requireFinite(center, "Influence variance center");
            if (x.count < 2) {
                throw new IllegalStateException("At least two samples are required to estimate influence variance");
            }
            double slope = -2.0 * (x.mean - center);
            double covariance = crossProduct / (x.count - 1);
            double influence = y.variance() + slope * slope * x.variance() + 2.0 * slope * covariance;
            return Math.max(0.0, influence) / x.count;
        }
    }

    record Control(double clippedMean, double clippedVariance) {
        Control {
            requireFinite(clippedMean, "Control clipped mean");
            requireNonNegativeFinite(clippedVariance, "Control clipped variance");
        }
    }

    static final class Estimator {
        private final Control control;
        private final Running raw = new Running();
        private final Running rawPair = new Running();
        private final Running adjustedPair = new Running();
        private final CrossMoment rawCenteredSquare = new CrossMoment();
        private final CrossMoment rawPairCenteredSquare = new CrossMoment();
        private final CrossMoment adjustedPairCenteredSquare = new CrossMoment();

        Estimator(Control control) {
            this.control = control;
        }

        void addPair(double first, double second, double firstClip, double secondClip) {
            requireFinite(first, "First paired sample");
            requireFinite(second, "Second paired sample");
            requireFinite(firstClip, "First clipped sample");
            requireFinite(secondClip, "Second clipped sample");
            double center = control.clippedMean();
            double firstCentered = square(first - center);
            double secondCentered = square(second - center);
            double clippedSquare = 0.5 * (square(firstClip - center) + square(secondClip - center));
            double pair = 0.5 * (first + second);
            double midpointClip = 0.5 * (firstClip + secondClip);
            rawPair.add(pair);
            adjustedPair.add(pair - midpointClip + center);
            double secondMoment = 0.5 * (firstCentered + secondCentered);
            rawPairCenteredSquare.add(pair, secondMoment);
            adjustedPairCenteredSquare.add(pair - midpointClip + center,
                secondMoment - clippedSquare + control.clippedVariance());
        }

        void addIndependent(double value) {
            requireFinite(value, "Independent sample");
            raw.add(value);
            rawCenteredSquare.add(value, square(value - control.clippedMean()));
        }

        Metric meanResult(double reference) {
            return metric(reference, raw.mean, adjustedPair.mean, raw.varianceOfMean(),
                adjustedPair.varianceOfMean(), rawPair.varianceOfMean());
        }

        Metric varianceResult(double reference) {
            // Correct the plug-in variance for Monte Carlo error in its estimated first moment.
            double center = control.clippedMean();
            double rawVariance = Math.max(0.0,
                rawCenteredSquare.y.mean - square(raw.mean - center) + raw.varianceOfMean());
            double adjustedVariance = Math.max(0.0,
                adjustedPairCenteredSquare.y.mean - square(adjustedPair.mean - center)
                    + adjustedPair.varianceOfMean());
            double rawError = rawCenteredSquare.influenceVariance(center);
            double pairError = rawPairCenteredSquare.influenceVariance(center);
            double adjustedError = adjustedPairCenteredSquare.influenceVariance(center);
            return metric(reference, rawVariance, adjustedVariance, rawError, adjustedError, pairError);
        }
    }

    static final class HistogramControl {
        private static final double[] RANKS = {0.95, 0.99, 0.999};
        private final String units;
        private final int[] actual;
        private final int[] surrogate;
        private final int[] independent;
        private final double[] reference;
        private final double[] surrogateCdf;
        private int observations;
        private int independentObservations;

        HistogramControl(String units, double[] reference, double[] surrogatePmf) {
            requireFiniteArray(reference, "Reference PMF");
            requireFiniteArray(surrogatePmf, "Surrogate PMF");
            this.units = units;
            this.reference = reference;
            actual = new int[reference.length];
            surrogate = new int[reference.length];
            independent = new int[reference.length];
            surrogateCdf = EnhancementChain.cdf(surrogatePmf);
        }

        void add(int observed, int approximation) {
            requireIndex(observed, actual.length, "Observed histogram bucket");
            requireIndex(approximation, surrogate.length, "Surrogate histogram bucket");
            actual[observed]++;
            surrogate[approximation]++;
            observations++;
        }

        void addIndependent(int observed) {
            requireIndex(observed, independent.length, "Independent histogram bucket");
            independent[observed]++;
            independentObservations++;
        }

        List<Quantile> quantiles() {
            double[] estimate = cumulative(true);
            double[] naive = cumulative(false);
            List<Quantile> quantiles = new ArrayList<>();
            for (double rank : RANKS) {
                int truth = EnhancementChain.quantile(reference, rank);
                int estimated = invert(estimate, rank);
                int empirical = invert(naive, rank);
                double error = relativeError(truth, estimated);
                quantiles.add(new Quantile(units, rank, truth, empirical, estimated, estimate[truth], error));
            }
            return quantiles;
        }

        private double[] cumulative(boolean corrected) {
            if (corrected && observations == 0) {
                throw new IllegalStateException("At least one paired observation is required for corrected CDF");
            }
            if (!corrected && independentObservations == 0) {
                throw new IllegalStateException("At least one independent observation is required for empirical CDF");
            }
            double[] cdf = new double[actual.length];
            int empiricalCount = 0;
            int proxyCount = 0;
            int independentCount = 0;
            for (int cost = 0; cost < actual.length; cost++) {
                empiricalCount += actual[cost];
                proxyCount += surrogate[cost];
                independentCount += independent[cost];
                if (corrected) {
                    int proxyIndex = Math.min(cost, surrogateCdf.length - 1);
                    cdf[cost] = surrogateCdf[proxyIndex] + (empiricalCount - proxyCount) / (double) observations;
                } else {
                    cdf[cost] = independentCount / (double) independentObservations;
                }
            }
            return cdf;
        }

        private int invert(double[] cdf, double rank) {
            // Shape correction only at inversion: take the first supported value crossing the threshold.
            for (int cost = 0; cost < cdf.length; cost++) {
                if (reference[cost] > 0 && cdf[cost] >= rank) {
                    return cost;
                }
            }
            throw new ArithmeticException("Estimated CDF is missing terminal mass");
        }
    }

    private static Metric metric(double reference, double raw, double adjusted, double rawVariance,
                                 double adjustedVariance, double pairVariance) {
        requireFinite(reference, "Metric reference");
        requireFinite(raw, "Metric raw estimate");
        requireFinite(adjusted, "Metric adjusted estimate");
        requireNonNegativeFinite(rawVariance, "Metric raw variance");
        requireNonNegativeFinite(adjustedVariance, "Metric adjusted variance");
        requireNonNegativeFinite(pairVariance, "Metric pair variance");
        double combinedReduction = varianceReduction(rawVariance, adjustedVariance);
        double pairedReduction = varianceReduction(rawVariance, pairVariance);
        double error = relativeError(reference, adjusted);
        return new Metric(reference, raw, adjusted, error,
            Math.sqrt(rawVariance), Math.sqrt(adjustedVariance), combinedReduction, pairedReduction);
    }

    private static double relativeError(double reference, double estimate) {
        double diff = Math.abs(estimate - reference);
        if (reference == 0.0) {
            if (diff <= ZERO_REFERENCE_TOLERANCE) {
                return 0.0;
            }
            return Math.min(MAX_FINITE_RATIO, diff / ZERO_REFERENCE_TOLERANCE);
        }
        double ratio = diff / Math.abs(reference);
        if (!Double.isFinite(ratio)) {
            return MAX_FINITE_RATIO;
        }
        return ratio;
    }

    private static double varianceReduction(double rawVariance, double reducedVariance) {
        if (rawVariance == 0.0 && reducedVariance == 0.0) {
            return 1.0;
        }
        if (reducedVariance == 0.0) {
            return MAX_FINITE_RATIO;
        }
        double ratio = rawVariance / reducedVariance;
        if (!Double.isFinite(ratio)) {
            return MAX_FINITE_RATIO;
        }
        return Math.min(MAX_FINITE_RATIO, ratio);
    }

    private static void requireFinite(double value, String label) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(label + " must be finite: " + value);
        }
    }

    private static void requireNonNegativeFinite(double value, String label) {
        if (!Double.isFinite(value) || value < 0.0) {
            throw new IllegalArgumentException(label + " must be finite and non-negative: " + value);
        }
    }

    private static void requireFiniteArray(double[] values, String label) {
        if (values == null || values.length == 0) {
            throw new IllegalArgumentException(label + " must be non-empty");
        }
        for (double value : values) {
            requireFinite(value, label + " entry");
        }
    }

    private static void requireIndex(int index, int length, String label) {
        if (index < 0 || index >= length) {
            throw new IllegalArgumentException(label + " out of range: " + index);
        }
    }

    static double square(double value) {
        return value * value;
    }
}
