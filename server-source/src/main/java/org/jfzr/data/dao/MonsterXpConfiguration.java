// 【模块职责】读取怪物经验策略开关、倍率和数值设置。
// 【上游入口与下游输出】MonsterExperienceDao 传入同一数据库连接，读取原配置值。
// 【线程模型与不变量】复用调用方事务，只读；缺少条目仍然报错。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持既有表名、键和缺值语义；不要因数据缺失自动补经验。

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;

final class MonsterXpConfiguration {
  private MonsterXpConfiguration() {}

  static boolean flag(String wanted, String fallback) {
    String value = wanted != null && !wanted.isBlank() ? wanted : fallback;
    if (value.equalsIgnoreCase("true") || value.equals("1")) {
      return true;
    }
    if (value.equalsIgnoreCase("false") || value.equals("0")) {
      return false;
    }
    throw new IllegalArgumentException("Invalid configured boolean: " + value);
  }

  static String setting(Connection connection, String key) throws SQLException {
    try (var query = connection.prepareStatement("SELECT value FROM monster_exp_setting WHERE key=?")) {
      query.setString(1, key);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing monster XP setting " + key);
        }
        return rows.getString(1);
      }
    }
  }

  static double number(Connection connection, String key) throws SQLException {
    double value = Double.parseDouble(setting(connection, key));
    if (!Double.isFinite(value)) {
      throw new IllegalStateException("Nonfinite XP setting");
    }
    return value;
  }

  static double multiplier(Connection connection, String kind, String name) throws SQLException {
    String sql = "SELECT multiplier FROM monster_exp_multiplier WHERE kind=? AND name=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, kind);
      query.setString(2, name);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing monster XP multiplier " + kind + "/" + name);
        }
        return rows.getDouble(1);
      }
    }
  }

  private static double baseExperience(Connection connection, QuestRulesDao.Value npc, int level)
      throws SQLException {
    String given = npc.child("DefaultStatus").pairs().get("Exp");
    if (given != null) {
      return Double.parseDouble(given);
    }
    long base;
    try (var query = connection.prepareStatement("SELECT base_exp FROM monster_exp_curve WHERE level=?")) {
      query.setInt(1, level);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing NPC XP level " + level);
        }
        base = rows.getLong(1);
      }
    }
    String rank = npc.value("Rank");
    double byClass = multiplier(connection, "CLASS", npc.value("ClassType"));
    double byRank = multiplier(connection, "RANK", rank.isBlank() ? "NORMAL" : rank);
    return (double) base * (byClass * byRank);
  }

  private static double levelRate(Connection connection, int difference) throws SQLException {
    String sql = "SELECT slope,intercept FROM monster_exp_level_diff WHERE ? BETWEEN min_difference AND max_difference";
    double rate;
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, difference);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing XP level-difference rule");
        }
        rate = rows.getDouble(1) * (double) difference + rows.getDouble(2);
        if (rows.next()) {
          throw new IllegalStateException("Overlapping XP level-difference rules");
        }
      }
    }
    return Math.max(number(connection, "rate_min"), Math.min(number(connection, "rate_max"), rate));
  }

  static long amount(Connection connection, QuestRulesDao.Value npc, int npcLevel, int difference,
      double bonus, boolean playerDead) throws SQLException {
    double base = baseExperience(connection, npc, npcLevel);
    if (!Double.isFinite(base) || base < 0.0) {
      throw new IllegalStateException("Invalid NPC XP value");
    }
    double rate = levelRate(connection, difference);
    double deadRate = playerDead ? number(connection, "dead_player_rate") : 1.0;
    double amount = Math.floor(base) * rate * (1.0 + bonus) * deadRate;
    if (!Double.isFinite(amount) || amount < 0.0) {
      throw new IllegalStateException("Invalid final monster XP");
    }
    if (amount == 0.0) {
      return 0L;
    }
    return (long) Math.max(number(connection, "grant_min"),
        Math.min(number(connection, "grant_max"), Math.floor(amount)));
  }
}
