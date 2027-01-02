// 【模块职责】L147 专项回归测试：验证 DyePointService 对 0xB566 与 0xE036 的原生 CRC-16 强制验签与 0xAA55 尾帧屏蔽。
// 【上游入口与下游输出】独立临时 SQLite 库、临时 XML 目录、反射 GameContext 与 EmbeddedChannel 驱动 DyePointService.apply/purchase。
// 【线程模型与不变量】每次运行在独立临时目录执行并在 finally 清理；裸包、坏校验与超限哨兵包必须 fail-closed 且零改账。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 DyePointService 验签或哨兵屏蔽后运行本回归与 L147AvatarDyeExpiredTest。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.DirectPurchaseMigration;
import org.jfzr.feature.AvatarDyes;
import org.jfzr.feature.DyePointService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PlayerEquipInfoBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L147DyeEnvelopeCrc16Test {
  private static final int OP_DYE_AVATAR = 0xB566;
  private static final int OP_DYE_RESULT = 0xE237;
  private static final int OP_DYE_POINT_CHANGED = 44858;
  private static final int OP_CASH_INFO = 61256;
  private static final int COLOR_A = 101;
  private static final int COLOR_B = 102;
  private static final int COLOR_MAGIC_SUFFIX = 0x55AA0001;
  private static final int COLOR_OTHER = 103;
  private static final long PRODUCT_ID = 9001L;
  private static int assertions;

  private L147DyeEnvelopeCrc16Test() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l147-dye-crc16-");
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    Database db = null;
    try {
      Path resourceRoot = writeXmlFixture(dir);
      ServerConfig config = buildConfig(dir.resolve("test.db"), resourceRoot.toString());
      db = new Database(config.databasePath(), SoloBalance.VANILLA);
      seedDb(db);
      ctx = constructContext(config, db);
      Session session = createSelectedSession(ctx, channel);

      verifyApplyRealCrc16AndReplay(ctx, session, channel, db);
      verifyApplyMagicSuffixShieldAndCap(ctx, session, channel, db);
      verifyApplyMalformedAndBareRejected(ctx, session, channel, db);
      verifyPurchaseRealCrc16(ctx, session, channel, db);
      verifyPurchaseMalformedAndBareRejected(ctx, session, channel, db);

      System.out.printf("PASS L147DyeEnvelopeCrc16Test assertions=%d%n", assertions);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(dir);
    }
  }

  private static void verifyApplyRealCrc16AndReplay(
      GameContext ctx, Session session, EmbeddedChannel channel, Database db) throws Exception {
    byte[] rawBody = dyeBody(COLOR_A, COLOR_B);
    Packet framed = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x07, rawBody);

    boolean directFailed = false;
    try {
      PlayerEquipInfoBuilder.dyes(framed.body());
    } catch (IllegalArgumentException expected) {
      directFailed = true;
    }
    require(directFailed, "direct PlayerEquipInfoBuilder.dyes must reject real CRC-16 trailer");

    DyePointService.apply(ctx, session, framed);
    List<FrameRecord> frames = drainFrames(channel);
    require(results(frames, OP_DYE_RESULT).equals(List.of(0)), "valid CRC-16 0xB566 Result=0");
    require(hasOpcode(frames, OP_DYE_POINT_CHANGED), "positive dye cost emits 44858");
    require(queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82L,
        "valid dye deducts 7+11=18 points (100->82)");
    require(AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_A, 2, COLOR_B)),
        "valid dye persists both channels");

    Packet replay = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x08, rawBody);
    DyePointService.apply(ctx, session, replay);
    List<FrameRecord> replayFrames = drainFrames(channel);
    require(results(replayFrames, OP_DYE_RESULT).equals(List.of(0)), "same-color replay Result=0");
    require(!hasOpcode(replayFrames, OP_DYE_POINT_CHANGED), "zero-cost replay skips 44858");
    require(queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82L,
        "zero-cost replay leaves points at 82");
  }

  private static void verifyApplyMagicSuffixShieldAndCap(
      GameContext ctx, Session session, EmbeddedChannel channel, Database db) throws Exception {
    byte[] magicBody = dyeBody(COLOR_A, COLOR_MAGIC_SUFFIX);
    require(magicBody[magicBody.length - 2] == (byte) 0xAA
        && magicBody[magicBody.length - 1] == (byte) 0x55,
        "stripped payload ends with 0xAA 0x55");

    Packet framed = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x09, magicBody);
    DyePointService.apply(ctx, session, framed);
    List<FrameRecord> frames = drainFrames(channel);
    require(results(frames, OP_DYE_RESULT).equals(List.of(0)), "0xAA55 suffix shielded Result=0");
    require(queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 77L,
        "0xAA55 suffix dye deducts 5 points (82->77)");
    require(AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_A, 2, COLOR_MAGIC_SUFFIX)),
        "0xAA55 suffix color persists without truncation");

    Method shield = DyePointService.class.getDeclaredMethod("shieldLegacySentinel", byte[].class);
    shield.setAccessible(true);
    for (int len = 2046; len <= 2048; len++) {
      byte[] boundary = new byte[len];
      boundary[len - 2] = (byte) 0xAA;
      boundary[len - 1] = (byte) 0x55;
      boolean threwCap = false;
      try {
        shield.invoke(null, (Object) boundary);
      } catch (InvocationTargetException ex) {
        threwCap = ex.getCause() instanceof IllegalArgumentException;
      }
      require(threwCap, "shieldLegacySentinel must reject 0xAA55 at len=" + len);

      DyePointService.apply(ctx, session, wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0A, boundary));
      List<FrameRecord> capFrames = drainFrames(channel);
      require(results(capFrames, OP_DYE_RESULT).equals(List.of(1)),
          "0xAA55 boundary len=" + len + " returns Result=1");
    }
    require(queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 77L,
        "boundary rejections do not deduct points");
  }

  private static void verifyApplyMalformedAndBareRejected(
      GameContext ctx, Session session, EmbeddedChannel channel, Database db) throws Exception {
    byte[] rawBody = dyeBody(COLOR_OTHER, COLOR_MAGIC_SUFFIX);
    Packet valid = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0B, rawBody);

    byte[] tampered = Arrays.copyOf(valid.body(), valid.body().length);
    tampered[tampered.length - 1] ^= 0x01;
    assertApplyRejected(ctx, session, channel, new Packet(OP_DYE_AVATAR, tampered), "tampered CRC");

    byte[] aa55Trailer = Arrays.copyOf(rawBody, rawBody.length + 3);
    aa55Trailer[rawBody.length] = 0x01;
    aa55Trailer[rawBody.length + 1] = (byte) 0xAA;
    aa55Trailer[rawBody.length + 2] = (byte) 0x55;
    assertApplyRejected(ctx, session, channel, new Packet(OP_DYE_AVATAR, aa55Trailer), "0xAA55");

    assertApplyRejected(ctx, session, channel, new Packet(OP_DYE_AVATAR, rawBody), "bare payload");
    assertApplyRejected(ctx, session, channel,
        wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0C, new byte[2049]), "oversized payload");
    assertApplyRejected(ctx, session, channel,
        wrapRealCrc16(0x3F91, (byte) 0x0D, rawBody), "wrong opcode");
    assertApplyRejected(ctx, session, channel, null, "null packet");

    require(queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 77L,
        "rejected 0xB566 leaves dye points at 77");
    require(AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_A, 2, COLOR_MAGIC_SUFFIX)),
        "rejected 0xB566 leaves palette unchanged");
  }

  private static void assertApplyRejected(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet packet, String label) {
    DyePointService.apply(ctx, session, packet);
    List<FrameRecord> frames = drainFrames(channel);
    require(results(frames, OP_DYE_RESULT).equals(List.of(1)), label + " must return Result=1");
    require(!hasOpcode(frames, OP_DYE_POINT_CHANGED), label + " must not emit 44858");
  }

  private static void verifyPurchaseRealCrc16(
      GameContext ctx, Session session, EmbeddedChannel channel, Database db) throws Exception {
    byte[] payload = new PacketWriter().u32(PRODUCT_ID).toByteArray();
    Packet framed = wrapRealCrc16(DyePointCodec.REQUEST, (byte) 0x11, payload);

    DyePointService.purchase(ctx, session, framed);
    List<FrameRecord> frames = drainFrames(channel);
    require(results(frames, DyePointCodec.RESULT).equals(List.of(0)),
        "valid 7-byte CRC-16 0xE036 returns Result=0");
    require(hasOpcode(frames, OP_DYE_POINT_CHANGED), "valid purchase emits 44858");
    require(hasOpcode(frames, OP_CASH_INFO), "valid purchase emits cashInfo 61256");
    require(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 800L,
        "valid purchase deducts 200 cash (1000->800)");
    require(queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 127L,
        "valid purchase credits 50 dye points (77->127)");
  }

  private static void verifyPurchaseMalformedAndBareRejected(
      GameContext ctx, Session session, EmbeddedChannel channel, Database db) throws Exception {
    byte[] bare4 = new PacketWriter().u32(PRODUCT_ID).toByteArray();
    assertPurchaseRejected(ctx, session, channel, new Packet(DyePointCodec.REQUEST, bare4), "bare4");

    Packet valid7 = wrapRealCrc16(DyePointCodec.REQUEST, (byte) 0x12, bare4);
    byte[] badCrc7 = Arrays.copyOf(valid7.body(), valid7.body().length);
    badCrc7[badCrc7.length - 1] ^= 0x01;
    assertPurchaseRejected(ctx, session, channel,
        new Packet(DyePointCodec.REQUEST, badCrc7), "bad CRC-16");

    byte[] aa55 = Arrays.copyOf(bare4, 7);
    aa55[4] = 0x01;
    aa55[5] = (byte) 0xAA;
    aa55[6] = (byte) 0x55;
    assertPurchaseRejected(ctx, session, channel,
        new Packet(DyePointCodec.REQUEST, aa55), "0xAA55 trailer");

    byte[] zeroProduct = new PacketWriter().u32(0L).toByteArray();
    assertPurchaseRejected(ctx, session, channel,
        wrapRealCrc16(DyePointCodec.REQUEST, (byte) 0x13, zeroProduct), "product=0");
    assertPurchaseRejected(ctx, session, channel,
        wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x14, bare4), "wrong opcode");
    assertPurchaseRejected(ctx, session, channel, null, "null packet");

    require(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 800L,
        "rejected 0xE036 leaves cash_point at 800");
    require(queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 127L,
        "rejected 0xE036 leaves dye points at 127");
  }

  private static void assertPurchaseRejected(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet packet, String label) {
    DyePointService.purchase(ctx, session, packet);
    List<FrameRecord> frames = drainFrames(channel);
    require(results(frames, DyePointCodec.RESULT).equals(List.of(1)),
        label + " must return DyePointCodec.result(false)");
    require(!hasOpcode(frames, OP_DYE_POINT_CHANGED), label + " must not emit 44858");
    require(!hasOpcode(frames, OP_CASH_INFO), label + " must not emit 61256");
  }

  private static Session createSelectedSession(GameContext ctx, EmbeddedChannel channel) {
    Session session = new Session("l147-selected", channel, Stage.GAME);
    session.account("l147user");
    session.accountId(1L);
    session.playerSerial(1001);
    var role = ctx.characters().findById(1L);
    require(role != null, "seeded character exists");
    session.selectCharacter(role);
    return session;
  }

  private static byte[] dyeBody(int firstColor, int secondColor) {
    return new PacketWriter()
        .fieldTag("DyeAvatarInfos").u16(14652).u32(1)
        .fieldTag("item_0").fieldTag("7ce804c3ad055c82c36ff80e34bab0c5").u32(1).u32(1)
        .fieldTag("DyeChannelInfos").u16(52878).u32(2)
        .u32(1).u32(firstColor).u32(2).u32(secondColor)
        .toByteArray();
  }

  private static Packet wrapRealCrc16(int opcode, byte seq, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = seq;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF,
      stream & 0xFF, (stream >>> 8) & 0xFF,
      opcode & 0xFF, (opcode >>> 8) & 0xFF
    };
    for (int b : header) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int input) {
    int value = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      int poly = (value & 0x8000) != 0 ? 0x8005 : 0;
      value = ((value << 1) ^ poly) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ value;
  }

  private record FrameRecord(int opcode, int firstU32) {}

  private static List<FrameRecord> drainFrames(EmbeddedChannel channel) {
    channel.runPendingTasks();
    var out = new ArrayList<FrameRecord>();
    ByteBuf buf;
    while ((buf = channel.readOutbound()) != null) {
      try {
        while (buf.isReadable()) {
          int at = buf.readerIndex();
          int size = buf.getUnsignedShortLE(at);
          require(size >= 6 && size <= buf.readableBytes(), "complete outbound frame");
          int opcode = buf.getUnsignedShortLE(at + 4);
          int firstU32 = size >= 10 ? buf.getIntLE(at + 6) : -1;
          out.add(new FrameRecord(opcode, firstU32));
          buf.skipBytes(size);
        }
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static List<Integer> results(List<FrameRecord> frames, int opcode) {
    return frames.stream().filter(f -> f.opcode() == opcode).map(FrameRecord::firstU32).toList();
  }

  private static boolean hasOpcode(List<FrameRecord> frames, int opcode) {
    return frames.stream().anyMatch(f -> f.opcode() == opcode);
  }

  private static Path writeXmlFixture(Path baseDir) throws IOException {
    Path resourceRoot = baseDir.resolve("res");
    Path dbDir = resourceRoot.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);

    String dyeXml =
        "<Root><AvatarDyeColorInfo><ColorInfoList>"
            + colorXml(0)
            + colorXml(COLOR_A)
            + colorXml(COLOR_B)
            + colorXml(COLOR_MAGIC_SUFFIX)
            + colorXml(COLOR_OTHER)
            + "</ColorInfoList></AvatarDyeColorInfo></Root>";
    Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"), dyeXml);

    String guildXml =
        "<Root><GuildInfo><MaxLevel value=\"2\"/>"
            + "<XpTable><item value=\"0\"/><item value=\"100\"/></XpTable>"
            + "<ConnectionGainGuildXp value=\"10\"/><SpentFatigueGainGuildXp value=\"1\"/>"
            + "<SpGainPerLevelUp value=\"1\"/><Skills><item><Id value=\"SoloGuildSkill\"/></item></Skills>"
            + "</GuildInfo></Root>";
    Files.writeString(dbDir.resolve("GuildInfo.xml"), guildXml);
    return resourceRoot;
  }

  private static String colorXml(int colorIndex) {
    return "<item><key value=\"" + colorIndex + "\"/><value value=\"(1.0,1.0,1.0,1.0)\"/></item>";
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedDb(Database db) throws Exception {
    db.applySchema();
    DirectPurchaseMigration.apply(db);
    try (Connection conn = db.open(); Statement s = conn.createStatement()) {
      createTestTables(s);
      seedFixtures(s);
    }
  }

  private static void createTestTables(Statement s) throws Exception {
    s.execute("CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL DEFAULT 0)");
    s.execute("CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY, fatigue INTEGER NOT NULL, sp INTEGER NOT NULL, skill TEXT NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY, threshold INTEGER NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, Dyeable TEXT, EquipInfo_EquipPart TEXT, EquipInfo_PetInfoId TEXT DEFAULT '', EquipInfo_EquipmentSetInfoId TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value TEXT DEFAULT '')");
    s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_row_id INTEGER, item_id TEXT, tab INTEGER, equipped INTEGER, grade TEXT DEFAULT 'NORMAL', durability REAL DEFAULT 100.0, enhance_level INTEGER DEFAULT 0)");
    s.execute("CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER, tab INTEGER, slot INTEGER, instance INTEGER, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
    s.execute("CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER, tab INTEGER, slot INTEGER, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
    s.execute("CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER, channel INTEGER, color INTEGER, PRIMARY KEY(instance, channel))");
    s.execute("CREATE TABLE IF NOT EXISTS AvatarDyePaletteInfo(IsNormal TEXT, PaletteColorTable TEXT, RequiredDyePoint TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS dye_point_product(oid_product INTEGER PRIMARY KEY, points INTEGER NOT NULL, source TEXT NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS dye_point_purchase(id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL, oid_product INTEGER NOT NULL, cash_cost INTEGER NOT NULL, points_added INTEGER NOT NULL, old_points INTEGER NOT NULL, new_points INTEGER NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
  }

  private static void seedFixtures(Statement s) throws Exception {
    s.execute("INSERT INTO account(id, login, password_hash, cash_point) VALUES(1, 'l147user', 'test', 1000)");
    s.execute("INSERT INTO game_character(id, account_id, name, class_id, level, slot_index) VALUES(1, 1, 'L147Hero', 1, 60, 0)");
    s.execute("INSERT INTO ItemInfo(row_id, Id, Grade, Dyeable, EquipInfo_EquipPart) VALUES(5841, 'L147Avatar', 'NORMAL', 'true', 'HEAD')");
    s.execute("INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_row_id, item_id, tab, equipped) VALUES(5841, 1, 1, 1, 5841, 5841, 'L147Avatar', 4, 1)");
    s.execute("INSERT INTO p3_worn(character_id, tab, slot, instance) VALUES(1, 1, 1, 5841)");
    s.execute("INSERT INTO account_dye_point(account_id, points) VALUES(1, 100)");
    s.execute("INSERT INTO AvatarDyePaletteInfo(IsNormal, PaletteColorTable, RequiredDyePoint) VALUES('true','" + COLOR_A + "','7'),('true','" + COLOR_B + "','11'),('true','" + COLOR_MAGIC_SUFFIX + "','5'),('true','" + COLOR_OTHER + "','3')");
    s.execute("INSERT INTO direct_purchase_product VALUES(" + PRODUCT_ID + ",'DYE_50','Dye 50',1,0,200,0,0,0,0,0,0,0,0,0,1,0,0,0,0,0,0,0,0,0,'','',0,1,'test-sha','test')");
    s.execute("INSERT INTO dye_point_product(oid_product, points, source) VALUES(" + PRODUCT_ID + ", 50, 'test')");
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rs = stmt.executeQuery(sql)) {
      require(rs.next(), "missing row for query: " + sql);
      return rs.getLong(1);
    }
  }

  private static void require(boolean passed, String message) {
    assertions++;
    if (!passed) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      var paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
