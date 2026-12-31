// 【模块职责】提供整格出售后的 6 张扩展附属表原子清理胶囊与孤儿行审计计数，防止保险库回购触发唯一约束锁死。
// 【上游入口与下游输出】由 TownShopSync.updateSoldInventory 与 InventoryActionDao.deleteItemAuxRowsInTx 在既有写事务内调用；操作 6 张扩展表。
// 【线程模型与不变量】无状态纯静态工具；必须在调用方 BEGIN IMMEDIATE 事务内且完成快照捕获之后、仅整格移除时执行。
// 【安全修改指南】增删扩展属性表时须与 DisassembleService.cleanupExtendedAttributes 及 SalvageVaultSnapshot 同步并运行 L080SellAuxCleanupGuardTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;

/**
 * 零冲突即插即用防御胶囊：在整格出售事务内按表存在性守卫原子清理 6 张扩展附属表，
 * 完全对齐 {@code DisassembleService.cleanupExtendedAttributes} 的清理清单。
 */
public final class L080SellAuxCleanupGuard {
  private static final String ENCHANTS_TABLE = "character_item_enchants";
  private static final String DELETE_ENCHANTS_SQL =
      "DELETE FROM character_item_enchants WHERE inventory_id = ?";

  private static final String[][] OWNED_DELETE_SPECS = {
    {
      "p12_item_jewel_sockets",
      "DELETE FROM p12_item_jewel_sockets WHERE character_id = ? AND item_row_id = ?"
    },
    {
      "p12_item_star_engrave",
      "DELETE FROM p12_item_star_engrave WHERE character_id = ? AND item_row_id = ?"
    },
    {
      "p12_item_star_engrave_pieces",
      "DELETE FROM p12_item_star_engrave_pieces WHERE character_id = ? AND item_row_id = ?"
    },
    {
      "p12_base_status_state",
      "DELETE FROM p12_base_status_state WHERE character_id = ? AND instance_id = ?"
    },
    {
      "p12_dice_reforge_state",
      "DELETE FROM p12_dice_reforge_state WHERE character_id = ? AND instance_id = ?"
    }
  };

  private static final String[][] ORPHAN_COUNT_SPECS = {
    {"character_item_enchants", "SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id = ?"},
    {"p12_item_jewel_sockets", "SELECT COUNT(*) FROM p12_item_jewel_sockets WHERE item_row_id = ?"},
    {"p12_item_star_engrave", "SELECT COUNT(*) FROM p12_item_star_engrave WHERE item_row_id = ?"},
    {
      "p12_item_star_engrave_pieces",
      "SELECT COUNT(*) FROM p12_item_star_engrave_pieces WHERE item_row_id = ?"
    },
    {"p12_base_status_state", "SELECT COUNT(*) FROM p12_base_status_state WHERE instance_id = ?"},
    {"p12_dice_reforge_state", "SELECT COUNT(*) FROM p12_dice_reforge_state WHERE instance_id = ?"}
  };

  private L080SellAuxCleanupGuard() {}

  /**
   * 在调用方既有的 {@code BEGIN IMMEDIATE} 事务内清理指定物品实例的 6 张扩展附属表。
   * 仅应在整格移除（{@code count == n}）且回购/保险库快照捕获完成后调用。
   */
  public static int cleanupExtendedAuxRowsInTx(
      Connection connection, long characterId, long instanceId) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    if (characterId <= 0 || instanceId <= 0) {
      throw new IllegalArgumentException(
          "Invalid cleanup target: characterId=" + characterId + ", instanceId=" + instanceId);
    }
    int deleted = deleteByInstanceIfPresent(connection, ENCHANTS_TABLE, DELETE_ENCHANTS_SQL, instanceId);
    for (String[] spec : OWNED_DELETE_SPECS) {
      deleted += deleteOwnedIfPresent(connection, spec[0], spec[1], characterId, instanceId);
    }
    return deleted;
  }

  /**
   * 审计指定物品实例在 6 张扩展附属表中的残留孤儿行数，供回归测试断言售出后严格为 0。
   */
  public static long countOrphanAuxRows(Connection connection, long instanceId) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    if (instanceId <= 0) {
      throw new IllegalArgumentException("Invalid instanceId: " + instanceId);
    }
    long total = 0L;
    for (String[] spec : ORPHAN_COUNT_SPECS) {
      total += countRowsIfPresent(connection, spec[0], spec[1], instanceId);
    }
    return total;
  }

  private static int deleteByInstanceIfPresent(
      Connection connection, String table, String sql, long instanceId) throws SQLException {
    if (!TradeModels.tableExists(connection, table)) {
      return 0;
    }
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, instanceId);
      return stmt.executeUpdate();
    }
  }

  private static int deleteOwnedIfPresent(
      Connection connection, String table, String sql, long characterId, long instanceId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, table)) {
      return 0;
    }
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, instanceId);
      return stmt.executeUpdate();
    }
  }

  private static long countRowsIfPresent(
      Connection connection, String table, String sql, long instanceId) throws SQLException {
    if (!TradeModels.tableExists(connection, table)) {
      return 0L;
    }
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, instanceId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
