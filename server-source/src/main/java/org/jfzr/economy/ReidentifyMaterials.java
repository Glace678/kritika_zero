// 【职责】在原有装备鉴定事务内查找本次可用的材料、锁定选项与消耗记录。
// 【上下游】普通鉴定与重鉴服务提供装备和背包；返回已扣除的材料及需要保留的词条。
// 【不变量】沿用传入连接、原品级/等级规则、原有判定与扣减顺序，不自行提交。
// 【修改指南】用真实 SQLite 对照常规级别、随机池、已装备与失效材料，不改物品原配置。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;
import org.jfzr.economy.EquipmentIdentificationValues.Base;
import static org.jfzr.economy.EquipmentIdentificationValues.decrementRow;
import static org.jfzr.economy.EquipmentIdentificationValues.trimOrEmpty;

final class ReidentifyMaterials {
  private ReidentifyMaterials() {}

  private static final Set<String> WEAPON_PARTS = Set.of("MAIN_WEAPON", "SUB_WEAPON");
  private static final Set<String> ARMOR_PARTS =
      Set.of("HEAD", "UPPER", "LOWER", "HAND", "FOOT", "BACK", "WAIST", "SHOULDER");
  private static final Set<String> ACCESSORY_PARTS =
      Set.of("NECKLACE", "EARRING", "RING", "BRACELET", "BELT");
  private static final Set<String> AVATAR_EXTRA_PARTS =
      Set.of("WING", "BADGE", "WAPPEN", "EYE", "FACE", "HAIR");
  private static final String PROTECTOR_EFFECTS =
      "('REIDENTIFY_PROTECT','REIDENTIFY_PROTECTOR','PROTECT_REIDENTIFY','REIDENTIFY_KEEP_OPTION','REIDENTIFY_SELECT_OPTION')";
  private static final String LOCK_EFFECTS =
      "('REIDENTIFY_LOCK','REIDENTIFY_OPTION_LOCK','LOCK_IDENTIFY_OPTION','REIDENTIFY_SELECT_LOCK')";
  private static final String EVALUATION_EFFECTS =
      "('REIDENTIFY_EVALUATION','REIDENTIFY_EVALUATE','REIDENTIFY_GRADE_UP','EVALUATE_REIDENTIFY','REIDENTIFY_QUALITY')";

  private record CatalystSpec(
      String useEffect,
      String paramKeys,
      String paramValues,
      String targetLimitGrade,
      String targetLimitItemLevel,
      String limitLevel) {}

  record CatalystSelection(
      FeatureDb.InvRow before, boolean goodPool) {}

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
      var spec = catalystSpec(rows);
      boolean goodPool = validateCatalyst(connection, owner, gear, details, spec);
      var before = materialSlot(rows);
      return new CatalystSelection(before, goodPool);
    }
  }

  private static String eligibleInventorySql(Connection connection) throws SQLException {
    String expireFilter = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
        : "";
    return
        "SELECT v.id,v.stack_count,v.item_id,v.slot_index,v.tab,v.item_row_id,v.option_choice,"
            + "i.UsableInfo_UseEffect,i.UsableInfo_Params_key,i.UsableInfo_Params_value,"
            + "i.UsableInfo_TargetLimitGrade,i.UsableInfo_TargetLimitItemLevel,i.UsableInfo_LimitLevel"
            + " FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
            + " WHERE v.character_id=? AND v.equipped=0 AND v.tab=1 AND v.slot_index>=0"
            + " AND v.stack_count>0 AND i.InventoryTab='CONSUME_TAB'"
            + expireFilter;
  }

  private static CatalystSpec catalystSpec(ResultSet row) throws SQLException {
    return new CatalystSpec(row.getString(8), row.getString(9), row.getString(10),
        row.getString(11), row.getString(12), row.getString(13));
  }

  private static FeatureDb.InvRow materialSlot(ResultSet row) throws SQLException {
    return new FeatureDb.InvRow(row.getLong(1), row.getInt(4), row.getInt(5), row.getLong(6),
        row.getString(3), row.getInt(2), false, row.getString(7));
  }

  private static PreparedStatement prepareCatalystFind(
      Connection connection, long owner, Long catalyst, Integer catalystSlot, String catalystItemId)
      throws SQLException {
    String baseSql = eligibleInventorySql(connection);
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

  private static boolean validateCatalyst(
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

  private static RewardInventory.Removed consumeEligibleItem(
      Connection connection,
      long owner,
      RepairAndOptionService.Gear gear,
      Base details,
      String itemId,
      String effectsSql,
      boolean journal,
      int opcode,
      String errorMsg)
      throws SQLException {
    String itemFilter = itemId != null ? " AND v.item_id=?" : "";
    String sql = eligibleInventorySql(connection) + itemFilter + " AND i.UsableInfo_UseEffect IN "
        + effectsSql + " ORDER BY v.tab, v.slot_index, v.id";
    try (var find = connection.prepareStatement(sql)) {
      find.setLong(1, owner);
      if (itemId != null) {
        find.setString(2, itemId);
      }
      try (var rows = find.executeQuery()) {
        while (rows.next()) {
          var spec = catalystSpec(rows);
          if (!matchesItemLimits(connection, owner, gear, details, spec)) {
            continue;
          }
          var before = materialSlot(rows);
          return decrementRow(connection, owner, before, journal, opcode);
        }
        throw new IllegalArgumentException(errorMsg);
      }
    }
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
    consumedOut.add(decrementRow(connection, owner, catalyst.before(), journal, opcode));
    var locked = lockOptionsAndConsume(
        connection, owner, gear, details, existing, changeOptions, lockedIndicesOut, consumedOut);
    if (!protectorId.isBlank()) {
      consumedOut.add(consumeEligibleItem(
          connection, owner, gear, details, protectorId, PROTECTOR_EFFECTS, false, 0,
          "Missing eligible reidentify protector"));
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

  private static LinkedHashMap<String, Double> lockOptionsAndConsume(
      Connection connection,
      long owner,
      RepairAndOptionService.Gear gear,
      Base details,
      Map<String, Double> existing,
      Map<Integer, String> changeOptions,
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
          connection, owner, gear, details, lockItemId, LOCK_EFFECTS, false, 0,
          "Missing eligible reidentify lock stone"));
      locked.put(target.getKey(), target.getValue());
      lockedIndicesOut.add(idx);
    }
    return locked;
  }

}
