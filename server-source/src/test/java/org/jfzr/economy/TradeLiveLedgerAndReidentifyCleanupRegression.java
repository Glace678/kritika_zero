// 【模块职责】定向验证联机面对面交易结算双录账本守恒、异常原子回滚与入托管重鉴定草稿清理。
// 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 TradeTransactionService、MailService 与 TradeModels，核对双录账本及草稿表。
// 【线程模型与不变量】显式开启 UnifiedGameLedgerRepository 与外键约束；验证借贷守恒、托管归零、5% 钻石税与整堆叠离包清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类，确保全部断言通过。

package org.jfzr.economy;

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
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

public final class TradeLiveLedgerAndReidentifyCleanupRegression {
  private static int checks;

  private TradeLiveLedgerAndReidentifyCleanupRegression() {}

  public static void main(String[] args) throws Exception {
    String previousFallback = System.getProperty("jfzr.ledger.legacyFallback");
    System.clearProperty("jfzr.ledger.legacyFallback");
    try {
      check(UnifiedGameLedgerRepository.enabled(), "ledger must be enabled");
      verifyBilateralGoldDiaItemsSettlement();
      verifyOneSidedAndZeroFeeBoundaries();
      verifyPendingReidentifyCleanupAndPartialStackPreservation();
      verifyAtomicRollbackOnLedgerFailure();
      System.out.println("PASS TradeLiveLedgerAndReidentifyCleanupRegression checks=" + checks);
    } finally {
      if (previousFallback != null) {
        System.setProperty("jfzr.ledger.legacyFallback", previousFallback);
      }
    }
  }

