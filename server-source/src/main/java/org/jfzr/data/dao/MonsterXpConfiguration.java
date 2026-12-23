// 【模块职责】读取怪物经验策略开关、倍率和数值设置。
// 【上游入口与下游输出】MonsterExperienceDao 传入同一数据库连接，读取原配置值。
// 【线程模型与不变量】复用调用方事务，只读；缺少条目仍然报错。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持既有表名、键和缺值语义；不要因数据缺失自动补经验。

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

final class MonsterXpConfiguration {
  private MonsterXpConfiguration() {}

  static boolean flag(String flagKey, String inputFlagKey) {
    String text = flagKey != null && !flagKey.isBlank() ? flagKey : inputFlagKey;
    if (text.equalsIgnoreCase("true") || text.equals("1")) {
      return true;
    }
    if (text.equalsIgnoreCase("false") || text.equals("0")) {
      return false;
    }
    throw new IllegalArgumentException("Invalid configured boolean: " + text);
  }

  static String setting(Connection connection, String settingKey) throws SQLException {
    String text;
    try (PreparedStatement findMonsterExpSetting =
        connection.prepareStatement("SELECT value FROM monster_exp_setting WHERE key=?")) {
      findMonsterExpSetting.setString(1, settingKey);

      try (ResultSet rows = findMonsterExpSetting.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing monster XP setting " + settingKey);
        }

        text = rows.getString(1);
      }
    }

    return text;
  }

  static double number(Connection connection, String numberKey) throws SQLException {
    double doubleValue = Double.parseDouble(setting(connection, numberKey));
    if (!Double.isFinite(doubleValue)) {
      throw new IllegalStateException("Nonfinite XP setting");
    }
    return doubleValue;
  }

  static double multiplier(
      Connection connection, String multiplierKey, String inputMultiplierKey) throws SQLException {
    double currentAmount;
    try (PreparedStatement findMonsterExpMultiplier =
        connection.prepareStatement(
            "SELECT multiplier FROM monster_exp_multiplier WHERE kind=? AND name=?")) {
      findMonsterExpMultiplier.setString(1, multiplierKey);
      findMonsterExpMultiplier.setString(2, inputMultiplierKey);

      try (ResultSet rows = findMonsterExpMultiplier.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException(
              "Missing monster XP multiplier " + multiplierKey + "/" + inputMultiplierKey);
        }

        currentAmount = rows.getDouble(1);
      }
    }

    return currentAmount;
  }
}
