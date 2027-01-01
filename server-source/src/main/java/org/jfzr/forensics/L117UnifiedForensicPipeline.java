// 【模块职责】统一只读运动学取证编排门面，双契约适配八元组样本并串联时钟漂移、序贯变速与分层穿障检测器。
// 【上游入口与下游输出】L120EvidenceBundleModels 或离线审计调用 analyze()，输出按时间确定性排序的 L117ForensicReport。
// 【线程模型与不变量】完全无状态、纯只读、无共享可变字段；不修改调用方集合，不触碰在线会话或数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增或调整子检测器编排后须运行 L117UnifiedForensicPipelineTest 复核全部验收门槛。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.jfzr.forensics.L117DualClockDriftRegressor.AnalysisReport;
import org.jfzr.forensics.L117DualClockDriftRegressor.ClockSample;
import org.jfzr.forensics.L117DualClockDriftRegressor.RegressionResult;
import org.jfzr.forensics.L117DualClockDriftRegressor.Status;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.forensics.L117ObstaclePenetrationVerifier.VerificationResult;
import org.jfzr.forensics.L117SequentialSpeedDetector.DetectionReport;
import org.jfzr.forensics.L117SequentialSpeedDetector.SingleFrameViolation;
import org.jfzr.forensics.L117TrajectorySanitizer_PR1502.IndexedSample;
import org.jfzr.forensics.L117TrajectorySanitizer_PR1502.SanitizedTrajectory;
import org.jfzr.forensics.L117WallClipVerifier.VerificationReport;
import org.jfzr.forensics.L117WallClipVerifier.Violation;
import org.jfzr.forensics.L117WallClipVerifier.ViolationKind;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.navigation.NavigationMesh;

/**
 * Unified, stateless, read-only L117 kinematic forensic pipeline facade.
 *
 * <p>Accepts both {@link L117TrajectorySample} ({@code double pingRttMs}) and
 * {@link L117TrajectorySample_PR1502} ({@code int pingRttMs}) without mutating inputs, and
 * orchestrates {@link L117DualClockDriftRegressor}, {@link L117SequentialSpeedDetector},
 * {@link L117WallClipVerifier}, and {@link L117ObstaclePenetrationVerifier}.
 */
public final class L117UnifiedForensicPipeline {
  private static final long EPOCH_GAP_MS = L117TrajectorySanitizer.DEFAULT_EPOCH_GAP_MS;
  private static final double MIN_STEP_DT_SEC = 0.05;
  private static final double MAX_TELEPORT_RATIO = 1_000.0;
  private static final double MIN_POSITIVE_CAP = 1e-6;
  private static final double WALL_CLIP_NOMINAL_FRAME_MS = 50.0;
  private static final double WALL_CLIP_TELEPORT_SUPPRESS_MULT = 1_000.0;

  private static final Comparator<AnomalySegment> ANOMALY_ORDER =
      Comparator.comparingLong(AnomalySegment::startServerMs)
          .thenComparingInt(AnomalySegment::startSampleIndex)
          .thenComparingInt(segment -> segment.type().ordinal());

  private record AdaptedInput(
      List<L117TrajectorySample_PR1502> pr1502Samples, double[] originalRttMs) {}

  private record ClockStageOutput(
      double slope, double ciLow, double ciHigh, List<AnomalySegment> anomalies) {}

  private record BridgedSequence(
      List<L117SequentialSpeedDetector.TrajectorySample> samples, int[] sanitizedIndices) {}

  private record ObstacleStageOutput(
      double maxPenetrationDistance, List<AnomalySegment> anomalies) {}

  private L117UnifiedForensicPipeline() {}

  public static L117ForensicReport analyze(
      List<L117TrajectorySample> samples, NavigationMesh navMesh, List<Box> obstacles) {
    return analyze(samples, L117ForensicConfig.defaults(), navMesh, obstacles);
  }

