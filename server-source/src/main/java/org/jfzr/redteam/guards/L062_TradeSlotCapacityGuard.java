/* 【模块职责】为交易接收格位规划提供基于角色真实已解锁容量的动态槽位分配守卫胶囊。
 * 【上游入口与下游输出】供 StockTradeSettlement 接线调用；下游校验 inventory_tab_map 并查询 InventoryCapacityDao。
 * 【线程模型与不变量】无状态纯静态方法，复用调用方数据库事务连接；绝不返回超出 [0, cap) 的锁定槽位，不修改传入集合。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 org.jfzr.redteam.fuzz.InventorySlotOverflowFuzzTest 验证 24/64 双边界。
 */
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.economy.TradeModels;

public final class L062_TradeSlotCapacityGuard {
  private L062_TradeSlotCapacityGuard() {}

  public static int nextUnusedSlotWithinUnlockedCapacity(
      Connection connection, long recipientId, int tab, Set<Integer> used) throws SQLException {
    validateInputs(connection, recipientId, tab, used);
    int capacity = resolveUnlockedCapacity(connection, recipientId, tab);
    if (capacity <= 0) {
      return -1;
    }
    for (int slot = 0; slot < capacity; slot++) {
      if (!used.contains(slot)) {
        return slot;
      }
    }
    return -1;
  }

  public static int resolveUnlockedCapacity(Connection connection, long recipientId, int tab)
      throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("Database connection must not be null");
    }
    if (recipientId <= 0L) {
      throw new IllegalArgumentException("Invalid recipientId: " + recipientId);
    }
    if (tab < 0) {
      throw new IllegalArgumentException("Invalid inventory tab: " + tab);
    }
    if (!TradeModels.tableExists(connection, "inventory_tab_map")) {
      return InventoryDao.SLOT_COUNT;
    }
    requireValidTab(connection, tab);
    try {
      return Math.max(0, InventoryCapacityDao.capacity(connection, recipientId, tab));
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (IllegalArgumentException invalidArg) {
      throw invalidArg;
    } catch (Exception failure) {
      throw new SQLException("Failed to resolve unlocked inventory capacity", failure);
    }
  }

  private static void validateInputs(
      Connection connection, long recipientId, int tab, Set<Integer> used) {
    if (connection == null) {
      throw new IllegalArgumentException("Database connection must not be null");
    }
    if (recipientId <= 0L) {
      throw new IllegalArgumentException("Invalid recipientId: " + recipientId);
    }
    if (tab < 0) {
      throw new IllegalArgumentException("Invalid inventory tab: " + tab);
    }
    if (used == null) {
      throw new IllegalArgumentException("Used slot set must not be null");
    }
  }

  private static void requireValidTab(Connection connection, int tab) throws SQLException {
    String sql = "SELECT 1 FROM inventory_tab_map WHERE tab_value = ? AND code <> 'PENDING'";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, tab);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown or pending inventory tab: " + tab);
        }
      }
    }
  }
}
