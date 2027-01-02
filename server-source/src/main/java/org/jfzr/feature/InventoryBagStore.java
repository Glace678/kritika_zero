// 【模块职责】管理格位、背包读取与移动。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.economy.TradeModels;
import org.jfzr.util.SlotKey;

final class InventoryBagStore {
  static FeatureDb.SlotMove swapSlots(
      FeatureDb owner, long character, int tab, int sourceSlot, int targetSlot) {
    try (Connection connection = owner.db.open()) {
      return SqliteTx.withTransaction(connection,
          write -> swapSlotRows(write, character, tab, sourceSlot, targetSlot));
    } catch (IllegalArgumentException invalidSlot) {
      throw invalidSlot;
    } catch (Exception failure) {
      throw new IllegalStateException("Inventory move failed", failure);
    }
  }

  private static void requireTab(Connection connection, int tab) throws java.sql.SQLException {
    String sql = "SELECT 1 FROM inventory_tab_map WHERE tab_value=? AND code<>'PENDING'";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, tab);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown inventory tab");
        }
      }
    }
  }

  private static boolean hasGameCharacterDeleteAt(Connection connection)
      throws java.sql.SQLException {
    try (var query = connection.prepareStatement("PRAGMA table_info(game_character)");
        var rows = query.executeQuery()) {
      while (rows.next()) {
        if ("delete_at".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static void requireActiveCharacter(Connection connection, long character)
      throws java.sql.SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      return;
    }
    String filter = hasGameCharacterDeleteAt(connection) ? " AND COALESCE(delete_at, '') = ''" : "";
    String sql = "SELECT 1 FROM game_character WHERE id=?" + filter + " LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Inactive or unknown character: " + character);
        }
      }
    }
  }

  private static FeatureDb.SlotMove swapSlotRows(Connection connection, long character, int tab,
      int sourceSlot, int targetSlot) throws Exception {
    requireActiveCharacter(connection, character);
    requireTab(connection, tab);
    int capacity = InventoryCapacityDao.capacity(connection, character, tab);
    if (sourceSlot < 0 || targetSlot < 0 || sourceSlot >= capacity || targetSlot >= capacity) {
      throw new IllegalArgumentException("Inventory slot outside capacity");
    }
    var source = inventoryAt(connection, character, tab, sourceSlot);
    if (source == null) {
      throw new IllegalArgumentException("Inventory source slot is empty");
    }
    var target = inventoryAt(connection, character, tab, targetSlot);
    if (sourceSlot == targetSlot) {
      return new FeatureDb.SlotMove(source, target, source, target);
    }
    String updateSql = "UPDATE character_inventory SET slot_index=?,slot_key=?"
        + " WHERE id=? AND character_id=? AND tab=? AND equipped=0";
    try (var move = connection.prepareStatement(updateSql)) {
      moveToSlot(move, targetSlot, source.id(), character, tab);
      if (target != null) {
        moveToSlot(move, sourceSlot, target.id(), character, tab);
      }
    }
    return new FeatureDb.SlotMove(source, target,
        inventoryAt(connection, character, tab, sourceSlot), inventoryAt(connection, character, tab, targetSlot));
  }

  static void moveToSlot(
      PreparedStatement move, int slot, long id, long character, int tab)
      throws java.sql.SQLException {
    move.setInt(1, slot);
    move.setInt(2, SlotKey.of(slot));
    move.setLong(3, id);
    move.setLong(4, character);
    move.setInt(5, tab);
    if (move.executeUpdate() != 1) {
      throw new IllegalStateException("Inventory slot move did not affect expected row");
    }
  }

  private static final String BAG_ROWS =
      "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice FROM character_inventory";

  private static FeatureDb.InvRow bagRow(ResultSet row) throws java.sql.SQLException {
    return new FeatureDb.InvRow(row.getLong(1), row.getInt(2), row.getInt(3), row.getLong(4),
        row.getString(5), row.getInt(6), row.getInt(7) != 0, row.getString(8));
  }

  static FeatureDb.InvRow inventoryAt(Connection connection, long character, int tab, int slot)
      throws Exception {
    String sql = BAG_ROWS + " WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      query.setInt(2, tab);
      query.setInt(3, slot);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        var item = bagRow(rows);
        if (rows.next()) {
          throw new IllegalStateException("Duplicate items in the same inventory tab/slot");
        }
        return item;
      }
    }
  }

  record CreditItem(int tab, int stackCap) {}

  static CreditItem itemForCredit(Connection db, long itemRow) throws java.sql.SQLException {
    String sql = """
        SELECT m.tab_value,i.MaxStackCount FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab
        WHERE i.row_id=? AND m.code<>'PENDING'
        """;
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, itemRow);
      try (var rows = query.executeQuery()) {
        if (rows.next()) {
          return new CreditItem(rows.getInt(1), Math.max(1, rows.getInt(2)));
        }
        throw new IllegalStateException("No verified inventory tab for item " + itemRow);
      }
    }
  }

  static String itemTab(FeatureDb owner, long itemRow) {
    try (var connection = owner.db.open();
        var query = connection.prepareStatement("SELECT InventoryTab FROM ItemInfo WHERE row_id=?")) {
      query.setLong(1, itemRow);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("Cannot read inventory tab for item row " + itemRow, failure);
    }
  }

  static List<FeatureDb.InvRow> inventory(FeatureDb owner, long character) {
    String sql = BAG_ROWS + " WHERE character_id=? ORDER BY slot_index";
    try (var connection = owner.db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      try (var rows = query.executeQuery()) {
        var items = new ArrayList<FeatureDb.InvRow>();
        while (rows.next()) {
          items.add(bagRow(rows));
        }
        return items;
      }
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("读取背包失败", failure);
    }
  }

  static int usedSlots(FeatureDb owner, long usedSlotsId) {
    try (Connection connection = owner.db.open();
        PreparedStatement findCharacterInventory = connection.prepareStatement(
            "SELECT count(*) FROM character_inventory WHERE character_id=? AND slot_index >="
            + " 0");) {
      findCharacterInventory.setLong(1, usedSlotsId);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u7edf\u8ba1\u80cc\u5305\u5931\u8d25", currentFailure);
    }
  }

  static int maxStack(FeatureDb owner, long itemRow) {
    try (Connection db = owner.db.open();
        var query = db.prepareStatement("SELECT MaxStackCount FROM ItemInfo WHERE row_id=?")) {
      query.setLong(1, itemRow);
      try (var rows = query.executeQuery()) {
        return rows.next() ? Math.max(1, rows.getInt(1)) : 1;
      }
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("Cannot read preview stack cap for item row " + itemRow, failure);
    }
  }

  static int freeSlot(Connection db, long characterId, int tab) throws Exception {
    int capacity = InventoryCapacityDao.capacity(db, characterId, tab);
    var occupied = new java.util.BitSet(capacity);
    String sql = "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=?"
        + " AND equipped=0 AND slot_index >= 0";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, tab);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          int slot = rows.getInt(1);
          if (slot >= 0 && slot < capacity) {
            occupied.set(slot);
          }
        }
      }
    }
    int first = occupied.nextClearBit(0);
    return first < capacity ? first : -1;
  }

  static long nextSerial(Connection connection) throws Exception {
    return InventorySerialAllocator.nextLowSerial(connection);
  }
}
