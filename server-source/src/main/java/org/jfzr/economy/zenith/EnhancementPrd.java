/*
 * 【模块职责】由综合成功率和硬保底次数求每次失败后线性递增的成功概率，失败不碎装。
 * 【上游入口与下游输出】EnhanceService 的 +1 至 +15 读取本类；输出斜率、当前概率、精确期望与导数。
 * 【线程模型与不变量】无共享可变状态；吸收链目标不可行则拒绝，求根始终落在单调区间内。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只改 TARGET 与 CAP 后重跑 ZenithPrdOracle，不能把综合成功率当首抽概率。
 */
package org.jfzr.economy.zenith;

public final class EnhancementPrd {
  private static final double[] TARGET = {
      1.0, .96, .92, .88, .84, .80, .75, .55, .46, .38, .30, .22, .15, .11, .08
  };
  private static final int[] CAP = {1, 2, 2, 2, 2, 2, 2, 3, 4, 4, 5, 7, 10, 13, 18};
  private static final Profile[] PROFILES = profiles();

  public record Moment(double expectation, double derivative) {}

  private record Evaluation(double expectation, double remainder, double derivative) {
    double error(double probability) {
      // Compare E*p directly against one; rounding the reciprocal first loses a
      // representable root or can falsely round a nonzero residual to zero.
      double high = Math.fma(expectation, probability, -1.0);
      return Math.fma(remainder, probability, high) / probability;
    }
  }

  public record Forecast(int chanceBps, int chargeBps, boolean guaranteed) {}

  public record Profile(double target, int cap, double slope) {
    public double chance(int misses) {
      if (misses < 0) {
        throw new IllegalArgumentException("Negative miss count");
      }
      return misses >= cap - 1 ? 1.0 : Math.min(1.0, (misses + 1.0) * slope);
    }

    /** 客户端显示只在最终一步取整。不能把万分位反写为服务器抽取概率。 */
    public Forecast forecast(int misses) {
      double probability = chance(misses);
      int charge = 10000;
      if (misses < cap - 1) {
        charge = (int) Math.round(10000.0 * misses / (cap - 1));
      }
      return new Forecast((int) Math.round(10000 * probability), charge, probability == 1.0);
    }
  }

  private EnhancementPrd() {}

  private static Profile[] profiles() {
    Profile[] values = new Profile[TARGET.length];
    for (int i = 0; i < values.length; i++) {
      values[i] = new Profile(TARGET[i], CAP[i], solve(TARGET[i], CAP[i]));
    }
    return values;
  }

  public static Profile profile(int currentLevel) {
    if (currentLevel < 0 || currentLevel >= PROFILES.length) {
      throw new IllegalArgumentException("No PRD profile for that starting level");
    }
    return PROFILES[currentLevel];
  }

  // E_n = 1 + max(0,1 - n C) E_(n+1), E_N = 1.  同步反推导数并补偿每一次乘加的舍入。
  public static Moment evaluate(double slope, int cap) {
    Evaluation reading = precise(slope, cap);
    return new Moment(reading.expectation(), reading.derivative());
  }

  private static Evaluation precise(double slope, int cap) {
    if (cap < 1 || !(slope >= 0 && slope <= 1)) {
      throw new IllegalArgumentException("Invalid PRD parameters");
    }
    if (slope == 0) {
      return new Evaluation(cap, 0.0, -(double) cap * (cap - 1) * (cap + 1.0) / 6);
    }
    double mean = 1.0;
    double low = 0.0;
    double derivative = 0.0;
    int start = Math.min(cap - 1, (int) (1.0 / slope));
    for (int n = start; n >= 1; n--) {
      double hazard = n * slope;
      double q = 1.0 - hazard;
      double correction = (1.0 - q - hazard) - Math.fma(n, slope, -hazard);
      if (q + correction <= 0) {
        continue;
      }
      derivative = Math.fma(q + correction, derivative, -n * mean);
      double product = q * mean;
      double tail = Math.fma(q, mean, -product) + q * low + correction * mean;
      double sum = product + 1.0;
      double roundedOne = sum - product;
      tail += (product - (sum - roundedOne)) + (1.0 - roundedOne);
      mean = sum + tail;
      low = tail - (mean - sum);
    }
    return new Evaluation(mean, low, derivative);
  }

  public static double solve(double probability, int cap) {
    if (cap < 1 || !(probability > 0 && probability <= 1) || Math.fma(probability, cap, -1.0) < 0.0) {
      throw new IllegalArgumentException("Infeasible target: a guaranteed success by N requires p >= 1/N");
    }
    if (probability == 1) {
      return 1.0;
    }
    if (Math.fma(probability, cap, -1.0) == 0.0) {
      return 0.0;
    }
    double left = 0.0;
    double right = 1.0;
    double slope = Math.min(.99, .5 * Math.PI * probability * probability);
    double best = slope;
    double residual = Double.POSITIVE_INFINITY;
    for (int step = 0; step < 96; step++) {
      Evaluation result = precise(slope, cap);
      double error = result.error(probability);
      if (Math.abs(error) < residual) {
        residual = Math.abs(error);
        best = slope;
      }
      if (error == 0.0) {
        return slope;
      }
      if (error > 0.0) {
        left = slope;
      } else {
        right = slope;
      }
      if (Math.nextUp(left) >= right) {
        break;
      }
      double candidate = slope - error / result.derivative();
      slope = candidate > left && candidate < right ? candidate : left + (right - left) / 2;
    }
    if (residual >= 1e-14) {
      throw new ArithmeticException("Unable to certify a binary64 slope at the requested absolute tolerance");
    }
    return best;
  }
}
