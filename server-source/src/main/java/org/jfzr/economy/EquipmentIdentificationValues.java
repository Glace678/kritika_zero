// 【职责】在调用方的同一 SQLite 事务内读取基础装备属性，写入它本次鉴定的结果。
// 【上下游】普通鉴定服务提供角色、装备实例及随机结果；不自行管理提交。
// 【不变量】保留独立子系统拥有的属性；不写原版资源，不重算或替换原始数值设计。
// 【修改指南】属性名与数值必须成对，缺行与歧义均在写前报告。
package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.zenith.ReforgeCatalystJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;

final class EquipmentIdentificationValues {
  static final String SOURCE = "p3:SDB-identify";
  private static final String MONSTER_LOOT_SOURCE = "monster-loot";
  private static final String RANDOM_EQUIPMENT_SRC = "Item/Equipment_Random.xml";
  private static final Set<String> WEAPON_PARTS = Set.of("MAIN_WEAPON", "SUB_WEAPON");
  private static final Set<String> ARMOR_PARTS =
      Set.of("HEAD", "UPPER", "LOWER", "HAND", "FOOT", "BACK", "WAIST", "SHOULDER");
  private static final Set<String> ACCESSORY_PARTS =
      Set.of("NECKLACE", "EARRING", "RING", "BRACELET", "BELT");
  private static final Set<String> AVATAR_EXTRA_PARTS =
      Set.of("WING", "BADGE", "WAPPEN", "EYE", "FACE", "HAIR");
  static final String CATALYST_EFFECTS =
      "('REIDENTIFY_ALL_GOOD','REIDENTIFY_GOOD','REIDENTIFY_ALL','REIDENTIFY','REIDENTIFY_ALL_IN_ONE')";
  static final String PROTECTOR_EFFECTS =
      "('REIDENTIFY_PROTECT','REIDENTIFY_PROTECTOR','PROTECT_REIDENTIFY','REIDENTIFY_KEEP_OPTION','REIDENTIFY_SELECT_OPTION')";
  static final String LOCK_EFFECTS =
      "('REIDENTIFY_LOCK','REIDENTIFY_OPTION_LOCK','LOCK_IDENTIFY_OPTION','REIDENTIFY_SELECT_LOCK')";
  static final String EVALUATION_EFFECTS =
      "('REIDENTIFY_EVALUATION','REIDENTIFY_EVALUATE','REIDENTIFY_GRADE_UP','EVALUATE_REIDENTIFY','REIDENTIFY_QUALITY')";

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
    String categoryCol = TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_EquipCategory")
        ? ",i.EquipInfo_EquipCategory" : ",''";
    String srcFileCol = TradeModels.columnExists(connection, "ItemInfo", "src_file")
        ? ",i.src_file" : ",''";
    String itemLevelCol = TradeModels.columnExists(connection, "ItemInfo", "ItemLevel")
        ? ",CAST(i.ItemLevel AS INTEGER)" : ",0";
    String invGradeCol = TradeModels.columnExists(connection, "character_inventory", "grade")
        ? ",v.grade" : ",''";
    String itemGradeCol = TradeModels.columnExists(connection, "ItemInfo", "Grade")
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

  private static String trimOrEmpty(String text) {
    return text == null ? "" : text.trim();
  }

  record CatalystSelection(
      org.jfzr.feature.FeatureDb.InvRow before, boolean goodPool) {}

  record ReidentifyBundle(
      LinkedHashMap<String, Double> locked, boolean goodPool) {}

