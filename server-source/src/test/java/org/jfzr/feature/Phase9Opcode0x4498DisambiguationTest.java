// 【模块职责】验证 Phase9Wire 与 Phase9GameplayRouter 对 0x4498 撞码的载荷结构双向消歧。
// 【上游入口与下游输出】独立 main 入口；驱动 Phase9Wire.resolveSpec/parse 与 Phase9GameplayRouter.handle。
// 【线程模型与不变量】临时 SQLite 与 EmbeddedChannel 单线程运行，不触碰外部状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】同步验证 8 字节 0x4498 魂石开启、>=40 字节 0x4498 市场列表、0x4496 兼容与城镇门禁。
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class Phase9Opcode0x4498DisambiguationTest {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    testWireLayerDisambiguation();
    Path tmp = Files.createTempDirectory("p9-0x4498-disambig-");
    try {
      testRouterHandleEndToEnd(tmp);
    } finally {
      try (var stream = Files.walk(tmp)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
    System.out.println("PASS Phase9Opcode0x4498DisambiguationTest assertions=" + assertions);
  }

  private static void testWireLayerDisambiguation() {
    byte[] soulBody = new PacketWriter().u32(2).u32(3).toByteArray();
    check(soulBody.length == 8, "UseSoulStone payload is strictly 8 bytes");

    Phase9Wire.Shape soulSpec = Phase9Wire.resolveSpec(0x4498, soulBody);
    check(soulSpec != null, "resolveSpec(0x4498, 8B) returns non-null Shape");
    check(soulSpec.opcode() == 0x4496, "resolveSpec(0x4498, 8B) resolves to 0x4496");
    check("Collection".equals(soulSpec.system()), "resolveSpec(0x4498, 8B) system=Collection");
    check("UseSoulStone".equals(soulSpec.name()), "resolveSpec(0x4498, 8B) name=UseSoulStone");
    check(soulSpec.response() == 0xD47C, "resolveSpec(0x4498, 8B) response=0xD47C");

    Phase9Wire.Request soulReq = Phase9Wire.parse(0x4498, soulBody);
    check(soulReq.shape().opcode() == 0x4496, "parse(0x4498, 8B) shape.opcode=0x4496");
    check(soulReq.shape().response() == 0xD47C, "parse(0x4498, 8B) shape.response=0xD47C");
    check(soulReq.i(0) == 2 && soulReq.i(1) == 3, "parse(0x4498, 8B) preserves slot=2, count=3");

    Phase9Wire.Shape marketShape = Phase9Wire.resolveSpec(0x4498, new byte[45]);
    check(marketShape != null && marketShape.opcode() == 0x4498, "resolveSpec(0x4498, 45B) -> 0x4498");
    check("Market".equals(marketShape.system()), "resolveSpec(0x4498, 45B) system=Market");
    check(
        "RequestProductList".equals(marketShape.name()),
        "resolveSpec(0x4498, 45B) name=RequestProductList");
    check(marketShape.response() == 0x004F, "resolveSpec(0x4498, 45B) response=0x004F");

    byte[] marketBody =
        Phase9Wire.encode(
            new Phase9Wire.Request(
                marketShape, List.of(12, 1, "", 0, 0, 0, 0, 0, "", 0, Map.of(), 0)));
    check(marketBody.length >= 40, "Market RequestProductList payload >= 40 bytes");
    Phase9Wire.Request marketReq = Phase9Wire.parse(0x4498, marketBody);
    check(marketReq.shape().opcode() == 0x4498, "parse(0x4498, marketBody) shape.opcode=0x4498");
    check(marketReq.shape().response() == 0x004F, "parse(0x4498, marketBody) shape.response=0x004F");

    // Legacy 0x4496 remains supported
    Phase9Wire.Request legacyReq = Phase9Wire.parse(0x4496, soulBody);
    check(legacyReq.shape().opcode() == 0x4496, "legacy parse(0x4496, 8B) preserved");
    check(legacyReq.i(0) == 2 && legacyReq.i(1) == 3, "legacy parse(0x4496, 8B) fields intact");

    // Invalid intermediate length on 0x4498 still throws IllegalArgumentException
    boolean threw = false;
    try {
      Phase9Wire.parse(0x4498, new byte[16]);
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, "parse(0x4498, 16B) rejects ambiguous/truncated payload");
  }

  private static void testRouterHandleEndToEnd(Path root) throws Exception {
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    ServerConfig cfg =
        new ServerConfig(
            "127.0.0.1",
            39238,
            39236,
            39235,
            root.resolve("disambig.db").toString(),
            root.toString(),
            ServerConfig.FrameMode.FRAMED,
            4096,
            "TestWorld",
            "OK",
            "127.0.0.1",
            "INFO",
            false,
            0,
            false,
            false,
            "",
            false,
            6,
            8,
            30,
            15,
            false,
            "",
            solo);
    try (Database db = new Database(cfg.databasePath(), solo)) {
      seedDatabase(db);
      var ctor =
          GameContext.class.getDeclaredConstructor(
              ServerConfig.class, Database.class, WaveSpawner.View.class);
      ctor.setAccessible(true);
      try (GameContext ctx =
          ctor.newInstance(cfg, db, WaveSpawner.prepareResourceRoot(root.toString()))) {
        Session session = onlineSession(ctx);
        session.villageEntry(true);

        // 1. Native 8-byte 0x4498 UseSoulStone via Phase9GameplayRouter.handle
        byte[] soulBody = new PacketWriter().u32(2).u32(2).toByteArray();
        Packet nativeSoulPacket = signedPacket(0x4498, soulBody);
        boolean soulHandled = Phase9GameplayRouter.handle(ctx, session, nativeSoulPacket);
        check(soulHandled, "handle() accepts native 8-byte 0x4498 UseSoulStone");
        List<Packet> soulReplies = drainFrames(session);
        check(soulReplies.size() == 1, "8-byte 0x4498 emits 1 reply packet");
        check(
            soulReplies.getFirst().opcode() == 0xD47C,
            "8-byte 0x4498 replies with 0xD47C UseSoulStone");
        check(
            soulReplies.getFirst().bodyLength() >= 4 && soulReplies.getFirst().body()[0] == 0,
            "0xD47C reply has status=0");
        check(
            scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=1") == 2,
            "8-byte 0x4498 inserts 2 souls into p9_souls");
        check(
            scalar(
                    db,
                    "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=2")
                == 6,
            "8-byte 0x4498 consumes 2 soul stones (8 -> 6)");

        // 2. Market >=40-byte 0x4498 RequestProductList via Phase9GameplayRouter.handle
        Phase9Wire.Shape marketShape = Phase9Wire.resolveSpec(0x4498, new byte[45]);
        byte[] marketBody =
            Phase9Wire.encode(
                new Phase9Wire.Request(
                    marketShape, List.of(12, 1, "", 0, 0, 0, 0, 0, "", 0, Map.of(), 0)));
        check(marketBody.length >= 40, "Market 0x4498 request body >= 40 bytes");
        Packet marketPacket = signedPacket(0x4498, marketBody);
        boolean marketHandled = Phase9GameplayRouter.handle(ctx, session, marketPacket);
        check(marketHandled, "handle() accepts >=40-byte 0x4498 Market RequestProductList");
        List<Packet> marketReplies = drainFrames(session);
        check(marketReplies.size() == 1, ">=40-byte 0x4498 emits 1 reply packet");
        check(
            marketReplies.getFirst().opcode() == 0x004F,
            ">=40-byte 0x4498 replies with 0x004F Market product list");
        check(
            marketReplies.getFirst().bodyLength() >= 4 && marketReplies.getFirst().body()[0] == 0,
            "0x004F reply has status=0");
        check(
            scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=1") == 2,
            "Market 0x4498 does not interfere with p9_souls");

        // 3. Legacy 8-byte 0x4496 UseSoulStone continues to work
        Packet legacySoulPacket = signedPacket(0x4496, new PacketWriter().u32(2).u32(1).toByteArray());
        boolean legacyHandled = Phase9GameplayRouter.handle(ctx, session, legacySoulPacket);
        check(legacyHandled, "handle() preserves legacy 0x4496 UseSoulStone");
        List<Packet> legacyReplies = drainFrames(session);
        check(
            legacyReplies.size() == 1 && legacyReplies.getFirst().opcode() == 0xD47C,
            "legacy 0x4496 emits 0xD47C reply");
        check(
            scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=1") == 3,
            "legacy 0x4496 inserts 1 more soul into p9_souls (total 3)");
        check(
            scalar(
                    db,
                    "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=2")
                == 5,
            "legacy 0x4496 consumes 1 more soul stone (6 -> 5)");

        // 4. Town-only gate blocks 8-byte 0x4498 and market 0x4498 outside town
        session.villageEntry(false);
        check(
            Phase9GameplayRouter.handle(
                ctx, session, signedPacket(0x4498, new PacketWriter().u32(2).u32(1).toByteArray())),
            "town gate absorbs 8-byte 0x4498 outside town");
        check(drainFrames(session).isEmpty(), "8-byte 0x4498 outside town emits 0 frames");
        check(
            scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=1") == 3,
            "blocked 8-byte 0x4498 does not mint souls");
        check(
            Phase9GameplayRouter.handle(ctx, session, signedPacket(0x4498, marketBody)),
            "town gate absorbs market 0x4498 outside town");
        check(drainFrames(session).isEmpty(), "market 0x4498 outside town emits 0 frames");
      }
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    for (String sql :
        List.of(
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,"
                + "character_id INTEGER,item_id TEXT,stack_count INTEGER,equipped INTEGER DEFAULT 0,"
                + "tab INTEGER DEFAULT 0,slot_index INTEGER DEFAULT 0,expire_time TEXT DEFAULT '',"
                + "item_row_id INTEGER DEFAULT 0,item_serial INTEGER DEFAULT 0,"
                + "item_serial_hi INTEGER DEFAULT 0,grade TEXT DEFAULT 'MIDDLE',"
                + "durability REAL DEFAULT 100,enhance_level INTEGER DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS SoulInfo(Id TEXT,Grade TEXT)",
            "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,"
                + "Grade TEXT DEFAULT 'MIDDLE',InventoryTab TEXT DEFAULT 'CONSUME_TAB',"
                + "MarketCategory TEXT DEFAULT '050200',ItemLevel INTEGER DEFAULT 3,"
                + "BindType TEXT DEFAULT 'NONE',MaxStackCount INTEGER DEFAULT 999,"
                + "MaxPossessionLimit INTEGER DEFAULT 0,"
                + "EquipInfo_MaxDurability REAL DEFAULT 100,"
                + "UsableInfo_Params_key TEXT,UsableInfo_Params_value TEXT)",
            "INSERT INTO SoulInfo VALUES('Soul_Blaze_MIDDLE','MIDDLE')",
            "INSERT INTO ItemInfo(Id,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
                + "('Rg09_Soul_Blaze_MIDDLE_Bind','SoulId','Soul_Blaze_MIDDLE'),"
                + "('Material_A',NULL,NULL)",
            "INSERT INTO account(id,login,password_hash) VALUES (1,'p9_4498_user','x')",
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
                + " VALUES (1,1,0,'SoulHero',1,60,0,500000)",
            "INSERT INTO character_inventory(id,character_id,item_id,stack_count,slot_index,tab)"
                + " VALUES (1,1,'Rg09_Soul_Blaze_MIDDLE_Bind',8,2,1)")) {
      execSql(db, sql);
    }
    Phase9Endgame.install(db);
  }

  private static Session onlineSession(GameContext ctx) {
    Session session = new Session("p9-4498-1", new EmbeddedChannel(), Stage.GAME);
    session.account("p9_4498_user");
    session.characterId(1);
    session.playerSerial(1001);
    session.equipmentSnapshot(new EquipmentSnapshot(1L, List.of(), "equip-0", Map.of()));
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static Packet signedPacket(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static List<Packet> drainFrames(Session session) {
    var channel = (EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    for (Object out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
      ByteBuf buf = (ByteBuf) out;
      try {
        byte[] frame = new byte[buf.readableBytes()];
        buf.readBytes(frame);
        int opcode = (frame[4] & 255) | ((frame[5] & 255) << 8);
        packets.add(new Packet(opcode, Arrays.copyOfRange(frame, 6, frame.length)));
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean ok, String message) {
    assertions++;
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
