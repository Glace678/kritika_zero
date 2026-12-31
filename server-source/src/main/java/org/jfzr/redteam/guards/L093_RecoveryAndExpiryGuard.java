// 【模块职责】托管恢复与过期拍卖结算的零冲突审计守卫胶囊，检测吞错导致的孤儿资产并显式上报失败。
// 【上游入口与下游输出】供启动恢复器、定时调度器与断线清理委派；只读核查 SQLite 托管表并输出审计报告或抛出异常。
// 【线程模型与不变量】无共享可变状态，不修改既有表结构；单条失败不阻断同批健康记录，但批末禁止全零假成功。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更核查 SQL 或失败判定后编译并运行 L093_ChaosMidTxCrashRecoveryTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.RecoveryReport;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Auction.ExpiryReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L093_RecoveryAndExpiryGuard {
  private static final Logger log = LoggerFactory.getLogger(L093_RecoveryAndExpiryGuard.class);

  private static final String SQL_PENDING_SESSIONS =
      "SELECT COUNT(*) FROM trade_sessions WHERE status IN ('PENDING','OPEN','FIRST_CONFIRMED')";
  private static final String SQL_HELD_ITEMS =
      "SELECT COUNT(*) FROM trade_escrow_items WHERE state='HELD'";
  private static final String SQL_HELD_CURRENCY =
      "SELECT COUNT(*) FROM trade_escrow_currency WHERE state='HELD' AND amount>0";
  private static final String SQL_STALE_SESSIONS =
      "SELECT COUNT(*) FROM trade_sessions "
          + "WHERE (status='PENDING' AND updated_at<=?) "
          + "OR (status IN ('OPEN','FIRST_CONFIRMED') AND updated_at<=?)";
  private static final String SQL_STALE_HELD_ITEMS =
      "SELECT COUNT(*) FROM trade_escrow_items i "
          + "JOIN trade_sessions s ON i.trade_id=s.trade_id "
          + "WHERE i.state='HELD' AND ((s.status='PENDING' AND s.updated_at<=?) "
          + "OR (s.status IN ('OPEN','FIRST_CONFIRMED') AND s.updated_at<=?))";
  private static final String SQL_EXPIRED_LISTINGS =
      "SELECT COUNT(*) FROM auction_listings WHERE status='ACTIVE' AND expires_at<=?";
  private static final String SQL_EXPIRED_MATERIAL_ESCROWS =
      "SELECT COUNT(*) FROM economy_auction_escrow e "
          + "JOIN p9_trades t ON e.oid=t.oid AND e.seller=t.owner "
          + "WHERE t.qty>0 AND t.expires<=? AND e.expires<=?";

  private L093_RecoveryAndExpiryGuard() {}

  @FunctionalInterface
  public interface ThrowingFunction<K, R> {
    R apply(K key) throws Exception;
  }

  public record FailedEntry(String key, String errorType, String message, Throwable cause) {}

  public record BatchExecutionResult<T>(
      int attemptedCount,
      int succeededCount,
      int failedCount,
      List<T> outcomes,
      List<FailedEntry> failures) {
    public BatchExecutionResult {
      outcomes = outcomes == null ? List.of() : List.copyOf(outcomes);
      failures = failures == null ? List.of() : List.copyOf(failures);
    }

    public boolean hasFailures() {
      return failedCount > 0;
    }

    public void throwIfFailed(String operation) {
      if (failedCount <= 0) {
        return;
      }
      StringBuilder summary = new StringBuilder();
      summary.append(operation).append(" finished with ").append(failedCount)
          .append(" failure(s) out of ").append(attemptedCount).append(" item(s): ");
      int limit = Math.min(5, failures.size());
      for (int i = 0; i < limit; i++) {
        if (i > 0) {
          summary.append("; ");
        }
        FailedEntry entry = failures.get(i);
        summary.append(entry.key()).append('=').append(entry.errorType())
            .append('(').append(entry.message()).append(')');
      }
      Throwable primary = failures.isEmpty() ? null : failures.getFirst().cause();
      IllegalStateException error = new IllegalStateException(summary.toString(), primary);
      for (int i = 1; i < failures.size(); i++) {
        Throwable extra = failures.get(i).cause();
        if (extra != null && extra != primary) {
          error.addSuppressed(extra);
        }
      }
      throw error;
    }
  }

  public record AuditedRecoveryResult(
      RecoveryReport report,
      long remainingOrphanSessions,
      long remainingHeldItems,
      long remainingHeldCurrencies,
      int failedCount,
      List<FailedEntry> failures) {
    public AuditedRecoveryResult {
      failures = failures == null ? List.of() : List.copyOf(failures);
    }

    public boolean hasOrphans() {
      return remainingOrphanSessions > 0L
          || remainingHeldItems > 0L
          || remainingHeldCurrencies > 0L;
    }

    public boolean isClean() {
      return !hasOrphans() && failedCount == 0;
    }
  }

  public record AuditedExpiryResult(
      ExpiryReport report,
      long remainingExpiredListings,
      long remainingExpiredMaterialEscrows,
      int failedCount,
      List<FailedEntry> failures) {
    public AuditedExpiryResult {
      failures = failures == null ? List.of() : List.copyOf(failures);
    }

    public boolean hasOrphans() {
      return remainingExpiredListings > 0L || remainingExpiredMaterialEscrows > 0L;
    }

    public boolean isClean() {
      return !hasOrphans() && failedCount == 0;
    }
  }

  public record DisconnectCleanupResult(
      long characterId,
      TradeSession cancelledSession,
      boolean failed,
      FailedEntry failure) {}

  public static AuditedRecoveryResult recoverPendingEscrowsStrict(Database db) throws Exception {
    AuditedRecoveryResult result = recoverPendingEscrowsAudited(db);
    if (!result.isClean()) {
      throw new IllegalStateException(
          "Pending trade escrow recovery left orphan state: remainingOrphanSessions="
              + result.remainingOrphanSessions()
              + ", remainingHeldItems=" + result.remainingHeldItems()
              + ", remainingHeldCurrencies=" + result.remainingHeldCurrencies()
              + ", failedCount=" + result.failedCount()
              + ", reported=" + result.report());
    }
    return result;
  }

  public static AuditedRecoveryResult recoverPendingEscrowsAudited(Database db) throws Exception {
    Objects.requireNonNull(db, "db");
    RecoveryReport report = TradeTransactionService.recoverPendingEscrows(db);
    return inspectTradeRecoveryOrphans(db, report);
  }

  public static AuditedRecoveryResult expireStaleSessionsStrict(
      Database db, long nowSec, long pendingTtlSec, long openTtlSec) throws Exception {
    AuditedRecoveryResult result =
        expireStaleSessionsAudited(db, nowSec, pendingTtlSec, openTtlSec);
    if (!result.isClean()) {
      throw new IllegalStateException(
          "Stale trade session expiry left orphan state: remainingOrphanSessions="
              + result.remainingOrphanSessions()
              + ", remainingHeldItems=" + result.remainingHeldItems()
              + ", failedCount=" + result.failedCount()
              + ", reported=" + result.report());
    }
    return result;
  }

  public static AuditedRecoveryResult expireStaleSessionsAudited(
      Database db, long nowSec, long pendingTtlSec, long openTtlSec) throws Exception {
    Objects.requireNonNull(db, "db");
    RecoveryReport report =
        TradeTransactionService.expireStaleSessions(db, nowSec, pendingTtlSec, openTtlSec);
    long pendingCutoff = nowSec - Math.max(0L, pendingTtlSec);
    long openCutoff = nowSec - Math.max(0L, openTtlSec);
    try (Connection conn = db.open()) {
      long orphanSessions = countIfTableExists(
          conn, "trade_sessions", SQL_STALE_SESSIONS, pendingCutoff, openCutoff);
      long heldItems = countIfTablesExist(
          conn, "trade_sessions", "trade_escrow_items",
          SQL_STALE_HELD_ITEMS, pendingCutoff, openCutoff);
      return buildRecoveryAudit(report, orphanSessions, heldItems, 0L);
    }
  }

  public static AuditedExpiryResult settleExpiredListingsStrict(Database db, long nowSec)
      throws Exception {
    AuditedExpiryResult result = settleExpiredListingsAudited(db, nowSec);
    if (!result.isClean()) {
      throw new IllegalStateException(
          "Expired auction settlement left orphan state: remainingExpiredListings="
              + result.remainingExpiredListings()
              + ", remainingExpiredMaterialEscrows=" + result.remainingExpiredMaterialEscrows()
              + ", failedCount=" + result.failedCount()
              + ", reported=" + result.report());
    }
    return result;
  }

  public static AuditedExpiryResult settleExpiredListingsAudited(Database db, long nowSec)
      throws Exception {
    Objects.requireNonNull(db, "db");
    ExpiryReport report = Phase9Auction.settleExpiredListings(db, nowSec);
    return inspectExpiredAuctionOrphans(db, nowSec, report);
  }

  public static AuditedRecoveryResult inspectTradeRecoveryOrphans(
      Database db, RecoveryReport report) throws SQLException {
    Objects.requireNonNull(db, "db");
    try (Connection conn = db.open()) {
      long orphanSessions = countIfTableExists(conn, "trade_sessions", SQL_PENDING_SESSIONS);
      long heldItems = countIfTableExists(conn, "trade_escrow_items", SQL_HELD_ITEMS);
      long heldCurrency = countIfTableExists(conn, "trade_escrow_currency", SQL_HELD_CURRENCY);
      return buildRecoveryAudit(report, orphanSessions, heldItems, heldCurrency);
    }
  }

  public static AuditedExpiryResult inspectExpiredAuctionOrphans(
      Database db, long nowSec, ExpiryReport report) throws SQLException {
    Objects.requireNonNull(db, "db");
    try (Connection conn = db.open()) {
      long expiredListings = countIfTableExists(
          conn, "auction_listings", SQL_EXPIRED_LISTINGS, nowSec);
      long expiredMaterials = countIfTablesExist(
          conn, "economy_auction_escrow", "p9_trades",
          SQL_EXPIRED_MATERIAL_ESCROWS, nowSec, nowSec);
      List<FailedEntry> failures = new ArrayList<>();
      if (expiredListings > 0L) {
        failures.add(new FailedEntry(
            "auction_listings", "ORPHAN_EXPIRED_LISTINGS",
            "remaining ACTIVE expired rows=" + expiredListings, null));
      }
      if (expiredMaterials > 0L) {
        failures.add(new FailedEntry(
            "economy_auction_escrow", "ORPHAN_MATERIAL_ESCROWS",
            "remaining expired material rows=" + expiredMaterials, null));
      }
      int failedCount = saturateToInt(expiredListings + expiredMaterials);
      return new AuditedExpiryResult(report, expiredListings, expiredMaterials, failedCount, failures);
    }
  }

  public static <K, R> BatchExecutionResult<R> runBatchWithFailureTracking(
      String operation, Iterable<K> keys, ThrowingFunction<K, R> action) {
    Objects.requireNonNull(action, "action");
    String op = (operation == null || operation.isBlank()) ? "batch" : operation;
    if (keys == null) {
      return new BatchExecutionResult<>(0, 0, 0, List.of(), List.of());
    }
    int attempted = 0;
    int succeeded = 0;
    List<R> outcomes = new ArrayList<>();
    List<FailedEntry> failures = new ArrayList<>();
    for (K key : keys) {
      attempted++;
      try {
        R outcome = action.apply(key);
        succeeded++;
        if (outcome != null) {
          outcomes.add(outcome);
        }
      } catch (Exception ex) {
        String keyText = String.valueOf(key);
        log.warn("[L093-guard] {} item={} failed: {}", op, keyText, ex.getMessage(), ex);
        failures.add(new FailedEntry(keyText, ex.getClass().getSimpleName(), ex.getMessage(), ex));
      }
    }
    return new BatchExecutionResult<>(attempted, succeeded, failures.size(), outcomes, failures);
  }

  public static DisconnectCleanupResult cancelActiveTradeOnDisconnectTracked(
      Database db, long characterId) {
    if (db == null || characterId <= 0L) {
      return new DisconnectCleanupResult(characterId, null, false, null);
    }
    try {
      TradeSession cancelled =
          new TradeTransactionService(db).cancelActiveTradeForCharacter(characterId);
      return new DisconnectCleanupResult(characterId, cancelled, false, null);
    } catch (Exception ex) {
      log.warn("[L093-guard] disconnect trade cancel failed char={}: {}",
          characterId, ex.getMessage(), ex);
      FailedEntry entry = new FailedEntry(
          "char:" + characterId, ex.getClass().getSimpleName(), ex.getMessage(), ex);
      return new DisconnectCleanupResult(characterId, null, true, entry);
    }
  }

  public static TradeSession cancelActiveTradeOnDisconnectStrict(Database db, long characterId) {
    DisconnectCleanupResult result = cancelActiveTradeOnDisconnectTracked(db, characterId);
    if (result.failed()) {
      FailedEntry failure = result.failure();
      throw new IllegalStateException(
          "Disconnect trade cancel failed for character " + characterId + ": " + failure.message(),
          failure.cause());
    }
    return result.cancelledSession();
  }

  private static AuditedRecoveryResult buildRecoveryAudit(
      RecoveryReport report, long orphanSessions, long heldItems, long heldCurrency) {
    List<FailedEntry> failures = new ArrayList<>();
    if (orphanSessions > 0L) {
      failures.add(new FailedEntry(
          "trade_sessions", "ORPHAN_TRADE_SESSIONS",
          "remaining active sessions=" + orphanSessions, null));
    }
    if (heldItems > 0L) {
      failures.add(new FailedEntry(
          "trade_escrow_items", "ORPHAN_HELD_ITEMS",
          "remaining HELD items=" + heldItems, null));
    }
    if (heldCurrency > 0L) {
      failures.add(new FailedEntry(
          "trade_escrow_currency", "ORPHAN_HELD_CURRENCY",
          "remaining HELD currency rows=" + heldCurrency, null));
    }
    long dominantOrphans = Math.max(orphanSessions, Math.max(heldItems, heldCurrency));
    return new AuditedRecoveryResult(
        report, orphanSessions, heldItems, heldCurrency, saturateToInt(dominantOrphans), failures);
  }

  private static long countIfTableExists(
      Connection conn, String table, String sql, long... params) throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return 0L;
    }
    return queryCount(conn, sql, params);
  }

  private static long countIfTablesExist(
      Connection conn, String firstTable, String secondTable, String sql, long... params)
      throws SQLException {
    if (!TradeModels.tableExists(conn, firstTable) || !TradeModels.tableExists(conn, secondTable)) {
      return 0L;
    }
    return queryCount(conn, sql, params);
  }

  private static long queryCount(Connection conn, String sql, long... params) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        stmt.setLong(i + 1, params[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static int saturateToInt(long value) {
    if (value <= 0L) {
      return 0;
    }
    return value >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
  }
}
