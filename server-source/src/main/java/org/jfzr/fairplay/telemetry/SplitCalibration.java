// 【模块职责】用独立样本冻结按职业分组的测量区间与秩。
// 【上游入口与下游输出】Trainer 构建校准表；SequentialMonitor 读取创新量、间隔及两类速率。
// 【线程模型与不变量】各列单位独立，线上行不训练自身，本期快照只读。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更列或分位需验证异常输入和秩计算，不导入真实玩家标识。

package org.jfzr.fairplay.telemetry;

import java.util.Arrays;

/**
 * Frozen, class-conditioned split calibration. Each column uses its own physical unit: squared
 * normalized position innovation, seconds between skills, damage/s and gold/s. Independent verified
 * examples may build the next epoch, never label the live row itself. Sorting makes order-statistic
 * membership O(1) and exact conservative rank queries O(log n).
 */
public final class SplitCalibration {
  public static final int SIZE = 4095;
  public static final int TAIL_RANK = 41;

  public enum Metric {
    MOTION,
    INTERVAL,
    DPS,
    YIELD
  }

  public record Reading(double motion, double interval, double damageRate, double goldRate) {
    public Reading {
      if (!(motion >= 0 && interval >= 0 && damageRate >= 0 && goldRate >= 0)
          || !Double.isFinite(motion + interval + damageRate + goldRate)) {
        throw new IllegalArgumentException("Expected finite nonnegative readings");
      }
    }

    public double value(Metric metric) {
      return switch (metric) {
        case MOTION -> motion;
        case INTERVAL -> interval;
        case DPS -> damageRate;
        case YIELD -> goldRate;
      };
    }
  }

  public record Interval(double low, double high) {
    public boolean contains(double value) {
      return low <= value && value <= high;
    }
  }

  public static final class Trainer {
    private final String profession;
    private final double[][] columns = new double[Metric.values().length][SIZE];
    private int count;

    public Trainer(String profession) {
      if (profession == null || profession.isBlank()) {
        throw new IllegalArgumentException("Expected a class label");
      }
      this.profession = profession;
    }

    public void add(Reading verified) {
      if (count == SIZE || verified == null) {
        throw new IllegalStateException("Invalid calibration input or epoch full");
      }
      for (Metric metric : Metric.values()) {
        columns[metric.ordinal()][count] = verified.value(metric);
      }
      count++;
    }

    public SplitCalibration freeze() {
      if (count != SIZE) {
        throw new IllegalStateException("Incomplete calibration");
      }
      return new SplitCalibration(profession, columns);
    }
  }

  private final String profession;
  private final double[][] ranked;
  private final Interval[] intervals;

  private SplitCalibration(String profession, double[][] raw) {
    this.profession = profession;
    ranked = new double[raw.length][];
    intervals = new Interval[raw.length];
    for (int column = 0; column < raw.length; column++) {
      double[] values = raw[column].clone();
      Arrays.sort(values);
      ranked[column] = values;
      intervals[column] = new Interval(values[TAIL_RANK - 1], values[SIZE - TAIL_RANK]);
    }
  }

  public String profession() {
    return profession;
  }

  public Interval interval(Metric metric) {
    return intervals[metric.ordinal()];
  }

  /** Plus-one ranks count ties against the alternative; no random tie breaking is needed. */
  public double tailProbability(Metric metric, double measurement, boolean upper) {
    if (!Double.isFinite(measurement)) {
      throw new IllegalArgumentException("Not a finite measurement");
    }
    double[] values = ranked[metric.ordinal()];
    int left = 0;
    int right = SIZE;
    while (left < right) {
      int middle = (left + right) >>> 1;
      boolean precedes = upper ? values[middle] < measurement : values[middle] <= measurement;
      if (precedes) {
        left = middle + 1;
      } else {
        right = middle;
      }
    }
    int noLessExtreme = upper ? SIZE - left : left;
    return (1.0 + noLessExtreme) / (SIZE + 1.0);
  }
}
