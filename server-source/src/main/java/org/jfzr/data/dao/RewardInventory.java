/*
 * 【模块职责】为奖励与消耗流程增减拥有者的未装备库存。
 * 【上游入口与下游输出】QuestSync、TownShopSync 和 MailService 等传入连接，得到变更前后行。
 * 【线程模型与不变量】不自行提交；持有上限、堆叠与空槽检查须与外层交易一并回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用满包、缺物和已装备反例，调用方不能忽略余量异常。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.jfzr.feature.FeatureDb;
import org.jfzr.util.SlotKey;

public final class RewardInventory {
  private RewardInventory() {}

  public static List<FeatureDb.InventoryChange> give(
      Connection connection, long giveId, String giveKey, int giveIndex) throws Exception {
    if (giveIndex <= 0) {
      throw new IllegalArgumentException("Nonpositive item reward");
    }

    RewardDefinition reward = readRewardDefinition(connection, giveKey);
    int localNumber = reward.maxPossession();
    if (localNumber > 0
        && count(connection, giveId, giveKey) + (long) giveIndex > (long) localNumber) {
      throw new RewardInventory.Full();
    }

    int capacity = InventoryCapacityDao.capacity(connection, giveId, reward.tab());
    ArrayList entries = new ArrayList();
    int number2 =
        fillRewardStacks(connection, giveId, giveKey, giveIndex, reward, capacity, entries);
    HashSet members = readOccupiedBagSlots(connection, giveId, reward.tab());
    allocateRewardStacks(connection, giveId, giveKey, number2, reward, capacity, members, entries);
    return entries;
  }

  public static List<RewardInventory.Removed> remove(
      Connection connection, long removeId, String removeKey, int removeIndex) throws Exception {
    if (!(removeIndex >= 0 && count(connection, removeId, removeKey) >= (long) removeIndex)) {
      throw new IllegalArgumentException("Required reward item missing: " + removeKey);
    }

    ArrayList entries = new ArrayList();
    int number = removeIndex;

    for (FeatureDb.InvRow invRow : rows(connection, removeId, removeKey)) {
      if (number == 0) {
        break;
      }

      if (!invRow.equipped() && invRow.slot() >= 0) {
        int currentNumber = Math.min(number, invRow.count());
        FeatureDb.InvRow currentInvRow = null;
        if (currentNumber == invRow.count()) {
          try (PreparedStatement deleteCharacterInventory =
              connection.prepareStatement("DELETE FROM character_inventory WHERE id=?")) {
            deleteCharacterInventory.setLong(1, invRow.id());
            deleteCharacterInventory.executeUpdate();
          }
        } else {
          try (PreparedStatement updateCharacterInventory =
              connection.prepareStatement(
                  "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=?")) {
            updateCharacterInventory.setInt(1, currentNumber);
            updateCharacterInventory.setLong(2, invRow.id());
            updateCharacterInventory.executeUpdate();
          }

          currentInvRow =
              new FeatureDb.InvRow(
                  invRow.id(),
                  invRow.slot(),
                  invRow.tab(),
                  invRow.itemRowId(),
                  invRow.itemId(),
                  invRow.count() - currentNumber,
                  false,
                  invRow.optionChoice());
        }

        entries.add(new RewardInventory.Removed(invRow, currentInvRow));
        number -= currentNumber;
      }
    }

    if (number != 0) {
      throw new IllegalArgumentException("Required unequipped items missing: " + removeKey);
    } else {
      return entries;
    }
  }

  public static long count(Connection connection, long countId, String countKey) throws Exception {
    long identifier;
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0 AND slot_index>=0")) {
      findCharacterInventory.setLong(1, countId);
      findCharacterInventory.setString(2, countKey);

      try (ResultSet currentRows = findCharacterInventory.executeQuery()) {
        currentRows.next();
        identifier = currentRows.getLong(1);
      }
    }

    return identifier;
  }

  private static List<FeatureDb.InvRow> rows(Connection connection, long rowsId, String rowsKey)
      throws Exception {
    ArrayList entries = new ArrayList();

    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice FROM character_inventory WHERE character_id=? AND item_id=? ORDER BY tab,slot_index,id")) {
      findCharacterInventory.setLong(1, rowsId);
      findCharacterInventory.setString(2, rowsKey);

      try (ResultSet currentRows = findCharacterInventory.executeQuery()) {
        while (currentRows.next()) {
          entries.add(
              new FeatureDb.InvRow(
                  currentRows.getLong(1),
                  currentRows.getInt(2),
                  currentRows.getInt(3),
                  currentRows.getLong(4),
                  currentRows.getString(5),
                  currentRows.getInt(6),
                  currentRows.getInt(7) != 0,
                  currentRows.getString(8)));
        }
      }
    }

    return entries;
  }

  public static final class Full extends Exception {
    public Full() {
      super("INVENTORY_SLOTCOUNT_DEFICIENCY");
    }
  }

  public static record Removed(FeatureDb.InvRow before, FeatureDb.InvRow after) {}

  private record RewardDefinition(
      long rowId, int tab, int maxStack, int maxPossession, String grade, double durability) {}

  private static RewardDefinition readRewardDefinition(Connection connection, String giveKey)
      throws Exception {
    long identifier;
    int number;
    int currentNumber;
    int localNumber;
    String text;
    double amount;
    try (PreparedStatement findItemInfo =
        connection.prepareStatement(
            "SELECT i.row_id,m.tab_value,i.MaxStackCount,i.MaxPossessionLimit,i.Grade,i.EquipInfo_MaxDurability FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab AND m.code<>'PENDING' WHERE i.Id=? ORDER BY i.row_id LIMIT 1")) {
      findItemInfo.setString(1, giveKey);

      try (ResultSet currentRows = findItemInfo.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("Unknown reward item or inventory tab: " + giveKey);
        }

        identifier = currentRows.getLong(1);
        number = currentRows.getInt(2);
        currentNumber = Math.max(1, currentRows.getInt(3));
        localNumber = currentRows.getInt(4);
        text = currentRows.getString(5);
        amount = currentRows.getDouble(6);
      }
    }

    return new RewardDefinition(identifier, number, currentNumber, localNumber, text, amount);
  }

  private static int fillRewardStacks(
      Connection connection,
      long giveId,
      String giveKey,
      int number2,
      RewardDefinition reward,
      int capacity,
      List entries)
      throws Exception {
    int number = reward.tab();
    int currentNumber = reward.maxStack();
    long identifier = reward.rowId();
    for (FeatureDb.InvRow invRow : rows(connection, giveId, giveKey)) {
      if (number2 == 0) {
        break;
      }

      if (!invRow.equipped()
          && invRow.tab() == number
          && invRow.slot() >= 0
          && invRow.slot() < capacity
          && invRow.count() < currentNumber
          && (invRow.optionChoice() == null || invRow.optionChoice().isBlank())) {
        int number3 = Math.min(number2, currentNumber - invRow.count());

        try (PreparedStatement updateCharacterInventory =
            connection.prepareStatement(
                "UPDATE character_inventory SET stack_count=stack_count+? WHERE id=?")) {
          updateCharacterInventory.setInt(1, number3);
          updateCharacterInventory.setLong(2, invRow.id());
          updateCharacterInventory.executeUpdate();
        }

        FeatureDb.InvRow currentInvRow =
            new FeatureDb.InvRow(
                invRow.id(),
                invRow.slot(),
                number,
                identifier,
                giveKey,
                invRow.count() + number3,
                false,
                invRow.optionChoice());
        entries.add(new FeatureDb.InventoryChange(currentInvRow, number3));
        number2 -= number3;
      }
    }

    return number2;
  }

  private static HashSet readOccupiedBagSlots(Connection connection, long giveId, int number)
      throws Exception {
    HashSet members = new HashSet();

    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0")) {
      findCharacterInventory.setLong(1, giveId);
      findCharacterInventory.setInt(2, number);

      try (ResultSet localRows = findCharacterInventory.executeQuery()) {
        while (localRows.next()) {
          members.add(localRows.getInt(1));
        }
      }
    }

    return members;
  }

  private static void allocateRewardStacks(
      Connection connection,
      long giveId,
      String giveKey,
      int number2,
      RewardDefinition reward,
      int capacity,
      HashSet members,
      List entries)
      throws Exception {
    int number = reward.tab();
    int currentNumber = reward.maxStack();
    long identifier = reward.rowId();
    String text = reward.grade();
    double amount = reward.durability();
    while (number2 > 0) {
      int number4 = 0;

      while (number4 < capacity && members.contains(number4)) {
        number4++;
      }

      if (number4 >= capacity) {
        throw new RewardInventory.Full();
      }

      int number5 = Math.min(number2, currentNumber);

      try (PreparedStatement insertCharacterInventory =
          connection.prepareStatement(
              "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES(?,?,?,(SELECT COALESCE(MAX(item_serial),0)+1 FROM character_inventory),0,?,?,?,?,?,0,?)")) {
        insertCharacterInventory.setLong(1, giveId);
        insertCharacterInventory.setInt(2, SlotKey.of(number4));
        insertCharacterInventory.setInt(3, number4);
        insertCharacterInventory.setString(4, giveKey);
        insertCharacterInventory.setLong(5, identifier);
        insertCharacterInventory.setString(6, text);
        insertCharacterInventory.setDouble(7, amount);
        insertCharacterInventory.setInt(8, number5);
        insertCharacterInventory.setInt(9, number);
        insertCharacterInventory.executeUpdate();
      }

      long currentIdentifier;
      try (Statement statement = connection.createStatement();
          ResultSet rows2 = statement.executeQuery("SELECT last_insert_rowid()"); ) {
        rows2.next();
        currentIdentifier = rows2.getLong(1);
      }

      entries.add(
          new FeatureDb.InventoryChange(
              new FeatureDb.InvRow(
                  currentIdentifier, number4, number, identifier, giveKey, number5, false, null),
              number5));
      members.add(number4);
      number2 -= number5;
    }
  }
}
