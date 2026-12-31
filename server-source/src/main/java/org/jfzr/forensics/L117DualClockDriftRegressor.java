// 【模块职责】离线双时钟漂移回归器，通过 RTT/间隔预过滤与 Huber-IRLS 估计客户端时钟加速倍率及 95% 置信区间。
// 【上游入口与下游输出】离线取证引擎传入只读时钟样本序列，输出整段与滑动窗口回归结果及变速齿轮异常片段。
// 【线程模型与不变量】无共享可变状态，输入集合只读不改写；样本不足、跨度不足或退化方差必返回 INSUFFICIENT_DATA 且无 NaN/Infinity。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁修改 MovementConsistencyValidator；改动后须运行 L117KinematicOutlierAnalyzerTest_PR1486 验证检出率、误报率与耗时。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.List;

/**
 * Offline dual-clock drift regressor estimating {@code clientElapsed = alpha + beta * serverElapsed
 * + eps} via U32 rollover unwrapping, RTT/dtServer glitch pre-filtering, MAD scale estimation, and
 * 3-round Huber-IRLS weighted least squares with 95% confidence intervals.
 */
public final class L117DualClockDriftRegressor {
  private static final long U32_WRAP_MOD = 1L << 32;
  private static final long U32_WRAP_MARGIN_MS = 60_000L;
  private static final double MAD_TO_SIGMA = 1.4826;
  private static final double Z_95 = 1.96;
  private static final double MIN_SCALE_SEC = 0.005;
  private static final double MIN_SXX = 1e-6;
  private static final double MIN_RTT_SPIKE_MARGIN_MS = 40.0;
  private static final double MIN_STALL_GAP_MS = 250.0;
  private static final double STALL_GAP_MULTIPLIER = 3.5;
  private static final double HARD_MAD_MULTIPLIER = 2.5;

  public enum Status {
    NORMAL,
    SPEEDHACK,
    INSUFFICIENT_DATA
  }

  public record ClockSample(long tsServerMs, long tsClientMs, double pingRttMs) {}

  public record Config(
      int minValidSamples,
      long minCoverageMs,
      double ciLowerThreshold,
      double huberK,
      int irlsIterations,
      double rttMadMultiplier,
      double dtCompressionRatio,
      long windowMs,
      long stepMs) {
    public Config {
      boolean finite = Double.isFinite(ciLowerThreshold + huberK + rttMadMultiplier + dtCompressionRatio);
      if (!finite || minValidSamples < 3 || minCoverageMs <= 0L || ciLowerThreshold <= 1.0
          || huberK <= 0.0 || irlsIterations < 1 || rttMadMultiplier <= 0.0
          || dtCompressionRatio < 0.0 || dtCompressionRatio >= 1.0
          || windowMs < minCoverageMs || stepMs <= 0L) {
        throw new IllegalArgumentException("Invalid regressor config");
      }
    }

    public static Config defaults() {
      return new Config(20, 10_000L, 1.035, 1.345, 3, 3.0, 0.35, 15_000L, 5_000L);
    }
  }

  public record RegressionResult(
      Status status, double slope, double interceptSec, double residualVariance,
      double slopeStdError, double ciLower, double ciUpper, int totalSamples,
      int validSamples, int filteredSamples, long startServerMs, long endServerMs, long coverageMs) {}

  public record AnomalySegment(
      long startServerMs, long endServerMs, double maxSlope, double minCiLower, int windowCount) {}

  public record AnalysisReport(
      RegressionResult overall, List<RegressionResult> windows, List<AnomalySegment> anomalySegments) {}

  private record UnwrappedSeries(long[] serverMs, long[] clientMs, double[] rttMs, int count) {}

  private record FilteredSeries(
      double[] xSec, double[] ySec, int count, long startServerMs, long endServerMs, long coverageMs) {}

  private record WlsState(
      double slope, double intercept, double sxx, double sumWeight, double weightedRss, boolean valid) {}

