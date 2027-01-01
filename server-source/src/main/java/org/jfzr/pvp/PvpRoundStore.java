// 【职责】对局开场、倒计时、结束计数与房内分队。
// 【上下游】房间主循环调用本模块，在当前事务内同步回合状态。
// 【不变量】队伍与观战成员的分类、开场条件不变。
// 【修改指引】核对回合信息、双队开始与离队后事件。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.pvp.PvpMatchStore.CountdownTally;
import org.jfzr.pvp.PvpMatchStore.RoomMeta;
import org.jfzr.pvp.PvpMatchStore.RoundState;

final class PvpRoundStore {
  private PvpRoundStore() {}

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
}
