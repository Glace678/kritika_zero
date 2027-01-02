// 【模块职责】封装 PvpMatchService 的 SQLite 读写与房间/评分持久化辅助操作。
// 【上游入口与下游输出】仅由 org.jfzr.pvp.PvpMatchService 调用，共享同一连接与事务边界。
// 【线程模型与不变量】所有方法均无状态且必须在调用方已开启的 SQLite 连接或事务内执行。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在此处吞掉 SQLException；改动表结构需同步 DDL。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.BitSet;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.pvp.arena.PracticeRating;
import org.jfzr.pvp.arena.PvpScoreBoardQueries;

final class PvpMatchStore {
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

  record RoomMeta(int hostId, String state, boolean ranked, String mapId, String mode, boolean trial) {}

  record ChannelSwitchState(String prevChannelId, String channelId, int channelNumber) {}

  record RoundState(int roundNumber, int stageHash, int startedAtSec, boolean countdownCompleted) {}

  record CountdownTally(int roundNumber, int completedCount, int activeCount, boolean allCompleted) {}

  record TournamentEntry(
      int seasonId, int characterId, String playerName, String state,
      int prelimWins, int prelimLosses, boolean rewardClaimed,
      int finalsRound, int finalsRank, int roomSerial, long updatedAt) {}

  record TournamentSchedule(
      int seasonId, String phase, long regStartAt, long regEndAt,
      long prelimStartAt, long prelimEndAt, long finalsStartAt, long finalsEndAt,
      int qualifyWinThreshold, int currentRound, int winnerCharacterId,
      String winnerPlayerName, long updatedAt) {}

  record TournamentMatch(
      long matchId, int seasonId, int roundNumber, int slotIndex,
      int redCharacterId, String redPlayerName, int blueCharacterId, String bluePlayerName,
      int winnerCharacterId, String winnerPlayerName, int redWins, int blueWins,
      int roomSerial, String state, long startedAt, long updatedAt) {}

  record RoomMemberRow(int characterId, String playerName, int team, int slotIndex, boolean ready) {}

  record RoomSnapshot(
      int roomSerial, String roomName, int hostId, String mode, String battleType,
      String mapId, int maxPlayers, int fightEndScore, boolean ranked, boolean playing,
      int redScore, int blueScore, String state, List<RoomMemberRow> members) {}

  record JoinOutcome(boolean joined, String resultCode, boolean watchPlayingRoom) {}

  record ListTypeOutcome(boolean ok, int listType, int team, int slotIndex) {}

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

  private PvpMatchStore() {}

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

  static int activeSeasonId(Connection conn) throws SQLException {
    return readActiveSeasonIdReadOnly(conn);
  }

