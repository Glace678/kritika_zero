/* 【模块职责】基于 SQLite ItemInfo SDB 字段动态识别强化石、保护熔丝与幸运符文，并读取原版加成基点与等级/部位约束。
 * 【上游入口与下游输出】供 EnhanceService、EnhanceSync、RuneEnhancement 在写事务内只读校验；精简库缺列时安全回退内置原版规则。
 * 【线程模型与不变量】无状态纯静态查询，复用调用方只读/事务连接；严禁误放普通装备、盾牌、重鉴定锁石、宝箱与直射强化石。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 SDB 映射或回退规则后运行 PhaseDProgressionRegression 与 EnhanceSdbRecognitionRegression。
 */
package org.jfzr.balance;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.economy.TradeModels;

public final class EnhanceItemCatalog {
  private static final Set<String> ENHANCE_STONE_EFFECTS =
      Set.of("ENHANCE", "ENHANCE_STONE", "ENHANCE_MATERIAL", "ENHANCE_ITEM", "ITEM_ENHANCE");

  private static final Set<String> PROTECTION_EFFECTS =
      Set.of(
          "ENHANCE_PROTECT",
          "ENHANCE_DESTROY_SHIELD",
          "PREVENT_ENHANCE_DESTROY",
          "PREVENT_ENHANCE_DOWNGRADE",
          "ENHANCE_FUSE",
          "ENHANCE_SHIELD",
          "PROTECT_ENHANCE",
          "ENHANCE_PREVENT_DESTROY");

  private static final Set<String> RUNE_EFFECTS =
      Set.of(
          "ENHANCE_RUNE",
          "ENHANCE_LUCKY_RUNE",
          "ENHANCE_ADD_RATE",
          "ENHANCE_SUCCESS_RATE",
          "INCREASE_ENHANCE_RATE",
          "ENHANCE_BONUS_RATE",
          "LUCKY_RUNE");

  private static final List<String> BONUS_RATE_KEYS =
      List.of(
          "bonusbps",
          "successratebps",
          "addsuccessrate",
          "successrate",
          "bonusrate",
          "enhancerate",
          "increaserate",
          "addrate");

  private static final List<String> PROTECTION_PARAM_KEYS =
      List.of(
          "preventdestroy",
          "preventdowngrade",
          "protectenhance",
          "enhanceprotect",
          "destroyshield");

  private static final Set<String> EXCLUDED_TOKENS =
      Set.of(
          "box", "sbox", "pack", "package", "gift", "giftbox", "select", "random", "chest",
          "pouch", "bag", "bundle", "coupon", "ticket", "piece", "fragment", "avatar",
          "reidentify", "lock");

  private static final Set<String> NON_STONE_EXTRA_TOKENS =
      Set.of("fix", "gacha", "rune", "fuse", "fues", "shield", "shiled", "protect", "potion");

  private record ItemMeta(
      String tab, String equipPart, String effect, Map<String, String> params, String levelRange) {}

  private EnhanceItemCatalog() {}

  public static boolean isEnhanceStone(
      Connection conn, long itemRowId, String itemId, int targetItemLevel, String targetEquipPart)
      throws SQLException {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    if (!hasItemInfoTable(conn)) {
      return isOfficialEnhanceStoneId(itemId);
    }
    ItemMeta meta =
        readItemMeta(conn, itemRowId, itemId, itemRowId <= 0 && isOfficialEnhanceStoneId(itemId));
    if (meta == null) {
      return false;
    }
    if (!meta.equipPart().isEmpty()) {
      return false;
    }
    if (!meta.tab().isEmpty()
        && !"CONSUME_TAB".equals(meta.tab())
        && !"MATERIAL_TAB".equals(meta.tab())) {
      return false;
    }
    if (!matchesRange(meta.levelRange(), targetItemLevel)) {
      return false;
    }
    String partRule =
        meta.params().getOrDefault("targetequippart", meta.params().getOrDefault("equippart", ""));
    if (!matchesEquipPart(partRule, targetEquipPart)) {
      return false;
    }
    if (!meta.effect().isEmpty() && !"NONE".equals(meta.effect())) {
      return ENHANCE_STONE_EFFECTS.contains(meta.effect());
    }
    if (meta.params().containsKey("enhancestone") || meta.params().containsKey("enhancematerial")) {
      return isTruthyParam(meta.params().get("enhancestone"))
          || isTruthyParam(meta.params().get("enhancematerial"));
    }
    if (meta.params().containsKey("itempackageid")
        || hasProtectionParam(meta.params())
        || parseBonusBps(meta.params()) > 0) {
      return false;
    }
    return isOfficialEnhanceStoneId(itemId);
  }

