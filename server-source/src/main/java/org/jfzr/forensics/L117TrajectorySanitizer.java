// 【模块职责】对八元组轨迹输入执行只读副本清洗、时间戳排序/去重、32 位客户端毫秒回绕展开与 epoch 断层切分。
// 【上游入口与下游输出】接收原始 L117TrajectorySample 序列，输出深度不可变的 SanitizedTrajectory 供下游回归器与检测器消费。
// 【线程模型与不变量】无状态纯函数工具类线程安全；不修改调用方集合；输出按 tsServerMs 严格递增，2000ms 断层平滑分 epoch 不抛异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持与 MovementConsistencyValidator.isU32Wrap 一致的回绕语义；改动后运行 L117KinematicOutlierAnalyzerTest。
package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Stateless read-only trajectory sanitizer for offline L117 kinematic forensics.
 *
 * <p>Produces an immutable, deterministic sequence with deduplicated server timestamps, unwrapped
 * 64-bit client timestamps (matching {@code MovementConsistencyValidator.isU32Wrap}), and explicit
 * epoch boundaries when server gaps exceed {@link #DEFAULT_EPOCH_GAP_MS}.
 */
public final class L117TrajectorySanitizer {
  public static final long DEFAULT_EPOCH_GAP_MS = 2_000L;
  public static final long U32_WRAP_MOD = 1L << 32;
  public static final long U32_WRAP_MARGIN_MS = 60_000L;

  private L117TrajectorySanitizer() {}

  /** Strategy for handling out-of-order {@code tsServerMs} frames. */
  public enum OrderPolicy {
    /** Stable-sort by {@code tsServerMs} ascending, then drop duplicate {@code tsServerMs} frames. */
    STABLE_SORT,
    /** Keep arrival order; drop strictly out-of-order ({@code <}) and duplicate ({@code ==}) frames. */
    DROP_OUT_OF_ORDER
  }

  /** Single sanitized trajectory frame with derived deltas, unwrapped client time, and epoch flags. */
  public record SanitizedFrame(
      L117TrajectorySample sample,
      long unwrappedClientMs,
      long dtServerMs,
      long dtClientMs,
      int epochIndex,
      boolean epochBoundary,
      boolean clientWrapped,
      boolean clientRollback) {
    public SanitizedFrame {
      Objects.requireNonNull(sample, "sample must not be null");
      if (dtServerMs < 0L) {
        throw new IllegalArgumentException("dtServerMs must be non-negative: " + dtServerMs);
      }
      if (epochIndex < 0) {
        throw new IllegalArgumentException("epochIndex must be non-negative: " + epochIndex);
      }
    }
  }

  /** Contiguous epoch of frames separated from adjacent epochs by server gaps exceeding the threshold. */
  public record TrajectoryEpoch(int epochIndex, List<SanitizedFrame> frames) {
    public TrajectoryEpoch {
      if (epochIndex < 0) {
        throw new IllegalArgumentException("epochIndex must be non-negative: " + epochIndex);
      }
      Objects.requireNonNull(frames, "frames must not be null");
      frames = List.copyOf(frames);
    }

    public int intervalCount() {
      return Math.max(0, frames.size() - 1);
    }
  }

  /** Immutable sanitized trajectory report consumed by downstream forensics analyzers. */
  public record SanitizedTrajectory(
      List<SanitizedFrame> frames,
      List<TrajectoryEpoch> epochs,
      int droppedDuplicateCount,
      int droppedOutOfOrderCount,
      int u32WrapCount,
      int clientRollbackCount,
      int epochGapCount,
      boolean allZeroPingRtt) {

    private static final SanitizedTrajectory EMPTY =
        new SanitizedTrajectory(List.of(), List.of(), 0, 0, 0, 0, 0, true);

    public SanitizedTrajectory {
      Objects.requireNonNull(frames, "frames must not be null");
      Objects.requireNonNull(epochs, "epochs must not be null");
      frames = List.copyOf(frames);
      epochs = List.copyOf(epochs);
    }

    public static SanitizedTrajectory empty() {
      return EMPTY;
    }

    public boolean isEmpty() {
      return frames.isEmpty();
    }

    /** Number of intra-epoch frame-to-frame intervals available for kinematic analysis. */
    public int intervalCount() {
      int total = 0;
      for (TrajectoryEpoch epoch : epochs) {
        total += epoch.intervalCount();
      }
      return total;
    }

    /** Returns {@code true} iff at least one epoch has two or more frames. */
    public boolean hasAnalysisIntervals() {
      return intervalCount() > 0;
    }
  }

  private record OrderedSamples(
      List<L117TrajectorySample> retained, int droppedDuplicates, int droppedOutOfOrder) {}

  /**
   * Matches {@code MovementConsistencyValidator.isU32Wrap} semantics for unsigned 32-bit client
   * millisecond counter rollover.
   */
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

  public static SanitizedTrajectory sanitize(List<L117TrajectorySample> rawSamples) {
    return sanitize(rawSamples, OrderPolicy.STABLE_SORT, DEFAULT_EPOCH_GAP_MS);
  }

  public static SanitizedTrajectory sanitize(
      List<L117TrajectorySample> rawSamples, OrderPolicy orderPolicy, long epochGapMs) {
    Objects.requireNonNull(orderPolicy, "orderPolicy must not be null");
    if (epochGapMs <= 0L) {
      throw new IllegalArgumentException("epochGapMs must be > 0: " + epochGapMs);
    }
    if (rawSamples == null || rawSamples.isEmpty()) {
      return SanitizedTrajectory.empty();
    }

    List<L117TrajectorySample> defensiveCopy = copyAndValidate(rawSamples);
    OrderedSamples ordered = orderAndDeduplicate(defensiveCopy, orderPolicy);
    return buildTrajectory(ordered, epochGapMs);
  }

  private static List<L117TrajectorySample> copyAndValidate(List<L117TrajectorySample> rawSamples) {
    List<L117TrajectorySample> copy = new ArrayList<>(rawSamples.size());
    for (int i = 0; i < rawSamples.size(); i++) {
      L117TrajectorySample sample = rawSamples.get(i);
      if (sample == null) {
        throw new IllegalArgumentException("rawSamples contains null element at index " + i);
      }
      copy.add(sample);
    }
    return copy;
  }

  private static OrderedSamples orderAndDeduplicate(
      List<L117TrajectorySample> samples, OrderPolicy policy) {
    if (policy == OrderPolicy.STABLE_SORT) {
      samples.sort(Comparator.comparingLong(L117TrajectorySample::tsServerMs));
    }

    List<L117TrajectorySample> retained = new ArrayList<>(samples.size());
    int droppedDuplicates = 0;
    int droppedOutOfOrder = 0;
    long lastServerMs = Long.MIN_VALUE;

    for (L117TrajectorySample sample : samples) {
      long serverMs = sample.tsServerMs();
      if (serverMs < lastServerMs) {
        droppedOutOfOrder++;
        continue;
      }
      if (serverMs == lastServerMs) {
        droppedDuplicates++;
        continue;
      }
      retained.add(sample);
      lastServerMs = serverMs;
    }
    return new OrderedSamples(retained, droppedDuplicates, droppedOutOfOrder);
  }

  private record ClientStep(
      long wrapOffset, long unwrappedClientMs, long dtClientMs, boolean wrapped, boolean rollback) {}

  private static ClientStep advanceClientClock(
      long rawClientMs, long prevRawClientMs, long prevUnwrappedClientMs, long wrapOffset) {
    if (prevRawClientMs < 0L) {
      return new ClientStep(0L, rawClientMs, 0L, false, false);
    }
    boolean wrapped = false;
    boolean rollback = false;
    long nextOffset = wrapOffset;
    if (rawClientMs < prevRawClientMs) {
      if (isU32Wrap(prevRawClientMs, rawClientMs)) {
        nextOffset += U32_WRAP_MOD;
        wrapped = true;
      } else {
        rollback = true;
      }
    }
    long unwrapped = rawClientMs + nextOffset;
    return new ClientStep(nextOffset, unwrapped, unwrapped - prevUnwrappedClientMs, wrapped, rollback);
  }

  private static SanitizedTrajectory buildTrajectory(OrderedSamples ordered, long epochGapMs) {
    List<L117TrajectorySample> samples = ordered.retained();
    List<SanitizedFrame> allFrames = new ArrayList<>(samples.size());
    List<TrajectoryEpoch> epochs = new ArrayList<>();
    List<SanitizedFrame> currentEpochFrames = new ArrayList<>();

    long wrapOffset = 0L;
    long prevServerMs = -1L;
    long prevRawClientMs = -1L;
    long prevUnwrappedClientMs = -1L;
    int epochIndex = 0;
    int u32WrapCount = 0;
    int clientRollbackCount = 0;
    int epochGapCount = 0;
    boolean allZeroPingRtt = true;

    for (int i = 0; i < samples.size(); i++) {
      L117TrajectorySample sample = samples.get(i);
      allZeroPingRtt = allZeroPingRtt && sample.pingRttMs() == 0.0;
      long dtServerMs = i == 0 ? 0L : sample.tsServerMs() - prevServerMs;
      boolean epochBoundary = i > 0 && dtServerMs > epochGapMs;
      if (epochBoundary) {
        epochs.add(new TrajectoryEpoch(epochIndex, currentEpochFrames));
        currentEpochFrames = new ArrayList<>();
        epochIndex++;
        epochGapCount++;
      }

      ClientStep client =
          advanceClientClock(sample.tsClientMs(), prevRawClientMs, prevUnwrappedClientMs, wrapOffset);
      wrapOffset = client.wrapOffset();
      u32WrapCount += client.wrapped() ? 1 : 0;
      clientRollbackCount += client.rollback() ? 1 : 0;

      SanitizedFrame frame =
          new SanitizedFrame(
              sample,
              client.unwrappedClientMs(),
              dtServerMs,
              client.dtClientMs(),
              epochIndex,
              epochBoundary,
              client.wrapped(),
              client.rollback());
      allFrames.add(frame);
      currentEpochFrames.add(frame);
      prevServerMs = sample.tsServerMs();
      prevRawClientMs = sample.tsClientMs();
      prevUnwrappedClientMs = client.unwrappedClientMs();
    }

    epochs.add(new TrajectoryEpoch(epochIndex, currentEpochFrames));
    return new SanitizedTrajectory(
        allFrames,
        epochs,
        ordered.droppedDuplicates(),
        ordered.droppedOutOfOrder(),
        u32WrapCount,
        clientRollbackCount,
        epochGapCount,
        allZeroPingRtt);
  }
}
