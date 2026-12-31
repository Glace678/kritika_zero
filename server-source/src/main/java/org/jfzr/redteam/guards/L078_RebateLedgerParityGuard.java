// 【模块职责】统一封装所有现金点券消费入口（单机、非单机、会员直购）的 5% 返点计算与幂等落库。
// 【上游入口与下游输出】供 CashShopStore、FeatureLedger、FeatureService 及启动期建表调用，写入 p12_cashshop_point_ledger。
// 【线程模型与不变量】严禁事务内执行 DDL；仅对真实 cash_point 扣款按 floor(cash*5/100) 计返点，以 purchase_id 唯一键防并发双写。
// 【安全修改指南】以 python3 server-source/build.py 与 CashExchangePointRaceTest 回归三通道 32 线程并发断言。

package org.jfzr.redteam.guards;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

/**
 * Zero-conflict rebate ledger parity guard (L078).
 *
 * <p>Unifies the original 5% real-cash rebate formula and idempotent {@code
 * p12_cashshop_point_ledger} writes across solo cashshop, non-solo cashshop, and membership
 * purchases without running DDL inside active transactions.
 */
public final class L078_RebateLedgerParityGuard {
  public static final long REBATE_NUMERATOR = 5L;
  public static final long REBATE_DENOMINATOR = 100L;

  private static final long SYNTHETIC_ID_MASK = 0x3FFF_FFFF_FFFF_FFFFL;
  private static final long SYNTHETIC_ID_FLAG = 0x4000_0000_0000_0000L;

  private static final String CREATE_POINT_LEDGER_SQL =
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
          + "claimed_at INTEGER NOT NULL DEFAULT 0)";

  private static final String CREATE_POINT_LEDGER_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_p12_point_ledger_acct_status"
          + " ON p12_cashshop_point_ledger(account_id, status, created_at DESC, ledger_id DESC)";

  private static final String CREATE_POINT_HISTORY_SQL =
      "CREATE TABLE IF NOT EXISTS p12_cashshop_point_history ("
          + "history_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "account_id INTEGER NOT NULL,"
          + "character_id INTEGER NOT NULL,"
          + "event_type TEXT NOT NULL,"
          + "points INTEGER NOT NULL,"
          + "balance_after INTEGER NOT NULL DEFAULT 0,"
          + "ledger_count INTEGER NOT NULL DEFAULT 0,"
          + "created_at INTEGER NOT NULL)";

  private static final String CREATE_POINT_HISTORY_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_p12_point_history_acct_ts"
          + " ON p12_cashshop_point_history(account_id, created_at DESC, history_id DESC)";

  private static final String INSERT_REBATE_IDEMPOTENT_SQL =
      "INSERT OR IGNORE INTO p12_cashshop_point_ledger("
          + "purchase_log_id, account_id, character_id, oid_product,"
          + " spent_points, rebate_points, status, created_at, claimed_at)"
          + " VALUES(?, ?, ?, ?, ?, ?, 'PENDING', ?, 0)";

  private L078_RebateLedgerParityGuard() {}

  /**
   * Computes the original 5% floor rebate strictly from real {@code cash_point} paid. Bound-cash
   * portions must not be passed to this method.
   */
  public static int computeRebatePoints(int realCashPaid) {
    return realCashPaid <= 0 ? 0 : (int) ((realCashPaid * REBATE_NUMERATOR) / REBATE_DENOMINATOR);
  }

  /**
   * One-time startup-phase idempotent schema initializer. Refuses to run DDL inside an active
   * transaction ({@code autoCommit == false}).
   */
  public static void ensureLedgerReady(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (!conn.getAutoCommit()) {
      throw new IllegalStateException(
          "ensureLedgerReady must not execute DDL inside an active transaction");
    }
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_POINT_LEDGER_SQL);
      st.execute(CREATE_POINT_LEDGER_INDEX_SQL);
      st.execute(CREATE_POINT_HISTORY_SQL);
      st.execute(CREATE_POINT_HISTORY_INDEX_SQL);
    }
  }

  /**
   * Idempotently records a {@code PENDING} rebate row inside the caller's active transaction using
   * {@code purchaseId} as the unique idempotency key. Never executes DDL.
   */
  public static boolean recordRebateIdempotentInTx(
      Connection conn, long accountId, String purchaseId, int realCashPaid, long nowMs)
      throws SQLException {
    return recordRebateIdempotentInTx(conn, accountId, 0, 0L, purchaseId, realCashPaid, nowMs);
  }

  /**
   * Overload accepting {@code characterId} and {@code oidProduct} for callers that already resolved
   * character and catalog metadata. Never executes DDL.
   */
  public static boolean recordRebateIdempotentInTx(
      Connection conn,
      long accountId,
      int characterId,
      long oidProduct,
      String purchaseId,
      int realCashPaid,
      long nowMs)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    int rebate = computeRebatePoints(realCashPaid);
    if (accountId <= 0L || rebate <= 0 || purchaseId == null || purchaseId.isBlank()) {
      return false;
    }
    long purchaseLogId = resolvePurchaseLogId(purchaseId);
    long effectiveNow = nowMs > 0L ? nowMs : System.currentTimeMillis();
    try (PreparedStatement stmt = conn.prepareStatement(INSERT_REBATE_IDEMPOTENT_SQL)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      stmt.setInt(3, Math.max(0, characterId));
      stmt.setLong(4, Math.max(0L, oidProduct));
      stmt.setInt(5, realCashPaid);
      stmt.setInt(6, rebate);
      stmt.setLong(7, effectiveNow);
      return stmt.executeUpdate() == 1;
    }
  }

  /**
   * Maps a purchase id string deterministically to a positive {@code purchase_log_id}. Pure
   * positive decimal integers map 1:1; arbitrary string keys hash into {@code [2^62, 2^63 - 1]} to
   * remain disjoint from auto-increment {@code cash_purchase_log.id}.
   */
  public static long resolvePurchaseLogId(String purchaseId) {
    if (purchaseId == null || purchaseId.isBlank()) {
      throw new IllegalArgumentException("purchaseId must not be blank");
    }
    String normalized = purchaseId.trim();
    Long parsed = tryParsePositiveLong(normalized);
    if (parsed != null) {
      return parsed;
    }
    return hashSyntheticPurchaseId(normalized);
  }

  private static Long tryParsePositiveLong(String value) {
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch < '0' || ch > '9') {
        return null;
      }
    }
    try {
      long parsed = Long.parseLong(value);
      return parsed > 0L ? parsed : null;
    } catch (NumberFormatException overflow) {
      return null;
    }
  }

  private static long hashSyntheticPurchaseId(String normalized) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(normalized.getBytes(StandardCharsets.UTF_8));
      long raw = ByteBuffer.wrap(hash, 0, Long.BYTES).getLong();
      return (raw & SYNTHETIC_ID_MASK) | SYNTHETIC_ID_FLAG;
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }
}
