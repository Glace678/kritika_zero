/* 【模块职责】封装附魔表只读查询与线协议结构组装，供 EnchantService 复用。
 * 【上游入口与下游输出】仅由同包 EnchantService 调用；读取 character_item_enchants 与 character_inventory。
 * 【线程模型与不变量】无状态纯只读查询；所有线协议查询均校验 v.character_id=e.character_id 与 64 位序列号高低位。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 EnchantIsolationRegression 与 PhaseDProgressionRegression。
 */

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.util.InventoryTabIndex;

final class EnchantWireQueries {
  private static final String ENCHANT_COLS =
      "e.inventory_id,e.slot_index,e.enchant_id,e.scroll_item_id,e.grade,e.stat_key,"
          + "e.increase_type,e.stat_value,e.relative_rate,e.applied_at";

  private EnchantWireQueries() {}

  static EnchantService.EnchantEntry readEnchantEntry(ResultSet row) throws SQLException {
    return new EnchantService.EnchantEntry(
        row.getLong(1), row.getInt(2), row.getString(3), row.getString(4), row.getString(5),
        row.getString(6), row.getString(7), row.getFloat(8), row.getFloat(9), row.getLong(10));
  }

  static List<EnchantService.EnchantEntry> readEnchantEntries(PreparedStatement ps)
      throws SQLException {
    List<EnchantService.EnchantEntry> out = new ArrayList<>();
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        out.add(readEnchantEntry(rs));
      }
    }
    return List.copyOf(out);
  }

  static List<EnchantService.EnchantEntry> loadEnchants(
      Connection conn, long characterId, long inventoryId) throws SQLException {
    String sql =
        "SELECT " + ENCHANT_COLS + " FROM character_item_enchants e "
            + "WHERE e.character_id=? AND e.inventory_id=? ORDER BY e.slot_index";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, inventoryId);
      return readEnchantEntries(ps);
    }
  }

  static Map<Long, List<EnchantService.EnchantEntry>> loadEnchantsByInstanceIds(
      Connection conn, long characterId, Collection<Long> instanceIds) throws SQLException {
    if (conn == null || characterId <= 0L || instanceIds == null || instanceIds.isEmpty()
        || !TradeModels.tableExists(conn, "character_item_enchants")) {
      return Map.of();
    }
    Set<Long> validIds = new LinkedHashSet<>();
    for (Long id : instanceIds) {
      if (id != null && id > 0L) {
        validIds.add(id);
      }
    }
    if (validIds.isEmpty()) {
      return Map.of();
    }
    String placeholders = String.join(",", Collections.nCopies(validIds.size(), "?"));
    String sql =
        "SELECT " + ENCHANT_COLS + " FROM character_item_enchants e "
            + "WHERE e.character_id=? AND e.inventory_id IN (" + placeholders + ") "
            + "ORDER BY e.inventory_id, e.slot_index";
    Map<Long, List<EnchantService.EnchantEntry>> grouped = new LinkedHashMap<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      ps.setLong(idx++, characterId);
      for (Long id : validIds) {
        ps.setLong(idx++, id);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          EnchantService.EnchantEntry entry = readEnchantEntry(rs);
          grouped.computeIfAbsent(entry.inventoryId(), k -> new ArrayList<>()).add(entry);
        }
      }
    }
    Map<Long, List<EnchantService.EnchantEntry>> frozen = new LinkedHashMap<>(grouped.size());
    for (var e : grouped.entrySet()) {
      frozen.put(e.getKey(), List.copyOf(e.getValue()));
    }
    return Collections.unmodifiableMap(frozen);
  }

  static Map<Integer, String> queryMarketEnchantIds(Connection conn, long marketProductId)
      throws SQLException {
    if (conn == null || marketProductId == 0L) {
      return Map.of();
    }
    Map<Integer, String> out = new LinkedHashMap<>();
    if (TradeModels.tableExists(conn, "character_item_enchants")) {
      readMarketEnchantTable(conn, "character_item_enchants", marketProductId, out);
    }
    if (TradeModels.tableExists(conn, "economy_escrow_enchants")) {
      readMarketEnchantTable(conn, "economy_escrow_enchants", marketProductId, out);
    }
    return Map.copyOf(out);
  }

  private static void readMarketEnchantTable(
      Connection conn, String table, long marketProductId, Map<Integer, String> out)
      throws SQLException {
    String sql =
        "SELECT slot_index,enchant_id FROM " + table
            + " WHERE market_product_id=? ORDER BY slot_index";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, marketProductId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.put(rs.getInt(1), rs.getString(2));
        }
      }
    }
  }

  static int bindMarketProductEnchants(
      Connection conn, long characterId, long marketProductId, long inventoryId, long escrowedItemUid)
      throws SQLException {
    if (characterId <= 0L || marketProductId == 0L || (inventoryId <= 0L && escrowedItemUid <= 0L)) {
      throw new IllegalArgumentException("Invalid market enchant binding parameters");
    }
    int bound = 0;
    if (inventoryId > 0L && TradeModels.tableExists(conn, "character_item_enchants")) {
      String sql =
          "UPDATE character_item_enchants SET market_product_id=? "
              + "WHERE character_id=? AND inventory_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, marketProductId);
        ps.setLong(2, characterId);
        ps.setLong(3, inventoryId);
        bound += ps.executeUpdate();
      }
    }
    if (escrowedItemUid > 0L && TradeModels.tableExists(conn, "economy_escrow_enchants")) {
      String sql = "UPDATE economy_escrow_enchants SET market_product_id=? WHERE item_uid=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, marketProductId);
        ps.setLong(2, escrowedItemUid);
        bound += ps.executeUpdate();
      }
    }
    return bound;
  }

  static int unbindEscrowedMarketProductEnchants(Connection conn, long escrowedItemUid)
      throws SQLException {
    if (conn == null || escrowedItemUid <= 0L
        || !TradeModels.tableExists(conn, "economy_escrow_enchants")) {
      return 0;
    }
    String sql =
        "UPDATE economy_escrow_enchants SET market_product_id=0 "
            + "WHERE item_uid=? AND market_product_id<>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, escrowedItemUid);
      return ps.executeUpdate();
    }
  }

  static List<Map<String, Object>> toWireEnchants(List<EnchantService.EnchantEntry> entries) {
    if (entries == null || entries.isEmpty()) {
      return List.of();
    }
    List<Map<String, Object>> wireList = new ArrayList<>(entries.size());
    for (EnchantService.EnchantEntry e : entries) {
      Map<String, Object> statusNode = new LinkedHashMap<>();
      statusNode.put("Id", e.statKey());
      statusNode.put("IncreaseType", e.increaseType());
      statusNode.put("Value", e.statValue());
      statusNode.put("RelativeRate", e.relativeRate());
      Map<String, Object> enchantData = new LinkedHashMap<>();
      enchantData.put("Id", e.enchantId());
      enchantData.put("Statuses", List.of(Map.of("Value", statusNode)));
      enchantData.put("EventOptions", List.of());
      Map<String, Object> mapEntry = new LinkedHashMap<>();
      mapEntry.put("Key", Integer.toUnsignedLong(e.slotIndex()));
      mapEntry.put("Value", enchantData);
      wireList.add(mapEntry);
    }
    return List.copyOf(wireList);
  }

  static List<Map<String, Object>> queryWireEnchantsByInventoryId(Connection conn, long inventoryId)
      throws SQLException {
    String sql =
        "SELECT " + ENCHANT_COLS + " FROM character_item_enchants e "
            + "JOIN character_inventory v ON v.id=e.inventory_id AND v.character_id=e.character_id "
            + "WHERE e.inventory_id=? ORDER BY e.slot_index";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inventoryId);
      return toWireEnchants(readEnchantEntries(ps));
    }
  }

  static List<Map<String, Object>> queryWireEnchantsBySerial(
      Connection conn, long characterId, long serial) throws SQLException {
    long serialLo = serial & 0xFFFFFFFFL;
    long serialHi = (serial >>> 32) & 0xFFFFFFFFL;
    boolean hasHi = TradeModels.columnExists(conn, "character_inventory", "item_serial_hi");
    if (!hasHi && serialHi != 0L) {
      return List.of();
    }
    String sql =
        "SELECT " + ENCHANT_COLS + " FROM character_item_enchants e "
            + "JOIN character_inventory v ON v.id=e.inventory_id AND v.character_id=e.character_id "
            + "WHERE (v.item_serial & 4294967295)=?"
            + (hasHi ? " AND (COALESCE(v.item_serial_hi,0) & 4294967295)=?" : "")
            + (characterId > 0L ? " AND e.character_id=?" : "")
            + " ORDER BY e.slot_index";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      ps.setLong(idx++, serialLo);
      if (hasHi) {
        ps.setLong(idx++, serialHi);
      }
      if (characterId > 0L) {
        ps.setLong(idx, characterId);
      }
      return toWireEnchants(readEnchantEntries(ps));
    }
  }

  record ItemSnap(
      long id, String itemId, int stackCount, boolean equipped, String equipPart,
      String grade, int level, String useEffect, String inventoryTab,
      String paramsKey, String paramsVal, String statusKey, String statusVal,
      String equipIdentified, String optionChoice,
      String targetLimitGrade, String targetLimitItemLevel, String limitLevel) {}

  static ItemSnap readOwnedItem(Connection conn, long characterId, long inventoryId)
      throws SQLException {
    EconomyTransaction.requireActiveCharacter(conn, characterId);
    String sql = buildReadOwnedItemSql(conn);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inventoryId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Item not owned by character: " + inventoryId);
        }
        String itemTab = rs.getString(11);
        validateItemState(conn, inventoryId, rs.getString(9), rs.getInt(10), itemTab);
        return new ItemSnap(
            rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4) != 0,
            rs.getString(5).toUpperCase(Locale.ROOT), rs.getString(6).toUpperCase(Locale.ROOT),
            Math.max(1, rs.getInt(7)), rs.getString(8).toUpperCase(Locale.ROOT),
            itemTab.trim().toUpperCase(Locale.ROOT),
            rs.getString(12), rs.getString(13), rs.getString(14), rs.getString(15),
            rs.getString(16), rs.getString(17), rs.getString(18), rs.getString(19),
            rs.getString(20));
      }
    }
  }

  private static String buildReadOwnedItemSql(Connection conn) throws SQLException {
    boolean hasExpire = TradeModels.columnExists(conn, "character_inventory", "expire_time");
    boolean hasTab = TradeModels.columnExists(conn, "character_inventory", "tab");
    boolean hasItemTab = TradeModels.columnExists(conn, "ItemInfo", "InventoryTab");
    boolean hasParamsKey = TradeModels.columnExists(conn, "ItemInfo", "UsableInfo_Params_key");
    boolean hasParamsVal = TradeModels.columnExists(conn, "ItemInfo", "UsableInfo_Params_value");
    boolean hasStatKey = TradeModels.columnExists(conn, "ItemInfo", "EquipInfo_Status_key");
    boolean hasStatVal = TradeModels.columnExists(conn, "ItemInfo", "EquipInfo_Status_value");
    boolean hasIdentified = TradeModels.columnExists(conn, "ItemInfo", "EquipInfo_Identified");
    boolean hasOptionChoice = TradeModels.columnExists(conn, "character_inventory", "option_choice");
    boolean hasLimitGrade = TradeModels.columnExists(conn, "ItemInfo", "UsableInfo_TargetLimitGrade");
    boolean hasLimitItemLv = TradeModels.columnExists(conn, "ItemInfo", "UsableInfo_TargetLimitItemLevel");
    boolean hasLimitLv = TradeModels.columnExists(conn, "ItemInfo", "UsableInfo_LimitLevel");
    return "SELECT v.id,v.item_id,v.stack_count,v.equipped,COALESCE(i.EquipInfo_EquipPart,''),"
        + "COALESCE(i.Grade,'LOW'),CAST(COALESCE(NULLIF(i.ItemLevel,''),'1') AS INTEGER),"
        + "COALESCE(i.UsableInfo_UseEffect,''),"
        + (hasExpire ? "COALESCE(v.expire_time,'')," : "'',")
        + (hasTab ? "COALESCE(v.tab,0)," : "0,")
        + (hasItemTab ? "COALESCE(i.InventoryTab,'')," : "'',")
        + (hasParamsKey ? "COALESCE(i.UsableInfo_Params_key,'')," : "'',")
        + (hasParamsVal ? "COALESCE(i.UsableInfo_Params_value,'')," : "'',")
        + (hasStatKey ? "COALESCE(i.EquipInfo_Status_key,'')," : "'',")
        + (hasStatVal ? "COALESCE(i.EquipInfo_Status_value,'')," : "'',")
        + (hasIdentified ? "COALESCE(i.EquipInfo_Identified,'')," : "'',")
        + (hasOptionChoice ? "COALESCE(v.option_choice,'')," : "'',")
        + (hasLimitGrade ? "COALESCE(i.UsableInfo_TargetLimitGrade,'')," : "'',")
        + (hasLimitItemLv ? "COALESCE(i.UsableInfo_TargetLimitItemLevel,'')," : "'',")
        + (hasLimitLv ? "COALESCE(i.UsableInfo_LimitLevel,'') " : "'' ")
        + "FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id "
        + "WHERE v.id=? AND v.character_id=? AND (v.equipped!=0 OR v.slot_index>=0)";
  }

  static Integer readCharacterLevel(Connection conn, long characterId) throws SQLException {
    Integer level = queryCharacterLevelFrom(conn, "game_character", characterId);
    if (level != null) {
      return level;
    }
    return queryCharacterLevelFrom(conn, "characters", characterId);
  }

  private static Integer queryCharacterLevelFrom(
      Connection conn, String tableName, long characterId) throws SQLException {
    if (!TradeModels.columnExists(conn, tableName, "level")) {
      return null;
    }
    String sql = "SELECT level FROM " + tableName + " WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : null;
      }
    }
  }

  private static void validateItemState(
      Connection conn, long inventoryId, String expireTime, int tab, String inventoryTab)
      throws SQLException {
    if (expireTime != null && !expireTime.isBlank()) {
      LocalDateTime parsed;
      try {
        parsed = FeaturePackets.parseExpire(expireTime);
      } catch (DateTimeParseException ex) {
        throw new IllegalArgumentException("Invalid item expiration: " + inventoryId, ex);
      }
      if (parsed == null || !parsed.isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
        throw new IllegalArgumentException("Item has expired: " + inventoryId);
      }
    }
    if (tab < 0 || tab >= InventoryTabIndex.TAB_COUNT) {
      throw new IllegalArgumentException("Invalid inventory tab: " + tab);
    }
    String normTab = inventoryTab == null ? "" : inventoryTab.trim().toUpperCase(Locale.ROOT);
    if ("QUEST_TAB".equals(normTab) || "PENDING".equals(normTab)) {
      throw new IllegalArgumentException("Unsupported inventory tab: " + normTab);
    }
    if (!normTab.isEmpty() && TradeModels.tableExists(conn, "inventory_tab_map")) {
      verifyMappedTab(conn, normTab, tab);
    }
  }

  static void verifyMappedTab(Connection conn, String tabCode, int actualTab) throws SQLException {
    String sql = "SELECT tab_value FROM inventory_tab_map WHERE code=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tabCode);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getInt(1) != actualTab) {
          throw new IllegalArgumentException(
              "Inventory tab mismatch for " + tabCode + ": " + actualTab);
        }
      }
    }
  }

  static long resolveInventoryOwner(Connection conn, long inventoryId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT character_id FROM character_inventory WHERE id=?")) {
      ps.setLong(1, inventoryId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
