// 【模块职责】定向验证装备自定义名称经邮件托管寄送、领取、退信、丢弃、UID碰撞重键与64位穿戴外观读取的完整闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 库中调用 MailService、MailEscrow、EscrowMetadataSnapshot 与 CharacterAppearanceService。
// 【线程模型与不变量】覆盖源表清理、托管快照守恒、64位序列号重键不覆盖原主装备、纯改名快照探测/清理，不触碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类，确认全部断言通过。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService.AttachmentSpec;
import org.jfzr.feature.CharacterAppearanceService;

public final class MailEscrowGivenNamePersistenceRegression {
  private static int checks;

  private MailEscrowGivenNamePersistenceRegression() {}

  public static void main(String[] args) throws Exception {
    verifyMailSendClaimAndAppearance();
    verifyMailReturnAndOrphanDiscard();
    verifyMailUidCollisionRekeyAnd64BitAppearance();
    verifyGivenNameOnlySnapshotLifecycle();
    System.out.println("PASS MailEscrowGivenNamePersistenceRegression checks=" + checks);
  }

  private static void verifyMailSendClaimAndAppearance() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mail-given-name-claim-");
    try (Database db = new Database(dir.resolve("claim.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      long uid = 6101L;
      seedNamedEquip(db, 1L, 0, uid, "霜寒斩铁剑", 1700002001L);

      var mail = new MailService(db);
      var sent = mail.sendMail(
          1L, "Bob", "寄送武器", "查收霜寒斩铁剑", 0L, 0L, 0L,
          List.of(new AttachmentSpec(0, 0, 1)));
      check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=1 "
          + "AND item_serial=" + uid) == 0L, "claim: sender given_name cleared on escrow");
      check(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + uid
          + " AND given_name='霜寒斩铁剑'") == 1L, "claim: escrow given_name captured");

