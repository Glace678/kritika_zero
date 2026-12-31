/* 【模块职责】提供 L007 竞猜表结构初始化、角色钱包 CAS 与快照/注单 SQLite 持久化辅助方法。
 * 【上游入口与下游输出】仅由同包 L007BettingConservationEngine 与 L007BettingAuditPatrol 在事务内调用。
 * 【线程模型与不变量】不自行提交事务；所有余额与系统科目更新严格保持非负或有界增量。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或余额查询后，运行 L007BettingConservationTest 复测守恒等式。
 */

package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l007.L007BettingConservationEngine.SettlementSnapshot;

final class L007BettingLedgerStore {
  private static final String SYSTEM_BALANCE_SQL =
      "INSERT INTO economy_system_account(account, asset, balance) VALUES (?, ?, ?) "
          + "ON CONFLICT(account, asset) DO UPDATE SET balance = balance + excluded.balance "
          + "RETURNING balance";

  record TicketRow(long ticketId, int characterId, int optionId, long stake) {}

  record PlannedTicket(long ticketId, int characterId, long payout, long refund) {}

  record RoundSettleRow(String state, int feeBps, long closeAt) {}

  private L007BettingLedgerStore() {}

  static void ensureSchemaInTx(Connection conn) throws SQLException {
    L007BettingOddsAndOptionGuard.ensureSchemaInTx(conn);
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_betting_round ("
              + "round_id INTEGER PRIMARY KEY, state TEXT NOT NULL,"
              + " winning_option INTEGER NOT NULL DEFAULT -1,"
              + " win_player_name TEXT NOT NULL DEFAULT '',"
              + " fee_bps INTEGER NOT NULL DEFAULT 0,"
              + " close_at INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,"
              + " settled_total_pool INTEGER NOT NULL DEFAULT -1,"
              + " settled_win_pool INTEGER NOT NULL DEFAULT -1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS l007_betting_settlement_snapshot ("
              + "round_id INTEGER PRIMARY KEY, mode TEXT NOT NULL,"
              + " winning_option INTEGER NOT NULL, fee_bps INTEGER NOT NULL,"
              + " max_odds_bps INTEGER NOT NULL, total_pool INTEGER NOT NULL,"
              + " winning_pool INTEGER NOT NULL, distributable_pool INTEGER NOT NULL,"
              + " fee_collected INTEGER NOT NULL, planned_total_payout INTEGER NOT NULL,"
              + " planned_total_refund INTEGER NOT NULL, rounding_dust INTEGER NOT NULL,"
              + " odds_cap_reserve INTEGER NOT NULL, settled_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS l007_betting_ticket_payout ("
              + "ticket_id INTEGER PRIMARY KEY, round_id INTEGER NOT NULL,"
              + " character_id INTEGER NOT NULL, planned_payout INTEGER NOT NULL,"
              + " planned_refund INTEGER NOT NULL)");
    }
  }

  static void insertOpenRound(
      Connection conn, int roundId, int feeBps, long closeAtMillis, long openAtMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_betting_round("
            + "round_id, state, winning_option, win_player_name, fee_bps, close_at, updated_at)"
            + " VALUES (?, 'OPEN', -1, '', ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      ps.setInt(2, feeBps);
      ps.setLong(3, closeAtMillis);
      ps.setLong(4, openAtMillis);
      ps.executeUpdate();
    }
  }

  static RoundSettleRow loadRoundForSettle(Connection conn, int roundId) throws SQLException {
    String sql = "SELECT state, fee_bps, close_at FROM p12_betting_round WHERE round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Unknown betting round: " + roundId);
        }
        return new RoundSettleRow(rs.getString(1), rs.getInt(2), rs.getLong(3));
      }
    }
  }

  static void closeOpenRoundIfDue(Connection conn, int roundId, long now) throws SQLException {
    String sql =
        "UPDATE p12_betting_round SET state = 'CLOSED', updated_at = ?"
            + " WHERE round_id = ? AND state = 'OPEN' AND close_at > 0 AND close_at <= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, roundId);
      ps.setLong(3, now);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Cannot close round before close_at: " + roundId);
      }
    }
  }

  static void finalizeVoidRefundingIfEmpty(Connection conn, int roundId, long now)
      throws SQLException {
    String countSql =
        "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = ? AND status = 'PLACED'";
    try (PreparedStatement ps = conn.prepareStatement(countSql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getInt(1) > 0) {
          return;
        }
      }
    }
    String updateSql =
        "UPDATE p12_betting_round SET state = 'VOID', updated_at = ?"
            + " WHERE round_id = ? AND state = 'VOID_REFUNDING'";
    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
      ps.setLong(1, now);
      ps.setInt(2, roundId);
      ps.executeUpdate();
    }
  }

  static void writeSettlementRecords(
      Connection conn,
      SettlementSnapshot s,
      String winPlayer,
      List<PlannedTicket> plan,
      long now)
      throws SQLException {
    boolean isSettled = "SETTLED".equals(s.mode());
    String updateRound =
        isSettled
            ? "UPDATE p12_betting_round SET state = ?, winning_option = ?, win_player_name = ?,"
                + " settled_total_pool = ?, settled_win_pool = ?, updated_at = ?"
                + " WHERE round_id = ? AND state = 'CLOSED' AND close_at > 0 AND close_at <= ?"
            : "UPDATE p12_betting_round SET state = ?, winning_option = ?, win_player_name = ?,"
                + " settled_total_pool = ?, settled_win_pool = ?, updated_at = ?"
                + " WHERE round_id = ? AND state IN ('OPEN','CLOSED')";
    try (PreparedStatement ps = conn.prepareStatement(updateRound)) {
      ps.setString(1, s.mode());
      ps.setInt(2, s.winningOption());
      ps.setString(3, winPlayer == null ? "" : winPlayer);
      ps.setLong(4, s.totalPool());
      ps.setLong(5, s.winningPool());
      ps.setLong(6, now);
      ps.setInt(7, s.roundId());
      if (isSettled) {
        ps.setLong(8, now);
      }
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Round cannot be settled: " + s.roundId());
      }
    }
    insertSnapshotRow(conn, s, now);
    insertTicketPayoutRows(conn, s.roundId(), plan);
  }

  static void markTicketStatus(Connection conn, long ticketId, String nextStatus, long now)
      throws SQLException {
    String sql =
        "UPDATE p12_betting_ticket SET status = ?, updated_at = ? "
            + "WHERE ticket_id = ? AND status = 'PLACED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, nextStatus);
      ps.setLong(2, now);
      ps.setLong(3, ticketId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent ticket claim detected: " + ticketId);
      }
    }
  }

  static List<PlannedTicket> loadPendingCharacterPlans(
      Connection conn, int roundId, int characterId, boolean isVoid) throws SQLException {
    if (TradeModels.tableExists(conn, "l007_betting_ticket_payout")) {
      List<PlannedTicket> planned = queryPlannedTickets(conn, roundId, characterId);
      if (!planned.isEmpty() || !isVoid) {
        return planned;
      }
    } else if (!isVoid) {
      return List.of();
    }
    return queryFallbackVoidTickets(conn, roundId, characterId);
  }

  private static List<PlannedTicket> queryPlannedTickets(
      Connection conn, int roundId, int characterId) throws SQLException {
    String sql =
        "SELECT t.ticket_id, t.character_id, p.planned_payout, p.planned_refund"
            + " FROM p12_betting_ticket t"
            + " JOIN l007_betting_ticket_payout p ON p.ticket_id = t.ticket_id"
            + " WHERE t.round_id = ? AND t.character_id = ? AND t.status = 'PLACED'"
            + " ORDER BY t.ticket_id ASC";
    List<PlannedTicket> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new PlannedTicket(rs.getLong(1), rs.getInt(2), rs.getLong(3), rs.getLong(4)));
        }
      }
    }
    return out;
  }

  private static List<PlannedTicket> queryFallbackVoidTickets(
      Connection conn, int roundId, int characterId) throws SQLException {
    String sql =
        "SELECT ticket_id, character_id, stake FROM p12_betting_ticket"
            + " WHERE round_id = ? AND character_id = ? AND status = 'PLACED' AND stake > 0"
            + " ORDER BY ticket_id ASC";
    List<PlannedTicket> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new PlannedTicket(rs.getLong(1), rs.getInt(2), 0L, rs.getLong(3)));
        }
      }
    }
    return out;
  }

  static List<TicketRow> loadPlacedTickets(Connection conn, int roundId) throws SQLException {
    String sql =
        "SELECT ticket_id, character_id, option_id, stake FROM p12_betting_ticket"
            + " WHERE round_id = ? AND stake > 0 AND status = 'PLACED' ORDER BY ticket_id ASC";
    List<TicketRow> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new TicketRow(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getLong(4)));
        }
      }
    }
    return out;
  }

  static void assertRoundOpenForBet(Connection conn, int roundId, long now) throws SQLException {
    String sql = "SELECT state, close_at FROM p12_betting_round WHERE round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Unknown betting round: " + roundId);
        }
        String state = rs.getString(1);
        long closeAt = rs.getLong(2);
        if (!"OPEN".equals(state) || closeAt <= 0L || now >= closeAt) {
          throw new BusinessRejectionException("Betting round is not open: " + roundId);
        }
      }
    }
  }

  static int loadOpenOrClosedFeeBps(Connection conn, int roundId) throws SQLException {
    String sql = "SELECT state, fee_bps FROM p12_betting_round WHERE round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Unknown betting round: " + roundId);
        }
        String state = rs.getString(1);
        if (!"OPEN".equals(state) && !"CLOSED".equals(state)) {
          throw new BusinessRejectionException("Round already finalized: " + roundId);
        }
        return rs.getInt(2);
      }
    }
  }

  static String loadRoundState(Connection conn, int roundId) throws SQLException {
    String sql = "SELECT state FROM p12_betting_round WHERE round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  static int countCharacterValidTickets(Connection conn, int characterId, int roundId)
      throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM p12_betting_ticket"
            + " WHERE character_id = ? AND round_id = ? AND stake > 0 AND status IN "
            + L007BettingConservationEngine.VALID_TICKET_STATUS_SQL;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static long insertTicket(
      Connection conn, int characterId, int roundId, int optionId, long stake, long now)
      throws SQLException {
    String sql =
        "INSERT INTO p12_betting_ticket(character_id, round_id, option_id, stake, status, updated_at)"
            + " VALUES (?, ?, ?, ?, 'PLACED', ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      ps.setInt(3, optionId);
      ps.setLong(4, stake);
      ps.setLong(5, now);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        if (!keys.next()) {
          throw new BusinessRejectionException("Failed to generate betting ticket id");
        }
        return keys.getLong(1);
      }
    }
  }

  static long readCharacterGold(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT gold FROM game_character WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Unknown character: " + characterId);
        }
        return rs.getLong(1);
      }
    }
  }

  static long adjustCharacterGold(Connection conn, int characterId, long delta) throws SQLException {
    long current = readCharacterGold(conn, characterId);
    long next = Math.addExact(current, delta);
    if (next < 0L || next > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Character gold out of bounds");
    }
    String sql = "UPDATE game_character SET gold = ? WHERE id = ? AND gold = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, next);
      ps.setInt(2, characterId);
      ps.setLong(3, current);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent wallet modification");
      }
    }
    return next;
  }

  static long creditSystemAccount(Connection conn, String account, long delta) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SYSTEM_BALANCE_SQL)) {
      ps.setString(1, account);
      ps.setString(2, "GOLD");
      ps.setLong(3, delta);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Failed to update system account " + account);
        }
        return rs.getLong(1);
      }
    }
  }

  static long queryAccountBalance(Connection conn, String account) throws SQLException {
    if (!TradeModels.tableExists(conn, "economy_double_entry_journal")) {
      return 0L;
    }
    String sql =
        "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
            + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, account);
      ps.setString(2, account);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void insertSnapshotRow(Connection conn, SettlementSnapshot s, long now)
      throws SQLException {
    String sql =
        "INSERT INTO l007_betting_settlement_snapshot("
            + "round_id, mode, winning_option, fee_bps, max_odds_bps, total_pool, winning_pool,"
            + " distributable_pool, fee_collected, planned_total_payout, planned_total_refund,"
            + " rounding_dust, odds_cap_reserve, settled_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, s.roundId());
      ps.setString(2, s.mode());
      ps.setInt(3, s.winningOption());
      ps.setInt(4, s.feeBps());
      ps.setLong(5, s.maxOddsBps());
      ps.setLong(6, s.totalPool());
      ps.setLong(7, s.winningPool());
      ps.setLong(8, s.distributablePool());
      ps.setLong(9, s.feeCollected());
      ps.setLong(10, s.plannedTotalPayout());
      ps.setLong(11, s.plannedTotalRefund());
      ps.setLong(12, s.roundingDust());
      ps.setLong(13, s.oddsCapReserve());
      ps.setLong(14, now);
      ps.executeUpdate();
    }
  }

  private static void insertTicketPayoutRows(
      Connection conn, int roundId, List<PlannedTicket> plan) throws SQLException {
    String sql =
        "INSERT INTO l007_betting_ticket_payout("
            + "ticket_id, round_id, character_id, planned_payout, planned_refund)"
            + " VALUES (?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (PlannedTicket item : plan) {
        ps.setLong(1, item.ticketId());
        ps.setInt(2, roundId);
        ps.setInt(3, item.characterId());
        ps.setLong(4, item.payout());
        ps.setLong(5, item.refund());
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }
}
