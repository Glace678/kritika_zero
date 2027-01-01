// 【模块职责】定向回归验证交易退回堆叠合并对 character_inventory.is_bound=0 的隔离、新槽非绑定写入与满包退邮。
// 【上游入口与下游输出】独立运行或由 PhaseDEconomyRegression 调用，在隔离 SQLite 库上验证 TradeModels 与 TradeSettlement。
// 【线程模型与不变量】单线程隔离临时库测试；未绑定退回绝不并入 is_bound=1 槽位，缺 is_bound 列旧表须兼容。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整堆叠合并或绑定列逻辑后运行本类与 PhaseDEconomyRegression。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;

public final class TradeMergeBoundIsolationRegression {
  private static final int MAT_TAB = 3;
  private static final long MAT_ROW_ID = 20L;
  private static final String MAT_ID = "MAT_ORE";
  private static int checks;

  private TradeMergeBoundIsolationRegression() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS TradeMergeBoundIsolationRegression checks=" + checks);
  }

  public static void runAll() throws Exception {
    testTryMergeSkipsBoundOnlyStack();
    testTryMergeTargetsOnlyUnboundStack();
    testRefundAllocatesUnboundSlotWhenOnlyBoundExists("cancel");
    testRefundAllocatesUnboundSlotWhenOnlyBoundExists("expire");
    testRefundAllocatesUnboundSlotWhenOnlyBoundExists("recover");
    testFullBagWithOnlyBoundStackFallsBackToMail();
    testLegacySchemaWithoutIsBoundColumn();
  }

  private static void testTryMergeSkipsBoundOnlyStack() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-merge-bound-only-");
    try (Database db = new Database(dir.resolve("bound-only.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true);
      seedMaterial(db, 1L, 0, 1001L, 10, 1);
      EscrowedItemSpec spec = materialSpec(2001L, 1001L, 5, 0);
      int remaining = TradeModels.runImmediate(db, conn -> TradeModels.tryMergeRestoredStack(conn, 1L, spec));
      check(remaining == 5, "bound-only stack must not absorb unbound restored stack");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=0") == 10L,
          "bound stack count must remain 10");
      check(scalar(db, "SELECT is_bound FROM character_inventory WHERE character_id=1 AND slot_index=0") == 1L,
          "bound stack is_bound must remain 1");
    }
  }

  private static void testTryMergeTargetsOnlyUnboundStack() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-merge-mixed-");
    try (Database db = new Database(dir.resolve("mixed.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true);
      seedMaterial(db, 1L, 0, 1001L, 10, 1);
      seedMaterial(db, 1L, 1, 1002L, 4, 0);
      EscrowedItemSpec spec = materialSpec(2002L, 1001L, 5, 0);
      int remaining = TradeModels.runImmediate(db, conn -> TradeModels.tryMergeRestoredStack(conn, 1L, spec));
      check(remaining == 0, "unbound stack in slot 1 should absorb all 5 restored materials");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=0") == 10L,
          "bound stack in origin slot 0 must stay 10");
      check(scalar(db, "SELECT is_bound FROM character_inventory WHERE character_id=1 AND slot_index=0") == 1L,
          "bound stack in slot 0 must stay bound");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=1") == 9L,
          "unbound stack in slot 1 must increase from 4 to 9");
      check(scalar(db, "SELECT is_bound FROM character_inventory WHERE character_id=1 AND slot_index=1") == 0L,
          "unbound stack in slot 1 must stay unbound");
    }
  }

  private static void testRefundAllocatesUnboundSlotWhenOnlyBoundExists(String mode)
      throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-refund-bound-" + mode + "-");
    try (Database db = new Database(dir.resolve(mode + ".db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true);
      var trade = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
      seedMaterial(db, 1L, 0, 3001L, 5, 0);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, session.tradeId(), MAT_TAB, 0, 5, 3001L);

      seedMaterial(db, 1L, 0, 3002L, 10, 1);
      triggerRefund(db, trade, session.tradeId(), mode);
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=3") == 2L,
          mode + ": refund must allocate separate slot instead of merging into bound stack");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=0") == 10L,
          mode + ": bound stack in slot 0 must remain 10");
      check(scalar(db, "SELECT is_bound FROM character_inventory WHERE character_id=1 AND slot_index=0") == 1L,
          mode + ": bound stack in slot 0 must remain bound");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=1") == 5L,
          mode + ": refunded stack in slot 1 must be 5");
      check(scalar(db, "SELECT CASE WHEN is_bound IS NULL THEN -1 ELSE is_bound END "
          + "FROM character_inventory WHERE character_id=1 AND slot_index=1") == 0L,
          mode + ": refunded stack in slot 1 must explicitly store is_bound=0");
    }
  }

  private static void triggerRefund(
      Database db, TradeTransactionService trade, String tradeId, String mode) throws Exception {
    if ("cancel".equals(mode)) {
      var rolledBack = trade.cancelTrade(1L, tradeId);
      check("ROLLED_BACK".equals(rolledBack.status()), "cancel: session status ROLLED_BACK");
      return;
    }
    if ("expire".equals(mode)) {
      exec(db, "UPDATE trade_sessions SET updated_at=100 WHERE trade_id='" + tradeId + "'");
      var report = TradeTransactionService.expireStaleSessions(db, 1000L, 60L, 300L);
      check(report.sessionsRolledBack() == 1 && report.itemsReturned() == 1,
          "expire: stale session rolled back with 1 item");
      return;
    }
    var report = TradeTransactionService.recoverPendingEscrows(db);
    check(report.sessionsRolledBack() == 1 && report.itemsReturned() == 1,
        "recover: pending session rolled back with 1 item");
  }

  private static void testFullBagWithOnlyBoundStackFallsBackToMail() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-fullbag-bound-");
    try (Database db = new Database(dir.resolve("fullbag.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true);
      var trade = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
      var mail = new MailService(db);
      seedMaterial(db, 1L, 0, 4001L, 5, 0);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, session.tradeId(), MAT_TAB, 0, 5, 4001L);

      seedMaterial(db, 1L, 0, 4002L, 10, 1);
      for (int slot = 1; slot < 60; slot++) {
        seedMaterial(db, 1L, slot, 50000L + slot, 99, 1);
      }
      var rolledBack = trade.cancelTrade(1L, session.tradeId());
      check("ROLLED_BACK".equals(rolledBack.status()), "full-bag cancelTrade should roll back");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=0") == 10L,
          "full-bag refund must not merge into bound stack in slot 0");
      var inbox = mail.listDetailed(1L);
      check(inbox.size() == 1 && inbox.getFirst().attachments().size() == 1
          && inbox.getFirst().attachments().getFirst().stackCount() == 5,
          "full-bag refund with only bound stacks must deliver 5 MAT_ORE via TRADE mail");
    }
  }

  private static void testLegacySchemaWithoutIsBoundColumn() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-merge-legacy-");
    try (Database db = new Database(dir.resolve("legacy.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, false);
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
          + "VALUES(1,400,0,6001,0,'MAT_ORE',20,'RARE',0.0,10,0,3,0,'')");
      EscrowedItemSpec mergeSpec = materialSpec(6002L, 6001L, 5, 0);
      int remaining = TradeModels.runImmediate(db, conn -> TradeModels.tryMergeRestoredStack(conn, 1L, mergeSpec));
      check(remaining == 0, "legacy schema without is_bound column should merge cleanly");
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=0") == 15L,
          "legacy schema stack count should become 15");
      EscrowedItemSpec insertSpec = materialSpec(6003L, 6003L, 3, 1);
      TradeModels.runImmediate(db, conn -> {
        TradeModels.insertRestoredItem(conn, 1L, insertSpec);
        return null;
      });
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=1") == 3L,
          "legacy schema insertRestoredItem should succeed without is_bound column");
    }
  }

  private static EscrowedItemSpec materialSpec(long uid, long originUid, int count, int originSlot) {
    return new EscrowedItemSpec(
        uid, originUid, MAT_ID, MAT_ROW_ID, "RARE", 0.0, count, 0, "", MAT_TAB, originSlot);
  }

  private static void initSchema(Database db, boolean withIsBound) throws Exception {
    String boundCol = withIsBound ? ", is_bound INTEGER" : "";
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT" + boundCol + ")");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 99, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 0)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES (20,'MAT_ORE','NONE','MATERIAL_TAB','030101',10,'RARE',99)");
      MailService.ensureSchema(conn);
    }
    TradeTransactionService.installSchema(db);
  }

  private static void seedMaterial(
      Database db, long ownerId, int slot, long uid, int count, int isBound) throws Exception {
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice,is_bound) "
        + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + uid + ",0,'MAT_ORE',20,'RARE',0.0,"
        + count + ",0," + MAT_TAB + ",0,''," + isBound + ")");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }
}