  public static L117ForensicReport analyze(
      List<L117TrajectorySample> samples,
      L117ForensicConfig config,
      NavigationMesh navMesh,
      List<Box> obstacles) {
    Objects.requireNonNull(samples, "samples 不可为空");
    Objects.requireNonNull(config, "config 不可为空");
    if (samples.isEmpty()) {
      return emptyReport();
    }
    return runPipeline(adaptCanonical(samples), config, navMesh, obstacles);
  }

  public static L117ForensicReport analyze(
      Collection<L117TrajectorySample_PR1502> samples,
      NavigationMesh navMesh,
      List<Box> obstacles) {
    return analyze(samples, L117ForensicConfig.defaults(), navMesh, obstacles);
  }

  public static L117ForensicReport analyze(
      Collection<L117TrajectorySample_PR1502> samples,
      L117ForensicConfig config,
      NavigationMesh navMesh,
      List<Box> obstacles) {
    Objects.requireNonNull(samples, "samples 不可为空");
    Objects.requireNonNull(config, "config 不可为空");
    if (samples.isEmpty()) {
      return emptyReport();
    }
    return runPipeline(adaptPr1502(samples), config, navMesh, obstacles);
  }

  private static L117ForensicReport emptyReport() {
    return new L117ForensicReport(0, 0, 0, 1.0, 1.0, 1.0, 0.0, List.of());
  }

  private static AdaptedInput adaptCanonical(List<L117TrajectorySample> raw) {
    int size = raw.size();
    List<L117TrajectorySample_PR1502> adapted = new ArrayList<>(size);
    double[] rttMs = new double[size];
    for (int i = 0; i < size; i++) {
      L117TrajectorySample s = raw.get(i);
      if (s == null) {
        throw new IllegalArgumentException("样本列表不可包含 null，索引: " + i);
      }
      int clampedRtt = (int) Math.min(Integer.MAX_VALUE, Math.round(s.pingRttMs()));
      adapted.add(new L117TrajectorySample_PR1502(
          s.tsServerMs(), s.tsClientMs(), s.x(), s.y(), s.z(),
          s.moveSpeedCap(), s.dashSkillId(), clampedRtt));
      rttMs[i] = s.pingRttMs();
    }
    return new AdaptedInput(adapted, rttMs);
  }

  private static AdaptedInput adaptPr1502(Collection<L117TrajectorySample_PR1502> raw) {
    List<L117TrajectorySample_PR1502> copy = new ArrayList<>(raw.size());
    double[] rttMs = new double[raw.size()];
    int idx = 0;
    for (L117TrajectorySample_PR1502 s : raw) {
      if (s == null) {
        throw new IllegalArgumentException("样本列表不可包含 null，索引: " + idx);
      }
      copy.add(s);
      rttMs[idx++] = s.pingRttMs();
    }
    return new AdaptedInput(copy, rttMs);
  }

  private static L117ForensicReport runPipeline(
      AdaptedInput input, L117ForensicConfig config, NavigationMesh navMesh, List<Box> obstacles) {
    SanitizedTrajectory trajectory =
        L117TrajectorySanitizer_PR1502.sanitize(input.pr1502Samples(), config);
    ClockStageOutput clockOut = runClockDrift(trajectory, input.originalRttMs(), config);
    List<AnomalySegment> speedAndTeleport = runSequentialSpeedAndTeleports(trajectory, config);
    ObstacleStageOutput obstacleOut = runObstacleAndWallClip(trajectory, config, navMesh, obstacles);

    int totalAnomalies =
        clockOut.anomalies().size() + speedAndTeleport.size() + obstacleOut.anomalies().size();
    List<AnomalySegment> allAnomalies = new ArrayList<>(totalAnomalies);
    allAnomalies.addAll(clockOut.anomalies());
    allAnomalies.addAll(speedAndTeleport);
    allAnomalies.addAll(obstacleOut.anomalies());
    allAnomalies.sort(ANOMALY_ORDER);

    return new L117ForensicReport(
        trajectory.totalSamples(), trajectory.samples().size(), trajectory.droppedSamples(),
        clockOut.slope(), clockOut.ciLow(), clockOut.ciHigh(),
        obstacleOut.maxPenetrationDistance(), allAnomalies);
  }

