// 【模块职责】在已开启的强化事务中读取祝福次数并扣减材料栈。
// 【上游入口与下游输出】EnhanceSync 传入拥有者、背包行和现用连接，返回读数或写入结果。
// 【线程模型与不变量】不新开连接或提交，扣栈时保留原数量并发条件。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证满栈删除、部分扣除与失败回滚，勿改游戏强化率。

package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

final class EnhanceInventoryWrites {
  private EnhanceInventoryWrites() {}

  static int readMisses(Connection conn, long itemId, long owner) throws SQLException {
    String sql = "SELECT misses FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, itemId);
      ps.setLong(2, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static void decrementStack(Connection conn, long owner, long id, int stack, int used)
      throws SQLException {
    if (used < 1 || stack < used) {
      throw new IllegalArgumentException("Invalid stack decrement: stack=" + stack + ", used=" + used);
    }
    String sql = stack == used
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?"
        : "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=? AND character_id=? AND stack_count=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (stack == used) {
        ps.setLong(1, id);
        ps.setLong(2, owner);
        ps.setInt(3, stack);
      } else {
        ps.setInt(1, used);
        ps.setLong(2, id);
        ps.setLong(3, owner);
        ps.setInt(4, stack);
      }
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Enhance material stack changed concurrently");
      }
    }
  }

  static void updateOne(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      if (ps.executeUpdate() != 1) {
        throw new SQLException("The rune upgrade write did not update exactly one row");
      }
    }
  }
}