  private final Config config;

  public L117DualClockDriftRegressor() {
    this(Config.defaults());
  }

  public L117DualClockDriftRegressor(Config config) {
    if (config == null) {
      throw new IllegalArgumentException("config must not be null");
    }
    this.config = config;
  }

  public Config config() {
    return config;
  }

  /** Matches {@code MovementConsistencyValidator.isU32Wrap} rollover semantics. */
  public static boolean isU32Wrap(long previous, long current) {
    if (previous < U32_WRAP_MOD - U32_WRAP_MARGIN_MS || previous >= U32_WRAP_MOD) {
      return false;
    }
    if (current < 0L || current > U32_WRAP_MARGIN_MS) {
      return false;
    }
    long wrappedDelta = (current + U32_WRAP_MOD) - previous;
    return wrappedDelta >= 0L && wrappedDelta <= U32_WRAP_MARGIN_MS;
  }

  public RegressionResult regress(List<ClockSample> samples) {
    if (samples == null || samples.isEmpty()) {
      return insufficient(0, 0, 0, 0L, 0L);
    }
    UnwrappedSeries series = unwrapReadOnly(samples);
    return regressSlice(series, 0, series.count(), samples.size());
  }

  public AnalysisReport analyze(List<ClockSample> samples) {
    if (samples == null || samples.isEmpty()) {
      return new AnalysisReport(insufficient(0, 0, 0, 0L, 0L), List.of(), List.of());
    }
    UnwrappedSeries series = unwrapReadOnly(samples);
    RegressionResult overall = regressSlice(series, 0, series.count(), samples.size());
    if (series.count() < config.minValidSamples()) {
      return new AnalysisReport(overall, List.of(), List.of());
    }
    List<RegressionResult> windows = runSlidingWindows(series);
    List<AnomalySegment> segments = mergeAnomalySegments(windows);
    return new AnalysisReport(overall, List.copyOf(windows), List.copyOf(segments));
  }

  private List<RegressionResult> runSlidingWindows(UnwrappedSeries series) {
    int n = series.count();
    long firstTs = series.serverMs()[0];
    long lastTs = series.serverMs()[n - 1];
    List<RegressionResult> windows = new ArrayList<>();
    if (lastTs - firstTs <= config.windowMs()) {
      windows.add(regressSlice(series, 0, n, n));
      return windows;
    }
    int left = 0;
    int right = 0;
    long maxStart = lastTs - config.minCoverageMs();
    for (long winStart = firstTs; winStart <= maxStart; winStart += config.stepMs()) {
      long winEnd = winStart + config.windowMs();
      while (left < n && series.serverMs()[left] < winStart) {
        left++;
      }
      right = Math.max(right, left);
      while (right < n && series.serverMs()[right] <= winEnd) {
        right++;
      }
      windows.add(regressSlice(series, left, right, right - left));
      if (winEnd >= lastTs) {
        break;
      }
    }
    return windows;
  }

  private List<AnomalySegment> mergeAnomalySegments(List<RegressionResult> windows) {
    List<AnomalySegment> segments = new ArrayList<>();
    AnomalySegment current = null;
    for (RegressionResult w : windows) {
      if (w.status() != Status.SPEEDHACK) {
        if (current != null) {
          segments.add(current);
          current = null;
        }
        continue;
      }
      if (current == null || w.startServerMs() > current.endServerMs()) {
        if (current != null) {
          segments.add(current);
        }
        current = new AnomalySegment(w.startServerMs(), w.endServerMs(), w.slope(), w.ciLower(), 1);
      } else {
        current = new AnomalySegment(
            current.startServerMs(),
            Math.max(current.endServerMs(), w.endServerMs()),
            Math.max(current.maxSlope(), w.slope()),
            Math.min(current.minCiLower(), w.ciLower()),
            current.windowCount() + 1);
      }
    }
    if (current != null) {
      segments.add(current);
    }
    return segments;
  }

