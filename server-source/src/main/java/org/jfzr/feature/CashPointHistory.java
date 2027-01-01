// 【模块职责】返利历史与点数清单的只读查询。
// 【事务约定】复用调用方传入的 Connection，不另开事务或改变价格、资格与奖励规则。

package org.jfzr.feature;

import org.jfzr.data.dao.P12WaveStateDao;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EntitlementTransactions.PointListRow;

final class CashPointHistory {
  private CashPointHistory() {}

  static P12EntitlementTransactions.PointRefundSnapshot queryPointRefundSnapshotReadOnly(
      Connection connection, int characterId) throws SQLException {
    long accountId = resolveAccountIdReadOnly(connection, characterId);
    if (accountId <= 0L) {
      return new P12EntitlementTransactions.PointRefundSnapshot(List.of(), List.of());
    }
    long[] logTotals = readPurchaseLogSummary(connection, accountId);
    long[] ledgerTotals = readLedgerSummary(connection, accountId);
    List<P12EntitlementTransactions.PointRefundRow> refunds = readPointRefundRows(connection, accountId, P12EntitlementTransactions.MAX_POINT_REFUND_ROWS);
    int purchaseCount = (int) Math.min(Integer.MAX_VALUE, Math.max(logTotals[0], ledgerTotals[0]));
    long totalSpent = Math.max(logTotals[1], ledgerTotals[1]);
    if (purchaseCount <= 0 && ledgerTotals[2] <= 0L) {
      return new P12EntitlementTransactions.PointRefundSnapshot(List.of(), refunds);
    }
    P12EntitlementTransactions.ChargedInfoRow summary =
        new P12EntitlementTransactions.ChargedInfoRow(
            accountId,
            totalSpent,
            ledgerTotals[2],
            ledgerTotals[3],
            ledgerTotals[4],
            purchaseCount,
            ledgerTotals[5]);
    return new P12EntitlementTransactions.PointRefundSnapshot(List.of(summary), refunds);
  }

