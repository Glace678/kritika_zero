// 【模块职责】验证远征榜首 0xD65A 与 6 条公会 Boss 路由的 3B 原生包尾归一化、0x1F32/0x8C54 非静默失败与 0x5AED 推送。
// 【上游入口与下游输出】直接调用 GuildExpeditionService.handlePacket 及带 LocalChannel 的 P12WaveRouter.dispatch 校验回包与推送队列。
// 【线程模型与不变量】独占临时 SQLite 库与单线程 LocalChannel 事件循环，测试结束彻底清理临时目录与批写引擎。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 normalizeNativePayload 前置位置、Boss 开战/领奖失败反馈或 0x5AED 推送后运行本回归。
package org.jfzr.game;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.zenithboss.WorldBossQueries;

public final class GuildBossNativeTrailerAndPushRegression {
  private static final int[] CRC16_TABLE = buildCrc16Table();

  private GuildBossNativeTrailerAndPushRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-boss-trailer-push-");
    Path dbPath = dir.resolve("trailer_push.db");
    MultiThreadIoEventLoopGroup loop =
        new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    LocalChannel channel = new LocalChannel();
    loop.register(channel).syncUninterruptibly();
    try (Database db = new Database(dbPath.toString())) {
      try {
        db.applySchema();
        seedWorld(db);
        verifyStageTopRecordsTrailerNormalization(db);
        verifyNonSilentFailuresBeforeSummon(db, channel);
        verifySixBossRoutesWithAndWithoutTrailer(db, channel);
        verifyRewardPushSuccessAndDuplicateFailure(db, channel);
        System.out.println("PASS: GuildBossNativeTrailerAndPushRegression");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.close().syncUninterruptibly();
      loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void seedWorld(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "guild_id TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',"
          + "master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,"
          + "capacity INTEGER NOT NULL DEFAULT 30,novice INTEGER NOT NULL DEFAULT 0,"
          + "hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT NOT NULL DEFAULT '',"
          + "notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT NOT NULL DEFAULT '',"
          + "notice_time INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,"
          + "guild_id INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',"
          + "title TEXT NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,"
          + "coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO account(id,login) VALUES(1,'acc_m'),(2,'acc_b'),(3,'acc_out')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia) VALUES"
          + "(201,1,0,'BossMaster',1,70,0,900000,10),"
          + "(202,2,0,'BossMember',1,70,0,500000,10),"
          + "(203,3,0,'BossOutsider',1,70,0,500000,10)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) VALUES"
          + "(888,'TrailerGuild',201,4,30,0)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
          + "(201,888,'MASTER',1000),(202,888,'NORMAL',1001)");
    }
  }

  private static void verifyStageTopRecordsTrailerNormalization(Database db) {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Session master = session(201, "acc_m", null);
    int stageHash = 0x13572468;
    byte[] rawHash = new PacketWriter().u32(stageHash).toByteArray();
    byte[] traileredHash = wrapNativeTrailer(GuildExpeditionService.OP_STAGE_TOP_RECORDS, rawHash, 7);

    Map<String, Object> rawOut = handleDirect(dao, 201, master, GuildExpeditionService.OP_STAGE_TOP_RECORDS, rawHash);
    Map<String, Object> trOut = handleDirect(dao, 201, master, GuildExpeditionService.OP_STAGE_TOP_RECORDS, traileredHash);
    check(Integer.valueOf(stageHash).equals(rawOut.get("StageHash")), "0xD65A raw StageHash decoded");
    check(Integer.valueOf(stageHash).equals(trOut.get("StageHash")), "0xD65A trailered StageHash decoded");

    byte[] emptyTrailered = wrapNativeTrailer(GuildExpeditionService.OP_STAGE_TOP_RECORDS, new byte[0], 3);
    byte[] shortNonTrailer = new byte[] {0x11, 0x22, 0x33};
    Map<String, Object> emptyOut = handleDirect(dao, 201, master, GuildExpeditionService.OP_STAGE_TOP_RECORDS, new byte[0]);
    Map<String, Object> emptyTrOut = handleDirect(dao, 201, master, GuildExpeditionService.OP_STAGE_TOP_RECORDS, emptyTrailered);
    Map<String, Object> shortOut = handleDirect(dao, 201, master, GuildExpeditionService.OP_STAGE_TOP_RECORDS, shortNonTrailer);
    check(Integer.valueOf(0).equals(emptyOut.get("StageHash")), "0xD65A empty StageHash == 0");
    check(Integer.valueOf(0).equals(emptyTrOut.get("StageHash")), "0xD65A 3B empty+trailer StageHash == 0");
    check(Integer.valueOf(0).equals(shortOut.get("StageHash")), "0xD65A 3B non-trailer safe StageHash == 0");
  }

