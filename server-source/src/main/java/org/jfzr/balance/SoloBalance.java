// 【模块职责】读取单机总开关及附加货币、装备增益规则。
// 【上游入口与下游输出】ServerConfig 构造，Database 与 StageSettlementDao 为装备及结算读取规则。
// 【线程模型与不变量】配置为值记录；奖励及装备函数不落库，实际收支由调用方负责。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持关闭档不叠加额外奖励；配置变更用 Phase4BalanceAndFeatureChecks 验证。

package org.jfzr.balance;

import java.util.Objects;
import java.util.Properties;
import java.util.Set;

/** Original, optional local-lobby tuning. Vanilla never changes existing economic balances. */
public record SoloBalance(
    boolean enabled,
    int cashUnit,
    int boundUnit,
    int goldUnit,
    int firstClearMultiplier,
    int membershipLevel,
    int enhanceBasisPoints,
    WorldTuning world) {
  public SoloBalance(
      boolean enabled, int cash, int bound, int gold, int first, int membership, int enhance) {
    this(enabled, cash, bound, gold, first, membership, enhance, WorldTuning.DEFAULT);
  }

  public static final SoloBalance VANILLA = new SoloBalance(false, 0, 0, 0, 1, 150, 0);

  public SoloBalance {
    Objects.requireNonNull(world, "world");
    if (cashUnit < 0
        || cashUnit > 10000
        || boundUnit < 0
        || boundUnit > 10000
        || goldUnit < 0
        || goldUnit > 100000
        || firstClearMultiplier < 1
        || firstClearMultiplier > 10
        || membershipLevel < 1
        || membershipLevel > 150
        || enhanceBasisPoints < 0
        || enhanceBasisPoints > 1000) {
      throw new IllegalArgumentException("Invalid single-player policy bounds");
    }
  }

  public static SoloBalance from(Properties props) {
    Objects.requireNonNull(props, "props");
    boolean enabled =
        BalanceProfileFiles.parseStrictBoolean(
            get(props, "enabled", "true"), "singleplayer.rebalance.enabled");
    WorldTuning world = WorldTuning.from(props);
    return new SoloBalance(
        enabled,
        val(props, "clear.cash", 12),
        val(props, "clear.bound", 8),
        val(props, "clear.gold", 12),
        val(props, "first-clear.multiplier", 2),
        val(props, "membership.level", 12),
        val(props, "enhance.basis-points", 300),
        enabled ? world : WorldTuning.DEFAULT);
  }

  private static String get(Properties properties, String getKey, String inputGetKey) {
    String key = "singleplayer.rebalance." + getKey;
    return System.getProperty(key, properties.getProperty(key, inputGetKey));
  }

  private static int val(Properties properties, String valKey, int d) {
    return Integer.parseInt(get(properties, valKey, Integer.toString(d)).trim());
  }

  public record Bonus(int gold, int cash, int bound) {}

  public Bonus bonus(String tier, int level, boolean first) {
    if (tier == null) {
      throw new IllegalArgumentException("tier must not be null");
    }
    if (!enabled) {
      return new Bonus(0, 0, 0);
    }

    int g =
        switch (tier) {
          case "SSS" -> 5;
          case "SS" -> 4;
          case "S" -> 3;
          case "A" -> 2;
          default -> 1;
        };
    int units = g * (1 + (Math.clamp(level, 1, 150) - 1) / 12) * (first ? firstClearMultiplier : 1);
    return new Bonus(units * goldUnit, units * cashUnit, units * boundUnit);
  }

  private static final Set<String> GEAR_KEYS =
      Set.of(
          "AttackPower",
          "PhysicalAttackPower",
          "MagicAttackPower",
          "Defense",
          "PhysicalDefense",
          "MagicDefense",
          "Strength",
          "Dexterity",
          "Intelligence",
          "Stamina",
          "Vitality",
          "MaxHp");

  public double equipment(String key, int enhance, double primaryBase) {
    if (!Double.isFinite(primaryBase)) {
      throw new IllegalArgumentException("Non-finite equipment stat");
    }

    if (!enabled || key == null || !GEAR_KEYS.contains(key) || primaryBase <= 0) {
      return primaryBase;
    }

    double scale = (10000L + (long) Math.clamp(enhance, 0, 20) * enhanceBasisPoints) / 10000.0;
    double scaled = primaryBase * scale;
    if (!Double.isFinite(scaled)) {
      throw new IllegalArgumentException("Equipment stat overflow");
    }
    return scaled;
  }
}
