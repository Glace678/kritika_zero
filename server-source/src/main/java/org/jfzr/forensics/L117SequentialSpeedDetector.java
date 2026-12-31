// 【模块职责】基于技能窗口掩码与位移守恒聚合的连续速度比 CUSUM 与 Page-Hinkley 变点检测器。
// 【上游入口与下游输出】离线/在线取证轨迹分析入口传入轨迹样本序列，输出分 epoch 异常片段、变点起止时间、加速倍率置信区间与单帧越界记录。
// 【线程模型与不变量】无共享可变状态、每次 analyze 独立创建 EpochState；严格以轨迹自带 moveSpeedCap 为基准，不抛异常中断 dt>2s 断层。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 CUSUM/Page-Hinkley 阈值、掩码缓冲或聚合窗口后，必须运行 L117KinematicOutlierAnalyzerTest 验证检出率与误报率。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 面向万级轨迹点的连续速度比序贯变点检测器。
 *
 * <p>参照 {@code SequentialMonitor} 的反射归零思想（{@code S_t = max(0, ...)}）并移除固定 HORIZON 上限；
 * 参照 {@code MotionFilter} 的断层概念，在 {@code dtServerMs > 2000ms} 时平滑切分新 epoch 而不抛异常。
 */
public final class L117SequentialSpeedDetector {
  public static final long DEFAULT_MAX_GAP_MS = 2_000L;
  public static final long DEFAULT_BURST_DT_THRESHOLD_MS = 15L;
  public static final long DEFAULT_AGGREGATION_WINDOW_MS = 100L;
  public static final int DEFAULT_POST_SKILL_BUFFER_STEPS = 1;
  public static final long DEFAULT_POST_SKILL_BUFFER_MS = 150L;
  public static final double DEFAULT_CUSUM_ALLOWANCE_K = 0.06;
  public static final double DEFAULT_CUSUM_THRESHOLD_H = 0.65;
  public static final double DEFAULT_PH_DELTA = 0.04;
  public static final double DEFAULT_PH_LAMBDA = 0.55;
  public static final double DEFAULT_MAX_SKILL_SPEED_MULTIPLIER = 3.0;
  private static final double Z_SCORE_95 = 1.96;

  public record TrajectorySample(
      long serverTimeMs, double x, double y, double z, double moveSpeedCap, int dashSkillId) {
    public TrajectorySample {
      if (serverTimeMs < 0) {
        throw new IllegalArgumentException("服务端时间戳不能为负: " + serverTimeMs);
      }
      if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
        throw new IllegalArgumentException("轨迹坐标必须为有限数值");
      }
      if (!Double.isFinite(moveSpeedCap) || moveSpeedCap <= 0.0) {
        throw new IllegalArgumentException("移速上限 moveSpeedCap 必须为正有限值: " + moveSpeedCap);
      }
    }

