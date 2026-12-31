/* 【模块职责】回归验证 NpcVitalSync 对 0x6D54 与 0xF704 空载荷、截断帧及合法帧的边界守卫与重写行为。
 * 【上游入口与下游输出】独立 JDK 进程创建临时 SQLite 与 EmbeddedChannel，直接驱动 NpcVitalSync.rewrite。
 * 【线程模型与不变量】无网络端口与外部私有库依赖；非法或缺失配置帧必须原样返回同一 Packet 实例且零异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 0x6D54/0xF704 偏移或 NpcVitalSync 守卫后须全量重跑本回归。
 */

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcVitalSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class NpcVitalSyncBoundsRegression {
  private static final int OP_BASE_SPAWN = 0xF704;
  private static final int OP_NAMED_NPC = 0x6D54;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("npc-vital-sync-bounds-");
    Path dbPath = tempDir.resolve("vital-bounds.sqlite");
    Path resDir = Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal")
        : Path.of("../resource-minimal");

    ServerConfig config = buildConfig(dbPath, resDir);
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      seedVitalTables(db);
      try (GameContext context = createGameContext(config, db)) {
        runAllCases(context, args.length == 1 && "--ordinary-life".equals(args[0]));
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("NPC_VITAL_SYNC_BOUNDS_OK");
  }

  private static ServerConfig buildConfig(Path dbPath, Path resDir) {
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
        dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(),
        base.frameDumpLimit(), base.worldName(), base.worldStatusText(), base.advertiseHost(),
        base.logLevel(), base.worldStatusReplyEnabled(), base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(), base.loginBatchReplayEnabled(), base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(), base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(),
        base.keepAliveSec(), base.keepAliveEnabled(), base.worldStatusPushHex(),
        base.soloBalance());
  }

  private static GameContext createGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedVitalTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE IF NOT EXISTS Npc("
              + "row_id INTEGER,Id TEXT,RaceId TEXT,ClassType TEXT,Rank TEXT,"
              + "Ignorable TEXT,DeltaLevel INTEGER,Level INTEGER,_parent_type TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS npc_vital_default("
              + "npc_id TEXT,hit_counter,absolute_hp,hp_rate,little_hp)");
      sql.execute(
          "INSERT INTO Npc VALUES "
              + "(1,'TestBoss','Beast','WARRIOR','BOSS','1',0,50,NULL),"
              + "(2,'TestBaseMob','Beast','WARRIOR','NORMAL','1',0,50,NULL)");
      sql.execute(
          "INSERT INTO npc_vital_default VALUES "
              + "('TestBoss',NULL,5000,1,0),"
              + "('TestBaseMob',NULL,2000,1,0)");
    }
  }

  private static void runAllCases(GameContext context, boolean ordinaryOnly) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("vital-bounds-session", channel, Stage.GAME);
      session.currentStage("TestStage");
      session.baseNpcIds(List.of("TestBaseMob", "MissingMob"));

      if (!ordinaryOnly) {
        verifyNullAndGuardCases(context, session);
        verifyTruncatedHeaderAndStrings(context, session);
        verifyTruncatedNamedNpcTail(context, session);
      }
      verifyValidNamedNpcPaths(context, session);
      verifyValidBaseSpawnPaths(context, session);
      verifyExactFullHp(context, session);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNullAndGuardCases(GameContext context, Session session) {
    require(NpcVitalSync.rewrite(context, session, null) == null, "null packet must return null");

    Packet namedNullBody = new Packet(OP_NAMED_NPC, null);
    Packet baseNullBody = new Packet(OP_BASE_SPAWN, null);
    require(
        NpcVitalSync.rewrite(context, session, namedNullBody) == namedNullBody,
        "0x6D54 null body must return original packet (L14-PROBE-05)");
    require(
        NpcVitalSync.rewrite(context, session, baseNullBody) == baseNullBody,
        "0xF704 null body must return original packet");
    require(
        NpcVitalSync.rewrite(null, session, namedNullBody) == namedNullBody,
        "null context must return original packet");
    require(
        NpcVitalSync.rewrite(context, null, namedNullBody) == namedNullBody,
        "null session must return original packet");

    Packet otherOpcode = new Packet(0x1234, new byte[] {1, 2, 3, 4});
    require(
        NpcVitalSync.rewrite(context, session, otherOpcode) == otherOpcode,
        "unrelated opcode must return original packet");

    session.villageEntry(true);
    Packet villageNamed = new Packet(OP_NAMED_NPC, buildNamedNpcPayload("TestBoss", 500L, 1000L, 40));
    require(
        NpcVitalSync.rewrite(context, session, villageNamed) == villageNamed,
        "villageEntry session must return original packet");
    session.villageEntry(false);
  }

  private static void verifyTruncatedHeaderAndStrings(GameContext context, Session session) {
    for (int len : new int[] {0, 1, 3}) {
      Packet named = new Packet(OP_NAMED_NPC, new byte[len]);
      Packet base = new Packet(OP_BASE_SPAWN, new byte[len]);
      require(
          NpcVitalSync.rewrite(context, session, named) == named,
          "0x6D54 len=" + len + " must return original packet");
      require(
          NpcVitalSync.rewrite(context, session, base) == base,
          "0xF704 len=" + len + " must return original packet");
    }

    // Declared UTF-16 length exceeds payload (including max u16 0xFFFF).
    Packet overflowMaxU16 = new Packet(OP_NAMED_NPC, new byte[] {(byte) 0xFF, (byte) 0xFF, 0, 0});
    require(
        NpcVitalSync.rewrite(context, session, overflowMaxU16) == overflowMaxU16,
        "0x6D54 with 0xFFFF string length must return original packet");

    Packet overflowSmall = new Packet(OP_NAMED_NPC, new byte[] {10, 0, 'A', 0});
    require(
        NpcVitalSync.rewrite(context, session, overflowSmall) == overflowSmall,
        "0x6D54 with truncated string must return original packet");

    // Four strings with empty first string (text.isEmpty()).
    byte[] emptyNameBody = new PacketWriter()
        .u16(0).u16(0).u16(0).u16(0)
        .bytes(new byte[40])
        .toByteArray();
    Packet emptyNamePacket = new Packet(OP_NAMED_NPC, emptyNameBody);
    require(
        NpcVitalSync.rewrite(context, session, emptyNamePacket) == emptyNamePacket,
        "0x6D54 with empty npcId must return original packet");
  }

  private static void verifyTruncatedNamedNpcTail(GameContext context, Session session) {
    for (int tailBytes : new int[] {0, 20, 35}) {
      byte[] body = buildNamedNpcPrefix("TestBoss", tailBytes);
      Packet packet = new Packet(OP_NAMED_NPC, body);
      require(
          NpcVitalSync.rewrite(context, session, packet) == packet,
          "0x6D54 with tail=" + tailBytes + " (< 36) must return original packet");
    }
  }

  private static void verifyValidNamedNpcPaths(GameContext context, Session session) {
    // Missing NPC in NpcVitalDao -> pass-through same packet instance.
    byte[] unknownBody = buildNamedNpcPayload("UnknownNpc", 250L, 1000L, 36);
    Packet unknownPacket = new Packet(OP_NAMED_NPC, unknownBody);
    require(
        NpcVitalSync.rewrite(context, session, unknownPacket) == unknownPacket,
        "0x6D54 without configured vital must pass through original packet");

    // Configured NPC with exact 36-byte tail -> proportional rewrite (250/1000 -> 1250/5000).
    byte[] validBody = buildNamedNpcPayload("TestBoss", 250L, 1000L, 36);
    byte[] originalSnapshot = validBody.clone();
    Packet validPacket = new Packet(OP_NAMED_NPC, validBody);
    Packet rewritten = NpcVitalSync.rewrite(context, session, validPacket);
    require(rewritten != validPacket, "0x6D54 configured vital must return rewritten packet");
    require(rewritten.opcode() == OP_NAMED_NPC, "rewritten opcode must stay 0x6D54");
    require(Arrays.equals(validBody, originalSnapshot), "original 0x6D54 body must not be mutated");

    int npcOffset = fourWstrLength("TestBoss");
    ByteBuffer buf = ByteBuffer.wrap(rewritten.body()).order(ByteOrder.LITTLE_ENDIAN);
    require(buf.getLong(npcOffset + 16) == 1250L, "0x6D54 current HP must scale proportionally");
    require(buf.getLong(npcOffset + 28) == 5000L, "0x6D54 max HP must equal configured maximum");
  }

  private static void verifyValidBaseSpawnPaths(GameContext context, Session session) {
    // Out-of-range base index -> pass-through.
    Packet outOfRange = new Packet(OP_BASE_SPAWN, buildBaseSpawnPayload(9, 400L, 800L));
    require(
        NpcVitalSync.rewrite(context, session, outOfRange) == outOfRange,
        "0xF704 out-of-range index must pass through");

    // Missing NPC in NpcVitalDao -> pass-through.
    Packet missingNpc = new Packet(OP_BASE_SPAWN, buildBaseSpawnPayload(1, 400L, 800L));
    require(
        NpcVitalSync.rewrite(context, session, missingNpc) == missingNpc,
        "0xF704 unconfigured NPC must pass through");

    // Configured base NPC -> proportional rewrite (400/800 -> 1000/2000).
    byte[] validBody = buildBaseSpawnPayload(0, 400L, 800L);
    byte[] originalSnapshot = validBody.clone();
    Packet validPacket = new Packet(OP_BASE_SPAWN, validBody);
    Packet rewritten = NpcVitalSync.rewrite(context, session, validPacket);
    require(rewritten != validPacket, "0xF704 configured vital must return rewritten packet");
    require(rewritten.opcode() == OP_BASE_SPAWN, "rewritten opcode must stay 0xF704");
    require(Arrays.equals(validBody, originalSnapshot), "original 0xF704 body must not be mutated");

    ByteBuffer buf = ByteBuffer.wrap(rewritten.body()).order(ByteOrder.LITTLE_ENDIAN);
    require(buf.getLong(20) == 2000L, "0xF704 max HP must equal configured maximum");
    require(buf.getLong(28) == 1000L, "0xF704 current HP must scale proportionally");
  }

  private static void verifyExactFullHp(GameContext context, Session session) {
    long maximum = 1_000_008L;
    long previousMax = 1_000_017_000_136L;
    try (var connection = context.database().open(); var sql = connection.createStatement()) {
      sql.executeUpdate("UPDATE npc_vital_default SET absolute_hp=" + maximum);
    } catch (java.sql.SQLException failure) {
      throw new AssertionError("Could not set the two fixture maxima", failure);
    }
    for (long current : new long[]{0, previousMax / 2, previousMax}) {
      long expected = current == previousMax ? maximum : (long) ((double) maximum * current / previousMax);
      byte[] indexed = buildBaseSpawnPayload(0, current, previousMax);
      byte[] named = buildNamedNpcPayload("TestBoss", current, previousMax, 36);
      for (int opcode : new int[]{OP_BASE_SPAWN, OP_NAMED_NPC}) {
        boolean byIndex = opcode == OP_BASE_SPAWN;
        byte[] wire = byIndex ? indexed : named;
        byte[] original = wire.clone();
        var rewritten = NpcVitalSync.rewrite(context, session, new Packet(opcode, wire));
        int offset = byIndex ? 28 : fourWstrLength("TestBoss") + 16;
        long actual = ByteBuffer.wrap(rewritten.body()).order(ByteOrder.LITTLE_ENDIAN).getLong(offset);
        require(actual == expected && Arrays.equals(original, wire),
            "Ordinary spawn current HP: expected=" + expected + " actual=" + actual + " opcode=" + opcode);
      }
    }
  }

  private static byte[] buildNamedNpcPrefix(String npcId, int tailLength) {
    PacketWriter writer = new PacketWriter();
    writeWstr(writer, npcId);
    writeWstr(writer, "TeamA");
    writeWstr(writer, "Idle");
    writeWstr(writer, "Loc0");
    writer.bytes(new byte[tailLength]);
    return writer.toByteArray();
  }

  private static byte[] buildNamedNpcPayload(
      String npcId, long currentHp, long maxHp, int tailLength) {
    byte[] payload = buildNamedNpcPrefix(npcId, tailLength);
    int npcOffset = fourWstrLength(npcId);
    ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
    buf.putLong(npcOffset + 16, currentHp);
    buf.putLong(npcOffset + 28, maxHp);
    return payload;
  }

  private static byte[] buildBaseSpawnPayload(int spawnIndex, long currentHp, long maxHp) {
    byte[] payload = new byte[36];
    ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(0, spawnIndex);
    buf.putLong(20, maxHp);
    buf.putLong(28, currentHp);
    return payload;
  }

  private static void writeWstr(PacketWriter writer, String value) {
    int utf16Len = value.length() + 1;
    writer.u16(utf16Len);
    writer.bytes(value.getBytes(StandardCharsets.UTF_16LE));
    writer.u16(0);
  }

  private static int fourWstrLength(String npcId) {
    return (2 + (npcId.length() + 1) * 2)
        + (2 + ("TeamA".length() + 1) * 2)
        + (2 + ("Idle".length() + 1) * 2)
        + (2 + ("Loc0".length() + 1) * 2);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