  public static int runeBonusBps(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetPart)
      throws SQLException {
    if (itemId == null || itemId.isBlank()) {
      return 0;
    }
    if (!hasItemInfoTable(conn)) {
      return runeBonusBps(itemId);
    }
    ItemMeta meta = readItemMeta(conn, itemRowId, itemId);
    if (meta == null) {
      return 0;
    }
    if (!isConsumableMeta(meta, targetItemLevel, curEnh, targetPart)) {
      return 0;
    }
    if (!meta.effect().isEmpty() && !"NONE".equals(meta.effect())) {
      if (!RUNE_EFFECTS.contains(meta.effect())) {
        return 0;
      }
      int sdbBps = parseBonusBps(meta.params());
      if (sdbBps < 0) {
        return 0;
      }
      return sdbBps > 0 ? sdbBps : runeBonusBps(itemId);
    }
    if (hasProtectionParam(meta.params()) || meta.params().containsKey("itempackageid")) {
      return 0;
    }
    int fallbackBps = runeBonusBps(itemId);
    if (fallbackBps <= 0) {
      return 0;
    }
    int sdbBps = parseBonusBps(meta.params());
    if (sdbBps < 0) {
      return 0;
    }
    return sdbBps > 0 ? sdbBps : fallbackBps;
  }

  public static boolean isProtectionItem(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetPart)
      throws SQLException {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    if (!hasItemInfoTable(conn)) {
      return isProtectionItem(itemId);
    }
    ItemMeta meta = readItemMeta(conn, itemRowId, itemId);
    if (meta == null) {
      return false;
    }
    if (!isConsumableMeta(meta, targetItemLevel, curEnh, targetPart)) {
      return false;
    }
    if (!meta.effect().isEmpty() && !"NONE".equals(meta.effect())) {
      return PROTECTION_EFFECTS.contains(meta.effect());
    }
    if (hasProtectionParam(meta.params())) {
      return true;
    }
    if (parseBonusBps(meta.params()) > 0 || meta.params().containsKey("itempackageid")) {
      return false;
    }
    return isProtectionItem(itemId);
  }

  private static final String TOKEN_SPLIT_REGEX = "(?<=[a-z0-9])(?=[A-Z])|[^a-zA-Z0-9]+";

  public static boolean isOfficialEnhanceStoneId(String itemId) {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    if (EnhanceService.MATERIAL.equals(itemId) || "Event_EnhanceStone".equals(itemId)) {
      return true;
    }
    if (!itemId.toLowerCase(Locale.ROOT).contains("enhancestone")) {
      return false;
    }
    for (String raw : itemId.split(TOKEN_SPLIT_REGEX)) {
      String token = raw.toLowerCase(Locale.ROOT);
      if (EXCLUDED_TOKENS.contains(token)
          || NON_STONE_EXTRA_TOKENS.contains(token)
          || token.startsWith("fix")
          || token.startsWith("mythfix")) {
        return false;
      }
    }
    return true;
  }

  public static int runeBonusBps(String itemId) {
    if (itemId == null || itemId.isBlank() || hasExcludedToken(itemId) || isProtectionItem(itemId)) {
      return 0;
    }
    String lower = itemId.toLowerCase(Locale.ROOT);
    if (lower.contains("rubyrune") || (lower.contains("enhance_rune_") && lower.contains("ruby"))) {
      return 1000;
    }
    if (lower.contains("goldrune")) {
      return 2500;
    }
    if (lower.contains("purplerune")) {
      return 1500;
    }
    if (lower.contains("bluerune")
        || lower.contains("enhance_rune_gold")
        || lower.contains("enhance_rune_myth_gold")
        || lower.contains("enhance_rune_sub_gold")
        || "enhance_rune_e01_14_p3_2_bind".equals(lower)) {
      return 1000;
    }
    if (lower.contains("greenrune") || lower.contains("enhance_rune_myth_green")) {
      return 600;
    }
    if (lower.contains("whiterune") || lower.contains("enhance_rune_myth_white")) {
      return 300;
    }
    if (lower.contains("newblackrune") || lower.contains("cn_artifact_rune_myth_")) {
      return 500;
    }
    return 0;
  }

  public static boolean isProtectionItem(String itemId) {
    if (itemId == null || itemId.isBlank() || hasExcludedToken(itemId)) {
      return false;
    }
    if ("Event_Bind_ProtectScroll".equals(itemId)) {
      return true;
    }
    String lower = itemId.toLowerCase(Locale.ROOT);
    if (lower.contains("destroyshield") || lower.contains("destroyshiled")) {
      return true;
    }
    boolean hasFuse = lower.contains("fuse") || lower.contains("fues");
    return hasFuse
        && (lower.contains("enhance")
            || lower.contains("prevent")
            || lower.contains("specialequip")
            || lower.contains("subequip")
            || lower.contains("artifact")
            || lower.contains("catalapis")
            || lower.contains("petequip")
            || lower.contains("event"));
  }