  private static ClockStageOutput runClockDrift(
      SanitizedTrajectory trajectory, double[] originalRttMs, L117ForensicConfig config) {
    List<IndexedSample> samples = trajectory.samples();
    List<ClockSample> clockSamples = new ArrayList<>(samples.size());
    for (IndexedSample item : samples) {
      L117TrajectorySample_PR1502 s = item.sample();
      clockSamples.add(new ClockSample(s.tsServerMs(), s.tsClientMs(), originalRttMs[item.originalIndex()]));
    }
    long minCoverage = config.minClockDriftDurationMs();
    long windowMs = Math.max(15_000L, minCoverage);
    long stepMs = Math.max(1_000L, windowMs / 3L);
    double ciThreshold = Math.max(1.001, config.clockDriftSlopeThreshold());
    L117DualClockDriftRegressor.Config regConfig = new L117DualClockDriftRegressor.Config(
        20, minCoverage, ciThreshold, 1.345, 3, 3.0, 0.35, windowMs, stepMs);
    AnalysisReport report = new L117DualClockDriftRegressor(regConfig).analyze(clockSamples);
    RegressionResult overall = report.overall();
    boolean validOverall = overall.status() != Status.INSUFFICIENT_DATA;
    double slope = validOverall ? overall.slope() : 1.0;
    double ciLow = validOverall ? overall.ciLower() : 1.0;
    double ciHigh = validOverall ? overall.ciUpper() : 1.0;
    return new ClockStageOutput(
        slope, ciLow, ciHigh, mapClockAnomalies(samples, report, config.maxSlicePoints()));
  }

  private static List<AnomalySegment> mapClockAnomalies(
      List<IndexedSample> samples, AnalysisReport report, int maxSlicePoints) {
    List<L117DualClockDriftRegressor.AnomalySegment> rawSegments = report.anomalySegments();
    if (rawSegments.isEmpty() || samples.isEmpty()) {
      return List.of();
    }
    List<AnomalySegment> mapped = new ArrayList<>(rawSegments.size());
    for (L117DualClockDriftRegressor.AnomalySegment seg : rawSegments) {
      int startIdx = findFirstAtOrAfter(samples, seg.startServerMs());
      int endIdx = Math.max(startIdx, findLastAtOrBefore(samples, seg.endServerMs()));
      double ciHigh = findMaxCiUpper(report.windows(), seg.startServerMs(), seg.endServerMs(), seg.maxSlope());
      mapped.add(buildSegment(
          AnomalyType.CLOCK_DRIFT_ACCELERATION, samples, startIdx, endIdx,
          seg.maxSlope(), seg.minCiLower(), ciHigh, 0.0, seg.maxSlope(), maxSlicePoints));
    }
    return mapped;
  }

  private static double findMaxCiUpper(
      List<RegressionResult> windows, long startMs, long endMs, double fallback) {
    double maxCiHigh = fallback;
    for (RegressionResult w : windows) {
      if (w.status() == Status.SPEEDHACK
          && w.endServerMs() >= startMs
          && w.startServerMs() <= endMs
          && w.ciUpper() > maxCiHigh) {
        maxCiHigh = w.ciUpper();
      }
    }
    return maxCiHigh;
  }

