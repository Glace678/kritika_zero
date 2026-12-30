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
import java.util.List;
import java.util.Locale;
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
        + "list_type INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL DEFAULT 0, "
        + "PRIMARY KEY (room_serial, character_id))",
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
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (season_id, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_guild_siege_entry ("
        + "zone_index INTEGER NOT NULL, guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, state TEXT NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (zone_index, character_id))",
    "CREATE TABLE IF NOT EXISTS pvp_season_state ("
        + "season_id INTEGER PRIMARY KEY, is_ended INTEGER NOT NULL DEFAULT 0, "
        + "ended_at INTEGER NOT NULL DEFAULT 0)"
  };

  record RoomMeta(int hostId, String state, boolean ranked) {}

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
      String state, int maxPlayers, String password, boolean isSecret, int closedMask) {}

  static boolean joinRoom(Connection conn, int room, int owner, String name, int team) throws SQLException {
    return joinRoomDetailed(conn, room, owner, name, "", false, team).joined();
  }

  static JoinOutcome joinRoomDetailed(
      Connection conn, int room, int owner, String name, String password,
      boolean watch, int preferredTeam) throws SQLException {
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

  private static JoinRoomRow loadJoinRoomRow(Connection conn, int room) throws SQLException {
    String sql = "SELECT state, max_players, password, is_secret, closed_slots_mask "
        + "FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, room);
      try (ResultSet row = query.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        return new JoinRoomRow(row.getString(1), row.getInt(2), row.getString(3),
            row.getInt(4) != 0, row.getInt(5));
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
        + "FROM pvp_room_member WHERE room_serial=? AND list_type=0";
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
    String sql = "SELECT character_id FROM pvp_room_member WHERE room_serial=? "
        + "ORDER BY list_type ASC, character_id ASC LIMIT 1";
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
    String bt = battleType == null ? "" : battleType;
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
          + "WHERE room_serial=? AND player_name=? AND character_id<>? LIMIT 1";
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
      String sql = "SELECT character_id FROM pvp_room_member WHERE room_serial=? AND character_id=? LIMIT 1";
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

  static int returnSettledRoom(Connection conn, int characterId, long now) throws SQLException {
    int active = findActiveRoom(conn, characterId);
    if (active > 0) {
      RoomMeta meta = loadRoomMeta(conn, active);
      return meta != null && "WAITING".equals(meta.state()) ? active : 0;
    }
    String findSql = "SELECT r.room_serial FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE m.character_id=? AND r.state='SETTLED' ORDER BY r.room_serial DESC LIMIT 1";
    int settledRoom = 0;
    try (PreparedStatement ps = conn.prepareStatement(findSql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          settledRoom = rs.getInt(1);
        }
      }
    }
    if (settledRoom <= 0) {
      return 0;
    }
    try (PreparedStatement upRoom = conn.prepareStatement(
        "UPDATE pvp_room SET state='WAITING', is_playing=0, red_score=0, blue_score=0, updated_at=? "
            + "WHERE room_serial=? AND state='SETTLED'")) {
      upRoom.setLong(1, now);
      upRoom.setInt(2, settledRoom);
      if (upRoom.executeUpdate() <= 0) {
        return 0;
      }
    }
    try (PreparedStatement upMembers = conn.prepareStatement(
        "UPDATE pvp_room_member SET is_ready=0, score=0, kills=0, deaths=0 WHERE room_serial=?")) {
      upMembers.setInt(1, settledRoom);
      upMembers.executeUpdate();
    }
    return settledRoom;
  }
}