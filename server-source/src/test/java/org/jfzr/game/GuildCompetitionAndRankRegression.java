// 【模块职责】端到端离线回归 6 条公会竞赛路由、3 条通关/贡献榜路由及 GuildSync 同步帧投影。
// 【上游入口与下游输出】在隔离临时 SQLite 库中经 P12WaveRouter 与 GuildSync 验证权限、持久化与二进制回包。
// 【线程模型与不变量】单 JVM 临时库执行；绝不触碰线上库，验证 p12_guild_competition 零污染与只读不建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更竞赛状态机、容器编码或 GuildSync 投影后运行本回归。
package org.jfzr.game;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildCompetitionStore;
import org.jfzr.pvp.GuildCompetitionWire;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.GuildRankStore;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildCompetitionAndRankRegression {
  private GuildCompetitionAndRankRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-comp-rank-reg-");
    Path dbPath = dir.resolve("comp_rank.db");
    Path freshDbPath = dir.resolve("fresh_readonly.db");
    try {
      verifyOpcodeRegistration();
      verifyReadOnlyFallbackWithoutTables(freshDbPath);
      runFullEndToEnd(dbPath);
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
          try {
            Files.deleteIfExists(p);
          } catch (Exception ignored) {
          }
        });
      }
    }
    System.out.println("PASS: GuildCompetitionAndRankRegression");
  }

  private static void verifyOpcodeRegistration() {
    require(GuildExpeditionService.SUPPORTED_OPCODES.size() == 6,
        "SUPPORTED_OPCODES must remain 6");
    var compOps = java.util.Set.of(
        GuildExpeditionService.OP_GUILD_COMP_RECORD,
        GuildExpeditionService.OP_GUILD_COMP_STAGE_INFO,
        GuildExpeditionService.OP_GUILD_COMP_BAN_SKILL,
        GuildExpeditionService.OP_GUILD_COMP_APPLY,
        GuildExpeditionService.OP_GUILD_COMP_MATCH_INFO,
        GuildExpeditionService.OP_GUILD_COMP_START_STAGE,
        GuildExpeditionService.OP_GUILD_STAGE_CLEAR_TOPS,
        GuildExpeditionService.OP_GUILD_STAGE_CLEAR_RANK,
        GuildExpeditionService.OP_GUILD_CONTRIB_RANK);
    require(GuildExpeditionService.ADVANCED_GUILD_OPCODES.containsAll(compOps),
        "ADVANCED_GUILD_OPCODES must contain all 9 competition/rank routes");
    for (int op : GuildExpeditionService.SUPPORTED_OPCODES) {
      require(GuildExpeditionService.supports(op), "supports expedition op=" + op);
    }
    for (int op : GuildExpeditionService.ADVANCED_GUILD_OPCODES) {
      require(GuildExpeditionService.supports(op), "supports advanced op=" + op);
    }
  }

  private static void verifyReadOnlyFallbackWithoutTables(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedMinimalGuildTables(dbPath.getParent(), db);
      var accounts = new AccountDao(db);
      var chars = new CharacterDao(db);
      var acc = accounts.findOrCreate("ro_acc", "");
      var ch = chars.create(acc.id(), 0, "RoHero", 11);
      insertGuildAndMember(db, 10L, "ReadOnlyGuild", ch.id(), 3, 0, "MASTER");
      try (GameContext ctx = new GameContext(
          testConfig(dbPath), db,
          org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dbPath.getParent().toString()))) {
        Session session = new Session("ro-session", null, Stage.GAME);
        session.account("ro_acc");
        session.selectCharacter(ch);
        Packet infoPkt = GuildSync.info(ctx, session);
        var decoded = GuildCodec.decode(21060, infoPkt.body()).values();
        @SuppressWarnings("unchecked")
        Map<String, Object> myGuild = (Map<String, Object>) decoded.get("MyGuild");
        @SuppressWarnings("unchecked")
        List<?> clearRecords = (List<?>) myGuild.get("StageClearRecords");
        @SuppressWarnings("unchecked")
        Map<String, Object> comp = (Map<String, Object>) myGuild.get("GuildCompetition");
        require(clearRecords.isEmpty(), "fresh DB StageClearRecords must be empty");
        require(((Number) comp.get("RatingPoint")).longValue() == 0L, "fresh DB RatingPoint=0");
        require(((Number) comp.get("WarPoint")).longValue() == 0L, "fresh DB WarPoint=0");
        GuildDao.Member m = new GuildDao(db).members(10L).get(0);
        Map<String, Object> memberFields = GuildSync.member(ctx, m);
        require(((Number) memberFields.get("WeeklyContributionWarPoint")).longValue() == 0L,
            "fresh DB WeeklyContributionWarPoint=0");
        try (Connection conn = db.open()) {
          require(!PvpMatchService.hasTable(conn, "guild_comp_entry"), "read must not create entry table");
          require(!PvpMatchService.hasTable(conn, "guild_stage_clear_record"), "read must not create clear table");
          require(!PvpMatchService.hasTable(conn, "guild_member_weekly_war"), "read must not create war table");
        }
      }
    }
  }

  private static void runFullEndToEnd(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedMinimalGuildTables(dbPath.getParent(), db);
      var accounts = new AccountDao(db);
      var chars = new CharacterDao(db);
      var acc = accounts.findOrCreate("comp_acc", "");
      var masterA = chars.create(acc.id(), 0, "AlphaMaster", 11);
      var memberA = chars.create(acc.id(), 1, "AlphaMember", 11);
      var masterB = chars.create(acc.id(), 2, "BetaMaster", 11);
      var memberB = chars.create(acc.id(), 3, "BetaMember", 11);
      var lowMaster = chars.create(acc.id(), 4, "LowLvlMaster", 11);
      var soloMaster = chars.create(acc.id(), 5, "SoloMaster", 11);
      var noviceMaster = chars.create(acc.id(), 6, "NoviceMaster", 11);

      insertGuildAndMember(db, 100L, "AlphaGuild", masterA.id(), 3, 0, "MASTER");
      insertMember(db, 100L, memberA.id(), "NORMAL");
      insertGuildAndMember(db, 200L, "BetaGuild", masterB.id(), 3, 0, "MASTER");
      insertMember(db, 200L, memberB.id(), "MANAGER");
      insertGuildAndMember(db, 300L, "LowLevelGuild", lowMaster.id(), 1, 0, "MASTER");
      insertMember(db, 300L, 99901L, "NORMAL");
      insertGuildAndMember(db, 400L, "SoloGuild", soloMaster.id(), 3, 0, "MASTER");
      insertGuildAndMember(db, 500L, "NoviceGuild", noviceMaster.id(), 5, 1, "MASTER");
      insertMember(db, 500L, 99902L, "NORMAL");

      var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
      var ch = new LocalChannel();
      loop.register(ch).syncUninterruptibly();
      try {
        Session session = new Session("comp-session", ch, Stage.GAME);
        session.account("comp_acc");

        verifyAuthorityAndThresholdRejections(db, session, memberA, lowMaster, soloMaster, noviceMaster);
        verifyApplyBanStartAndQueries(db, session, masterA, memberA, masterB, memberB);
        verifyLeaderboardsAndContribution(db, session, masterA, memberA, masterB);
        verifyGuildSyncProjections(dbPath, db, masterA);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        ch.close().syncUninterruptibly();
        loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      }
    }
  }

  private static void verifyAuthorityAndThresholdRejections(
      Database db, Session session, CharacterDao.Character memberA,
      CharacterDao.Character lowMaster, CharacterDao.Character soloMaster,
      CharacterDao.Character noviceMaster) throws Exception {
    byte[] banBody = encodeBanBody(List.of("Skill_Meteor", "Skill_Slash"));
    for (var actor : List.of(memberA, lowMaster, soloMaster, noviceMaster)) {
      session.selectCharacter(actor);
      Map<String, Object> applyRes = dispatchDecodeSimple(
          db, session, GuildExpeditionService.OP_GUILD_COMP_APPLY, new byte[0]);
      require(((Number) applyRes.get("Result")).intValue() != 0,
          "expected apply rejection for " + actor.name());
      Map<String, Object> banRes = dispatchDecodeSimple(
          db, session, GuildExpeditionService.OP_GUILD_COMP_BAN_SKILL, banBody);
      require(((Number) banRes.get("Result")).intValue() != 0,
          "expected ban rejection for " + actor.name());
    }
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open()) {
      require(!PvpMatchService.hasTable(conn, "guild_comp_entry"),
          "rejected requests must not write or create guild_comp_entry");
    }
  }

  private static void verifyApplyBanStartAndQueries(
      Database db, Session session, CharacterDao.Character masterA,
      CharacterDao.Character memberA, CharacterDao.Character masterB,
      CharacterDao.Character memberB) throws Exception {
    session.selectCharacter(masterA);
    Map<String, Object> applyA = dispatchDecodeSimple(
        db, session, GuildExpeditionService.OP_GUILD_COMP_APPLY, new byte[0]);
    require(((Number) applyA.get("Result")).intValue() == 0, "AlphaMaster apply should succeed");

    byte[] banBody = encodeBanBody(List.of("Skill_Meteor", "Skill_IceNova"));
    Map<String, Object> banA = dispatchDecodeSimple(
        db, session, GuildExpeditionService.OP_GUILD_COMP_BAN_SKILL, banBody);
    require(((Number) banA.get("Result")).intValue() == 0, "AlphaMaster ban skill should succeed");

    session.selectCharacter(memberB);
    Map<String, Object> applyB = dispatchDecodeSimple(
        db, session, GuildExpeditionService.OP_GUILD_COMP_APPLY, new byte[0]);
    require(((Number) applyB.get("Result")).intValue() == 0, "Beta MANAGER apply should succeed");

    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open()) {
      var persistedA = GuildCompetitionStore.loadEntry(conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, 100L);
      require(persistedA != null && persistedA.applied(), "Alpha entry persisted");
      require(persistedA.banSkillsJson().contains("Skill_Meteor"), "ban skills persisted");
      require(!persistedA.isNoOpponent() && persistedA.opponentGuildId() == 200L, "auto-paired with Beta");
    }

    session.selectCharacter(memberA);
    byte[] startBody = new PacketWriter()
        .bytes(RoleListBuilder.wstr("CompStage_01")).u32(1).toByteArray();
    List<Packet> startReplies = new ArrayList<>();
    require(P12WaveRouter.dispatch(
        db, session, new Packet(GuildExpeditionService.OP_GUILD_COMP_START_STAGE, startBody),
        startReplies::add), "0xDE09 dispatched");
    P12WaveRouter.flushBatchEngine(db);

    P12WaveStateDao dao = new P12WaveStateDao(db);
    GuildCompetitionStore.recordRoundResult(
        dao, GuildCompetitionStore.DEFAULT_SEASON_KEY, 100L, 200L,
        1, "CompStage_01", 42500L, 120, 95, 1, "AlphaGuild", 50, 300);
    GuildCompetitionStore.recordRoundResult(
        dao, GuildCompetitionStore.DEFAULT_SEASON_KEY, 200L, 100L,
        1, "CompStage_01", 51200L, 95, 120, 2, "AlphaGuild", -20, 150);

    session.selectCharacter(masterA);
    verifyStageInfoReply(dispatchRaw(db, session, GuildExpeditionService.OP_GUILD_COMP_STAGE_INFO, new byte[0]));
    verifyMatchInfoReply(dispatchRaw(db, session, GuildExpeditionService.OP_GUILD_COMP_MATCH_INFO, new byte[0]));
    verifyRecordInfoReply(dispatchRaw(db, session, GuildExpeditionService.OP_GUILD_COMP_RECORD, new byte[0]));
  }

  private static void verifyStageInfoReply(Packet reply) {
    require(reply.opcode() == 0xAF7E, "0x2C44 replies 0xAF7E");
    PacketReader r = new PacketReader(reply.body());
    long state = r.u32();
    require(state == 2L, "State=2 active");
    require(r.u16() == 21896 && r.u16() == 60566, "MyGuild struct_hdr");
    String myName = readWstr(r);
    long myRating = r.u32();
    require("AlphaGuild".equals(myName) && myRating == 1050L, "MyGuild name/rating");
    require(r.u16() == 1047 && r.u16() == 60566, "OpponentGuild struct_hdr");
    String oppName = readWstr(r);
    long oppRating = r.u32();
    require("BetaGuild".equals(oppName) && oppRating == 980L, "OpponentGuild name/rating");
    long warPoint = r.u32();
    boolean isNoOpp = r.u8() == 1;
    boolean isApplied = r.u8() == 1;
    require(warPoint == 300L && !isNoOpp && isApplied, "WarPoint/IsNoOpponent/IsApplied");

    require(r.u16() == 61625 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "StageClearTimes hdr");
    long ctCount = r.u32();
    require(ctCount == 1L, "StageClearTimes count=1");
    require("CompStage_01".equals(readWstr(r)) && r.u64() == 42500L, "StageClearTimes entry");

    require(r.u16() == 20552 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "RoundResults hdr");
    require(r.u32() == 1L && r.u32() == 1L && r.u32() == 1L, "RoundResults entry");

    require(r.u16() == 4857 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "StageLimits hdr");
    require(r.u32() == 1L && "CompStage_01".equals(readWstr(r)) && r.u32() == 2L, "StageLimits entry");

    require(r.u16() == 51638 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "Stages hdr");
    require(r.u32() == 1L && "CompStage_01".equals(readWstr(r)), "Stages entry");
    require(r.remaining() == 0, "0xAF7E 0 unread bytes");
  }

  private static void verifyMatchInfoReply(Packet reply) {
    require(reply.opcode() == 0x7901, "0xCEF5 replies 0x7901");
    PacketReader r = new PacketReader(reply.body());
    require(r.u16() == 44206 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "MyGuildRounds hdr");
    require(r.u32() == 1L, "MyGuildRounds count=1");
    require(r.u32() == 1L, "MyGuildRounds key round 1");
    require(r.u16() == P12BinaryWireCodec.mapValueTag16(0)
        && r.u16() == GuildCompetitionWire.TYPE_COMP_ROUND_INFO, "MyGuildRounds val tag");
    require("CompStage_01".equals(readWstr(r)) && r.u64() == 42500L
        && r.u32() == 120L && r.u32() == 1L, "MyGuildRounds payload");

    require(r.u16() == 1021 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "OppRounds hdr");
    require(r.u32() == 1L && r.u32() == 1L, "OppRounds count & key");
    require(r.u16() == P12BinaryWireCodec.mapValueTag16(0)
        && r.u16() == GuildCompetitionWire.TYPE_COMP_ROUND_INFO, "OppRounds val tag");
    require("CompStage_01".equals(readWstr(r)) && r.u64() == 51200L
        && r.u32() == 95L && r.u32() == 2L, "OppRounds payload");

    require(r.u8() == 0, "IsNoOpponent=false");
    require(r.u16() == 51638 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "Stages hdr");
    require(r.u32() == 1L && "CompStage_01".equals(readWstr(r)), "Stages item");
    require(r.remaining() == 0, "0x7901 0 unread bytes");
  }

  private static void verifyRecordInfoReply(Packet reply) {
    require(reply.opcode() == 0x8C60, "0x0DE3 replies 0x8C60");
    PacketReader r = new PacketReader(reply.body());
    require(r.u16() == 36204 && r.u16() == 60566, "MyGuildScore struct_hdr");
    require("AlphaGuild".equals(readWstr(r)) && r.u32() == 1050L, "MyGuildScore name/rating");

    require(r.u16() == 27984 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "CompetitionInfo hdr");
    require(r.u32() == 1L && r.u32() == 1L, "CompetitionInfo count & key");
    require(r.u16() == P12BinaryWireCodec.mapValueTag16(0)
        && r.u16() == GuildCompetitionWire.TYPE_COMP_RECORD_INFO, "CompetitionInfo val tag");
    require(r.u32() == 120L && r.u32() == 95L && r.u64() == 42500L && r.u32() == 1L,
        "CompetitionInfo payload");

    require(r.u8() == 0, "IsNoOpponent=false");
    require(r.u16() == 16212 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "Histories hdr");
    require(r.u32() == 1L, "Histories count=1");
    require(r.u16() == P12BinaryWireCodec.itemTag16(0)
        && r.u16() == GuildCompetitionWire.TYPE_COMP_HISTORY, "Histories elem tag");
    require(r.u32() == 1L && "CompStage_01".equals(readWstr(r))
        && "AlphaGuild".equals(readWstr(r)) && r.u32() == 120L && r.u32() == 95L
        && r.u64() > 0L, "Histories payload");
    require("AlphaGuild".equals(readWstr(r)), "VictoryGuild=AlphaGuild");
    require(r.remaining() == 0, "0x8C60 0 unread bytes");
  }

  private static void verifyLeaderboardsAndContribution(
      Database db, Session session, CharacterDao.Character masterA,
      CharacterDao.Character memberA, CharacterDao.Character masterB) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    GuildRankStore.recordStageClear(dao, 100L, 1001, "RaidStage_A", 35000L, "AlphaMaster", 1700000001000L);
    GuildRankStore.recordStageClear(dao, 100L, 1001, "RaidStage_A", 48000L, "AlphaMember", 1700000002000L);
    GuildRankStore.recordStageClear(dao, 200L, 1001, "RaidStage_A", 41000L, "BetaMaster", 1700000001500L);
    GuildRankStore.addMemberWeeklyWarPoint(dao, GuildRankStore.currentWeekKey(), 100L, masterA.id(), 750L);
    GuildRankStore.addMemberWeeklyWarPoint(dao, GuildRankStore.currentWeekKey(), 100L, memberA.id(), 420L);

    session.selectCharacter(masterA);
    Packet topsPkt = dispatchRaw(db, session, GuildExpeditionService.OP_GUILD_STAGE_CLEAR_TOPS, new byte[0]);
    require(topsPkt.opcode() == 0xB649, "0x512F replies 0xB649");
    PacketReader tr = new PacketReader(topsPkt.body());
    require(tr.u16() == 17951 && tr.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "Tops hdr");
    require(tr.u32() == 1L && "RaidStage_A".equals(readWstr(tr)), "Tops stage key");
    require(tr.u16() == P12BinaryWireCodec.mapValueTag16(0)
        && tr.u16() == GuildCompetitionWire.TYPE_STAGE_CLEAR_RANK_TOP, "Tops val tag");
    require("AlphaGuild".equals(readWstr(tr)) && tr.u64() == 35000L
        && tr.u64() == 1700000001000L && tr.u64() == 100L, "Tops fastest guild");
    require(tr.remaining() == 0, "0xB649 0 unread bytes");

    byte[] stageFilter = new PacketWriter().u32(1001).toByteArray();
    Packet rankA = dispatchRaw(db, session, GuildExpeditionService.OP_GUILD_STAGE_CLEAR_RANK, stageFilter);
    verifyRankInfoPacket(rankA, 1L, 35000L);

    session.selectCharacter(masterB);
    Packet rankB = dispatchRaw(db, session, GuildExpeditionService.OP_GUILD_STAGE_CLEAR_RANK, stageFilter);
    verifyRankInfoPacket(rankB, 2L, 41000L);

    session.selectCharacter(masterA);
    List<Packet> contribReplies = new ArrayList<>();
    require(P12WaveRouter.dispatch(
        db, session, new Packet(GuildExpeditionService.OP_GUILD_CONTRIB_RANK, new byte[0]),
        contribReplies::add), "0xB263 dispatched");
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM p12_guild_competition");
        ResultSet rs = ps.executeQuery()) {
      require(rs.next() && rs.getInt(1) == 0, "p12_guild_competition must remain untouched");
    }
  }

  private static void verifyRankInfoPacket(Packet pkt, long expectedRank, long expectedDuration) {
    require(pkt.opcode() == 0x66AD, "0x7C10 replies 0x66AD");
    PacketReader r = new PacketReader(pkt.body());
    require(r.u16() == 57575 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "Infos hdr");
    require(r.u32() == 2L, "Infos count=2");
    require(r.u16() == P12BinaryWireCodec.itemTag16(0)
        && r.u16() == GuildCompetitionWire.TYPE_STAGE_CLEAR_RANK_INFO, "Info 0 tag");
    require(r.u32() == 1L && "AlphaGuild".equals(readWstr(r)) && r.u64() == 35000L
        && r.u64() == 1700000001000L && "AlphaMaster".equals(readWstr(r)), "Info 0 row");
    require(r.u16() == P12BinaryWireCodec.itemTag16(1)
        && r.u16() == GuildCompetitionWire.TYPE_STAGE_CLEAR_RANK_INFO, "Info 1 tag");
    require(r.u32() == 2L && "BetaGuild".equals(readWstr(r)) && r.u64() == 41000L
        && r.u64() == 1700000001500L && "BetaMaster".equals(readWstr(r)), "Info 1 row");
    require(r.u32() == expectedRank && r.u64() == expectedDuration, "MyGuildRank/Duration");
    require("SUCCESS".equals(readWstr(r)), "Result=SUCCESS");
    require(r.remaining() == 0, "0x66AD 0 unread bytes");
  }

  @SuppressWarnings("unchecked")
  private static void verifyGuildSyncProjections(
      Path dbPath, Database db, CharacterDao.Character masterA) {
    try (GameContext ctx = new GameContext(
        testConfig(dbPath), db,
        org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dbPath.getParent().toString()))) {
      Session session = new Session("sync-session", null, Stage.GAME);
      session.account("comp_acc");
      session.selectCharacter(masterA);
      Packet infoPkt = GuildSync.info(ctx, session);
      Map<String, Object> decoded = GuildCodec.decode(21060, infoPkt.body()).values();
      Map<String, Object> myGuild = (Map<String, Object>) decoded.get("MyGuild");
      List<Map<String, Object>> clearRecords = (List<Map<String, Object>>) myGuild.get("StageClearRecords");
      require(clearRecords.size() == 1, "GuildSync StageClearRecords size=1");
      require("RaidStage_A".equals(clearRecords.get(0).get("Key")), "StageClearRecords key");
      Map<String, Object> recVal = (Map<String, Object>) clearRecords.get(0).get("Value");
      require(((Number) recVal.get("ClearTime")).longValue() == 35000L, "StageClearRecords ClearTime");
      require("AlphaMaster".equals(recVal.get("Players")), "StageClearRecords Players");
      Map<String, Object> comp = (Map<String, Object>) myGuild.get("GuildCompetition");
      require(((Number) comp.get("RatingPoint")).longValue() == 1050L, "GuildSync RatingPoint=1050");
      require(((Number) comp.get("WarPoint")).longValue() == 300L, "GuildSync WarPoint=300");

      GuildDao.Member member = new GuildDao(db).members(100L).stream()
          .filter(m -> m.character() == masterA.id()).findFirst().orElseThrow();
      Map<String, Object> memberFields = GuildSync.member(ctx, member);
      require(((Number) memberFields.get("WeeklyContributionWarPoint")).longValue() == 750L,
          "GuildSync WeeklyContributionWarPoint=750");
    }
  }

  private static ServerConfig testConfig(Path dbPath) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), dbPath.getParent().toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK", "127.0.0.1", "INFO",
        false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
  }

  private static byte[] encodeBanBody(List<String> skills) {
    PacketWriter w = new PacketWriter().u32(skills.size());
    for (String s : skills) {
      w.bytes(RoleListBuilder.wstr(s));
    }
    return w.toByteArray();
  }

  private static Packet dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    require(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add),
        "dispatch op=" + opcode);
    require(sink.size() == 1, "expected 1 reply for op=" + opcode);
    return sink.get(0);
  }

  private static Map<String, Object> dispatchDecodeSimple(
      Database db, Session session, int opcode, byte[] body) {
    Packet pkt = dispatchRaw(db, session, opcode, body);
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), pkt.body());
  }

  private static String readWstr(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void seedMinimalGuildTables(Path dir, Database db) throws Exception {
    Path formula = dir.resolve("Common/Script/Formula");
    Files.createDirectories(formula);
    Files.writeString(formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\nPlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
    Files.writeString(formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\nfunction CommonStatusInit(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\nfunction CalculatePlayerStatus(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\n");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : List.of(
          "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY,guild_id TEXT NOT NULL UNIQUE,"
              + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,"
              + "capacity INTEGER NOT NULL DEFAULT 20,novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
              + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
              + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
              + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,"
              + "state TEXT NOT NULL,updated_at INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,Id TEXT,BaseStatusId TEXT)",
          "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
          "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER,"
              + "item_row_id INTEGER,item_serial INTEGER,item_serial_hi INTEGER,grade INTEGER,durability INTEGER,"
              + "stack_count INTEGER,enhance_level INTEGER)",
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER,item_def_id TEXT,item_level INTEGER,grade INTEGER,"
              + "attack_power INTEGER,src_file TEXT)",
          "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER,panel_attack_power INTEGER)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,EquipInfo_Status_key TEXT,"
              + "EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,EquipInfo_MaxDurability TEXT)",
          "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT,value TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER,required_rating REAL)",
          "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT,status_value REAL,vip_step TEXT,step_level INTEGER)",
          "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,sub INTEGER)",
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER,membership_expire INTEGER,vip_point INTEGER)",
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value INTEGER)",
          "INSERT OR IGNORE INTO ClassInfo VALUES(1,11,'WARRIOR','WARRIOR')",
          "INSERT OR IGNORE INTO guild_rule VALUES('novice_id','NoviceGuild','test')",
          "INSERT OR IGNORE INTO guild_rule VALUES('novice_master','NoviceMaster','test')",
          "INSERT OR IGNORE INTO guild_rule VALUES('novice_join_level','1','test')",
          "INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level','50','test')")) {
        st.execute(sql);
      }
    }
  }

  private static void insertGuildAndMember(
      Database db, long guildId, String name, long masterCharId, int level, int novice, String grade)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement g = conn.prepareStatement(
            "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) VALUES(?,?,?,?,20,?)")) {
      g.setLong(1, guildId);
      g.setString(2, name);
      g.setLong(3, masterCharId);
      g.setInt(4, level);
      g.setInt(5, novice);
      g.executeUpdate();
    }
    insertMember(db, guildId, masterCharId, grade);
  }

  private static void insertMember(Database db, long guildId, long charId, String grade)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement m = conn.prepareStatement(
            "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?,?,1)")) {
      m.setLong(1, charId);
      m.setLong(2, guildId);
      m.setString(3, grade);
      m.executeUpdate();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
