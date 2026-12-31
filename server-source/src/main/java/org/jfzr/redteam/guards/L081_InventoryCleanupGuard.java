/* 【模块职责】提供库存全量删除时的附属表幂等清理与事务化按页签/未穿戴隔离的安全槽位写入胶囊。
 * 【上游入口与下游输出】供 InventoryActionDao.remove 与遗留 InventoryDao.put 接线调用；读写 character_inventory 及各物品附属表。
 * 【线程模型与不变量】cleanupAllAuxTablesInTx 在调用方事务内执行且先查 sqlite_master；putScopedSlot 强制 WriteTxn 并限定 tab 与 equipped=0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改附属表清单或 SQL 过滤条件后，运行 org.jfzr.redteam.race.EnhanceReidentifyRaceTest 验证 5B/5C。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.WriteTxn;

public final class L081_InventoryCleanupGuard {
  private static final String[][] AUX_BY_ID = {
    {"equipment_instance_status", "DELETE FROM equipment_instance_status WHERE instance_id = ?"},
    {"economy_enhance_pity", "DELETE FROM economy_enhance_pity WHERE instance_id = ?"},
    {"p3_dye", "DELETE FROM p3_dye WHERE instance = ?"},
    {"character_item_enchants", "DELETE FROM character_item_enchants WHERE inventory_id = ?"}
  };

  private static final String[][] AUX_BY_OWNER = {
    {
      "pending_reidentify_options",
      "DELETE FROM pending_reidentify_options WHERE character_id = ? AND instance_id = ?"
    },
    {
      "solo_enhance_blessing",
      "DELETE FROM solo_enhance_blessing WHERE character_id = ? AND instance_id = ?"
    },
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

  private L081_InventoryCleanupGuard() {}

  /**
   * Idempotently removes all auxiliary rows tied to an inventory instance inside an active
   * transaction. Checks {@code sqlite_master} before touching each table so minimal schemas never
   * fail with {@code no such table}.
   */
  public static int cleanupAllAuxTablesInTx(Connection conn, long characterId, long inventoryId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0L || inventoryId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid cleanup target: characterId=" + characterId + ", inventoryId=" + inventoryId);
    }
    int deleted = 0;
    for (String[] spec : AUX_BY_ID) {
      if (TradeModels.tableExists(conn, spec[0])) {
        deleted += executeDeleteById(conn, spec[1], inventoryId);
      }
    }
    for (String[] spec : AUX_BY_OWNER) {
      if (TradeModels.tableExists(conn, spec[0])) {
        deleted += executeDeleteByOwner(conn, spec[1], characterId, inventoryId);
      }
    }
    return deleted;
  }

  /**
   * Atomically replaces an unequipped item in a single {@code (character_id, tab, slot_index)}
   * cell inside a {@link WriteTxn}, preserving all other tabs and equipped items and cleaning up
   * auxiliary rows of any overwritten unequipped row.
   */
  public static long putScopedSlot(
      Database db,
      long characterId,
      int tab,
      int slotIndex,
      long itemSerial,
      long itemSerialHi,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount) {
    Objects.requireNonNull(db, "db");
    validatePutArgs(characterId, tab, slotIndex, itemId, durability, stackCount);
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      long insertedId =
          putScopedSlotInTx(
              conn,
              characterId,
              tab,
              slotIndex,
              itemSerial,
              itemSerialHi,
              itemId,
              itemRowId,
              grade,
              durability,
              stackCount);
      tx.commit();
      return insertedId;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Scoped inventory write rolled back: character="
              + characterId
              + ", tab="
              + tab
              + ", slot="
              + slotIndex,
          failure);
    }
  }

  /** In-transaction implementation of {@link #putScopedSlot}. */
  public static long putScopedSlotInTx(
      Connection conn,
      long characterId,
      int tab,
      int slotIndex,
      long itemSerial,
      long itemSerialHi,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    validatePutArgs(characterId, tab, slotIndex, itemId, durability, stackCount);
    List<Long> existingIds = findScopedUnequippedIds(conn, characterId, tab, slotIndex);
    for (long existingId : existingIds) {
      cleanupAllAuxTablesInTx(conn, characterId, existingId);
    }
    deleteScopedUnequipped(conn, characterId, tab, slotIndex);
    return insertScopedUnequipped(
        conn,
        characterId,
        tab,
        slotIndex,
        itemSerial,
        itemSerialHi,
        itemId,
        itemRowId,
        grade,
        durability,
        stackCount);
  }

  private static void validatePutArgs(
      long characterId,
      int tab,
      int slotIndex,
      String itemId,
      double durability,
      int stackCount) {
    if (characterId <= 0L || tab < 0 || slotIndex < 0) {
      throw new IllegalArgumentException(
          "Invalid slot coordinates: characterId="
              + characterId
              + ", tab="
              + tab
              + ", slot="
              + slotIndex);
    }
    if (itemId == null || itemId.isBlank() || stackCount <= 0 || !Double.isFinite(durability)) {
      throw new IllegalArgumentException("Invalid inventory item payload for itemId=" + itemId);
    }
  }

  private static List<Long> findScopedUnequippedIds(
      Connection conn, long characterId, int tab, int slotIndex) throws SQLException {
    String sql =
        "SELECT id FROM character_inventory "
            + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0";
    List<Long> ids = new ArrayList<>();
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, tab);
      query.setInt(3, slotIndex);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getLong(1));
        }
      }
    }
    return ids;
  }

  private static void deleteScopedUnequipped(
      Connection conn, long characterId, int tab, int slotIndex) throws SQLException {
    String sql =
        "DELETE FROM character_inventory "
            + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0";
    try (PreparedStatement delete = conn.prepareStatement(sql)) {
      delete.setLong(1, characterId);
      delete.setInt(2, tab);
      delete.setInt(3, slotIndex);
      delete.executeUpdate();
    }
  }

  private static long insertScopedUnequipped(
      Connection conn,
      long characterId,
      int tab,
      int slotIndex,
      long itemSerial,
      long itemSerialHi,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory ("
            + "character_id, slot_key, slot_index, item_serial, item_serial_hi, "
            + "item_id, item_row_id, grade, durability, stack_count, equipped, tab"
            + ") VALUES (?,?,?,?,?,?,?,?,?,?,0,?)";
    try (PreparedStatement insert = conn.prepareStatement(sql)) {
      insert.setLong(1, characterId);
      insert.setInt(2, InventoryDao.SLOT_KEY_BASE + slotIndex);
      insert.setInt(3, slotIndex);
      insert.setLong(4, itemSerial);
      insert.setLong(5, itemSerialHi);
      insert.setString(6, itemId);
      insert.setLong(7, itemRowId);
      insert.setString(8, grade == null ? "LOW" : grade);
      insert.setDouble(9, durability);
      insert.setInt(10, stackCount);
      insert.setInt(11, tab);
      if (insert.executeUpdate() != 1) {
        throw new SQLException("Scoped inventory insert did not write exactly one row");
      }
    }
    try (PreparedStatement query = conn.prepareStatement("SELECT last_insert_rowid()");
        ResultSet rows = query.executeQuery()) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }

  private static int executeDeleteById(Connection conn, String sql, long inventoryId)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, inventoryId);
      return stmt.executeUpdate();
    }
  }

  private static int executeDeleteByOwner(
      Connection conn, String sql, long characterId, long inventoryId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, inventoryId);
      return stmt.executeUpdate();
    }
  }
}
