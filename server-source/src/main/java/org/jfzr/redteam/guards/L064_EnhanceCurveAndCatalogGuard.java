/* 【模块职责】提供 +15 至 +19 单调递减 PRD 强化曲线延续，以及强化石目录 fail-closed 严格校验。
 * 【上游入口与下游输出】供 EnhanceService、RuneEnhancement 与 EnhanceItemCatalog 单行接线；复用 EnhancementPrd 求根器。
 * 【线程模型与不变量】无共享可变状态，纯静态只读计算与事务内只读查询；非法格式、失配且查无主表记录一律拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整高强曲线或校验规则后运行 L064_EnhanceEnchantFuzzTest 与 EnhanceSdbRecognitionRegression。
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.balance.EnhanceItemCatalog;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EnhancementPrd;

public final class L064_EnhanceCurveAndCatalogGuard {
  public static final int BASE_PRD_EXCLUSIVE_CAP = 15;
  public static final int MAX_ENHANCE_LEVEL = 20;

  private static final double[] HIGH_TARGETS = {0.060, 0.045, 0.035, 0.025, 0.020};
  private static final int[] HIGH_CAPS = {24, 32, 42, 58, 72};
  private static final EnhancementPrd.Profile[] HIGH_PROFILES = buildHighProfiles();

  private static final Pattern STRICT_RANGE_PATTERN =
      Pattern.compile("^\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)$");

  private static final Set<String> TRUTHY_VALUES = Set.of("true", "1", "yes", "on");

  private static final Set<String> ENHANCE_STONE_EFFECTS =
      Set.of("ENHANCE", "ENHANCE_STONE", "ENHANCE_MATERIAL", "ENHANCE_ITEM", "ITEM_ENHANCE");

  private static final List<String> PROTECTION_PARAM_KEYS =
      List.of(
          "preventdestroy",
          "preventdowngrade",
          "protectenhance",
          "enhanceprotect",
          "destroyshield");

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

  private record ItemMeta(
      String tab, String equipPart, String effect, Map<String, String> params, String levelRange) {}

  private L064_EnhanceCurveAndCatalogGuard() {}

  private static EnhancementPrd.Profile[] buildHighProfiles() {
    EnhancementPrd.Profile[] profiles = new EnhancementPrd.Profile[HIGH_TARGETS.length];
    for (int i = 0; i < HIGH_TARGETS.length; i++) {
      double target = HIGH_TARGETS[i];
      int cap = HIGH_CAPS[i];
      profiles[i] = new EnhancementPrd.Profile(target, cap, EnhancementPrd.solve(target, cap));
    }
    return profiles;
  }

  /**
   * 延续 +0..+19 全段 PRD 曲线：0..14 委托原生 EnhancementPrd，15..19 严格单调递减，避免回退 SoloEconomy 37%。
   */
  public static EnhancementPrd.Profile highLevelPrdProfile(int currentLevel) {
    if (currentLevel < 0 || currentLevel >= MAX_ENHANCE_LEVEL) {
      throw new IllegalArgumentException(
          "No PRD profile for starting level: " + currentLevel);
    }
    if (currentLevel < BASE_PRD_EXCLUSIVE_CAP) {
      return EnhancementPrd.profile(currentLevel);
    }
    return HIGH_PROFILES[currentLevel - BASE_PRD_EXCLUSIVE_CAP];
  }

  /**
   * 严格区间校验：空串与 (0,0) 表示无等级限制，其余非标准 (min,max) 格式一律 fail-closed 返回 false。
   */
  public static boolean matchesStrictRange(String rangeSpec, int targetLevel) {
    if (rangeSpec == null || rangeSpec.isBlank()) {
      return true;
    }
    Matcher matcher = STRICT_RANGE_PATTERN.matcher(rangeSpec.trim());
    if (!matcher.matches()) {
      return false;
    }
    try {
      int min = Integer.parseInt(matcher.group(1));
      int max = Integer.parseInt(matcher.group(2));
      if (min == 0 && max == 0) {
        return true;
      }
      if (max > 0 && min > max) {
        return false;
      }
      return targetLevel >= min && (max == 0 || targetLevel <= max);
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  /** 严格强化等级区间校验：非标准区间或非法数字参数一律 fail-closed 返回 false。 */
  public static boolean matchesStrictEnhanceRange(Map<String, String> params, int curEnh) {
    if (params == null || params.isEmpty()) {
      return true;
    }
    String range = firstPresent(params, "enhancelevelrange", "targetenhancelevel", "limitenhancelevel");
    if (!range.isEmpty() && !matchesStrictRange(range, curEnh)) {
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
      if (min < 0 || max < 0) {
        return false;
      }
      if (min == 0 && max == 0) {
        return true;
      }
      if (max > 0 && min > max) {
        return false;
      }
      return value >= min && (max == 0 || value <= max);
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  /** 严格参数判真：仅接受 true/1/yes/on，明确拦截 false/0/空白/无效值。 */
  public static boolean isTruthyParam(String value) {
    if (value == null) {
      return false;
    }
    String normalized = value.trim().toLowerCase(Locale.ROOT);
    return !normalized.isEmpty() && TRUTHY_VALUES.contains(normalized);
  }

  /**
   * 严格强化石校验：item_row_id 失配时强制按 ItemInfo.Id 二次查询真实限制，若 ItemInfo 仍无记录则 fail-closed 拒绝。
   */
  public static boolean validateEnhanceStoneStrict(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      String targetEquipPart)
      throws SQLException {
    if (conn == null || itemId == null || itemId.isBlank()) {
      return false;
    }
    ItemMeta meta = readItemMetaStrict(conn, itemRowId, itemId);
    if (meta == null) {
      return false;
    }
    if (!passesBasicStoneConstraints(meta, targetItemLevel, targetEquipPart)) {
      return false;
    }
    return matchesStoneSemantics(meta, itemId);
  }

  private static boolean passesBasicStoneConstraints(
      ItemMeta meta, int targetItemLevel, String targetEquipPart) {
    if (!meta.equipPart().isEmpty()) {
      return false;
    }
    if (!meta.tab().isEmpty()
        && !"CONSUME_TAB".equals(meta.tab())
        && !"MATERIAL_TAB".equals(meta.tab())) {
      return false;
    }
    if (!matchesStrictRange(meta.levelRange(), targetItemLevel)) {
      return false;
    }
    String partRule = firstPresent(meta.params(), "targetequippart", "equippart", "");
    return matchesStrictEquipPart(partRule, targetEquipPart);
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
        || hasTruthyProtectionParam(params)
        || hasPositiveBonusParam(params)) {
      return false;
    }
    return EnhanceItemCatalog.isOfficialEnhanceStoneId(itemId);
  }

  private static ItemMeta readItemMetaStrict(Connection conn, long itemRowId, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")) {
      return null;
    }
    boolean hasId = TradeModels.columnExists(conn, "ItemInfo", "Id");
    String cols = buildMetaColumns(conn);
    String where = hasId ? "row_id=? AND Id=? LIMIT 1" : "row_id=? LIMIT 1";
    String idArg = hasId ? itemId : null;
    ItemMeta byRow =
        queryItemMeta(conn, "SELECT " + cols + " FROM ItemInfo WHERE " + where, itemRowId, idArg);
    if (byRow != null || !hasId) {
      return byRow;
    }
    return queryItemMeta(
        conn, "SELECT " + cols + " FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1", -1L, itemId);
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

  private static ItemMeta queryItemMeta(Connection conn, String sql, long rowId, String itemId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (rowId >= 0) {
        ps.setLong(idx++, rowId);
      }
      if (itemId != null) {
        ps.setString(idx, itemId);
      }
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

  private static boolean hasTruthyProtectionParam(Map<String, String> params) {
    for (String key : PROTECTION_PARAM_KEYS) {
      if (isTruthyParam(params.get(key))) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasPositiveBonusParam(Map<String, String> params) {
    for (String key : BONUS_RATE_KEYS) {
      String raw = params.get(key);
      if (raw == null || raw.isEmpty()) {
        continue;
      }
      try {
        if (Double.parseDouble(raw) > 0.0) {
          return true;
        }
      } catch (NumberFormatException ex) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesStrictEquipPart(String allowedPart, String targetEquipPart) {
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

  private static String firstPresent(
      Map<String, String> params, String first, String second, String third) {
    String v1 = params.getOrDefault(first, "");
    if (!v1.isEmpty()) {
      return v1;
    }
    String v2 = params.getOrDefault(second, "");
    if (!v2.isEmpty()) {
      return v2;
    }
    return third.isEmpty() ? "" : params.getOrDefault(third, "");
  }
}
