/* 【模块职责】处理库存重排与删除。
 * 【上游入口与下游输出】InventoryActions 提供角色、包裹以及槽数据，更新 character_inventory。
 * 【线程模型与不变量】同一事务验证槽上限并提交行更新，重复槽或行变化拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用重复槽、越界与残余数量反例；不要绕过容量校验。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.WriteTxn;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryActionCodec;
import org.jfzr.util.SlotKey;

public final class InventoryActionDao {
  private final Database database;

  public InventoryActionDao(Database inputDatabase) {
    this.database = inputDatabase;
  }

  public void rearrange(long characterId, int tab, List<InventoryActionCodec.Swap> swaps) {
    try (Connection connection = database.open(); WriteTxn tx = new WriteTxn(connection)) {
      requireTab(connection, tab);
      Map<Integer, Long> initial = inventorySlots(connection, characterId, tab);
      var arranged = new HashMap<>(initial);
      int capacity = InventoryCapacityDao.capacity(connection, characterId, tab);
      for (var swap : swaps) {
        checkSlot(swap.source(), capacity);
        checkSlot(swap.target(), capacity);
        swapSlots(arranged, swap.source(), swap.target());
      }
      updateMovedRows(connection, characterId, tab, initial, arranged);
      tx.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Inventory sort rolled back", failure);
    }
  }

  private static Map<Integer, Long> inventorySlots(Connection connection, long characterId, int tab)
      throws SQLException {
    String sql = "SELECT id,slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, tab);
      try (var rows = query.executeQuery()) {
        return readSlots(rows);
      }
    }
  }

  private static Map<Integer, Long> readSlots(ResultSet rows) throws SQLException {
    var slots = new HashMap<Integer, Long>();
    while (rows.next()) {
      int slot = rows.getInt(2);
      if (slot >= 0 && slots.put(slot, rows.getLong(1)) != null) {
        throw new IllegalArgumentException("Duplicate inventory slot");
      }
    }
    return slots;
  }

  private static void swapSlots(Map<Integer, Long> slots, int source, int target) {
    Long from = slots.remove(source);
    Long to = slots.remove(target);
    if (from != null) {
      slots.put(target, from);
    }
    if (to != null) {
      slots.put(source, to);
    }
  }

  private static void updateMovedRows(Connection connection, long characterId, int tab,
      Map<Integer, Long> initial, Map<Integer, Long> arranged) throws SQLException {
    String sql = "UPDATE character_inventory SET slot_index=?,slot_key=? WHERE id=? AND"
        + " character_id=? AND tab=? AND equipped=0";
    try (var update = connection.prepareStatement(sql)) {
      for (var entry : arranged.entrySet()) {
        int slot = entry.getKey();
        long rowId = entry.getValue();
        if (entry.getValue().equals(initial.get(slot))) {
          continue;
        }
        update.setInt(1, slot);
        update.setInt(2, SlotKey.of(slot));
        update.setLong(3, rowId);
        update.setLong(4, characterId);
        update.setInt(5, tab);
        if (update.executeUpdate() != 1) {
          throw new IllegalStateException("Inventory row changed while sorting");
        }
      }
    }
  }

  private static void requireTab(Connection connection, int tab) throws SQLException {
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

  private static void checkSlot(int slot, int capacity) {
    if (slot < 0 || slot >= capacity) {
      throw new IllegalArgumentException("Slot outside inventory capacity");
    }
  }

  public static record Removal(String code, FeatureDb.InvRow before, int remaining) {
    public boolean ok() {
      return "SUCCESS".equals(this.code);
    }
  }

  public Removal remove(long characterId, String tabCode, int slot, int quantity) {
    if (quantity <= 0) {
      return new Removal("INVALID_QUANTITY", null, 0);
    }
    try (Connection connection = database.open(); WriteTxn tx = new WriteTxn(connection)) {
      DiscardTab tab = discardTab(connection, tabCode);
      if (tab == null) {
        return new Removal("INVALID_TAB", null, 0);
      }
      checkSlot(slot, InventoryCapacityDao.capacity(connection, characterId, tab.number()));
      DiscardableSlot item = readDiscardableSlot(connection, characterId, slot, tab.number());
      if (item == null) {
        return new Removal("NO_ITEM", null, 0);
      }
      var row = item.row();
      if ("AVATAR".equals(tab.scope()) || !tabCode.equals(item.inventoryTab()) || !item.permitsDiscard()) {
        return new Removal("CANNOT_DISCARD", row, row.count());
      }
      if (quantity > row.count()) {
        return new Removal("INVALID_QUANTITY", row, row.count());
      }
      int remaining = row.count() - quantity;
      updateDiscardedStack(connection, remaining, row.id(), characterId, tab.number());
      tx.commit();
      return new Removal("SUCCESS", row, remaining);
    } catch (Exception failure) {
      throw new IllegalStateException("Inventory removal rolled back", failure);
    }
  }

  private record DiscardTab(int number, String scope) {}

  private static DiscardTab discardTab(Connection connection, String tabCode) throws SQLException {
    String sql = "SELECT tab_value,scope FROM inventory_tab_map WHERE code=? AND code<>'PENDING'";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, tabCode);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new DiscardTab(rows.getInt(1), rows.getString(2)) : null;
      }
    }
  }

  private static void updateDiscardedStack(Connection connection, int remaining, long rowId,
      long characterId, int tab) throws SQLException {
    String sql = remaining == 0
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND tab=? AND equipped=0"
        : "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=? AND tab=? AND equipped=0";
    try (var update = connection.prepareStatement(sql)) {
      int field = 1;
      if (remaining > 0) {
        update.setInt(field++, remaining);
      }
      update.setLong(field++, rowId);
      update.setLong(field++, characterId);
      update.setInt(field, tab);
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Removal row changed");
      }
    }
  }

  private static DiscardableSlot readDiscardableSlot(Connection connection, long characterId,
      int slot, int tab) throws SQLException {
    String sql = "SELECT v.id,v.item_row_id,v.item_id,v.stack_count,v.option_choice,i.Discardable,i.InventoryTab"
        + " FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
        + " WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, tab);
      query.setInt(3, slot);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        var row = FeatureDb.InvRow.fromBagResultSet(rows, tab, slot);
        var item = new DiscardableSlot(row, rows.getString(6), rows.getString(7));
        if (rows.next()) {
          throw new IllegalStateException("Duplicate inventory slot");
        }
        return item;
      }
    }
  }

  /**
   * Deletes all auxiliary item-instance rows for a full-stack removal inside an active transaction,
   * guarding each table with {@link TradeModels#tableExists} for minimal SQLite fixtures.
   */
  public static void deleteItemAuxRowsInTx(Connection connection, long characterId, long rowId)
      throws SQLException {
    deleteAuxRowByKey(
        connection,
        "equipment_instance_status",
        "DELETE FROM equipment_instance_status WHERE instance_id = ?",
        rowId);
    deleteBlessingRow(connection, characterId, rowId);
    deleteAuxRowByKey(
        connection,
        "economy_enhance_pity",
        "DELETE FROM economy_enhance_pity WHERE instance_id = ?",
        rowId);
    deleteAuxRowByKey(
        connection, "p3_dye", "DELETE FROM p3_dye WHERE instance = ?", rowId);
  }

  private static void deleteAuxRowByKey(
      Connection connection, String table, String sql, long rowId) throws SQLException {
    if (!TradeModels.tableExists(connection, table)) {
      return;
    }
    try (var clean = connection.prepareStatement(sql)) {
      clean.setLong(1, rowId);
      clean.executeUpdate();
    }
  }

  private static void deleteBlessingRow(Connection connection, long characterId, long rowId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "solo_enhance_blessing")) {
      return;
    }
    String sql = "DELETE FROM solo_enhance_blessing WHERE instance_id = ? AND character_id = ?";
    try (var clean = connection.prepareStatement(sql)) {
      clean.setLong(1, rowId);
      clean.setLong(2, characterId);
      clean.executeUpdate();
    }
  }

  private record DiscardableSlot(FeatureDb.InvRow row, String discardable, String inventoryTab) {
    boolean permitsDiscard() {
      return discardable == null || discardable.isBlank()
          || "true".equalsIgnoreCase(discardable.trim()) || "1".equals(discardable.trim());
    }
  }
}
