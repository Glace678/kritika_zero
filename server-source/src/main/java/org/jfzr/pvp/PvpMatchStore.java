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
        + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL DEFAULT '', "
        + "rating INTEGER NOT NULL DEFAULT 1500 CHECK (rating >= 0), deviation REAL NOT NULL DEFAULT 350.0, "
        + "volatility REAL NOT NULL DEFAULT 0.06, wins INTEGER NOT NULL DEFAULT 0, "
        + "losses INTEGER NOT NULL DEFAULT 0, draws INTEGER NOT NULL DEFAULT 0, "
        + "streak INTEGER NOT NULL DEFAULT 0, max_streak INTEGER NOT NULL DEFAULT 0, "
        + "season_id INTEGER NOT NULL DEFAULT 1, tier TEXT NOT NULL DEFAULT 'SILVER', "
        + "season_reward_claimed INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)",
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
        + "entry_order INTEGER NOT NULL DEFAULT 0, "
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
        + "ended_at INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS pvp_room_round_state ("
        + "room_serial INTEGER PRIMARY KEY, round_number INTEGER NOT NULL DEFAULT 1, "
        + "stage_hash INTEGER NOT NULL DEFAULT 0, started_at_sec INTEGER NOT NULL DEFAULT 0, "
        + "countdown_completed INTEGER NOT NULL DEFAULT 0, combat_started_at INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS pvp_room_countdown ("
        + "room_serial INTEGER NOT NULL, round_number INTEGER NOT NULL, "
        + "character_id INTEGER NOT NULL, completed_at INTEGER NOT NULL, "
        + "PRIMARY KEY (room_serial, round_number, character_id))"
  };

  record RoomMeta(int hostId, String state, boolean ranked, String mapId) {}

  record RoundState(int roundNumber, int stageHash, int startedAtSec, boolean countdownCompleted) {}

  record CountdownTally(int roundNumber, int completedCount, int activeCount, boolean allCompleted) {}

  private PvpMatchStore() {}

  static int[] ensurePlayerRating(Connection conn, int characterId, String name, long now)
      throws SQLException {
    String safeName = name == null ? "" : name;
    String upsert = "INSERT OR IGNORE INTO pvp_player_rating("
        + "character_id,player_name,rating,deviation,volatility,wins,losses,draws,"
        + "streak,max_streak,season_id,tier,season_reward_claimed,updated_at) "
        + "VALUES(?,?,1500,350.0,0.06,0,0,0,0,0,1,'SILVER',0,?)";
    try (PreparedStatement ps = conn.prepareStatement(upsert)) {
      ps.setInt(1, characterId);
      ps.setString(2, safeName);
      ps.setLong(3, now);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT rating, wins, losses FROM pvp_player_rating WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new int[] {rs.getInt(1), rs.getInt(2), rs.getInt(3)}
            : new int[] {PracticeRating.START, 0, 0};
      }
    }
  }

  static PracticeRating loadPracticeRating(Connection conn, int characterId, long now)
      throws SQLException {
    ensurePlayerRating(conn, characterId, "", now);
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT rating, deviation, volatility FROM pvp_player_rating WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return PracticeRating.initial();
        }
        return new PracticeRating(rs.getDouble(1), rs.getDouble(2), rs.getDouble(3));
      }
    }
  }

  static void applyRatingUpdate(
      Connection conn, int characterId, PracticeRating next, int rounded,
      int winDelta, int lossDelta, int drawDelta, long now) throws SQLException {
    int clamped = Math.max(0, rounded);
    String sql = "UPDATE pvp_player_rating SET rating=?, deviation=?, volatility=?, "
        + "wins=wins+?, losses=losses+?, draws=draws+?, "
        + "streak=CASE WHEN ?>0 THEN streak+1 WHEN ?>0 THEN 0 ELSE streak END, "
        + "max_streak=MAX(max_streak, CASE WHEN ?>0 THEN streak+1 ELSE max_streak END), "
        + "tier=?, updated_at=? WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, clamped);
      ps.setDouble(2, next.deviation());
      ps.setDouble(3, next.volatility());
      ps.setInt(4, winDelta);
      ps.setInt(5, lossDelta);
      ps.setInt(6, drawDelta);
      ps.setInt(7, winDelta);
      ps.setInt(8, lossDelta);
      ps.setInt(9, winDelta);
      ps.setString(10, PvpMatchService.tierForRating(clamped));
      ps.setLong(11, now);
      ps.setInt(12, characterId);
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
    String sql = "SELECT host_id, state, is_ranked, map_id FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RoomMeta(rs.getInt(1), rs.getString(2), rs.getInt(3) != 0, rs.getString(4));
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
        + "WHERE m.room_serial=?";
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

  static void recomputeCountdownAfterMemberLeave(
      Connection conn, int roomSerial, int characterId, long now) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_room_round_state")
        || !PvpMatchService.hasTable(conn, "pvp_room_countdown")) {
      return;
    }
    try (PreparedStatement del = conn.prepareStatement(
        "DELETE FROM pvp_room_countdown WHERE room_serial=? AND character_id=?")) {
      del.setInt(1, roomSerial);
      del.setInt(2, characterId);
      del.executeUpdate();
    }
    RoundState state = loadRoundState(conn, roomSerial);
    if (state != null && !state.countdownCompleted()) {
      evaluateCountdownCompletion(conn, roomSerial, state.roundNumber(), now);
    }
  }

  static int countRemainingTeamsExcluding(
      Connection conn, int roomSerial, int excludeCharacterId) throws SQLException {
    String sql = "SELECT COUNT(DISTINCT team) FROM pvp_room_member "
        + "WHERE room_serial=? AND character_id<>?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, excludeCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static List<Integer> listTeamMemberIds(Connection conn, int roomSerial, int team)
      throws SQLException {
    String sql = "SELECT character_id FROM pvp_room_member "
        + "WHERE room_serial=? AND team=? ORDER BY slot_index ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, team);
      return OrderedResults.read(ps, (row, pos) -> row.getInt(1));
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

  static int readRatingPoints(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT rating FROM pvp_player_rating WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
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
      Connection conn, int roomSerial, int winnerId, int loserId, boolean draw,
      int wBefore, int wAfter, int lBefore, int lAfter, long now) throws SQLException {
    String sql = "INSERT INTO pvp_match_history(room_serial,season_id,mode,winner_id,loser_id,"
        + "is_draw,winner_rating_before,winner_rating_after,loser_rating_before,loser_rating_after,"
        + "winner_score,loser_score,mvp_id,settled_at) VALUES(?,1,'ARENA',?,?,?,?,?,?,?,0,0,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, winnerId);
      ps.setInt(3, loserId);
      ps.setInt(4, draw ? 1 : 0);
      ps.setInt(5, wBefore);
      ps.setInt(6, wAfter);
      ps.setInt(7, lBefore);
      ps.setInt(8, lAfter);
      ps.setInt(9, winnerId);
      ps.setLong(10, now);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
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

  static boolean hasColumn(Connection conn, String table, String column) throws SQLException {
    if (!PvpMatchService.hasTable(conn, table)) {
      return false;
    }
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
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
    upsertSiegeEntryRow(conn, zoneIndex, guildId, characterId, safeName, "JOINED",
        roomSerial, isWatch ? 1 : 0, now);
    ensureSiegeResultRow(conn, zoneIndex, guildId, now);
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
    if (!isJoinedSiegeMember(conn, zoneIndex, guildId, actorId)) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    SiegeEntryRow target = findSiegeEntryTarget(conn, zoneIndex, guildId, safeTarget);
    if (target == null || target.characterId() == actorId || !"JOINED".equals(target.state())) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    String sql = "UPDATE pvp_guild_siege_entry SET state='KICKED', updated_at=? "
        + "WHERE zone_index=? AND guild_id=? AND character_id=? AND state='JOINED'";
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

  private static boolean isJoinedSiegeMember(
      Connection conn, int zoneIndex, long guildId, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM pvp_guild_siege_entry "
        + "WHERE zone_index=? AND guild_id=? AND character_id=? AND state='JOINED' LIMIT 1";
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
    String sql = zoneIndexOrNegative >= 0
        ? "SELECT zone_index, guild_id, character_id, player_name, state, room_serial "
            + "FROM pvp_guild_siege_entry WHERE zone_index=? AND character_id=? AND state='JOINED' LIMIT 1"
        : "SELECT zone_index, guild_id, character_id, player_name, state, room_serial "
            + "FROM pvp_guild_siege_entry WHERE character_id=? AND state='JOINED' "
            + "ORDER BY updated_at DESC LIMIT 1";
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
      Connection conn, int zoneIndexOrNeg, long guildIdOrZero, int scoreDelta,
      int stepOverride, int characterId, long now) throws SQLException {
    int zone = zoneIndexOrNeg;
    long guild = guildIdOrZero;
    if (zone < 0 || guild <= 0L) {
      SiegeEntryRow active = findActiveSiegeEntry(conn, zoneIndexOrNeg, characterId);
      if (active == null) {
        return false;
      }
      zone = active.zoneIndex();
      guild = active.guildId();
    }
    ensureSiegeResultRow(conn, zone, guild, now);
    int nextStep = stepOverride > 0 ? stepOverride : (int) loadSiegeStep(conn, zone, guild)[0];
    String sql = "UPDATE pvp_guild_siege_result SET score=MAX(0, score + ?), step=?, updated_at=? "
        + "WHERE zone_index=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, scoreDelta);
      ps.setInt(2, nextStep);
      ps.setLong(3, now);
      ps.setInt(4, zone);
      ps.setLong(5, guild);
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
}