  private static List<AnomalySegment> runSequentialSpeedAndTeleports(
      SanitizedTrajectory trajectory, L117ForensicConfig config) {
    List<IndexedSample> samples = trajectory.samples();
    if (samples.size() < 2) {
      return List.of();
    }
    List<AnomalySegment> out = new ArrayList<>();
    boolean[] teleportSanitizedIdx = new boolean[samples.size()];
    detectGapSafeTeleports(trajectory, config, teleportSanitizedIdx, out);

    BridgedSequence bridged = buildBridgedSequence(trajectory, teleportSanitizedIdx);
    L117SequentialSpeedDetector.Config detConfig = new L117SequentialSpeedDetector.Config(
        EPOCH_GAP_MS,
        L117SequentialSpeedDetector.DEFAULT_BURST_DT_THRESHOLD_MS,
        L117SequentialSpeedDetector.DEFAULT_AGGREGATION_WINDOW_MS,
        L117SequentialSpeedDetector.DEFAULT_POST_SKILL_BUFFER_STEPS,
        config.dashMaskGraceMs(),
        L117SequentialSpeedDetector.DEFAULT_CUSUM_ALLOWANCE_K,
        L117SequentialSpeedDetector.DEFAULT_CUSUM_THRESHOLD_H,
        L117SequentialSpeedDetector.DEFAULT_PH_DELTA,
        L117SequentialSpeedDetector.DEFAULT_PH_LAMBDA,
        Math.max(1.01, config.teleportMultiplier()));
    DetectionReport report = new L117SequentialSpeedDetector(detConfig).analyze(bridged.samples());
    appendSpeedAnomalies(samples, bridged.sanitizedIndices(), report, config.maxSlicePoints(), out);
    appendSingleFrameViolations(
        trajectory, bridged.sanitizedIndices(), report.singleFrameViolations(), teleportSanitizedIdx, config, out);
    return out;
  }

  private static void detectGapSafeTeleports(
      SanitizedTrajectory trajectory, L117ForensicConfig config,
      boolean[] teleportMarked, List<AnomalySegment> out) {
    List<IndexedSample> samples = trajectory.samples();
    boolean[] reboundEdge = trajectory.reboundEdge();
    double[] clientMs = trajectory.unwrappedClientMs();
    for (int i = 1; i < samples.size(); i++) {
      if (reboundEdge[i]) {
        continue;
      }
      L117TrajectorySample_PR1502 prev = samples.get(i - 1).sample();
      L117TrajectorySample_PR1502 curr = samples.get(i).sample();
      if (curr.tsServerMs() - prev.tsServerMs() > EPOCH_GAP_MS) {
        continue;
      }
      double dist = prev.planarDistanceTo(curr);
      if (dist < config.minTeleportDistance()) {
        continue;
      }
      double ratio = computeGapSafeTeleportRatio(prev, curr, clientMs[i - 1], clientMs[i], dist, config);
      if (ratio > config.teleportMultiplier()) {
        teleportMarked[i] = true;
        double clamped = Math.min(ratio, MAX_TELEPORT_RATIO);
        out.add(buildSegment(
            AnomalyType.TELEPORT_DISCONTINUITY, samples, i - 1, i,
            clamped, clamped, clamped, 0.0, clamped, config.maxSlicePoints()));
      }
    }
  }

  private static double computeGapSafeTeleportRatio(
      L117TrajectorySample_PR1502 prev, L117TrajectorySample_PR1502 curr,
      double prevClientMs, double currClientMs, double dist, L117ForensicConfig config) {
    double dtServerSec = Math.max(0.0, (curr.tsServerMs() - prev.tsServerMs()) * 0.001);
    double dtClientSec = Math.max(0.0, (currClientMs - prevClientMs) * 0.001);
    double effectiveDt = dtClientSec >= 0.015 ? dtClientSec : Math.max(MIN_STEP_DT_SEC, dtServerSec);
    double baseCap = Math.max(prev.moveSpeedCap(), curr.moveSpeedCap());
    boolean isDash = prev.dashSkillId() != 0 || curr.dashSkillId() != 0;
    double skillCap = isDash ? baseCap * config.dashSpeedMultiplier() : baseCap;
    return skillCap <= 0.0 ? MAX_TELEPORT_RATIO : dist / (skillCap * effectiveDt);
  }

