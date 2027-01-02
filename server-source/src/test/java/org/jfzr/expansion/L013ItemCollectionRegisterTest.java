// 【模块职责】验证 L013 0xE990 图鉴登记的伪造槽位拒绝、锁/强化门槛校验、原子消耗、跨号防复用、缓存失效与事务回滚。
// 【上下游】直接测试 L013ItemCollectionRegisterHandler 与 L013ItemEligibilityValidator，运行于隔离临时 SQLite 库。
// 【线程模型与不变量】单线程按场景验证；任何失败路径均不得出现装备扣减与图鉴落盘不一致的半状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l013.L013ItemCollectionRegisterHandler;
import org.jfzr.expansion.l013.L013ItemCollectionRegisterHandler.RegisterResult;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.EquipmentCollectionSupport.MilestoneRule;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class L013ItemCollectionRegisterTest {
  private static int assertions;

  private L013ItemCollectionRegisterTest() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L013 assertion failed: " + label);
    }
    assertions++;
  }

  private static Packet wire0xE990(
      String collectionId, String w1, String w2, String w3, int tab, int slot) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == 0xE990)
            .findFirst()
            .orElseThrow();
    byte[] payload =
        Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(collectionId, w1, w2, w3, tab, slot)));
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + framed.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(0xE990);
    for (byte b : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (b & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    framed[framed.length - 2] = (byte) (crc >>> 8);
    framed[framed.length - 1] = (byte) crc;
    return new Packet(0xE990, framed);
  }

  private static int statusOf0x39E2(Packet reply) {
    check(reply != null && reply.opcode() == 0x39E2, "reply opcode is 0x39E2");
    return (int) new PacketReader(reply.body()).u32();
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        check(rs.next(), "scalar row exists: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void insertItem(
      Database db,
      long rowId,
      long charId,
      int tab,
      int slotIndex,
      long serial,
      String itemId,
      int stackCount,
      int equipped,
      int enhanceLevel,
      String expireTime)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_id,stack_count,equipped,enhance_level,expire_time,tab)"
                    + " VALUES(?,?,1,?,?,0,?,?,?,?,?,?)")) {
      ps.setLong(1, rowId);
      ps.setLong(2, charId);
      ps.setInt(3, slotIndex);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setInt(6, stackCount);
      ps.setInt(7, equipped);
      ps.setInt(8, enhanceLevel);
      ps.setString(9, expireTime);
      ps.setInt(10, tab);
      ps.executeUpdate();
    }
  }

  private static Path prepareResources(Path root) throws Exception {
    Path sdb = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        sdb.resolve("PetCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Col_Normal1"/><TargetItemIds><item value="Item_Normal1"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="12.5"/></item></RewardStatus>
          </item>
          <item><Id value="Col_Stack3"/><TargetItemIds><item value="Item_Stack3"/></TargetItemIds>
            <RewardStatus><item><key value="AttackPower"/><value value="7.5"/></item></RewardStatus>
          </item>
          <item><Id value="Col_Enhance7"/><MinEnhanceLevel value="7"/>
            <TargetItemIds><item value="Item_Enhance7"/></TargetItemIds>
            <RewardStatus><item><key value="CritRate"/><value value="3.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_Rollback"/><TargetItemIds><item value="Item_Rollback"/></TargetItemIds>
            <RewardStatus><item><key value="Defense"/><value value="20.0"/></item></RewardStatus>
          </item>
        </Collections></allm>""");
    return root;
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account(id,login,password_hash) VALUES(10,'acctA',''),(20,'acctB','')");
    execSql(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
            + "(1,10,0,'HeroA1',1,70,1000),"
            + "(2,10,1,'HeroA2',1,70,1000),"
            + "(3,20,0,'HeroB1',1,70,1000)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS p4_account_collection("
            + "account_id INTEGER NOT NULL,category TEXT NOT NULL,collection_id TEXT NOT NULL,"
            + "PRIMARY KEY(account_id,category,collection_id))");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
            + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
            + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
            + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
            + "enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
            + "option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS p3_status_revision("
            + "character_id INTEGER PRIMARY KEY REFERENCES game_character(id) ON DELETE CASCADE,"
            + "revision INTEGER NOT NULL)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS account_vip("
            + "account_id INTEGER PRIMARY KEY,vip_point INTEGER NOT NULL DEFAULT 0,"
            + "membership_expire TEXT)");
    execSql(db, "INSERT OR REPLACE INTO p3_status_revision VALUES(1,1),(2,1),(3,5)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS trade_escrow_items("
            + "escrow_id INTEGER PRIMARY KEY AUTOINCREMENT,trade_id TEXT NOT NULL,"
            + "owner_id INTEGER NOT NULL,item_uid INTEGER NOT NULL,origin_uid INTEGER NOT NULL,"
            + "tab INTEGER NOT NULL,origin_slot INTEGER NOT NULL,state TEXT NOT NULL)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS auction_listings("
            + "listing_id INTEGER PRIMARY KEY AUTOINCREMENT,seller_id INTEGER NOT NULL,"
            + "item_uid INTEGER NOT NULL,origin_uid INTEGER NOT NULL,"
            + "tab INTEGER NOT NULL,origin_slot INTEGER NOT NULL,status TEXT NOT NULL)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS track2_mail("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER NOT NULL,"
            + "claimed INTEGER NOT NULL DEFAULT 0,deleted INTEGER NOT NULL DEFAULT 0)");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS mail_attachments("
            + "attach_id INTEGER PRIMARY KEY AUTOINCREMENT,mail_id INTEGER NOT NULL,"
            + "item_uid INTEGER NOT NULL,origin_uid INTEGER NOT NULL,"
            + "tab INTEGER NOT NULL,origin_slot INTEGER NOT NULL,state TEXT NOT NULL)");
  }

  private static void testFakeSlotsAndEligibilityRejections(Database db, String root)
      throws Exception {
    // 1. P04 forged slot (99, 999) rejected even when hero owns valid item at (0, 1)
    insertItem(db, 1001, 1, 0, 1, 50001, "Item_Normal1", 1, 0, 0, null);
    RegisterResult forged =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 99, 999), 0, List.of(), 1000L);
    check(!forged.accepted() && "invalid_slot_bounds".equals(forged.rejectReason()),
        "forged (99,999) rejected: " + forged.rejectReason());
    check(statusOf0x39E2(forged.toReplyPacket()) == 1, "forged slot reply status=1");

    // Empty valid-bounds slot (0, 50) rejected
    RegisterResult emptySlot =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 0, 50), 0, List.of(), 1000L);
    check(!emptySlot.accepted() && "slot_empty".equals(emptySlot.rejectReason()),
        "empty slot rejected");

    // Negative tab/slot rejected
    RegisterResult negSlot =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", -1, 1), 0, List.of(), 1000L);
    check(!negSlot.accepted() && "invalid_slot_bounds".equals(negSlot.rejectReason()),
        "negative tab rejected");

    // Wrong item template at slot rejected
    insertItem(db, 1002, 1, 0, 2, 50002, "Item_Wrong", 1, 0, 0, null);
    RegisterResult wrongItem =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Normal1", "", "PET", "", 0, 2), 0, List.of(), 1000L);
    check(!wrongItem.accepted() && "item_mismatch".equals(wrongItem.rejectReason()),
        "wrong item template rejected");

    // Equipped item rejected
    insertItem(db, 1003, 1, 0, 3, 50003, "Item_Normal1", 1, 1, 0, null);
    RegisterResult equipped =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 0, 3), 0, List.of(), 1000L);
    check(!equipped.accepted() && "equipped".equals(equipped.rejectReason()),
        "equipped item rejected");

    // Trade-locked item rejected
    insertItem(db, 1004, 1, 0, 4, 50004, "Item_Normal1", 1, 0, 0, null);
    execSql(db, "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,tab,origin_slot,state)"
        + " VALUES('tr-1',1,50004,50004,0,4,'HELD')");
    RegisterResult tradeLocked =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 0, 4), 0, List.of(), 1000L);
    check(!tradeLocked.accepted() && "trade_locked".equals(tradeLocked.rejectReason()),
        "trade-locked item rejected");

    // Auction-locked item rejected
    insertItem(db, 1005, 1, 0, 5, 50005, "Item_Normal1", 1, 0, 0, null);
    execSql(db, "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,tab,origin_slot,status)"
        + " VALUES(1,50005,50005,0,5,'ACTIVE')");
    RegisterResult auctionLocked =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 0, 5), 0, List.of(), 1000L);
    check(!auctionLocked.accepted() && "auction_locked".equals(auctionLocked.rejectReason()),
        "auction-locked item rejected");

    // Mail-locked item rejected
    insertItem(db, 1006, 1, 0, 6, 50006, "Item_Normal1", 1, 0, 0, null);
    execSql(
        db,
        "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted)"
            + " VALUES(77,1,9001,'Escrow','Escrow',1000,0,'Item_Normal1',1,0,0)");
    execSql(db, "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,tab,origin_slot,state)"
        + " VALUES(77,50006,50006,0,6,'HELD')");
    RegisterResult mailLocked =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 0, 6), 0, List.of(), 1000L);
    check(!mailLocked.accepted() && "mail_locked".equals(mailLocked.rejectReason()),
        "mail-locked item rejected");

    // Expired & malformed expire_time rejected
    insertItem(db, 1007, 1, 0, 7, 50007, "Item_Normal1", 1, 0, 0, "2020-01-01 00:00:00");
    insertItem(db, 1008, 1, 0, 8, 50008, "Item_Normal1", 1, 0, 0, "bad-date");
    RegisterResult expired =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 0, 7), 0, List.of(), 1000L);
    RegisterResult malformedExpire =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 0, 8), 0, List.of(), 1000L);
    check(!expired.accepted() && "expired".equals(expired.rejectReason()), "expired item rejected");
    check(!malformedExpire.accepted() && "expired".equals(malformedExpire.rejectReason()),
        "malformed expire_time fail-closed");

    // Enhance level below XML <MinEnhanceLevel value="7"/> rejected
    insertItem(db, 1009, 1, 0, 9, 50009, "Item_Enhance7", 1, 0, 6, null);
    RegisterResult lowEnhance =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Enhance7", "Item_Enhance7", "PET", "", 0, 9), 0, List.of(), 1000L);
    check(!lowEnhance.accepted() && "enhance_level_insufficient".equals(lowEnhance.rejectReason()),
        "enhance level +6 < +7 rejected");

    // Zero dirty writes across all rejections
    check(scalar(db, "SELECT count(*) FROM p4_account_collection") == 0,
        "zero collection rows written on rejections");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=1001") == 1,
        "valid item at (0,1) untouched after rejections");
  }

  private static void testAtomicConsumptionDedupCrossAccountAndCache(Database db, String root)
      throws Exception {
    CollectionPassiveService.invalidateAll();
    // Warm passive cache before registration
    Map<String, Double> beforeBonuses = CollectionPassiveService.bonuses(db, root, 1L);
    check(beforeBonuses.isEmpty(), "baseline passive bonuses empty");
    long hitsBefore = CollectionPassiveService.cacheHits();
    CollectionPassiveService.bonuses(db, root, 1L);
    check(CollectionPassiveService.cacheHits() == hitsBefore + 1, "cache warmed and hit");

    Phase3Gear.Revision revA1Before = Phase3Gear.revision(db, 1L);
    Phase3Gear.Revision revA2Before = Phase3Gear.revision(db, 2L);
    Phase3Gear.Revision revB1Before = Phase3Gear.revision(db, 3L);

    // 1. Register Col_Normal1 consuming single-stack row 1001 -> deleted + ledger + cache invalidated
    var m25 = new MilestoneRule("PET_25", 25, "P9_Essence", 15);
    var m50 = new MilestoneRule("PET_50", 50, "P9_Essence", 30);
    RegisterResult ok1 =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 0, 1), 0, List.of(m25, m50), 2000L);
    check(ok1.accepted(), "valid registration accepted: " + ok1.rejectReason());
    check(statusOf0x39E2(ok1.toReplyPacket()) == 0, "valid reply status=0");
    check(ok1.remainingStack() == 0 && ok1.consumedItemUid() == 50001L, "consumed UID=50001 remaining=0");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=1001") == 0,
        "stack=1 item deleted from character_inventory");
    check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE account_id=10 AND collection_id='Col_Normal1'") == 1,
        "p4_account_collection persisted");
    check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE item_uid=50001 AND reason_opcode=?", 0xE990) == 2,
        "double-entry ledger written for consumed item");
    check(ok1.grantedMilestones().equals(List.of("PET_25")), "25% milestone granted");
    check(scalar(db, "SELECT n FROM p9_goods WHERE owner=1 AND item='P9_Essence'") == 15,
        "milestone reward credited");

    // Passive cache invalidated immediately & status revision incremented for account 10 only
    Map<String, Double> afterBonuses = CollectionPassiveService.bonuses(db, root, 1L);
    check(Double.valueOf(12.5).equals(afterBonuses.get("AttackPower")),
        "AttackPower=12.5 reflected immediately after cache invalidation");
    Map<String, Double> repeatedBonuses = CollectionPassiveService.bonuses(db, root, 1L);
    check(Double.valueOf(12.5).equals(repeatedBonuses.get("AttackPower")),
        "AttackPower not double-counted");
    check(Phase3Gear.revision(db, 1L).sequence() > revA1Before.sequence(),
        "HeroA1 status revision incremented");
    check(Phase3Gear.revision(db, 2L).sequence() > revA2Before.sequence(),
        "HeroA2 same-account status revision incremented");
    check(Phase3Gear.revision(db, 3L).sequence() == revB1Before.sequence(),
        "HeroB1 other-account status revision untouched");

    // 2. Same-account duplicate registration rejected (P05 dedup) without consuming second copy
    insertItem(db, 1010, 1, 0, 10, 50010, "Item_Normal1", 1, 0, 0, null);
    RegisterResult dupSameAccount =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 2L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 0, 10), 0, List.of(), 2001L);
    check(!dupSameAccount.accepted() && "already_registered".equals(dupSameAccount.rejectReason()),
        "same-account duplicate rejected");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=1010") == 1,
        "duplicate registration does not consume item");

    // 3. Cross-account reuse impossible because row 1001 (UID 50001) was atomically deleted
    long transferredRows =
        scalar(db, "SELECT count(*) FROM character_inventory WHERE id=1001 OR item_serial=50001");
    check(transferredRows == 0, "consumed item instance no longer exists for cross-account transfer");
    RegisterResult crossAcctAttempt =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 3L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 0, 1), 0, List.of(), 2002L);
    check(!crossAcctAttempt.accepted() && "slot_empty".equals(crossAcctAttempt.rejectReason()),
        "Account B cannot register consumed item");

    // 4. Multi-stack consumption (stack_count=3 -> decremented to 2) + enhance >= 7 succeeds
    insertItem(db, 1011, 1, 1, 2, 50011, "Item_Stack3", 3, 0, 0, "2099-12-31 23:59:59");
    RegisterResult okStack =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Stack3", "Item_Stack3", "", "Item_Stack3", 1, 2), 0, List.of(m25, m50), 2003L);
    check(okStack.accepted() && okStack.remainingStack() == 2, "stack 3 -> 2 accepted");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=1011") == 2,
        "character_inventory stack_count decremented to 2");
    check(okStack.grantedMilestones().equals(List.of("PET_50")), "50% milestone granted once");
    Map<String, Double> sumBonuses = CollectionPassiveService.bonuses(db, root, 1L);
    check(Double.valueOf(20.0).equals(sumBonuses.get("AttackPower")),
        "AttackPower=20.0 (12.5 + 7.5) after second registration");

    // Upgrade enhance level on row 1009 to +7 -> succeeds
    execSql(db, "UPDATE character_inventory SET enhance_level=7 WHERE id=1009");
    RegisterResult okEnhance =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Enhance7", "Item_Enhance7", "PET", "", 0, 9), 0, List.of(), 2004L);
    check(okEnhance.accepted(), "enhance level +7 >= +7 accepted");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=1009") == 0,
        "enhanced item consumed after registration");
  }

  private static void testTransactionRollbackAtomicity(Database db, String root) throws Exception {
    insertItem(db, 1020, 1, 0, 20, 50020, "Item_Rollback", 1, 0, 0, null);
    long revBefore = Phase3Gear.revision(db, 1L).sequence();

    // Case A: Simulated failure when inserting p4_account_collection -> inventory & ledger must roll back
    execSql(
        db,
        "CREATE TRIGGER abort_l013_collection BEFORE INSERT ON p4_account_collection"
            + " BEGIN SELECT RAISE(ABORT,'simulated collection write failure'); END");
    RegisterResult failedCol =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Rollback", "Item_Rollback", "PET", "", 0, 20), 0, List.of(), 3000L);
    execSql(db, "DROP TRIGGER abort_l013_collection");
    check(!failedCol.accepted() && "transaction_failed".equals(failedCol.rejectReason()),
        "collection insert failure returns transaction_failed");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=1020") == 1,
        "inventory item preserved after collection insert rollback");
    check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE item_uid=50020") == 0,
        "ledger rolled back completely");
    check(Phase3Gear.revision(db, 1L).sequence() == revBefore,
        "status revision unchanged on rollback");

    // Case B: Simulated failure during milestone payout -> inventory, collection & milestone all roll back
    var m100 = new MilestoneRule("PET_100", 100, "P9_Essence", 50);
    execSql(
        db,
        "CREATE TRIGGER abort_l013_milestone BEFORE INSERT ON p9_goods"
            + " BEGIN SELECT RAISE(ABORT,'simulated milestone payout failure'); END");
    RegisterResult failedMilestone =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 1L, wire0xE990("Col_Rollback", "Item_Rollback", "PET", "", 0, 20), 0, List.of(m100), 3001L);
    execSql(db, "DROP TRIGGER abort_l013_milestone");
    check(!failedMilestone.accepted() && "transaction_failed".equals(failedMilestone.rejectReason()),
        "milestone failure returns transaction_failed");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=1020") == 1,
        "inventory item preserved after milestone rollback");
    check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE collection_id='Col_Rollback'") == 0,
        "collection insert rolled back on milestone failure");
    check(scalar(db, "SELECT count(*) FROM p9_collection_milestone_claim WHERE milestone_key='PET_100'") == 0,
        "milestone claim rolled back on payout failure");
  }

  private static void testEscrowStrictUidAllowsNewSlotItemAndPreventsCrossPlayerMailDoS(
      Database db, String root) throws Exception {
    // 1. Auction vacated slot: old UID held in auction_listings & economy_auction_escrow at (0,5),
    //    new UID legitimate item placed at (0,5) must be allowed to register.
    execSql(
        db,
        "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,tab,origin_slot,status)"
            + " VALUES(3,60001,60001,0,5,'ACTIVE')");
    execSql(
        db,
        "INSERT INTO economy_auction_escrow(oid,seller,item_uid,item_id,qty,price,expires,"
            + "item_row_id,grade,durability,origin_uid,tab,origin_slot)"
            + " VALUES(1,3,60002,'Item_Normal1',1,100,9999999,0,'LOW',100.0,60002,0,5)");
    insertItem(db, 2001, 3, 0, 5, 70001, "Item_Normal1", 1, 0, 0, null);
    RegisterResult okAuctionSlot =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 3L, wire0xE990("Col_Normal1", "Item_Normal1", "PET", "", 0, 5), 0, List.of(), 4001L);
    check(okAuctionSlot.accepted(), "new UID in vacated auction slot accepted: " + okAuctionSlot.rejectReason());
    check(statusOf0x39E2(okAuctionSlot.toReplyPacket()) == 0, "vacated auction slot reply status=0");
    check(okAuctionSlot.consumedItemUid() == 70001L, "vacated auction slot consumed new UID=70001");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=2001") == 0,
        "new item in vacated auction slot consumed");
    check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE account_id=20 AND collection_id='Col_Normal1'") == 1,
        "account 20 Col_Normal1 persisted");

    // 2. Trade vacated slot: old UID held in trade_escrow_items at (0,4),
    //    new UID legitimate item placed at (0,4) must be allowed to register.
    execSql(
        db,
        "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,tab,origin_slot,state)"
            + " VALUES('tr-vacated',3,60003,60003,0,4,'HELD')");
    insertItem(db, 2002, 3, 0, 4, 70002, "Item_Stack3", 1, 0, 0, null);
    RegisterResult okTradeSlot =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 3L, wire0xE990("Col_Stack3", "Item_Stack3", "PET", "", 0, 4), 0, List.of(), 4002L);
    check(okTradeSlot.accepted(), "new UID in vacated trade slot accepted: " + okTradeSlot.rejectReason());
    check(statusOf0x39E2(okTradeSlot.toReplyPacket()) == 0, "vacated trade slot reply status=0");
    check(okTradeSlot.consumedItemUid() == 70002L, "vacated trade slot consumed new UID=70002");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=2002") == 0,
        "new item in vacated trade slot consumed");
    check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE account_id=20 AND collection_id='Col_Stack3'") == 1,
        "account 20 Col_Stack3 persisted");

    // 3. Cross-player mail DoS: attacker sends unclaimed mail to victim (track2_mail.owner=3)
    //    with attachment from sender's (0,7); victim's own item at (0,7) must NOT be mail_locked.
    execSql(
        db,
        "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted)"
            + " VALUES(88,3,9002,'Spam','CrossPlayerDoS',4000,0,'Item_Rollback',1,0,0)");
    execSql(
        db,
        "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,tab,origin_slot,state)"
            + " VALUES(88,60004,60004,0,7,'HELD')");
    insertItem(db, 2003, 3, 0, 7, 70003, "Item_Rollback", 1, 0, 0, null);
    RegisterResult okMailSlot =
        L013ItemCollectionRegisterHandler.handlePacket(
            db, root, 3L, wire0xE990("Col_Rollback", "Item_Rollback", "PET", "", 0, 7), 0, List.of(), 4003L);
    check(okMailSlot.accepted(), "victim item at same slot as unclaimed mail accepted: " + okMailSlot.rejectReason());
    check(statusOf0x39E2(okMailSlot.toReplyPacket()) == 0, "cross-player mail slot reply status=0");
    check(okMailSlot.consumedItemUid() == 70003L, "victim item consumed with UID=70003");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=2003") == 0,
        "victim item at (0,7) consumed");
    check(scalar(db, "SELECT count(*) FROM p4_account_collection WHERE account_id=20 AND collection_id='Col_Rollback'") == 1,
        "account 20 Col_Rollback persisted");
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l013-collection-register-");
    try {
      Path resRoot = prepareResources(tmpDir.resolve("res"));
      String dbPath = tmpDir.resolve("l013.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testFakeSlotsAndEligibilityRejections(db, resRoot.toString());
        testAtomicConsumptionDedupCrossAccountAndCache(db, resRoot.toString());
        testTransactionRollbackAtomicity(db, resRoot.toString());
        testEscrowStrictUidAllowsNewSlotItemAndPreventsCrossPlayerMailDoS(db, resRoot.toString());
      }
      System.out.println("PASS L013ItemCollectionRegisterTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
