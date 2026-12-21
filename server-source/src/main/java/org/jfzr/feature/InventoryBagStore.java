// 【模块职责】管理格位、背包读取与移动。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.util.SlotKey;

final class InventoryBagStore {
  static FeatureDb.SlotMove swapSlots(FeatureDb owner, long character, int tab, int sourceSlot, int targetSlot) {
    int capacity = new InventoryCapacityDao(owner.db).capacity(character, tab);
    if (sourceSlot < 0 || targetSlot < 0 || sourceSlot >= capacity || targetSlot >= capacity) {
      throw new IllegalArgumentException("Inventory slot outside capacity");
    }
    try (Connection connection = owner.db.open()) {
      return SqliteTx.withTransaction(connection, c -> swapSlotRows(owner, c, character, tab, sourceSlot, targetSlot));
    } catch (Exception failure) {
      throw new IllegalStateException("Inventory move failed", failure);
    }
  }

  static FeatureDb.SlotMove swapSlotRows(FeatureDb owner, Connection c, long character, int tab, int sourceSlot, int targetSlot)
      throws Exception {
    var beforeSource = inventoryAt(c, character, tab, sourceSlot);
    var beforeTarget = inventoryAt(c, character, tab, targetSlot);
    if (beforeSource != null && sourceSlot != targetSlot) {
      try (var move = c.prepareStatement("UPDATE character_inventory SET slot_index=?,slot_key=? WHERE id=?")) {
        moveToSlot(move, targetSlot, beforeSource.id());
        if (beforeTarget != null) {
          moveToSlot(move, sourceSlot, beforeTarget.id());
        }
      }
    }
    return new FeatureDb.SlotMove(beforeSource, beforeTarget,
        inventoryAt(c, character, tab, sourceSlot), inventoryAt(c, character, tab, targetSlot));
  }

  static void moveToSlot(PreparedStatement move, int slot, long id) throws java.sql.SQLException {
    move.setInt(1, slot);
    move.setInt(2, SlotKey.of(slot));
    move.setLong(3, id);
    move.executeUpdate();
  }

