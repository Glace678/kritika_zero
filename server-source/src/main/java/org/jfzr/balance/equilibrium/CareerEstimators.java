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
  private CareerEstimators() {}

    static final class Running {
        private long count;
        private double mean;
        private double squared;

        void add(double value) {
            count++;
            double difference = value - mean;
            mean += difference / count;
            squared += difference * (value - mean);
        }

        double mean() {
            return mean;
        }

        double variance() {
            if (count < 2) {
                return 0.0;
            }
            return Math.max(0.0, squared / (count - 1));
        }

        double varianceOfMean() {
            return variance() / count;
        }
    }

    private static final class CrossMoment {
        private final Running x = new Running();
        private final Running y = new Running();
        private double crossProduct;

        void add(double xValue, double yValue) {
            double delta = xValue - x.mean;
            x.add(xValue);
            y.add(yValue);
            crossProduct += delta * (yValue - y.mean);
        }

        double influenceVariance(double center) {
            double slope = -2.0 * (x.mean - center);
            double covariance = crossProduct / (x.count - 1);
            double influence = y.variance() + slope * slope * x.variance() + 2.0 * slope * covariance;
            return Math.max(0.0, influence) / x.count;
        }
    }

    record Control(double clippedMean, double clippedVariance) {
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
            double rawVariance = rawCenteredSquare.y.mean - square(raw.mean - center) + raw.varianceOfMean();
            double adjustedVariance = adjustedPairCenteredSquare.y.mean - square(adjustedPair.mean - center)
                + adjustedPair.varianceOfMean();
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
            this.units = units;
            this.reference = reference;
            actual = new int[reference.length];
            surrogate = new int[reference.length];
            independent = new int[reference.length];
            surrogateCdf = EnhancementChain.cdf(surrogatePmf);
        }

        void add(int observed, int approximation) {
            actual[observed]++;
            surrogate[approximation]++;
            observations++;
        }

        void addIndependent(int observed) {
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
                double error = Math.abs(estimated - truth) / (double) truth;
                quantiles.add(new Quantile(units, rank, truth, empirical, estimated, estimate[truth], error));
            }
            return quantiles;
        }

        private double[] cumulative(boolean corrected) {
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
        double combinedReduction = rawVariance / Math.max(Double.MIN_NORMAL, adjustedVariance);
        double pairedReduction = rawVariance / Math.max(Double.MIN_NORMAL, pairVariance);
        return new Metric(reference, raw, adjusted, Math.abs(adjusted - reference) / reference,
            Math.sqrt(rawVariance), Math.sqrt(adjustedVariance), combinedReduction, pairedReduction);
    }

    static double square(double value) {
        return value * value;
    }
}
