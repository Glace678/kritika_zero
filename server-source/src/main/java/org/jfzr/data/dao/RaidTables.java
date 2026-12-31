// 【模块职责】创建团队副本 SQLite 表，并补齐旧成员表的五列。
// 【上游与下游】P12WaveStateDao 在原写事务中检查；延迟分支只在原有条件满足时安装。
// 【线程与不变量】普通只读查询不建表；版本只能由成功提交的写事务对外公布。
// 【修改指南】改表时用新库、旧列、回滚、批写和外部正常迁移分别复测。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class RaidTables {
  private RaidTables() {}

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS raid_instance ("
        + "raid_serial INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, "
        + "region_id TEXT NOT NULL, leader_id INTEGER NOT NULL, leader_account_id INTEGER NOT NULL, "
        + "state TEXT NOT NULL, current_phase INTEGER NOT NULL DEFAULT 0, "
        + "max_phases INTEGER NOT NULL DEFAULT 3, is_recruit INTEGER NOT NULL DEFAULT 1, "
        + "progress_point INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS raid_member ("
        + "raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "account_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
        + "class_type INTEGER NOT NULL, level INTEGER NOT NULL, "
        + "party_index INTEGER NOT NULL DEFAULT 0, is_ready INTEGER NOT NULL DEFAULT 0, "
        + "in_waiting_village INTEGER NOT NULL DEFAULT 0, member_state INTEGER NOT NULL DEFAULT 1, "
        + "damage_dealt INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL, "
        + "is_leader INTEGER NOT NULL DEFAULT 0, is_delayed INTEGER NOT NULL DEFAULT 0, "
        + "logout_time_ms INTEGER NOT NULL DEFAULT 0, village_dps INTEGER NOT NULL DEFAULT 0, "
        + "over_power INTEGER NOT NULL DEFAULT 0, "
        + "PRIMARY KEY (raid_serial, character_id))",
    "CREATE TABLE IF NOT EXISTS raid_join_requester ("
        + "raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "account_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
        + "region_id TEXT NOT NULL, level INTEGER NOT NULL, class_type INTEGER NOT NULL, "
        + "requested_at INTEGER NOT NULL, PRIMARY KEY (raid_serial, character_id))",
    "CREATE TABLE IF NOT EXISTS raid_join_invite ("
        + "raid_serial INTEGER NOT NULL, target_character_id INTEGER NOT NULL, "
        + "inviter_id INTEGER NOT NULL, inviter_account_id INTEGER NOT NULL, "
        + "inviter_name TEXT NOT NULL, region_id TEXT NOT NULL, "
        + "status TEXT NOT NULL DEFAULT 'PENDING', created_at INTEGER NOT NULL, "
        + "expires_at INTEGER NOT NULL, PRIMARY KEY (raid_serial, target_character_id))",
    "CREATE TABLE IF NOT EXISTS raid_kick_vote ("
        + "raid_serial INTEGER PRIMARY KEY, initiator_id INTEGER NOT NULL, "
        + "target_id INTEGER NOT NULL, yes_voters TEXT NOT NULL DEFAULT '', "
        + "no_voters TEXT NOT NULL DEFAULT '', started_at INTEGER NOT NULL, "
        + "expires_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS raid_stage_state ("
        + "raid_serial INTEGER NOT NULL, phase_number INTEGER NOT NULL, "
        + "stage_id TEXT NOT NULL DEFAULT '', stage_state INTEGER NOT NULL DEFAULT 0, "
        + "progress_point INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (raid_serial, phase_number))",
    "CREATE TABLE IF NOT EXISTS raid_weekly_lockout ("
        + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
        + "clear_count INTEGER NOT NULL DEFAULT 0, last_raid_serial INTEGER NOT NULL DEFAULT 0, "
        + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))",
    "CREATE TABLE IF NOT EXISTS raid_loot_log ("
        + "loot_id INTEGER PRIMARY KEY AUTOINCREMENT, raid_serial INTEGER NOT NULL, "
        + "region_id TEXT NOT NULL, week_key TEXT NOT NULL, character_id INTEGER NOT NULL, "
        + "gold_reward INTEGER NOT NULL, dia_reward INTEGER NOT NULL, item_id TEXT NOT NULL, "
        + "granted_at INTEGER NOT NULL, UNIQUE(raid_serial, character_id))",
    "CREATE TABLE IF NOT EXISTS raid_entry_rule ("
        + "region_id TEXT PRIMARY KEY, "
        + "min_level INTEGER NOT NULL DEFAULT 60, "
        + "min_overpower INTEGER NOT NULL DEFAULT 10000)"
  };

  static long ensureCurrent(Connection connection, long committedVersion) throws SQLException {
    long version = schemaVersion(connection);
    if (version == committedVersion) {
      return version;
    }
    install(connection);
    return schemaVersion(connection);
  }

  private static long schemaVersion(Connection connection) throws SQLException {
    try (Statement sql = connection.createStatement();
        ResultSet rows = sql.executeQuery("PRAGMA main.schema_version")) {
      if (!rows.next()) {
        throw new SQLException("SQLite did not return its schema version");
      }
      return rows.getLong(1);
    }
  }

  public static void install(Connection connection) throws SQLException {
    try (Statement sql = connection.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        sql.execute(ddl);
      }
      Set<String> names = new HashSet<>();
      try (ResultSet columns = sql.executeQuery("PRAGMA table_info(raid_member)")) {
        while (columns.next()) {
          names.add(columns.getString("name"));
        }
      }
      for (String name : List.of("is_leader", "is_delayed", "logout_time_ms", "village_dps", "over_power")) {
        if (!names.contains(name)) {
          sql.execute("ALTER TABLE raid_member ADD COLUMN " + name + " INTEGER NOT NULL DEFAULT 0");
        }
      }
    }
  }
}
