// 【模块职责】只读奖励表中的带浮点后缀数值，以及一个已知角色的金币余额。
// 【上游入口与下游输出】结算卡与怪物掉落使用同一参数绑定 SQL；保留各域原先的缺失提示。
// 【线程模型与不变量】调用者拥有连接与事务；不缓存、不写余额，不合并两套不同的范围规则。
// 【安全修改指南】接触掉落概率和数值时用原版表核对；单人/组队、选卡和地面拾取边界不得混用。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;

final class RewardInputs {
  private RewardInputs() {}

  static double number(String raw, double defaultValue) {
    if (raw == null || raw.isBlank()) {
      return defaultValue;
    }
    return Double.parseDouble(raw.trim().replaceAll("[fFdD]$", ""));
  }

  static long gold(Connection connection, long characterId, String missingOwner) throws SQLException {
    try (var query = connection.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException(missingOwner);
        }
        return rows.getLong(1);
      }
    }
  }
}
