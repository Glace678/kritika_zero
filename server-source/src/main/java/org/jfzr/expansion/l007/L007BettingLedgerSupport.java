/* 【模块职责】提供 L007 竞猜轮次查询、注单流局退款与复式账本入账的底层 SQLite 辅助方法。
 * 【上游入口与下游输出】仅由 L007BettingLifecycleEngine 在单写/只读事务内调用，操作 p12_betting_* 与复式账本。
 * 【线程模型与不变量】所有方法均在调用方事务连接上执行；流局退款必须匹配奖池余额并使用独立幂等键。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更账本或钱包更新后运行 L007BettingLifecycleTest 核对资金守恒。
 */

package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.expansion.l007.L007BettingLifecycleEngine.RoundStateSnapshot;
import org.jfzr.feature.P12EconomyService;

final class L007BettingLedgerSupport {
  private L007BettingLedgerSupport() {}

  static void ensureRoundTable(P12WaveStateDao stateDao) {
    L007BettingStore.ensureRoundSchema(stateDao);
  }

  static boolean hasDueOpenRoundsInTx(Connection conn, long nowMillis) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_round")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p12_betting_round"
            + " WHERE state = 'OPEN' AND close_at > 0 AND close_at <= ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMillis);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static RoundStateSnapshot loadRoundInTx(Connection conn, int roundId) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_round")) {
      return null;
    }
    String sql =
        "SELECT round_id, state, winning_option, win_player_name, fee_bps, close_at,"
            + " settled_total_pool, settled_win_pool FROM p12_betting_round WHERE round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RoundStateSnapshot(
            rs.getInt(1),
            rs.getString(2),
            rs.getInt(3),
            rs.getString(4),
            rs.getInt(5),
            rs.getLong(6),
            rs.getLong(7),
            rs.getLong(8));
      }
    }
  }

  static int countRoundTicketsInTx(Connection conn, int roundId) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return 0;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = ?")) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static int countPendingTicketsInTx(Connection conn, int roundId) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return 0;
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT COUNT(*) FROM p12_betting_ticket"
                + " WHERE round_id = ? AND status = 'PLACED' AND stake > 0")) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static long[] readPendingPoolsInTx(Connection conn, int roundId, int winOption)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return new long[] {0L, 0L};
    }
    String sql =
        "SELECT COALESCE(SUM(stake),0),"
            + " COALESCE(SUM(CASE WHEN option_id = ? THEN stake ELSE 0 END),0)"
            + " FROM p12_betting_ticket WHERE round_id = ? AND stake > 0 AND status = 'PLACED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, winOption);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  static List<Integer> listPendingBettorsInTx(Connection conn, int roundId, int optionFilter)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return List.of();
    }
    String sql =
        optionFilter >= 0
            ? "SELECT DISTINCT character_id FROM p12_betting_ticket"
                + " WHERE round_id = ? AND status = 'PLACED' AND stake > 0 AND option_id = ?"
                + " ORDER BY character_id ASC"
            : "SELECT DISTINCT character_id FROM p12_betting_ticket"
                + " WHERE round_id = ? AND status = 'PLACED' AND stake > 0"
                + " ORDER BY character_id ASC";
    List<Integer> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      if (optionFilter >= 0) {
        ps.setInt(2, optionFilter);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getInt(1));
        }
      }
    }
    return Collections.unmodifiableList(out);
  }

  static long markCharacterTicketsRefundedInTx(
      Connection conn, int roundId, int characterId, long nowMillis) throws SQLException {
    List<long[]> tickets = new ArrayList<>();
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT ticket_id, stake FROM p12_betting_ticket"
                + " WHERE round_id = ? AND character_id = ? AND status = 'PLACED' AND stake > 0"
                + " ORDER BY ticket_id ASC")) {
      ps.setInt(1, roundId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          tickets.add(new long[] {rs.getLong(1), rs.getLong(2)});
        }
      }
    }
    long total = 0L;
    try (PreparedStatement up =
        conn.prepareStatement(
            "UPDATE p12_betting_ticket SET status = 'REFUNDED', updated_at = ?"
                + " WHERE ticket_id = ? AND status = 'PLACED'")) {
      for (long[] ticket : tickets) {
        up.setLong(1, nowMillis);
        up.setLong(2, ticket[0]);
        if (up.executeUpdate() == 1) {
          total = Math.addExact(total, ticket[1]);
        }
      }
    }
    return total;
  }

  static void disburseVoidRefundInTx(
      Connection conn, int roundId, int characterId, long refundAmount) throws SQLException {
    String poolAccount = "betting:round:" + roundId;
    long poolBalance = 0L;
    UnifiedGameLedgerRepository ledger = null;
    if (UnifiedGameLedgerRepository.enabled()) {
      poolBalance = queryBettingPoolBalanceInTx(conn, poolAccount);
      if (poolBalance < refundAmount) {
        throw new BusinessRejectionException(
            "Betting pool balance insufficient for void refund: roundId=" + roundId
                + ", poolBalance=" + poolBalance + ", refund=" + refundAmount);
      }
      String idemKey = L007BettingLifecycleEngine.voidRefundIdemKey(roundId, characterId);
      ledger = new UnifiedGameLedgerRepository(conn, P12EconomyService.OP_BETTING_REWARD, idemKey);
    }
    long[] wallet = readWalletInTx(conn, characterId);
    if (refundAmount <= (long) Integer.MAX_VALUE - wallet[0]) {
      long nextGold = creditWalletGoldInTx(conn, characterId, wallet[0], wallet[1], refundAmount);
      if (ledger != null) {
        ledger.transfer(
            poolAccount,
            UnifiedGameLedgerRepository.player(characterId),
            "GOLD",
            0L,
            refundAmount,
            poolBalance - refundAmount,
            nextGold);
      }
      return;
    }
    disburseOverflowRefundByMailInTx(
        conn, ledger, poolAccount, poolBalance, roundId, characterId, refundAmount);
  }

  private static void disburseOverflowRefundByMailInTx(
      Connection conn,
      UnifiedGameLedgerRepository ledger,
      String poolAccount,
      long poolBalance,
      int roundId,
      int characterId,
      long refundAmount)
      throws SQLException {
    long remaining = refundAmount;
    long currentPool = poolBalance;
    int part = 0;
    while (remaining > 0L) {
      int chunk = (int) Math.min(remaining, (long) Integer.MAX_VALUE);
      part++;
      String sourceKey = L007BettingLifecycleEngine.voidRefundIdemKey(roundId, characterId) + ":" + part;
      long mailId =
          MailService.deliverCurrencyMail(
              conn,
              characterId,
              sourceKey,
              "竞猜流局全额退款",
              "赛事竞猜流局，您的注额因钱包余额接近上限已通过系统邮件全额原路退还。",
              chunk,
              0L,
              0L,
              "竞猜系统",
              "BETTING_VOID");
      if (mailId <= 0L) {
        throw new BusinessRejectionException("Invalid void refund mail id");
      }
      if (ledger != null) {
        currentPool -= chunk;
        ledger.transfer(
            poolAccount, "escrow:mail:" + characterId + ":" + mailId, "GOLD", 0L, chunk, currentPool,
            chunk);
      }
      remaining -= chunk;
    }
  }

  private static long[] readWalletInTx(Connection conn, int characterId) throws SQLException {
    boolean hasDeleteAt = TradeModels.columnExists(conn, "game_character", "delete_at");
    String sql =
        "SELECT gold, dia FROM game_character WHERE id = ?"
            + (hasDeleteAt ? " AND delete_at IS NULL" : "")
            + " AND typeof(gold) = 'integer' AND typeof(dia) = 'integer'"
            + " AND gold BETWEEN 0 AND 2147483647 AND dia BETWEEN 0 AND 2147483647";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Unknown stock character: " + characterId);
        }
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }

  private static long creditWalletGoldInTx(
      Connection conn, int characterId, long currentGold, long currentDia, long delta)
      throws SQLException {
    long nextGold = Math.addExact(currentGold, delta);
    if (nextGold < 0L || nextGold > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Wallet ceiling exceeded on void refund");
    }
    boolean hasDeleteAt = TradeModels.columnExists(conn, "game_character", "delete_at");
    String sql =
        "UPDATE game_character SET gold = ?, updated_at = datetime('now')"
            + " WHERE id = ? AND gold = ? AND dia = ?"
            + (hasDeleteAt ? " AND delete_at IS NULL" : "");
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nextGold);
      ps.setInt(2, characterId);
      ps.setLong(3, currentGold);
      ps.setLong(4, currentDia);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent wallet mutation detected on void refund");
      }
    }
    if (UnifiedGameLedgerRepository.enabled() && StockIdentity.hasIdentityColumns(conn)) {
      StockIdentity.assertWallet(conn, characterId, nextGold, currentDia);
    }
    return nextGold;
  }

  private static long queryBettingPoolBalanceInTx(Connection conn, String poolAccount)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "economy_double_entry_journal")) {
      return 0L;
    }
    String sql =
        "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
            + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, poolAccount);
      ps.setString(2, poolAccount);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
