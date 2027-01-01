/* 【模块职责】在角色库存与装备槽间移动单实例装备。
 * 【上游入口与下游输出】EquipmentActions 调 change，结合 equipment_slot_map、槽解锁和职业限制。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内校验来源行、目标槽和更新行数，一起提交。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测锁槽、装错部位和重复包裹槽，不拆成多次提交。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.util.SlotKey;

public final class EquipmentActionDao {
  private static final Pattern LEVEL = Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
  // Keep in sync with org.jfzr.economy.EquipmentIdentificationValues.SOURCE.
  static final String IDENTIFIED_MARKER = "p3:SDB-identify";
  static final String UNIDENTIFIED_EQUIP_ERROR = "Equipment must be identified before equipping";
  private final Database db;

  static boolean isEquipmentIdentified(String equipInfoIdentified, String optionChoice) {
    if (equipInfoIdentified == null || !"false".equalsIgnoreCase(equipInfoIdentified.trim())) {
      return true;
    }
    return optionChoice != null && optionChoice.contains(IDENTIFIED_MARKER);
  }

  static boolean hasIdentificationColumns(Connection connection) throws SQLException {
    return org.jfzr.economy.TradeModels.columnExists(
            connection, "ItemInfo", "EquipInfo_Identified")
        && org.jfzr.economy.TradeModels.columnExists(
            connection, "character_inventory", "option_choice");
  }

  public EquipmentActionDao(Database inputDb) {
    this.db = inputDb;
  }

  public EquipmentActionDao.Change change(
      long changeId, EquipmentActionCodec.Request request, boolean enabled) {
    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement()) {
      statement.execute("PRAGMA busy_timeout=5000");
      try (WriteTxn txn = new WriteTxn(connection)) {
        Change result = apply(connection, request, changeId, enabled);
        txn.commit();
        return result;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Equipment change rolled back", failure);
    }
  }

  /** The caller supplies the current owned character; no packets or status are published here. */
  public List<Change> equipPair(long character, PairSlot first, PairSlot second) {
    if (character <= 0 || first == null || second == null
        || first.slot() == second.slot() || first.uid() == second.uid()) {
      throw new IllegalArgumentException("Expected two distinct ordinary equipment targets");
    }
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute("PRAGMA busy_timeout=5000");
      try (WriteTxn txn = new WriteTxn(connection)) {
        var firstRequest = ownedRequest(connection, character, first);
        var secondRequest = ownedRequest(connection, character, second);
        var result = List.of(apply(connection, firstRequest, character, true),
            apply(connection, secondRequest, character, true));
        txn.commit();
        return result;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Equipment pair rolled back", failure);
    }
  }

  static EquipmentActionCodec.Request ownedRequest(
      Connection connection, long character, PairSlot target) throws Exception {
    String sql = """
        SELECT i.slot_index FROM character_inventory i
        JOIN inventory_tab_map t ON t.tab_value=i.tab
        WHERE i.character_id=? AND i.equipped=0 AND i.stack_count=1 AND i.slot_index>=0
          AND (i.item_serial & 4294967295)=? AND (i.item_serial_hi & 4294967295)=?
          AND t.scope='ROLE' AND t.code='EQUIPMENT_TAB'
        """;
    try (PreparedStatement find = connection.prepareStatement(sql)) {
      find.setLong(1, character);
      find.setLong(2, target.uid() & 0xffffffffL);
      find.setLong(3, target.uid() >>> 32);
      try (ResultSet rows = find.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Owned equipment UID not in bag");
        }
        int bagSlot = rows.getInt(1);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous owned equipment UID");
        }
        return new EquipmentActionCodec.Request("BASIC", target.slot(), "EQUIPMENT_TAB", bagSlot);
      }
    }
  }

  public record PairSlot(int slot, long uid) {
    public PairSlot {
      if (slot < 0 || uid == 0) {
        throw new IllegalArgumentException("Expected an ordinary slot and nonzero UID");
      }
    }
  }

  Change apply(
      Connection connection, EquipmentActionCodec.Request request, long changeId, boolean enabled)
      throws Exception {
    String text;
    String currentText;
    int number;
    try (PreparedStatement findEquipmentSlotMap =
        connection.prepareStatement(
            "SELECT m.slot,m.required_unlock,t.tab_value FROM equipment_slot_map m JOIN inventory_tab_map t ON t.code=m.inventory_tab WHERE m.equip_tab=? AND m.slot_index=? AND m.tab_index=0 AND m.inventory_tab=? AND t.scope='ROLE' AND t.code='EQUIPMENT_TAB' AND m.enabled=1")) {
      findEquipmentSlotMap.setString(1, request.equipTab());
      findEquipmentSlotMap.setInt(2, request.equipSlot());
      findEquipmentSlotMap.setString(3, request.inventoryTab());

      try (ResultSet rows = findEquipmentSlotMap.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unsupported equipment location");
        }

        text = rows.getString(1);
        currentText = rows.getString(2);
        number = rows.getInt(3);
      }
    }

    if (currentText != null
        && !currentText.isBlank()
        && !unlocked(connection, changeId, currentText)) {
      throw new IllegalArgumentException("Equipment slot is locked");
    }

    FeatureDb.InvRow invRow =
        validateEquipmentChangeSource(connection, changeId, number, request, text, enabled);

    FeatureDb.InvRow currentInvRow = bag(connection, changeId, number, request.inventorySlot());
    return new Change(enabled, text, number, request.inventorySlot(), currentInvRow,
        enabled ? invRow.id() : 0L);
  }

  private FeatureDb.InvRow validateEquipmentChangeSource(
      Connection connection,
      long changeId,
      int number,
      EquipmentActionCodec.Request request,
      String text,
      boolean enabled)
      throws Exception {
    int capacity = InventoryCapacityDao.capacity(connection, changeId, number);
    if (request.inventorySlot() < 0 || request.inventorySlot() >= capacity) {
      throw new IllegalArgumentException("Inventory slot is locked");
    }

    var source = bag(connection, changeId, number, request.inventorySlot());
    Long previous = equippedInstance(connection, changeId, text);
    if (enabled) {
      equipFromBag(connection, changeId, number, request.inventorySlot(), text, source, previous);
    } else {
      unequipToBag(connection, changeId, number, request.inventorySlot(), text, source, previous);
    }
    return source;
  }

  private static Long equippedInstance(Connection connection, long role, String slot) throws Exception {
    try (var query = connection.prepareStatement(
        "SELECT instance_id FROM character_equipment WHERE character_id=? AND slot=?")) {
      query.setLong(1, role);
      query.setString(2, slot);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long instanceId = rows.getLong(1);
        return rows.wasNull() || instanceId <= 0L ? null : instanceId;
      }
    }
  }

  private static void equipFromBag(Connection connection, long role, int tab, int bagSlot,
      String slot, FeatureDb.InvRow source, Long previous) throws Exception {
    if (source == null || source.count() != 1) {
      throw new IllegalArgumentException("No single equipment instance at source");
    }
    boolean bindOnEquip = validate(connection, role, source, slot);
    if (previous != null) {
      moveToBag(connection, role, previous, tab, bagSlot);
    }
    String expireClause =
        org.jfzr.economy.TradeModels.columnExists(connection, "character_inventory", "expire_time")
            ? " AND (coalesce(expire_time,'')='' OR julianday(expire_time)>julianday('now'))"
            : "";
    String bindClause =
        bindOnEquip
                && org.jfzr.economy.TradeModels.columnExists(
                    connection, "character_inventory", "is_bound")
            ? ",is_bound=1"
            : "";
    try (var update = connection.prepareStatement(
        "UPDATE character_inventory SET equipped=1,slot_index=-1,slot_key=0"
            + bindClause
            + " WHERE id=? AND character_id=? AND equipped=0"
            + expireClause)) {
      update.setLong(1, source.id());
      update.setLong(2, role);
      if (update.executeUpdate() != 1) {
        throw new IllegalArgumentException("Expired or changed equipment source");
      }
    }
    try (var write = connection.prepareStatement(
        "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source)"
            + " VALUES(?,?,?,?,'inventory-equip') ON CONFLICT(character_id,slot)"
            + " DO UPDATE SET equip_id=excluded.equip_id,instance_id=excluded.instance_id,"
            + " source=excluded.source,updated_at=CURRENT_TIMESTAMP")) {
      write.setLong(1, role);
      write.setString(2, slot);
      write.setLong(3, source.itemRowId());
      write.setLong(4, source.id());
      if (write.executeUpdate() != 1) {
        throw new java.sql.SQLException("Equipment slot was not saved");
      }
    }
  }

  private static void unequipToBag(Connection connection, long role, int tab, int bagSlot,
      String slot, FeatureDb.InvRow source, Long previous) throws Exception {
    if (previous == null || previous <= 0L || source != null) {
      throw new IllegalArgumentException("Unequip requires an equipped instance and an empty destination");
    }
    moveToBag(connection, role, previous, tab, bagSlot);
    try (var remove = connection.prepareStatement(
        "DELETE FROM character_equipment WHERE character_id=? AND slot=? AND instance_id=?")) {
      remove.setLong(1, role);
      remove.setString(2, slot);
      remove.setLong(3, previous);
      if (remove.executeUpdate() != 1) {
        throw new IllegalStateException("Equipment changed");
      }
    }
  }

  private static boolean validate(
      Connection connection, long validateId, FeatureDb.InvRow invRow, String validateKey)
      throws Exception {
    String expireClause =
        org.jfzr.economy.TradeModels.columnExists(connection, "character_inventory", "expire_time")
            ? " AND (coalesce(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
            : "";
    String bindColumn =
        org.jfzr.economy.TradeModels.columnExists(connection, "ItemInfo", "BindType")
            ? ",i.BindType"
            : ",''";
    String identifyColumns =
        hasIdentificationColumns(connection)
            ? ",i.EquipInfo_Identified,v.option_choice"
            : ",NULL,NULL";
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT i.EquipInfo_EquipPart,i.EquipInfo_EquipCategory,i.EquipInfo_LimitLevel,i.StatusCondition_key,ch.level,ci.EquipCategories"
                + bindColumn
                + identifyColumns
                + " FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id JOIN game_character ch ON ch.id=v.character_id JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE v.id=? AND v.character_id=?"
                + expireClause)) {
      findCharacterInventory.setLong(1, invRow.id());
      findCharacterInventory.setLong(2, validateId);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Equipment part mismatch");
        }
        validateRequirements(rows, validateKey);
        String bindType = rows.getString(7);
        return bindType != null && "BIND_ON_EQUIP".equalsIgnoreCase(bindType.trim());
      }
    }
  }

  private static void validateRequirements(ResultSet rows, String slot) throws Exception {
    if (!slot.equals(rows.getString(1))) {
      throw new IllegalArgumentException("Equipment part mismatch");
    }
    String allowed = rows.getString(6);
    String category = rows.getString(2);
    if (category != null && !category.isBlank()
        && (allowed == null || !Arrays.asList(allowed.split("\\|")).contains(category))) {
      throw new IllegalArgumentException("Equipment category is not allowed for this class");
    }
    validateEquipmentLevelRange(rows);
    String condition = rows.getString(4);
    if (condition != null && !condition.isBlank()) {
      throw new IllegalArgumentException("Equipment has an unsupported nonempty status condition");
    }
    if (!isEquipmentIdentified(rows.getString(8), rows.getString(9))) {
      throw new IllegalArgumentException(UNIDENTIFIED_EQUIP_ERROR);
    }
  }

  private static FeatureDb.InvRow bag(
      Connection connection, long bagId, int bagIndex, int inputBagIndex) throws Exception {
    FeatureDb.InvRow invRow;
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,item_row_id,item_id,stack_count,option_choice FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0")) {
      findCharacterInventory.setLong(1, bagId);
      findCharacterInventory.setInt(2, bagIndex);
      findCharacterInventory.setInt(3, inputBagIndex);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          return null;
        }

        FeatureDb.InvRow currentInvRow =
            FeatureDb.InvRow.fromBagResultSet(rows, bagIndex, inputBagIndex);
        if (rows.next()) {
          throw new IllegalStateException("Duplicate bag slot");
        }

        invRow = currentInvRow;
      }
    }

    return invRow;
  }

  private static void moveToBag(
      Connection connection,
      long moveToBagId,
      long inputMoveToBagId,
      int moveToBagIndex,
      int inputMoveToBagIndex)
      throws Exception {
    try (PreparedStatement updateCharacterInventory =
        connection.prepareStatement(
            "UPDATE character_inventory SET equipped=0,tab=?,slot_index=?,slot_key=? WHERE id=? AND character_id=? AND equipped=1")) {
      updateCharacterInventory.setInt(1, moveToBagIndex);
      updateCharacterInventory.setInt(2, inputMoveToBagIndex);
      updateCharacterInventory.setInt(3, SlotKey.of(inputMoveToBagIndex));
      updateCharacterInventory.setLong(4, inputMoveToBagId);
      updateCharacterInventory.setLong(5, moveToBagId);
      if (updateCharacterInventory.executeUpdate() != 1) {
        throw new IllegalStateException("Equipped instance missing");
      }
    }
  }

  private static boolean unlocked(Connection connection, long unlockedId, String unlockedKey)
      throws Exception {
    boolean enabled;
    try (PreparedStatement findCharacterQuestEquipUnlock =
        connection.prepareStatement(
            "SELECT 1 FROM character_quest_equip_unlock WHERE character_id=? AND equip_part=? LIMIT 1")) {
      findCharacterQuestEquipUnlock.setLong(1, unlockedId);
      findCharacterQuestEquipUnlock.setString(2, unlockedKey);

      try (ResultSet rows = findCharacterQuestEquipUnlock.executeQuery()) {
        enabled = rows.next();
      }
    }

    return enabled;
  }

  public static record Change(
      boolean equip,
      String slot,
      int tab,
      int bagSlot,
      FeatureDb.InvRow bagItem,
      long equippedInstance) {}

  private static void validateEquipmentLevelRange(ResultSet rows) throws Exception {
    String localText = rows.getString(3);
    if (localText != null && !localText.isBlank()) {
      Matcher matcher = LEVEL.matcher(localText);
      if (!matcher.matches()) {
        throw new IllegalArgumentException("Unsupported equipment level rule");
      }

      if (rows.getInt(5) < Integer.parseInt(matcher.group(1))
          || rows.getInt(5) > Integer.parseInt(matcher.group(2))) {
        throw new IllegalArgumentException("Equipment level requirement");
      }
    }
  }
}
