// 【模块职责】执行断层感知 epoch 切分、受控真实时间步长计算与三维（含垂直 Y 轴）单帧瞬移取证校验。
// 【上游入口与下游输出】离线安全取证或回归测试调用 verify()；输出不可变 VerificationReport、断层边界与 TELEPORT_DISCONTINUITY 异常片段。
// 【线程模型与不变量】完全无状态、只读、确定性纯函数；超过 maxGapMs 的断层平滑切分新 epoch 绝不抛异常，且不修改输入集合。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整断层阈值、时间步长或垂直上限后须运行 L117EpochTeleportVerifierTest 全量回归。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.forensics.L117TrajectorySanitizer_PR1502.IndexedSample;
import org.jfzr.forensics.L117TrajectorySanitizer_PR1502.SanitizedTrajectory;

/**
 * 断层感知与三维瞬移离线取证校验器（纯只读、无状态、确定性）。
 *
 * <p>参照 {@link L117TrajectorySanitizer#DEFAULT_EPOCH_GAP_MS} 与
 * {@link L117SequentialSpeedDetector#DEFAULT_MAX_GAP_MS} 语义：
 * 对 {@code dtServerMs > maxGapMs} 的长断层切分独立 epoch 并记录断层边界；
 * 在同一 epoch 内部使用限定在 {@code [minStepDtSec, maxGapMs]} 的受控真实步长，
 * 并同时校验水平、垂直与三维欧氏位移倍率，消除长卡顿误报并补齐 Y 轴垂直瞬移盲区。
 */
public final class L117EpochTeleportVerifier {
  public static final long DEFAULT_MAX_GAP_MS = 2_000L;
  public static final double DEFAULT_MIN_STEP_DT_SEC = 0.05;
  public static final double DEFAULT_MIN_CLIENT_DT_SEC = 0.015;
  public static final double DEFAULT_CLIENT_DT_LEAD_TOLERANCE_SEC = 0.5;
  public static final double DEFAULT_VERTICAL_SPEED_MULTIPLIER = 1.0;
  private static final double MAX_REPORTED_RATIO = 1_000.0;

  public record VerifierConfig(
      long maxGapMs,
      double minStepDtSec,
      double minClientDtSec,
      double clientDtLeadToleranceSec,
      double verticalSpeedMultiplier) {

    public VerifierConfig {
      if (maxGapMs <= 0L) {
        throw new IllegalArgumentException("maxGapMs 必须为正数: " + maxGapMs);
      }
      double maxStepSec = maxGapMs * 0.001;
      requirePositiveFinite(minStepDtSec, "minStepDtSec");
      requirePositiveFinite(minClientDtSec, "minClientDtSec");
      requireNonNegativeFinite(clientDtLeadToleranceSec, "clientDtLeadToleranceSec");
      requirePositiveFinite(verticalSpeedMultiplier, "verticalSpeedMultiplier");
      if (minStepDtSec > maxStepSec) {
        throw new IllegalArgumentException("minStepDtSec 不能大于 maxGapMs 对应秒数: " + minStepDtSec);
      }
      if (minClientDtSec > maxStepSec) {
        throw new IllegalArgumentException("minClientDtSec 不能大于 maxGapMs 对应秒数: " + minClientDtSec);
      }
    }

    public static VerifierConfig defaults() {
      return new VerifierConfig(
          DEFAULT_MAX_GAP_MS,
          DEFAULT_MIN_STEP_DT_SEC,
          DEFAULT_MIN_CLIENT_DT_SEC,
          DEFAULT_CLIENT_DT_LEAD_TOLERANCE_SEC,
          DEFAULT_VERTICAL_SPEED_MULTIPLIER);
    }

    private static void requirePositiveFinite(double value, String name) {
      if (!Double.isFinite(value) || value <= 0.0) {
        throw new IllegalArgumentException(name + " 必须为正有限数: " + value);
      }
    }

    private static void requireNonNegativeFinite(double value, String name) {
      if (!Double.isFinite(value) || value < 0.0) {
        throw new IllegalArgumentException(name + " 必须为非负有限数: " + value);
      }
    }
  }

  public record EpochBoundary(
      int epochIndex,
      long gapStartServerMs,
      long gapEndServerMs,
      long gapDurationMs,
      int startSampleIndex,
      int endSampleIndex) {

    public EpochBoundary {
      if (epochIndex <= 0) {
        throw new IllegalArgumentException("epochIndex 必须为正整数: " + epochIndex);
      }
      if (gapStartServerMs < 0L || gapEndServerMs < gapStartServerMs || gapDurationMs <= 0L) {
        throw new IllegalArgumentException("断层边界时间戳非法");
      }
      if (startSampleIndex < 0 || endSampleIndex < 0) {
        throw new IllegalArgumentException("断层边界样本索引不可为负");
      }
    }
  }

