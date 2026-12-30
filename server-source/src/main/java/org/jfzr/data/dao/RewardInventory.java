/* 【模块职责】为奖励与消耗流程增减拥有者的未装备库存。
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
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;
import org.jfzr.util.SlotKey;

public final class RewardInventory {
  private static final String PERMANENT_ONLY = "coalesce(expire_time,'')=''";
  private static final String NOT_EXPIRED =
      "(coalesce(expire_time,'')='' OR julianday(expire_time)>julianday('now'))";

  private RewardInventory() {}

  public static List<FeatureDb.InventoryChange> give(
      Connection connection, long owner, String item, int quantity) throws Exception {
    return give(connection, owner, item, quantity, true);
  }

  public static List<FeatureDb.InventoryChange> give(
      Connection connection, long owner, String item, int quantity, boolean allowTopUp)
      throws Exception {
    return giveWithOutcome(connection, owner, item, quantity, allowTopUp).all();
  }

  static GiveOutcome giveWithOutcome(
      Connection connection, long owner, String item, int quantity, boolean allowTopUp)
      throws Exception {
    if (quantity <= 0) {
      throw new IllegalArgumentException("Nonpositive item reward");
    }
    var reward = readRewardDefinition(connection, item);
    if (reward.maxPossession() > 0
        && Math.addExact(totalCount(connection, owner, item), quantity) > reward.maxPossession()) {
      throw new Full();
    }
    int capacity = InventoryCapacityDao.capacity(connection, owner, reward.tab());
    var all = new ArrayList<FeatureDb.InventoryChange>();
    var created = new ArrayList<FeatureDb.InventoryChange>();
    int remaining = allowTopUp
        ? fillRewardStacks(connection, owner, item, quantity, reward, capacity, all)
        : quantity;
    if (remaining > 0) {
      allocateRewardStacks(connection, owner, item, remaining, reward, capacity, created);
      all.addAll(created);
    }
    return new GiveOutcome(all, created);
  }

  static String defaultGrade(Connection connection, String item) throws Exception {
    String sql =
        "SELECT i.Grade FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab"
            + " AND m.code<>'PENDING' WHERE i.Id=? ORDER BY i.row_id LIMIT 1";
    try (PreparedStatement findItem = connection.prepareStatement(sql)) {
      findItem.setString(1, item);
      try (ResultSet rows = findItem.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  static String normalizeGrade(String grade, String defaultGrade) {
    if (grade == null || grade.isBlank()) {
      return defaultGrade == null ? "" : defaultGrade.trim();
    }
    return grade.trim();
  }

  public static List<Removed> remove(Connection connection, long owner, String item, int quantity)
      throws Exception {
    return remove(connection, owner, item, quantity, true);
  }

  public static List<Removed> remove(
      Connection connection, long owner, String item, int quantity, boolean allowExpirable)
      throws Exception {
    if (quantity < 0 || count(connection, owner, item, allowExpirable) < quantity) {
      throw new IllegalArgumentException("Required reward item missing: " + item);
    }
    var changes = new ArrayList<Removed>();
    int remaining = quantity;
    for (var row : rows(connection, owner, item, expiryFilter(connection, allowExpirable))) {
      if (remaining == 0) {
        break;
      }
      if (row.equipped() || row.slot() < 0) {
        continue;
      }
      int taken = Math.min(remaining, row.count());
      changes.add(new Removed(row, removeFromStack(connection, row, taken)));
      remaining -= taken;
    }
    if (remaining != 0) {
      throw new IllegalArgumentException("Required unequipped items missing: " + item);
    }
    return changes;
  }

  private static FeatureDb.InvRow removeFromStack(Connection connection, FeatureDb.InvRow row, int taken)
      throws Exception {
    if (taken == row.count()) {
      try (var remove = connection.prepareStatement("DELETE FROM character_inventory WHERE id=?")) {
        remove.setLong(1, row.id());
        if (remove.executeUpdate() != 1) {
          throw new java.sql.SQLException("Reward inventory removal was not persisted");
        }
      }
      return null;
    }
    try (var update = connection.prepareStatement("UPDATE character_inventory SET stack_count=stack_count-? WHERE id=?")) {
      update.setInt(1, taken);
      update.setLong(2, row.id());
      if (update.executeUpdate() != 1) {
        throw new java.sql.SQLException("Reward inventory removal was not persisted");
      }
    }
    return new FeatureDb.InvRow(row.id(), row.slot(), row.tab(), row.itemRowId(), row.itemId(),
        row.count() - taken, false, row.optionChoice());
  }

  public static long count(Connection connection, long countId, String countKey) throws Exception {
    return count(connection, countId, countKey, true);
  }

  public static long count(
      Connection connection, long countId, String countKey, boolean allowExpirable)
      throws Exception {
    long identifier;
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND"
                + " item_id=? AND equipped=0 AND slot_index>=0 AND "
                + expiryFilter(connection, allowExpirable))) {
      findCharacterInventory.setLong(1, countId);
      findCharacterInventory.setString(2, countKey);

      try (ResultSet currentRows = findCharacterInventory.executeQuery()) {
        currentRows.next();
        identifier = currentRows.getLong(1);
      }
    }

    return identifier;
  }

  public static long totalCount(Connection connection, long owner, String item) throws Exception {
    long bagTotal = bagTotalCount(connection, owner, item);
    if (!tableExists(connection, "p8_bank_item")) {
      return bagTotal;
    }
    return Math.addExact(bagTotal, personalBankCount(connection, owner, item));
  }

  private static long bagTotalCount(Connection connection, long owner, String item)
      throws Exception {
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      findCharacterInventory.setLong(1, owner);
      findCharacterInventory.setString(2, item);
      try (ResultSet currentRows = findCharacterInventory.executeQuery()) {
        currentRows.next();
        return currentRows.getLong(1);
      }
    }
  }

  private static long personalBankCount(Connection connection, long owner, String item)
      throws Exception {
    try (PreparedStatement findPersonalBank =
        connection.prepareStatement(
            "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item WHERE owner_id=? AND category=0 AND item_id=?")) {
      findPersonalBank.setLong(1, owner);
      findPersonalBank.setString(2, item);
      try (ResultSet currentRows = findPersonalBank.executeQuery()) {
        currentRows.next();
        return currentRows.getLong(1);
      }
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws Exception {
    try (PreparedStatement findTable =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      findTable.setString(1, tableName);
      try (ResultSet currentRows = findTable.executeQuery()) {
        return currentRows.next();
      }
    }
  }


  private static String expiryFilter(Connection connection, boolean allowExpirable)
      throws Exception {
    if (!TradeModels.columnExists(connection, "character_inventory", "expire_time")) {
      return "1=1";
    }
    return allowExpirable ? NOT_EXPIRED : PERMANENT_ONLY;
  }

  private static List<FeatureDb.InvRow> rows(
      Connection connection, long rowsId, String rowsKey, String expiryPredicate)
      throws Exception {
    var entries = new ArrayList<FeatureDb.InvRow>();

    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice FROM"
                + " character_inventory WHERE character_id=? AND item_id=? AND "
                + expiryPredicate
                + " ORDER BY tab,slot_index,id")) {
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

  record GiveOutcome(
      List<FeatureDb.InventoryChange> all, List<FeatureDb.InventoryChange> created) {}

  private record StackCandidate(
      FeatureDb.InvRow row, String grade, int enhanceLevel, boolean hasInstanceStatus) {}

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

  private static List<StackCandidate> topUpCandidates(
      Connection connection, long owner, String item, String expiryPredicate) throws Exception {
    String gradeExpr =
        TradeModels.columnExists(connection, "character_inventory", "grade") ? "grade" : "''";
    String enhanceExpr =
        TradeModels.columnExists(connection, "character_inventory", "enhance_level")
            ? "COALESCE(enhance_level,0)"
            : "0";
    String statusExpr =
        tableExists(connection, "equipment_instance_status")
            ? "EXISTS(SELECT 1 FROM equipment_instance_status eis"
                + " WHERE eis.instance_id=character_inventory.id)"
            : "0";
    String sql =
        "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice,"
            + gradeExpr + "," + enhanceExpr + "," + statusExpr
            + " FROM character_inventory WHERE character_id=? AND item_id=? AND "
            + expiryPredicate + " ORDER BY tab,slot_index,id";
    var candidates = new ArrayList<StackCandidate>();
    try (PreparedStatement find = connection.prepareStatement(sql)) {
      find.setLong(1, owner);
      find.setString(2, item);
      try (ResultSet rows = find.executeQuery()) {
        while (rows.next()) {
          var invRow = new FeatureDb.InvRow(
              rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getLong(4),
              rows.getString(5), rows.getInt(6), rows.getInt(7) != 0, rows.getString(8));
          candidates.add(new StackCandidate(
              invRow, rows.getString(9), rows.getInt(10), rows.getInt(11) != 0));
        }
      }
    }
    return candidates;
  }

  private static int fillRewardStacks(Connection connection, long owner, String item, int remaining,
      RewardDefinition reward, int capacity, List<FeatureDb.InventoryChange> changes) throws Exception {
    for (var candidate : topUpCandidates(connection, owner, item, expiryFilter(connection, false))) {
      if (remaining == 0) {
        break;
      }
      if (!canTopUp(candidate, reward, capacity)) {
        continue;
      }
      var row = candidate.row();
      int added = Math.min(remaining, reward.maxStack() - row.count());
      try (var update = connection.prepareStatement("UPDATE character_inventory SET stack_count=stack_count+? WHERE id=?")) {
        update.setInt(1, added);
        update.setLong(2, row.id());
        if (update.executeUpdate() != 1) {
          throw new java.sql.SQLException("Reward stack update was not persisted");
        }
      }
      var current = new FeatureDb.InvRow(row.id(), row.slot(), reward.tab(), reward.rowId(), item,
          row.count() + added, false, row.optionChoice());
      changes.add(new FeatureDb.InventoryChange(current, added));
      remaining -= added;
    }
    return remaining;
  }

  private static boolean canTopUp(StackCandidate candidate, RewardDefinition reward, int capacity) {
    var row = candidate.row();
    String expectedGrade = normalizeGrade(reward.grade(), "");
    String actualGrade = normalizeGrade(candidate.grade(), reward.grade());
    return !row.equipped()
        && row.tab() == reward.tab()
        && row.slot() >= 0
        && row.slot() < capacity
        && row.count() < reward.maxStack()
        && (row.optionChoice() == null || row.optionChoice().isBlank())
        && candidate.enhanceLevel() == 0
        && !candidate.hasInstanceStatus()
        && actualGrade.equalsIgnoreCase(expectedGrade);
  }

  private static HashSet<Integer> occupiedSlots(Connection connection, long owner, int tab) throws Exception {
    var occupied = new HashSet<Integer>();
    String select = "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0";
    try (var find = connection.prepareStatement(select)) {
      find.setLong(1, owner);
      find.setInt(2, tab);
      try (var rows = find.executeQuery()) {
        while (rows.next()) {
          occupied.add(rows.getInt(1));
        }
      }
    }
    return occupied;
  }

  private static final String INSERT_STACK = """
      INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
                                     item_id,item_row_id,grade,durability,stack_count,equipped,tab)
      VALUES(?,?,?,?,0,?,?,?,?,?,0,?)
      """;

  private static void allocateRewardStacks(Connection connection, long owner, String item, int remaining,
      RewardDefinition reward, int capacity, List<FeatureDb.InventoryChange> changes) throws Exception {
    var occupied = occupiedSlots(connection, owner, reward.tab());
    InventorySerialAllocator.ensureSchema(connection);
    int slot = 0;
    try (var insert = connection.prepareStatement(INSERT_STACK); var ids = connection.createStatement()) {
      while (remaining > 0) {
        while (slot < capacity && occupied.contains(slot)) {
          slot++;
        }
        if (slot >= capacity) {
          throw new Full();
        }
        int stack = Math.min(remaining, reward.maxStack());
        long serial = InventorySerialAllocator.nextLowSerial(connection);
        var row = insertStack(insert, ids, owner, serial, item, reward, slot, stack);
        changes.add(new FeatureDb.InventoryChange(row, stack));
        remaining -= stack;
        slot++; // These inserts always take the first free slot; no earlier one can reopen here.
      }
    }
  }

  private static FeatureDb.InvRow insertStack(PreparedStatement insert, Statement ids, long owner,
      long serial, String item, RewardDefinition reward, int slot, int stack) throws Exception {
    insert.setLong(1, owner);
    insert.setInt(2, SlotKey.of(slot));
    insert.setInt(3, slot);
    insert.setLong(4, serial);
    insert.setString(5, item);
    insert.setLong(6, reward.rowId());
    insert.setString(7, reward.grade());
    insert.setDouble(8, reward.durability());
    insert.setInt(9, stack);
    insert.setInt(10, reward.tab());
    if (insert.executeUpdate() != 1) {
      throw new java.sql.SQLException("Reward stack insert was not persisted");
    }
    try (var result = ids.executeQuery("SELECT last_insert_rowid()")) {
      result.next();
      return new FeatureDb.InvRow(result.getLong(1), slot, reward.tab(), reward.rowId(), item,
          stack, false, null);
    }
  }
}
