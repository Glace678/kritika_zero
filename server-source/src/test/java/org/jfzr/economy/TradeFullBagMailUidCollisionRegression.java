// 【模块职责】定向回归验证满包交易退邮时与在途邮件托管发生 UID 碰撞的原子重分配与三条退回路径。
// 【上游入口与下游输出】独立运行或由 PhaseDEconomyRegression 调用，在隔离 SQLite 库上验证 TradeModels/TradeSettlement/TradeTransactionService。
// 【线程模型与不变量】覆盖 cancelTrade、expireStaleSessions、recoverPendingEscrows、无冲突保原 UID 与缺表兼容，不碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整退邮或 UID 避让逻辑后运行本类、PhaseDEconomyRegression 与 ZenithLedgerRegression。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService.AttachmentSpec;

public final class TradeFullBagMailUidCollisionRegression {
  private static final long SPLIT_UID_BASE = 0x5000000000000001L;
  private static final long COLLIDING_UID = 7001L;
  private static int checks;

  private TradeFullBagMailUidCollisionRegression() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS TradeFullBagMailUidCollisionRegression checks=" + checks);
  }

  public static void runAll() throws Exception {
    testFullBagMailUidCollision("cancel");
    testFullBagMailUidCollision("expire");
    testFullBagMailUidCollision("recover");
    testNoCollisionPreservesOriginalUid();
    testMissingMailAttachmentsTableReturnsFalse();
  }

  private static void testFullBagMailUidCollision(String mode) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-mail-uid-" + mode + "-");
    try (Database db = new Database(dir.resolve(mode + ".db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
      var mail = new MailService(db);

      // 1. Alice escrows UID=7001 equipment into face-to-face trade.
      seedEquip(db, 1L, 0, COLLIDING_UID, 9);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      var escrowed = trade.putItem(1L, tradeId, 0, 0, 1, COLLIDING_UID);
      check(escrowed.itemUid() == COLLIDING_UID, mode + ": escrowed item kept original UID");

      // 2. Upstream duplicate serial allocates another UID=7001 item and delivers it into mail_attachments(HELD).
      seedEquip(db, 3L, 0, COLLIDING_UID, 5);
      var existingMail =
          mail.sendMail(
              3L, "Alice", "ExistingHeldMail", "Same UID in mail", 0L, 0L, 0L,
              List.of(new AttachmentSpec(0, 0, 1)));
      check(
          scalar(db, "SELECT count(*) FROM mail_attachments WHERE item_uid=7001 AND state='HELD'") == 1L,
          mode + ": colliding mail attachment held");

      // 3. Fill all 60 slots in Alice's equipment tab so restoreEscrowedItem hits RewardInventory.Full.
      fillEquipBag(db, 1L, 60, 80000L);

      // 4. Execute the refund path under test.
      triggerRefund(db, trade, tradeId, mode);

      // 5. Verify trade_sessions, trade_escrow_items, and mail_attachments states.
      verifyRefundState(db, mail, tradeId, existingMail.mailId(), mode);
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
    var second = TradeTransactionService.recoverPendingEscrows(db);
    check(second.sessionsRolledBack() == 0 && second.itemsReturned() == 0,
        "recover: idempotent second recovery");
  }

  private static void verifyRefundState(
      Database db, MailService mail, String tradeId, long existingMailId, String mode)
      throws Exception {
    check(
        "ROLLED_BACK".equals(queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='" + tradeId + "'")),
        mode + ": trade_sessions status ROLLED_BACK");
    check(
        scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='" + tradeId + "' AND state='HELD'") == 0L,
        mode + ": zero HELD rows in trade_escrow_items");
    check(
        scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='" + tradeId + "' AND state='RETURNED'") == 1L,
        mode + ": 1 RETURNED row in trade_escrow_items");
    long newUid = scalar(db, "SELECT item_uid FROM trade_escrow_items WHERE trade_id='" + tradeId + "'");
    check(newUid >= SPLIT_UID_BASE, mode + ": reallocated item_uid in SPLIT_UID_BASE range");
    check(
        scalar(db, "SELECT count(*) FROM mail_attachments WHERE state='HELD'") == 2L,
        mode + ": both original and refunded mail attachments HELD");
    check(
        scalar(db, "SELECT count(*) FROM mail_attachments WHERE item_uid=7001 AND state='HELD'") == 1L,
        mode + ": original UID=7001 mail attachment intact");
    check(
        scalar(db, "SELECT count(*) FROM mail_attachments WHERE item_uid=" + newUid + " AND state='HELD'") == 1L,
        mode + ": refunded mail attachment stored with new UID");

    System.out.println(
        "[EVIDENCE:" + mode + "] trade_sessions.status=ROLLED_BACK"
            + " trade_escrow_items(RETURNED,item_uid=" + newUid + ")"
            + " mail_attachments(HELD)=[7001," + newUid + "]");

    // Clear 1 slot, claim original mail; clear 1 more slot, claim refunded trade mail.
    var inbox = mail.listDetailed(1L);
    check(inbox.size() == 2, mode + ": Alice sees both mails in inbox");
    long refundMailId = inbox.stream()
        .mapToLong(item -> item.message().id())
        .filter(id -> id != existingMailId)
        .findFirst()
        .orElseThrow();
    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=0 AND slot_index=0");
    mail.claimDetailed(1L, existingMailId);
    check(
        scalar(db, "SELECT enhance_level FROM character_inventory WHERE character_id=1 AND item_serial=7001") == 5L,
        mode + ": original mail claimed intact");

    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=0 AND slot_index=1");
    mail.claimDetailed(1L, refundMailId);
    long restoredEnhance =
        scalar(
            db,
            "SELECT enhance_level FROM character_inventory WHERE character_id=1 "
                + "AND ((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295))=" + newUid);
    check(restoredEnhance == 9L, mode + ": refunded trade mail claimed with reallocated UID and enhance intact");
    check(
        scalar(db, "SELECT count(*) FROM mail_attachments WHERE state='HELD'") == 0L,
        mode + ": all mail attachments claimed");
  }

  private static void testNoCollisionPreservesOriginalUid() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-mail-uid-nocollide-");
    try (Database db = new Database(dir.resolve("nocollide.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
      var mail = new MailService(db);

      // 1. Full-bag refund with NO mail UID collision keeps original UID=7002.
      seedEquip(db, 1L, 0, 7002L, 6);
      var s1 = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, s1.tradeId(), 0, 0, 1, 7002L);
      fillEquipBag(db, 1L, 60, 90000L);
      trade.cancelTrade(1L, s1.tradeId());
      check(
          scalar(db, "SELECT item_uid FROM trade_escrow_items WHERE trade_id='" + s1.tradeId() + "'") == 7002L,
          "no-collision full-bag refund preserved escrow item_uid=7002");
      var inbox = mail.listDetailed(1L);
      check(
          inbox.size() == 1 && inbox.getFirst().attachments().size() == 1
              && inbox.getFirst().attachments().getFirst().itemUid() == 7002L,
          "no-collision full-bag mail attachment preserved item_uid=7002");

      // 2. Non-full-bag refund with NO inventory collision keeps original UID=7003.
      exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=0");
      seedEquip(db, 1L, 0, 7003L, 4);
      var s2 = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, s2.tradeId(), 0, 0, 1, 7003L);
      trade.cancelTrade(1L, s2.tradeId());
      check(
          scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_serial=7003") == 1L,
          "no-collision inventory refund preserved item_uid=7003");
    }
  }

  private static void testMissingMailAttachmentsTableReturnsFalse() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-mail-missing-table-");
    try (Database db = new Database(dir.resolve("minimal.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      check(!TradeModels.mailHasHeldUid(conn, COLLIDING_UID),
          "mailHasHeldUid returns false when mail_attachments table does not exist");
    }
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60),(3,'Carol',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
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
      if (scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=" + ownerId
          + " AND tab=0 AND equipped=0 AND slot_index=" + slot) == 0L) {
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
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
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
