// 【模块职责】封装返点账本五态（PENDING/CLAIMED/VOIDED/REVOKED/CLAWBACK）终态过滤汇总与安全状态码映射防线。
// 【上游入口与下游输出】供 P12EntitlementTransactions.readLedgerSummary 与 pointLedgerStatusCode 接线，只读查询 p12_cashshop_point_ledger。
// 【线程模型与不变量】无状态纯只读 JDBC 工具；终态集合 VOIDED/REVOKED/CLAWBACK 永不计入汇总，未知状态 fail-closed 映射为 STATUS_VOIDED(3)。
// 【安全修改指南】通过 python3 server-source/build.py 编译并运行 L078_CancelRebateStatusTest 验证双路径对照断言。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;

/**
 * Zero-conflict rebate ledger status guard capsule (L078).
 *
 * <p>Enforces the five-state rebate ledger contract ({@code PENDING}, {@code CLAIMED}, {@code
 * VOIDED}, {@code REVOKED}, {@code CLAWBACK}) so cancelled or clawed-back orders are excluded from
 * account summary totals and never fall back to {@link #STATUS_PENDING} in detail rows.
 */
public final class L078_RebateLedgerStatusGuard {
  public static final int STATUS_PENDING = 0;
  public static final int STATUS_CLAIMED = 1;
  public static final int STATUS_CLAIM_PAYOUT = 2;
  public static final int STATUS_VOIDED = 3;

  public static final int DEFAULT_MAX_REFUND_ROWS = 100;

  public static final String STATUS_NAME_PENDING = "PENDING";
  public static final String STATUS_NAME_CLAIMED = "CLAIMED";
  public static final String STATUS_NAME_VOIDED = "VOIDED";
  public static final String STATUS_NAME_REVOKED = "REVOKED";
  public static final String STATUS_NAME_CLAWBACK = "CLAWBACK";

  public static final Set<String> EXCLUDED_TERMINAL_STATUSES =
      Set.of(STATUS_NAME_VOIDED, STATUS_NAME_REVOKED, STATUS_NAME_CLAWBACK);

  public static final Set<String> ACTIVE_STATUSES =
      Set.of(STATUS_NAME_PENDING, STATUS_NAME_CLAIMED);

  public static final Set<String> KNOWN_STATUSES =
      Set.of(
          STATUS_NAME_PENDING,
          STATUS_NAME_CLAIMED,
          STATUS_NAME_VOIDED,
          STATUS_NAME_REVOKED,
          STATUS_NAME_CLAWBACK);

  private static final String LEDGER_TABLE = "p12_cashshop_point_ledger";

  private static final String ACTIVE_SUMMARY_SQL =
      "SELECT COUNT(*), COALESCE(SUM(spent_points), 0), COALESCE(SUM(rebate_points), 0),"
          + " COALESCE(SUM(CASE WHEN UPPER(TRIM(status)) = 'PENDING' THEN rebate_points ELSE 0 END), 0),"
          + " COALESCE(SUM(CASE WHEN UPPER(TRIM(status)) = 'CLAIMED' THEN rebate_points ELSE 0 END), 0),"
          + " COALESCE(MAX(created_at), 0)"
          + " FROM p12_cashshop_point_ledger"
          + " WHERE account_id = ?"
          + " AND UPPER(TRIM(status)) NOT IN ('VOIDED', 'REVOKED', 'CLAWBACK')"
          + " AND UPPER(TRIM(status)) IN ('PENDING', 'CLAIMED')";

  private static final String REFUND_ROWS_SQL =
      "SELECT ledger_id, purchase_log_id, oid_product, spent_points, rebate_points,"
          + " status, created_at, claimed_at"
          + " FROM p12_cashshop_point_ledger"
          + " WHERE account_id = ?"
          + " ORDER BY created_at DESC, ledger_id DESC LIMIT ?";

  private static final String RESOLVE_ACCOUNT_SQL =
      "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL LIMIT 1";

  private L078_RebateLedgerStatusGuard() {}

  public record GuardedLedgerSummary(
      long accountId,
      long totalSpentPoints,
      long totalRebatePoints,
      long pendingRebatePoints,
      long claimedRebatePoints,
      int purchaseCount,
      long latestTimestamp) {}

  public record GuardedRefundRow(
      long ledgerId,
      long purchaseLogId,
      long oidProduct,
      long spentPoints,
      long rebatePoints,
      int statusCode,
      String rawStatus,
      long createdAt,
      long claimedAt) {}

  public record GuardedPointRefundSnapshot(
      List<GuardedLedgerSummary> chargedInfos, List<GuardedRefundRow> pointRefunds) {}

  /** Normalizes a raw status column value to trimmed uppercase ASCII, or empty string if null. */
  public static String normalizeStatus(String status) {
    if (status == null) {
      return "";
    }
    return status.trim().toUpperCase(Locale.ROOT);
  }

