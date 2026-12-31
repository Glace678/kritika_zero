// 【模块职责】按已有拥有者和槽位准备装备实例或替换已不可用实例。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import org.jfzr.economy.TradeModels;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;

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

  private record Entry(String slot, long equipId, long instanceId, String itemId,
      String grade, String maxDurability, boolean definitionFound) {}

  static void prepareInstances(EquipmentDao owner, Connection connection, long characterId)
      throws Exception {
    var entries = new ArrayList<Entry>();
    String sql = "SELECT e.slot,e.equip_id,e.instance_id,d.item_def_id,d.grade,i.EquipInfo_MaxDurability,i.row_id"
        + " FROM character_equipment e LEFT JOIN item_detail d ON d.equip_id=e.equip_id"
        + " LEFT JOIN ItemInfo i ON i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE"
        + " j.Id=d.item_def_id) WHERE e.character_id=? ORDER BY e.slot";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          long instanceId = rows.getObject(3) instanceof Number number ? number.longValue() : 0L;
          entries.add(new Entry(rows.getString(1), rows.getLong(2), instanceId,
              rows.getString(4), rows.getString(5), rows.getString(6), rows.getObject(7) != null));
        }
      }
    }
    for (var entry : entries) {
      prepareEquipmentInstance(connection, characterId, entry);
    }
    clearStaleEquipped(connection, characterId);
  }

  static void clearStaleEquipped(Connection connection, long characterId) throws Exception {
    var stale = new ArrayList<Long>();
    StringBuilder sql = new StringBuilder(
        "SELECT id FROM character_inventory WHERE character_id=? AND equipped<>0 AND id NOT IN"
        + " (SELECT instance_id FROM character_equipment WHERE character_id=? AND instance_id IS NOT NULL)");
    if (EquipmentDefinitionStatus.hasTable(connection, "p3_worn")) {
      sql.append(" AND id NOT IN (SELECT instance FROM p3_worn WHERE instance IS NOT NULL)");
    }
    if (EquipmentDefinitionStatus.hasTable(connection, "p8_imprinting_slot")) {
      sql.append(" AND NOT EXISTS(SELECT 1 FROM p8_imprinting_slot p"
          + " WHERE p.character_id=character_inventory.character_id AND p.instance_id=character_inventory.id)");
    }
    try (var query = connection.prepareStatement(sql.toString())) {
      query.setLong(1, characterId);
      query.setLong(2, characterId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          stale.add(rows.getLong(1));
        }
      }
    }
    if (stale.isEmpty()) {
      return;
    }
    try (var update = connection.prepareStatement("UPDATE character_inventory SET equipped=0 WHERE id=?")) {
      for (long instanceId : stale) {
        update.setLong(1, instanceId);
        writeOne(update);
        requireFlag(connection, instanceId, 0);
      }
    }
  }

  static void ensureSerial(Connection connection, long instanceId) throws Exception {
    boolean assign;
    try (var query = connection.prepareStatement("SELECT item_serial,item_serial_hi FROM character_inventory WHERE id=?")) {
      query.setLong(1, instanceId);
      try (var rows = query.executeQuery()) {
        assign = rows.next() && rows.getLong(1) == 0L && rows.getLong(2) == 0L;
      }
    }
    if (!assign) {
      return;
    }
    if (instanceId > 4294967295L) {
      throw new IllegalStateException("Equipment serial namespace exhausted");
    }
    try (var update = connection.prepareStatement("UPDATE character_inventory SET item_serial=?,item_serial_hi=? WHERE id=?")) {
      update.setLong(1, instanceId);
      update.setLong(2, 1246124626L);
      update.setLong(3, instanceId);
      writeOne(update);
    }
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM character_inventory WHERE id=? AND item_serial=? AND item_serial_hi=?")) {
      query.setLong(1, instanceId);
      query.setLong(2, instanceId);
      query.setLong(3, 1246124626L);
      try (var row = query.executeQuery()) {
        if (!row.next()) throw new SQLException("Equipment serial assignment was not retained");
      }
    }
  }

  private static void prepareEquipmentInstance(Connection connection, long characterId, Entry entry)
      throws Exception {
    if (entry.itemId == null || entry.itemId.isBlank() || !entry.definitionFound) {
      throw new IllegalStateException("Unknown equipped definition: " + characterId
          + "/" + entry.slot + "=" + entry.equipId);
    }
    Existing match = matchingInstance(connection, characterId, entry);
    if (match != Existing.MISSING) {
      ensureSerial(connection, entry.instanceId);
      if (match == Existing.NEEDS_EQUIP) {
        markEquipped(connection, entry.instanceId);
      }
      return;
    }

    long instanceId = replacementInstance(connection, characterId, entry.itemId, entry.slot);
    boolean created = instanceId == 0L;
    if (created) {
      instanceId = createReplacementInstance(connection, characterId, entry);
    }
    ensureSerial(connection, instanceId);
    if (entry.instanceId > 0L && entry.instanceId != instanceId) {
      try (var update = connection.prepareStatement(
          "UPDATE character_inventory SET equipped=0 WHERE id=? AND character_id=?")) {
        update.setLong(1, entry.instanceId);
        update.setLong(2, characterId);
        update.executeUpdate(); // Old instance can have been removed already.
      }
    }
    attachInstance(connection, characterId, entry.slot, instanceId);
    if (!created) moveOutOfBag(connection, instanceId);
    verifyAttached(connection, characterId, entry, instanceId);
  }

  private enum Existing { MISSING, EQUIPPED, NEEDS_EQUIP }

  private static Existing matchingInstance(Connection connection, long characterId, Entry entry)
      throws SQLException {
    if (entry.instanceId <= 0L) {
      return Existing.MISSING;
    }
    try (var query = connection.prepareStatement(
        "SELECT equipped=0 FROM character_inventory WHERE id=? AND character_id=? AND item_id=?")) {
      query.setLong(1, entry.instanceId);
      query.setLong(2, characterId);
      query.setString(3, entry.itemId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return Existing.MISSING;
        }
        return rows.getBoolean(1) ? Existing.NEEDS_EQUIP : Existing.EQUIPPED;
      }
    }
  }

  private static void attachInstance(Connection connection, long characterId, String slot,
      long instanceId) throws SQLException {
    try (var update = connection.prepareStatement(
        "UPDATE character_equipment SET instance_id=? WHERE character_id=? AND slot=?")) {
      update.setLong(1, instanceId);
      update.setLong(2, characterId);
      update.setString(3, slot);
      writeOne(update);
    }
  }

  private static void markEquipped(Connection connection, long instanceId) throws SQLException {
    try (var update = connection.prepareStatement("UPDATE character_inventory SET equipped=1 WHERE id=?")) {
      update.setLong(1, instanceId);
      writeOne(update);
    }
    requireFlag(connection, instanceId, 1);
  }

  private static void requireFlag(Connection connection, long instance, int expected) throws SQLException {
    try (var query = connection.prepareStatement("SELECT equipped FROM character_inventory WHERE id=?")) {
      query.setLong(1, instance);
      try (var row = query.executeQuery()) {
        if (!row.next() || row.getObject(1) == null || row.getInt(1) != expected) {
          throw new SQLException("Equipment flag differs from the stored request for " + instance);
        }
      }
    }
  }

  private static void moveOutOfBag(Connection connection, long instance) throws SQLException {
    try (var update = connection.prepareStatement(
        "UPDATE character_inventory SET equipped=1,slot_index=-1,slot_key=0 WHERE id=?")) {
      update.setLong(1, instance);
      writeOne(update);
    }
  }

  private static void verifyAttached(Connection connection, long owner, Entry entry, long instance)
      throws SQLException {
    String sql = "SELECT 1 FROM character_equipment e JOIN character_inventory i"
        + " ON i.id=e.instance_id AND i.character_id=e.character_id"
        + " WHERE e.character_id=? AND e.slot=? AND e.instance_id=? AND i.item_id=?"
        + " AND i.stack_count=1 AND i.equipped=1 AND i.slot_index=-1 AND i.slot_key=0";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, entry.slot);
      query.setLong(3, instance);
      query.setString(4, entry.itemId);
      try (var row = query.executeQuery()) {
        if (!row.next()) throw new SQLException("Equipment attachment differs from the saved loadout");
      }
    }
  }

  private static long createReplacementInstance(Connection connection, long characterId, Entry entry)
      throws SQLException {
    String sql = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped) VALUES(?,0,-1,0,0,?,?,?,?,1,1)";
    try (var insert = connection.prepareStatement(sql)) {
      insert.setLong(1, characterId);
      insert.setString(2, entry.itemId);
      insert.setLong(3, entry.equipId);
      insert.setString(4, entry.grade);
      insert.setDouble(5, EquipmentDefinitionStatus.parseFloat(entry.maxDurability, 100.0F));
      writeOne(insert);
    }
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("SELECT last_insert_rowid()")) {
      rows.next();
      return rows.getLong(1);
    }
  }

  private static void writeOne(PreparedStatement statement) throws SQLException {
    if (statement.executeUpdate() != 1) {
      throw new SQLException("equipment change did not write one row");
    }
  }
}
