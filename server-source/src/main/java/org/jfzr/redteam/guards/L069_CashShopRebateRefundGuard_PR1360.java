/* 【模块职责】提供点券商城逐单实付拆分持久化、原路分币种退货、整型上溢校验与总账补记防御胶囊。
 * 【上游入口与下游输出】供 CashShopStore 购入与退货写事务调用；读写 l069_cash_storage_payment_split 与 economy_cash_*。
 * 【线程模型与不变量】仅在调用方既有 BEGIN IMMEDIATE 写事务内运行；严格绑定 storage_id 与实付拆分，杜绝绑定洗白与跨价套利。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不修改存量迁移类；改动后运行 python3 server-source/build.py 与 L069_CashShopGachaExploitFuzzTest_PR1360。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

public final class L069_CashShopRebateRefundGuard_PR1360 {
  public static final String CODE_OK = "OK";
  public static final String CODE_ALREADY_REFUNDED = "ALREADY_REFUNDED";
  public static final String CODE_STORAGE_NOT_REFUNDABLE = "STORAGE_NOT_REFUNDABLE";
  public static final String CODE_OWNERSHIP_MISMATCH = "SPLIT_OWNERSHIP_MISMATCH";
  public static final String CODE_NO_REFUNDABLE_LOG = "NO_REFUNDABLE_LOG";
  public static final String CODE_OVERFLOW_REJECTED = "OVERFLOW_REJECTED";
  public static final int OPCODE_CASHSHOP_REFUND = 0xC30F;

  private static final String SPLIT_TABLE = "l069_cash_storage_payment_split";
  private static final String JOURNAL_TABLE = "economy_cash_double_entry_journal";

  private static final String CREATE_SPLIT_TABLE =
      "CREATE TABLE IF NOT EXISTS l069_cash_storage_payment_split ("
          + "storage_id INTEGER PRIMARY KEY, purchase_log_id INTEGER NOT NULL,"
          + " cash_cost INTEGER NOT NULL CHECK(cash_cost >= 0),"
          + " bound_cost INTEGER NOT NULL CHECK(bound_cost >= 0),"
          + " account_id INTEGER NOT NULL DEFAULT 0, character_id INTEGER NOT NULL DEFAULT 0,"
          + " product_id TEXT NOT NULL DEFAULT '',"
          + " refunded INTEGER NOT NULL DEFAULT 0 CHECK(refunded IN (0, 1)),"
          + " created_at INTEGER NOT NULL DEFAULT 0)";

  private static final String CREATE_JOURNAL_TX =
      "CREATE TABLE IF NOT EXISTS economy_cash_ledger_tx ("
          + "tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL,"
          + " reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),"
          + " request_key TEXT UNIQUE, UNIQUE(tx_id, timestamp_ms, reason_opcode)) STRICT";

  private static final String CREATE_JOURNAL_ENTRY =
      "CREATE TABLE IF NOT EXISTS economy_cash_double_entry_journal ("
          + "tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL,"
          + " source_account TEXT NOT NULL, sink_account TEXT NOT NULL, asset_type TEXT NOT NULL,"
          + " delta_amount INTEGER NOT NULL CHECK(delta_amount BETWEEN -2147483647 AND 2147483647),"
          + " reason_opcode INTEGER NOT NULL, balance_after INTEGER NOT NULL,"
          + " pair_no INTEGER NOT NULL CHECK(pair_no > 0),"
          + " side INTEGER NOT NULL CHECK(side IN (-1,1) AND side * delta_amount > 0),"
          + " opposite INTEGER GENERATED ALWAYS AS (-delta_amount) STORED,"
          + " PRIMARY KEY(tx_id,pair_no,side), CHECK(source_account <> sink_account),"
          + " CHECK(asset_type IN ('CASH','BOUND_CASH')),"
          + " CHECK((source_account GLOB 'account:[1-9]*' OR source_account GLOB 'system:?*')"
          + " AND (sink_account GLOB 'account:[1-9]*' OR sink_account GLOB 'system:?*')),"
          + " CHECK(balance_after>=0 OR (side<0 AND source_account GLOB 'system:*')"
          + " OR (side>0 AND sink_account GLOB 'system:*')),"
          + " FOREIGN KEY(tx_id,timestamp_ms,reason_opcode)"
          + " REFERENCES economy_cash_ledger_tx(tx_id,timestamp_ms,reason_opcode),"
          + " UNIQUE(tx_id,pair_no,source_account,sink_account,asset_type,delta_amount),"
          + " FOREIGN KEY(tx_id,pair_no,source_account,sink_account,asset_type,opposite)"
          + " REFERENCES economy_cash_double_entry_journal("
          + "tx_id,pair_no,source_account,sink_account,asset_type,delta_amount)"
          + " DEFERRABLE INITIALLY DEFERRED) STRICT, WITHOUT ROWID";

  private static final String CREATE_SYSTEM_ACCOUNT =
      "CREATE TABLE IF NOT EXISTS economy_cash_system_account ("
          + "account TEXT NOT NULL, asset TEXT NOT NULL CHECK(asset IN ('CASH','BOUND_CASH')),"
          + " balance INTEGER NOT NULL, PRIMARY KEY(account,asset)) STRICT, WITHOUT ROWID";

  private static final String INSERT_JOURNAL_TX =
      "INSERT INTO economy_cash_ledger_tx(timestamp_ms,reason_opcode,request_key)"
          + " VALUES(?,?,?) ON CONFLICT(request_key) DO NOTHING RETURNING tx_id";

  private static final String INSERT_JOURNAL_PAIR =
      "INSERT INTO economy_cash_double_entry_journal"
          + "(tx_id,timestamp_ms,source_account,sink_account,asset_type,"
          + " delta_amount,reason_opcode,balance_after,pair_no,side)"
          + " VALUES (?1,?2,?3,?4,?5,-?6,?7,?8,?9,-1),(?1,?2,?3,?4,?5,?6,?7,?10,?9,1)";

  private static final String UPDATE_SYSTEM_BALANCE =
      "INSERT INTO economy_cash_system_account(account,asset,balance) VALUES(?,?,?)"
          + " ON CONFLICT(account,asset) DO UPDATE SET balance=balance+excluded.balance"
          + " RETURNING balance";

  public record RefundResult(
      boolean ok,
      String code,
      int cashRefunded,
      int boundRefunded,
      int cashAfter,
      int boundAfter,
      boolean legacyFallback) {
    public int totalRefunded() {
      return Math.addExact(cashRefunded, boundRefunded);
    }

    public static RefundResult success(
        int cashRef, int boundRef, int cashAfter, int boundAfter, boolean legacyFallback) {
      return new RefundResult(true, CODE_OK, cashRef, boundRef, cashAfter, boundAfter, legacyFallback);
    }
  }

  private record SplitRow(
      long purchaseLogId,
      int cashCost,
      int boundCost,
      long accountId,
      int characterId,
      String productId,
      int refunded) {}

  private record RefundPlan(int cashRefund, int boundRefund, boolean legacyFallback) {}

  private record AccountBalances(int cash, int bound) {}

  private L069_CashShopRebateRefundGuard_PR1360() {}

  public static void ensureSchema(Database db) {
    if (db == null) {
      return;
    }
    try (Connection conn = db.open()) {
      ensureSchema(conn);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize L069 payment split schema", failure);
    }
  }

  public static void ensureSchema(P12WaveStateDao stateDao) {
    if (stateDao != null && stateDao.database() != null) {
      ensureSchema(stateDao.database());
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    if (conn == null) {
      throw new BusinessRejectionException("Invalid connection");
    }
    ensureSplitTable(conn);
    if (UnifiedGameLedgerRepository.enabled()) {
      ensureJournalTables(conn);
    }
  }

  public static void recordPaymentSplitInTx(
      Connection conn, long storageId, long purchaseLogId, int cashCost, int boundCost)
      throws SQLException {
    recordPaymentSplitInTx(conn, 0L, 0, "", storageId, purchaseLogId, cashCost, boundCost);
  }

  public static void recordPaymentSplitInTx(
      Connection conn, long accountId, int characterId, String productId,
      long storageId, long purchaseLogId, int cashCost, int boundCost) throws SQLException {
    validateSplitWriteArgs(conn, storageId, purchaseLogId, cashCost, boundCost);
    ensureSplitTable(conn);
    String sql =
        "INSERT INTO l069_cash_storage_payment_split(storage_id,purchase_log_id,cash_cost,"
            + "bound_cost,account_id,character_id,product_id,refunded,created_at)"
            + " VALUES(?,?,?,?,?,?,?,0,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, storageId);
      ps.setLong(2, purchaseLogId);
      ps.setInt(3, cashCost);
      ps.setInt(4, boundCost);
      ps.setLong(5, Math.max(0L, accountId));
      ps.setInt(6, Math.max(0, characterId));
      ps.setString(7, productId == null ? "" : productId);
      ps.setLong(8, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  public static RefundResult refundExactSplitInTx(
      Connection conn, long accountId, int characterId, long storageId, String productId)
      throws SQLException {
    if (conn == null || accountId <= 0L || characterId <= 0 || storageId <= 0L
        || productId == null || productId.isBlank()) {
      throw new BusinessRejectionException("Invalid refund split arguments");
    }
    ensureSplitTable(conn);
    verifyStoredStorageRow(conn, storageId, characterId, productId);
    RefundPlan plan = resolveRefundPlanInTx(conn, accountId, characterId, storageId, productId);
    AccountBalances before = loadAccountBalances(conn, accountId);
    int cashAfter = safeAddBalance(before.cash(), plan.cashRefund());
    int boundAfter = safeAddBalance(before.bound(), plan.boundRefund());
    if (!plan.legacyFallback()) {
      markSplitRefunded(conn, storageId);
    }
    markStorageRefunded(conn, storageId, characterId);
    applyBalanceUpdate(conn, accountId, before.cash(), before.bound(), cashAfter, boundAfter);
    postRefundJournalInTx(
        conn, accountId, storageId, plan.cashRefund(), plan.boundRefund(), cashAfter, boundAfter);
    return RefundResult.success(
        plan.cashRefund(), plan.boundRefund(), cashAfter, boundAfter, plan.legacyFallback());
  }

  private static void validateSplitWriteArgs(
      Connection conn, long storageId, long purchaseLogId, int cashCost, int boundCost) {
    if (conn == null || storageId <= 0L || purchaseLogId < 0L) {
      throw new BusinessRejectionException("Invalid payment split identifiers");
    }
    if (cashCost < 0 || boundCost < 0) {
      throw new BusinessRejectionException("Negative payment split cost");
    }
    if (safeAddBalance(cashCost, boundCost) <= 0) {
      throw new BusinessRejectionException("Zero payment split cost");
    }
  }

  private static void verifyStoredStorageRow(
      Connection conn, long storageId, int characterId, String productId) throws SQLException {
    String sql =
        "SELECT product_id, status FROM character_cash_storage WHERE id = ? AND character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, storageId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !"STORED".equals(rs.getString(2)) || !productId.equals(rs.getString(1))) {
          throw new BusinessRejectionException(CODE_STORAGE_NOT_REFUNDABLE);
        }
      }
    }
  }

  private static RefundPlan resolveRefundPlanInTx(
      Connection conn, long accountId, int characterId, long storageId, String productId)
      throws SQLException {
    SplitRow split = loadSplitRow(conn, storageId);
    if (split != null) {
      validateSplitOwnership(split, accountId, characterId, productId);
      return new RefundPlan(split.cashCost(), split.boundCost(), false);
    }
    int minPaid = loadLegacyConservativeMinPaid(conn, accountId, characterId, productId);
    return new RefundPlan(0, minPaid, true);
  }

  private static SplitRow loadSplitRow(Connection conn, long storageId) throws SQLException {
    String sql =
        "SELECT purchase_log_id, cash_cost, bound_cost, account_id, character_id, product_id,"
            + " refunded FROM l069_cash_storage_payment_split WHERE storage_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, storageId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SplitRow(
            rs.getLong(1), rs.getInt(2), rs.getInt(3),
            rs.getLong(4), rs.getInt(5), rs.getString(6), rs.getInt(7));
      }
    }
  }

  private static void validateSplitOwnership(
      SplitRow split, long accountId, int characterId, String productId) {
    if (split.refunded() != 0) {
      throw new BusinessRejectionException(CODE_ALREADY_REFUNDED);
    }
    boolean acctMismatch = split.accountId() > 0L && split.accountId() != accountId;
    boolean charMismatch = split.characterId() > 0 && split.characterId() != characterId;
    boolean skuMismatch =
        split.productId() != null && !split.productId().isEmpty()
            && !split.productId().equals(productId);
    if (acctMismatch || charMismatch || skuMismatch) {
      throw new BusinessRejectionException(CODE_OWNERSHIP_MISMATCH);
    }
    if (safeAddBalance(split.cashCost(), split.boundCost()) <= 0) {
      throw new BusinessRejectionException("Corrupted payment split amount");
    }
  }

  private static int loadLegacyConservativeMinPaid(
      Connection conn, long accountId, int characterId, String productId) throws SQLException {
    String sql =
        "SELECT SUM(CASE WHEN result = 'OK' THEN 1 ELSE 0 END),"
            + " SUM(CASE WHEN result = 'REFUND' THEN 1 ELSE 0 END),"
            + " MIN(CASE WHEN result = 'OK' AND price_point > 0 THEN price_point END)"
            + " FROM cash_purchase_log WHERE account_id = ? AND character_id = ? AND product_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setInt(2, characterId);
      ps.setString(3, productId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getInt(1) <= rs.getInt(2) || rs.getInt(3) <= 0) {
          throw new BusinessRejectionException(CODE_NO_REFUNDABLE_LOG);
        }
        return rs.getInt(3);
      }
    }
  }

  private static AccountBalances loadAccountBalances(Connection conn, long accountId)
      throws SQLException {
    String sql = "SELECT cash_point, bound_cash_point FROM account WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Account not found");
        }
        int cash = rs.getInt(1);
        int bound = rs.getInt(2);
        if (cash < 0 || bound < 0) {
          throw new BusinessRejectionException("Negative account balance");
        }
        return new AccountBalances(cash, bound);
      }
    }
  }

  private static int safeAddBalance(int current, int delta) {
    if (current < 0 || delta < 0) {
      throw new BusinessRejectionException("Invalid balance operand");
    }
    try {
      return Math.addExact(current, delta);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException(CODE_OVERFLOW_REJECTED);
    }
  }

  private static void markSplitRefunded(Connection conn, long storageId) throws SQLException {
    String sql =
        "UPDATE l069_cash_storage_payment_split SET refunded = 1"
            + " WHERE storage_id = ? AND refunded = 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, storageId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(CODE_ALREADY_REFUNDED);
      }
    }
  }

  private static void markStorageRefunded(Connection conn, long storageId, int characterId)
      throws SQLException {
    String sql =
        "UPDATE character_cash_storage SET status = 'REFUNDED'"
            + " WHERE id = ? AND character_id = ? AND status = 'STORED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, storageId);
      ps.setInt(2, characterId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(CODE_STORAGE_NOT_REFUNDABLE);
      }
    }
  }

  private static void applyBalanceUpdate(
      Connection conn, long accountId, int expCash, int expBound, int cashAfter, int boundAfter)
      throws SQLException {
    String sql =
        "UPDATE account SET cash_point = ?, bound_cash_point = ?"
            + " WHERE id = ? AND cash_point = ? AND bound_cash_point = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, cashAfter);
      ps.setInt(2, boundAfter);
      ps.setLong(3, accountId);
      ps.setInt(4, expCash);
      ps.setInt(5, expBound);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Account balance changed concurrently");
      }
    }
  }

  private static void postRefundJournalInTx(
      Connection conn, long accountId, long storageId,
      int cashRefund, int boundRefund, int cashAfter, int boundAfter) throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    ensureJournalTables(conn);
    long now = System.currentTimeMillis();
    long txId = openJournalTx(conn, now, "l069_cashshop_refund:" + storageId);
    String source = "system:cash_shop_refund";
    String sink = "account:" + accountId;
    int pair = 0;
    if (cashRefund > 0) {
      postCreditLeg(conn, txId, now, source, sink, "CASH", cashRefund, cashAfter, ++pair);
    }
    if (boundRefund > 0) {
      postCreditLeg(conn, txId, now, source, sink, "BOUND_CASH", boundRefund, boundAfter, ++pair);
    }
  }

  private static long openJournalTx(Connection conn, long timestamp, String requestKey)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(INSERT_JOURNAL_TX)) {
      ps.setLong(1, timestamp);
      ps.setInt(2, OPCODE_CASHSHOP_REFUND);
      ps.setString(3, requestKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(CODE_ALREADY_REFUNDED);
        }
        return rs.getLong(1);
      }
    }
  }

  private static void postCreditLeg(
      Connection conn, long txId, long timestamp, String source, String sink,
      String asset, int amount, int sinkAfter, int pair) throws SQLException {
    long sourceAfter = debitSystemAccount(conn, source, asset, amount);
    try (PreparedStatement ps = conn.prepareStatement(INSERT_JOURNAL_PAIR)) {
      ps.setLong(1, txId);
      ps.setLong(2, timestamp);
      ps.setString(3, source);
      ps.setString(4, sink);
      ps.setString(5, asset);
      ps.setLong(6, amount);
      ps.setInt(7, OPCODE_CASHSHOP_REFUND);
      ps.setLong(8, sourceAfter);
      ps.setInt(9, pair);
      ps.setLong(10, sinkAfter);
      if (ps.executeUpdate() != 2) {
        throw new SQLException("Incomplete cash refund journal pair");
      }
    }
  }

  private static long debitSystemAccount(Connection conn, String source, String asset, int amount)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(UPDATE_SYSTEM_BALANCE)) {
      ps.setString(1, source);
      ps.setString(2, asset);
      ps.setLong(3, -((long) amount));
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Failed to update cash system account");
        }
        return rs.getLong(1);
      }
    }
  }

  private static void ensureSplitTable(Connection conn) throws SQLException {
    if (TradeModels.tableExists(conn, SPLIT_TABLE)) {
      return;
    }
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_SPLIT_TABLE);
    }
  }

  private static void ensureJournalTables(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      try (ResultSet rs = st.executeQuery("PRAGMA foreign_keys")) {
        if (!rs.next() || rs.getInt(1) != 1) {
          throw new SQLException("Cash ledger requires SQLite foreign keys");
        }
      }
      if (TradeModels.tableExists(conn, JOURNAL_TABLE)) {
        return;
      }
      st.execute(CREATE_JOURNAL_TX);
      st.execute(CREATE_JOURNAL_ENTRY);
      st.execute(CREATE_SYSTEM_ACCOUNT);
      installImmutableTriggers(
          st, JOURNAL_TABLE, "tx_id=NEW.tx_id AND pair_no=NEW.pair_no AND side=NEW.side");
      installImmutableTriggers(
          st, "economy_cash_ledger_tx", "tx_id=NEW.tx_id OR request_key=NEW.request_key");
    }
  }

  private static void installImmutableTriggers(Statement st, String table, String dup)
      throws SQLException {
    for (String action : new String[] {"UPDATE", "DELETE", "INSERT"}) {
      String guard =
          "INSERT".equals(action)
              ? " WHEN EXISTS(SELECT 1 FROM " + table + " WHERE " + dup + ")"
              : "";
      st.execute(
          "CREATE TRIGGER IF NOT EXISTS " + table + "_immutable_" + action
              + " BEFORE " + action + " ON " + table + guard
              + " BEGIN SELECT RAISE(ABORT,'Immutable economy record'); END");
    }
  }
}
