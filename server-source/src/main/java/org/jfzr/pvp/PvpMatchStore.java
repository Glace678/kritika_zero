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
import java.util.List;
import org.jfzr.pvp.arena.PracticeRating;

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
        + "state TEXT NOT NULL, updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS pvp_room_member ("
        + "room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, team INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
        + "is_ready INTEGER NOT NULL DEFAULT 0, score INTEGER NOT NULL DEFAULT 0, "
        + "kills INTEGER NOT NULL DEFAULT 0, deaths INTEGER NOT NULL DEFAULT 0, "
        + "PRIMARY KEY (room_serial, character_id))",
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
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (season_id, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_guild_siege_entry ("
        + "zone_index INTEGER NOT NULL, guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, state TEXT NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (zone_index, character_id))",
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
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (day_key, character_id))"
  };

  record RoomMeta(int hostId, String state, boolean ranked) {}

  private PvpMatchStore() {}

  static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
    migratePlayerRatingPrimaryKeyIfNeeded(conn);
    ensureSeasonStateColumnsAndDefault(conn);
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
    String sql = "INSERT INTO pvp_room(room_name,host_id,mode,battle_type,map_id,max_players,"
        + "fight_end_score,is_ranked,is_playing,state,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)";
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
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getInt(1) : 0;
      }
    }
  }

  static void upsertRoomMember(
      Connection conn, int roomSerial, int characterId, String name,
      int team, int slotIndex, boolean ready) throws SQLException {
    String sql = "INSERT INTO pvp_room_member(room_serial,character_id,player_name,team,slot_index,is_ready) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(room_serial,character_id) DO UPDATE SET "
        + "team=excluded.team, slot_index=excluded.slot_index, is_ready=excluded.is_ready";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      ps.setString(3, name == null ? "" : name);
      ps.setInt(4, team);
      ps.setInt(5, slotIndex);
      ps.setInt(6, ready ? 1 : 0);
      ps.executeUpdate();
    }
  }

  private record Seat(int owner, int slot) {}

  static boolean joinRoom(Connection conn, int room, int owner, String name, int team) throws SQLException {
    int capacity = joinCapacity(conn, room);
    if (capacity <= 0) {
      return false;
    }
    var members = roomSeats(conn, room);
    var occupied = new BitSet();
    for (Seat seat : members) {
      if (seat.owner() == owner) {
        return true; // a repeated join preserves the original team, seat, score and readiness
      }
      occupied.set(seat.slot());
    }
    if (hasActiveRoomOtherThan(conn, owner, room) || isQueued(conn, owner)) {
      return false;
    }
    long accountId = resolveAccountId(conn, owner);
    if (accountId > 0L && hasSameAccountInRoom(conn, room, owner, accountId)) {
      return false;
    }
    if (members.size() >= capacity) {
      return false;
    }
    upsertRoomMember(conn, room, owner, name, team, occupied.nextClearBit(0), false);
    return true;
  }

  private static int joinCapacity(Connection conn, int room) throws SQLException {
    String sql = "SELECT max_players FROM pvp_room WHERE room_serial=? AND state='WAITING'";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, room);
      try (ResultSet row = query.executeQuery()) {
        return row.next() ? row.getInt(1) : 0;
      }
    }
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
    String sql = "SELECT character_id,slot_index FROM pvp_room_member WHERE room_serial=?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, room);
      return OrderedResults.read(query, (row, position) -> new Seat(row.getInt(1), row.getInt(2)));
    }
  }

  static RoomMeta loadRoomMeta(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT host_id, state, is_ranked FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RoomMeta(rs.getInt(1), rs.getString(2), rs.getInt(3) != 0);
      }
    }
  }

  static boolean canStartRoom(Connection conn, int roomSerial, int hostId) throws SQLException {
    String sql = "SELECT COUNT(DISTINCT team), "
        + "SUM(CASE WHEN character_id<>? AND is_ready=0 THEN 1 ELSE 0 END) "
        + "FROM pvp_room_member WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, hostId);
      ps.setInt(2, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) >= 2 && rs.getInt(2) == 0;
      }
    }
  }

  static boolean verifyOpposingMembers(
      Connection conn, int roomSerial, int winnerId, int loserId) throws SQLException {
    String sql = "SELECT COUNT(*), COUNT(DISTINCT team) FROM pvp_room_member "
        + "WHERE room_serial=? AND character_id IN (?,?)";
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
    String sql = "INSERT INTO pvp_match_history(room_serial,season_id,mode,winner_id,loser_id,"
        + "is_draw,winner_rating_before,winner_rating_after,loser_rating_before,loser_rating_after,"
        + "winner_score,loser_score,mvp_id,settled_at) VALUES(?,?,'ARENA',?,?,?,?,?,?,?,0,0,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, seasonId);
      ps.setInt(3, winnerId);
      ps.setInt(4, loserId);
      ps.setInt(5, draw ? 1 : 0);
      ps.setInt(6, wBefore);
      ps.setInt(7, wAfter);
      ps.setInt(8, lBefore);
      ps.setInt(9, lAfter);
      ps.setInt(10, winnerId);
      ps.setLong(11, now);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  static void recordDailyMatchProgress(
      Connection conn, String dayKey, int characterId, boolean won, long nowMs)
      throws SQLException {
    try (PreparedStatement ins = conn.prepareStatement(
        "INSERT OR IGNORE INTO pvp_daily_reward_progress("
            + "day_key,character_id,matches_played,wins,participation_claimed,first_win_claimed,"
            + "reward_gold,reward_points,updated_at) VALUES(?,?,0,0,0,0,0,0,?)")) {
      ins.setString(1, dayKey);
      ins.setInt(2, characterId);
      ins.setLong(3, nowMs);
      ins.executeUpdate();
    }
    int matches = 0;
    int wins = 0;
    int partClaimed = 0;
    int winClaimed = 0;
    try (PreparedStatement sel = conn.prepareStatement(
        "SELECT matches_played, wins, participation_claimed, first_win_claimed "
            + "FROM pvp_daily_reward_progress WHERE day_key=? AND character_id=?")) {
      sel.setString(1, dayKey);
      sel.setInt(2, characterId);
      try (ResultSet rs = sel.executeQuery()) {
        if (rs.next()) {
          matches = rs.getInt(1);
          wins = rs.getInt(2);
          partClaimed = rs.getInt(3);
          winClaimed = rs.getInt(4);
        }
      }
    }
    boolean grantPart = partClaimed == 0;
    boolean grantFirstWin = won && winClaimed == 0;
    long addGold = (grantPart ? PvpMatchService.DAILY_PARTICIPATION_GOLD : 0L)
        + (grantFirstWin ? PvpMatchService.DAILY_FIRST_WIN_GOLD : 0L);
    int addPoints = (grantPart ? PvpMatchService.DAILY_PARTICIPATION_POINTS : 0)
        + (grantFirstWin ? PvpMatchService.DAILY_FIRST_WIN_POINTS : 0);
    int nextPart = grantPart ? 1 : partClaimed;
    int nextWin = grantFirstWin ? 1 : winClaimed;
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE pvp_daily_reward_progress SET matches_played=?, wins=?, "
            + "participation_claimed=?, first_win_claimed=?, reward_gold=reward_gold+?, "
            + "reward_points=reward_points+?, updated_at=? WHERE day_key=? AND character_id=?")) {
      up.setInt(1, matches + 1);
      up.setInt(2, wins + (won ? 1 : 0));
      up.setInt(3, nextPart);
      up.setInt(4, nextWin);
      up.setLong(5, addGold);
      up.setInt(6, addPoints);
      up.setLong(7, nowMs);
      up.setString(8, dayKey);
      up.setInt(9, characterId);
      up.executeUpdate();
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
        addGold, addPoints, totalGold + addGold, totalPoints + addPoints);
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
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET gold=gold+?, dia=dia+? WHERE id=?")) {
      ps.setLong(1, Math.max(0L, gold));
      ps.setLong(2, Math.max(0L, dia));
      ps.setInt(3, characterId);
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

  record ActiveRoomInfo(int roomSerial, String state, int hostId, boolean ranked) {}

  static ActiveRoomInfo loadActiveRoomInfo(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT state, host_id, is_ranked FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ActiveRoomInfo(roomSerial, rs.getString(1), rs.getInt(2), rs.getInt(3) != 0);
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
    String sql = "SELECT character_id FROM pvp_room_member WHERE room_serial=? ORDER BY character_id ASC LIMIT 1";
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

  static int findOpponentInRoom(Connection conn, int roomSerial, int selfId) throws SQLException {
    String sql = "SELECT other.character_id FROM pvp_room_member me "
        + "JOIN pvp_room_member other ON other.room_serial=me.room_serial AND other.team<>me.team "
        + "WHERE me.room_serial=? AND me.character_id=? ORDER BY other.character_id LIMIT 1";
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
}