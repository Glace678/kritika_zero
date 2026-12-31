/* 【模块职责】提供点券钱包事务内条件原子扣款、拒绝静默夹零与扭蛋盘重置复式记账及返点守卫。
 * 【上游入口与下游输出】消费与重置事务传入已开启写事务的 Connection，更新 account 并同步写 CashPointJournal 与返点账本。
 * 【线程模型与不变量】必须在调用方 BEGIN IMMEDIATE 写事务内执行；cost<=0 抛异常，余额不足原样保留，成功必落复式账。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅用于消费类扣款，GM 强制清零须走独立审计方法；修改后运行 CashExchangePointRaceTest。
 */

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.zip.CRC32;
import org.jfzr.economy.zenith.CashPointJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/**
 * Transaction-scoped atomic cash wallet guard preventing silent zero-clamping and off-ledger
 * debits across player cash consumption and gacha board resets.
 */
public final class L078_CashWalletAtomicGuard {
  public static final int DEFAULT_DEBIT_OPCODE = 0xC30D;
  public static final int GACHA_RESET_OPCODE = 0xC30E;
  public static final String GACHA_RESET_REASON = "gacha_board_reset";

  private static final int DEFAULT_REBATE_RATE_BPS = 500;
  private static final int BPS_DENOMINATOR = 10_000;

  private static final String ATOMIC_DEBIT_SQL =
      "UPDATE account SET cash_point = cash_point - ? WHERE id = ? AND cash_point >= ?";
  private static final String READ_CASH_SQL = "SELECT cash_point FROM account WHERE id = ?";
  private static final String READ_LEDGER_TX_ID_SQL =
      "SELECT tx_id FROM economy_cash_ledger_tx WHERE request_key = ?";
  private static final String CREATE_REBATE_LEDGER_SQL =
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
  private static final String CREATE_REBATE_LEDGER_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_p12_point_ledger_acct_status"
          + " ON p12_cashshop_point_ledger(account_id, status, created_at DESC, ledger_id DESC)";
  private static final String INSERT_REBATE_IDEMPOTENT_SQL =
      "INSERT OR IGNORE INTO p12_cashshop_point_ledger("
          + "purchase_log_id, account_id, character_id, oid_product,"
          + " spent_points, rebate_points, status, created_at, claimed_at)"
          + " VALUES(?, ?, 0, 0, ?, ?, 'PENDING', ?, 0)";

  private L078_CashWalletAtomicGuard() {}

  public enum DebitStatus {
    OK,
    INSUFFICIENT_FUNDS
  }

  public record DebitResult(
      DebitStatus status,
      long accountId,
      int cost,
      int balanceAfter,
      long rebatePoints,
      String idempotencyKey) {
    public boolean isOk() {
      return status == DebitStatus.OK;
    }

    public boolean isInsufficientFunds() {
      return status == DebitStatus.INSUFFICIENT_FUNDS;
    }
  }

  public static DebitResult debitCashAtomicInTx(
      Connection conn, long accountId, int cost, String reason, String idempotencyKey)
      throws SQLException {
    return debitCashAtomicInTx(
        conn, accountId, cost, reason, idempotencyKey, DEFAULT_DEBIT_OPCODE);
  }

  public static DebitResult debitGachaResetInTx(
      Connection conn, long accountId, int cost, String resetTxId) throws SQLException {
    return debitGachaResetInTx(conn, accountId, cost, resetTxId, true);
  }

  public static DebitResult debitGachaResetInTx(
      Connection conn, long accountId, int cost, String resetTxId, boolean rebateEligible)
      throws SQLException {
    String normalizedTxId = requireNonBlank(resetTxId, "resetTxId");
    DebitResult debit =
        debitCashAtomicInTx(
            conn, accountId, cost, GACHA_RESET_REASON, normalizedTxId, GACHA_RESET_OPCODE);
    if (!debit.isOk() || !rebateEligible) {
      return debit;
    }
    long rebatePoints = recordGachaRebateInTx(conn, accountId, cost, normalizedTxId);
    return new DebitResult(
        DebitStatus.OK, accountId, cost, debit.balanceAfter(), rebatePoints, normalizedTxId);
  }

