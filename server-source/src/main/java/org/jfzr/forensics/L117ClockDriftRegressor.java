// 【模块职责】基于两阶段 MAD 截尾最小二乘回归估算双时钟漂移斜率与 95% 置信区间。
// 【上游入口与下游输出】L117KinematicOutlierAnalyzer 调用；输入清洗后轨迹，返回斜率估计与可选时钟漂移异常。
// 【线程模型与不变量】无状态纯计算；抵抗 150ms RTT 抖动与丢包尖峰，无全局静态可变状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整截尾系数或置信区间计算须验证正常高抖动轨迹不误报。

package org.jfzr.forensics;

import java.util.Arrays;
import java.util.List;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.forensics.L117TrajectorySanitizer_PR1502.IndexedSample;
import org.jfzr.forensics.L117TrajectorySanitizer_PR1502.SanitizedTrajectory;

final class L117ClockDriftRegressor {
  private static final double MAD_NORMAL_SCALE = 1.4826;
  private static final double MIN_RESIDUAL_GATE_MS = 150.0;
  private static final double Z_95 = 1.96;

  record RegressionResult(
      double slope,
      double confidenceLow,
      double confidenceHigh,
      AnomalySegment anomalyOrNull) {}

  private record OlsFit(double slope, double intercept, double seSlope, int count) {}

  private L117ClockDriftRegressor() {}

  static RegressionResult analyze(SanitizedTrajectory trajectory, L117ForensicConfig config) {
    List<IndexedSample> samples = trajectory.samples();
    int n = samples.size();
    if (n < 3) {
      return new RegressionResult(1.0, 1.0, 1.0, null);
    }
    long startMs = samples.get(0).sample().tsServerMs();
    long endMs = samples.get(n - 1).sample().tsServerMs();
    if (endMs <= startMs) {
      return new RegressionResult(1.0, 1.0, 1.0, null);
    }
    double[] serverRel = new double[n];
    double[] clientRel = new double[n];
    double clientBase = trajectory.unwrappedClientMs()[0];
    for (int i = 0; i < n; i++) {
      serverRel[i] = (double) (samples.get(i).sample().tsServerMs() - startMs);
      clientRel[i] = trajectory.unwrappedClientMs()[i] - clientBase;
    }
    OlsFit initial = fitOls(serverRel, clientRel, null);
    boolean[] inliers = selectInliers(serverRel, clientRel, initial);
    OlsFit refined = fitOls(serverRel, clientRel, inliers);
    if (refined.count() < 3) {
      refined = initial;
    }
    double margin = Z_95 * refined.seSlope();
    double ciLow = refined.slope() - margin;
    double ciHigh = refined.slope() + margin;
    AnomalySegment anomaly =
        buildDriftAnomalyIfTriggered(samples, endMs - startMs, refined.slope(), ciLow, ciHigh, config);
    return new RegressionResult(refined.slope(), ciLow, ciHigh, anomaly);
  }

  private static OlsFit fitOls(double[] x, double[] y, boolean[] mask) {
    int count = 0;
    double sumX = 0.0;
    double sumY = 0.0;
    for (int i = 0; i < x.length; i++) {
      if (mask != null && !mask[i]) {
        continue;
      }
      sumX += x[i];
      sumY += y[i];
      count++;
    }
    if (count < 2) {
      return new OlsFit(1.0, 0.0, 0.0, count);
    }
    double meanX = sumX / count;
    double meanY = sumY / count;
    double sxx = 0.0;
    double sxy = 0.0;
    for (int i = 0; i < x.length; i++) {
      if (mask != null && !mask[i]) {
        continue;
      }
      double dx = x[i] - meanX;
      sxx += dx * dx;
      sxy += dx * (y[i] - meanY);
    }
    if (sxx <= 1e-9) {
      return new OlsFit(1.0, meanY, 0.0, count);
    }
    double slope = sxy / sxx;
    double intercept = meanY - slope * meanX;
    double sse = computeSse(x, y, mask, slope, intercept);
    double seSlope = count > 2 ? Math.sqrt((sse / (count - 2)) / sxx) : 0.0;
    return new OlsFit(slope, intercept, seSlope, count);
  }

  private static double computeSse(
      double[] x, double[] y, boolean[] mask, double slope, double intercept) {
    double sse = 0.0;
    for (int i = 0; i < x.length; i++) {
      if (mask != null && !mask[i]) {
        continue;
      }
      double resid = y[i] - (intercept + slope * x[i]);
      sse += resid * resid;
    }
    return sse;
  }

  private static boolean[] selectInliers(double[] x, double[] y, OlsFit initial) {
    int n = x.length;
    double[] residuals = new double[n];
    for (int i = 0; i < n; i++) {
      residuals[i] = y[i] - (initial.intercept() + initial.slope() * x[i]);
    }
    double median = medianOf(residuals);
    double[] absDev = new double[n];
    for (int i = 0; i < n; i++) {
      absDev[i] = Math.abs(residuals[i] - median);
    }
    double mad = medianOf(absDev);
    double gate = Math.max(MIN_RESIDUAL_GATE_MS, 3.0 * MAD_NORMAL_SCALE * mad);
    boolean[] inliers = new boolean[n];
    for (int i = 0; i < n; i++) {
      inliers[i] = absDev[i] <= gate;
    }
    return inliers;
  }

  private static double medianOf(double[] values) {
    double[] copy = Arrays.copyOf(values, values.length);
    Arrays.sort(copy);
    int mid = copy.length / 2;
    if ((copy.length & 1) == 1) {
      return copy[mid];
    }
    return 0.5 * (copy[mid - 1] + copy[mid]);
  }

  private static AnomalySegment buildDriftAnomalyIfTriggered(
      List<IndexedSample> samples,
      long durationMs,
      double slope,
      double ciLow,
      double ciHigh,
      L117ForensicConfig config) {
    if (durationMs < config.minClockDriftDurationMs()
        || ciLow < config.clockDriftSlopeThreshold()) {
      return null;
    }
    IndexedSample first = samples.get(0);
    IndexedSample last = samples.get(samples.size() - 1);
    List<Integer> slice =
        L117TrajectorySanitizer_PR1502.buildSliceIndices(
            samples, 0, samples.size() - 1, config.maxSlicePoints());
    return new AnomalySegment(
        AnomalyType.CLOCK_DRIFT_ACCELERATION,
        first.sample().tsServerMs(),
        last.sample().tsServerMs(),
        first.originalIndex(),
        last.originalIndex(),
        slope,
        ciLow,
        ciHigh,
        0.0,
        slope,
        slice);
  }
}
