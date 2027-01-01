// 【模块职责】隔离被拒坐标与 EKF 遥测锚点，并在算术异常后即时重同步锚点与时钟游标。
// 【上游入口与下游输出】供 FairPlayReportBridge.checkPosition 与 samplePositionTelemetry 接线；驱动 ObservationStream 与 MotionFilter，输出不可变决策与重同步结果。
// 【线程模型与不变量】无跨会话共享可变状态；被拒坐标严禁进入 MotionFilter.observe，算术异常后以最后合法坐标重锚并保留 DISCONTINUITY(85) 契约。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整隔离判据或重同步游标逻辑后，须复跑 L057_EkfAnchorIsolationFuzzTest 与 server-source/build.py。

package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.Optional;
import java.util.function.LongConsumer;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.physics.Vec;

/**
 * L057 EKF 锚点隔离与算术异常即时重同步守卫胶囊。
 *
 * <p>确立两项核心不变量：
 * <ol>
 *   <li>仅已授权坐标（{@code signalAllowed == true}）允许进入 {@link MotionFilter#observe}；被拒坐标在首次高危激活时仅允许以
 *       {@code prevAccepted} 预锚，绝不将原始被拒坐标送入 EKF 初始化或更新。
 *   <li>{@code samplePositionTelemetry} 捕获 {@link ArithmeticException} 后，在保留极端运动统计与
 *       {@code DISCONTINUITY(85)} 信号上报的前提下，立即以最后合法坐标重同步 EKF 锚点与时钟游标，消除后续合法步行的粘性误报。
 * </ol>
 */
public final class L057_EkfAnchorIsolationGuard {
  public static final double DEFAULT_POSITION_SCALE = 0.01;
  public static final long DEFAULT_EPOCH_OFFSET_NANOS = 16_666_667L;
  public static final long SILENT_RESYNC_PAUSE_NANOS = 1_900_000_000L;
  public static final int DISCONTINUITY_WEIGHT = 85;
  public static final MotionFilter.Dynamics DEFAULT_DYNAMICS =
      new MotionFilter.Dynamics(32.0, 0.0, 10.0);

  public enum TelemetryAction {
    OBSERVE_ACCEPTED,
    INIT_ANCHOR_ONLY,
    SKIP
  }

  public record TelemetryDecision(TelemetryAction action, Vec scaledPos) {
    public TelemetryDecision {
      Objects.requireNonNull(action, "action");
      if (action == TelemetryAction.SKIP && scaledPos != null) {
        throw new IllegalArgumentException("SKIP decision must not carry scaledPos");
      }
      if (action != TelemetryAction.SKIP && !isFiniteVec(scaledPos)) {
        throw new IllegalArgumentException("Non-SKIP decision requires finite scaledPos");
      }
    }

    public static TelemetryDecision skip() {
      return new TelemetryDecision(TelemetryAction.SKIP, null);
    }
  }

  public enum ResyncStatus {
    RESYNCED,
    REQUIRES_NEW_EPOCH,
    SKIPPED_INVALID_INPUT
  }

  public record ResyncOutcome(
      ResyncStatus status, long epochNanos, boolean reviewFlagged, Signal discontinuitySignal) {
    public ResyncOutcome {
      Objects.requireNonNull(status, "status");
      Objects.requireNonNull(discontinuitySignal, "discontinuitySignal");
    }
  }

  public record StepResult(
      Signal signal,
      TelemetryAction action,
      Optional<MotionFilter.Innovation> innovation,
      boolean arithmeticExceptionHandled,
      boolean epochArchived) {}

  private L057_EkfAnchorIsolationGuard() {}

