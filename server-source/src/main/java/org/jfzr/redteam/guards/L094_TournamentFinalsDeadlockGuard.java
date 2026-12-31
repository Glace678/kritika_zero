// 【模块职责】锦标赛决赛 WAITING 阶段断线防死锁胶囊：空房结算时解绑赛程，入房前校验并重建失活房间。
// 【上游入口与下游输出】供 PvpMatchService.leaveActiveRoomAtomic 与 joinFinalsRoomAtomic 接线调用；操作 pvp_tournament_match 与 pvp_tournament_entry。
// 【线程模型与不变量】无状态工具类，JDBC 重载须在调用方 SQLite 写事务内执行；不干预 PLAYING 阶段正常弃权判负，不重建已 SETTLED 赛程。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 org.jfzr.loadlab.L094_TournamentFinalsDeadlockTest 验证基线与防线全场景。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;

public final class L094_TournamentFinalsDeadlockGuard {
  public static final String MODE_TOURN_FINALS = "TOURNAMENT_FINALS";
  public static final String STATE_WAITING = "WAITING";
  public static final String STATE_PLAYING = "PLAYING";
  public static final String STATE_SETTLED = "SETTLED";
  public static final String STATE_CLOSED = "CLOSED";
  public static final String MATCH_SCHEDULED = "SCHEDULED";
  public static final String MATCH_IN_ROOM = "IN_ROOM";
  public static final String ENTRY_QUALIFIED_FINALS = "QUALIFIED_FINALS";

  public enum JoinRoomAction {
    CREATE_FRESH_WAITING_ROOM,
    REUSE_WAITING_ROOM,
    UNBIND_AND_RECREATE_WAITING_ROOM,
    REUSE_OR_BLOCK_PLAYING_ROOM,
    REJECT_MATCH_SETTLED
  }

  public record DisconnectResolution(
      boolean settleRoom,
      boolean unbindFinalsMatch,
      boolean preserveForfeitPath,
      String reason) {}

  public record RebindDecision(
      JoinRoomAction action,
      int effectiveRoomSerial,
      boolean rebound,
      String reason) {
    public boolean shouldCreateFreshRoom() {
      return effectiveRoomSerial <= 0
          && (action == JoinRoomAction.CREATE_FRESH_WAITING_ROOM
              || action == JoinRoomAction.UNBIND_AND_RECREATE_WAITING_ROOM);
    }

    public boolean rejected() {
      return action == JoinRoomAction.REJECT_MATCH_SETTLED;
    }
  }

  private record MatchBinding(int roomSerial, String state) {}

  private L094_TournamentFinalsDeadlockGuard() {}

  public static DisconnectResolution resolveWaitingFinalsDisconnect(
      String mode, String roomState, int remainingMembers) {
    String normMode = normalize(mode);
    String normState = normalize(roomState);
    if (STATE_PLAYING.equals(normState)) {
      return new DisconnectResolution(false, false, true, "PLAYING_FORFEIT_PATH");
    }
    if (!STATE_WAITING.equals(normState)) {
      return new DisconnectResolution(false, false, false, "ROOM_NOT_WAITING");
    }
    if (remainingMembers > 0) {
      return new DisconnectResolution(false, false, false, "WAITING_STILL_OCCUPIED");
    }
    boolean isFinals = MODE_TOURN_FINALS.equals(normMode);
    if (!isFinals) {
      return new DisconnectResolution(true, false, false, "NON_FINALS_WAITING_EMPTY");
    }
    return new DisconnectResolution(true, true, false, "FINALS_WAITING_EMPTY_UNBIND");
  }

  public static DisconnectResolution resolveWaitingFinalsDisconnect(
      Connection conn, String mode, String roomState, int roomSerial, int remainingMembers, long now)
      throws SQLException {
    DisconnectResolution decision =
        resolveWaitingFinalsDisconnect(mode, roomState, remainingMembers);
    if (!decision.unbindFinalsMatch() || conn == null || roomSerial <= 0) {
      return decision;
    }
    unbindFinalsMatchByRoom(conn, roomSerial, now);
    unbindFinalsEntriesByRoom(conn, roomSerial, now);
    return decision;
  }

  public static RebindDecision validateOrRebindFinalsRoom(
      int boundRoomSerial, String roomState, String matchState) {
    String normMatchState = normalize(matchState);
    if (STATE_SETTLED.equals(normMatchState)) {
      return new RebindDecision(
          JoinRoomAction.REJECT_MATCH_SETTLED, boundRoomSerial, false, "MATCH_ALREADY_SETTLED");
    }
    if (boundRoomSerial <= 0) {
      return new RebindDecision(
          JoinRoomAction.CREATE_FRESH_WAITING_ROOM, 0, false, "NO_ROOM_BOUND");
    }
    String normRoomState = normalize(roomState);
    if (STATE_WAITING.equals(normRoomState)) {
      return new RebindDecision(
          JoinRoomAction.REUSE_WAITING_ROOM, boundRoomSerial, false, "WAITING_ROOM_HEALTHY");
    }
    if (STATE_PLAYING.equals(normRoomState)) {
      return new RebindDecision(
          JoinRoomAction.REUSE_OR_BLOCK_PLAYING_ROOM,
          boundRoomSerial,
          false,
          "PLAYING_ROOM_ACTIVE");
    }
    return new RebindDecision(
        JoinRoomAction.UNBIND_AND_RECREATE_WAITING_ROOM,
        0,
        true,
        staleRoomReason(normRoomState));
  }

