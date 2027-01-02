// 【模块职责】离线抗污染双时钟解环与分段回归器，通过前瞻隔离单点时钟尖峰并对非 U32 回绕跳变切分独立时钟 epoch。
// 【上游入口与下游输出】离线取证引擎传入只读 ClockSample 列表，分段交由 L117DualClockDriftRegressor 输出确定性异常报告。
// 【线程模型与不变量】无共享可变状态，输入集合只读不改写；单遍扫描加 O(1) 前瞻，合法 U32 溢出不断裂，所有输出指标有限。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁修改存量回归器或校验器；改动后须运行 L117RobustClockUnwrapperTest 验证尖峰隔离、epoch 切分与误报率。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.forensics.L117DualClockDriftRegressor.AnalysisReport;
import org.jfzr.forensics.L117DualClockDriftRegressor.AnomalySegment;
import org.jfzr.forensics.L117DualClockDriftRegressor.ClockSample;
import org.jfzr.forensics.L117DualClockDriftRegressor.Status;

/**
 * Contamination-resistant dual-clock unwrapper and epoch segmenter. Isolates single-frame forward
 * and backward timestamp spikes via bounded lookahead without poisoning {@code prevRawClient},
 * preserves legal 32-bit unsigned rollovers, splits sustained non-wrap clock steps into separate
 * epochs, and delegates each epoch to {@link L117DualClockDriftRegressor#analyze(List)}.
 */
public final class L117RobustClockUnwrapper {
  private static final long U32_WRAP_MOD = 1L << 32;

  public enum BoundaryReason {
    BACKWARD_STEP,
    FORWARD_STEP
  }

  public record Config(
      int lookaheadCount,
      long minForwardSpikeMs,
      double forwardSlopeUpperBound,
      L117DualClockDriftRegressor.Config regressorConfig) {
    public Config {
      boolean finite = Double.isFinite(forwardSlopeUpperBound);
      if (!finite || lookaheadCount < 1 || minForwardSpikeMs <= 0L
          || forwardSlopeUpperBound <= 1.0 || regressorConfig == null) {
        throw new IllegalArgumentException("Invalid robust unwrapper config");
      }
    }

    public static Config defaults() {
      return new Config(3, 10_000L, 4.0, L117DualClockDriftRegressor.Config.defaults());
    }
  }

  public record ClockEpochBoundary(
      int sampleIndex,
      long serverMs,
      long prevRawClientMs,
      long newRawClientMs,
      BoundaryReason reason) {}

  public record ClockEpoch(
      int epochIndex,
      int startSampleIndex,
      int endSampleIndex,
      long startServerMs,
      long endServerMs,
      int wrapCount,
      List<ClockSample> samples) {}

  public record UnwrapResult(
      int totalSamples,
      int validSamples,
      int droppedInvalidSamples,
      int droppedForwardSpikes,
      int droppedBackwardSpikes,
      int u32WrapCount,
      List<ClockEpoch> epochs,
      List<ClockEpochBoundary> clockEpochBoundaries) {}

  public record EpochAnalysis(ClockEpoch epoch, AnalysisReport report) {}

  public record RobustAnalysisReport(
      Status status,
      int totalSamples,
      int validSamples,
      int droppedInvalidSamples,
      int droppedForwardSpikes,
      int droppedBackwardSpikes,
      int u32WrapCount,
      int epochCount,
      List<ClockEpochBoundary> clockEpochBoundaries,
      List<EpochAnalysis> epochAnalyses,
      List<AnomalySegment> anomalySegments,
      double maxDetectedSlope) {}

  private enum LookaheadVerdict {
    STAY_OLD_BASELINE,
    SWITCH_NEW_BASELINE
  }

