// 【职责】在调用方的同一 SQLite 事务内读取基础装备属性，写入它本次鉴定的结果。
// 【上下游】普通鉴定服务提供角色、装备实例及随机结果；不自行管理提交。
// 【不变量】保留独立子系统拥有的属性；不写原版资源，不重算或替换原始数值设计。
// 【修改指南】属性名与数值必须成对，缺行与歧义均在写前报告。
package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.zenith.ReforgeCatalystJournal;
import org.jfzr.feature.FeatureDb;

final class EquipmentIdentificationValues {
  static final String SOURCE = "p3:SDB-identify";
  private static final String MONSTER_LOOT_SOURCE = "monster-loot";
  private static final String RANDOM_EQUIPMENT_SRC = "Item/Equipment_Random.xml";
  private static final String LEVEL_FACTOR_SQL =
      "SELECT factor FROM equipment_level_status WHERE level=? AND status_key=?";
  record Base(
      String flag,
      String known,
      Map<String, Double> stats,
      String specificTableId,
      String equipCategory) {}

  private EquipmentIdentificationValues() {}

  static Base read(Connection connection, long owner, long instance) throws SQLException {
    var itemColumns = readItemColumns(connection);
    String categoryCol = itemColumns.contains("EquipInfo_EquipCategory")
        ? ",i.EquipInfo_EquipCategory" : ",''";
    String srcFileCol = itemColumns.contains("src_file")
        ? ",i.src_file" : ",''";
    String itemLevelCol = itemColumns.contains("ItemLevel")
        ? ",CAST(i.ItemLevel AS INTEGER)" : ",0";
    String invGradeCol = TradeModels.columnExists(connection, "character_inventory", "grade")
        ? ",v.grade" : ",''";
    String itemGradeCol = itemColumns.contains("Grade")
        ? ",i.Grade" : ",''";
    String sql =
        "SELECT i.EquipInfo_Identified,v.option_choice,i.EquipInfo_Status_key,"
            + "i.EquipInfo_Status_value,d.attack_power,i.EquipInfo_SpecificIdentifyTableId"
            + categoryCol + srcFileCol + ",v.item_id" + itemLevelCol + invGradeCol + itemGradeCol
            + " FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id"
            + " LEFT JOIN item_detail d ON d.equip_id=i.row_id"
            + " WHERE v.character_id=? AND v.id=?";
    try (var find = connection.prepareStatement(sql)) {
      find.setLong(1, owner);
      find.setLong(2, instance);
      try (var rows = find.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Missing equipment identification source");
        }
        String statusKey = rows.getString(3);
        var stats = baseStats(statusKey, rows.getString(4));
        if (rows.getObject(5) instanceof Number attack) {
          stats.put("AttackPower", attack.doubleValue());
        }
        String flag = rows.getString(1);
        String known = rows.getString(2);
        String specificId = trimOrEmpty(rows.getString(6));
        String equipCategory = trimOrEmpty(rows.getString(7));
        String srcFile = trimOrEmpty(rows.getString(8));
        String itemId = trimOrEmpty(rows.getString(9));
        int itemLevel = rows.getInt(10);
        String grade = firstNonBlank(rows.getString(11), rows.getString(12));
        if (rows.next()) {
          throw new SQLException("Ambiguous equipment identification source");
        }
        if (RANDOM_EQUIPMENT_SRC.equals(srcFile) && trimOrEmpty(statusKey).isEmpty()) {
          mergeRandomTemplateBaseStats(connection, itemId, grade, itemLevel, stats);
        }
        return new Base(flag, known, stats, specificId, equipCategory);
      }
    }
  }

  private static String firstNonBlank(String primary, String fallback) {
    String first = trimOrEmpty(primary);
    return first.isEmpty() ? trimOrEmpty(fallback) : first;
  }

  static String trimOrEmpty(String text) {
    return text == null ? "" : text.trim();
  }

  private static Map<String, Double> baseStats(String keyList, String valueList) {
    var stats = new HashMap<String, Double>();
    boolean blankKey = keyList == null || keyList.isBlank();
    boolean blankVal = valueList == null || valueList.isBlank();
    if (blankKey && blankVal) {
      return stats;
    }
    if (blankKey || blankVal) {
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

  static LinkedHashMap<String, Double> readIdentifiedOptions(Connection connection, long instance)
      throws SQLException {
    var result = new LinkedHashMap<String, Double>();
    String sql = "SELECT status_key,value FROM equipment_instance_status "
        + "WHERE instance_id=? AND kind='STATUS' AND source=? ORDER BY status_key";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, instance);
      statement.setString(2, SOURCE);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          result.put(rows.getString(1), rows.getDouble(2));
        }
      }
    }
    return result;
  }

  static LinkedHashMap<String, Double> resolveValues(
      Connection connection, RepairAndOptionService.Gear currentGear,
      List<NativeEquipmentOptions.RolledOption> rolled, Map<String, Double> base)
      throws SQLException {
    var resolved = new LinkedHashMap<String, Double>();
    if (rolled.isEmpty()) {
      return resolved;
    }
    try (var factors = connection.prepareStatement(LEVEL_FACTOR_SQL)) {
      factors.setInt(1, currentGear.level());
      for (var option : rolled) {
        double factor = statusFactor(connection, factors, currentGear.level(), option.id());
        double value = resolveFinalValue(base.getOrDefault(option.id(), 0d), option, factor);
        if (!Double.isFinite(value)) {
          throw new IllegalArgumentException("Invalid resolved status");
        }
        resolved.put(option.id(), value);
      }
    }
    return resolved;
  }

  static void writeResolved(
      Connection connection, long instanceId, Map<String, Double> resolvedValues)
      throws SQLException {
    clearOldValues(connection, instanceId);
    Map<String, Double> templateBase = loadRandomTemplateBaseForInstance(connection, instanceId);
    for (var currentEntry : resolvedValues.entrySet()) {
      double finalValue = currentEntry.getValue();
      if (!Double.isFinite(finalValue)) {
        throw new IllegalArgumentException("Invalid resolved status");
      }
      // Replace colliding monster-loot template base rows atomically, while keeping conflicts
      // with other independent subsystems fatal so the transaction rolls back.
      EconomyTransaction.change(
          connection,
          "DELETE FROM equipment_instance_status WHERE instance_id=? AND kind='STATUS' AND status_key=? AND source=?",
          instanceId, currentEntry.getKey(), MONSTER_LOOT_SOURCE);
      if (EconomyTransaction.change(
              connection,
              "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES(?,'STATUS',?,?,?)",
              instanceId, currentEntry.getKey(), finalValue, SOURCE) != 1) {
        throw new SQLException("Identification status not persisted");
      }
    }
    restoreMissingTemplateBaseStatuses(connection, instanceId, templateBase, resolvedValues);
  }

  private static void restoreMissingTemplateBaseStatuses(
      Connection connection,
      long instanceId,
      Map<String, Double> templateBase,
      Map<String, Double> resolvedValues)
      throws SQLException {
    for (var entry : templateBase.entrySet()) {
      if (resolvedValues.containsKey(entry.getKey()) || !Double.isFinite(entry.getValue())) {
        continue;
      }
      EconomyTransaction.change(
          connection,
          "INSERT OR IGNORE INTO equipment_instance_status(instance_id,kind,status_key,value,source)"
              + " VALUES(?,'STATUS',?,?,?)",
          instanceId, entry.getKey(), entry.getValue(), MONSTER_LOOT_SOURCE);
    }
  }

  private static void mergeRandomTemplateBaseStats(
      Connection connection, String itemId, String grade, int itemLevel, Map<String, Double> stats)
      throws SQLException {
    var resolvedBase = loadRandomTemplateStatuses(connection, itemId, grade);
    if (resolvedBase.isEmpty() || stats.keySet().containsAll(resolvedBase.keySet())) {
      return;
    }
    try (var factors = connection.prepareStatement(LEVEL_FACTOR_SQL)) {
      factors.setInt(1, itemLevel);
      for (var entry : resolvedBase.entrySet()) {
        if (stats.containsKey(entry.getKey())) {
          continue;
        }
        double factor = statusFactor(connection, factors, itemLevel, entry.getKey());
        double unscaled = factor > 0.0 && Double.isFinite(factor)
            ? entry.getValue() / factor : entry.getValue();
        if (Double.isFinite(unscaled)) {
          stats.put(entry.getKey(), unscaled);
        }
      }
    }
  }

  private static Map<String, Double> loadRandomTemplateBaseForInstance(
      Connection connection, long instanceId) throws SQLException {
    var itemColumns = readItemColumns(connection);
    if (!itemColumns.contains("src_file")
        || !TradeModels.tableExists(connection, "stage_settlement_template_status")) {
      return Map.of();
    }
    String invGradeCol = TradeModels.columnExists(connection, "character_inventory", "grade")
        ? "v.grade" : "''";
    String itemGradeCol = itemColumns.contains("Grade")
        ? "i.Grade" : "''";
    String statusKeyCol = itemColumns.contains("EquipInfo_Status_key")
        ? "i.EquipInfo_Status_key" : "''";
    String sql =
        "SELECT v.item_id," + invGradeCol + "," + itemGradeCol + ",i.src_file," + statusKeyCol
            + " FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id"
            + " WHERE v.id=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, instanceId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return Map.of();
        }
        String srcFile = trimOrEmpty(rows.getString(4));
        String statusKey = trimOrEmpty(rows.getString(5));
        if (!RANDOM_EQUIPMENT_SRC.equals(srcFile) || !statusKey.isEmpty()) {
          return Map.of();
        }
        String grade = firstNonBlank(rows.getString(2), rows.getString(3));
        return loadRandomTemplateStatuses(connection, trimOrEmpty(rows.getString(1)), grade);
      }
    }
  }

  private static Map<String, Double> loadRandomTemplateStatuses(
      Connection connection, String itemId, String grade) throws SQLException {
    if (itemId.isEmpty() || grade.isEmpty()
        || !TradeModels.tableExists(connection, "stage_settlement_template_status")
        || !TradeModels.tableExists(connection, "ItemGrade")
        || !TradeModels.tableExists(connection, "equipment_level_status")) {
      return Map.of();
    }
    String sql =
        "SELECT t.status_key,t.weight,l.factor,"
            + "CAST(i.ItemLevel AS INTEGER)+CAST(g.BonusItemLevel AS INTEGER)"
            + " FROM stage_settlement_template_status t"
            + " JOIN ItemInfo i ON i.Id=t.item_id AND i.src_file='Item/Equipment_Random.xml'"
            + " JOIN ItemGrade g ON g.Id=? AND g.src_file='Item/ItemGrade.xml'"
            + " LEFT JOIN equipment_level_status l ON l.status_key=t.status_key"
            + " AND l.level=CAST(i.ItemLevel AS INTEGER)+CAST(g.BonusItemLevel AS INTEGER)"
            + " WHERE t.item_id=?";
    var resolved = new LinkedHashMap<String, Double>();
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, grade);
      query.setString(2, itemId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          addResolvedTemplateRow(connection, rows, resolved);
        }
      }
    }
    return resolved;
  }

  private static void addResolvedTemplateRow(
      Connection connection, ResultSet row, Map<String, Double> target) throws SQLException {
    String statusKey = row.getString(1);
    double weight = row.getDouble(2);
    double factor = row.getDouble(3);
    if (row.wasNull()) {
      Double fallback = resolveTemplateFactorFallback(connection, statusKey, row.getInt(4));
      if (fallback == null) {
        return;
      }
      factor = fallback;
    }
    double value = weight * factor;
    if (Double.isFinite(value)) {
      target.put(statusKey, value);
    }
  }

  private static Double resolveTemplateFactorFallback(
      Connection connection, String statusKey, int effectiveLevel) throws SQLException {
    if ("AttackPower".equals(statusKey) && TradeModels.tableExists(connection, "item_status_by_level")) {
      Double attack = querySingleFiniteDouble(
          connection,
          "SELECT attack_power FROM item_status_by_level WHERE level<=? ORDER BY level DESC LIMIT 1",
          effectiveLevel, null);
      if (attack != null) {
        return attack;
      }
    }
    return querySingleFiniteDouble(
        connection,
        "SELECT factor FROM equipment_level_status WHERE status_key=? AND level<=? ORDER BY level DESC LIMIT 1",
        effectiveLevel, statusKey);
  }

  private static Double querySingleFiniteDouble(
      Connection connection, String sql, int level, String statusKey) throws SQLException {
    try (var query = connection.prepareStatement(sql)) {
      if (statusKey != null) {
        query.setString(1, statusKey);
        query.setInt(2, level);
      } else {
        query.setInt(1, level);
      }
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        double value = rows.getDouble(1);
        return !rows.wasNull() && Double.isFinite(value) ? value : null;
      }
    }
  }

  private static Set<String> readItemColumns(Connection connection) throws SQLException {
    Set<String> names = new HashSet<>();
    try (var columns = connection.createStatement(); var rows = columns.executeQuery("PRAGMA table_info(ItemInfo)")) {
      while (rows.next()) {
        names.add(rows.getString("name"));
      }
    }
    return names;
  }

  private static double resolveFinalValue(
      double baseVal, NativeEquipmentOptions.RolledOption option, double factor) {
    return switch (option.increaseType()) {
      case "ADD", "PLUS" -> (baseVal + option.value()) * factor;
      case "MULTIPLY", "MULT" -> baseVal != 0d ? baseVal * option.value() * factor : option.value();
      default -> baseVal != 0d ? baseVal * (1.0 + option.value()) * factor : option.value();
    };
  }

  static void replace(
      Connection connection, RepairAndOptionService.Gear currentGear,
      List<NativeEquipmentOptions.RolledOption> rolled, Map<String, Double> base)
      throws SQLException {
    writeResolved(connection, currentGear.id(), resolveValues(connection, currentGear, rolled, base));
  }

  static RewardInventory.Removed decrementRow(
      Connection connection, long owner, FeatureDb.InvRow before, boolean journal, int opcode)
      throws SQLException {
    var after = before.count() == 1 ? null : new FeatureDb.InvRow(
        before.id(), before.slot(), before.tab(), before.itemRowId(),
        before.itemId(), before.count() - 1, false, before.optionChoice());
    ReforgeCatalystJournal proof = journal ? ReforgeCatalystJournal.begin(connection, owner, before, opcode) : null;
    String sql = after == null
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=?"
        : "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=?";
    if (EconomyTransaction.change(connection, sql, before.id(), owner) != 1) {
      throw new SQLException("Reidentify material was not consumed");
    }
    if (proof != null) {
      proof.consumed(connection, after == null ? 0 : after.count());
    }
    return new RewardInventory.Removed(before, after);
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

  private static double statusFactor(Connection connection, PreparedStatement factors, int level,
      String key) throws SQLException {
    factors.setString(2, key);
    try (var row = factors.executeQuery()) {
      if (row.next()) {
        return row.getDouble(1);
      }
    }
    return "AttackPower".equals(key) ? nativeAttackPowerFactor(connection, level) : 1.0;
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
