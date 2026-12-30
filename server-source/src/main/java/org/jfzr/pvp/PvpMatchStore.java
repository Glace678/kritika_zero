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
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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
        + "prelim_losses INTEGER NOT NULL DEFAULT 0, prelim_kills INTEGER NOT NULL DEFAULT 0, "
        + "prelim_deaths INTEGER NOT NULL DEFAULT 0, finals_round INTEGER NOT NULL DEFAULT 0, "
        + "finals_rank INTEGER NOT NULL DEFAULT 0, room_serial INTEGER NOT NULL DEFAULT 0, "
        + "reward_claimed INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (season_id, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_tournament_schedule ("
        + "season_id INTEGER PRIMARY KEY, phase TEXT NOT NULL DEFAULT 'OPEN', "
        + "registration_start INTEGER NOT NULL DEFAULT 0, registration_end INTEGER NOT NULL DEFAULT 0, "
        + "prelim_start INTEGER NOT NULL DEFAULT 0, prelim_end INTEGER NOT NULL DEFAULT 0, "
        + "finals_start INTEGER NOT NULL DEFAULT 0, finals_end INTEGER NOT NULL DEFAULT 0, "
        + "qualify_wins INTEGER NOT NULL DEFAULT 2, current_round INTEGER NOT NULL DEFAULT 0, "
        + "winner_id INTEGER NOT NULL DEFAULT 0, winner_name TEXT NOT NULL DEFAULT '', "
        + "is_cancelled INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS pvp_tournament_match ("
        + "match_id INTEGER PRIMARY KEY AUTOINCREMENT, season_id INTEGER NOT NULL, "
        + "round_num INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
        + "red_character_id INTEGER NOT NULL, red_player_name TEXT NOT NULL DEFAULT '', "
        + "blue_character_id INTEGER NOT NULL, blue_player_name TEXT NOT NULL DEFAULT '', "
        + "red_wins INTEGER NOT NULL DEFAULT 0, blue_wins INTEGER NOT NULL DEFAULT 0, "
        + "winner_id INTEGER NOT NULL DEFAULT 0, room_serial INTEGER NOT NULL DEFAULT 0, "
        + "start_time INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
        + "UNIQUE(season_id, round_num, slot_index))",
    "CREATE TABLE IF NOT EXISTS pvp_guild_siege_entry ("
        + "zone_index INTEGER NOT NULL, guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, state TEXT NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (zone_index, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_season_state ("
        + "season_id INTEGER PRIMARY KEY, is_ended INTEGER NOT NULL DEFAULT 0, "
        + "ended_at INTEGER NOT NULL DEFAULT 0)"
  };

  record RoomMeta(int hostId, String state, boolean ranked) {}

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

  record TournamentSchedule(
      int seasonId, String phase, long registrationStart, long registrationEnd,
      long prelimStart, long prelimEnd, long finalsStart, long finalsEnd,
      int qualifyWins, int currentRound, int winnerId, String winnerName, boolean cancelled) {}

  record TournamentEntry(
      int seasonId, int characterId, String playerName, String state,
      int prelimWins, int prelimLosses, int prelimKills, int prelimDeaths,
      int finalsRound, int finalsRank, int roomSerial, boolean rewardClaimed, long updatedAt) {}

  record TournamentMatch(
      long matchId, int seasonId, int roundNum, int slotIndex,
      int redCharacterId, String redPlayerName, int blueCharacterId, String bluePlayerName,
      int redWins, int blueWins, int winnerId, int roomSerial, long startTime) {}

  record RoomMemberRow(int characterId, String playerName, int team, int slotIndex, boolean ready) {}

  record RoomSnapshot(
      int roomSerial, String roomName, String mode, String battleType, String mapId,
      int maxPlayers, int fightEndScore, boolean ranked, boolean playing,
      int redScore, int blueScore, List<RoomMemberRow> members) {}

  static void ensureTournamentColumns(Connection conn) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(pvp_tournament_entry)")) {
      while (rs.next()) {
        cols.add(rs.getString("name").toLowerCase());
      }
    }
    String[][] additions = {
      {"prelim_kills", "INTEGER NOT NULL DEFAULT 0"},
      {"prelim_deaths", "INTEGER NOT NULL DEFAULT 0"},
      {"finals_round", "INTEGER NOT NULL DEFAULT 0"},
      {"finals_rank", "INTEGER NOT NULL DEFAULT 0"},
      {"room_serial", "INTEGER NOT NULL DEFAULT 0"}
    };
    try (Statement st = conn.createStatement()) {
      for (String[] col : additions) {
        if (!cols.contains(col[0])) {
          st.execute("ALTER TABLE pvp_tournament_entry ADD COLUMN " + col[0] + " " + col[1]);
        }
      }
    }
  }

  static TournamentSchedule loadTournamentSchedule(Connection conn, int seasonId) throws SQLException {
    String sql = "SELECT phase,registration_start,registration_end,prelim_start,prelim_end,"
        + "finals_start,finals_end,qualify_wins,current_round,winner_id,winner_name,is_cancelled "
        + "FROM pvp_tournament_schedule WHERE season_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new TournamentSchedule(seasonId, "OPEN", 0L, 0L, 0L, 0L, 0L, 0L, 2, 0, 0, "", false);
        }
        return new TournamentSchedule(
            seasonId, rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5),
            rs.getLong(6), rs.getLong(7), Math.max(1, rs.getInt(8)), rs.getInt(9),
            rs.getInt(10), rs.getString(11), rs.getInt(12) != 0);
      }
    }
  }

  static void upsertTournamentSchedule(
      Connection conn, int seasonId, String phase, long regStart, long regEnd,
      long prelimStart, long prelimEnd, long finalsStart, long finalsEnd,
      int qualifyWins, boolean cancelled, long now) throws SQLException {
    String sql = "INSERT INTO pvp_tournament_schedule("
        + "season_id,phase,registration_start,registration_end,prelim_start,prelim_end,"
        + "finals_start,finals_end,qualify_wins,is_cancelled,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(season_id) DO UPDATE SET "
        + "phase=excluded.phase,registration_start=excluded.registration_start,"
        + "registration_end=excluded.registration_end,prelim_start=excluded.prelim_start,"
        + "prelim_end=excluded.prelim_end,finals_start=excluded.finals_start,"
        + "finals_end=excluded.finals_end,qualify_wins=excluded.qualify_wins,"
        + "is_cancelled=excluded.is_cancelled,updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setString(2, phase == null || phase.isBlank() ? "OPEN" : phase);
      ps.setLong(3, regStart);
      ps.setLong(4, regEnd);
      ps.setLong(5, prelimStart);
      ps.setLong(6, prelimEnd);
      ps.setLong(7, finalsStart);
      ps.setLong(8, finalsEnd);
      ps.setInt(9, Math.max(1, qualifyWins));
      ps.setInt(10, cancelled ? 1 : 0);
      ps.setLong(11, now);
      ps.executeUpdate();
    }
  }

  static void updateScheduleRound(Connection conn, int seasonId, int roundNum, long now)
      throws SQLException {
    String sql = "INSERT INTO pvp_tournament_schedule(season_id,phase,current_round,updated_at) "
        + "VALUES(?,'FINALS',?,?) ON CONFLICT(season_id) DO UPDATE SET "
        + "current_round=MAX(current_round, excluded.current_round), updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, roundNum);
      ps.setLong(3, now);
      ps.executeUpdate();
    }
  }

  static void updateScheduleWinner(
      Connection conn, int seasonId, int winnerId, String winnerName, long now) throws SQLException {
    String sql = "INSERT INTO pvp_tournament_schedule(season_id,phase,winner_id,winner_name,updated_at) "
        + "VALUES(?,'ENDED',?,?,?) ON CONFLICT(season_id) DO UPDATE SET "
        + "phase='ENDED', winner_id=excluded.winner_id, winner_name=excluded.winner_name, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, winnerId);
      ps.setString(3, winnerName == null ? "" : winnerName);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  static TournamentEntry loadTournamentEntry(Connection conn, int seasonId, int characterId)
      throws SQLException {
    String sql = "SELECT player_name,state,prelim_wins,prelim_losses,prelim_kills,prelim_deaths,"
        + "finals_round,finals_rank,room_serial,reward_claimed,updated_at "
        + "FROM pvp_tournament_entry WHERE season_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new TournamentEntry(
            seasonId, characterId, rs.getString(1), rs.getString(2),
            rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6),
            rs.getInt(7), rs.getInt(8), rs.getInt(9), rs.getInt(10) != 0, rs.getLong(11));
      }
    }
  }

  static TournamentMatch findActiveTournamentMatch(Connection conn, int seasonId, int characterId)
      throws SQLException {
    String sql = "SELECT match_id,season_id,round_num,slot_index,red_character_id,red_player_name,"
        + "blue_character_id,blue_player_name,red_wins,blue_wins,winner_id,room_serial,start_time "
        + "FROM pvp_tournament_match WHERE season_id=? AND winner_id=0 "
        + "AND (red_character_id=? OR blue_character_id=?) ORDER BY round_num DESC, match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, characterId);
      ps.setInt(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readTournamentMatch(rs) : null;
      }
    }
  }

  static TournamentMatch loadTournamentMatch(Connection conn, long matchId) throws SQLException {
    String sql = "SELECT match_id,season_id,round_num,slot_index,red_character_id,red_player_name,"
        + "blue_character_id,blue_player_name,red_wins,blue_wins,winner_id,room_serial,start_time "
        + "FROM pvp_tournament_match WHERE match_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readTournamentMatch(rs) : null;
      }
    }
  }

  static TournamentMatch findTournamentMatchByRoom(Connection conn, int roomSerial)
      throws SQLException {
    String sql = "SELECT match_id,season_id,round_num,slot_index,red_character_id,red_player_name,"
        + "blue_character_id,blue_player_name,red_wins,blue_wins,winner_id,room_serial,start_time "
        + "FROM pvp_tournament_match WHERE room_serial=? AND winner_id=0 LIMIT 1";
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
        rs.getInt(9), rs.getInt(10), rs.getInt(11), rs.getInt(12), rs.getLong(13));
  }

  static int pairQualifiedForRound(Connection conn, int seasonId, int roundNum, long now)
      throws SQLException {
    String sql = "SELECT e.character_id, e.player_name FROM pvp_tournament_entry e "
        + "WHERE e.season_id=? AND e.state='QUALIFIED_FINALS' AND e.finals_round=? "
        + "AND NOT EXISTS (SELECT 1 FROM pvp_tournament_match m WHERE m.season_id=e.season_id "
        + "AND m.round_num=? AND (m.red_character_id=e.character_id OR m.blue_character_id=e.character_id)) "
        + "ORDER BY e.prelim_wins DESC, e.prelim_losses ASC, e.character_id ASC";
    List<QueuedOpponent> ready = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, roundNum);
      ps.setInt(3, roundNum);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ready.add(new QueuedOpponent(rs.getInt(1), rs.getString(2)));
        }
      }
    }
    int nextSlot = nextMatchSlot(conn, seasonId, roundNum);
    int created = 0;
    for (int i = 0; i + 1 < ready.size(); i += 2) {
      QueuedOpponent red = ready.get(i);
      QueuedOpponent blue = ready.get(i + 1);
      insertTournamentMatch(conn, seasonId, roundNum, nextSlot++, red, blue, now);
      created++;
    }
    if (created > 0) {
      updateScheduleRound(conn, seasonId, roundNum, now);
    }
    return created;
  }

  private static int nextMatchSlot(Connection conn, int seasonId, int roundNum) throws SQLException {
    String sql = "SELECT COALESCE(MAX(slot_index), -1) + 1 FROM pvp_tournament_match "
        + "WHERE season_id=? AND round_num=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, roundNum);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void insertTournamentMatch(
      Connection conn, int seasonId, int roundNum, int slotIndex,
      QueuedOpponent red, QueuedOpponent blue, long now) throws SQLException {
    String sql = "INSERT INTO pvp_tournament_match(season_id,round_num,slot_index,"
        + "red_character_id,red_player_name,blue_character_id,blue_player_name,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, seasonId);
      ps.setInt(2, roundNum);
      ps.setInt(3, slotIndex);
      ps.setInt(4, red.characterId());
      ps.setString(5, red.playerName());
      ps.setInt(6, blue.characterId());
      ps.setString(7, blue.playerName());
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }

  static String loadRoomMode(Connection conn, int roomSerial) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT mode FROM pvp_room WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  static RoomSnapshot loadRoomSnapshot(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT room_name,mode,battle_type,map_id,max_players,fight_end_score,"
        + "is_ranked,is_playing,red_score,blue_score FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        List<RoomMemberRow> members = loadRoomMembers(conn, roomSerial);
        return new RoomSnapshot(
            roomSerial, rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
            rs.getInt(5), rs.getInt(6), rs.getInt(7) != 0, rs.getInt(8) != 0,
            rs.getInt(9), rs.getInt(10), members);
      }
    }
  }

  private static List<RoomMemberRow> loadRoomMembers(Connection conn, int roomSerial)
      throws SQLException {
    String sql = "SELECT character_id,player_name,team,slot_index,is_ready "
        + "FROM pvp_room_member WHERE room_serial=? ORDER BY team ASC, slot_index ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      return OrderedResults.read(ps, (row, idx) -> new RoomMemberRow(
          row.getInt(1), row.getString(2), row.getInt(3), row.getInt(4), row.getInt(5) != 0));
    }
  }
}