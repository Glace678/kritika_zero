// 【职责】在调用方的同一 SQLite 事务内读取基础装备属性，写入它本次鉴定的结果。
// 【上下游】普通鉴定服务提供角色、装备实例及随机结果；不自行管理提交。
// 【不变量】保留独立子系统拥有的属性；不写原版资源，不重算或替换原始数值设计。
// 【修改指南】属性名与数值必须成对，缺行与歧义均在写前报告。
package org.jfzr.economy;

import java.sql.*;
import java.util.*;

final class EquipmentIdentificationValues {
  static final String SOURCE = "p3:SDB-identify";
  record Base(String flag, String known, Map<String, Double> stats) {}

  private EquipmentIdentificationValues() {}

  static Base read(Connection connection, long owner, long instance) throws SQLException {
    String sql = """
        SELECT i.EquipInfo_Identified,v.option_choice,i.EquipInfo_Status_key,i.EquipInfo_Status_value,
               d.attack_power,i.EquipInfo_SpecificIdentifyTableId
        FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id
        LEFT JOIN item_detail d ON d.equip_id=i.row_id
        WHERE v.character_id=? AND v.id=?
        """;
    try (var find = connection.prepareStatement(sql)) {
      find.setLong(1, owner);
      find.setLong(2, instance);
      try (var rows = find.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Missing equipment identification source");
        }
        String specialized = rows.getString(6);
        if (specialized != null && !specialized.isBlank()) {
          throw new IllegalArgumentException("Special identify table");
        }
        var stats = baseStats(rows.getString(3), rows.getString(4));
        if (rows.getObject(5) instanceof Number attack) {
          stats.put("AttackPower", attack.doubleValue());
        }
        var first = new Base(rows.getString(1), rows.getString(2), stats);
        if (rows.next()) {
          throw new SQLException("Ambiguous equipment identification source");
        }
        return first;
      }
    }
  }

  private static Map<String, Double> baseStats(String keyList, String valueList) {
    var stats = new HashMap<String, Double>();
    if (keyList == null && valueList == null) {
      return stats;
    }
    if (keyList == null || valueList == null) {
      throw new IllegalArgumentException("Invalid base stats");
    }
    String[] names = keyList.split("\\|"), amounts = valueList.split("\\|");
    if (names.length != amounts.length) {
      throw new IllegalArgumentException("Invalid base stats");
    }
    for (int index = 0; index < names.length; index++) {
      stats.put(names[index].trim(), Double.parseDouble(amounts[index].trim()));
    }
    return stats;
  }

  static void replace(
      Connection connection, RepairAndOptionService.Gear currentGear,
      Map<String, Double> rolled, Map<String, Double> base) throws SQLException {
    clearOldValues(connection, currentGear.id());
    for (var currentEntry : rolled.entrySet()) {
      double factor = statusFactor(connection, currentGear.level(), currentEntry.getKey());
      double finalValue =
          (base.getOrDefault(currentEntry.getKey(), 0d) + currentEntry.getValue()) * factor;
      if (!Double.isFinite(finalValue)) {
        throw new IllegalArgumentException("Invalid resolved status");
      }

      // Do not replace a status owned by an independent subsystem; the transaction rolls back
      // on conflict.
      if (EconomyTransaction.change(
              connection,
              "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES(?,'STATUS',?,?,?)",
              currentGear.id(), currentEntry.getKey(), finalValue, SOURCE) != 1) {
        throw new SQLException("Identification status not persisted");
      }
    }
  }

  private static void clearOldValues(Connection connection, long instance) throws SQLException {
    String scope = " WHERE instance_id=? AND kind='STATUS' AND source=?";
    EconomyTransaction.change(connection, "DELETE FROM equipment_instance_status" + scope, instance, SOURCE);
    try (var statement = connection.prepareStatement(
        "SELECT 1 FROM equipment_instance_status" + scope + " LIMIT 1")) {
      statement.setLong(1, instance);
      statement.setString(2, SOURCE);
      try (var rows = statement.executeQuery()) {
        if (rows.next()) {
          throw new SQLException("Previous identification status not removed");
        }
      }
    }
  }

  private static double statusFactor(Connection connection, int level, String key)
      throws SQLException {
    double factor = 1;
    try (var findEquipmentLevelStatus =
        connection.prepareStatement(
            "SELECT factor FROM equipment_level_status WHERE level=? AND status_key=?")) {
      findEquipmentLevelStatus.setInt(1, level);
      findEquipmentLevelStatus.setString(2, key);
      try (var row = findEquipmentLevelStatus.executeQuery()) {
        if (row.next()) {
          factor = row.getDouble(1);
        } else if (key.equals("AttackPower")) {
          factor = nativeAttackPowerFactor(connection, level);
        }
      }
    }
    return factor;
  }

  private static double nativeAttackPowerFactor(Connection connection, int level)
      throws SQLException {
    try (var findItemStatusByLevel =
        connection.prepareStatement(
            "SELECT attack_power FROM item_status_by_level WHERE level=?")) {
      findItemStatusByLevel.setInt(1, level);
      try (var row = findItemStatusByLevel.executeQuery()) {
        if (row.next()) {
          return row.getDouble(1);
        }
      }
    }
    return 1.0;
  }
}
