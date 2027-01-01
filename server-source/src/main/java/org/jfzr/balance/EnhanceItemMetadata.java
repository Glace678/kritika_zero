// 【职责】读取强化材料的目录元数据；每次调用只查询一次当前事务中的 ItemInfo 布局。
// 【上下游】强化石、保护材料与符文共用同一套真实列映射；缺表仍走原基础规则。
// 【不变量】有表却缺行不等于缺表；优先行号与物品 ID 复核，SQL 故障原样上报。
// 【修改指南】同测完整静态库、精简列、无表、只有视图及事务内 DDL 回滚。
package org.jfzr.balance;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

final class EnhanceItemMetadata {
  private EnhanceItemMetadata() {}

  record ItemMeta(
      String tab, String equipPart, String effect, Map<String, String> params, String levelRange) {}

  record Layout(String columns, boolean hasId) {
    ItemMeta read(Connection conn, long row, String itemId) throws SQLException {
      if (row > 0) {
        return queryItemMetaByRow(conn, columns, row, itemId, hasId);
      }
      return hasId ? queryItemMetaById(conn, columns, itemId) : null;
    }
  }

  static Layout layout(Connection conn) throws SQLException {
    if (conn == null) {
      return null;
    }
    String sql = "SELECT p.name FROM sqlite_master t JOIN pragma_table_info(t.name) p"
        + " WHERE t.type='table' AND t.name='ItemInfo'";
    Set<String> present = new HashSet<>();
    try (var ps = conn.prepareStatement(sql); var rs = ps.executeQuery()) {
      while (rs.next()) {
        present.add(rs.getString(1));
      }
    }
    if (present.isEmpty()) {
      return null;
    }
    String columns = String.join(",", column(present, "InventoryTab"), column(present, "EquipInfo_EquipPart"),
        column(present, "UsableInfo_UseEffect"), column(present, "UsableInfo_Params_key"),
        column(present, "UsableInfo_Params_value"), column(present, "UsableInfo_TargetLimitItemLevel"));
    return new Layout(columns, present.contains("Id"));
  }

  private static String column(Set<String> present, String name) {
    return present.contains(name) ? "COALESCE(" + name + ",'')" : "''";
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
