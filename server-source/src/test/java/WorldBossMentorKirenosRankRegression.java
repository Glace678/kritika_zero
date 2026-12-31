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
    String prevResRoot = System.getProperty("jfzr.resource.root");
    String prevLegacyRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resDir = dir.resolve("res");
      writeWorldBossCatalogXml(resDir);
      System.setProperty("jfzr.resource.root", resDir.toString());
      System.setProperty("jfzr.resourceRoot", resDir.toString());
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
      }
    } finally {
      restoreProperty("jfzr.resource.root", prevResRoot);
      restoreProperty("jfzr.resourceRoot", prevLegacyRoot);
      deleteTree(dir);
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
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 70, "
          + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map("
          + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
          + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
          + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, "
          + "slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER, item_id TEXT, "
          + "item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, "
          + "equipped INTEGER, tab INTEGER, option_choice TEXT)");
      st.execute("INSERT OR REPLACE INTO inventory_tab_map VALUES('CONSUME', 2, 'ROLE')");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(9010, 'WB_REWARD_ITEM', 'CONSUME', 99, 999, 'RARE', 0.0)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 8, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT OR REPLACE INTO game_character(id, level, gold, delete_at) VALUES"
          + "(103, 70, 0, NULL)");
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
    check(asLong(activeClaim, "Result") != 0L && asLong(activeClaim, "Hp") == 4500L,
        "active wb rejects claim with accurate basis-point Hp=4500");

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
        && guilds.get(0).level() == 7L
        && guilds.get(0).damage() == 43000L && guilds.get(0).members() == 3L,
        "0x0806 guild1 IronWing=43000 lvl=7");
    check(guilds.get(1).rank() == 2 && "DawnBlade".equals(guilds.get(1).name())
        && guilds.get(1).level() == 9L
        && guilds.get(1).damage() == 35000L && guilds.get(1).members() == 2L,
        "0x0806 guild2 DawnBlade=35000 lvl=9");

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
    check(asLong(noArchive, "Result") == 2L, "0x9914 rejected (2) when only CURRENT season exists");

    seedKirenosRewardFixtures(db);
  }

  private static void verifyKirenosRewardRejections(Database db) throws Exception {
    Session char201 = makeSession(201, "KnightA");
    // 显式 CURRENT 应返回 Result=2 且不落库
    Map<String, Object> explicitCurrent = dispatchAndDecode(
        db, char201, RankingPersistenceService.OP_KIRENOS_REWARD, RoleListBuilder.wstr("CURRENT"));
    check(asLong(explicitCurrent, "Result") == 2L, "0x9914 explicit CURRENT rejected");

    // GLOBAL-only character (201) rejected with Result=3 even though it has higher GLOBAL DPS
    // and even though a newer archived season S2026_W2 has GLOBAL-only records
    Map<String, Object> globalOnly2 = dispatchAndDecode(
        db, char201, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(globalOnly2, "Result") == 3L, "0x9914 GLOBAL-only player rejected with Result=3");
    check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim WHERE character_id=201") == 0L,
        "GLOBAL-only player has no claim receipt");
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=201") == 1000L,
        "GLOBAL-only player gold unchanged");

    // Unranked player rejected with Result=3
    Map<String, Object> unranked = dispatchAndDecode(
        db, makeSession(299, "Unranked"), RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(unranked, "Result") == 3L, "0x9914 unranked player rejected with Result=3");

    // Eligible KIRENOS rank-1 player (202): skips S2026_W2 (GLOBAL-only), claims S2026_W1
    // Default tier 1-10 grants 500,000 gold; replay returns Result=4 without double-grant
    Session char202 = makeSession(202, "KnightB");
    Map<String, Object> claim1 = dispatchAndDecode(
        db, char202, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(claim1, "Result") == 0L, "0x9914 KIRENOS rank-1 first claim succeeds");
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=202") == 501_000L,
        "0x9914 KIRENOS rank-1 credited exact default tier gold (+500000)");
    check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim "
        + "WHERE season_key='S2026_W1' AND character_id=202 AND claimed_rank=1") == 1L,
        "rank_kirenos_reward_claim persisted exact KIRENOS claimed_rank=1");

    Map<String, Object> claim2 = dispatchAndDecode(
        db, char202, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(claim2, "Result") == 4L, "0x9914 duplicate claim rejected with Result=4");
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=202") == 501_000L,
        "0x9914 duplicate claim did not double-credit gold");

    verifyKirenosCustomTierAndRollbacks(db);
  }

  private static void seedKirenosRewardFixtures(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 70, "
          + "gold INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting("
          + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map("
          + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
          + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
          + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, "
          + "slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER, item_id TEXT, "
          + "item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, "
          + "equipped INTEGER, tab INTEGER, option_choice TEXT)");
      st.execute("INSERT OR REPLACE INTO inventory_tab_map VALUES('CONSUME', 2, 'ROLE')");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(9001, 'KIRENOS_MEDAL', 'CONSUME', 10, 999, 'RARE', 0.0)");
      st.execute("DELETE FROM InventoryExtendLevelInfo");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 2, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT OR REPLACE INTO game_character(id,level,gold,delete_at) VALUES"
          + "(201,70,1000,NULL),"
          + "(202,70,1000,NULL),"
          + "(203,70,2000,NULL),"
          + "(204,70,2147483637,NULL),"
          + "(205,70,5000,NULL)");
      // S2026_W1 has GLOBAL (201, highest DPS) + KIRENOS (202=rank1, 203=rank2, 204=rank3, 205=rank4)
      // S2026_W2 is newer (updated_at=3000) but has ONLY GLOBAL rows -> must be skipped by KIRENOS
      st.execute("INSERT INTO rank_dps_record VALUES"
          + "(201,'KnightA',1,70,'GLOBAL','IronWing',999000,15000,1,'S2026_W1',2000),"
          + "(201,'KnightA',1,70,'GLOBAL','IronWing',999000,15000,1,'S2026_W2',3000),"
          + "(202,'KnightB',2,70,'KIRENOS','DawnBlade',60000,30000,1,'S2026_W1',2000),"
          + "(203,'KnightC',2,70,'KIRENOS','DawnBlade',50000,31000,1,'S2026_W1',2000),"
          + "(204,'KnightD',2,70,'KIRENOS','DawnBlade',40000,32000,1,'S2026_W1',2000),"
          + "(205,'KnightE',2,70,'KIRENOS','DawnBlade',30000,33000,1,'S2026_W1',2000)");
    }
  }

  private static void verifyKirenosCustomTierAndRollbacks(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT OR REPLACE INTO gameplay_setting VALUES("
          + "'kirenos_rank_reward_tiers',"
          + "'1-2=gold:120000,item:KIRENOS_MEDAL:3;3-10=gold:80000,item:KIRENOS_MEDAL:2',"
          + "'test')");
    }

    // 1) Custom gameplay_setting tier grants both gold and items atomically for char 203 (rank 2)
    Session char203 = makeSession(203, "KnightC");
    Map<String, Object> customClaim = dispatchAndDecode(
        db, char203, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(customClaim, "Result") == 0L, "0x9914 custom tier claim succeeds for char 203");
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=203") == 122_000L,
        "0x9914 custom tier credited gold (+120000)");
    check(scalarCount(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
        + "WHERE character_id=203 AND item_id='KIRENOS_MEDAL'") == 3L,
        "0x9914 custom tier granted 3x KIRENOS_MEDAL");
    check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim "
        + "WHERE season_key='S2026_W1' AND character_id=203 AND claimed_rank=2") == 1L,
        "0x9914 custom tier persisted claimed_rank=2");

    // 2) Gold overflow rollback for char 204 (gold=2147483637, +80000 exceeds int32 max)
    Session char204 = makeSession(204, "KnightD");
    Map<String, Object> goldOverflow = dispatchAndDecode(
        db, char204, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(goldOverflow, "Result") == 6L, "0x9914 gold overflow fails with Result=6");
    check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim WHERE character_id=204") == 0L,
        "gold overflow rolled back rank_kirenos_reward_claim");
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=204") == 2_147_483_637L,
        "gold overflow left wallet unchanged");

    // Lower gold and retry -> succeeds cleanly
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET gold=1000 WHERE id=204");
    }
    Map<String, Object> goldRetry = dispatchAndDecode(
        db, char204, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(goldRetry, "Result") == 0L, "0x9914 retry after clearing gold overflow succeeds");
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=204") == 81_000L,
        "retry credited gold (+80000)");
    check(scalarCount(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
        + "WHERE character_id=204 AND item_id='KIRENOS_MEDAL'") == 2L,
        "retry granted 2x KIRENOS_MEDAL");

    // 3) RewardInventory.Full rollback for char 205 (2-slot bag completely occupied by other items)
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory("
          + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,"
          + "item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
          + "(205,0,0,1001,0,'BLOCKER_A',9901,'COMMON',0.0,1,0,2),"
          + "(205,1,1,1002,0,'BLOCKER_B',9902,'COMMON',0.0,1,0,2)");
    }
    Session char205 = makeSession(205, "KnightE");
    Map<String, Object> bagFull = dispatchAndDecode(
        db, char205, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(bagFull, "Result") == 5L, "0x9914 full inventory fails with Result=5");
    check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim WHERE character_id=205") == 0L,
        "full inventory rolled back rank_kirenos_reward_claim");
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=205") == 5000L,
        "full inventory rolled back gold update");

    // Free 1 slot and retry -> succeeds cleanly
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_inventory WHERE character_id=205 AND slot_index=1");
    }
    Map<String, Object> bagRetry = dispatchAndDecode(
        db, char205, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    check(asLong(bagRetry, "Result") == 0L, "0x9914 retry after freeing bag slot succeeds");
    check(scalarCount(db, "SELECT gold FROM game_character WHERE id=205") == 85_000L,
        "bag retry credited gold (+80000)");
    check(scalarCount(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
        + "WHERE character_id=205 AND item_id='KIRENOS_MEDAL'") == 2L,
        "bag retry granted 2x KIRENOS_MEDAL");
    check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim "
        + "WHERE season_key='S2026_W1' AND character_id=205 AND claimed_rank=4") == 1L,
        "bag retry persisted claimed_rank=4");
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

        // Guild tie-break consistency between 0x0806 and 0xB010 under authoritative MAX(updated_at) ASC:
        // Guild 100 (MAX(updated_at)=3000) vs Guild 200 (MAX(updated_at)=2000) -> Guild 200 wins!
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
        check(tieGuilds.get(0).rank() == 1L && tieGuilds.get(0).guildId() == 200L
            && "LateHighLvl".equals(tieGuilds.get(0).name()) && tieGuilds.get(0).level() == 12L
            && tieGuilds.get(0).damage() == 50000L,
            "0x0806 tie-break rank1=LateHighLvl (MAX(updated_at)=2000)");
        check(tieGuilds.get(1).rank() == 2L && tieGuilds.get(1).guildId() == 100L
            && "EarlyLowLvl".equals(tieGuilds.get(1).name()) && tieGuilds.get(1).level() == 3L
            && tieGuilds.get(1).damage() == 50000L,
            "0x0806 tie-break rank2=EarlyLowLvl (MAX(updated_at)=3000)");

        Map<String, Object> earlyResult = dispatchAndDecode(
            clampDb, earlyActor, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
        Map<String, Object> lateResult = dispatchAndDecode(
            clampDb, lateActor, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
        check(asLong(lateResult, "Rank_14") == 1L && asLong(earlyResult, "Rank_14") == 2L,
            "0xB010 guild rank matches 0x0806 on tie (LateHighLvl=1, EarlyLowLvl=2)");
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

  private static void writeWorldBossCatalogXml(Path resDir) throws Exception {
    Path xmlPath = resDir.resolve("Common/Database/WorldBossInfo_CN.xml");
    Files.createDirectories(xmlPath.getParent());
    StringBuilder bossList = new StringBuilder();
    for (int i = 0; i <= 7; i++) {
      bossList.append("<item><key value='").append(i).append("'/><value>")
          .append("<Name value='s'/><Cautions value='s'/><StageId value='WB_S").append(i)
          .append("'/><NpcId value='NPC_").append(i).append("'/>")
          .append("<BackImagePath value=''/><BossImagePath value=''/></value></item>");
    }
    StringBuilder hpPerLevel = new StringBuilder();
    for (int lvl = 1; lvl <= 70; lvl++) {
      hpPerLevel.append("<item><key value='").append(lvl).append("'/><value value='100000'/></item>");
    }
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList>%s</BossList>
          <HpPerLevel>%s</HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,70)'/><FinishRewardId value='R_Main'/>
            <DamageRewards><item><key value='0'/><value value='R_Main'/></item></DamageRewards>
            <GuildRankRewards>
              <item><key value='1'/><value value='R_Main'/></item>
              <item><key value='2'/><value value='R_Main'/></item>
            </GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='R_Main'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='R_Main'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='R_Main'/><value><key value='WB_REWARD_ITEM'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """.formatted(bossList, hpPerLevel);
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
