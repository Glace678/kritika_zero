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
import org.jfzr.economy.TradeModels;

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
      try (PreparedStatement updateCharacterInventory =
          connection.prepareStatement("UPDATE character_inventory SET equipped=0 WHERE id=?")) {
        updateCharacterInventory.setLong(1, identifier);
        updateCharacterInventory.executeUpdate();
      }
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
      try (var fix =
          connection.prepareStatement(
              "UPDATE character_inventory SET equipped=1 WHERE id=? AND equipped=0")) {
        fix.setLong(1, identifier);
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
      if (currentIdentifier > 0L && currentIdentifier != identifier) {
        try (PreparedStatement updateCharacterInventory =
            connection.prepareStatement(
                "UPDATE character_inventory SET equipped=0 WHERE id=? AND character_id=?")) {
          updateCharacterInventory.setLong(1, currentIdentifier);
          updateCharacterInventory.setLong(2, prepareInstancesId);
          updateCharacterInventory.executeUpdate();
        }
      }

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
              "UPDATE character_inventory SET equipped=1, slot_index=-1, slot_key=0 WHERE id=?")) {
        currentUpdateCharacterInventory.setLong(1, identifier);
        currentUpdateCharacterInventory.executeUpdate();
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
