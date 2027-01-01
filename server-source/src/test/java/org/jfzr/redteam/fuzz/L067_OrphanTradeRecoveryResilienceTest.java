// 【模块职责】L067 孤儿交易托管自愈韧性测试，覆盖发起方缺失、接收方缺失、双方缺失、存活方满包退还、重复恢复幂等与批处理单单故障隔离。
// 【上游入口与下游输出】独立运行 main 或调用 runAll；在隔离临时 SQLite 库上验证 L067_EscrowDeleteAndRecoveryGuard 与 TradeTransactionService。
// 【线程模型与不变量】每个用例使用独立临时目录数据库；实弹断言存活方金币/钻石/装备 UID 100% 守恒、零重复发放且无残留 HELD 托管行。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L067 孤儿自愈胶囊后重新构建并运行本测试，确保 6 项韧性场景 100% 通过。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L067_EscrowDeleteAndRecoveryGuard;

/** L067 orphan trade escrow recovery resilience suite (5 core scenarios + batch fault isolation). */
public final class L067_OrphanTradeRecoveryResilienceTest {
  private static int checks;

  private L067_OrphanTradeRecoveryResilienceTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS L067_OrphanTradeRecoveryResilienceTest checks=" + checks);
  }

  public static void runAll() throws Exception {
    testInitiatorMissingRecoversPartnerAssets();
    testPartnerMissingRecoversInitiatorAssets();
    testBothParticipantsMissingQuarantinesAll();
    testSurvivingPartyFullBagMailRefundConservesUid();
    testRepeatedOrphanRecoveryIsIdempotent();
    testBatchOrphanRecoveryIsolatesCorruptedSession();
  }

  private static void testInitiatorMissingRecoversPartnerAssets() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-init-missing-");
    try (Database db = new Database(dir.resolve("init_missing.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      seedEquip(db, 1L, 0, 7001L, 9);
      seedEquip(db, 2L, 0, 7002L, 12);

      String tradeId = trade.beginOpenTrade(1L, 2L, "Bob").tradeId();
      trade.putItem(1L, tradeId, 0, 0, 1, 7001L);
      trade.putItem(2L, tradeId, 0, 0, 1, 7002L);
      trade.putCurrencyOffer(1L, tradeId, 600L, 120L);
      trade.putCurrencyOffer(2L, tradeId, 400L, 80L);

      // Physically delete initiator Alice(1), reproducing baseline C06 deadlock.
      exec(db, "DELETE FROM game_character WHERE id=1");
      var baseline = TradeTransactionService.recoverPendingEscrows(db);
      check(baseline.sessionsRolledBack() == 0, "initiator-missing baseline: rolledBack=0");
      check(heldItemCount(db, tradeId) == 2L, "initiator-missing baseline: 2 HELD items stuck");

      try (Connection conn = db.open()) {
        check(
            L067_EscrowDeleteAndRecoveryGuard.hasMissingParticipant(conn, trade.getSession(tradeId)),
            "initiator-missing: hasMissingParticipant returns true");
      }

      var healed = L067_EscrowDeleteAndRecoveryGuard.recoverOrphanedSession(db, tradeId);
      check(healed.recovered(), "initiator-missing: recovered=true");
      check("ROLLED_BACK".equals(healed.sessionStatus()), "initiator-missing: status=ROLLED_BACK");
      check(healed.missingCharacterIds().equals(List.of(1L)), "initiator-missing: missing=[1]");
      check(healed.returnedItems() == 1 && healed.quarantinedItems() == 1, "initiator-missing: items 1+1");
      check(healed.returnedGold() == 400L && healed.quarantinedGold() == 600L, "initiator-missing: gold 400+600");
      check(healed.returnedDia() == 80L && healed.quarantinedDia() == 120L, "initiator-missing: dia 80+120");
      assertZeroHeld(db, tradeId, "initiator-missing");
      assertCharacterWalletAndEquip(db, 2L, 5000L, 1000L, 7002L, 12, 1L, "initiator-missing Bob");
      check(
          scalar(db, "SELECT count(*) FROM l067_orphan_escrow_audit WHERE trade_id='" + tradeId + "' AND owner_id=1") == 3L,
          "initiator-missing: 3 quarantine audit rows for Alice");
    }
  }

  private static void testPartnerMissingRecoversInitiatorAssets() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-partner-missing-");
    try (Database db = new Database(dir.resolve("partner_missing.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      seedEquip(db, 1L, 0, 7101L, 15);
      seedEquip(db, 2L, 0, 7102L, 6);

      String tradeId = trade.beginOpenTrade(1L, 2L, "Bob").tradeId();
      trade.putItem(1L, tradeId, 0, 0, 1, 7101L);
      trade.putItem(2L, tradeId, 0, 0, 1, 7102L);
      trade.putCurrencyOffer(1L, tradeId, 750L, 90L);
      trade.putCurrencyOffer(2L, tradeId, 250L, 40L);
      var snap = trade.getSession(tradeId);
      trade.firstConfirm(1L, tradeId, snap.version());

      // Physically delete partner Bob(2) during FIRST_CONFIRMED.
      exec(db, "DELETE FROM game_character WHERE id=2");
      var baseline = TradeTransactionService.recoverPendingEscrows(db);
      check(baseline.sessionsRolledBack() == 0, "partner-missing baseline: rolledBack=0");

      var healed = L067_EscrowDeleteAndRecoveryGuard.recoverOrphanedSession(db, tradeId);
      check(healed.recovered(), "partner-missing: recovered=true");
      check("ROLLED_BACK".equals(healed.sessionStatus()), "partner-missing: status=ROLLED_BACK");
      check(healed.missingCharacterIds().equals(List.of(2L)), "partner-missing: missing=[2]");
      check(healed.returnedItems() == 1 && healed.quarantinedItems() == 1, "partner-missing: items 1+1");
      check(healed.returnedGold() == 750L && healed.quarantinedGold() == 250L, "partner-missing: gold 750+250");
      check(healed.returnedDia() == 90L && healed.quarantinedDia() == 40L, "partner-missing: dia 90+40");
      assertZeroHeld(db, tradeId, "partner-missing");
      assertCharacterWalletAndEquip(db, 1L, 5000L, 1000L, 7101L, 15, 1L, "partner-missing Alice");
      check(
          scalar(db, "SELECT count(*) FROM l067_orphan_escrow_audit WHERE trade_id='" + tradeId + "' AND owner_id=2") == 3L,
          "partner-missing: 3 quarantine audit rows for Bob");
    }
  }

  private static void testBothParticipantsMissingQuarantinesAll() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-both-missing-");
    try (Database db = new Database(dir.resolve("both_missing.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      seedEquip(db, 1L, 0, 7201L, 4);
      seedEquip(db, 2L, 0, 7202L, 5);

      String tradeId = trade.beginOpenTrade(1L, 2L, "Bob").tradeId();
      trade.putItem(1L, tradeId, 0, 0, 1, 7201L);
      trade.putItem(2L, tradeId, 0, 0, 1, 7202L);
      trade.putCurrencyOffer(1L, tradeId, 180L, 25L);
      trade.putCurrencyOffer(2L, tradeId, 220L, 35L);

      exec(db, "DELETE FROM game_character WHERE id IN (1,2)");
      var healed = L067_EscrowDeleteAndRecoveryGuard.recoverOrphanedSession(db, tradeId);
      check(healed.recovered(), "both-missing: recovered=true");
      check("ROLLED_BACK".equals(healed.sessionStatus()), "both-missing: status=ROLLED_BACK");
      check(healed.missingCharacterIds().equals(List.of(1L, 2L)), "both-missing: missing=[1,2]");
      check(healed.returnedItems() == 0 && healed.quarantinedItems() == 2, "both-missing: 2 items quarantined");
      check(healed.returnedGold() == 0L && healed.returnedDia() == 0L, "both-missing: 0 currency returned");
      check(healed.quarantinedGold() == 400L && healed.quarantinedDia() == 60L, "both-missing: 400g+60d quarantined");
      assertZeroHeld(db, tradeId, "both-missing");
      check(
          scalar(db, "SELECT count(*) FROM l067_orphan_escrow_audit WHERE trade_id='" + tradeId + "'") == 6L,
          "both-missing: 6 quarantine audit rows recorded");
    }
  }

  private static void testSurvivingPartyFullBagMailRefundConservesUid() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-fullbag-resilience-");
    try (Database db = new Database(dir.resolve("fullbag.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var mail = new MailService(db);

      seedEquip(db, 1L, 0, 7301L, 3);
      seedEquip(db, 2L, 0, 7302L, 10);
      String tradeId = trade.beginOpenTrade(1L, 2L, "Bob").tradeId();
      trade.putItem(1L, tradeId, 0, 0, 1, 7301L);
      trade.putItem(2L, tradeId, 0, 0, 1, 7302L);
      trade.putCurrencyOffer(1L, tradeId, 300L, 15L);
      trade.putCurrencyOffer(2L, tradeId, 450L, 55L);
      fillEquipBag(db, 2L, 60, 95000L);

      exec(db, "DELETE FROM game_character WHERE id=1");
      var healed = L067_EscrowDeleteAndRecoveryGuard.recoverOrphanedSession(db, tradeId);
      check(healed.recovered() && healed.returnedItems() == 1, "fullbag: Bob item returned");
      check(healed.returnedGold() == 450L && healed.returnedDia() == 55L, "fullbag: Bob currency returned");
      assertZeroHeld(db, tradeId, "fullbag");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L, "fullbag: Bob gold=5000");
      check(scalar(db, "SELECT dia FROM game_character WHERE id=2") == 1000L, "fullbag: Bob dia=1000");
      check(
          scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=7302") == 0L,
          "fullbag: UID=7302 not duplicated in inventory");

      var inbox = mail.listDetailed(2L);
      check(inbox.size() == 1 && inbox.getFirst().attachments().size() == 1, "fullbag: 1 mail attachment");
      var attachment = inbox.getFirst().attachments().getFirst();
      check(attachment.itemUid() == 7302L && attachment.enhanceLevel() == 10,
          "fullbag: mail attachment preserved UID=7302 and enhance=10");
    }
  }

  private static void testRepeatedOrphanRecoveryIsIdempotent() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-idempotent-");
    try (Database db = new Database(dir.resolve("idempotent.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      seedEquip(db, 2L, 0, 7402L, 8);

      String tradeId = trade.beginOpenTrade(1L, 2L, "Bob").tradeId();
      trade.putItem(2L, tradeId, 0, 0, 1, 7402L);
      trade.putCurrencyOffer(1L, tradeId, 100L, 10L);
      trade.putCurrencyOffer(2L, tradeId, 200L, 20L);
      exec(db, "DELETE FROM game_character WHERE id=1");

      var first = L067_EscrowDeleteAndRecoveryGuard.recoverOrphanedSession(db, tradeId);
      check(first.recovered(), "idempotent: first recovery succeeded");

      for (int i = 0; i < 3; i++) {
        var repeat = L067_EscrowDeleteAndRecoveryGuard.recoverOrphanedSession(db, tradeId);
        check(!repeat.recovered() && "ROLLED_BACK".equals(repeat.sessionStatus()),
            "idempotent repeat #" + i + ": no-op on ROLLED_BACK");
        check(repeat.returnedItems() == 0 && repeat.quarantinedItems() == 0,
            "idempotent repeat #" + i + ": zero item counts");
        check(repeat.returnedGold() == 0L && repeat.returnedDia() == 0L
                && repeat.quarantinedGold() == 0L && repeat.quarantinedDia() == 0L,
            "idempotent repeat #" + i + ": zero currency counts");
      }
      var batchRepeat = L067_EscrowDeleteAndRecoveryGuard.recoverPendingOrphanedSessions(db);
      check(batchRepeat.recoveredSessions() == 0 && batchRepeat.failedSessions() == 0,
          "idempotent: batch scan skips already ROLLED_BACK session");
      assertCharacterWalletAndEquip(db, 2L, 5000L, 1000L, 7402L, 8, 1L, "idempotent Bob");
      check(
          scalar(db, "SELECT count(*) FROM l067_orphan_escrow_audit WHERE trade_id='" + tradeId + "'") == 2L,
          "idempotent: audit row count unchanged at 2");
    }
  }

  private static void testBatchOrphanRecoveryIsolatesCorruptedSession() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-batch-isolation-");
    try (Database db = new Database(dir.resolve("batch.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      exec(
          db,
          "INSERT INTO game_character(id,name,gold,dia,level) VALUES "
              + "(3,'Carol',5000,1000,60),(4,'Dave',5000,1000,60),"
              + "(5,'Eve',5000,1000,60),(6,'Frank',5000,1000,60)");
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      // Session A: normal trade (both alive) -> must be skipped untouched for standard refund.
      seedEquip(db, 1L, 0, 7501L, 2);
      String normalId = trade.beginOpenTrade(1L, 2L, "Bob").tradeId();
      trade.putItem(1L, normalId, 0, 0, 1, 7501L);
      trade.putCurrencyOffer(2L, normalId, 100L, 10L);

      // Session B: corrupted orphan session (wallet-overflow currency) -> must fail in isolation.
      String brokenId = trade.beginOpenTrade(3L, 4L, "Dave").tradeId();
      trade.putCurrencyOffer(4L, brokenId, 200L, 0L);
      exec(db, "DELETE FROM game_character WHERE id=3");
      exec(db, "UPDATE trade_escrow_currency SET amount=3000000000 WHERE trade_id='" + brokenId + "'");

      // Session C: valid orphan session (partner Frank deleted, initiator Eve alive).
      seedEquip(db, 5L, 0, 7505L, 13);
      String orphanId = trade.beginOpenTrade(5L, 6L, "Frank").tradeId();
      trade.putItem(5L, orphanId, 0, 0, 1, 7505L);
      trade.putCurrencyOffer(5L, orphanId, 350L, 45L);
      trade.putCurrencyOffer(6L, orphanId, 150L, 15L);
      exec(db, "DELETE FROM game_character WHERE id=6");

      var report = L067_EscrowDeleteAndRecoveryGuard.recoverPendingOrphanedSessions(db);
      check(report.recoveredSessions() == 1, "batch isolation: recoveredSessions=1");
      check(report.skippedNormalSessions() == 1, "batch isolation: skippedNormalSessions=1");
      check(report.failedSessions() == 1, "batch isolation: failedSessions=1");
      check(report.failedTradeIds().equals(List.of(brokenId)), "batch isolation: failedTradeIds=[brokenId]");
      assertZeroHeld(db, orphanId, "batch isolation orphan");
      assertCharacterWalletAndEquip(db, 5L, 5000L, 1000L, 7505L, 13, 1L, "batch isolation Eve");
      check(
          "OPEN".equals(queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='" + normalId + "'")),
          "batch isolation: normal session left OPEN for standard TradeSettlement.refund");
      check(
          "OPEN".equals(queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='" + brokenId + "'")),
          "batch isolation: corrupted session rolled back cleanly");

      // Verify standard TradeTransactionService.recoverPendingEscrows still heals the normal session.
      var std = TradeTransactionService.recoverPendingEscrows(db);
      check(std.sessionsRolledBack() == 1, "batch isolation: standard recovery healed normal session");
      assertCharacterWalletAndEquip(db, 1L, 5000L, 1000L, 7501L, 2, 1L, "batch isolation Alice");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L, "batch isolation: Bob gold=5000");
      check(scalar(db, "SELECT dia FROM game_character WHERE id=2") == 1000L, "batch isolation: Bob dia=1000");
    }
  }

  private static void assertZeroHeld(Database db, String tradeId, String label) throws Exception {
    check(heldItemCount(db, tradeId) == 0L, label + ": zero HELD escrow items");
    check(
        scalar(db, "SELECT count(*) FROM trade_escrow_currency WHERE trade_id='" + tradeId + "' AND state='HELD'") == 0L,
        label + ": zero HELD escrow currencies");
  }

  private static void assertCharacterWalletAndEquip(
      Database db, long charId, long expectedGold, long expectedDia,
      long expectedUid, int expectedEnhance, long expectedInvCount, String label) throws Exception {
    check(scalar(db, "SELECT gold FROM game_character WHERE id=" + charId) == expectedGold,
        label + ": gold=" + expectedGold);
    check(scalar(db, "SELECT dia FROM game_character WHERE id=" + charId) == expectedDia,
        label + ": dia=" + expectedDia);
    check(
        scalar(db, "SELECT enhance_level FROM character_inventory WHERE character_id=" + charId
            + " AND item_serial=" + expectedUid) == expectedEnhance,
        label + ": equip UID=" + expectedUid + " enhance=" + expectedEnhance);
    check(
        scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=" + charId) == expectedInvCount,
        label + ": inventory count=" + expectedInvCount);
  }

  private static long heldItemCount(Database db, String tradeId) throws Exception {
    return scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='" + tradeId + "' AND state='HELD'");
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
            + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + uid
            + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0," + enhance + ")");
  }

  private static void fillEquipBag(Database db, long ownerId, int slots, long serialBase)
      throws Exception {
    for (int slot = 0; slot < slots; slot++) {
      long occupied = scalar(
          db,
          "SELECT count(*) FROM character_inventory WHERE character_id=" + ownerId
              + " AND tab=0 AND equipped=0 AND slot_index=" + slot);
      if (occupied == 0L) {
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
