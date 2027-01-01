// 【模块职责】验证生产入口 EquipmentActions.onPacket -> DyePointService.apply -> PlayerEquipInfoBuilder.dyes(Packet) 对 0xB566 真实 CRC-16 尾帧、篡改/超长包、未选角与 0xAA55 拒绝行为。
// 【上游入口与下游输出】独立临时 SQLite 库、临时 XML 目录、反射 GameContext 与 Netty EmbeddedChannel 驱动生产处理器并校验回执与落库。
// 【线程模型与不变量】每次运行使用独立临时目录并在 finally 中清理，不触碰正式数据库或生产资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】须分别以默认参数及 -Djfzr.test.legacyUplinks=true 运行本回归以覆盖全部路径。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.lang.reflect.Constructor;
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
import org.jfzr.feature.AvatarDyes;
import org.jfzr.feature.DyePointService;
import org.jfzr.feature.EquipmentActions;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PlayerEquipInfoBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L015DyeAvatarEnvelopeTest {
  private static final int OP_DYE_AVATAR = 0xB566;
  private static final int OP_DYE_RESULT = 0xE237;
  private static final int OP_DYE_POINT_CHANGED = 44858;
  private static final int COLOR_A = 101;
  private static final int COLOR_B = 102;
  private static final int COLOR_LEGACY_MAGIC_SUFFIX = 0x55AA0001;
  private static final int COLOR_LEGACY_FIXTURE = 103;
  private static int assertions;

  private L015DyeAvatarEnvelopeTest() {}

  public static void main(String[] args) throws Exception {
    boolean legacyMode = Boolean.getBoolean("jfzr.test.legacyUplinks");
    Path dir = Files.createTempDirectory("l015-dye-envelope-");
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    Database db = null;
    try {
      Path resourceRoot = writeXmlFixture(dir);
      ServerConfig config = buildConfig(dir.resolve("test.db"), resourceRoot.toString());
      db = new Database(config.databasePath(), SoloBalance.VANILLA);
      seedMinimalDb(db);
      ctx = constructContext(config, db);

      Session session = createSelectedSession(ctx, channel);
      EquipmentActions actions = new EquipmentActions(ctx);
      verifyRealCrc16SuccessAndReplay(actions, session, channel, db);
      verifyTamperedOversizedAndWrongOpcodeRejected(ctx, actions, session, channel, db);
      verifyUnselectedSessionRejected(actions, channel, db);
      verifyLegacyMagicPayloadSuffixEdgeCase(actions, session, channel, db);
      verifyLegacyUplinkModeCompatibility(actions, session, channel, db, legacyMode);

      System.out.printf(
          "PASS L015DyeAvatarEnvelopeTest legacyUplinks=%s assertions=%d%n",
          legacyMode, assertions);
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

  private static void verifyRealCrc16SuccessAndReplay(
      EquipmentActions actions, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    byte[] rawBody = dyeBody(COLOR_A, COLOR_B);
    Packet framed = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x07, rawBody);

    // Baseline reproduction: direct PlayerEquipInfoBuilder.dyes(byte[]) fails on real CRC-16 trailer.
    boolean baselineFailed = false;
    try {
      PlayerEquipInfoBuilder.dyes(framed.body());
    } catch (IllegalArgumentException expected) {
      baselineFailed = true;
    }
    require(baselineFailed, "direct PlayerEquipInfoBuilder.dyes(byte[]) must reject real CRC-16 trailer");

    require(actions.onPacket(session, framed), "EquipmentActions must handle 0xB566");
    List<FrameRecord> frames = drainFrames(channel);
    require(
        resultCodes(frames).equals(List.of(0)),
        "valid CRC-16 0xB566 must return 0xE237 Result=0");
    require(
        hasOpcode(frames, OP_DYE_POINT_CHANGED),
        "positive dye cost must emit DyePointCodec.changed (44858)");
    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82L,
        "valid dye request must charge 7+11=18 points (100->82)");
    require(
        AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_A, 2, COLOR_B)),
        "valid dye request must persist both color channels");

    // Replay identical colors: cost == 0, still returns Result=0, no extra charge, no 44858.
    Packet replay = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x08, rawBody);
    require(actions.onPacket(session, replay), "EquipmentActions must handle replayed 0xB566");
    List<FrameRecord> replayFrames = drainFrames(channel);
    require(
        resultCodes(replayFrames).equals(List.of(0)),
        "replaying same colors must return 0xE237 Result=0");
    require(
        !hasOpcode(replayFrames, OP_DYE_POINT_CHANGED),
        "zero-cost replay must not emit DyePointCodec.changed");
    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82L,
        "zero-cost replay must leave points unchanged at 82");
  }

  private static void verifyTamperedOversizedAndWrongOpcodeRejected(
      GameContext ctx,
      EquipmentActions actions,
      Session session,
      EmbeddedChannel channel,
      Database db)
      throws Exception {
    byte[] rawBody = dyeBody(COLOR_LEGACY_FIXTURE, COLOR_B);
    Packet valid = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x09, rawBody);

    // 1. Tampered CRC-16 byte
    byte[] tamperedBytes = Arrays.copyOf(valid.body(), valid.body().length);
    tamperedBytes[tamperedBytes.length - 1] ^= 0x01;
    require(
        actions.onPacket(session, new Packet(OP_DYE_AVATAR, tamperedBytes)),
        "EquipmentActions must handle tampered 0xB566");
    List<FrameRecord> tamperedFrames = drainFrames(channel);
    require(
        resultCodes(tamperedFrames).equals(List.of(1)),
        "tampered CRC-16 must return 0xE237 Result=1");
    require(
        !hasOpcode(tamperedFrames, OP_DYE_POINT_CHANGED),
        "tampered CRC-16 must not emit DyePointCodec.changed");

    // 2. Bare payload without 3-byte trailer
    require(
        actions.onPacket(session, new Packet(OP_DYE_AVATAR, rawBody)),
        "EquipmentActions must handle bare 0xB566");
    require(
        resultCodes(drainFrames(channel)).equals(List.of(1)),
        "bare payload without trailer must return 0xE237 Result=1");

    // 3. Oversized payload (> 2048 bytes)
    byte[] oversizedPayload = new byte[2049];
    Packet oversized = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0A, oversizedPayload);
    require(actions.onPacket(session, oversized), "EquipmentActions must handle oversized 0xB566");
    require(
        resultCodes(drainFrames(channel)).equals(List.of(1)),
        "oversized payload must return 0xE237 Result=1");

    // 4. Wrong opcode: EquipmentActions declines dispatch, and DyePointService.apply rejects directly.
    Packet wrongOp = wrapRealCrc16(0x3F91, (byte) 0x0B, rawBody);
    require(!actions.onPacket(session, wrongOp), "EquipmentActions must ignore non-0xB566 opcode");
    require(drainFrames(channel).isEmpty(), "ignored wrong opcode must not emit outbound frames");
    DyePointService.apply(ctx, session, wrongOp);
    require(
        resultCodes(drainFrames(channel)).equals(List.of(1)),
        "direct DyePointService.apply with wrong opcode must return 0xE237 Result=1");

    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82L,
        "rejected requests must not deduct dye points");
    require(
        AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_A, 2, COLOR_B)),
        "rejected requests must not mutate persisted palette");
  }

  private static void verifyUnselectedSessionRejected(
      EquipmentActions actions, EmbeddedChannel channel, Database db) throws Exception {
    Session unselected = new Session("l015-unselected", channel, Stage.GAME);
    unselected.account("l015user");
    unselected.accountId(1L);
    Packet framed = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0C, dyeBody(COLOR_LEGACY_FIXTURE, COLOR_B));

    require(
        actions.onPacket(unselected, framed),
        "EquipmentActions must handle unselected 0xB566");
    List<FrameRecord> frames = drainFrames(channel);
    require(
        resultCodes(frames).equals(List.of(1)),
        "unselected session must return 0xE237 Result=1");
    require(
        !hasOpcode(frames, OP_DYE_POINT_CHANGED),
        "unselected session must not emit DyePointCodec.changed");
    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82L,
        "unselected session must not deduct dye points");
  }

  private static void verifyLegacyMagicPayloadSuffixEdgeCase(
      EquipmentActions actions, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    // Little-endian bytes of 0x55AA0001 end with 0xAA 0x55, colliding with legacy sentinel.
    byte[] magicSuffixBody = dyeBody(COLOR_A, COLOR_LEGACY_MAGIC_SUFFIX);
    require(
        magicSuffixBody[magicSuffixBody.length - 2] == (byte) 0xAA
            && magicSuffixBody[magicSuffixBody.length - 1] == (byte) 0x55,
        "edge-case stripped payload must end with 0xAA 0x55");

    Packet framed = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0D, magicSuffixBody);
    require(
        actions.onPacket(session, framed),
        "EquipmentActions must handle 0xAA55-suffix 0xB566");
    List<FrameRecord> frames = drainFrames(channel);
    require(
        resultCodes(frames).equals(List.of(0)),
        "valid CRC-16 payload ending with 0xAA 0x55 must succeed without sentinel truncation");
    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 77L,
        "edge-case color must charge 5 points (82->77)");
    require(
        AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_A, 2, COLOR_LEGACY_MAGIC_SUFFIX)),
        "edge-case color must persist accurately without 3-byte truncation");

    // 2046..2048B boundary payload ending with 0xAA 0x55 must not hit sentinel-shield size cap.
    for (int boundaryLen = 2046; boundaryLen <= 2048; boundaryLen++) {
      byte[] boundaryPayload = new byte[boundaryLen];
      boundaryPayload[boundaryLen - 2] = (byte) 0xAA;
      boundaryPayload[boundaryLen - 1] = (byte) 0x55;
      Packet boundaryPacket = wrapRealCrc16(OP_DYE_AVATAR, (byte) 0x0E, boundaryPayload);
      byte[] stripped = NativeRequestEnvelope.payload(boundaryPacket, 16, 2048);
      require(
          stripped.length == boundaryLen
              && stripped[stripped.length - 2] == (byte) 0xAA
              && stripped[stripped.length - 1] == (byte) 0x55,
          "boundary len=" + boundaryLen + " ending in 0xAA55 must pass envelope intact");
      String decoderMessage = null;
      try {
        PlayerEquipInfoBuilder.dyes(boundaryPacket);
      } catch (IllegalArgumentException expected) {
        decoderMessage = expected.getMessage();
      }
      require(
          decoderMessage != null
              && !decoderMessage.contains("Oversized")
              && !decoderMessage.contains("invalid length or checksum")
              && !decoderMessage.contains("sentinel"),
          "boundary len=" + boundaryLen + " must reach wire decoder without sentinel/cap rejection");
    }
  }

  private static void verifyLegacyUplinkModeCompatibility(
      EquipmentActions actions,
      Session session,
      EmbeddedChannel channel,
      Database db,
      boolean legacyMode)
      throws Exception {
    byte[] rawBody = dyeBody(COLOR_LEGACY_FIXTURE, COLOR_LEGACY_MAGIC_SUFFIX);
    byte[] aa55Body = Arrays.copyOf(rawBody, rawBody.length + 3);
    aa55Body[rawBody.length] = 0x01;
    aa55Body[rawBody.length + 1] = (byte) 0xAA;
    aa55Body[rawBody.length + 2] = (byte) 0x55;

    require(
        actions.onPacket(session, new Packet(OP_DYE_AVATAR, aa55Body)),
        "EquipmentActions must handle forged 0xAA55 0xB566");
    List<FrameRecord> frames = drainFrames(channel);
    require(
        resultCodes(frames).equals(List.of(1)),
        "forged 0xAA55 fixture must be rejected with Result=1 regardless of legacyUplinks="
            + legacyMode);
    require(
        !hasOpcode(frames, OP_DYE_POINT_CHANGED),
        "rejected 0xAA55 fixture must not emit DyePointCodec.changed");
    require(
        queryLong(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 77L,
        "rejected 0xAA55 fixture must not charge points");
    require(
        AvatarDyes.palette(db, 5841).equals(Map.of(1, COLOR_A, 2, COLOR_LEGACY_MAGIC_SUFFIX)),
        "rejected 0xAA55 fixture must not mutate persisted palette");
  }

  private static Session createSelectedSession(GameContext ctx, EmbeddedChannel channel) {
    Session session = new Session("l015-selected", channel, Stage.GAME);
    session.account("l015user");
    session.accountId(1L);
    session.playerSerial(1001);
    var role = ctx.characters().findById(1L);
    require(role != null, "seeded character must exist");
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

  private static List<Integer> resultCodes(List<FrameRecord> frames) {
    return frames.stream()
        .filter(f -> f.opcode() == OP_DYE_RESULT)
        .map(FrameRecord::firstU32)
        .toList();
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
            + colorXml(COLOR_LEGACY_MAGIC_SUFFIX)
            + colorXml(COLOR_LEGACY_FIXTURE)
            + "</ColorInfoList></AvatarDyeColorInfo></Root>";
    Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"), dyeXml);

    String guildXml =
        "<Root><GuildInfo>"
            + "<MaxLevel value=\"2\"/>"
            + "<XpTable><item value=\"0\"/><item value=\"100\"/></XpTable>"
            + "<ConnectionGainGuildXp value=\"10\"/>"
            + "<SpentFatigueGainGuildXp value=\"1\"/>"
            + "<SpGainPerLevelUp value=\"1\"/>"
            + "<Skills><item><Id value=\"SoloGuildSkill\"/></item></Skills>"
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

  private static void seedMinimalDb(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement s = conn.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY, fatigue INTEGER NOT NULL, sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY, threshold INTEGER NOT NULL)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
              + " Dyeable TEXT, EquipInfo_EquipPart TEXT, EquipInfo_PetInfoId TEXT DEFAULT '',"
              + " EquipInfo_EquipmentSetInfoId TEXT DEFAULT '',"
              + " EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value TEXT DEFAULT '')");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,"
              + " character_id INTEGER, slot_key INTEGER, slot_index INTEGER,"
              + " item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_row_id INTEGER,"
              + " item_id TEXT, tab INTEGER, equipped INTEGER, grade TEXT DEFAULT 'NORMAL',"
              + " durability REAL DEFAULT 100.0, enhance_level INTEGER DEFAULT 0)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER, tab INTEGER, slot INTEGER,"
              + " instance INTEGER, visible INTEGER NOT NULL DEFAULT 1,"
              + " PRIMARY KEY(character_id, tab, slot))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER, tab INTEGER,"
              + " slot INTEGER, visible INTEGER NOT NULL DEFAULT 1,"
              + " PRIMARY KEY(character_id, tab, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER, channel INTEGER, color INTEGER, PRIMARY KEY(instance, channel))");
      s.execute("CREATE TABLE IF NOT EXISTS AvatarDyePaletteInfo(IsNormal TEXT, PaletteColorTable TEXT, RequiredDyePoint TEXT)");

      s.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l015user', 'test')");
      s.execute("INSERT INTO game_character(id, account_id, name, class_id, level, slot_index) VALUES(1, 1, 'L015Hero', 1, 60, 0)");
      s.execute("INSERT INTO ItemInfo(row_id, Id, Grade, Dyeable, EquipInfo_EquipPart) VALUES(5841, 'L015Avatar', 'NORMAL', 'true', 'HEAD')");
      s.execute("INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_row_id, item_id, tab, equipped) VALUES(5841, 1, 1, 1, 5841, 5841, 'L015Avatar', 4, 1)");
      s.execute("INSERT INTO p3_worn(character_id, tab, slot, instance) VALUES(1, 1, 1, 5841)");
      s.execute("INSERT INTO account_dye_point(account_id, points) VALUES(1, 100)");
      s.execute(
          "INSERT INTO AvatarDyePaletteInfo(IsNormal, PaletteColorTable, RequiredDyePoint) VALUES"
              + "('true','" + COLOR_A + "','7'),"
              + "('true','" + COLOR_B + "','11'),"
              + "('true','" + COLOR_LEGACY_MAGIC_SUFFIX + "','5'),"
              + "('true','" + COLOR_LEGACY_FIXTURE + "','3')");
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rs = stmt.executeQuery(sql)) {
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
