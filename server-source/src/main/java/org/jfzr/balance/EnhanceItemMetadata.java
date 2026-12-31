// 只读物品表：优先精确行，只有调用方允许时才按物品 ID 取首行。缺表不编造物品数据。
package org.jfzr.balance;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.jfzr.economy.TradeModels;

final class EnhanceItemMetadata {
  private EnhanceItemMetadata() {}

  record ItemMeta(
      String tab, String equipPart, String effect, Map<String, String> params, String levelRange) {}

  static boolean hasItemInfoTable(Connection conn) throws SQLException {
    return conn != null && TradeModels.tableExists(conn, "ItemInfo");
  }

  static ItemMeta readExisting(Connection conn, long row, String itemId) throws SQLException {
    boolean hasId = TradeModels.columnExists(conn, "ItemInfo", "Id");
    String columns = buildMetaColumns(conn);
    if (row > 0) {
      return queryItemMetaByRow(conn, columns, row, itemId, hasId);
    }
    return hasId ? queryItemMetaById(conn, columns, itemId) : null;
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
}
