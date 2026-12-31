// 【模块职责】验证银行仓页容量守卫、初始化单事务快照、删物旧项回执与词条预览编码。
// 【上游入口与下游输出】驱动 BankService 与 BankSync.handle，解码 0x91BA/0xF7A5/0x7167 等原生帧。
// 【线程模型与不变量】每次使用独立临时 SQLite 库，结束时关闭 GameContext、EmbeddedChannel 并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 build.py 后编译并执行本类，确保四类回归断言全部通过。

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
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class L133BankPageAndSyncFrameTest {
  private static final int CHAR_ID = 201;
  private static final int ACCOUNT_ID = 20;
  private static final int CAT_PERSONAL = 0;

  private static final int OP_INIT_C2S = 0xE8DF;
  private static final int OP_INIT_S2C = 0x063B;
  private static final int OP_PUT_ITEM_C2S = 0x8D61;
  private static final int OP_PUT_ITEM_S2C = 0x7ACE;
  private static final int OP_MOVE_ITEM_C2S = 0x61E5;
  private static final int OP_MOVE_ITEM_S2C = 0xA97A;
  private static final int OP_REFRESH_C2S = 0xC9D5;
  private static final int OP_REFRESH_S2C = 0xD9CB;
  private static final int OP_REARRANGE_C2S = 0xE2A8;
  private static final int OP_REARRANGE_S2C = 0x2F14;
  private static final int OP_REMOVE_C2S = 0x1996;
  private static final int OP_REMOVE_S2C = 0x7D9C;

  private static final int OP_SET_CAPACITY = 0x91BA;
  private static final int OP_SET_GOLD = 0x9566;
  private static final int OP_SET_ITEM = 0x7167;
  private static final int OP_SET_PAGE_ITEMS = 0xF7A5;

  private interface Action {
    void run() throws Exception;
  }

  private record DecodedPage(int category, int page, int pageCapacity, Map<Integer, Map<String, Object>> items) {}

  private record DecodedSetItem(
      int category, int page, int slot, Map<String, Object> oldItem, Map<String, Object> newItem) {}

  private L133BankPageAndSyncFrameTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l133-bank-sync-test-");
    Path dbPath = work.resolve("l133-bank.db");
    try {
      verifyAll(dbPath);
      System.out.println("PASS: L133BankPageAndSyncFrameTest (guard + atomic init + remove oldItem + status preview)");
    } finally {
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
    try (var ctx = newGameContext(config, db)) {
      var channel = new EmbeddedChannel();
      try {
        var session = bindSession(ctx, channel);
        var bank = new BankService(db);
        verifyLockedPageGuardAndCapacity(db, bank, ctx, session, channel);
        verifyAtomicInitializeSnapshot(db, bank, ctx, session, channel);
        verifyRemoveOldItemFrames(db, bank, ctx, session, channel);
        verifyStatusPreviewAcrossFrames(db, ctx, session, channel);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void verifyLockedPageGuardAndCapacity(
      Database db, BankService bank, GameContext ctx, Session session, EmbeddedChannel channel)
      throws Exception {
    var init = bank.initialize(CHAR_ID, CAT_PERSONAL);
    require(init.capacity() == 48, "default capacity must be 48");

    expectIllegalArg(() -> bank.pageItems(CHAR_ID, CAT_PERSONAL, 1), "pageItems page=1 must be locked");
    expectIllegalArg(() -> bank.pageItems(CHAR_ID, CAT_PERSONAL, 5), "pageItems page=5 must be locked");
    expectIllegalArg(() -> bank.rearrangePage(CHAR_ID, CAT_PERSONAL, 1), "rearrange page=1 must be locked");
    expectIllegalArg(() -> bank.rearrangePage(CHAR_ID, CAT_PERSONAL, 5), "rearrange page=5 must be locked");

    assertLockedSyncReply(ctx, session, channel, OP_REFRESH_C2S, OP_REFRESH_S2C, 1);
    assertLockedSyncReply(ctx, session, channel, OP_REFRESH_C2S, OP_REFRESH_S2C, 5);
    assertLockedSyncReply(ctx, session, channel, OP_REARRANGE_C2S, OP_REARRANGE_S2C, 1);
    assertLockedSyncReply(ctx, session, channel, OP_REARRANGE_C2S, OP_REARRANGE_S2C, 5);

    var expanded = bank.expand(CHAR_ID, CAT_PERSONAL);
    require(expanded.capacity() == 96, "expanded capacity must be 96");

    byte[] page1Req = new PacketWriter().u32(CAT_PERSONAL).u32(1).toByteArray();
    require(BankSync.handle(ctx, session, checkedPacket(OP_REFRESH_C2S, page1Req, 1)), "refresh page 1 handled");
    var refreshPackets = drainPackets(channel);
    require(refreshPackets.size() == 2, "refresh page 1 packet count");
    var pageFrame = decodePageFrame(refreshPackets.get(0));
    require(pageFrame.page() == 1 && pageFrame.pageCapacity() == 48, "expanded page 1 capacity must be 48");
    require(new PacketReader(refreshPackets.get(1).body()).u32() == 0, "refresh page 1 result=0");

    require(BankSync.handle(ctx, session, checkedPacket(OP_REARRANGE_C2S, page1Req, 2)), "rearrange page 1 handled");
    var rearrangePackets = drainPackets(channel);
    require(rearrangePackets.size() == 2, "rearrange page 1 packet count");
    var rearrangedFrame = decodePageFrame(rearrangePackets.get(0));
    require(rearrangedFrame.page() == 1 && rearrangedFrame.pageCapacity() == 48, "rearranged page 1 capacity=48");
    require(new PacketReader(rearrangePackets.get(1).body()).u32() == 0, "rearrange page 1 result=0");

    // Partial-page capacity (60 slots -> page 1 has 12 slots, page 2 remains locked).
    exec(db, "UPDATE p8_bank_account SET capacity=60 WHERE owner_id=201 AND category=0");
    require(BankSync.handle(ctx, session, checkedPacket(OP_REFRESH_C2S, page1Req, 3)), "partial page 1 handled");
    var partialPackets = drainPackets(channel);
    require(decodePageFrame(partialPackets.get(0)).pageCapacity() == 12, "partial page 1 capacity must be 12");
    assertLockedSyncReply(ctx, session, channel, OP_REFRESH_C2S, OP_REFRESH_S2C, 2);
    exec(db, "UPDATE p8_bank_account SET capacity=96 WHERE owner_id=201 AND category=0");
    System.out.println("PASS [1/4]: locked page guard and real pageCapacity verified");
  }

  private static void assertLockedSyncReply(
      GameContext ctx, Session session, EmbeddedChannel channel, int reqOp, int respOp, int page) {
    byte[] req = new PacketWriter().u32(CAT_PERSONAL).u32(page).toByteArray();
    require(BankSync.handle(ctx, session, checkedPacket(reqOp, req, 1)), "locked request must be handled");
    var packets = drainPackets(channel);
    require(packets.size() == 1 && packets.get(0).opcode() == respOp, "locked page must emit single error reply");
    require(new PacketReader(packets.get(0).body()).u32() == 1, "locked page error result must be 1");
  }

  private static void verifyAtomicInitializeSnapshot(
      Database db, BankService bank, GameContext ctx, Session session, EmbeddedChannel channel)
      throws Exception {
    exec(
        db,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) VALUES"
            + "(201,0,0,2,99,'Mat_Potion',5,0,'COMMON',0,''),"
            + "(201,0,1,0,99,'Mat_Potion',2,0,'COMMON',0,'')");
    byte[] initReq = new PacketWriter().u32(CAT_PERSONAL).toByteArray();
    require(BankSync.handle(ctx, session, checkedPacket(OP_INIT_C2S, initReq, 1)), "init handled");
    var packets = drainPackets(channel);
    require(packets.size() == 4, "init must emit 4 frames");
    require(packets.get(0).opcode() == OP_SET_CAPACITY, "frame 0 is 0x91BA");
    require(packets.get(1).opcode() == OP_SET_GOLD, "frame 1 is 0x9566");
    require(packets.get(2).opcode() == OP_SET_PAGE_ITEMS, "frame 2 is 0xF7A5");
    require(packets.get(3).opcode() == OP_INIT_S2C, "frame 3 is 0x063B");

    var capReader = new PacketReader(packets.get(0).body());
    require(capReader.u32() == CAT_PERSONAL, "0x91BA category");
    require(capReader.u32() == 96, "0x91BA capacity");
    require(capReader.u32() == 2, "0x91BA totalItems must match DB snapshot");

    var page0 = decodePageFrame(packets.get(2));
    require(page0.page() == 0 && page0.pageCapacity() == 48, "init page 0 header");
    require(page0.items().size() == 1 && page0.items().containsKey(2), "init page 0 item at slot 2");
    require(number(page0.items().get(2), "StackCount").intValue() == 5, "init page 0 stack count");
    require(new PacketReader(packets.get(3).body()).u32() == 0, "0x063B result=0");

    // Remove the page 1 helper item so remaining tests start cleanly with slot 2 on page 0.
    bank.removeItem(CHAR_ID, CAT_PERSONAL, 1, 0, 2);
    System.out.println("PASS [2/4]: initializeBank atomic single-transaction snapshot verified");
  }

  private static void verifyRemoveOldItemFrames(
      Database db, BankService bank, GameContext ctx, Session session, EmbeddedChannel channel)
      throws Exception {
    long expectedSerial = bank.pageItems(CHAR_ID, CAT_PERSONAL, 0).get(0).id();

    // Partial remove: 5 -> 3.
    byte[] partialReq =
        new PacketWriter().u32(CAT_PERSONAL).u32(0).u32(2).u32(2).toByteArray();
    require(BankSync.handle(ctx, session, checkedPacket(OP_REMOVE_C2S, partialReq, 1)), "partial remove handled");
    var partialPackets = drainPackets(channel);
    require(partialPackets.size() == 2, "partial remove emits 2 packets");
    require(partialPackets.get(0).opcode() == OP_SET_ITEM, "partial remove emits 0x7167");
    require(partialPackets.get(1).opcode() == OP_REMOVE_S2C, "partial remove emits 0x7D9C");
    var partialItem = decodeSetItemFrame(partialPackets.get(0));
    require(number(partialItem.oldItem(), "Serial").longValue() == expectedSerial, "partial OldItem serial");
    require(number(partialItem.oldItem(), "StackCount").intValue() == 5, "partial OldItem stack=5");
    require(number(partialItem.newItem(), "Serial").longValue() == expectedSerial, "partial NewItem serial");
    require(number(partialItem.newItem(), "StackCount").intValue() == 3, "partial NewItem stack=3");
    require(new PacketReader(partialPackets.get(1).body()).u32() == 0, "partial remove result=0");

    // Full remove: 3 -> 0 (deleted).
    byte[] fullReq =
        new PacketWriter().u32(CAT_PERSONAL).u32(0).u32(2).u32(3).toByteArray();
    require(BankSync.handle(ctx, session, checkedPacket(OP_REMOVE_C2S, fullReq, 2)), "full remove handled");
    var fullPackets = drainPackets(channel);
    require(fullPackets.size() == 2, "full remove emits 2 packets");
    var fullItem = decodeSetItemFrame(fullPackets.get(0));
    require(number(fullItem.oldItem(), "Serial").longValue() == expectedSerial, "full OldItem serial");
    require(number(fullItem.oldItem(), "StackCount").intValue() == 3, "full OldItem stack=3");
    require(number(fullItem.newItem(), "ItemHash").longValue() == 0L, "full NewItem must be empty");
    require(new PacketReader(fullPackets.get(1).body()).u32() == 0, "full remove result=0");
    System.out.println("PASS [3/4]: removeBankItem OldItem/NewItem frames verified for partial & full delete");
  }

  private static void verifyStatusPreviewAcrossFrames(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(5001,201," + SlotKey.of(1) + ",1,500001,0,101,'EQ_Test_Blade',0,1,0,9,'RARE',88.5,'')");
    exec(
        db,
        "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES"
            + "(5001,'STATUS','ATTACK_POWER',125.5,'IDENTIFY'),"
            + "(5001,'STATUS','CRIT_RATE',7.25,'IDENTIFY'),"
            + "(5001,'ENHANCE','ENH_ATK',42.0,'ENHANCE'),"
            + "(5001,'BASE','BASE_ATK',99.0,'BASE')");

    // 1) Deposit via BankSync (0x8D61) -> 0x7167 (INPUT_ITEM) must carry status & enhance factors.
    byte[] putReq =
        new PacketWriter()
            .u32(0).u32(1).u32(1)
            .u32(CAT_PERSONAL).u32(0).u32(4)
            .u8(0)
            .toByteArray();
    require(BankSync.handle(ctx, session, checkedPacket(OP_PUT_ITEM_C2S, putReq, 1)), "deposit handled");
    var putPackets = drainPackets(channel);
    require(putPackets.size() == 3 && putPackets.get(1).opcode() == OP_SET_ITEM, "deposit emits 0x7167");
    require(new PacketReader(putPackets.get(2).body()).u32() == 0, "deposit result=0");
    var putItem = decodeSetItemFrame(putPackets.get(1));
    require(number(putItem.oldItem(), "ItemHash").longValue() == 0L, "deposit OldItem empty");
    assertExpectedPreviewStatus(putItem.newItem(), "deposit 0x7167 NewItem");

    // 2) Refresh page (0xC9D5) -> 0xF7A5 must carry status & enhance factors.
    byte[] page0Req = new PacketWriter().u32(CAT_PERSONAL).u32(0).toByteArray();
    require(BankSync.handle(ctx, session, checkedPacket(OP_REFRESH_C2S, page0Req, 2)), "refresh page 0 handled");
    var refreshPackets = drainPackets(channel);
    var refreshPage = decodePageFrame(refreshPackets.get(0));
    require(refreshPage.items().containsKey(4), "refresh page 0 has slot 4");
    assertExpectedPreviewStatus(refreshPage.items().get(4), "refresh 0xF7A5");

    // 3) Rearrange page (0xE2A8) -> compacts slot 4 to slot 0 and preserves status preview.
    require(BankSync.handle(ctx, session, checkedPacket(OP_REARRANGE_C2S, page0Req, 3)), "rearrange page 0 handled");
    var rearrangePackets = drainPackets(channel);
    var rearrangePage = decodePageFrame(rearrangePackets.get(0));
    require(rearrangePage.items().containsKey(0), "rearranged item at slot 0");
    assertExpectedPreviewStatus(rearrangePage.items().get(0), "rearrange 0xF7A5");

    // 4) Move item slot 0 -> slot 1 (0x61E5) -> both OldItem and NewItem carry status.
    byte[] moveReq =
        new PacketWriter()
            .u32(CAT_PERSONAL).u32(0).u32(0).u32(1)
            .u32(CAT_PERSONAL).u32(0).u32(1)
            .toByteArray();
    require(BankSync.handle(ctx, session, checkedPacket(OP_MOVE_ITEM_C2S, moveReq, 4)), "move handled");
    var movePackets = drainPackets(channel);
    require(movePackets.size() == 3 && movePackets.get(2).opcode() == OP_MOVE_ITEM_S2C, "move packets");
    assertExpectedPreviewStatus(decodeSetItemFrame(movePackets.get(0)).oldItem(), "move src OldItem");
    assertExpectedPreviewStatus(decodeSetItemFrame(movePackets.get(1)).newItem(), "move dst NewItem");

    // 5) Full remove of status-bearing gear (0x1996) -> OldItem must still carry status before CASCADE.
    byte[] removeReq =
        new PacketWriter().u32(CAT_PERSONAL).u32(0).u32(1).u32(1).toByteArray();
    require(BankSync.handle(ctx, session, checkedPacket(OP_REMOVE_C2S, removeReq, 5)), "remove gear handled");
    var removePackets = drainPackets(channel);
    require(removePackets.size() == 2 && removePackets.get(0).opcode() == OP_SET_ITEM, "remove gear 0x7167");
    var removedGear = decodeSetItemFrame(removePackets.get(0));
    assertExpectedPreviewStatus(removedGear.oldItem(), "remove gear 0x7167 OldItem");
    require(number(removedGear.newItem(), "ItemHash").longValue() == 0L, "remove gear NewItem empty");
    System.out.println("PASS [4/4]: p8_bank_item_status STATUS & ENHANCE preview verified across 0xF7A5 & 0x7167");
  }

  private static void assertExpectedPreviewStatus(Map<String, Object> itemFields, String label) {
    Map<String, Float> status = extractFloatPairs(itemFields.get("Status"));
    Map<String, Float> enhance = extractFloatPairs(itemFields.get("EnhanceFactors"));
    require(status.size() == 2, label + " must contain 2 STATUS entries, got " + status);
    require(Float.compare(status.get("ATTACK_POWER"), 125.5f) == 0, label + " ATTACK_POWER mismatch");
    require(Float.compare(status.get("CRIT_RATE"), 7.25f) == 0, label + " CRIT_RATE mismatch");
    require(enhance.size() == 1, label + " must contain 1 ENHANCE entry, got " + enhance);
    require(Float.compare(enhance.get("ENH_ATK"), 42.0f) == 0, label + " ENH_ATK mismatch");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Float> extractFloatPairs(Object raw) {
    var out = new LinkedHashMap<String, Float>();
    if (!(raw instanceof List<?> list)) {
      return out;
    }
    for (Object entry : list) {
      var map = (Map<String, Object>) entry;
      out.put((String) map.get("Key"), ((Number) map.get("Value")).floatValue());
    }
    return out;
  }

  private static DecodedPage decodePageFrame(Packet packet) {
    require(packet.opcode() == OP_SET_PAGE_ITEMS, "expected 0xF7A5");
    byte[] body = packet.body();
    var reader = new PacketReader(body);
    int category = (int) reader.u32();
    int page = (int) reader.u32();
    int pageCapacity = (int) reader.u32();
    require(reader.u16() == OpcodeHash.hash16("Items"), "Items field tag");
    require(reader.u16() == 14652, "Items array tag");
    require(reader.u32() == pageCapacity, "Items array length");
    var items = new LinkedHashMap<Integer, Map<String, Object>>();
    for (int slot = 0; slot < pageCapacity; slot++) {
      require(reader.u16() == OpcodeHash.hash16("item_" + slot), "item_" + slot + " tag");
      var parsed = NativeItemCodec.decodePrefix(body, reader.position());
      if (number(parsed.values(), "ItemHash").longValue() != 0L) {
        items.put(slot, parsed.values());
      }
      reader = new PacketReader(body, parsed.end());
    }
    require(reader.u8() == 1 && reader.position() == body.length, "0xF7A5 trailing bytes");
    return new DecodedPage(category, page, pageCapacity, items);
  }

  private static DecodedSetItem decodeSetItemFrame(Packet packet) {
    require(packet.opcode() == OP_SET_ITEM, "expected 0x7167");
    byte[] body = packet.body();
    var reader = new PacketReader(body);
    int category = (int) reader.u32();
    int page = (int) reader.u32();
    int slot = (int) reader.u32();
    require(reader.u16() == OpcodeHash.hash16("OldItem"), "OldItem tag");
    var oldParsed = NativeItemCodec.decodePrefix(body, reader.position());
    reader = new PacketReader(body, oldParsed.end());
    require(reader.u16() == OpcodeHash.hash16("NewItem"), "NewItem tag");
    var newParsed = NativeItemCodec.decodePrefix(body, reader.position());
    return new DecodedSetItem(category, page, slot, oldParsed.values(), newParsed.values());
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
        CREATE TABLE IF NOT EXISTS equipment_instance_status(
            instance_id INTEGER NOT NULL,
            kind TEXT NOT NULL,
            status_key TEXT NOT NULL,
            value REAL NOT NULL,
            source TEXT NOT NULL,
            PRIMARY KEY (instance_id, kind, status_key)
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
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(20,'l133_tester','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(201,20,0,'L133BankTester',1,60,50000)");
    return db;
  }

  private static GameContext newGameContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session bindSession(GameContext ctx, EmbeddedChannel channel) {
    var role = ctx.characters().findByLoginAndName("l133_tester", "L133BankTester");
    require(role != null && role.id() == CHAR_ID, "test character lookup failed");
    var session = new Session("l133-bank-test", channel, Stage.GAME);
    session.account("l133_tester");
    session.accountId(ACCOUNT_ID);
    session.selectCharacter(role);
    session.playerSerial(CHAR_ID);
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

  private static Number number(Map<String, Object> fields, String key) {
    Object value = fields.get(key);
    require(value instanceof Number, "missing numeric field " + key);
    return (Number) value;
  }

  private static void expectIllegalArg(Action action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
