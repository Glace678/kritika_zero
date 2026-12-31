// 【模块职责】编排输入清洗、双时钟漂移回归、技能掩码序贯变点检测与分层穿障校验的只读取证入口。
// 【上游入口与下游输出】离线安全分析调用 analyze()，输出不可变且逐字段确定性的 L117ForensicReport。
// 【线程模型与不变量】完全无状态、无全局可变静态字段；不触碰任何在线会话或封禁状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增检测子阶段须保持只读确定性，并通过 L117KinematicOutlierAnalyzerTest_PR1502。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.jfzr.forensics.L117ClockDriftRegressor.RegressionResult;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ObstaclePenetrationVerifier.VerificationResult;
import org.jfzr.forensics.L117TrajectorySanitizer_PR1502.SanitizedTrajectory;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.navigation.NavigationMesh;

/**
 * 离线运动学司法取证分析器（纯只读、无状态、确定性）。
 */
public final class L117KinematicOutlierAnalyzer {
  private static final Comparator<AnomalySegment> ANOMALY_ORDER =
      Comparator.comparingLong(AnomalySegment::startServerMs)
          .thenComparingInt(AnomalySegment::startSampleIndex)
          .thenComparingInt(segment -> segment.type().ordinal());

  private L117KinematicOutlierAnalyzer() {}

  public static L117ForensicReport analyze(
      List<L117TrajectorySample_PR1502> samples,
      NavigationMesh navMesh,
      List<Box> obstacles) {
    return analyze(samples, L117ForensicConfig.defaults(), navMesh, obstacles);
  }

  public static L117ForensicReport analyze(
      List<L117TrajectorySample_PR1502> samples,
      L117ForensicConfig config,
      NavigationMesh navMesh,
      List<Box> obstacles) {
    Objects.requireNonNull(samples, "samples 不可为空");
    Objects.requireNonNull(config, "config 不可为空");
    if (samples.isEmpty()) {
      return new L117ForensicReport(0, 0, 0, 1.0, 1.0, 1.0, 0.0, List.of());
    }
    SanitizedTrajectory trajectory = L117TrajectorySanitizer_PR1502.sanitize(samples, config);
    RegressionResult clockResult = L117ClockDriftRegressor.analyze(trajectory, config);
    List<AnomalySegment> speedAnomalies = L117SpeedChangePointDetector.detect(trajectory, config);
    VerificationResult obstacleResult =
        L117ObstaclePenetrationVerifier.verify(trajectory, config, navMesh, obstacles);

    List<AnomalySegment> allAnomalies =
        new ArrayList<>(speedAnomalies.size() + obstacleResult.anomalies().size() + 1);
    if (clockResult.anomalyOrNull() != null) {
      allAnomalies.add(clockResult.anomalyOrNull());
    }
    allAnomalies.addAll(speedAnomalies);
    allAnomalies.addAll(obstacleResult.anomalies());
    allAnomalies.sort(ANOMALY_ORDER);

    return new L117ForensicReport(
        trajectory.totalSamples(),
        trajectory.samples().size(),
        trajectory.droppedSamples(),
        clockResult.slope(),
        clockResult.confidenceLow(),
        clockResult.confidenceHigh(),
        obstacleResult.maxPenetrationDistance(),
        allAnomalies);
  }
}