  public static long computeRebatePoints(long spentPoints) {
    int rateBps = rebateRateBps();
    if (spentPoints <= 0L || rateBps <= 0) {
      return 0L;
    }
    return (spentPoints * rateBps) / BPS_DENOMINATOR;
  }

  private static DebitResult debitCashAtomicInTx(
      Connection conn, long accountId, int cost, String reason, String idempotencyKey, int opcode)
      throws SQLException {
    validateDebitInputs(conn, accountId, cost, reason, idempotencyKey);
    String sink = reason.trim();
    String normalizedKey = idempotencyKey == null ? null : idempotencyKey.trim();

    int updated = executeConditionalDebit(conn, accountId, cost);
    int balanceAfter = readCashPoint(conn, accountId);
    if (updated != 1) {
      return new DebitResult(
          DebitStatus.INSUFFICIENT_FUNDS, accountId, cost, balanceAfter, 0L, normalizedKey);
    }

    CashPointJournal.consume(
        conn, opcode, normalizedKey, accountId, sink, cost, 0L, balanceAfter, 0L);
    return new DebitResult(DebitStatus.OK, accountId, cost, balanceAfter, 0L, normalizedKey);
  }

  private static void validateDebitInputs(
      Connection conn, long accountId, int cost, String reason, String idempotencyKey) {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    if (accountId <= 0L) {
      throw new IllegalArgumentException("Account ID must be positive: " + accountId);
    }
    if (cost <= 0) {
      throw new IllegalArgumentException("Debit cost must be positive: " + cost);
    }
    requireNonBlank(reason, "reason");
    if (idempotencyKey != null && idempotencyKey.isBlank()) {
      throw new IllegalArgumentException("idempotencyKey must not be blank when provided");
    }
  }

  private static String requireNonBlank(String value, String fieldName) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(fieldName + " must not be blank");
    }
    return value.trim();
  }

  private static int executeConditionalDebit(Connection conn, long accountId, int cost)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(ATOMIC_DEBIT_SQL)) {
      stmt.setInt(1, cost);
      stmt.setLong(2, accountId);
      stmt.setInt(3, cost);
      return stmt.executeUpdate();
    }
  }

  private static int readCashPoint(Connection conn, long accountId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(READ_CASH_SQL)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static long recordGachaRebateInTx(
      Connection conn, long accountId, int cost, String resetTxId) throws SQLException {
    long rebatePoints = computeRebatePoints(cost);
    if (rebatePoints <= 0L) {
      return 0L;
    }
    ensureRebateLedgerTable(conn);
    long purchaseKey = resolveRebatePurchaseKey(conn, resetTxId);
    long now = System.currentTimeMillis();
    try (PreparedStatement stmt = conn.prepareStatement(INSERT_REBATE_IDEMPOTENT_SQL)) {
      stmt.setLong(1, purchaseKey);
      stmt.setLong(2, accountId);
      stmt.setLong(3, cost);
      stmt.setLong(4, rebatePoints);
      stmt.setLong(5, now);
      int inserted = stmt.executeUpdate();
      return inserted == 1 ? rebatePoints : 0L;
    }
  }

  private static void ensureRebateLedgerTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_REBATE_LEDGER_SQL);
      st.execute(CREATE_REBATE_LEDGER_INDEX_SQL);
    }
  }

  private static long resolveRebatePurchaseKey(Connection conn, String resetTxId)
      throws SQLException {
    if (UnifiedGameLedgerRepository.enabled()) {
      try (PreparedStatement stmt = conn.prepareStatement(READ_LEDGER_TX_ID_SQL)) {
        stmt.setString(1, resetTxId);
        try (ResultSet rows = stmt.executeQuery()) {
          if (rows.next()) {
            return rows.getLong(1);
          }
        }
      }
    }
    CRC32 crc = new CRC32();
    crc.update(resetTxId.getBytes(StandardCharsets.UTF_8));
    return crc.getValue() + 1L;
  }

  private static int rebateRateBps() {
    int configured = Integer.getInteger("jfzr.cashshop.rebateRateBps", DEFAULT_REBATE_RATE_BPS);
    return Math.max(0, Math.min(BPS_DENOMINATOR, configured));
  }
}