  private static boolean hasExcludedToken(String itemId) {
    for (String raw : itemId.split(TOKEN_SPLIT_REGEX)) {
      if (EXCLUDED_TOKENS.contains(raw.toLowerCase(Locale.ROOT))) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasItemInfoTable(Connection conn) throws SQLException {
    return conn != null && TradeModels.tableExists(conn, "ItemInfo");
  }

  private static ItemMeta readItemMeta(Connection conn, long itemRowId, String itemId)
      throws SQLException {
    return readItemMeta(conn, itemRowId, itemId, true);
  }

  private static ItemMeta readItemMeta(
      Connection conn, long itemRowId, String itemId, boolean fallbackById)
      throws SQLException {
    boolean hasId = TradeModels.columnExists(conn, "ItemInfo", "Id");
    String cols = buildMetaColumns(conn);
    if (itemRowId > 0) {
      return queryItemMetaByRow(conn, cols, itemRowId, itemId, hasId);
    }
    if (!fallbackById || !hasId) {
      return null;
    }
    return queryItemMetaById(conn, cols, itemId);
  }

  private static String buildMetaColumns(Connection conn) throws SQLException {
    String tabCol = colOrEmpty(conn, "InventoryTab");
    String partCol = colOrEmpty(conn, "EquipInfo_EquipPart");
    String effectCol = colOrEmpty(conn, "UsableInfo_UseEffect");
    String keyCol = colOrEmpty(conn, "UsableInfo_Params_key");
    String valCol = colOrEmpty(conn, "UsableInfo_Params_value");
    String lvlCol = colOrEmpty(conn, "UsableInfo_TargetLimitItemLevel");
    return tabCol + "," + partCol + "," + effectCol + "," + keyCol + "," + valCol + "," + lvlCol;
  }

  private static String colOrEmpty(Connection conn, String column) throws SQLException {
    return TradeModels.columnExists(conn, "ItemInfo", column) ? "COALESCE(" + column + ",'')" : "''";
  }

  private static ItemMeta queryItemMetaByRow(
      Connection conn, String cols, long rowId, String itemId, boolean hasId) throws SQLException {
    String where = hasId ? "row_id=? AND Id=? LIMIT 1" : "row_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement("SELECT " + cols + " FROM ItemInfo WHERE " + where)) {
      ps.setLong(1, rowId);
      if (hasId) {
        ps.setString(2, itemId);
      }
      return readMetaRow(ps);
    }
  }

  private static ItemMeta queryItemMetaById(Connection conn, String cols, String itemId)
      throws SQLException {
    String sql = "SELECT " + cols + " FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      return readMetaRow(ps);
    }
  }

