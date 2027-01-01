/* 【模块职责】提供竞猜写事务内实时封盘裁决入口与遗留领奖桥接负方阻断守恒核销入口。
 * 【上游入口与下游输出】供 P12EconomyService:L691-L710 与 P12StockSaveBridge:L331-L356 一行接线，底层委托 L088_BettingStateGuard。
 * 【线程模型与不变量】所有数据库方法须在调用方已持有的 SQLite 写事务连接内执行；封盘后 0 成交，负方 0 入账，总池严格守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改本类后须运行 L088_BettingToctouAndBridgeTheftTest 验证 32 线程压哨与负方盗池拦截。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.redteam.guards.L088_BettingStateGuard.ClaimableTicket;

/**
 * L088 竞猜封盘 TOCTOU 与遗留桥接负方盗池防线胶囊（零外部依赖）。
 *
 * <p>直接复用 {@link L088_BettingStateGuard} 的事务内盘口态、胜负归属与奖池守恒校验，
 * 以及 {@link P12EconomyService} 原版 5% 抽水与赔率公式，为次日 1 行接线提供稳定入口。
 */
public final class L088_BettingPoolAndCloseGuard {
  private static final String ROUND_TABLE = "p12_betting_round";
  private static final String TICKET_TABLE = "p12_betting_ticket";
  private static final String JOURNAL_TABLE = "economy_double_entry_journal";

  /** 事务内实时封盘裁决快照，返回解析出的盘口 ID 与锁内重采样时间戳。 */
  public record OpenRoundVerdict(int roundId, long txNowMs) {}

  private L088_BettingPoolAndCloseGuard() {}

  /**
   * 供 {@code P12EconomyService.placeBettingStakeInTx} 1 行接线使用。
   *
   * <p>在 SQLite 写事务内部即时采样 {@code System.currentTimeMillis()} 并委托
   * {@link L088_BettingStateGuard#assertRoundOpenInTx(Connection, int, long)} 裁决，
   * 消除事务外提前采样导致的压哨 TOCTOU 漏注。
   */
  public static long assertOpenAndSampleTxNow(Connection conn, int roundId) throws SQLException {
    return assertOpenAndSampleTxNow(conn, roundId, System.currentTimeMillis());
  }

  /** 可注入锁内时钟的事务内封盘裁决入口（用于确定性测试或外部单调时钟注入）。 */
  public static long assertOpenAndSampleTxNow(Connection conn, int roundId, long txNowMs)
      throws SQLException {
    L088_BettingStateGuard.assertRoundOpenInTx(conn, roundId, txNowMs);
    return txNowMs;
  }

  /** 事务内实时封盘裁决入口，同时返回解析后的有效 {@code roundId} 与锁内时间戳。 */
  public static OpenRoundVerdict verifyOpenRoundInTx(Connection conn, int roundId)
      throws SQLException {
    return verifyOpenRoundInTx(conn, roundId, System.currentTimeMillis());
  }

  /** 可注入锁内时钟的封盘裁决入口，返回解析后的有效 {@code roundId} 与锁内时间戳。 */
  public static OpenRoundVerdict verifyOpenRoundInTx(Connection conn, int roundId, long txNowMs)
      throws SQLException {
    int resolvedRoundId = L088_BettingStateGuard.assertRoundOpenInTx(conn, roundId, txNowMs);
    return new OpenRoundVerdict(resolvedRoundId, txNowMs);
  }

  /** 遗留桥接单注单资格校验入口：直接委托 {@link L088_BettingStateGuard#assertClaimEligibleInTx}。 */
  public static ClaimableTicket assertBridgeClaimEligibleInTx(
      Connection conn, long ticketId, int characterId) throws SQLException {
    return L088_BettingStateGuard.assertClaimEligibleInTx(conn, ticketId, characterId);
  }

  /**
   * 供 {@code P12StockSaveBridge.claimBettingRewardAtomic} 第 338 行 1 行替换接线使用。
   *
   * <p>阻断负方与未结算盘口经遗留桥接退回本金抽干奖池；仅对 {@code state='SETTLED'} 且
   * {@code option_id == winning_option} 的合法赢家注单按原版抽水净赔率计算派奖，
   * 委托 {@link L088_BettingStateGuard#assertPoolConservationInTx} 验证守恒后原子核销。
   *
   * @return {@code long[] {ticketId, netPayoutGold, roundId}}，与原桥接返回协议完全兼容。
   */
  public static long[] claimWinningTicketForBridgeInTx(
      Connection conn, int characterId, long nowMillis) throws SQLException {
    if (conn == null) {
      throw new BusinessRejectionException("SQLite transaction connection is null");
    }
    if (characterId <= 0) {
      throw new BusinessRejectionException("Invalid characterId for bridge claim: " + characterId);
    }
    if (!tableExists(conn, TICKET_TABLE) || !tableExists(conn, ROUND_TABLE)) {
      throw new BusinessRejectionException("Betting tables missing for bridge claim");
    }
    long candidateTicketId = findWinningPlacedTicketIdInTx(conn, characterId);
    if (candidateTicketId <= 0L) {
      rejectIneligibleBridgeClaimInTx(conn, characterId);
    }
    ClaimableTicket claimable =
        L088_BettingStateGuard.assertClaimEligibleInTx(conn, candidateTicketId, characterId);
    long payout = computeAndVerifyBridgePayoutInTx(conn, claimable);
    long effectiveNow = nowMillis > 0L ? nowMillis : System.currentTimeMillis();
    markTicketClaimedInTx(conn, claimable.ticketId(), effectiveNow);
    return new long[] {claimable.ticketId(), payout, claimable.roundId()};
  }

