// 【模块职责】验证 PackageUseService 在单钥匙、多钥匙、跨槽位与批量开包场景下的 0xED8C 扣减增量编码。
// 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 PackageUseService.open 与 buildUsedWithDelta，校验 60812 尾偏移 length-12。
// 【线程模型与不变量】单线程隔离临时库与 EmbeddedChannel，不触碰生产库；验证后释放通道并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后执行 java -ea org.jfzr.feature.PackageUseKeyDeltaTest，覆盖 -1、-N 及非正消耗边界。

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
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
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class PackageUseKeyDeltaTest {
  private static int assertions = 0;

  private PackageUseKeyDeltaTest() {}

  public static void main(String[] args) throws Exception {
    runEndToEndKeyDeltaCases();
    System.out.println("PASS PackageUseKeyDeltaTest (" + assertions + " assertions)");
  }

  private static void runEndToEndKeyDeltaCases() throws Exception {
    Path dir = Files.createTempDirectory("pkg-key-delta-");
    Path dbPath = dir.resolve("delta.db");
    Path cfgPath = dir.resolve("delta.properties");
    Properties props = new Properties();
    props.setProperty("db.path", dbPath.toString());
    props.setProperty("singleplayer.rebalance.enabled", "false");
    try (var out = Files.newOutputStream(cfgPath)) {
      props.store(out, "package key delta test");
    }
    ServerConfig config = loadConfig(cfgPath);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFixture(db);
      GameContext ctx = openContext(config, db);
      EmbeddedChannel ch = new EmbeddedChannel();
      try {
        Session session = createSession(ch);
        verifySingleKeyConsumption(ctx, session, ch);
        verifyMultiKeySingleSlotConsumption(ctx, session, ch);
        verifyMultiKeySplitSlotConsumption(ctx, session, ch);
        verifyBatchOpenTenKeysToZero(ctx, session, ch);
        verifyBuildUsedWithDeltaEdgeCases();
      } finally {
        ch.finishAndReleaseAll();
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(cfgPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void verifySingleKeyConsumption(
      GameContext ctx, Session session, EmbeddedChannel ch) {
    drainPackets(ch);
    byte[] req = buildPackageOpenRequest("Box_Key1", Map.of(), 1, 1, 0);
    PackageUseService.open(ctx, session, new Packet(0, req));
    List<Packet> inv = filterInvPackets(drainPackets(ch));
    check(inv.size() == 3, "single-key open emits box + key + reward 60812, got=" + inv.size());
    assertInvDelta(inv.get(0), 1L, 0L, 0L, -1);
    assertInvDelta(inv.get(1), 1L, 10L, 0L, -1);
  }

  private static void verifyMultiKeySingleSlotConsumption(
      GameContext ctx, Session session, EmbeddedChannel ch) {
    drainPackets(ch);
    byte[] req = buildPackageOpenRequest("Box_Key3", Map.of(), 1, 1, 1);
    PackageUseService.open(ctx, session, new Packet(0, req));
    List<Packet> inv = filterInvPackets(drainPackets(ch));
    check(inv.size() == 3, "multi-key single-slot open emits 3 packets, got=" + inv.size());
    assertInvDelta(inv.get(0), 1L, 1L, 0L, -1);
    assertInvDelta(inv.get(1), 1L, 11L, 7L, -3);
  }

  private static void verifyMultiKeySplitSlotConsumption(
      GameContext ctx, Session session, EmbeddedChannel ch) {
    drainPackets(ch);
    byte[] req = buildPackageOpenRequest("Box_Key3_Split", Map.of(), 1, 1, 2);
    PackageUseService.open(ctx, session, new Packet(0, req));
    List<Packet> inv = filterInvPackets(drainPackets(ch));
    check(inv.size() == 4, "multi-key split-slot open emits 4 packets, got=" + inv.size());
    assertInvDelta(inv.get(0), 1L, 2L, 0L, -1);
    assertInvDelta(inv.get(1), 1L, 12L, 0L, -2);
    assertInvDelta(inv.get(2), 1L, 13L, 4L, -1);
  }

  private static void verifyBatchOpenTenKeysToZero(
      GameContext ctx, Session session, EmbeddedChannel ch) {
    drainPackets(ch);
    byte[] req = buildPackageOpenRequest("Box_Key5_Batch", Map.of(), 2, 1, 3);
    PackageUseService.open(ctx, session, new Packet(0, req));
    List<Packet> inv = filterInvPackets(drainPackets(ch));
    check(inv.size() == 3, "batch open 2x5 keys emits 3 packets, got=" + inv.size());
    assertInvDelta(inv.get(0), 1L, 3L, 1L, -2);
    assertInvDelta(inv.get(1), 1L, 14L, 0L, -10);
  }

  private static void verifyBuildUsedWithDeltaEdgeCases() {
    FeatureDb.InvRow emptyBefore = new FeatureDb.InvRow(901L, 20, 1, 204L, "Key_Single", 0, false, "");
    byte[] zeroPayload = PackageUseService.buildUsedWithDelta(emptyBefore, 0);
    check(readLittleEndianInt32(zeroPayload, zeroPayload.length - 12) == 0,
        "consumed == 0 writes delta 0");

    FeatureDb.InvRow negativeConsumedBefore =
        new FeatureDb.InvRow(902L, 21, 1, 204L, "Key_Single", 1, false, "");
    byte[] clampedPayload = PackageUseService.buildUsedWithDelta(negativeConsumedBefore, 3);
    check(readLittleEndianInt32(clampedPayload, clampedPayload.length - 12) == 0,
        "before.count() < remaining never writes positive delta");

    FeatureDb.InvRow tenBefore = new FeatureDb.InvRow(903L, 22, 1, 204L, "Key_Single", 10, false, "");
    byte[] tenPayload = PackageUseService.buildUsedWithDelta(tenBefore, 0);
    check(readLittleEndianInt32(tenPayload, tenPayload.length - 12) == -10,
        "10 -> 0 writes delta -10");
  }

  private static void seedFixture(Database db) throws Exception {
    db.applySchema();
    exec(db,
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType TEXT,Id TEXT)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
            + "MaxStackCount INT,MaxPossessionLimit INT,Grade TEXT,EquipInfo_MaxDurability REAL,"
            + "ItemLevel TEXT DEFAULT '1',EquipInfo_EquipPart TEXT DEFAULT '',src_file TEXT DEFAULT '',"
            + "EquipInfo_Status_key TEXT DEFAULT '',EquipInfo_Status_value TEXT DEFAULT '',EquipInfo_BaseStatusId TEXT DEFAULT '')",
        "CREATE TABLE IF NOT EXISTS item_detail(equip_id INT,attack_power REAL)",
        "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INT,kind TEXT,status_key TEXT,value REAL)",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INT,scope TEXT)",
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY,value TEXT)",
        "CREATE TABLE IF NOT EXISTS consumable_item_definition(item_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE IF NOT EXISTS consumable_package_definition(package_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INT)",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INT,slot_key INT,slot_index INT,item_serial INT,item_serial_hi INT,item_id TEXT,item_row_id INT,grade TEXT,durability REAL,stack_count INT,equipped INT,tab INT,enhance_level INT DEFAULT 0,option_choice TEXT,expire_time TEXT DEFAULT '',UNIQUE(character_id,tab,slot_index))",
        "CREATE TABLE IF NOT EXISTS character_item_cooldown(character_id INT,category TEXT,expires_ms INT,PRIMARY KEY(character_id,category))",
        "CREATE TABLE IF NOT EXISTS character_item_use_event(event_id TEXT,character_id INT,item_id TEXT,inventory_id INT,effect TEXT,result_detail TEXT)",
        "INSERT OR REPLACE INTO account(id,login,password_hash,cash_point) VALUES(1,'tester','',0)",
        "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(1,1,0,'Hero',1,60,5000)",
        "INSERT OR REPLACE INTO ClassInfo VALUES(1,'1','warrior')",
        "INSERT OR REPLACE INTO inventory_tab_map VALUES('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')",
        "INSERT OR REPLACE INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')",
        "INSERT OR REPLACE INTO gameplay_setting VALUES('consumable.max_package_open','10')",
        "INSERT OR REPLACE INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability) VALUES"
            + "(200,'Box_Key1','CONSUME_TAB',10,0,'HIGH',0.0),"
            + "(201,'Box_Key3','CONSUME_TAB',10,0,'HIGH',0.0),"
            + "(202,'Box_Key3_Split','CONSUME_TAB',10,0,'HIGH',0.0),"
            + "(203,'Box_Key5_Batch','CONSUME_TAB',10,0,'HIGH',0.0),"
            + "(204,'Key_Single','CONSUME_TAB',20,0,'LOW',0.0),"
            + "(205,'Key_Multi','CONSUME_TAB',20,0,'LOW',0.0),"
            + "(206,'Key_Split','CONSUME_TAB',20,0,'LOW',0.0),"
            + "(207,'Key_Batch','CONSUME_TAB',20,0,'LOW',0.0),"
            + "(208,'Material_Ore','MATERIAL_TAB',99,0,'LOW',0.0)");
    seedRulesAndInventory(db);
  }

  private static void seedRulesAndInventory(Database db) throws Exception {
    String openXml = "<item><UsableInfo><UseEffect type=\"wstring\" value=\"OPEN_ITEMPACKAGE\"/>"
        + "<CooldownCategory type=\"wstring\" value=\"NONE\"/>"
        + "<CanUseInVillage type=\"bool\" value=\"true\"/>"
        + "<Params type=\"associative_array\"><item type=\"pair\">"
        + "<key type=\"wstring\" value=\"ItemPackageId\"/>"
        + "<value type=\"wstring\" value=\"%s\"/></item></Params></UsableInfo></item>";
    for (String id : List.of("Box_Key1", "Box_Key3", "Box_Key3_Split", "Box_Key5_Batch")) {
      exec(db, "INSERT OR REPLACE INTO consumable_item_definition VALUES('"
          + id + "','" + String.format(openXml, id) + "')");
    }
    exec(db,
        "INSERT OR REPLACE INTO consumable_package_definition VALUES"
            + "('Box_Key1','" + keyedPkgXml("Key_Single", 1) + "'),"
            + "('Box_Key3','" + keyedPkgXml("Key_Multi", 3) + "'),"
            + "('Box_Key3_Split','" + keyedPkgXml("Key_Split", 3) + "'),"
            + "('Box_Key5_Batch','" + keyedPkgXml("Key_Batch", 5) + "')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
            + "(301,1,0,0,8001,0,'Box_Key1',200,'HIGH',0,1,0,1),"
            + "(302,1,1,1,8002,0,'Box_Key3',201,'HIGH',0,1,0,1),"
            + "(303,1,2,2,8003,0,'Box_Key3_Split',202,'HIGH',0,1,0,1),"
            + "(304,1,3,3,8004,0,'Box_Key5_Batch',203,'HIGH',0,3,0,1),"
            + "(310,1,10,10,8010,0,'Key_Single',204,'LOW',0,1,0,1),"
            + "(311,1,11,11,8011,0,'Key_Multi',205,'LOW',0,10,0,1),"
            + "(312,1,12,12,8012,0,'Key_Split',206,'LOW',0,2,0,1),"
            + "(313,1,13,13,8013,0,'Key_Split',206,'LOW',0,5,0,1),"
            + "(314,1,14,14,8014,0,'Key_Batch',207,'LOW',0,10,0,1)");
  }

  private static String keyedPkgXml(String keyId, int keyCount) {
    return "<item><PackageLists type=\"array\"><item>"
        + "<RequireItemIds type=\"array\"><item type=\"wstring\" value=\"" + keyId + "\"/></RequireItemIds>"
        + "<RequireItemCount type=\"int\" value=\"" + keyCount + "\"/>"
        + "<ContainedItems type=\"array\"><item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
        + "<Probability type=\"double\" value=\"1\"/><ItemList type=\"array\"><item>"
        + "<Id type=\"wstring\" value=\"Material_Ore\"/><Count type=\"int\" value=\"1\"/></item></ItemList>"
        + "</item></ContainedItems></item></PackageLists></item>";
  }

  private static byte[] buildPackageOpenRequest(
      String item, Map<String, Integer> selected, int count, int tab, int slot) {
    PacketWriter w = new PacketWriter()
        .bytes(RoleListBuilder.wstr(item))
        .bytes(RoleListBuilder.wstr(""))
        .u16(OpcodeHash.hash16("SelectItemIds"))
        .u16(OpcodeHash.hash16("associative_array"))
        .u32(selected.size());
    for (var entry : selected.entrySet()) {
      w.bytes(RoleListBuilder.wstr(entry.getKey())).u32(entry.getValue());
    }
    return w.u32(count).u32(tab).u16(slot).u8(0).toByteArray();
  }

  private static void assertInvDelta(
      Packet packet, long expectedTab, long expectedSlot, long expectedStack, int expectedDelta) {
    byte[] body = packet.body();
    check(body.length >= 12, "60812 payload length >= 12");
    int rawDelta = readLittleEndianInt32(body, body.length - 12);
    check(rawDelta == expectedDelta,
        "60812 raw delta mismatch at slot " + expectedSlot + ": expected=" + expectedDelta + " got=" + rawDelta);
    Map<String, Object> decoded = ActorInventoryNativeCodec.decode(60812, body).values();
    check(((Number) decoded.get("TabIndex")).longValue() == expectedTab, "TabIndex mismatch");
    check(((Number) decoded.get("SlotIndex")).longValue() == expectedSlot, "SlotIndex mismatch");
    check(((Number) decoded.get("DeltaStackCount")).intValue() == expectedDelta,
        "decoded DeltaStackCount mismatch");
    @SuppressWarnings("unchecked")
    Map<String, Object> itemInfo = (Map<String, Object>) decoded.get("ItemInfo");
    if (expectedStack == 0L) {
      check(((Number) itemInfo.get("ItemHash")).longValue() == 0L, "empty slot ItemHash == 0");
    } else {
      check(((Number) itemInfo.get("StackCount")).longValue() == expectedStack, "StackCount mismatch");
    }
  }

  private static int readLittleEndianInt32(byte[] data, int offset) {
    return (data[offset] & 0xFF)
        | ((data[offset + 1] & 0xFF) << 8)
        | ((data[offset + 2] & 0xFF) << 16)
        | ((data[offset + 3] & 0xFF) << 24);
  }

  private static List<Packet> filterInvPackets(List<Packet> frames) {
    return frames.stream().filter(p -> p.opcode() == 60812).toList();
  }

  private static ServerConfig loadConfig(Path cfgPath) throws Exception {
    String prev = System.getProperty("jfzr.config");
    try {
      System.setProperty("jfzr.config", cfgPath.toString());
      return ServerConfig.load();
    } finally {
      if (prev == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", prev);
      }
    }
  }

  private static GameContext openContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session createSession(EmbeddedChannel ch) {
    Session session = new Session("pkg-delta-sess", ch, Stage.GAME);
    session.account("tester");
    session.accountId(1L);
    session.characterId(1);
    session.playerSerial(1001);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    for (Object msg = ch.readOutbound(); msg != null; msg = ch.readOutbound()) {
      if (msg instanceof Packet pkt) {
        out.add(pkt);
      } else if (msg instanceof ByteBuf buf) {
        decodeFramedBuffer(buf, out);
      }
    }
    return out;
  }

  private static void decodeFramedBuffer(ByteBuf buf, List<Packet> out) {
    try {
      byte[] raw = new byte[buf.readableBytes()];
      buf.readBytes(raw);
      int pos = 0;
      while (pos + FrameCodec.HEADER_LEN <= raw.length) {
        int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
        int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
        out.add(new Packet(op, Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len)));
        pos += len;
      }
    } finally {
      buf.release();
    }
  }

  private static void exec(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static void check(boolean condition, String detail) {
    assertions++;
    if (!condition) {
      throw new AssertionError("PackageUseKeyDeltaTest failed: " + detail);
    }
  }
}
