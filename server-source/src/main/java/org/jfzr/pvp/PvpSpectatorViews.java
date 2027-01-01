// 旁观房间与攻城结果的只读投影；查询沿用赛事现有的可见性规则。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.PvpMatchViews.SiegeResultRow;
import org.jfzr.pvp.PvpMatchViews.WatchRoomSnapshot;

final class PvpSpectatorViews {
  private PvpSpectatorViews() {}

  static List<SiegeResultRow> siegeBattleResults(P12WaveStateDao dao, int zoneIndexOrNegative) {
    if (dao == null) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_guild_siege_result")) {
        return List.of();
      }
      String sql = zoneIndexOrNegative >= 0
          ? "SELECT zone_index, guild_id, score, is_winner, state FROM pvp_guild_siege_result "
              + "WHERE zone_index=? ORDER BY score DESC, guild_id ASC"
          : "SELECT zone_index, guild_id, score, is_winner, state FROM pvp_guild_siege_result "
              + "ORDER BY zone_index ASC, score DESC, guild_id ASC";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        if (zoneIndexOrNegative >= 0) {
          ps.setInt(1, zoneIndexOrNegative);
        }
        return OrderedResults.read(ps, (row, ordinal) -> new SiegeResultRow(
            row.getInt(1), row.getLong(2), row.getInt(3), row.getInt(4) != 0, row.getString(5)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load guild siege battle results", failure);
    }
  }

  static boolean hasActiveRoomMembership(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return false;
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_room")
          || !PvpMatchService.hasTable(conn, "pvp_room_member")) {
        return false;
      }
      return PvpRoomJoinStore.findActiveRoom(conn, characterId) > 0;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to check active PvP room membership", failure);
    }
  }

  static WatchRoomSnapshot watchRoomInfo(
      P12WaveStateDao dao, int characterId, int requestedRoomSerial) {
    if (dao == null || characterId <= 0) {
      return WatchRoomSnapshot.failed();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "pvp_room")) {
        return WatchRoomSnapshot.failed();
      }
      int roomSerial = resolveWatchRoomSerial(conn, characterId, requestedRoomSerial);
      if (roomSerial <= 0 || !isRoomMemberOrWatcher(conn, roomSerial, characterId)) {
        return WatchRoomSnapshot.failed();
      }
      return loadWatchSnapshot(conn, roomSerial);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load watch room info", failure);
    }
  }

  private static int resolveWatchRoomSerial(
      Connection conn, int characterId, int requestedRoomSerial) throws SQLException {
    if (requestedRoomSerial > 0) {
      return requestedRoomSerial;
    }
    if (PvpMatchService.hasTable(conn, "pvp_room_watcher")) {
      String sql = "SELECT room_serial FROM pvp_room_watcher WHERE character_id=? "
          + "ORDER BY joined_at DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return rs.getInt(1);
          }
        }
      }
    }
    if (PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return PvpRoomJoinStore.findActiveRoom(conn, characterId);
    }
    return 0;
  }

  private static boolean isRoomMemberOrWatcher(
      Connection conn, int roomSerial, int characterId) throws SQLException {
    if (PvpMatchService.hasTable(conn, "pvp_room_watcher")) {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT 1 FROM pvp_room_watcher WHERE room_serial=? AND character_id=? LIMIT 1")) {
        ps.setInt(1, roomSerial);
        ps.setInt(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return true;
          }
        }
      }
    }
    if (!PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM pvp_room_member WHERE room_serial=? AND character_id=? LIMIT 1")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private record TeamWatchSummary(String redActive, String blueActive, int redSum, int blueSum) {}

  private static WatchRoomSnapshot loadWatchSnapshot(Connection conn, int roomSerial)
      throws SQLException {
    String roomSql = "SELECT state, red_score, blue_score, updated_at FROM pvp_room WHERE room_serial=?";
    String state;
    int redScore;
    int blueScore;
    long updatedAt;
    try (PreparedStatement ps = conn.prepareStatement(roomSql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return WatchRoomSnapshot.failed();
        }
        state = rs.getString(1);
        redScore = Math.max(0, rs.getInt(2));
        blueScore = Math.max(0, rs.getInt(3));
        updatedAt = rs.getLong(4);
      }
    }
    if ("SETTLED".equals(state) || "DISBANDED".equals(state)) {
      return WatchRoomSnapshot.failed();
    }
    TeamWatchSummary teams = loadRoomTeamSummary(conn, roomSerial);
    long sectorTime = "PLAYING".equals(state) && updatedAt > 0L
        ? Math.max(0L, (System.currentTimeMillis() - updatedAt) / 1000L)
        : 0L;
    return new WatchRoomSnapshot(true, roomSerial, teams.redActive(), teams.blueActive(),
        Math.max(redScore, teams.redSum()), Math.max(blueScore, teams.blueSum()), sectorTime);
  }

  private static TeamWatchSummary loadRoomTeamSummary(Connection conn, int roomSerial)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "pvp_room_member")) {
      return new TeamWatchSummary("", "", 0, 0);
    }
    boolean hasEntryOrder = PvpSchemaStore.hasColumn(conn, "pvp_room_member", "entry_order");
    String orderClause = hasEntryOrder
        ? "ORDER BY team ASC, CASE WHEN entry_order > 0 THEN 0 ELSE 1 END ASC, "
            + "entry_order ASC, slot_index ASC, character_id ASC"
        : "ORDER BY team ASC, slot_index ASC, character_id ASC";
    String memberSql = "SELECT team, player_name, score FROM pvp_room_member "
        + "WHERE room_serial=? " + orderClause;
    String redActive = "";
    String blueActive = "";
    int redSum = 0;
    int blueSum = 0;
    try (PreparedStatement ps = conn.prepareStatement(memberSql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int team = rs.getInt(1);
          String playerName = rs.getString(2) == null ? "" : rs.getString(2);
          int score = Math.max(0, rs.getInt(3));
          if (team == 1) {
            redSum += score;
            redActive = redActive.isEmpty() ? playerName : redActive;
          } else if (team == 2) {
            blueSum += score;
            blueActive = blueActive.isEmpty() ? playerName : blueActive;
          }
        }
      }
    }
    return new TeamWatchSummary(redActive, blueActive, redSum, blueSum);
  }
}