  private static ItemMeta readMetaRow(PreparedStatement ps) throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return null;
      }
      return new ItemMeta(
          rs.getString(1).trim().toUpperCase(Locale.ROOT),
          rs.getString(2).trim(),
          rs.getString(3).trim().toUpperCase(Locale.ROOT),
          parseSdbParams(rs.getString(4), rs.getString(5)),
          rs.getString(6).trim());
    }
  }

  private static boolean isConsumableMeta(
      ItemMeta meta, int targetItemLevel, int curEnh, String targetPart) {
    if (!meta.equipPart().isEmpty()) {
      return false;
    }
    if (!meta.tab().isEmpty()
        && !"CONSUME_TAB".equals(meta.tab())
        && !"MATERIAL_TAB".equals(meta.tab())) {
      return false;
    }
    if (!matchesRange(meta.levelRange(), targetItemLevel)) {
      return false;
    }
    String partRule =
        meta.params().getOrDefault("targetequippart", meta.params().getOrDefault("equippart", ""));
    return matchesEquipPart(partRule, targetPart) && matchesEnhanceRange(meta.params(), curEnh);
  }

  private static boolean matchesEnhanceRange(Map<String, String> params, int curEnh) {
    String range = params.getOrDefault("enhancelevelrange", "");
    if (!range.isBlank() && !matchesRange(range, curEnh, false)) {
      return false;
    }
    String targetRange =
        params.getOrDefault("targetenhancelevel", params.getOrDefault("limitenhancelevel", ""));
    if (!targetRange.isBlank() && !matchesRange(targetRange, curEnh, true)) {
      return false;
    }
    String minStr = params.getOrDefault("minenhancelevel", "");
    String maxStr = params.getOrDefault("maxenhancelevel", "");
    if (minStr.isBlank() && maxStr.isBlank()) {
      return true;
    }
    int min = minStr.isBlank() ? 0 : parseNonNegativeInt(minStr);
    int max = maxStr.isBlank() ? 0 : parseNonNegativeInt(maxStr);
    if (min < 0 || max < 0 || (max > 0 && min > max)) {
      return false;
    }
    if (min == 0 && max == 0) {
      return true;
    }
    return curEnh >= min && (max <= 0 || curEnh <= max);
  }

  private static boolean hasProtectionParam(Map<String, String> params) {
    for (String key : PROTECTION_PARAM_KEYS) {
      if (isTruthyParam(params.get(key))) {
        return true;
      }
    }
    return false;
  }

  private static boolean isTruthyParam(String val) {
    return val != null && !val.isEmpty() && !"false".equalsIgnoreCase(val) && !"0".equals(val);
  }

  static int rateToBps(String key, double val) {
    if (!Double.isFinite(val) || val <= 0.0) {
      return 0;
    }
    String normKey = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    double scaled;
    if (normKey.endsWith("bps")) {
      scaled = val;
    } else if (val <= 1.0) {
      scaled = val * 10000.0;
    } else {
      scaled = val * 100.0;
    }
    if (scaled >= 10000.0) {
      return 10000;
    }
    return (int) Math.clamp(Math.round(scaled), 0L, 10000L);
  }

  private static int parseBonusBps(Map<String, String> params) {
    for (String key : BONUS_RATE_KEYS) {
      String raw = params.get(key);
      if (raw == null || raw.isEmpty()) {
        continue;
      }
      try {
        double val = Double.parseDouble(raw);
        if (!Double.isFinite(val) || val <= 0.0) {
          return -1;
        }
        return rateToBps(key, val);
      } catch (NumberFormatException ex) {
        return -1;
      }
    }
    return 0;
  }

  private static Map<String, String> parseSdbParams(String keys, String values) {
    if (keys == null || keys.isBlank()) {
      return Map.of();
    }
    String[] keyArr = keys.split("\\|", -1);
    String[] valArr = values == null ? new String[0] : values.split("\\|", -1);
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < keyArr.length; i++) {
      String k = keyArr[i].trim().toLowerCase(Locale.ROOT);
      if (!k.isEmpty()) {
        String val = i < valArr.length ? valArr[i].trim() : "";
        map.put(k, val);
      }
    }
    return map;
  }

  private static boolean matchesRange(String rawRange, int value) {
    return matchesRange(rawRange, value, true);
  }

  private static boolean matchesRange(String rawRange, int value, boolean allowSingleValue) {
    if (rawRange == null || rawRange.isBlank()) {
      return true;
    }
    String cleaned = rawRange.trim();
    if (cleaned.startsWith("(") || cleaned.endsWith(")")) {
      if (!cleaned.startsWith("(") || !cleaned.endsWith(")")) {
        return false;
      }
      cleaned = cleaned.substring(1, cleaned.length() - 1);
    } else if (cleaned.startsWith("[") || cleaned.endsWith("]")) {
      if (!cleaned.startsWith("[") || !cleaned.endsWith("]")) {
        return false;
      }
      cleaned = cleaned.substring(1, cleaned.length() - 1);
    }
    cleaned = cleaned.replaceAll("\\s+", "");
    if (cleaned.isEmpty()) {
      return false;
    }
    String[] parts = cleaned.split("[,~\\-]", -1);
    if (parts.length == 1) {
      if (!allowSingleValue) {
        return false;
      }
      int exact = parseNonNegativeInt(parts[0]);
      return exact >= 0 && value == exact;
    }
    if (parts.length != 2) {
      return false;
    }
    int min = parseNonNegativeInt(parts[0]);
    int max = parseNonNegativeInt(parts[1]);
    if (min < 0 || max < 0) {
      return false;
    }
    if (min == 0 && max == 0) {
      return true;
    }
    if (max == 0 || min > max) {
      return false;
    }
    return value >= min && value <= max;
  }

  private static int parseNonNegativeInt(String raw) {
    String trimmed = raw == null ? "" : raw.trim();
    if (trimmed.isEmpty() || !trimmed.chars().allMatch(c -> c >= '0' && c <= '9')) {
      return -1;
    }
    try {
      return Integer.parseInt(trimmed);
    } catch (NumberFormatException ex) {
      return -1;
    }
  }

  private static boolean matchesEquipPart(String allowedPart, String targetEquipPart) {
    if (allowedPart == null
        || allowedPart.isBlank()
        || "ALL".equalsIgnoreCase(allowedPart.trim())) {
      return true;
    }
    if (targetEquipPart == null || targetEquipPart.isBlank()) {
      return false;
    }
    String normTarget = targetEquipPart.trim().toUpperCase(Locale.ROOT);
    for (String part : allowedPart.split("[,;/]")) {
      if (normTarget.equals(part.trim().toUpperCase(Locale.ROOT))) {
        return true;
      }
    }
    return false;
  }
}
