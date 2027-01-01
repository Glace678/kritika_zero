// 【模块职责】端到端验证公会远征运行期开战、伤害累计、权限与分钻守恒结算及 4 条查询路由二进制容器回包。
// 【上游入口与下游输出】通过 GuildHandler 运行期钩子写入隔离 SQLite，再经 P12WaveRouter 与 P12BinaryWireCodec 解码核验。
// 【线程模型与不变量】独立 Netty LocalChannel 与临时 SQLite；查询路径严禁写入 p12_guild_competition。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整远征容器布局或结算规则后运行本回归与 5 个基线回归。

package org.jfzr.game;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildHandler;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildExpeditionLifecycleRegression {
  private static final int STAGE_HASH = 9401;
  private static final int UNUSED_STAGE_HASH = 9999;

  private GuildExpeditionLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-expedition-lifecycle-");
    Path dbPath = dir.resolve("expedition_lifecycle.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      verifyIndependentWeekColumns();
      createGuildTables(db);
      runScenario(dir, dbPath, db);
      System.out.println("PASS: GuildExpeditionLifecycleRegression");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyIndependentWeekColumns() throws Exception {
    try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
        var statement = conn.createStatement()) {
      GuildExpeditionService.ensureSchema(conn);
      statement.execute("INSERT INTO guild_siege_stats(guild_id,point) VALUES(7,91)");
      statement.execute("INSERT INTO guild_siege_member_progress(guild_id,character_id,weekly_cycle_key)"
          + " VALUES(7,21,'existing-cycle')");
      statement.execute("ALTER TABLE guild_siege_stats DROP COLUMN weekly_donate_week_key");
      statement.execute("ALTER TABLE guild_siege_member_progress DROP COLUMN weekly_week_key");
      GuildExpeditionService.ensureSchema(conn);
      GuildExpeditionService.ensureSchema(conn);
      try (var row = statement.executeQuery("SELECT s.point,s.weekly_donate_week_key,"
          + " m.weekly_cycle_key,m.weekly_week_key FROM guild_siege_stats s"
          + " JOIN guild_siege_member_progress m ON m.guild_id=s.guild_id WHERE s.guild_id=7")) {
        require(row.next() && row.getInt(1) == 91 && row.getString(2).isEmpty()
            && row.getString(3).equals("existing-cycle") && row.getString(4).isEmpty(),
            "independent week columns, old balances and existing cycle");
      }
    }
  }

  private static void createGuildTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT NOT NULL UNIQUE, "
          + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, "
          + "level INTEGER NOT NULL DEFAULT 1, capacity INTEGER NOT NULL DEFAULT 50, "
          + "novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
          + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
          + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
          + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, "
          + "joined_at INTEGER NOT NULL DEFAULT 1)");
    }
  }

  private static void runScenario(Path dir, Path dbPath, Database db) throws Exception {
    var accounts = new AccountDao(db);
    var characters = new CharacterDao(db);
    var acc = accounts.findOrCreate("exped_e2e_acc", "");
    var master = characters.create(acc.id(), 0, "GuildMasterHero", 11);
    var member = characters.create(acc.id(), 1, "GuildMemberHero", 11);
    var outsider = characters.create(acc.id(), 2, "OutsiderHero", 11);
    var fresh = characters.create(acc.id(), 3, "FreshBlankHero", 11);
    var noviceChar = characters.create(acc.id(), 4, "NoviceGuildHero", 11);
    var lowLvlChar = characters.create(acc.id(), 5, "LowLevelGuildHero", 11);
    var unlockedMate = characters.create(acc.id(), 6, "UnlockedMateHero", 11);

    long guildId = insertGuild(db, "IronVanguard", master.id(), 3, 0);
    long otherGuildId = insertGuild(db, "ShadowOutsiders", outsider.id(), 3, 0);
    long noviceGuildId = insertGuild(db, "NoviceHall", noviceChar.id(), 5, 1);
    long lowLvlGuildId = insertGuild(db, "LevelOneGuild", lowLvlChar.id(), 1, 0);

    insertMember(db, master.id(), guildId, "MASTER");
    insertMember(db, member.id(), guildId, "NORMAL");
    insertMember(db, unlockedMate.id(), guildId, "NORMAL");
    insertMember(db, outsider.id(), otherGuildId, "MASTER");
    insertMember(db, noviceChar.id(), noviceGuildId, "MASTER");
    insertMember(db, lowLvlChar.id(), lowLvlGuildId, "MASTER");

    var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var ch = new LocalChannel();
    loop.register(ch).syncUninterruptibly();
    var cfg = new org.jfzr.config.ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), dir.toString(),
        org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    GameContext ctx = new GameContext(
        cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()));
    try {
      GuildHandler handler = new GuildHandler(ctx);
      Session session = new Session("exped-e2e", ch, Stage.GAME);
      session.account("exped_e2e_acc");

      verifyEligibilityGuards(handler, session, fresh, noviceChar, lowLvlChar);
      long runId = verifyCombatAndSettlement(db, handler, session, master, member, outsider);
      verifyWeeklyClaimLock(handler, session, master, unlockedMate, runId);
      verifyQueryWirePayloads(db, session, master, fresh, guildId);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      ctx.close();
      ch.close().syncUninterruptibly();
      loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void verifyEligibilityGuards(
      GuildHandler handler, Session session, CharacterDao.Character fresh,
      CharacterDao.Character noviceChar, CharacterDao.Character lowLvlChar) {
    session.selectCharacter(fresh);
    var noGuild = handler.enterExpeditionStage(session, STAGE_HASH, 1000L);
    require(noGuild.resultCode() == GuildExpeditionService.RESULT_NO_GUILD,
        "character without guild must be rejected");

    session.selectCharacter(noviceChar);
    var noviceRes = handler.enterExpeditionStage(session, STAGE_HASH, 1000L);
    require(noviceRes.resultCode() == GuildExpeditionService.RESULT_NOVICE_GUILD_FORBIDDEN,
        "novice guild must be rejected");

    session.selectCharacter(lowLvlChar);
    var lowLvlRes = handler.enterExpeditionStage(session, STAGE_HASH, 1000L);
    require(lowLvlRes.resultCode() == GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW,
        "under-level guild must be rejected");
  }

  private static long verifyCombatAndSettlement(
      Database db, GuildHandler handler, Session session,
      CharacterDao.Character master, CharacterDao.Character member,
      CharacterDao.Character outsider) throws Exception {
    session.selectCharacter(master);
    var started = handler.enterExpeditionStage(session, STAGE_HASH, 1000L);
    require(started.ok() && started.runId() > 0L, "eligible guild should start expedition");
    long runId = started.runId();

    var dupStart = handler.enterExpeditionStage(session, STAGE_HASH, 1000L);
    require(dupStart.resultCode() == GuildExpeditionService.RESULT_ALREADY_ACTIVE,
        "duplicate active stage start must be rejected");

    session.selectCharacter(outsider);
    var outsiderHit = handler.reportExpeditionDamage(session, runId, 100L);
    require(outsiderHit.resultCode() == GuildExpeditionService.RESULT_PERMISSION_DENIED,
        "outsider damage must be rejected");

    session.selectCharacter(master);
    var hit1 = handler.reportExpeditionDamage(session, runId, 600L);
    require(hit1.ok() && hit1.remainingHp() == 400L, "master hit should leave 400 hp");

    session.selectCharacter(member);
    var hit2 = handler.reportExpeditionDamage(session, runId, 400L);
    require(hit2.ok() && hit2.remainingHp() == 0L, "member kill should leave 0 hp");

    long clearSec = queryLong(db, "SELECT clear_time_sec FROM guild_expedition_run WHERE run_id=" + runId);
    require(clearSec > 0L, "clear_time_sec must be > 0 after boss defeated");

    var memberSettle = handler.settleExpedition(session, runId, 101L);
    require(memberSettle.resultCode() == GuildExpeditionService.RESULT_PERMISSION_DENIED,
        "normal member settlement must be rejected");

    session.selectCharacter(master);
    var masterSettle = handler.settleExpedition(session, runId, 101L);
    require(masterSettle.ok() && masterSettle.split() != null, "master settlement must succeed");
    long splitSum = masterSettle.split().shares().stream()
        .mapToLong(GuildExpeditionService.MemberShare::diamonds).sum();
    require(splitSum == 101L, "diamond split sum must equal diamondPool");

    P12WaveStateDao p12Dao = new P12WaveStateDao(db);
    long walletSum = GuildExpeditionService.walletDiamonds(p12Dao, Math.toIntExact(master.id()))
        + GuildExpeditionService.walletDiamonds(p12Dao, Math.toIntExact(member.id()));
    require(walletSum == 101L, "wallet diamond sum must conserve diamondPool");

    long lockCount = queryLong(db,
        "SELECT COUNT(*) FROM guild_expedition_claim_lock WHERE run_id=" + runId);
    require(lockCount == 2L, "claim lock must record both rewarded members");

    var doubleSettle = handler.settleExpedition(session, runId, 101L);
    require(!doubleSettle.ok(), "duplicate settlement on same run must be rejected");
    return runId;
  }

  private static void verifyWeeklyClaimLock(
      GuildHandler handler, Session session, CharacterDao.Character master,
      CharacterDao.Character unlockedMate, long firstRunId) {
    session.selectCharacter(master);
    var lockedRestart = handler.enterExpeditionStage(session, STAGE_HASH, 500L);
    require(!lockedRestart.ok(), "weekly-locked character cannot re-enter same stage in same week");

    session.selectCharacter(unlockedMate);
    var restart = handler.enterExpeditionStage(session, STAGE_HASH, 500L);
    require(restart.ok() && restart.runId() > firstRunId, "unlocked member can restart settled stage");

    session.selectCharacter(master);
    var lockedDmg = handler.reportExpeditionDamage(session, restart.runId(), 500L);
    require(!lockedDmg.ok(), "weekly-locked character damage must be rejected");
  }

  private static void verifyQueryWirePayloads(
      Database db, Session session, CharacterDao.Character master,
      CharacterDao.Character fresh, long guildId) throws Exception {
    require(GuildExpeditionService.SUPPORTED_OPCODES.size() == 6, "SUPPORTED_OPCODES size == 6");
    long dbPoints = queryLong(db,
        "SELECT COALESCE(SUM(c.clear_points),0) FROM guild_expedition_run r "
            + "JOIN guild_expedition_contrib c ON c.run_id=r.run_id "
            + "WHERE r.guild_id=" + guildId + " AND r.settled=1");
    long dbClearSec = queryLong(db,
        "SELECT COALESCE(SUM(clear_time_sec),0) FROM guild_expedition_run "
            + "WHERE guild_id=" + guildId + " AND settled=1");

    Packet masterStagePkt = dispatch(db, session, master, GuildExpeditionService.OP_MY_STAGE_RECORDS, new byte[0]);
    Packet freshStagePkt = dispatch(db, session, fresh, GuildExpeditionService.OP_MY_STAGE_RECORDS, new byte[0]);
    verifyStageRecordListPacket(masterStagePkt, STAGE_HASH, dbPoints, dbClearSec, 2L);
    require(!sha256(masterStagePkt.body()).equals(sha256(freshStagePkt.body())),
        "0x1E19 SHA-256 must differ between active and fresh characters");

    Packet masterRankListPkt = dispatch(db, session, master, GuildExpeditionService.OP_MY_RANK_LIST, new byte[0]);
    Packet freshRankListPkt = dispatch(db, session, fresh, GuildExpeditionService.OP_MY_RANK_LIST, new byte[0]);
    verifyMyRankListPacket(
        masterRankListPkt, guildId, "IronVanguard", 3L, master.id(), master.name(),
        2L, dbPoints, dbClearSec);
    require(!sha256(masterRankListPkt.body()).equals(sha256(freshRankListPkt.body())),
        "0x2773 SHA-256 must differ between active and fresh characters");

    Packet masterRankInfoPkt = dispatch(db, session, master, GuildExpeditionService.OP_MY_RANK_INFO, new byte[0]);
    Packet freshRankInfoPkt = dispatch(db, session, fresh, GuildExpeditionService.OP_MY_RANK_INFO, new byte[0]);
    Map<String, Object> decodedInfo = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(GuildExpeditionService.OP_MY_RANK_INFO), masterRankInfoPkt.body());
    require(Long.valueOf(0L).equals(decodedInfo.get("Result")), "0x6E65 Result=0");
    require(Long.valueOf(guildId).equals(decodedInfo.get("OidGuild")), "0x6E65 OidGuild");
    require(Long.valueOf(1L).equals(decodedInfo.get("RankNumber")), "0x6E65 RankNumber=1");
    require(Long.valueOf(2L).equals(decodedInfo.get("JoinMemberCount")), "0x6E65 JoinMemberCount=2");
    require(Long.valueOf(dbPoints).equals(decodedInfo.get("TotalPoint")), "0x6E65 TotalPoint");
    require(Long.valueOf(dbClearSec).equals(decodedInfo.get("TotalClearSecond")), "0x6E65 TotalClearSecond");
    require(!sha256(masterRankInfoPkt.body()).equals(sha256(freshRankInfoPkt.body())),
        "0x6E65 SHA-256 must differ between active and fresh characters");

    byte[] stageReq = new PacketWriter().u32(STAGE_HASH).toByteArray();
    byte[] unusedReq = new PacketWriter().u32(UNUSED_STAGE_HASH).toByteArray();
    Packet topStagePkt = dispatch(db, session, master, GuildExpeditionService.OP_STAGE_TOP_RECORDS, stageReq);
    Packet emptyStagePkt = dispatch(db, session, fresh, GuildExpeditionService.OP_STAGE_TOP_RECORDS, unusedReq);
    verifyStageTopRecordPacket(
        topStagePkt, STAGE_HASH, guildId, "IronVanguard", 3L, master.id(), master.name(),
        2L, dbPoints, dbClearSec);
    require(!sha256(topStagePkt.body()).equals(sha256(emptyStagePkt.body())),
        "0xD65A SHA-256 must differ between populated and empty stages");

    long compRows = queryLong(db, "SELECT COUNT(*) FROM p12_guild_competition");
    require(compRows == 0L, "queries must never write p12_guild_competition");
  }

  private static void verifyStageRecordListPacket(
      Packet pkt, int expectedStage, long expectedPts, long expectedClearSec, long expectedMembers) {
    require(pkt.opcode() == 0xDBF1, "0x1E19 reply opcode must be 0xDBF1");
    PacketReader r = new PacketReader(pkt.body());
    require(r.u32() == 0L, "0xDBF1 Result == 0");
    require(r.u16() == 42801 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "StageRecordList map header");
    long count = r.u32();
    require(count == 1L, "StageRecordList must contain 1 stage entry");
    require((int) r.u32() == expectedStage, "StageRecordList key stageHash");
    require(r.u16() == P12BinaryWireCodec.mapValueTag16(0)
        && r.u16() == GuildExpeditionService.STAGE_RECORD_TYPE16, "StageRecordList value type16");
    require((int) r.u32() == expectedStage, "StageRecord value stageHash");
    require(r.u32() == expectedPts, "StageRecord value clearPoints");
    require(r.u32() == expectedClearSec, "StageRecord value clearTimeSec");
    require(r.u32() == expectedMembers, "StageRecord value joinMembers");
    require(r.u64() > 0L, "StageRecord value updatedTime > 0");
    require(r.remaining() == 0, "0xDBF1 zero unread bytes");
  }

  private static void verifyMyRankListPacket(
      Packet pkt, long oidGuild, String guildId, long level, long masterOid, String masterName,
      long members, long pts, long clearSec) {
    require(pkt.opcode() == 0x7EBD, "0x2773 reply opcode must be 0x7EBD");
    PacketReader r = new PacketReader(pkt.body());
    require(r.u32() == 0L, "0x7EBD Result == 0");
    require(r.u16() == 61449 && r.u16() == GuildExpeditionService.RANK_INFO_TYPE16, "MyRankInfo struct_hdr");
    verifyRankFields(r, 1L, oidGuild, guildId, level, masterOid, masterName, members, pts, clearSec);
    require(r.u16() == 15353 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "MyRankList array header");
    long count = r.u32();
    require(count == 1L, "MyRankList must be non-empty");
    require(r.u16() == P12BinaryWireCodec.itemTag16(0)
        && r.u16() == GuildExpeditionService.RANK_INFO_TYPE16, "MyRankList item0 header");
    verifyRankFields(r, 1L, oidGuild, guildId, level, masterOid, masterName, members, pts, clearSec);
    require(r.remaining() == 0, "0x7EBD zero unread bytes");
  }

  private static void verifyStageTopRecordPacket(
      Packet pkt, int stageHash, long oidGuild, String guildId, long level, long masterOid,
      String masterName, long members, long pts, long clearSec) {
    require(pkt.opcode() == 0xD8C9, "0xD65A reply opcode must be 0xD8C9");
    PacketReader r = new PacketReader(pkt.body());
    require(r.u32() == 0L, "0xD8C9 Result == 0");
    require((int) r.u32() == stageHash, "0xD8C9 StageHash");
    require(r.u16() == 57576 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "TopRecordList array header");
    long count = r.u32();
    require(count == 1L, "TopRecordList must be non-empty");
    require(r.u16() == P12BinaryWireCodec.itemTag16(0)
        && r.u16() == GuildExpeditionService.RANK_INFO_TYPE16, "TopRecordList item0 header");
    verifyRankFields(r, 1L, oidGuild, guildId, level, masterOid, masterName, members, pts, clearSec);
    require(r.u16() == 3243 && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "UpdatedTime header");
    require(r.u64() > 0L, "UpdatedTime must be > 0");
    require(r.remaining() == 0, "0xD8C9 zero unread bytes");
  }

  private static void verifyRankFields(
      PacketReader r, long rank, long oidGuild, String guildId, long level,
      long masterOid, String masterName, long members, long pts, long clearSec) {
    require(r.u32() == rank, "RankNumber");
    require(r.u64() == oidGuild, "OidGuild");
    require(readWstr(r).equals(guildId), "GuildId");
    require(r.u32() == level, "GuildLevel");
    require(r.u64() == masterOid, "GuildMasterOidPlayer");
    require(readWstr(r).equals(masterName), "GuildMasterPlayerId");
    require(r.u32() == members, "JoinMemberCount");
    require(r.u32() == pts, "ClearPoint");
    require(r.u32() == clearSec, "ClearTime");
  }

  private static String readWstr(PacketReader r) {
    int codeUnits = r.u16();
    byte[] raw = r.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static Packet dispatch(
      Database db, Session session, CharacterDao.Character actor, int opcode, byte[] body) {
    session.selectCharacter(actor);
    List<Packet> replies = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add);
    P12WaveRouter.flushBatchEngine(db);
    require(handled && replies.size() == 1, "dispatch must emit 1 reply for op=0x" + Integer.toHexString(opcode));
    return replies.get(0);
  }

  private static long insertGuild(
      Database db, String name, long masterCharId, int level, int novice) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_guild(guild_id, master_character_id, level, capacity, novice) VALUES(?,?,?,50,?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, name);
      ps.setLong(2, masterCharId);
      ps.setInt(3, level);
      ps.setInt(4, novice);
      ps.executeUpdate();
      try (ResultSet rs = ps.getGeneratedKeys()) {
        require(rs.next(), "guild insert generated key");
        return rs.getLong(1);
      }
    }
  }

  private static void insertMember(Database db, long charId, long guildId, String grade)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES(?,?,?,1)")) {
      ps.setLong(1, charId);
      ps.setLong(2, guildId);
      ps.setString(3, grade);
      ps.executeUpdate();
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String sha256(byte[] data) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
