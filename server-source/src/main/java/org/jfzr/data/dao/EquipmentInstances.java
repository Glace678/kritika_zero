// 【模块职责】按已有拥有者和槽位准备装备实例或替换已不可用实例。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.util.SlotKey;

final class EquipmentInstances {
  static long replacementInstance(Connection connection, long owner, String item, String slot)
      throws Exception {
    StringBuilder sql =
        new StringBuilder(
            "SELECT i.id FROM character_inventory i WHERE i.character_id=? AND i.item_id=?"
                + " AND i.stack_count = 1 AND i.id NOT IN (SELECT instance_id FROM"
                + " character_equipment WHERE instance_id IS NOT NULL AND NOT(character_id=? AND"
                + " slot=?))");
    if (EquipmentDefinitionStatus.hasTable(connection, "p3_worn")) {
      sql.append(
          " AND NOT EXISTS(SELECT 1 FROM p3_worn w WHERE w.character_id=i.character_id AND"
              + " w.instance=i.id)");
    }
    if (EquipmentDefinitionStatus.hasTable(connection, "p8_imprinting_slot")) {
      sql.append(
          " AND NOT EXISTS(SELECT 1 FROM p8_imprinting_slot p WHERE p.character_id=i.character_id"
              + " AND p.instance_id=i.id)");
    }
    if (TradeModels.columnExists(connection, "character_inventory", "expire_time")) {
      sql.append(
          " AND (coalesce(i.expire_time,'')='' OR julianday(i.expire_time)>julianday('now'))");
    }
    sql.append(" ORDER BY i.equipped DESC,i.id LIMIT 1");
    try (var statement = connection.prepareStatement(sql.toString())) {
      statement.setLong(1, owner);
      statement.setString(2, item);
      statement.setLong(3, owner);
      statement.setString(4, slot);
      try (var row = statement.executeQuery()) {
        return row.next() ? row.getLong(1) : 0;
      }
    }
  }

  static void prepareInstances(EquipmentDao owner, Connection connection, long prepareInstancesId)
      throws Exception {
    ArrayList currentEntries = new ArrayList();

    try (PreparedStatement findCharacterEquipment =
        connection.prepareStatement(
            "SELECT"
                + " e.slot,e.equip_id,e.instance_id,d.item_def_id,d.grade,i.EquipInfo_MaxDurability,i.row_id"
                + " FROM character_equipment e LEFT JOIN item_detail d ON d.equip_id=e.equip_id"
                + " LEFT JOIN ItemInfo i ON i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE"
                + " j.Id=d.item_def_id) WHERE e.character_id=? ORDER BY e.slot")) {
      findCharacterEquipment.setLong(1, prepareInstancesId);

      try (ResultSet rows = findCharacterEquipment.executeQuery()) {
        while (rows.next()) {
          currentEntries.add(
              new Object[] {
                rows.getString(1),
                rows.getLong(2),
                rows.getObject(3),
                rows.getString(4),
                rows.getString(5),
                rows.getString(6),
                rows.getObject(7)
              });
        }
      }
    }

    for (Object[] arguments :
        (java.lang.Iterable<Object[]>) (java.lang.Iterable<?>) (currentEntries)) {
      prepareEquipmentInstance(connection, prepareInstancesId, arguments);
    }

    clearStaleEquipped(connection, prepareInstancesId);
  }

  static void clearStaleEquipped(Connection connection, long clearStaleEquippedId)
      throws Exception {
    ArrayList currentEntries = new ArrayList();
    StringBuilder sql =
        new StringBuilder(
            "SELECT id FROM character_inventory WHERE character_id=? AND equipped<>0 AND id NOT IN"
                + " (SELECT instance_id FROM character_equipment WHERE character_id=? AND"
                + " instance_id IS NOT NULL)");
    if (EquipmentDefinitionStatus.hasTable(connection, "p3_worn")) {
      sql.append(" AND id NOT IN (SELECT instance FROM p3_worn)");
    }
    if (EquipmentDefinitionStatus.hasTable(connection, "p8_imprinting_slot")) {
      sql.append(
          " AND NOT EXISTS(SELECT 1 FROM p8_imprinting_slot p WHERE"
              + " p.character_id=character_inventory.character_id AND"
              + " p.instance_id=character_inventory.id)");
    }

    try (PreparedStatement findCharacterInventory = connection.prepareStatement(sql.toString())) {
      findCharacterInventory.setLong(1, clearStaleEquippedId);
      findCharacterInventory.setLong(2, clearStaleEquippedId);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        while (rows.next()) {
          currentEntries.add(rows.getLong(1));
        }
      }
    }

