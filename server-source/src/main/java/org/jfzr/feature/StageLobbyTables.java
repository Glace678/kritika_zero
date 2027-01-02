// 【模块职责】维护舞台大厅相关的表结构与字段查询。
// 【上游入口与下游输出】由 StageLobbyStateStore 与现役玩法调用，保留原有协议字段。
// 【线程模型与不变量】只读探测与首次建表分开；不缓存可能过期的列名。
// 【安全修改指南】用原舞台玩法回归与真实 SQLite 的回滚、重开结果验证。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

final class StageLobbyTables {
  private StageLobbyTables() {}

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS g12_watchable_stage_room ("
        + "room_number INTEGER PRIMARY KEY, "
        + "host_character_id INTEGER NOT NULL, "
        + "stage_hash INTEGER NOT NULL, "
        + "sector_id TEXT NOT NULL, "
        + "difficulty INTEGER NOT NULL, "
        + "route_index INTEGER NOT NULL DEFAULT 0, "
        + "is_pvp INTEGER NOT NULL DEFAULT 0, "
        + "classes_csv TEXT NOT NULL DEFAULT '', "
        + "state TEXT NOT NULL DEFAULT 'ACTIVE', "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS g12_dice_roll_log ("
        + "character_id INTEGER NOT NULL, "
        + "round_id INTEGER NOT NULL, "
        + "roll_value INTEGER NOT NULL, "
        + "rolled_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, round_id))",
    "CREATE TABLE IF NOT EXISTS g12_stage_intrusion_run ("
        + "character_id INTEGER NOT NULL, "
        + "run_key TEXT NOT NULL, "
        + "stage_id TEXT NOT NULL, "
        + "npc_id TEXT NOT NULL, "
        + "drop_id TEXT NOT NULL DEFAULT '', "
        + "triggered_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, run_key))",
    "CREATE TABLE IF NOT EXISTS g12_stage_transform_state ("
        + "character_id INTEGER NOT NULL, "
        + "run_key TEXT NOT NULL, "
        + "stage_id TEXT NOT NULL, "
        + "target_serial INTEGER NOT NULL, "
        + "npc_id TEXT NOT NULL, "
        + "source_table TEXT NOT NULL DEFAULT '', "
        + "base_npc_id TEXT NOT NULL DEFAULT '', "
        + "npc_rank TEXT NOT NULL DEFAULT '', "
        + "npc_level INTEGER NOT NULL DEFAULT 0, "
        + "move_position INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, run_key))"
  };
  static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
      if (!StageWatchRooms.hasWatchableClassesColumn(conn)) {
        stmt.execute("ALTER TABLE g12_watchable_stage_room ADD COLUMN classes_csv TEXT NOT NULL DEFAULT ''");
      }
    }
  }
  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean hasTableColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }
  static Set<String> tableColumns(Connection conn, String tableName) throws SQLException {
    Set<String> cols = new LinkedHashSet<>();
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        String name = rs.getString(2);
        if (name != null && !name.isBlank()) {
          cols.add(name.toLowerCase(Locale.ROOT));
        }
      }
    }
    return cols;
  }
}
