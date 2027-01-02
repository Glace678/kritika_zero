// 【模块职责】验证装备图鉴登记的软删角色拦截、非空非负槽位、穿戴反连接、6 表托管核验与精简库降级契约。
// 【上下游】通过 Phase9WireEquipmentCollections 驱动 EquipmentCollectionSupport 与 StockIdentity 协同校验。
// 【线程模型与不变量】使用隔离临时 SQLite 与合成 SDB XML；越权路径均抛 IllegalArgumentException 且零脏写，不消耗背包。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py，并同步复测 L149CollectionCacheAndSlotTest。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.CollectionPassiveService.Category;
import org.jfzr.feature.EquipmentCollectionSupport.MilestoneRule;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9WireEquipmentCollections;

public final class L149EquipmentCollectionAuthorityTest {
  private static int assertions;

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private L149EquipmentCollectionAuthorityTest() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L149 authority assertion failed: " + label);
    }
    assertions++;
  }

  private static void expectRejected(ThrowingAction action, String label) {
    boolean rejected = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      rejected = true;
    } catch (Exception other) {
      throw new AssertionError(label + " threw unexpected exception: " + other, other);
    }
    check(rejected, label);
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar row exists: " + sql);
      return rs.getLong(1);
    }
  }

  private static Path prepareResources(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    String[] ids = {
      "SoftDel", "SlotNull", "SlotNeg", "SlotZero", "SlotPos", "WornEquip", "WornP3",
      "CustAuctionEscrow", "CustAuctionActive", "CustAuctionCancelled",
      "CustMailHeld", "CustMailClaimed", "CustTradeHeld", "CustTradeReleased",
      "CustSalvage", "CustMerchantFull", "CustMerchantPartial",
      "DualCopy", "ExpFuture", "ExpPast", "ExpMalformed", "MinimalFree", "MinimalLocked"
    };
    var xml = new StringBuilder("<allm><Collections>\n");
    for (String id : ids) {
      xml.append("  <item><Id value=\"Col_").append(id).append("\"/>")
          .append("<TargetItemIds><item value=\"Item_").append(id).append("\"/></TargetItemIds>")
          .append("<RewardStatus><item><key value=\"AttackPower\"/><value value=\"5.0\"/>")
          .append("</item></RewardStatus></item>\n");
    }
    xml.append("</Collections></allm>\n");
    Files.writeString(dbDir.resolve("PetCollectionInfo_CN.xml"), xml.toString());
    return root;
  }

  private static void seedFullSchema(Database db) throws Exception {
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(db, "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
        + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
        + " gold INTEGER NOT NULL DEFAULT 50000, delete_at TEXT)");
    execSql(db, "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL DEFAULT 1,"
        + " slot_index INTEGER, tab INTEGER NOT NULL DEFAULT 0,"
        + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
        + " item_row_id INTEGER NOT NULL DEFAULT 1, item_id TEXT NOT NULL,"
        + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER DEFAULT 0,"
        + " expire_time TEXT)");
    execSql(db, "CREATE TABLE p4_account_collection (account_id INTEGER NOT NULL,"
        + " category TEXT NOT NULL, collection_id TEXT NOT NULL,"
        + " PRIMARY KEY(account_id,category,collection_id))");
    execSql(db, "CREATE TABLE character_equipment (character_id INTEGER NOT NULL,"
        + " slot TEXT NOT NULL, equip_id INTEGER NOT NULL, instance_id INTEGER,"
        + " PRIMARY KEY(character_id,slot))");
    execSql(db, "CREATE TABLE p3_worn (character_id INTEGER NOT NULL, tab INTEGER NOT NULL,"
        + " slot INTEGER NOT NULL, instance INTEGER NOT NULL UNIQUE,"
        + " PRIMARY KEY(character_id,tab,slot))");
    execSql(db, "CREATE TABLE economy_auction_escrow (oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
    execSql(db, "CREATE TABLE auction_listings (listing_id INTEGER PRIMARY KEY, status TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    execSql(db, "CREATE TABLE mail_attachments (attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    execSql(db, "CREATE TABLE trade_escrow_items (escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    execSql(db, "CREATE TABLE p14_salvage_recovery (ticket INTEGER PRIMARY KEY, item_serial INTEGER NOT NULL, item_serial_hi INTEGER)");
    execSql(db, "CREATE TABLE track2_merchant_sale (id INTEGER PRIMARY KEY, was_full INTEGER NOT NULL, serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL)");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account VALUES (1,'alice')");
    execSql(db, "INSERT INTO game_character VALUES (101,1,'ActiveHero',60,50000,NULL)");
    execSql(db, "INSERT INTO game_character VALUES (102,1,'DeletedHero',60,50000,'2026-01-01 00:00:00')");
  }

  private static void insertItem(
      Database db, long id, long charId, Integer slotIndex, long uid, String itemId, String expire)
      throws Exception {
    long hi = uid >>> 32;
    long lo = uid & 0xFFFFFFFFL;
    String slotVal = slotIndex == null ? "NULL" : String.valueOf(slotIndex);
    String expVal = expire == null ? "NULL" : "'" + expire + "'";
    execSql(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,tab,"
        + "item_serial,item_serial_hi,item_id,stack_count,equipped,expire_time) VALUES("
        + id + "," + charId + ",1," + slotVal + ",0," + lo + "," + hi + ",'" + itemId
        + "',1,0," + expVal + ")");
  }

  private static void testSoftDeletedCharacterRejected(Database db, String root) throws Exception {
    insertItem(db, 1L, 102L, 0, 0x0001_00000001L, "Item_SoftDel", null);
    MilestoneRule rule = new MilestoneRule("ms_1", 1, "Reward_Box", 3);
    expectRejected(
        () -> Phase9WireEquipmentCollections.registerEntry(db, root, 102L, Category.PET, "Col_SoftDel"),
        "soft-deleted character registerEntry rejected");
    expectRejected(
        () -> Phase9WireEquipmentCollections.registerEntryAndClaimMilestones(
            db, root, 102L, Category.PET, "Col_SoftDel", List.of(rule), 1000L),
        "soft-deleted character registerEntryAndClaimMilestones rejected");
    expectRejected(
        () -> Phase9WireEquipmentCollections.claimMilestone(db, root, 102L, Category.PET, rule, 1000L),
        "soft-deleted character claimMilestone rejected");
    check(scalar(db, "SELECT count(*) FROM p4_account_collection") == 0, "soft-delete writes 0 collection rows");
    check(scalar(db, "SELECT count(*) FROM p9_collection_milestone_claim") == 0,
        "soft-delete writes 0 milestone claim rows");
    check(scalar(db, "SELECT count(*) FROM p9_goods") == 0, "soft-delete writes 0 p9_goods rows");
  }

  private static void testSlotGuards(Database db, String root) throws Exception {
    insertItem(db, 10L, 101L, null, 0x0001_00000010L, "Item_SlotNull", null);
    insertItem(db, 11L, 101L, -1, 0x0001_00000011L, "Item_SlotNeg", null);
    insertItem(db, 12L, 101L, 0, 0x0001_00000012L, "Item_SlotZero", null);
    insertItem(db, 13L, 101L, 3, 0x0001_00000013L, "Item_SlotPos", null);

    expectRejected(
        () -> Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Col_SlotNull"),
        "NULL slot_index rejected");
    expectRejected(
        () -> Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Col_SlotNeg"),
        "negative slot_index (-1) rejected");
    check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE collection_id IN ('Col_SlotNull','Col_SlotNeg')") == 0,
        "rejected slots write 0 rows");

    Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Col_SlotZero");
    Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Col_SlotPos");
    check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE collection_id IN ('Col_SlotZero','Col_SlotPos')") == 2,
        "slot_index 0 and positive accepted");
  }

  private static void testWornAntiJoins(Database db, String root) throws Exception {
    insertItem(db, 20L, 101L, 1, 0x0001_00000020L, "Item_WornEquip", null);
    insertItem(db, 21L, 101L, 2, 0x0001_00000021L, "Item_WornP3", null);
    execSql(db, "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) VALUES(101,'WEAPON',500,20)");
    execSql(db, "INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES(101,1,0,21)");

    expectRejected(
        () -> Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Col_WornEquip"),
        "character_equipment instance_id rejected even when equipped=0");
    expectRejected(
        () -> Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Col_WornP3"),
        "p3_worn instance rejected even when equipped=0");
    check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE collection_id IN ('Col_WornEquip','Col_WornP3')") == 0,
        "worn items write 0 collection rows");
  }

  private static void testCustodyLockTablesAndDualCopy(Database db, String root) throws Exception {
    long u1 = 0x0002_80000001L, u2 = 0x0002_80000002L, u3 = 0x0002_80000003L;
    long u4 = 0x0002_80000004L, u5 = 0x0002_80000005L, u6 = 0x0002_80000006L;
    long u7 = 0x0002_80000007L, u8 = 0x0002_80000008L, u9 = 0x0002_80000009L;
    long u10 = 0x0002_8000000AL, u11 = 0x0002_8000000BL, u12 = 0x0002_8000000CL;
    insertItem(db, 31L, 101L, 0, u1, "Item_CustAuctionEscrow", null);
    insertItem(db, 32L, 101L, 1, u2, "Item_CustAuctionActive", null);
    insertItem(db, 33L, 101L, 2, u3, "Item_CustAuctionCancelled", null);
    insertItem(db, 34L, 101L, 3, u4, "Item_CustMailHeld", null);
    insertItem(db, 35L, 101L, 4, u5, "Item_CustMailClaimed", null);
    insertItem(db, 36L, 101L, 5, u6, "Item_CustTradeHeld", null);
    insertItem(db, 37L, 101L, 6, u7, "Item_CustTradeReleased", null);
    insertItem(db, 38L, 101L, 7, u8, "Item_CustSalvage", null);
    insertItem(db, 39L, 101L, 8, u9, "Item_CustMerchantFull", null);
    insertItem(db, 40L, 101L, 9, u10, "Item_CustMerchantPartial", null);
    insertItem(db, 41L, 101L, 10, u11, "Item_DualCopy", null);
    insertItem(db, 42L, 101L, 11, u12, "Item_DualCopy", null);

    execSql(db, "INSERT INTO economy_auction_escrow VALUES(1," + u1 + ")");
    execSql(db, "INSERT INTO auction_listings VALUES(1,'ACTIVE'," + u2 + ")");
    execSql(db, "INSERT INTO auction_listings VALUES(2,'CANCELLED'," + u3 + ")");
    execSql(db, "INSERT INTO mail_attachments VALUES(1,'HELD'," + u4 + ")");
    execSql(db, "INSERT INTO mail_attachments VALUES(2,'CLAIMED'," + u5 + ")");
    execSql(db, "INSERT INTO trade_escrow_items VALUES(1,'HELD'," + u6 + ")");
    execSql(db, "INSERT INTO trade_escrow_items VALUES(2,'RELEASED'," + u7 + ")");
    execSql(db, "INSERT INTO p14_salvage_recovery VALUES(1," + (u8 & 0xFFFFFFFFL) + "," + (u8 >>> 32) + ")");
    execSql(db, "INSERT INTO track2_merchant_sale VALUES(1,1," + (u9 & 0xFFFFFFFFL) + "," + (u9 >>> 32) + ")");
    execSql(db, "INSERT INTO track2_merchant_sale VALUES(2,0," + (u10 & 0xFFFFFFFFL) + "," + (u10 >>> 32) + ")");
    execSql(db, "INSERT INTO trade_escrow_items VALUES(3,'HELD'," + u11 + ")");

    for (String locked : List.of("Col_CustAuctionEscrow", "Col_CustAuctionActive", "Col_CustMailHeld",
        "Col_CustTradeHeld", "Col_CustSalvage", "Col_CustMerchantFull")) {
      expectRejected(
          () -> Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, locked),
          locked + " active custody rejected");
    }
    for (String allowed : List.of("Col_CustAuctionCancelled", "Col_CustMailClaimed",
        "Col_CustTradeReleased", "Col_CustMerchantPartial", "Col_DualCopy")) {
      Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, allowed);
    }
    check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE collection_id='Col_DualCopy'") == 1,
        "dual copy with one free bag copy allowed");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=42") == 1,
        "registration preserves non-consuming inventory row");
  }

  private static void testExpireTimeContract(Database db, String root) throws Exception {
    insertItem(db, 50L, 101L, 0, 0x0003_00000001L, "Item_ExpFuture", "2099-12-31 23:59:59");
    insertItem(db, 51L, 101L, 1, 0x0003_00000002L, "Item_ExpPast", "2000-01-01 00:00:00");
    insertItem(db, 52L, 101L, 2, 0x0003_00000003L, "Item_ExpMalformed", "not-a-timestamp");

    Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Col_ExpFuture");
    expectRejected(
        () -> Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Col_ExpPast"),
        "expired expire_time rejected");
    expectRejected(
        () -> Phase9WireEquipmentCollections.registerEntry(db, root, 101L, Category.PET, "Col_ExpMalformed"),
        "malformed expire_time rejected");
    check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE collection_id='Col_ExpFuture'") == 1,
        "future expire_time accepted");
  }

  private static void testMinimalSchemaFallback(Path tmpDir, String root) throws Exception {
    String dbPath = tmpDir.resolve("minimal.db").toString();
    try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      execSql(db, "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL)");
      execSql(db, "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " character_id INTEGER NOT NULL, item_id TEXT NOT NULL,"
          + " stack_count INTEGER NOT NULL DEFAULT 1, slot_index INTEGER DEFAULT 0,"
          + " equipped INTEGER DEFAULT 0)");
      execSql(db, "CREATE TABLE p4_account_collection (account_id INTEGER NOT NULL,"
          + " category TEXT NOT NULL, collection_id TEXT NOT NULL,"
          + " PRIMARY KEY(account_id,category,collection_id))");
      execSql(db, "INSERT INTO game_character VALUES (201, 2)");
      execSql(db, "INSERT INTO character_inventory(id,character_id,item_id,stack_count,slot_index,equipped)"
          + " VALUES (1,201,'Item_MinimalFree',1,0,0), (2,201,'Item_MinimalLocked',1,1,0)");

      Phase9WireEquipmentCollections.registerEntry(db, root, 201L, Category.PET, "Col_MinimalFree");
      check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE account_id=2 AND collection_id='Col_MinimalFree'") == 1,
          "minimal schema without delete_at/serial/custody tables succeeds");

      execSql(db, "CREATE TABLE trade_escrow_items (escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      execSql(db, "INSERT INTO trade_escrow_items VALUES (1, 'HELD', 2)");
      expectRejected(
          () -> Phase9WireEquipmentCollections.registerEntry(db, root, 201L, Category.PET, "Col_MinimalLocked"),
          "minimal schema fallback excludes active trade_escrow_items");
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l149-equip-collection-authority-");
    try {
      Path resRoot = prepareResources(tmpDir.resolve("res"));
      String dbPath = tmpDir.resolve("full.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedFullSchema(db);
        testSoftDeletedCharacterRejected(db, resRoot.toString());
        testSlotGuards(db, resRoot.toString());
        testWornAntiJoins(db, resRoot.toString());
        testCustodyLockTablesAndDualCopy(db, resRoot.toString());
        testExpireTimeContract(db, resRoot.toString());
      }
      testMinimalSchemaFallback(tmpDir, resRoot.toString());
      System.out.println("PASS L149EquipmentCollectionAuthorityTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
