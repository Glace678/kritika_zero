// 【模块职责】提供 L071 团本超时踢人鉴权与权威面板/待机村校验防线胶囊，阻断 C-05 团长劫持与 C-04 面板伪造。
// 【上游入口与下游输出】供 RaidInstanceService（0xD9CF/0x57F0/0xA120）接线调用；输出不可变鉴权决策与服务端权威面板快照。
// 【线程模型与不变量】无共享可变状态，线程安全；超时宽限期恒 >= 180_000ms，面板数值仅采信服务端 DB 与 session.currentStage()。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整宽限期下限或权威表映射后须同步回归 PartyRaidDungeonFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;

/**
 * L071 防线胶囊：保护团本超时踢人团长管理权与成员面板/待机村服务端权威性。
 */
public final class L071_RaidAuthzAndProfileGuard {
  public static final long DEFAULT_DISCONNECT_GRACE_MS = 180_000L;

  private L071_RaidAuthzAndProfileGuard() {}

  /** 0xD9CF 超时踢人鉴权决策结果。 */
  public record TimeoutKickDecision(boolean allowed, long effectiveGraceMs, String reason) {}

  /** 0x57F0 / 0xA120 经服务端权威清洗后的成员面板快照。 */
  public record SanitizedProfile(
      int level, long villageDps, int overPower, boolean isReady, boolean inWaiting) {}

  /**
   * 校验 0xD9CF（OP_REMOVE_TIMEOUT）请求者身份与宽限期下限。
   * 仅允许当前团长执行，且强制采用不低于 180_000ms 的服务端宽限期，拒绝客户端伪造短阈值。
   */
  public static TimeoutKickDecision authorizeTimeoutKick(
      int actorId, int leaderId, long clientThresholdMs, long serverGraceMs) {
    long effectiveGrace = Math.max(serverGraceMs, DEFAULT_DISCONNECT_GRACE_MS);
    if (actorId <= 0 || leaderId <= 0) {
      return new TimeoutKickDecision(false, effectiveGrace, "INVALID_ACTOR_OR_LEADER");
    }
    if (actorId != leaderId) {
      return new TimeoutKickDecision(false, effectiveGrace, "NON_LEADER_FORBIDDEN");
    }
    if (clientThresholdMs < 0L) {
      return new TimeoutKickDecision(false, effectiveGrace, "NEGATIVE_CLIENT_THRESHOLD");
    }
    if (clientThresholdMs > 0L && clientThresholdMs < effectiveGrace) {
      return new TimeoutKickDecision(false, effectiveGrace, "CLIENT_THRESHOLD_BELOW_GRACE");
    }
    return new TimeoutKickDecision(true, effectiveGrace, "OK");
  }

  /** 判断掉线成员在服务端权威宽限期下是否已满足超时踢出条件。 */
  public static boolean isMemberTimedOut(long logoutTimeMs, long nowMs, long effectiveGraceMs) {
    if (logoutTimeMs <= 0L) {
      return false;
    }
    long grace = Math.max(effectiveGraceMs, DEFAULT_DISCONNECT_GRACE_MS);
    return (nowMs - logoutTimeMs) >= grace;
  }

  /**
   * 清洗 0x57F0（OP_UPDATE_MEMBER_INFO）客户端面板上报。
   * 仅保留客户端 requestedReady 意图；level、overPower、villageDps 与 inWaiting 全部由服务端权威计算。
   */
  public static SanitizedProfile sanitizeProfileUpdate(
      Connection conn,
      int charId,
      String currentStage,
      String expectedWaitingVillage,
      boolean requestedReady)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    boolean inWaiting = isInExpectedWaitingVillage(currentStage, expectedWaitingVillage);
    if (charId <= 0) {
      return new SanitizedProfile(1, 0L, 0, requestedReady, inWaiting);
    }
    int authoritativeLevel = queryAuthoritativeLevel(conn, charId);
    int authoritativeOverPower = queryAuthoritativeOverPower(conn, charId);
    long authoritativeDps = queryAuthoritativeVillageDps(conn, charId);
    return new SanitizedProfile(
        authoritativeLevel, authoritativeDps, authoritativeOverPower, requestedReady, inWaiting);
  }

  /**
   * 校验 0xA120（OP_JOIN_WAITING）与 0x535F（OP_LEAVE_WAITING）待机村状态变更。
   * 加入待机村时必须位于服务端期望待机村；离开待机村始终放行以允许状态收敛。
   */
  public static boolean authorizeWaitingVillageChange(
      String currentStage, String expectedWaitingVillage, boolean joining) {
    if (!joining) {
      return true;
    }
    return isInExpectedWaitingVillage(currentStage, expectedWaitingVillage);
  }

  /** 判断角色当前所在服务端舞台是否精确匹配目标团本待机村。 */
  public static boolean isInExpectedWaitingVillage(
      String currentStage, String expectedWaitingVillage) {
    if (currentStage == null || expectedWaitingVillage == null) {
      return false;
    }
    String actual = currentStage.trim();
    String expected = expectedWaitingVillage.trim();
    if (actual.isEmpty() || expected.isEmpty()) {
      return false;
    }
    return actual.equals(expected);
  }

  private static int queryAuthoritativeLevel(Connection conn, int charId) throws SQLException {
    if (!hasTableAndColumn(conn, "game_character", "level")) {
      return 1;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT level FROM game_character WHERE id=? LIMIT 1")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 1;
        }
        return Math.max(1, rs.getInt(1));
      }
    }
  }

  private static int queryAuthoritativeOverPower(Connection conn, int charId) throws SQLException {
    if (!hasTableAndColumn(conn, "rank_combat_power", "combat_power")) {
      return 0;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT combat_power FROM rank_combat_power WHERE character_id=? LIMIT 1")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
        long clamped = Math.max(0L, rs.getLong(1));
        return (int) Math.min(Integer.MAX_VALUE, clamped);
      }
    }
  }

  private static long queryAuthoritativeVillageDps(Connection conn, int charId) throws SQLException {
    if (!hasTableAndColumn(conn, "rank_dps_record", "dps")) {
      return 0L;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT MAX(dps) FROM rank_dps_record WHERE character_id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0L;
        }
        return Math.max(0L, rs.getLong(1));
      }
    }
  }

  private static boolean hasTableAndColumn(Connection conn, String table, String column)
      throws SQLException {
    if (!tableExists(conn, table)) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + table + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean tableExists(Connection conn, String table) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
