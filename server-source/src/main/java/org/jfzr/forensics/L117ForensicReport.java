// 【模块职责】承载离线运动学取证引擎输出的不可变司法取证报告与异常片段。
// 【上游入口与下游输出】L117KinematicOutlierAnalyzer 构建输出，供离线审计与回归测试消费。
// 【线程模型与不变量】完全不可变；列表防御性拷贝，相同输入保证逐字段确定性相等。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增字段时保持 record 语义与 equals 确定性。

package org.jfzr.forensics;

import java.util.List;

/**
 * 离线运动学取证分析报告（只读不可变）。
 */
public record L117ForensicReport(
    int totalSamples,
    int validSamples,
    int droppedSamples,
    double clockDriftSlope,
    double clockDriftConfidenceLow,
    double clockDriftConfidenceHigh,
    double maxPenetrationDistance,
    List<AnomalySegment> anomalies) {

  public enum AnomalyType {
    MICRO_SPEED_HACK,
    CLOCK_DRIFT_ACCELERATION,
    TELEPORT_DISCONTINUITY,
    OBSTACLE_PENETRATION
  }

  public record AnomalySegment(
      AnomalyType type,
      long startServerMs,
      long endServerMs,
      int startSampleIndex,
      int endSampleIndex,
      double estimatedSpeedMultiplier,
      double confidenceIntervalLow,
      double confidenceIntervalHigh,
      double maxPenetrationDistance,
      double peakScore,
      List<Integer> reproducibleSliceIndices) {

    public AnomalySegment {
      if (type == null) {
        throw new IllegalArgumentException("type 不可为空");
      }
      if (startServerMs < 0L || endServerMs < startServerMs) {
        throw new IllegalArgumentException("异常片段时间戳非法");
      }
      if (startSampleIndex < 0 || endSampleIndex < startSampleIndex) {
        throw new IllegalArgumentException("异常片段索引范围非法");
      }
      if (!Double.isFinite(estimatedSpeedMultiplier)
          || !Double.isFinite(confidenceIntervalLow)
          || !Double.isFinite(confidenceIntervalHigh)
          || !Double.isFinite(maxPenetrationDistance)
          || !Double.isFinite(peakScore)) {
        throw new IllegalArgumentException("异常片段统计指标必须为有限数");
      }
      reproducibleSliceIndices = List.copyOf(reproducibleSliceIndices);
    }
  }

  public L117ForensicReport {
    if (totalSamples < 0 || validSamples < 0 || droppedSamples < 0) {
      throw new IllegalArgumentException("样本计数不可为负");
    }
    if (!Double.isFinite(clockDriftSlope)
        || !Double.isFinite(clockDriftConfidenceLow)
        || !Double.isFinite(clockDriftConfidenceHigh)
        || !Double.isFinite(maxPenetrationDistance)) {
      throw new IllegalArgumentException("报告数值指标必须为有限数");
    }
    anomalies = List.copyOf(anomalies);
  }

  public boolean hasAnomalies() {
    return !anomalies.isEmpty();
  }

  public boolean hasAnomaly(AnomalyType type) {
    for (AnomalySegment segment : anomalies) {
      if (segment.type() == type) {
        return true;
      }
    }
    return false;
  }

  public List<AnomalySegment> anomaliesOfType(AnomalyType type) {
    return anomalies.stream().filter(segment -> segment.type() == type).toList();
  }
}