  private static final class ScanState {
    final List<ClockEpoch> epochs = new ArrayList<>();
    final List<ClockEpochBoundary> boundaries = new ArrayList<>();
    List<ClockSample> currentSamples = new ArrayList<>();
    int currentStartIdx = -1;
    int currentEndIdx = -1;
    long currentStartServer = 0L;
    long prevServer = Long.MIN_VALUE;
    long prevRawClient = -1L;
    int currentWraps = 0;
    int validSamples = 0;
    int droppedForwardSpikes = 0;
    int droppedBackwardSpikes = 0;
    int totalWraps = 0;

    void startEpoch(int origIdx, ClockSample sample) {
      currentSamples = new ArrayList<>();
      currentSamples.add(sample);
      currentStartIdx = origIdx;
      currentEndIdx = origIdx;
      currentStartServer = sample.tsServerMs();
      prevServer = sample.tsServerMs();
      prevRawClient = sample.tsClientMs();
      currentWraps = 0;
      validSamples++;
    }

    void appendSample(int origIdx, ClockSample sample, boolean wrapped) {
      currentSamples.add(sample);
      currentEndIdx = origIdx;
      prevServer = sample.tsServerMs();
      prevRawClient = sample.tsClientMs();
      if (wrapped) {
        currentWraps++;
        totalWraps++;
      }
      validSamples++;
    }

    void finishCurrentEpoch() {
      if (currentSamples.isEmpty()) {
        return;
      }
      epochs.add(new ClockEpoch(
          epochs.size(),
          currentStartIdx,
          currentEndIdx,
          currentStartServer,
          prevServer,
          currentWraps,
          List.copyOf(currentSamples)));
    }
  }

  private final Config config;
  private final L117DualClockDriftRegressor regressor;

  public L117RobustClockUnwrapper() {
    this(Config.defaults());
  }

  public L117RobustClockUnwrapper(Config config) {
    if (config == null) {
      throw new IllegalArgumentException("config must not be null");
    }
    this.config = config;
    this.regressor = new L117DualClockDriftRegressor(config.regressorConfig());
  }

  public Config config() {
    return config;
  }

  public UnwrapResult unwrap(List<ClockSample> samples) {
    if (samples == null || samples.isEmpty()) {
      return new UnwrapResult(0, 0, 0, 0, 0, 0, List.of(), List.of());
    }
    int total = samples.size();
    int[] validIndices = new int[total];
    int validCount = collectValidIndices(samples, validIndices);
    int droppedInvalid = total - validCount;
    if (validCount == 0) {
      return new UnwrapResult(total, 0, droppedInvalid, 0, 0, 0, List.of(), List.of());
    }

    ScanState state = new ScanState();
    state.startEpoch(validIndices[0], samples.get(validIndices[0]));
    for (int pos = 1; pos < validCount; pos++) {
      processSample(samples, validIndices, validCount, pos, state);
    }
    state.finishCurrentEpoch();
    return new UnwrapResult(
        total,
        state.validSamples,
        droppedInvalid,
        state.droppedForwardSpikes,
        state.droppedBackwardSpikes,
        state.totalWraps,
        List.copyOf(state.epochs),
        List.copyOf(state.boundaries));
  }