  /** Returns true when {@code status} is a cancelled/voided terminal state excluded from totals. */
  public static boolean isExcludedTerminalStatus(String status) {
    return EXCLUDED_TERMINAL_STATUSES.contains(normalizeStatus(status));
  }

  /** Returns true when {@code status} is an active spend/rebate state ({@code PENDING}/{@code CLAIMED}). */
  public static boolean isActiveStatus(String status) {
    return ACTIVE_STATUSES.contains(normalizeStatus(status));
  }

  /**
   * Maps a ledger status string to the wire protocol status code using fail-closed semantics.
   *
   * <p>Only explicit {@code PENDING} maps to {@link #STATUS_PENDING} ({@code 0}) and {@code
   * CLAIMED} maps to {@link #STATUS_CLAIMED} ({@code 1}). Terminal states ({@code VOIDED}, {@code
   * REVOKED}, {@code CLAWBACK}) and any null/blank/unknown state map to {@link #STATUS_VOIDED}
   * ({@code 3}).
   */
  public static int mapLedgerStatusCode(String status) {
    String normalized = normalizeStatus(status);
    if (STATUS_NAME_CLAIMED.equals(normalized)) {
      return STATUS_CLAIMED;
    }
    if (STATUS_NAME_PENDING.equals(normalized)) {
      return STATUS_PENDING;
    }
    return STATUS_VOIDED;
  }

  /**
   * Drop-in replacement for {@code P12EntitlementTransactions.readLedgerSummary}.
   *
   * @return 6-element array {@code [count, spentPoints, rebatePoints, pendingRebatePoints,
   *     claimedRebatePoints, latestCreatedAt]} excluding {@code VOIDED}/{@code REVOKED}/{@code
   *     CLAWBACK}.
   */
  public static long[] readActiveLedgerSummary(Connection connection, long accountId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (accountId <= 0L || !TradeModels.tableExists(connection, LEDGER_TABLE)) {
      return zeroSummary();
    }
    try (PreparedStatement stmt = connection.prepareStatement(ACTIVE_SUMMARY_SQL)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return zeroSummary();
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

  /** Reads a typed summary for {@code accountId} excluding all terminal/cancelled rebate rows. */
  public static GuardedLedgerSummary readGuardedSummary(Connection connection, long accountId)
      throws SQLException {
    long[] totals = readActiveLedgerSummary(connection, accountId);
    int purchaseCount = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, totals[0]));
    return new GuardedLedgerSummary(
        accountId, totals[1], totals[2], totals[3], totals[4], purchaseCount, totals[5]);
  }

  /** Reads detail rows for {@code accountId} with fail-closed {@link #mapLedgerStatusCode}. */
  public static List<GuardedRefundRow> readGuardedRefundRows(
      Connection connection, long accountId, int limit) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (accountId <= 0L || limit <= 0 || !TradeModels.tableExists(connection, LEDGER_TABLE)) {
      return List.of();
    }
    List<GuardedRefundRow> result = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(REFUND_ROWS_SQL)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, limit);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          String rawStatus = rows.getString(6);
          result.add(
              new GuardedRefundRow(
                  rows.getLong(1),
                  rows.getLong(2),
                  rows.getLong(3),
                  rows.getLong(4),
                  rows.getLong(5),
                  mapLedgerStatusCode(rawStatus),
                  rawStatus,
                  rows.getLong(7),
                  rows.getLong(8)));
        }
      }
    }
    return List.copyOf(result);
  }

  /** Loads a guarded snapshot for {@code characterId} using read-only atomic DAO execution. */
  public static GuardedPointRefundSnapshot loadGuardedPointRefundSnapshot(
      P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return new GuardedPointRefundSnapshot(List.of(), List.of());
    }
    return stateDao.runAtomic(
        false, connection -> queryGuardedSnapshotReadOnly(connection, characterId));
  }

  private static GuardedPointRefundSnapshot queryGuardedSnapshotReadOnly(
      Connection connection, int characterId) throws SQLException {
    long accountId = resolveAccountIdReadOnly(connection, characterId);
    if (accountId <= 0L) {
      return new GuardedPointRefundSnapshot(List.of(), List.of());
    }
    GuardedLedgerSummary summary = readGuardedSummary(connection, accountId);
    List<GuardedRefundRow> rows = readGuardedRefundRows(connection, accountId, DEFAULT_MAX_REFUND_ROWS);
    if (summary.purchaseCount() <= 0 && summary.totalRebatePoints() <= 0L) {
      return new GuardedPointRefundSnapshot(List.of(), rows);
    }
    return new GuardedPointRefundSnapshot(List.of(summary), rows);
  }

  private static long resolveAccountIdReadOnly(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      return 0L;
    }
    try (PreparedStatement stmt = connection.prepareStatement(RESOLVE_ACCOUNT_SQL)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long[] zeroSummary() {
    return new long[] {0L, 0L, 0L, 0L, 0L, 0L};
  }
}