  static FeatureDb.InvRow inventoryAt(
      Connection connection, long inventoryAtId, int inputItemTabCache, int inventoryAtIndex)
      throws Exception {
    FeatureDb.InvRow invRow;
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice FROM"
                + " character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND"
                + " equipped=0")) {
      findCharacterInventory.setLong(1, inventoryAtId);
      findCharacterInventory.setInt(2, inputItemTabCache);
      findCharacterInventory.setInt(3, inventoryAtIndex);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          return null;
        }

        FeatureDb.InvRow currentInvRow =
            new FeatureDb.InvRow(
                rows.getLong(1),
                rows.getInt(2),
                rows.getInt(3),
                rows.getLong(4),
                rows.getString(5),
                rows.getInt(6),
                false,
                rows.getString(8));
        if (rows.next()) {
          throw new IllegalStateException("Duplicate items in the same inventory tab/slot");
        }

        invRow = currentInvRow;
      }
    }

    return invRow;
  }

  static int itemInventoryTab(Connection connection, long itemInventoryTabId)
      throws Exception {
    int number;
    try (PreparedStatement findItemInfo =
        connection.prepareStatement(
            "SELECT m.tab_value FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab"
                + " WHERE i.row_id=? AND m.code<>'PENDING'")) {
      findItemInfo.setLong(1, itemInventoryTabId);

      try (ResultSet rows = findItemInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException(
              "No verified inventory tab for item " + itemInventoryTabId);
        }

        number = rows.getInt(1);
      }
    }

    return number;
  }

  static String itemTab(FeatureDb owner, long itemTabId) {
    if (owner.itemTabCache == null) {
      HashMap lookup = new HashMap();

      try (Connection connection = owner.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("SELECT row_id, InventoryTab FROM ItemInfo"); ) {
        while (rows.next()) {
          lookup.put(rows.getLong(1), rows.getString(2));
        }
      } catch (Exception currentFailure) {
        FeatureDb.log.warn(
            "[inventory] \u88c5\u8f7d InventoryTab \u5931\u8d25: {}", currentFailure.getMessage());
      }

      owner.itemTabCache = lookup;
    }

    return owner.itemTabCache.get(itemTabId);
  }

  static List<FeatureDb.InvRow> inventory(FeatureDb owner, long inventoryId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = owner.db.open();
          PreparedStatement findCharacterInventory =
              connection.prepareStatement(
                  "SELECT id, slot_index, tab, item_row_id, item_id, stack_count, equipped,"
                      + " option_choice FROM character_inventory WHERE character_id=? ORDER BY"
                      + " slot_index"); ) {
        findCharacterInventory.setLong(1, inventoryId);

        try (ResultSet rows = findCharacterInventory.executeQuery()) {
          while (rows.next()) {
            entries.add(
                new FeatureDb.InvRow(
                    rows.getLong("id"),
                    rows.getInt("slot_index"),
                    rows.getInt("tab"),
                    rows.getLong("item_row_id"),
                    rows.getString("item_id"),
                    rows.getInt("stack_count"),
                    rows.getInt("equipped") != 0,
                    rows.getString("option_choice")));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u8bfb\u53d6\u80cc\u5305\u5931\u8d25", currentFailure);
    }
  }

  static int usedSlots(FeatureDb owner, long usedSlotsId) {
    try {
      int number;
      try (Connection connection = owner.db.open();
          PreparedStatement findCharacterInventory =
              connection.prepareStatement(
                  "SELECT count(*) FROM character_inventory WHERE character_id=? AND slot_index >="
                      + " 0"); ) {
        findCharacterInventory.setLong(1, usedSlotsId);

        try (ResultSet rows = findCharacterInventory.executeQuery()) {
          number = rows.next() ? rows.getInt(1) : 0;
        }
      }

      return number;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u7edf\u8ba1\u80cc\u5305\u5931\u8d25", currentFailure);
    }
  }

  static int maxStack(FeatureDb owner, long maxStackId) {
    try {
      int number;
      try (Connection connection = owner.db.open();
          PreparedStatement findItemInfo =
              connection.prepareStatement("SELECT MaxStackCount FROM ItemInfo WHERE row_id=?"); ) {
        findItemInfo.setLong(1, maxStackId);

        try (ResultSet rows = findItemInfo.executeQuery()) {
          if (!rows.next()) {
            return 1;
          }

          int currentNumber = rows.getInt(1);
          number = currentNumber <= 1 ? 1 : currentNumber;
        }
      }

      return number;
    } catch (Exception currentFailure) {
      return 1;
    }
  }

  static int freeSlot(FeatureDb owner, Connection connection, long freeSlotId, int freeSlotIndex) throws Exception {
    boolean[] booleanArray =
        new boolean[InventoryCapacityDao.capacity(connection, freeSlotId, freeSlotIndex)];

    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND"
                + " equipped=0 AND slot_index >= 0")) {
      findCharacterInventory.setLong(1, freeSlotId);
      findCharacterInventory.setInt(2, freeSlotIndex);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        while (rows.next()) {
          int number = rows.getInt(1);
          if (number >= 0 && number < booleanArray.length) {
            booleanArray[number] = true;
          }
        }
      }
    }

    for (int currentIndex = 0; currentIndex < booleanArray.length; currentIndex++) {
      if (!booleanArray[currentIndex]) {
        return currentIndex;
      }
    }

    return -1;
  }

  static long nextSerial(FeatureDb owner, Connection connection) throws Exception {
    long identifier;
    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT COALESCE(MAX(item_serial), 100000) + 1 FROM character_inventory"); ) {
      identifier = rows.next() ? rows.getLong(1) : 100001L;
    }

    return identifier;
  }
}
