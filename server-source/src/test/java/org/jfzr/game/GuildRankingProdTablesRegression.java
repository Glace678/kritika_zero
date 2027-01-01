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
      verifyGuildMasterNameAndFallback(dir.resolve("master_name.db"));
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

  private static void verifyGuildMasterNameAndFallback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedBaseGuildTables(db);
        try (Connection conn = db.open()) {
          GuildCompetitionStore.ensureSchema(conn);
          try (Statement st = conn.createStatement()) {
            // 非会长成员修改公告后，game_guild.notice_writer 变为 AlphaMate，真实会长仍是 AlphaLead
            st.execute("UPDATE game_guild SET notice_writer='AlphaMate' WHERE id=1");
            // DeltaGuild 移除 MASTER 行，验证回退到 notice_writer
            st.execute("DELETE FROM guild_member WHERE guild_id=4");
            // 新增无 MASTER 且 notice_writer=NULL 的公会，验证优雅回退空串
            st.execute("INSERT INTO game_guild(id,guild_id,level,novice,notice_writer) "
                + "VALUES(5,'EmptyWriterGuild',3,0,NULL)");
            st.execute("INSERT INTO guild_comp_entry("
                + "season_key,guild_id,applied,rating_point,war_point,updated_at) VALUES"
                + "('S_MASTER',1,1,1500,400,3000),"
                + "('S_MASTER',4,1,900,100,3001),"
                + "('S_MASTER',5,1,100,10,3002)");
          }
        }
        Packet reply = dispatchRaw(
            db, makeSession(101, "AlphaLead"), RankingPersistenceService.OP_GUILD_COMP_RANK);
        PacketReader r = new PacketReader(reply.body());
        check(r.u32() == 0L, "0x5D80 master-check Result == 0");
        r.u16();
        r.u16();
        int count = (int) r.u32();
        check(count == 5, "0x5D80 master-check Infos count == 5");
        String alphaMaster = null;
        String deltaMaster = null;
        String emptyMaster = null;
        for (int i = 0; i < count; i++) {
          r.u16();
          r.u16();
          r.u32();
          r.u32();
          String gName = readWstr(r);
          String mName = readWstr(r);
          r.u32();
          r.u32();
          if ("AlphaGuild".equals(gName)) {
            alphaMaster = mName;
          } else if ("DeltaGuild".equals(gName)) {
            deltaMaster = mName;
          } else if ("EmptyWriterGuild".equals(gName)) {
            emptyMaster = mName;
          }
        }
        check("AlphaLead".equals(alphaMaster),
            "0x5D80 AlphaGuild master must stay AlphaLead after non-master notice edit, got=" + alphaMaster);
        check("DeltaLead".equals(deltaMaster),
            "0x5D80 DeltaGuild without MASTER member must fall back to notice_writer, got=" + deltaMaster);
        check("".equals(emptyMaster),
            "0x5D80 EmptyWriterGuild must fall back to empty string, got=" + emptyMaster);
        r.u32(); // RankListCount
        r.u16();
        r.u16();
        check(r.u32() == 1L, "0x5D80 MyRank rank == 1");
        r.u32(); // GuildLevel
        check("AlphaGuild".equals(readWstr(r)), "0x5D80 MyRank GuildName == AlphaGuild");
        String myMaster = readWstr(r);
        check("AlphaLead".equals(myMaster),
            "0x5D80 MyRank GuildMasterName must be AlphaLead, got=" + myMaster);
        r.u32();
        r.u32();
        check(r.remaining() == 0, "0x5D80 master-check no trailing bytes");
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