    for (long identifier : (java.lang.Iterable<Long>) (java.lang.Iterable<?>) (currentEntries)) {
      unequipToFreeBagSlot(connection, clearStaleEquippedId, identifier);
    }
  }

  static void unequipToFreeBagSlot(Connection connection, long characterId, long rowId)
      throws Exception {
    boolean hasTab = TradeModels.columnExists(connection, "character_inventory", "tab");
    int currentTab;
    int currentSlot;
    String lookupSql =
        hasTab
            ? "SELECT tab, slot_index FROM character_inventory WHERE id=? AND character_id=?"
            : "SELECT 0, slot_index FROM character_inventory WHERE id=? AND character_id=?";
    try (PreparedStatement find = connection.prepareStatement(lookupSql)) {
      find.setLong(1, rowId);
      find.setLong(2, characterId);
      try (ResultSet rows = find.executeQuery()) {
        if (!rows.next()) {
          return;
        }
        currentTab = rows.getInt(1);
        currentSlot = rows.getInt(2);
      }
    }

    int targetTab = hasTab ? resolveTargetTab(connection, currentTab) : 0;
    int capacity = resolveBagCapacity(connection, characterId, targetTab);
    int limit = Math.min(capacity, SlotKey.MAX_SLOT_INDEX + 1);
    Set<Integer> occupied = occupiedBagSlots(connection, characterId, targetTab, rowId, hasTab);
    int freeSlot =
        (currentTab == targetTab
                && currentSlot >= 0
                && currentSlot < limit
                && !occupied.contains(currentSlot))
            ? currentSlot
            : findFreeSlot(occupied, limit);
    if (freeSlot < 0) {
      throw new IllegalStateException("Equipment bag has no free slot for stale equipped item");
    }

    updateUnequippedBagSlot(connection, characterId, rowId, targetTab, freeSlot, hasTab);
  }

  private static int resolveTargetTab(Connection connection, int currentTab) throws Exception {
    if (!EquipmentDefinitionStatus.hasTable(connection, "inventory_tab_map")) {
      return Math.max(0, currentTab);
    }
    try (PreparedStatement check =
        connection.prepareStatement(
            "SELECT 1 FROM inventory_tab_map WHERE tab_value=? AND code<>'PENDING' LIMIT 1")) {
      check.setInt(1, currentTab);
      try (ResultSet rows = check.executeQuery()) {
        if (rows.next()) {
          return currentTab;
        }
      }
    }
    try (PreparedStatement lookup =
        connection.prepareStatement(
            "SELECT tab_value FROM inventory_tab_map"
                + " WHERE scope='ROLE' AND code='EQUIPMENT_TAB' LIMIT 1");
        ResultSet rows = lookup.executeQuery()) {
      if (rows.next()) {
        return rows.getInt(1);
      }
    }
    return Math.max(0, currentTab);
  }

  private static int resolveBagCapacity(Connection connection, long characterId, int targetTab)
      throws Exception {
    if (!EquipmentDefinitionStatus.hasTable(connection, "inventory_tab_map")
        || !EquipmentDefinitionStatus.hasTable(connection, "InventoryExtendLevelInfo")
        || !EquipmentDefinitionStatus.hasTable(connection, "character_inventory_expansion")
        || !EquipmentDefinitionStatus.hasTable(connection, "game_character")) {
      return FeatureConfig.INVENTORY_CAP;
    }
    return InventoryCapacityDao.capacity(connection, characterId, targetTab);
  }

  private static Set<Integer> occupiedBagSlots(
      Connection connection, long characterId, int targetTab, long excludeRowId, boolean hasTab)
      throws Exception {
    Set<Integer> occupied = new HashSet<>();
    String sql =
        hasTab
            ? "SELECT slot_index FROM character_inventory"
                + " WHERE character_id=? AND tab=? AND equipped=0 AND id<>?"
            : "SELECT slot_index FROM character_inventory"
                + " WHERE character_id=? AND equipped=0 AND id<>?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      if (hasTab) {
        query.setInt(2, targetTab);
        query.setLong(3, excludeRowId);
      } else {
        query.setLong(2, excludeRowId);
      }
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          occupied.add(rows.getInt(1));
        }
      }
    }
    return occupied;
  }

  private static int findFreeSlot(Set<Integer> occupied, int limit) {
    for (int slot = 0; slot < limit; slot++) {
      if (!occupied.contains(slot)) {
        return slot;
      }
    }
    return -1;
  }

  private static void updateUnequippedBagSlot(
      Connection connection,
      long characterId,
      long rowId,
      int targetTab,
      int freeSlot,
      boolean hasTab)
      throws Exception {
    String sql =
        hasTab
            ? "UPDATE character_inventory SET equipped=0, tab=?, slot_index=?, slot_key=?"
                + " WHERE id=? AND character_id=?"
            : "UPDATE character_inventory SET equipped=0, slot_index=?, slot_key=?"
                + " WHERE id=? AND character_id=?";
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      int param = 1;
      if (hasTab) {
        update.setInt(param++, targetTab);
      }
      update.setInt(param++, freeSlot);
      update.setInt(param++, SlotKey.of(freeSlot));
      update.setLong(param++, rowId);
      update.setLong(param, characterId);
      update.executeUpdate();
    }
  }

  static void ensureSerial(Connection connection, long ensureSerialId) throws Exception {
    boolean enabled;
    try (PreparedStatement findCharacterInventory =
        connection.prepareStatement(
            "SELECT item_serial,item_serial_hi FROM character_inventory WHERE id=?")) {
      findCharacterInventory.setLong(1, ensureSerialId);

      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        enabled = rows.next() && rows.getLong(1) == 0L && rows.getLong(2) == 0L;
      }
    }

    if (enabled) {
      if (ensureSerialId > 4294967295L) {
        throw new IllegalStateException("Equipment serial namespace exhausted");
      }

      try (PreparedStatement updateCharacterInventory =
          connection.prepareStatement(
              "UPDATE character_inventory SET item_serial=?,item_serial_hi=? WHERE id=?")) {
        updateCharacterInventory.setLong(1, ensureSerialId);
        updateCharacterInventory.setLong(2, 1246124626L);
        updateCharacterInventory.setLong(3, ensureSerialId);
        updateCharacterInventory.executeUpdate();
      }
    }
  }

  static void prepareEquipmentInstance(
      Connection connection, long prepareInstancesId, Object[] arguments) throws Exception {
    String text = (String) arguments[3];
    if (text == null || text.isBlank() || arguments[6] == null) {
      throw new IllegalStateException(
          "Unknown equipped definition: "
              + prepareInstancesId
              + "/"
              + arguments[0]
              + "="
              + arguments[1]);
    }

    long identifier = arguments[2] instanceof Number number ? number.longValue() : 0L;
    boolean enabled = false;
    if (identifier > 0L) {
      try (PreparedStatement findCharacterInventory =
          connection.prepareStatement(
              "SELECT 1 FROM character_inventory WHERE id=? AND character_id=? AND item_id=?")) {
        findCharacterInventory.setLong(1, identifier);
        findCharacterInventory.setLong(2, prepareInstancesId);
        findCharacterInventory.setString(3, text);

        try (ResultSet currentRows = findCharacterInventory.executeQuery()) {
          enabled = currentRows.next();
        }
      }
    }

    if (enabled) {
      ensureSerial(connection, identifier);
      long equipId = (Long) arguments[1];
      try (var fix =
          connection.prepareStatement(
              "UPDATE character_inventory SET equipped=1, slot_index=-1, slot_key=0,"
                  + " item_row_id=? WHERE id=? AND character_id=? AND (equipped=0 OR"
                  + " slot_index<>-1 OR slot_key<>0 OR item_row_id IS NULL OR item_row_id<>?)")) {
        fix.setLong(1, equipId);
        fix.setLong(2, identifier);
        fix.setLong(3, prepareInstancesId);
        fix.setLong(4, equipId);
        fix.executeUpdate();
      }
    } else {
      long currentIdentifier = identifier;
      identifier = 0L;

      identifier = replacementInstance(connection, prepareInstancesId, text, (String) arguments[0]);

      if (identifier == 0L) {
        identifier = createReplacementInstance(connection, prepareInstancesId, arguments, text);
      }

      ensureSerial(connection, identifier);
      try (PreparedStatement updateCharacterEquipment =
          connection.prepareStatement(
              "UPDATE character_equipment SET instance_id=? WHERE character_id=? AND slot=?")) {
        updateCharacterEquipment.setLong(1, identifier);
        updateCharacterEquipment.setLong(2, prepareInstancesId);
        updateCharacterEquipment.setString(3, (String) arguments[0]);
        updateCharacterEquipment.executeUpdate();
      }

      try (PreparedStatement currentUpdateCharacterInventory =
          connection.prepareStatement(
              "UPDATE character_inventory SET equipped=1, slot_index=-1, slot_key=0,"
                  + " item_row_id=? WHERE id=? AND character_id=?")) {
        currentUpdateCharacterInventory.setLong(1, (Long) arguments[1]);
        currentUpdateCharacterInventory.setLong(2, identifier);
        currentUpdateCharacterInventory.setLong(3, prepareInstancesId);
        currentUpdateCharacterInventory.executeUpdate();
      }

      if (currentIdentifier > 0L && currentIdentifier != identifier) {
        unequipToFreeBagSlot(connection, prepareInstancesId, currentIdentifier);
      }
    }
  }

  static long createReplacementInstance(
      Connection connection, long prepareInstancesId, Object[] arguments, String text)
      throws java.sql.SQLException {
    try (PreparedStatement insertCharacterInventory =
        connection.prepareStatement(
            "INSERT INTO"
                + (" character_inventory(character_id,slot_key,slot_index,item_serial,item_"
                    + "serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped)")
                + " VALUES(?,0,-1,0,0,?,?,?,?,1,1)")) {
      insertCharacterInventory.setLong(1, prepareInstancesId);
      insertCharacterInventory.setString(2, text);
      insertCharacterInventory.setLong(3, (Long) arguments[1]);
      insertCharacterInventory.setString(4, (String) arguments[4]);
      insertCharacterInventory.setDouble(
          5, (double) EquipmentDefinitionStatus.parseFloat((String) arguments[5], 100.0F));
      insertCharacterInventory.executeUpdate();
    }

    try (Statement statement = connection.createStatement();
        ResultSet localRows = statement.executeQuery("SELECT last_insert_rowid()"); ) {
      localRows.next();
      return localRows.getLong(1);
    }
  }
}
