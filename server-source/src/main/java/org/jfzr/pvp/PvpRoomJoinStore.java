// 【职责】建房、选座、加入、离席和队长递补。
// 【上下游】对战房间服务用同一个连接读取房间与成员。
// 【不变量】已有成员状态、槽位、组队与平衡策略保持不变。
// 【修改指引】验证单人试炼、多人房、队长离开及重新进入。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.BitSet;
import java.util.List;
import org.jfzr.pvp.PvpMatchStore.ActiveRoomInfo;
import org.jfzr.pvp.PvpMatchStore.JoinOutcome;

final class PvpRoomJoinStore {
  private PvpRoomJoinStore() {}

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

  record Seat(int owner, int team, int slot, int listType) {}

  record JoinRoomRow(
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
    long accountId = PvpMatchmakingStore.resolveAccountId(conn, owner);
    if (accountId > 0L && PvpMatchmakingStore.hasSameAccountInRoom(conn, room, owner, accountId)) {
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

  static JoinRoomRow loadJoinRoomRow(Connection conn, int room) throws SQLException {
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

  static List<Seat> roomSeats(Connection conn, int room) throws SQLException {
    String sql = "SELECT character_id, team, slot_index, list_type FROM pvp_room_member WHERE room_serial=?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, room);
      return OrderedResults.read(
          query, (row, pos) -> new Seat(row.getInt(1), row.getInt(2), row.getInt(3), row.getInt(4)));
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
}