  public record TeleportDetail(
      int epochIndex,
      int startSampleIndex,
      int endSampleIndex,
      long startServerMs,
      long endServerMs,
      double effectiveDtSec,
      double planarDistance,
      double verticalDistance,
      double distance3d,
      double ratio3d,
      double effectiveRatio) {}

  public record VerificationReport(
      int totalSamples,
      int validSamples,
      int droppedSamples,
      int epochCount,
      List<EpochBoundary> epochBoundaries,
      List<AnomalySegment> anomalies,
      List<TeleportDetail> details) {

    public VerificationReport {
      if (totalSamples < 0 || validSamples < 0 || droppedSamples < 0 || epochCount < 0) {
        throw new IllegalArgumentException("报告计数不可为负");
      }
      epochBoundaries = List.copyOf(Objects.requireNonNull(epochBoundaries, "epochBoundaries 不可为空"));
      anomalies = List.copyOf(Objects.requireNonNull(anomalies, "anomalies 不可为空"));
      details = List.copyOf(Objects.requireNonNull(details, "details 不可为空"));
    }

    public boolean hasTeleport() {
      return !anomalies.isEmpty();
    }

    public int teleportCount() {
      return anomalies.size();
    }
  }

  private record StepMetrics(
      double effectiveDtSec,
      double planarDist,
      double verticalDist,
      double dist3d,
      double effectiveDist,
      double ratio3d,
      double effectiveRatio) {}

  private L117EpochTeleportVerifier() {}

  public static VerificationReport verify(List<L117TrajectorySample_PR1502> samples) {
    return verify(samples, L117ForensicConfig.defaults(), VerifierConfig.defaults());
  }

  public static VerificationReport verify(
      List<L117TrajectorySample_PR1502> samples, L117ForensicConfig forensicConfig) {
    return verify(samples, forensicConfig, VerifierConfig.defaults());
  }

  public static VerificationReport verify(
      List<L117TrajectorySample_PR1502> samples,
      L117ForensicConfig forensicConfig,
      VerifierConfig verifierConfig) {
    Objects.requireNonNull(samples, "samples 不可为空");
    Objects.requireNonNull(forensicConfig, "forensicConfig 不可为空");
    Objects.requireNonNull(verifierConfig, "verifierConfig 不可为空");
    if (samples.isEmpty()) {
      return new VerificationReport(0, 0, 0, 0, List.of(), List.of(), List.of());
    }
    SanitizedTrajectory trajectory = L117TrajectorySanitizer_PR1502.sanitize(samples, forensicConfig);
    return verifySanitized(trajectory, forensicConfig, verifierConfig);
  }

  static VerificationReport verifySanitized(
      SanitizedTrajectory trajectory,
      L117ForensicConfig forensicConfig,
      VerifierConfig verifierConfig) {
    Objects.requireNonNull(trajectory, "trajectory 不可为空");
    Objects.requireNonNull(forensicConfig, "forensicConfig 不可为空");
    Objects.requireNonNull(verifierConfig, "verifierConfig 不可为空");
    List<IndexedSample> samples = trajectory.samples();
    if (samples.isEmpty()) {
      return new VerificationReport(
          trajectory.totalSamples(), 0, trajectory.droppedSamples(), 0, List.of(), List.of(), List.of());
    }
    return scanEpochs(trajectory, forensicConfig, verifierConfig);
  }

  private static VerificationReport scanEpochs(
      SanitizedTrajectory trajectory,
      L117ForensicConfig forensicConfig,
      VerifierConfig verifierConfig) {
    List<IndexedSample> samples = trajectory.samples();
    boolean[] reboundEdge = trajectory.reboundEdge();
    double[] clientMs = trajectory.unwrappedClientMs();
    List<EpochBoundary> boundaries = new ArrayList<>();
    List<AnomalySegment> anomalies = new ArrayList<>();
    List<TeleportDetail> details = new ArrayList<>();
    int epochIndex = 0;

    for (int i = 1; i < samples.size(); i++) {
      IndexedSample prevItem = samples.get(i - 1);
      IndexedSample currItem = samples.get(i);
      long dtServerMs = currItem.sample().tsServerMs() - prevItem.sample().tsServerMs();
      if (dtServerMs > verifierConfig.maxGapMs()) {
        epochIndex++;
        boundaries.add(
            new EpochBoundary(
                epochIndex,
                prevItem.sample().tsServerMs(),
                currItem.sample().tsServerMs(),
                dtServerMs,
                prevItem.originalIndex(),
                currItem.originalIndex()));
        continue;
      }
      if (reboundEdge[i]) {
        continue;
      }
      evaluateStep(
          epochIndex, prevItem, currItem, dtServerMs, clientMs[i - 1], clientMs[i],
          forensicConfig, verifierConfig, anomalies, details);
    }

    return new VerificationReport(
        trajectory.totalSamples(),
        samples.size(),
        trajectory.droppedSamples(),
        epochIndex + 1,
        boundaries,
        anomalies,
        details);
  }

