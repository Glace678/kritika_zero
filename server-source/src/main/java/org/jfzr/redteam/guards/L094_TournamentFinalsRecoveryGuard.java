// 【模块职责】锦标赛决赛 WAITING 房断线解绑与入房存活校验自愈胶囊，解除 SETTLED 僵尸房死锁。
// 【上游入口与下游输出】供 PvpMatchService.leaveActiveRoomAtomic(L1314) 与 joinExistingFinalsRoom(L1572) 接线；读写 pvp_room、pvp_tournament_match 与 pvp_tournament_entry。
// 【线程模型与不变量】无状态 JDBC 事务工具类，严格复用调用方已开启 Connection，不自行 commit/rollback、不吞掉 SQLException；不触碰 PLAYING 房间与已 SETTLED 赛程。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 org.jfzr.loadlab.L094_TournamentFinalsRecoveryTest 验证基线复现、解绑幂等、脏绑定自愈与双人开赛。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;

public final class L094_TournamentFinalsRecoveryGuard {
  public static final String ROOM_STATE_WAITING = "WAITING";
  public static final String ROOM_STATE_PLAYING = "PLAYING";
  public static final String MATCH_STATE_SCHEDULED = "SCHEDULED";
  public static final String MATCH_STATE_IN_ROOM = "IN_ROOM";
  public static final String ENTRY_STATE_QUALIFIED_FINALS = "QUALIFIED_FINALS";

  private L094_TournamentFinalsRecoveryGuard() {}

  /**
   * 幂等解绑已结束/失效的决赛房间对应的赛程与参赛记录。
   * 仅当目标房间不再处于 WAITING/PLAYING 状态时执行，返回受影响行数总和（match + entry）。
   */
  public static int unbindSettledFinalsRoom(Connection conn, int roomSerial, long now)
      throws SQLException {
    if (conn == null || roomSerial <= 0) {
      return 0;
    }
    if (isActiveRoom(conn, roomSerial)) {
      return 0;
    }
    int matchesUnbound = unbindTournamentMatch(conn, roomSerial, now);
    int entriesUnbound = unbindTournamentEntries(conn, roomSerial, now);
    return matchesUnbound + entriesUnbound;
  }

  /**
   * 兼容别名：等价委托至 {@link #unbindSettledFinalsRoom(Connection, int, long)}。
   */
  public static int unbindSettledFinalsMatch(Connection conn, int roomSerial, long now)
      throws SQLException {
    return unbindSettledFinalsRoom(conn, roomSerial, now);
  }

  /**
   * 校验目标决赛房间当前是否仍处于可加入的 WAITING 状态（state='WAITING' 且 is_playing=0）。
   */
  public static boolean isWaitingRoomAlive(Connection conn, int roomSerial) throws SQLException {
    if (conn == null || roomSerial <= 0 || !hasTable(conn, "pvp_room")) {
      return false;
    }
    String sql = "SELECT state, is_playing FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        String state = normalize(rs.getString(1));
        int isPlaying = rs.getInt(2);
        return ROOM_STATE_WAITING.equals(state) && isPlaying == 0;
      }
    }
  }

  /**
   * 兼容别名：等价委托至 {@link #isWaitingRoomAlive(Connection, int)}。
   */
  public static boolean isRoomJoinableWaiting(Connection conn, int roomSerial) throws SQLException {
    return isWaitingRoomAlive(conn, roomSerial);
  }

  private static boolean isActiveRoom(Connection conn, int roomSerial) throws SQLException {
    if (!hasTable(conn, "pvp_room")) {
      return false;
    }
    String sql = "SELECT state FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        String state = normalize(rs.getString(1));
        return ROOM_STATE_WAITING.equals(state) || ROOM_STATE_PLAYING.equals(state);
      }
    }
  }

  private static int unbindTournamentMatch(Connection conn, int roomSerial, long now)
      throws SQLException {
    if (!hasTable(conn, "pvp_tournament_match")) {
      return 0;
    }
    String sql = "UPDATE pvp_tournament_match "
        + "SET room_serial=0, state=?, started_at=0, updated_at=? "
        + "WHERE room_serial=? AND state IN (?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, MATCH_STATE_SCHEDULED);
      ps.setLong(2, now);
      ps.setInt(3, roomSerial);
      ps.setString(4, MATCH_STATE_IN_ROOM);
      ps.setString(5, MATCH_STATE_SCHEDULED);
      return ps.executeUpdate();
    }
  }

  private static int unbindTournamentEntries(Connection conn, int roomSerial, long now)
      throws SQLException {
    if (!hasTable(conn, "pvp_tournament_entry")) {
      return 0;
    }
    String sql = "UPDATE pvp_tournament_entry SET room_serial=0, updated_at=? "
        + "WHERE room_serial=? AND state=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, roomSerial);
      ps.setString(3, ENTRY_STATE_QUALIFIED_FINALS);
      return ps.executeUpdate();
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
