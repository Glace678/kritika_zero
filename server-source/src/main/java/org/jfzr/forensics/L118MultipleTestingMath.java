// 【模块职责】提供截断条件归一化 p-value、对数空间二项上尾概率与连续游程窗口校正上界函数。
// 【上游入口与下游输出】供 L118CalibratedFisherAccountAggregator 调用，纯 JDK 21 零外部依赖。
// 【线程模型与不变量】纯静态无状态工具类；全对数空间运算与右尾截断防止大 N 数值溢出或下溢。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改数值递推或截断阈值后须运行 L118CalibratedFisherAccountAggregatorTest 校验精度。

package org.jfzr.forensics;

public final class L118MultipleTestingMath {
  private static final double LOG_TAIL_TRUNCATION_DELTA = 50.0;
  private static final int DIRECT_COMBINATION_LIMIT = 256;
  private static final double HALF_LOG_TWO_PI = 0.5 * Math.log(2.0 * Math.PI);
  private static final double[] LANCZOS_COEFFS = {
    0.99999999999980993,
    676.5203681218851,
    -1259.1392167224028,
    771.32342877765313,
    -176.61502916214059,
    12.507343278686905,
    -0.13857109526572012,
    9.9843695780195716e-6,
    1.5056327351493116e-7
  };

  private L118MultipleTestingMath() {}

  /**
   * Normalizes a p-value that has already been filtered by {@code p <= truncationTau} back onto
   * {@code Uniform(0, 1)} under the null hypothesis, defending against slight erfc overshoot.
   */
  public static double conditionalTruncatedPValue(double rawPValue, double truncationTau) {
    if (!Double.isFinite(truncationTau) || truncationTau <= 0.0 || truncationTau > 1.0) {
      throw new IllegalArgumentException("truncationTau must be in (0, 1]: " + truncationTau);
    }
    if (Double.isNaN(rawPValue)) {
      throw new IllegalArgumentException("rawPValue must not be NaN");
    }
    if (rawPValue <= 0.0) {
      return L118ForensicsMath.MIN_P_VALUE;
    }
    if (rawPValue >= truncationTau) {
      return 1.0;
    }
    double normalized = rawPValue / truncationTau;
    return Math.max(L118ForensicsMath.MIN_P_VALUE, Math.min(1.0, normalized));
  }

  /**
   * Computes exact binomial upper-tail probability {@code P(X >= hitRuns | totalRuns, nullHitProb)}
   * in log-space using adjacent-term recurrence and online log-sum-exp with right-tail truncation.
   */
  public static double binomialUpperTail(int totalRuns, int hitRuns, double nullHitProb) {
    validateBinomialArgs(totalRuns, hitRuns, nullHitProb);
    if (hitRuns == 0) {
      return 1.0;
    }
    if (hitRuns > totalRuns || nullHitProb == 0.0) {
      return 0.0;
    }
    if (nullHitProb == 1.0) {
      return 1.0;
    }

    double logP = Math.log(nullHitProb);
    double logQ = Math.log1p(-nullHitProb);
    double logOdds = logP - logQ;
    double logTerm =
        logBinomialCoefficient(totalRuns, hitRuns)
            + hitRuns * logP
            + (totalRuns - hitRuns) * logQ;

    double maxLog = logTerm;
    double scaledSum = 1.0;
    double mean = totalRuns * nullHitProb;

    for (int j = hitRuns; j < totalRuns; j++) {
      logTerm += Math.log(totalRuns - j) - Math.log(j + 1) + logOdds;
      if (logTerm > maxLog) {
        scaledSum = scaledSum * Math.exp(maxLog - logTerm) + 1.0;
        maxLog = logTerm;
      } else {
        scaledSum += Math.exp(logTerm - maxLog);
      }
      if (j >= mean && (maxLog - logTerm) > LOG_TAIL_TRUNCATION_DELTA) {
        break;
      }
    }

    double logResult = maxLog + Math.log(scaledSum);
    if (logResult >= 0.0) {
      return 1.0;
    }
    return Math.max(0.0, Math.min(1.0, Math.exp(logResult)));
  }

  /**
   * Computes the Bonferroni scan-window upper bound {@code min(1.0, (N - L + 1) * p0^L)} in
   * log-space to prevent underflow for long streaks.
   */
  public static double consecutiveWindowUpperBound(
      int totalRuns, int streakLen, double nullHitProb) {
    validateBinomialArgs(totalRuns, streakLen, nullHitProb);
    if (streakLen == 0) {
      return 1.0;
    }
    if (streakLen > totalRuns || nullHitProb == 0.0) {
      return 0.0;
    }
    if (nullHitProb == 1.0) {
      return 1.0;
    }
    int windows = totalRuns - streakLen + 1;
    double logBound = Math.log(windows) + streakLen * Math.log(nullHitProb);
    if (logBound >= 0.0) {
      return 1.0;
    }
    return Math.max(0.0, Math.min(1.0, Math.exp(logBound)));
  }

  private static void validateBinomialArgs(int totalRuns, int hitRuns, double nullHitProb) {
    if (totalRuns < 0) {
      throw new IllegalArgumentException("totalRuns must be >= 0: " + totalRuns);
    }
    if (hitRuns < 0) {
      throw new IllegalArgumentException("hitRuns must be >= 0: " + hitRuns);
    }
    if (!Double.isFinite(nullHitProb) || nullHitProb < 0.0 || nullHitProb > 1.0) {
      throw new IllegalArgumentException("nullHitProb must be in [0, 1]: " + nullHitProb);
    }
  }

  private static double logBinomialCoefficient(int n, int k) {
    int m = Math.min(k, n - k);
    if (m <= 0) {
      return 0.0;
    }
    if (m <= DIRECT_COMBINATION_LIMIT) {
      double sum = 0.0;
      for (int i = 0; i < m; i++) {
        sum += Math.log(n - i) - Math.log(i + 1);
      }
      return sum;
    }
    return logGamma(n + 1.0) - logGamma(m + 1.0) - logGamma((n - m) + 1.0);
  }

  private static double logGamma(double z) {
    double shifted = z - 1.0;
    double x = LANCZOS_COEFFS[0];
    for (int i = 1; i < LANCZOS_COEFFS.length; i++) {
      x += LANCZOS_COEFFS[i] / (shifted + i);
    }
    double t = shifted + 7.5;
    return HALF_LOG_TWO_PI + (shifted + 0.5) * Math.log(t) - t + Math.log(x);
  }
}
