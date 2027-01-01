// 【模块职责】定向回归验证 encodeStageLimits 按轮口径、0xB263 百名外兜底与 u32 饱和、0xDE09 响应与周期结算闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 库中经 P12WaveRouter、GuildHandler 与 GuildExpeditionService 验证全链路。
// 【线程模型与不变量】单 JVM 临时库执行；所有测试数据隔离于临时目录，验证幂等防重入与零溢出。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更竞赛/排行/周期结算后运行本回归与既有公会回归套件。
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildCompetitionStore;
import org.jfzr.pvp.GuildCompetitionWire;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.GuildRankStore;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildC07SettlementAndWireRegression {
  private static final long TWO_WEEKS_MS = 14L * 24L * 3600L * 1000L;

  private GuildC07SettlementAndWireRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-c07-reg-");
    Path dbPath = dir.resolve("c07.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedGuildTables(dir, db);
      runAll(dir, dbPath, db);
      System.out.println("PASS: GuildC07SettlementAndWireRegression");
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
  }

  private static void runAll(Path dir, Path dbPath, Database db) throws Exception {
    var accounts = new AccountDao(db);
    var chars = new CharacterDao(db);
    var acc = accounts.findOrCreate("c07_acc", "");
    var masterA = chars.create(acc.id(), 0, "C07AlphaMaster", 11);
    var memberA = chars.create(acc.id(), 1, "C07AlphaMember", 11);
    var masterB = chars.create(acc.id(), 2, "C07BetaMaster", 11);
    var memberB = chars.create(acc.id(), 3, "C07BetaMember", 11);
    var loner = chars.create(acc.id(), 4, "C07NoGuildHero", 11);

    insertGuildAndMember(db, 100L, "C07Alpha", masterA.id(), 5, 0, "MASTER");
    insertMember(db, 100L, memberA.id(), "NORMAL");
    insertGuildAndMember(db, 200L, "C07Beta", masterB.id(), 5, 0, "MASTER");
    insertMember(db, 200L, memberB.id(), "NORMAL");

    var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var ch = new LocalChannel();
    loop.register(ch).syncUninterruptibly();
    ServerConfig cfg = new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), dir.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
    try (GameContext ctx = new GameContext(
        cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()))) {
      GuildHandler handler = new GuildHandler(ctx);
      Session session = new Session("c07-session", ch, Stage.GAME);
      session.account("c07_acc");

      verifyStartStageAndPerRoundLimits(db, session, masterA, memberA, masterB, loner);
      verifyContributionRankBeyond100AndU32Clamp(db, session, acc.id());
      verifyPeriodicSettlementsEndToEnd(db, handler, session, masterA, memberA, masterB);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      ch.close().syncUninterruptibly();
      loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void verifyStartStageAndPerRoundLimits(
      Database db, Session session, CharacterDao.Character masterA,
      CharacterDao.Character memberA, CharacterDao.Character masterB,
      CharacterDao.Character loner) throws Exception {
    byte[] r1Body = new PacketWriter().bytes(RoleListBuilder.wstr("Stage_Shared")).u32(1).toByteArray();

    // 1. Illegal 0xDE09: no guild -> must return 0x050D StartStageFailed with non-zero Result.
    session.selectCharacter(loner);
    List<Packet> noGuildReplies = dispatchAll(db, session, GuildExpeditionService.OP_GUILD_COMP_START_STAGE, r1Body);
    require(noGuildReplies.size() == 1
        && noGuildReplies.get(0).opcode() == GuildCompetitionWire.S2C_START_STAGE_FAILED,
        "no-guild 0xDE09 must emit 0x050D StartStageFailed");
    require(readStartStageFailedResult(noGuildReplies.get(0)) != 0L, "no-guild error code != 0");

    // 2. Apply Alpha only -> no opponent -> 0xDE09 must emit 0x050D StartStageFailed.
    session.selectCharacter(masterA);
    dispatchAll(db, session, GuildExpeditionService.OP_GUILD_COMP_APPLY, new byte[0]);
    List<Packet> noOppReplies = dispatchAll(db, session, GuildExpeditionService.OP_GUILD_COMP_START_STAGE, r1Body);
    require(noOppReplies.size() == 1
        && noOppReplies.get(0).opcode() == GuildCompetitionWire.S2C_START_STAGE_FAILED,
        "no-opponent 0xDE09 must emit 0x050D StartStageFailed");
    require(readStartStageFailedResult(noOppReplies.get(0)) == 6L, "no-opponent error code == 6");

    // 3. Apply Beta & set Beta's ban skills -> auto-paired -> 0xDE09 succeeds with [0xA93A, 0xE25C].
    session.selectCharacter(masterB);
    dispatchAll(db, session, GuildExpeditionService.OP_GUILD_COMP_APPLY, new byte[0]);
    byte[] banBody = new PacketWriter().u32(2)
        .bytes(RoleListBuilder.wstr("Skill_Meteor"))
        .bytes(RoleListBuilder.wstr("Skill_Blink")).toByteArray();
    dispatchAll(db, session, GuildExpeditionService.OP_GUILD_COMP_BAN_SKILL, banBody);

    session.selectCharacter(memberA);
    for (int i = 1; i <= 3; i++) {
      List<Packet> okReplies = dispatchAll(db, session, GuildExpeditionService.OP_GUILD_COMP_START_STAGE, r1Body);
      require(okReplies.size() == 2
          && okReplies.get(0).opcode() == GuildCompetitionWire.S2C_COMP_BANNED_SKILL_LIST
          && okReplies.get(1).opcode() == GuildCompetitionWire.S2C_START_GUILD_TIME_RECORD,
          "valid 0xDE09 attempt " + i + " must emit 0xA93A + 0xE25C");
      List<String> banned = decodeBannedSkills(okReplies.get(0));
      require(banned.size() == 2 && banned.contains("Skill_Meteor") && banned.contains("Skill_Blink"),
          "0xA93A must carry opponent banned skills, got=" + banned);
    }

    // 4th attempt in Round 1 must be rejected with 0x050D error code 8.
    List<Packet> overLimitReplies = dispatchAll(db, session, GuildExpeditionService.OP_GUILD_COMP_START_STAGE, r1Body);
    require(overLimitReplies.size() == 1
        && overLimitReplies.get(0).opcode() == GuildCompetitionWire.S2C_START_STAGE_FAILED
        && readStartStageFailedResult(overLimitReplies.get(0)) == 8L,
        "4th attempt in round 1 must return StartStageFailed(8)");

    // 4. Round 2 attempt 1 for the SAME stageId ("Stage_Shared"):
    //    0x2C44 StageLimits MUST report remaining = 2 (used = 1 in round 2), NOT 0 (cross-round 3+1=4)!
    byte[] r2Body = new PacketWriter().bytes(RoleListBuilder.wstr("Stage_Shared")).u32(2).toByteArray();
    List<Packet> r2Replies = dispatchAll(db, session, GuildExpeditionService.OP_GUILD_COMP_START_STAGE, r2Body);
    require(r2Replies.size() == 2
        && r2Replies.get(0).opcode() == GuildCompetitionWire.S2C_COMP_BANNED_SKILL_LIST,
        "round 2 attempt 1 must succeed");

    session.selectCharacter(masterA);
    Packet stageInfo = dispatchAll(db, session, GuildExpeditionService.OP_GUILD_COMP_STAGE_INFO, new byte[0]).get(0);
    Map<String, Long> limits = readStageLimitsFromStageInfo(stageInfo);
    require(Long.valueOf(2L).equals(limits.get("Stage_Shared")),
        "round 2 StageLimits for Stage_Shared must be remaining=2 (used=1), got=" + limits);
  }

  private static void verifyContributionRankBeyond100AndU32Clamp(
      Database db, Session session, long accountId) throws Exception {
    var chars = new CharacterDao(db);
    var accounts = new AccountDao(db);
    long rankGuildId = 300L;
    CharacterDao.Character member105 = null;
    P12WaveStateDao dao = new P12WaveStateDao(db);
    String weekKey = GuildRankStore.currentWeekKey();
    for (int i = 1; i <= 105; i++) {
      CharacterDao.Character ch;
      if (i == 105) {
        ch = chars.create(accountId, 5, "WarHero_105", 11);
      } else {
        var batchAcc = accounts.findOrCreate("c07_rank105_acc_" + ((i - 1) / 6), "");
        ch = chars.create(batchAcc.id(), (i - 1) % 6, "WarHero_" + i, 11);
      }
      if (i == 1) {
        insertGuildAndMember(db, rankGuildId, "WarRankGuild", ch.id(), 5, 0, "MASTER");
      } else {
        insertMember(db, rankGuildId, ch.id(), "NORMAL");
      }
      long points;
      if (i == 1) {
        points = 5_000_000_000L; // > 0xFFFF_FFFFL -> must saturate to 0xFFFF_FFFFL
      } else if (i == 2) {
        points = 3_000_000_000L; // > Integer.MAX_VALUE, <= 0xFFFF_FFFFL -> exact u32
      } else {
        points = 10_000L - i;
      }
      GuildRankStore.addMemberWeeklyWarPoint(dao, weekKey, rankGuildId, ch.id(), points);
      if (i == 105) {
        member105 = ch;
      }
    }

    session.selectCharacter(member105);
    Map<String, Object> ov = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(
        dao, (int) member105.id(), session,
        new Packet(GuildExpeditionService.OP_GUILD_CONTRIB_RANK, new byte[0]), ov);
    require(Long.valueOf(105L).equals(ov.get("MyRank")),
        "105th member MyRank must be 105, got=" + ov.get("MyRank"));
    require(Long.valueOf(10_000L - 105L).equals(ov.get("WeeklyContributionWarPoint")),
        "105th member WeeklyContributionWarPoint mismatch");

    List<Packet> replies = dispatchAll(db, session, GuildExpeditionService.OP_GUILD_CONTRIB_RANK, new byte[0]);
    require(replies.size() == 1
        && replies.get(0).opcode() == GuildCompetitionWire.S2C_MEMBER_INFO_CHANGED_BULK_INT,
        "0xB263 must emit 0xC267");
    Map<String, Long> map = decodeContributionRankReply(replies.get(0));
    require(map.size() == 101, "0xB263 for rank 105 must contain Top 100 + self (101), got=" + map.size());
    require(Long.valueOf(GuildCompetitionWire.MAX_U32).equals(map.get("WarHero_1")),
        "WarHero_1 > 0xFFFFFFFF must saturate to 0xFFFFFFFF, got=" + map.get("WarHero_1"));
    require(Long.valueOf(3_000_000_000L).equals(map.get("WarHero_2")),
        "WarHero_2 > Integer.MAX_VALUE must encode exact u32, got=" + map.get("WarHero_2"));
    require(Long.valueOf(10_000L - 105L).equals(map.get("WarHero_105")),
        "105th member WarHero_105 must be included in 0xC267 map");
  }

  private static void verifyPeriodicSettlementsEndToEnd(
      Database db, GuildHandler handler, Session session,
      CharacterDao.Character masterA, CharacterDao.Character memberA,
      CharacterDao.Character masterB) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    long nowMs = System.currentTimeMillis();
    long expiredMs = nowMs - TWO_WEEKS_MS;
    String oldWeek = GuildExpeditionService.siegeCycleKey(expiredMs);

    // 1. Seed competition round scores and backdate entry updated_at to prior week.
    GuildCompetitionStore.recordRoundResult(
        dao, GuildCompetitionStore.DEFAULT_SEASON_KEY, 100L, 200L,
        2, "Stage_Shared", 31000L, 180, 90, 0, "", 0, 0);
    exec(db, "UPDATE guild_comp_entry SET updated_at=" + expiredMs + " WHERE guild_id IN (100, 200)");

    // 2. Seed an expired BOSS_DEFEATED expedition run (with diamond_pool=120) and an expired ACTIVE run.
    session.selectCharacter(masterA);
    var expDefeated = handler.enterExpeditionStage(session, 9801, 500L);
    require(expDefeated.ok(), "start defeated expedition");
    require(handler.reportExpeditionDamage(session, expDefeated.runId(), 500L).ok(), "defeat boss");
    exec(db, "UPDATE guild_expedition_run SET week_key='" + oldWeek
        + "', diamond_pool=120, clear_time_sec=45, started_at=" + expiredMs
        + " WHERE run_id=" + expDefeated.runId());

    var expActive = handler.enterExpeditionStage(session, 9802, 500L);
    require(expActive.ok(), "start active expedition");
    exec(db, "UPDATE guild_expedition_run SET week_key='" + oldWeek
        + "', started_at=" + expiredMs + " WHERE run_id=" + expActive.runId());

    // 3. Seed expired siege bid cycle for zone 501 (Alpha bids 900, Beta bids 500).
    exec(db, "INSERT INTO guild_siege_bid(cycle_key,zone_id,guild_id,bid_point,updated_at) "
        + "VALUES('" + oldWeek + "',501,100,900," + expiredMs + ")");
    exec(db, "INSERT INTO guild_siege_bid(cycle_key,zone_id,guild_id,bid_point,updated_at) "
        + "VALUES('" + oldWeek + "',501,200,500," + expiredMs + ")");

    // Trigger periodic settlement via GuildHandler.
    var summary = handler.runPeriodicSettlements(nowMs);
    require(summary.competitionsSettled() == 2,
        "expected 2 competition entries settled, got=" + summary.competitionsSettled());
    require(summary.expeditionsSettled() == 1 && summary.expeditionsExpired() == 1,
        "expected 1 expedition settled + 1 expired, got=" + summary);
    require(summary.siegeZonesSettled() == 1,
        "expected 1 siege zone settled, got=" + summary.siegeZonesSettled());

    // Replay must be 100% idempotent (0 new settlements).
    var replay = handler.runPeriodicSettlements(nowMs);
    require(replay.totalSettled() == 0, "replayed periodic settlement must be idempotent, got=" + replay);

    // Verify competition STATE_SETTLED=3 in DB, 0x2C44 returns State=3, and 0xDE09 rejects settled entry.
    try (Connection conn = db.open()) {
      var entryA = GuildCompetitionStore.loadEntry(conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, 100L);
      var entryB = GuildCompetitionStore.loadEntry(conn, GuildCompetitionStore.DEFAULT_SEASON_KEY, 200L);
      require(entryA != null && entryA.state() == GuildCompetitionStore.STATE_SETTLED,
          "Alpha entry must be STATE_SETTLED=3");
      require(entryB != null && entryB.state() == GuildCompetitionStore.STATE_SETTLED,
          "Beta entry must be STATE_SETTLED=3");
    }
    Packet settledStageInfo = dispatchAll(db, session, GuildExpeditionService.OP_GUILD_COMP_STAGE_INFO, new byte[0]).get(0);
    require(new PacketReader(settledStageInfo.body()).u32() == 3L, "0x2C44 State must be 3 (SETTLED)");

    byte[] afterSettleStart = new PacketWriter().bytes(RoleListBuilder.wstr("Stage_Shared")).u32(3).toByteArray();
    List<Packet> settledStartReplies = dispatchAll(
        db, session, GuildExpeditionService.OP_GUILD_COMP_START_STAGE, afterSettleStart);
    require(settledStartReplies.size() == 1
        && settledStartReplies.get(0).opcode() == GuildCompetitionWire.S2C_START_STAGE_FAILED
        && readStartStageFailedResult(settledStartReplies.get(0)) == 7L,
        "0xDE09 after STATE_SETTLED must return StartStageFailed(7)");

    // Verify expedition settlement distributed 120 diamonds and expired stale run.
    require(GuildExpeditionService.walletDiamonds(dao, (int) masterA.id()) == 120L,
        "periodic expedition settlement must distribute 120 diamonds to contributor");
    require("EXPIRED".equals(queryString(db,
        "SELECT state FROM guild_expedition_run WHERE run_id=" + expActive.runId())),
        "stale ACTIVE run must transition to EXPIRED");

    // Verify siege zone 501 is occupied by Alpha (100) and memberA can claim 0x021F siege reward.
    require(queryLong(db, "SELECT owner_guild_id FROM guild_siege_zone WHERE zone_id=501") == 100L,
        "winning bidder Alpha (100) must occupy siege zone 501");
    session.selectCharacter(memberA);
    Packet claimReply = dispatchAll(
        db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
        new PacketWriter().u32(501).toByteArray()).get(0);
    Map<String, Object> claimDecoded = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD),
        claimReply.body());
    require(((Number) claimDecoded.get("Result")).intValue() == 0,
        "memberA must successfully claim 0x021F siege reward after periodic siege settlement");
    require(queryLong(db,
        "SELECT siege_coin FROM guild_siege_member_progress WHERE guild_id=100 AND character_id="
            + memberA.id()) == GuildExpeditionService.SIEGE_REWARD_COINS,
        "memberA siege_coin must equal SIEGE_REWARD_COINS");
  }

  private static List<Packet> dispatchAll(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    require(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add),
        "dispatch op=" + opcode);
    P12WaveRouter.flushBatchEngine(db);
    return sink;
  }

  private static long readStartStageFailedResult(Packet pkt) {
    PacketReader r = new PacketReader(pkt.body());
    require(r.u16() == 36760 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "PlayerIds hdr");
    long count = r.u32();
    for (int i = 0; i < count; i++) {
      readWstr(r);
    }
    require(r.u16() == 38047 && r.u16() == 30425, "BlockExpiration hdr");
    r.u64();
    long result = r.u32();
    require(r.remaining() == 0, "0x050D trailing clean");
    return result;
  }

  private static List<String> decodeBannedSkills(Packet pkt) {
    PacketReader r = new PacketReader(pkt.body());
    require(r.u16() == 46370 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "BannedSkills hdr");
    long count = r.u32();
    List<String> out = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      out.add(readWstr(r));
    }
    require(r.remaining() == 0, "0xA93A trailing clean");
    return out;
  }

  private static Map<String, Long> readStageLimitsFromStageInfo(Packet reply) {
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
    r.u16();
    r.u16();
    long ctCount = r.u32();
    for (int i = 0; i < ctCount; i++) {
      readWstr(r);
      r.u64();
    }
    r.u16();
    r.u16();
    long rrCount = r.u32();
    for (int i = 0; i < rrCount; i++) {
      r.u32();
      r.u32();
    }
    require(r.u16() == 4857 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "StageLimits hdr");
    long limCount = r.u32();
    Map<String, Long> limits = new LinkedHashMap<>();
    for (int i = 0; i < limCount; i++) {
      limits.put(readWstr(r), r.u32());
    }
    return limits;
  }

  private static Map<String, Long> decodeContributionRankReply(Packet reply) {
    PacketReader r = new PacketReader(reply.body());
    require(r.u32() == GuildCompetitionWire.CHANGE_WEEKLY_CONTRIBUTION_WAR_POINT, "ChangeName");
    require(r.u16() == 27739 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "Members hdr");
    long count = r.u32();
    Map<String, Long> map = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      map.put(readWstr(r), r.u32());
    }
    require(r.remaining() == 0, "0xC267 trailing clean");
    return map;
  }

  private static String readWstr(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void seedGuildTables(Path dir, Database db) throws Exception {
    Path formula = dir.resolve("Common/Script/Formula");
    Files.createDirectories(formula);
    Files.writeString(formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\n");
    Files.writeString(formula.resolve("UpdateStatus.lua"),
        "function CommonStatusInit(actor) end\nfunction CalculatePlayerStatus(actor) end\n");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY,guild_id TEXT NOT NULL UNIQUE,"
          + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,"
          + "capacity INTEGER NOT NULL DEFAULT 200,novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
          + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
          + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
          + "grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
          + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL DEFAULT 1)");
    }
  }

  private static void insertGuildAndMember(
      Database db, long guildId, String name, long masterCharId, int level, int novice, String grade)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement g = conn.prepareStatement(
            "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) VALUES(?,?,?,?,200,?)")) {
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

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
