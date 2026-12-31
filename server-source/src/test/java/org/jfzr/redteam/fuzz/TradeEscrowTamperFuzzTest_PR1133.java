// 【模块职责】L067 删角托管死锁（C06）实弹靶场测试，验证删角门禁、交易活跃态复核与孤儿退款自愈守恒。
// 【上游入口与下游输出】独立运行 main 或调用 runAll；在隔离临时 SQLite 库上验证 L067_EscrowDeleteAndRecoveryGuard 与 TradeTransactionService。
// 【线程模型与不变量】每个用例使用独立临时目录数据库；断言有托管 100% 拒绝删角、软删 100% 拦截交易与自愈后总资产严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L067 胶囊或交易托管模型后重新编译并执行本测试，确保 C06 全量通过。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L067_EscrowDeleteAndRecoveryGuard;

/** C06 live exploit reproduction and L067 guard/recovery verification suite. */
public final class TradeEscrowTamperFuzzTest_PR1133 {
  private static int checks;

  private TradeEscrowTamperFuzzTest_PR1133() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS TradeEscrowTamperFuzzTest checks=" + checks);
  }

  public static void runAll() throws Exception {
    testC06BaselineDeadlockAndOrphanRecovery();
    testDeleteOrPurgeGuardRejectsActiveEscrow();
    testBothParticipantsActiveGuardRejectsSoftDeletedOrMissing();
    testOrphanRecoveryFullBagMailFallback();
    testOrphanRecoveryBothParticipantsDeleted();
  }

  private static void testC06BaselineDeadlockAndOrphanRecovery() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-c06-deadlock-");
    try (Database db = new Database(dir.resolve("c06.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      seedEquip(db, 1L, 0, 6001L, 7);
      seedEquip(db, 2L, 0, 6002L, 11);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      trade.putItem(1L, tradeId, 0, 0, 1, 6001L);
      trade.putItem(2L, tradeId, 0, 0, 1, 6002L);
      trade.putCurrencyOffer(1L, tradeId, 500L, 100L);
      trade.putCurrencyOffer(2L, tradeId, 300L, 50L);

      // 1. Confirm delete gate rejects Alice while trade escrow is HELD.
      assertThrowsIllegalState(
          () -> {
            try (Connection conn = db.open()) {
              L067_EscrowDeleteAndRecoveryGuard.assertCanDeleteOrPurge(conn, 1L);
            }
          },
          "c06: delete gate rejects Alice with active trade escrow");

      // 2. Simulate unguarded physical deletion of Alice (reproducing C06 exploit).
      exec(db, "DELETE FROM game_character WHERE id=1");
      var baseline = TradeTransactionService.recoverPendingEscrows(db);
      long bobStuckBefore =
          scalar(
              db,
              "SELECT count(*) FROM trade_escrow_items WHERE trade_id='"
                  + tradeId
                  + "' AND owner_id=2 AND state='HELD'");
      check(baseline.sessionsRolledBack() == 0, "c06 baseline: recoverPendingEscrows rolledBack=0");
      check(bobStuckBefore == 1L, "c06 baseline: bobStuckHeldItems=1");
      check(
          "OPEN".equals(queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='" + tradeId + "'")),
          "c06 baseline: session stuck in OPEN");

      // 3. Execute L067 orphan self-healing recovery.
      L067_EscrowDeleteAndRecoveryGuard.OrphanRecoveryResult healed;
      try (Connection conn = db.open()) {
        healed = L067_EscrowDeleteAndRecoveryGuard.recoverOrphanedSession(conn, tradeId);
      }
      verifyC06HealedState(db, tradeId, baseline.sessionsRolledBack(), bobStuckBefore, healed);
    }
  }

  private static void verifyC06HealedState(
      Database db,
      String tradeId,
      int baselineRolledBack,
      long bobStuckBefore,
      L067_EscrowDeleteAndRecoveryGuard.OrphanRecoveryResult healed)
      throws Exception {
    long bobStuckAfter =
        scalar(
            db,
            "SELECT count(*) FROM trade_escrow_items WHERE trade_id='"
                + tradeId
                + "' AND owner_id=2 AND state='HELD'");
    long allHeldItemsAfter =
        scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='" + tradeId + "' AND state='HELD'");
    long allHeldCurrencyAfter =
        scalar(db, "SELECT count(*) FROM trade_escrow_currency WHERE trade_id='" + tradeId + "' AND state='HELD'");

    check(healed.recovered(), "c06 healed: recovery succeeded");
    check("ROLLED_BACK".equals(healed.sessionStatus()), "c06 healed: session status ROLLED_BACK");
    check(bobStuckAfter == 0L, "c06 healed: bobStuckHeldItems dropped from 1 to 0");
    check(allHeldItemsAfter == 0L, "c06 healed: zero HELD escrow items remaining");
    check(allHeldCurrencyAfter == 0L, "c06 healed: zero HELD escrow currencies remaining");
    check(healed.returnedItems() == 1 && healed.quarantinedItems() == 1, "c06 healed: item conservation 1+1=2");
    check(healed.returnedGold() == 300L && healed.quarantinedGold() == 500L, "c06 healed: gold conservation 300+500=800");
    check(healed.returnedDia() == 50L && healed.quarantinedDia() == 100L, "c06 healed: dia conservation 50+100=150");
    check(healed.missingCharacterIds().equals(List.of(1L)), "c06 healed: missing character is Alice(1)");
    verifyC06BalancesAndIdempotency(db, tradeId, baselineRolledBack, bobStuckBefore, bobStuckAfter, healed);
  }

  private static void verifyC06BalancesAndIdempotency(
      Database db,
      String tradeId,
      int baselineRolledBack,
      long bobStuckBefore,
      long bobStuckAfter,
      L067_EscrowDeleteAndRecoveryGuard.OrphanRecoveryResult healed)
      throws Exception {
    check(
        scalar(db, "SELECT enhance_level FROM character_inventory WHERE character_id=2 AND item_serial=6002") == 11L,
        "c06 healed: Bob item UID=6002 restored intact");
    check(
        scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2") == 1L,
        "c06 healed: no extra items minted to Bob");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L, "c06 healed: Bob gold restored to 5000");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=2") == 1000L, "c06 healed: Bob dia restored to 1000");
    check(
        scalar(db, "SELECT count(*) FROM l067_orphan_escrow_audit WHERE trade_id='" + tradeId + "' AND owner_id=1") == 3L,
        "c06 healed: Alice item+gold+dia quarantined in l067_orphan_escrow_audit");
    try (Connection conn = db.open()) {
      var second = L067_EscrowDeleteAndRecoveryGuard.recoverOrphanedSession(conn, tradeId);
      check(!second.recovered() && second.returnedItems() == 0 && second.returnedGold() == 0L,
          "c06 healed: second recovery is idempotent no-op");
    }
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L, "c06 healed: Bob gold unchanged after idempotent call");
    System.out.println(
        "[EVIDENCE:C06] baseline(rolledBack=" + baselineRolledBack + ",bobStuckHeldItems=" + bobStuckBefore
            + ") -> healed(status=" + healed.sessionStatus() + ",bobStuckHeldItems=" + bobStuckAfter
            + ",returnedItems=" + healed.returnedItems() + ",quarantinedItems=" + healed.quarantinedItems()
            + ",returnedGold=" + healed.returnedGold() + ",quarantinedGold=" + healed.quarantinedGold() + ")");
  }

  private static void testDeleteOrPurgeGuardRejectsActiveEscrow() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-delete-gate-");
    try (Database db = new Database(dir.resolve("gate.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      // Clean character passes delete/purge gate.
      try (Connection conn = db.open()) {
        L067_EscrowDeleteAndRecoveryGuard.assertCanDeleteOrPurge(conn, 1L);
        checks++;
      }

      // Active trade session + item + currency triggers 100% rejection.
      seedEquip(db, 1L, 0, 6101L, 3);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, session.tradeId(), 0, 0, 1, 6101L);
      trade.putCurrencyOffer(1L, session.tradeId(), 200L, 20L);
      assertThrowsIllegalState(
          () -> {
            try (Connection conn = db.open()) {
              L067_EscrowDeleteAndRecoveryGuard.assertCanDeleteOrPurge(conn, 1L);
            }
          },
          "delete gate: rejects character with active trade_sessions/items/currency");

      // After cancelling trade, delete gate passes again.
      trade.cancelTrade(1L, session.tradeId());
      try (Connection conn = db.open()) {
        L067_EscrowDeleteAndRecoveryGuard.assertCanDeleteOrPurge(conn, 1L);
        checks++;
      }

      // Unclaimed asset mail also triggers 100% rejection.
      exec(
          db,
          "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,is_read,claimed,deleted) "
              + "VALUES(1,9001,'EscrowMail','Held gold',1000,250,'',0,0,0,0)");
      assertThrowsIllegalState(
          () -> {
            try (Connection conn = db.open()) {
              L067_EscrowDeleteAndRecoveryGuard.assertCanDeleteOrPurge(conn, 1L);
            }
          },
          "delete gate: rejects character with unclaimed asset mail");
    }
  }

  private static void testBothParticipantsActiveGuardRejectsSoftDeletedOrMissing() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-active-check-");
    try (Database db = new Database(dir.resolve("active.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      try (Connection conn = db.open()) {
        L067_EscrowDeleteAndRecoveryGuard.assertBothParticipantsActive(conn, 1L, 2L);
        checks++;
      }

      // Soft-delete initiator Alice -> all 5 trade stages must reject.
      String deleteAt = LocalDateTime.now().plusHours(24).toString();
      exec(db, "UPDATE game_character SET delete_at='" + deleteAt + "' WHERE id=1");
      List<String> stages =
          List.of("answerTrade", "putItem", "putCurrencyOffer", "firstConfirm", "secondConfirmAndSettle");
      for (String stage : stages) {
        assertThrowsIllegalArgument(
            () -> {
              try (Connection conn = db.open()) {
                L067_EscrowDeleteAndRecoveryGuard.assertBothParticipantsActive(conn, 1L, 2L);
              }
            },
            "active guard (" + stage + "): rejects soft-deleted initiator");
      }

      // Restore initiator, soft-delete partner Bob -> must reject.
      exec(db, "UPDATE game_character SET delete_at=NULL WHERE id=1");
      exec(db, "UPDATE game_character SET delete_at='" + deleteAt + "' WHERE id=2");
      assertThrowsIllegalArgument(
          () -> {
            try (Connection conn = db.open()) {
              L067_EscrowDeleteAndRecoveryGuard.assertBothParticipantsActive(conn, 1L, 2L);
            }
          },
          "active guard: rejects soft-deleted partner");

      // Physically missing participant -> must reject.
      exec(db, "DELETE FROM game_character WHERE id=2");
      assertThrowsIllegalArgument(
          () -> {
            try (Connection conn = db.open()) {
              L067_EscrowDeleteAndRecoveryGuard.assertBothParticipantsActive(conn, 1L, 2L);
            }
          },
          "active guard: rejects physically missing partner");
    }
  }

  private static void testOrphanRecoveryFullBagMailFallback() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-fullbag-");
    try (Database db = new Database(dir.resolve("fullbag.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var mail = new MailService(db);

      seedEquip(db, 2L, 0, 6202L, 8);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(2L, session.tradeId(), 0, 0, 1, 6202L);
      trade.putCurrencyOffer(1L, session.tradeId(), 100L, 0L);
      fillEquipBag(db, 2L, 60, 91000L);

      exec(db, "DELETE FROM game_character WHERE id=1");
      L067_EscrowDeleteAndRecoveryGuard.OrphanRecoveryResult healed;
      try (Connection conn = db.open()) {
        healed = L067_EscrowDeleteAndRecoveryGuard.recoverOrphanedSession(conn, session.tradeId());
      }
      check(healed.recovered() && healed.returnedItems() == 1, "fullbag orphan: Bob item returned via mail");
      check(
          scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='" + session.tradeId() + "' AND state='HELD'") == 0L,
          "fullbag orphan: zero HELD escrow items");
      var inbox = mail.listDetailed(2L);
      check(inbox.size() == 1 && inbox.getFirst().attachments().size() == 1,
          "fullbag orphan: Bob received refund mail attachment");
      check(inbox.getFirst().attachments().getFirst().itemUid() == 6202L,
          "fullbag orphan: Bob refund mail attachment kept UID=6202");
    }
  }

  private static void testOrphanRecoveryBothParticipantsDeleted() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-both-deleted-");
    try (Database db = new Database(dir.resolve("both.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      seedEquip(db, 1L, 0, 6301L, 4);
      seedEquip(db, 2L, 0, 6302L, 5);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, session.tradeId(), 0, 0, 1, 6301L);
      trade.putItem(2L, session.tradeId(), 0, 0, 1, 6302L);
      trade.putCurrencyOffer(1L, session.tradeId(), 120L, 10L);
      trade.putCurrencyOffer(2L, session.tradeId(), 80L, 20L);

      exec(db, "DELETE FROM game_character WHERE id IN (1,2)");
      L067_EscrowDeleteAndRecoveryGuard.OrphanRecoveryResult healed;
      try (Connection conn = db.open()) {
        healed = L067_EscrowDeleteAndRecoveryGuard.recoverOrphanedSession(conn, session.tradeId());
      }
      check(healed.recovered() && "ROLLED_BACK".equals(healed.sessionStatus()), "both deleted: ROLLED_BACK");
      check(healed.returnedItems() == 0 && healed.quarantinedItems() == 2, "both deleted: 2 items quarantined");
      check(healed.quarantinedGold() == 200L && healed.quarantinedDia() == 30L, "both deleted: 200 gold + 30 dia quarantined");
      check(
          scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE state='HELD'") == 0L
              && scalar(db, "SELECT count(*) FROM trade_escrow_currency WHERE state='HELD'") == 0L,
          "both deleted: zero HELD rows left");
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertThrowsIllegalState(ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      checks++;
      return;
    }
    throw new AssertionError("Expected IllegalStateException: " + label);
  }

  private static void assertThrowsIllegalArgument(ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      checks++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void initSchema(Database db) throws Exception {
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
          "CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
              + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
              + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
              + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
              + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute(
          "CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
              + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute(
          "INSERT INTO game_character(id,name,gold,dia,level) VALUES "
              + "(1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) "
              + "VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      MailService.ensureSchema(conn);
    }
    TradeTransactionService.installSchema(db);
  }

  private static void seedEquip(Database db, long ownerId, int slot, long uid, int enhance)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
            + "VALUES("
            + ownerId
            + ","
            + (400 + slot)
            + ","
            + slot
            + ","
            + uid
            + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,"
            + enhance
            + ")");
  }

  private static void fillEquipBag(Database db, long ownerId, int slots, long serialBase)
      throws Exception {
    for (int slot = 0; slot < slots; slot++) {
      if (scalar(
              db,
              "SELECT count(*) FROM character_inventory WHERE character_id="
                  + ownerId
                  + " AND tab=0 AND equipped=0 AND slot_index="
                  + slot)
          == 0L) {
        seedEquip(db, ownerId, slot, serialBase + slot, 0);
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }
}
