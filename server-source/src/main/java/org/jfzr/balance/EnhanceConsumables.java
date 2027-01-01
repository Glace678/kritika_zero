// 直接处理正式背包和材料栏的强化石、符文与保护材料；不同栏位的原始率单位保留。
package org.jfzr.balance;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;
import org.jfzr.balance.EnhanceItemMetadata.ItemMeta;

final class EnhanceConsumables {
  private EnhanceConsumables() {}

  static boolean isEnhanceStone(
      Connection conn, long itemRowId, String itemId, int targetItemLevel, String targetEquipPart)
      throws SQLException {
    if (itemId == null || itemId.isBlank() || targetEquipPart == null || targetEquipPart.isBlank()) {
      return false;
    }
    var layout = EnhanceItemMetadata.layout(conn);
    if (layout == null) {
      return EnhanceItemCatalog.isOfficialEnhanceStoneId(itemId);
    }
    ItemMeta meta = layout.read(conn, itemRowId, itemId);
    return meta != null && passesCommonMetaGuard(meta, targetItemLevel, targetEquipPart)
        && EnhanceItemCatalog.isEnhanceStone(meta, itemId, targetItemLevel, targetEquipPart);
  }

  static int resolveRuneBonusBps(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetEquipPart)
      throws SQLException {
    if (itemId == null || itemId.isBlank() || targetEquipPart == null || targetEquipPart.isBlank()) {
      return 0;
    }
    var layout = EnhanceItemMetadata.layout(conn);
    if (layout == null) {
      return EnhanceItemCatalog.runeBonusBps(itemId);
    }
    ItemMeta meta = layout.read(conn, itemRowId, itemId);
    if (meta == null) {
      return 0;
    }
    if (!passesCommonMetaGuard(meta, targetItemLevel, targetEquipPart)
        || !matchesStrictEnhanceRange(meta.params(), curEnh)) {
      return 0;
    }
    if (!"MATERIAL_TAB".equals(meta.tab())) {
      return EnhanceItemCatalog.runeBonusBps(meta, itemId, targetItemLevel, curEnh, targetEquipPart);
    }
    if (!meta.effect().isEmpty() && !"NONE".equals(meta.effect())) {
      if (!EnhanceItemCatalog.RUNE_EFFECTS.contains(meta.effect())) {
        return 0;
      }
      int sdbBps = parseGuardBonusBps(meta.params());
      return sdbBps > 0 ? sdbBps : EnhanceItemCatalog.runeBonusBps(itemId);
    }
    if (EnhanceItemCatalog.hasProtectionParam(meta.params()) || meta.params().containsKey("itempackageid")) {
      return 0;
    }
    int sdbBps = parseGuardBonusBps(meta.params());
    return sdbBps > 0 ? sdbBps : EnhanceItemCatalog.runeBonusBps(itemId);
  }

  static boolean resolveProtectionItem(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetEquipPart)
      throws SQLException {
    if (itemId == null || itemId.isBlank() || targetEquipPart == null || targetEquipPart.isBlank()) {
      return false;
    }
    var layout = EnhanceItemMetadata.layout(conn);
    if (layout == null) {
      return EnhanceItemCatalog.isProtectionItem(itemId);
    }
    ItemMeta meta = layout.read(conn, itemRowId, itemId);
    if (meta == null) {
      return false;
    }
    if (!passesCommonMetaGuard(meta, targetItemLevel, targetEquipPart)
        || !matchesStrictEnhanceRange(meta.params(), curEnh)) {
      return false;
    }
    if (!"MATERIAL_TAB".equals(meta.tab())) {
      return EnhanceItemCatalog.isProtectionItem(meta, itemId, targetItemLevel, curEnh, targetEquipPart);
    }
    if (!meta.effect().isEmpty() && !"NONE".equals(meta.effect())) {
      return EnhanceItemCatalog.PROTECTION_EFFECTS.contains(meta.effect());
    }
    if (EnhanceItemCatalog.hasProtectionParam(meta.params())) {
      return true;
    }
    if (parseGuardBonusBps(meta.params()) > 0 || meta.params().containsKey("itempackageid")) {
      return false;
    }
    return EnhanceItemCatalog.isProtectionItem(itemId);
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
    if (!EnhanceItemCatalog.matchesRange(meta.levelRange(), targetItemLevel)) {
      return false;
    }
    String partRule =
        meta.params().getOrDefault("targetequippart", meta.params().getOrDefault("equippart", ""));
    return matchesStrictEquipPart(partRule, targetEquipPart);
  }

  static boolean matchesStrictRange(String rawRange, int value) {
    if (rawRange != null && rawRange.trim().matches("[0-9]+")) {
      return parseSingleRangeValue(rawRange.trim(), value);
    }
    return EnhanceItemCatalog.matchesRange(rawRange, value);
  }

  private static boolean parseSingleRangeValue(String token, int value) {
    try {
      int exact = Integer.parseInt(token);
      return exact >= 0 && value == exact;
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  private static boolean matchesStrictEnhanceRange(Map<String, String> params, int curEnh) {
    String range =
        params.getOrDefault(
            "enhancelevelrange",
            params.getOrDefault("targetenhancelevel", params.getOrDefault("limitenhancelevel", "")));
    if (!range.isEmpty() && !EnhanceItemCatalog.matchesRange(range, curEnh)) {
      return false;
    }
    String minStr = params.getOrDefault("minenhancelevel", "");
    String maxStr = params.getOrDefault("maxenhancelevel", "");
    if (minStr.isEmpty() && maxStr.isEmpty()) {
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

  private static boolean matchesStrictEquipPart(String allowedPart, String targetEquipPart) {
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

  private static int parseGuardBonusBps(Map<String, String> params) {
    for (String key : EnhanceItemCatalog.BONUS_RATE_KEYS) {
      String raw = params.get(key);
      if (raw == null || raw.isEmpty()) {
        continue;
      }
      try {
        double val = Double.parseDouble(raw);
        if (val <= 0.0) {
          return 0;
        }
        if (key.endsWith("bps") || val > 100.0) {
          return (int) Math.min(10000L, Math.round(val));
        }
        double scaled = val <= 1.0 ? val * 10000.0 : val * 100.0;
        return (int) Math.min(10000L, Math.round(scaled));
      } catch (NumberFormatException ex) {
        return 0;
      }
    }
    return 0;
  }
}