  private UnwrappedSeries unwrapReadOnly(List<ClockSample> samples) {
    int size = samples.size();
    long[] serverMs = new long[size];
    long[] clientMs = new long[size];
    double[] rttMs = new double[size];
    int count = 0;
    long wrapOffset = 0L;
    long prevServer = Long.MIN_VALUE;
    long prevRawClient = -1L;
    for (int i = 0; i < size; i++) {
      ClockSample s = samples.get(i);
      if (s == null || s.tsServerMs() < 0L || s.tsClientMs() < 0L) {
        continue;
      }
      if (count > 0 && s.tsServerMs() <= prevServer) {
        continue;
      }
      long rawClient = s.tsClientMs();
      if (count > 0 && rawClient < prevRawClient) {
        if (!isU32Wrap(prevRawClient, rawClient)) {
          continue;
        }
        wrapOffset += U32_WRAP_MOD;
      }
      serverMs[count] = s.tsServerMs();
      clientMs[count] = rawClient + wrapOffset;
      rttMs[count] = s.pingRttMs();
      prevServer = s.tsServerMs();
      prevRawClient = rawClient;
      count++;
    }
    return new UnwrappedSeries(serverMs, clientMs, rttMs, count);
  }

  private RegressionResult regressSlice(UnwrappedSeries series, int from, int to, int totalSamples) {
    int sliceLen = to - from;
    if (sliceLen < config.minValidSamples()) {
      long start = sliceLen > 0 ? series.serverMs()[from] : 0L;
      long end = sliceLen > 0 ? series.serverMs()[to - 1] : 0L;
      return insufficient(totalSamples, sliceLen, 0, start, end);
    }
    FilteredSeries filtered = prefilterSlice(series, from, to);
    int validCount = filtered.count();
    int dropped = sliceLen - validCount;
    if (validCount < config.minValidSamples() || filtered.coverageMs() <= 0L) {
      return insufficient(totalSamples, validCount, dropped, filtered.startServerMs(), filtered.endServerMs());
    }
    return runHuberIrls(filtered, totalSamples, dropped);
  }

  private FilteredSeries prefilterSlice(UnwrappedSeries series, int from, int to) {
    int len = to - from;
    double[] scratch = new double[len];
    double rttCutoff = computeRttCutoff(series.rttMs(), from, to, scratch);
    double medianDt = computeMedianDt(series.serverMs(), from, to, scratch);
    double minDt = medianDt > 0.0 ? config.dtCompressionRatio() * medianDt : 0.0;
    double maxDt = medianDt > 0.0
        ? Math.max(MIN_STALL_GAP_MS, STALL_GAP_MULTIPLIER * medianDt)
        : Double.POSITIVE_INFINITY;
    double[] xSec = new double[len];
    double[] ySec = new double[len];
    int out = 0;
    long t0Server = 0L;
    long t0Client = 0L;
    long lastServer = 0L;
    for (int i = from; i < to; i++) {
      if (isGlitchSample(series, from, i, rttCutoff, minDt, maxDt)) {
        continue;
      }
      long sv = series.serverMs()[i];
      long cl = series.clientMs()[i];
      if (out == 0) {
        t0Server = sv;
        t0Client = cl;
      }
      xSec[out] = (sv - t0Server) * 0.001;
      ySec[out] = (cl - t0Client) * 0.001;
      lastServer = sv;
      out++;
    }
    long coverage = out > 1 ? lastServer - t0Server : 0L;
    return new FilteredSeries(xSec, ySec, out, t0Server, lastServer, coverage);
  }

  private static boolean isGlitchSample(
      UnwrappedSeries series, int from, int idx, double rttCutoff, double minDt, double maxDt) {
    double rtt = series.rttMs()[idx];
    if (Double.isFinite(rtt) && rtt > 0.0 && rtt > rttCutoff) {
      return true;
    }
    if (idx > from) {
      long dt = series.serverMs()[idx] - series.serverMs()[idx - 1];
      return dt < minDt || dt > maxDt;
    }
    return false;
  }

