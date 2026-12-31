/* 【模块职责】提供附魔槽位容量解析与跨槽同源/同属性去重校验的零冲突防御胶囊。
 * 【上游入口与下游输出】供 EnchantService.applyEnchantAtSlot / commitEnchant 1 行接线调用；只读查询 ItemInfo 与 character_item_enchants。
 * 【线程模型与不变量】无状态纯只读校验，须在调用方 WriteTxn 事务内执行；缺省严格回退 1 槽，保留同槽覆盖替换语义，阻断越权槽位与跨槽重复叠加。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更槽位解析或去重规则后运行 L064_EnhanceEnchantFuzzTest、EnchantIsolationRegression 与 EnchantRouterWireRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.TradeModels;

/** Zero-conflict guard capsule enforcing equipment enchant slot capacity and cross-slot dedup. */
public final class L064_EnchantSlotGuard {
  public static final int DEFAULT_ALLOWED_SLOTS = 1;
  public static final int HARD_MAX_ENCHANT_SLOTS = EnchantService.MAX_ENCHANT_SLOTS;

  private static final List<String> ITEM_SLOT_COLUMNS =
      List.of(
          "EnchantSlotCount",
          "MaxEnchantSlot",
          "MaxEnchantSlots",
          "EquipInfo_EnchantSlotCount",
          "EquipInfo_MaxEnchantSlot",
          "EquipInfo_EnchantCount",
          "EnchantCount");

  private L064_EnchantSlotGuard() {}

  /**
   * Resolves the maximum allowed enchant slots for an equipment item from SDB configuration.
   * Conservatively falls back to {@link #DEFAULT_ALLOWED_SLOTS} (1) when no SDB override exists.
   */
  public static int resolveAllowedEnchantSlots(
      Connection conn, long itemRowId, String itemId, String grade) throws SQLException {
    if (conn == null) {
      return DEFAULT_ALLOWED_SLOTS;
    }
    int fromItemInfo = queryItemInfoSlotLimit(conn, itemRowId, itemId);
    if (fromItemInfo > 0) {
      return clampSlotLimit(fromItemInfo);
    }
    int fromConfigTable = querySlotConfigTable(conn, itemId, grade);
    if (fromConfigTable > 0) {
      return clampSlotLimit(fromConfigTable);
    }
    return DEFAULT_ALLOWED_SLOTS;
  }

  /**
   * Validates that {@code requestedSlot} is within {@code [0, min(allowedSlots, 4))} and that no
   * other slot on the same {@code inventoryId} already holds the same {@code enchantId} or {@code
   * statKey}. Same-slot overwrite replacement is explicitly preserved.
   */
  public static void validateEnchantSlotAndDedup(
      Connection conn,
      long inventoryId,
      int requestedSlot,
      int allowedSlots,
      String enchantId,
      String statKey)
      throws SQLException {
    if (conn == null || inventoryId <= 0L) {
      throw new IllegalArgumentException("Invalid enchant guard parameters");
    }
    int effectiveLimit = Math.min(allowedSlots, HARD_MAX_ENCHANT_SLOTS);
    if (effectiveLimit <= 0 || requestedSlot < 0 || requestedSlot >= effectiveLimit) {
      throw new IllegalArgumentException(
          "Enchant slot "
              + requestedSlot
              + " is out of allowed range [0, "
              + Math.max(0, effectiveLimit)
              + ")");
    }
    String normEnchantId = normalizeKey(enchantId);
    if (normEnchantId.isEmpty()) {
      throw new IllegalArgumentException("Enchant ID must not be blank");
    }
    String normStatKey = normalizeKey(statKey);
    if (!TradeModels.tableExists(conn, "character_item_enchants")) {
      return;
    }
    checkCrossSlotDuplicates(conn, inventoryId, requestedSlot, normEnchantId, normStatKey);
  }

  /**
   * One-line wiring entrypoint for {@code EnchantService.commitEnchant} when target metadata and
   * resolved enchant spec are already available.
   */
  public static void guardApply(
      Connection conn,
      long targetInventoryId,
      long itemRowId,
      String itemId,
      String grade,
      int requestedSlot,
      String enchantId,
      String statKey)
      throws SQLException {
    int allowedSlots = resolveAllowedEnchantSlots(conn, itemRowId, itemId, grade);
    validateEnchantSlotAndDedup(
        conn, targetInventoryId, requestedSlot, allowedSlots, enchantId, statKey);
  }

