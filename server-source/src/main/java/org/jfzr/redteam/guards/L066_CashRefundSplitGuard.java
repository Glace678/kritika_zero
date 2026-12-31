/* 【模块职责】维护点券保存箱条目的不可变实付拆分快照，并在退款时执行原子消费、原路入账与复式退款流水。
 * 【上游入口与下游输出】供 CashShopStore.deliverAndDebit 与 cancelPurchaseInTx 在同一事务内调用；写 l066_cash_payment_split 与 economy_cash_*。
 * 【线程模型与不变量】仅在调用方既有 SQLite 写事务内执行；每个 storageId 仅可消费一次，绑定点券永不洗白为非绑定点券且禁止超额或溢出退款。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改拆分表或复式账本入账后需重跑 L066_ShopBuyBackSellFuzzTest 与 6 项商店/回购回归。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

public final class L066_CashRefundSplitGuard {
  public static final int OP_CASHSHOP_CANCEL_PURCHASE = 0x5706;
  private static final String SYSTEM_SINK = "cash_shop";

  private static final String CREATE_SPLIT_TABLE = """
      CREATE TABLE IF NOT EXISTS l066_cash_payment_split (
        storage_id INTEGER PRIMARY KEY CHECK(storage_id > 0),
        purchase_log_id INTEGER NOT NULL UNIQUE CHECK(purchase_log_id > 0),
        cash_cost INTEGER NOT NULL CHECK(cash_cost >= 0),
        bound_cost INTEGER NOT NULL CHECK(bound_cost >= 0),
        total_cost INTEGER GENERATED ALWAYS AS (cash_cost + bound_cost) STORED,
        status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK(status IN ('ACTIVE', 'REFUNDED')),
        created_at_ms INTEGER NOT NULL,
        refunded_at_ms INTEGER,
        CHECK(cash_cost + bound_cost > 0)
      ) STRICT
      """;

  private static final String CREATE_CASH_TX = """
      CREATE TABLE IF NOT EXISTS economy_cash_ledger_tx (
        tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL,
        reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),
        request_key TEXT UNIQUE, UNIQUE(tx_id, timestamp_ms, reason_opcode)
      ) STRICT
      """;

  private static final String CREATE_CASH_JOURNAL = """
      CREATE TABLE IF NOT EXISTS economy_cash_double_entry_journal (
        tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL,
        source_account TEXT NOT NULL, sink_account TEXT NOT NULL,
        asset_type TEXT NOT NULL,
        delta_amount INTEGER NOT NULL CHECK(delta_amount BETWEEN -2147483647 AND 2147483647),
        reason_opcode INTEGER NOT NULL, balance_after INTEGER NOT NULL,
        pair_no INTEGER NOT NULL CHECK(pair_no > 0),
        side INTEGER NOT NULL CHECK(side IN (-1,1) AND side * delta_amount > 0),
        opposite INTEGER GENERATED ALWAYS AS (-delta_amount) STORED,
        PRIMARY KEY(tx_id,pair_no,side),
        CHECK(source_account <> sink_account),
        CHECK(asset_type IN ('CASH','BOUND_CASH')),
        CHECK((source_account GLOB 'account:[1-9]*' OR source_account GLOB 'system:?*')
              AND (sink_account GLOB 'account:[1-9]*' OR sink_account GLOB 'system:?*')),
        CHECK(balance_after>=0 OR (side<0 AND source_account GLOB 'system:*')
              OR (side>0 AND sink_account GLOB 'system:*')),
        FOREIGN KEY(tx_id,timestamp_ms,reason_opcode)
          REFERENCES economy_cash_ledger_tx(tx_id,timestamp_ms,reason_opcode),
        UNIQUE(tx_id,pair_no,source_account,sink_account,asset_type,delta_amount),
        FOREIGN KEY(tx_id,pair_no,source_account,sink_account,asset_type,opposite)
          REFERENCES economy_cash_double_entry_journal(
            tx_id,pair_no,source_account,sink_account,asset_type,delta_amount)
          DEFERRABLE INITIALLY DEFERRED
      ) STRICT, WITHOUT ROWID
      """;

  private static final String CREATE_CASH_SYSTEM = """
      CREATE TABLE IF NOT EXISTS economy_cash_system_account (
        account TEXT NOT NULL,
        asset TEXT NOT NULL CHECK(asset IN ('CASH','BOUND_CASH')),
        balance INTEGER NOT NULL,
        PRIMARY KEY(account,asset)
      ) STRICT, WITHOUT ROWID
      """;

  private static final String INSERT_JOURNAL_PAIR = """
      INSERT INTO economy_cash_double_entry_journal
        (tx_id,timestamp_ms,source_account,sink_account,asset_type,
         delta_amount,reason_opcode,balance_after,pair_no,side)
      VALUES (?1,?2,?3,?4,?5,-?6,?7,?8,?9,-1),
             (?1,?2,?3,?4,?5, ?6,?7,?10,?9,1)
      """;

  private static final String SYSTEM_BALANCE_SQL = """
      INSERT INTO economy_cash_system_account(account,asset,balance) VALUES(?,?,?)
      ON CONFLICT(account,asset) DO UPDATE SET balance=balance+excluded.balance
      RETURNING balance
      """;

  public record PaymentSplit(
      long storageId, long purchaseLogId, int cashCost, int boundCost, boolean legacyFallback) {
    public int totalCost() {
      return cashCost + boundCost;
    }
  }

  public record RefundBalances(int cashAfter, int boundAfter) {}

  public record RefundOutcome(PaymentSplit split, int cashAfter, int boundAfter) {
    public int totalRefund() {
      return split.totalCost();
    }
  }

  private record LegacyOrderKey(long accountId, int characterId, String productId) {}

  private L066_CashRefundSplitGuard() {}

  public static void ensureSchemaInTx(Connection connection) throws SQLException {
    if (connection == null) {
      throw new BusinessRejectionException("Connection is required");
    }
    try (Statement statement = connection.createStatement()) {
      statement.execute(CREATE_SPLIT_TABLE);
    }
  }

  public static void recordPaymentSplitInTx(
      Connection connection, long storageId, long purchaseLogId, int cashCost, int boundCost)
      throws SQLException {
    validateSplitArgs(connection, storageId, purchaseLogId, cashCost, boundCost);
    ensureSchemaInTx(connection);
    int inserted = execUpdate(
        connection,
        "INSERT OR IGNORE INTO l066_cash_payment_split"
            + "(storage_id, purchase_log_id, cash_cost, bound_cost, status, created_at_ms)"
            + " VALUES(?, ?, ?, ?, 'ACTIVE', ?)",
        storageId,
        purchaseLogId,
        cashCost,
        boundCost,
        System.currentTimeMillis());
    if (inserted != 1) {
      throw new BusinessRejectionException("Duplicate payment split for storage or purchase log");
    }
  }

  public static PaymentSplit resolveAndConsumeRefundSplitInTx(
      Connection connection, long storageId) throws SQLException {
    if (connection == null || storageId <= 0L) {
      throw new BusinessRejectionException("Invalid refund storage id");
    }
    ensureSchemaInTx(connection);
    PaymentSplit consumed = consumeRecordedSplitInTx(connection, storageId);
    if (consumed != null) {
      return consumed;
    }
    if (queryLong(connection, "SELECT count(*) FROM l066_cash_payment_split WHERE storage_id = ?", storageId) != 0L) {
      throw new BusinessRejectionException("Payment split already refunded");
    }
    return resolveAndConsumeLegacySplitInTx(connection, storageId);
  }

  public static RefundBalances creditRefundSplitInTx(
      Connection connection, long accountId, long storageId, PaymentSplit split)
      throws SQLException {
    validateCreditArgs(connection, accountId, storageId, split);
    int[] current = readAccountBalances(connection, accountId);
    long nextCash = (long) current[0] + split.cashCost();
    long nextBound = (long) current[1] + split.boundCost();
    if (current[0] < 0 || current[1] < 0
        || nextCash > Integer.MAX_VALUE || nextBound > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Refund would overflow account cash balance");
    }
    int updated = execUpdate(
        connection,
        "UPDATE account SET cash_point = cash_point + ?, bound_cash_point = bound_cash_point + ?"
            + " WHERE id = ? AND cash_point = ? AND bound_cash_point = ?",
        split.cashCost(),
        split.boundCost(),
        accountId,
        current[0],
        current[1]);
    if (updated != 1) {
      throw new BusinessRejectionException("Account refund update failed");
    }
    int cashAfter = (int) nextCash;
    int boundAfter = (int) nextBound;
    if (UnifiedGameLedgerRepository.enabled()) {
      recordRefundJournalInTx(
          connection,
          OP_CASHSHOP_CANCEL_PURCHASE,
          "l066_refund:" + storageId,
          accountId,
          split.cashCost(),
          split.boundCost(),
          cashAfter,
          boundAfter);
    }
    return new RefundBalances(cashAfter, boundAfter);
  }

  public static RefundOutcome refundSplitInTx(
      Connection connection, long accountId, long storageId) throws SQLException {
    PaymentSplit split = resolveAndConsumeRefundSplitInTx(connection, storageId);
    RefundBalances balances = creditRefundSplitInTx(connection, accountId, storageId, split);
    return new RefundOutcome(split, balances.cashAfter(), balances.boundAfter());
  }

  private static void validateSplitArgs(
      Connection connection, long storageId, long purchaseLogId, int cashCost, int boundCost) {
    if (connection == null || storageId <= 0L || purchaseLogId <= 0L) {
      throw new BusinessRejectionException("Invalid payment split identifiers");
    }
    long total = (long) cashCost + (long) boundCost;
    if (cashCost < 0 || boundCost < 0 || total <= 0L || total > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid payment split amounts");
    }
  }

  private static void validateCreditArgs(
      Connection connection, long accountId, long storageId, PaymentSplit split) {
    if (connection == null || accountId <= 0L || storageId <= 0L || split == null) {
      throw new BusinessRejectionException("Invalid refund credit arguments");
    }
    long total = (long) split.cashCost() + (long) split.boundCost();
    if (split.cashCost() < 0 || split.boundCost() < 0
        || total <= 0L || total > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid refund split amounts");
    }
  }

  private static PaymentSplit consumeRecordedSplitInTx(Connection connection, long storageId)
      throws SQLException {
    String sql =
        "UPDATE l066_cash_payment_split SET status = 'REFUNDED', refunded_at_ms = ?"
            + " WHERE storage_id = ? AND status = 'ACTIVE'"
            + " RETURNING purchase_log_id, cash_cost, bound_cost";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, System.currentTimeMillis());
      stmt.setLong(2, storageId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new PaymentSplit(storageId, rows.getLong(1), rows.getInt(2), rows.getInt(3), false);
      }
    }
  }

  private static PaymentSplit resolveAndConsumeLegacySplitInTx(
      Connection connection, long storageId) throws SQLException {
    LegacyOrderKey key = loadLegacyStorageOrderKey(connection, storageId);
    assertLegacyRefundQuotaAvailable(connection, key);
    long[] logAndMinPrice = loadLowestUnconsumedPaidLog(connection, key);
    long purchaseLogId = logAndMinPrice[0];
    int minPaid = (int) logAndMinPrice[1];
    long now = System.currentTimeMillis();
    int inserted = execUpdate(
        connection,
        "INSERT OR IGNORE INTO l066_cash_payment_split"
            + "(storage_id, purchase_log_id, cash_cost, bound_cost, status,"
            + " created_at_ms, refunded_at_ms) VALUES(?, ?, 0, ?, 'REFUNDED', ?, ?)",
        storageId,
        purchaseLogId,
        minPaid,
        now,
        now);
    if (inserted != 1) {
      throw new BusinessRejectionException("Legacy refund split consumption conflict");
    }
    return new PaymentSplit(storageId, purchaseLogId, 0, minPaid, true);
  }

  private static LegacyOrderKey loadLegacyStorageOrderKey(Connection connection, long storageId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_cash_storage")
        || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "cash_purchase_log")) {
      throw new BusinessRejectionException("Legacy refund tables unavailable");
    }
    String sql =
        "SELECT ch.account_id, st.character_id, st.product_id, st.status"
            + " FROM character_cash_storage st"
            + " JOIN game_character ch ON ch.id = st.character_id AND ch.delete_at IS NULL"
            + " WHERE st.id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, storageId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Legacy storage entry not found");
        }
        String productId = rows.getString(3);
        if (!"STORED".equals(rows.getString(4)) || productId == null || productId.isBlank()) {
          throw new BusinessRejectionException("Legacy storage entry not refundable");
        }
        return new LegacyOrderKey(rows.getLong(1), rows.getInt(2), productId);
      }
    }
  }

  private static void assertLegacyRefundQuotaAvailable(Connection connection, LegacyOrderKey key)
      throws SQLException {
    String sql =
        "SELECT SUM(CASE WHEN result = 'OK' THEN 1 ELSE 0 END),"
            + " SUM(CASE WHEN result = 'REFUND' THEN 1 ELSE 0 END)"
            + " FROM cash_purchase_log"
            + " WHERE account_id = ? AND character_id = ? AND product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, key.accountId());
      stmt.setInt(2, key.characterId());
      stmt.setString(3, key.productId());
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next() || rows.getInt(1) <= rows.getInt(2)) {
          throw new BusinessRejectionException("No refundable legacy purchase log");
        }
      }
    }
  }

  private static long[] loadLowestUnconsumedPaidLog(Connection connection, LegacyOrderKey key)
      throws SQLException {
    String sql =
        "SELECT id, price_point FROM cash_purchase_log"
            + " WHERE account_id = ? AND character_id = ? AND product_id = ?"
            + "   AND result = 'OK' AND price_point > 0"
            + "   AND id NOT IN (SELECT purchase_log_id FROM l066_cash_payment_split)"
            + " ORDER BY price_point ASC, id ASC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, key.accountId());
      stmt.setInt(2, key.characterId());
      stmt.setString(3, key.productId());
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next() || rows.getInt(2) <= 0) {
          throw new BusinessRejectionException("No unconsumed legacy purchase price");
        }
        return new long[] {rows.getLong(1), rows.getInt(2)};
      }
    }
  }

  private static int[] readAccountBalances(Connection connection, long accountId)
      throws SQLException {
    String sql = "SELECT cash_point, bound_cash_point FROM account WHERE id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account not found for refund");
        }
        return new int[] {rows.getInt(1), rows.getInt(2)};
      }
    }
  }

  private static void recordRefundJournalInTx(
      Connection connection,
      int opcode,
      String requestKey,
      long accountId,
      int cashRefund,
      int boundRefund,
      int cashAfter,
      int boundAfter)
      throws SQLException {
    assertRefundPostconditions(connection, accountId, cashRefund, boundRefund, cashAfter, boundAfter);
    installCashJournalSchema(connection);
    long timestamp = System.currentTimeMillis();
    long txId = openCashJournalTx(connection, timestamp, opcode, requestKey);
    String source = "system:" + SYSTEM_SINK;
    String sink = "account:" + accountId;
    int pair = 0;
    if (cashRefund > 0) {
      postRefundLeg(connection, txId, timestamp, opcode, source, sink, "CASH", cashRefund, cashAfter, ++pair);
    }
    if (boundRefund > 0) {
      postRefundLeg(
          connection, txId, timestamp, opcode, source, sink, "BOUND_CASH", boundRefund, boundAfter, ++pair);
    }
  }

  private static void assertRefundPostconditions(
      Connection connection,
      long accountId,
      int cashRefund,
      int boundRefund,
      int cashAfter,
      int boundAfter)
      throws SQLException {
    if (cashRefund > 0 && queryLong(
        connection,
        "SELECT count(*) FROM account WHERE id=? AND typeof(cash_point)='integer' AND cash_point=?",
        accountId,
        cashAfter) != 1L) {
      throw new BusinessRejectionException("Cash refund postcondition failed");
    }
    if (boundRefund > 0 && queryLong(
        connection,
        "SELECT count(*) FROM account WHERE id=? AND typeof(bound_cash_point)='integer'"
            + " AND bound_cash_point=?",
        accountId,
        boundAfter) != 1L) {
      throw new BusinessRejectionException("Bound cash refund postcondition failed");
    }
  }

  private static long openCashJournalTx(
      Connection connection, long timestamp, int opcode, String requestKey) throws SQLException {
    if (requestKey != null
        && queryLong(connection, "SELECT count(*) FROM economy_cash_ledger_tx WHERE request_key=?", requestKey) != 0L) {
      throw new BusinessRejectionException("Duplicate cash refund journal settlement");
    }
    return queryLong(
        connection,
        "INSERT INTO economy_cash_ledger_tx(timestamp_ms,reason_opcode,request_key)"
            + " VALUES(?,?,?) ON CONFLICT(request_key) DO NOTHING RETURNING tx_id",
        timestamp,
        opcode,
        requestKey);
  }

  private static void postRefundLeg(
      Connection connection,
      long txId,
      long timestamp,
      int opcode,
      String source,
      String sink,
      String asset,
      int amount,
      int sinkAfter,
      int pair)
      throws SQLException {
    long sourceAfter = queryLong(connection, SYSTEM_BALANCE_SQL, source, asset, -((long) amount));
    int written = execUpdate(
        connection, INSERT_JOURNAL_PAIR,
        txId, timestamp, source, sink, asset, amount, opcode, sourceAfter, pair, sinkAfter);
    if (written != 2) {
      throw new SQLException("Incomplete cash refund credit/debit pair");
    }
  }

  private static void installCashJournalSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      try (ResultSet rows = statement.executeQuery("PRAGMA foreign_keys")) {
        if (!rows.next() || rows.getInt(1) != 1) {
          throw new SQLException("Cash ledger requires SQLite foreign keys");
        }
      }
      if (StockIdentity.table(connection, "economy_cash_double_entry_journal")) {
        return;
      }
      statement.execute(CREATE_CASH_TX);
      statement.execute(CREATE_CASH_JOURNAL);
      statement.execute(CREATE_CASH_SYSTEM);
      installImmutableTriggers(
          statement,
          "economy_cash_double_entry_journal",
          "tx_id=NEW.tx_id AND pair_no=NEW.pair_no AND side=NEW.side");
      installImmutableTriggers(
          statement,
          "economy_cash_ledger_tx",
          "tx_id=NEW.tx_id OR request_key=NEW.request_key");
    }
  }

  private static void installImmutableTriggers(
      Statement statement, String table, String duplicatePredicate) throws SQLException {
    for (String action : new String[] {"UPDATE", "DELETE", "INSERT"}) {
      String guard = "";
      if ("INSERT".equals(action)) {
        guard = " WHEN EXISTS(SELECT 1 FROM " + table + " WHERE " + duplicatePredicate + ")";
      }
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS " + table + "_immutable_" + action
              + " BEFORE " + action + " ON " + table + guard
              + " BEGIN SELECT RAISE(ABORT,'Immutable economy record'); END");
    }
  }

  private static int execUpdate(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      return stmt.executeUpdate();
    }
  }

  private static long queryLong(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Expected scalar row for query");
        }
        return rows.getLong(1);
      }
    }
  }
}
