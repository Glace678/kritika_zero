/* 【模块职责】提供背包丢弃 stack_count CAS 校验、全量丢弃附属表同事务级联清理及合并托管元数据清理守卫。
 * 【上游入口与下游输出】供 InventoryActionDao.updateDiscardedStack 与 TradeSettlement.restoreEscrowedItem 接线调用，读写 character_inventory 及各附属/托管快照表。
 * 【线程模型与不变量】所有写入均在调用方活动事务内执行；CAS 影响行数非 1 立即抛出异常回滚，可选附属表按 sqlite_master 存在性安全跳过。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更附属表或托管快照表清单后同步更新本类并运行 TradeDoubleSpendRaceTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;

public final class L076DiscardCleanupGuard {
  private static final String[][] AUX_BY_ROW_ID = {
    {"equipment_instance_status", "DELETE FROM equipment_instance_status WHERE instance_id = ?"},
    {"p3_dye", "DELETE FROM p3_dye WHERE instance = ?"},
    {"character_item_enchants", "DELETE FROM character_item_enchants WHERE inventory_id = ?"},
    {"economy_enhance_pity", "DELETE FROM economy_enhance_pity WHERE instance_id = ?"}
  };

  private static final String[][] AUX_BY_CHARACTER_AND_ROW = {
    {"solo_enhance_blessing", "DELETE FROM solo_enhance_blessing WHERE character_id = ? AND instance_id = ?"},
    {"p12_item_jewel_sockets", "DELETE FROM p12_item_jewel_sockets WHERE character_id = ? AND item_row_id = ?"},
    {"p12_item_star_engrave", "DELETE FROM p12_item_star_engrave WHERE character_id = ? AND item_row_id = ?"},
    {
      "p12_item_star_engrave_pieces",
      "DELETE FROM p12_item_star_engrave_pieces WHERE character_id = ? AND item_row_id = ?"
    },
    {"p12_base_status_state", "DELETE FROM p12_base_status_state WHERE character_id = ? AND instance_id = ?"},
    {"p12_dice_reforge_state", "DELETE FROM p12_dice_reforge_state WHERE character_id = ? AND instance_id = ?"}
  };

  private static final String[] ESCROW_SNAPSHOT_TABLES = {
    "economy_escrow_enchants",
    "economy_escrow_pity",
    "economy_escrow_dye",
    "economy_escrow_instance_status",
    "economy_escrow_jewel_sockets",
    "economy_escrow_star_engrave",
    "economy_escrow_star_engrave_pieces",
    "economy_escrow_base_status",
    "economy_escrow_dice_reforge"
  };

  private static final String LEGACY_ESCROW_METADATA_TABLE = "escrow_item_metadata";

  private L076DiscardCleanupGuard() {}

  /**
   * 在当前事务内按 stack_count CAS 执行丢弃；当 remaining == 0 时同事务级联清理全部物品附属表。
   *
   * @param tab 页签编码（如 NORMAL_TAB）或非负整数字符串（如 "0"）
   * @return 全量丢弃时返回已清理的附属表行数；部分丢弃返回 0
   */
  public static int discardWithCasAndAuxCleanup(
      Connection conn,
      long characterId,
      String tab,
      long rowId,
      int expectedStack,
      int remaining)
      throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    int resolvedTab = resolveTabNumber(conn, tab);
    return discardWithCasAndAuxCleanup(conn, characterId, resolvedTab, rowId, expectedStack, remaining);
  }

  /**
   * 在当前事务内按 stack_count CAS 执行丢弃（数值页签重载，供 InventoryActionDao 直接单行接线）。
   */
  public static int discardWithCasAndAuxCleanup(
      Connection conn,
      long characterId,
      int tab,
      long rowId,
      int expectedStack,
      int remaining)
      throws SQLException {
    validateDiscardArgs(conn, characterId, tab, rowId, expectedStack, remaining);
    int updated = executeStackCas(conn, characterId, tab, rowId, expectedStack, remaining);
    if (updated != 1) {
      throw new IllegalStateException(
          "Discard stack_count CAS conflict: rowId="
              + rowId
              + ", expectedStack="
              + expectedStack
              + ", remaining="
              + remaining);
    }
    if (remaining > 0) {
      return 0;
    }
    return deleteItemAuxRowsInTx(conn, characterId, rowId);
  }

  /**
   * 供 TradeSettlement.restoreEscrowedItem 在托管堆叠完全合并后同事务清理残留托管元数据快照。
   *
   * @return 清理的元数据总行数
   */
  public static int discardMergedEscrowMetadata(Connection conn, String tradeId, long itemUid)
      throws SQLException {
    if (conn == null || tradeId == null || tradeId.isBlank() || itemUid <= 0L) {
      throw new IllegalArgumentException(
          "Invalid escrow metadata cleanup args: tradeId=" + tradeId + ", itemUid=" + itemUid);
    }
    int cleaned = 0;
    for (String table : ESCROW_SNAPSHOT_TABLES) {
      if (tableExists(conn, table)) {
        cleaned += deleteSingleLongKey(conn, "DELETE FROM " + table + " WHERE item_uid = ?", itemUid);
      }
    }
    if (tableExists(conn, LEGACY_ESCROW_METADATA_TABLE)) {
      cleaned += deleteLegacyEscrowMetadata(conn, tradeId, itemUid);
    }
    return cleaned;
  }

  private static void validateDiscardArgs(
      Connection conn, long characterId, int tab, long rowId, int expectedStack, int remaining) {
    if (conn == null || characterId <= 0L || tab < 0 || rowId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid discard target: characterId=" + characterId + ", tab=" + tab + ", rowId=" + rowId);
    }
    if (expectedStack <= 0 || remaining < 0 || remaining >= expectedStack) {
      throw new IllegalArgumentException(
          "Invalid discard stack transition: expectedStack="
              + expectedStack
              + ", remaining="
              + remaining);
    }
  }

  private static int resolveTabNumber(Connection conn, String tab) throws SQLException {
    if (tab == null || tab.isBlank()) {
      throw new IllegalArgumentException("Inventory tab must not be blank");
    }
    String trimmed = tab.trim();
    if (isAsciiDigits(trimmed)) {
      return Integer.parseInt(trimmed);
    }
    if (!tableExists(conn, "inventory_tab_map")) {
      throw new IllegalArgumentException("Unknown inventory tab without tab map: " + trimmed);
    }
    String sql = "SELECT tab_value FROM inventory_tab_map WHERE code = ? AND code <> 'PENDING'";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, trimmed);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown inventory tab: " + trimmed);
        }
        return rows.getInt(1);
      }
    }
  }

  private static boolean isAsciiDigits(String value) {
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch < '0' || ch > '9') {
        return false;
      }
    }
    return !value.isEmpty();
  }

  private static int executeStackCas(
      Connection conn, long characterId, int tab, long rowId, int expectedStack, int remaining)
      throws SQLException {
    if (remaining == 0) {
      String deleteSql =
          "DELETE FROM character_inventory "
              + "WHERE id = ? AND character_id = ? AND tab = ? AND equipped = 0 AND stack_count = ?";
      try (PreparedStatement stmt = conn.prepareStatement(deleteSql)) {
        stmt.setLong(1, rowId);
        stmt.setLong(2, characterId);
        stmt.setInt(3, tab);
        stmt.setInt(4, expectedStack);
        return stmt.executeUpdate();
      }
    }
    String updateSql =
        "UPDATE character_inventory SET stack_count = ? "
            + "WHERE id = ? AND character_id = ? AND tab = ? AND equipped = 0 AND stack_count = ?";
    try (PreparedStatement stmt = conn.prepareStatement(updateSql)) {
      stmt.setInt(1, remaining);
      stmt.setLong(2, rowId);
      stmt.setLong(3, characterId);
      stmt.setInt(4, tab);
      stmt.setInt(5, expectedStack);
      return stmt.executeUpdate();
    }
  }

  private static int deleteItemAuxRowsInTx(Connection conn, long characterId, long rowId)
      throws SQLException {
    int deleted = 0;
    for (String[] spec : AUX_BY_ROW_ID) {
      if (tableExists(conn, spec[0])) {
        deleted += deleteSingleLongKey(conn, spec[1], rowId);
      }
    }
    for (String[] spec : AUX_BY_CHARACTER_AND_ROW) {
      if (tableExists(conn, spec[0])) {
        deleted += deleteCharacterAndRowKey(conn, spec[1], characterId, rowId);
      }
    }
    return deleted;
  }

  private static int deleteLegacyEscrowMetadata(Connection conn, String tradeId, long itemUid)
      throws SQLException {
    Set<String> columns = readTableColumns(conn, LEGACY_ESCROW_METADATA_TABLE);
    if (columns.contains("trade_id") && columns.contains("item_uid")) {
      String sql = "DELETE FROM escrow_item_metadata WHERE trade_id = ? AND item_uid = ?";
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setString(1, tradeId);
        stmt.setLong(2, itemUid);
        return stmt.executeUpdate();
      }
    }
    if (columns.contains("item_uid")) {
      return deleteSingleLongKey(conn, "DELETE FROM escrow_item_metadata WHERE item_uid = ?", itemUid);
    }
    return 0;
  }

  private static Set<String> readTableColumns(Connection conn, String tableName) throws SQLException {
    Set<String> columns = new HashSet<>();
    try (PreparedStatement query = conn.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        columns.add(rows.getString("name"));
      }
    }
    return columns;
  }

  private static int deleteSingleLongKey(Connection conn, String sql, long key) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, key);
      return stmt.executeUpdate();
    }
  }

  private static int deleteCharacterAndRowKey(
      Connection conn, String sql, long characterId, long rowId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, rowId);
      return stmt.executeUpdate();
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }
}
