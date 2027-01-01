// 【模块职责】离线滑动窗口双时钟漂移取证适配入口，复用 L117DualClockDriftRegressor 消除长轨迹局部变速稀释漏检。
// 【上游入口与下游输出】离线取证调用方传入 L117TrajectorySample 或 L117TrajectorySample_PR1502，输出确定性 L117ForensicReport。
// 【线程模型与不变量】完全无状态、纯只读、无全局可变静态字段；样本不足或退化方差必返回空异常列表与有限数斜率。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁修改存量 L117/在线裁决文件；改动后须运行 L117WindowedClockForensicsAdapterTest 验证全量指标。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.jfzr.forensics.L117DualClockDriftRegressor.AnalysisReport;
import org.jfzr.forensics.L117DualClockDriftRegressor.ClockSample;
import org.jfzr.forensics.L117DualClockDriftRegressor.Config;
import org.jfzr.forensics.L117DualClockDriftRegressor.RegressionResult;
import org.jfzr.forensics.L117DualClockDriftRegressor.Status;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.navigation.NavigationMesh;

/**
 * 滑动窗口双时钟漂移只读取证适配器（无状态、确定性）。
 */
public final class L117WindowedClockForensicsAdapter {
  private static final int DEFAULT_MAX_SLICE_POINTS = 128;

  private static final Comparator<AnomalySegment> ANOMALY_ORDER =
      Comparator.comparingLong(AnomalySegment::startServerMs)
          .thenComparingInt(AnomalySegment::startSampleIndex)
          .thenComparingInt(segment -> segment.type().ordinal());

  private record IndexedClockPoint(int originalIndex, ClockSample sample) {}

  private record WindowedClockOutcome(
      int totalSamples,
      int validSamples,
      int droppedSamples,
      boolean hasGlobalStats,
      double overallSlope,
      double overallCiLow,
      double overallCiHigh,
      List<AnomalySegment> clockAnomalies) {}

  private L117WindowedClockForensicsAdapter() {}

  public static List<ClockSample> toClockSamples(List<L117TrajectorySample> samples) {
    Objects.requireNonNull(samples, "samples 不可为空");
    if (samples.isEmpty()) {
      return List.of();
    }
    List<ClockSample> out = new ArrayList<>(samples.size());
    for (int i = 0; i < samples.size(); i++) {
      L117TrajectorySample sample = samples.get(i);
      if (sample == null) {
        throw new IllegalArgumentException("样本列表不可包含 null，索引: " + i);
      }
      out.add(new ClockSample(sample.tsServerMs(), sample.tsClientMs(), sample.pingRttMs()));
    }
    return List.copyOf(out);
  }

  public static List<ClockSample> toClockSamplesFromPr1502(
      List<L117TrajectorySample_PR1502> samples) {
    Objects.requireNonNull(samples, "samples 不可为空");
    if (samples.isEmpty()) {
      return List.of();
    }
    List<ClockSample> out = new ArrayList<>(samples.size());
    for (int i = 0; i < samples.size(); i++) {
      L117TrajectorySample_PR1502 sample = samples.get(i);
      if (sample == null) {
        throw new IllegalArgumentException("样本列表不可包含 null，索引: " + i);
      }
      out.add(new ClockSample(sample.tsServerMs(), sample.tsClientMs(), sample.pingRttMs()));
    }
    return List.copyOf(out);
  }

  public static L117ForensicReport analyzeClock(List<L117TrajectorySample> samples) {
    return analyzeClock(samples, Config.defaults(), DEFAULT_MAX_SLICE_POINTS);
  }

  public static L117ForensicReport analyzeClock(
      List<L117TrajectorySample> samples, Config driftConfig, int maxSlicePoints) {
    Objects.requireNonNull(samples, "samples 不可为空");
    Objects.requireNonNull(driftConfig, "driftConfig 不可为空");
    requireValidMaxSlicePoints(maxSlicePoints);
    if (samples.isEmpty()) {
      return emptyReport();
    }
    List<IndexedClockPoint> indexed = indexStandardSamples(samples);
    WindowedClockOutcome outcome = runWindowedClockAnalysis(indexed, driftConfig, maxSlicePoints);
    return buildClockOnlyReport(outcome);
  }

