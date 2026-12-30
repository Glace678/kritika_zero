// 【模块职责】将保存箱领取物品合并到原版背包堆栈。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.util.SlotKey;

final class CashStorageStacks {
  record StorageGrant(FeatureDb.InventoryChange change, long itemSerial) {}

  private record PartialStack(long id, int slot, int count, long serial) {}

  private static List<PartialStack> partialStacks(
      Connection db, long characterId, int tab, long itemRow, String itemId, int capacity, int cap)
      throws Exception {
    String sql = """
        SELECT id,slot_index,stack_count,
               ((coalesce(item_serial_hi,0)<<32)|(item_serial&4294967295))
        FROM character_inventory WHERE character_id=?
        AND tab=? AND equipped=0 AND item_row_id=? AND item_id=? AND slot_index>=0
        AND slot_index<? AND stack_count<? ORDER BY slot_index
        """;
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, tab);
      query.setLong(3, itemRow);
      query.setString(4, itemId);
      query.setInt(5, capacity);
      query.setInt(6, cap);
      List<PartialStack> stacks = new ArrayList<>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          stacks.add(new PartialStack(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getLong(4)));
        }
      }
      return stacks;
    }
  }

  static int mergeCashStorageStacks(
      Connection db, long characterId, int tab, long itemRow, String itemId, int capacity,
      int cap, int remaining, List<StorageGrant> grants) throws Exception {
    var partial = partialStacks(db, characterId, tab, itemRow, itemId, capacity, cap);
    if (remaining == 0 || partial.isEmpty()) {
      return remaining;
    }
    try (var update = db.prepareStatement("UPDATE character_inventory SET stack_count=? WHERE id=?");
        var backfill = db.prepareStatement(
            "UPDATE character_inventory SET stack_count=?,item_serial=? WHERE id=?")) {
      for (var stack : partial) {
        if (remaining == 0) {
          break;
        }
        int added = Math.min(remaining, cap - stack.count());
        long serial = stack.serial();
        if (serial == 0L) {
          serial = InventoryBagStore.nextSerial(db);
          backfill.setInt(1, stack.count() + added);
          backfill.setLong(2, serial);
          backfill.setLong(3, stack.id());
          backfill.executeUpdate();
        } else {
          update.setInt(1, stack.count() + added);
          update.setLong(2, stack.id());
          update.executeUpdate();
        }
        var current = InventoryBagStore.inventoryAt(db, characterId, tab, stack.slot());
        grants.add(new StorageGrant(new FeatureDb.InventoryChange(current, added), serial));
        remaining -= added;
      }
    }
    return remaining;
  }

  static long insertCashStorageStack(Connection connection,
      long claimToInventoryId,
      int currentItemInventoryTab,
      long identifier,
      String text,
      int number2,
      int number3)
      throws Exception {
    long serial = InventoryBagStore.nextSerial(connection);
    try (PreparedStatement insertCharacterInventory =
        connection.prepareStatement(
            "INSERT INTO"
                + " character_inventory(character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,"
                + "equipped,tab)"
                + " SELECT"
                + " ?,?,?,?,0,i.Id,i.row_id,coalesce(nullif(i.Grade,''),'LOW'),"
                + "coalesce(CAST(i.EquipInfo_MaxDurability"
                + " AS REAL),100),?,0,? FROM ItemInfo i WHERE i.row_id=? AND i.Id=?")) {
      insertCharacterInventory.setLong(1, claimToInventoryId);
      insertCharacterInventory.setInt(2, SlotKey.of(number2));
      insertCharacterInventory.setInt(3, number2);
      insertCharacterInventory.setLong(4, serial);
      insertCharacterInventory.setInt(5, number3);
      insertCharacterInventory.setInt(6, currentItemInventoryTab);
      insertCharacterInventory.setLong(7, identifier);
      insertCharacterInventory.setString(8, text);
      if (insertCharacterInventory.executeUpdate() != 1) {
        throw new IllegalStateException("Unresolved cash item definition");
      }
    }
    return serial;
  }

  private static int firstEmptyStorageSlot(Connection db, long characterId, int tab, int capacity)
      throws Exception {
    for (int slot = 0; slot < capacity; slot++) {
      if (InventoryBagStore.inventoryAt(db, characterId, tab, slot) == null) {
        return slot;
      }
    }
    return -1;
  }

  static boolean insertRemainingCashStorage(
      Connection db, long characterId, int tab, long itemRow, String itemId,
      int capacity, int cap, int remaining, List<StorageGrant> grants) throws Exception {
    while (remaining > 0) {
      int slot = firstEmptyStorageSlot(db, characterId, tab, capacity);
      if (slot < 0) {
        return false;
      }
      int added = Math.min(remaining, cap);
      long serial = insertCashStorageStack(db, characterId, tab, itemRow, itemId, slot, added);
      var current = InventoryBagStore.inventoryAt(db, characterId, tab, slot);
      grants.add(new StorageGrant(new FeatureDb.InventoryChange(current, added), serial));
      remaining -= added;
    }
    return true;
  }

  static List<StorageGrant> transferStorageStacksWithSerials(FeatureDb owner,
      Connection connection, long claimToInventoryId, long identifier, String text, int number)
      throws Exception {
    var item = InventoryBagStore.itemForCredit(connection, identifier);
    int tab = item.tab();
    int capacity = InventoryCapacityDao.capacity(connection, claimToInventoryId, tab);
    int cap = item.stackCap();
    var grants = new ArrayList<StorageGrant>();
    int remaining = mergeCashStorageStacks(
        connection, claimToInventoryId, tab, identifier, text, capacity, cap, number, grants);
    if (!insertRemainingCashStorage(
        connection, claimToInventoryId, tab, identifier, text, capacity, cap, remaining, grants)) {
      return null;
    }
    return grants;
  }

  static List<FeatureDb.InventoryChange> transferStorageStacks(FeatureDb owner,
      Connection connection, long claimToInventoryId, long identifier, String text, int number)
      throws Exception {
    var grants = transferStorageStacksWithSerials(
        owner, connection, claimToInventoryId, identifier, text, number);
    return grants == null ? null : grants.stream().map(StorageGrant::change).toList();
  }
}
