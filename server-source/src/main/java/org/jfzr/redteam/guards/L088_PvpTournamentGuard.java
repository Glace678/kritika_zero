// 【模块职责】提供 L088 PVP 锦标赛终态防重置、事务内活跃赛季解析、决赛防二次结算与赛季领奖 CAS 守卫胶囊。
// 【上游入口与下游输出】供 PvpMatchStore、PvpMatchService、PvpPacketHandler 按 1 行接线调用，直接复用调用方 SQLite 事务连接。
// 【线程模型与不变量】无状态纯静态方法；不开启新事务、不吞异常、不修改原版 ELO/积分公式与奖金梯度。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动守卫逻辑后运行 L088_PvpBettingRankingRaceTest 与既有 PVP 回归验证。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import org.jfzr.pvp.PvpMatchService;

public final class L088_PvpTournamentGuard {
  private L088_PvpTournamentGuard() {}

  /**
   * 判定已结算房间是否允许经 OP_RETURN_ROOM 回退至 WAITING 状态。
   * 锦标赛预选赛、锦标赛决赛及任何排位房（ranked=true）一律禁止回退，仅普通自由切磋房允许返回。
   */
  public static boolean canReturnSettledRoom(String roomType, boolean ranked) {
    if (ranked) {
      return false;
    }
    if (roomType == null) {
      return true;
    }
    String normalized = roomType.trim();
    if (PvpMatchService.MODE_TOURN_PRELIM.equalsIgnoreCase(normalized)) {
      return false;
    }
    if (PvpMatchService.MODE_TOURN_FINALS.equalsIgnoreCase(normalized)) {
      return false;
    }
    return true;
  }

  /**
   * 在调用方既有事务连接内动态解析当前活跃赛季号，替代硬编码 DEFAULT_SEASON_ID=1，避免跨季胜场污染与 TOCTOU。
   */
  public static int resolveActiveSeasonInTx(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (!hasTable(conn, "pvp_season_state")) {
      return PvpMatchService.DEFAULT_SEASON_ID;
    }
    boolean hasActiveCol = hasColumn(conn, "pvp_season_state", "is_active");
    String sql = hasActiveCol
        ? "SELECT COALESCE("
            + "(SELECT season_id FROM pvp_season_state WHERE is_active=1 ORDER BY season_id DESC LIMIT 1), "
            + "(SELECT MAX(season_id) FROM pvp_season_state), ?)"
        : "SELECT COALESCE((SELECT MAX(season_id) FROM pvp_season_state), ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, PvpMatchService.DEFAULT_SEASON_ID);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return PvpMatchService.DEFAULT_SEASON_ID;
        }
        int seasonId = rs.getInt(1);
        return seasonId > 0 ? seasonId : PvpMatchService.DEFAULT_SEASON_ID;
      }
    }
  }

  /**
   * 在事务内校验指定决赛房间尚未处于已结算状态，阻断已结算决赛场次被 findFinalsMatchByRoom 二次检索与重算。
   */
  public static void assertFinalsMatchUnsettledInTx(Connection conn, int roomSerial)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (roomSerial <= 0) {
      throw new IllegalArgumentException("Invalid roomSerial: " + roomSerial);
    }
    String sql = "SELECT 1 FROM pvp_tournament_match WHERE room_serial=? AND state='SETTLED' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          throw new IllegalStateException(
              "Finals match already settled for room_serial=" + roomSerial);
        }
      }
    }
  }

  /**
   * 在事务内以防御性 CAS 条件原子标记赛季奖励已领取，强约束 season_id、character_id 与 season_reward_claimed=0。
   */
  public static boolean claimSeasonRewardCasInTx(
      Connection conn, int seasonId, int characterId, long nowMs) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (seasonId <= 0 || characterId <= 0) {
      return false;
    }
    String sql = "UPDATE pvp_player_rating SET season_reward_claimed=1, updated_at=? "
        + "WHERE season_id=? AND character_id=? AND season_reward_claimed=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setInt(2, seasonId);
      ps.setInt(3, characterId);
      return ps.executeUpdate() == 1;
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

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }
}
