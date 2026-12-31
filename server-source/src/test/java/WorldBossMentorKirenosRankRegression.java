// 【模块职责】验证世界领主 6 条、师徒 2 条与骑士团领奖 0x9914 共 9 条 RankSystem 路由的真实只读查询与幂等领奖闭环。
// 【上游入口与下游输出】经 P12WaveRouter.dispatch() 驱动真实编解码，使用独立临时 SQLite 库，不触碰生产库。
// 【线程模型与不变量】单 JVM 串行断言空库零建表、0xB010 个人/公会独立解码、领奖资格与防重领幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更世界领主、师徒榜单或骑士团领奖逻辑后运行本回归。

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossService;

public final class WorldBossMentorKirenosRankRegression {
  private static int assertions;

  private WorldBossMentorKirenosRankRegression() {}

  private record DecodedWbIndiv(
      long rank, long charId, String name, long classType, long damage, long guildId) {}

  private record DecodedWbGuild(
      long rank, long guildId, String name, long level, long damage, long members) {}

  private record DecodedMentor(
      long rank, long mentorId, String name, long points, long graduated, long active) {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("wb-mentor-kirenos-rank-");
    Path dbPath = dir.resolve("rank9.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        verifyEmptyDatabaseSafety(db);
        verifyWorldBossRoutesAndReward(db);
        verifyWorldBossPageClampAndGuildTieBreak(dir);
        verifyMentorRankRoutes(db);
        verifyKirenosRewardIdempotency(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir.resolve("rank9.db-wal"));
      Files.deleteIfExists(dir.resolve("rank9.db-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: WorldBossMentorKirenosRankRegression assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("WorldBossMentorKirenosRankRegression failed: " + message);
    }
  }

  private static Session makeSession(int charId, String accountName) {
    Session session = new Session("rank9-" + charId, null, null);
    session.characterId(charId);
    session.accountId(charId);
    session.playerSerial(charId * 10);
    session.account(accountName);
    return session;
  }

  private static byte[] dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "dispatched op=0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    return sink.get(0).body();
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    byte[] replyBody = dispatchRaw(db, session, opcode, body);
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    return P12BinaryWireCodec.decodeReply(schema, replyBody);
  }

  private static boolean tableExists(Database db, String tableName) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static void verifyEmptyDatabaseSafety(Database db) throws Exception {
    Session actor = makeSession(101, "EmptyActor");
    for (int op : new int[] {
        RankingPersistenceService.OP_WB_INDIV_RANK,
        RankingPersistenceService.OP_WB_GUILD_RANK,
        RankingPersistenceService.OP_WB_INDIV_MY}) {
      Map<String, Object> decoded = dispatchAndDecode(db, actor, op, new byte[0]);
      check(asLong(decoded, "Result") == 0L, "empty wb rank result=0 op=" + op);
      check(asLong(decoded, "PageIndex") == 0L, "empty wb PageIndex=0 op=" + op);
      check(asLong(decoded, "PageCount") == 0L, "empty wb PageCount=0 op=" + op);
      check(asLong(decoded, "TotalCount") == 0L, "empty wb TotalCount=0 op=" + op);
      check(asLong(decoded, "Ranks") == 0L, "empty wb Ranks=0 op=" + op);
    }
    Map<String, Object> contrib = dispatchAndDecode(
        db, actor, RankingPersistenceService.OP_WB_CONTRIB, new byte[0]);
    check(asLong(contrib, "PlayerRank") == 0L && asLong(contrib, "GuildRank") == 0L,
        "empty contrib arrays");

    Map<String, Object> wbResult = dispatchAndDecode(
        db, actor, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
    check(asLong(wbResult, "Rank") == 0L && asLong(wbResult, "Rank_14") == 0L
        && asLong(wbResult, "Contribute") == 0L && asLong(wbResult, "Contribute_16") == 0L,
        "empty wb result zeroed");

    Map<String, Object> mentorTop = dispatchAndDecode(
        db, actor, RankingPersistenceService.OP_MENTOR_TOP100, new byte[0]);
    check(asLong(mentorTop, "Result") == 0L && asLong(mentorTop, "Top100Rank") == 0L,
        "empty mentor top100");
    Map<String, Object> mentorMy = dispatchAndDecode(
        db, actor, RankingPersistenceService.OP_MENTOR_MY, new byte[0]);
    check(asLong(mentorMy, "Result") == 0L && asLong(mentorMy, "Rank") == 0L,
        "empty mentor my");

    Map<String, Object> wbReward = dispatchAndDecode(
        db, actor, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(asLong(wbReward, "Result") != 0L && asLong(wbReward, "Hp") == 0L,
        "empty wb reward rejected");
    Map<String, Object> kirenosReward = dispatchAndDecode(
        db, actor, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(kirenosReward, "Result") != 0L, "empty kirenos reward rejected");

    check(!tableExists(db, "wb_instances"), "read-only did not create wb_instances");
    check(!tableExists(db, "wb_reward_claims"), "rejected reward did not create wb_reward_claims");
    check(!tableExists(db, "p12_mentor_binding"), "read-only did not create p12_mentor_binding");
    check(!tableExists(db, "rank_kirenos_reward_claim"),
        "rejected kirenos did not create rank_kirenos_reward_claim");
  }

  private static void verifyWorldBossRoutesAndReward(Database db) throws Exception {
    WorldBossService.ensureSchema(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
      st.execute("INSERT INTO game_guild VALUES(10,'IronWing',7,'LeaderA'),(20,'DawnBlade',9,'LeaderB')");
      st.execute("INSERT INTO guild_member VALUES(101,10),(102,10),(104,10),(103,20),(105,20)");
    }

    long now = Instant.now().getEpochSecond();
    // 1) Active instance blocks 0x7C2B reward claim
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO wb_instances(instance_id,boss_index,boss_level,stage_id,npc_id,"
          + "max_hp,current_hp,status,window_start,window_end,finish_character_id,"
          + "finish_player_name,finish_guild_id,finish_class_type,killed_at) VALUES("
          + "1,7,70,'WB_S1','NPC_1',100000,45000,'ACTIVE'," + (now - 60) + "," + (now + 3600)
          + ",0,'',0,0,0)");
      st.execute("INSERT INTO wb_damage_log VALUES(1,103,'TopHero',20,2,30000,5,1000)");
    }
    Session char103 = makeSession(103, "TopHero");
    Map<String, Object> activeClaim = dispatchAndDecode(
        db, char103, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(asLong(activeClaim, "Result") != 0L && asLong(activeClaim, "Hp") == 45000L,
        "active wb rejects claim with accurate Hp");

    // 2) Transition instance to KILLED and insert 5 contributors + 1 zero-damage row
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE wb_instances SET current_hp=0, status='KILLED', finish_character_id=102, "
          + "finish_player_name='SlayerB', finish_guild_id=10, finish_class_type=4, killed_at="
          + now + " WHERE instance_id=1");
      st.execute("INSERT INTO wb_damage_log VALUES"
          + "(1,101,'Alpha',10,1,20000,4,1001),"
          + "(1,102,'SlayerB',10,4,15000,3,1002),"
          + "(1,104,'Delta',10,3,8000,2,1003),"
          + "(1,105,'Echo',20,5,5000,1,1004),"
          + "(1,106,'ZeroDmg',20,1,0,0,1005)");
    }

    // 0x0547 page 1 (size 2) & page 2 (size 2)
    byte[] p1Body = new PacketWriter().u32(1).u32(2).toByteArray();
    PacketReader r1 = new PacketReader(dispatchRaw(
        db, char103, RankingPersistenceService.OP_WB_INDIV_RANK, p1Body));
    check(r1.u32() == 0L, "0x0547 p1 Result=0");
    check(r1.u32() == 1L && r1.u32() == 3L && r1.u32() == 5L, "0x0547 p1 pagination");
    List<DecodedWbIndiv> indivP1 = readWbIndivArray(r1);
    check(r1.remaining() == 0 && indivP1.size() == 2, "0x0547 p1 size=2");
    check(indivP1.get(0).rank() == 1 && indivP1.get(0).charId() == 103 && indivP1.get(0).damage() == 30000,
        "0x0547 rank1=103");
    check(indivP1.get(1).rank() == 2 && indivP1.get(1).charId() == 101 && indivP1.get(1).damage() == 20000,
        "0x0547 rank2=101");

    // 0x1032 self-rank page for char 104 (rank 4, pageSize 2 -> page 2)
    Session char104 = makeSession(104, "Delta");
    byte[] myReq = new PacketWriter().u32(1).u32(2).toByteArray();
    PacketReader rMy = new PacketReader(dispatchRaw(
        db, char104, RankingPersistenceService.OP_WB_INDIV_MY, myReq));
    check(rMy.u32() == 0L && rMy.u32() == 2L && rMy.u32() == 3L && rMy.u32() == 5L,
        "0x1032 char104 located on page 2");
    List<DecodedWbIndiv> indivMy = readWbIndivArray(rMy);
    check(rMy.remaining() == 0 && indivMy.size() == 2
        && indivMy.get(1).rank() == 4 && indivMy.get(1).charId() == 104,
        "0x1032 contains char104 at rank 4");

    // 0x0806 guild rank aggregation
    PacketReader rGuild = new PacketReader(dispatchRaw(
        db, char103, RankingPersistenceService.OP_WB_GUILD_RANK, new byte[0]));
    check(rGuild.u32() == 0L && rGuild.u32() == 1L && rGuild.u32() == 1L && rGuild.u32() == 2L,
        "0x0806 guild pagination");
    List<DecodedWbGuild> guilds = readWbGuildArray(rGuild);
    check(rGuild.remaining() == 0 && guilds.size() == 2, "0x0806 2 guilds");
    check(guilds.get(0).rank() == 1 && "IronWing".equals(guilds.get(0).name())
        && guilds.get(0).damage() == 43000L && guilds.get(0).members() == 3L,
        "0x0806 guild1 IronWing=43000");
    check(guilds.get(1).rank() == 2 && "DawnBlade".equals(guilds.get(1).name())
        && guilds.get(1).damage() == 35000L && guilds.get(1).members() == 2L,
        "0x0806 guild2 DawnBlade=35000");

    // 0x8C25 contribution with Type=0 (both), Type=1 (player only), Type=2 (guild only)
    PacketReader rContrib0 = new PacketReader(dispatchRaw(
        db, char103, RankingPersistenceService.OP_WB_CONTRIB, new PacketWriter().u32(0).toByteArray()));
    check(rContrib0.u32() == 0L, "0x8C25 type=0");
    List<DecodedWbIndiv> c0Players = readWbIndivArray(rContrib0);
    List<DecodedWbGuild> c0Guilds = readWbGuildArray(rContrib0);
    check(rContrib0.remaining() == 0 && c0Players.size() == 5 && c0Guilds.size() == 2,
        "0x8C25 type=0 returns both lists");

    PacketReader rContrib1 = new PacketReader(dispatchRaw(
        db, char103, RankingPersistenceService.OP_WB_CONTRIB, new PacketWriter().u32(1).toByteArray()));
    check(rContrib1.u32() == 1L && readWbIndivArray(rContrib1).size() == 5
        && readWbGuildArray(rContrib1).isEmpty() && rContrib1.remaining() == 0,
        "0x8C25 type=1 player only");

    PacketReader rContrib2 = new PacketReader(dispatchRaw(
        db, char103, RankingPersistenceService.OP_WB_CONTRIB, new PacketWriter().u32(2).toByteArray()));
    check(rContrib2.u32() == 2L && readWbIndivArray(rContrib2).isEmpty()
        && readWbGuildArray(rContrib2).size() == 2 && rContrib2.remaining() == 0,
        "0x8C25 type=2 guild only");

    // 0xB010 GetWorldBossResult: Individual (Rank 1 / Total 5 / Contrib 30000) != Guild (Rank 2 / Total 2 / Contrib 35000)
    Map<String, Object> result = dispatchAndDecode(
        db, char103, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
    check(asLong(result, "Index") == 7L && asLong(result, "Level") == 70L
        && asLong(result, "HpPercent") == 0L, "0xB010 FinishData");
    check("SlayerB".equals(result.get("PlayerName")) && asLong(result, "ClassType") == 4L
        && Boolean.TRUE.equals(result.get("IsOvercome")) && asLong(result, "UpdateTime") > 0L,
        "0xB010 finisher Player");
    check(asLong(result, "Rank") == 1L && asLong(result, "TotalRank") == 5L
        && asLong(result, "Contribute") == 30000L, "0xB010 Individual Rank_10/11/12");
    check(asLong(result, "Rank_14") == 2L && asLong(result, "TotalRank_15") == 2L
        && asLong(result, "Contribute_16") == 35000L, "0xB010 Guild Rank_14/15/16");
    check(asLong(result, "Rank") != asLong(result, "Rank_14")
        && asLong(result, "TotalRank") != asLong(result, "TotalRank_15")
        && asLong(result, "Contribute") != asLong(result, "Contribute_16"),
        "0xB010 Individual and Guild fields do not overwrite each other");

    // 0x7C2B reward claim: non-participant & zero-damage rejected; eligible succeeds once then rejects replay
    Map<String, Object> nonPart = dispatchAndDecode(
        db, makeSession(999, "Outsider"), RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(asLong(nonPart, "Result") != 0L, "0x7C2B non-participant rejected");
    Map<String, Object> zeroDmg = dispatchAndDecode(
        db, makeSession(106, "ZeroDmg"), RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(asLong(zeroDmg, "Result") != 0L, "0x7C2B zero-damage rejected");

    Map<String, Object> claim1 = dispatchAndDecode(
        db, char103, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(asLong(claim1, "Result") == 0L && asLong(claim1, "Hp") == 0L,
        "0x7C2B first eligible claim succeeds");
    Map<String, Object> claim2 = dispatchAndDecode(
        db, char103, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(asLong(claim2, "Result") != 0L && asLong(claim2, "Hp") == 0L,
        "0x7C2B duplicate claim rejected");
    check(scalarCount(db, "SELECT COUNT(*) FROM wb_reward_claims WHERE instance_id=1 AND character_id=103") == 1L,
        "wb_reward_claims persisted single claim");
  }

  private static void verifyMentorRankRoutes(Database db) throws Exception {
    try (Connection conn = db.open()) {
      P12FriendMentorService.ensureMentorSchema(conn);
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO p12_mentor_registration(character_id,actor_name,active,updated_at) VALUES"
            + "(301,'MasterA',1,100),(302,'MasterB',1,100),(303,'MasterC',1,100),(304,'PendingOnly',1,100)");
        st.execute("INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,"
            + "milestone_points,graduation_claimed,updated_at) VALUES"
            + "(1,301,401,'ACTIVE',60,0,100),"
            + "(1,301,402,'GRADUATED',100,1,101),"
            + "(2,302,403,'ACTIVE',160,0,102),"
            + "(2,302,404,'BROKEN',999,1,103),"
            + "(3,303,405,'GRADUATED',250,1,104),"
            + "(4,304,406,'PENDING',500,0,105)");
      }
    }
    Session char301 = makeSession(301, "MasterA");
    PacketReader rTop = new PacketReader(dispatchRaw(
        db, char301, RankingPersistenceService.OP_MENTOR_TOP100, new byte[0]));
    check(rTop.u32() == 0L, "0x2671 Result=0");
    List<DecodedMentor> top = readMentorArray(rTop);
    check(rTop.remaining() == 0 && top.size() == 3, "0x2671 excludes PENDING/BROKEN -> 3 mentors");
    check(top.get(0).rank() == 1 && top.get(0).mentorId() == 303 && "MasterC".equals(top.get(0).name())
        && top.get(0).points() == 250L && top.get(0).graduated() == 1L, "0x2671 rank1=303");
    check(top.get(1).rank() == 2 && top.get(1).mentorId() == 301 && "MasterA".equals(top.get(1).name())
        && top.get(1).points() == 160L && top.get(1).graduated() == 1L && top.get(1).active() == 1L,
        "0x2671 rank2=301 tie-break by graduated");
    check(top.get(2).rank() == 3 && top.get(2).mentorId() == 302 && "MasterB".equals(top.get(2).name())
        && top.get(2).points() == 160L && top.get(2).graduated() == 0L,
        "0x2671 rank3=302 excludes BROKEN");

    PacketReader rMy = new PacketReader(dispatchRaw(
        db, char301, RankingPersistenceService.OP_MENTOR_MY, new byte[0]));
    check(rMy.u32() == 0L, "0x7FA3 Result=0");
    List<DecodedMentor> myList = readMentorArray(rMy);
    check(rMy.remaining() == 0 && myList.size() == 1
        && myList.get(0).rank() == 2 && myList.get(0).mentorId() == 301,
        "0x7FA3 self mentor rank=2");

    Map<String, Object> pendingOnly = dispatchAndDecode(
        db, makeSession(304, "PendingOnly"), RankingPersistenceService.OP_MENTOR_MY, new byte[0]);
    check(asLong(pendingOnly, "Result") == 0L && asLong(pendingOnly, "Rank") == 0L,
        "0x7FA3 pending-only mentor returns empty");
  }

  private static void verifyKirenosRewardIdempotency(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    seedKirenosRewardFixtures(db, dao);
    verifyKirenosRewardRejections(db);
    verifyKirenosRewardPayoutAndRollback(db, dao);
  }

  private static void seedKirenosRewardFixtures(Database db, P12WaveStateDao dao) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR REPLACE INTO game_character(id, gold, dia) VALUES"
          + "(201, 1000, 0), (202, 2000, 0), (205, 5000, 0)");
    }
    // 仅有 CURRENT 赛季时无归档期数，应拒绝领奖
    RankingPersistenceService.recordDps(
        dao, 201, "KnightA", 1, 70, RankingPersistenceService.STAGE_GROUP_KIRENOS,
        "IronWing", 88000L, 25000L, true);
    Session char201 = makeSession(201, "KnightA");
    Map<String, Object> noArchive = dispatchAndDecode(
        db, char201, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(noArchive, "Result") == 2L, "0x9914 rejected when only CURRENT season exists");

    // 写入 GLOBAL 归档（2026-04）以及 KIRENOS 旧归档（2026-03）与最新归档（2026-04）
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO rank_dps_record VALUES"
          + "(205,'GlobalOnly',1,70,'GLOBAL','IronWing',999000,15000,1,'2026-04',4000),"
          + "(201,'KnightA',1,70,'KIRENOS','IronWing',85000,22000,1,'2026-03',2000),"
          + "(201,'KnightA',1,70,'KIRENOS','IronWing',90000,20000,1,'2026-04',3000),"
          + "(202,'KnightB',2,70,'KIRENOS','DawnBlade',60000,30000,1,'2026-04',3000),"
          + "(203,'GhostKnight',3,70,'KIRENOS','DawnBlade',50000,32000,1,'2026-04',3000)");
    }
  }

  private static void verifyKirenosRewardRejections(Database db) throws Exception {
    Session char201 = makeSession(201, "KnightA");
    // 1) 仅有 GLOBAL 归档记录、无 KIRENOS 记录的玩家应返回 Result=3，无回执且金币不变
    Map<String, Object> globalOnly = dispatchAndDecode(
        db, makeSession(205, "GlobalOnly"), RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(globalOnly, "Result") == 3L, "0x9914 GLOBAL-only player rejected with Result=3");
    check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim") == 0L,
        "0x9914 GLOBAL-only rejection writes no claim row");
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=205") == 5000L,
        "0x9914 GLOBAL-only player gold unchanged");

    // 2) 显式 CURRENT 与旧归档赛季 2026-03 均应返回 Result=2 且不落库
    Map<String, Object> explicitCurrent = dispatchAndDecode(
        db, char201, RankingPersistenceService.OP_KIRENOS_REWARD, RoleListBuilder.wstr("CURRENT"));
    check(asLong(explicitCurrent, "Result") == 2L, "0x9914 explicit CURRENT rejected with Result=2");
    Map<String, Object> oldSeason = dispatchAndDecode(
        db, char201, RankingPersistenceService.OP_KIRENOS_REWARD, RoleListBuilder.wstr("2026-03"));
    check(asLong(oldSeason, "Result") == 2L, "0x9914 old archived season 2026-03 rejected with Result=2");
    check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim") == 0L,
        "0x9914 old season rejection writes no claim row");
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=201") == 1000L,
        "0x9914 old season rejection leaves gold unchanged");

    // 3) 未上榜玩家应返回 Result=3
    Map<String, Object> unranked = dispatchAndDecode(
        db, makeSession(299, "Unranked"), RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(unranked, "Result") == 3L, "0x9914 unranked player rejected with Result=3");
  }

  private static void verifyKirenosRewardPayoutAndRollback(Database db, P12WaveStateDao dao)
      throws Exception {
    // 1) 最新 KIRENOS 赛季第 1 名首次领奖：返回 Result=0、带 STOCK_GOLD_SYNC_KEY、精确加金币并落回执
    Session char201 = makeSession(201, "KnightA");
    Map<String, Object> directOverrides = new LinkedHashMap<>();
    RankingPersistenceService.handlePacket(
        dao, 201, char201, new Packet(RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]),
        directOverrides);
    check(Integer.valueOf(0).equals(directOverrides.get("Result")),
        "0x9914 rank1 first eligible claim succeeds with Result=0");
    check(Boolean.TRUE.equals(directOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "0x9914 first claim sets STOCK_GOLD_SYNC_KEY=true");
    long expectedGold201 = 1000L + RankingPersistenceService.KIRENOS_REWARD_GOLD_RANK_1;
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=201") == expectedGold201,
        "0x9914 rank1 gold credited accurately");
    check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim "
        + "WHERE season_key='2026-04' AND character_id=201 AND claimed_rank=1") == 1L,
        "rank_kirenos_reward_claim persisted exact claimed_rank=1 for 2026-04");

    // 2) 同角色同赛季二次重复领取返回 Result=4 且余额不再增长
    Map<String, Object> replay = dispatchAndDecode(
        db, char201, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(replay, "Result") == 4L, "0x9914 duplicate claim rejected with Result=4");
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=201") == expectedGold201,
        "0x9914 duplicate claim does not credit gold again");

    // 3) 显式传入最新赛季 2026-04 的第 2 名角色领取第 2-3 名档位金币
    Map<String, Object> rank2Claim = dispatchAndDecode(
        db, makeSession(202, "KnightB"), RankingPersistenceService.OP_KIRENOS_REWARD,
        RoleListBuilder.wstr("2026-04"));
    check(asLong(rank2Claim, "Result") == 0L, "0x9914 explicit latest season 2026-04 succeeds");
    long expectedGold202 = 2000L + RankingPersistenceService.KIRENOS_REWARD_GOLD_TOP_3;
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=202") == expectedGold202,
        "0x9914 rank2 gold credited accurately");

    // 4) 目标角色在 game_character 中不存在时返回非零错误码 5 且回滚不落库
    Map<String, Object> missingChar = dispatchAndDecode(
        db, makeSession(203, "GhostKnight"), RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(missingChar, "Result") == 5L,
        "0x9914 missing game_character row rejected with Result=5");
    check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim WHERE character_id=203")
        == 0L, "0x9914 missing character rolls back without persisting receipt");
  }

  private static void verifyWorldBossPageClampAndGuildTieBreak(Path dir) throws Exception {
    Path clampDbPath = dir.resolve("wb-clamp-tiebreak.db");
    try (Database clampDb = new Database(clampDbPath.toString())) {
      try {
        WorldBossService.ensureSchema(clampDb);
        long now = Instant.now().getEpochSecond();
        try (Connection conn = clampDb.open(); Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE IF NOT EXISTS game_guild("
              + "id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
          st.execute("CREATE TABLE IF NOT EXISTS guild_member("
              + "character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
          st.execute("INSERT INTO wb_instances(instance_id,boss_index,boss_level,stage_id,npc_id,"
              + "max_hp,current_hp,status,window_start,window_end,finish_character_id,"
              + "finish_player_name,finish_guild_id,finish_class_type,killed_at) VALUES("
              + "10,7,70,'WB_S1','NPC_1',100000,0,'KILLED'," + (now - 120) + "," + (now + 3600)
              + ",1001,'Player01',1,1," + now + ")");
          for (int i = 1; i <= 25; i++) {
            int charId = 1000 + i;
            long dmg = (26 - i) * 1000L;
            st.execute("INSERT INTO game_guild VALUES(" + i + ",'Guild" + i + "'," + (i % 10 + 1)
                + ",'Lead" + i + "')");
            st.execute("INSERT INTO guild_member VALUES(" + charId + "," + i + ")");
            st.execute("INSERT INTO wb_damage_log VALUES(10," + charId + ",'Player" + i + "',"
                + i + ",1," + dmg + ",1," + (1000 + i) + ")");
          }
        }
        Session actor = makeSession(1001, "Player1");
        byte[] page99Body = new PacketWriter().u32(99).u32(10).toByteArray();

        PacketReader indivReader = new PacketReader(dispatchRaw(
            clampDb, actor, RankingPersistenceService.OP_WB_INDIV_RANK, page99Body));
        check(indivReader.u32() == 0L, "0x0547 clamp Result=0");
        check(indivReader.u32() == 3L && indivReader.u32() == 3L && indivReader.u32() == 25L,
            "0x0547 page=99 clamped to PageIndex=3 PageCount=3 TotalCount=25");
        List<DecodedWbIndiv> indivLast = readWbIndivArray(indivReader);
        check(indivReader.remaining() == 0 && indivLast.size() == 5,
            "0x0547 clamped last page has 5 entries");
        for (int i = 0; i < 5; i++) {
          check(indivLast.get(i).rank() == 21L + i && indivLast.get(i).charId() == 1021L + i,
              "0x0547 clamped entry rank=" + (21 + i));
        }

        PacketReader guildReader = new PacketReader(dispatchRaw(
            clampDb, actor, RankingPersistenceService.OP_WB_GUILD_RANK, page99Body));
        check(guildReader.u32() == 0L, "0x0806 clamp Result=0");
        check(guildReader.u32() == 3L && guildReader.u32() == 3L && guildReader.u32() == 25L,
            "0x0806 page=99 clamped to PageIndex=3 PageCount=3 TotalCount=25");
        List<DecodedWbGuild> guildLast = readWbGuildArray(guildReader);
        check(guildReader.remaining() == 0 && guildLast.size() == 5,
            "0x0806 clamped last page has 5 entries");
        for (int i = 0; i < 5; i++) {
          check(guildLast.get(i).rank() == 21L + i && guildLast.get(i).guildId() == 21L + i,
              "0x0806 clamped entry rank=" + (21 + i));
        }

        // Guild tie-break consistency between 0x0806 and 0xB010:
        // Guild 100 (lower level=3, earlier updated_at=1000) vs Guild 200 (higher level=12, later updated_at=2000)
        try (Connection conn = clampDb.open(); Statement st = conn.createStatement()) {
          st.execute("INSERT INTO wb_instances(instance_id,boss_index,boss_level,stage_id,npc_id,"
              + "max_hp,current_hp,status,window_start,window_end,finish_character_id,"
              + "finish_player_name,finish_guild_id,finish_class_type,killed_at) VALUES("
              + "11,7,70,'WB_S1','NPC_1',100000,0,'KILLED'," + (now - 30) + "," + (now + 3600)
              + ",2001,'EarlyHero',100,1," + now + ")");
          st.execute("INSERT INTO game_guild VALUES(100,'EarlyLowLvl',3,'LeadE'),(200,'LateHighLvl',12,'LeadL')");
          st.execute("INSERT INTO guild_member VALUES(2001,100),(2002,100),(2003,200)");
          st.execute("INSERT INTO wb_damage_log VALUES"
              + "(11,2001,'EarlyHero',100,1,30000,2,1000),"
              + "(11,2002,'EarlyMate',100,2,20000,2,3000),"
              + "(11,2003,'LateHero',200,3,50000,3,2000)");
        }
        Session earlyActor = makeSession(2001, "EarlyHero");
        Session lateActor = makeSession(2003, "LateHero");

        PacketReader tieGuildReader = new PacketReader(dispatchRaw(
            clampDb, earlyActor, RankingPersistenceService.OP_WB_GUILD_RANK, new byte[0]));
        check(tieGuildReader.u32() == 0L && tieGuildReader.u32() == 1L
            && tieGuildReader.u32() == 1L && tieGuildReader.u32() == 2L,
            "0x0806 tie-break pagination");
        List<DecodedWbGuild> tieGuilds = readWbGuildArray(tieGuildReader);
        check(tieGuildReader.remaining() == 0 && tieGuilds.size() == 2,
            "0x0806 tie-break 2 guilds");
        check(tieGuilds.get(0).rank() == 1L && tieGuilds.get(0).guildId() == 100L
            && "EarlyLowLvl".equals(tieGuilds.get(0).name()) && tieGuilds.get(0).damage() == 50000L,
            "0x0806 tie-break rank1=EarlyLowLvl (MIN(updated_at)=1000)");
        check(tieGuilds.get(1).rank() == 2L && tieGuilds.get(1).guildId() == 200L
            && "LateHighLvl".equals(tieGuilds.get(1).name()) && tieGuilds.get(1).damage() == 50000L,
            "0x0806 tie-break rank2=LateHighLvl (MIN(updated_at)=2000)");

        Map<String, Object> earlyResult = dispatchAndDecode(
            clampDb, earlyActor, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
        Map<String, Object> lateResult = dispatchAndDecode(
            clampDb, lateActor, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
        check(asLong(earlyResult, "Rank_14") == 1L && asLong(lateResult, "Rank_14") == 2L,
            "0xB010 guild rank matches 0x0806 on tie (EarlyLowLvl=1, LateHighLvl=2)");
      } finally {
        P12WaveRouter.shutdownBatchEngine(clampDb);
      }
    } finally {
      Files.deleteIfExists(clampDbPath);
      Files.deleteIfExists(dir.resolve("wb-clamp-tiebreak.db-wal"));
      Files.deleteIfExists(dir.resolve("wb-clamp-tiebreak.db-shm"));
    }
  }

  private static List<DecodedWbIndiv> readWbIndivArray(PacketReader reader) {
    reader.u16();
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "indiv array tag");
    int count = (int) reader.u32();
    List<DecodedWbIndiv> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      reader.u16();
      check(reader.u16() == RankingPersistenceService.WB_INDIV_RANK_ELEM_TYPE16, "indiv elem type16");
      long rank = reader.u32();
      long charId = reader.u64();
      String name = readWstr(reader);
      long classType = reader.u32();
      long dmg = reader.u64();
      long guildId = reader.u64();
      out.add(new DecodedWbIndiv(rank, charId, name, classType, dmg, guildId));
    }
    return out;
  }

  private static List<DecodedWbGuild> readWbGuildArray(PacketReader reader) {
    reader.u16();
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "guild array tag");
    int count = (int) reader.u32();
    List<DecodedWbGuild> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      reader.u16();
      check(reader.u16() == RankingPersistenceService.WB_GUILD_RANK_ELEM_TYPE16, "guild elem type16");
      long rank = reader.u32();
      long guildId = reader.u64();
      String name = readWstr(reader);
      long level = reader.u32();
      long dmg = reader.u64();
      long members = reader.u32();
      out.add(new DecodedWbGuild(rank, guildId, name, level, dmg, members));
    }
    return out;
  }

  private static List<DecodedMentor> readMentorArray(PacketReader reader) {
    reader.u16();
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "mentor array tag");
    int count = (int) reader.u32();
    List<DecodedMentor> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      reader.u16();
      check(reader.u16() == RankingPersistenceService.MENTOR_RANK_ELEM_TYPE16, "mentor elem type16");
      long rank = reader.u32();
      long mentorId = reader.u64();
      String name = readWstr(reader);
      long points = reader.u32();
      long graduated = reader.u32();
      long active = reader.u32();
      out.add(new DecodedMentor(rank, mentorId, name, points, graduated, active));
    }
    return out;
  }

  private static String readWstr(PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, Math.max(0, raw.length - 2), StandardCharsets.UTF_16LE);
  }

  private static long asLong(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private static long scalarCount(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }
}