  private static void verifyNonSilentFailuresBeforeSummon(Database db, LocalChannel channel) {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Session master = session(201, "acc_m", channel);
    Session outsider = session(203, "acc_out", channel);

    // 0x1F32 before summon & outsider: Result != 0 and suppressUnresolvedReply != true
    Map<String, Object> startNoBoss = handleDirect(dao, 201, master, GuildExpeditionService.OP_START_BOSS_STAGE,
        wrapNativeTrailer(GuildExpeditionService.OP_START_BOSS_STAGE, new byte[0], 1));
    check(Integer.valueOf(1).equals(startNoBoss.get("Result")), "0x1F32 without active boss returns Result=1");
    check(!Boolean.TRUE.equals(startNoBoss.get("zenith.suppressUnresolvedReply")),
        "0x1F32 without active boss must not suppress reply");

    Map<String, Object> startOutsider = handleDirect(dao, 203, outsider, GuildExpeditionService.OP_START_BOSS_STAGE,
        new byte[0]);
    check(Integer.valueOf(1).equals(startOutsider.get("Result")), "0x1F32 outsider returns Result=1");
    check(!Boolean.TRUE.equals(startOutsider.get("zenith.suppressUnresolvedReply")),
        "0x1F32 outsider must not suppress reply");

    // 0x8C54 outsider failure: Result=1, no suppress, emits 0x5AED push with Result=1
    Map<String, Object> rewardOutsider = handleDirect(dao, 203, outsider, GuildExpeditionService.OP_REWARD_GUILD_BOSS,
        wrapNativeTrailer(GuildExpeditionService.OP_REWARD_GUILD_BOSS, new PacketWriter().u32(1).toByteArray(), 2));
    check(Integer.valueOf(1).equals(rewardOutsider.get("Result")), "0x8C54 outsider returns Result=1");
    check(!Boolean.TRUE.equals(rewardOutsider.get("zenith.suppressUnresolvedReply")),
        "0x8C54 outsider must not suppress reply");
    assertSingleRewardPush(rewardOutsider, 1, "direct 0x8C54 outsider push");

    List<Packet> routerReplies = dispatchLive(db, outsider, GuildExpeditionService.OP_REWARD_GUILD_BOSS,
        wrapNativeTrailer(GuildExpeditionService.OP_REWARD_GUILD_BOSS, new byte[0], 3));
    check(routerReplies.size() == 1 && routerReplies.get(0).opcode() == GuildExpeditionService.S2C_REWARD_GUILD_BOSS,
        "live router emits 0x5AED on 0x8C54 failure");
    Map<String, Object> decodedFail = P12BinaryWireCodec.decodeS2c(
        GuildExpeditionService.S2C_REWARD_GUILD_BOSS, routerReplies.get(0).body());
    check(((Number) decodedFail.get("Result")).intValue() == 1, "0x5AED failure push decodes Result=1");
  }

