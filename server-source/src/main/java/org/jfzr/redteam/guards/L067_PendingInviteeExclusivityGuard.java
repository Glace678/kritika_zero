// 【模块职责】L067 单角色活跃与待确认受邀交易互斥守卫胶囊，封堵受邀方并发双 PENDING 会话漏洞。
// 【上游入口与下游输出】供 TradeEscrowStore.requireNoActiveTrade 与 TradeTransactionService.answerTrade 1 行委托调用；只读查询 trade_sessions 与 game_character。
// 【线程模型与不变量】无状态只读 SQL 校验，复用调用方 BEGIN IMMEDIATE 事务连接；单角色同一时刻至多参与一笔未决或活跃交易（含 PENDING 受邀态）。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改查询条件或异常语义后，须编译 server.jar 并复跑 org.jfzr.redteam.fuzz.L067_PendingInviteeDualSessionFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * L067 零冲突守卫胶囊：补齐 TradeEscrowStore.requireNoActiveTrade 遗漏的 PENDING 受邀方（partner_id=0、
 * 仅以 target_name 标识）互斥校验，同时支持在 answerTrade 应答当前邀请时排除指定 trade_id 自身。
 */
public final class L067_PendingInviteeExclusivityGuard {
  private static final String ACTIVE_PARTICIPANT_SQL =
      "SELECT 1 FROM trade_sessions "
          + "WHERE (initiator_id=? OR partner_id=?) "
          + "AND status IN ('PENDING','OPEN','FIRST_CONFIRMED') LIMIT 1";

  private static final String ACTIVE_PARTICIPANT_EXCLUDING_SQL =
      "SELECT 1 FROM trade_sessions "
          + "WHERE (initiator_id=? OR partner_id=?) "
          + "AND status IN ('PENDING','OPEN','FIRST_CONFIRMED') "
          + "AND trade_id<>? LIMIT 1";

  private static final String PENDING_INVITEE_SQL =
      "SELECT 1 FROM trade_sessions t "
          + "JOIN game_character c ON c.id=? AND c.delete_at IS NULL "
          + "WHERE t.status='PENDING' "
          + "AND TRIM(t.target_name)=TRIM(c.name) "
          + "AND TRIM(c.name)<>'' LIMIT 1";

  private static final String PENDING_INVITEE_EXCLUDING_SQL =
      "SELECT 1 FROM trade_sessions t "
          + "JOIN game_character c ON c.id=? AND c.delete_at IS NULL "
          + "WHERE t.status='PENDING' "
          + "AND TRIM(t.target_name)=TRIM(c.name) "
          + "AND TRIM(c.name)<>'' "
          + "AND t.trade_id<>? LIMIT 1";

  private L067_PendingInviteeExclusivityGuard() {}

  /**
   * 校验角色既未作为 initiator/partner 处于活跃交易中，也未作为 PENDING 邀请的受邀方存在未决邀请。
   * 调用方须在调用前确保过期 PENDING 会话已由 expireStalePendingInTx / expireStaleSessions 清理。
   */
  public static void requireNoActiveOrPendingTrade(Connection conn, long charId)
      throws SQLException {
    requireNoActiveOrPendingTrade(conn, charId, null);
  }

  /**
   * 校验角色不存在除 excludeTradeId 之外的活跃交易或 PENDING 受邀记录。
   * 当 excludeTradeId 非空时，用于 answerTrade 接受本笔邀请时排除当前 trade_id 自身。
   */
  public static void requireNoActiveOrPendingTrade(
      Connection conn, long charId, String excludeTradeId) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (charId <= 0L) {
      throw new IllegalArgumentException("Invalid character id: " + charId);
    }
    String normalizedExclude = normalizeExcludeTradeId(excludeTradeId);
    if (hasActiveParticipantTrade(conn, charId, normalizedExclude)) {
      throw new IllegalArgumentException("Character already in active trade: " + charId);
    }
    if (hasPendingInviteForCharacter(conn, charId, normalizedExclude)) {
      throw new IllegalArgumentException(
          "Character already has pending trade invite: " + charId);
    }
  }

  private static boolean hasActiveParticipantTrade(
      Connection conn, long charId, String excludeTradeId) throws SQLException {
    String sql = excludeTradeId == null ? ACTIVE_PARTICIPANT_SQL : ACTIVE_PARTICIPANT_EXCLUDING_SQL;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, charId);
      stmt.setLong(2, charId);
      if (excludeTradeId != null) {
        stmt.setString(3, excludeTradeId);
      }
      return hasAnyRow(stmt);
    }
  }

  private static boolean hasPendingInviteForCharacter(
      Connection conn, long charId, String excludeTradeId) throws SQLException {
    String sql = excludeTradeId == null ? PENDING_INVITEE_SQL : PENDING_INVITEE_EXCLUDING_SQL;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, charId);
      if (excludeTradeId != null) {
        stmt.setString(2, excludeTradeId);
      }
      return hasAnyRow(stmt);
    }
  }

  private static boolean hasAnyRow(PreparedStatement stmt) throws SQLException {
    try (ResultSet rows = stmt.executeQuery()) {
      return rows.next();
    }
  }

  private static String normalizeExcludeTradeId(String excludeTradeId) {
    if (excludeTradeId == null) {
      return null;
    }
    String trimmed = excludeTradeId.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }
}
