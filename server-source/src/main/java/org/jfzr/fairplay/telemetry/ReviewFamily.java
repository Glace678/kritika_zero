// 【模块职责】对预声明的一组匿名流汇总双尾校正结果。
// 【上游入口与下游输出】FairPlayEnforcementEngine 的脱机入口提交 SequentialMonitor 集合，输出统计报告。
// 【线程模型与不变量】全流全尾都入分母；默认依赖场景使用 BY 校正，不挑阳性。
// 【安全修改指南（供人类与轻量 AI 阅读）】改门槛前保留多重检验反例，复核计数不是处罚建议。

package org.jfzr.fairplay.telemetry;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.jfzr.fairplay.telemetry.SequentialMonitor.Trace;

/**
 * Step-up calibration of one predeclared family. BH requires independent or PRDS nulls; the default
 * release uses the BY harmonic correction for dependence between tests. Tests include every class
 * stream and both tails, not only the positive results.
 */
public final class ReviewFamily {
  public static final double TARGET = 1.0e-6;
  private static final int CHANNELS = 2 * SplitCalibration.Metric.values().length;

  /** Aggregate counts are deliberately not enforcement decisions or database identifiers. */
  public record Report(int streams, int tested, int observed, int bh, int by, int reviewStreams) {}

  private ReviewFamily() {}

  public static boolean[] select(double[] probabilities, double level, boolean dependent) {
    if (probabilities.length == 0 || !(level > 0 && level < 1)) {
      throw new IllegalArgumentException("Invalid family");
    }
    double[] ranked = probabilities.clone();
    for (double value : ranked) {
      if (!(value >= 0 && value <= 1)) {
        throw new IllegalArgumentException("Invalid probability");
      }
    }
    Arrays.sort(ranked);
    double cutoff = -1;
    double slope = level / ranked.length;
    if (dependent) {
      slope /= harmonic(ranked.length);
    }
    // Scan all ranks: an early failure does not disqualify a later valid threshold.
    for (int index = 0; index < ranked.length; index++) {
      if (ranked[index] <= slope * (index + 1)) {
        cutoff = ranked[index];
      }
    }
    boolean[] chosen = new boolean[ranked.length];
    for (int index = 0; index < chosen.length; index++) {
      chosen[index] = probabilities[index] <= cutoff;
    }
    return chosen;
  }

  private static double harmonic(int size) {
    double sum = 0;
    for (int i = size; i > 0; i--) {
      sum += 1.0 / i;
    }
    return sum;
  }

  public static Report inspect(List<SequentialMonitor> group) {
    Objects.requireNonNull(group);
    if (group.isEmpty() || group.size() > SequentialMonitor.MAX_PLAYERS) {
      throw new IllegalArgumentException("Outside the family size budget");
    }
    List<List<Trace>> snapshots = new ArrayList<>(group.size());
    for (SequentialMonitor member : group) {
      snapshots.add(Objects.requireNonNull(member).traces());
    }
    return inspectSnapshots(snapshots);
  }

  public static Report inspectTraces(List<List<Trace>> traceGroups) {
    return inspectSnapshots(traceGroups);
  }

  public static Report inspectSnapshots(List<List<Trace>> traceSnapshots) {
    Objects.requireNonNull(traceSnapshots);
    if (traceSnapshots.isEmpty() || traceSnapshots.size() > SequentialMonitor.MAX_PLAYERS) {
      throw new IllegalArgumentException("Outside the family size budget");
    }
    double[] probabilities = new double[traceSnapshots.size() * CHANNELS];
    boolean[] crossed = new boolean[probabilities.length];
    int rank = 0;
    for (List<Trace> memberTraces : traceSnapshots) {
      if (memberTraces == null || memberTraces.size() != CHANNELS) {
        throw new IllegalArgumentException("Invalid trace snapshot size");
      }
      for (Trace evidence : memberTraces) {
        Objects.requireNonNull(evidence, "trace");
        probabilities[rank] = evidence.p();
        crossed[rank] = evidence.review();
        rank++;
      }
    }
    boolean[] bh = select(probabilities, TARGET, false);
    boolean[] by = select(probabilities, TARGET, true);
    boolean[] streams = new boolean[traceSnapshots.size()];
    for (int index = 0; index < crossed.length; index++) {
      if (by[index] && crossed[index]) {
        streams[index / CHANNELS] = true;
      }
    }
    return new Report(
        traceSnapshots.size(), rank, count(crossed), count(bh), count(by), count(streams));
  }

  private static int count(boolean[] values) {
    int total = 0;
    for (boolean present : values) {
      if (present) {
        total++;
      }
    }
    return total;
  }
}
