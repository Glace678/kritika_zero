// 【职责】在调用方的同一 SQLite 事务内读取基础装备属性，写入它本次鉴定的结果。
// 【上下游】普通鉴定服务提供角色、装备实例及随机结果；不自行管理提交。
// 【不变量】保留独立子系统拥有的属性；不写原版资源，不重算或替换原始数值设计。
// 【修改指南】属性名与数值必须成对，缺行与歧义均在写前报告。
package org.jfzr.economy;

import java.sql.*;
import java.util.*;

final class EquipmentIdentificationValues {
  static final String SOURCE = "p3:SDB-identify";
  private static final Set<String> WEAPON_PARTS = Set.of("MAIN_WEAPON", "SUB_WEAPON");
  private static final Set<String> ARMOR_PARTS =
      Set.of("HEAD", "UPPER", "LOWER", "HAND", "FOOT", "BACK", "WAIST", "SHOULDER");
  private static final Set<String> ACCESSORY_PARTS =
      Set.of("NECKLACE", "EARRING", "RING", "BRACELET", "BELT");
  private static final Set<String> AVATAR_EXTRA_PARTS =
      Set.of("WING", "BADGE", "WAPPEN", "EYE", "FACE", "HAIR");

  record Base(
      String flag,
      String known,
      Map<String, Double> stats,
      String specificTableId,
      String equipCategory) {}

  record CatalystSpec(
      String useEffect,
      String paramKeys,
      String paramValues,
      String targetLimitGrade,
      String targetLimitItemLevel,
      String limitLevel) {}

  private EquipmentIdentificationValues() {}

