/* 【模块职责】提供点券商城退货分账、返点联动撤回、整型上溢守卫与复式子账本贷方入账防御胶囊。
 * 【上游入口与下游输出】供 CashShopStore 与 P12EntitlementTransactions 在写事务内调用；读写 l078_cashshop_refund_split 与 economy_cash_*。
 * 【线程模型与不变量】仅在调用方既有 BEGIN IMMEDIATE 写事务内执行；确保原路分账、已领返点禁退、无整型回绕及复式账本严格守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】先于事务外调用 ensureSchema，改动后运行 CashExchangePointRaceTest 与点券基线回归。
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

public final class L078_CashShopRefundGuard {
  public static final String CODE_OK = "OK";
  public static final String CODE_REFUND_SPLIT_MISSING = "REFUND_SPLIT_MISSING";
  public static final String CODE_ALREADY_REFUNDED = "ALREADY_REFUNDED";
  public static final String CODE_REBATE_ALREADY_CLAIMED = "REBATE_ALREADY_CLAIMED";
  public static final String CODE_STORAGE_NOT_REFUNDABLE = "STORAGE_NOT_REFUNDABLE";
  public static final String CODE_OVERFLOW_REJECTED = "OVERFLOW_REJECTED";

  public static final int OPCODE_CASHSHOP_REFUND = 0xC30F;
  public static final int OPCODE_CASHSHOP_REBATE = 0xC30E;

  private static final String SPLIT_TABLE = "l078_cashshop_refund_split";
  private static final String POINT_LEDGER_TABLE = "p12_cashshop_point_ledger";
  private static final String CASH_STORAGE_TABLE = "character_cash_storage";
  private static final String JOURNAL_TABLE = "economy_cash_double_entry_journal";

  private static final String CREATE_SPLIT_TABLE = """
      CREATE TABLE IF NOT EXISTS l078_cashshop_refund_split (
        storage_id BIGINT PRIMARY KEY, account_id BIGINT NOT NULL,
        purchase_id TEXT NOT NULL, cash_paid INT NOT NULL, bound_paid INT NOT NULL,
        rebate_tx_id TEXT, state TEXT NOT NULL DEFAULT 'ACTIVE', created_at BIGINT NOT NULL
      )""";

  private static final String CREATE_SPLIT_INDEX =
      "CREATE INDEX IF NOT EXISTS idx_l078_refund_split_acct_state"
          + " ON l078_cashshop_refund_split(account_id, state)";

  private static final String CREATE_JOURNAL_TX = """
      CREATE TABLE IF NOT EXISTS economy_cash_ledger_tx (
        tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL,
        reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),
        request_key TEXT UNIQUE, UNIQUE(tx_id, timestamp_ms, reason_opcode)
      ) STRICT""";

  private static final String CREATE_JOURNAL_ENTRY = """
      CREATE TABLE IF NOT EXISTS economy_cash_double_entry_journal (
        tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL,
        source_account TEXT NOT NULL, sink_account TEXT NOT NULL, asset_type TEXT NOT NULL,
        delta_amount INTEGER NOT NULL CHECK(delta_amount BETWEEN -2147483647 AND 2147483647),
        reason_opcode INTEGER NOT NULL, balance_after INTEGER NOT NULL,
        pair_no INTEGER NOT NULL CHECK(pair_no > 0),
        side INTEGER NOT NULL CHECK(side IN (-1,1) AND side * delta_amount > 0),
        opposite INTEGER GENERATED ALWAYS AS (-delta_amount) STORED,
        PRIMARY KEY(tx_id,pair_no,side),
        CHECK(source_account <> sink_account), CHECK(asset_type IN ('CASH','BOUND_CASH')),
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
      ) STRICT, WITHOUT ROWID""";

  private static final String CREATE_SYSTEM_ACCOUNT = """
      CREATE TABLE IF NOT EXISTS economy_cash_system_account (
        account TEXT NOT NULL, asset TEXT NOT NULL CHECK(asset IN ('CASH','BOUND_CASH')),
        balance INTEGER NOT NULL, PRIMARY KEY(account,asset)
      ) STRICT, WITHOUT ROWID""";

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

  public record CancelResult(
      boolean ok, String code, int cashRefunded, int boundRefunded, int cashAfter, int boundAfter) {
    public static CancelResult rejected(String code) {
      return new CancelResult(false, code, 0, 0, 0, 0);
    }

    public static CancelResult success(int cashRef, int boundRef, int cashAfter, int boundAfter) {
      return new CancelResult(true, CODE_OK, cashRef, boundRef, cashAfter, boundAfter);
    }
  }

  private record SplitRecord(
      String purchaseId, int cashPaid, int boundPaid, String rebateTxId, String state) {}

  private record RebateRow(long ledgerId, String status) {}

  private record AccountBalances(int cash, int bound) {}

  private L078_CashShopRefundGuard() {}

  public static void ensureSchema(Database db) {
    if (db == null) {
      return;
    }
    try (Connection conn = db.open()) {
      ensureSchema(conn);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize L078 refund guard schema", failure);
    }
  }

  public static void ensureSchema(P12WaveStateDao stateDao) {
    if (stateDao != null && stateDao.database() != null) {
      ensureSchema(stateDao.database());
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    ensureSplitTable(conn);
    ensureJournalTables(conn);
  }

  public static void recordPurchaseSplitInTx(
      Connection conn,
      long accountId,
      long storageId,
      String purchaseId,
      int cashPaid,
      int boundPaid,
      String rebateTxId)
      throws SQLException {
    if (conn == null || accountId <= 0L || storageId <= 0L
        || purchaseId == null || purchaseId.isBlank()) {
      throw new BusinessRejectionException("Invalid purchase split identifiers");
    }
    if (cashPaid < 0 || boundPaid < 0 || (cashPaid == 0 && boundPaid == 0)) {
      throw new BusinessRejectionException("Invalid purchase split amounts");
    }
    if (!TradeModels.tableExists(conn, SPLIT_TABLE)) {
      ensureSplitTable(conn);
    }
    String sql =
        "INSERT INTO l078_cashshop_refund_split(storage_id,account_id,purchase_id,cash_paid,"
            + "bound_paid,rebate_tx_id,state,created_at) VALUES(?,?,?,?,?,?,'ACTIVE',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, storageId);
      ps.setLong(2, accountId);
      ps.setString(3, purchaseId);
      ps.setInt(4, cashPaid);
      ps.setInt(5, boundPaid);
      ps.setString(6, rebateTxId);
      ps.setLong(7, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  public static CancelResult executeGuardedCancelInTx(
      Connection conn, long accountId, int characterId, long storageId) throws SQLException {
    if (conn == null || accountId <= 0L || storageId <= 0L
        || !TradeModels.tableExists(conn, SPLIT_TABLE)) {
      return CancelResult.rejected(CODE_REFUND_SPLIT_MISSING);
    }
    SplitRecord split = loadSplitRecord(conn, storageId, accountId);
    if (split == null) {
      return CancelResult.rejected(CODE_REFUND_SPLIT_MISSING);
    }
    if (!"ACTIVE".equals(split.state())) {
      return CancelResult.rejected(CODE_ALREADY_REFUNDED);
    }
    if (!checkAndRevokeRebateInTx(conn, accountId, split)) {
      return CancelResult.rejected(CODE_REBATE_ALREADY_CLAIMED);
    }
    AccountBalances before = loadAccountBalances(conn, accountId);
    if (isOverflow(before.cash(), split.cashPaid())
        || isOverflow(before.bound(), split.boundPaid())) {
      throw new BusinessRejectionException(CODE_OVERFLOW_REJECTED);
    }
    markSplitRefunded(conn, storageId, accountId);
    markStorageRefundedIfPresent(conn, storageId, characterId);
    AccountBalances after =
        creditRefundSplitInTx(conn, accountId, split.cashPaid(), split.boundPaid());
    postCreditJournalInTx(
        conn, OPCODE_CASHSHOP_REFUND, "cashshop_refund:" + storageId, accountId,
        "cash_shop_refund", split.cashPaid(), split.boundPaid(), after.cash(), after.bound());
    return CancelResult.success(split.cashPaid(), split.boundPaid(), after.cash(), after.bound());
  }

  public static int creditRebateWithJournalInTx(
      Connection conn, long accountId, int amount, String idempotencyKey) throws SQLException {
    if (conn == null || accountId <= 0L || amount <= 0
        || idempotencyKey == null || idempotencyKey.isBlank()) {
      throw new BusinessRejectionException("Invalid rebate credit arguments");
    }
    String sql =
        "UPDATE account SET cash_point = cash_point + ?"
            + " WHERE id = ? AND cash_point >= 0 AND cash_point <= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, amount);
      ps.setLong(2, accountId);
      ps.setInt(3, Integer.MAX_VALUE - amount);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(CODE_OVERFLOW_REJECTED);
      }
    }
    int cashAfter = loadAccountBalances(conn, accountId).cash();
    postCreditJournalInTx(
        conn, OPCODE_CASHSHOP_REBATE, idempotencyKey, accountId,
        "cash_shop_rebate", amount, 0, cashAfter, 0);
    return cashAfter;
  }

  private static SplitRecord loadSplitRecord(Connection conn, long storageId, long accountId)
      throws SQLException {
    String sql =
        "SELECT purchase_id, cash_paid, bound_paid, rebate_tx_id, state"
            + " FROM l078_cashshop_refund_split WHERE storage_id = ? AND account_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, storageId);
      ps.setLong(2, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new SplitRecord(
                rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getString(4), rs.getString(5))
            : null;
      }
    }
  }

  private static boolean checkAndRevokeRebateInTx(
      Connection conn, long accountId, SplitRecord split) throws SQLException {
    if (!TradeModels.tableExists(conn, POINT_LEDGER_TABLE)) {
      return true;
    }
    RebateRow rebate = findLinkedRebateRow(conn, accountId, split);
    if (rebate == null || "REVOKED".equalsIgnoreCase(rebate.status())) {
      return true;
    }
    if ("CLAIMED".equalsIgnoreCase(rebate.status())
        || !"PENDING".equalsIgnoreCase(rebate.status())) {
      return false;
    }
    String sql =
        "UPDATE p12_cashshop_point_ledger SET status = 'REVOKED'"
            + " WHERE ledger_id = ? AND account_id = ? AND status = 'PENDING'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, rebate.ledgerId());
      ps.setLong(2, accountId);
      return ps.executeUpdate() == 1;
    }
  }

  private static RebateRow findLinkedRebateRow(
      Connection conn, long accountId, SplitRecord split) throws SQLException {
    long rebateRef = parsePositiveLong(split.rebateTxId());
    if (rebateRef > 0L) {
      String sql =
          "SELECT ledger_id, status FROM p12_cashshop_point_ledger"
              + " WHERE account_id = ? AND (ledger_id = ? OR purchase_log_id = ?)"
              + " ORDER BY ledger_id ASC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, accountId);
        ps.setLong(2, rebateRef);
        ps.setLong(3, rebateRef);
        return readSingleRebateRow(ps);
      }
    }
    long purchaseRef = parsePositiveLong(split.purchaseId());
    if (purchaseRef <= 0L) {
      return null;
    }
    String sql =
        "SELECT ledger_id, status FROM p12_cashshop_point_ledger"
            + " WHERE account_id = ? AND purchase_log_id = ? ORDER BY ledger_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, purchaseRef);
      return readSingleRebateRow(ps);
    }
  }

  private static RebateRow readSingleRebateRow(PreparedStatement ps) throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      return rs.next() ? new RebateRow(rs.getLong(1), rs.getString(2)) : null;
    }
  }

  private static void markSplitRefunded(Connection conn, long storageId, long accountId)
      throws SQLException {
    String sql =
        "UPDATE l078_cashshop_refund_split SET state = 'REFUNDED'"
            + " WHERE storage_id = ? AND account_id = ? AND state = 'ACTIVE'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, storageId);
      ps.setLong(2, accountId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(CODE_ALREADY_REFUNDED);
      }
    }
  }

  private static void markStorageRefundedIfPresent(
      Connection conn, long storageId, int characterId) throws SQLException {
    if (characterId <= 0 || !TradeModels.tableExists(conn, CASH_STORAGE_TABLE)) {
      return;
    }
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

  private static AccountBalances creditRefundSplitInTx(
      Connection conn, long accountId, int cashPaid, int boundPaid) throws SQLException {
    String sql =
        "UPDATE account SET cash_point = cash_point + ?, bound_cash_point = bound_cash_point + ?"
            + " WHERE id = ? AND cash_point >= 0 AND cash_point <= ?"
            + " AND bound_cash_point >= 0 AND bound_cash_point <= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, cashPaid);
      ps.setInt(2, boundPaid);
      ps.setLong(3, accountId);
      ps.setInt(4, Integer.MAX_VALUE - cashPaid);
      ps.setInt(5, Integer.MAX_VALUE - boundPaid);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(CODE_OVERFLOW_REJECTED);
      }
    }
    return loadAccountBalances(conn, accountId);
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
        return new AccountBalances(rs.getInt(1), rs.getInt(2));
      }
    }
  }

  private static void postCreditJournalInTx(
      Connection conn, int opcode, String requestKey, long accountId, String systemSource,
      int cashAmount, int boundAmount, int cashAfter, int boundAfter) throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    ensureJournalTables(conn);
    long now = System.currentTimeMillis();
    long txId = openJournalTx(conn, now, opcode, requestKey);
    String source = "system:" + systemSource;
    String sink = "account:" + accountId;
    int pair = 0;
    if (cashAmount > 0) {
      postCreditLeg(conn, txId, now, opcode, source, sink, "CASH", cashAmount, cashAfter, ++pair);
    }
    if (boundAmount > 0) {
      postCreditLeg(
          conn, txId, now, opcode, source, sink, "BOUND_CASH", boundAmount, boundAfter, ++pair);
    }
  }

  private static long openJournalTx(
      Connection conn, long timestamp, int opcode, String requestKey) throws SQLException {
    try (PreparedStatement check =
        conn.prepareStatement("SELECT count(*) FROM economy_cash_ledger_tx WHERE request_key=?")) {
      check.setString(1, requestKey);
      try (ResultSet rs = check.executeQuery()) {
        if (rs.next() && rs.getLong(1) != 0L) {
          throw new BusinessRejectionException("Duplicate cash journal key: " + requestKey);
        }
      }
    }
    try (PreparedStatement ps = conn.prepareStatement(INSERT_JOURNAL_TX)) {
      ps.setLong(1, timestamp);
      ps.setInt(2, opcode);
      ps.setString(3, requestKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Duplicate cash journal key: " + requestKey);
        }
        return rs.getLong(1);
      }
    }
  }

  private static void postCreditLeg(
      Connection conn, long txId, long timestamp, int opcode, String source,
      String sink, String asset, int amount, int sinkAfter, int pair) throws SQLException {
    long sourceAfter;
    try (PreparedStatement ps = conn.prepareStatement(UPDATE_SYSTEM_BALANCE)) {
      ps.setString(1, source);
      ps.setString(2, asset);
      ps.setLong(3, -((long) amount));
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Failed to update cash system account");
        }
        sourceAfter = rs.getLong(1);
      }
    }
    try (PreparedStatement ps = conn.prepareStatement(INSERT_JOURNAL_PAIR)) {
      ps.setLong(1, txId);
      ps.setLong(2, timestamp);
      ps.setString(3, source);
      ps.setString(4, sink);
      ps.setString(5, asset);
      ps.setLong(6, amount);
      ps.setInt(7, opcode);
      ps.setLong(8, sourceAfter);
      ps.setInt(9, pair);
      ps.setLong(10, sinkAfter);
      if (ps.executeUpdate() != 2) {
        throw new SQLException("Incomplete cash credit/debit pair");
      }
    }
  }

  private static void ensureSplitTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_SPLIT_TABLE);
      st.execute(CREATE_SPLIT_INDEX);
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
      installTriggers(st, JOURNAL_TABLE, "tx_id=NEW.tx_id AND pair_no=NEW.pair_no AND side=NEW.side");
      installTriggers(st, "economy_cash_ledger_tx", "tx_id=NEW.tx_id OR request_key=NEW.request_key");
    }
  }

  private static void installTriggers(Statement st, String table, String dup) throws SQLException {
    for (String action : new String[] {"UPDATE", "DELETE", "INSERT"}) {
      String guard = "INSERT".equals(action)
          ? " WHEN EXISTS(SELECT 1 FROM " + table + " WHERE " + dup + ")" : "";
      st.execute("CREATE TRIGGER IF NOT EXISTS " + table + "_immutable_" + action
          + " BEFORE " + action + " ON " + table + guard
          + " BEGIN SELECT RAISE(ABORT,'Immutable economy record'); END");
    }
  }

  private static boolean isOverflow(int current, int delta) {
    return delta > 0 && current > Integer.MAX_VALUE - delta;
  }

  private static long parsePositiveLong(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0L;
    }
    try {
      return Math.max(0L, Long.parseLong(raw.trim()));
    } catch (NumberFormatException ignored) {
      return 0L;
    }
  }
}
