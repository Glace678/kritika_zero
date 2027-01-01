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
      verifyLegacyAttemptColumnMigration(dir.resolve("legacy_migration.db"));
      verifyRoundStageLimitsAndReadTruncation(dir.resolve("limits_and_truncation.db"));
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
        verifyStageAttemptLimitsAndRoundAggregation(db, session, masterA, memberA);
        verifyLeaderboardsAndContribution(db, session, masterA, memberA, masterB);
        verifyFullRankBeyondTop100AndDissolvedFilter(db, session, acc.id());
        verifyContributionRankFiltersLeftAndDeletedMembers(db, session, acc.id(), masterA, memberA);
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

    // No-opponent checks: 0x0DE3 must have empty VictoryGuild and 0xDE09 must be rejected.
    Packet noOppRecord = dispatchRaw(db, session, GuildExpeditionService.OP_GUILD_COMP_RECORD, new byte[0]);
    require(readVictoryGuildFromRecordInfo(noOppRecord).isEmpty(),
        "newly applied guild without opponent must not be VictoryGuild");
    byte[] blockedStart = new PacketWriter()
        .bytes(RoleListBuilder.wstr("CompStage_NoOpp")).u32(1).toByteArray();
    P12WaveRouter.dispatch(
        db, session, new Packet(GuildExpeditionService.OP_GUILD_COMP_START_STAGE, blockedStart),
        pkt -> {});
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open()) {
      require(GuildCompetitionStore.loadRounds(conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, 100L).isEmpty(),
          "0xDE09 must be rejected when no opponent is paired");
    }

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
    require(contribReplies.size() == 1
        && contribReplies.get(0).opcode() == GuildCompetitionWire.S2C_MEMBER_INFO_CHANGED_BULK_INT
        && contribReplies.get(0).bodyLength() > 0, "0xB263 must emit non-empty 0xC267 reply");
    Map<String, Long> contribMap = decodeContributionRankReply(contribReplies.get(0));
    require(contribMap.size() == 2 && contribMap.getOrDefault("AlphaMaster", 0L) == 750L
        && contribMap.getOrDefault("AlphaMember", 0L) == 420L, "0xB263 returns active members");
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

  private static void verifyLegacyAttemptColumnMigration(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE guild_comp_round("
            + "round_id INTEGER PRIMARY KEY AUTOINCREMENT, season_key TEXT NOT NULL, "
            + "guild_id INTEGER NOT NULL, opponent_guild_id INTEGER NOT NULL DEFAULT 0, "
            + "round_no INTEGER NOT NULL, stage_id TEXT NOT NULL, "
            + "stage_hash INTEGER NOT NULL DEFAULT 0, clear_time_ms INTEGER NOT NULL DEFAULT 0, "
            + "my_score INTEGER NOT NULL DEFAULT 0, opponent_score INTEGER NOT NULL DEFAULT 0, "
            + "result_code INTEGER NOT NULL DEFAULT 0, victory_guild TEXT NOT NULL DEFAULT '', "
            + "history_note TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, "
            + "UNIQUE (season_key, guild_id, round_no, stage_id))");
        st.execute("INSERT INTO guild_comp_round(season_key,guild_id,opponent_guild_id,round_no,"
            + "stage_id,updated_at) VALUES('CURRENT',77,88,1,'LegacyStage',1000)");
        // Read-only load must work even before migration runs.
        var preRows = GuildCompetitionStore.loadRounds(conn, "CURRENT", 77L);
        require(preRows.size() == 1 && preRows.get(0).attemptCount() == 1,
            "legacy read-only load defaults attemptCount=1");
        GuildCompetitionStore.ensureSchema(conn);
        GuildCompetitionStore.ensureSchema(conn); // idempotent
        var postRows = GuildCompetitionStore.loadRounds(conn, "CURRENT", 77L);
        require(postRows.size() == 1 && postRows.get(0).attemptCount() == 1,
            "legacy row preserved after idempotent ALTER TABLE");
      }
    }
  }

  private static void verifyStageAttemptLimitsAndRoundAggregation(
      Database db, Session session, CharacterDao.Character masterA,
      CharacterDao.Character memberA) throws Exception {
    session.selectCharacter(memberA);
    byte[] stage2Body = new PacketWriter()
        .bytes(RoleListBuilder.wstr("CompStage_02")).u32(1).toByteArray();
    for (int attempt = 1; attempt <= 4; attempt++) {
      P12WaveRouter.dispatch(
          db, session, new Packet(GuildExpeditionService.OP_GUILD_COMP_START_STAGE, stage2Body),
          pkt -> {});
      P12WaveRouter.flushBatchEngine(db);
      session.selectCharacter(masterA);
      Packet stageInfo = dispatchRaw(
          db, session, GuildExpeditionService.OP_GUILD_COMP_STAGE_INFO, new byte[0]);
      Map<String, Long> limits = readStageLimitsFromStageInfo(stageInfo);
      long expectedRemaining = Math.max(0L, 3L - attempt);
      require(limits.getOrDefault("CompStage_02", -1L) == expectedRemaining,
          "attempt " + attempt + " remaining=" + expectedRemaining + " got=" + limits.get("CompStage_02"));
      session.selectCharacter(memberA);
    }
    try (Connection conn = db.open()) {
      var rounds = GuildCompetitionStore.loadRounds(conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, 100L);
      var stage2 = rounds.stream().filter(r -> "CompStage_02".equals(r.stageId())).findFirst().orElseThrow();
      require(stage2.attemptCount() == GuildCompetitionStore.MAX_STAGE_ATTEMPTS,
          "4th attempt rejected; attempt_count capped at 3");
    }
    // Round 1 now has CompStage_01 (resultCode=1, myScore=120, oppScore=95) + CompStage_02 (resultCode=0).
    // Verify 0x2C44 RoundResults does NOT overwrite resultCode=1 with 0.
    session.selectCharacter(masterA);
    Packet stageInfoBeforeSettle = dispatchRaw(
        db, session, GuildExpeditionService.OP_GUILD_COMP_STAGE_INFO, new byte[0]);
    Map<Long, Long> rrBefore = readRoundResultsFromStageInfo(stageInfoBeforeSettle);
    require(rrBefore.size() == 1 && rrBefore.getOrDefault(1L, -1L) == 1L,
        "0x2C44 RoundResults must preserve settled resultCode=1 when second stage is started");

    // Settle CompStage_02 in the same round 1 and verify unique roundNo keys and summed scores.
    P12WaveStateDao dao = new P12WaveStateDao(db);
    GuildCompetitionStore.recordRoundResult(
        dao, GuildCompetitionStore.DEFAULT_SEASON_KEY, 100L, 200L,
        1, "CompStage_02", 38000L, 80, 60, 1, "AlphaGuild", 0, 0);

    Packet stageInfo = dispatchRaw(db, session, GuildExpeditionService.OP_GUILD_COMP_STAGE_INFO, new byte[0]);
    Map<Long, Long> roundResults = readRoundResultsFromStageInfo(stageInfo);
    require(roundResults.size() == 1 && roundResults.getOrDefault(1L, -1L) == 1L,
        "0x2C44 RoundResults has 1 unique round key");

    Packet matchInfo = dispatchRaw(db, session, GuildExpeditionService.OP_GUILD_COMP_MATCH_INFO, new byte[0]);
    PacketReader mr = new PacketReader(matchInfo.body());
    require(mr.u16() == 44206 && mr.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "0xCEF5 MyGuildRounds hdr");
    require(mr.u32() == 1L && mr.u32() == 1L, "0xCEF5 MyGuildRounds count=1 unique roundNo=1");
    require(mr.u16() == P12BinaryWireCodec.mapValueTag16(0)
        && mr.u16() == GuildCompetitionWire.TYPE_COMP_ROUND_INFO, "0xCEF5 val tag");
    readWstr(mr);
    require(mr.u64() == 38000L && mr.u32() == 200L && mr.u32() == 1L,
        "0xCEF5 aggregated clearTime=38000 myScore=200 resultCode=1");

    Packet recordInfo = dispatchRaw(db, session, GuildExpeditionService.OP_GUILD_COMP_RECORD, new byte[0]);
    PacketReader rec = new PacketReader(recordInfo.body());
    require(rec.u16() == 36204 && rec.u16() == 60566, "0x0DE3 MyGuildScore hdr");
    readWstr(rec);
    rec.u32();
    require(rec.u16() == 27984 && rec.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "0x0DE3 CompetitionInfo hdr");
    require(rec.u32() == 1L && rec.u32() == 1L, "0x0DE3 CompetitionInfo count=1 unique roundNo=1");
    require(rec.u16() == P12BinaryWireCodec.mapValueTag16(0)
        && rec.u16() == GuildCompetitionWire.TYPE_COMP_RECORD_INFO, "0x0DE3 val tag");
    require(rec.u32() == 200L && rec.u32() == 155L && rec.u64() == 38000L && rec.u32() == 1L,
        "0x0DE3 aggregated myScore=200 oppScore=155 clearTime=38000 resultCode=1");
  }

  private static void verifyFullRankBeyondTop100AndDissolvedFilter(
      Database db, Session session, long accountId) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    var chars = new CharacterDao(db);
    CharacterDao.Character guild105Master = null;
    int targetStageHash = 2002;
    for (int i = 1; i <= 105; i++) {
      long gid = 1000L + i;
      long cid = 80000L + i;
      if (i == 105) {
        guild105Master = chars.create(accountId, 7, "Rank105Hero", 11);
        cid = guild105Master.id();
      }
      insertGuildAndMember(db, gid, "RankGuild_" + i, cid, 3, 0, "MASTER");
      GuildRankStore.recordStageClear(
          dao, gid, targetStageHash, "RankStage_105", 10000L + i * 100L, "Hero" + i, 1700001000000L + i);
    }
    // Insert a dissolved guild with the fastest clear time (5000ms), then delete from game_guild.
    insertGuildAndMember(db, 9999L, "DissolvedGuild", 89999L, 3, 0, "MASTER");
    GuildRankStore.recordStageClear(
        dao, 9999L, targetStageHash, "RankStage_105", 5000L, "Ghost", 1700000999000L);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM game_guild WHERE id = 9999");
    }
    // Insert another stage record to verify empty filter does not mix stages.
    GuildRankStore.recordStageClear(
        dao, 1001L, 3003, "OtherStage_X", 1000L, "OtherHero", 1700002000000L);

    session.selectCharacter(guild105Master);
    byte[] filter = new PacketWriter().u32(targetStageHash).toByteArray();
    Packet reply = dispatchRaw(db, session, GuildExpeditionService.OP_GUILD_STAGE_CLEAR_RANK, filter);
    PacketReader r = new PacketReader(reply.body());
    require(r.u16() == 57575 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x7C10 Infos hdr");
    long count = r.u32();
    require(count == 100L, "0x7C10 returns Top 100, got=" + count);
    for (int i = 0; i < count; i++) {
      r.u16();
      r.u16();
      long rank = r.u32();
      String gName = readWstr(r);
      r.u64();
      r.u64();
      readWstr(r);
      require(rank == i + 1L, "rank sequential " + (i + 1));
      require(!"DissolvedGuild".equals(gName) && !gName.isEmpty(), "dissolved guild filtered out");
    }
    long myRank = r.u32();
    long myDur = r.u64();
    require(myRank == 105L && myDur == 20500L,
        "105th guild MyGuildRank=105 duration=20500, got rank=" + myRank + " dur=" + myDur);
    require("SUCCESS".equals(readWstr(r)) && r.remaining() == 0, "0x7C10 trailing clean");

    // Empty filter should isolate the latest stage (3003) and return only 1 row, not mix 105+1 rows.
    Packet emptyFilterReply = dispatchRaw(
        db, session, GuildExpeditionService.OP_GUILD_STAGE_CLEAR_RANK, new byte[0]);
    PacketReader er = new PacketReader(emptyFilterReply.body());
    require(er.u16() == 57575 && er.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "empty filter Infos hdr");
    require(er.u32() == 1L, "empty filter isolates single latest stage without mixing stages");
  }

  private static void verifyContributionRankFiltersLeftAndDeletedMembers(
      Database db, Session session, long accountId, CharacterDao.Character masterA,
      CharacterDao.Character memberA) throws Exception {
    // Add a third member who will be soft-deleted, and remove memberA from guild_member.
    var chars = new CharacterDao(db);
    var acc2 = new AccountDao(db).findOrCreate("comp_acc_soft", "");
    var softDelChar = chars.create(acc2.id(), 0, "SoftDeletedMember", 11);
    insertMember(db, 100L, softDelChar.id(), "NORMAL");
    P12WaveStateDao dao = new P12WaveStateDao(db);
    GuildRankStore.addMemberWeeklyWarPoint(dao, GuildRankStore.currentWeekKey(), 100L, softDelChar.id(), 999L);

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM guild_member WHERE guild_id = 100 AND character_id = " + memberA.id());
      st.execute("UPDATE game_character SET delete_at = '2026-12-30T00:00:00Z' WHERE id = " + softDelChar.id());
    }

    session.selectCharacter(masterA);
    List<Packet> replies = new ArrayList<>();
    require(P12WaveRouter.dispatch(
        db, session, new Packet(GuildExpeditionService.OP_GUILD_CONTRIB_RANK, new byte[0]),
        replies::add), "0xB263 dispatched after leave/soft-delete");
    require(replies.size() == 1 && replies.get(0).bodyLength() > 0, "0xB263 non-empty reply");
    Map<String, Long> map = decodeContributionRankReply(replies.get(0));
    require(map.size() == 1 && map.containsKey("AlphaMaster")
        && !map.containsKey("AlphaMember") && !map.containsKey("SoftDeletedMember"),
        "0xB263 excludes left and soft-deleted members, got=" + map);
  }

  private static String readVictoryGuildFromRecordInfo(Packet reply) {
    require(reply.opcode() == 0x8C60, "0x0DE3 replies 0x8C60");
    PacketReader r = new PacketReader(reply.body());
    r.u16();
    r.u16();
    readWstr(r);
    r.u32();
    r.u16();
    r.u16();
    long compCount = r.u32();
    for (int i = 0; i < compCount; i++) {
      r.u32();
      r.u16();
      r.u16();
      r.u32();
      r.u32();
      r.u64();
      r.u32();
    }
    r.u8();
    r.u16();
    r.u16();
    long histCount = r.u32();
    for (int i = 0; i < histCount; i++) {
      r.u16();
      r.u16();
      r.u32();
      readWstr(r);
      readWstr(r);
      r.u32();
      r.u32();
      r.u64();
    }
    return readWstr(r);
  }

  private static Map<String, Long> readStageLimitsFromStageInfo(Packet reply) {
    PacketReader r = advanceToRoundResults(reply);
    long rrCount = r.u32();
    for (int i = 0; i < rrCount; i++) {
      r.u32();
      r.u32();
    }
    require(r.u16() == 4857 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "StageLimits hdr");
    long limCount = r.u32();
    Map<String, Long> limits = new java.util.LinkedHashMap<>();
    for (int i = 0; i < limCount; i++) {
      limits.put(readWstr(r), r.u32());
    }
    return limits;
  }

  private static Map<Long, Long> readRoundResultsFromStageInfo(Packet reply) {
    PacketReader r = advanceToRoundResults(reply);
    long rrCount = r.u32();
    Map<Long, Long> results = new java.util.LinkedHashMap<>();
    for (int i = 0; i < rrCount; i++) {
      long roundNo = r.u32();
      long code = r.u32();
      require(!results.containsKey(roundNo), "duplicate roundNo key in RoundResults: " + roundNo);
      results.put(roundNo, code);
    }
    return results;
  }

  private static PacketReader advanceToRoundResults(Packet reply) {
    require(reply.opcode() == 0xAF7E, "0x2C44 replies 0xAF7E");
    PacketReader r = new PacketReader(reply.body());
    r.u32();
    r.u16();
    r.u16();
    readWstr(r);
    r.u32();
    r.u16();
    r.u16();
    readWstr(r);
    r.u32();
    r.u32();
    r.u8();
    r.u8();
    require(r.u16() == 61625 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "StageClearTimes hdr");
    long ctCount = r.u32();
    for (int i = 0; i < ctCount; i++) {
      readWstr(r);
      r.u64();
    }
    require(r.u16() == 20552 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "RoundResults hdr");
    return r;
  }

  private static Map<String, Long> decodeContributionRankReply(Packet reply) {
    require(reply.opcode() == GuildCompetitionWire.S2C_MEMBER_INFO_CHANGED_BULK_INT, "0xC267 opcode");
    PacketReader r = new PacketReader(reply.body());
    long changeName = r.u32();
    require(changeName == GuildCompetitionWire.CHANGE_WEEKLY_CONTRIBUTION_WAR_POINT, "ChangeName");
    require(r.u16() == 27739 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "Members map hdr");
    long count = r.u32();
    Map<String, Long> members = new java.util.LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      members.put(readWstr(r), r.u32());
    }
    require(r.remaining() == 0, "0xC267 0 unread bytes");
    return members;
  }

  private static void verifyRoundStageLimitsAndReadTruncation(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedMinimalGuildTables(dbPath.getParent(), db);
      var accounts = new AccountDao(db);
      var chars = new CharacterDao(db);
      var acc = accounts.findOrCreate("limit_acc", "");
      var masterA = chars.create(acc.id(), 0, "LimitMasterA", 11);
      var memberA = chars.create(acc.id(), 1, "LimitMemberA", 11);
      var masterB = chars.create(acc.id(), 2, "LimitMasterB", 11);
      var memberB = chars.create(acc.id(), 3, "LimitMemberB", 11);
      insertGuildAndMember(db, 100L, "LimitGuildA", masterA.id(), 3, 0, "MASTER");
      insertMember(db, 100L, memberA.id(), "NORMAL");
      insertGuildAndMember(db, 200L, "LimitGuildB", masterB.id(), 3, 0, "MASTER");
      insertMember(db, 200L, memberB.id(), "NORMAL");

      var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
      var ch = new LocalChannel();
      loop.register(ch).syncUninterruptibly();
      try {
        Session session = new Session("limit-session", ch, Stage.GAME);
        session.account("limit_acc");
        P12WaveStateDao dao = new P12WaveStateDao(db);
        try (Connection conn = db.open()) {
          GuildCompetitionStore.applyCompetition(conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, 100L);
          GuildCompetitionStore.applyCompetition(conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, 200L);
        }

        // 1. Reject out-of-range roundNo (0, 999999, > default 8) and non-whitelisted stageId.
        byte[] zeroRoundStageFirst = new PacketWriter()
            .bytes(RoleListBuilder.wstr("CompStage_01")).u32(0).toByteArray();
        byte[] zeroRoundFirst = new PacketWriter()
            .u32(0).bytes(RoleListBuilder.wstr("CompStage_01")).toByteArray();
        byte[] hugeRound = new PacketWriter()
            .bytes(RoleListBuilder.wstr("CompStage_01")).u32(999999).toByteArray();
        byte[] aboveDefaultRound = new PacketWriter()
            .bytes(RoleListBuilder.wstr("CompStage_01")).u32(9).toByteArray();
        byte[] randomStage = new PacketWriter()
            .bytes(RoleListBuilder.wstr("FakeStage_Evil_01")).u32(1).toByteArray();
        for (byte[] badBody : List.of(
            zeroRoundStageFirst, zeroRoundFirst, hugeRound, aboveDefaultRound, randomStage)) {
          require(invokeStartStageResult(dao, memberA.id(), session, badBody) == 5,
              "invalid start stage request must return RESULT_NOT_APPLIED (5)");
        }
        require(countCompRoundRows(db, 100L) == 0, "rejected requests must insert 0 rows");

        // 2. Empty body defaults to roundNo=1 & GuildCompStage01, capped at 3 attempts.
        for (int attempt = 1; attempt <= 3; attempt++) {
          require(invokeStartStageResult(dao, memberA.id(), session, new byte[0]) == 0,
              "default GuildCompStage01 attempt " + attempt + " must succeed");
        }
        require(invokeStartStageResult(dao, memberA.id(), session, new byte[0]) == 5,
            "default GuildCompStage01 4th attempt must return RESULT_NOT_APPLIED (5)");
        require(countCompRoundRows(db, 100L) == 1, "default stage creates 1 row");

        // 3. guild_rule overrides for maxRounds, allowedStages, and maxRoundRows.
        upsertGuildRule(db, GuildCompetitionStore.RULE_MAX_ROUNDS, "2");
        upsertGuildRule(db, GuildCompetitionStore.RULE_ALLOWED_STAGES, "CustomStage_A, CustomStage_B");
        upsertGuildRule(db, GuildCompetitionStore.RULE_MAX_ROUND_ROWS, "3");

        byte[] customRound3 = new PacketWriter()
            .bytes(RoleListBuilder.wstr("CustomStage_A")).u32(3).toByteArray();
        byte[] oldDefaultStage = new PacketWriter()
            .bytes(RoleListBuilder.wstr("CompStage_01")).u32(1).toByteArray();
        byte[] customA1 = new PacketWriter()
            .bytes(RoleListBuilder.wstr("CustomStage_A")).u32(1).toByteArray();
        byte[] customB2 = new PacketWriter()
            .bytes(RoleListBuilder.wstr("CustomStage_B")).u32(2).toByteArray();
        byte[] customA2 = new PacketWriter()
            .bytes(RoleListBuilder.wstr("CustomStage_A")).u32(2).toByteArray();

        require(invokeStartStageResult(dao, memberA.id(), session, customRound3) == 5,
            "roundNo=3 rejected when GuildCompetitionMaxRounds=2");
        require(invokeStartStageResult(dao, memberA.id(), session, oldDefaultStage) == 5,
            "CompStage_01 rejected when overridden by GuildCompetitionAllowedStages");
        require(invokeStartStageResult(dao, memberA.id(), session, customA1) == 0,
            "CustomStage_A round 1 allowed by rule override");
        require(invokeStartStageResult(dao, memberA.id(), session, customB2) == 0,
            "CustomStage_B round 2 allowed by rule override (reaches maxRoundRows=3)");
        require(countCompRoundRows(db, 100L) == 3, "row count equals configured maxRoundRows=3");
        require(invokeStartStageResult(dao, memberA.id(), session, customA2) == 5,
            "new key rejected once maxRoundRows=3 is reached");
        require(countCompRoundRows(db, 100L) == 3, "row count remains capped at 3");
        require(invokeStartStageResult(dao, memberA.id(), session, customA1) == 0,
            "existing row can still increment attempt_count < 3 at row cap");

        // Verify hard cap on GuildCompetitionMaxRounds.
        upsertGuildRule(db, GuildCompetitionStore.RULE_MAX_ROUNDS, "9999");
        try (Connection conn = db.open()) {
          require(GuildCompetitionStore.readMaxRounds(conn) == GuildCompetitionStore.HARD_MAX_ROUNDS,
              "readMaxRounds must clamp excessive guild_rule value to HARD_MAX_ROUNDS");
        }

        // 4. Historical dirty rows exceeding maxRoundRows must be truncated by loadRounds and queries.
        upsertGuildRule(db, GuildCompetitionStore.RULE_MAX_ROUND_ROWS, "4");
        try (Connection conn = db.open();
            PreparedStatement ps = conn.prepareStatement(
                "INSERT OR IGNORE INTO guild_comp_round(season_key,guild_id,opponent_guild_id,"
                    + "round_no,stage_id,stage_hash,updated_at) VALUES(?,?,200,?,?,1,1000)")) {
          for (int i = 1; i <= 15; i++) {
            ps.setString(1, GuildCompetitionStore.DEFAULT_SEASON_KEY);
            ps.setLong(2, 100L);
            ps.setInt(3, i + 10);
            ps.setString(4, "DirtyStage_" + i);
            ps.executeUpdate();
          }
        }
        require(countCompRoundRows(db, 100L) >= 15, "dirty rows seeded in DB");
        try (Connection conn = db.open()) {
          var loaded = GuildCompetitionStore.loadRounds(
              conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, 100L);
          require(loaded.size() == 4, "loadRounds must be truncated to LIMIT 4, got=" + loaded.size());
        }

        session.selectCharacter(masterA);
        Packet stageInfo = dispatchRaw(
            db, session, GuildExpeditionService.OP_GUILD_COMP_STAGE_INFO, new byte[0]);
        require(readStageLimitsFromStageInfo(stageInfo).size() <= 4,
            "0x2C44 StageLimits bounded by LIMIT 4");
        require(readRoundResultsFromStageInfo(stageInfo).size() <= 4,
            "0x2C44 RoundResults bounded by LIMIT 4");

        Packet matchInfo = dispatchRaw(
            db, session, GuildExpeditionService.OP_GUILD_COMP_MATCH_INFO, new byte[0]);
        PacketReader mr = new PacketReader(matchInfo.body());
        require(mr.u16() == 44206 && mr.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "0xCEF5 hdr");
        require(mr.u32() <= 4L, "0xCEF5 MyGuildRounds bounded by LIMIT 4");

        Packet recordInfo = dispatchRaw(
            db, session, GuildExpeditionService.OP_GUILD_COMP_RECORD, new byte[0]);
        require(readHistoriesCountFromRecordInfo(recordInfo) == 4L,
            "0x0DE3 Histories count must equal LIMIT 4");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        ch.close().syncUninterruptibly();
        loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      }
    }
  }

  private static int invokeStartStageResult(
      P12WaveStateDao dao, long characterId, Session session, byte[] body) {
    Map<String, Object> overrides = new java.util.LinkedHashMap<>();
    GuildExpeditionService.handlePacket(
        dao, (int) characterId, session,
        new Packet(GuildExpeditionService.OP_GUILD_COMP_START_STAGE, body), overrides);
    return ((Number) overrides.get("Result")).intValue();
  }

  private static int countCompRoundRows(Database db, long guildId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM guild_comp_round WHERE season_key=? AND guild_id=?")) {
      ps.setString(1, GuildCompetitionStore.DEFAULT_SEASON_KEY);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void upsertGuildRule(Database db, String key, String value) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_rule(key,value,source) VALUES(?,?,'test') "
                + "ON CONFLICT(key) DO UPDATE SET value=excluded.value")) {
      ps.setString(1, key);
      ps.setString(2, value);
      ps.executeUpdate();
    }
  }

  private static long readHistoriesCountFromRecordInfo(Packet reply) {
    require(reply.opcode() == 0x8C60, "0x0DE3 replies 0x8C60");
    PacketReader r = new PacketReader(reply.body());
    r.u16();
    r.u16();
    readWstr(r);
    r.u32();
    r.u16();
    r.u16();
    long compCount = r.u32();
    require(compCount <= 4L, "0x0DE3 CompetitionInfo bounded by LIMIT 4");
    for (int i = 0; i < compCount; i++) {
      r.u32();
      r.u16();
      r.u16();
      r.u32();
      r.u32();
      r.u64();
      r.u32();
    }
    r.u8();
    r.u16();
    r.u16();
    return r.u32();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