  private static void verifyBilateralGoldDiaItemsSettlement() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-live-trade-bilateral-");
    try (Database db = new Database(dir.resolve("bilateral.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true);
      seedCharacter(db, 1L, "Alice", 50_000L, 2_000L);
      seedCharacter(db, 2L, "Bob", 30_000L, 1_500L);
      insertItem(db, 1L, 0, 0, 10_001L, "Wp_Sword_01", 101L, 1);
      insertItem(db, 2L, 0, 0, 20_002L, "Ar_Mail_01", 102L, 1);

      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putCurrencyOffer(1L, session.tradeId(), 10_000L, 1_000L);
      trade.putItem(1L, session.tradeId(), 0, 0, 1, 10_001L);
      trade.putCurrencyOffer(2L, session.tradeId(), 5_000L, 400L);
      trade.putItem(2L, session.tradeId(), 0, 0, 1, 20_002L);
      var settled = confirmAndSettle(trade, session.tradeId(), 1L, 2L);

      check(settled.initiatorGoldAfter() == 45_000L, "alice final gold");
      check(settled.partnerGoldAfter() == 35_000L, "bob final gold");
      check(settled.initiatorDiaAfter() == 1_380L, "alice final dia");
      check(settled.partnerDiaAfter() == 2_050L, "bob final dia");
      check(settled.diaFee() == 70L, "5% dia fee total");
      check(50_000L + 30_000L == settled.initiatorGoldAfter() + settled.partnerGoldAfter(),
          "gold conservation");
      check(2_000L + 1_500L == settled.initiatorDiaAfter() + settled.partnerDiaAfter() + 70L,
          "dia tax conservation");
      assertBilateralLedger(db, session.tradeId());
    }
  }

  private static void assertBilateralLedger(Database db, String tradeId) throws Exception {
    String key = "trade:" + tradeId;
    long txId = scalar(db,
        "SELECT tx_id FROM economy_ledger_tx WHERE reason_opcode=? AND request_key=?",
        0x5005, key);
    check(txId > 0L, "unique 0x5005 ledger tx");
    check(scalar(db, "SELECT count(*) FROM economy_ledger_tx WHERE request_key=?", key) == 1L,
        "single tx row");
    check(escrowNet(db, txId, key, "GOLD") == 0L, "gold escrow nets to zero");
    check(escrowNet(db, txId, key, "DIA") == 0L, "dia escrow nets to zero");
    check(scalar(db,
        "SELECT balance FROM economy_system_account WHERE account='system:trade_fee' AND asset='DIA'")
        == 70L, "system:trade_fee matches 70 DIA");
    check(scalar(db,
        "SELECT balance_after FROM economy_double_entry_journal "
            + "WHERE tx_id=? AND source_account='character:1' AND sink_account=? "
            + "AND asset_type='GOLD' AND side=-1", txId, key) == 40_000L,
        "alice gold balance_after after hold");
    check(scalar(db,
        "SELECT balance_after FROM economy_double_entry_journal "
            + "WHERE tx_id=? AND source_account=? AND sink_account='character:1' "
            + "AND asset_type='GOLD' AND side=1", txId, key) == 45_000L,
        "alice gold balance_after after credit");
    check(scalar(db,
        "SELECT balance_after FROM economy_double_entry_journal "
            + "WHERE tx_id=? AND source_account='character:1' AND sink_account=? "
            + "AND asset_type='DIA' AND side=-1", txId, key) == 1_000L,
        "alice dia balance_after after hold");
    check(scalar(db,
        "SELECT balance_after FROM economy_double_entry_journal "
            + "WHERE tx_id=? AND source_account=? AND sink_account='character:1' "
            + "AND asset_type='DIA' AND side=1", txId, key) == 1_380L,
        "alice dia balance_after after credit");
    check(scalar(db,
        "SELECT balance_after FROM economy_double_entry_journal "
            + "WHERE tx_id=? AND source_account=? AND sink_account='character:2' "
            + "AND asset_type='DIA' AND side=1", txId, key) == 2_050L,
        "bob dia balance_after after credit");
    assertItemJournalPair(db, txId, "character:1", "character:2", "ITEM:Wp_Sword_01", 10_001L, 1L);
    assertItemJournalPair(db, txId, "character:2", "character:1", "ITEM:Ar_Mail_01", 20_002L, 1L);
  }

  private static void verifyOneSidedAndZeroFeeBoundaries() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-live-trade-onesided-");
    try (Database db = new Database(dir.resolve("onesided.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true);
      seedCharacter(db, 1L, "Alice", 20_000L, 500L);
      seedCharacter(db, 2L, "Bob", 10_000L, 500L);
      insertItem(db, 1L, 0, 0, 30_001L, "Wp_Sword_01", 101L, 1);

      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var itemOnly = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, itemOnly.tradeId(), 0, 0, 1, 30_001L);
      confirmAndSettle(trade, itemOnly.tradeId(), 1L, 2L);
      long tx1 = scalar(db, "SELECT tx_id FROM economy_ledger_tx WHERE request_key=?",
          "trade:" + itemOnly.tradeId());
      check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE tx_id=?", tx1) == 2L,
          "item-only trade writes exactly 1 item pair");
      assertItemJournalPair(db, tx1, "character:1", "character:2", "ITEM:Wp_Sword_01", 30_001L, 1L);

      var goldOnly = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putCurrencyOffer(1L, goldOnly.tradeId(), 1_200L, 0L);
      confirmAndSettle(trade, goldOnly.tradeId(), 1L, 2L);
      long tx2 = scalar(db, "SELECT tx_id FROM economy_ledger_tx WHERE request_key=?",
          "trade:" + goldOnly.tradeId());
      check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE tx_id=?", tx2) == 4L,
          "gold-only trade writes 2 pairs");
      check(escrowNet(db, tx2, "trade:" + goldOnly.tradeId(), "GOLD") == 0L,
          "gold-only escrow zero");

      var tinyDia = trade.beginOpenTrade(2L, 1L, "Alice");
      trade.putCurrencyOffer(2L, tinyDia.tradeId(), 0L, 19L);
      var tinyResult = confirmAndSettle(trade, tinyDia.tradeId(), 2L, 1L);
      check(tinyResult.diaFee() == 0L, "sub-20 dia incurs 0 fee");
      long tx3 = scalar(db, "SELECT tx_id FROM economy_ledger_tx WHERE request_key=?",
          "trade:" + tinyDia.tradeId());
      check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE tx_id=?", tx3) == 4L,
          "zero-fee dia-only writes 2 pairs without fee entry");
      check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE delta_amount=0") == 0L,
          "no zero-amount journal entries");
    }
  }

  private static void verifyPendingReidentifyCleanupAndPartialStackPreservation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-live-trade-reid-");
    try (Database db = new Database(dir.resolve("reid.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true);
      seedCharacter(db, 1L, "Alice", 50_000L, 1_000L);
      seedCharacter(db, 2L, "Bob", 50_000L, 1_000L);

      long settleRow = insertItem(db, 1L, 0, 0, 40_001L, "Wp_Sword_01", 101L, 1);
      long cancelRow = insertItem(db, 1L, 0, 1, 40_002L, "Ar_Mail_01", 102L, 1);
      long mailRow = insertItem(db, 1L, 0, 2, 40_003L, "Wp_Sword_01", 101L, 1);
      long stackRow = insertItem(db, 1L, 1, 0, 40_004L, "Mat_Ore_01", 103L, 5);
      insertPendingReidentify(db, 1L, settleRow);
      insertPendingReidentify(db, 1L, cancelRow);
      insertPendingReidentify(db, 1L, mailRow);
      insertPendingReidentify(db, 1L, stackRow);

      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var s1 = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, s1.tradeId(), 0, 0, 1, 40_001L);
      check(pendingCount(db, 1L, settleRow) == 0L, "trade escrow clears pending draft immediately");
      confirmAndSettle(trade, s1.tradeId(), 1L, 2L);
      check(pendingCount(db, 1L, settleRow) == 0L, "settled item leaves zero pending draft");

      var s2 = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, s2.tradeId(), 0, 1, 1, 40_002L);
      check(pendingCount(db, 1L, cancelRow) == 0L, "cancel-path escrow clears pending draft");
      trade.cancelTrade(1L, s2.tradeId());
      check(pendingCount(db, 1L, cancelRow) == 0L, "canceled item keeps zero orphan draft");

      var mail = new MailService(db);
      mail.sendMail(1L, "Bob", "Gear", "Escrow test", 0L, 0L, 0L,
          List.of(new MailService.AttachmentSpec(0, 2, 1)));
      check(pendingCount(db, 1L, mailRow) == 0L, "mail escrow clears pending draft");

      var s3 = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, s3.tradeId(), 1, 0, 2, 40_004L);
      check(pendingCount(db, 1L, stackRow) == 1L, "partial stack split preserves pending draft");
      trade.cancelTrade(1L, s3.tradeId());
    }
    verifyEscrowWithoutPendingTable();
  }

  private static void verifyEscrowWithoutPendingTable() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-live-trade-nopending-");
    try (Database db = new Database(dir.resolve("nopending.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, false);
      seedCharacter(db, 1L, "Alice", 10_000L, 100L);
      seedCharacter(db, 2L, "Bob", 10_000L, 100L);
      insertItem(db, 1L, 0, 0, 50_001L, "Wp_Sword_01", 101L, 1);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, session.tradeId(), 0, 0, 1, 50_001L);
      confirmAndSettle(trade, session.tradeId(), 1L, 2L);
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2") == 1L,
          "escrow works when pending_reidentify_options table is absent");
    }
  }

  private static void verifyAtomicRollbackOnLedgerFailure() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-live-trade-rollback-");
    try (Database db = new Database(dir.resolve("rollback.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true);
      seedCharacter(db, 1L, "Alice", 20_000L, 1_000L);
      seedCharacter(db, 2L, "Bob", 15_000L, 800L);
      insertItem(db, 1L, 0, 0, 60_001L, "Wp_Sword_01", 101L, 1);

      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putCurrencyOffer(1L, session.tradeId(), 5_000L, 200L);
      trade.putItem(1L, session.tradeId(), 0, 0, 1, 60_001L);
      var afterFirst = trade.firstConfirm(1L, session.tradeId(),
          trade.getSession(session.tradeId()).version());

      // Pre-occupy request_key in economy_ledger_tx so ledger write fails inside commit transaction.
      TradeModels.runImmediate(db, conn -> {
        new UnifiedGameLedgerRepository(conn, 0x5005, "trade:" + session.tradeId());
        return null;
      });
      boolean failed = false;
      try {
        trade.secondConfirmAndSettle(2L, session.tradeId(), afterFirst.version());
      } catch (Exception expected) {
        failed = true;
      }
      check(failed, "duplicate request_key forces settlement failure");
      check("FIRST_CONFIRMED".equals(trade.getSession(session.tradeId()).status()),
          "trade_sessions status rolled back");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 15_000L,
          "alice gold rolled back to post-hold");
      check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == 800L,
          "alice dia rolled back to post-hold");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 15_000L,
          "bob gold untouched on rollback");
      check(scalar(db, "SELECT dia FROM game_character WHERE id=2") == 800L,
          "bob dia untouched on rollback");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2") == 0L,
          "bob received no item on rollback");
      check(scalar(db,
          "SELECT count(*) FROM trade_escrow_items WHERE trade_id=? AND state='HELD'",
          session.tradeId()) == 1L, "escrow item stayed HELD");
      check(scalar(db,
          "SELECT count(*) FROM trade_escrow_currency WHERE trade_id=? AND state='HELD'",
          session.tradeId()) == 2L, "escrow currency stayed HELD");
      check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal") == 0L,
          "no partial journal rows written on rollback");
    }
  }

  private static TradeModels.SettlementResult confirmAndSettle(
      TradeTransactionService trade, String tradeId, long firstActor, long secondActor)
      throws Exception {
    int v1 = trade.getSession(tradeId).version();
    var afterFirst = trade.firstConfirm(firstActor, tradeId, v1);
    return trade.secondConfirmAndSettle(secondActor, tradeId, afterFirst.version());
  }

  private static void assertItemJournalPair(
      Database db, long txId, String from, String to, String asset, long uid, long units)
      throws Exception {
    long debit = scalar(db,
        "SELECT count(*) FROM economy_double_entry_journal "
            + "WHERE tx_id=? AND source_account=? AND sink_account=? "
            + "AND asset_type=? AND item_uid=? AND delta_amount=? AND side=-1",
        txId, from, to, asset, uid, -units);
    long credit = scalar(db,
        "SELECT count(*) FROM economy_double_entry_journal "
            + "WHERE tx_id=? AND source_account=? AND sink_account=? "
            + "AND asset_type=? AND item_uid=? AND delta_amount=? AND side=1",
        txId, from, to, asset, uid, units);
    check(debit == 1L && credit == 1L, "item journal pair for " + asset + " uid=" + uid);
  }

  private static long escrowNet(Database db, long txId, String escrow, String asset)
      throws Exception {
    return scalar(db,
        "SELECT COALESCE(SUM(CASE "
            + "WHEN source_account=? AND side=-1 THEN delta_amount "
            + "WHEN sink_account=? AND side=1 THEN delta_amount ELSE 0 END), 0) "
            + "FROM economy_double_entry_journal WHERE tx_id=? AND asset_type=?",
        escrow, escrow, txId, asset);
  }

  private static long pendingCount(Database db, long charId, long instanceId) throws Exception {
    return scalar(db,
        "SELECT count(*) FROM pending_reidentify_options WHERE character_id=? AND instance_id=?",
        charId, instanceId);
  }

  private static void insertPendingReidentify(Database db, long charId, long instanceId)
      throws Exception {
    exec(db,
        "INSERT INTO pending_reidentify_options("
            + "character_id,instance_id,candidate_options_json,baseline_options_json,"
            + "locked_indices_json,protector_item_id,evaluation_item_id,catalyst_item_id,"
            + "created_at_ms) VALUES(" + charId + "," + instanceId
            + ",'{\"Atk\":10.0}','{\"Atk\":5.0}','[]','','','',1700000000000)");
  }

  private static void initSchema(Database db, boolean createPendingTable) throws Exception {
    exec(db, """
        CREATE TABLE game_character(
          id INTEGER PRIMARY KEY, name TEXT NOT NULL, gold INTEGER NOT NULL DEFAULT 0,
          dia INTEGER NOT NULL DEFAULT 0, delete_at INTEGER)
        """);
    exec(db, """
        CREATE TABLE ItemInfo(
          row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, BindType TEXT NOT NULL,
          InventoryTab TEXT NOT NULL, MaxStackCount INTEGER NOT NULL DEFAULT 1)
        """);
    exec(db, """
        CREATE TABLE character_inventory(
          id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,
          tab INTEGER NOT NULL, slot_index INTEGER NOT NULL, slot_key TEXT NOT NULL,
          item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL,
          item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,
          stack_count INTEGER NOT NULL DEFAULT 1, durability REAL NOT NULL DEFAULT 100.0,
          grade TEXT NOT NULL DEFAULT 'RARE', enhance_level INTEGER NOT NULL DEFAULT 0,
          option_choice TEXT, equipped INTEGER NOT NULL DEFAULT 0,
          is_bound INTEGER NOT NULL DEFAULT 0, expire_time TEXT)
        """);
    exec(db, """
        CREATE TABLE track2_mail(
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,
          sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),
          item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),
          is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,
          deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))
        """);
    exec(db, "INSERT INTO ItemInfo VALUES(101,'Wp_Sword_01','NONE','EQUIPMENT_TAB',1)");
    exec(db, "INSERT INTO ItemInfo VALUES(102,'Ar_Mail_01','NONE','EQUIPMENT_TAB',1)");
    exec(db, "INSERT INTO ItemInfo VALUES(103,'Mat_Ore_01','NONE','MATERIAL_TAB',99)");
    if (createPendingTable) {
      TradeModels.runImmediate(db, conn -> {
        EquipmentIdentificationValues.ensurePendingTable(conn);
        return null;
      });
    }
  }

  private static void seedCharacter(Database db, long id, String name, long gold, long dia)
      throws Exception {
    exec(db, "INSERT INTO game_character(id,name,gold,dia) VALUES("
        + id + ",'" + name + "'," + gold + "," + dia + ")");
  }

  private static long insertItem(
      Database db, long charId, int tab, int slot, long uid, String itemId, long itemRowId,
      int stack) throws Exception {
    int lo = (int) (uid & 0xFFFFFFFFL);
    int hi = (int) (uid >>> 32);
    exec(db, "INSERT INTO character_inventory("
        + "character_id,tab,slot_index,slot_key,item_id,item_row_id,item_serial,item_serial_hi,"
        + "stack_count,durability,grade,enhance_level,equipped,is_bound) VALUES("
        + charId + "," + tab + "," + slot + ",'" + tab + ":" + slot + "','" + itemId + "',"
        + itemRowId + "," + lo + "," + hi + "," + stack + ",100.0,'RARE',0,0,0)");
    return scalar(db, "SELECT max(id) FROM character_inventory WHERE character_id=?", charId);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new AssertionError("No result for: " + sql);
        }
        return rs.getLong(1);
      }
    }
  }

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