  private double computeRttCutoff(double[] rttMs, int from, int to, double[] scratch) {
    int rttCount = 0;
    for (int i = from; i < to; i++) {
      double v = rttMs[i];
      if (Double.isFinite(v) && v > 0.0) {
        scratch[rttCount++] = v;
      }
    }
    if (rttCount < 5) {
      return Double.POSITIVE_INFINITY;
    }
    double med = medianInPlace(scratch, rttCount);
    for (int i = 0; i < rttCount; i++) {
      scratch[i] = Math.abs(scratch[i] - med);
    }
    double mad = medianInPlace(scratch, rttCount);
    return med + Math.max(MIN_RTT_SPIKE_MARGIN_MS, config.rttMadMultiplier() * MAD_TO_SIGMA * mad);
  }

  private static double computeMedianDt(long[] serverMs, int from, int to, double[] scratch) {
    int gaps = to - from - 1;
    if (gaps <= 0) {
      return 0.0;
    }
    for (int i = 0; i < gaps; i++) {
      scratch[i] = serverMs[from + i + 1] - serverMs[from + i];
    }
    return medianInPlace(scratch, gaps);
  }

  private RegressionResult runHuberIrls(FilteredSeries f, int totalSamples, int filteredSamples) {
    int n = f.count();
    double[] weights = new double[n];
    for (int i = 0; i < n; i++) {
      weights[i] = 1.0;
    }
    WlsState state = fitWls(f.xSec(), f.ySec(), weights, n);
    if (!state.valid()) {
      return insufficient(totalSamples, n, filteredSamples, f.startServerMs(), f.endServerMs());
    }
    double[] residuals = new double[n];
    double[] scratch = new double[n];
    for (int iter = 0; iter < config.irlsIterations(); iter++) {
      updateHuberWeights(f.xSec(), f.ySec(), n, state, residuals, scratch, weights);
      state = fitWls(f.xSec(), f.ySec(), weights, n);
      if (!state.valid()) {
        return insufficient(totalSamples, n, filteredSamples, f.startServerMs(), f.endServerMs());
      }
    }
    return buildResult(f, state, totalSamples, filteredSamples);
  }

  private void updateHuberWeights(
      double[] x, double[] y, int n, WlsState state,
      double[] residuals, double[] scratch, double[] weights) {
    for (int i = 0; i < n; i++) {
      double r = y[i] - (state.intercept() + state.slope() * x[i]);
      residuals[i] = r;
      scratch[i] = r;
    }
    double medR = medianInPlace(scratch, n);
    for (int i = 0; i < n; i++) {
      scratch[i] = Math.abs(residuals[i] - medR);
    }
    double mad = medianInPlace(scratch, n);
    double scale = Math.max(MAD_TO_SIGMA * mad, MIN_SCALE_SEC);
    double delta = config.huberK() * scale;
    double hardLimit = mad > 0.0 ? HARD_MAD_MULTIPLIER * mad : Double.POSITIVE_INFINITY;
    for (int i = 0; i < n; i++) {
      double absDev = Math.abs(residuals[i] - medR);
      if (absDev <= delta) {
        weights[i] = 1.0;
      } else if (absDev > hardLimit) {
        double ratio = delta / absDev;
        weights[i] = ratio * ratio;
      } else {
        weights[i] = delta / absDev;
      }
    }
  }