  static Base read(Connection connection, long owner, long instance) throws SQLException {
    boolean hasCategory = TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_EquipCategory");
    String categoryCol = hasCategory ? ",i.EquipInfo_EquipCategory" : ",''";
    String sql =
        "SELECT i.EquipInfo_Identified,v.option_choice,i.EquipInfo_Status_key,"
            + "i.EquipInfo_Status_value,d.attack_power,i.EquipInfo_SpecificIdentifyTableId"
            + categoryCol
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
        var stats = baseStats(rows.getString(3), rows.getString(4));
        if (rows.getObject(5) instanceof Number attack) {
          stats.put("AttackPower", attack.doubleValue());
        }
        String specificId = trimOrEmpty(rows.getString(6));
        String equipCategory = trimOrEmpty(rows.getString(7));
        var first = new Base(rows.getString(1), rows.getString(2), stats, specificId, equipCategory);
        if (rows.next()) {
          throw new SQLException("Ambiguous equipment identification source");
        }
        return first;
      }
    }
  }

  private static String trimOrEmpty(String text) {
    return text == null ? "" : text.trim();
  }

  record CatalystSelection(
      org.jfzr.feature.FeatureDb.InvRow before, boolean goodPool) {}

  static CatalystSelection findCatalyst(
      Connection connection,
      long owner,
      RepairAndOptionService.Gear gear,
      Base details,
      Long catalyst,
      String catalystItemId)
      throws SQLException {
    String expireFilter = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
        : "";
    String selector = catalyst != null
        ? " AND v.id=?"
        : " AND v.item_id=? ORDER BY v.tab,v.slot_index,v.id LIMIT 1";
    String sql =
        "SELECT v.id,v.stack_count,v.item_id,v.slot_index,v.tab,v.item_row_id,v.option_choice,"
            + "i.UsableInfo_UseEffect,i.UsableInfo_Params_key,i.UsableInfo_Params_value,"
            + "i.UsableInfo_TargetLimitGrade,i.UsableInfo_TargetLimitItemLevel,i.UsableInfo_LimitLevel"
            + " FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
            + " WHERE v.character_id=? AND v.equipped=0 AND v.slot_index>=0 AND v.stack_count>0"
            + expireFilter + selector;
    try (var find = connection.prepareStatement(sql)) {
      find.setLong(1, owner);
      if (catalyst != null) {
        find.setLong(2, catalyst);
      } else {
        find.setString(2, catalystItemId);
      }
      try (var rows = find.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Missing eligible reforge catalyst");
        }
        var spec = new CatalystSpec(
            rows.getString(8), rows.getString(9), rows.getString(10),
            rows.getString(11), rows.getString(12), rows.getString(13));
        boolean goodPool = validateCatalyst(connection, owner, gear, details, spec);
        var before = new org.jfzr.feature.FeatureDb.InvRow(
            rows.getLong(1), rows.getInt(4), rows.getInt(5), rows.getLong(6),
            rows.getString(3), rows.getInt(2), false, rows.getString(7));
        return new CatalystSelection(before, goodPool);
      }
    }
  }

  static boolean validateCatalyst(
      Connection connection,
      long owner,
      RepairAndOptionService.Gear gear,
      Base details,
      CatalystSpec spec)
      throws SQLException {
    boolean goodPool = parseCatalystPoolMode(spec.useEffect());
    if (!matchesTargetItemType(spec.paramKeys(), spec.paramValues(), gear.part(), details.equipCategory())) {
      throw new IllegalArgumentException("Catalyst target item type mismatch");
    }
    var gradeRange = parseLimitRange(spec.targetLimitGrade());
    if (!isUnlimited(gradeRange) && !gradeRange.has(gradeRank(gear.grade()))) {
      throw new IllegalArgumentException("Catalyst target grade out of range");
    }
    var itemLevelRange = parseLimitRange(spec.targetLimitItemLevel());
    if (!isUnlimited(itemLevelRange) && !itemLevelRange.has(gear.level())) {
      throw new IllegalArgumentException("Catalyst target item level out of range");
    }
    var charLevelRange = parseLimitRange(spec.limitLevel());
    if (!isUnlimited(charLevelRange) && !charLevelRange.has(readCharacterLevel(connection, owner))) {
      throw new IllegalArgumentException("Character level out of catalyst limit");
    }
    return goodPool;
  }

  private static boolean parseCatalystPoolMode(String useEffect) {
    return switch (trimOrEmpty(useEffect).toUpperCase(Locale.ROOT)) {
      case "REIDENTIFY_ALL_GOOD", "REIDENTIFY_GOOD" -> true;
      case "REIDENTIFY_ALL", "REIDENTIFY" -> false;
      default -> throw new IllegalArgumentException("Missing eligible reforge catalyst");
    };
  }

  private static SdbEconomyXml.Range parseLimitRange(String text) {
    String trimmed = trimOrEmpty(text);
    if (trimmed.isEmpty()) {
      return new SdbEconomyXml.Range(0, 0);
    }
    return SdbEconomyXml.ints(trimmed);
  }

  private static boolean isUnlimited(SdbEconomyXml.Range range) {
    return range.lo() == 0 && range.hi() == 0;
  }

  private static int gradeRank(String grade) {
    String norm = trimOrEmpty(grade).toUpperCase(Locale.ROOT);
    return switch (norm) {
      case "LOW" -> 1;
      case "MIDDLE" -> 2;
      case "HIGH" -> 3;
      case "RARE", "RARE1", "RARE2", "RARE3" -> 4;
      case "LEGENDARY", "LEGEND" -> 5;
      case "MYTH", "MYTHIC" -> 6;
      case "HEAVEN" -> 7;
      default -> parsePositiveIntOrInvalid(norm);
    };
  }

  private static int parsePositiveIntOrInvalid(String text) {
    if (text.matches("[1-9][0-9]*")) {
      return Integer.parseInt(text);
    }
    return -1;
  }

  private static boolean matchesTargetItemType(
      String keyList, String valueList, String part, String equipCategory) {
    String keysText = trimOrEmpty(keyList);
    String valsText = trimOrEmpty(valueList);
    if (keysText.isEmpty() && valsText.isEmpty()) {
      return true;
    }
    if (keysText.isEmpty() || valsText.isEmpty()) {
      return false;
    }
    String[] keys = keysText.split("\\|", -1);
    String[] vals = valsText.split("\\|", -1);
    if (keys.length != vals.length) {
      return false;
    }
    for (int index = 0; index < keys.length; index++) {
      if ("TargetItemType".equalsIgnoreCase(keys[index].trim())) {
        return matchesTypeTokens(vals[index], part, equipCategory);
      }
    }
    return true;
  }

  private static boolean matchesTypeTokens(String rawValue, String part, String equipCategory) {
    String normPart = trimOrEmpty(part).toUpperCase(Locale.ROOT);
    String normCat = trimOrEmpty(equipCategory).toUpperCase(Locale.ROOT);
    for (String token : rawValue.split(",")) {
      String type = token.trim().toUpperCase(Locale.ROOT);
      if (matchesSingleType(type, normPart, normCat)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesSingleType(String type, String normPart, String normCat) {
    if (type.isEmpty()) {
      return false;
    }
    if ("ALL".equals(type) || type.equals(normPart) || (!normCat.isEmpty() && type.equals(normCat))) {
      return true;
    }
    return switch (type) {
      case "WEAPON" -> WEAPON_PARTS.contains(normPart);
      case "ARMOR" -> ARMOR_PARTS.contains(normPart);
      case "ACCESSORY" -> ACCESSORY_PARTS.contains(normPart);
      case "AVATAR" -> normPart.startsWith("AVATAR_") || AVATAR_EXTRA_PARTS.contains(normPart);
      default -> false;
    };
  }

  private static int readCharacterLevel(Connection connection, long owner) throws SQLException {
    if (!TradeModels.columnExists(connection, "game_character", "level")) {
      throw new IllegalArgumentException("Character level unavailable for catalyst limit");
    }
    try (var find = connection.prepareStatement("SELECT level FROM game_character WHERE id=?")) {
      find.setLong(1, owner);
      try (var rows = find.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Character not found for catalyst limit");
        }
        return rows.getInt(1);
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
      List<NativeEquipmentOptions.RolledOption> rolled, Map<String, Double> base)
      throws SQLException {
    clearOldValues(connection, currentGear.id());
    for (var option : rolled) {
      double factor = statusFactor(connection, currentGear.level(), option.id());
      double baseVal = base.getOrDefault(option.id(), 0d);
      double finalValue = resolveFinalValue(baseVal, option, factor);
      if (!Double.isFinite(finalValue)) {
        throw new IllegalArgumentException("Invalid resolved status");
      }

      // Do not replace a status owned by an independent subsystem; the transaction rolls back
      // on conflict.
      if (EconomyTransaction.change(
              connection,
              "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES(?,'STATUS',?,?,?)",
              currentGear.id(), option.id(), finalValue, SOURCE) != 1) {
        throw new SQLException("Identification status not persisted");
      }
    }
  }

  private static double resolveFinalValue(
      double baseVal, NativeEquipmentOptions.RolledOption option, double factor) {
    return switch (option.increaseType()) {
      case "ADD", "PLUS" -> (baseVal + option.value()) * factor;
      case "MULTIPLY", "MULT" -> baseVal != 0d ? baseVal * option.value() * factor : option.value();
      default -> baseVal != 0d ? baseVal * (1.0 + option.value()) * factor : option.value();
    };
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
