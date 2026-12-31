// 【模块职责】在单机档位构造边界检查战斗数值及韧性范围。
// 【上游入口与下游输出】唯一入口为 SingleplayerBalanceProfile 构造器，无外部输出。
// 【线程模型与不变量】纯标量检查，没有可变状态，原始范围不能放宽。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整检查应同时验证合法极值和越界值；不要更改策划公式。

package org.jfzr.balance;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

final class BalanceProfileValidation {
  private static final double MAX_CRIT_MULTIPLIER = 10.0;

  private BalanceProfileValidation() {}

  static void validateCombatTuning(
      int armorCurveMinLevel,
      double armorReductionCap,
      double armorKMultiplier,
      double critKnee,
      double critTailSlope,
      double critHardCap,
      double backAttackMin,
      double backAttackMax) {
    if (armorCurveMinLevel < 1 || armorCurveMinLevel > 150) {
      throw new IllegalArgumentException("armorCurveMinLevel");
    }

    if (!Double.isFinite(armorReductionCap) || armorReductionCap <= 0 || armorReductionCap > 0.95) {
      throw new IllegalArgumentException("armorReductionCap");
    }

    if (!Double.isFinite(armorKMultiplier) || armorKMultiplier <= 0 || armorKMultiplier > 10) {
      throw new IllegalArgumentException("armorKMultiplier");
    }

    if (!Double.isFinite(critKnee)
        || !Double.isFinite(critTailSlope)
        || !Double.isFinite(critHardCap)
        || critKnee < 1.0
        || critKnee > MAX_CRIT_MULTIPLIER
        || critHardCap < critKnee
        || critHardCap > MAX_CRIT_MULTIPLIER
        || critTailSlope < 0
        || critTailSlope > 1.0) {
      throw new IllegalArgumentException("crit bounds");
    }

    if (!Double.isFinite(backAttackMin)
        || !Double.isFinite(backAttackMax)
        || backAttackMin < 1.0
        || backAttackMax < backAttackMin
        || backAttackMax > 5.0) {
      throw new IllegalArgumentException("backAttack bounds");
    }
  }

  static void validatePressureTuning(
      double toughnessVulnerableMultiplier,
      double toughnessNormalHpShare,
      double toughnessNamedHpShare,
      double toughnessBossHpShare,
      double autoGoldVariance) {
    if (!Double.isFinite(toughnessVulnerableMultiplier)
        || toughnessVulnerableMultiplier < 1.0
        || toughnessVulnerableMultiplier > 2.0) {
      throw new IllegalArgumentException("toughnessVulnerableMultiplier");
    }

    if (!Double.isFinite(toughnessNormalHpShare + toughnessNamedHpShare + toughnessBossHpShare)
        || toughnessNormalHpShare <= 0
        || toughnessNormalHpShare > 1.0
        || toughnessNamedHpShare <= 0
        || toughnessNamedHpShare > 1.0
        || toughnessBossHpShare <= 0
        || toughnessBossHpShare > 1.0) {
      throw new IllegalArgumentException("toughness shares");
    }

    if (!Double.isFinite(autoGoldVariance) || autoGoldVariance < 0 || autoGoldVariance > 0.5) {
      throw new IllegalArgumentException("autoGoldVariance");
    }
  }

  static Map<String, SingleplayerBalanceProfile.DifficultyScale> normalizeDifficulties(
      Map<String, SingleplayerBalanceProfile.DifficultyScale> difficulties) {
    Objects.requireNonNull(difficulties, "difficulties");
    Map<String, SingleplayerBalanceProfile.DifficultyScale> normalized =
        new LinkedHashMap<>(difficulties.size());
    for (Map.Entry<String, SingleplayerBalanceProfile.DifficultyScale> entry :
        difficulties.entrySet()) {
      String rawKey = entry.getKey();
      if (rawKey == null || rawKey.isBlank()) {
        throw new IllegalArgumentException("Difficulty key must not be null or blank");
      }
      SingleplayerBalanceProfile.DifficultyScale scale = entry.getValue();
      if (scale == null) {
        throw new IllegalArgumentException("Difficulty scale must not be null for: " + rawKey);
      }
      String key = rawKey.trim().toUpperCase(Locale.ROOT);
      if (normalized.put(key, scale) != null) {
        throw new IllegalArgumentException("Duplicate difficulty key after normalization: " + key);
      }
    }
    return Map.copyOf(normalized);
  }
}