  private static BridgedSequence buildBridgedSequence(
      SanitizedTrajectory trajectory, boolean[] teleportMarked) {
    List<IndexedSample> samples = trajectory.samples();
    int[] reboundTarget = trajectory.reboundJumpTarget();
    List<L117SequentialSpeedDetector.TrajectorySample> bridged = new ArrayList<>(samples.size());
    int[] sanitizedIndices = new int[samples.size()];
    int outCount = 0;
    int i = 0;
    while (i < samples.size()) {
      L117TrajectorySample_PR1502 s = samples.get(i).sample();
      double safeCap = Math.max(s.moveSpeedCap(), MIN_POSITIVE_CAP);
      int skillId = s.dashSkillId();
      if (teleportMarked[i] && skillId == 0) {
        skillId = -1;
      }
      bridged.add(new L117SequentialSpeedDetector.TrajectorySample(
          s.tsServerMs(), s.x(), s.y(), s.z(), safeCap, skillId));
      sanitizedIndices[outCount++] = i;
      i = reboundTarget[i] > i ? reboundTarget[i] : i + 1;
    }
    return new BridgedSequence(bridged, sanitizedIndices);
  }

  private static void appendSpeedAnomalies(
      List<IndexedSample> samples, int[] sanitizedIndices,
      DetectionReport report, int maxSlicePoints, List<AnomalySegment> out) {
    for (L117SequentialSpeedDetector.AnomalySegment seg : report.anomalies()) {
      int startSan = sanitizedIndices[Math.max(0, seg.startSampleIndex())];
      int endSan = sanitizedIndices[Math.max(seg.startSampleIndex(), seg.endSampleIndex())];
      double peak = Math.max(seg.peakCusum(), seg.peakPageHinkley());
      out.add(buildSegment(
          AnomalyType.MICRO_SPEED_HACK, samples, startSan, endSan,
          seg.meanSpeedRatio(), seg.confidenceLower95(), seg.confidenceUpper95(),
          0.0, peak, maxSlicePoints));
    }
  }

  private static void appendSingleFrameViolations(
      SanitizedTrajectory trajectory, int[] sanitizedIndices,
      List<SingleFrameViolation> violations, boolean[] teleportMarked,
      L117ForensicConfig config, List<AnomalySegment> out) {
    List<IndexedSample> samples = trajectory.samples();
    double[] clientMs = trajectory.unwrappedClientMs();
    for (SingleFrameViolation v : violations) {
      int sanIdx = sanitizedIndices[Math.max(0, v.sampleIndex())];
      if (sanIdx <= 0 || teleportMarked[sanIdx] || trajectory.reboundEdge()[sanIdx]) {
        continue;
      }
      L117TrajectorySample_PR1502 prev = samples.get(sanIdx - 1).sample();
      L117TrajectorySample_PR1502 curr = samples.get(sanIdx).sample();
      double dist = prev.planarDistanceTo(curr);
      double ratio = computeGapSafeTeleportRatio(prev, curr, clientMs[sanIdx - 1], clientMs[sanIdx], dist, config);
      if (ratio <= config.teleportMultiplier()) {
        continue;
      }
      double clamped = Math.min(ratio, MAX_TELEPORT_RATIO);
      out.add(buildSegment(
          AnomalyType.TELEPORT_DISCONTINUITY, samples, sanIdx - 1, sanIdx,
          clamped, clamped, clamped, 0.0, clamped, 2));
    }
  }

  private static ObstacleStageOutput runObstacleAndWallClip(
      SanitizedTrajectory trajectory, L117ForensicConfig config,
      NavigationMesh navMesh, List<Box> obstacles) {
    VerificationResult obsRes =
        L117ObstaclePenetrationVerifier.verify(trajectory, config, navMesh, obstacles);
    boolean hasNav = navMesh != null && !navMesh.triangles().isEmpty();
    boolean hasBoxes = obstacles != null && !obstacles.isEmpty();
    if (trajectory.samples().size() < 2 || (!hasNav && !hasBoxes)) {
      return new ObstacleStageOutput(obsRes.maxPenetrationDistance(), obsRes.anomalies());
    }
    List<IndexedSample> samples = trajectory.samples();
    List<L117WallClipVerifier.Sample> wallSamples = new ArrayList<>(samples.size());
    for (IndexedSample item : samples) {
      L117TrajectorySample_PR1502 s = item.sample();
      wallSamples.add(new L117WallClipVerifier.Sample(s.tsServerMs(), s.x(), s.y(), s.z()));
    }
    L117WallClipVerifier.Config wallConfig = new L117WallClipVerifier.Config(
        1_000_000.0, WALL_CLIP_NOMINAL_FRAME_MS, 3.0, WALL_CLIP_TELEPORT_SUPPRESS_MULT,
        8, 0.35, config.hullHalfExtents());
    VerificationReport wallReport =
        L117WallClipVerifier.verify(wallSamples, navMesh, obstacles, wallConfig);
    return mergeObstacleResults(samples, obsRes, wallReport, config);
  }