  public static L117ForensicReport analyzeClockPr1502(List<L117TrajectorySample_PR1502> samples) {
    return analyzeClockPr1502(samples, Config.defaults(), DEFAULT_MAX_SLICE_POINTS);
  }

  public static L117ForensicReport analyzeClockPr1502(
      List<L117TrajectorySample_PR1502> samples, Config driftConfig, int maxSlicePoints) {
    Objects.requireNonNull(samples, "samples 不可为空");
    Objects.requireNonNull(driftConfig, "driftConfig 不可为空");
    requireValidMaxSlicePoints(maxSlicePoints);
    if (samples.isEmpty()) {
      return emptyReport();
    }
    List<IndexedClockPoint> indexed = indexPr1502Samples(samples);
    WindowedClockOutcome outcome = runWindowedClockAnalysis(indexed, driftConfig, maxSlicePoints);
    return buildClockOnlyReport(outcome);
  }

  public static L117ForensicReport analyze(
      List<L117TrajectorySample_PR1502> samples,
      NavigationMesh navMesh,
      List<Box> obstacles) {
    return analyze(samples, L117ForensicConfig.defaults(), Config.defaults(), navMesh, obstacles);
  }

  public static L117ForensicReport analyze(
      List<L117TrajectorySample_PR1502> samples,
      L117ForensicConfig forensicConfig,
      Config driftConfig,
      NavigationMesh navMesh,
      List<Box> obstacles) {
    Objects.requireNonNull(samples, "samples 不可为空");
    Objects.requireNonNull(forensicConfig, "forensicConfig 不可为空");
    Objects.requireNonNull(driftConfig, "driftConfig 不可为空");
    if (samples.isEmpty()) {
      return emptyReport();
    }
    L117ForensicReport baseReport =
        L117KinematicOutlierAnalyzer.analyze(samples, forensicConfig, navMesh, obstacles);
    List<IndexedClockPoint> indexed = indexPr1502Samples(samples);
    WindowedClockOutcome clockOutcome =
        runWindowedClockAnalysis(indexed, driftConfig, forensicConfig.maxSlicePoints());
    List<AnomalySegment> merged =
        mergeAnomalies(baseReport.anomalies(), clockOutcome.clockAnomalies());
    double slope =
        clockOutcome.hasGlobalStats() ? clockOutcome.overallSlope() : baseReport.clockDriftSlope();
    double ciLow =
        clockOutcome.hasGlobalStats()
            ? clockOutcome.overallCiLow()
            : baseReport.clockDriftConfidenceLow();
    double ciHigh =
        clockOutcome.hasGlobalStats()
            ? clockOutcome.overallCiHigh()
            : baseReport.clockDriftConfidenceHigh();
    return new L117ForensicReport(
        baseReport.totalSamples(),
        baseReport.validSamples(),
        baseReport.droppedSamples(),
        finiteOrDefault(slope, 1.0),
        finiteOrDefault(ciLow, 1.0),
        finiteOrDefault(ciHigh, 1.0),
        baseReport.maxPenetrationDistance(),
        merged);
  }

  private static List<IndexedClockPoint> indexStandardSamples(List<L117TrajectorySample> samples) {
    List<IndexedClockPoint> indexed = new ArrayList<>(samples.size());
    for (int i = 0; i < samples.size(); i++) {
      L117TrajectorySample s = samples.get(i);
      if (s == null) {
        throw new IllegalArgumentException("样本列表不可包含 null，索引: " + i);
      }
      indexed.add(
          new IndexedClockPoint(i, new ClockSample(s.tsServerMs(), s.tsClientMs(), s.pingRttMs())));
    }
    sortByServerTime(indexed);
    return indexed;
  }