  private static void verifySixBossRoutesWithAndWithoutTrailer(Database db, LocalChannel channel) {
    Session master = session(201, "acc_m", channel);
    Session member = session(202, "acc_b", channel);

    // 1. 0x12CB summon stage 2 explicitly via 4B u32(2) + 3B native trailer
    byte[] stage2Raw = new PacketWriter().u32(2).toByteArray();
    byte[] stage2Tr = wrapNativeTrailer(GuildExpeditionService.OP_SUMMON_GUILD_BOSS, stage2Raw, 4);
    List<Packet> summonReplies = dispatchLive(db, master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, stage2Tr);
    check(summonReplies.size() == 1, "0x12CB trailered emits 1 reply");
    Map<String, Object> summonDecoded = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(GuildExpeditionService.OP_SUMMON_GUILD_BOSS), summonReplies.get(0).body());
    check(((Number) summonDecoded.get("Result")).intValue() == 0, "0x12CB trailered stage 2 summon succeeds");

    // 2. 0x9186 raw vs trailered return identical bytes
    Packet infosRaw = dispatchLive(db, master, GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS, new byte[0]).get(0);
    Packet infosTr = dispatchLive(db, master, GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS,
        wrapNativeTrailer(GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS, new byte[0], 5)).get(0);
    check(Arrays.equals(infosRaw.body(), infosTr.body()), "0x9186 raw and trailered replies match");

    // 3. 0x99F7 raw vs trailered return identical Startable=true
    Packet startableRaw = dispatchLive(db, master, GuildExpeditionService.OP_IS_BOSS_STAGE_STARTABLE, new byte[0]).get(0);
    Packet startableTr = dispatchLive(db, master, GuildExpeditionService.OP_IS_BOSS_STAGE_STARTABLE,
        wrapNativeTrailer(GuildExpeditionService.OP_IS_BOSS_STAGE_STARTABLE, new byte[0], 6)).get(0);
    check(Arrays.equals(startableRaw.body(), startableTr.body()), "0x99F7 raw and trailered replies match");

    // 4. 0x1F32 with 3B trailer acquires lock; contending member fails without suppress
    dispatchLive(db, master, GuildExpeditionService.OP_START_BOSS_STAGE,
        wrapNativeTrailer(GuildExpeditionService.OP_START_BOSS_STAGE, new byte[0], 7));
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Map<String, Object> contendOut = handleDirect(dao, 202, member, GuildExpeditionService.OP_START_BOSS_STAGE,
        wrapNativeTrailer(GuildExpeditionService.OP_START_BOSS_STAGE, new byte[0], 8));
    check(Integer.valueOf(1).equals(contendOut.get("Result")), "contending 0x1F32 returns Result=1");
    check(!Boolean.TRUE.equals(contendOut.get("zenith.suppressUnresolvedReply")),
        "contending 0x1F32 must not suppress reply");

