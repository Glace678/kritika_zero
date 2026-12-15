/*
 * 【模块职责】处理库存重排与删除。
 * 【上游入口与下游输出】InventoryActions 提供角色、包裹以及槽数据，更新 character_inventory。
 * 【线程模型与不变量】同一事务验证槽上限并提交行更新，重复槽或行变化拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用重复槽、越界与残余数量反例；不要绕过容量校验。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map.Entry;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryActionCodec;
import org.jfzr.util.SlotKey;

public final class InventoryActionDao {
  private final Database database;

  public InventoryActionDao(Database inputDatabase) {
    this.database = inputDatabase;
  }

  public void rearrange(
      long rearrangeId, int rearrangeIndex, List<InventoryActionCodec.Swap> swapList) {
    try (Connection connection = this.database.open();
        org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(connection)) {

      try {
        validateAndApplyInventorySwaps(connection, rearrangeIndex, rearrangeId, swapList);

        tx.commit();
      } catch (Exception failure) {
        tx.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Inventory sort rolled back", currentFailure);
    }
  }

  private void validateAndApplyInventorySwaps(
      Connection connection,
      int rearrangeIndex,
      long rearrangeId,
      List<InventoryActionCodec.Swap> swapList)
      throws Exception {
    requireTab(connection, rearrangeIndex);
    HashMap lookup = new HashMap();

    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,slot_index FROM character_inventory WHERE character_id=? AND tab=? AND"
                + " equipped=0")) {
      findCharacterInventory.setLong(1, rearrangeId);
      findCharacterInventory.setInt(2, rearrangeIndex);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        while (rows.next()) {
          int number = rows.getInt(2);
          if (number >= 0 && lookup.put(number, rows.getLong(1)) != null) {
            throw new IllegalArgumentException("Duplicate inventory slot");
          }
        }
      }
    }

    HashMap currentLookup = new HashMap(lookup);
    int currentCapacity = InventoryCapacityDao.capacity(connection, rearrangeId, rearrangeIndex);

    for (InventoryActionCodec.Swap swap : swapList) {
      checkSlot(swap.source(), currentCapacity);
      checkSlot(swap.target(), currentCapacity);
      Long identifier = (Long) lookup.remove(swap.source());
      Long currentIdentifier = (Long) lookup.remove(swap.target());
      if (identifier != null) {
        lookup.put(swap.target(), identifier);
      }

      if (currentIdentifier != null) {
        lookup.put(swap.source(), currentIdentifier);
      }
    }

    try (PreparedStatement updateCharacterInventory =
        connection.prepareStatement(
            "UPDATE character_inventory SET slot_index=?,slot_key=? WHERE id=? AND"
                + " character_id=? AND tab=? AND equipped=0")) {
      for (Entry entry : (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (lookup.entrySet())) {
        if (!(!((Long) entry.getValue()).equals(currentLookup.get(entry.getKey())))) {
          continue;
        }

        updateCharacterInventory.setInt(1, (Integer) entry.getKey());
        updateCharacterInventory.setInt(2, SlotKey.of((Integer) entry.getKey()));
        updateCharacterInventory.setLong(3, (Long) entry.getValue());
        updateCharacterInventory.setLong(4, rearrangeId);
        updateCharacterInventory.setInt(5, rearrangeIndex);
        if (updateCharacterInventory.executeUpdate() != 1) {
          throw new IllegalStateException("Inventory row changed while sorting");
        }
      }
    }
  }

  public InventoryActionDao.Removal remove(
      long removeId, String removeKey, int removeIndex, int inputRemoveIndex) {
    if (inputRemoveIndex <= 0) {
      return new InventoryActionDao.Removal("INVALID_QUANTITY", null, 0);
    }

    try (Connection connection = this.database.open();
        org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(connection)) {

      return removeInTransaction(
          connection, tx, removeId, removeKey, removeIndex, inputRemoveIndex);

    } catch (Exception currentFailure) {
      throw new IllegalStateException("Inventory removal rolled back", currentFailure);
    }
  }

  private static void requireTab(Connection connection, int requireTabIndex) throws SQLException {
    try (PreparedStatement findInventoryTabMap =
        connection.prepareStatement(
            "SELECT 1 FROM inventory_tab_map WHERE tab_value=? AND code<>'PENDING'")) {
      findInventoryTabMap.setInt(1, requireTabIndex);

      try (ResultSet rows = findInventoryTabMap.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown inventory tab");
        }
      }
    }
  }

  private static void checkSlot(int checkSlotIndex, int inputCheckSlotIndex) {
    if (checkSlotIndex < 0 || checkSlotIndex >= inputCheckSlotIndex) {
      throw new IllegalArgumentException("Slot outside inventory capacity");
    }
  }

  public static record Removal(String code, FeatureDb.InvRow before, int remaining) {
    public boolean ok() {
      return "SUCCESS".equals(this.code);
    }
  }

  private static InventoryActionDao.Removal removeInTransaction(
      Connection connection,
      org.jfzr.feature.WriteTxn tx,
      long removeId,
      String removeKey,
      int removeIndex,
      int inputRemoveIndex)
      throws Exception {
    try {
      int number;
      String text;
      try (PreparedStatement findInventoryTabMap =
          connection.prepareStatement(
              "SELECT tab_value,scope FROM inventory_tab_map WHERE code=? AND"
                  + " code<>'PENDING'")) {
        findInventoryTabMap.setString(1, removeKey);

        try (ResultSet rows = findInventoryTabMap.executeQuery()) {
          if (!rows.next()) {
            tx.rollback();
            return new InventoryActionDao.Removal("INVALID_TAB", null, 0);
          }

          number = rows.getInt(1);
          text = rows.getString(2);
        }
      }

      checkSlot(removeIndex, InventoryCapacityDao.capacity(connection, removeId, number));

      FeatureDb.InvRow invRow;
      String currentText;
      String localText;
      DiscardableSlot slot = readDiscardableSlot(connection, tx, removeId, removeIndex, number);
      if (slot == null) {
        return new InventoryActionDao.Removal("NO_ITEM", null, 0);
      }
      invRow = slot.row();
      currentText = slot.discardable();
      localText = slot.inventoryTab();

      if (!"AVATAR".equals(text)
          && removeKey.equals(localText)
          && (currentText == null
              || currentText.isBlank()
              || "true".equalsIgnoreCase(currentText.trim())
              || "1".equals(currentText.trim()))) {
        if (inputRemoveIndex > invRow.count()) {
          tx.rollback();
          return new InventoryActionDao.Removal("INVALID_QUANTITY", invRow, invRow.count());
        }

        int currentNumber = invRow.count() - inputRemoveIndex;
        String text2 =
            currentNumber == 0
                ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND tab=?"
                    + " AND equipped=0"
                : "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=?"
                    + " AND tab=? AND equipped=0";

        updateDiscardedStack(connection, text2, currentNumber, invRow, removeId, number);

        tx.commit();
        return new InventoryActionDao.Removal("SUCCESS", invRow, currentNumber);
      }

      tx.rollback();
      return new InventoryActionDao.Removal("CANNOT_DISCARD", invRow, invRow.count());
    } catch (Exception failure) {
      tx.rollback();
      throw failure;
    }
  }

  private static void updateDiscardedStack(
      Connection connection,
      String text2,
      int currentNumber,
      FeatureDb.InvRow invRow,
      long removeId,
      int number)
      throws java.sql.SQLException {
    try (PreparedStatement statement = connection.prepareStatement(text2)) {
      int localNumber = 1;
      if (currentNumber > 0) {
        statement.setInt(localNumber++, currentNumber);
      }

      statement.setLong(localNumber++, invRow.id());
      statement.setLong(localNumber++, removeId);
      statement.setInt(localNumber, number);
      if (statement.executeUpdate() != 1) {
        throw new IllegalStateException("Removal row changed");
      }
    }
  }

  private static DiscardableSlot readDiscardableSlot(
      Connection connection,
      org.jfzr.feature.WriteTxn tx,
      long removeId,
      int removeIndex,
      int number)
      throws java.sql.SQLException {
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT"
                + " v.id,v.item_row_id,v.item_id,v.stack_count,v.option_choice,i.Discardable,i.InventoryTab"
                + " FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id"
                + " AND i.Id=v.item_id WHERE v.character_id=? AND v.tab=? AND"
                + " v.slot_index=? AND v.equipped=0")) {
      findCharacterInventory.setLong(1, removeId);
      findCharacterInventory.setInt(2, number);
      findCharacterInventory.setInt(3, removeIndex);

      try (ResultSet currentRows = findCharacterInventory.executeQuery()) {
        if (!currentRows.next()) {
          tx.rollback();
          return null;
        }

        FeatureDb.InvRow invRow =
            new FeatureDb.InvRow(
                currentRows.getLong(1),
                removeIndex,
                number,
                currentRows.getLong(2),
                currentRows.getString(3),
                currentRows.getInt(4),
                false,
                currentRows.getString(5));
        String currentText = currentRows.getString(6);
        String localText = currentRows.getString(7);
        if (currentRows.next()) {
          throw new IllegalStateException("Duplicate inventory slot");
        }
        return new DiscardableSlot(invRow, currentText, localText);
      }
    }
  }

  private record DiscardableSlot(FeatureDb.InvRow row, String discardable, String inventoryTab) {}
}