  public RobustAnalysisReport analyze(List<ClockSample> samples) {
    UnwrapResult unwrapped = unwrap(samples);
    if (unwrapped.epochs().isEmpty()) {
      return new RobustAnalysisReport(
          Status.INSUFFICIENT_DATA,
          unwrapped.totalSamples(),
          unwrapped.validSamples(),
          unwrapped.droppedInvalidSamples(),
          unwrapped.droppedForwardSpikes(),
          unwrapped.droppedBackwardSpikes(),
          unwrapped.u32WrapCount(),
          0,
          unwrapped.clockEpochBoundaries(),
          List.of(),
          List.of(),
          0.0);
    }

    List<EpochAnalysis> analyses = new ArrayList<>(unwrapped.epochs().size());
    List<AnomalySegment> segments = new ArrayList<>();
    boolean hasSpeedhack = false;
    boolean hasNormal = false;
    double maxSpeedhackSlope = 0.0;
    double maxNormalSlope = 0.0;

    for (ClockEpoch epoch : unwrapped.epochs()) {
      AnalysisReport report = regressor.analyze(epoch.samples());
      analyses.add(new EpochAnalysis(epoch, report));
      segments.addAll(report.anomalySegments());
      boolean epochSpeedhack =
          !report.anomalySegments().isEmpty() || report.overall().status() == Status.SPEEDHACK;
      if (epochSpeedhack) {
        hasSpeedhack = true;
        maxSpeedhackSlope = Math.max(maxSpeedhackSlope, maxEpochSlope(report));
      } else if (report.overall().status() == Status.NORMAL) {
        hasNormal = true;
        maxNormalSlope = Math.max(maxNormalSlope, report.overall().slope());
      }
    }

    segments.sort(Comparator.comparingLong(AnomalySegment::startServerMs));
    Status overallStatus = resolveStatus(hasSpeedhack, hasNormal);
    double maxSlope = resolveMaxSlope(hasSpeedhack, hasNormal, maxSpeedhackSlope, maxNormalSlope);
    return new RobustAnalysisReport(
        overallStatus,
        unwrapped.totalSamples(),
        unwrapped.validSamples(),
        unwrapped.droppedInvalidSamples(),
        unwrapped.droppedForwardSpikes(),
        unwrapped.droppedBackwardSpikes(),
        unwrapped.u32WrapCount(),
        unwrapped.epochs().size(),
        unwrapped.clockEpochBoundaries(),
        List.copyOf(analyses),
        List.copyOf(segments),
        maxSlope);
  }

  private static int collectValidIndices(List<ClockSample> samples, int[] validIndices) {
    int count = 0;
    long prevServer = Long.MIN_VALUE;
    int size = samples.size();
    for (int i = 0; i < size; i++) {
      ClockSample s = samples.get(i);
      if (s == null || s.tsServerMs() < 0L || s.tsClientMs() < 0L) {
        continue;
      }
      if (count > 0 && s.tsServerMs() <= prevServer) {
        continue;
      }
      validIndices[count++] = i;
      prevServer = s.tsServerMs();
    }
    return count;
  }

  private void processSample(
      List<ClockSample> samples, int[] validIndices, int validCount, int pos, ScanState state) {
    int origIdx = validIndices[pos];
    ClockSample cur = samples.get(origIdx);
    long rawClient = cur.tsClientMs();
    long dtServer = cur.tsServerMs() - state.prevServer;

    if (rawClient < state.prevRawClient) {
      handleBackwardMove(samples, validIndices, validCount, pos, origIdx, cur, state);
      return;
    }

    long deltaClient = rawClient - state.prevRawClient;
    if (deltaClient <= forwardUpperBound(dtServer)) {
      state.appendSample(origIdx, cur, false);
      return;
    }

    LookaheadVerdict verdict =
        classifyJump(samples, validIndices, validCount, pos, state.prevServer, state.prevRawClient);
    if (verdict == LookaheadVerdict.SWITCH_NEW_BASELINE) {
      splitEpoch(origIdx, cur, BoundaryReason.FORWARD_STEP, state);
    } else {
      state.droppedForwardSpikes++;
    }
  }

  private void handleBackwardMove(
      List<ClockSample> samples,
      int[] validIndices,
      int validCount,
      int pos,
      int origIdx,
      ClockSample cur,
      ScanState state) {
    if (L117DualClockDriftRegressor.isU32Wrap(state.prevRawClient, cur.tsClientMs())) {
      state.appendSample(origIdx, cur, true);
      return;
    }
    LookaheadVerdict verdict =
        classifyJump(samples, validIndices, validCount, pos, state.prevServer, state.prevRawClient);
    if (verdict == LookaheadVerdict.SWITCH_NEW_BASELINE) {
      splitEpoch(origIdx, cur, BoundaryReason.BACKWARD_STEP, state);
    } else {
      state.droppedBackwardSpikes++;
    }
  }

