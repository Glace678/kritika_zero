/* 【模块职责】基于 SQLite ItemInfo SDB 字段动态识别强化石、保护熔丝与幸运符文，并读取原版加成基点与等级/部位约束。
 * 【上游入口与下游输出】供 EnhanceService、EnhanceSync、RuneEnhancement 在写事务内只读校验；精简库缺列时安全回退内置原版规则。
 * 【线程模型与不变量】无状态纯静态查询，复用调用方只读/事务连接；严禁误放普通装备、盾牌、重鉴定锁石、宝箱与直射强化石。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 SDB 映射或回退规则后运行 PhaseDProgressionRegression 与 EnhanceSdbRecognitionRegression。
 */
package org.jfzr.balance;

import org.jfzr.balance.EnhanceItemMetadata.ItemMeta;
import static org.jfzr.balance.EnhanceItemMetadata.hasItemInfoTable;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class EnhanceItemCatalog {
  private static final Set<String> ENHANCE_STONE_EFFECTS =
      Set.of("ENHANCE", "ENHANCE_STONE", "ENHANCE_MATERIAL", "ENHANCE_ITEM", "ITEM_ENHANCE");

  static final Set<String> PROTECTION_EFFECTS =
      Set.of(
          "ENHANCE_PROTECT",
          "ENHANCE_DESTROY_SHIELD",
          "PREVENT_ENHANCE_DESTROY",
          "PREVENT_ENHANCE_DOWNGRADE",
          "ENHANCE_FUSE",
          "ENHANCE_SHIELD",
          "PROTECT_ENHANCE",
          "ENHANCE_PREVENT_DESTROY");

  static final Set<String> RUNE_EFFECTS =
      Set.of(
          "ENHANCE_RUNE",
          "ENHANCE_LUCKY_RUNE",
          "ENHANCE_ADD_RATE",
          "ENHANCE_SUCCESS_RATE",
          "INCREASE_ENHANCE_RATE",
          "ENHANCE_BONUS_RATE",
          "LUCKY_RUNE");

  static final List<String> BONUS_RATE_KEYS =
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
    ItemMeta meta = EnhanceItemMetadata.readExisting(conn, itemRowId, itemId);
    if (meta == null) {
      return false;
    }
    return isEnhanceStone(meta, itemId, targetItemLevel, targetEquipPart);
  }

  static boolean isEnhanceStone(ItemMeta meta, String itemId, int targetItemLevel, String targetEquipPart) {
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
    ItemMeta meta = EnhanceItemMetadata.readExisting(conn, itemRowId, itemId);
    if (meta == null) {
      return 0;
    }
    return runeBonusBps(meta, itemId, targetItemLevel, curEnh, targetPart);
  }

  static int runeBonusBps(ItemMeta meta, String itemId, int targetItemLevel, int curEnh, String targetPart) {
    if (!isConsumableMeta(meta, targetItemLevel, curEnh, targetPart)) {
      return 0;
    }
    if (!meta.effect().isEmpty() && !"NONE".equals(meta.effect())) {
      if (!RUNE_EFFECTS.contains(meta.effect())) {
        return 0;
      }
      int sdbBps = parseBonusBps(meta.params());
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
    ItemMeta meta = EnhanceItemMetadata.readExisting(conn, itemRowId, itemId);
    if (meta == null) {
      return false;
    }
    return isProtectionItem(meta, itemId, targetItemLevel, curEnh, targetPart);
  }

  static boolean isProtectionItem(ItemMeta meta, String itemId, int targetItemLevel, int curEnh, String targetPart) {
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
    String range =
        params.getOrDefault(
            "enhancelevelrange",
            params.getOrDefault("targetenhancelevel", params.getOrDefault("limitenhancelevel", "")));
    if (!range.isBlank() && !matchesRange(range, curEnh)) {
      return false;
    }
    String minStr = params.getOrDefault("minenhancelevel", "");
    String maxStr = params.getOrDefault("maxenhancelevel", "");
    if (minStr.isBlank() && maxStr.isBlank()) {
      return true;
    }
    try {
      int min = minStr.isEmpty() ? 0 : Integer.parseInt(minStr);
      int max = maxStr.isEmpty() ? 0 : Integer.parseInt(maxStr);
      if (min < 0 || max < 0 || (max > 0 && min > max)) {
        return false;
      }
      if (min == 0 && max == 0) {
        return true;
      }
      return curEnh >= min && (max <= 0 || curEnh <= max);
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  static boolean hasProtectionParam(Map<String, String> params) {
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
    double scaled = normKey.endsWith("bps") ? val : val * 100.0;
    return (int) Math.clamp(Math.round(scaled), 0L, 10000L);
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

  static boolean matchesRange(String rawRange, int value) {
    if (rawRange == null || rawRange.isBlank()) {
      return true;
    }
    String cleaned = rawRange.trim();
    if ((cleaned.startsWith("(") && cleaned.endsWith(")"))
        || (cleaned.startsWith("[") && cleaned.endsWith("]"))) {
      cleaned = cleaned.substring(1, cleaned.length() - 1);
    }
    String[] parts = cleaned.replaceAll("\\s+", "").split("[,~\\-]", -1);
    if (parts.length != 2) {
      return false;
    }
    try {
      int min = Integer.parseInt(parts[0]);
      int max = Integer.parseInt(parts[1]);
      if (min < 0 || max < 0 || (max > 0 && min > max)) {
        return false;
      }
      if (min == 0 && max == 0) {
        return true;
      }
      return value >= min && (max <= 0 || value <= max);
    } catch (NumberFormatException ex) {
      return false;
    }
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
