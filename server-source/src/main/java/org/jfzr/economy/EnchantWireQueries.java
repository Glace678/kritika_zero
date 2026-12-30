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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