      mail.claimDetailed(2L, sent.mailId());
      long restoredRow = scalar(db,
          "SELECT id FROM character_inventory WHERE character_id=2 AND item_serial=" + uid);
      check(restoredRow > 0L, "claim: recipient received item row");
      check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=2 "
          + "AND item_serial=" + uid + " AND given_name='霜寒斩铁剑' AND updated_at=1700002001")
          == 1L, "claim: recipient given_name restored");
      check(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + uid)
          == 0L, "claim: escrow given_name cleared after claim");

      equipWornItem(db, 2L, restoredRow);
      assertAppearanceGivenName(db, 2L, "霜寒斩铁剑", "claim");
    }
  }

  private static void verifyMailReturnAndOrphanDiscard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mail-given-name-return-");
    try (Database db = new Database(dir.resolve("return.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var mail = new MailService(db);
      long returnUid = 6201L;
      seedNamedEquip(db, 1L, 0, returnUid, "碎星长枪", 1700002002L);
      mail.sendMail(1L, "Bob", "退信测试", "无人领取", 0L, 0L, 0L,
          List.of(new AttachmentSpec(0, 0, 1)));

      int liquidated = TradeModels.runImmediate(db, conn -> MailEscrow.returnUnclaimedForCharacter(conn, 2L));
      check(liquidated == 1, "return: 1 unclaimed mail liquidated");
      check(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + returnUid)
          == 1L, "return: escrow given_name preserved while return mail held");
      check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE item_serial=" + returnUid)
          == 0L, "return: no premature source row before sender claims return mail");

      long returnMailId = scalar(db, "SELECT id FROM track2_mail WHERE owner=1 AND deleted=0");
      check(returnMailId > 0L, "return: sender received return mail");
      mail.claimDetailed(1L, returnMailId);
      check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=1 "
          + "AND item_serial=" + returnUid + " AND given_name='碎星长枪'") == 1L,
          "return: sender restored given_name from return mail");
      check(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + returnUid)
          == 0L, "return: escrow given_name cleared after return claim");

      verifyOrphanMailDiscard(db, mail);
    }
  }

  private static void verifyOrphanMailDiscard(Database db, MailService mail) throws Exception {
    long orphanUid = 6202L;
    seedNamedEquip(db, 1L, 1, orphanUid, "流光战斧", 1700002003L);
    mail.sendMail(1L, "Bob", "孤儿邮件", "发件人随后删除", 0L, 0L, 0L,
        List.of(new AttachmentSpec(0, 1, 1)));
    exec(db, "DELETE FROM game_character WHERE id=1");
    int liquidated = TradeModels.runImmediate(db, conn -> MailEscrow.returnUnclaimedForCharacter(conn, 2L));
    check(liquidated == 1, "orphan: 1 unclaimed mail discarded");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + orphanUid)
        == 0L, "orphan: escrow given_name discarded when sender unavailable");
    check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE item_serial=" + orphanUid)
        == 0L, "orphan: zero given_name rows left after discard");
  }

  private static void verifyMailUidCollisionRekeyAnd64BitAppearance() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mail-given-name-rekey-");
    try (Database db = new Database(dir.resolve("rekey.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      long collidingUid = 6301L;
      seedNamedEquip(db, 1L, 0, collidingUid, "霜寒斩铁剑", 1700002010L);
      long bobExistingRow = seedNamedEquip(db, 2L, 0, collidingUid, "原主圣剑", 1700002011L);

      var mail = new MailService(db);
      var sent = mail.sendMail(
          1L, "Bob", "碰撞寄送", "同低位序列号", 0L, 0L, 0L,
          List.of(new AttachmentSpec(0, 0, 1)));
      check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=1 "
          + "AND item_serial=" + collidingUid) == 0L, "rekey: Alice given_name removed on send");
      check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=2 "
          + "AND item_serial=" + collidingUid + " AND given_name='原主圣剑'") == 1L,
          "rekey: Bob existing given_name untouched on Alice send");

      mail.claimDetailed(2L, sent.mailId());
      long claimedRow = scalar(db,
          "SELECT id FROM character_inventory WHERE character_id=2 AND id<>" + bobExistingRow);
      long newUid = scalar(db,
          "SELECT ((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)) "
              + "FROM character_inventory WHERE id=" + claimedRow);
      check(claimedRow > 0L, "rekey: claimed item inserted");
      check(newUid != collidingUid && (newUid >>> 32) != 0L,
          "rekey: 64-bit non-colliding UID allocated=" + newUid);
      check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=2 "
          + "AND item_serial=" + collidingUid + " AND given_name='原主圣剑'") == 1L,
          "rekey: Bob existing given_name preserved");
      check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=2 "
          + "AND item_serial=" + newUid + " AND given_name='霜寒斩铁剑' AND updated_at=1700002010")
          == 1L, "rekey: claimed item given_name stored under 64-bit newUid");
      check(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid IN ("
          + collidingUid + "," + newUid + ")") == 0L, "rekey: escrow given_name zero after claim");

      equipWornItem(db, 2L, claimedRow);
      assertAppearanceGivenName(db, 2L, "霜寒斩铁剑", "rekey-64bit");
    }
  }

  private static void verifyGivenNameOnlySnapshotLifecycle() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-given-name-only-");
    try (Database db = new Database(dir.resolve("only.db").toString(), SoloBalance.VANILLA)) {
      try (Connection conn = db.open()) {
        EscrowMetadataSnapshot.ensureTables(conn);
        EconomyTransaction.change(conn,
            "INSERT INTO economy_escrow_given_name(item_uid,given_name,updated_at) VALUES(?,?,?)",
            6401L, "纯改名长剑", 1700002020L);
        EconomyTransaction.change(conn,
            "INSERT INTO economy_escrow_given_name(item_uid,given_name,updated_at) VALUES(?,?,?)",
            6402L, "冲突测试剑", 1700002021L);

        check(EscrowMetadataSnapshot.hasSnapshot(conn, 6401L),
            "only: hasSnapshot detects given-name-only UID");
        boolean rejected = false;
        try {
          EscrowMetadataSnapshot.rekey(conn, 6402L, 6401L);
        } catch (IllegalStateException ex) {
          rejected = ex.getMessage() != null && ex.getMessage().contains("6401");
        }
        check(rejected, "only: rekey rejects collision against given-name-only target UID");
        check(EscrowMetadataSnapshot.count(conn,
            "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=? AND given_name=?",
            6401L, "纯改名长剑") == 1L, "only: target row untouched after rejected rekey");

        EscrowMetadataSnapshot.discard(conn, 6401L);
        check(!EscrowMetadataSnapshot.hasSnapshot(conn, 6401L),
            "only: hasSnapshot false after discard");
        check(EscrowMetadataSnapshot.count(conn,
            "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=?", 6401L) == 0L,
            "only: snapshot row removed on discard");
      }
    }
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, "
          + "dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),"
          + "(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
          + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
          + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
          + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, "
          + "InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
          + "Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100, "
          + "EquipInfo_PetInfoId TEXT DEFAULT '', EquipInfo_EquipmentSetInfoId TEXT DEFAULT '', "
          + "EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value TEXT DEFAULT '')");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, "
          + "milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, "
          + "sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, "
          + "quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, "
          + "claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, "
          + "UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, "
          + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("CREATE TABLE p12_equipment_given_name (character_id INTEGER NOT NULL, "
          + "item_serial INTEGER NOT NULL, given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(character_id,item_serial))");
      initAppearanceTables(st);
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) "
          + "VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
          + "Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',"
          + "60,'RARE',1)");
      MailService.ensureSchema(conn);
    }
  }

  private static void initAppearanceTables(Statement st) throws Exception {
    st.execute("CREATE TABLE p3_worn (character_id INTEGER NOT NULL, tab INTEGER NOT NULL, "
        + "slot INTEGER NOT NULL, instance INTEGER NOT NULL, visible INTEGER NOT NULL DEFAULT 1, "
        + "PRIMARY KEY(character_id,tab,slot))");
    st.execute("CREATE TABLE p3_dye (instance INTEGER NOT NULL, channel INTEGER NOT NULL, "
        + "color INTEGER NOT NULL, PRIMARY KEY(instance,channel))");
    st.execute("CREATE TABLE p4_avatar_visibility (character_id INTEGER NOT NULL, "
        + "tab INTEGER NOT NULL, slot INTEGER NOT NULL, visible INTEGER NOT NULL, "
        + "PRIMARY KEY(character_id,tab,slot))");
    st.execute("CREATE TABLE p4_hidden_equipment (character_id INTEGER NOT NULL, "
        + "selector INTEGER NOT NULL, hidden INTEGER NOT NULL, "
        + "PRIMARY KEY(character_id,selector))");
    st.execute("CREATE TABLE p3_status_revision (character_id INTEGER PRIMARY KEY, "
        + "revision INTEGER NOT NULL DEFAULT 0)");
  }

  private static long seedNamedEquip(
      Database db, long ownerId, int slot, long uid, String givenName, long updatedAt)
      throws Exception {
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
        + "enhance_level) VALUES(" + ownerId + "," + (500 + slot) + "," + slot + ","
        + (uid & 0xFFFFFFFFL) + "," + (uid >>> 32)
        + ",'Equip_Blade_01',10,'RARE',100.0,1,0,0,7)");
    exec(db, "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
        + "VALUES(" + ownerId + "," + uid + ",'" + givenName + "'," + updatedAt + ")");
    return scalar(db, "SELECT id FROM character_inventory WHERE character_id=" + ownerId
        + " AND slot_index=" + slot + " AND item_serial=" + (uid & 0xFFFFFFFFL));
  }

  private static void equipWornItem(Database db, long ownerId, long rowId) throws Exception {
    exec(db, "UPDATE character_inventory SET equipped=1 WHERE id=" + rowId
        + " AND character_id=" + ownerId);
    exec(db, "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) "
        + "VALUES(" + ownerId + ",1,1," + rowId + ",1)");
  }

  private static void assertAppearanceGivenName(
      Database db, long ownerId, String expected, String phase) throws Exception {
    var appearance = new CharacterAppearanceService();
    var snap = appearance.snapshot(db, ownerId);
    check(snap.displayedParts().size() == 1, phase + ": appearance snapshot has 1 worn part");
    var part = snap.displayedParts().get(0);
    check(expected.equals(part.givenName()), phase + ": DisplayedPart.givenName matches");
    @SuppressWarnings("unchecked")
    Map<String, Object> renderVal = (Map<String, Object>) part.toRenderInfoEntry().get("Value");
    check(expected.equals(renderVal.get("GivenName")),
        phase + ": toRenderInfoEntry GivenName matches");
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
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }
}
