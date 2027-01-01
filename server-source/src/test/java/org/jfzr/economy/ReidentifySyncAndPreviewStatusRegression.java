// 【模块职责】定向回归验证 0xD73C 立即生效 60812 同步与 0xD73C/0xDAFF 挂起预览 Status 差量保留。
// 【上游入口与下游输出】通过 EmbeddedChannel 驱动 EconomyPacketRouter.tryHandle，校验 60812/9317/0xE45E/0x3234 回包与 SQLite 落库状态。
// 【线程模型与不变量】所有用例使用独立临时 SQLite 与临时 XML 资源，不触碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 EconomyPacketRouter 重鉴定同步或预览合并逻辑后运行本回归全部用例。
package org.jfzr.economy;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ReidentifySyncAndPreviewStatusRegression {
  private static final long WEAPON_ID = 6001L;
  private static final int GOLD_SYNC_OP = 9317;
  private static final int BAG_ITEM_OP = 60812;

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("reidentify-sync-preview-reg-");
    Path res = seedResources(tmp.resolve("res"));
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", res.toString());
    try (var db = new Database(tmp.resolve("router.db").toString(), soloBalance())) {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      seedDb(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(ServerConfig.load(), db)) {
        var channel = new EmbeddedChannel();
        try {
          Session session = loginSession(ctx, channel);
          testD73cImmediateWithLockSyncsBagAndStatus(db, ctx, session, channel);
          testProtectedPreviewDeltaMergeAndConfirm(db, ctx, session, channel);
          testAdjacentPathsAndFailureRollback(db, ctx, session, channel);
        } finally {
          channel.finishAndReleaseAll();
        }
      }
    } finally {
      restoreProperty("jfzr.resourceRoot", prevRoot);
    }
    System.out.println("ALL REIDENTIFY SYNC & PREVIEW STATUS REGRESSION CHECKS PASSED!");
  }

  private static void testD73cImmediateWithLockSyncsBagAndStatus(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    resetWeaponStatuses(db);
    Packet reqPkt =
        nativePacket(
            0xD73C,
            buildReidentifyPayload(
                "Cat_Good_01", "", 0L, 0, "", List.of(Map.entry(0L, "AttackPower"))));
    var replies = dispatchAndDrain(ctx, session, channel, reqPkt);

    req(findReidentifyResultPacket(replies) == null, "modifier 0xD73C must not emit 0x3234");
    int target60812Idx = findTargetBagPacketIndex(replies, WEAPON_ID);
    int e45eIdx = findOpcodeIndex(replies, P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE);
    req(target60812Idx >= 0, "immediate 0xD73C must emit target equipment 60812");
    req(e45eIdx > target60812Idx, "target equipment 60812 must arrive before 0xE45E");
    req(countBagPacketsForTab(replies, 1) >= 2, "immediate 0xD73C must emit consumed material 60812");
    req(findOpcodeIndex(replies, GOLD_SYNC_OP) >= 0, "immediate 0xD73C must emit gold sync 9317");

    Map<String, Float> bagStatus = decodeBagItemStatus(replies.get(target60812Idx));
    assertExpectedStatus(bagStatus, "GoodNewOpt", 50.0f, "immediate 0xD73C 60812");

    var e45e =
        P12ConditionalS2cCodec.decodeItemResult(
            P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE, replies.get(e45eIdx).body());
    req(e45e.result() == 0, "immediate 0xD73C 0xE45E must return Result=0");
    req(e45e.item().serial() == WEAPON_ID, "0xE45E RequestedItem serial must match weapon");
    assertExpectedStatus(e45e.item().status(), "GoodNewOpt", 50.0f, "immediate 0xD73C 0xE45E");
    req(
        pendingCount(db, 101L, WEAPON_ID) == 0,
        "immediate 0xD73C without protector must not stage pending row");
    req(
        queryIdentifyStats(db, WEAPON_ID).equals("AttackPower=123.5;GoodNewOpt=50.0;"),
        "DB must persist locked AttackPower and rolled GoodNewOpt");
    System.out.println("PASS [1/3]: 0xD73C 无保护符锁词条立即生效推送 60812 + 9317 + 0xE45E 且保留非鉴定词条");
  }

  private static void testProtectedPreviewDeltaMergeAndConfirm(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    resetWeaponStatuses(db);
    String beforeDb = queryIdentifyStats(db, WEAPON_ID);

    // 1. 0xDAFF with protector + lock: no target 60812, 0x3234 preview delta-replaces identify keys only.
    Packet daffReq =
        nativePacket(
            0xDAFF,
            buildReidentifyPayload(
                "Cat_Good_01", "Prot_01", 0L, 0, "", List.of(Map.entry(0L, "AttackPower"))));
    var daffReplies = dispatchAndDrain(ctx, session, channel, daffReq);
    req(findTargetBagPacketIndex(daffReplies, WEAPON_ID) < 0,
        "protected 0xDAFF must not emit target equipment 60812");
    req(countBagPacketsForTab(daffReplies, 1) >= 3,
        "protected 0xDAFF must emit consumed catalyst/lock/protector 60812");
    var decoded3234 = decodeReidentify3234(findReidentifyResultPacket(daffReplies));
    req(decoded3234.result() == 0, "protected 0xDAFF must return 0x3234 Result=0");
    assertExpectedStatus(decoded3234.item().status(), "GoodNewOpt", 50.0f, "protected 0xDAFF 0x3234");
    req(beforeDb.equals(queryIdentifyStats(db, WEAPON_ID)),
        "protected 0xDAFF must not mutate DB identify stats before confirm");

    // 2. 0xD73C with protector + lock (normal pool): no target 60812, 0xE45E preview delta-replaces identify keys only.
    Packet d73cReq =
        nativePacket(
            0xD73C,
            buildReidentifyPayload(
                "Cat_Normal_01", "Prot_01", 0L, 0, "", List.of(Map.entry(0L, "AttackPower"))));
    var d73cReplies = dispatchAndDrain(ctx, session, channel, d73cReq);
    req(findTargetBagPacketIndex(d73cReplies, WEAPON_ID) < 0,
        "protected 0xD73C must not emit target equipment 60812");
    int e45eIdx = findOpcodeIndex(d73cReplies, P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE);
    req(e45eIdx >= 0, "protected 0xD73C must emit 0xE45E");
    var e45e =
        P12ConditionalS2cCodec.decodeItemResult(
            P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE, d73cReplies.get(e45eIdx).body());
    req(e45e.result() == 0, "protected 0xD73C must return 0xE45E Result=0");
    assertExpectedStatus(e45e.item().status(), "NormalNewOpt", 20.0f, "protected 0xD73C 0xE45E");
    req(!e45e.item().status().containsKey("GoodNewOpt"),
        "overwritten pending preview must not leak previous candidate GoodNewOpt");
    req(beforeDb.equals(queryIdentifyStats(db, WEAPON_ID)),
        "protected 0xD73C must not mutate DB identify stats before confirm");

    // 3. 0x328C confirm=true pushes target 60812 and persists new identify stats + non-identify stats.
    var confirmReplies = dispatchAndDrain(ctx, session, channel, nativePacket(0x328C, new byte[] {1}));
    int confirmBagIdx = findTargetBagPacketIndex(confirmReplies, WEAPON_ID);
    req(confirmBagIdx >= 0, "0x328C confirm=true must emit target equipment 60812");
    assertExpectedStatus(
        decodeBagItemStatus(confirmReplies.get(confirmBagIdx)),
        "NormalNewOpt",
        20.0f,
        "0x328C confirm 60812");
    req(
        queryIdentifyStats(db, WEAPON_ID).equals("AttackPower=123.5;NormalNewOpt=20.0;"),
        "0x328C confirm=true must persist NormalNewOpt and locked AttackPower");
    req(
        queryLong(
                db,
                "SELECT count(*) FROM equipment_instance_status WHERE instance_id=6001 "
                    + "AND source IN ('custom-enchant','monster-loot')")
            == 2,
        "0x328C confirm=true must preserve non-identify equipment_instance_status rows");
    System.out.println("PASS [2/3]: 0xDAFF/0xD73C 带保护符挂起预览按源差量合并且 0x328C 确认完整保留非鉴定词条");
  }

  private static void testAdjacentPathsAndFailureRollback(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    resetWeaponStatuses(db);

    // 1. 0xDAFF without protector + lock stone -> 60812 + 0x3234 Result=0.
    Packet daffLockReq =
        nativePacket(
            0xDAFF,
            buildReidentifyPayload(
                "Cat_Good_01", "", 0L, 0, "", List.of(Map.entry(0L, "AttackPower"))));
    var daffLockReplies = dispatchAndDrain(ctx, session, channel, daffLockReq);
    req(findTargetBagPacketIndex(daffLockReplies, WEAPON_ID) >= 0,
        "immediate 0xDAFF with lock must emit target 60812");
    var decodedDaffLock = decodeReidentify3234(findReidentifyResultPacket(daffLockReplies));
    req(decodedDaffLock.result() == 0, "immediate 0xDAFF with lock must return 0x3234 Result=0");
    assertExpectedStatus(
        decodedDaffLock.item().status(), "GoodNewOpt", 50.0f, "immediate 0xDAFF 0x3234");

    // 2. Modifier-free 0xD73C -> preserves 60812 + 0x3234 Result=0 compatibility contract.
    resetWeaponStatuses(db);
    Packet plainD73cReq =
        nativePacket(0xD73C, buildReidentifyPayload("Cat_Normal_01", "", 0L, 0, "", List.of()));
    var plainReplies = dispatchAndDrain(ctx, session, channel, plainD73cReq);
    req(findTargetBagPacketIndex(plainReplies, WEAPON_ID) >= 0,
        "modifier-free 0xD73C must emit target 60812");
    req(findOpcodeIndex(plainReplies, P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE) < 0,
        "modifier-free 0xD73C must keep 0x3234 compatibility (no 0xE45E)");
    var decodedPlain = decodeReidentify3234(findReidentifyResultPacket(plainReplies));
    req(decodedPlain.result() == 0, "modifier-free 0xD73C must return 0x3234 Result=0");

    // 3. Invalid catalyst (PET on WEAPON) & out-of-bounds lock index reject with rollback.
    long catBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=6101");
    long petCatBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=6105");
    long lockBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=6103");
    String statsBefore = queryIdentifyStats(db, WEAPON_ID);

    var badD73c =
        dispatchAndDrain(
            ctx,
            session,
            channel,
            nativePacket(
                0xD73C,
                buildReidentifyPayload(
                    "Cat_Pet_01", "", 0L, 0, "", List.of(Map.entry(0L, "AttackPower")))));
    int badE45eIdx = findOpcodeIndex(badD73c, P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE);
    req(badE45eIdx >= 0, "rejected 0xD73C must emit 0xE45E");
    req(
        P12ConditionalS2cCodec.decodeItemResult(
                    P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE,
                    badD73c.get(badE45eIdx).body())
                .result()
            == 1,
        "rejected 0xD73C must return 0xE45E Result=1");

    var badDaff =
        dispatchAndDrain(
            ctx,
            session,
            channel,
            nativePacket(
                0xDAFF,
                buildReidentifyPayload(
                    "Cat_Good_01", "", 0L, 0, "", List.of(Map.entry(99L, "AttackPower")))));
    var bad3234 = decodeReidentify3234(findReidentifyResultPacket(badDaff));
    req(bad3234.result() == 1, "rejected 0xDAFF with out-of-bounds lock must return 0x3234 Result=1");

    req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=6101") == catBefore
            && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=6105") == petCatBefore
            && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=6103") == lockBefore
            && statsBefore.equals(queryIdentifyStats(db, WEAPON_ID)),
        "rejected 0xD73C/0xDAFF must roll back all material consumption and stats");
    System.out.println("PASS [3/3]: 相邻路径（0xDAFF 无保护符、无修饰符 0xD73C 及非法请求回滚）均通过");
  }

  private static void assertExpectedStatus(
      Map<String, Float> status, String expectedNewKey, float expectedNewValue, String label) {
    assertStat(status, "AttackPower", 123.5f, label);
    assertStat(status, expectedNewKey, expectedNewValue, label);
    assertStat(status, "ItemBaseStat", 77.0f, label);
    assertStat(status, "CustomEnchantBonus", 33.0f, label);
    assertStat(status, "MonsterLootBonus", 44.0f, label);
    req(!status.containsKey("OldIdentifyStat"),
        label + " must not retain replaced old p3:SDB-identify key OldIdentifyStat: " + status);
  }

  private static void assertStat(
      Map<String, Float> status, String key, float expected, String label) {
    Float actual = status.get(key);
    req(actual != null && Math.abs(actual - expected) < 0.01f,
        label + " expected " + key + "=" + expected + ", got " + actual + " in " + status);
  }

  private static record Decoded3234(int result, P12ItemWireHelper.ItemData item) {}

  private static Decoded3234 decodeReidentify3234(Packet packet) {
    req(packet != null && packet.opcode() == 0x3234, "expected 0x3234 packet");
    var pr = new PacketReader(packet.body());
    int result = (int) pr.u32();
    pr.u32(); // reidentifyType
    req(pr.u16() == OpcodeHash.hash16("RequestedItem"), "0x3234 RequestedItem fieldTag mismatch");
    var item = P12ItemWireHelper.readItemBody(pr);
    return new Decoded3234(result, item);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Float> decodeBagItemStatus(Packet packet) {
    Map<String, Object> decoded = ActorInventoryNativeCodec.decode(BAG_ITEM_OP, packet.body()).values();
    Map<String, Object> itemInfo = (Map<String, Object>) decoded.get("ItemInfo");
    var result = new LinkedHashMap<String, Float>();
    for (Object raw : (List<?>) itemInfo.get("Status")) {
      Map<String, Object> entry = (Map<String, Object>) raw;
      result.put((String) entry.get("Key"), ((Number) entry.get("Value")).floatValue());
    }
    return result;
  }

  @SuppressWarnings("unchecked")
  private static int findTargetBagPacketIndex(List<Packet> packets, long serial) {
    for (int i = 0; i < packets.size(); i++) {
      Packet p = packets.get(i);
      if (p.opcode() != BAG_ITEM_OP) {
        continue;
      }
      Map<String, Object> decoded = ActorInventoryNativeCodec.decode(BAG_ITEM_OP, p.body()).values();
      Map<String, Object> itemInfo = (Map<String, Object>) decoded.get("ItemInfo");
      if (itemInfo != null && itemInfo.get("Serial") instanceof Number n && n.longValue() == serial) {
        return i;
      }
    }
    return -1;
  }

  private static int countBagPacketsForTab(List<Packet> packets, int tab) {
    int count = 0;
    for (Packet p : packets) {
      if (p.opcode() != BAG_ITEM_OP) {
        continue;
      }
      Map<String, Object> decoded = ActorInventoryNativeCodec.decode(BAG_ITEM_OP, p.body()).values();
      if (decoded.get("TabIndex") instanceof Number n && n.intValue() == tab) {
        count++;
      }
    }
    return count;
  }

  private static int findOpcodeIndex(List<Packet> packets, int opcode) {
    for (int i = 0; i < packets.size(); i++) {
      if (packets.get(i).opcode() == opcode) {
        return i;
      }
    }
    return -1;
  }

  private static Packet findReidentifyResultPacket(List<Packet> packets) {
    int idx = findOpcodeIndex(packets, 0x3234);
    return idx >= 0 ? packets.get(idx) : null;
  }

  private static void resetWeaponStatuses(Database db) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      EquipmentIdentificationValues.deletePending(conn, 101L, WEAPON_ID);
      st.execute("DELETE FROM equipment_instance_status WHERE instance_id=6001");
      st.execute(
          "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES"
              + "(6001,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(6001,'STATUS','OldIdentifyStat',19.0,'p3:SDB-identify'),"
              + "(6001,'STATUS','CustomEnchantBonus',33.0,'custom-enchant'),"
              + "(6001,'STATUS','MonsterLootBonus',44.0,'monster-loot')");
    }
  }

  private static void seedDb(Database db) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'tester','')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(101,10,0,'Hero',1,65,10000)");
      if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      st.execute("DROP TABLE IF EXISTS ItemInfo");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
          + "EquipInfo_EquipPart TEXT, EquipInfo_EquipCategory TEXT DEFAULT '', ItemLevel TEXT, "
          + "EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, "
          + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT, "
          + "UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
          + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
          + "UsableInfo_LimitLevel TEXT, Grade TEXT, MaxStackCount INTEGER DEFAULT 1, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', "
          + "EquipInfo_BaseStatusId TEXT DEFAULT '')");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, instance_id INTEGER, slot TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
          + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(501,'Weapon_60','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true','ItemBaseStat','77','','','','','','','','RARE',1,0,'',''),"
              + "(502,'Cat_Good_01','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','WEAPON','(1,5)','(50,70)','(60,75)','RARE',99,0,'',''),"
              + "(503,'Cat_Normal_01','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','WEAPON','(1,5)','(50,70)','(60,75)','RARE',99,0,'',''),"
              + "(504,'Lock_Stone_01','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_LOCK','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(505,'Prot_01','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(506,'Cat_Pet_01','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','PET','(0,0)','(0,0)','(0,0)','RARE',99,0,'','')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_serial_hi,item_row_id,"
              + "item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) VALUES"
              + "(6001,101,0,96001,1,501,'Weapon_60',0,0,1,0,0,'RARE',100.0,'p3:SDB-identify',NULL),"
              + "(6101,101,0,96101,1,502,'Cat_Good_01',1,0,10,0,0,'RARE',0,'','2099-01-01 00:00:00'),"
              + "(6102,101,1,96102,1,503,'Cat_Normal_01',1,1,10,0,0,'RARE',0,'','2099-01-01 00:00:00'),"
              + "(6103,101,2,96103,1,504,'Lock_Stone_01',1,2,10,0,0,'RARE',0,'','2099-01-01 00:00:00'),"
              + "(6104,101,3,96104,1,505,'Prot_01',1,3,10,0,0,'RARE',0,'','2099-01-01 00:00:00'),"
              + "(6105,101,4,96105,1,506,'Cat_Pet_01',1,4,10,0,0,'RARE',0,'','2099-01-01 00:00:00')");
    }
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyPools.xml\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyPools.xml"),
        "<root><item>"
            + "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/><ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"NormalNewOpt\"/><ValueRange value=\"(20, 20)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/><ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"GoodNewOpt\"/><ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></GoodOptionDetails></item>"
            + "</item></root>");
    Files.writeString(itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost><item><CostType value=\"IDENTIFY\"/><Grade value=\"RARE\"/>"
            + "<LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/><Materials/></item></IdentifyCost></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static SoloBalance soloBalance() {
    var props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    return SoloBalance.from(props);
  }

  private static Session loginSession(GameContext ctx, EmbeddedChannel channel) {
    var session = new Session("reid-sync-preview", channel, Stage.GAME);
    session.account("tester");
    session.accountId(10L);
    session.selectCharacter(ctx.characters().findById(101));
    session.playerSerial(101);
    session.villageEntry(true);
    session.combatPlayerHp(1000);
    return session;
  }

  private static byte[] buildReidentifyPayload(
      String itemId,
      String protectorId,
      long tab,
      int slot,
      String evalId,
      List<Map.Entry<Long, String>> changeOptions) {
    var pw =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(itemId))
            .bytes(RoleListBuilder.wstr(protectorId))
            .u32(tab)
            .u16(slot)
            .bytes(RoleListBuilder.wstr(evalId))
            .fieldTag("ChangeOptions")
            .u16(Phase8EconomyCodec.MAP_TAG)
            .u32(changeOptions.size());
    for (var entry : changeOptions) {
      pw.u32(entry.getKey()).bytes(RoleListBuilder.wstr(entry.getValue()));
    }
    return pw.toByteArray();
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int b) {
    int c = crc ^ ((b & 0xFF) << 8);
    for (int i = 0; i < 8; i++) {
      c = (c & 0x8000) != 0 ? ((c << 1) ^ 0x8005) & 0xFFFF : (c << 1) & 0xFFFF;
    }
    return c;
  }

  private static List<Packet> dispatchAndDrain(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet uplink) {
    req(EconomyPacketRouter.tryHandle(ctx, session, uplink), "EconomyPacketRouter must handle packet");
    var out = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int len = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int op = data.readUnsignedShortLE();
        byte[] body = new byte[len - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static long pendingCount(Database db, long owner, long instanceId) throws Exception {
    try (var c = db.open()) {
      return EquipmentIdentificationValues.listPendingInstanceIds(c, owner).stream()
          .filter(id -> id == instanceId)
          .count();
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (var c = db.open(); var st = c.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryIdentifyStats(Database db, long instanceId) throws Exception {
    var sb = new StringBuilder();
    try (var c = db.open();
        var ps =
            c.prepareStatement(
                "SELECT status_key,value FROM equipment_instance_status "
                    + "WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify' "
                    + "ORDER BY status_key")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          sb.append(rs.getString(1)).append('=').append(rs.getDouble(2)).append(';');
        }
      }
    }
    return sb.toString();
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void req(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAILED: " + msg);
    }
  }
}
