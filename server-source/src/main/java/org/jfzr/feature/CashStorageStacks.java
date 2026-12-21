// 【模块职责】将保存箱领取物品合并到原版背包堆栈。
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
import org.jfzr.util.SlotKey;

final class CashStorageStacks {
  static int mergeCashStorageStacks(
      Connection connection,
      long claimToInventoryId,
      int currentItemInventoryTab,
      long identifier,
      String text,
      int currentCapacity,
      int currentMaxStack,
      int currentNumber,
      ArrayList entries)
      throws Exception {
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT slot_index,stack_count FROM character_inventory WHERE character_id=? AND"
                + " tab=? AND equipped=0 AND item_row_id=? AND item_id=? AND slot_index>=0"
                + " AND slot_index<? AND stack_count<? ORDER BY slot_index")) {
      findCharacterInventory.setLong(1, claimToInventoryId);
      findCharacterInventory.setInt(2, currentItemInventoryTab);
      findCharacterInventory.setLong(3, identifier);
      findCharacterInventory.setString(4, text);
      findCharacterInventory.setInt(5, currentCapacity);
      findCharacterInventory.setInt(6, currentMaxStack);
      ArrayList currentEntries = new ArrayList();

      try (ResultSet currentRows = findCharacterInventory.executeQuery()) {
        while (currentRows.next()) {
          currentEntries.add(new int[] {currentRows.getInt(1), currentRows.getInt(2)});
        }
      }

      for (int[] numbers : (java.lang.Iterable<int[]>) (java.lang.Iterable<?>) (currentEntries)) {
        if (currentNumber == 0) {
          break;
        }

        int localNumber = Math.min(currentNumber, currentMaxStack - numbers[1]);
        FeatureDb.InvRow invRow =
            InventoryBagStore.inventoryAt(connection, claimToInventoryId, currentItemInventoryTab, numbers[0]);

        try (PreparedStatement updateCharacterInventory =
            connection.prepareStatement(
                "UPDATE character_inventory SET stack_count=? WHERE id=?")) {
          updateCharacterInventory.setInt(1, numbers[1] + localNumber);
          updateCharacterInventory.setLong(2, invRow.id());
          updateCharacterInventory.executeUpdate();
        }

        entries.add(
            new FeatureDb.InventoryChange(
                InventoryBagStore.inventoryAt(connection, claimToInventoryId, currentItemInventoryTab, numbers[0]),
                localNumber));
        currentNumber -= localNumber;
      }
    }
    return currentNumber;
  }

  static void insertCashStorageStack(FeatureDb owner,
      Connection connection,
      long claimToInventoryId,
      int currentItemInventoryTab,
      long identifier,
      String text,
      int number2,
      int number3)
      throws Exception {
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
      insertCharacterInventory.setLong(4, InventoryBagStore.nextSerial(owner, connection));
      insertCharacterInventory.setInt(5, number3);
      insertCharacterInventory.setInt(6, currentItemInventoryTab);
      insertCharacterInventory.setLong(7, identifier);
      insertCharacterInventory.setString(8, text);
      if (insertCharacterInventory.executeUpdate() != 1) {
        throw new IllegalStateException("Unresolved cash item definition");
      }
    }
  }

  static boolean insertRemainingCashStorage(FeatureDb owner,
      Connection connection,
      long claimToInventoryId,
      int currentItemInventoryTab,
      long identifier,
      String text,
      int currentCapacity,
      int currentMaxStack,
      int currentNumber,
      ArrayList entries)
      throws Exception {
    while (currentNumber > 0) {
      int number2 = -1;
      int number3 = 0;

      while (true) {
        if (number3 < currentCapacity) {
          if (InventoryBagStore.inventoryAt(connection, claimToInventoryId, currentItemInventoryTab, number3)
              != null) {
            number3++;
            continue;
          }

          number2 = number3;
        }

        if (number2 < 0) {
          return false;
        }

        number3 = Math.min(currentNumber, currentMaxStack);

        insertCashStorageStack(owner,
            connection,
            claimToInventoryId,
            currentItemInventoryTab,
            identifier,
            text,
            number2,
            number3);
        entries.add(
            new FeatureDb.InventoryChange(
                InventoryBagStore.inventoryAt(connection, claimToInventoryId, currentItemInventoryTab, number2),
                number3));
        currentNumber -= number3;
        break;
      }
    }
    return true;
  }

  static List<FeatureDb.InventoryChange> transferStorageStacks(FeatureDb owner,
      Connection connection, long claimToInventoryId, long identifier, String text, int number)
      throws Exception {
    int currentItemInventoryTab = InventoryBagStore.itemInventoryTab(connection, identifier);
    int currentCapacity =
        InventoryCapacityDao.capacity(connection, claimToInventoryId, currentItemInventoryTab);
    int currentMaxStack = InventoryBagStore.maxStack(owner, identifier);
    int currentNumber = number;
    var entries = new ArrayList<FeatureDb.InventoryChange>();

    currentNumber =
        mergeCashStorageStacks(
            connection,
            claimToInventoryId,
            currentItemInventoryTab,
            identifier,
            text,
            currentCapacity,
            currentMaxStack,
            currentNumber,
            entries);
    if (!insertRemainingCashStorage(owner,
        connection,
        claimToInventoryId,
        currentItemInventoryTab,
        identifier,
        text,
        currentCapacity,
        currentMaxStack,
        currentNumber,
        entries)) {
      return null;
    }
    return entries;
  }
}
