/* 【模块职责】验证线上面对面交易主路径自动复式落账与 L067_LiveTradeLedgerBridgeGuard 幂等对账入口。
 * 【上游入口与下游输出】在独立临时 SQLite 库中执行 TradeTransactionService 与 L067 桥接胶囊，断言自动落账、防重、幂等补录及残缺分录拒绝。
 * 【线程模型与不变量】单进程隔离临时库，不修改存量存档；主路径成交必落 txRows=1 且借贷严格平衡，残缺或金额不符必显式报错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 TradeSettlement 自动记账键或 L067 桥接对账规则后复跑本测试。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels.SettlementResult;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L067_LiveTradeLedgerBridgeGuard;
import org.jfzr.redteam.guards.L067_LiveTradeLedgerBridgeGuard.TradeLedgerCommitSnapshot;
import org.jfzr.redteam.guards.L067_LiveTradeLedgerBridgeGuard.TradeLedgerReceipt;

public final class L067_LiveTradeLedgerIdempotencyTest {
  private static int checks;

  private L067_LiveTradeLedgerIdempotencyTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-idempotency-");
    try (Database db = new Database(dir.resolve("l067_idempotency.db").toString(), SoloBalance.VANILLA)) {
      initFixture(db);
      String liveTradeId = verifyLiveAutoSettlementAndIdempotency(db);
      verifyLiveItemSwapAutoSettlement(db);
      verifyLegacyFallbackBackfill(db);
      verifyAmountMismatchRejected(db, liveTradeId);
      verifyCorruptedJournalRejected(dir);
    }
    System.out.println("PASS L067_LiveTradeLedgerIdempotencyTest checks=" + checks);
  }

  private static String verifyLiveAutoSettlementAndIdempotency(Database db) throws Exception {
    var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    String tradeId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
    svc.putCurrencyOffer(1L, tradeId, 1000L, 200L);
    TradeSession confirmed = svc.firstConfirm(1L, tradeId, svc.getSession(tradeId).version());
    SettlementResult settled = svc.secondConfirmAndSettle(2L, tradeId, confirmed.version());
    check("COMMITTED".equals(settled.status()), "live currency trade committed");
    check(settled.diaFee() == 10L, "5% dia fee on 200 DIA equals 10");

    String key = L067_LiveTradeLedgerBridgeGuard.TRADE_KEY_PREFIX + tradeId;
    long txRows = scalar(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?", key);
    long txId = scalar(db, "SELECT tx_id FROM economy_ledger_tx WHERE request_key=?", key);
    long journalRows = scalar(db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE tx_id=?", txId);
    check(txRows == 1L, "main path auto-recorded txRows == 1");
    check(journalRows == 10L, "main path auto-recorded journalRows == 10 (got " + journalRows + ")");
    assertBalancedAndEscrowZero(db, txId, key);
    check(feeBalance(db) == 10L, "system:trade_fee credited 10 DIA by main path");

    TradeSession committedSession = svc.getSession(tradeId);
    BusinessRejectionException dup = expectThrows(BusinessRejectionException.class,
        () -> runRecordCommittedTrade(db, committedSession, settled),
        "duplicate recordCommittedTrade must be rejected");
    check(dup.getMessage() != null && dup.getMessage().contains("Duplicate settlement"),
        "duplicate rejection message contains Duplicate settlement");

    TradeLedgerReceipt first = runEnsureOrVerify(db, committedSession, settled);
    TradeLedgerReceipt second = runEnsureOrVerify(db, committedSession, settled);
    check(first.equals(second), "repeated ensureOrVerifyRecorded returns identical receipt");
    check(first.txId() == txId && first.doubleEntryRows() == 10 && first.totalDiaFee() == 10L,
        "ensureOrVerifyRecorded returns existing txId and 10 journal rows");
    check(scalar(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?", key) == 1L,
        "idempotent verification did not duplicate tx row");
    check(scalar(db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE tx_id=?", txId) == 10L,
        "idempotent verification did not duplicate journal rows");
    check(feeBalance(db) == 10L, "idempotent verification did not double-credit fee");
    return tradeId;
  }

  private static void verifyLiveItemSwapAutoSettlement(Database db) throws Exception {
    var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    String tradeId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
    svc.putCurrencyOffer(1L, tradeId, 1000L, 200L);
    svc.putItem(1L, tradeId, 0, 0, 1, 1001L);
    svc.putItem(2L, tradeId, 0, 0, 1, 2001L);
    TradeSession confirmed = svc.firstConfirm(1L, tradeId, svc.getSession(tradeId).version());
    SettlementResult settled = svc.secondConfirmAndSettle(2L, tradeId, confirmed.version());
    TradeSession committedSession = svc.getSession(tradeId);

    String key = L067_LiveTradeLedgerBridgeGuard.TRADE_KEY_PREFIX + tradeId;
    long txId = scalar(db, "SELECT tx_id FROM economy_ledger_tx WHERE request_key=?", key);
    check(scalar(db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE tx_id=?", txId) == 14L,
        "item+currency live trade auto-recorded 14 journal rows");
    TradeLedgerReceipt receipt = runEnsureOrVerify(db, committedSession, settled);
    check(receipt.txId() == txId && receipt.doubleEntryRows() == 14 && receipt.itemsRecorded() == 2,
        "ensureOrVerifyRecorded reconciles 14 rows and 2 transferred items");
    check(feeBalance(db) == 20L, "cumulative system:trade_fee equals 20 DIA");
  }

  private static void verifyLegacyFallbackBackfill(Database db) throws Exception {
    String prev = System.getProperty("jfzr.ledger.legacyFallback");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      String tradeId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
      svc.putCurrencyOffer(1L, tradeId, 500L, 100L);
      TradeSession confirmed = svc.firstConfirm(1L, tradeId, svc.getSession(tradeId).version());
      SettlementResult settled = svc.secondConfirmAndSettle(2L, tradeId, confirmed.version());
      TradeSession committedSession = svc.getSession(tradeId);
      String key = L067_LiveTradeLedgerBridgeGuard.TRADE_KEY_PREFIX + tradeId;

      check(scalar(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?", key) == 0L,
          "legacyFallback mode skipped auto ledger recording");
      TradeLedgerReceipt backfilled = runEnsureOrVerify(db, committedSession, settled);
      check(backfilled.doubleEntryRows() == 10 && backfilled.totalDiaFee() == 5L,
          "ensureOrVerifyRecorded backfilled 10 journal rows and 5 DIA fee");
      check(feeBalance(db) == 25L, "backfill credited 5 DIA fee");

      TradeLedgerReceipt idempotent = runEnsureOrVerify(db, committedSession, settled);
      check(backfilled.equals(idempotent), "second ensureOrVerifyRecorded after backfill is idempotent");
      expectThrows(BusinessRejectionException.class,
          () -> runRecordCommittedTrade(db, committedSession, settled),
          "recordCommittedTrade rejects duplicate after backfill");
    } finally {
      if (prev == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", prev);
      }
    }
  }

  private static void verifyAmountMismatchRejected(Database db, String liveTradeId) throws Exception {
    var wrongAmountSnapshot = new TradeLedgerCommitSnapshot(
        liveTradeId, 1L, 2L,
        5000L, 5000L, 1000L, 1000L,
        500L, 0L, 200L, 0L,
        4500L, 5500L, 800L, 1190L,
        10L, List.of());
    expectThrows(BusinessRejectionException.class,
        () -> runEnsureSnapshot(db, wrongAmountSnapshot),
        "ensureOrVerifyRecorded must reject snapshot whose amount differs from recorded journal");
  }

  private static void verifyCorruptedJournalRejected(Path dir) throws Exception {
    try (Database badDb = new Database(dir.resolve("l067_corrupted.db").toString(), SoloBalance.VANILLA)) {
      exec(badDb, "CREATE TABLE economy_ledger_tx ("
          + "tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL, "
          + "reason_opcode INTEGER NOT NULL, request_key TEXT UNIQUE)");
      exec(badDb, "CREATE TABLE economy_double_entry_journal ("
          + "tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL, "
          + "source_account TEXT NOT NULL, sink_account TEXT NOT NULL, "
          + "asset_type TEXT NOT NULL, item_uid INTEGER NOT NULL, "
          + "delta_amount INTEGER NOT NULL, reason_opcode INTEGER NOT NULL, "
          + "balance_after INTEGER NOT NULL, pair_no INTEGER NOT NULL, side INTEGER NOT NULL)");
      int op = L067_LiveTradeLedgerBridgeGuard.TRADE_SETTLE_OPCODE;

      // 1. Incomplete journal rows (only 2 rows instead of expected 4 rows for 100 GOLD trade).
      exec(badDb, "INSERT INTO economy_ledger_tx(tx_id,timestamp_ms,reason_opcode,request_key) "
          + "VALUES (1, 1000, " + op + ", 'trade:partial-1')");
      exec(badDb, "INSERT INTO economy_double_entry_journal VALUES "
          + "(1,1000,'character:1','trade:partial-1','GOLD',0,-100," + op + ",900,1,-1),"
          + "(1,1000,'character:1','trade:partial-1','GOLD',0, 100," + op + ",100,1, 1)");
      var partialSnap = new TradeLedgerCommitSnapshot(
          "partial-1", 1L, 2L, 1000L, 1000L, 0L, 0L, 100L, 0L, 0L, 0L,
          900L, 1100L, 0L, 0L, 0L, List.of());
      expectThrows(BusinessRejectionException.class,
          () -> runEnsureSnapshot(badDb, partialSnap),
          "ensureOrVerifyRecorded must reject incomplete journal rows");

      // 2. Unbalanced debit/credit pair with matching row count (4 rows, delta sum != 0).
      exec(badDb, "INSERT INTO economy_ledger_tx(tx_id,timestamp_ms,reason_opcode,request_key) "
          + "VALUES (2, 1000, " + op + ", 'trade:unbalanced-2')");
      exec(badDb, "INSERT INTO economy_double_entry_journal VALUES "
          + "(2,1000,'character:1','trade:unbalanced-2','GOLD',0,-100," + op + ",900,1,-1),"
          + "(2,1000,'character:1','trade:unbalanced-2','GOLD',0, 101," + op + ",101,1, 1),"
          + "(2,1000,'trade:unbalanced-2','character:2','GOLD',0,-100," + op + ",0,2,-1),"
          + "(2,1000,'trade:unbalanced-2','character:2','GOLD',0, 100," + op + ",1100,2,1)");
      var unbalancedSnap = new TradeLedgerCommitSnapshot(
          "unbalanced-2", 1L, 2L, 1000L, 1000L, 0L, 0L, 100L, 0L, 0L, 0L,
          900L, 1100L, 0L, 0L, 0L, List.of());
      expectThrows(BusinessRejectionException.class,
          () -> runEnsureSnapshot(badDb, unbalancedSnap),
          "ensureOrVerifyRecorded must reject unbalanced journal pairs");
    }
  }

  private static TradeLedgerReceipt runRecordCommittedTrade(
      Database db, TradeSession session, SettlementResult settled) throws Exception {
    try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        TradeLedgerCommitSnapshot snapshot =
            L067_LiveTradeLedgerBridgeGuard.captureFromSettledTransaction(conn, session, settled);
        TradeLedgerReceipt receipt = L067_LiveTradeLedgerBridgeGuard.recordCommittedTrade(conn, snapshot);
        tx.execute("COMMIT");
        return receipt;
      } catch (Exception | Error failure) {
        tx.execute("ROLLBACK");
        throw failure;
      }
    }
  }

  private static TradeLedgerReceipt runEnsureOrVerify(
      Database db, TradeSession session, SettlementResult settled) throws Exception {
    try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        TradeLedgerCommitSnapshot snapshot =
            L067_LiveTradeLedgerBridgeGuard.captureFromSettledTransaction(conn, session, settled);
        TradeLedgerReceipt receipt = L067_LiveTradeLedgerBridgeGuard.ensureOrVerifyRecorded(conn, snapshot);
        tx.execute("COMMIT");
        return receipt;
      } catch (Exception | Error failure) {
        tx.execute("ROLLBACK");
        throw failure;
      }
    }
  }

  private static TradeLedgerReceipt runEnsureSnapshot(
      Database db, TradeLedgerCommitSnapshot snapshot) throws Exception {
    try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        TradeLedgerReceipt receipt = L067_LiveTradeLedgerBridgeGuard.ensureOrVerifyRecorded(conn, snapshot);
        tx.execute("COMMIT");
        return receipt;
      } catch (Exception | Error failure) {
        tx.execute("ROLLBACK");
        throw failure;
      }
    }
  }

  private static void assertBalancedAndEscrowZero(Database db, long txId, String escrowKey) throws Exception {
    long unbalanced = scalar(db,
        "SELECT COUNT(*) FROM ("
            + "SELECT pair_no FROM economy_double_entry_journal WHERE tx_id=? GROUP BY pair_no "
            + "HAVING COUNT(*)<>2 OR SUM(delta_amount)<>0 OR SUM(side)<>0"
            + ")",
        txId);
    check(unbalanced == 0L, "tx " + txId + " journal pairs strictly balanced");
    for (String asset : new String[] {"GOLD", "DIA"}) {
      long net = scalar(db,
          "SELECT COALESCE(SUM(CASE "
              + "WHEN side=1 AND sink_account=? THEN delta_amount "
              + "WHEN side=-1 AND source_account=? THEN delta_amount "
              + "ELSE 0 END), 0) FROM economy_double_entry_journal WHERE tx_id=? AND asset_type=?",
          escrowKey, escrowKey, txId, asset);
      check(net == 0L, "tx " + txId + " escrow " + asset + " net == 0");
    }
  }

  private static long feeBalance(Database db) throws Exception {
    return scalar(db,
        "SELECT balance FROM economy_system_account WHERE account='system:trade_fee' AND asset='DIA'");
  }

  private static void initFixture(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character ("
        + "id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 60, delete_at TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
    exec(db, "INSERT INTO inventory_tab_map VALUES (0, 'EQUIPMENT_TAB')");
    exec(db, "CREATE TABLE character_inventory ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, "
        + "slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, "
        + "item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, "
        + "equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, "
        + "option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE ItemInfo ("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, "
        + "MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'RARE', "
        + "MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, "
        + "EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES "
        + "(1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES "
        + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
        + "(11,'Equip_Shield_01','NONE','EQUIPMENT_TAB','010102',60,'RARE',1)");
    exec(db, "INSERT INTO character_inventory("
        + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
        + "grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
        + "(1,1,0,1001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,NULL),"
        + "(2,1,0,2001,0,'Equip_Shield_01',11,'RARE',100.0,1,0,0,0,NULL)");
    TradeTransactionService.installSchema(db);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql, Object... params) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void check(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError("FAIL: " + reason);
    }
    checks++;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static <T extends Throwable> T expectThrows(
      Class<T> expectedType, ThrowingRunnable action, String reason) {
    try {
      action.run();
    } catch (Throwable caught) {
      if (expectedType.isInstance(caught)) {
        checks++;
        return expectedType.cast(caught);
      }
      throw new AssertionError(reason + " (unexpected " + caught + ")", caught);
    }
    throw new AssertionError("Expected " + expectedType.getSimpleName() + ": " + reason);
  }
}