  private static ObstacleStageOutput mergeObstacleResults(
      List<IndexedSample> samples, VerificationResult obsRes,
      VerificationReport wallReport, L117ForensicConfig config) {
    double maxPen = obsRes.maxPenetrationDistance();
    List<AnomalySegment> merged = new ArrayList<>(obsRes.anomalies());
    for (Violation v : wallReport.violations()) {
      if (v.kind() == ViolationKind.TELEPORT_EXCEEDS_CAP) {
        continue;
      }
      long dtMs = v.finish().timestampMs() - v.start().timestampMs();
      if (dtMs > EPOCH_GAP_MS || v.wallClipDistance() <= config.obstaclePenetrationTolerance()) {
        continue;
      }
      maxPen = Math.max(maxPen, v.wallClipDistance());
      long startMs = samples.get(v.startIndex()).sample().tsServerMs();
      long endMs = samples.get(v.endIndex()).sample().tsServerMs();
      if (!overlapsExisting(merged, startMs, endMs)) {
        merged.add(buildSegment(
            AnomalyType.OBSTACLE_PENETRATION, samples, v.startIndex(), v.endIndex(),
            1.0, 1.0, 1.0, v.wallClipDistance(), v.wallClipDistance(), config.maxSlicePoints()));
      }
    }
    return new ObstacleStageOutput(maxPen, merged);
  }

  private static boolean overlapsExisting(List<AnomalySegment> existing, long startMs, long endMs) {
    for (AnomalySegment seg : existing) {
      if (seg.startServerMs() <= endMs && seg.endServerMs() >= startMs) {
        return true;
      }
    }
    return false;
  }

  private static AnomalySegment buildSegment(
      AnomalyType type, List<IndexedSample> samples, int startSanIdx, int endSanIdx,
      double estMultiplier, double ciLow, double ciHigh,
      double maxPenetration, double peakScore, int maxSlicePoints) {
    int safeStart = Math.max(0, Math.min(startSanIdx, samples.size() - 1));
    int safeEnd = Math.max(safeStart, Math.min(endSanIdx, samples.size() - 1));
    IndexedSample first = samples.get(safeStart);
    IndexedSample last = samples.get(safeEnd);
    long startMs = first.sample().tsServerMs();
    long endMs = Math.max(startMs, last.sample().tsServerMs());
    int origStart = Math.min(first.originalIndex(), last.originalIndex());
    int origEnd = Math.max(first.originalIndex(), last.originalIndex());
    List<Integer> slice =
        L117TrajectorySanitizer_PR1502.buildSliceIndices(samples, safeStart, safeEnd, maxSlicePoints);
    return new AnomalySegment(
        type, startMs, endMs, origStart, origEnd,
        estMultiplier, Math.min(ciLow, ciHigh), Math.max(ciLow, ciHigh),
        maxPenetration, peakScore, slice);
  }

  private static int findFirstAtOrAfter(List<IndexedSample> samples, long targetServerMs) {
    int lo = 0;
    int hi = samples.size() - 1;
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (samples.get(mid).sample().tsServerMs() < targetServerMs) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  private static int findLastAtOrBefore(List<IndexedSample> samples, long targetServerMs) {
    int lo = 0;
    int hi = samples.size() - 1;
    while (lo < hi) {
      int mid = (lo + hi + 1) >>> 1;
      if (samples.get(mid).sample().tsServerMs() > targetServerMs) {
        hi = mid - 1;
      } else {
        lo = mid;
      }
    }
    return lo;
  }
}