  static CatalystSelection findCatalyst(
      Connection connection,
      long owner,
      RepairAndOptionService.Gear gear,
      Base details,
      Long catalyst,
      Integer catalystSlot,
      String catalystItemId)
      throws SQLException {
    try (var find = prepareCatalystFind(connection, owner, catalyst, catalystSlot, catalystItemId);
        var rows = find.executeQuery()) {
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

  private static PreparedStatement prepareCatalystFind(
      Connection connection, long owner, Long catalyst, Integer catalystSlot, String catalystItemId)
      throws SQLException {
    String expireFilter = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
        : "";
    String baseSql =
        "SELECT v.id,v.stack_count,v.item_id,v.slot_index,v.tab,v.item_row_id,v.option_choice,"
            + "i.UsableInfo_UseEffect,i.UsableInfo_Params_key,i.UsableInfo_Params_value,"
            + "i.UsableInfo_TargetLimitGrade,i.UsableInfo_TargetLimitItemLevel,i.UsableInfo_LimitLevel"
            + " FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
            + " WHERE v.character_id=? AND v.equipped=0 AND v.tab=1 AND v.slot_index>=0"
            + " AND v.stack_count>0 AND i.InventoryTab='CONSUME_TAB'"
            + expireFilter;
    if (catalyst != null) {
      var stmt = connection.prepareStatement(baseSql + " AND v.id=?");
      stmt.setLong(1, owner);
      stmt.setLong(2, catalyst);
      return stmt;
    }
    if (catalystSlot != null) {
      String itemClause = catalystItemId != null ? " AND v.item_id=?" : "";
      var stmt = connection.prepareStatement(
          baseSql + " AND v.slot_index=?" + itemClause + " ORDER BY v.id ASC LIMIT 1");
      stmt.setLong(1, owner);
      stmt.setInt(2, catalystSlot);
      if (catalystItemId != null) {
        stmt.setString(3, catalystItemId);
      }
      return stmt;
    }
    var stmt = connection.prepareStatement(
        baseSql + " AND v.item_id=? ORDER BY v.slot_index ASC, v.id ASC LIMIT 1");
    stmt.setLong(1, owner);
    stmt.setString(2, catalystItemId);
    return stmt;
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

  private static boolean matchesItemLimits(
      Connection connection,
      long owner,
      RepairAndOptionService.Gear gear,
      Base details,
      CatalystSpec spec)
      throws SQLException {
    if (!matchesTargetItemType(spec.paramKeys(), spec.paramValues(), gear.part(), details.equipCategory())) {
      return false;
    }
    var gradeRange = parseLimitRange(spec.targetLimitGrade());
    if (!isUnlimited(gradeRange) && !gradeRange.has(gradeRank(gear.grade()))) {
      return false;
    }
    var itemLevelRange = parseLimitRange(spec.targetLimitItemLevel());
    if (!isUnlimited(itemLevelRange) && !itemLevelRange.has(gear.level())) {
      return false;
    }
    var charLevelRange = parseLimitRange(spec.limitLevel());
    return isUnlimited(charLevelRange) || charLevelRange.has(readCharacterLevel(connection, owner));
  }

  private static boolean parseCatalystPoolMode(String useEffect) {
    return switch (trimOrEmpty(useEffect).toUpperCase(Locale.ROOT)) {
      case "REIDENTIFY_ALL_GOOD", "REIDENTIFY_GOOD", "REIDENTIFY_ALL_IN_ONE" -> true;
      case "REIDENTIFY_ALL", "REIDENTIFY" -> false;
      default -> throw new IllegalArgumentException("Missing eligible reforge catalyst");
    };
  }

  static SdbEconomyXml.Range parseLimitRange(String text) {
    String trimmed = trimOrEmpty(text);
    if (trimmed.isEmpty()) {
      return new SdbEconomyXml.Range(0, 0);
    }
    return SdbEconomyXml.ints(trimmed);
  }

  static boolean isUnlimited(SdbEconomyXml.Range range) {
    return range.lo() == 0 && range.hi() == 0;
  }

  static int gradeRank(String grade) {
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

  record PendingRecord(
      long instanceId,
      Map<String, Double> candidateOptions,
      Map<String, Double> baselineOptions,
      List<Integer> lockedIndices,
      String protectorItemId,
      String evaluationItemId,
      String catalystItemId,
      long createdAtMs) {}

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
    for (var option : rolled) {
      double factor = statusFactor(connection, currentGear.level(), option.id());
      double baseVal = base.getOrDefault(option.id(), 0d);
      double finalValue = resolveFinalValue(baseVal, option, factor);
      if (!Double.isFinite(finalValue)) {
        throw new IllegalArgumentException("Invalid resolved status");
      }
      resolved.put(option.id(), finalValue);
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
    for (var entry : resolvedBase.entrySet()) {
      if (stats.containsKey(entry.getKey())) {
        continue;
      }
      double factor = statusFactor(connection, itemLevel, entry.getKey());
      double unscaled = factor > 0.0 && Double.isFinite(factor)
          ? entry.getValue() / factor : entry.getValue();
      if (Double.isFinite(unscaled)) {
        stats.put(entry.getKey(), unscaled);
      }
    }
  }

  private static Map<String, Double> loadRandomTemplateBaseForInstance(
      Connection connection, long instanceId) throws SQLException {
    if (!TradeModels.columnExists(connection, "ItemInfo", "src_file")
        || !tableExists(connection, "stage_settlement_template_status")) {
      return Map.of();
    }
    String invGradeCol = TradeModels.columnExists(connection, "character_inventory", "grade")
        ? "v.grade" : "''";
    String itemGradeCol = TradeModels.columnExists(connection, "ItemInfo", "Grade")
        ? "i.Grade" : "''";
    String statusKeyCol = TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_Status_key")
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
        || !tableExists(connection, "stage_settlement_template_status")
        || !tableExists(connection, "ItemGrade")
        || !tableExists(connection, "equipment_level_status")) {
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
    if ("AttackPower".equals(statusKey) && tableExists(connection, "item_status_by_level")) {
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

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      query.setString(1, tableName);
      try (var rows = query.executeQuery()) {
        return rows.next();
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

  static void replace(
      Connection connection, RepairAndOptionService.Gear currentGear,
      List<NativeEquipmentOptions.RolledOption> rolled, Map<String, Double> base)
      throws SQLException {
    writeResolved(connection, currentGear.id(), resolveValues(connection, currentGear, rolled, base));
  }

  static void ensurePendingTable(Connection connection) throws SQLException {
    try (var st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS pending_reidentify_options("
              + "character_id INTEGER NOT NULL,"
              + "instance_id INTEGER NOT NULL,"
              + "candidate_options_json TEXT NOT NULL,"
              + "baseline_options_json TEXT NOT NULL DEFAULT '',"
              + "locked_indices_json TEXT NOT NULL,"
              + "protector_item_id TEXT NOT NULL DEFAULT '',"
              + "evaluation_item_id TEXT NOT NULL DEFAULT '',"
              + "catalyst_item_id TEXT NOT NULL DEFAULT '',"
              + "created_at_ms INTEGER NOT NULL,"
              + "PRIMARY KEY(character_id, instance_id))");
    }
    if (!TradeModels.columnExists(
        connection, "pending_reidentify_options", "baseline_options_json")) {
      try (var st = connection.createStatement()) {
        st.execute(
            "ALTER TABLE pending_reidentify_options "
                + "ADD COLUMN baseline_options_json TEXT NOT NULL DEFAULT ''");
      }
    }
  }

  static void savePending(Connection connection, long owner, PendingRecord record)
      throws SQLException {
    ensurePendingTable(connection);
    String sql =
        "INSERT INTO pending_reidentify_options("
            + "character_id,instance_id,candidate_options_json,baseline_options_json,"
            + "locked_indices_json,protector_item_id,evaluation_item_id,catalyst_item_id,"
            + "created_at_ms) "
            + "VALUES(?,?,?,?,?,?,?,?,?) "
            + "ON CONFLICT(character_id,instance_id) DO UPDATE SET "
            + "candidate_options_json=excluded.candidate_options_json,"
            + "baseline_options_json=excluded.baseline_options_json,"
            + "locked_indices_json=excluded.locked_indices_json,"
            + "protector_item_id=excluded.protector_item_id,"
            + "evaluation_item_id=excluded.evaluation_item_id,"
            + "catalyst_item_id=excluded.catalyst_item_id,"
            + "created_at_ms=excluded.created_at_ms";
    if (EconomyTransaction.change(
            connection,
            sql,
            owner,
            record.instanceId(),
            encodeOptionsJson(record.candidateOptions()),
            encodeBaselineOptionsJson(record.baselineOptions()),
            encodeIndicesJson(record.lockedIndices()),
            record.protectorItemId(),
            record.evaluationItemId(),
            record.catalystItemId(),
            record.createdAtMs()) != 1) {
      throw new SQLException("Pending reidentify record not persisted");
    }
  }

  static PendingRecord loadPending(Connection connection, long owner, Long instanceId)
      throws SQLException {
    ensurePendingTable(connection);
    String sql =
        instanceId != null
            ? "SELECT instance_id,candidate_options_json,baseline_options_json,locked_indices_json,"
                + "protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms "
                + "FROM pending_reidentify_options WHERE character_id=? AND instance_id=?"
            : "SELECT instance_id,candidate_options_json,baseline_options_json,locked_indices_json,"
                + "protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms "
                + "FROM pending_reidentify_options WHERE character_id=? "
                + "ORDER BY created_at_ms DESC, instance_id DESC LIMIT 1";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      if (instanceId != null) {
        statement.setLong(2, instanceId);
      }
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new PendingRecord(
            rows.getLong(1),
            decodeOptionsJson(rows.getString(2)),
            decodeBaselineOptionsJson(rows.getString(3)),
            decodeIndicesJson(rows.getString(4)),
            rows.getString(5),
            rows.getString(6),
            rows.getString(7),
            rows.getLong(8));
      }
    }
  }

  static List<Long> listPendingInstanceIds(Connection connection, long owner) throws SQLException {
    if (!TradeModels.tableExists(connection, "pending_reidentify_options")) {
      return List.of();
    }
    var ids = new ArrayList<Long>();
    String sql =
        "SELECT instance_id FROM pending_reidentify_options "
            + "WHERE character_id=? ORDER BY created_at_ms DESC, instance_id DESC";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getLong(1));
        }
      }
    }
    return ids;
  }

  static int deletePending(Connection connection, long owner, long instanceId) throws SQLException {
    if (!TradeModels.tableExists(connection, "pending_reidentify_options")) {
      return 0;
    }
    return EconomyTransaction.change(
        connection,
        "DELETE FROM pending_reidentify_options WHERE character_id=? AND instance_id=?",
        owner,
        instanceId);
  }

  private static String encodeBaselineOptionsJson(Map<String, Double> baselineOptions) {
    if (baselineOptions == null || baselineOptions.isEmpty()) {
      return "";
    }
    return encodeOptionsJson(baselineOptions);
  }

  private static Map<String, Double> decodeBaselineOptionsJson(String json) {
    if (json == null || json.isBlank()) {
      return Map.of();
    }
    return decodeOptionsJson(json);
  }

  static String encodeOptionsJson(Map<String, Double> options) {
    var sb = new StringBuilder("{");
    boolean first = true;
    for (var entry : options.entrySet()) {
      if (!first) {
        sb.append(',');
      }
      first = false;
      sb.append('"').append(escapeJson(entry.getKey())).append("\":").append(entry.getValue());
    }
    return sb.append('}').toString();
  }

  static LinkedHashMap<String, Double> decodeOptionsJson(String json) {
    var map = new LinkedHashMap<String, Double>();
    String trimmed = json == null ? "" : json.trim();
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
      throw new IllegalArgumentException("Corrupt pending candidate_options_json");
    }
    String inner = trimmed.substring(1, trimmed.length() - 1).trim();
    if (inner.isEmpty()) {
      return map;
    }
    for (String pair : inner.split(",")) {
      int colon = pair.indexOf(':');
      if (colon <= 0) {
        throw new IllegalArgumentException("Corrupt pending option entry");
      }
      String rawKey = pair.substring(0, colon).trim();
      String rawVal = pair.substring(colon + 1).trim();
      if (!rawKey.startsWith("\"") || !rawKey.endsWith("\"") || rawKey.length() < 2) {
        throw new IllegalArgumentException("Corrupt pending option key");
      }
      double parsed = Double.parseDouble(rawVal);
      if (!Double.isFinite(parsed)) {
        throw new IllegalArgumentException("Non-finite pending option value");
      }
      map.put(rawKey.substring(1, rawKey.length() - 1), parsed);
    }
    return map;
  }

