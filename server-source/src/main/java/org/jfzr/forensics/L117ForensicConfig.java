// 【模块职责】保存离线运动学取证流水线的只读阈值与窗口配置。
// 【上游入口与下游输出】调用方或 defaults() 构造配置并传入 L117KinematicOutlierAnalyzer。
// 【线程模型与不变量】不可变值类型；所有倍率、时长、容差均须满足严格正数或非负不变量。
// 【安全修改指南（供人类与轻量 AI 阅读）】调参后须用 L117KinematicOutlierAnalyzerTest_PR1502 复测检出率与误报率。

package org.jfzr.forensics;

import org.jfzr.physics.Vec;

/**
 * 离线运动学取证分析配置（只读不可变）。
 */
public record L117ForensicConfig(
    double dashSpeedMultiplier,
    long dashMaskGraceMs,
    long microSpeedWindowMs,
    double cusumSlack,
    double cusumThresholdSeconds,
    long minMicroSpeedDurationMs,
    double microSpeedMinLowerCi,
    double teleportMultiplier,
    double minTeleportDistance,
    long reboundWindowMs,
    double clockDriftSlopeThreshold,
    long minClockDriftDurationMs,
    double obstaclePenetrationTolerance,
    Vec hullHalfExtents,
    int maxSlicePoints) {

  public L117ForensicConfig {
    requirePositiveFinite(dashSpeedMultiplier, "dashSpeedMultiplier");
    requireNonNegative(dashMaskGraceMs, "dashMaskGraceMs");
    requirePositive(microSpeedWindowMs, "microSpeedWindowMs");
    requirePositiveFinite(cusumSlack, "cusumSlack");
    requirePositiveFinite(cusumThresholdSeconds, "cusumThresholdSeconds");
    requirePositive(minMicroSpeedDurationMs, "minMicroSpeedDurationMs");
    requirePositiveFinite(microSpeedMinLowerCi, "microSpeedMinLowerCi");
    requirePositiveFinite(teleportMultiplier, "teleportMultiplier");
    requireNonNegativeFinite(minTeleportDistance, "minTeleportDistance");
    requireNonNegative(reboundWindowMs, "reboundWindowMs");
    requirePositiveFinite(clockDriftSlopeThreshold, "clockDriftSlopeThreshold");
    requirePositive(minClockDriftDurationMs, "minClockDriftDurationMs");
    requireNonNegativeFinite(obstaclePenetrationTolerance, "obstaclePenetrationTolerance");
    if (hullHalfExtents == null
        || hullHalfExtents.x() < 0.0
        || hullHalfExtents.y() < 0.0
        || hullHalfExtents.z() < 0.0) {
      throw new IllegalArgumentException("hullHalfExtents 必须为非负三维向量");
    }
    if (maxSlicePoints < 2) {
      throw new IllegalArgumentException("maxSlicePoints 必须 >= 2");
    }
  }

  public static L117ForensicConfig defaults() {
    return new L117ForensicConfig(
        2.6,
        200L,
        1_000L,
        0.045,
        0.85,
        8_000L,
        1.04,
        3.0,
        120.0,
        650L,
        1.05,
        10_000L,
        0.05,
        new Vec(0.2, 0.35, 0.2),
        128);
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

  private static void requirePositive(long value, String name) {
    if (value <= 0L) {
      throw new IllegalArgumentException(name + " 必须为正数: " + value);
    }
  }

  private static void requireNonNegative(long value, String name) {
    if (value < 0L) {
      throw new IllegalArgumentException(name + " 不可为负: " + value);
    }
  }
}