  /**
   * 不变量 1：决策本帧遥测输入是否允许观测、仅预锚或跳过。
   *
   * <p>当 {@code signalAllowed == false} 时严禁返回 {@link TelemetryAction#OBSERVE_ACCEPTED} 或引用
   * {@code rawPos}；仅在 {@code telemetryActive && !streamInitialized} 且 {@code prevAccepted}
   * 非空且全有限时返回 {@link TelemetryAction#INIT_ANCHOR_ONLY}。
   */
  public static TelemetryDecision decideTelemetryInput(
      boolean signalAllowed,
      boolean telemetryActive,
      boolean streamInitialized,
      Vec rawPos,
      Vec prevAccepted,
      double positionScale) {
    if (!telemetryActive || !Double.isFinite(positionScale) || positionScale <= 0.0) {
      return TelemetryDecision.skip();
    }
    if (signalAllowed) {
      Vec scaledRaw = tryScale(rawPos, positionScale);
      if (scaledRaw == null) {
        return TelemetryDecision.skip();
      }
      return new TelemetryDecision(TelemetryAction.OBSERVE_ACCEPTED, scaledRaw);
    }
    if (streamInitialized) {
      return TelemetryDecision.skip();
    }
    Vec scaledAnchor = tryScale(prevAccepted, positionScale);
    if (scaledAnchor == null) {
      return TelemetryDecision.skip();
    }
    return new TelemetryDecision(TelemetryAction.INIT_ANCHOR_ONLY, scaledAnchor);
  }

  /**
   * 不变量 2：捕获 {@link ArithmeticException} 后立即以最后合法缩放坐标重同步 EKF 锚点与时钟游标。
   *
   * <p>若 {@code stream.monitor().observations() >= SequentialMonitor.HORIZON}，不直接调用
   * {@link ObservationStream#recordExtremeMotionTail()}，而是返回 {@link ResyncStatus#REQUIRES_NEW_EPOCH}
   * 指示调用方先归档并重建新 epoch，避免突破 {@code HORIZON} 抛出 {@link IllegalStateException}。
   */
  public static ResyncOutcome resyncAnchorAfterArithmeticException(
      ObservationStream stream,
      Vec lastAcceptedScaledPos,
      long eventNanos,
      LongConsumer resetClockCursor) {
    long safeEpochNanos = Math.max(0L, eventNanos);
    Signal anomaly = discontinuitySignal(1L);
    if (stream == null || !isFiniteVec(lastAcceptedScaledPos)) {
      return new ResyncOutcome(ResyncStatus.SKIPPED_INVALID_INPUT, safeEpochNanos, false, anomaly);
    }
    SequentialMonitor monitor = stream.monitor();
    if (monitor.observations() >= SequentialMonitor.HORIZON) {
      return new ResyncOutcome(
          ResyncStatus.REQUIRES_NEW_EPOCH, safeEpochNanos, monitor.review(), anomaly);
    }
    stream.recordExtremeMotionTail();
    stream.resetMotionEpoch(lastAcceptedScaledPos, Vec.ZERO, safeEpochNanos);
    if (resetClockCursor != null) {
      resetClockCursor.accept(safeEpochNanos);
    }
    return new ResyncOutcome(ResyncStatus.RESYNCED, safeEpochNanos, monitor.review(), anomaly);
  }

  public static Signal discontinuitySignal(long anomalyCount) {
    double observed = Math.max(1L, anomalyCount);
    return new Signal(Signal.Kind.DISCONTINUITY, DISCONTINUITY_WEIGHT, observed, 0.0, false);
  }

  public static boolean isFiniteVec(Vec pos) {
    return pos != null
        && Double.isFinite(pos.x())
        && Double.isFinite(pos.y())
        && Double.isFinite(pos.z());
  }