  private static String encodeIndicesJson(List<Integer> indices) {
    var sb = new StringBuilder("[");
    for (int i = 0; i < indices.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(indices.get(i));
    }
    return sb.append(']').toString();
  }

  private static List<Integer> decodeIndicesJson(String json) {
    String trimmed = json == null ? "" : json.trim();
    if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
      throw new IllegalArgumentException("Corrupt pending locked_indices_json");
    }
    String inner = trimmed.substring(1, trimmed.length() - 1).trim();
    if (inner.isEmpty()) {
      return List.of();
    }
    var list = new ArrayList<Integer>();
    for (String token : inner.split(",")) {
      list.add(Integer.parseInt(token.trim()));
    }
    return List.copyOf(list);
  }

  private static String escapeJson(String key) {
    return key.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  static RewardInventory.Removed consumeEligibleItem(
      Connection connection,
      long owner,
      RepairAndOptionService.Gear gear,
      Base details,
      String itemId,
      String effectsSql,
      UnifiedGameLedgerRepository ledger,
      String errorMsg)
      throws SQLException {
    String expireFilter = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
        : "";
    String itemFilter = itemId != null ? " AND v.item_id=?" : "";
    String sql =
        "SELECT v.id,v.stack_count,v.item_id,v.slot_index,v.tab,v.item_row_id,v.option_choice,"
            + "i.UsableInfo_UseEffect,i.UsableInfo_Params_key,i.UsableInfo_Params_value,"
            + "i.UsableInfo_TargetLimitGrade,i.UsableInfo_TargetLimitItemLevel,i.UsableInfo_LimitLevel "
            + "FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id "
            + "WHERE v.character_id=? AND v.equipped=0 AND v.tab=1 AND v.slot_index>=0"
            + " AND v.stack_count>0 AND i.InventoryTab='CONSUME_TAB'"
            + itemFilter
            + " AND i.UsableInfo_UseEffect IN " + effectsSql
            + expireFilter + " ORDER BY v.tab, v.slot_index, v.id";
    try (var find = connection.prepareStatement(sql)) {
      find.setLong(1, owner);
      if (itemId != null) {
        find.setString(2, itemId);
      }
      try (var rows = find.executeQuery()) {
        while (rows.next()) {
          var spec = new CatalystSpec(
              rows.getString(8), rows.getString(9), rows.getString(10),
              rows.getString(11), rows.getString(12), rows.getString(13));
          if (!matchesItemLimits(connection, owner, gear, details, spec)) {
            continue;
          }
          var before = new FeatureDb.InvRow(
              rows.getLong(1), rows.getInt(4), rows.getInt(5), rows.getLong(6),
              rows.getString(3), rows.getInt(2), false, rows.getString(7));
          return decrementRow(connection, owner, before, ledger);
        }
        throw new IllegalArgumentException(errorMsg);
      }
    }
  }

  static RewardInventory.Removed decrementRow(
      Connection connection, long owner, FeatureDb.InvRow before, boolean journal, int opcode)
      throws SQLException {
    ReforgeCatalystJournal proof = journal ? ReforgeCatalystJournal.begin(connection, owner, before, opcode) : null;
    return decrementRow(connection, owner, before, proof);
  }

  static RewardInventory.Removed decrementRow(
      Connection connection, long owner, FeatureDb.InvRow before, UnifiedGameLedgerRepository ledger)
      throws SQLException {
    ReforgeCatalystJournal proof = ledger != null ? ReforgeCatalystJournal.begin(connection, ledger, owner, before) : null;
    return decrementRow(connection, owner, before, proof);
  }

  private static RewardInventory.Removed decrementRow(
      Connection connection, long owner, FeatureDb.InvRow before, ReforgeCatalystJournal proof)
      throws SQLException {
    var after = before.count() == 1 ? null : new FeatureDb.InvRow(
        before.id(), before.slot(), before.tab(), before.itemRowId(),
        before.itemId(), before.count() - 1, false, before.optionChoice());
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

  static ReidentifyBundle consumeReidentifyBundle(
      Connection connection, long owner, RepairAndOptionService.Gear gear, Base details,
      String catalystItemId, String protectorId, String evaluationId,
      Map<String, Double> existing, Map<Integer, String> changeOptions,
      boolean journal, int opcode, List<Integer> lockedIndicesOut,
      List<RewardInventory.Removed> consumedOut)
      throws SQLException {
    if (!evaluationId.isBlank()) {
      rejectUnsupportedEvaluationScroll(connection, owner, evaluationId);
    }
    var catalyst = findCatalyst(connection, owner, gear, details, null, null, catalystItemId);
    UnifiedGameLedgerRepository ledger =
        journal ? ReforgeCatalystJournal.openLedger(connection, opcode) : null;
    consumedOut.add(decrementRow(connection, owner, catalyst.before(), ledger));
    var locked = lockOptionsAndConsume(
        connection, owner, gear, details, existing, changeOptions, ledger, lockedIndicesOut, consumedOut);
    if (!protectorId.isBlank()) {
      consumedOut.add(consumeEligibleItem(
          connection, owner, gear, details, protectorId, PROTECTOR_EFFECTS, ledger,
          "Missing eligible reidentify protector"));
    }
    if (!evaluationId.isBlank()) {
      rejectUnsupportedEvaluationScroll(connection, owner, evaluationId);
    }
    return new ReidentifyBundle(locked, catalyst.goodPool());
  }

  private static void rejectUnsupportedEvaluationScroll(
      Connection connection, long owner, String evaluationId) throws SQLException {
    String expireFilter = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
        : "";
    String sql =
        "SELECT i.UsableInfo_Params_key,i.UsableInfo_Params_value "
            + "FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id "
            + "WHERE v.character_id=? AND v.equipped=0 AND v.slot_index>=0 AND v.stack_count>0 "
            + "AND v.item_id=? AND i.UsableInfo_UseEffect IN " + EVALUATION_EFFECTS
            + expireFilter + " ORDER BY v.tab, v.slot_index, v.id LIMIT 1";
    try (var find = connection.prepareStatement(sql)) {
      find.setLong(1, owner);
      find.setString(2, evaluationId);
      try (var rows = find.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Missing eligible reidentify evaluation item");
        }
        // Fail-closed: no verified native SDB evaluation scroll rule is defined yet.
        throw new IllegalArgumentException("Evaluation scroll effect unsupported without SDB rule");
      }
    }
  }

  static LinkedHashMap<String, Double> lockOptionsAndConsume(
      Connection connection,
      long owner,
      RepairAndOptionService.Gear gear,
      Base details,
      Map<String, Double> existing,
      Map<Integer, String> changeOptions,
      UnifiedGameLedgerRepository ledger,
      List<Integer> lockedIndicesOut,
      List<RewardInventory.Removed> consumedOut)
      throws SQLException {
    var locked = new LinkedHashMap<String, Double>();
    if (changeOptions == null || changeOptions.isEmpty()) {
      return locked;
    }
    var ordered = new ArrayList<>(existing.entrySet());
    for (var entry : changeOptions.entrySet()) {
      int idx = entry.getKey();
      if (idx < 0 || idx >= ordered.size()) {
        throw new IllegalArgumentException("Locked option index out of range");
      }
      var target = ordered.get(idx);
      String rawVal = entry.getValue();
      String lockItemId = target.getKey().equals(rawVal) ? null : rawVal;
      consumedOut.add(consumeEligibleItem(
          connection, owner, gear, details, lockItemId, LOCK_EFFECTS, ledger,
          "Missing eligible reidentify lock stone"));
      locked.put(target.getKey(), target.getValue());
      lockedIndicesOut.add(idx);
    }
    return locked;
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
