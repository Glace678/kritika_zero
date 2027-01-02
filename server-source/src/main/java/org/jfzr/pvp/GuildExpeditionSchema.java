// 【职责】管理远征、攻城和公会首领的建表与旧存档周字段升级。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】在既有事务内访问 SQLite，所有原 DDL 和执行顺序保持不变。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

final class GuildExpeditionSchema {
  private GuildExpeditionSchema() {}

  private static final String[] GUILD_BOSS_SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS guild_boss_spawn ("
        + "guild_id INTEGER PRIMARY KEY, stage_level INTEGER NOT NULL DEFAULT 1, "
        + "boss_id TEXT NOT NULL DEFAULT '', boss_max_hp INTEGER NOT NULL DEFAULT 0, "
        + "boss_remaining_hp INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'IDLE', "
        + "playing_character_id INTEGER NOT NULL DEFAULT 0, "
        + "playing_player_id TEXT NOT NULL DEFAULT '', "
        + "lock_expires_at INTEGER NOT NULL DEFAULT 0, spawned_at INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS guild_boss_member_progress ("
        + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "boss_point INTEGER NOT NULL DEFAULT 0, rewarded_level INTEGER NOT NULL DEFAULT 0, "
        + "highest_cleared_stage_level INTEGER NOT NULL DEFAULT 0, "
        + "last_reward_reacquisitionable INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (guild_id, character_id))",
    "CREATE TABLE IF NOT EXISTS guild_boss_character_weekly_reward ("
        + "character_id INTEGER NOT NULL, week_key TEXT NOT NULL, "
        + "max_rewarded_level INTEGER NOT NULL DEFAULT 0, "
        + "last_guild_id INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (character_id, week_key))"
  };

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS guild_expedition_run ("
        + "run_id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id INTEGER NOT NULL, "
        + "guild_name TEXT NOT NULL, stage_hash INTEGER NOT NULL, "
        + "week_key TEXT NOT NULL DEFAULT '', "
        + "boss_max_hp INTEGER NOT NULL, boss_remaining_hp INTEGER NOT NULL, "
        + "state TEXT NOT NULL, clear_time_sec INTEGER NOT NULL DEFAULT 0, "
        + "diamond_pool INTEGER NOT NULL DEFAULT 0, settled INTEGER NOT NULL DEFAULT 0, "
        + "started_at INTEGER NOT NULL, completed_at INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS guild_expedition_contrib ("
        + "run_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, damage_dealt INTEGER NOT NULL DEFAULT 0, "
        + "clear_points INTEGER NOT NULL DEFAULT 0, diamonds_awarded INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (run_id, character_id))",
    "CREATE TABLE IF NOT EXISTS guild_expedition_wallet ("
        + "character_id INTEGER PRIMARY KEY, diamonds INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_expedition_claim_lock ("
        + "character_id INTEGER NOT NULL, stage_hash INTEGER NOT NULL, "
        + "week_key TEXT NOT NULL, run_id INTEGER NOT NULL, "
        + "guild_id INTEGER NOT NULL, claimed_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, stage_hash, week_key))",
    "CREATE UNIQUE INDEX IF NOT EXISTS ux_guild_expedition_active_stage "
        + "ON guild_expedition_run(guild_id, stage_hash) WHERE settled = 0",
    "CREATE TABLE IF NOT EXISTS guild_treasury_dia ("
        + "guild_id INTEGER PRIMARY KEY, balance INTEGER NOT NULL DEFAULT 0 CHECK(balance >= 0), "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_dia_distribution ("
        + "dist_id INTEGER PRIMARY KEY AUTOINCREMENT, request_key TEXT NOT NULL UNIQUE, "
        + "guild_id INTEGER NOT NULL, actor_character_id INTEGER NOT NULL, "
        + "target_character_id INTEGER NOT NULL, amount INTEGER NOT NULL CHECK(amount > 0), "
        + "created_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_management_authority ("
        + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, "
        + "granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY(guild_id, authority_key))",
    "CREATE TABLE IF NOT EXISTS guild_siege_zone ("
        + "zone_id INTEGER PRIMARY KEY, owner_guild_id INTEGER NOT NULL, "
        + "occupied_at INTEGER NOT NULL, state TEXT NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_siege_bid ("
        + "cycle_key TEXT NOT NULL, zone_id INTEGER NOT NULL, "
        + "guild_id INTEGER NOT NULL, bid_point INTEGER NOT NULL, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (cycle_key, zone_id, guild_id))",
    "CREATE TABLE IF NOT EXISTS guild_siege_stats ("
        + "guild_id INTEGER PRIMARY KEY, point INTEGER NOT NULL DEFAULT 0, "
        + "attack_win_count INTEGER NOT NULL DEFAULT 0, "
        + "defence_win_count INTEGER NOT NULL DEFAULT 0, "
        + "weekly_donate_war_point INTEGER NOT NULL DEFAULT 0, "
        + "weekly_donate_war_point_time INTEGER NOT NULL DEFAULT 0, "
        + "weekly_donate_week_key TEXT NOT NULL DEFAULT '')",
    "CREATE TABLE IF NOT EXISTS guild_siege_member_progress ("
        + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "siege_coin INTEGER NOT NULL DEFAULT 0, "
        + "total_siege_point INTEGER NOT NULL DEFAULT 0, "
        + "weekly_siege_point INTEGER NOT NULL DEFAULT 0, "
        + "weekly_donate_coin INTEGER NOT NULL DEFAULT 0, "
        + "weekly_cycle_key TEXT NOT NULL DEFAULT '', "
        + "weekly_week_key TEXT NOT NULL DEFAULT '', "
        + "attended_zones TEXT NOT NULL DEFAULT '', PRIMARY KEY (guild_id, character_id))",
    "CREATE TABLE IF NOT EXISTS guild_siege_ban_skill ("
        + "guild_id INTEGER NOT NULL, cycle_key TEXT NOT NULL, "
        + "skill_list TEXT NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (guild_id, cycle_key))",
    "CREATE TABLE IF NOT EXISTS guild_siege_reward_claim ("
        + "character_id INTEGER NOT NULL, cycle_key TEXT NOT NULL, "
        + "zone_id INTEGER NOT NULL, guild_id INTEGER NOT NULL, "
        + "claimed_at INTEGER NOT NULL, PRIMARY KEY (character_id, cycle_key, zone_id))",
    "CREATE TABLE IF NOT EXISTS guild_settlement_idempotency ("
        + "settlement_id TEXT PRIMARY KEY, settlement_type TEXT NOT NULL, "
        + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL DEFAULT 0, "
        + "result_json TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL)"
  };

  static void ensureGuildBossSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : GUILD_BOSS_SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
  }

  static void ensureSchema(Connection conn) throws SQLException {
    try (var statement = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        statement.execute(ddl);
      }
      // Deployed schemas can contain any subset; an existing member cycle says nothing about guild weeks.
      String missingWeeks = """
          WITH required(tbl,col) AS (VALUES
            ('guild_expedition_run','week_key'),
            ('guild_siege_stats','weekly_donate_week_key'),
            ('guild_siege_member_progress','weekly_cycle_key'),
            ('guild_siege_member_progress','weekly_week_key'))
          SELECT tbl,col FROM required WHERE NOT EXISTS (
            SELECT 1 FROM pragma_table_info(tbl) WHERE name = col COLLATE NOCASE)
          """;
      List<String> upgrades = new ArrayList<>();
      try (var rows = statement.executeQuery(missingWeeks)) {
        while (rows.next()) {
          upgrades.add("ALTER TABLE " + rows.getString(1) + " ADD COLUMN " + rows.getString(2)
              + " TEXT NOT NULL DEFAULT ''");
        }
      }
      for (String ddl : upgrades) {
        statement.executeUpdate(ddl);
      }
    }
  }
}
