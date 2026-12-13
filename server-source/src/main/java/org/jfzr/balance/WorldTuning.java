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
  public static final WorldTuning DEFAULT = new WorldTuning(60, 48, 44, 48, 75, 12, 15, 6);

  public WorldTuning {
    for (int n : new int[] {novice, rising, veteran, endgame}) {
      if (n < 16 || n > 200) {
        throw new IllegalArgumentException("kills per level: 16..200");
      }
    }

    if (smartPercent < 50
        || smartPercent > 95
        || pityLimit < 3
        || pityLimit > 100
        || mainPercent < 0
        || mainPercent > 40
        || sidePercent < 0
        || sidePercent > 30) {
      throw new IllegalArgumentException("Invalid solo world tuning");
    }
  }

  public int kills(int level) {
    if (level <= 15) {
      return novice;
    } else {
      if (level <= 35) {
        return rising;
      } else {
        if (level <= 55) {
          return veteran;
        } else {
          return endgame;
        }
      }
    }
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
