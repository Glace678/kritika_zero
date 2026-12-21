// 【模块职责】按原有堆叠和容量规则增加或消耗物品。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.util.SlotKey;

final class InventoryStackWrites {
  static int consumeInventory(FeatureDb owner, long consumeInventoryId, int consumeInventoryIndex) {
    try (Connection connection = owner.db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      int currentNumber;
      try (PreparedStatement findCharacterInventory =
          connection.prepareStatement("SELECT stack_count FROM character_inventory WHERE id=?")) {
        findCharacterInventory.setLong(1, consumeInventoryId);

        try (ResultSet rows = findCharacterInventory.executeQuery()) {
          if (!rows.next()) {
            return -1;
          }

          currentNumber = rows.getInt(1) - Math.max(1, consumeInventoryIndex);
        }
      }

      if (currentNumber <= 0) {
        try (PreparedStatement deleteCharacterInventory =
            connection.prepareStatement("DELETE FROM character_inventory WHERE id=?")) {
          deleteCharacterInventory.setLong(1, consumeInventoryId);
          deleteCharacterInventory.executeUpdate();
        }

        tx.commit();
        return 0;
      }

      try (PreparedStatement updateCharacterInventory =
          connection.prepareStatement("UPDATE character_inventory SET stack_count=? WHERE id=?")) {
        updateCharacterInventory.setInt(1, currentNumber);
        updateCharacterInventory.setLong(2, consumeInventoryId);
        updateCharacterInventory.executeUpdate();
      }

      tx.commit();
      return currentNumber;
    } catch (Exception currentFailure) {
      FeatureDb.log.warn("[use] \u6263\u51cf\u5931\u8d25: {}", currentFailure.getMessage());
      return -1;
    }
  }

  static int addInventory(FeatureDb owner,
      long addInventoryId,
      long inputAddInventoryId,
      String addInventoryKey,
      int addInventoryIndex) {
    return addInventory(owner,
        addInventoryId, inputAddInventoryId, addInventoryKey, addInventoryIndex, -1);
  }

  static List<long[]> collectPartialStacks(
      Connection connection, long cid, long row, String item, int tab, int cap)
      throws java.sql.SQLException {
    // Materialize IDs before issuing updates. A cursor over a changing stack-count index is
    // unstable.
    var stacks = new java.util.ArrayList<long[]>();
    if (cap > 1) {
      try (var findCharacterInventory =
          connection.prepareStatement(
              "SELECT id,stack_count FROM character_inventory WHERE character_id=? AND"
                  + " item_row_id=? AND item_id=? AND tab=? AND equipped=0 AND slot_index>=0 AND"
                  + " stack_count<? ORDER BY slot_index")) {
        findCharacterInventory.setLong(1, cid);
        findCharacterInventory.setLong(2, row);
        findCharacterInventory.setString(3, item);
        findCharacterInventory.setInt(4, tab);
        findCharacterInventory.setInt(5, cap);
        try (var rows = findCharacterInventory.executeQuery()) {
          while (rows.next()) {
            stacks.add(new long[] {rows.getLong(1), rows.getInt(2)});
          }
        }
      }
    }
    return stacks;
  }

  static int extendPartialStacks(
      Connection connection, long cid, int cap, int remaining, List<long[]> stacks)
      throws java.sql.SQLException {
    try (var updateCharacterInventory =
        connection.prepareStatement(
            "UPDATE character_inventory SET stack_count=stack_count+? WHERE id=? AND character_id=?"
                + " AND equipped=0")) {
      for (long[] stack : stacks) {
        if (remaining == 0) {
          break;
        }
        int add = Math.min(remaining, cap - (int) stack[1]);
        updateCharacterInventory.setInt(1, add);
        updateCharacterInventory.setLong(2, stack[0]);
        updateCharacterInventory.setLong(3, cid);
        if (updateCharacterInventory.executeUpdate() != 1) {
          throw new java.sql.SQLException("Stack changed");
        }
        remaining -= add;
      }
    }
    return remaining;
  }

  static int addInventory(FeatureDb owner, long cid, long row, String item, int count, int requestedTab) {
    if (count <= 0) {
      throw new IllegalArgumentException("Item count must be positive");
    }

    int cap = Math.max(1, InventoryBagStore.maxStack(owner, row));
    try (Connection connection = owner.db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      int tab = InventoryBagStore.itemInventoryTab(connection, row);
      if (requestedTab >= 0 && tab != requestedTab) {
        throw new IllegalArgumentException("Inventory tab mismatch");
      }

      int remaining = count, firstNew = -1;
      var stacks = collectPartialStacks(connection, cid, row, item, tab, cap);
      remaining = extendPartialStacks(connection, cid, cap, remaining, stacks);
      try (var insertCharacterInventory =
          connection.prepareStatement(
              "INSERT INTO"
                  + " character_inventory(character_id,slot_key,slot_index,item_serial,"
                  + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,"
                  + "equipped,tab)"
                  + " SELECT"
                  + " ?,?,?,?,0,i.Id,i.row_id,coalesce(i.Grade,'LOW'),coalesce(CAST(i.EquipInfo_MaxDurability"
                  + " AS REAL),100),?,0,? FROM ItemInfo i WHERE i.row_id=? AND i.Id=?")) {
        while (remaining > 0) {
          int slot = InventoryBagStore.freeSlot(owner, connection, cid, tab);
          if (slot < 0) {
            return -1;
          }
          int add = Math.min(remaining, cap);
          insertCharacterInventory.setLong(1, cid);
          insertCharacterInventory.setInt(2, SlotKey.of(slot));
          insertCharacterInventory.setInt(3, slot);
          insertCharacterInventory.setLong(4, InventoryBagStore.nextSerial(owner, connection));
          insertCharacterInventory.setInt(5, add);
          insertCharacterInventory.setInt(6, tab);
          insertCharacterInventory.setLong(7, row);
          insertCharacterInventory.setString(8, item);
          if (insertCharacterInventory.executeUpdate() != 1) {
            throw new IllegalArgumentException("Missing item definition");
          }
          if (firstNew < 0) {
            firstNew = slot;
          }
          remaining -= add;
        }
      }
      tx.commit();
      return firstNew; // preserve historical -1 for a stack-only credit
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Add inventory atomically", currentFailure);
    }
  }
}
