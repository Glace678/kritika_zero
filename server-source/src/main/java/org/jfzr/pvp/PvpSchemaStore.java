// 【职责】创建和升级对战表、房间列、赛季主键及锦标赛列。
// 【上下游】在对战服务开始读写前使用调用方的 SQLite 连接。
// 【不变量】表名、历史列与迁移顺序保留原样。
// 【修改指引】对新库和旧单列评分主键分别跑升级与赛季轮换。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public final class PvpSchemaStore {
  private PvpSchemaStore() {}

  static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS pvp_player_rating ("
        + "season_id INTEGER NOT NULL DEFAULT 1, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL DEFAULT '', "
        + "rating INTEGER NOT NULL DEFAULT 1500 CHECK (rating >= 0), "
        + "peak_rating INTEGER NOT NULL DEFAULT 1500 CHECK (peak_rating >= 0), "
        + "deviation REAL NOT NULL DEFAULT 350.0, "
        + "volatility REAL NOT NULL DEFAULT 0.06, wins INTEGER NOT NULL DEFAULT 0, "
        + "losses INTEGER NOT NULL DEFAULT 0, draws INTEGER NOT NULL DEFAULT 0, "
        + "streak INTEGER NOT NULL DEFAULT 0, max_streak INTEGER NOT NULL DEFAULT 0, "
        + "tier TEXT NOT NULL DEFAULT 'SILVER', "
        + "season_reward_claimed INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (season_id, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_match_queue ("
        + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL, mode TEXT NOT NULL, "
        + "rating INTEGER NOT NULL, status TEXT NOT NULL, queued_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS pvp_room ("
        + "room_serial INTEGER PRIMARY KEY AUTOINCREMENT, room_name TEXT NOT NULL, "
        + "host_id INTEGER NOT NULL, mode TEXT NOT NULL, battle_type TEXT NOT NULL, "
        + "map_id TEXT NOT NULL, max_players INTEGER NOT NULL, fight_end_score INTEGER NOT NULL, "
        + "is_ranked INTEGER NOT NULL, is_playing INTEGER NOT NULL, "
        + "red_score INTEGER NOT NULL DEFAULT 0, blue_score INTEGER NOT NULL DEFAULT 0, "
        + "state TEXT NOT NULL, updated_at INTEGER NOT NULL, "
        + "password TEXT NOT NULL DEFAULT '', is_secret INTEGER NOT NULL DEFAULT 0, "
        + "closed_slots_mask INTEGER NOT NULL DEFAULT 0, channel_id TEXT NOT NULL DEFAULT 'PVP_CH_1', "
        + "real_map_id TEXT NOT NULL DEFAULT '', rank_limit_low INTEGER NOT NULL DEFAULT 0, "
        + "rank_limit_high INTEGER NOT NULL DEFAULT 0, is_trial INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS pvp_room_member ("
        + "room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, team INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
        + "is_ready INTEGER NOT NULL DEFAULT 0, score INTEGER NOT NULL DEFAULT 0, "
        + "kills INTEGER NOT NULL DEFAULT 0, deaths INTEGER NOT NULL DEFAULT 0, "
        + "entry_order INTEGER NOT NULL DEFAULT 0, "
        + "list_type INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL DEFAULT 0, "
        + "PRIMARY KEY (room_serial, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_match_member_stats ("
        + "room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "kills INTEGER NOT NULL DEFAULT 0, deaths INTEGER NOT NULL DEFAULT 0, "
        + "assists INTEGER NOT NULL DEFAULT 0, max_streak INTEGER NOT NULL DEFAULT 0, "
        + "current_streak INTEGER NOT NULL DEFAULT 0, damage_dealt INTEGER NOT NULL DEFAULT 0, "
        + "round_wins INTEGER NOT NULL DEFAULT 0, last_death_ms INTEGER NOT NULL DEFAULT 0, "
        + "revive_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (room_serial, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_room_invite ("
        + "invite_id INTEGER PRIMARY KEY AUTOINCREMENT, room_serial INTEGER NOT NULL, "
        + "inviter_id INTEGER NOT NULL, inviter_name TEXT NOT NULL, "
        + "target_name TEXT NOT NULL, created_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS pvp_match_history ("
        + "match_id INTEGER PRIMARY KEY AUTOINCREMENT, room_serial INTEGER NOT NULL, "
        + "season_id INTEGER NOT NULL, mode TEXT NOT NULL, winner_id INTEGER NOT NULL, "
        + "loser_id INTEGER NOT NULL, is_draw INTEGER NOT NULL, "
        + "winner_rating_before INTEGER NOT NULL, winner_rating_after INTEGER NOT NULL, "
        + "loser_rating_before INTEGER NOT NULL, loser_rating_after INTEGER NOT NULL, "
        + "winner_score INTEGER NOT NULL, loser_score INTEGER NOT NULL, "
        + "mvp_id INTEGER NOT NULL, settled_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS pvp_tournament_entry ("
        + "season_id INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
        + "state TEXT NOT NULL, prelim_wins INTEGER NOT NULL DEFAULT 0, "
        + "prelim_losses INTEGER NOT NULL DEFAULT 0, reward_claimed INTEGER NOT NULL DEFAULT 0, "
        + "finals_round INTEGER NOT NULL DEFAULT 0, finals_rank INTEGER NOT NULL DEFAULT 0, "
        + "room_serial INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (season_id, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_tournament_schedule ("
        + "season_id INTEGER PRIMARY KEY, phase TEXT NOT NULL DEFAULT 'REGISTRATION', "
        + "reg_start_at INTEGER NOT NULL DEFAULT 0, reg_end_at INTEGER NOT NULL DEFAULT 0, "
        + "prelim_start_at INTEGER NOT NULL DEFAULT 0, prelim_end_at INTEGER NOT NULL DEFAULT 0, "
        + "finals_start_at INTEGER NOT NULL DEFAULT 0, finals_end_at INTEGER NOT NULL DEFAULT 0, "
        + "qualify_win_threshold INTEGER NOT NULL DEFAULT 2, current_round INTEGER NOT NULL DEFAULT 0, "
        + "winner_character_id INTEGER NOT NULL DEFAULT 0, winner_player_name TEXT NOT NULL DEFAULT '', "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS pvp_tournament_match ("
        + "match_id INTEGER PRIMARY KEY AUTOINCREMENT, season_id INTEGER NOT NULL, "
        + "round_number INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
        + "red_character_id INTEGER NOT NULL, red_player_name TEXT NOT NULL DEFAULT '', "
        + "blue_character_id INTEGER NOT NULL, blue_player_name TEXT NOT NULL DEFAULT '', "
        + "winner_character_id INTEGER NOT NULL DEFAULT 0, winner_player_name TEXT NOT NULL DEFAULT '', "
        + "red_wins INTEGER NOT NULL DEFAULT 0, blue_wins INTEGER NOT NULL DEFAULT 0, "
        + "room_serial INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'SCHEDULED', "
        + "started_at INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
        + "UNIQUE (season_id, round_number, slot_index))",
    "CREATE TABLE IF NOT EXISTS pvp_guild_siege_entry ("
        + "zone_index INTEGER NOT NULL, guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, state TEXT NOT NULL, "
        + "room_serial INTEGER NOT NULL DEFAULT 0, is_watch INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (zone_index, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_guild_siege_result ("
        + "zone_index INTEGER NOT NULL, guild_id INTEGER NOT NULL, "
        + "score INTEGER NOT NULL DEFAULT 0, is_winner INTEGER NOT NULL DEFAULT 0, "
        + "state TEXT NOT NULL DEFAULT 'ACTIVE', step INTEGER NOT NULL DEFAULT 1, "
        + "step_started_at INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (zone_index, guild_id))",
    "CREATE TABLE IF NOT EXISTS pvp_room_watcher ("
        + "room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, joined_at INTEGER NOT NULL, "
        + "PRIMARY KEY (room_serial, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_season_state ("
        + "season_id INTEGER PRIMARY KEY, is_ended INTEGER NOT NULL DEFAULT 0, "
        + "ended_at INTEGER NOT NULL DEFAULT 0, is_active INTEGER NOT NULL DEFAULT 0, "
        + "started_at INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS pvp_daily_reward_progress ("
        + "day_key TEXT NOT NULL, character_id INTEGER NOT NULL, "
        + "matches_played INTEGER NOT NULL DEFAULT 0, wins INTEGER NOT NULL DEFAULT 0, "
        + "participation_claimed INTEGER NOT NULL DEFAULT 0, "
        + "first_win_claimed INTEGER NOT NULL DEFAULT 0, "
        + "reward_gold INTEGER NOT NULL DEFAULT 0, reward_points INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (day_key, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_room_round_state ("
        + "room_serial INTEGER PRIMARY KEY, round_number INTEGER NOT NULL DEFAULT 1, "
        + "stage_hash INTEGER NOT NULL DEFAULT 0, started_at_sec INTEGER NOT NULL DEFAULT 0, "
        + "countdown_completed INTEGER NOT NULL DEFAULT 0, combat_started_at INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS pvp_room_countdown ("
        + "room_serial INTEGER NOT NULL, round_number INTEGER NOT NULL, "
        + "character_id INTEGER NOT NULL, completed_at INTEGER NOT NULL, "
        + "PRIMARY KEY (room_serial, round_number, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_player_channel ("
        + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL DEFAULT '', "
        + "channel_id TEXT NOT NULL DEFAULT 'PVP_CH_1', channel_number INTEGER NOT NULL DEFAULT 1, "
        + "prev_channel_id TEXT NOT NULL DEFAULT 'PVP_CH_1', updated_at INTEGER NOT NULL)"
  };

  private static final String[][] ROOM_MIGRATIONS = {
    {"password", "TEXT NOT NULL DEFAULT ''"},
    {"is_secret", "INTEGER NOT NULL DEFAULT 0"},
    {"closed_slots_mask", "INTEGER NOT NULL DEFAULT 0"},
    {"channel_id", "TEXT NOT NULL DEFAULT 'PVP_CH_1'"},
    {"real_map_id", "TEXT NOT NULL DEFAULT ''"},
    {"rank_limit_low", "INTEGER NOT NULL DEFAULT 0"},
    {"rank_limit_high", "INTEGER NOT NULL DEFAULT 0"},
    {"is_trial", "INTEGER NOT NULL DEFAULT 0"}
  };

  private static final String[][] MEMBER_MIGRATIONS = {
    {"list_type", "INTEGER NOT NULL DEFAULT 0"},
    {"joined_at", "INTEGER NOT NULL DEFAULT 0"}
  };

  static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
    migratePlayerRatingPrimaryKeyIfNeeded(conn);
    ensureSeasonStateColumnsAndDefault(conn);
    ensureLegacyColumns(conn);
    ensureTournamentColumns(conn);
    migrateRoomSchema(conn);
  }

  public static long ensureCurrent(Connection connection, long committed) throws SQLException {
    long version = org.jfzr.data.DatabaseSchema.version(connection);
    if (version != committed) {
      ensureSchema(connection);
      return org.jfzr.data.DatabaseSchema.version(connection);
    }
    // Active-season selection is persisted data, not schema. Restore it even when the cookie is unchanged.
    ensureActiveSeason(connection);
    return version;
  }

  private static void migratePlayerRatingPrimaryKeyIfNeeded(Connection conn) throws SQLException {
    int pkCount = 0;
    boolean hasSeasonPk = false;
    boolean hasCharPk = false;
    boolean hasPeakRating = false;
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(pvp_player_rating)")) {
      while (rs.next()) {
        String col = rs.getString("name");
        int pk = rs.getInt("pk");
        if (pk > 0) {
          pkCount++;
          if ("season_id".equalsIgnoreCase(col)) {
            hasSeasonPk = true;
          } else if ("character_id".equalsIgnoreCase(col)) {
            hasCharPk = true;
          }
        }
        if ("peak_rating".equalsIgnoreCase(col)) {
          hasPeakRating = true;
        }
      }
    }
    if (pkCount == 2 && hasSeasonPk && hasCharPk) {
      if (!hasPeakRating) {
        try (Statement stmt = conn.createStatement()) {
          stmt.execute("ALTER TABLE pvp_player_rating ADD COLUMN peak_rating INTEGER NOT NULL DEFAULT 1500");
          stmt.execute("UPDATE pvp_player_rating SET peak_rating=MAX(0, rating)");
        }
      }
      return;
    }
    runCompositePkMigration(conn, hasPeakRating);
  }

  private static void runCompositePkMigration(Connection conn, boolean hasPeakRating)
      throws SQLException {
    String peakExpr = hasPeakRating ? "MAX(0, MAX(rating, peak_rating))" : "MAX(0, rating)";
    try (Statement stmt = conn.createStatement()) {
      stmt.execute("SAVEPOINT pvp_rating_pk_migrate");
      try {
        stmt.execute("DROP TABLE IF EXISTS pvp_player_rating_v2");
        stmt.execute("CREATE TABLE pvp_player_rating_v2 ("
            + "season_id INTEGER NOT NULL DEFAULT 1, character_id INTEGER NOT NULL, "
            + "player_name TEXT NOT NULL DEFAULT '', "
            + "rating INTEGER NOT NULL DEFAULT 1500 CHECK (rating >= 0), "
            + "peak_rating INTEGER NOT NULL DEFAULT 1500 CHECK (peak_rating >= 0), "
            + "deviation REAL NOT NULL DEFAULT 350.0, "
            + "volatility REAL NOT NULL DEFAULT 0.06, wins INTEGER NOT NULL DEFAULT 0, "
            + "losses INTEGER NOT NULL DEFAULT 0, draws INTEGER NOT NULL DEFAULT 0, "
            + "streak INTEGER NOT NULL DEFAULT 0, max_streak INTEGER NOT NULL DEFAULT 0, "
            + "tier TEXT NOT NULL DEFAULT 'SILVER', "
            + "season_reward_claimed INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY (season_id, character_id))");
        stmt.execute("INSERT INTO pvp_player_rating_v2("
            + "season_id,character_id,player_name,rating,peak_rating,deviation,volatility,"
            + "wins,losses,draws,streak,max_streak,tier,season_reward_claimed,updated_at) "
            + "SELECT CASE WHEN season_id IS NULL OR season_id <= 0 THEN 1 ELSE season_id END, "
            + "character_id, player_name, MAX(0, rating), " + peakExpr + ", deviation, volatility, "
            + "wins, losses, draws, streak, max_streak, tier, season_reward_claimed, updated_at "
            + "FROM pvp_player_rating");
        stmt.execute("DROP TABLE pvp_player_rating");
        stmt.execute("ALTER TABLE pvp_player_rating_v2 RENAME TO pvp_player_rating");
        stmt.execute("RELEASE SAVEPOINT pvp_rating_pk_migrate");
      } catch (SQLException ex) {
        stmt.execute("ROLLBACK TO SAVEPOINT pvp_rating_pk_migrate");
        stmt.execute("RELEASE SAVEPOINT pvp_rating_pk_migrate");
        throw ex;
      }
    }
  }

  private static void ensureSeasonStateColumnsAndDefault(Connection conn) throws SQLException {
    boolean hasActive = hasColumn(conn, "pvp_season_state", "is_active");
    boolean hasStarted = hasColumn(conn, "pvp_season_state", "started_at");
    try (Statement stmt = conn.createStatement()) {
      if (!hasActive) {
        stmt.execute("ALTER TABLE pvp_season_state ADD COLUMN is_active INTEGER NOT NULL DEFAULT 0");
      }
      if (!hasStarted) {
        stmt.execute("ALTER TABLE pvp_season_state ADD COLUMN started_at INTEGER NOT NULL DEFAULT 0");
      }
    }
    ensureActiveSeason(conn);
  }

  private static void ensureActiveSeason(Connection conn) throws SQLException {
    if (querySingleInt(conn, "SELECT COUNT(*) FROM pvp_season_state WHERE is_active=1") > 0) {
      return;
    }
    int openMax = querySingleInt(conn, "SELECT COALESCE(MAX(season_id), 0) FROM pvp_season_state WHERE is_ended=0");
    if (openMax > 0) {
      markSeasonActive(conn, openMax);
      return;
    }
    int anyMax = querySingleInt(conn, "SELECT COALESCE(MAX(season_id), 0) FROM pvp_season_state");
    if (anyMax > 0) {
      markSeasonActive(conn, anyMax);
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT OR IGNORE INTO pvp_season_state(season_id,is_ended,ended_at,is_active,started_at) "
            + "VALUES(?,0,0,1,?)")) {
      ps.setInt(1, PvpMatchService.DEFAULT_SEASON_ID);
      ps.setLong(2, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static void markSeasonActive(Connection conn, int seasonId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_season_state SET is_active=1 WHERE season_id=?")) {
      ps.setInt(1, seasonId);
      ps.executeUpdate();
    }
  }

  static boolean hasColumn(Connection conn, String tableName, String columnName) throws SQLException {
    if (!PvpMatchService.hasTable(conn, tableName)) {
      return false;
    }
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static int querySingleInt(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  static void migrateRoomSchema(Connection conn) throws SQLException {
    addMissingColumns(conn, "pvp_room", ROOM_MIGRATIONS);
    addMissingColumns(conn, "pvp_room_member", MEMBER_MIGRATIONS);
  }

  private static void addMissingColumns(
      Connection conn, String table, String[][] columns) throws SQLException {
    Set<String> existing = existingColumns(conn, table);
    try (Statement stmt = conn.createStatement()) {
      for (String[] col : columns) {
        if (!existing.contains(col[0])) {
          stmt.execute("ALTER TABLE " + table + " ADD COLUMN " + col[0] + " " + col[1]);
        }
      }
    }
  }

  static Set<String> existingColumns(Connection conn, String table) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  static void ensureLegacyColumns(Connection conn) throws SQLException {
    ensureColumn(conn, "pvp_room_member", "entry_order", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(conn, "pvp_guild_siege_entry", "room_serial", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(conn, "pvp_guild_siege_entry", "is_watch", "INTEGER NOT NULL DEFAULT 0");
  }

  private static void ensureColumn(Connection conn, String table, String column, String definition)
      throws SQLException {
    if (!hasColumn(conn, table, column)) {
      try (Statement stmt = conn.createStatement()) {
        stmt.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
      }
    }
  }
  static void ensureTournamentColumns(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_entry")) {
      return;
    }
    ensureColumn(conn, "pvp_tournament_entry", "finals_round", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(conn, "pvp_tournament_entry", "finals_rank", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(conn, "pvp_tournament_entry", "room_serial", "INTEGER NOT NULL DEFAULT 0");
  }
}
