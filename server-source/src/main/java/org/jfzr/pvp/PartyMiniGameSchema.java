// 【模块职责】为组队小游戏准备现行表，按既有顺序补齐旧存档缺列。
// 【上游入口与下游输出】新库、重开旧库和对局事务共用 ensure，调用方保留连接与提交边界。
// 【线程模型与不变量】同一张表只读取一次字段目录。没有缺列时绝不执行 ALTER。
// 【安全修改指南（供人类与轻量 AI 阅读）】逐列比较新库、旧库、部分升级和再次打开后的 SQLite 结构与行值。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.TreeSet;

final class PartyMiniGameSchema {
  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS minigame_match (match_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "party_id TEXT NOT NULL,mode_type INTEGER NOT NULL,board_index INTEGER NOT NULL,"
        + "state TEXT NOT NULL,host_id INTEGER NOT NULL DEFAULT 0,"
        + "current_turn INTEGER NOT NULL DEFAULT 0,"
        + "max_rounds INTEGER NOT NULL DEFAULT 10,active_actor_id INTEGER NOT NULL DEFAULT 0,"
        + "created_at INTEGER NOT NULL DEFAULT 0,turn_started_at INTEGER NOT NULL DEFAULT 0,"
        + "started_at INTEGER NOT NULL DEFAULT 0,time_limit_sec INTEGER NOT NULL DEFAULT 180,"
        + "ended_at INTEGER NOT NULL DEFAULT 0,reward_granted INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS minigame_player (match_id INTEGER NOT NULL,"
        + "character_id INTEGER NOT NULL,player_name TEXT NOT NULL,"
        + "is_ready INTEGER NOT NULL DEFAULT 0,board_position INTEGER NOT NULL DEFAULT 0,"
        + "score INTEGER NOT NULL DEFAULT 0,laps_completed INTEGER NOT NULL DEFAULT 0,"
        + "lap_time_ms INTEGER NOT NULL DEFAULT 0,"
        + "time_over_count INTEGER NOT NULL DEFAULT 0,rank_order INTEGER NOT NULL DEFAULT 0,"
        + "reward_gold INTEGER NOT NULL DEFAULT 0,reward_claimed INTEGER NOT NULL DEFAULT 0,"
        + "pending_tile_stones INTEGER NOT NULL DEFAULT 0,"
        + "granted_tile_stones INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,PRIMARY KEY (match_id,character_id))",
    "CREATE TABLE IF NOT EXISTS minigame_round_log (log_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "match_id INTEGER NOT NULL,round_number INTEGER NOT NULL,character_id INTEGER NOT NULL,"
        + "dice_roll INTEGER NOT NULL,prev_position INTEGER NOT NULL,new_position INTEGER NOT NULL,"
        + "delta_score INTEGER NOT NULL,is_auto_timeout INTEGER NOT NULL DEFAULT 0,"
        + "created_at INTEGER NOT NULL)"
  };

  private PartyMiniGameSchema() {}

  static void ensure(Connection conn) throws SQLException {
    try (var statement = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        statement.execute(ddl);
      }
      ensureColumns(statement, "minigame_match", "host_id", "created_at", "turn_started_at");
      ensureColumns(statement, "minigame_player", "laps_completed", "pending_tile_stones", "granted_tile_stones");
      ensureColumns(statement, "minigame_round_log", "is_auto_timeout");
    }
  }

  private static void ensureColumns(Statement statement, String table, String... required)
      throws SQLException {
    var present = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
    try (var columns = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (columns.next()) {
        present.add(columns.getString("name"));
      }
    }
    for (String column : required) {
      if (!present.contains(column)) {
        statement.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " INTEGER NOT NULL DEFAULT 0");
      }
    }
  }
}
