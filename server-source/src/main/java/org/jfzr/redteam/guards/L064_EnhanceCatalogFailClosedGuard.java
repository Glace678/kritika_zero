/* 【模块职责】提供强化石、幸运符文与保护石的 SDB ItemInfo 缺表判空、item_row_id 强绑定 fail-closed 及统一区间校验。
 * 【上游入口与下游输出】供 EnhanceItemCatalog 与 EnhanceService 次日单行委托接线；仅复用调用方只读 Connection 与内置白名单。
 * 【线程模型与不变量】纯静态无共享可变状态、零写事务副作用；ItemInfo 存在时 item_row_id>0 未精确命中一律 fail-closed 拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动校验规则后运行 L064_EnhanceCatalogFailClosedTest 与 EnhanceSdbRecognitionRegression。
 */
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.EnhanceItemCatalog;
import org.jfzr.economy.TradeModels;

public final class L064_EnhanceCatalogFailClosedGuard {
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

  private static final Set<String> TRUTHY_VALUES = Set.of("true", "1", "yes", "on");

  private record ItemMeta(
      String tab, String equipPart, String effect, Map<String, String> params, String levelRange) {}

  private L064_EnhanceCatalogFailClosedGuard() {}

  public static boolean isEnhanceStone(
      Connection conn, long itemRowId, String itemId, int targetItemLevel, String targetEquipPart)
      throws SQLException {
    if (isInvalidInput(itemId, targetEquipPart)) {
      return false;
    }
    if (!hasItemInfoTable(conn)) {
      return EnhanceItemCatalog.isOfficialEnhanceStoneId(itemId);
    }
    ItemMeta meta = readItemMetaFailClosed(conn, itemRowId, itemId);
    if (meta == null || !passesCommonMetaGuard(meta, targetItemLevel, targetEquipPart)) {
      return false;
    }
    return matchesStoneSemantics(meta, itemId);
  }

  public static int runeBonusBps(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetEquipPart)
      throws SQLException {
    if (isInvalidInput(itemId, targetEquipPart)) {
      return 0;
    }
    if (!hasItemInfoTable(conn)) {
      return EnhanceItemCatalog.runeBonusBps(itemId);
    }
    ItemMeta meta = readItemMetaFailClosed(conn, itemRowId, itemId);
    if (meta == null
        || !passesCommonMetaGuard(meta, targetItemLevel, targetEquipPart)
        || !matchesEnhanceRange(meta.params(), curEnh)) {
      return 0;
    }
    return resolveRuneBpsFromMeta(meta, itemId);
  }

  public static boolean isProtectionItem(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetEquipPart)
      throws SQLException {
    if (isInvalidInput(itemId, targetEquipPart)) {
      return false;
    }
    if (!hasItemInfoTable(conn)) {
      return EnhanceItemCatalog.isProtectionItem(itemId);
    }
    ItemMeta meta = readItemMetaFailClosed(conn, itemRowId, itemId);
    if (meta == null
        || !passesCommonMetaGuard(meta, targetItemLevel, targetEquipPart)
        || !matchesEnhanceRange(meta.params(), curEnh)) {
      return false;
    }
    return matchesProtectionSemantics(meta, itemId);
  }

  public static boolean matchesStrictRange(String rawRange, int value) {
    return matchesRangeInternal(rawRange, value, true);
  }

  private static boolean isInvalidInput(String itemId, String targetEquipPart) {
    return itemId == null
        || itemId.isBlank()
        || targetEquipPart == null
        || targetEquipPart.isBlank();
  }

  private static boolean hasItemInfoTable(Connection conn) throws SQLException {
    return conn != null && TradeModels.tableExists(conn, "ItemInfo");
  }

