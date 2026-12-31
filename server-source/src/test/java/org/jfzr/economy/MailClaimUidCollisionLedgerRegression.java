// 【模块职责】定向回归验证领件发生 UID 碰撞重分配时账本中转平账与 economy_uid_split 谱系写入。
// 【上游入口与下游输出】独立运行，在隔离 SQLite 库上验证 MailService、MailEscrow、OrdinaryMailJournal 与 UnifiedGameLedgerRepository。
// 【线程模型与不变量】覆盖碰撞单件、无碰撞单件、混合多附件与未入账系统邮件四类场景，严格校验双边平衡、同对同 UID 与全表外键约束。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整领件重分配或账本记账逻辑后运行本类、TradeFullBagMailUidCollisionRegression、PhaseDEconomyRegression 与 ZenithLedgerRegression。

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
import org.jfzr.economy.TradeModels.EscrowedItemSpec;

public final class MailClaimUidCollisionLedgerRegression {
  private static final long SPLIT_UID_BASE = 0x5000000000000001L;
  private static final long PROBE_COLLIDING_UID = 17_592_186_074_999L;
  private static int checks;

  private MailClaimUidCollisionLedgerRegression() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS MailClaimUidCollisionLedgerRegression checks=" + checks);
  }

  public static void runAll() throws Exception {
    testCollidingEscrowedMailClaimRemapsLedgerAndWritesSplitLineage();
    testNonCollidingEscrowedMailClaimUsesSingleTransferWithoutSplit();
    testMixedMultiAttachmentMailClaimHandlesEachItemIndependently();
    testUnbookedSystemMailCollisionSkipsClaimLedger();
  }

  private static void testCollidingEscrowedMailClaimRemapsLedgerAndWritesSplitLineage()
      throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mail-claim-uid-collide-");
    try (Database db = new Database(dir.resolve("collide.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var mail = new MailService(db);

      seedEquip(db, 2L, 0, PROBE_COLLIDING_UID, 7);
      var sent = mail.sendMail(
          2L, "Alice", "CollideMail", "Escrowed item with colliding UID",
          0L, 0L, 0L, List.of(new AttachmentSpec(0, 0, 1)));
      seedEquip(db, 1L, 0, PROBE_COLLIDING_UID, 3);

      var claimed = mail.claimDetailed(1L, sent.mailId());
      check(claimed.grants().size() == 1, "collide: 1 inventory grant returned");

      long newUid = scalar(
          db, "SELECT item_uid FROM mail_attachments WHERE mail_id=" + sent.mailId());
      check(newUid != PROBE_COLLIDING_UID && newUid >= SPLIT_UID_BASE,
          "collide: attachment reallocated to split UID");
      check(inventoryCountByUid(db, 1L, PROBE_COLLIDING_UID) == 1L,
          "collide: recipient existing colliding item preserved");
      check(inventoryCountByUid(db, 1L, newUid) == 1L,
          "collide: claimed item persisted under new UID in inventory");

      String escrow = "escrow:mail:1:" + sent.mailId();
      long claimTxId = scalar(
          db, "SELECT tx_id FROM economy_ledger_tx WHERE request_key='ordinary-mail:claim:1:"
              + sent.mailId() + "' AND reason_opcode=12438");
      check(claimTxId > 0L, "collide: 0x3096 claim tx recorded");
      verifyRemappedLedger(db, claimTxId, escrow, "character:1", "ITEM:Equip_Blade_01",
          PROBE_COLLIDING_UID, newUid, 1);
      check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE tx_id=" + claimTxId) == 4L,
          "collide: 2 pairs (4 rows) written for remapped item");
      check(scalar(db, "SELECT count(*) FROM economy_uid_split") == 1L,
          "collide: exactly 1 split lineage row");
      auditLedger(db, "collide");
    }
  }

  private static void testNonCollidingEscrowedMailClaimUsesSingleTransferWithoutSplit()
      throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mail-claim-uid-clean-");
    try (Database db = new Database(dir.resolve("clean.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var mail = new MailService(db);

      long origUid = 9001L;
      seedEquip(db, 2L, 0, origUid, 5);
      var sent = mail.sendMail(
          2L, "Alice", "CleanMail", "No UID collision",
          0L, 0L, 0L, List.of(new AttachmentSpec(0, 0, 1)));
      mail.claimDetailed(1L, sent.mailId());

      check(inventoryCountByUid(db, 1L, origUid) == 1L, "clean: original UID restored to inventory");
      long claimTxId = scalar(
          db, "SELECT tx_id FROM economy_ledger_tx WHERE request_key='ordinary-mail:claim:1:"
              + sent.mailId() + "' AND reason_opcode=12438");
      check(claimTxId > 0L, "clean: 0x3096 claim tx recorded");
      check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE tx_id=" + claimTxId) == 2L,
          "clean: single pair (2 rows) for non-colliding claim");
      check(scalar(db,
          "SELECT count(*) FROM economy_double_entry_journal WHERE tx_id=" + claimTxId
              + " AND source_account='escrow:mail:1:" + sent.mailId()
              + "' AND sink_account='character:1' AND item_uid=" + origUid + " AND side=1") == 1L,
          "clean: direct escrow->character credit with original UID");
      check(scalar(db, "SELECT count(*) FROM economy_uid_split") == 0L,
          "clean: zero rows in economy_uid_split");
      check(scalar(db,
          "SELECT count(*) FROM economy_system_account WHERE account='system:uid_remap'") == 0L,
          "clean: system:uid_remap untouched");
      auditLedger(db, "clean");
    }
  }

  private static void testMixedMultiAttachmentMailClaimHandlesEachItemIndependently()
      throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mail-claim-uid-mixed-");
    try (Database db = new Database(dir.resolve("mixed.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var mail = new MailService(db);

      long collideUid = 8101L;
      long cleanUid = 8102L;
      seedEquip(db, 2L, 0, collideUid, 4);
      seedEquip(db, 2L, 1, cleanUid, 6);
      var sent = mail.sendMail(
          2L, "Alice", "MixedMail", "One colliding and one clean attachment",
          0L, 0L, 0L, List.of(new AttachmentSpec(0, 0, 1), new AttachmentSpec(0, 1, 1)));
      seedEquip(db, 1L, 0, collideUid, 2);

      var claimed = mail.claimDetailed(1L, sent.mailId());
      check(claimed.grants().size() == 2, "mixed: 2 inventory grants returned");

      long newUid = scalar(
          db, "SELECT item_uid FROM mail_attachments WHERE mail_id=" + sent.mailId()
              + " AND item_uid<>" + cleanUid);
      check(newUid != collideUid && newUid >= SPLIT_UID_BASE,
          "mixed: colliding attachment reallocated");
      check(inventoryCountByUid(db, 1L, newUid) == 1L
          && inventoryCountByUid(db, 1L, cleanUid) == 1L,
          "mixed: both newUid and cleanUid present in recipient inventory");

      String escrow = "escrow:mail:1:" + sent.mailId();
      long claimTxId = scalar(
          db, "SELECT tx_id FROM economy_ledger_tx WHERE request_key='ordinary-mail:claim:1:"
              + sent.mailId() + "' AND reason_opcode=12438");
      verifyRemappedLedger(db, claimTxId, escrow, "character:1", "ITEM:Equip_Blade_01",
          collideUid, newUid, 1);
      check(scalar(db,
          "SELECT count(*) FROM economy_double_entry_journal WHERE tx_id=" + claimTxId
              + " AND source_account='" + escrow + "' AND sink_account='character:1'"
              + " AND item_uid=" + cleanUid + " AND side=1") == 1L,
          "mixed: non-colliding attachment transferred directly with original UID");
      check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE tx_id=" + claimTxId) == 6L,
          "mixed: 3 pairs (6 rows) total for 1 remapped + 1 direct item");
      check(scalar(db, "SELECT count(*) FROM economy_uid_split") == 1L,
          "mixed: only colliding item recorded in economy_uid_split");
      auditLedger(db, "mixed");
    }
  }

  private static void testUnbookedSystemMailCollisionSkipsClaimLedger() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mail-claim-uid-unbooked-");
    try (Database db = new Database(dir.resolve("unbooked.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var mail = new MailService(db);

      long collideUid = 8201L;
      seedEquip(db, 1L, 0, collideUid, 1);
      long mailId;
      try (Connection conn = db.open()) {
        EscrowedItemSpec spec = new EscrowedItemSpec(
            collideUid, collideUid, "Equip_Blade_01", 10L, "RARE", 100.0, 1, 8, null, 0, 0);
        mailId = MailService.deliverEscrowedItem(
            conn, 1L, "sys-unbooked-collide", "SysMail", "No escrow proof",
            0, 0L, 0L, "System", "SYSTEM", spec);
      }

      mail.claimDetailed(1L, mailId);
      long newUid = scalar(db, "SELECT item_uid FROM mail_attachments WHERE mail_id=" + mailId);
      check(newUid != collideUid && newUid >= SPLIT_UID_BASE,
          "unbooked: colliding system mail reallocated UID");
      check(inventoryCountByUid(db, 1L, newUid) == 1L,
          "unbooked: reallocated UID inserted into inventory");
      check(scalar(db, "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name='economy_ledger_tx'") == 0L,
          "unbooked: no ledger tables or 0x3096 postings created without escrow proof");
    }
  }

  private static void verifyRemappedLedger(
      Database db, long claimTxId, String escrow, String owner, String asset,
      long oldUid, long newUid, int units) throws Exception {
    check(scalar(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account='" + escrow + "' AND side=1 THEN delta_amount "
            + "WHEN source_account='" + escrow + "' AND side=-1 THEN delta_amount ELSE 0 END),0) "
            + "FROM economy_double_entry_journal WHERE item_uid=" + oldUid) == 0L,
        "escrow net balance for oldUid is 0");
    check(scalar(db,
        "SELECT balance FROM economy_system_account WHERE account='system:uid_remap' AND asset='" + asset + "'") == 0L,
        "system:uid_remap balance returned to 0");
    check(scalar(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account='system:uid_remap' AND side=1 THEN delta_amount "
            + "WHEN source_account='system:uid_remap' AND side=-1 THEN delta_amount ELSE 0 END),0) "
            + "FROM economy_double_entry_journal WHERE tx_id=" + claimTxId) == 0L,
        "system:uid_remap journal net flow is 0");
    check(scalar(db,
        "SELECT count(*) FROM economy_double_entry_journal WHERE tx_id=" + claimTxId
            + " AND source_account='system:uid_remap' AND sink_account='" + owner
            + "' AND asset_type='" + asset + "' AND item_uid=" + newUid
            + " AND delta_amount=" + units + " AND side=1") == 1L,
        "owner credited with newUid in 0x3096");
    check(scalar(db,
        "SELECT count(*) FROM economy_double_entry_journal WHERE tx_id=" + claimTxId
            + " AND sink_account='" + owner + "' AND item_uid=" + oldUid) == 0L,
        "owner never credited with oldUid in 0x3096");
    check(scalar(db,
        "SELECT count(*) FROM economy_uid_split WHERE child_uid=" + newUid
            + " AND parent_uid=" + oldUid + " AND tx_id=" + claimTxId
            + " AND units=" + units) == 1L,
        "economy_uid_split lineage row matches (newUid, oldUid, claimTxId, units)");
  }

  private static void auditLedger(Database db, String tag) throws Exception {
    check(scalar(db, """
        SELECT count(*) FROM (
          SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
          HAVING count(*)<>2 OR sum(delta_amount)<>0 OR count(DISTINCT asset_type)<>1
            OR count(DISTINCT item_uid)<>1 OR count(DISTINCT source_account)<>1
            OR count(DISTINCT sink_account)<>1 OR sum(side)<>0
        )
        """) == 0L, tag + ": balanced journal pairs with matching item_uid");
    check(scalar(db, "SELECT count(*) FROM pragma_foreign_key_check") == 0L,
        tag + ": zero foreign key violations");
    check(scalar(db, """
        SELECT count(*) FROM (
          SELECT coalesce(nullif((coalesce(item_serial_hi,0)<<32) | (item_serial & 4294967295),0),id) uid
          FROM character_inventory
          GROUP BY uid HAVING count(*)<>1 OR uid=0
        )
        """) == 0L, tag + ": inventory UID uniqueness");
    check(scalar(db, """
        SELECT count(*) FROM economy_ledger_tx t
        WHERE NOT EXISTS(SELECT 1 FROM economy_double_entry_journal j WHERE j.tx_id=t.tx_id)
        """) == 0L, tag + ": no empty ledger transactions");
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
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      MailService.ensureSchema(conn);
    }
    TradeTransactionService.installSchema(db);
  }

  private static void seedEquip(Database db, long ownerId, int slot, long uid, int enhance)
      throws Exception {
    long lo = uid & 0xFFFFFFFFL;
    long hi = uid >>> 32;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
              + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + lo + "," + hi
              + ",'Equip_Blade_01',10,'RARE',100.0,1,0,0," + enhance + ")");
    }
  }

  private static long inventoryCountByUid(Database db, long ownerId, long uid) throws Exception {
    return scalar(
        db,
        "SELECT count(*) FROM character_inventory WHERE character_id=" + ownerId
            + " AND ((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295))=" + uid);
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