  private static void splitEpoch(
      int origIdx, ClockSample cur, BoundaryReason reason, ScanState state) {
    long prevRaw = state.prevRawClient;
    state.finishCurrentEpoch();
    state.boundaries.add(
        new ClockEpochBoundary(origIdx, cur.tsServerMs(), prevRaw, cur.tsClientMs(), reason));
    state.startEpoch(origIdx, cur);
  }

  private LookaheadVerdict classifyJump(
      List<ClockSample> samples,
      int[] validIndices,
      int validCount,
      int pos,
      long prevServer,
      long prevRawClient) {
    ClockSample cur = samples.get(validIndices[pos]);
    long curServer = cur.tsServerMs();
    long curRawClient = cur.tsClientMs();
    int limit = Math.min(validCount - 1, pos + config.lookaheadCount());
    int oldVotes = 0;
    int newVotes = 0;

    for (int j = pos + 1; j <= limit; j++) {
      ClockSample next = samples.get(validIndices[j]);
      long dtOld = next.tsServerMs() - prevServer;
      long dtNew = next.tsServerMs() - curServer;
      long dOld = signedUnwrappedDelta(prevRawClient, next.tsClientMs());
      long dNew = signedUnwrappedDelta(curRawClient, next.tsClientMs());
      boolean fitsOld = dOld >= 0L && dOld <= forwardUpperBound(dtOld);
      boolean fitsNew = dNew >= 0L && dNew <= forwardUpperBound(dtNew);
      if (fitsOld && !fitsNew) {
        oldVotes++;
      } else if (fitsNew && !fitsOld) {
        newVotes++;
      } else if (fitsOld) {
        if (Math.abs(dOld - dtOld) <= Math.abs(dNew - dtNew)) {
          oldVotes++;
        } else {
          newVotes++;
        }
      }
    }
    if (newVotes > oldVotes) {
      return LookaheadVerdict.SWITCH_NEW_BASELINE;
    }
    return LookaheadVerdict.STAY_OLD_BASELINE;
  }

  private long forwardUpperBound(long dtServerMs) {
    double scaled = config.forwardSlopeUpperBound() * (double) dtServerMs;
    long linearBound;
    if (scaled >= (double) Long.MAX_VALUE) {
      linearBound = Long.MAX_VALUE;
    } else {
      linearBound = (long) Math.ceil(scaled);
    }
    return Math.max(config.minForwardSpikeMs(), linearBound);
  }

  private static long signedUnwrappedDelta(long baseRaw, long targetRaw) {
    if (targetRaw >= baseRaw) {
      return targetRaw - baseRaw;
    }
    if (L117DualClockDriftRegressor.isU32Wrap(baseRaw, targetRaw)) {
      return (targetRaw + U32_WRAP_MOD) - baseRaw;
    }
    return targetRaw - baseRaw;
  }

  private static double maxEpochSlope(AnalysisReport report) {
    double best = 0.0;
    if (report.overall().status() == Status.SPEEDHACK && Double.isFinite(report.overall().slope())) {
      best = report.overall().slope();
    }
    for (AnomalySegment seg : report.anomalySegments()) {
      if (Double.isFinite(seg.maxSlope())) {
        best = Math.max(best, seg.maxSlope());
      }
    }
    return best;
  }

  private static Status resolveStatus(boolean hasSpeedhack, boolean hasNormal) {
    if (hasSpeedhack) {
      return Status.SPEEDHACK;
    }
    if (hasNormal) {
      return Status.NORMAL;
    }
    return Status.INSUFFICIENT_DATA;
  }

  private static double resolveMaxSlope(
      boolean hasSpeedhack, boolean hasNormal, double maxSpeedhackSlope, double maxNormalSlope) {
    if (hasSpeedhack) {
      return maxSpeedhackSlope;
    }
    if (hasNormal) {
      return maxNormalSlope;
    }
    return 0.0;
  }
}
