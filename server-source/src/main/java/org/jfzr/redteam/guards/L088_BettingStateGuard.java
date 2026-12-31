/* 【模块职责】提供赛事竞猜事务内封盘重采样、胜负单次核销、统一奖池对账与单调序号防重放守卫。
 * 【上游入口与下游输出】供 P12EconomyService 与 P12StockSaveBridge 在 SQLite 写事务内与写封包入口挂载。
 * 【线程模型与不变量】数据库守卫要求调用方已持写事务连接；单调序号表基于无锁 CAS，保证 seq 严格递增。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 L088_PvpBettingRankingRaceTest 与 LoopG11BettingClosureRegression 验证。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

/**
 * L088 竞猜状态防线胶囊（零外部依赖）。
 *
 * <p>用于消除锁外采样时钟导致的封盘 TOCTOU、遗留桥接通道绕过盘口胜负态退款印钞，
 * 以及写封包非单调序号交替重放三类并发漏洞。
 */
public final class L088_BettingStateGuard {
  public static final String POOL_ACCOUNT_PREFIX = "betting:round:";
  private static final String ROUND_TABLE = "p12_betting_round";
  private static final String TICKET_TABLE = "p12_betting_ticket";
  private static final String JOURNAL_TABLE = "economy_double_entry_journal";

  private static final ConcurrentHashMap<Integer, AtomicLong> LAST_ACCEPTED_SEQ =
      new ConcurrentHashMap<>();

  /** 经过事务内强关联校验的合法可领奖注单快照。 */
  public record ClaimableTicket(
      long ticketId,
      int roundId,
      int characterId,
      int optionId,
      long stake,
      int winningOption,
      int feeBps,
      long settledTotalPool,
      long settledWinPool) {}

  private L088_BettingStateGuard() {}

  /** 在 SQLite 写事务内部即时重采样时钟并校验盘口处于可下注 OPEN 窗口。 */
  public static int assertRoundOpenInTx(Connection conn, int roundId) throws SQLException {
    return assertRoundOpenInTx(conn, roundId, System.currentTimeMillis());
  }

