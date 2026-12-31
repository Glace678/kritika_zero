/* 【模块职责】执行竞猜严格等式守恒巡检，并扫描未授权的 system:betting 遗留退本旁路分录。
 * 【上游入口与下游输出】定期巡检或测试调用 runPatrol；只读查询 p12_betting_*、l007_betting_* 与复式账本并输出告警报告。
 * 【线程模型与不变量】无状态只读巡检；仅汇总合法票据状态，任何非零守恒误差或 system:betting 出账均判定失败。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改守恒等式或旁路扫描条件后，运行 L007BettingConservationTest 验证全检出。
 */

package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;

public final class L007BettingAuditPatrol {
  public static final String LEGACY_SYSTEM_BETTING_ACCOUNT = "system:betting";
  public static final String LEGACY_TICKET_PAYOUT_KEY_PREFIX = "bet:payout:ticket:";
  private static final String VALID_STATUS_SQL =
      L007BettingConservationEngine.VALID_TICKET_STATUS_SQL;

  public record RoundConservationAudit(
      int roundId,
      String state,
      long totalStake,
      long claimed,
      long unclaimedPlanned,
      long feeTransferred,
      long dustTransferred,
      long reserveTransferred,
      long refunded,
      long roundAccountNet,
      long conservationError,
      boolean passed,
      String reason) {}

  public record LegacyBypassAlert(
      long txId,
      long timestampMs,
      String sourceAccount,
      String sinkAccount,
      long amount,
      int reasonOpcode,
      String reason) {}

  public record AuditPatrolReport(
      boolean passed,
      int roundsChecked,
      List<RoundConservationAudit> roundAudits,
      List<LegacyBypassAlert> legacyBypassAlerts,
      int violations) {}

  private record RoundMeta(int roundId, String state, int winningOption, int feeBps) {}

  private record JournalOutflows(
      long playerDisbursed, long feeTransferred, long dustTransferred, long reserveTransferred) {}

  private L007BettingAuditPatrol() {}

  public static AuditPatrolReport runPatrol(P12WaveStateDao stateDao) {
    if (stateDao == null) {
      return new AuditPatrolReport(true, 0, List.of(), List.of(), 0);
    }
    return stateDao.runRead(L007BettingAuditPatrol::runPatrol);
  }

  public static AuditPatrolReport runPatrol(Connection conn) throws SQLException {
    if (conn == null) {
      return new AuditPatrolReport(true, 0, List.of(), List.of(), 0);
    }
    List<RoundConservationAudit> roundAudits = auditFinalizedRounds(conn);
    List<LegacyBypassAlert> bypassAlerts = new ArrayList<>();
    bypassAlerts.addAll(scanLegacySystemBettingBypasses(conn));
    bypassAlerts.addAll(scanUnsettledClaimedTickets(conn));
    int violations = bypassAlerts.size();
    for (RoundConservationAudit audit : roundAudits) {
      if (!audit.passed()) {
        violations++;
      }
    }
    return new AuditPatrolReport(
        violations == 0,
        roundAudits.size(),
        List.copyOf(roundAudits),
        List.copyOf(bypassAlerts),
        violations);
  }

