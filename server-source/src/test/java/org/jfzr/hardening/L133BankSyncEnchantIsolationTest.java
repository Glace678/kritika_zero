// 【模块职责】验证银行同步帧跨角色附魔隔离、自身附魔回显、空附魔降级与损坏 JSON 容错。
// 【上游入口与下游输出】驱动 BankSync.handle、BankSync.setBankItem/setBankPageItems 并解码 0xF7A5/0x7167 原生帧。
// 【线程模型与不变量】每次使用独立临时 SQLite 库并绑定 EnchantService 默认库，结束时清理全局引用与临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 build.py 后编译并执行本类，确保全部隔离与回显断言通过。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankSync;
import org.jfzr.economy.EnchantService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class L133BankSyncEnchantIsolationTest {
  private static final int CHAR_A_ID = 301;
  private static final int CHAR_B_ID = 302;
  private static final int ACCOUNT_A_ID = 30;
  private static final int ACCOUNT_B_ID = 31;
  private static final int CAT_PERSONAL = 0;

  private static final int OP_INIT_C2S = 0xE8DF;
  private static final int OP_PUT_ITEM_C2S = 0x8D61;
  private static final int OP_MOVE_ITEM_C2S = 0x61E5;
  private static final int OP_REFRESH_C2S = 0xC9D5;
  private static final int OP_REARRANGE_C2S = 0xE2A8;
  private static final int OP_REMOVE_C2S = 0x1996;
  private static final int OP_SET_ITEM = 0x7167;
  private static final int OP_SET_PAGE_ITEMS = 0xF7A5;

  private static final String HEROB_SECRET = "ENCHANT_HEROB_SECRET";
  private static final String HEROA_OWN = "ENCHANT_HEROA_OWN";
  private static final String HEROA_DEPOSITED = "ENCHANT_HEROA_DEPOSITED";

  private record DecodedPage(int page, Map<Integer, Map<String, Object>> items) {}

  private record DecodedSetItem(Map<String, Object> oldItem, Map<String, Object> newItem) {}

  private L133BankSyncEnchantIsolationTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l133-bank-enchant-isolation-");
    Path dbPath = work.resolve("l133-bank-enchant.db");
    try {
      verifyAll(dbPath);
      System.out.println("PASS: L133BankSyncEnchantIsolationTest (isolation + own enchants + empty fallback + malformed JSON)");
    } finally {
      EnchantService.clearDefaultDatabase();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(work);
    }
  }

  private static void verifyAll(Path dbPath) throws Exception {
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    var config = ServerConfig.load();
    var db = openIsolatedDb(dbPath);
    EnchantService.installDefaultDatabase(db);
    try (var ctx = newGameContext(config, db)) {
      var channel = new EmbeddedChannel();
      try {
        var sessionA = bindSessionA(ctx, channel);
        seedHeroBSerialCollision(db);
        verifyOwnEnchantAndNoCrossCharacterLeak(db, ctx, sessionA, channel);
        verifyEmptyEnchantDegradation(db, ctx, sessionA, channel);
        verifyDepositMoveRemoveAndCorruptJsonResilience(db, ctx, sessionA, channel);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  @SuppressWarnings("deprecation")
  private static void seedHeroBSerialCollision(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(9001,302," + SlotKey.of(0) + ",0,1,0,101,'EQ_Test_Blade',0,1,0,5,'RARE',100,'')");
    exec(
        db,
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
            + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
            + "VALUES(302,9001,0,'" + HEROB_SECRET + "','Scroll_B','LEGEND','ATTACK_POWER','ADD',999.0,0.0,0,1700000001)");
    // Sanity check: confirm deprecated 9-arg path WOULD leak HeroB enchant for serial=1.
    var leaked = EnchantService.loadWireEnchantsBySerial(1L);
    require(extractEnchantIds(leaked).contains(HEROB_SECRET), "precondition: serial=1 collides with HeroB");
  }

  private static void verifyOwnEnchantAndNoCrossCharacterLeak(
      Database db, GameContext ctx, Session sessionA, EmbeddedChannel channel) throws Exception {
    var bank = new BankService(db);
    bank.initialize(CHAR_A_ID, CAT_PERSONAL);
    exec(
        db,
        "INSERT INTO p8_bank_item(id,owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) "
            + "VALUES(1,301,0,0,2,101,'EQ_Test_Blade',1,7,'EPIC',95.0,'')");
    exec(
        db,
        "INSERT INTO p8_bank_item_ext_attr(bank_item_id,attr_table,row_seq,payload_json) "
            + "VALUES(1,'character_item_enchants',0,"
            + "'[0,\"" + HEROA_OWN + "\",\"Scroll_A\",\"EPIC\",\"CRIT_RATE\",\"ADD\",12.5,0.25,0,1700000002]')");

    // 1) OP_INIT_C2S -> OP_SET_PAGE_ITEMS (0xF7A5)
    byte[] initReq = new PacketWriter().u32(CAT_PERSONAL).toByteArray();
    require(BankSync.handle(ctx, sessionA, checkedPacket(OP_INIT_C2S, initReq, 1)), "init handled");
    var initPackets = drainPackets(channel);
    var initPage = decodePageFrame(initPackets.get(2));
    assertSingleEnchant(initPage.items().get(2), HEROA_OWN, "CRIT_RATE", 12.5f, "init 0xF7A5");

    // 2) OP_REFRESH_C2S -> OP_SET_PAGE_ITEMS (0xF7A5)
    byte[] page0Req = new PacketWriter().u32(CAT_PERSONAL).u32(0).toByteArray();
    require(BankSync.handle(ctx, sessionA, checkedPacket(OP_REFRESH_C2S, page0Req, 2)), "refresh handled");
    var refreshPage = decodePageFrame(drainPackets(channel).get(0));
    assertSingleEnchant(refreshPage.items().get(2), HEROA_OWN, "CRIT_RATE", 12.5f, "refresh 0xF7A5");

    // 3) OP_REARRANGE_C2S -> compacts slot 2 to slot 0 and keeps own enchant
    require(BankSync.handle(ctx, sessionA, checkedPacket(OP_REARRANGE_C2S, page0Req, 3)), "rearrange handled");
    var rearrangePage = decodePageFrame(drainPackets(channel).get(0));
    assertSingleEnchant(rearrangePage.items().get(0), HEROA_OWN, "CRIT_RATE", 12.5f, "rearrange 0xF7A5");

    // 4) OP_MOVE_ITEM_C2S -> OP_SET_ITEM (0x7167) carries own enchant and zero HeroB leak
    byte[] moveReq =
        new PacketWriter()
            .u32(CAT_PERSONAL).u32(0).u32(0).u32(1)
            .u32(CAT_PERSONAL).u32(0).u32(3)
            .toByteArray();
    require(BankSync.handle(ctx, sessionA, checkedPacket(OP_MOVE_ITEM_C2S, moveReq, 4)), "move handled");
    var movePackets = drainPackets(channel);
    assertSingleEnchant(decodeSetItemFrame(movePackets.get(0)).oldItem(), HEROA_OWN, "CRIT_RATE", 12.5f, "move OldItem");
    assertSingleEnchant(decodeSetItemFrame(movePackets.get(1)).newItem(), HEROA_OWN, "CRIT_RATE", 12.5f, "move NewItem");
    System.out.println("PASS [1/3]: CharA bank id=1 shows ENCHANT_HEROA_OWN without leaking ENCHANT_HEROB_SECRET");
  }

  private static void verifyEmptyEnchantDegradation(
      Database db, GameContext ctx, Session sessionA, EmbeddedChannel channel) throws Exception {
    // Public overloads with no preview must degrade safely to List.of() even when id=1 collides with HeroB.
    var collidingItem = new BankService.BankItem(1L, 0, 0, 101L, "EQ_Test_Blade", 1, 0, "COMMON", 100.0, "");
    var setItemPacket = BankSync.setBankItem(CAT_PERSONAL, 0, 0, null, collidingItem, "INPUT_ITEM");
    var setItemDecoded = decodeSetItemFrame(setItemPacket);
    assertNoEnchants(setItemDecoded.newItem(), "public setBankItem id=1");

    var setPagePacket = BankSync.setBankPageItems(CAT_PERSONAL, 0, 48, List.of(collidingItem), true);
    var setPageDecoded = decodePageFrame(setPagePacket);
    assertNoEnchants(setPageDecoded.items().get(0), "public setBankPageItems id=1");

    // Unenchanted DB item with colliding id=2 matching HeroB serial=2.
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(9002,302," + SlotKey.of(1) + ",1,2,0,101,'EQ_Test_Blade',0,1,0,0,'COMMON',100,'')");
    exec(
        db,
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
            + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
            + "VALUES(302,9002,0,'" + HEROB_SECRET + "','Scroll_B','LEGEND','ATTACK_POWER','ADD',500.0,0.0,0,1700000003)");
    exec(
        db,
        "INSERT INTO p8_bank_item(id,owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) "
            + "VALUES(2,301,0,0,5,99,'Mat_Potion',3,0,'COMMON',0,'')");
    byte[] page0Req = new PacketWriter().u32(CAT_PERSONAL).u32(0).toByteArray();
    require(BankSync.handle(ctx, sessionA, checkedPacket(OP_REFRESH_C2S, page0Req, 5)), "refresh empty item");
    var refreshPage = decodePageFrame(drainPackets(channel).get(0));
    assertNoEnchants(refreshPage.items().get(5), "unenchanted bank item id=2");
    System.out.println("PASS [2/3]: empty enchant items safely degrade to List.of() with zero cross-character leakage");
  }

  private static void verifyDepositMoveRemoveAndCorruptJsonResilience(
      Database db, GameContext ctx, Session sessionA, EmbeddedChannel channel) throws Exception {
    // Deposit an enchanted item from CharA bag into bank -> 0x7167 NewItem carries deposited enchant.
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(8001,301," + SlotKey.of(2) + ",2,800001,0,101,'EQ_Test_Blade',0,1,0,3,'RARE',90.0,'')");
    exec(
        db,
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
            + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
            + "VALUES(301,8001,0,'" + HEROA_DEPOSITED + "','Scroll_D','RARE','ATTACK_POWER','ADD',77.5,0.1,0,1700000004)");
    byte[] putReq =
        new PacketWriter()
            .u32(0).u32(2).u32(1)
            .u32(CAT_PERSONAL).u32(0).u32(6)
            .u8(0)
            .toByteArray();
    require(BankSync.handle(ctx, sessionA, checkedPacket(OP_PUT_ITEM_C2S, putReq, 6)), "deposit handled");
    var putPackets = drainPackets(channel);
    assertSingleEnchant(decodeSetItemFrame(putPackets.get(1)).newItem(), HEROA_DEPOSITED, "ATTACK_POWER", 77.5f, "deposit 0x7167");

    // Inject malformed JSON row alongside valid enchant on bank item id=1 -> page must still open cleanly.
    exec(
        db,
        "INSERT INTO p8_bank_item_ext_attr(bank_item_id,attr_table,row_seq,payload_json) "
            + "VALUES(1,'character_item_enchants',1,'[broken-json'),"
            + "(1,'character_item_enchants',2,'[1,\"SHORT_ROW\"]')");
    byte[] page0Req = new PacketWriter().u32(CAT_PERSONAL).u32(0).toByteArray();
    require(BankSync.handle(ctx, sessionA, checkedPacket(OP_REFRESH_C2S, page0Req, 7)), "refresh with corrupt row");
    var resilientPage = decodePageFrame(drainPackets(channel).get(0));
    assertSingleEnchant(resilientPage.items().get(3), HEROA_OWN, "CRIT_RATE", 12.5f, "corrupt JSON resilience");

    // Remove bank item at slot 6 -> OldItem still preserves its own enchant before CASCADE delete.
    byte[] removeReq = new PacketWriter().u32(CAT_PERSONAL).u32(0).u32(6).u32(1).toByteArray();
    require(BankSync.handle(ctx, sessionA, checkedPacket(OP_REMOVE_C2S, removeReq, 8)), "remove handled");
    var removePackets = drainPackets(channel);
    assertSingleEnchant(decodeSetItemFrame(removePackets.get(0)).oldItem(), HEROA_DEPOSITED, "ATTACK_POWER", 77.5f, "remove 0x7167 OldItem");
    System.out.println("PASS [3/3]: deposit/remove frames and corrupted JSON resilience verified");
  }

  @SuppressWarnings("unchecked")
  private static void assertSingleEnchant(
      Map<String, Object> itemFields, String expectedId, String expectedStat, float expectedVal, String label) {
    require(itemFields != null, label + " item must not be null");
    List<String> ids = extractEnchantIds(itemFields.get("Enchants"));
    require(!ids.contains(HEROB_SECRET), label + " leaked HeroB secret enchant: " + ids);
    require(ids.size() == 1 && expectedId.equals(ids.get(0)), label + " expected [" + expectedId + "], got " + ids);
    var entries = (List<Map<String, Object>>) itemFields.get("Enchants");
    var enchantData = (Map<String, Object>) entries.get(0).get("Value");
    var statuses = (List<Map<String, Object>>) enchantData.get("Statuses");
    var statusNode = (Map<String, Object>) statuses.get(0).get("Value");
    require(expectedStat.equals(statusNode.get("Id")), label + " stat key mismatch: " + statusNode);
    require(Float.compare(((Number) statusNode.get("Value")).floatValue(), expectedVal) == 0,
        label + " stat value mismatch: " + statusNode);
  }

  private static void assertNoEnchants(Map<String, Object> itemFields, String label) {
    require(itemFields != null, label + " item must not be null");
    List<String> ids = extractEnchantIds(itemFields.get("Enchants"));
    require(ids.isEmpty(), label + " expected empty enchants, got " + ids);
  }

  @SuppressWarnings("unchecked")
  private static List<String> extractEnchantIds(Object raw) {
    var ids = new ArrayList<String>();
    if (!(raw instanceof List<?> list)) {
      return ids;
    }
    for (Object item : list) {
      var entry = (Map<String, Object>) item;
      var value = (Map<String, Object>) entry.get("Value");
      if (value != null && value.get("Id") instanceof String id) {
        ids.add(id);
      }
    }
    return ids;
  }

  private static DecodedPage decodePageFrame(Packet packet) {
    require(packet.opcode() == OP_SET_PAGE_ITEMS, "expected 0xF7A5");
    byte[] body = packet.body();
    var reader = new PacketReader(body);
    reader.u32();
    int page = (int) reader.u32();
    int pageCapacity = (int) reader.u32();
    require(reader.u16() == OpcodeHash.hash16("Items"), "Items tag");
    require(reader.u16() == 14652, "Items array tag");
    require(reader.u32() == pageCapacity, "Items array len");
    var items = new LinkedHashMap<Integer, Map<String, Object>>();
    for (int slot = 0; slot < pageCapacity; slot++) {
      require(reader.u16() == OpcodeHash.hash16("item_" + slot), "item_" + slot + " tag");
      var parsed = NativeItemCodec.decodePrefix(body, reader.position());
      if (((Number) parsed.values().get("ItemHash")).longValue() != 0L) {
        items.put(slot, parsed.values());
      }
      reader = new PacketReader(body, parsed.end());
    }
    return new DecodedPage(page, items);
  }

  private static DecodedSetItem decodeSetItemFrame(Packet packet) {
    require(packet.opcode() == OP_SET_ITEM, "expected 0x7167");
    byte[] body = packet.body();
    var reader = new PacketReader(body);
    reader.u32();
    reader.u32();
    reader.u32();
    require(reader.u16() == OpcodeHash.hash16("OldItem"), "OldItem tag");
    var oldParsed = NativeItemCodec.decodePrefix(body, reader.position());
    reader = new PacketReader(body, oldParsed.end());
    require(reader.u16() == OpcodeHash.hash16("NewItem"), "NewItem tag");
    var newParsed = NativeItemCodec.decodePrefix(body, reader.position());
    return new DecodedSetItem(oldParsed.values(), newParsed.values());
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'LOW',
            durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1,
            equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT,
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_item_enchants(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            inventory_id INTEGER NOT NULL,
            slot_index INTEGER NOT NULL DEFAULT 0,
            enchant_id TEXT NOT NULL,
            scroll_item_id TEXT NOT NULL DEFAULT '',
            grade TEXT NOT NULL DEFAULT '',
            stat_key TEXT NOT NULL,
            increase_type TEXT NOT NULL DEFAULT 'ADD',
            stat_value REAL NOT NULL DEFAULT 0.0,
            relative_rate REAL NOT NULL DEFAULT 0.0,
            market_product_id INTEGER NOT NULL DEFAULT 0,
            applied_at INTEGER NOT NULL,
            UNIQUE(inventory_id, slot_index)
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY,
            Id TEXT NOT NULL,
            BindType TEXT DEFAULT 'NONE',
            InventoryTab TEXT DEFAULT 'EQUIP_TAB',
            MaxStackCount INTEGER DEFAULT 1
        )
        """);
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) VALUES"
            + "(99,'Mat_Potion','NONE','MATERIAL_TAB',999),"
            + "(101,'EQ_Test_Blade','NONE','EQUIP_TAB',1)");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(30,'l133_char_a',''),(31,'l133_char_b','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
            + "(301,30,0,'HeroA',1,60,50000),"
            + "(302,31,0,'HeroB',1,60,50000)");
    return db;
  }

  private static GameContext newGameContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session bindSessionA(GameContext ctx, EmbeddedChannel channel) {
    var role = ctx.characters().findByLoginAndName("l133_char_a", "HeroA");
    require(role != null && role.id() == CHAR_A_ID, "HeroA lookup failed");
    var session = new Session("l133-bank-enchant-test", channel, Stage.GAME);
    session.account("l133_char_a");
    session.accountId(ACCOUNT_A_ID);
    session.selectCharacter(role);
    session.playerSerial(CHAR_A_ID);
    session.currentStage("Ep01Village");
    session.villageEntry(true);
    session.combatPlayerHp(100);
    return session;
  }

  private static Packet checkedPacket(int opcode, byte[] payload, int sequence) {
    var body = ByteBuffer.allocate(payload.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    body.put(payload).put((byte) sequence);
    int length = FrameCodec.HEADER_LEN + body.capacity();
    var input = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    input
        .putShort((short) length)
        .putShort((short) FrameCodec.HASH_NETSTREAM)
        .putShort((short) opcode);
    input.put(body.array(), 0, body.position());
    int crc = 0;
    for (byte value : input.array()) {
      crc = crcStep(crc, value);
    }
    body.put((byte) (crc >>> 8)).put((byte) crc);
    return new Packet(opcode, body.array());
  }

  private static int crcStep(int crc, byte value) {
    int next = crc ^ ((value & 255) << 8);
    for (int i = 0; i < 8; i++) {
      int poly = (next & 32768) == 0 ? 0 : 0x8005;
      next = ((next << 1) ^ poly) & 65535;
    }
    return next;
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "frame signature");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "frame length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
