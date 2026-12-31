/* 【模块职责】封装 L007 竞猜轮次、票据、角色钱包金币与资金池账本的同事务 SQL 读写。
 * 【上游入口与下游输出】仅由同包 L007BettingRiskGateway 在 runAtomic 写事务内调用；直接操作 p12_betting_* 与 game_character(gold)。
 * 【线程模型与不变量】所有方法均不自行提交或建连接；扣款与入账均带 SQL 余额上下界与 CAS 守卫，不依赖包私有钱包存储。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整表字段或余额 SQL 后，运行 L007BettingCloseLockSecurityTest 校验资金守恒。
 */

package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/** Package-private transactional SQL store for L007 betting rounds, tickets, and gold wallet. */
final class L007BettingStore {
  static final String VALID_TICKET_STATUS_SQL = "('PLACED','CLAIMED','LOST','REFUNDED')";
  private static final Map<Database, Boolean> ROUND_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  record BettingRoundRow(
      int roundId,
      String state,
      int winningOption,
      String winPlayer,
      int feeBps,
      long closeAt,
      long settledTotalPool,
      long settledWinPool) {}

  record PlacedTicketRow(long ticketId, int optionId, long stake) {}

  private L007BettingStore() {}

  /** Lazily ensures p12_betting_round exists outside business transactions. */
  static void ensureRoundSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(ROUND_SCHEMA_READY.get(db))) {
      return;
    }
    synchronized (ROUND_SCHEMA_READY) {
      if (Boolean.TRUE.equals(ROUND_SCHEMA_READY.get(db))) {
        return;
      }
      stateDao.runAtomic(true, L007BettingStore::createRoundTableInTx);
      ROUND_SCHEMA_READY.put(db, Boolean.TRUE);
    }
  }

  private static Void createRoundTableInTx(Connection conn) throws SQLException {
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
    }
    if (!TradeModels.columnExists(conn, "p12_betting_round", "settled_total_pool")) {
      try (Statement st = conn.createStatement()) {
        st.execute(
            "ALTER TABLE p12_betting_round ADD COLUMN settled_total_pool INTEGER NOT NULL DEFAULT -1");
      }
    }
    if (!TradeModels.columnExists(conn, "p12_betting_round", "settled_win_pool")) {
      try (Statement st = conn.createStatement()) {
        st.execute(
            "ALTER TABLE p12_betting_round ADD COLUMN settled_win_pool INTEGER NOT NULL DEFAULT -1");
      }
    }
    return null;
  }

  static BettingRoundRow loadLatestRound(Connection conn) throws SQLException {
    String sql =
        "SELECT round_id, state, winning_option, win_player_name, fee_bps, close_at,"
            + " settled_total_pool, settled_win_pool"
            + " FROM p12_betting_round ORDER BY round_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? mapRound(rs) : null;
    }
  }

  static BettingRoundRow loadRoundById(Connection conn, int roundId) throws SQLException {
    String sql =
        "SELECT round_id, state, winning_option, win_player_name, fee_bps, close_at,"
            + " settled_total_pool, settled_win_pool"
            + " FROM p12_betting_round WHERE round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? mapRound(rs) : null;
      }
    }
  }

  static int findClaimableRoundId(Connection conn, int characterId) throws SQLException {
    String sql =
        "SELECT t.round_id FROM p12_betting_ticket t"
            + " JOIN p12_betting_round r ON r.round_id = t.round_id"
            + " WHERE t.character_id = ? AND t.status = 'PLACED' AND r.state IN ('SETTLED','VOID')"
            + " ORDER BY CASE WHEN r.state = 'VOID' OR t.option_id = r.winning_option THEN 0 ELSE 1 END ASC,"
            + " t.ticket_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static int countRoundTickets(Connection conn, int roundId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static int countCharacterRoundTickets(Connection conn, int characterId, int roundId)
      throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM p12_betting_ticket"
            + " WHERE character_id = ? AND round_id = ? AND stake > 0 AND status IN "
            + VALID_TICKET_STATUS_SQL;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static long[] readPendingRoundPools(Connection conn, int roundId, int winOption)
      throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(stake), 0),"
            + " COALESCE(SUM(CASE WHEN option_id = ? THEN stake ELSE 0 END), 0)"
            + " FROM p12_betting_ticket WHERE round_id = ? AND stake > 0 AND status = 'PLACED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, winOption);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new long[] {0L, 0L};
        }
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }

  static long insertTicketInTx(
      Connection conn, int characterId, int roundId, int optionId, long stake, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_betting_ticket"
            + " (character_id, round_id, option_id, stake, status, updated_at)"
            + " VALUES (?, ?, ?, ?, 'PLACED', ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      ps.setInt(3, optionId);
      ps.setLong(4, stake);
      ps.setLong(5, nowMillis);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Failed to insert betting ticket");
      }
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  static List<PlacedTicketRow> loadPlacedTickets(Connection conn, int characterId, int roundId)
      throws SQLException {
    String sql =
        "SELECT ticket_id, option_id, stake FROM p12_betting_ticket"
            + " WHERE character_id = ? AND round_id = ? AND status = 'PLACED'"
            + " ORDER BY ticket_id ASC";
    List<PlacedTicketRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new PlacedTicketRow(rs.getLong(1), rs.getInt(2), rs.getLong(3)));
        }
      }
    }
    return rows;
  }

  static boolean transitionPlacedTicket(
      Connection conn, long ticketId, String nextStatus, long nowMillis) throws SQLException {
    String sql =
        "UPDATE p12_betting_ticket SET status = ?, updated_at = ?"
            + " WHERE ticket_id = ? AND status = 'PLACED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, nextStatus);
      ps.setLong(2, nowMillis);
      ps.setLong(3, ticketId);
      return ps.executeUpdate() == 1;
    }
  }

  /** Directly debits game_character(gold) in the current tx with lower-bound and CAS checks. */
  static long debitGoldInTx(Connection conn, int characterId, long amount) throws SQLException {
    if (amount <= 0L || amount > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid debit gold amount: " + amount);
    }
    long currentGold = readActiveCharacterGold(conn, characterId);
    if (currentGold < amount) {
      throw new BusinessRejectionException("Insufficient character gold");
    }
    long nextGold = currentGold - amount;
    String sql =
        "UPDATE game_character SET gold = gold - ?, updated_at = datetime('now')"
            + " WHERE id = ? AND gold = ? AND gold >= ?"
            + deleteAtFilter(conn);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, amount);
      ps.setInt(2, characterId);
      ps.setLong(3, currentGold);
      ps.setLong(4, amount);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent gold debit rejected");
      }
    }
    return nextGold;
  }

  /** Directly credits game_character(gold) in the current tx with upper-bound and CAS checks. */
  static long creditGoldInTx(Connection conn, int characterId, long amount) throws SQLException {
    if (amount <= 0L || amount > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid credit gold amount: " + amount);
    }
    long currentGold = readActiveCharacterGold(conn, characterId);
    long maxAllowed = (long) Integer.MAX_VALUE - amount;
    if (currentGold > maxAllowed) {
      throw new BusinessRejectionException("Character gold ceiling exceeded");
    }
    long nextGold = currentGold + amount;
    String sql =
        "UPDATE game_character SET gold = gold + ?, updated_at = datetime('now')"
            + " WHERE id = ? AND gold = ? AND gold <= ?"
            + deleteAtFilter(conn);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, amount);
      ps.setInt(2, characterId);
      ps.setLong(3, currentGold);
      ps.setLong(4, maxAllowed);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent gold credit rejected");
      }
    }
    return nextGold;
  }

  static long disbursePayoutOrMailInTx(
      Connection conn, UnifiedGameLedgerRepository ledger, String poolAccount,
      int roundId, int characterId, long payout, long poolBalance) throws SQLException {
    long currentGold = readActiveCharacterGold(conn, characterId);
    if (payout <= (long) Integer.MAX_VALUE - currentGold) {
      long nextGold = creditGoldInTx(conn, characterId, payout);
      ledger.transfer(
          poolAccount, UnifiedGameLedgerRepository.player(characterId),
          "GOLD", 0L, payout, poolBalance - payout, nextGold);
      return nextGold;
    }
    long remaining = payout;
    long currentPool = poolBalance;
    int part = 0;
    while (remaining > 0L) {
      int chunk = (int) Math.min(remaining, Integer.MAX_VALUE);
      part++;
      String sourceKey = "l007:gw:payout:" + roundId + ":" + characterId + ":" + part;
      long mailId = MailService.deliverCurrencyMail(
          conn, characterId, sourceKey, "竞猜奖金发放", "钱包满额邮件回退发放。", chunk, 0L, 0L, "竞猜系统", "BETTING");
      if (mailId <= 0L) {
        throw new BusinessRejectionException("Invalid betting payout mail id");
      }
      currentPool = Math.subtractExact(currentPool, chunk);
      ledger.transfer(poolAccount, "escrow:mail:" + characterId + ":" + mailId, "GOLD", 0L, chunk, currentPool, chunk);
      remaining -= chunk;
    }
    return currentGold;
  }

  private static String deleteAtFilter(Connection conn) throws SQLException {
    return TradeModels.columnExists(conn, "game_character", "delete_at") ? " AND delete_at IS NULL" : "";
  }

  static long readActiveCharacterGold(Connection conn, int characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")) {
      throw new BusinessRejectionException("Character table missing");
    }
    String sql =
        "SELECT gold FROM game_character WHERE id = ?" + deleteAtFilter(conn)
            + " AND typeof(gold) = 'integer' AND gold BETWEEN 0 AND 2147483647";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Active character not found: " + characterId);
        }
        return rs.getLong(1);
      }
    }
  }

  static long queryBettingPoolBalance(Connection conn, String poolAccount) throws SQLException {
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

  static long queryRoundJournalPayout(Connection conn, int roundId) throws SQLException {
    if (!TradeModels.tableExists(conn, "economy_double_entry_journal")) {
      return 0L;
    }
    String sql =
        "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal"
            + " WHERE source_account = ? AND side = 1 AND asset_type = 'GOLD'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, bettingPoolAccount(roundId));
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static String bettingPoolAccount(int roundId) {
    return "betting:round:" + roundId;
  }

  static void insertOpenRoundInTx(
      Connection conn, int roundId, int feeBps, long closeAtMillis, long openAt)
      throws SQLException {
    String sql =
        "INSERT INTO p12_betting_round"
            + " (round_id, state, winning_option, win_player_name, fee_bps, close_at, updated_at)"
            + " VALUES (?, 'OPEN', -1, '', ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      ps.setInt(2, feeBps);
      ps.setLong(3, closeAtMillis);
      ps.setLong(4, openAt);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Failed to open betting round: " + roundId);
      }
    }
  }

  static boolean closeOpenRoundInTx(Connection conn, int roundId, long txNow) throws SQLException {
    String sql =
        "UPDATE p12_betting_round SET state = 'CLOSED', updated_at = ?"
            + " WHERE round_id = ? AND state = 'OPEN'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, txNow);
      ps.setInt(2, roundId);
      return ps.executeUpdate() == 1;
    }
  }

  static void settleClosedRoundInTx(
      Connection conn,
      int roundId,
      int winningOption,
      String winPlayer,
      long totalPool,
      long winPool,
      long txNow)
      throws SQLException {
    String sql =
        "UPDATE p12_betting_round SET state = 'SETTLED', winning_option = ?, win_player_name = ?,"
            + " settled_total_pool = ?, settled_win_pool = ?, updated_at = ?"
            + " WHERE round_id = ? AND state = 'CLOSED' AND close_at > 0 AND close_at <= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, winningOption);
      ps.setString(2, winPlayer == null ? "" : winPlayer);
      ps.setLong(3, totalPool);
      ps.setLong(4, winPool);
      ps.setLong(5, txNow);
      ps.setInt(6, roundId);
      ps.setLong(7, txNow);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Strict settlement transition rejected: " + roundId);
      }
    }
  }

  static void voidRoundInTx(
      Connection conn, int roundId, String reason, long frozenTotalPool, long txNow)
      throws SQLException {
    String sql =
        "UPDATE p12_betting_round SET state = 'VOID', winning_option = -1,"
            + " win_player_name = ?, settled_total_pool = ?, settled_win_pool = 0,"
            + " updated_at = ? WHERE round_id = ? AND state IN ('OPEN', 'CLOSED')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, reason == null ? "VOID" : reason);
      ps.setLong(2, frozenTotalPool);
      ps.setLong(3, txNow);
      ps.setInt(4, roundId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(
            "Round cannot be voided from current state: " + roundId);
      }
    }
  }

  private static BettingRoundRow mapRound(ResultSet rs) throws SQLException {
    return new BettingRoundRow(
        rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4),
        rs.getInt(5), rs.getLong(6), rs.getLong(7), rs.getLong(8));
  }
}
