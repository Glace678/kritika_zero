// 【模块职责】端到端离线回归公会竞赛榜 0x5D80 与公会 Boss 榜 0xBFF5 切换至真实生产表的完整读路径。
// 【上游入口与下游输出】经 P12WaveRouter 与 RankingPersistenceService 验证 guild_comp_entry、guild_boss_*、缺表降级与旧表回退。
// 【线程模型与不变量】独占临时 SQLite 库，测试完毕清理目录；只读查询绝不建表，验证 p12_guild_competition 零污染。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动公会双榜查询或排序后运行本回归、GuildCompetitionAndRankRegression 与 StageRankingHardeningRegression。
package org.jfzr.game;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.GuildCompetitionStore;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildRankingProdTablesRegression {
  private GuildRankingProdTablesRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-rank-prod-");
    try {
      verifyCompetitionProdTable(dir.resolve("comp_prod.db"));
      verifyBossProdTables(dir.resolve("boss_prod.db"));
      verifyMissingTablesSafety(dir.resolve("missing_tables.db"));
      verifyLegacyFallback(dir.resolve("legacy_fallback.db"));
      verifyGuildTransferFreezeOnWbAndLegacy(dir.resolve("transfer_freeze.db"));
      System.out.println("PASS: GuildRankingProdTablesRegression");
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
          try {
            Files.deleteIfExists(p);
          } catch (Exception ignored) {
            // temp cleanup
          }
        });
      }
    }
  }

  private static void verifyCompetitionProdTable(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedBaseGuildTables(db);
        try (Connection conn = db.open()) {
          GuildCompetitionStore.ensureSchema(conn);
          try (Statement st = conn.createStatement()) {
            st.execute("INSERT INTO guild_comp_entry("
                + "season_key,guild_id,applied,rating_point,war_point,updated_at) VALUES"
                + "('S_OLD',4,1,9999,9999,1000),"
                + "('S_NEW',1,1,1200,300,2000),"
                + "('S_NEW',2,1,1200,500,2001),"
                + "('S_NEW',3,1,1200,300,2002)");
          }
        }

        // Expected order for S_NEW:
        // #1 Guild 2 (rating=1200, war=500)
        // #2 Guild 1 (rating=1200, war=300, id=1)
        // #3 Guild 3 (rating=1200, war=300, id=3)
        // #4 Guild 4 (unranked in S_NEW -> rating=0, war=0)
        Packet reply = dispatchRaw(
            db, makeSession(101, "AlphaLead"), RankingPersistenceService.OP_GUILD_COMP_RANK);
        verifyCompWireReply(reply, 2L, 12L, "AlphaGuild", "AlphaLead", 1200L, 300L);

        // Guildless player sees full Infos and zeroed MyRank
        Packet loneReply = dispatchRaw(
            db, makeSession(999, "LoneWolf"), RankingPersistenceService.OP_GUILD_COMP_RANK);
        verifyCompWireReply(loneReply, 0L, 0L, "", "", 0L, 0L);

        // Direct API guildLeaderboard aligns with guild_comp_entry
        P12WaveStateDao dao = new P12WaveStateDao(db);
        var top = RankingPersistenceService.guildLeaderboard(dao, 10);
        check(top.size() == 4
            && "BetaGuild".equals(top.get(0).guildName()) && top.get(0).totalScore() == 1200L
            && "AlphaGuild".equals(top.get(1).guildName()) && top.get(1).totalScore() == 1200L
            && "GammaGuild".equals(top.get(2).guildName()) && top.get(2).totalScore() == 1200L
            && "DeltaGuild".equals(top.get(3).guildName()) && top.get(3).totalScore() == 0L,
            "guildLeaderboard reads guild_comp_entry latest season with war_point/id tie-break");

        // Verify OP_GUILD_COMP_RECORD does not write p12_guild_competition
        dispatchRaw(db, makeSession(101, "AlphaLead"), P12SocialService.OP_GUILD_COMP_RECORD);
        try (Connection conn = db.open()) {
          if (PvpMatchService.hasTable(conn, "p12_guild_competition")) {
            try (Statement st = conn.createStatement();
                var rs = st.executeQuery("SELECT COUNT(*) FROM p12_guild_competition")) {
              check(rs.next() && rs.getInt(1) == 0, "p12_guild_competition stays empty");
            }
          }
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyCompWireReply(
      Packet reply, long expectRank, long expectLevel, String expectName,
      String expectMaster, long expectRating, long expectWar) {
    PacketReader r = new PacketReader(reply.body());
    check(r.u32() == 0L, "0x5D80 Result == 0");
    r.u16();
    r.u16();
    int count = (int) r.u32();
    check(count == 4, "0x5D80 Infos count == 4");
    String[] expectNames = {"BetaGuild", "AlphaGuild", "GammaGuild", "DeltaGuild"};
    long[] expectRatings = {1200L, 1200L, 1200L, 0L};
    long[] expectWars = {500L, 300L, 300L, 0L};
    for (int i = 0; i < count; i++) {
      r.u16();
      check(r.u16() == RankingPersistenceService.GUILD_COMP_RANK_ELEM_TYPE16, "elemType16");
      long rank = r.u32();
      r.u32();
      String gName = readWstr(r);
      readWstr(r);
      long rating = r.u32();
      long war = r.u32();
      check(rank == i + 1L && expectNames[i].equals(gName)
          && rating == expectRatings[i] && war == expectWars[i],
          "0x5D80 row " + i + " matches guild_comp_entry: got " + gName + " r=" + rating + " w=" + war);
    }
    check(r.u32() == 4L, "0x5D80 RankListCount == 4");
    r.u16();
    r.u16();
    long myRank = r.u32();
    long myLevel = r.u32();
    String myName = readWstr(r);
    String myMaster = readWstr(r);
    long myRating = r.u32();
    long myWar = r.u32();
    check(myRank == expectRank && myLevel == expectLevel
        && expectName.equals(myName) && expectMaster.equals(myMaster)
        && myRating == expectRating && myWar == expectWar,
        "0x5D80 MyRank matches expected");
    check(r.remaining() == 0, "0x5D80 no trailing bytes");
  }

  private static void verifyBossProdTables(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedBaseGuildTables(db);
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE guild_boss_spawn("
              + "guild_id INTEGER PRIMARY KEY, stage_level INTEGER NOT NULL DEFAULT 1, "
              + "boss_id TEXT NOT NULL DEFAULT '', boss_max_hp INTEGER NOT NULL DEFAULT 0, "
              + "boss_remaining_hp INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'IDLE', "
              + "playing_character_id INTEGER NOT NULL DEFAULT 0, "
              + "playing_player_id TEXT NOT NULL DEFAULT '', "
              + "lock_expires_at INTEGER NOT NULL DEFAULT 0, spawned_at INTEGER NOT NULL DEFAULT 0)");
          st.execute("CREATE TABLE guild_boss_member_progress("
              + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
              + "boss_point INTEGER NOT NULL DEFAULT 0, rewarded_level INTEGER NOT NULL DEFAULT 0, "
              + "highest_cleared_stage_level INTEGER NOT NULL DEFAULT 0, "
              + "last_reward_reacquisitionable INTEGER NOT NULL DEFAULT 0, "
              + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (guild_id, character_id))");
          // Guild 1 (Alpha): 300 + 500 = 800, max_stage = 3, spawn = 3
          // Guild 2 (Beta): 800, max_stage = 3, spawn = 4 -> beats Alpha on spawn_stage!
          // Guild 3 (Gamma): 1000, max_stage = 2, spawn = 2 -> #1 overall
          // Guild 4 (Delta): no rows -> 0
          st.execute("INSERT INTO guild_boss_spawn(guild_id,stage_level) VALUES(1,3),(2,4),(3,2)");
          st.execute("INSERT INTO guild_boss_member_progress("
              + "guild_id,character_id,boss_point,highest_cleared_stage_level) VALUES"
              + "(1,101,300,3),(1,102,500,2),(2,201,800,3),(3,301,1000,2)");
        }

        Packet reply = dispatchRaw(
            db, makeSession(101, "AlphaLead"), RankingPersistenceService.OP_GUILD_BOSS_RANK);
        verifyBossWireReply(reply);

        P12WaveStateDao dao = new P12WaveStateDao(db);
        var bossTop = RankingPersistenceService.guildLeaderboard(
            dao, RankingPersistenceService.MODE_GUILD_BOSS,
            RankingPersistenceService.DEFAULT_SEASON_KEY, 10);
        check(bossTop.size() == 4
            && "GammaGuild".equals(bossTop.get(0).guildName()) && bossTop.get(0).totalScore() == 1000L
            && "BetaGuild".equals(bossTop.get(1).guildName()) && bossTop.get(1).totalScore() == 800L
            && "AlphaGuild".equals(bossTop.get(2).guildName()) && bossTop.get(2).totalScore() == 800L
            && "DeltaGuild".equals(bossTop.get(3).guildName()) && bossTop.get(3).totalScore() == 0L,
            "guildLeaderboard(GUILD_BOSS) reads guild_boss_member_progress & guild_boss_spawn");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyBossWireReply(Packet reply) {
    PacketReader r = new PacketReader(reply.body());
    check(r.u32() == 0L, "0xBFF5 Result == 0");
    r.u16();
    r.u16();
    int gCount = (int) r.u32();
    check(gCount == 4, "0xBFF5 GuildRanks count == 4");
    String[] expectNames = {"GammaGuild", "BetaGuild", "AlphaGuild", "DeltaGuild"};
    long[] expectScores = {1000L, 800L, 800L, 0L};
    for (int i = 0; i < gCount; i++) {
      r.u16();
      check(r.u16() == RankingPersistenceService.GUILD_BOSS_GUILD_RANK_ELEM_TYPE16, "guild elemType");
      long rank = r.u32();
      r.u32();
      String gName = readWstr(r);
      readWstr(r);
      long score = r.u64();
      r.u32();
      check(rank == i + 1L && expectNames[i].equals(gName) && score == expectScores[i],
          "0xBFF5 guild row " + i + " matches prod boss tables");
    }
    r.u16();
    r.u16();
    int mCount = (int) r.u32();
    // AlphaGuild has 3 members: 102 (500, stage 2), 101 (300, stage 3), 103 (0, stage 0)
    check(mCount == 3, "0xBFF5 MemberRanks count == 3 for AlphaGuild");
    long[] expectCids = {102L, 101L, 103L};
    String[] expectMNames = {"AlphaMate", "AlphaLead", "AlphaNewbie"};
    long[] expectMScores = {500L, 300L, 0L};
    long[] expectStages = {2L, 3L, 0L};
    for (int i = 0; i < mCount; i++) {
      r.u16();
      check(r.u16() == RankingPersistenceService.GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16, "member elemType");
      long rank = r.u32();
      long cid = r.u64();
      String name = readWstr(r);
      long score = r.u64();
      long stage = r.u32();
      check(rank == i + 1L && cid == expectCids[i] && expectMNames[i].equals(name)
          && score == expectMScores[i] && stage == expectStages[i],
          "0xBFF5 member row " + i + " matches guild_boss_member_progress");
    }
    check(r.remaining() == 0, "0xBFF5 no trailing bytes");
  }

  private static void verifyMissingTablesSafety(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedBaseGuildTables(db);
        Packet compReply = dispatchRaw(
            db, makeSession(101, "AlphaLead"), RankingPersistenceService.OP_GUILD_COMP_RANK);
        PacketReader cr = new PacketReader(compReply.body());
        check(cr.u32() == 0L, "missing-tables 0x5D80 Result == 0");

        Packet bossReply = dispatchRaw(
            db, makeSession(101, "AlphaLead"), RankingPersistenceService.OP_GUILD_BOSS_RANK);
        PacketReader br = new PacketReader(bossReply.body());
        check(br.u32() == 0L, "missing-tables 0xBFF5 Result == 0");

        try (Connection conn = db.open()) {
          check(!PvpMatchService.hasTable(conn, "guild_comp_entry"), "must not create guild_comp_entry");
          check(!PvpMatchService.hasTable(conn, "guild_boss_spawn"), "must not create guild_boss_spawn");
          check(!PvpMatchService.hasTable(conn, "guild_boss_member_progress"),
              "must not create guild_boss_member_progress");
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyLegacyFallback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedBaseGuildTables(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        dao.upsertGuildCompetition(101, RankingPersistenceService.MODE_GUILD_COMPETITION, 777, 2);
        dao.upsertGuildCompetition(101, RankingPersistenceService.MODE_GUILD_WAR_POINT, 88, 1);
        dao.upsertGuildCompetition(201, RankingPersistenceService.MODE_GUILD_BOSS, 2500, 4);

        var compTop = RankingPersistenceService.guildLeaderboard(dao, 5);
        check("AlphaGuild".equals(compTop.get(0).guildName()) && compTop.get(0).totalScore() == 777L,
            "legacy fallback 0x5D80 reads p12_guild_competition when guild_comp_entry absent");

        var bossTop = RankingPersistenceService.guildLeaderboard(
            dao, RankingPersistenceService.MODE_GUILD_BOSS,
            RankingPersistenceService.DEFAULT_SEASON_KEY, 5);
        check("BetaGuild".equals(bossTop.get(0).guildName()) && bossTop.get(0).totalScore() == 2500L,
            "legacy fallback 0xBFF5 reads p12_guild_competition when guild_boss_member_progress absent");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyGuildTransferFreezeOnWbAndLegacy(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedBaseGuildTables(db);
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          // 1. World Boss damage log: char 101 dealt 500_000 in Guild 1, then moved to Guild 2;
          //    char 201 is a legacy row (guild_id=0) in Guild 2 with 120_000 damage.
          st.execute("CREATE TABLE wb_instances("
              + "instance_id INTEGER PRIMARY KEY, boss_index INTEGER NOT NULL, "
              + "boss_level INTEGER NOT NULL, max_hp INTEGER NOT NULL, current_hp INTEGER NOT NULL, "
              + "status TEXT NOT NULL, window_start INTEGER NOT NULL, window_end INTEGER NOT NULL, "
              + "finish_player_name TEXT NOT NULL DEFAULT '', finish_class_type INTEGER NOT NULL DEFAULT 0, "
              + "killed_at INTEGER NOT NULL DEFAULT 0)");
          long nowSec = System.currentTimeMillis() / 1000L;
          st.execute("INSERT INTO wb_instances VALUES(1,1,70,1000000,380000,'ACTIVE',"
              + (nowSec - 60) + "," + (nowSec + 3600) + ",'',0,0)");
          st.execute("CREATE TABLE wb_damage_log("
              + "instance_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
              + "player_name TEXT NOT NULL, guild_id INTEGER NOT NULL DEFAULT 0, "
              + "class_type INTEGER NOT NULL DEFAULT 1, total_damage INTEGER NOT NULL, "
              + "updated_at INTEGER NOT NULL)");
          st.execute("INSERT INTO wb_damage_log VALUES"
              + "(1, 101, 'AlphaLead', 1, 1, 500000, 1000),"
              + "(1, 201, 'BetaLead', 0, 1, 120000, 1001)");
          // Transfer char 101 from Guild 1 to Guild 2
          st.execute("UPDATE guild_member SET guild_id=2 WHERE character_id=101");

          // 2. Legacy p12_guild_competition with guild_id column: char 101 scored 900 in Guild 1 before transfer
          st.execute("CREATE TABLE p12_guild_competition("
              + "character_id INTEGER NOT NULL, guild_id INTEGER NOT NULL DEFAULT 0, "
              + "mode TEXT NOT NULL, score INTEGER NOT NULL, stage_cleared INTEGER NOT NULL DEFAULT 0, "
              + "season_key TEXT NOT NULL DEFAULT 'CURRENT', updated_at INTEGER NOT NULL DEFAULT 0)");
          st.execute("INSERT INTO p12_guild_competition VALUES"
              + "(101, 1, 'COMPETITION', 900, 2, 'CURRENT', 1000),"
              + "(201, 0, 'COMPETITION', 200, 1, 'CURRENT', 1001)");
        }
        P12WaveStateDao dao = new P12WaveStateDao(db);

        // Verify World Boss guild ranking via OP_WB_GUILD_RANK (0x0806)
        java.util.Map<String, Object> wbOv = new java.util.LinkedHashMap<>();
        RankingPersistenceService.handlePacket(
            dao, 101, makeSession(101, "AlphaLead"),
            new Packet(RankingPersistenceService.OP_WB_GUILD_RANK, new byte[0]), wbOv);
        check(Long.valueOf(2L).equals(wbOv.get("TotalCount")),
            "WB guild rank must keep both Guild 1 (historical) and Guild 2 (legacy fallback)");
        var ranks = (org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload) wbOv.get("Ranks");
        check(ranks != null && ranks.arrayItems().size() == 2, "WB guild rank has 2 entries");
        PacketReader r0 = new PacketReader(ranks.arrayItems().get(0));
        check(r0.u32() == 1L && r0.u64() == 1L && "AlphaGuild".equals(readWstr(r0)),
            "Rank 1 must remain AlphaGuild (id=1) after char 101 transferred to BetaGuild");
        r0.u32(); // level
        check(r0.u64() == 500000L, "AlphaGuild WB damage must stay 500000 after transfer");
        PacketReader r1 = new PacketReader(ranks.arrayItems().get(1));
        check(r1.u32() == 2L && r1.u64() == 2L && "BetaGuild".equals(readWstr(r1)),
            "Rank 2 must be BetaGuild (id=2) with legacy fallback row only");
        r1.u32(); // level
        check(r1.u64() == 120000L, "BetaGuild WB damage must be 120000 (never absorbing char 101)");

        // Verify legacy p12_guild_competition keeps historical guild_id=1 for char 101
        var legacyTop = RankingPersistenceService.guildLeaderboard(dao, 5);
        check("AlphaGuild".equals(legacyTop.get(0).guildName()) && legacyTop.get(0).totalScore() == 900L,
            "Legacy p12_guild_competition must keep 900 on AlphaGuild after transfer");
        check("BetaGuild".equals(legacyTop.get(1).guildName()) && legacyTop.get(1).totalScore() == 200L,
            "Legacy p12_guild_competition must only attribute 200 legacy fallback to BetaGuild");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void seedBaseGuildTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT)");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, "
          + "novice INTEGER NOT NULL DEFAULT 0, notice_writer TEXT)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER, grade TEXT NOT NULL DEFAULT 'NORMAL')");
      st.execute("INSERT INTO game_character VALUES"
          + "(101,'AlphaLead'),(102,'AlphaMate'),(103,'AlphaNewbie'),"
          + "(201,'BetaLead'),(301,'GammaLead'),(401,'DeltaLead'),(999,'LoneWolf')");
      st.execute("INSERT INTO game_guild(id,guild_id,level,novice,notice_writer) VALUES"
          + "(1,'AlphaGuild',12,0,'AlphaLead'),(2,'BetaGuild',10,0,'BetaLead'),"
          + "(3,'GammaGuild',8,0,'GammaLead'),(4,'DeltaGuild',5,0,'DeltaLead')");
      st.execute("INSERT INTO guild_member VALUES"
          + "(101,1,'MASTER'),(102,1,'NORMAL'),(103,1,'NORMAL'),"
          + "(201,2,'MASTER'),(301,3,'MASTER'),(401,4,'MASTER')");
    }
  }

  private static Session makeSession(int charId, String name) {
    Session s = new Session("reg-" + charId, null, Stage.GAME);
    s.account("acc_" + charId);
    s.selectCharacter(new org.jfzr.data.dao.CharacterDao.Character(
        charId, 1L, 0, name, 1, 70, 0L, 0L, 0L, new int[0], new int[0]));
    return s;
  }

  private static Packet dispatchRaw(Database db, Session session, int opcode) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, new byte[0]), replies::add),
        "dispatch handled for 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    check(replies.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    return replies.get(0);
  }

  private static String readWstr(PacketReader r) {
    int units = r.u16();
    byte[] raw = r.bytes(units * 2);
    return new String(raw, 0, Math.max(0, raw.length - 2), StandardCharsets.UTF_16LE);
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
