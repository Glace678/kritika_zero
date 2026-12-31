/* 【模块职责】固化 C08 线上面对面交易复式账本实弹用例、幂等防重与篡改模糊测试。
 * 【上游入口与下游输出】在独立临时 SQLite 库中运行 TradeTransactionService 与 L067_LiveTradeLedgerBridgeGuard，断言账本落库、借贷平衡、税费入账与异常回滚。
 * 【线程模型与不变量】单进程隔离临时库，不触碰真实存档；每笔已成交交易在 economy_ledger_tx 必落 1 条记录且托管期末余额恒为 0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增交易资产或税费规则时同步补充正向用例与篡改反例并复跑本测试。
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
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels.SettlementResult;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L067_LiveTradeLedgerBridgeGuard;
import org.jfzr.redteam.guards.L067_LiveTradeLedgerBridgeGuard.TradeLedgerCommitSnapshot;
import org.jfzr.redteam.guards.L067_LiveTradeLedgerBridgeGuard.TradeLedgerReceipt;
import org.jfzr.redteam.guards.L067_LiveTradeLedgerBridgeGuard.TransferredItem;

public final class TradeEscrowTamperFuzzTest_PR1139 {
  private static int checks;

  private TradeEscrowTamperFuzzTest_PR1139() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-c08-fuzz-");
    try (Database db = new Database(dir.resolve("l067_c08.db").toString(), SoloBalance.VANILLA)) {
      initFixture(db);
      verifyC08LiveTradeDoubleEntryAndIdempotency(db);
      verifyBilateralMultiAssetAndFeeConservation(db);
      verifyItemOnlyAndZeroFeeBoundaryTrades(db);
      verifyTamperNegativeControlsRollback(db);
      verifySeededFuzzInvariants(db);
      verifyGlobalAudit(db);
    }
    System.out.println("PASS TradeEscrowTamperFuzzTest (L067/C08) checks=" + checks);
  }

  private static void verifyC08LiveTradeDoubleEntryAndIdempotency(Database db) throws Exception {
    var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    TradeSession session = svc.beginOpenTrade(1L, 2L, "Bob");
    String tradeId = session.tradeId();
    svc.putCurrencyOffer(1L, tradeId, 1000L, 200L);
    svc.putItem(1L, tradeId, 0, 0, 1, 1001L);
    svc.putItem(2L, tradeId, 0, 0, 1, 2001L);
    TradeSession confirmed = svc.firstConfirm(1L, tradeId, svc.getSession(tradeId).version());
    SettlementResult settled = svc.secondConfirmAndSettle(2L, tradeId, confirmed.version());
    check("COMMITTED".equals(settled.status()), "C08 live trade committed");
    check(settled.diaFee() == 10L, "C08 5% dia tax on 200 dia equals 10");
    check(settled.initiatorGoldAfter() == 4000L && settled.partnerGoldAfter() == 6000L,
        "C08 gold balances settled");
    check(settled.initiatorDiaAfter() == 800L && settled.partnerDiaAfter() == 1190L,
        "C08 dia balances settled after 10 dia tax");

    TradeSession committedSession = svc.getSession(tradeId);
    TradeLedgerReceipt receipt = recordInImmediateTx(db, committedSession, settled);
    String key = "trade:" + tradeId;
    long ledgerTxRows = scalar(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?", key);
    long doubleEntryRows = scalar(
        db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE tx_id=?", receipt.txId());
    long feeBalance = scalar(
        db, "SELECT balance FROM economy_system_account WHERE account='system:trade_fee' AND asset='DIA'");
    check(ledgerTxRows == 1L, "C08 ledgerTxRows == 1");
    check(doubleEntryRows == 14L && doubleEntryRows > 0L,
        "C08 doubleEntryRows > 0 (expected 14, got " + doubleEntryRows + ")");
    check(receipt.escrowGoldBalance() == 0L && receipt.escrowDiaBalance() == 0L,
        "C08 escrow account zeroed out");
    check(feeBalance == 10L, "C08 system:trade_fee credited with 10 DIA");
    assertTransactionBalanced(db, receipt.txId(), key);

    // Replay same tradeId must be 100% rejected by idempotency key.
    expectThrows(BusinessRejectionException.class,
        () -> recordInImmediateTx(db, committedSession, settled),
        "C08 duplicate tradeId must be rejected by idempotency key");
    check(scalar(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?", key) == 1L,
        "C08 duplicate replay did not add ledger_tx row");
    check(scalar(db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE tx_id=?", receipt.txId()) == 14L,
        "C08 duplicate replay did not add journal rows");
    check(scalar(db, "SELECT balance FROM economy_system_account WHERE account='system:trade_fee' AND asset='DIA'") == 10L,
        "C08 duplicate replay did not double-credit system:trade_fee");
  }

  private static void verifyBilateralMultiAssetAndFeeConservation(Database db) throws Exception {
    var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    String tradeId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
    svc.putCurrencyOffer(1L, tradeId, 300L, 200L);
    svc.putCurrencyOffer(2L, tradeId, 125L, 40L);
    TradeSession confirmed = svc.firstConfirm(1L, tradeId, svc.getSession(tradeId).version());
    SettlementResult settled = svc.secondConfirmAndSettle(2L, tradeId, confirmed.version());
    check(settled.diaFee() == 12L, "bilateral 5% dia tax = 10 + 2 = 12");

    TradeLedgerReceipt receipt = recordInImmediateTx(db, svc.getSession(tradeId), settled);
    String key = "trade:" + tradeId;
    check(scalar(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?", key) == 1L,
        "bilateral ledgerTxRows == 1");
    check(receipt.doubleEntryRows() == 18 && receipt.doubleEntryRows() > 0,
        "bilateral doubleEntryRows == 18");
    check(scalar(db, "SELECT balance FROM economy_system_account WHERE account='system:trade_fee' AND asset='DIA'") == 22L,
        "cumulative system:trade_fee == 22");
    assertTransactionBalanced(db, receipt.txId(), key);
  }

  private static void verifyItemOnlyAndZeroFeeBoundaryTrades(Database db) throws Exception {
    var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    // Item-only swap (0 gold, 0 dia, 1 item).
    String itemTradeId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
    svc.putItem(2L, itemTradeId, 0, 0, 1, 1001L);
    TradeSession confirmedItem = svc.firstConfirm(1L, itemTradeId, svc.getSession(itemTradeId).version());
    SettlementResult settledItem = svc.secondConfirmAndSettle(2L, itemTradeId, confirmedItem.version());
    TradeLedgerReceipt itemReceipt = recordInImmediateTx(db, svc.getSession(itemTradeId), settledItem);
    check(itemReceipt.doubleEntryRows() == 2 && itemReceipt.itemsRecorded() == 1,
        "item-only trade writes 2 journal rows");
    assertTransactionBalanced(db, itemReceipt.txId(), "trade:" + itemTradeId);

    // Small-dia zero-fee trade (15 DIA -> 15 / 20 = 0 fee).
    String smallDiaId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
    svc.putCurrencyOffer(1L, smallDiaId, 0L, 15L);
    TradeSession confirmedDia = svc.firstConfirm(2L, smallDiaId, svc.getSession(smallDiaId).version());
    SettlementResult settledDia = svc.secondConfirmAndSettle(1L, smallDiaId, confirmedDia.version());
    check(settledDia.diaFee() == 0L, "15 DIA produces 0 fee");
    TradeLedgerReceipt diaReceipt = recordInImmediateTx(db, svc.getSession(smallDiaId), settledDia);
    check(diaReceipt.doubleEntryRows() == 4, "zero-fee dia trade writes 4 journal rows");
    assertTransactionBalanced(db, diaReceipt.txId(), "trade:" + smallDiaId);
  }

  private static void verifyTamperNegativeControlsRollback(Database db) throws Exception {
    long aliceGold = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long bobGold = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long aliceDia = scalar(db, "SELECT dia FROM game_character WHERE id=1");
    long bobDia = scalar(db, "SELECT dia FROM game_character WHERE id=2");
    long txBefore = scalar(db, "SELECT COUNT(*) FROM economy_ledger_tx");
    long journalBefore = scalar(db, "SELECT COUNT(*) FROM economy_double_entry_journal");

    // 1. Unbalanced gold after-balance (+1 coin created out of thin air).
    var unbalancedGold = new TradeLedgerCommitSnapshot(
        "tamper-unbalanced-gold", 1L, 2L,
        aliceGold, bobGold, aliceDia, bobDia,
        100L, 0L, 0L, 0L,
        aliceGold - 100L, bobGold + 101L, aliceDia, bobDia,
        0L, List.of());
    expectThrows(BusinessRejectionException.class,
        () -> recordSnapshotInImmediateTx(db, unbalancedGold),
        "tampered unbalanced gold rejected");

    // 2. Tampered dia fee (claims 0 fee on 200 DIA).
    var tamperedFee = new TradeLedgerCommitSnapshot(
        "tamper-wrong-fee", 1L, 2L,
        aliceGold, bobGold, aliceDia, bobDia,
        0L, 0L, 200L, 0L,
        aliceGold, bobGold, aliceDia - 200L, bobDia + 200L,
        0L, List.of());
    expectThrows(BusinessRejectionException.class,
        () -> recordSnapshotInImmediateTx(db, tamperedFee),
        "tampered dia fee rejected");

    // 3. DB wallet mismatch (snapshot is internally consistent but DB wasn't updated).
    var walletDiverged = new TradeLedgerCommitSnapshot(
        "tamper-wallet-diverged", 1L, 2L,
        aliceGold, bobGold, aliceDia, bobDia,
        50L, 0L, 0L, 0L,
        aliceGold - 50L, bobGold + 50L, aliceDia, bobDia,
        0L, List.of());
    expectThrows(BusinessRejectionException.class,
        () -> recordSnapshotInImmediateTx(db, walletDiverged),
        "diverged wallet rejected");

    // 4. Empty trade rejected before touching economy_ledger_tx.
    var emptyTrade = new TradeLedgerCommitSnapshot(
        "tamper-empty", 1L, 2L,
        aliceGold, bobGold, aliceDia, bobDia,
        0L, 0L, 0L, 0L,
        aliceGold, bobGold, aliceDia, bobDia,
        0L, List.of());
    expectThrows(BusinessRejectionException.class,
        () -> recordSnapshotInImmediateTx(db, emptyTrade),
        "empty trade rejected");

    // 5. Forged item UID not present in receiver's inventory.
    var forgedItem = new TradeLedgerCommitSnapshot(
        "tamper-forged-uid", 1L, 2L,
        aliceGold, bobGold, aliceDia, bobDia,
        0L, 0L, 0L, 0L,
        aliceGold, bobGold, aliceDia, bobDia,
        0L, List.of(new TransferredItem(1L, 2L, 999999L, "Equip_Blade_01", 1)));
    expectThrows(BusinessRejectionException.class,
        () -> recordSnapshotInImmediateTx(db, forgedItem),
        "forged item UID rejected");

    check(scalar(db, "SELECT COUNT(*) FROM economy_ledger_tx") == txBefore,
        "all tampered attempts rolled back economy_ledger_tx");
    check(scalar(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == journalBefore,
        "all tampered attempts rolled back economy_double_entry_journal");
  }

  private static void verifySeededFuzzInvariants(Database db) throws Exception {
    var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    var rng = new Random(0x067C08L);
    for (int round = 0; round < 50; round++) {
      long g1 = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      long g2 = scalar(db, "SELECT gold FROM game_character WHERE id=2");
      long d1 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
      long d2 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
      long offerG1 = g1 > 0 ? rng.nextInt((int) Math.min(g1, 200L) + 1) : 0L;
      long offerG2 = g2 > 0 ? rng.nextInt((int) Math.min(g2, 200L) + 1) : 0L;
      long offerD1 = d1 > 0 ? rng.nextInt((int) Math.min(d1, 80L) + 1) : 0L;
      long offerD2 = d2 > 0 ? rng.nextInt((int) Math.min(d2, 80L) + 1) : 0L;
      if (offerG1 == 0L && offerG2 == 0L && offerD1 == 0L && offerD2 == 0L) {
        offerG1 = 1L;
      }
      long feeBefore = scalar(
          db, "SELECT balance FROM economy_system_account WHERE account='system:trade_fee' AND asset='DIA'");
      String tradeId = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
      if (offerG1 > 0L || offerD1 > 0L) {
        svc.putCurrencyOffer(1L, tradeId, offerG1, offerD1);
      }
      if (offerG2 > 0L || offerD2 > 0L) {
        svc.putCurrencyOffer(2L, tradeId, offerG2, offerD2);
      }
      TradeSession confirmed = svc.firstConfirm(1L, tradeId, svc.getSession(tradeId).version());
      SettlementResult settled = svc.secondConfirmAndSettle(2L, tradeId, confirmed.version());
      TradeLedgerReceipt receipt = recordInImmediateTx(db, svc.getSession(tradeId), settled);
      long feeAfter = scalar(
          db, "SELECT balance FROM economy_system_account WHERE account='system:trade_fee' AND asset='DIA'");
      check(feeAfter - feeBefore == settled.diaFee(), "fuzz round " + round + " fee delta exact");
      check(receipt.doubleEntryRows() > 0, "fuzz round " + round + " journal rows > 0");
      assertTransactionBalanced(db, receipt.txId(), "trade:" + tradeId);
    }
  }

  private static void verifyGlobalAudit(Database db) throws Exception {
    long unbalanced = scalar(db,
        "SELECT COUNT(*) FROM ("
            + "SELECT tx_id, pair_no FROM economy_double_entry_journal GROUP BY tx_id, pair_no "
            + "HAVING COUNT(*)<>2 OR SUM(delta_amount)<>0 OR SUM(side)<>0 "
            + "OR COUNT(DISTINCT asset_type)<>1 OR COUNT(DISTINCT item_uid)<>1 "
            + "OR COUNT(DISTINCT source_account)<>1 OR COUNT(DISTINCT sink_account)<>1"
            + ")");
    check(unbalanced == 0L, "global double-entry journal strictly balanced");
    long emptyTx = scalar(db,
        "SELECT COUNT(*) FROM economy_ledger_tx t "
            + "WHERE NOT EXISTS(SELECT 1 FROM economy_double_entry_journal j WHERE j.tx_id=t.tx_id)");
    check(emptyTx == 0L, "no empty ledger transactions");
    long fkViolations = scalar(db, "SELECT COUNT(*) FROM pragma_foreign_key_check");
    check(fkViolations == 0L, "SQLite foreign key integrity clean");
  }

  private static TradeLedgerReceipt recordInImmediateTx(
      Database db, TradeSession session, SettlementResult settled) throws Exception {
    try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        TradeLedgerCommitSnapshot snapshot =
            L067_LiveTradeLedgerBridgeGuard.captureFromSettledTransaction(conn, session, settled);
        TradeLedgerReceipt receipt =
            L067_LiveTradeLedgerBridgeGuard.recordCommittedTrade(conn, snapshot);
        tx.execute("COMMIT");
        return receipt;
      } catch (Exception | Error failure) {
        tx.execute("ROLLBACK");
        throw failure;
      }
    }
  }

  private static void recordSnapshotInImmediateTx(
      Database db, TradeLedgerCommitSnapshot snapshot) throws Exception {
    try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        L067_LiveTradeLedgerBridgeGuard.recordCommittedTrade(conn, snapshot);
        tx.execute("COMMIT");
      } catch (Exception | Error failure) {
        tx.execute("ROLLBACK");
        throw failure;
      }
    }
  }

  private static void assertTransactionBalanced(Database db, long txId, String escrowKey)
      throws Exception {
    long unbalanced = scalar(db,
        "SELECT COUNT(*) FROM ("
            + "SELECT pair_no FROM economy_double_entry_journal WHERE tx_id=? GROUP BY pair_no "
            + "HAVING COUNT(*)<>2 OR SUM(delta_amount)<>0 OR SUM(side)<>0"
            + ")",
        txId);
    check(unbalanced == 0L, "tx " + txId + " debit/credit pairs strictly balanced");
    for (String asset : new String[] {"GOLD", "DIA"}) {
      long escrowNet = scalar(db,
          "SELECT COALESCE(SUM(CASE "
              + "WHEN side=1 AND sink_account=? THEN delta_amount "
              + "WHEN side=-1 AND source_account=? THEN delta_amount "
              + "ELSE 0 END), 0) FROM economy_double_entry_journal WHERE tx_id=? AND asset_type=?",
          escrowKey, escrowKey, txId, asset);
      check(escrowNet == 0L, "tx " + txId + " escrow " + asset + " net balance == 0");
    }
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

  private static <T extends Throwable> void expectThrows(
      Class<T> expectedType, ThrowingRunnable action, String reason) {
    try {
      action.run();
    } catch (Throwable caught) {
      if (expectedType.isInstance(caught)) {
        checks++;
        return;
      }
      throw new AssertionError(reason + " (unexpected " + caught + ")", caught);
    }
    throw new AssertionError("Expected " + expectedType.getSimpleName() + ": " + reason);
  }
}
