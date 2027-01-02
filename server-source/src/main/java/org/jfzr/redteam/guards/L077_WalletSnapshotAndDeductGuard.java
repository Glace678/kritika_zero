// 【模块职责】单连接原子钱包快照与合规扣款防线胶囊：消除双余额撕裂读、32位回绕与脱账脏扣。
// 【上游入口与下游输出】供 6 处在线同步入口与 FeatureDb.deductCash 委托调用；下游读写 account 表并写入 UnifiedGameLedgerRepository。
// 【线程模型与不变量】快照在单条只读语句内读取双余额并显式饱和/校验；扣款强制要求处于调用方事务内，检 banned=0 与 integer 类型并同事务记双分录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更夹逼策略、缺列兼容或扣款账本科目后，运行 L077_WalletConsistencyTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict guard capsule providing single-connection atomic wallet snapshots
 * and transaction-bound, ledger-backed cash deduction.
 */
public final class L077_WalletSnapshotAndDeductGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L077_WalletSnapshotAndDeductGuard.class);
  private static final String SNAPSHOT_SQL =
      "SELECT cash_point, bound_cash_point FROM account WHERE id = ?";
  private static final String LEGACY_SNAPSHOT_SQL =
      "SELECT cash_point FROM account WHERE id = ?";
  private static final String DEDUCT_SQL =
      "UPDATE account SET cash_point = cash_point - ?"
          + " WHERE id = ? AND banned = 0 AND typeof(cash_point) = 'integer' AND cash_point >= ?";
  private static final String READ_CASH_AFTER_SQL =
      "SELECT cash_point FROM account WHERE id = ? AND typeof(cash_point) = 'integer'";
  public static final int DEFAULT_DEDUCT_OPCODE = 0xEF49;
  public static final String DEFAULT_DEDUCT_SINK = "wallet_deduct";
  private static final String CASH_ASSET = "CASH_POINT";

  public record CashSnapshot(
      int cashPoint,
      int boundCashPoint,
      long rawCashPoint,
      long rawBoundCashPoint,
      boolean boundColumnPresent,
      boolean cashClamped,
      boolean boundCashClamped) {
    public static final CashSnapshot ZERO =
        new CashSnapshot(0, 0, 0L, 0L, true, false, false);
  }

  private L077_WalletSnapshotAndDeductGuard() {}

  /**
   * Atomically reads both {@code cash_point} and {@code bound_cash_point} on a single
   * read connection and SQL statement, preventing torn reads and 32-bit wrap-around.
   */
  public static CashSnapshot readCashSnapshot(Database db, long accountId) {
    Objects.requireNonNull(db, "db");
    if (accountId <= 0L) {
      return CashSnapshot.ZERO;
    }
    try (Connection conn = db.open()) {
      return readCashSnapshot(conn, accountId);
    } catch (SQLException failure) {
      throw new IllegalStateException("读取原子钱包快照失败: " + accountId, failure);
    }
  }

  /**
   * Atomically reads both {@code cash_point} and {@code bound_cash_point} using the
   * caller-supplied connection in a single SQL statement.
   */
  public static CashSnapshot readCashSnapshot(Connection conn, long accountId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (accountId <= 0L) {
      return CashSnapshot.ZERO;
    }
    try {
      return queryDualBalance(conn, accountId);
    } catch (SQLException failure) {
      if (isMissingBoundCashColumn(failure)) {
        log.warn(
            "Bound cash column missing; falling back to legacy single-column snapshot for account {}",
            accountId,
            failure);
        return queryLegacyCashOnly(conn, accountId);
      }
      throw failure;
    }
  }

  /**
   * Deducts cash strictly within an active caller transaction, enforcing {@code banned=0},
   * {@code typeof(cash_point)='integer'}, {@code cash_point >= amount}, and recording a
   * balanced double-entry ledger posting in the same transaction.
   */
  public static boolean deductCashStrict(Connection conn, long accountId, int amount)
      throws SQLException {
    return deductCashStrict(
        conn, accountId, amount, DEFAULT_DEDUCT_OPCODE, DEFAULT_DEDUCT_SINK, null);
  }

  /**
   * Deducts cash strictly within an active caller transaction with explicit ledger metadata.
   */
  public static boolean deductCashStrict(
      Connection conn,
      long accountId,
      int amount,
      int opcode,
      String sink,
      String requestKey)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    requireActiveTransaction(conn);
    if (accountId <= 0L || amount <= 0) {
      return false;
    }
    if (!executeStrictDeductUpdate(conn, accountId, amount)) {
      return false;
    }
    long balanceAfter = readRequiredIntegerCash(conn, accountId);
    if (UnifiedGameLedgerRepository.enabled()) {
      String effectiveSink = (sink == null || sink.isBlank()) ? DEFAULT_DEDUCT_SINK : sink.trim();
      String normalizedKey =
          (requestKey == null || requestKey.isBlank()) ? null : requestKey.trim();
      var ledger = new UnifiedGameLedgerRepository(conn, opcode, normalizedKey);
      ledger.consumeAccount(accountId, effectiveSink, CASH_ASSET, amount, balanceAfter);
    }
    return true;
  }

  /**
   * Convenience wrapper for 1-line replacement of {@code FeatureDb.deductCash}: opens an
   * immediate write transaction with busy retry and delegates to {@link #deductCashStrict}.
   */
  public static boolean deductCashStrictInNewTxn(Database db, long accountId, int amount) {
    Objects.requireNonNull(db, "db");
    if (accountId <= 0L || amount <= 0) {
      return false;
    }
    try {
      return TradeModels.runImmediate(db, conn -> deductCashStrict(conn, accountId, amount));
    } catch (RuntimeException runtimeFailure) {
      throw runtimeFailure;
    } catch (Exception failure) {
      throw new IllegalStateException("严格扣点券失败: " + accountId, failure);
    }
  }

  private static CashSnapshot queryDualBalance(Connection conn, long accountId)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(SNAPSHOT_SQL)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return CashSnapshot.ZERO;
        }
        long rawCash = readStrictIntegralLong(rows, 1, "cash_point", accountId);
        long rawBound = readStrictIntegralLong(rows, 2, "bound_cash_point", accountId);
        return buildSnapshot(accountId, rawCash, rawBound, true);
      }
    }
  }

  private static CashSnapshot queryLegacyCashOnly(Connection conn, long accountId)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(LEGACY_SNAPSHOT_SQL)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return new CashSnapshot(0, 0, 0L, 0L, false, false, false);
        }
        long rawCash = readStrictIntegralLong(rows, 1, "cash_point", accountId);
        return buildSnapshot(accountId, rawCash, 0L, false);
      }
    }
  }

  private static CashSnapshot buildSnapshot(
      long accountId, long rawCash, long rawBound, boolean boundColumnPresent) {
    int safeCash = clampNonNegativeInt(rawCash, "cash_point", accountId);
    int safeBound = clampNonNegativeInt(rawBound, "bound_cash_point", accountId);
    boolean cashClamped = rawCash > Integer.MAX_VALUE;
    boolean boundClamped = rawBound > Integer.MAX_VALUE;
    return new CashSnapshot(
        safeCash, safeBound, rawCash, rawBound, boundColumnPresent, cashClamped, boundClamped);
  }

  private static long readStrictIntegralLong(
      ResultSet rows, int columnIndex, String columnName, long accountId) throws SQLException {
    Object rawObject = rows.getObject(columnIndex);
    if (rawObject == null) {
      return 0L;
    }
    if (!(rawObject instanceof Integer)
        && !(rawObject instanceof Long)
        && !(rawObject instanceof Short)
        && !(rawObject instanceof Byte)) {
      throw new IllegalStateException(
          "Non-integer wallet value in "
              + columnName
              + " for account "
              + accountId
              + ": "
              + rawObject.getClass().getSimpleName());
    }
    return rows.getLong(columnIndex);
  }

  private static int clampNonNegativeInt(long rawValue, String columnName, long accountId) {
    if (rawValue < 0L) {
      throw new IllegalStateException(
          "Negative wallet balance in " + columnName + " for account " + accountId + ": " + rawValue);
    }
    if (rawValue > Integer.MAX_VALUE) {
      log.warn(
          "Wallet column {} for account {} exceeded Integer.MAX_VALUE ({}); clamping to {}",
          columnName,
          accountId,
          rawValue,
          Integer.MAX_VALUE);
      return Integer.MAX_VALUE;
    }
    return (int) rawValue;
  }

  private static boolean executeStrictDeductUpdate(Connection conn, long accountId, int amount)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(DEDUCT_SQL)) {
      stmt.setInt(1, amount);
      stmt.setLong(2, accountId);
      stmt.setInt(3, amount);
      return stmt.executeUpdate() == 1;
    }
  }

  private static long readRequiredIntegerCash(Connection conn, long accountId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(READ_CASH_AFTER_SQL)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Post-deduct integer cash_point missing for " + accountId);
        }
        long after = rows.getLong(1);
        if (rows.wasNull() || after < 0L) {
          throw new IllegalStateException(
              "Invalid post-deduct cash_point for account " + accountId + ": " + after);
        }
        return after;
      }
    }
  }

  private static void requireActiveTransaction(Connection conn) throws SQLException {
    if (conn.isClosed()) {
      throw new IllegalStateException("deductCashStrict requires an open transaction connection");
    }
    if (!isInActiveTransaction(conn)) {
      throw new IllegalStateException("deductCashStrict requires an active caller transaction");
    }
  }

  private static boolean isInActiveTransaction(Connection conn) throws SQLException {
    if (!conn.getAutoCommit()) {
      return true;
    }
    try (Statement stmt = conn.createStatement()) {
      stmt.execute("BEGIN DEFERRED");
      stmt.execute("ROLLBACK");
      return false;
    } catch (SQLException failure) {
      if (isNestedTransactionError(failure)) {
        return true;
      }
      throw failure;
    }
  }

  private static boolean isNestedTransactionError(SQLException failure) {
    String msg = failure.getMessage();
    if (msg == null) {
      return false;
    }
    String lower = msg.toLowerCase(Locale.ROOT);
    return lower.contains("within a transaction");
  }

  private static boolean isMissingBoundCashColumn(Throwable failure) {
    Deque<Throwable> pending = new ArrayDeque<>();
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    if (failure != null) {
      pending.add(failure);
    }
    while (!pending.isEmpty()) {
      Throwable current = pending.removeFirst();
      if (!visited.add(current)) {
        continue;
      }
      if (current instanceof SQLException sqlFailure
          && isMissingBoundCashMessage(sqlFailure.getMessage())) {
        return true;
      }
      enqueueRelated(pending, current);
    }
    return false;
  }

  private static void enqueueRelated(Deque<Throwable> pending, Throwable current) {
    if (current.getCause() != null) {
      pending.addLast(current.getCause());
    }
    if (current instanceof SQLException sqlFailure && sqlFailure.getNextException() != null) {
      pending.addLast(sqlFailure.getNextException());
    }
  }

  private static boolean isMissingBoundCashMessage(String message) {
    if (message == null) {
      return false;
    }
    String lower = message.toLowerCase(Locale.ROOT);
    return lower.contains("no such column") && lower.contains("bound_cash_point");
  }
}