  private static List<IndexedClockPoint> indexPr1502Samples(
      List<L117TrajectorySample_PR1502> samples) {
    List<IndexedClockPoint> indexed = new ArrayList<>(samples.size());
    for (int i = 0; i < samples.size(); i++) {
      L117TrajectorySample_PR1502 s = samples.get(i);
      if (s == null) {
        throw new IllegalArgumentException("样本列表不可包含 null，索引: " + i);
      }
      indexed.add(
          new IndexedClockPoint(i, new ClockSample(s.tsServerMs(), s.tsClientMs(), s.pingRttMs())));
    }
    sortByServerTime(indexed);
    return indexed;
  }

  private static void sortByServerTime(List<IndexedClockPoint> indexed) {
    indexed.sort(
        Comparator.comparingLong((IndexedClockPoint p) -> p.sample().tsServerMs())
            .thenComparingInt(IndexedClockPoint::originalIndex));
  }

  private static WindowedClockOutcome runWindowedClockAnalysis(
      List<IndexedClockPoint> sorted, Config driftConfig, int maxSlicePoints) {
    List<ClockSample> clockSamples = new ArrayList<>(sorted.size());
    for (IndexedClockPoint point : sorted) {
      clockSamples.add(point.sample());
    }
    L117DualClockDriftRegressor regressor = new L117DualClockDriftRegressor(driftConfig);
    AnalysisReport report = regressor.analyze(clockSamples);
    RegressionResult overall = report.overall();
    boolean hasGlobal =
        overall.status() != Status.INSUFFICIENT_DATA
            && Double.isFinite(overall.slope())
            && Double.isFinite(overall.ciLower())
            && Double.isFinite(overall.ciUpper());
    double slope = hasGlobal ? overall.slope() : 1.0;
    double ciLow = hasGlobal ? overall.ciLower() : 1.0;
    double ciHigh = hasGlobal ? overall.ciUpper() : 1.0;

    List<AnomalySegment> segments = mapAnomalySegments(sorted, report, maxSlicePoints);
    int total = sorted.size();
    int valid = Math.max(0, Math.min(total, overall.validSamples()));
    int dropped = Math.max(0, total - valid);
    return new WindowedClockOutcome(total, valid, dropped, hasGlobal, slope, ciLow, ciHigh, segments);
  }

  private static List<AnomalySegment> mapAnomalySegments(
      List<IndexedClockPoint> sorted, AnalysisReport report, int maxSlicePoints) {
    List<L117DualClockDriftRegressor.AnomalySegment> rawSegments = report.anomalySegments();
    if (rawSegments.isEmpty() || sorted.isEmpty()) {
      return List.of();
    }
    List<AnomalySegment> mapped = new ArrayList<>(rawSegments.size());
    for (L117DualClockDriftRegressor.AnomalySegment raw : rawSegments) {
      AnomalySegment segment = convertSegment(sorted, report.windows(), raw, maxSlicePoints);
      if (segment != null) {
        mapped.add(segment);
      }
    }
    mapped.sort(ANOMALY_ORDER);
    return List.copyOf(mapped);
  }

  private static AnomalySegment convertSegment(
      List<IndexedClockPoint> sorted,
      List<RegressionResult> windows,
      L117DualClockDriftRegressor.AnomalySegment raw,
      int maxSlicePoints) {
    int startIdx = lowerBoundServerMs(sorted, raw.startServerMs());
    int endIdx = upperBoundServerMs(sorted, raw.endServerMs()) - 1;
    if (startIdx >= sorted.size() || endIdx < startIdx) {
      return null;
    }
    int minOrig = Integer.MAX_VALUE;
    int maxOrig = Integer.MIN_VALUE;
    for (int i = startIdx; i <= endIdx; i++) {
      int orig = sorted.get(i).originalIndex();
      minOrig = Math.min(minOrig, orig);
      maxOrig = Math.max(maxOrig, orig);
    }
    double slope = finiteOrDefault(raw.maxSlope(), 1.0);
    double ciLow = finiteOrDefault(raw.minCiLower(), slope);
    double ciHigh = resolveSegmentCiUpper(windows, raw, Math.max(slope, ciLow));
    List<Integer> slice = buildSliceIndices(sorted, startIdx, endIdx, maxSlicePoints);
    return new AnomalySegment(
        AnomalyType.CLOCK_DRIFT_ACCELERATION,
        raw.startServerMs(),
        raw.endServerMs(),
        minOrig,
        maxOrig,
        slope,
        ciLow,
        ciHigh,
        0.0,
        slope,
        slice);
  }

