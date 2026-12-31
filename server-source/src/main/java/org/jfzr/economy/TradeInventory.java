// 【模块职责】负责交易托管物品在背包内的选槽、拆堆、合堆与还原。
// 【上游入口与下游输出】TradeModels 保留原有公开入口；本类更新背包并核对持久化结果。
// 【线程模型与不变量】复用调用方的同一写事务；物品数量、原 UID、扩展属性要一起变更。
// 【安全修改指南】修改优先选槽或合堆规则时，用正常交易验证数量、顺序和完整物品信息。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.util.SlotKey;

/** Inventory mutation only; trade records, currency and UID ownership stay in TradeModels. */
final class TradeInventory {
  private TradeInventory() {}

  static int allocateFreeSlot(
      Connection connection, long ownerId, int tab, int preferredSlot) throws Exception {
    int capacity = InventoryDao.SLOT_COUNT;
    if (TradeModels.tableExists(connection, "inventory_tab_map")
        && TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        && TradeModels.tableExists(connection, "character_inventory_expansion")) {
      capacity = InventoryCapacityDao.capacity(connection, ownerId, tab);
    }
    if (capacity <= 0 || capacity > 4096) {
      throw new IllegalStateException("Invalid inventory capacity: " + capacity);
    }
    BitSet taken = occupiedSlots(connection, ownerId, tab, capacity);
    if (preferredSlot >= 0 && preferredSlot < capacity && !taken.get(preferredSlot)) {
      return preferredSlot;
    }
    int first = taken.nextClearBit(0);
    if (first >= capacity) {
      throw new RewardInventory.Full();
    }
    return first;
  }