  static long resolveAccountIdReadOnly(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      return 0L;
    }
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long[] readPurchaseLogSummary(Connection connection, long accountId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return new long[] {0L, 0L};
    }
    String sql =
        "SELECT COUNT(*), COALESCE(SUM(price_point), 0)"
            + " FROM cash_purchase_log WHERE account_id = ? AND result = 'OK'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? new long[] {rows.getLong(1), rows.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  private static long[] readLedgerSummary(Connection connection, long accountId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      return new long[] {0L, 0L, 0L, 0L, 0L, 0L};
    }
    String sql =
        "SELECT COUNT(*), COALESCE(SUM(spent_points), 0), COALESCE(SUM(rebate_points), 0),"
            + " COALESCE(SUM(CASE WHEN status = 'PENDING' THEN rebate_points ELSE 0 END), 0),"
            + " COALESCE(SUM(CASE WHEN status = 'CLAIMED' THEN rebate_points ELSE 0 END), 0),"
            + " COALESCE(MAX(created_at), 0)"
            + " FROM p12_cashshop_point_ledger WHERE account_id = ? AND status <> 'VOIDED'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return new long[] {0L, 0L, 0L, 0L, 0L, 0L};
        }
        return new long[] {
          rows.getLong(1),
          rows.getLong(2),
          rows.getLong(3),
          rows.getLong(4),
          rows.getLong(5),
          rows.getLong(6)
        };
      }
    }
  }

  private static List<P12EntitlementTransactions.PointRefundRow> readPointRefundRows(
      Connection connection, long accountId, int limit) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger") || limit <= 0) {
      return List.of();
    }
    String sql =
        "SELECT ledger_id, purchase_log_id, oid_product, spent_points, rebate_points,"
            + " status, created_at, claimed_at FROM p12_cashshop_point_ledger"
            + " WHERE account_id = ? ORDER BY created_at DESC, ledger_id DESC LIMIT ?";
    List<P12EntitlementTransactions.PointRefundRow> rowsOut = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, limit);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          int statusCode = pointLedgerStatusCode(rows.getString(6));
          rowsOut.add(
              new P12EntitlementTransactions.PointRefundRow(
                  rows.getLong(1),
                  rows.getLong(2),
                  rows.getLong(3),
                  rows.getLong(4),
                  rows.getLong(5),
                  statusCode,
                  rows.getLong(7),
                  rows.getLong(8)));
        }
      }
    }
    return List.copyOf(rowsOut);
  }

  private static final String HISTORY_ROWS = """
      SELECT history_id AS entry_id, 0 AS oid, 0 AS spent, points AS rebate,
             %d AS state_code, COALESCE(created_at, 0) AS event_time, balance_after AS balance
      FROM p12_cashshop_point_history WHERE account_id = ?1
      """.formatted(P12EntitlementTransactions.STATUS_CLAIM_PAYOUT);

  private static final String LEDGER_ROWS = """
      SELECT ledger_id AS entry_id, oid_product AS oid, spent_points AS spent, rebate_points AS rebate,
             CASE UPPER(status) WHEN 'CLAIMED' THEN %d WHEN 'VOIDED' THEN %d ELSE %d END AS state_code,
             CASE WHEN status = 'CLAIMED' COLLATE NOCASE AND claimed_at > 0 THEN claimed_at
                  ELSE COALESCE(created_at, 0) END AS event_time, 0 AS balance
      FROM p12_cashshop_point_ledger WHERE account_id = ?1
      """.formatted(P12EntitlementTransactions.STATUS_CLAIMED, P12EntitlementTransactions.STATUS_VOIDED,
          P12EntitlementTransactions.STATUS_PENDING);

  static List<PointListRow> queryPointListReadOnly(
      Connection connection, int characterId, int offset, int limit) throws SQLException {
    long accountId = resolveAccountIdReadOnly(connection, characterId);
    if (accountId <= 0L) {
      return List.of();
    }
    List<String> sources = new ArrayList<>(2);
    if (TradeModels.tableExists(connection, "p12_cashshop_point_history")) {
      sources.add(HISTORY_ROWS);
    }
    if (TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      sources.add(LEDGER_ROWS);
    }
    if (sources.isEmpty()) {
      return List.of();
    }
    // Paginate after ordering both histories by the time the player sees, including a later claim.
    String sql = String.join(" UNION ALL ", sources)
        + " ORDER BY event_time DESC, state_code DESC, entry_id DESC LIMIT ?2 OFFSET ?3";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, accountId);
      query.setInt(2, limit);
      query.setInt(3, offset);
      List<PointListRow> page = new ArrayList<>(limit);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          page.add(new PointListRow(rows.getLong(1), rows.getLong(2),
              rows.getLong(3), rows.getLong(4), rows.getInt(5), rows.getLong(6), rows.getLong(7)));
        }
      }
      return List.copyOf(page);
    }
  }

  private static int pointLedgerStatusCode(String status) {
    if ("CLAIMED".equalsIgnoreCase(status)) {
      return P12EntitlementTransactions.STATUS_CLAIMED;
    }
    if ("VOIDED".equalsIgnoreCase(status)) {
      return P12EntitlementTransactions.STATUS_VOIDED;
    }
    return P12EntitlementTransactions.STATUS_PENDING;
  }

  static P12EntitlementTransactions.PointRefundSnapshot loadPointRefundSnapshot(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return new P12EntitlementTransactions.PointRefundSnapshot(List.of(), List.of());
    }
    return stateDao.runAtomic(
        false, connection -> queryPointRefundSnapshotReadOnly(connection, characterId));
  }

  static List<P12EntitlementTransactions.PointListRow> loadPointListEntries(
      P12WaveStateDao stateDao, int characterId, int offset, int limit) {
    if (stateDao == null || characterId <= 0) {
      return List.of();
    }
    int safeOffset = Math.max(0, offset);
    int safeLimit = Math.max(1, Math.min(P12EntitlementTransactions.MAX_POINT_LIST_ROWS, limit));
    return stateDao.runAtomic(
        false, connection -> queryPointListReadOnly(connection, characterId, safeOffset, safeLimit));
  }
}