  public static List<LegacyBypassAlert> scanLegacySystemBettingBypasses(Connection conn)
      throws SQLException {
    if (conn == null || !TradeModels.tableExists(conn, "economy_double_entry_journal")) {
      return List.of();
    }
    boolean hasLedgerTx = TradeModels.tableExists(conn, "economy_ledger_tx");
    String sql =
        hasLedgerTx
            ? "SELECT j.tx_id, j.timestamp_ms, j.source_account, j.sink_account, -j.delta_amount,"
                + " j.reason_opcode, COALESCE(t.request_key, '')"
                + " FROM economy_double_entry_journal j"
                + " LEFT JOIN economy_ledger_tx t ON t.tx_id = j.tx_id"
                + " WHERE j.side = -1 AND (j.source_account = ? OR t.request_key LIKE ?)"
                + " ORDER BY j.tx_id ASC, j.pair_no ASC"
            : "SELECT tx_id, timestamp_ms, source_account, sink_account, -delta_amount,"
                + " reason_opcode, ''"
                + " FROM economy_double_entry_journal"
                + " WHERE source_account = ? AND side = -1"
                + " ORDER BY tx_id ASC, pair_no ASC";
    List<LegacyBypassAlert> alerts = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, LEGACY_SYSTEM_BETTING_ACCOUNT);
      if (hasLedgerTx) {
        ps.setString(2, LEGACY_TICKET_PAYOUT_KEY_PREFIX + "%");
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String sourceAccount = rs.getString(3);
          String requestKey = rs.getString(7);
          String reason = buildBypassReason(sourceAccount, requestKey);
          alerts.add(
              new LegacyBypassAlert(
                  rs.getLong(1),
                  rs.getLong(2),
                  sourceAccount,
                  rs.getString(4),
                  rs.getLong(5),
                  rs.getInt(6),
                  reason));
        }
      }
    }
    return alerts;
  }

  private static String buildBypassReason(String sourceAccount, String requestKey) {
    if (LEGACY_SYSTEM_BETTING_ACCOUNT.equals(sourceAccount)) {
      return "Unauthorized system:betting refund bypass (legacy P12StockSaveBridge.claimBettingRewardAtomic)";
    }
    return "Unauthorized "
        + requestKey
        + " refund bypass (legacy P12StockSaveBridge.claimBettingRewardAtomic)";
  }

  public static List<LegacyBypassAlert> scanUnsettledClaimedTickets(Connection conn)
      throws SQLException {
    if (conn == null || !TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return List.of();
    }
    boolean hasRounds = TradeModels.tableExists(conn, "p12_betting_round");
    String sql =
        hasRounds
            ? "SELECT t.ticket_id, t.updated_at, t.character_id, t.stake, t.round_id, r.state"
                + " FROM p12_betting_ticket t"
                + " LEFT JOIN p12_betting_round r ON r.round_id = t.round_id"
                + " WHERE t.status IN ('CLAIMED', 'REFUNDED')"
                + " AND (r.round_id IS NULL OR r.state NOT IN ('SETTLED', 'VOID'))"
                + " ORDER BY t.ticket_id ASC"
            : "SELECT ticket_id, updated_at, character_id, stake, round_id, NULL"
                + " FROM p12_betting_ticket"
                + " WHERE status IN ('CLAIMED', 'REFUNDED')"
                + " ORDER BY ticket_id ASC";
    List<LegacyBypassAlert> alerts = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        int ticketRoundId = rs.getInt(5);
        String roundState = rs.getString(6);
        String poolAccount =
            ticketRoundId > 0
                ? L007BettingConservationEngine.bettingPoolAccount(ticketRoundId)
                : ("betting:round:" + ticketRoundId);
        String reason =
            roundState == null
                ? ("Orphan claimed/refunded ticket with missing round_id=" + ticketRoundId)
                : ("Ticket claimed/refunded while round state=" + roundState);
        alerts.add(
            new LegacyBypassAlert(
                rs.getLong(1),
                rs.getLong(2),
                poolAccount,
                "character:" + rs.getInt(3),
                rs.getLong(4),
                0,
                reason));
      }
    }
    return alerts;
  }

  private static List<RoundConservationAudit> auditFinalizedRounds(Connection conn)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_round")
        || !TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return List.of();
    }
    List<RoundMeta> rounds = loadFinalizedRounds(conn);
    List<RoundConservationAudit> out = new ArrayList<>(rounds.size());
    for (RoundMeta round : rounds) {
      out.add(auditSingleRound(conn, round));
    }
    return out;
  }

  private static RoundConservationAudit auditSingleRound(Connection conn, RoundMeta round)
      throws SQLException {
    long[] validPools = queryValidTicketPools(conn, round.roundId(), round.winningOption());
    long totalStake = validPools[0];
    long winningPool = validPools[1];
    boolean refundRound = "VOID".equals(round.state()) || winningPool == 0L;
    JournalOutflows outflows = queryRoundJournalOutflows(conn, round.roundId());
    long claimed = refundRound ? 0L : outflows.playerDisbursed();
    long refunded = refundRound ? outflows.playerDisbursed() : 0L;
    long unclaimedPlanned = queryUnclaimedPlanned(conn, round, totalStake, winningPool, refundRound);
    long roundAccountNet =
        L007BettingConservationEngine.queryPoolAccountBalance(conn, round.roundId());
    long accounted =
        sumExact(
            claimed,
            unclaimedPlanned,
            outflows.feeTransferred(),
            outflows.dustTransferred(),
            outflows.reserveTransferred(),
            refunded);
    long conservationError = Math.subtractExact(totalStake, accounted);
    boolean netMatchesUnclaimed = roundAccountNet == unclaimedPlanned;
    boolean passed = conservationError == 0L && netMatchesUnclaimed;
    String reason = buildAuditReason(passed, conservationError, roundAccountNet, unclaimedPlanned);
    return new RoundConservationAudit(
        round.roundId(),
        round.state(),
        totalStake,
        claimed,
        unclaimedPlanned,
        outflows.feeTransferred(),
        outflows.dustTransferred(),
        outflows.reserveTransferred(),
        refunded,
        roundAccountNet,
        conservationError,
        passed,
        reason);
  }

  private static List<RoundMeta> loadFinalizedRounds(Connection conn) throws SQLException {
    String sql =
        "SELECT round_id, state, winning_option, fee_bps FROM p12_betting_round"
            + " WHERE state IN ('SETTLED', 'VOID') ORDER BY round_id ASC";
    List<RoundMeta> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        out.add(new RoundMeta(rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4)));
      }
    }
    return out;
  }

  private static long[] queryValidTicketPools(Connection conn, int roundId, int winOption)
      throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(stake), 0),"
            + " COALESCE(SUM(CASE WHEN option_id = ? THEN stake ELSE 0 END), 0)"
            + " FROM p12_betting_ticket"
            + " WHERE round_id = ? AND stake > 0 AND status IN "
            + VALID_STATUS_SQL;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, winOption);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  private static JournalOutflows queryRoundJournalOutflows(Connection conn, int roundId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "economy_double_entry_journal")) {
      return new JournalOutflows(0L, 0L, 0L, 0L);
    }
    String sql =
        "SELECT sink_account, COALESCE(SUM(-delta_amount), 0)"
            + " FROM economy_double_entry_journal"
            + " WHERE source_account = ? AND side = -1"
            + " GROUP BY sink_account";
    long playerDisbursed = 0L;
    long feeTransferred = 0L;
    long dustTransferred = 0L;
    long reserveTransferred = 0L;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, L007BettingConservationEngine.bettingPoolAccount(roundId));
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String sink = rs.getString(1);
          long amount = rs.getLong(2);
          if (L007BettingConservationEngine.SYSTEM_BETTING_FEE_ACCOUNT.equals(sink)) {
            feeTransferred = Math.addExact(feeTransferred, amount);
          } else if (L007BettingConservationEngine.SYSTEM_BETTING_DUST_ACCOUNT.equals(sink)) {
            dustTransferred = Math.addExact(dustTransferred, amount);
          } else if (L007BettingConservationEngine.SYSTEM_BETTING_RESERVE_ACCOUNT.equals(sink)) {
            reserveTransferred = Math.addExact(reserveTransferred, amount);
          } else if (sink.startsWith("character:")
              || sink.startsWith("escrow:mail:")
              || sink.startsWith("mail:character:")) {
            playerDisbursed = Math.addExact(playerDisbursed, amount);
          }
        }
      }
    }
    return new JournalOutflows(
        playerDisbursed, feeTransferred, dustTransferred, reserveTransferred);
  }

  private static long queryUnclaimedPlanned(
      Connection conn, RoundMeta round, long totalStake, long winningPool, boolean refundRound)
      throws SQLException {
    if (TradeModels.tableExists(conn, "l007_betting_ticket_payout")
        && hasL007TicketPlans(conn, round.roundId())) {
      return queryL007UnclaimedPlanned(conn, round.roundId());
    }
    return computeFallbackUnclaimedPlanned(conn, round, totalStake, winningPool, refundRound);
  }

  private static boolean hasL007TicketPlans(Connection conn, int roundId) throws SQLException {
    String sql = "SELECT 1 FROM l007_betting_ticket_payout WHERE round_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long queryL007UnclaimedPlanned(Connection conn, int roundId) throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(p.planned_payout + p.planned_refund), 0)"
            + " FROM p12_betting_ticket t"
            + " JOIN l007_betting_ticket_payout p ON p.ticket_id = t.ticket_id"
            + " WHERE t.round_id = ? AND t.status = 'PLACED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long computeFallbackUnclaimedPlanned(
      Connection conn, RoundMeta round, long totalStake, long winningPool, boolean refundRound)
      throws SQLException {
    String sql =
        "SELECT option_id, stake FROM p12_betting_ticket"
            + " WHERE round_id = ? AND stake > 0 AND status = 'PLACED'";
    long distributable =
        L007BettingOddsAndOptionGuard.computeDistributablePool(totalStake, round.feeBps());
    long total = 0L;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, round.roundId());
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int opt = rs.getInt(1);
          long stake = rs.getLong(2);
          if (refundRound) {
            total = Math.addExact(total, stake);
          } else if (opt == round.winningOption() && winningPool > 0L) {
            long payout =
                L007BettingOddsAndOptionGuard.computeCappedTicketPayout(
                        stake,
                        distributable,
                        winningPool,
                        L007BettingOddsAndOptionGuard.DEFAULT_MAX_ODDS_BPS)
                    .cappedPayout();
            total = Math.addExact(total, payout);
          }
        }
      }
    }
    return total;
  }

  private static long sumExact(long... values) {
    long total = 0L;
    for (long value : values) {
      total = Math.addExact(total, value);
    }
    return total;
  }

  private static String buildAuditReason(
      boolean passed, long conservationError, long roundAccountNet, long unclaimedPlanned) {
    if (passed) {
      return "OK";
    }
    if (conservationError != 0L) {
      return "Conservation equation mismatch: error=" + conservationError;
    }
    return "Pool account net mismatch: roundAccountNet="
        + roundAccountNet
        + ", unclaimedPlanned="
        + unclaimedPlanned;
  }
}