  /**
   * 在 SQLite 写事务内部校验盘口处于 OPEN 且未越过 close_at 封盘线。
   *
   * <p>要求 {@code state = 'OPEN'} 且 {@code (close_at <= 0 || txNowMs < close_at)}；
   * 禁止在无有效盘口记录时回退默认 roundId=1。
   */
  public static int assertRoundOpenInTx(Connection conn, int roundId, long txNowMs)
      throws SQLException {
    requireConnection(conn);
    if (txNowMs < 0L) {
      throw new BusinessRejectionException("Invalid transaction timestamp: " + txNowMs);
    }
    if (!tableExists(conn, ROUND_TABLE)) {
      throw new BusinessRejectionException("Betting round table missing");
    }
    String sql = roundId > 0
        ? "SELECT round_id, state, close_at FROM p12_betting_round WHERE round_id = ?"
        : "SELECT round_id, state, close_at FROM p12_betting_round ORDER BY round_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (roundId > 0) {
        ps.setInt(1, roundId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Betting round not found: " + roundId);
        }
        return validateOpenRoundRow(rs.getInt(1), rs.getString(2), rs.getLong(3), txNowMs);
      }
    }
  }

  private static int validateOpenRoundRow(
      int resolvedRoundId, String state, long closeAt, long txNowMs) {
    if (!"OPEN".equals(state)) {
      throw new BusinessRejectionException(
          "Betting round is not OPEN: roundId=" + resolvedRoundId + ", state=" + state);
    }
    if (closeAt > 0L && txNowMs >= closeAt) {
      throw new BusinessRejectionException(
          "Betting round closed by clock: roundId=" + resolvedRoundId
              + ", txNowMs=" + txNowMs + ", closeAt=" + closeAt);
    }
    return resolvedRoundId;
  }

  /**
   * 桥接与领奖通道强关联校验守卫：校验注单与盘口状态、归属、未核销状态与胜负项一致。
   *
   * <p>要求 {@code p12_betting_round.state = 'SETTLED'}、{@code ticket.status = 'PLACED'}
   * 且 {@code ticket.option_id == round.winning_option}，阻断负方借道桥接套回本金。
   */
  public static ClaimableTicket assertClaimEligibleInTx(
      Connection conn, long ticketId, int characterId) throws SQLException {
    requireConnection(conn);
    if (ticketId <= 0L || characterId <= 0) {
      throw new BusinessRejectionException(
          "Invalid claim parameters: ticketId=" + ticketId + ", characterId=" + characterId);
    }
    if (!tableExists(conn, TICKET_TABLE) || !tableExists(conn, ROUND_TABLE)) {
      throw new BusinessRejectionException("Betting tables missing for claim verification");
    }
    String sql = "SELECT t.ticket_id, t.round_id, t.character_id, t.option_id, t.stake, t.status,"
        + " r.state, r.winning_option, r.fee_bps, r.settled_total_pool, r.settled_win_pool"
        + " FROM p12_betting_ticket t"
        + " JOIN p12_betting_round r ON r.round_id = t.round_id"
        + " WHERE t.ticket_id = ? AND t.character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ticketId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(
              "Betting ticket or bound round missing: ticketId=" + ticketId);
        }
        return validateClaimRow(rs);
      }
    }
  }

  private static ClaimableTicket validateClaimRow(ResultSet rs) throws SQLException {
    long ticketId = rs.getLong(1);
    int roundId = rs.getInt(2);
    int characterId = rs.getInt(3);
    int optionId = rs.getInt(4);
    long stake = rs.getLong(5);
    String ticketStatus = rs.getString(6);
    String roundState = rs.getString(7);
    int winningOption = rs.getInt(8);
    int feeBps = rs.getInt(9);
    long settledTotalPool = rs.getLong(10);
    long settledWinPool = rs.getLong(11);
    if (!"SETTLED".equals(roundState)) {
      throw new BusinessRejectionException(
          "Betting round is not SETTLED: roundId=" + roundId + ", state=" + roundState);
    }
    if (!"PLACED".equals(ticketStatus)) {
      throw new BusinessRejectionException(
          "Betting ticket is not PLACED: ticketId=" + ticketId + ", status=" + ticketStatus);
    }
    if (stake <= 0L) {
      throw new BusinessRejectionException("Betting ticket stake invalid: " + stake);
    }
    if (winningOption < 0 || optionId != winningOption) {
      throw new BusinessRejectionException(
          "Betting ticket option lost: ticketId=" + ticketId
              + ", optionId=" + optionId + ", winningOption=" + winningOption);
    }
    return new ClaimableTicket(
        ticketId, roundId, characterId, optionId, stake,
        winningOption, feeBps, settledTotalPool, settledWinPool);
  }

  /** 返回统一的分局奖池账户名 {@code betting:round:<roundId>}，禁止回落至 {@code system:betting}。 */
  public static String bettingPoolAccount(int roundId) {
    if (roundId <= 0) {
      throw new BusinessRejectionException("Invalid betting roundId for pool account: " + roundId);
    }
    return POOL_ACCOUNT_PREFIX + roundId;
  }

  /** 在事务内查询指定分局统一奖池账户 {@code betting:round:<roundId>} 的复式账本净余额。 */
  public static long queryPoolAccountBalanceInTx(Connection conn, int roundId) throws SQLException {
    requireConnection(conn);
    String poolAccount = bettingPoolAccount(roundId);
    if (!tableExists(conn, JOURNAL_TABLE)) {
      return 0L;
    }
    String sql = "SELECT COALESCE(SUM(CASE"
        + " WHEN sink_account = ? AND side = 1 THEN delta_amount"
        + " WHEN source_account = ? AND side = -1 THEN delta_amount"
        + " ELSE 0 END), 0)"
        + " FROM economy_double_entry_journal";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, poolAccount);
      ps.setString(2, poolAccount);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  /** 校验单局投注池守恒：{@code totalPayout + feeCollected <= totalPool} 且非负无溢出。 */
  public static boolean verifyPoolConservation(
      long totalPool, long totalPayout, long feeCollected) {
    if (totalPool < 0L || totalPayout < 0L || feeCollected < 0L) {
      return false;
    }
    try {
      return Math.addExact(totalPayout, feeCollected) <= totalPool;
    } catch (ArithmeticException overflow) {
      return false;
    }
  }

  /**
   * 事务内统一奖池账户对账守卫：同时校验账面守恒与 {@code betting:round:<roundId>} 账户可兑付余额。
   */
  public static void assertPoolConservationInTx(
      Connection conn,
      int roundId,
      long totalPool,
      long cumulativePayout,
      long feeCollected,
      long pendingDisbursement)
      throws SQLException {
    requireConnection(conn);
    if (pendingDisbursement < 0L) {
      throw new BusinessRejectionException("Negative pending disbursement: " + pendingDisbursement);
    }
    if (!verifyPoolConservation(totalPool, cumulativePayout, feeCollected)) {
      throw new BusinessRejectionException(
          "Betting pool conservation violated: roundId=" + roundId
              + ", totalPool=" + totalPool
              + ", cumulativePayout=" + cumulativePayout
              + ", feeCollected=" + feeCollected);
    }
    if (pendingDisbursement == 0L || !tableExists(conn, JOURNAL_TABLE)) {
      return;
    }
    long poolBalance = queryPoolAccountBalanceInTx(conn, roundId);
    if (poolBalance < pendingDisbursement) {
      throw new BusinessRejectionException(
          "Betting pool account balance insufficient: account=" + bettingPoolAccount(roundId)
              + ", balance=" + poolBalance + ", required=" + pendingDisbursement);
    }
  }

  /**
   * 严格单调递增序号防重放守卫：仅接受 {@code seq > prev}，彻底阻断 {@code 1,2,1,2} 交替重放。
   */
  public static boolean acceptMonotonicSeq(int characterId, long seq) {
    if (characterId <= 0 || seq <= 0L) {
      return false;
    }
    AtomicLong highWater = LAST_ACCEPTED_SEQ.computeIfAbsent(characterId, ignored -> new AtomicLong(0L));
    while (true) {
      long prev = highWater.get();
      if (seq <= prev) {
        return false;
      }
      if (highWater.compareAndSet(prev, seq)) {
        return true;
      }
    }
  }

  /** 查询指定角色最近一次放行的写封包单调序号（未记录时返回 0）。 */
  public static long lastAcceptedSeq(int characterId) {
    AtomicLong slot = LAST_ACCEPTED_SEQ.get(characterId);
    return slot == null ? 0L : slot.get();
  }

  /** 清理指定角色的单调序号状态（角色下线或测试隔离使用）。 */
  public static void resetMonotonicSeq(int characterId) {
    LAST_ACCEPTED_SEQ.remove(characterId);
  }

  /** 清空全部单调序号记录（仅用于测试隔离）。 */
  public static void clearAllMonotonicSeq() {
    LAST_ACCEPTED_SEQ.clear();
  }

  private static void requireConnection(Connection conn) {
    if (conn == null) {
      throw new BusinessRejectionException("SQLite transaction connection is null");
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
