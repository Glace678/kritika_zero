// 【模块职责】提供统一三表（character_equipment、p3_worn、p8_imprinting_slot）占用判定的装备实例清理与替换守卫。
// 【上游入口与下游输出】供 EquipmentInstances.clearStaleEquipped 与 replacementInstance 单行委托调用，直接读写调用方传入的 SQLite 连接。
// 【线程模型与不变量】沿用调用方连接与事务边界，不自启事务；全程使用 NOT EXISTS 避免 NULL 行导致 NOT IN 失真，绝不清零已装刻印的 equipped=1。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后需构建 server.jar 并运行 org.jfzr.redteam.fuzz.L063_EquipmentSwapStatFuzzTest 验证三表保护、精简库与 NULL 脏行边界。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class L063_ImprintingSafeInstanceGuard {
  private static final String TABLE_P3_WORN = "p3_worn";
  private static final String TABLE_IMPRINTING_SLOT = "p8_imprinting_slot";
  private static final String COL_INSTANCE_ID = "instance_id";

  private L063_ImprintingSafeInstanceGuard() {}

  public static int clearStaleEquippedSafe(Connection conn, long characterId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    boolean hasP3Worn = hasTable(conn, TABLE_P3_WORN);
    boolean hasImprinting = hasImprintingInstanceBinding(conn);
    String selectSql = buildClearStaleSelectSql(hasP3Worn, hasImprinting);
    List<Long> staleIds = queryStaleInventoryIds(conn, selectSql, characterId);
    int cleared = 0;
    for (long instanceId : staleIds) {
      cleared += clearSingleStaleRow(conn, characterId, instanceId);
    }
    return cleared;
  }

  public static long findReplacementInstanceSafe(
      Connection conn, long owner, String item, String slot) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (item == null || item.isBlank() || slot == null) {
      return 0L;
    }
    boolean hasP3Worn = hasTable(conn, TABLE_P3_WORN);
    boolean hasImprinting = hasImprintingInstanceBinding(conn);
    String sql = buildReplacementSelectSql(hasP3Worn, hasImprinting);
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, item);
      stmt.setLong(3, owner);
      stmt.setString(4, slot);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static String buildClearStaleSelectSql(boolean hasP3Worn, boolean hasImprinting) {
    StringBuilder sql =
        new StringBuilder(
            "SELECT id FROM character_inventory"
                + " WHERE character_id=? AND equipped<>0"
                + " AND NOT EXISTS(SELECT 1 FROM character_equipment eq"
                + " WHERE eq.character_id=character_inventory.character_id"
                + " AND eq.instance_id=character_inventory.id)");
    if (hasP3Worn) {
      sql.append(
          " AND NOT EXISTS(SELECT 1 FROM p3_worn w"
              + " WHERE w.character_id=character_inventory.character_id"
              + " AND w.instance=character_inventory.id)");
    }
    if (hasImprinting) {
      sql.append(
          " AND NOT EXISTS(SELECT 1 FROM p8_imprinting_slot imp"
              + " WHERE imp.character_id=character_inventory.character_id"
              + " AND imp.instance_id=character_inventory.id)");
    }
    return sql.toString();
  }

  private static String buildReplacementSelectSql(boolean hasP3Worn, boolean hasImprinting) {
    StringBuilder sql =
        new StringBuilder(
            "SELECT i.id FROM character_inventory i"
                + " WHERE i.character_id=? AND i.item_id=?"
                + " AND NOT EXISTS(SELECT 1 FROM character_equipment eq"
                + " WHERE eq.instance_id=i.id AND NOT(eq.character_id=? AND eq.slot=?))");
    if (hasP3Worn) {
      sql.append(
          " AND NOT EXISTS(SELECT 1 FROM p3_worn w"
              + " WHERE w.character_id=i.character_id AND w.instance=i.id)");
    }
    if (hasImprinting) {
      sql.append(
          " AND NOT EXISTS(SELECT 1 FROM p8_imprinting_slot imp"
              + " WHERE imp.character_id=i.character_id AND imp.instance_id=i.id)");
    }
    sql.append(" ORDER BY i.equipped DESC, i.id LIMIT 1");
    return sql.toString();
  }

  private static List<Long> queryStaleInventoryIds(
      Connection conn, String sql, long characterId) throws SQLException {
    List<Long> staleIds = new ArrayList<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          staleIds.add(rows.getLong(1));
        }
      }
    }
    return staleIds;
  }

  private static int clearSingleStaleRow(Connection conn, long characterId, long instanceId)
      throws SQLException {
    try (PreparedStatement update =
        conn.prepareStatement(
            "UPDATE character_inventory SET equipped=0 WHERE id=? AND character_id=?")) {
      update.setLong(1, instanceId);
      update.setLong(2, characterId);
      return update.executeUpdate();
    }
  }

  private static boolean hasImprintingInstanceBinding(Connection conn) throws SQLException {
    return hasTable(conn, TABLE_IMPRINTING_SLOT)
        && hasColumn(conn, TABLE_IMPRINTING_SLOT, COL_INSTANCE_ID);
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement stmt =
        conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }
}