  private static long findWinningPlacedTicketIdInTx(Connection conn, int characterId)
      throws SQLException {
    String sql = "SELECT t.ticket_id FROM p12_betting_ticket t"
        + " JOIN p12_betting_round r ON r.round_id = t.round_id"
        + " WHERE t.character_id = ? AND t.status = 'PLACED'"
        + " AND r.state = 'SETTLED' AND r.winning_option >= 0"
        + " AND t.option_id = r.winning_option"
        + " ORDER BY t.ticket_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void rejectIneligibleBridgeClaimInTx(Connection conn, int characterId)
      throws SQLException {
    String sql = "SELECT ticket_id FROM p12_betting_ticket"
        + " WHERE character_id = ? AND status = 'PLACED' ORDER BY ticket_id ASC LIMIT 1";
    long anyPlacedTicketId = 0L;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          anyPlacedTicketId = rs.getLong(1);
        }
      }
    }
    if (anyPlacedTicketId > 0L) {
      L088_BettingStateGuard.assertClaimEligibleInTx(conn, anyPlacedTicketId, characterId);
    }
    throw new BusinessRejectionException(
        "No eligible winning betting ticket for legacy bridge: characterId=" + characterId);
  }

  private static long computeAndVerifyBridgePayoutInTx(Connection conn, ClaimableTicket claimable)
      throws SQLException {
    long[] pools = resolveSettledPoolsInTx(conn, claimable);
    long totalPool = pools[0];
    long winPool = pools[1];
    if (totalPool <= 0L || winPool <= 0L) {
      throw new BusinessRejectionException(
          "Invalid settled pools for bridge claim: roundId=" + claimable.roundId());
    }
    long distributable = P12EconomyService.computeDistributablePool(totalPool, claimable.feeBps());
    long payout = P12EconomyService.computeTicketPayout(claimable.stake(), distributable, winPool);
    if (payout <= 0L || payout > Integer.MAX_VALUE) {
      throw new BusinessRejectionException(
          "Invalid bridge payout amount: ticketId=" + claimable.ticketId() + ", payout=" + payout);
    }
    long feeCollected = Math.subtractExact(totalPool, distributable);
    long priorPayout = queryRoundJournalPayoutInTx(conn, claimable.roundId());
    long cumulativePayout = Math.addExact(priorPayout, payout);
    L088_BettingStateGuard.assertPoolConservationInTx(
        conn, claimable.roundId(), totalPool, cumulativePayout, feeCollected, payout);
    return payout;
  }

  private static long[] resolveSettledPoolsInTx(Connection conn, ClaimableTicket claimable)
      throws SQLException {
    if (claimable.settledTotalPool() >= 0L && claimable.settledWinPool() >= 0L) {
      return new long[] {claimable.settledTotalPool(), claimable.settledWinPool()};
    }
    String sql = "SELECT COALESCE(SUM(stake), 0),"
        + " COALESCE(SUM(CASE WHEN option_id = ? THEN stake ELSE 0 END), 0)"
        + " FROM p12_betting_ticket WHERE round_id = ? AND stake > 0"
        + " AND status IN ('PLACED', 'CLAIMED', 'LOST', 'REFUNDED')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, claimable.winningOption());
      ps.setInt(2, claimable.roundId());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  private static long queryRoundJournalPayoutInTx(Connection conn, int roundId) throws SQLException {
    if (!tableExists(conn, JOURNAL_TABLE)) {
      return 0L;
    }
    String sql = "SELECT COALESCE(SUM(-delta_amount), 0) FROM economy_double_entry_journal"
        + " WHERE source_account = ? AND side = -1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, L088_BettingStateGuard.bettingPoolAccount(roundId));
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void markTicketClaimedInTx(Connection conn, long ticketId, long nowMillis)
      throws SQLException {
    String sql = "UPDATE p12_betting_ticket SET status = 'CLAIMED', updated_at = ?"
        + " WHERE ticket_id = ? AND status = 'PLACED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMillis);
      ps.setLong(2, ticketId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(
            "Betting ticket already claimed concurrently: ticketId=" + ticketId);
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
