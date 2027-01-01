// 【模块职责】购买流水、返利账本与领取落盘。
// 【事务约定】复用调用方传入的 Connection，不另开事务或改变价格、资格与奖励规则。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

final class CashPurchaseJournal {
  private CashPurchaseJournal() {}

  record PendingLedgerTarget(long ledgerId, long rebatePoints) {}

  static void recordGoldLedgerInTx(
      Connection connection,
      long accountId,
      int characterId,
      int opcode,
      P12EntitlementTransactions.EntitlementOffer offer,
      long balanceAfter)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    UnifiedGameLedgerRepository ledger = new UnifiedGameLedgerRepository(connection, opcode, null);
    if (offer.cashCurrency()) {
      org.jfzr.economy.zenith.CashPointJournal.consume(
          connection, opcode, null, accountId, "p12_cashshop", offer.price(), 0L, balanceAfter, 0L);
      ledger.consumeAccount(accountId, "p12_cashshop", "CASH_POINT", offer.price(), balanceAfter);
      return;
    }
    ledger.consume(characterId, "p12_cashshop", "GOLD", 0L, offer.price(), balanceAfter);
  }

  static long readAccountCashPoint(Connection connection, long accountId)
      throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  static long logCashPurchaseInTx(
      Connection connection,
      long accountId,
      int characterId,
      String productId,
      long price,
      long cashPointAfter)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return 0L;
    }
    Set<String> cols = CashCatalogQueries.loadTableColumns(connection, "cash_purchase_log");
    boolean hasAt = cols.contains("at");
    String sql =
        hasAt
            ? "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
                + " cash_point_after, result, at) VALUES(?, ?, ?, ?, ?, 'OK', ?)"
            : "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
                + " cash_point_after, result) VALUES(?, ?, ?, ?, ?, 'OK')";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      stmt.setLong(4, price);
      stmt.setLong(5, cashPointAfter);
      if (hasAt) {
        stmt.setString(6, DailyGrants.now().format(P12EntitlementTransactions.LOG_TS_FORMAT));
      }
      stmt.executeUpdate();
    }
    return P12EntitlementTransactions.lastInsertRowId(connection);
  }

  static void createPointLedgerTables(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_point_ledger ("
              + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "purchase_log_id INTEGER NOT NULL UNIQUE,"
              + "account_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,"
              + "oid_product INTEGER NOT NULL DEFAULT 0,"
              + "spent_points INTEGER NOT NULL,"
              + "rebate_points INTEGER NOT NULL,"
              + "status TEXT NOT NULL DEFAULT 'PENDING',"
              + "created_at INTEGER NOT NULL,"
              + "claimed_at INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL DEFAULT 0)");
      if (!P12EntitlementTransactions.hasTableColumn(connection, "p12_cashshop_point_ledger", "updated_at")) {
        st.execute(
            "ALTER TABLE p12_cashshop_point_ledger"
                + " ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0");
      }
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_p12_point_ledger_acct_status"
              + " ON p12_cashshop_point_ledger(account_id, status, created_at DESC, ledger_id DESC)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_point_history ("
              + "history_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "account_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,"
              + "event_type TEXT NOT NULL,"
              + "points INTEGER NOT NULL,"
              + "balance_after INTEGER NOT NULL DEFAULT 0,"
              + "ledger_count INTEGER NOT NULL DEFAULT 0,"
              + "created_at INTEGER NOT NULL)");
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_p12_point_history_acct_ts"
              + " ON p12_cashshop_point_history(account_id, created_at DESC, history_id DESC)");
    }
  }

  static List<PendingLedgerTarget> loadPendingLedgerTargets(
      Connection connection, long accountId, long targetLedgerId) throws SQLException {
    String sql =
        targetLedgerId > 0L
            ? "SELECT ledger_id, rebate_points FROM p12_cashshop_point_ledger"
                + " WHERE account_id = ? AND status = 'PENDING' AND ledger_id = ?"
                + " ORDER BY ledger_id ASC"
            : "SELECT ledger_id, rebate_points FROM p12_cashshop_point_ledger"
                + " WHERE account_id = ? AND status = 'PENDING' ORDER BY ledger_id ASC";
    List<PendingLedgerTarget> out = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      if (targetLedgerId > 0L) {
        stmt.setLong(2, targetLedgerId);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          long pts = rows.getLong(2);
          if (pts > 0L) {
            out.add(new PendingLedgerTarget(rows.getLong(1), pts));
          }
        }
      }
    }
    return out;
  }

  static long[] markPendingRowsClaimedInTx(
      Connection connection, long accountId, List<PendingLedgerTarget> targets, long now)
      throws SQLException {
    int count = 0;
    long totalPoints = 0L;
    boolean hasUpdatedAt = P12EntitlementTransactions.hasTableColumn(connection, "p12_cashshop_point_ledger", "updated_at");
    String sql =
        hasUpdatedAt
            ? "UPDATE p12_cashshop_point_ledger SET status = 'CLAIMED', claimed_at = ?, updated_at = ?"
                + " WHERE ledger_id = ? AND account_id = ? AND status = 'PENDING'"
            : "UPDATE p12_cashshop_point_ledger SET status = 'CLAIMED', claimed_at = ?"
                + " WHERE ledger_id = ? AND account_id = ? AND status = 'PENDING'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (PendingLedgerTarget target : targets) {
        int idx = 1;
        stmt.setLong(idx++, now);
        if (hasUpdatedAt) {
          stmt.setLong(idx++, now);
        }
        stmt.setLong(idx++, target.ledgerId());
        stmt.setLong(idx, accountId);
        if (stmt.executeUpdate() == 1) {
          count++;
          totalPoints = Math.addExact(totalPoints, target.rebatePoints());
        }
      }
    }
    return new long[] {count, totalPoints};
  }

  static long creditAccountCashPointInTx(
      Connection connection, long accountId, long deltaPoints) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("UPDATE account SET cash_point = cash_point + ? WHERE id = ?")) {
      stmt.setLong(1, deltaPoints);
      stmt.setLong(2, accountId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Account not found for rebate credit");
      }
    }
    return readAccountCashPoint(connection, accountId);
  }

  static void insertClaimHistoryInTx(
      Connection connection,
      long accountId,
      int characterId,
      long claimedPoints,
      long balanceAfter,
      int ledgerCount,
      long now)
      throws SQLException {
    String sql =
        "INSERT INTO p12_cashshop_point_history("
            + "account_id, character_id, event_type, points, balance_after, ledger_count, created_at)"
            + " VALUES(?, ?, 'CLAIMED', ?, ?, ?, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setLong(3, claimedPoints);
      stmt.setLong(4, balanceAfter);
      stmt.setInt(5, ledgerCount);
      stmt.setLong(6, now);
      stmt.executeUpdate();
    }
  }
}