  public static RebindDecision validateOrRebindFinalsRoom(
      Connection conn, long matchId, int seasonId, int boundRoomSerial, long now)
      throws SQLException {
    if (conn == null || matchId <= 0L) {
      return new RebindDecision(
          JoinRoomAction.REJECT_MATCH_SETTLED, 0, false, "INVALID_MATCH_CONTEXT");
    }
    MatchBinding live = loadMatchBinding(conn, matchId);
    if (live == null) {
      return new RebindDecision(
          JoinRoomAction.REJECT_MATCH_SETTLED, 0, false, "MATCH_NOT_FOUND");
    }
    int currentRoomSerial = live.roomSerial();
    String roomState = currentRoomSerial > 0 ? loadRoomState(conn, currentRoomSerial) : null;
    RebindDecision decision =
        validateOrRebindFinalsRoom(currentRoomSerial, roomState, live.state());
    if (decision.action() != JoinRoomAction.UNBIND_AND_RECREATE_WAITING_ROOM) {
      return decision;
    }
    unbindFinalsMatchById(conn, matchId, currentRoomSerial, now);
    unbindFinalsEntriesBySeasonAndRoom(conn, seasonId, currentRoomSerial, now);
    return decision;
  }

  private static String staleRoomReason(String normRoomState) {
    if (STATE_SETTLED.equals(normRoomState)) {
      return "BOUND_ROOM_SETTLED_REBIND";
    }
    if (STATE_CLOSED.equals(normRoomState)) {
      return "BOUND_ROOM_CLOSED_REBIND";
    }
    return "BOUND_ROOM_MISSING_OR_INVALID_REBIND";
  }

  private static MatchBinding loadMatchBinding(Connection conn, long matchId) throws SQLException {
    String sql = "SELECT room_serial, state FROM pvp_tournament_match WHERE match_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new MatchBinding(rs.getInt(1), rs.getString(2));
      }
    }
  }

  private static String loadRoomState(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT state FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void unbindFinalsMatchByRoom(Connection conn, int roomSerial, long now)
      throws SQLException {
    if (!hasTable(conn, "pvp_tournament_match")) {
      return;
    }
    String sql = "UPDATE pvp_tournament_match "
        + "SET room_serial=0, state=?, started_at=0, updated_at=? "
        + "WHERE room_serial=? AND state=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, MATCH_SCHEDULED);
      ps.setLong(2, now);
      ps.setInt(3, roomSerial);
      ps.setString(4, MATCH_IN_ROOM);
      ps.executeUpdate();
    }
  }

  private static void unbindFinalsMatchById(
      Connection conn, long matchId, int staleRoomSerial, long now) throws SQLException {
    if (!hasTable(conn, "pvp_tournament_match")) {
      return;
    }
    String sql = "UPDATE pvp_tournament_match "
        + "SET room_serial=0, state=?, started_at=0, updated_at=? "
        + "WHERE match_id=? AND room_serial=? AND state IN (?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, MATCH_SCHEDULED);
      ps.setLong(2, now);
      ps.setLong(3, matchId);
      ps.setInt(4, staleRoomSerial);
      ps.setString(5, MATCH_SCHEDULED);
      ps.setString(6, MATCH_IN_ROOM);
      ps.executeUpdate();
    }
  }

  private static void unbindFinalsEntriesByRoom(Connection conn, int roomSerial, long now)
      throws SQLException {
    if (!hasTable(conn, "pvp_tournament_entry")) {
      return;
    }
    String sql = "UPDATE pvp_tournament_entry SET room_serial=0, updated_at=? "
        + "WHERE room_serial=? AND state=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, roomSerial);
      ps.setString(3, ENTRY_QUALIFIED_FINALS);
      ps.executeUpdate();
    }
  }

  private static void unbindFinalsEntriesBySeasonAndRoom(
      Connection conn, int seasonId, int roomSerial, long now) throws SQLException {
    if (!hasTable(conn, "pvp_tournament_entry")) {
      return;
    }
    String sql = "UPDATE pvp_tournament_entry SET room_serial=0, updated_at=? "
        + "WHERE season_id=? AND room_serial=? AND state=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, seasonId);
      ps.setInt(3, roomSerial);
      ps.setString(4, ENTRY_QUALIFIED_FINALS);
      ps.executeUpdate();
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String normalize(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.trim().toUpperCase(Locale.ROOT);
  }
}
