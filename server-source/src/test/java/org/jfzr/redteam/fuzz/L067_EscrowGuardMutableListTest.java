// 【模块职责】验证 L067 托管来源安全合并胶囊与 EscrowGuard 不可变列表崩溃复现回归测试。
// 【上游入口与下游输出】独立运行 main 或调用 runAll；在隔离临时 SQLite 库上验证 L067_EscrowDeleteAndRecoveryGuard 与 EscrowGuard。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 库；验证返回列表严格不可变、缺表静默跳过且不触发 UnsupportedOperationException。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 EscrowGuard 或 L067 托管列表合并逻辑后重新编译并运行本测试与 TradeEscrowTamperFuzzTest_PR1133。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L067_EscrowDeleteAndRecoveryGuard;

/** Regression suite for L067 safe mutable-copy escrow source aggregation and EscrowGuard UOE reproduction. */
public final class L067_EscrowGuardMutableListTest {
  private static int checks;

  private L067_EscrowGuardMutableListTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS L067_EscrowGuardMutableListTest checks=" + checks);
  }

  public static void runAll() throws Exception {
    checks = 0;
    testPureMergeEscrowSourcesContract();
    testEmptyEscrowScenario();
    testTradeEscrowOnlyScenario();
    testUnclaimedTrack2MailOnlyScenario();
    testUnclaimedP4MailDeliveryOnlyScenario();
    testTradeAndUnclaimedMailCoexistScenario();
    testMissingMailTablesSilentlySkipped();
  }

  private static void testPureMergeEscrowSourcesContract() {
    List<String> immutableInput = List.copyOf(List.of("trade_sessions", "trade_escrow_items"));
    List<String> merged =
        L067_EscrowDeleteAndRecoveryGuard.mergeEscrowSources(immutableInput, true, true);
    check(
        merged.equals(
            List.of("trade_sessions", "trade_escrow_items", "track2_mail", "p4_mail_delivery")),
        "pure merge: appends both mail markers without mutating immutable input");
    check(immutableInput.size() == 2, "pure merge: original immutable input untouched");
    assertImmutableList(merged, "pure merge: returned list is immutable");

    List<String> deduped =
        L067_EscrowDeleteAndRecoveryGuard.mergeEscrowSources(
            List.copyOf(List.of("track2_mail", "p4_mail_delivery")), true, true);
    check(
        deduped.equals(List.of("track2_mail", "p4_mail_delivery")),
        "pure merge: avoids duplicate mail source markers");
    assertImmutableList(deduped, "pure merge: deduped list is immutable");
  }

  private static void testEmptyEscrowScenario() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-empty-escrow-");
    try (Database db = new Database(dir.resolve("empty.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true, true);
      try (Connection conn = db.open()) {
        List<String> baseline = EscrowGuard.listActiveEscrowSources(conn, 1L);
        List<String> safe = L067_EscrowDeleteAndRecoveryGuard.listActiveEscrowSourcesSafely(conn, 1L);
        check(baseline.isEmpty(), "empty escrow: baseline EscrowGuard returns empty list");
        check(safe.isEmpty(), "empty escrow: capsule returns empty list");
        assertImmutableList(safe, "empty escrow: capsule list is immutable");
        L067_EscrowDeleteAndRecoveryGuard.assertCanDeleteOrPurge(conn, 1L);
        checks++;
      }
    }
  }

  private static void testTradeEscrowOnlyScenario() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-trade-only-");
    try (Database db = new Database(dir.resolve("trade_only.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true, true);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      seedEquip(db, 1L, 0, 7101L);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, session.tradeId(), 0, 0, 1, 7101L);
      trade.putCurrencyOffer(1L, session.tradeId(), 150L, 10L);

      try (Connection conn = db.open()) {
        List<String> baseline = EscrowGuard.listActiveEscrowSources(conn, 1L);
        List<String> safe = L067_EscrowDeleteAndRecoveryGuard.listActiveEscrowSourcesSafely(conn, 1L);
        check(
            safe.contains("trade_sessions")
                && safe.contains("trade_escrow_items")
                && safe.contains("trade_escrow_currency"),
            "trade only: capsule detects all active trade escrow sources: " + safe);
        check(
            !safe.contains("track2_mail") && !safe.contains("p4_mail_delivery"),
            "trade only: capsule does not include mail markers: " + safe);
        check(safe.equals(baseline), "trade only: capsule matches baseline non-mail sources");
        assertImmutableList(safe, "trade only: capsule list is immutable");
      }
    }
  }

  private static void testUnclaimedTrack2MailOnlyScenario() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-track2-only-");
    try (Database db = new Database(dir.resolve("track2_only.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true, true);
      exec(
          db,
          "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,is_read,claimed,deleted) "
              + "VALUES(1,9101,'EscrowGold','Unclaimed gold',1000,250,'',0,0,0,0)");

      try (Connection conn = db.open()) {
        assertThrowsUnsupportedOperation(
            () -> EscrowGuard.listActiveEscrowSources(conn, 1L),
            "track2_mail only: baseline EscrowGuard reproduces UnsupportedOperationException");
        List<String> safe = L067_EscrowDeleteAndRecoveryGuard.listActiveEscrowSourcesSafely(conn, 1L);
        check(safe.equals(List.of("track2_mail")), "track2_mail only: capsule returns [track2_mail], got " + safe);
        assertImmutableList(safe, "track2_mail only: capsule list is immutable");
        assertThrowsIllegalState(
            () -> L067_EscrowDeleteAndRecoveryGuard.assertCanDeleteOrPurge(conn, 1L),
            "track2_mail only: assertCanDeleteOrPurge rejects deletion cleanly");
      }
    }
  }

  private static void testUnclaimedP4MailDeliveryOnlyScenario() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-p4mail-only-");
    try (Database db = new Database(dir.resolve("p4mail_only.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true, true);
      // Unclaimed p4_mail_delivery linked to zero-gold/zero-quantity track2_mail row.
      exec(
          db,
          "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity,is_read,claimed,deleted) "
              + "VALUES(501,1,9201,'P4Notice','Pending delivery',1000,0,'',0,0,0,0)");
      exec(
          db,
          "INSERT INTO p4_mail_delivery(owner,source_key,mail_id) VALUES(1,'p4-reward:501',501)");

      try (Connection conn = db.open()) {
        List<String> safe = L067_EscrowDeleteAndRecoveryGuard.listActiveEscrowSourcesSafely(conn, 1L);
        check(
            safe.equals(List.of("p4_mail_delivery")),
            "p4_mail_delivery only: capsule returns [p4_mail_delivery], got " + safe);
        assertImmutableList(safe, "p4_mail_delivery only: capsule list is immutable");
        assertThrowsIllegalState(
            () -> L067_EscrowDeleteAndRecoveryGuard.assertCanDeleteOrPurge(conn, 1L),
            "p4_mail_delivery only: assertCanDeleteOrPurge rejects deletion");
      }

      // Once the linked track2_mail is claimed, p4_mail_delivery must no longer block deletion.
      exec(db, "UPDATE track2_mail SET claimed=1 WHERE id=501");
      try (Connection conn = db.open()) {
        List<String> afterClaim =
            L067_EscrowDeleteAndRecoveryGuard.listActiveEscrowSourcesSafely(conn, 1L);
        check(afterClaim.isEmpty(), "p4_mail_delivery claimed: no active escrow remains");
      }
    }
  }

  private static void testTradeAndUnclaimedMailCoexistScenario() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-coexist-");
    try (Database db = new Database(dir.resolve("coexist.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true, true);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      seedEquip(db, 1L, 0, 7201L);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, session.tradeId(), 0, 0, 1, 7201L);
      trade.putCurrencyOffer(1L, session.tradeId(), 300L, 25L);
      exec(
          db,
          "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity,is_read,claimed,deleted) "
              + "VALUES(601,1,9301,'RefundMail','Held gold',1000,500,'',0,0,0,0)");
      exec(
          db,
          "INSERT INTO p4_mail_delivery(owner,source_key,mail_id) VALUES(1,'trade-refund:601',601)");

      try (Connection conn = db.open()) {
        assertThrowsUnsupportedOperation(
            () -> EscrowGuard.listActiveEscrowSources(conn, 1L),
            "coexist: baseline EscrowGuard reproduces UnsupportedOperationException");
        List<String> safe = L067_EscrowDeleteAndRecoveryGuard.listActiveEscrowSourcesSafely(conn, 1L);
        check(
            safe.contains("trade_sessions")
                && safe.contains("trade_escrow_items")
                && safe.contains("trade_escrow_currency")
                && safe.contains("track2_mail")
                && safe.contains("p4_mail_delivery"),
            "coexist: capsule returns trade + track2_mail + p4_mail_delivery, got " + safe);
        assertImmutableList(safe, "coexist: capsule list is immutable");
      }
    }
  }

  private static void testMissingMailTablesSilentlySkipped() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-missing-mail-tables-");
    try (Database db = new Database(dir.resolve("nomail.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, false, false);
      try (Connection conn = db.open()) {
        List<String> safe = L067_EscrowDeleteAndRecoveryGuard.listActiveEscrowSourcesSafely(conn, 1L);
        check(safe.isEmpty(), "missing mail tables: silently skipped without SQLException");
        assertImmutableList(safe, "missing mail tables: returned list is immutable");
      }
    }
  }

  private static void assertImmutableList(List<String> list, String label) {
    assertThrowsUnsupportedOperation(() -> list.add("mutated"), label);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertThrowsUnsupportedOperation(ThrowingRunnable action, String label) {
    try {
      action.run();
    } catch (UnsupportedOperationException expected) {
      checks++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Expected UnsupportedOperationException (" + label + "), got: " + unexpected, unexpected);
    }
    throw new AssertionError("Expected UnsupportedOperationException: " + label);
  }

  private static void assertThrowsIllegalState(ThrowingRunnable action, String label) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      checks++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Expected IllegalStateException (" + label + "), got: " + unexpected, unexpected);
    }
    throw new AssertionError("Expected IllegalStateException: " + label);
  }

  private static void initSchema(Database db, boolean withTrack2Mail, boolean withP4MailDelivery)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER,"
              + " level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES "
              + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute(
          "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER,"
              + " slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0,"
              + " item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER,"
              + " equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0,"
              + " option_choice TEXT, expire_time TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT,"
              + " MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE',"
              + " MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0,"
              + " EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute(
          "INSERT INTO game_character(id,name,gold,dia,level) VALUES "
              + "(1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) "
              + "VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      if (withTrack2Mail) {
        st.execute(
            "CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
                + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
                + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
                + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
                + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
                + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
        MailService.ensureSchema(conn);
      }
      if (withP4MailDelivery) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
                + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      }
    }
    TradeTransactionService.installSchema(db);
  }

  private static void seedEquip(Database db, long ownerId, int slot, long uid) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
            + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + uid
            + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0)");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }
}
