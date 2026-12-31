// 【模块职责】提供纯 JDK 21 稳健统计学函数（中位数、MAD、标准正态 CDF 与 Fisher 卡方合并 p-value）。
// 【上游入口与下游输出】供 L118BucketBaseline 与 L118StageClearOutlierDetector 调用，零外部依赖与零状态。
// 【线程模型与不变量】纯静态无状态工具类；对数空间计算卡方上尾防止大自由度数值下溢或除零。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改近似公式后必须通过 L118StageClearOutlierDetectorTest_PR1487 数值精度校验。

package org.jfzr.forensics;

import java.util.Arrays;

public final class L118ForensicsMath {
  public static final double MAD_CONSISTENCY_FACTOR = 1.4826;
  public static final double NORMAL_P01_Z = 3.090232306167813;
  public static final double MIN_P_VALUE = 1.0e-15;
  private static final double SQRT_TWO = Math.sqrt(2.0);

  private L118ForensicsMath() {}

  public static double median(double[] values) {
    if (values == null || values.length == 0) {
      throw new IllegalArgumentException("values must not be null or empty");
    }
    double[] sorted = values.clone();
    Arrays.sort(sorted);
    return medianOfSorted(sorted);
  }

  public static double medianOfSorted(double[] sorted) {
    int n = sorted.length;
    int mid = n >>> 1;
    if ((n & 1) == 1) {
      return sorted[mid];
    }
    return 0.5 * (sorted[mid - 1] + sorted[mid]);
  }

  public static double scaledMad(double[] values, double median, double minScaleFloor) {
    if (values == null || values.length == 0) {
      throw new IllegalArgumentException("values must not be null or empty");
    }
    if (!Double.isFinite(minScaleFloor) || minScaleFloor <= 0.0) {
      throw new IllegalArgumentException("minScaleFloor must be positive: " + minScaleFloor);
    }
    double[] absDeviations = new double[values.length];
    for (int i = 0; i < values.length; i++) {
      absDeviations[i] = Math.abs(values[i] - median);
    }
    Arrays.sort(absDeviations);
    double rawMad = medianOfSorted(absDeviations);
    return Math.max(MAD_CONSISTENCY_FACTOR * rawMad, minScaleFloor);
  }

  public static double standardNormalCdf(double z) {
    if (!Double.isFinite(z)) {
      return z < 0.0 ? MIN_P_VALUE : 1.0;
    }
    double cdf = 0.5 * erfc(-z / SQRT_TWO);
    return Math.max(MIN_P_VALUE, Math.min(1.0, cdf));
  }

  public static double fisherStatistic(double[] pValues, int count) {
    if (count <= 0) {
      return 0.0;
    }
    double sumLog = 0.0;
    for (int i = 0; i < count; i++) {
      double clamped = Math.max(MIN_P_VALUE, Math.min(1.0, pValues[i]));
      sumLog += Math.log(clamped);
    }
    return -2.0 * sumLog;
  }

  /**
   * Exact upper-tail chi-square survival probability P(X^2_{2k} >= chiSquare) for even df = 2k.
   * Uses log-sum-exp over the exact Poisson tail sum e^(-x/2) * sum_{j=0}^{k-1} (x/2)^j / j!.
   */
  public static double chiSquareUpperTailEvenDf(double chiSquare, int k) {
    if (k <= 0) {
      return 1.0;
    }
    if (!Double.isFinite(chiSquare) || chiSquare <= 0.0) {
      return 1.0;
    }
    double halfX = 0.5 * chiSquare;
    double logHalfX = Math.log(halfX);
    double[] logTerms = new double[k];
    double logFact = 0.0;
    double maxLogTerm = Double.NEGATIVE_INFINITY;
    for (int j = 0; j < k; j++) {
      if (j > 0) {
        logFact += Math.log(j);
      }
      double logTerm = -halfX + j * logHalfX - logFact;
      logTerms[j] = logTerm;
      if (logTerm > maxLogTerm) {
        maxLogTerm = logTerm;
      }
    }
    double scaledSum = 0.0;
    for (int j = 0; j < k; j++) {
      scaledSum += Math.exp(logTerms[j] - maxLogTerm);
    }
    double survival = Math.exp(maxLogTerm) * scaledSum;
    return Math.max(0.0, Math.min(1.0, survival));
  }

  /** Abramowitz & Stegun 7.1.26 approximation for erfc(x), max error < 1.5e-7. */
  private static double erfc(double x) {
    double absX = Math.abs(x);
    double t = 1.0 / (1.0 + 0.3275911 * absX);
    double poly =
        ((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t
            + 0.254829592;
    double tail = poly * t * Math.exp(-absX * absX);
    return x >= 0.0 ? tail : 2.0 - tail;
  }
}
