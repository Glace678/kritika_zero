// 【模块职责】定义只读副本通关取证样本与分层分桶键的不可变值对象。
// 【上游入口与下游输出】由离线审计或快照读取器构造，供 L118StageClearOutlierDetector 消费，不触发任何写路径。
// 【线程模型与不变量】完全不可变值对象，构造期一次性校验有限数值与合法范围，线程安全共享。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更字段或分桶键后需同步运行 L118StageClearOutlierDetectorTest_PR1487。

package org.jfzr.forensics;

import java.util.Objects;

public record L118StageClearSample_PR1487(
    String runId,
    long accountId,
    String stageId,
    String difficulty,
    String classType,
    int combatPowerDecile,
    long clearTimeMs,
    double totalDamageDealt,
    double stageMonsterTotalHp,
    double maxSingleHitDamage,
    double theoreticalMaxCritDamage,
    int skillCastCount,
    double maxLegitimateMoveSpeed,
    int roomsCleared) {

  public static final int MIN_DECILE = 1;
  public static final int MAX_DECILE = 10;

  public record BucketKey(
      String stageId, String difficulty, String classType, int combatPowerDecile) {
    public BucketKey {
      requireNonBlank(stageId, "stageId");
      requireNonBlank(difficulty, "difficulty");
      requireNonBlank(classType, "classType");
      if (combatPowerDecile < MIN_DECILE || combatPowerDecile > MAX_DECILE) {
        throw new IllegalArgumentException(
            "combatPowerDecile must be in [1, 10]: " + combatPowerDecile);
      }
    }
  }

  public L118StageClearSample_PR1487 {
    requireNonBlank(runId, "runId");
    requireNonBlank(stageId, "stageId");
    requireNonBlank(difficulty, "difficulty");
    requireNonBlank(classType, "classType");
    if (accountId <= 0L) {
      throw new IllegalArgumentException("accountId must be positive: " + accountId);
    }
    if (combatPowerDecile < MIN_DECILE || combatPowerDecile > MAX_DECILE) {
      throw new IllegalArgumentException(
          "combatPowerDecile must be in [1, 10]: " + combatPowerDecile);
    }
    if (clearTimeMs <= 0L) {
      throw new IllegalArgumentException("clearTimeMs must be positive: " + clearTimeMs);
    }
    requireFiniteNonNegative(totalDamageDealt, "totalDamageDealt");
    requireFinitePositive(stageMonsterTotalHp, "stageMonsterTotalHp");
    requireFiniteNonNegative(maxSingleHitDamage, "maxSingleHitDamage");
    requireFinitePositive(theoreticalMaxCritDamage, "theoreticalMaxCritDamage");
    if (skillCastCount < 0) {
      throw new IllegalArgumentException("skillCastCount must be non-negative: " + skillCastCount);
    }
    requireFinitePositive(maxLegitimateMoveSpeed, "maxLegitimateMoveSpeed");
    if (roomsCleared < 1) {
      throw new IllegalArgumentException("roomsCleared must be >= 1: " + roomsCleared);
    }
  }

  public BucketKey bucketKey() {
    return new BucketKey(stageId, difficulty, classType, combatPowerDecile);
  }

  public double logClearTime() {
    return Math.log(clearTimeMs);
  }

  public double effectiveDps() {
    return totalDamageDealt / (clearTimeMs / 1000.0);
  }

  public double damagePerCast() {
    return totalDamageDealt / Math.max(1, skillCastCount);
  }

  public double damageToHpRatio() {
    return totalDamageDealt / stageMonsterTotalHp;
  }

  public double hitToCritCeilingRatio() {
    return maxSingleHitDamage / theoreticalMaxCritDamage;
  }

  private static void requireNonBlank(String value, String field) {
    if (Objects.isNull(value) || value.isBlank()) {
      throw new IllegalArgumentException(field + " must not be null or blank");
    }
  }

  private static void requireFiniteNonNegative(double value, String field) {
    if (!Double.isFinite(value) || value < 0.0) {
      throw new IllegalArgumentException(field + " must be finite and >= 0: " + value);
    }
  }

  private static void requireFinitePositive(double value, String field) {
    if (!Double.isFinite(value) || value <= 0.0) {
      throw new IllegalArgumentException(field + " must be finite and > 0: " + value);
    }
  }
}