  private static BitSet occupiedSlots(Connection connection, long ownerId, int tab, int capacity)
      throws SQLException {
    var taken = new BitSet(capacity);
    String sql =
        "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, tab);
      try (ResultSet rows = stmt.executeQuery()) {
        collectOccupied(rows, taken, capacity);
      }
    }
    return taken;
  }

  private static void collectOccupied(ResultSet rows, BitSet taken, int capacity) throws SQLException {
    while (rows.next()) {
      int slot = rows.getInt(1);
      if (slot >= 0 && slot < capacity) {
        taken.set(slot);
      }
    }
  }

  static int tryMergeRestoredStack(
      Connection connection, long ownerId, EscrowedItemSpec item) throws SQLException {
    if (item.stackCount() <= 0) {
      throw new IllegalArgumentException("Invalid escrowed item payload");
    }
    if (item.enhanceLevel() != 0) {
      return item.stackCount();
    }
    int maxStack = queryMaxStackCount(connection, item.itemRowId(), item.itemId());
    if (maxStack <= 1) {
      return item.stackCount();
    }
    int remaining = item.stackCount();
    for (StackTarget target : findMergeTargets(connection, ownerId, item, maxStack)) {
      if (remaining <= 0) {
        break;
      }
      int add = Math.min(remaining, maxStack - target.count());
      if (add <= 0) {
        continue;
      }
      int updated =
          EconomyTransaction.change(
              connection,
              "UPDATE character_inventory SET stack_count=stack_count+? "
                  + "WHERE id=? AND character_id=? AND stack_count=? AND equipped=0",
              add, target.rowId(), ownerId, target.count());
      if (updated != 1) {
        throw new IllegalStateException("Inventory stack changed concurrently");
      }
      remaining -= add;
    }
    return remaining;
  }

  private static int queryMaxStackCount(Connection connection, long itemRowId, String itemId)
      throws SQLException {
    if (itemId == null || itemId.isBlank() || !TradeModels.tableExists(connection, "ItemInfo")) {
      return 1;
    }
    String sql = "SELECT COALESCE(MaxStackCount,1) FROM ItemInfo WHERE row_id=? AND Id=? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, itemRowId);
      stmt.setString(2, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 1;
      }
    }
  }

  private record StackTarget(long rowId, int count) {}

  private static List<StackTarget> findMergeTargets(
      Connection connection, long ownerId, EscrowedItemSpec item, int maxStack) throws SQLException {
    String sql =
        "SELECT id,stack_count FROM character_inventory "
            + "WHERE character_id=? AND tab=? AND equipped=0 AND slot_index>=0 "
            + "AND item_id=? AND item_row_id=? AND COALESCE(grade,'LOW')=? "
            + "AND COALESCE(enhance_level,0)=0 AND COALESCE(option_choice,'')=? "
            + "AND expire_time IS NULL AND stack_count<? "
            + "ORDER BY CASE "
            + "WHEN COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)=? THEN 0 "
            + "WHEN slot_index=? THEN 1 ELSE 2 END, slot_index ASC, id ASC";
    var targets = new ArrayList<StackTarget>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, item.tab());
      stmt.setString(3, item.itemId());
      stmt.setLong(4, item.itemRowId());
      stmt.setString(5, item.grade() == null ? "LOW" : item.grade());
      stmt.setString(6, item.optionChoice() == null ? "" : item.optionChoice());
      stmt.setInt(7, maxStack);
      stmt.setLong(8, item.originUid());
      stmt.setInt(9, item.originSlot());
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          targets.add(new StackTarget(rows.getLong(1), rows.getInt(2)));
        }
      }
    }
    return targets;
  }

  static void insertRestoredItem(
      Connection connection, long ownerId, EscrowedItemSpec item) throws Exception {
    if (item.itemUid() <= 0L || item.stackCount() <= 0) {
      throw new IllegalArgumentException("Invalid escrowed item payload");
    }
    if (TradeModels.inventoryHasUid(connection, item.itemUid())) {
      throw new IllegalStateException("Duplicate item UID already present: " + item.itemUid());
    }
    int slot = allocateFreeSlot(connection, ownerId, item.tab(), item.originSlot());
    String sql =
        "INSERT INTO character_inventory("
            + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
            + "VALUES(?,?,?,?,?,?,?,?,?,?,0,?,?,?) RETURNING id";
    long newRowId;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, SlotKey.of(slot));
      stmt.setInt(3, slot);
      stmt.setLong(4, item.itemUid() & 0xFFFFFFFFL);
      stmt.setLong(5, item.itemUid() >>> 32);
      stmt.setString(6, item.itemId());
      stmt.setLong(7, item.itemRowId());
      stmt.setString(8, item.grade());
      stmt.setDouble(9, item.durability());
      stmt.setInt(10, item.stackCount());
      stmt.setInt(11, item.tab());
      stmt.setInt(12, item.enhanceLevel());
      stmt.setString(13, item.optionChoice());
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Failed to restore escrowed item");
        }
        newRowId = rows.getLong(1);
      }
    }
    EscrowMetadataSnapshot.restore(connection, ownerId, newRowId, item.itemUid());
    EscrowInventoryReceipts.requireRestored(connection, ownerId, slot, item);
  }

  static EscrowedItemSpec extractItemForEscrow(
      Connection connection, long ownerId, int tab, int slotIndex, int count, long expectedUid)
      throws SQLException {
    if (ownerId <= 0 || tab < 0 || slotIndex < 0 || count <= 0) {
      throw new IllegalArgumentException("Invalid escrow item coordinates");
    }
    boolean hasIsBound = TradeModels.columnExists(connection, "character_inventory", "is_bound");
    String isBoundCol = hasIsBound ? "COALESCE(v.is_bound,0)" : "0";
    String sql =
        "SELECT v.id,v.item_serial,COALESCE(v.item_serial_hi,0),v.item_id,v.item_row_id,"
            + "COALESCE(v.grade,'LOW'),COALESCE(v.durability,0),v.stack_count,"
            + "COALESCE(v.enhance_level,0),v.option_choice,v.tab,v.slot_index,"
            + "v.expire_time,i.BindType,i.InventoryTab,"
            + isBoundCol
            + " FROM character_inventory v "
            + "JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id "
            + "WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0 LIMIT 2";
    InventoryRow row = querySingleInventoryRow(connection, sql, ownerId, tab, slotIndex);
    long uid = TradeModels.canonicalUid(row.rowId(), row.serial(), row.serialHi());
    if (expectedUid > 0L && expectedUid != uid) {
      throw new IllegalArgumentException("Forged or mismatched item UID");
    }
    boolean instanceBound = TradeModels.isInstanceBoundForTrade(row.bindType(), row.isBound(), row.enhance());
    if (row.expireTime() != null || !TradeModels.isTradable(row.bindType(), row.inventoryTab(), instanceBound)) {
      throw new IllegalArgumentException("Bound or non-tradable item");
    }
    if (count > row.held()) {
      throw new IllegalArgumentException("Insufficient stack count");
    }
    long escrowUid = count == row.held() ? uid : TradeModels.allocateSplitUid(connection);
    if (count == row.held()) {
      EscrowMetadataSnapshot.capture(connection, ownerId, row.rowId(), escrowUid);
    }
    deductInventoryRow(connection, ownerId, row.rowId(), row.held(), count);
    if (count == row.held()) {
      EscrowInventoryReceipts.requireRemoved(connection, row.rowId(), uid);
    } else if (!row.remaining(count).equals(querySingleInventoryRow(connection, sql, ownerId, tab, slotIndex))) {
      throw new SQLException("Escrow deduction did not retain the exact remaining item");
    }
    return new EscrowedItemSpec(
        escrowUid, uid, row.itemId(), row.itemRowId(), row.grade(),
        row.durability(), count, row.enhance(), row.opt(), row.tab(), row.slot());
  }

  private record InventoryRow(
      long rowId, long serial, long serialHi, String itemId, long itemRowId, String grade,
      double durability, int held, int enhance, String opt, int tab, int slot,
      String expireTime, String bindType, String inventoryTab, int isBound) {
    InventoryRow remaining(int taken) {
      return new InventoryRow(rowId, serial, serialHi, itemId, itemRowId, grade, durability,
          held - taken, enhance, opt, tab, slot, expireTime, bindType, inventoryTab, isBound);
    }
  }

  private static InventoryRow querySingleInventoryRow(
      Connection connection, String sql, long ownerId, int tab, int slotIndex) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, tab);
      stmt.setInt(3, slotIndex);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Item not found or equipped");
        }
        InventoryRow row = new InventoryRow(
            rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getString(4),
            rows.getLong(5), rows.getString(6), rows.getDouble(7), rows.getInt(8),
            rows.getInt(9), rows.getString(10), rows.getInt(11), rows.getInt(12),
            rows.getString(13), rows.getString(14), rows.getString(15), rows.getInt(16));
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous inventory slot");
        }
        return row;
      }
    }
  }

  private static void deductInventoryRow(
      Connection connection, long ownerId, long rowId, int held, int count) throws SQLException {
    if (count == held) {
      int deleted =
          EconomyTransaction.change(
              connection,
              "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=? AND equipped=0",
              rowId, ownerId, held);
      if (deleted != 1) {
        throw new IllegalStateException("Inventory row changed concurrently");
      }
      return;
    }
    int updated =
        EconomyTransaction.change(
            connection,
            "UPDATE character_inventory SET stack_count=stack_count-? "
                + "WHERE id=? AND character_id=? AND stack_count=? AND equipped=0",
            count, rowId, ownerId, held);
    if (updated != 1) {
      throw new IllegalStateException("Inventory stack changed concurrently");
    }
  }
}
