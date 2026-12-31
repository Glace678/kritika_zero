// 【模块职责】承载单机章节经验节奏、等级边界与装备保底阈值。
// 【上游入口与下游输出】SoloBalance 载入属性配置；SoloLootPolicy、SoloProgressionPolicy 与 WorldBalanceAudit 读取数值。
// 【线程模型与不变量】值记录不写库存；构造校验限制，默认档和显式配置均经同一入口。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整区间后用 WorldBalanceAudit 检查边界与章节节奏。

package org.jfzr.balance;

import java.util.Properties;

/** Immutable settings for a single server instance (no cross-world process globals). */
public record WorldTuning(
    int novice,
    int rising,
    int veteran,
    int endgame,
    int smartPercent,
    int pityLimit,
    int mainPercent,
    int sidePercent) {
  public static final int MIN_SMART_PERCENT = 50;
  public static final int MAX_SMART_PERCENT = 95;
  public static final int MIN_PITY_LIMIT = 3;
  public static final int MAX_PITY_LIMIT = 100;
  public static final WorldTuning DEFAULT = new WorldTuning(60, 48, 44, 48, 75, 12, 15, 6);

  public WorldTuning {
    for (int n : new int[] {novice, rising, veteran, endgame}) {
      if (n < 16 || n > 200) {
        throw new IllegalArgumentException("kills per level: 16..200");
      }
    }

    validateLootTuning(smartPercent, pityLimit);
    if (mainPercent < 0
        || mainPercent > 40
        || sidePercent < 0
        || sidePercent > 30) {
      throw new IllegalArgumentException("Invalid solo world tuning");
    }
  }

  public static void validateLootTuning(int smartPercent, int pityLimit) {
    if (smartPercent < MIN_SMART_PERCENT || smartPercent > MAX_SMART_PERCENT) {
      throw new IllegalArgumentException(
          "loot.smart-percent must be in ["
              + MIN_SMART_PERCENT
              + ", "
              + MAX_SMART_PERCENT
              + "], got "
              + smartPercent);
    }
    if (pityLimit < MIN_PITY_LIMIT || pityLimit > MAX_PITY_LIMIT) {
      throw new IllegalArgumentException(
          "loot.pity-limit must be in ["
              + MIN_PITY_LIMIT
              + ", "
              + MAX_PITY_LIMIT
              + "], got "
              + pityLimit);
    }
  }

  public int kills(int level) {
    if (level <= 15) {
      return novice;
    }
    if (level <= 35) {
      return rising;
    }
    if (level <= 55) {
      return veteran;
    }
    return endgame;
  }

  public static WorldTuning from(Properties properties) {
    return new WorldTuning(
        v(properties, "xp.kills.1-15", 60),
        v(properties, "xp.kills.16-35", 48),
        v(properties, "xp.kills.36-55", 44),
        v(properties, "xp.kills.56-cap", 48),
        v(properties, "loot.smart-percent", 75),
        v(properties, "loot.pity-limit", 12),
        v(properties, "xp.main-percent", 15),
        v(properties, "xp.side-percent", 6));
  }

  private static int v(Properties properties, String vKey, int d) {
    String key = "singleplayer.rebalance." + vKey;
    return Integer.parseInt(
        System.getProperty(key, properties.getProperty(key, Integer.toString(d))).trim());
  }
}