    public static TrajectorySample of2d(
        long serverTimeMs, double x, double z, double moveSpeedCap, int dashSkillId) {
      return new TrajectorySample(serverTimeMs, x, 0.0, z, moveSpeedCap, dashSkillId);
    }
  }

  public record Config(
      long maxGapMs, long burstDtThresholdMs, long aggregationWindowMs,
      int postSkillBufferSteps, long postSkillBufferMs, double cusumAllowanceK,
      double cusumThresholdH, double pageHinkleyDelta, double pageHinkleyLambda,
      double maxSkillSpeedMultiplier) {
    public Config {
      validateLongBounds(
          maxGapMs, burstDtThresholdMs, aggregationWindowMs, postSkillBufferSteps, postSkillBufferMs);
      validateDoubleBounds(
          cusumAllowanceK, cusumThresholdH, pageHinkleyDelta, pageHinkleyLambda, maxSkillSpeedMultiplier);
    }

    public static Config defaults() {
      return new Config(
          DEFAULT_MAX_GAP_MS, DEFAULT_BURST_DT_THRESHOLD_MS, DEFAULT_AGGREGATION_WINDOW_MS,
          DEFAULT_POST_SKILL_BUFFER_STEPS, DEFAULT_POST_SKILL_BUFFER_MS, DEFAULT_CUSUM_ALLOWANCE_K,
          DEFAULT_CUSUM_THRESHOLD_H, DEFAULT_PH_DELTA, DEFAULT_PH_LAMBDA, DEFAULT_MAX_SKILL_SPEED_MULTIPLIER);
    }

    private static void validateLongBounds(
        long maxGap, long burstDt, long aggWin, int bufSteps, long bufMs) {
      if (maxGap <= 0 || burstDt <= 0 || aggWin < burstDt || bufSteps < 0 || bufMs < 0) {
        throw new IllegalArgumentException("时间与缓冲窗口参数越界");
      }
    }

    private static void validateDoubleBounds(
        double k, double h, double phDelta, double phLambda, double maxSkillMult) {
      boolean finite = Double.isFinite(k) && Double.isFinite(h)
          && Double.isFinite(phDelta) && Double.isFinite(phLambda) && Double.isFinite(maxSkillMult);
      if (!finite || k < 0.0 || h <= 0.0 || phDelta < 0.0 || phLambda <= 0.0 || maxSkillMult <= 1.0) {
        throw new IllegalArgumentException("统计阈值与单帧倍率参数越界");
      }
    }
  }

  public record EpochBoundary(
      int epochIndex, long gapStartServerTimeMs, long gapEndServerTimeMs, long gapDurationMs) {}

  public record AnomalySegment(
      int epochIndex, int startSampleIndex, int endSampleIndex,
      long startServerTimeMs, long endServerTimeMs,
      double meanSpeedRatio, double standardError,
      double confidenceLower95, double confidenceUpper95,
      double peakCusum, double peakPageHinkley, long pageHinkleyChangeTimeMs, int windowCount) {}

  public record SingleFrameViolation(
      int epochIndex, int sampleIndex, long serverTimeMs,
      int dashSkillId, double observedSpeedRatio, double limitMultiplier) {}

  public record DetectionReport(
      int totalSamples, int epochCount, int maskedSkillSteps, int mergedBurstWindows,
      List<EpochBoundary> epochBoundaries, List<AnomalySegment> anomalies,
      List<SingleFrameViolation> singleFrameViolations) {
    public boolean hasSpeedAnomaly() {
      return !anomalies.isEmpty();
    }
  }

  private final Config config;

  public L117SequentialSpeedDetector() {
    this(Config.defaults());
  }

  public L117SequentialSpeedDetector(Config config) {
    this.config = Objects.requireNonNull(config, "配置不能为空");
  }

  public Config config() {
    return config;
  }

  public DetectionReport analyze(List<TrajectorySample> samples) {
    Objects.requireNonNull(samples, "轨迹样本列表不能为空");
    if (samples.isEmpty()) {
      return new DetectionReport(0, 0, 0, 0, List.of(), List.of(), List.of());
    }
    TrajectorySample first = Objects.requireNonNull(samples.get(0), "轨迹样本不能包含 null");
    EpochState state = new EpochState(config, first.serverTimeMs());
    TrajectorySample prev = first;
    for (int i = 1; i < samples.size(); i++) {
      TrajectorySample curr = Objects.requireNonNull(samples.get(i), "轨迹样本不能包含 null");
      if (curr.serverTimeMs() < prev.serverTimeMs()) {
        continue;
      }
      processStep(state, prev, curr, i);
      prev = curr;
    }
    state.finishEpoch();
    return state.buildReport(samples.size());
  }

  private void processStep(
      EpochState state, TrajectorySample prev, TrajectorySample curr, int currIndex) {
    long dtMs = curr.serverTimeMs() - prev.serverTimeMs();
    if (dtMs > config.maxGapMs()) {
      state.splitEpoch(prev.serverTimeMs(), curr.serverTimeMs(), currIndex);
      return;
    }
    double dist = distance3d(prev, curr);
    double effectiveCap = Math.min(prev.moveSpeedCap(), curr.moveSpeedCap());
    if (isSkillMasked(state, curr)) {
      state.recordSkillStep(dist, effectiveCap, dtMs, curr.serverTimeMs(), currIndex, curr.dashSkillId());
      return;
    }
    state.recordNormalStep(dist, effectiveCap, dtMs, prev.serverTimeMs(), curr.serverTimeMs(), currIndex);
  }

  private boolean isSkillMasked(EpochState state, TrajectorySample curr) {
    if (curr.dashSkillId() != 0) {
      state.armSkillBuffer(curr.serverTimeMs());
      return true;
    }
    return state.consumeSkillBuffer(curr.serverTimeMs());
  }

  private static double distance3d(TrajectorySample a, TrajectorySample b) {
    double dx = b.x() - a.x();
    double dy = b.y() - a.y();
    double dz = b.z() - a.z();
    return Math.sqrt(dx * dx + dy * dy + dz * dz);
  }

  private static final class EpochState {
    private final Config config;
    private final List<EpochBoundary> boundaries = new ArrayList<>();
    private final List<AnomalySegment> anomalies = new ArrayList<>();
    private final List<SingleFrameViolation> violations = new ArrayList<>();

    private int epochIndex;
    private int maskedSkillSteps;
    private int mergedBurstWindows;

    private int remainingBufferSteps;
    private long lastSkillTimeMs = Long.MIN_VALUE;

    private boolean burstActive;
    private int burstStartIdx;
    private long burstStartMs;
    private long burstDtMs;
    private double burstEqSec;

    private static final int BOUND_RING_CAP = 32;
    private static final long MIN_TELEPORT_WINDOW_MS = 300L;
    private final long[] boundDtRing = new long[BOUND_RING_CAP];
    private final double[] boundEqRing = new double[BOUND_RING_CAP];
    private int boundRingHead;
    private int boundRingSize;

    private double cusum;
    private int lastZeroIdx;
    private long lastZeroMs;
    private boolean alarmActive;
    private int peakIdx;
    private long peakMs;
    private double peakCusum;
    private double segDtSec;
    private double segEqSec;
    private double segRatioMean;
    private double segRatioM2;
    private int segWindows;
    private double snapDtSec;
    private double snapEqSec;
    private double snapRatioM2;
    private int snapWindows;

    private double phWeightDt;
    private double phWeightEq;
    private double phU;
    private double phMinU;
    private long phMinUMs;
    private double segPeakPh;
    private long segPhChangeMs = -1L;

    EpochState(Config config, long firstTimeMs) {
      this.config = config;
      this.lastZeroMs = firstTimeMs;
      this.phMinUMs = firstTimeMs;
    }

    void armSkillBuffer(long serverTimeMs) {
      lastSkillTimeMs = serverTimeMs;
      remainingBufferSteps = config.postSkillBufferSteps();
    }

    boolean consumeSkillBuffer(long serverTimeMs) {
      if (lastSkillTimeMs == Long.MIN_VALUE) {
        return false;
      }
      boolean withinSteps = remainingBufferSteps > 0;
      boolean withinTime = (serverTimeMs - lastSkillTimeMs) <= config.postSkillBufferMs();
      if (withinSteps) {
        remainingBufferSteps--;
      }
      return withinSteps || withinTime;
    }

    void splitEpoch(long gapStartMs, long gapEndMs, int nextIndex) {
      finishEpoch();
      epochIndex++;
      boundaries.add(new EpochBoundary(epochIndex, gapStartMs, gapEndMs, gapEndMs - gapStartMs));
      remainingBufferSteps = 0;
      lastSkillTimeMs = Long.MIN_VALUE;
      clearBoundRing();
      resetStatTrackers(nextIndex, gapEndMs);
    }

    void finishEpoch() {
      flushPendingBurstOnBoundary();
      if (alarmActive) {
        emitAnomaly();
      }
    }

    void recordSkillStep(
        double dist, double cap, long dtMs, long serverTimeMs, int sampleIdx, int skillId) {
      flushPendingBurstOnBoundary();
      maskedSkillSteps++;
      double eqSec = dist / cap;
      recordAndCheckBound(eqSec, dtMs, sampleIdx, serverTimeMs, skillId);
    }

    private void clearBoundRing() {
      boundRingHead = 0;
      boundRingSize = 0;
    }

    private void recordAndCheckBound(
        double eqSec, long dtMs, int sampleIdx, long serverTimeMs, int skillId) {
      boundDtRing[boundRingHead] = dtMs;
      boundEqRing[boundRingHead] = eqSec;
      boundRingHead = (boundRingHead + 1) % BOUND_RING_CAP;
      if (boundRingSize < BOUND_RING_CAP) {
        boundRingSize++;
      }
      long targetWinMs = Math.max(MIN_TELEPORT_WINDOW_MS, config.aggregationWindowMs());
      long winDtMs = 0L;
      double winEqSec = 0.0;
      for (int offset = 1; offset <= boundRingSize; offset++) {
        int idx = (boundRingHead - offset + BOUND_RING_CAP) % BOUND_RING_CAP;
        winDtMs += boundDtRing[idx];
        winEqSec += boundEqRing[idx];
        if (winDtMs >= targetWinMs) {
          break;
        }
      }
      if (winDtMs < targetWinMs) {
        return;
      }
      double ratio = winEqSec / (winDtMs * 1e-3);
      if (ratio > config.maxSkillSpeedMultiplier()) {
        violations.add(new SingleFrameViolation(
            epochIndex, sampleIdx, serverTimeMs, skillId, ratio, config.maxSkillSpeedMultiplier()));
        clearBoundRing();
      }
    }

    void recordNormalStep(
        double dist, double cap, long dtMs, long prevTimeMs, long currTimeMs, int currIndex) {
      double eqSec = dist / cap;
      recordAndCheckBound(eqSec, dtMs, currIndex, currTimeMs, 0);
      if (burstActive || dtMs < config.burstDtThresholdMs()) {
        accumulateBurst(eqSec, dtMs, prevTimeMs, currTimeMs, currIndex);
        return;
      }
      feedWindow(eqSec, dtMs * 1e-3, currIndex - 1, prevTimeMs, currIndex, currTimeMs);
    }

    private void accumulateBurst(
        double eqSec, long dtMs, long prevTimeMs, long currTimeMs, int currIndex) {
      if (!burstActive) {
        burstActive = true;
        burstStartIdx = currIndex - 1;
        burstStartMs = prevTimeMs;
        burstDtMs = 0L;
        burstEqSec = 0.0;
      }
      burstDtMs += dtMs;
      burstEqSec += eqSec;
      if (burstDtMs >= config.aggregationWindowMs()) {
        mergedBurstWindows++;
        double dtSec = burstDtMs * 1e-3;
        feedWindow(burstEqSec, dtSec, burstStartIdx, burstStartMs, currIndex, currTimeMs);
        burstActive = false;
      }
    }

    private void flushPendingBurstOnBoundary() {
      if (burstActive && burstDtMs >= config.burstDtThresholdMs()) {
        mergedBurstWindows++;
        double dtSec = burstDtMs * 1e-3;
        feedWindow(
            burstEqSec, dtSec, burstStartIdx, burstStartMs, burstStartIdx + 1, burstStartMs + burstDtMs);
      }
      burstActive = false;
      burstDtMs = 0L;
      burstEqSec = 0.0;
    }

    private void feedWindow(
        double eqSec, double dtSec, int startIdx, long startMs, int endIdx, long endMs) {
      double ratio = eqSec / dtSec;
      double phStat = updatePageHinkley(eqSec, dtSec, ratio, endMs);
      double nextCusum = cusum + (ratio - 1.0 - config.cusumAllowanceK()) * dtSec;
      if (nextCusum <= 0.0) {
        if (alarmActive) {
          emitAnomaly();
        }
        resetCusumSegment(endIdx, endMs);
        return;
      }
      if (cusum == 0.0) {
        lastZeroIdx = startIdx;
        lastZeroMs = startMs;
        clearSegmentAccumulators();
      }
      cusum = nextCusum;
      accumulateSegmentStats(eqSec, dtSec, ratio, phStat);
      if (cusum >= config.cusumThresholdH()) {
        alarmActive = true;
      }
      if (cusum > peakCusum) {
        snapshotPeak(endIdx, endMs);
      }
    }

    private double updatePageHinkley(double eqSec, double dtSec, double ratio, long endMs) {
      phWeightDt += dtSec;
      phWeightEq += eqSec;
      double runningMean = phWeightEq / phWeightDt;
      phU += (ratio - runningMean - config.pageHinkleyDelta()) * dtSec;
      if (phU < phMinU) {
        phMinU = phU;
        phMinUMs = endMs;
      }
      return phU - phMinU;
    }

    private void accumulateSegmentStats(double eqSec, double dtSec, double ratio, double phStat) {
      segDtSec += dtSec;
      segEqSec += eqSec;
      segWindows++;
      double delta = ratio - segRatioMean;
      segRatioMean += delta / segWindows;
      segRatioM2 += delta * (ratio - segRatioMean);
      if (phStat > segPeakPh) {
        segPeakPh = phStat;
      }
      if (phStat >= config.pageHinkleyLambda() && segPhChangeMs < 0L) {
        segPhChangeMs = phMinUMs;
      }
    }

    private void snapshotPeak(int endIdx, long endMs) {
      peakCusum = cusum;
      peakIdx = endIdx;
      peakMs = endMs;
      snapDtSec = segDtSec;
      snapEqSec = segEqSec;
      snapRatioM2 = segRatioM2;
      snapWindows = segWindows;
    }

    private void emitAnomaly() {
      double meanRatio = snapDtSec > 0.0 ? snapEqSec / snapDtSec : 1.0;
      double se = computeStandardError(snapRatioM2, snapWindows);
      double margin = Z_SCORE_95 * se;
      anomalies.add(new AnomalySegment(
          epochIndex, lastZeroIdx, peakIdx, lastZeroMs, peakMs, meanRatio, se,
          meanRatio - margin, meanRatio + margin, peakCusum, segPeakPh, segPhChangeMs, snapWindows));
      alarmActive = false;
    }

    private static double computeStandardError(double m2, int count) {
      if (count <= 1) {
        return 0.0;
      }
      double variance = m2 / (count - 1);
      return Math.sqrt(Math.max(0.0, variance) / count);
    }

    private void resetStatTrackers(int sampleIdx, long serverTimeMs) {
      resetCusumSegment(sampleIdx, serverTimeMs);
      phWeightDt = 0.0;
      phWeightEq = 0.0;
      phU = 0.0;
      phMinU = 0.0;
      phMinUMs = serverTimeMs;
    }

    private void resetCusumSegment(int sampleIdx, long serverTimeMs) {
      cusum = 0.0;
      lastZeroIdx = sampleIdx;
      lastZeroMs = serverTimeMs;
      alarmActive = false;
      clearSegmentAccumulators();
    }

    private void clearSegmentAccumulators() {
      peakCusum = 0.0;
      peakIdx = lastZeroIdx;
      peakMs = lastZeroMs;
      segDtSec = 0.0;
      segEqSec = 0.0;
      segRatioMean = 0.0;
      segRatioM2 = 0.0;
      segWindows = 0;
      snapDtSec = 0.0;
      snapEqSec = 0.0;
      snapRatioM2 = 0.0;
      snapWindows = 0;
      segPeakPh = 0.0;
      segPhChangeMs = -1L;
    }

    DetectionReport buildReport(int totalSamples) {
      return new DetectionReport(
          totalSamples,
          epochIndex + 1,
          maskedSkillSteps,
          mergedBurstWindows,
          List.copyOf(boundaries),
          List.copyOf(anomalies),
          List.copyOf(violations));
    }
  }
}