  private static ItemMeta readItemMetaFailClosed(Connection conn, long itemRowId, String itemId)
      throws SQLException {
    boolean hasId = TradeModels.columnExists(conn, "ItemInfo", "Id");
    String cols = buildMetaColumns(conn);
    if (itemRowId > 0) {
      return queryItemMetaByRow(conn, cols, itemRowId, itemId, hasId);
    }
    if (!hasId) {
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
    return TradeModels.columnExists(conn, "ItemInfo", column)
        ? "COALESCE(" + column + ",'')"
        : "''";
  }

  private static ItemMeta queryItemMetaByRow(
      Connection conn, String cols, long rowId, String itemId, boolean hasId) throws SQLException {
    String where = hasId ? "row_id=? AND Id=? LIMIT 1" : "row_id=? LIMIT 1";
    String sql = "SELECT " + cols + " FROM ItemInfo WHERE " + where;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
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

  private static boolean passesCommonMetaGuard(
      ItemMeta meta, int targetItemLevel, String targetEquipPart) {
    if (!meta.equipPart().isEmpty()) {
      return false;
    }
    if (!meta.tab().isEmpty()
        && !"CONSUME_TAB".equals(meta.tab())
        && !"MATERIAL_TAB".equals(meta.tab())) {
      return false;
    }
    if (!matchesRangeInternal(meta.levelRange(), targetItemLevel, false)) {
      return false;
    }
    String partRule =
        meta.params().getOrDefault("targetequippart", meta.params().getOrDefault("equippart", ""));
    return matchesEquipPart(partRule, targetEquipPart);
  }

  private static boolean matchesStoneSemantics(ItemMeta meta, String itemId) {
    if (!meta.effect().isEmpty() && !"NONE".equals(meta.effect())) {
      return ENHANCE_STONE_EFFECTS.contains(meta.effect());
    }
    Map<String, String> params = meta.params();
    if (params.containsKey("enhancestone") || params.containsKey("enhancematerial")) {
      return isTruthyParam(params.get("enhancestone"))
          || isTruthyParam(params.get("enhancematerial"));
    }
    if (params.containsKey("itempackageid")
        || hasProtectionParam(params)
        || parseBonusBps(params) > 0) {
      return false;
    }
    return EnhanceItemCatalog.isOfficialEnhanceStoneId(itemId);
  }

  private static int resolveRuneBpsFromMeta(ItemMeta meta, String itemId) {
    if (!meta.effect().isEmpty() && !"NONE".equals(meta.effect())) {
      if (!RUNE_EFFECTS.contains(meta.effect())) {
        return 0;
      }
      int sdbBps = parseBonusBps(meta.params());
      return sdbBps > 0 ? sdbBps : EnhanceItemCatalog.runeBonusBps(itemId);
    }
    if (hasProtectionParam(meta.params()) || meta.params().containsKey("itempackageid")) {
      return 0;
    }
    int fallbackBps = EnhanceItemCatalog.runeBonusBps(itemId);
    if (fallbackBps <= 0) {
      return 0;
    }
    int sdbBps = parseBonusBps(meta.params());
    return sdbBps > 0 ? sdbBps : fallbackBps;
  }

  private static boolean matchesProtectionSemantics(ItemMeta meta, String itemId) {
    if (!meta.effect().isEmpty() && !"NONE".equals(meta.effect())) {
      return PROTECTION_EFFECTS.contains(meta.effect());
    }
    if (hasProtectionParam(meta.params())) {
      return true;
    }
    if (parseBonusBps(meta.params()) > 0 || meta.params().containsKey("itempackageid")) {
      return false;
    }
    return EnhanceItemCatalog.isProtectionItem(itemId);
  }

  private static boolean matchesEnhanceRange(Map<String, String> params, int curEnh) {
    String range =
        params.getOrDefault(
            "enhancelevelrange",
            params.getOrDefault(
                "targetenhancelevel", params.getOrDefault("limitenhancelevel", "")));
    if (!range.isBlank() && !matchesRangeInternal(range, curEnh, false)) {
      return false;
    }
    String minStr = params.getOrDefault("minenhancelevel", "").trim();
    String maxStr = params.getOrDefault("maxenhancelevel", "").trim();
    if (minStr.isEmpty() && maxStr.isEmpty()) {
      return true;
    }
    return matchesMinMaxBounds(minStr, maxStr, curEnh);
  }

  private static boolean matchesMinMaxBounds(String minStr, String maxStr, int value) {
    try {
      int min = minStr.isEmpty() ? 0 : Integer.parseInt(minStr);
      int max = maxStr.isEmpty() ? 0 : Integer.parseInt(maxStr);
      if (min < 0 || max < 0 || (max > 0 && min > max)) {
        return false;
      }
      if (min == 0 && max == 0) {
        return true;
      }
      return value >= min && (max == 0 || value <= max);
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  private static boolean matchesRangeInternal(
      String rawRange, int value, boolean allowSingleValue) {
    if (rawRange == null || rawRange.isBlank()) {
      return true;
    }
    String cleaned = stripOuterBrackets(rawRange.trim()).replaceAll("\\s+", "");
    if (cleaned.isEmpty()) {
      return false;
    }
    String[] parts = cleaned.split("[,~\\-]", -1);
    if (parts.length == 1) {
      return allowSingleValue && parseSingleRangeValue(parts[0], value);
    }
    if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
      return false;
    }
    return matchesMinMaxBounds(parts[0], parts[1], value);
  }

  private static String stripOuterBrackets(String trimmed) {
    boolean parens = trimmed.startsWith("(") && trimmed.endsWith(")");
    boolean brackets = trimmed.startsWith("[") && trimmed.endsWith("]");
    if (parens || brackets) {
      return trimmed.substring(1, trimmed.length() - 1);
    }
    return trimmed;
  }

  private static boolean parseSingleRangeValue(String token, int value) {
    try {
      int exact = Integer.parseInt(token);
      return exact >= 0 && value == exact;
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  private static boolean matchesEquipPart(String allowedPart, String targetEquipPart) {
    if (targetEquipPart == null || targetEquipPart.isBlank()) {
      return false;
    }
    if (allowedPart == null
        || allowedPart.isBlank()
        || "ALL".equalsIgnoreCase(allowedPart.trim())) {
      return true;
    }
    String normTarget = targetEquipPart.trim().toUpperCase(Locale.ROOT);
    for (String part : allowedPart.split("[,;/]")) {
      if (normTarget.equals(part.trim().toUpperCase(Locale.ROOT))) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasProtectionParam(Map<String, String> params) {
    for (String key : PROTECTION_PARAM_KEYS) {
      if (isTruthyParam(params.get(key))) {
        return true;
      }
    }
    return false;
  }

  private static boolean isTruthyParam(String value) {
    if (value == null) {
      return false;
    }
    String normalized = value.trim().toLowerCase(Locale.ROOT);
    return !normalized.isEmpty() && TRUTHY_VALUES.contains(normalized);
  }

  private static int parseBonusBps(Map<String, String> params) {
    for (String key : BONUS_RATE_KEYS) {
      String raw = params.get(key);
      if (raw == null || raw.isEmpty()) {
        continue;
      }
      try {
        return rateToBps(key, Double.parseDouble(raw));
      } catch (NumberFormatException ex) {
        return 0;
      }
    }
    return 0;
  }

  private static int rateToBps(String key, double val) {
    if (!Double.isFinite(val) || val <= 0.0) {
      return 0;
    }
    String normKey = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    double scaled;
    if (normKey.endsWith("bps")) {
      scaled = val;
    } else if (val < 1.0) {
      scaled = val * 10000.0;
    } else {
      scaled = val * 100.0;
    }
    return (int) Math.clamp(Math.round(scaled), 0L, 10000L);
  }

  private static Map<String, String> parseSdbParams(String keys, String values) {
    if (keys == null || keys.isBlank()) {
      return Map.of();
    }
    String[] keyArr = keys.split("\\|", -1);
    String[] valArr = values == null ? new String[0] : values.split("\\|", -1);
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < keyArr.length; i++) {
      String key = keyArr[i].trim().toLowerCase(Locale.ROOT);
      if (!key.isEmpty()) {
        String val = i < valArr.length ? valArr[i].trim() : "";
        map.put(key, val);
      }
    }
    return map;
  }
}