  private static void evaluateStep(
      int epochIndex,
      IndexedSample prevItem,
      IndexedSample currItem,
      long dtServerMs,
      double prevClientMs,
      double currClientMs,
      L117ForensicConfig forensicConfig,
      VerifierConfig verifierConfig,
      List<AnomalySegment> anomalies,
      List<TeleportDetail> details) {
    StepMetrics metrics =
        computeStepMetrics(
            prevItem.sample(), currItem.sample(), dtServerMs, prevClientMs, currClientMs,
            forensicConfig, verifierConfig);
    if (metrics.effectiveDist() < forensicConfig.minTeleportDistance()) {
      return;
    }
    if (metrics.effectiveRatio() <= forensicConfig.teleportMultiplier()) {
      return;
    }
    anomalies.add(buildTeleportSegment(prevItem, currItem, metrics.effectiveRatio()));
    details.add(
        new TeleportDetail(
            epochIndex,
            prevItem.originalIndex(),
            currItem.originalIndex(),
            prevItem.sample().tsServerMs(),
            currItem.sample().tsServerMs(),
            metrics.effectiveDtSec(),
            metrics.planarDist(),
            metrics.verticalDist(),
            metrics.dist3d(),
            metrics.ratio3d(),
            metrics.effectiveRatio()));
  }

  private static StepMetrics computeStepMetrics(
      L117TrajectorySample_PR1502 prev,
      L117TrajectorySample_PR1502 curr,
      long dtServerMs,
      double prevClientMs,
      double currClientMs,
      L117ForensicConfig forensicConfig,
      VerifierConfig verifierConfig) {
    double effectiveDt = computeEffectiveDtSec(dtServerMs, prevClientMs, currClientMs, verifierConfig);
    double planarDist = prev.planarDistanceTo(curr);
    double verticalDist = Math.abs(curr.y() - prev.y());
    double dist3d = Math.hypot(planarDist, verticalDist);
    double normalizedVertical = verticalDist / verifierConfig.verticalSpeedMultiplier();
    double effectiveDist = Math.hypot(planarDist, normalizedVertical);
    double skillCap = resolveSkillCap(prev, curr, forensicConfig);
    double ratio3d = computeRatio(dist3d, skillCap, effectiveDt);
    double effectiveRatio = computeRatio(effectiveDist, skillCap, effectiveDt);
    return new StepMetrics(
        effectiveDt, planarDist, verticalDist, dist3d, effectiveDist, ratio3d, effectiveRatio);
  }

  private static double computeEffectiveDtSec(
      long dtServerMs, double prevClientMs, double currClientMs, VerifierConfig verifierConfig) {
    double maxStepSec = verifierConfig.maxGapMs() * 0.001;
    double dtServerSec = Math.max(0.0, dtServerMs * 0.001);
    double dtClientSec = Math.max(0.0, (currClientMs - prevClientMs) * 0.001);
    double candidateSec;
    if (dtClientSec >= verifierConfig.minClientDtSec()) {
      double clientLeadCeiling =
          Math.max(dtServerSec + verifierConfig.clientDtLeadToleranceSec(), verifierConfig.minStepDtSec());
      candidateSec = Math.min(dtClientSec, clientLeadCeiling);
    } else {
      candidateSec = dtServerSec;
    }
    return Math.max(verifierConfig.minStepDtSec(), Math.min(candidateSec, maxStepSec));
  }

  private static double resolveSkillCap(
      L117TrajectorySample_PR1502 prev,
      L117TrajectorySample_PR1502 curr,
      L117ForensicConfig forensicConfig) {
    double baseCap = Math.max(prev.moveSpeedCap(), curr.moveSpeedCap());
    boolean isDash = prev.dashSkillId() != 0 || curr.dashSkillId() != 0;
    return isDash ? baseCap * forensicConfig.dashSpeedMultiplier() : baseCap;
  }

  private static double computeRatio(double distance, double skillCap, double effectiveDt) {
    if (distance <= 0.0) {
      return 0.0;
    }
    if (skillCap <= 0.0) {
      return Double.MAX_VALUE / 4.0;
    }
    return distance / (skillCap * effectiveDt);
  }

  private static AnomalySegment buildTeleportSegment(
      IndexedSample first, IndexedSample second, double ratio) {
    double clampedRatio = Math.min(ratio, MAX_REPORTED_RATIO);
    int startIdx = Math.min(first.originalIndex(), second.originalIndex());
    int endIdx = Math.max(first.originalIndex(), second.originalIndex());
    return new AnomalySegment(
        AnomalyType.TELEPORT_DISCONTINUITY,
        first.sample().tsServerMs(),
        second.sample().tsServerMs(),
        startIdx,
        endIdx,
        clampedRatio,
        clampedRatio,
        clampedRatio,
        0.0,
        clampedRatio,
        List.of(first.originalIndex(), second.originalIndex()));
  }
}