  private static double resolveSegmentCiUpper(
      List<RegressionResult> windows,
      L117DualClockDriftRegressor.AnomalySegment raw,
      double fallback) {
    double maxUpper = Double.NEGATIVE_INFINITY;
    for (RegressionResult w : windows) {
      if (w.status() != Status.SPEEDHACK) {
        continue;
      }
      boolean overlaps =
          w.endServerMs() >= raw.startServerMs() && w.startServerMs() <= raw.endServerMs();
      if (overlaps && Double.isFinite(w.ciUpper())) {
        maxUpper = Math.max(maxUpper, w.ciUpper());
      }
    }
    return Double.isFinite(maxUpper) ? Math.max(maxUpper, fallback) : fallback;
  }

  private static int lowerBoundServerMs(List<IndexedClockPoint> sorted, long targetMs) {
    int lo = 0;
    int hi = sorted.size();
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (sorted.get(mid).sample().tsServerMs() < targetMs) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  private static int upperBoundServerMs(List<IndexedClockPoint> sorted, long targetMs) {
    int lo = 0;
    int hi = sorted.size();
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (sorted.get(mid).sample().tsServerMs() <= targetMs) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  private static List<Integer> buildSliceIndices(
      List<IndexedClockPoint> sorted, int startIdx, int endIdx, int maxPoints) {
    int count = endIdx - startIdx + 1;
    if (count <= maxPoints) {
      List<Integer> full = new ArrayList<>(count);
      for (int i = startIdx; i <= endIdx; i++) {
        full.add(sorted.get(i).originalIndex());
      }
      return List.copyOf(full);
    }
    List<Integer> sampled = new ArrayList<>(maxPoints);
    double step = (double) (count - 1) / (double) (maxPoints - 1);
    for (int k = 0; k < maxPoints; k++) {
      int idx = startIdx + (int) Math.round(k * step);
      sampled.add(sorted.get(Math.min(idx, endIdx)).originalIndex());
    }
    return List.copyOf(sampled);
  }

  private static List<AnomalySegment> mergeAnomalies(
      List<AnomalySegment> baseAnomalies, List<AnomalySegment> windowedClockAnomalies) {
    List<AnomalySegment> merged =
        new ArrayList<>(baseAnomalies.size() + windowedClockAnomalies.size());
    for (AnomalySegment segment : baseAnomalies) {
      if (segment.type() != AnomalyType.CLOCK_DRIFT_ACCELERATION) {
        merged.add(segment);
      }
    }
    merged.addAll(windowedClockAnomalies);
    merged.sort(ANOMALY_ORDER);
    return List.copyOf(merged);
  }

  private static L117ForensicReport buildClockOnlyReport(WindowedClockOutcome outcome) {
    return new L117ForensicReport(
        outcome.totalSamples(),
        outcome.validSamples(),
        outcome.droppedSamples(),
        finiteOrDefault(outcome.overallSlope(), 1.0),
        finiteOrDefault(outcome.overallCiLow(), 1.0),
        finiteOrDefault(outcome.overallCiHigh(), 1.0),
        0.0,
        outcome.clockAnomalies());
  }

  private static L117ForensicReport emptyReport() {
    return new L117ForensicReport(0, 0, 0, 1.0, 1.0, 1.0, 0.0, List.of());
  }

  private static void requireValidMaxSlicePoints(int maxSlicePoints) {
    if (maxSlicePoints < 2) {
      throw new IllegalArgumentException("maxSlicePoints 必须 >= 2: " + maxSlicePoints);
    }
  }

  private static double finiteOrDefault(double value, double fallback) {
    return Double.isFinite(value) ? value : fallback;
  }
}
