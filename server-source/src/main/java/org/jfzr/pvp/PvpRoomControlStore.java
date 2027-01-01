// 【职责】观战、出场序、房间设置、队长和成员席位操作。
// 【上下游】协议处理器在既有读写事务内调用房间控件对应的业务。
// 【不变量】同队、锁定槽位与观战模式逻辑不变。
// 【修改指引】联测排位观战、换队、调座、房主和房间配置。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import org.jfzr.pvp.PvpMatchStore.ActiveRoomInfo;
import org.jfzr.pvp.PvpMatchStore.EntrySelectOutcome;
import org.jfzr.pvp.PvpMatchStore.ListTypeOutcome;
import org.jfzr.pvp.PvpMatchStore.RoomMeta;
import org.jfzr.pvp.PvpRoomJoinStore.JoinRoomRow;
import org.jfzr.pvp.PvpRoomJoinStore.Seat;

final class PvpRoomControlStore {
  private PvpRoomControlStore() {}

  private record MemberOrderRow(int characterId, int team, int slotIndex, int entryOrder) {}

  static boolean joinWatchRoom(
      Connection conn, int roomSerial, int characterId, String playerName, long now)
      throws SQLException {
    if (roomSerial <= 0 || characterId <= 0) {
      return false;
    }
    ActiveRoomInfo room = PvpRoomJoinStore.loadActiveRoomInfo(conn, roomSerial);
    if (room == null || "SETTLED".equals(room.state()) || "DISBANDED".equals(room.state())) {
      return false;
    }
    upsertWatcher(conn, roomSerial, characterId, playerName == null ? "" : playerName, now);
    return true;
  }

  static void upsertWatcher(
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
    int roomSerial = PvpRoomJoinStore.findActiveRoom(conn, characterId);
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
    int roomSerial = PvpRoomJoinStore.findActiveRoom(conn, characterId);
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

  static boolean updateRoomInfo(
      Connection conn, int roomSerial, int actorId, String battleType, String mapId,
      int fightEndScore, String roomName, String password, Boolean isSecret, long now)
      throws SQLException {
    RoomMeta meta = PvpRoundStore.loadRoomMeta(conn, roomSerial);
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
    RoomMeta meta = PvpRoundStore.loadRoomMeta(conn, roomSerial);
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
    JoinRoomRow room = PvpRoomJoinStore.loadJoinRoomRow(conn, roomSerial);
    if (room == null || !"WAITING".equals(room.state())) {
      return new ListTypeOutcome(false, 0, 0, 0);
    }
    var members = PvpRoomJoinStore.roomSeats(conn, roomSerial);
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
    RoomMeta meta = PvpRoundStore.loadRoomMeta(conn, roomSerial);
    if (meta == null || !"WAITING".equals(meta.state()) || meta.hostId() != actorId) {
      return false;
    }
    JoinRoomRow room = PvpRoomJoinStore.loadJoinRoomRow(conn, roomSerial);
    if (room == null || slotIndex < 0 || slotIndex >= room.maxPlayers() || slotIndex >= 31) {
      return false;
    }
    int bit = 1 << slotIndex;
    boolean wantClose = closeFlag != null ? closeFlag : (room.closedMask() & bit) == 0;
    if (wantClose) {
      for (Seat s : PvpRoomJoinStore.roomSeats(conn, roomSerial)) {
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
    RoomMeta meta = PvpRoundStore.loadRoomMeta(conn, roomSerial);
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
}