  /**
   * One-line wiring entrypoint for {@code EnchantService.applyEnchantAtSlot} right after target and
   * scroll inventory IDs are resolved inside the write transaction.
   */
  public static void guardApplyAtSlot(
      Connection conn, long targetInventoryId, long scrollInventoryId, int requestedSlot)
      throws SQLException {
    if (conn == null || targetInventoryId <= 0L || scrollInventoryId <= 0L) {
      throw new IllegalArgumentException("Invalid enchant slot guard identifiers");
    }
    TargetMeta target = readTargetMeta(conn, targetInventoryId);
    int allowedSlots =
        resolveAllowedEnchantSlots(conn, target.itemRowId(), target.itemId(), target.grade());
    ScrollMeta scroll = readScrollMeta(conn, scrollInventoryId);
    validateEnchantSlotAndDedup(
        conn, targetInventoryId, requestedSlot, allowedSlots, scroll.enchantId(), scroll.statKey());
  }

  private record TargetMeta(long itemRowId, String itemId, String grade) {}

  private record ScrollMeta(String enchantId, String statKey) {}

  private static void checkCrossSlotDuplicates(
      Connection conn,
      long inventoryId,
      int requestedSlot,
      String normEnchantId,
      String normStatKey)
      throws SQLException {
    String sql =
        "SELECT slot_index, COALESCE(enchant_id,''), COALESCE(stat_key,'') "
            + "FROM character_item_enchants WHERE inventory_id=? AND slot_index<>?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inventoryId);
      ps.setInt(2, requestedSlot);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int existingSlot = rs.getInt(1);
          String existingEnchant = normalizeKey(rs.getString(2));
          String existingStat = normalizeKey(rs.getString(3));
          if (normEnchantId.equals(existingEnchant)) {
            throw new IllegalArgumentException(
                "Duplicate enchant_id " + normEnchantId + " already exists at slot " + existingSlot);
          }
          if (!normStatKey.isEmpty() && normStatKey.equals(existingStat)) {
            throw new IllegalArgumentException(
                "Duplicate stat_key " + normStatKey + " already exists at slot " + existingSlot);
          }
        }
      }
    }
  }

  private static int queryItemInfoSlotLimit(Connection conn, long itemRowId, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")) {
      return 0;
    }
    String slotColumn = findFirstExistingColumn(conn, "ItemInfo", ITEM_SLOT_COLUMNS);
    if (slotColumn == null) {
      return 0;
    }
    if (itemRowId > 0L) {
      int byRow = querySinglePositiveInt(
          conn, "SELECT " + slotColumn + " FROM ItemInfo WHERE row_id=? LIMIT 1", itemRowId);
      if (byRow > 0) {
        return byRow;
      }
    }
    if (itemId != null && !itemId.isBlank()) {
      return querySinglePositiveInt(
          conn,
          "SELECT " + slotColumn + " FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1",
          itemId.trim());
    }
    return 0;
  }

  private static int querySlotConfigTable(Connection conn, String itemId, String grade)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "enchant_slot_config")) {
      return 0;
    }
    if (itemId != null && !itemId.isBlank()) {
      int byItem = querySinglePositiveInt(
          conn,
          "SELECT max_slots FROM enchant_slot_config WHERE item_id=? LIMIT 1",
          itemId.trim());
      if (byItem > 0) {
        return byItem;
      }
    }
    String normGrade = normalizeKey(grade);
    if (!normGrade.isEmpty()) {
      return querySinglePositiveInt(
          conn,
          "SELECT max_slots FROM enchant_slot_config "
              + "WHERE (item_id IS NULL OR item_id='' OR item_id='*') AND UPPER(grade)=? LIMIT 1",
          normGrade);
    }
    return 0;
  }

  private static TargetMeta readTargetMeta(Connection conn, long inventoryId) throws SQLException {
    String sql =
        "SELECT COALESCE(v.item_row_id,0), COALESCE(v.item_id,''), "
            + "COALESCE(NULLIF(v.grade,''), COALESCE(i.Grade,'')) "
            + "FROM character_inventory v LEFT JOIN ItemInfo i ON i.row_id=v.item_row_id "
            + "WHERE v.id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inventoryId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Enchant target inventory item not found: " + inventoryId);
        }
        return new TargetMeta(rs.getLong(1), rs.getString(2), rs.getString(3));
      }
    }
  }

  private static ScrollMeta readScrollMeta(Connection conn, long scrollInventoryId)
      throws SQLException {
    boolean hasParamsKey = TradeModels.columnExists(conn, "ItemInfo", "UsableInfo_Params_key");
    boolean hasParamsVal = TradeModels.columnExists(conn, "ItemInfo", "UsableInfo_Params_value");
    boolean hasStatusKey = TradeModels.columnExists(conn, "ItemInfo", "EquipInfo_Status_key");
    String sql =
        "SELECT COALESCE(v.item_id,''), "
            + (hasParamsKey ? "COALESCE(i.UsableInfo_Params_key,''), " : "'', ")
            + (hasParamsVal ? "COALESCE(i.UsableInfo_Params_value,''), " : "'', ")
            + (hasStatusKey ? "COALESCE(i.EquipInfo_Status_key,'') " : "'' ")
            + "FROM character_inventory v LEFT JOIN ItemInfo i ON i.row_id=v.item_row_id "
            + "WHERE v.id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, scrollInventoryId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException(
              "Enchant scroll inventory item not found: " + scrollInventoryId);
        }
        return resolveScrollMeta(
            conn, rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4));
      }
    }
  }

  private static ScrollMeta resolveScrollMeta(
      Connection conn, String itemId, String paramsKey, String paramsVal, String statusKey)
      throws SQLException {
    String explicitEnchantId = findParamValue(paramsKey, paramsVal, "EnchantId");
    String enchantId = explicitEnchantId.isEmpty() ? itemId.trim() : explicitEnchantId;
    String statKey = firstPipeToken(statusKey);
    if (statKey.isEmpty()) {
      statKey = findParamValue(paramsKey, paramsVal, "StatKey");
    }
    if (statKey.isEmpty()) {
      statKey = queryEnchantTableStatKey(conn, enchantId);
    }
    return new ScrollMeta(enchantId, statKey);
  }

  private static String queryEnchantTableStatKey(Connection conn, String enchantId)
      throws SQLException {
    if (enchantId.isEmpty() || !TradeModels.tableExists(conn, "EnchantInfo")) {
      return "";
    }
    String fromIncrease = queryIncreaseStatusKey(conn, enchantId);
    if (!fromIncrease.isEmpty()) {
      return fromIncrease;
    }
    if (!TradeModels.columnExists(conn, "EnchantInfo", "StatKey")) {
      return "";
    }
    String sql = "SELECT COALESCE(StatKey,'') FROM EnchantInfo WHERE Id=? ORDER BY row_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, enchantId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1).trim() : "";
      }
    }
  }

  private static String queryIncreaseStatusKey(Connection conn, String enchantId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "IncreaseStatus")) {
      return "";
    }
    String sql =
        "SELECT COALESCE(s.Id,'') FROM IncreaseStatus s "
            + "JOIN EnchantInfo e ON CAST(s._parent_row_id AS INTEGER)=e.row_id "
            + "WHERE s._parent_table='EnchantInfo' AND e.Id=? "
            + "ORDER BY CAST(COALESCE(s._ordinal,'0') AS INTEGER), s.row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, enchantId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1).trim() : "";
      }
    }
  }

  private static String findFirstExistingColumn(
      Connection conn, String table, List<String> candidates) throws SQLException {
    for (String col : candidates) {
      if (TradeModels.columnExists(conn, table, col)) {
        return col;
      }
    }
    return null;
  }

  private static int querySinglePositiveInt(Connection conn, String sql, Object param)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (param instanceof Long longVal) {
        ps.setLong(1, longVal);
      } else {
        ps.setString(1, String.valueOf(param));
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? parsePositiveInt(rs.getString(1)) : 0;
      }
    }
  }

  private static int parsePositiveInt(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0;
    }
    try {
      int val = Integer.parseInt(raw.trim());
      return val > 0 ? val : 0;
    } catch (NumberFormatException ex) {
      return 0;
    }
  }

  private static int clampSlotLimit(int configured) {
    return Math.min(HARD_MAX_ENCHANT_SLOTS, Math.max(DEFAULT_ALLOWED_SLOTS, configured));
  }

  private static String findParamValue(String keysRaw, String valsRaw, String targetKey) {
    if (keysRaw == null || keysRaw.isBlank() || valsRaw == null || valsRaw.isBlank()) {
      return "";
    }
    String[] keys = keysRaw.split("\\|", -1);
    String[] vals = valsRaw.split("\\|", -1);
    if (keys.length != vals.length) {
      return "";
    }
    for (int i = 0; i < keys.length; i++) {
      if (targetKey.equals(keys[i].trim())) {
        return vals[i].trim();
      }
    }
    return "";
  }

  private static String firstPipeToken(String raw) {
    if (raw == null || raw.isBlank()) {
      return "";
    }
    return raw.split("\\|", -1)[0].trim();
  }

  private static String normalizeKey(String raw) {
    return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
  }
}