    // 5. 0xF67E raw vs trailered return identical bytes
    Packet rewardInfoRaw = dispatchLive(db, master, GuildExpeditionService.OP_GET_GUILD_BOSS_REWARD_INFO, new byte[0]).get(0);
    Packet rewardInfoTr = dispatchLive(db, master, GuildExpeditionService.OP_GET_GUILD_BOSS_REWARD_INFO,
        wrapNativeTrailer(GuildExpeditionService.OP_GET_GUILD_BOSS_REWARD_INFO, new byte[0], 9)).get(0);
    check(Arrays.equals(rewardInfoRaw.body(), rewardInfoTr.body()), "0xF67E raw and trailered replies match");
  }

  private static void verifyRewardPushSuccessAndDuplicateFailure(Database db, LocalChannel channel) {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Session master = session(201, "acc_m", channel);
    var kill = GuildExpeditionService.recordGuildBossBattleResult(
        dao, 888, 201, 2_500_000L, System.currentTimeMillis());
    check(kill.defeated(), "stage 2 boss defeated");

    // 6. 0x8C54 with 4B u32(1) + 3B trailer succeeds and pushes 0x5AED Result=0
    byte[] lvl1Tr = wrapNativeTrailer(
        GuildExpeditionService.OP_REWARD_GUILD_BOSS, new PacketWriter().u32(1).toByteArray(), 10);
    List<Packet> okReplies = dispatchLive(db, master, GuildExpeditionService.OP_REWARD_GUILD_BOSS, lvl1Tr);
    check(okReplies.size() == 1 && okReplies.get(0).opcode() == GuildExpeditionService.S2C_REWARD_GUILD_BOSS,
        "0x8C54 success emits 0x5AED push");
    Map<String, Object> okDecoded = P12BinaryWireCodec.decodeS2c(
        GuildExpeditionService.S2C_REWARD_GUILD_BOSS, okReplies.get(0).body());
    check(((Number) okDecoded.get("Result")).intValue() == 0, "0x5AED success push decodes Result=0");

    // Duplicate claim of level 1 with 3B trailer fails non-silently and pushes 0x5AED Result=1
    Map<String, Object> dupDirect = handleDirect(dao, 201, master, GuildExpeditionService.OP_REWARD_GUILD_BOSS, lvl1Tr);
    check(Integer.valueOf(1).equals(dupDirect.get("Result")), "duplicate 0x8C54 returns Result=1");
    check(!Boolean.TRUE.equals(dupDirect.get("zenith.suppressUnresolvedReply")),
        "duplicate 0x8C54 must not suppress reply");
    assertSingleRewardPush(dupDirect, 1, "duplicate 0x8C54 push");

    // Claim level 2 with raw 4B u32(2) also succeeds and emits 0x5AED Result=0
    byte[] lvl2Raw = new PacketWriter().u32(2).toByteArray();
    List<Packet> lvl2Replies = dispatchLive(db, master, GuildExpeditionService.OP_REWARD_GUILD_BOSS, lvl2Raw);
    check(lvl2Replies.size() == 1 && lvl2Replies.get(0).opcode() == GuildExpeditionService.S2C_REWARD_GUILD_BOSS,
        "0x8C54 raw level 2 claim emits 0x5AED push");
    Map<String, Object> lvl2Decoded = P12BinaryWireCodec.decodeS2c(
        GuildExpeditionService.S2C_REWARD_GUILD_BOSS, lvl2Replies.get(0).body());
    check(((Number) lvl2Decoded.get("Result")).intValue() == 0, "0x5AED raw level 2 push decodes Result=0");
  }

  private static Map<String, Object> handleDirect(
      P12WaveStateDao dao, int characterId, Session session, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, characterId, session, new Packet(opcode, body), overrides);
    return overrides;
  }

  private static List<Packet> dispatchLive(Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "dispatch handled for 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    return replies;
  }

  private static void assertSingleRewardPush(
      Map<String, Object> overrides, int expectedResult, String label) {
    Object raw = overrides.get(WorldBossQueries.PUSH_PACKETS_KEY);
    check(raw instanceof List<?> list && list.size() == 1 && list.get(0) instanceof Packet,
        label + " must enqueue 1 push packet");
    Packet push = (Packet) ((List<?>) raw).get(0);
    check(push.opcode() == GuildExpeditionService.S2C_REWARD_GUILD_BOSS, label + " opcode == 0x5AED");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(
        GuildExpeditionService.S2C_REWARD_GUILD_BOSS, push.body());
    check(((Number) decoded.get("Result")).intValue() == expectedResult,
        label + " Result == " + expectedResult);
  }

  private static Session session(int characterId, String account, LocalChannel channel) {
    Session s = new Session("gb-trailer-" + characterId, channel, Stage.GAME);
    s.characterId(characterId);
    s.account(account);
    return s;
  }

  private static byte[] wrapNativeTrailer(int opcode, byte[] payload, int seq) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) (seq & 0xFF);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = step(step(step(step(step(step(0, total), total >>> 8), stream), stream >>> 8), opcode), opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = step(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int step(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC16_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrc16Table() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("GuildBossNativeTrailerAndPushRegression failed: " + message);
    }
  }
}