  public static Vec tryFiniteVec(double x, double y, double z) {
    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
      return null;
    }
    return new Vec(x, y, z);
  }

  public static Vec tryScale(Vec pos, double scale) {
    if (!isFiniteVec(pos) || !Double.isFinite(scale) || scale <= 0.0) {
      return null;
    }
    double sx = pos.x() * scale;
    double sy = pos.y() * scale;
    double sz = pos.z() * scale;
    return tryFiniteVec(sx, sy, sz);
  }

  /** 构建与 {@code FairPlayReportBridge.defaultCalibration()} 分布一致的冻结校准表。 */
  public static SplitCalibration defaultCalibration() {
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("default");
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
      trainer.add(
          new SplitCalibration.Reading(
              calibratedMotion(i), calibratedInterval(i), u * 5000.0, u * 1000.0));
    }
    return trainer.freeze();
  }

  private static double calibratedMotion(int index) {
    int lowIndex = SplitCalibration.TAIL_RANK - 1;
    int highIndex = SplitCalibration.SIZE - SplitCalibration.TAIL_RANK;
    if (index <= lowIndex) {
      return 0.0;
    }
    return ((index - lowIndex) / (double) (highIndex - lowIndex)) * 10.0;
  }

  private static double calibratedInterval(int index) {
    int lowIndex = SplitCalibration.TAIL_RANK - 1;
    int highIndex = SplitCalibration.SIZE - SplitCalibration.TAIL_RANK;
    if (index < lowIndex) {
      return 0.001 + (index / (double) lowIndex) * 0.015;
    }
    if (index <= highIndex) {
      return 0.016 + ((index - lowIndex) / (double) (highIndex - lowIndex)) * (2.0 - 0.016);
    }
    return 2.0 + ((index - highIndex) / (double) (SplitCalibration.SIZE - 1 - highIndex)) * 0.5;
  }

  /**
   * 单会话隔离遥测状态机辅助类，供回归/模糊测试及次日主干接线演练复用，不持有跨会话共享状态。
   */
  public static final class GuardedTelemetrySession {
    private final SplitCalibration calibration;
    private final MotionFilter.Dynamics dynamics;
    private final double positionScale;
    private ObservationStream stream;
    private long telemetrySeq;
    private long lastEventNanos;
    private long lastReceiptNanos;
    private long anomalyCount;
    private long archivedEpochs;
    private boolean highRisk;
    private Vec lastAcceptedScaledPos;

    public GuardedTelemetrySession(
        SplitCalibration calibration, MotionFilter.Dynamics dynamics, double positionScale) {
      this.calibration = Objects.requireNonNull(calibration, "calibration");
      this.dynamics = Objects.requireNonNull(dynamics, "dynamics");
      if (!Double.isFinite(positionScale) || positionScale <= 0.0) {
        throw new IllegalArgumentException("positionScale must be finite and positive");
      }
      this.positionScale = positionScale;
    }

    public static GuardedTelemetrySession withDefaults() {
      return new GuardedTelemetrySession(
          defaultCalibration(), DEFAULT_DYNAMICS, DEFAULT_POSITION_SCALE);
    }

    public StepResult processPosition(
        boolean signalAllowed,
        boolean telemetrySamplingEnabled,
        Vec rawPos,
        Vec prevAccepted,
        long serverMs) {
      if (!signalAllowed) {
        highRisk = true;
      }
      boolean telemetryActive = telemetrySamplingEnabled || highRisk;
      TelemetryDecision decision =
          decideTelemetryInput(
              signalAllowed, telemetryActive, stream != null, rawPos, prevAccepted, positionScale);
      if (decision.action() == TelemetryAction.SKIP) {
        return new StepResult(Signal.OK, TelemetryAction.SKIP, Optional.empty(), false, false);
      }
      long nowNanos = Math.max(1L, serverMs) * 1_000_000L;
      if (decision.action() == TelemetryAction.INIT_ANCHOR_ONLY) {
        startNewEpoch(decision.scaledPos(), nowNanos);
        lastAcceptedScaledPos = decision.scaledPos();
        return new StepResult(
            Signal.OK, TelemetryAction.INIT_ANCHOR_ONLY, Optional.empty(), false, false);
      }
      Vec fallbackAnchor = resolveFallbackAnchor(prevAccepted, decision.scaledPos());
      return observeAcceptedScaled(decision.scaledPos(), fallbackAnchor, nowNanos);
    }

    /** 直接向活跃流提交缩放后帧，供单测验证不变量 2 的 ArithmeticException 即时重同步闭环。 */
    public StepResult observeAcceptedScaled(
        Vec scaledPos, Vec fallbackAnchorScaledPos, long nowNanos) {
      long safeNowNanos = Math.max(1_000_000L, nowNanos);
      boolean archived = false;
      if (stream == null) {
        startNewEpoch(scaledPos, safeNowNanos);
      } else if (stream.monitor().observations() >= SequentialMonitor.HORIZON) {
        archived = archiveAndRestart(scaledPos, safeNowNanos);
      } else if (lastEventNanos <= 0L
          || (safeNowNanos - lastEventNanos) > SILENT_RESYNC_PAUSE_NANOS) {
        resyncSilentPause(scaledPos, safeNowNanos);
        lastAcceptedScaledPos = scaledPos;
        return new StepResult(
            Signal.OK, TelemetryAction.OBSERVE_ACCEPTED, Optional.empty(), false, false);
      }
      return submitMotionFrame(scaledPos, fallbackAnchorScaledPos, safeNowNanos, archived);
    }

    private StepResult submitMotionFrame(
        Vec scaledPos, Vec fallbackAnchorScaledPos, long safeNowNanos, boolean archived) {
      long eventNanos = Math.max(lastEventNanos + DEFAULT_EPOCH_OFFSET_NANOS, safeNowNanos);
      long receiptNanos = Math.max(lastReceiptNanos, eventNanos);
      long seq = ++telemetrySeq;
      MotionFilter.Frame frame =
          new MotionFilter.Frame(seq, eventNanos, receiptNanos, 20.0, scaledPos, Vec.ZERO);
      try {
        Optional<MotionFilter.Innovation> innovation = stream.observeMotionOnly(frame);
        lastEventNanos = eventNanos;
        lastReceiptNanos = receiptNanos;
        lastAcceptedScaledPos = scaledPos;
        return new StepResult(
            Signal.OK, TelemetryAction.OBSERVE_ACCEPTED, innovation, false, archived);
      } catch (ArithmeticException ex) {
        return handleArithmeticException(fallbackAnchorScaledPos, eventNanos, archived);
      }
    }

    private StepResult handleArithmeticException(
        Vec fallbackAnchorScaledPos, long eventNanos, boolean archived) {
      anomalyCount++;
      highRisk = true;
      Vec safeAnchor = isFiniteVec(fallbackAnchorScaledPos) ? fallbackAnchorScaledPos : Vec.ZERO;
      ResyncOutcome outcome =
          resyncAnchorAfterArithmeticException(stream, safeAnchor, eventNanos, this::resetCursor);
      boolean epochArchived = archived;
      if (outcome.status() == ResyncStatus.REQUIRES_NEW_EPOCH) {
        epochArchived = true;
        archivedEpochs++;
        long epochNanos = Math.max(0L, outcome.epochNanos() - DEFAULT_EPOCH_OFFSET_NANOS);
        stream = new ObservationStream(calibration, dynamics, safeAnchor, Vec.ZERO, epochNanos);
        resyncAnchorAfterArithmeticException(
            stream, safeAnchor, outcome.epochNanos(), this::resetCursor);
      }
      lastAcceptedScaledPos = safeAnchor;
      Signal anomaly = discontinuitySignal(anomalyCount);
      return new StepResult(
          anomaly, TelemetryAction.OBSERVE_ACCEPTED, Optional.empty(), true, epochArchived);
    }

    private Vec resolveFallbackAnchor(Vec prevAccepted, Vec currentScaled) {
      Vec scaledPrev = tryScale(prevAccepted, positionScale);
      if (scaledPrev != null) {
        return scaledPrev;
      }
      if (isFiniteVec(lastAcceptedScaledPos)) {
        return lastAcceptedScaledPos;
      }
      return currentScaled;
    }

    private void startNewEpoch(Vec scaledAnchor, long nowNanos) {
      long epochNanos = Math.max(0L, nowNanos - DEFAULT_EPOCH_OFFSET_NANOS);
      stream = new ObservationStream(calibration, dynamics, scaledAnchor, Vec.ZERO, epochNanos);
      resetCursor(epochNanos);
    }

    private boolean archiveAndRestart(Vec scaledAnchor, long nowNanos) {
      if (stream.monitor().review()) {
        highRisk = true;
      }
      archivedEpochs++;
      startNewEpoch(scaledAnchor, nowNanos);
      return true;
    }

    private void resyncSilentPause(Vec scaledAnchor, long nowNanos) {
      long epochNanos = Math.max(0L, nowNanos - DEFAULT_EPOCH_OFFSET_NANOS);
      stream.resetMotionEpoch(scaledAnchor, Vec.ZERO, epochNanos);
      resetCursor(epochNanos);
    }

    private void resetCursor(long epochNanos) {
      telemetrySeq = 0L;
      lastEventNanos = epochNanos;
      lastReceiptNanos = epochNanos;
    }

    public ObservationStream stream() {
      return stream;
    }

    public long telemetrySeq() {
      return telemetrySeq;
    }

    public long lastEventNanos() {
      return lastEventNanos;
    }

    public long lastReceiptNanos() {
      return lastReceiptNanos;
    }

    public long anomalyCount() {
      return anomalyCount;
    }

    public long archivedEpochs() {
      return archivedEpochs;
    }

    public boolean highRisk() {
      return highRisk;
    }

    public Vec lastAcceptedScaledPos() {
      return lastAcceptedScaledPos;
    }
  }
}