  static int readActiveSeasonIdReadOnly(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_season_state")) {
      return PvpMatchService.DEFAULT_SEASON_ID;
    }
    boolean hasActive = hasColumn(conn, "pvp_season_state", "is_active");
    String sql = hasActive
        ? "SELECT COALESCE((SELECT season_id FROM pvp_season_state WHERE is_active=1 ORDER BY season_id DESC LIMIT 1), "
            + "(SELECT MAX(season_id) FROM pvp_season_state), ?)"
        : "SELECT COALESCE((SELECT MAX(season_id) FROM pvp_season_state), ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, PvpMatchService.DEFAULT_SEASON_ID);
      try (ResultSet rs = ps.executeQuery()) {
        int id = rs.next() ? rs.getInt(1) : PvpMatchService.DEFAULT_SEASON_ID;
        return id > 0 ? id : PvpMatchService.DEFAULT_SEASON_ID;
      }
    }
  }

  static PvpMatchService.SeasonRotationResult rotateSeason(Connection conn, long nowMs)
      throws SQLException {
    int prevSeason = activeSeasonId(conn);
    int nextSeason = prevSeason + 1;
    try (PreparedStatement closePrev = conn.prepareStatement(
        "INSERT INTO pvp_season_state(season_id,is_ended,ended_at,is_active,started_at) "
            + "VALUES(?,1,?,0,0) ON CONFLICT(season_id) DO UPDATE SET "
            + "is_ended=1, ended_at=CASE WHEN ended_at=0 THEN excluded.ended_at ELSE ended_at END, "
            + "is_active=0")) {
      closePrev.setInt(1, prevSeason);
      closePrev.setLong(2, nowMs);
      closePrev.executeUpdate();
    }
    try (PreparedStatement openNext = conn.prepareStatement(
        "INSERT INTO pvp_season_state(season_id,is_ended,ended_at,is_active,started_at) "
            + "VALUES(?,0,0,1,?) ON CONFLICT(season_id) DO UPDATE SET "
            + "is_ended=0, ended_at=0, is_active=1, started_at=excluded.started_at")) {
      openNext.setInt(1, nextSeason);
      openNext.setLong(2, nowMs);
      openNext.executeUpdate();
    }
    int carried = carryOverRatingsWithSoftReset(conn, prevSeason, nextSeason, nowMs);
    return new PvpMatchService.SeasonRotationResult(true, prevSeason, nextSeason, carried);
  }

  private static int carryOverRatingsWithSoftReset(
      Connection conn, int prevSeason, int nextSeason, long nowMs) throws SQLException {
    String selectSql = "SELECT character_id, player_name, rating, deviation "
        + "FROM pvp_player_rating WHERE season_id=? ORDER BY character_id ASC";
    String insertSql = "INSERT OR IGNORE INTO pvp_player_rating("
        + "season_id,character_id,player_name,rating,peak_rating,deviation,volatility,"
        + "wins,losses,draws,streak,max_streak,tier,season_reward_claimed,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,0,0,0,0,0,?,0,?)";
    int carried = 0;
    try (PreparedStatement sel = conn.prepareStatement(selectSql);
        PreparedStatement ins = conn.prepareStatement(insertSql)) {
      sel.setInt(1, prevSeason);
      try (ResultSet rs = sel.executeQuery()) {
        while (rs.next()) {
          int charId = rs.getInt(1);
          String name = rs.getString(2);
          int resetRating = PvpMatchService.softResetRating(rs.getInt(3));
          double resetDev = Math.min(350.0, Math.max(rs.getDouble(4), 250.0));
          ins.setInt(1, nextSeason);
          ins.setInt(2, charId);
          ins.setString(3, name == null ? "" : name);
          ins.setInt(4, resetRating);
          ins.setInt(5, resetRating);
          ins.setDouble(6, resetDev);
          ins.setDouble(7, PracticeRating.initial().volatility());
          ins.setString(8, PvpMatchService.tierForRating(resetRating));
          ins.setLong(9, nowMs);
          carried += ins.executeUpdate();
        }
      }
    }
    return carried;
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

  static int[] ensurePlayerRating(Connection conn, int characterId, String name, long now)
      throws SQLException {
    return ensurePlayerRating(conn, activeSeasonId(conn), characterId, name, now);
  }

  static int[] ensurePlayerRating(
      Connection conn, int seasonId, int characterId, String name, long now) throws SQLException {
    String safeName = name == null ? "" : name;
    String upsert = "INSERT OR IGNORE INTO pvp_player_rating("
        + "season_id,character_id,player_name,rating,peak_rating,deviation,volatility,"
        + "wins,losses,draws,streak,max_streak,tier,season_reward_claimed,updated_at) "
        + "VALUES(?,?,?,1500,1500,350.0,0.06,0,0,0,0,0,'SILVER',0,?)";
    try (PreparedStatement ps = conn.prepareStatement(upsert)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      ps.setString(3, safeName);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT rating, wins, losses FROM pvp_player_rating WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new int[] {rs.getInt(1), rs.getInt(2), rs.getInt(3)}
            : new int[] {PracticeRating.START, 0, 0};
      }
    }
  }

  static PracticeRating loadPracticeRating(Connection conn, int seasonId, int characterId, long now)
      throws SQLException {
    ensurePlayerRating(conn, seasonId, characterId, "", now);
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT rating, deviation, volatility FROM pvp_player_rating "
            + "WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return PracticeRating.initial();
        }
        return new PracticeRating(rs.getDouble(1), rs.getDouble(2), rs.getDouble(3));
      }
    }
  }

  static void applyRatingUpdate(
      Connection conn, int seasonId, int characterId, PracticeRating next, int rounded,
      int winDelta, int lossDelta, int drawDelta, long now) throws SQLException {
    int clamped = Math.max(0, rounded);
    String sql = "UPDATE pvp_player_rating SET rating=?, peak_rating=MAX(peak_rating, ?), "
        + "deviation=?, volatility=?, wins=wins+?, losses=losses+?, draws=draws+?, "
        + "streak=CASE WHEN ?>0 THEN streak+1 WHEN ?>0 THEN 0 ELSE streak END, "
        + "max_streak=MAX(max_streak, CASE WHEN ?>0 THEN streak+1 ELSE max_streak END), "
        + "tier=?, updated_at=? WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, clamped);
      ps.setInt(2, clamped);
      ps.setDouble(3, next.deviation());
      ps.setDouble(4, next.volatility());
      ps.setInt(5, winDelta);
      ps.setInt(6, lossDelta);
      ps.setInt(7, drawDelta);
      ps.setInt(8, winDelta);
      ps.setInt(9, lossDelta);
      ps.setInt(10, winDelta);
      ps.setString(11, PvpMatchService.tierForRating(clamped));
      ps.setLong(12, now);
      ps.setInt(13, seasonId);
      ps.setInt(14, characterId);
      ps.executeUpdate();
    }
  }

  static int insertRoom(
      Connection conn, String name, int hostId, String mode, String battleType,
      String mapId, int maxPlayers, int fightEndScore, boolean isRanked,
      boolean playing, long now) throws SQLException {
    return insertRoom(conn, name, hostId, mode, battleType, mapId, maxPlayers,
        fightEndScore, isRanked, playing, "", false, false, "PVP_CH_1", now);
  }

  static int insertRoom(
      Connection conn, String name, int hostId, String mode, String battleType,
      String mapId, int maxPlayers, int fightEndScore, boolean isRanked,
      boolean playing, String password, boolean isSecret, boolean isTrial,
      String channelId, long now) throws SQLException {
    String safePass = password == null ? "" : password;
    boolean secret = isSecret || !safePass.isEmpty();
    String safeChannel = channelId == null || channelId.isBlank() ? "PVP_CH_1" : channelId;
    String sql = "INSERT INTO pvp_room(room_name,host_id,mode,battle_type,map_id,max_players,"
        + "fight_end_score,is_ranked,is_playing,state,updated_at,password,is_secret,"
        + "closed_slots_mask,channel_id,real_map_id,is_trial) "
        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,0,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, name);
      ps.setInt(2, hostId);
      ps.setString(3, mode);
      ps.setString(4, battleType);
      ps.setString(5, mapId);
      ps.setInt(6, maxPlayers);
      ps.setInt(7, fightEndScore);
      ps.setInt(8, isRanked ? 1 : 0);
      ps.setInt(9, playing ? 1 : 0);
      ps.setString(10, playing ? "PLAYING" : "WAITING");
      ps.setLong(11, now);
      ps.setString(12, safePass);
      ps.setInt(13, secret ? 1 : 0);
      ps.setString(14, safeChannel);
      ps.setString(15, mapId);
      ps.setInt(16, isTrial ? 1 : 0);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getInt(1) : 0;
      }
    }
  }

  static void upsertRoomMember(
      Connection conn, int roomSerial, int characterId, String name,
      int team, int slotIndex, boolean ready) throws SQLException {
    upsertRoomMember(conn, roomSerial, characterId, name, team, slotIndex, ready, 0,
        System.currentTimeMillis());
  }

  static void upsertRoomMember(
      Connection conn, int roomSerial, int characterId, String name,
      int team, int slotIndex, boolean ready, int listType, long joinedAt) throws SQLException {
    String sql = "INSERT INTO pvp_room_member(room_serial,character_id,player_name,team,slot_index,"
        + "is_ready,list_type,joined_at) VALUES(?,?,?,?,?,?,?,?) "
        + "ON CONFLICT(room_serial,character_id) DO UPDATE SET "
        + "team=excluded.team, slot_index=excluded.slot_index, is_ready=excluded.is_ready, "
        + "list_type=excluded.list_type";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      ps.setString(3, name == null ? "" : name);
      ps.setInt(4, team);
      ps.setInt(5, slotIndex);
      ps.setInt(6, ready ? 1 : 0);
      ps.setInt(7, listType);
      ps.setLong(8, joinedAt);
      ps.executeUpdate();
    }
  }

  private record Seat(int owner, int team, int slot, int listType) {}

  private record JoinRoomRow(
      String state, int maxPlayers, String password, boolean isSecret, int closedMask,
      String mode, boolean isRanked) {}

  static boolean joinRoomAutoBalance(Connection conn, int room, int owner, String name)
      throws SQLException {
    return joinRoom(conn, room, owner, name, 0);
  }

  static boolean joinRoom(Connection conn, int room, int owner, String name, int team) throws SQLException {
    return joinRoomInternal(conn, room, owner, name, "", false, team, true).joined();
  }

  static JoinOutcome joinRoomDetailed(
      Connection conn, int room, int owner, String name, String password,
      boolean watch, int preferredTeam) throws SQLException {
    return joinRoomInternal(conn, room, owner, name, password, watch, preferredTeam, false);
  }

  private static JoinOutcome joinRoomInternal(
      Connection conn, int room, int owner, String name, String password,
      boolean watch, int preferredTeam, boolean allowSystemRoom) throws SQLException {
    JoinRoomRow row = loadJoinRoomRow(conn, room);
    if (row == null || "SETTLED".equals(row.state())) {
      return new JoinOutcome(false, "FAIL", false);
    }
    var members = roomSeats(conn, room);
    for (Seat seat : members) {
      if (seat.owner() == owner) {
        return new JoinOutcome(true, "OK", "PLAYING".equals(row.state()) && seat.listType() == 1);
      }
    }
    if (!allowSystemRoom && isSystemManagedRoom(row)) {
      return new JoinOutcome(false, "FAIL", false);
    }
    boolean playing = "PLAYING".equals(row.state());
    if (playing && !watch) {
      return new JoinOutcome(false, "FAIL", false);
    }
    if (row.isSecret() && !row.password().isEmpty() && !row.password().equals(password == null ? "" : password)) {
      return new JoinOutcome(false, "INVALID_PASSWORD", false);
    }
    if (hasActiveRoomOtherThan(conn, owner, room) || isQueued(conn, owner)) {
      return new JoinOutcome(false, "FAIL", false);
    }
    long accountId = resolveAccountId(conn, owner);
    if (accountId > 0L && hasSameAccountInRoom(conn, room, owner, accountId)) {
      return new JoinOutcome(false, "FAIL", false);
    }
    if (watch) {
      upsertRoomMember(conn, room, owner, name, 0, -1, false, 1, System.currentTimeMillis());
      return new JoinOutcome(true, "OK", playing);
    }
    int openSlot = findLowestOpenSlot(members, row.maxPlayers(), row.closedMask());
    if (openSlot < 0) {
      return new JoinOutcome(false, "ROOM_FULL", false);
    }
    int assignedTeam = chooseTeam(members, preferredTeam);
    upsertRoomMember(conn, room, owner, name, assignedTeam, openSlot, false, 0, System.currentTimeMillis());
    return new JoinOutcome(true, "OK", false);
  }

  private static boolean isSystemManagedRoom(JoinRoomRow row) {
    if (row.isRanked()) {
      return true;
    }
    String mode = row.mode();
    return PvpMatchService.MODE_TOURN_PRELIM.equals(mode)
        || PvpMatchService.MODE_TOURN_FINALS.equals(mode)
        || "GUILD_SIEGE".equals(mode);
  }

  private static JoinRoomRow loadJoinRoomRow(Connection conn, int room) throws SQLException {
    String sql = "SELECT state, max_players, password, is_secret, closed_slots_mask, mode, is_ranked "
        + "FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, room);
      try (ResultSet row = query.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        return new JoinRoomRow(row.getString(1), row.getInt(2), row.getString(3),
            row.getInt(4) != 0, row.getInt(5), row.getString(6), row.getInt(7) != 0);
      }
    }
  }

  private static int findLowestOpenSlot(List<Seat> members, int maxPlayers, int closedMask) {
    BitSet occupied = new BitSet();
    for (Seat seat : members) {
      if (seat.listType() == 0 && seat.slot() >= 0) {
        occupied.set(seat.slot());
      }
    }
    for (int slot = 0; slot < maxPlayers; slot++) {
      boolean closed = (closedMask & (1 << slot)) != 0;
      if (!closed && !occupied.get(slot)) {
        return slot;
      }
    }
    return -1;
  }

  private static int chooseTeam(List<Seat> members, int preferredTeam) {
    if (preferredTeam == 1 || preferredTeam == 2) {
      return preferredTeam;
    }
    int red = 0;
    int blue = 0;
    for (Seat seat : members) {
      if (seat.listType() != 0) {
        continue;
      }
      if (seat.team() == 1) {
        red++;
      } else if (seat.team() == 2) {
        blue++;
      }
    }
    return blue <= red ? 2 : 1;
  }

  static boolean hasActiveRoomOtherThan(
      Connection conn, int characterId, int allowedRoomSerial) throws SQLException {
    String sql = "SELECT 1 FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE m.character_id=? AND r.state<>'SETTLED' AND r.room_serial<>? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, allowedRoomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean isQueued(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM pvp_match_queue WHERE character_id=? AND status='WAITING' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static List<Seat> roomSeats(Connection conn, int room) throws SQLException {
    String sql = "SELECT character_id, team, slot_index, list_type FROM pvp_room_member WHERE room_serial=?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, room);
      return OrderedResults.read(
          query, (row, pos) -> new Seat(row.getInt(1), row.getInt(2), row.getInt(3), row.getInt(4)));
    }
  }

  static RoomMeta loadRoomMeta(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT host_id, state, is_ranked, map_id, mode, is_trial "
        + "FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String mode = rs.getString(5);
        boolean isTrial = rs.getInt(6) != 0 || "TRIAL".equalsIgnoreCase(mode);
        return new RoomMeta(
            rs.getInt(1), rs.getString(2), rs.getInt(3) != 0, rs.getString(4), mode, isTrial);
      }
    }
  }

  static boolean markRoomPlaying(Connection conn, int roomSerial, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room SET is_playing=1, state='PLAYING', updated_at=? "
            + "WHERE room_serial=? AND state='WAITING'")) {
      ps.setLong(1, now);
      ps.setInt(2, roomSerial);
      return ps.executeUpdate() > 0;
    }
  }

  static void initRoomRoundState(
      Connection conn, int roomSerial, int stageHash, int startedAtSec, long now)
      throws SQLException {
    try (PreparedStatement del = conn.prepareStatement(
        "DELETE FROM pvp_room_countdown WHERE room_serial=?")) {
      del.setInt(1, roomSerial);
      del.executeUpdate();
    }
    String upsert = "INSERT INTO pvp_room_round_state("
        + "room_serial,round_number,stage_hash,started_at_sec,countdown_completed,"
        + "combat_started_at,updated_at) VALUES(?,1,?,?,0,0,?) "
        + "ON CONFLICT(room_serial) DO UPDATE SET round_number=1, stage_hash=excluded.stage_hash, "
        + "started_at_sec=excluded.started_at_sec, countdown_completed=0, combat_started_at=0, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(upsert)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, stageHash);
      ps.setInt(3, startedAtSec);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  static RoundState loadRoundState(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT round_number, stage_hash, started_at_sec, countdown_completed "
        + "FROM pvp_room_round_state WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RoundState(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4) != 0);
      }
    }
  }

  static RoundState ensureRoundState(
      Connection conn, int roomSerial, int stageHash, int startedAtSec, long now)
      throws SQLException {
    RoundState existing = loadRoundState(conn, roomSerial);
    if (existing != null) {
      return existing;
    }
    initRoomRoundState(conn, roomSerial, stageHash, startedAtSec, now);
    return new RoundState(1, stageHash, startedAtSec, false);
  }

  static CountdownTally recordCountdownEnd(
      Connection conn, int roomSerial, int roundNumber, int characterId, long now)
      throws SQLException {
    String insert = "INSERT OR IGNORE INTO pvp_room_countdown("
        + "room_serial,round_number,character_id,completed_at) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(insert)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, roundNumber);
      ps.setInt(3, characterId);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
    return evaluateCountdownCompletion(conn, roomSerial, roundNumber, now);
  }

  static CountdownTally evaluateCountdownCompletion(
      Connection conn, int roomSerial, int roundNumber, long now) throws SQLException {
    String sql = "SELECT COUNT(m.character_id), COUNT(c.character_id) "
        + "FROM pvp_room_member m "
        + "LEFT JOIN pvp_room_countdown c ON c.room_serial=m.room_serial "
        + "AND c.round_number=? AND c.character_id=m.character_id "
        + "WHERE m.room_serial=? AND m.list_type=0";
    int activeCount = 0;
    int doneCount = 0;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundNumber);
      ps.setInt(2, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          activeCount = rs.getInt(1);
          doneCount = rs.getInt(2);
        }
      }
    }
    boolean allDone = activeCount > 0 && doneCount >= activeCount;
    if (allDone) {
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE pvp_room_round_state SET countdown_completed=1, "
              + "combat_started_at=CASE WHEN combat_started_at=0 THEN ? ELSE combat_started_at END, "
              + "updated_at=? WHERE room_serial=?")) {
        up.setLong(1, now);
        up.setLong(2, now);
        up.setInt(3, roomSerial);
        up.executeUpdate();
      }
    }
    return new CountdownTally(roundNumber, doneCount, activeCount, allDone);
  }

  static boolean recomputeCountdownAfterMemberLeave(
      Connection conn, int roomSerial, int characterId, long now) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_room_round_state")
        || !PvpMatchService.hasTable(conn, "pvp_room_countdown")) {
      return false;
    }
    try (PreparedStatement del = conn.prepareStatement(
        "DELETE FROM pvp_room_countdown WHERE room_serial=? AND character_id=?")) {
      del.setInt(1, roomSerial);
      del.setInt(2, characterId);
      del.executeUpdate();
    }
    RoundState state = loadRoundState(conn, roomSerial);
    if (state != null && !state.countdownCompleted()) {
      return evaluateCountdownCompletion(conn, roomSerial, state.roundNumber(), now).allCompleted();
    }
    return false;
  }

  static boolean isCombatant(Connection conn, int roomSerial, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM pvp_room_member "
        + "WHERE room_serial=? AND character_id=? AND list_type=0 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static Set<Integer> listRoomRecipientIds(Connection conn, int roomSerial) throws SQLException {
    Set<Integer> ids = new LinkedHashSet<>();
    String memberSql = "SELECT character_id FROM pvp_room_member WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(memberSql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    if (PvpMatchService.hasTable(conn, "pvp_room_watcher")) {
      String watcherSql = "SELECT character_id FROM pvp_room_watcher WHERE room_serial=?";
      try (PreparedStatement ps = conn.prepareStatement(watcherSql)) {
        ps.setInt(1, roomSerial);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            ids.add(rs.getInt(1));
          }
        }
      }
    }
    return ids;
  }

  static int countRemainingTeamsExcluding(
      Connection conn, int roomSerial, int excludeCharacterId) throws SQLException {
    String sql = "SELECT COUNT(DISTINCT team) FROM pvp_room_member "
        + "WHERE room_serial=? AND list_type=0 AND character_id<>?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, excludeCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static int findMemberListType(Connection conn, int roomSerial, int characterId) throws SQLException {
    String sql = "SELECT list_type FROM pvp_room_member WHERE room_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  static List<Integer> listTeamMemberIds(Connection conn, int roomSerial, int team)
      throws SQLException {
    String sql = "SELECT character_id FROM pvp_room_member "
        + "WHERE room_serial=? AND team=? AND list_type=0 ORDER BY slot_index ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, team);
      return OrderedResults.read(ps, (row, pos) -> row.getInt(1));
    }
  }

  static java.util.Map<Integer, String> loadParticipantNames(Connection conn, int roomSerial)
      throws SQLException {
    java.util.Map<Integer, String> names = new java.util.LinkedHashMap<>();
    String sql = "SELECT character_id, player_name FROM pvp_room_member "
        + "WHERE room_serial=? AND list_type=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String playerName = rs.getString(2);
          names.put(rs.getInt(1), playerName == null ? "" : playerName);
        }
      }
    }
    return names;
  }

  static ChannelSwitchState switchPlayerChannel(
      Connection conn, int characterId, String playerName,
      String targetChannelId, int targetChannelNumber, long nowMs) throws SQLException {
    String prevChannel = readPlayerChannelId(conn, characterId);
    String safeChannel = targetChannelId == null || targetChannelId.isBlank()
        ? "PVP_CH_1" : targetChannelId.trim();
    int safeNumber = Math.max(1, targetChannelNumber);
    String sql = "INSERT INTO pvp_player_channel("
        + "character_id,player_name,channel_id,channel_number,prev_channel_id,updated_at) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
        + "player_name=excluded.player_name, channel_id=excluded.channel_id, "
        + "channel_number=excluded.channel_number, prev_channel_id=excluded.prev_channel_id, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, playerName == null ? "" : playerName);
      ps.setString(3, safeChannel);
      ps.setInt(4, safeNumber);
      ps.setString(5, prevChannel);
      ps.setLong(6, nowMs);
      ps.executeUpdate();
    }
    return new ChannelSwitchState(prevChannel, safeChannel, safeNumber);
  }

  static String readPlayerChannelId(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "pvp_player_channel")) {
      return "PVP_CH_1";
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT channel_id FROM pvp_player_channel WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return "PVP_CH_1";
        }
        String ch = rs.getString(1);
        return ch == null || ch.isBlank() ? "PVP_CH_1" : ch;
      }
    }
  }

  static boolean canStartRoom(Connection conn, int roomSerial, int hostId) throws SQLException {
    return canStartRoom(conn, roomSerial, hostId, false);
  }

  static boolean canStartRoom(
      Connection conn, int roomSerial, int hostId, boolean isTrial) throws SQLException {
    String sql = "SELECT COUNT(*), COUNT(DISTINCT team), "
        + "SUM(CASE WHEN character_id<>? AND is_ready=0 THEN 1 ELSE 0 END) "
        + "FROM pvp_room_member WHERE room_serial=? AND list_type=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, hostId);
      ps.setInt(2, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        int activePlayers = rs.getInt(1);
        int distinctTeams = rs.getInt(2);
        int unreadyOthers = rs.getInt(3);
        if (unreadyOthers != 0) {
          return false;
        }
        return isTrial ? activePlayers >= 1 : distinctTeams >= 2;
      }
    }
  }

  static boolean verifyOpposingMembers(
      Connection conn, int roomSerial, int winnerId, int loserId) throws SQLException {
    String sql = "SELECT COUNT(*), COUNT(DISTINCT team) FROM pvp_room_member "
        + "WHERE room_serial=? AND list_type=0 AND character_id IN (?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, winnerId);
      ps.setInt(3, loserId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 2 && rs.getInt(2) == 2;
      }
    }
  }

  static int readRatingPoints(Connection conn, int seasonId, int characterId) throws SQLException {
    String sql = "SELECT rating FROM pvp_player_rating WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : PracticeRating.START;
      }
    }
  }

  static boolean isSeasonEnded(Connection conn, int seasonId) throws SQLException {
    String sql = "SELECT is_ended FROM pvp_season_state WHERE season_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  static boolean hasTournamentOrRankedEntry(
      Connection conn, int characterId, int seasonId) throws SQLException {
    String sql = "SELECT 1 WHERE EXISTS ("
        + "SELECT 1 FROM pvp_tournament_entry WHERE season_id=? AND character_id=? AND state<>'CANCELLED'"
        + ") OR EXISTS ("
        + "SELECT 1 FROM pvp_player_rating WHERE character_id=? AND season_id=? AND (wins+losses+draws)>0)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      ps.setInt(3, characterId);
      ps.setInt(4, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static long insertMatchHistory(
      Connection conn, int roomSerial, int seasonId, int winnerId, int loserId, boolean draw,
      int wBefore, int wAfter, int lBefore, int lAfter, long now) throws SQLException {
    String mode = "ARENA";
    int winnerScore = 0;
    int loserScore = 0;
    try (PreparedStatement info = conn.prepareStatement(
        "SELECT r.mode, r.red_score, r.blue_score, "
            + "(SELECT team FROM pvp_room_member WHERE room_serial=r.room_serial AND character_id=?) "
            + "FROM pvp_room r WHERE r.room_serial=?")) {
      info.setInt(1, winnerId);
      info.setInt(2, roomSerial);
      try (ResultSet rs = info.executeQuery()) {
        if (rs.next()) {
          String rawMode = rs.getString(1);
          mode = rawMode == null || rawMode.isBlank() ? "ARENA" : rawMode;
          int red = rs.getInt(2);
          int blue = rs.getInt(3);
          int winnerTeam = rs.getInt(4);
          winnerScore = winnerTeam == 2 ? blue : red;
          loserScore = winnerTeam == 2 ? red : blue;
        }
      }
    }
    int mvpId = PvpScoreBoardQueries.resolveMvpCandidate(conn, roomSerial, winnerId, draw);
    if (mvpId <= 0) {
      mvpId = winnerId;
    }
    String sql = "INSERT INTO pvp_match_history(room_serial,season_id,mode,winner_id,loser_id,"
        + "is_draw,winner_rating_before,winner_rating_after,loser_rating_before,loser_rating_after,"
        + "winner_score,loser_score,mvp_id,settled_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, seasonId);
      ps.setString(3, mode);
      ps.setInt(4, winnerId);
      ps.setInt(5, loserId);
      ps.setInt(6, draw ? 1 : 0);
      ps.setInt(7, wBefore);
      ps.setInt(8, wAfter);
      ps.setInt(9, lBefore);
      ps.setInt(10, lAfter);
      ps.setInt(11, winnerScore);
      ps.setInt(12, loserScore);
      ps.setInt(13, mvpId);
      ps.setLong(14, now);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  static void recordDailyMatchProgress(
      Connection conn, String dayKey, int characterId, boolean won, long nowMs)
      throws SQLException {
    String sql = "INSERT INTO pvp_daily_reward_progress("
        + "day_key,character_id,matches_played,wins,participation_claimed,first_win_claimed,"
        + "reward_gold,reward_points,updated_at) VALUES(?,?,1,?,0,0,0,0,?) "
        + "ON CONFLICT(day_key,character_id) DO UPDATE SET "
        + "matches_played=matches_played+1, wins=wins+excluded.wins, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, dayKey);
      ps.setInt(2, characterId);
      ps.setInt(3, won ? 1 : 0);
      ps.setLong(4, nowMs);
      ps.executeUpdate();
    }
  }

  static PvpMatchService.DailyPvpRewardResult claimDailyPvpReward(
      Connection conn, String dayKey, int characterId, long nowMs) throws SQLException {
    String sql = "SELECT matches_played, wins, participation_claimed, first_win_claimed, "
        + "reward_gold, reward_points FROM pvp_daily_reward_progress "
        + "WHERE day_key=? AND character_id=?";
    int matches;
    int wins;
    int partClaimed;
    int winClaimed;
    long totalGold;
    int totalPoints;
    try (PreparedStatement sel = conn.prepareStatement(sql)) {
      sel.setString(1, dayKey);
      sel.setInt(2, characterId);
      try (ResultSet rs = sel.executeQuery()) {
        if (!rs.next()) {
          return new PvpMatchService.DailyPvpRewardResult(
              false, dayKey, 0, 0, false, false, 0L, 0, 0L, 0);
        }
        matches = rs.getInt(1);
        wins = rs.getInt(2);
        partClaimed = rs.getInt(3);
        winClaimed = rs.getInt(4);
        totalGold = rs.getLong(5);
        totalPoints = rs.getInt(6);
      }
    }
    boolean grantPart = matches > 0 && partClaimed == 0;
    boolean grantWin = wins > 0 && winClaimed == 0;
    if (!grantPart && !grantWin) {
      return new PvpMatchService.DailyPvpRewardResult(
          false, dayKey, matches, wins, partClaimed != 0, winClaimed != 0,
          0L, 0, totalGold, totalPoints);
    }
    long addGold = (grantPart ? PvpMatchService.DAILY_PARTICIPATION_GOLD : 0L)
        + (grantWin ? PvpMatchService.DAILY_FIRST_WIN_GOLD : 0L);
    int addPoints = (grantPart ? PvpMatchService.DAILY_PARTICIPATION_POINTS : 0)
        + (grantWin ? PvpMatchService.DAILY_FIRST_WIN_POINTS : 0);
    long nextTotalGold = Math.addExact(totalGold, addGold);
    int nextTotalPoints = Math.addExact(totalPoints, addPoints);
    int nextPart = grantPart ? 1 : partClaimed;
    int nextWin = grantWin ? 1 : winClaimed;
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE pvp_daily_reward_progress SET participation_claimed=?, first_win_claimed=?, "
            + "reward_gold=reward_gold+?, reward_points=reward_points+?, updated_at=? "
            + "WHERE day_key=? AND character_id=? AND participation_claimed=? AND first_win_claimed=?")) {
      up.setInt(1, nextPart);
      up.setInt(2, nextWin);
      up.setLong(3, addGold);
      up.setInt(4, addPoints);
      up.setLong(5, nowMs);
      up.setString(6, dayKey);
      up.setInt(7, characterId);
      up.setInt(8, partClaimed);
      up.setInt(9, winClaimed);
      if (up.executeUpdate() == 0) {
        return new PvpMatchService.DailyPvpRewardResult(
            false, dayKey, matches, wins, true, true, 0L, 0, totalGold, totalPoints);
      }
    }
    creditWalletIfPresent(conn, characterId, addGold, 0L);
    return new PvpMatchService.DailyPvpRewardResult(
        true, dayKey, matches, wins, nextPart != 0, nextWin != 0,
        addGold, addPoints, nextTotalGold, nextTotalPoints);
  }

  static void markRoomSettled(Connection conn, int roomSerial, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room SET is_playing=0, state='SETTLED', updated_at=? WHERE room_serial=?")) {
      ps.setLong(1, now);
      ps.setInt(2, roomSerial);
      ps.executeUpdate();
    }
  }

  static void creditWalletIfPresent(Connection conn, int characterId, long gold, long dia)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return;
    }
    long safeGold = Math.max(0L, gold);
    long safeDia = Math.max(0L, dia);
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET gold=gold+?, dia=dia+? "
            + "WHERE id=? AND gold+?<=2147483647 AND dia+?<=2147483647")) {
      ps.setLong(1, safeGold);
      ps.setLong(2, safeDia);
      ps.setInt(3, characterId);
      ps.setLong(4, safeGold);
      ps.setLong(5, safeDia);
      ps.executeUpdate();
    }
  }

  static int findActiveRoom(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT r.room_serial FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE m.character_id=? AND r.state<>'SETTLED' ORDER BY r.room_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  record ActiveRoomInfo(int roomSerial, String state, int hostId, boolean ranked, String mode) {}

  static ActiveRoomInfo loadActiveRoomInfo(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT state, host_id, is_ranked, mode FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ActiveRoomInfo(
            roomSerial, rs.getString(1), rs.getInt(2), rs.getInt(3) != 0, rs.getString(4));
      }
    }
  }

  static void deleteQueueEntry(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("DELETE FROM pvp_match_queue WHERE character_id=?")) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    }
  }

  static void removeRoomMember(Connection conn, int roomSerial, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM pvp_room_member WHERE room_serial=? AND character_id=?")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  static int findNextHostInRoom(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT character_id FROM pvp_room_member "
        + "WHERE room_serial=? AND list_type=0 ORDER BY character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static void updateRoomHost(Connection conn, int roomSerial, int newHostId, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room SET host_id=?, updated_at=? WHERE room_serial=?")) {
      ps.setInt(1, newHostId);
      ps.setLong(2, now);
      ps.setInt(3, roomSerial);
      ps.executeUpdate();
    }
  }

  static void ensureTeam1PresentForHost(Connection conn, int roomSerial, int newHostId)
      throws SQLException {
    String countSql = "SELECT COUNT(*) FROM pvp_room_member "
        + "WHERE room_serial=? AND list_type=0 AND team=1";
    try (PreparedStatement ps = conn.prepareStatement(countSql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getInt(1) > 0) {
          return;
        }
      }
    }
    String updateSql = "UPDATE pvp_room_member SET team=1 "
        + "WHERE room_serial=? AND character_id=? AND list_type=0";
    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, newHostId);
      ps.executeUpdate();
    }
  }

  static int findOpponentInRoom(Connection conn, int roomSerial, int selfId) throws SQLException {
    String sql = "SELECT other.character_id FROM pvp_room_member me "
        + "JOIN pvp_room_member other ON other.room_serial=me.room_serial AND other.team<>me.team "
        + "WHERE me.room_serial=? AND me.character_id=? AND me.list_type=0 AND other.list_type=0 "
        + "ORDER BY other.character_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, selfId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  record QueuedOpponent(int characterId, String playerName) {}

  static boolean hasCharacterAccountColumn(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return false;
    }
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(game_character)")) {
      while (rs.next()) {
        if ("account_id".equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  static long resolveAccountId(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !hasCharacterAccountColumn(conn)) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0L;
        }
        long accountId = rs.getLong(1);
        return accountId > 0L ? accountId : 0L;
      }
    }
  }

  static boolean sameAccount(Connection conn, int charA, int charB) throws SQLException {
    if (charA <= 0 || charB <= 0) {
      return false;
    }
    long accountA = resolveAccountId(conn, charA);
    if (accountA <= 0L) {
      return false;
    }
    long accountB = resolveAccountId(conn, charB);
    return accountB > 0L && accountA == accountB;
  }

  static boolean hasSameAccountActive(Connection conn, int characterId, long accountId) throws SQLException {
    String sql = "SELECT 1 WHERE EXISTS ("
        + "SELECT 1 FROM pvp_match_queue q "
        + "JOIN game_character gc ON gc.id=q.character_id "
        + "WHERE q.status='WAITING' AND q.character_id<>? AND gc.account_id=?"
        + ") OR EXISTS ("
        + "SELECT 1 FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "JOIN game_character gc ON gc.id=m.character_id "
        + "WHERE r.state<>'SETTLED' AND m.character_id<>? AND gc.account_id=?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, accountId);
      ps.setInt(3, characterId);
      ps.setLong(4, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean hasSameAccountInRoom(
      Connection conn, int roomSerial, int characterId, long accountId) throws SQLException {
    String sql = "SELECT 1 FROM pvp_room_member m "
        + "JOIN game_character gc ON gc.id=m.character_id "
        + "WHERE m.room_serial=? AND m.character_id<>? AND gc.account_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      ps.setLong(3, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static QueuedOpponent findQueuedOpponent(
      Connection conn, String mode, int characterId, int myRating, long accountId) throws SQLException {
    boolean filterAccount = accountId > 0L;
    String sql = filterAccount
        ? "SELECT character_id, player_name FROM pvp_match_queue "
            + "WHERE mode=? AND status='WAITING' AND character_id<>? "
            + "AND NOT EXISTS (SELECT 1 FROM game_character gc "
            + "WHERE gc.id=pvp_match_queue.character_id AND gc.account_id=?) "
            + "ORDER BY ABS(rating - ?) ASC, queued_at ASC LIMIT 1"
        : "SELECT character_id, player_name FROM pvp_match_queue "
            + "WHERE mode=? AND status='WAITING' AND character_id<>? "
            + "ORDER BY ABS(rating - ?) ASC, queued_at ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, mode);
      ps.setInt(2, characterId);
      if (filterAccount) {
        ps.setLong(3, accountId);
        ps.setInt(4, myRating);
      } else {
        ps.setInt(3, myRating);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new QueuedOpponent(rs.getInt(1), rs.getString(2)) : null;
      }
    }
  }
  record SiegeJoinOutcome(boolean ok, int roomSerial, int step, float elapsedSeconds) {}
  record SiegeKickOutcome(boolean ok, long guildId, String playerId) {}
  record EntrySelectOutcome(boolean ok, String playerId, int entryNumber, int team) {}
  private record SiegeEntryRow(int zoneIndex, long guildId, int characterId, String playerName,
      String state, int roomSerial) {}
  private record MemberOrderRow(int characterId, int team, int slotIndex, int entryOrder) {}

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

  static SiegeJoinOutcome joinSiegeEntry(
      Connection conn, int zoneIndex, long guildId, int characterId, String playerName,
      boolean isWatch, long now) throws SQLException {
    if (zoneIndex < 0 || guildId <= 0L || characterId <= 0) {
      return new SiegeJoinOutcome(false, 0, 0, 0.0f);
    }
    GuildExpeditionService.GuildMemberContext member =
        GuildExpeditionService.findSiegeMember(conn, characterId);
    if (member == null || member.guildId() != guildId
        || !verifySiegeGuildMembership(conn, guildId, characterId)) {
      return new SiegeJoinOutcome(false, 0, 0, 0.0f);
    }
    int roomSerial = findOrCreateSiegeRoom(conn, zoneIndex, characterId, now);
    if (roomSerial <= 0) {
      return new SiegeJoinOutcome(false, 0, 0, 0.0f);
    }
    String safeName = playerName == null ? "" : playerName;
    if (isWatch) {
      upsertWatcher(conn, roomSerial, characterId, safeName, now);
    } else if (!joinSiegeRoomMember(conn, roomSerial, zoneIndex, guildId, characterId, safeName)) {
      return new SiegeJoinOutcome(false, 0, 0, 0.0f);
    }
    String entryState = isWatch ? "WATCHING" : "JOINED";
    int watchFlag = isWatch ? 1 : 0;
    upsertSiegeEntryRow(conn, zoneIndex, guildId, characterId, safeName, entryState,
        roomSerial, watchFlag, now);
    if (!isWatch) {
      ensureSiegeResultRow(conn, zoneIndex, guildId, now);
    }
    long[] stepInfo = loadSiegeStep(conn, zoneIndex, guildId);
    float elapsed = stepInfo[1] > 0L ? Math.max(0.0f, (now - stepInfo[1]) / 1000.0f) : 0.0f;
    return new SiegeJoinOutcome(true, roomSerial, (int) stepInfo[0], elapsed);
  }

  private static int findOrCreateSiegeRoom(
      Connection conn, int zoneIndex, int hostId, long now) throws SQLException {
    String battleType = "SIEGE_Z" + zoneIndex;
    String findSql = "SELECT room_serial FROM pvp_room WHERE mode='GUILD_SIEGE' AND battle_type=? "
        + "AND state NOT IN ('SETTLED','DISBANDED') ORDER BY room_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(findSql)) {
      ps.setString(1, battleType);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return rs.getInt(1);
        }
      }
    }
    return insertRoom(conn, "GuildSiege-" + zoneIndex, hostId, "GUILD_SIEGE",
        battleType, "SiegeZone" + zoneIndex, 8, 3, false, false, now);
  }

  private static boolean joinSiegeRoomMember(
      Connection conn, int roomSerial, int zoneIndex, long guildId,
      int characterId, String playerName) throws SQLException {
    int team = resolveSiegeTeam(conn, roomSerial, zoneIndex, guildId);
    return joinRoom(conn, roomSerial, characterId, playerName, team);
  }

  private static int resolveSiegeTeam(
      Connection conn, int roomSerial, int zoneIndex, long guildId) throws SQLException {
    String sameGuildSql = "SELECT m.team FROM pvp_room_member m "
        + "JOIN pvp_guild_siege_entry e ON e.character_id=m.character_id "
        + "WHERE m.room_serial=? AND e.zone_index=? AND e.guild_id=? AND e.state='JOINED' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sameGuildSql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, zoneIndex);
      ps.setLong(3, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return rs.getInt(1) == 2 ? 2 : 1;
        }
      }
    }
    String countSql = "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND team=1";
    try (PreparedStatement ps = conn.prepareStatement(countSql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0 ? 2 : 1;
      }
    }
  }

  private static void upsertSiegeEntryRow(
      Connection conn, int zoneIndex, long guildId, int characterId, String name,
      String state, int roomSerial, int isWatch, long now) throws SQLException {
    String sql = "INSERT INTO pvp_guild_siege_entry("
        + "zone_index,guild_id,character_id,player_name,state,room_serial,is_watch,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(zone_index,character_id) DO UPDATE SET "
        + "guild_id=excluded.guild_id, player_name=excluded.player_name, state=excluded.state, "
        + "room_serial=excluded.room_serial, is_watch=excluded.is_watch, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      ps.setInt(3, characterId);
      ps.setString(4, name);
      ps.setString(5, state);
      ps.setInt(6, roomSerial);
      ps.setInt(7, isWatch);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }

  private static void ensureSiegeResultRow(
      Connection conn, int zoneIndex, long guildId, long now) throws SQLException {
    String sql = "INSERT OR IGNORE INTO pvp_guild_siege_result("
        + "zone_index,guild_id,score,is_winner,state,step,step_started_at,updated_at) "
        + "VALUES(?,?,0,0,'ACTIVE',1,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      ps.setLong(3, now);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  private static long[] loadSiegeStep(Connection conn, int zoneIndex, long guildId)
      throws SQLException {
    String sql = "SELECT step, step_started_at FROM pvp_guild_siege_result "
        + "WHERE zone_index=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getInt(1), rs.getLong(2)} : new long[] {1L, 0L};
      }
    }
  }

  static SiegeKickOutcome kickSiegeEntry(
      Connection conn, int zoneIndex, long guildId, int actorId, String targetPlayerId, long now)
      throws SQLException {
    String safeTarget = targetPlayerId == null ? "" : targetPlayerId.trim();
    if (zoneIndex < 0 || guildId <= 0L || actorId <= 0 || safeTarget.isEmpty()) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    GuildExpeditionService.GuildMemberContext actor =
        GuildExpeditionService.findSiegeOfficer(conn, actorId);
    if (actor == null || actor.guildId() != guildId) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    if (!isJoinedSiegeMember(conn, zoneIndex, guildId, actorId)) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    if (!hasSiegeKickAuthority(conn, guildId, actorId)) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    SiegeEntryRow target = findSiegeEntryTarget(conn, zoneIndex, guildId, safeTarget);
    if (target == null || target.characterId() == actorId || !"JOINED".equals(target.state())) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    if (!canKickTargetByGrade(conn, actor, target.characterId())) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    String sql = "UPDATE pvp_guild_siege_entry SET state='KICKED', updated_at=? "
        + "WHERE zone_index=? AND guild_id=? AND character_id=? AND state='JOINED' AND is_watch=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, zoneIndex);
      ps.setLong(3, guildId);
      ps.setInt(4, target.characterId());
      if (ps.executeUpdate() <= 0) {
        return new SiegeKickOutcome(false, guildId, safeTarget);
      }
    }
    releaseSiegeRoomSeat(conn, target.roomSerial(), target.characterId(), now);
    String kickedName = target.playerName().isEmpty() ? safeTarget : target.playerName();
    return new SiegeKickOutcome(true, guildId, kickedName);
  }

  private static boolean canKickTargetByGrade(
      Connection conn, GuildExpeditionService.GuildMemberContext actor, int targetCharacterId)
      throws SQLException {
    if ("MASTER".equalsIgnoreCase(actor.grade())) {
      return true;
    }
    GuildExpeditionService.GuildMemberContext target =
        GuildExpeditionService.loadGuildMemberContext(conn, targetCharacterId);
    return target == null || !"MASTER".equalsIgnoreCase(target.grade());
  }

  private static boolean isJoinedSiegeMember(
      Connection conn, int zoneIndex, long guildId, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM pvp_guild_siege_entry "
        + "WHERE zone_index=? AND guild_id=? AND character_id=? AND state='JOINED' AND is_watch=0 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      ps.setInt(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static SiegeEntryRow findSiegeEntryTarget(
      Connection conn, int zoneIndex, long guildId, String targetPlayerId) throws SQLException {
    String sql = "SELECT zone_index, guild_id, character_id, player_name, state, room_serial "
        + "FROM pvp_guild_siege_entry WHERE zone_index=? AND guild_id=? "
        + "AND (player_name=? OR CAST(character_id AS TEXT)=?) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      ps.setString(3, targetPlayerId);
      ps.setString(4, targetPlayerId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SiegeEntryRow(rs.getInt(1), rs.getLong(2), rs.getInt(3),
            rs.getString(4), rs.getString(5), rs.getInt(6));
      }
    }
  }

  static boolean leaveSiegeEntry(
      Connection conn, int zoneIndexOrNegative, int characterId, long now) throws SQLException {
    if (characterId <= 0) {
      return false;
    }
    SiegeEntryRow entry = findActiveSiegeEntry(conn, zoneIndexOrNegative, characterId);
    if (entry == null) {
      return false;
    }
    String sql = "UPDATE pvp_guild_siege_entry SET state='LEFT', updated_at=? "
        + "WHERE zone_index=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, entry.zoneIndex());
      ps.setInt(3, characterId);
      ps.executeUpdate();
    }
    releaseSiegeRoomSeat(conn, entry.roomSerial(), characterId, now);
    return true;
  }

  private static SiegeEntryRow findActiveSiegeEntry(
      Connection conn, int zoneIndexOrNegative, int characterId) throws SQLException {
    return findActiveSiegeEntry(conn, zoneIndexOrNegative, characterId, false);
  }

  private static SiegeEntryRow findActiveSiegeEntry(
      Connection conn, int zoneIndexOrNegative, int characterId, boolean excludeWatchers)
      throws SQLException {
    String watchClause =
        excludeWatchers && hasColumn(conn, "pvp_guild_siege_entry", "is_watch")
            ? " AND is_watch=0"
            : "";
    String sql = zoneIndexOrNegative >= 0
        ? "SELECT zone_index, guild_id, character_id, player_name, state, room_serial "
            + "FROM pvp_guild_siege_entry WHERE zone_index=? AND character_id=? "
            + (excludeWatchers ? "AND state='JOINED'" + watchClause : "AND state IN ('JOINED','WATCHING')")
            + " LIMIT 1"
        : "SELECT zone_index, guild_id, character_id, player_name, state, room_serial "
            + "FROM pvp_guild_siege_entry WHERE character_id=? "
            + (excludeWatchers ? "AND state='JOINED'" + watchClause : "AND state IN ('JOINED','WATCHING')")
            + " ORDER BY updated_at DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (zoneIndexOrNegative >= 0) {
        ps.setInt(1, zoneIndexOrNegative);
        ps.setInt(2, characterId);
      } else {
        ps.setInt(1, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SiegeEntryRow(rs.getInt(1), rs.getLong(2), rs.getInt(3),
            rs.getString(4), rs.getString(5), rs.getInt(6));
      }
    }
  }

  private static void releaseSiegeRoomSeat(
      Connection conn, int roomSerial, int characterId, long now) throws SQLException {
    if (roomSerial <= 0) {
      return;
    }
    removeWatcher(conn, roomSerial, characterId);
    removeRoomMember(conn, roomSerial, characterId);
    ActiveRoomInfo room = loadActiveRoomInfo(conn, roomSerial);
    if (room == null || "SETTLED".equals(room.state()) || "DISBANDED".equals(room.state())) {
      return;
    }
    int nextHost = findNextHostInRoom(conn, roomSerial);
    if (nextHost <= 0) {
      markRoomSettled(conn, roomSerial, now);
    } else if (room.hostId() == characterId) {
      updateRoomHost(conn, roomSerial, nextHost, now);
    }
  }

  static void upsertSiegeResult(
      Connection conn, int zoneIndex, long guildId, int score, boolean winner,
      String state, int step, long now) throws SQLException {
    String safeState = state == null || state.isBlank() ? "ACTIVE" : state;
    int safeStep = Math.max(1, step);
    String sql = "INSERT INTO pvp_guild_siege_result("
        + "zone_index,guild_id,score,is_winner,state,step,step_started_at,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(zone_index,guild_id) DO UPDATE SET "
        + "score=excluded.score, is_winner=excluded.is_winner, state=excluded.state, "
        + "step=excluded.step, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      ps.setInt(3, Math.max(0, score));
      ps.setInt(4, winner ? 1 : 0);
      ps.setString(5, safeState);
      ps.setInt(6, safeStep);
      ps.setLong(7, now);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }

  static boolean refreshSiegeState(
      Connection conn, int zoneIndexOrNeg, int characterId) throws SQLException {
    if (conn == null || characterId <= 0
        || !PvpMatchService.hasTable(conn, "pvp_guild_siege_entry")) {
      return false;
    }
    SiegeEntryRow active = findActiveSiegeEntry(conn, zoneIndexOrNeg, characterId, true);
    if (active == null) {
      return false;
    }
    return zoneIndexOrNeg < 0 || active.zoneIndex() == zoneIndexOrNeg;
  }

  private static boolean verifySiegeGuildMembership(
      Connection conn, long guildId, int characterId) throws SQLException {
    if (PvpMatchService.hasTable(conn, "guild_member")) {
      String sql = "SELECT 1 FROM guild_member WHERE character_id=? AND guild_id=? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setLong(2, guildId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    }
    String conflictSql = "SELECT 1 FROM pvp_guild_siege_entry "
        + "WHERE character_id=? AND state='JOINED' AND guild_id<>? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(conflictSql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return !rs.next();
      }
    }
  }

  private static boolean hasSiegeKickAuthority(
      Connection conn, long guildId, int actorId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")) {
      return true;
    }
    if (!hasColumn(conn, "guild_member", "grade")) {
      return false;
    }
    String sql = "SELECT grade FROM guild_member WHERE character_id=? AND guild_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, actorId);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        String grade = rs.getString(1);
        return "MASTER".equalsIgnoreCase(grade) || "MANAGER".equalsIgnoreCase(grade);
      }
    }
  }

  static boolean refreshSiegeState(
      Connection conn, int zoneIndexOrNeg, long guildIdOrZero, int characterId, long now)
      throws SQLException {
    if (characterId <= 0) {
      return false;
    }
    SiegeEntryRow active = findActiveSiegeEntry(conn, zoneIndexOrNeg, characterId);
    if (active == null) {
      return false;
    }
    if (guildIdOrZero > 0L && active.guildId() != guildIdOrZero) {
      return false;
    }
    if (!verifySiegeGuildMembership(conn, active.guildId(), characterId)) {
      return false;
    }
    String sql = "UPDATE pvp_guild_siege_result SET updated_at=? WHERE zone_index=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, active.zoneIndex());
      ps.setLong(3, active.guildId());
      return ps.executeUpdate() > 0;
    }
  }

  static boolean applySiegeSettlementDelta(
      Connection conn, int zoneIndex, long guildId, int scoreDelta, int stepOverride, long now)
      throws SQLException {
    if (zoneIndex < 0 || guildId <= 0L) {
      return false;
    }
    ensureSiegeResultRow(conn, zoneIndex, guildId, now);
    int nextStep = stepOverride > 0 ? stepOverride : (int) loadSiegeStep(conn, zoneIndex, guildId)[0];
    String sql = "UPDATE pvp_guild_siege_result SET score=MAX(0, score + ?), step=?, updated_at=? "
        + "WHERE zone_index=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, scoreDelta);
      ps.setInt(2, nextStep);
      ps.setLong(3, now);
      ps.setInt(4, zoneIndex);
      ps.setLong(5, guildId);
      return ps.executeUpdate() > 0;
    }
  }

  static boolean joinWatchRoom(
      Connection conn, int roomSerial, int characterId, String playerName, long now)
      throws SQLException {
    if (roomSerial <= 0 || characterId <= 0) {
      return false;
    }
    ActiveRoomInfo room = loadActiveRoomInfo(conn, roomSerial);
    if (room == null || "SETTLED".equals(room.state()) || "DISBANDED".equals(room.state())) {
      return false;
    }
    upsertWatcher(conn, roomSerial, characterId, playerName == null ? "" : playerName, now);
    return true;
  }

  private static void upsertWatcher(
      Connection conn, int roomSerial, int characterId, String playerName, long now)
      throws SQLException {
    String sql = "INSERT INTO pvp_room_watcher(room_serial,character_id,player_name,joined_at) "
        + "VALUES(?,?,?,?) ON CONFLICT(room_serial,character_id) DO UPDATE SET "
        + "player_name=excluded.player_name, joined_at=excluded.joined_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      ps.setString(3, playerName);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  static void removeWatcher(Connection conn, int roomSerial, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM pvp_room_watcher WHERE room_serial=? AND character_id=?")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  static void removeAllWatchersForCharacter(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM pvp_room_watcher WHERE character_id=?")) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    }
  }

  static EntrySelectOutcome selectEntryOrder(Connection conn, int characterId, int entryNumber)
      throws SQLException {
    int roomSerial = findActiveRoom(conn, characterId);
    if (roomSerial <= 0 || entryNumber <= 0) {
      return new EntrySelectOutcome(false, "", 0, 0);
    }
    String memberSql = "SELECT player_name, team FROM pvp_room_member "
        + "WHERE room_serial=? AND character_id=?";
    String playerName;
    int team;
    try (PreparedStatement ps = conn.prepareStatement(memberSql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new EntrySelectOutcome(false, "", 0, 0);
        }
        playerName = rs.getString(1);
        team = rs.getInt(2);
      }
    }
    if (entryNumber > countTeamMembers(conn, roomSerial, team)
        || isEntryOrderTaken(conn, roomSerial, team, entryNumber, characterId)) {
      return new EntrySelectOutcome(false, playerName, entryNumber, team);
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room_member SET entry_order=? WHERE room_serial=? AND character_id=?")) {
      ps.setInt(1, entryNumber);
      ps.setInt(2, roomSerial);
      ps.setInt(3, characterId);
      ps.executeUpdate();
    }
    return new EntrySelectOutcome(true, playerName, entryNumber, team);
  }

  private static int countTeamMembers(Connection conn, int roomSerial, int team) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND team=?")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, team);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean isEntryOrderTaken(
      Connection conn, int roomSerial, int team, int entryOrder, int selfId) throws SQLException {
    String sql = "SELECT 1 FROM pvp_room_member "
        + "WHERE room_serial=? AND team=? AND entry_order=? AND character_id<>? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, team);
      ps.setInt(3, entryOrder);
      ps.setInt(4, selfId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean fillEntryOrderTimeout(Connection conn, int characterId) throws SQLException {
    int roomSerial = findActiveRoom(conn, characterId);
    if (roomSerial <= 0) {
      return false;
    }
    String sql = "SELECT character_id, team, slot_index, entry_order FROM pvp_room_member "
        + "WHERE room_serial=? ORDER BY team ASC, slot_index ASC, character_id ASC";
    List<MemberOrderRow> rows;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      rows = OrderedResults.read(ps, (rs, idx) ->
          new MemberOrderRow(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)));
    }
    assignTeamMissingOrders(conn, roomSerial, rows, 1);
    assignTeamMissingOrders(conn, roomSerial, rows, 2);
    return true;
  }

  private static void assignTeamMissingOrders(
      Connection conn, int roomSerial, List<MemberOrderRow> rows, int team) throws SQLException {
    BitSet used = new BitSet();
    for (MemberOrderRow row : rows) {
      if (row.team() == team && row.entryOrder() > 0) {
        used.set(row.entryOrder());
      }
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room_member SET entry_order=? WHERE room_serial=? AND character_id=?")) {
      for (MemberOrderRow row : rows) {
        if (row.team() != team || row.entryOrder() > 0) {
          continue;
        }
        int nextOrder = used.nextClearBit(1);
        used.set(nextOrder);
        ps.setInt(1, nextOrder);
        ps.setInt(2, roomSerial);
        ps.setInt(3, row.characterId());
        ps.executeUpdate();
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

  static TournamentSchedule loadTournamentSchedule(Connection conn, int seasonId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_schedule")) {
      return null;
    }
    String sql = "SELECT season_id,phase,reg_start_at,reg_end_at,prelim_start_at,prelim_end_at,"
        + "finals_start_at,finals_end_at,qualify_win_threshold,current_round,"
        + "winner_character_id,winner_player_name,updated_at "
        + "FROM pvp_tournament_schedule WHERE season_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new TournamentSchedule(
            rs.getInt(1), rs.getString(2), rs.getLong(3), rs.getLong(4),
            rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8),
            rs.getInt(9), rs.getInt(10), rs.getInt(11), rs.getString(12), rs.getLong(13));
      }
    }
  }

  static void upsertTournamentSchedule(
      Connection conn, int seasonId, String phase, long regStart, long regEnd,
      int qualifyWins, long now) throws SQLException {
    String sql = "INSERT INTO pvp_tournament_schedule("
        + "season_id,phase,reg_start_at,reg_end_at,qualify_win_threshold,updated_at) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(season_id) DO UPDATE SET "
        + "phase=excluded.phase, reg_start_at=excluded.reg_start_at, reg_end_at=excluded.reg_end_at, "
        + "qualify_win_threshold=excluded.qualify_win_threshold, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setString(2, phase);
      ps.setLong(3, regStart);
      ps.setLong(4, regEnd);
      ps.setInt(5, Math.max(1, qualifyWins));
      ps.setLong(6, now);
      ps.executeUpdate();
    }
  }

  static void recordScheduleRoundAndWinner(
      Connection conn, int seasonId, int round, int winnerId, String winnerName, long now)
      throws SQLException {
    String sql = "INSERT INTO pvp_tournament_schedule("
        + "season_id,phase,current_round,winner_character_id,winner_player_name,updated_at) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(season_id) DO UPDATE SET "
        + "current_round=MAX(current_round, excluded.current_round), "
        + "winner_character_id=CASE WHEN excluded.winner_character_id>0 THEN excluded.winner_character_id ELSE winner_character_id END, "
        + "winner_player_name=CASE WHEN excluded.winner_character_id>0 THEN excluded.winner_player_name ELSE winner_player_name END, "
        + "phase=CASE WHEN excluded.winner_character_id>0 THEN 'ENDED' ELSE phase END, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setString(2, winnerId > 0 ? "ENDED" : "PRELIM");
      ps.setInt(3, round);
      ps.setInt(4, winnerId);
      ps.setString(5, winnerName == null ? "" : winnerName);
      ps.setLong(6, now);
      ps.executeUpdate();
    }
  }

  static void closeTournamentPrelimPhase(Connection conn, int seasonId, long now)
      throws SQLException {
    String sql = "INSERT INTO pvp_tournament_schedule("
        + "season_id,phase,prelim_end_at,updated_at) VALUES(?,'FINALS',?,?) "
        + "ON CONFLICT(season_id) DO UPDATE SET "
        + "phase=CASE WHEN phase IN ('ENDED','CANCELLED') THEN phase ELSE 'FINALS' END, "
        + "prelim_end_at=CASE WHEN prelim_end_at>0 AND prelim_end_at<excluded.prelim_end_at "
        + "THEN prelim_end_at ELSE excluded.prelim_end_at END, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setLong(2, now);
      ps.setLong(3, now);
      ps.executeUpdate();
    }
  }

  static void updateTournamentPrelimWindow(
      Connection conn, int seasonId, long prelimStartAt, long prelimEndAt, long now)
      throws SQLException {
    String sql = "INSERT INTO pvp_tournament_schedule("
        + "season_id,phase,prelim_start_at,prelim_end_at,updated_at) "
        + "VALUES(?,'PRELIM',?,?,?) ON CONFLICT(season_id) DO UPDATE SET "
        + "prelim_start_at=excluded.prelim_start_at, "
        + "prelim_end_at=excluded.prelim_end_at, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setLong(2, prelimStartAt);
      ps.setLong(3, prelimEndAt);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  static int countUnsettledFinalsMatches(Connection conn, int seasonId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM pvp_tournament_match "
        + "WHERE season_id=? AND state IN ('SCHEDULED','PENDING','IN_ROOM')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static int countTournamentEntriesByState(Connection conn, int seasonId, String state)
      throws SQLException {
    String sql = "SELECT COUNT(*) FROM pvp_tournament_entry WHERE season_id=? AND state=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setString(2, state);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static int countUnsettledPrelimRooms(Connection conn, int seasonId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM pvp_room r "
        + "WHERE r.mode=? AND r.state<>'SETTLED' AND EXISTS ("
        + "SELECT 1 FROM pvp_room_member m "
        + "JOIN pvp_tournament_entry e ON e.character_id=m.character_id "
        + "WHERE m.room_serial=r.room_serial AND e.season_id=?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, PvpMatchService.MODE_TOURN_PRELIM);
      ps.setInt(2, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static List<TournamentEntry> listQualifiedFinalists(Connection conn, int seasonId)
      throws SQLException {
    String sql = "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
        + "reward_claimed,finals_round,finals_rank,room_serial,updated_at "
        + "FROM pvp_tournament_entry WHERE season_id=? AND state='QUALIFIED_FINALS' "
        + "ORDER BY finals_round DESC, prelim_wins DESC, prelim_losses ASC, "
        + "updated_at ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      return OrderedResults.read(ps, (row, pos) -> readTournamentEntry(row));
    }
  }

  static void updateFinalsRound(
      Connection conn, int seasonId, int characterId, int finalsRound, long now)
      throws SQLException {
    String sql = "UPDATE pvp_tournament_entry SET finals_round=?, room_serial=0, updated_at=? "
        + "WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, finalsRound);
      ps.setLong(2, now);
      ps.setInt(3, seasonId);
      ps.setInt(4, characterId);
      ps.executeUpdate();
    }
  }

  static TournamentEntry loadTournamentEntry(Connection conn, int seasonId, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_tournament_entry")) {
      return null;
    }
    String sql = "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
        + "reward_claimed,finals_round,finals_rank,room_serial,updated_at "
        + "FROM pvp_tournament_entry WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readTournamentEntry(rs) : null;
      }
    }
  }

  static TournamentEntry readTournamentEntry(ResultSet rs) throws SQLException {
    return new TournamentEntry(
        rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4),
        rs.getInt(5), rs.getInt(6), rs.getInt(7) != 0,
        rs.getInt(8), rs.getInt(9), rs.getInt(10), rs.getLong(11));
  }

  static void upsertTournamentEntry(
      Connection conn, int seasonId, int characterId, String name, String state, long now)
      throws SQLException {
    String sql = "INSERT INTO pvp_tournament_entry("
        + "season_id,character_id,player_name,state,updated_at) VALUES(?,?,?,?,?) "
        + "ON CONFLICT(season_id,character_id) DO UPDATE SET "
        + "player_name=CASE WHEN excluded.player_name<>'' THEN excluded.player_name ELSE player_name END, "
        + "state=excluded.state, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      ps.setString(3, name == null ? "" : name);
      ps.setString(4, state);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  static boolean updateTournamentState(
      Connection conn, int seasonId, int characterId, String expectedState, String nextState,
      int roomSerial, long now) throws SQLException {
    String sql = "UPDATE pvp_tournament_entry SET state=?, room_serial=?, updated_at=? "
        + "WHERE season_id=? AND character_id=? AND state=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, nextState);
      ps.setInt(2, roomSerial);
      ps.setLong(3, now);
      ps.setInt(4, seasonId);
      ps.setInt(5, characterId);
      ps.setString(6, expectedState);
      return ps.executeUpdate() > 0;
    }
  }

  static TournamentEntry findPrelimOpponent(
      Connection conn, int seasonId, int characterId, long accountId) throws SQLException {
    boolean filterAccount = accountId > 0L;
    String sql = filterAccount
        ? "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
            + "reward_claimed,finals_round,finals_rank,room_serial,updated_at "
            + "FROM pvp_tournament_entry WHERE season_id=? AND state='PRELIM_MATCHING' "
            + "AND room_serial=0 AND character_id<>? "
            + "AND NOT EXISTS (SELECT 1 FROM game_character gc "
            + "WHERE gc.id=pvp_tournament_entry.character_id AND gc.account_id=?) "
            + "ORDER BY updated_at ASC, character_id ASC LIMIT 1"
        : "SELECT season_id,character_id,player_name,state,prelim_wins,prelim_losses,"
            + "reward_claimed,finals_round,finals_rank,room_serial,updated_at "
            + "FROM pvp_tournament_entry WHERE season_id=? AND state='PRELIM_MATCHING' "
            + "AND room_serial=0 AND character_id<>? "
            + "ORDER BY updated_at ASC, character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      if (filterAccount) {
        ps.setLong(3, accountId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readTournamentEntry(rs) : null;
      }
    }
  }

  static void setTournamentRoomSerial(
      Connection conn, int seasonId, int characterId, int roomSerial, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_entry SET room_serial=?, updated_at=? "
            + "WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, roomSerial);
      ps.setLong(2, now);
      ps.setInt(3, seasonId);
      ps.setInt(4, characterId);
      ps.executeUpdate();
    }
  }

  static List<TournamentEntry> findUnpairedFinalists(Connection conn, int seasonId, int round)
      throws SQLException {
    String sql = "SELECT e.season_id,e.character_id,e.player_name,e.state,e.prelim_wins,"
        + "e.prelim_losses,e.reward_claimed,e.finals_round,e.finals_rank,e.room_serial,e.updated_at "
        + "FROM pvp_tournament_entry e WHERE e.season_id=? AND e.state='QUALIFIED_FINALS' "
        + "AND e.finals_round=? AND NOT EXISTS ("
        + "SELECT 1 FROM pvp_tournament_match m WHERE m.season_id=e.season_id AND m.round_number=? "
        + "AND (m.red_character_id=e.character_id OR m.blue_character_id=e.character_id)) "
        + "ORDER BY e.prelim_wins DESC, e.prelim_losses ASC, e.updated_at ASC, e.character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, round);
      ps.setInt(3, round);
      return OrderedResults.read(ps, (row, pos) -> readTournamentEntry(row));
    }
  }

  static int nextTournamentSlotIndex(Connection conn, int seasonId, int round) throws SQLException {
    String sql = "SELECT COALESCE(MAX(slot_index), -1) + 1 FROM pvp_tournament_match "
        + "WHERE season_id=? AND round_number=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, round);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static long insertTournamentMatch(
      Connection conn, int seasonId, int round, int slot, int redId, String redName,
      int blueId, String blueName, long now) throws SQLException {
    String sql = "INSERT INTO pvp_tournament_match("
        + "season_id,round_number,slot_index,red_character_id,red_player_name,"
        + "blue_character_id,blue_player_name,state,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,'SCHEDULED',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, round);
      ps.setInt(3, slot);
      ps.setInt(4, redId);
      ps.setString(5, redName == null ? "" : redName);
      ps.setInt(6, blueId);
      ps.setString(7, blueName == null ? "" : blueName);
      ps.setLong(8, now);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  static TournamentMatch findActiveFinalsMatchForPlayer(
      Connection conn, int seasonId, int characterId) throws SQLException {
    String sql = "SELECT match_id,season_id,round_number,slot_index,red_character_id,red_player_name,"
        + "blue_character_id,blue_player_name,winner_character_id,winner_player_name,"
        + "red_wins,blue_wins,room_serial,state,started_at,updated_at "
        + "FROM pvp_tournament_match WHERE season_id=? AND state IN ('SCHEDULED','PENDING','IN_ROOM') "
        + "AND (red_character_id=? OR blue_character_id=?) "
        + "ORDER BY round_number DESC, match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      ps.setInt(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readTournamentMatch(rs) : null;
      }
    }
  }

  static TournamentMatch findFinalsMatchByRoom(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT match_id,season_id,round_number,slot_index,red_character_id,red_player_name,"
        + "blue_character_id,blue_player_name,winner_character_id,winner_player_name,"
        + "red_wins,blue_wins,room_serial,state,started_at,updated_at "
        + "FROM pvp_tournament_match WHERE room_serial=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readTournamentMatch(rs) : null;
      }
    }
  }

  static TournamentMatch readTournamentMatch(ResultSet rs) throws SQLException {
    return new TournamentMatch(
        rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
        rs.getInt(5), rs.getString(6), rs.getInt(7), rs.getString(8),
        rs.getInt(9), rs.getString(10), rs.getInt(11), rs.getInt(12),
        rs.getInt(13), rs.getString(14), rs.getLong(15), rs.getLong(16));
  }

  static RoomSnapshot loadRoomSnapshot(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT room_serial,room_name,host_id,mode,battle_type,map_id,max_players,"
        + "fight_end_score,is_ranked,is_playing,red_score,blue_score,state "
        + "FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        List<RoomMemberRow> members = loadRoomMembers(conn, roomSerial);
        return new RoomSnapshot(
            rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5),
            rs.getString(6), rs.getInt(7), rs.getInt(8), rs.getInt(9) != 0, rs.getInt(10) != 0,
            rs.getInt(11), rs.getInt(12), rs.getString(13), members);
      }
    }
  }

  static List<RoomMemberRow> loadRoomMembers(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT character_id,player_name,team,slot_index,is_ready "
        + "FROM pvp_room_member WHERE room_serial=? ORDER BY team ASC, slot_index ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      return OrderedResults.read(ps, (row, pos) -> new RoomMemberRow(
          row.getInt(1), row.getString(2), row.getInt(3), row.getInt(4), row.getInt(5) != 0));
    }
  }

  static boolean hasCompletedTournamentMatch(Connection conn, int seasonId, int characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM pvp_tournament_entry WHERE season_id=? AND character_id=? "
        + "AND state<>'CANCELLED' AND (prelim_wins + prelim_losses) > 0 "
        + "UNION ALL SELECT 1 FROM pvp_tournament_match WHERE season_id=? AND state='SETTLED' "
        + "AND (red_character_id=? OR blue_character_id=?) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      ps.setInt(3, seasonId);
      ps.setInt(4, characterId);
      ps.setInt(5, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean updateRoomInfo(
      Connection conn, int roomSerial, int actorId, String battleType, String mapId,
      int fightEndScore, String roomName, String password, Boolean isSecret, long now)
      throws SQLException {
    RoomMeta meta = loadRoomMeta(conn, roomSerial);
    if (meta == null || !"WAITING".equals(meta.state()) || meta.hostId() != actorId) {
      return false;
    }
    String sql = "UPDATE pvp_room SET "
        + "battle_type=CASE WHEN ?<>'' THEN ? ELSE battle_type END, "
        + "map_id=CASE WHEN ?<>'' THEN ? ELSE map_id END, "
        + "real_map_id=CASE WHEN ?<>'' THEN ? ELSE real_map_id END, "
        + "fight_end_score=CASE WHEN ?>0 THEN ? ELSE fight_end_score END, "
        + "room_name=CASE WHEN ?<>'' THEN ? ELSE room_name END, "
        + "password=CASE WHEN ? IS NOT NULL THEN ? ELSE password END, "
        + "is_secret=CASE WHEN ? IS NOT NULL THEN ? ELSE is_secret END, "
        + "updated_at=? WHERE room_serial=? AND host_id=? AND state='WAITING'";
    String bt = resolveUpdatedBattleType(meta.trial(), battleType);
    String mp = mapId == null ? "" : mapId;
    String rn = roomName == null ? "" : roomName;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, bt);
      ps.setString(2, bt);
      ps.setString(3, mp);
      ps.setString(4, mp);
      ps.setString(5, mp);
      ps.setString(6, mp);
      ps.setInt(7, fightEndScore);
      ps.setInt(8, fightEndScore);
      ps.setString(9, rn);
      ps.setString(10, rn);
      ps.setObject(11, password);
      ps.setObject(12, password);
      Integer secretVal = isSecret == null ? null : (isSecret ? 1 : 0);
      ps.setObject(13, secretVal);
      ps.setObject(14, secretVal);
      ps.setLong(15, now);
      ps.setInt(16, roomSerial);
      ps.setInt(17, actorId);
      return ps.executeUpdate() > 0;
    }
  }

  private static String resolveUpdatedBattleType(boolean trial, String battleType) {
    if (trial) {
      return PvpMatchService.MODE_TRIAL;
    }
    if (battleType == null || battleType.isBlank()) {
      return "";
    }
    String upper = battleType.trim().toUpperCase(Locale.ROOT);
    return PvpMatchService.isAllowedCustomRoomMode(upper) ? upper : "";
  }

  static boolean changeLeader(
      Connection conn, int roomSerial, int actorId, String targetName, int targetCharId, long now)
      throws SQLException {
    RoomMeta meta = loadRoomMeta(conn, roomSerial);
    if (meta == null || !"WAITING".equals(meta.state()) || meta.hostId() != actorId) {
      return false;
    }
    int nextHost = resolveMemberId(conn, roomSerial, actorId, targetName, targetCharId);
    if (nextHost <= 0) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room SET host_id=?, updated_at=? WHERE room_serial=? AND host_id=? AND state='WAITING'")) {
      ps.setInt(1, nextHost);
      ps.setLong(2, now);
      ps.setInt(3, roomSerial);
      ps.setInt(4, actorId);
      return ps.executeUpdate() > 0;
    }
  }

  private static int resolveMemberId(
      Connection conn, int roomSerial, int excludeId, String targetName, int targetCharId)
      throws SQLException {
    if (targetName != null && !targetName.isEmpty()) {
      String sql = "SELECT character_id FROM pvp_room_member "
          + "WHERE room_serial=? AND list_type=0 AND player_name=? AND character_id<>? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, roomSerial);
        ps.setString(2, targetName);
        ps.setInt(3, excludeId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return rs.getInt(1);
          }
        }
      }
    }
    if (targetCharId > 0 && targetCharId != excludeId) {
      String sql = "SELECT character_id FROM pvp_room_member "
          + "WHERE room_serial=? AND list_type=0 AND character_id=? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, roomSerial);
        ps.setInt(2, targetCharId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    }
    return 0;
  }

  static ListTypeOutcome changeListType(
      Connection conn, int roomSerial, int actorId, int listType, int reqTeam, int reqSlot)
      throws SQLException {
    JoinRoomRow room = loadJoinRoomRow(conn, roomSerial);
    if (room == null || !"WAITING".equals(room.state())) {
      return new ListTypeOutcome(false, 0, 0, 0);
    }
    var members = roomSeats(conn, roomSerial);
    Seat self = null;
    for (Seat s : members) {
      if (s.owner() == actorId) {
        self = s;
        break;
      }
    }
    if (self == null) {
      return new ListTypeOutcome(false, 0, 0, 0);
    }
    if (listType == 1) {
      updateMemberSeat(conn, roomSerial, actorId, 1, 0, -1);
      return new ListTypeOutcome(true, 1, 0, 0);
    }
    int targetTeam = reqTeam == 1 || reqTeam == 2 ? reqTeam : (self.team() == 1 ? 2 : 1);
    int maxTeamCap = Math.max(1, room.maxPlayers() / 2);
    int otherOnTeam = 0;
    for (Seat s : members) {
      if (s.owner() != actorId && s.listType() == 0 && s.team() == targetTeam) {
        otherOnTeam++;
      }
    }
    if (otherOnTeam >= maxTeamCap) {
      return new ListTypeOutcome(false, 0, 0, 0);
    }
    int targetSlot = resolveTargetSlot(members, actorId, room.maxPlayers(), room.closedMask(), reqSlot);
    if (targetSlot < 0) {
      return new ListTypeOutcome(false, 0, 0, 0);
    }
    updateMemberSeat(conn, roomSerial, actorId, 0, targetTeam, targetSlot);
    return new ListTypeOutcome(true, 0, targetTeam, targetSlot);
  }

  private static int resolveTargetSlot(
      List<Seat> members, int actorId, int maxPlayers, int closedMask, int reqSlot) {
    BitSet others = new BitSet();
    for (Seat s : members) {
      if (s.owner() != actorId && s.listType() == 0 && s.slot() >= 0) {
        others.set(s.slot());
      }
    }
    if (reqSlot >= 0) {
      if (reqSlot >= maxPlayers || (closedMask & (1 << reqSlot)) != 0 || others.get(reqSlot)) {
        return -1;
      }
      return reqSlot;
    }
    for (int i = 0; i < maxPlayers; i++) {
      if ((closedMask & (1 << i)) == 0 && !others.get(i)) {
        return i;
      }
    }
    return -1;
  }

  private static void updateMemberSeat(
      Connection conn, int roomSerial, int characterId, int listType, int team, int slotIndex)
      throws SQLException {
    String sql = "UPDATE pvp_room_member SET list_type=?, team=?, slot_index=?, is_ready=0 "
        + "WHERE room_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, listType);
      ps.setInt(2, team);
      ps.setInt(3, slotIndex);
      ps.setInt(4, roomSerial);
      ps.setInt(5, characterId);
      ps.executeUpdate();
    }
  }

  static boolean setSlotClosed(
      Connection conn, int roomSerial, int actorId, int slotIndex, Boolean closeFlag, long now)
      throws SQLException {
    RoomMeta meta = loadRoomMeta(conn, roomSerial);
    if (meta == null || !"WAITING".equals(meta.state()) || meta.hostId() != actorId) {
      return false;
    }
    JoinRoomRow room = loadJoinRoomRow(conn, roomSerial);
    if (room == null || slotIndex < 0 || slotIndex >= room.maxPlayers() || slotIndex >= 31) {
      return false;
    }
    int bit = 1 << slotIndex;
    boolean wantClose = closeFlag != null ? closeFlag : (room.closedMask() & bit) == 0;
    if (wantClose) {
      for (Seat s : roomSeats(conn, roomSerial)) {
        if (s.listType() == 0 && s.slot() == slotIndex) {
          return false;
        }
      }
    }
    int nextMask = wantClose ? (room.closedMask() | bit) : (room.closedMask() & ~bit);
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room SET closed_slots_mask=?, updated_at=? WHERE room_serial=? AND host_id=? AND state='WAITING'")) {
      ps.setInt(1, nextMask);
      ps.setLong(2, now);
      ps.setInt(3, roomSerial);
      ps.setInt(4, actorId);
      return ps.executeUpdate() > 0;
    }
  }

  static boolean recordInvite(
      Connection conn, int roomSerial, int inviterId, String inviterName, String targetName, long now)
      throws SQLException {
    if (targetName == null || targetName.isBlank() || targetName.equals(inviterName)) {
      return false;
    }
    RoomMeta meta = loadRoomMeta(conn, roomSerial);
    if (meta == null || !"WAITING".equals(meta.state())) {
      return false;
    }
    String sql = "INSERT INTO pvp_room_invite(room_serial,inviter_id,inviter_name,target_name,created_at) "
        + "VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, inviterId);
      ps.setString(3, inviterName == null ? "" : inviterName);
      ps.setString(4, targetName);
      ps.setLong(5, now);
      return ps.executeUpdate() > 0;
    }
  }

  static boolean hasMatchHistoryForRoom(Connection conn, int roomSerial) throws SQLException {
    if (roomSerial <= 0 || !PvpMatchService.hasTable(conn, "pvp_match_history")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM pvp_match_history WHERE room_serial=? LIMIT 1")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isManagedReturnBlockedMode(String mode) {
    return PvpMatchService.MODE_TOURN_PRELIM.equals(mode)
        || PvpMatchService.MODE_TOURN_FINALS.equals(mode)
        || "GUILD_SIEGE".equals(mode);
  }

  private static int[] findReturnableSettledRoom(Connection conn, int characterId)
      throws SQLException {
    String findSql = "SELECT r.room_serial, r.host_id FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE m.character_id=? AND r.state='SETTLED' AND r.is_ranked=0 "
        + "AND r.mode NOT IN ('TOURNAMENT_PRELIM','TOURNAMENT_FINALS','GUILD_SIEGE') "
        + "ORDER BY r.room_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(findSql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new int[] {rs.getInt(1), rs.getInt(2)};
        }
      }
    }
    return null;
  }

  private static boolean pruneBusyHistoricalMembers(
      Connection conn, int roomSerial, int actorId, int hostId) throws SQLException {
    List<Integer> others;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id FROM pvp_room_member WHERE room_serial=? AND character_id<>?")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, actorId);
      others = OrderedResults.read(ps, (rs, pos) -> rs.getInt(1));
    }
    boolean hostRemoved = false;
    for (int memberId : others) {
      if (hasActiveRoomOtherThan(conn, memberId, roomSerial) || isQueued(conn, memberId)) {
        removeRoomMember(conn, roomSerial, memberId);
        if (memberId == hostId) {
          hostRemoved = true;
        }
      }
    }
    return hostRemoved;
  }

  private static void clearSettledRoomResidue(Connection conn, int roomSerial) throws SQLException {
    deleteRoomResidueTable(conn, roomSerial, "pvp_match_member_stats");
    deleteRoomResidueTable(conn, roomSerial, "pvp_room_round_state");
    deleteRoomResidueTable(conn, roomSerial, "pvp_room_countdown");
  }

  private static void deleteRoomResidueTable(
      Connection conn, int roomSerial, String tableName) throws SQLException {
    if (!PvpMatchService.hasTable(conn, tableName)) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM " + tableName + " WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      ps.executeUpdate();
    }
  }

  static int returnSettledRoom(Connection conn, int characterId, long now) throws SQLException {
    if (isQueued(conn, characterId)) {
      return 0;
    }
    int active = findActiveRoom(conn, characterId);
    if (active > 0) {
      RoomMeta meta = loadRoomMeta(conn, active);
      if (meta != null && "WAITING".equals(meta.state())
          && !meta.ranked() && !isManagedReturnBlockedMode(meta.mode()) && !isReturnBlockedRoom(conn, active, meta)) {
        return active;
      }
      return 0;
    }
    int[] settled = findReturnableSettledRoom(conn, characterId);
    if (settled == null || settled[0] <= 0) {
      return 0;
    }
    int settledRoom = settled[0];
    int hostId = settled[1];
    RoomMeta settledMeta = loadRoomMeta(conn, settledRoom);
    if (settledMeta == null || isReturnBlockedRoom(conn, settledRoom, settledMeta)) {
      return 0;
    }
    boolean hostRemoved = pruneBusyHistoricalMembers(conn, settledRoom, characterId, hostId);
    int nextHostId = hostRemoved ? characterId : hostId;
    try (PreparedStatement upRoom = conn.prepareStatement(
        "UPDATE pvp_room SET state='WAITING', is_playing=0, red_score=0, blue_score=0, "
            + "host_id=?, updated_at=? WHERE room_serial=? AND state='SETTLED' "
            + "AND is_ranked=0 AND mode NOT IN ('TOURNAMENT_PRELIM','TOURNAMENT_FINALS','GUILD_SIEGE')")) {
      upRoom.setInt(1, nextHostId);
      upRoom.setLong(2, now);
      upRoom.setInt(3, settledRoom);
      if (upRoom.executeUpdate() <= 0) {
        return 0;
      }
    }
    clearSettledRoomResidue(conn, settledRoom);
    try (PreparedStatement upMembers = conn.prepareStatement(
        "UPDATE pvp_room_member SET is_ready=0, score=0, kills=0, deaths=0 WHERE room_serial=?")) {
      upMembers.setInt(1, settledRoom);
      upMembers.executeUpdate();
    }
    clearTransientRoomMatchState(conn, settledRoom);
    return settledRoom;
  }

  private static int findLatestSettledRoom(Connection conn, int characterId) throws SQLException {
    String findSql = "SELECT r.room_serial FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE m.character_id=? AND r.state='SETTLED' ORDER BY r.room_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(findSql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean isReturnBlockedRoom(Connection conn, int roomSerial, RoomMeta meta)
      throws SQLException {
    if (meta.ranked()
        || PvpMatchService.MODE_TOURN_PRELIM.equalsIgnoreCase(meta.mode())
        || PvpMatchService.MODE_TOURN_FINALS.equalsIgnoreCase(meta.mode())) {
      return true;
    }
    if (PvpMatchService.hasTable(conn, "pvp_tournament_match")
        && hasRoomRow(conn, "pvp_tournament_match", roomSerial)) {
      return true;
    }
    return PvpMatchService.hasTable(conn, "pvp_tournament_entry")
        && hasColumn(conn, "pvp_tournament_entry", "room_serial")
        && hasRoomRow(conn, "pvp_tournament_entry", roomSerial);
  }

  private static boolean hasRoomRow(Connection conn, String table, int roomSerial)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM " + table + " WHERE room_serial=? LIMIT 1")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void clearTransientRoomMatchState(Connection conn, int roomSerial)
      throws SQLException {
    deleteRoomRows(conn, "pvp_match_member_stats", roomSerial);
    deleteRoomRows(conn, "pvp_room_round_state", roomSerial);
    deleteRoomRows(conn, "pvp_room_countdown", roomSerial);
  }

  private static void deleteRoomRows(Connection conn, String table, int roomSerial)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, table)) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement("DELETE FROM " + table + " WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      ps.executeUpdate();
    }
  }
}