  private static WlsState fitWls(double[] x, double[] y, double[] w, int n) {
    double sumW = 0.0;
    double sumWx = 0.0;
    double sumWy = 0.0;
    for (int i = 0; i < n; i++) {
      double wi = w[i];
      sumW += wi;
      sumWx += wi * x[i];
      sumWy += wi * y[i];
    }
    if (!Double.isFinite(sumW) || sumW <= 2.0 + MIN_SXX) {
      return new WlsState(0.0, 0.0, 0.0, sumW, 0.0, false);
    }
    double xBar = sumWx / sumW;
    double yBar = sumWy / sumW;
    double sxx = 0.0;
    double sxy = 0.0;
    for (int i = 0; i < n; i++) {
      double dx = x[i] - xBar;
      double wi = w[i];
      sxx += wi * dx * dx;
      sxy += wi * dx * (y[i] - yBar);
    }
    if (!Double.isFinite(sxx) || sxx <= MIN_SXX || !Double.isFinite(sxy)) {
      return new WlsState(0.0, 0.0, sxx, sumW, 0.0, false);
    }
    double slope = sxy / sxx;
    double intercept = yBar - slope * xBar;
    double rss = 0.0;
    for (int i = 0; i < n; i++) {
      double r = y[i] - (intercept + slope * x[i]);
      rss += w[i] * r * r;
    }
    boolean ok = Double.isFinite(slope) && Double.isFinite(intercept) && Double.isFinite(rss);
    return new WlsState(slope, intercept, sxx, sumW, rss, ok);
  }

  private RegressionResult buildResult(
      FilteredSeries f, WlsState state, int totalSamples, int filteredSamples) {
    if (f.coverageMs() < config.minCoverageMs()) {
      return insufficient(totalSamples, f.count(), filteredSamples, f.startServerMs(), f.endServerMs());
    }
    double dof = Math.max(1.0, state.sumWeight() - 2.0);
    double s2 = state.weightedRss() / dof;
    double se = Math.sqrt(Math.max(0.0, s2 / state.sxx()));
    double ciLow = state.slope() - Z_95 * se;
    double ciHigh = state.slope() + Z_95 * se;
    if (!Double.isFinite(s2) || !Double.isFinite(se) || !Double.isFinite(ciLow)) {
      return insufficient(totalSamples, f.count(), filteredSamples, f.startServerMs(), f.endServerMs());
    }
    Status status = ciLow > config.ciLowerThreshold() ? Status.SPEEDHACK : Status.NORMAL;
    return new RegressionResult(
        status, state.slope(), state.intercept(), s2, se, ciLow, ciHigh,
        totalSamples, f.count(), filteredSamples, f.startServerMs(), f.endServerMs(), f.coverageMs());
  }

  private static RegressionResult insufficient(
      int total, int valid, int filtered, long startMs, long endMs) {
    long coverage = endMs > startMs ? endMs - startMs : 0L;
    return new RegressionResult(
        Status.INSUFFICIENT_DATA, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
        total, valid, filtered, startMs, endMs, coverage);
  }

  private static double medianInPlace(double[] a, int n) {
    int mid = n >>> 1;
    double hi = quickSelect(a, 0, n - 1, mid);
    if ((n & 1) == 1) {
      return hi;
    }
    double lo = a[0];
    for (int i = 1; i < mid; i++) {
      if (a[i] > lo) {
        lo = a[i];
      }
    }
    return 0.5 * (lo + hi);
  }

  private static double quickSelect(double[] a, int left, int right, int k) {
    while (left < right) {
      double pivot = medianOfThree(a, left, (left + right) >>> 1, right);
      int i = left;
      int j = right;
      while (i <= j) {
        while (a[i] < pivot) {
          i++;
        }
        while (a[j] > pivot) {
          j--;
        }
        if (i <= j) {
          double tmp = a[i];
          a[i] = a[j];
          a[j] = tmp;
          i++;
          j--;
        }
      }
      if (k <= j) {
        right = j;
      } else if (k >= i) {
        left = i;
      } else {
        return a[k];
      }
    }
    return a[left];
  }

  private static double medianOfThree(double[] a, int i, int m, int j) {
    double x = a[i];
    double y = a[m];
    double z = a[j];
    if (x < y) {
      return y < z ? y : Math.max(x, z);
    }
    return x < z ? x : Math.max(y, z);
  }
}
