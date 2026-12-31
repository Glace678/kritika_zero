// 【模块职责】构造 5200+ 模拟榜单行验证 L004 统一分页钳制器与 5 条榜单路由的防 DoS 边界、SQL LIMIT/OFFSET 下推与正常翻页。
// 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 L004PageGuard、L004RankRouter 及 3 个只读查询器，输出全项断言结果。
// 【线程模型与不变量】单线程隔离临时库，结束后自动清理临时目录；不修改生产存档或共享源码。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 执行，全部 5 条路由与极端值用例 PASS 方可交付。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004GuildRankQuery;
import org.jfzr.expansion.l004.L004GuildRankQuery.GuildBossPageResult;
import org.jfzr.expansion.l004.L004GuildRankQuery.GuildCompetitionPageResult;
import org.jfzr.expansion.l004.L004MentorRankQuery;
import org.jfzr.expansion.l004.L004MentorRankQuery.MentorRankPageResult;
import org.jfzr.expansion.l004.L004PageGuard;
import org.jfzr.expansion.l004.L004PageGuard.L004PageRequest;
import org.jfzr.expansion.l004.L004PageGuard.PageWindow;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildCompetitionRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.L004DecodeResult;
import org.jfzr.expansion.l004.L004ProtocolModels.MentorRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossContributionRes;
import org.jfzr.expansion.l004.L004RankRouter;
import org.jfzr.expansion.l004.L004RankRouter.L004DispatchOutcome;
import org.jfzr.expansion.l004.L004WireCodec;
import org.jfzr.expansion.l004.L004WorldBossRankQuery;
import org.jfzr.expansion.l004.L004WorldBossRankQuery.WbContributionPageResult;
import org.jfzr.expansion.l004.L004WorldBossRankQuery.WbGuildPageResult;
import org.jfzr.expansion.l004.L004WorldBossRankQuery.WbIndivPageResult;
import org.jfzr.feature.P12FriendMentorService.MentorRankEntry;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.pvp.RankingPersistenceService.GuildRankEntry;
import org.jfzr.session.Session;

public final class L004PaginationDosDefenseTest {
  private static final int TOTAL_ROWS = 5_200;
  private static final int SELF_CHAR_ID = 4_000;
  private static final int[] EXTREME_PAGES = {-1, 0, Integer.MIN_VALUE, Integer.MAX_VALUE};
  private static final int[] EXTREME_COUNTS = {-5, 0, 1_000_000};

  private L004PaginationDosDefenseTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L004PaginationDosDefenseTest failed: " + message);
    }
  }

  public static void main(String[] args) throws Exception {
    testPageGuardBoundaries();
    Path tempRoot = Files.createTempDirectory("l004-pagination-dos-");
    try {
      Path emptyDbPath = tempRoot.resolve("empty.sqlite");
      try (Database emptyDb = new Database(emptyDbPath.toString())) {
        testEmptyDatabaseFallback(emptyDb);
      }

      Path seededDbPath = tempRoot.resolve("seeded.sqlite");
      try (Database seededDb = new Database(seededDbPath.toString())) {
        seedFiveThousandRows(seededDb);
        P12WaveStateDao dao = new P12WaveStateDao(seededDb);

        testExtremeInputsAcrossAllFiveRoutes(seededDb, dao);
        testNormalMultiPageConsistency(dao);
        testGuildCompetitionScopedWarPoints(dao);
        testMentorFullPaginationAndSelfRank(seededDb, dao);
      }
      System.out.println("L004_PAGINATION_DOS_DEFENSE_TEST OK");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void testPageGuardBoundaries() {
    long[] totals = {0L, 1L, TOTAL_ROWS, 50_000L, Long.MAX_VALUE};
    for (long total : totals) {
      for (int page : EXTREME_PAGES) {
        for (int size : EXTREME_COUNTS) {
          PageWindow w = L004PageGuard.clampWindow(page, size, total);
          check(w.pageSize() >= 1 && w.pageSize() <= L004PageGuard.MAX_PAGE_SIZE,
              "pageSize out of range: " + w);
          check(w.pageIndex() >= 1 && w.pageIndex() <= L004PageGuard.MAX_ALLOWED_PAGE,
              "pageIndex out of range: " + w);
          check(w.offset() >= 0L && w.offset() == (long) (w.pageIndex() - 1) * w.pageSize(),
              "offset invalid: " + w);
          check(w.rankStart() >= 1 && (long) w.rankStart() == w.offset() + 1L,
              "rankStart overflow or mismatch: " + w);
        }
      }
    }
    PageWindow maxCap = L004PageGuard.clampWindow(Integer.MAX_VALUE, 1_000_000, 50_000L);
    check(maxCap.pageIndex() == L004PageGuard.MAX_ALLOWED_PAGE, "must cap at MAX_ALLOWED_PAGE");
    check(maxCap.pageSize() == L004PageGuard.MAX_PAGE_SIZE, "must cap at MAX_PAGE_SIZE");
    check(maxCap.offset() == 9_950L && maxCap.rankStart() == 9_951, "max window math mismatch");
  }

  private static void testEmptyDatabaseFallback(Database emptyDb) {
    Session session = makeSession(SELF_CHAR_ID);
    int[] pagedOps = {
      L004RankRouter.OP_GUILD_BOSS_RANK,
      L004RankRouter.OP_GUILD_COMP_RANK,
      L004RankRouter.OP_MENTOR_RANK
    };
    byte[] body = pageBody(Integer.MAX_VALUE, 1_000_000);
    for (int op : pagedOps) {
      List<Packet> sink = new ArrayList<>();
      L004DispatchOutcome out = L004RankRouter.dispatchDetailed(
          emptyDb, session, new Packet(op, body), sink::add);
      check(out.handled() && sink.size() == 1, "router must handle opcode 0x" + Integer.toHexString(op));
    }
    List<Packet> wbResSink = new ArrayList<>();
    check(L004RankRouter.dispatchDetailed(
        emptyDb, session, new Packet(L004RankRouter.OP_WB_RESULT, new byte[0]), wbResSink::add).handled()
        && wbResSink.size() == 1, "router must handle 0x1018 on empty DB");
    List<Packet> wbContribSink = new ArrayList<>();
    check(L004RankRouter.dispatchDetailed(
        emptyDb, session, new Packet(L004RankRouter.OP_WB_CONTRIB, new PacketWriter().u32(0).toByteArray()),
        wbContribSink::add).handled() && wbContribSink.size() == 1, "router must handle 0x385F on empty DB");
  }

  private static void testExtremeInputsAcrossAllFiveRoutes(Database db, P12WaveStateDao dao) {
    Instant now = Instant.now();
    Session session = makeSession(SELF_CHAR_ID);
    for (int page : EXTREME_PAGES) {
      for (int count : EXTREME_COUNTS) {
        L004PageRequest req = L004PageRequest.of(page, count);
        verifyWbIndivExtreme(dao, req, now);
        verifyWbContribExtreme(dao, req, now);
        verifyGuildBossExtreme(dao, req);
        verifyGuildCompExtreme(dao, req);
        verifyMentorExtreme(dao, req);
        verifyRouterPacketsExtreme(db, session, page, count);
      }
    }
  }

  private static void verifyWbIndivExtreme(
      P12WaveStateDao dao, L004PageRequest req, Instant now) {
    WbIndivPageResult res = L004WorldBossRankQuery.queryIndividualPage(dao, SELF_CHAR_ID, false, req, now);
    check(res.totalCount() == TOTAL_ROWS, "wb indiv totalCount mismatch");
    check(!res.entries().isEmpty() && res.entries().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "wb indiv row count out of bounds: " + res.entries().size());
    int expectedRank = res.window().rankStart();
    for (L004WorldBossRankQuery.WbIndivRankRow row : res.entries()) {
      check(row.rank() == expectedRank++ && row.rank() > 0, "wb indiv rank overflow/mismatch");
    }
  }

  private static void verifyWbContribExtreme(
      P12WaveStateDao dao, L004PageRequest req, Instant now) {
    WbContributionPageResult res = L004WorldBossRankQuery.queryContribution(dao, 0, req, now);
    check(res.playerPage().entries().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "wb contrib player rows exceed MAX_PAGE_SIZE");
    check(res.guildPage().entries().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "wb contrib guild rows exceed MAX_PAGE_SIZE");
    check(!res.playerPage().entries().isEmpty() && !res.guildPage().entries().isEmpty(),
        "wb contrib must return non-empty bounded slices");
    int expectedRank = res.guildPage().window().rankStart();
    for (L004WorldBossRankQuery.WbGuildRankRow row : res.guildPage().entries()) {
      check(row.rank() == expectedRank++ && row.rank() > 0, "wb guild rank overflow/mismatch");
    }
  }

  private static void verifyGuildBossExtreme(P12WaveStateDao dao, L004PageRequest req) {
    GuildBossPageResult res = L004GuildRankQuery.queryGuildBossPage(dao, SELF_CHAR_ID, req);
    check(res.totalCount() == TOTAL_ROWS, "guild boss totalCount mismatch");
    check(!res.guildEntries().isEmpty() && res.guildEntries().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "guild boss row count out of bounds");
    check(res.memberEntries().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "guild boss member row count out of bounds");
    int expectedRank = res.window().rankStart();
    for (GuildRankEntry entry : res.guildEntries()) {
      check(entry.rank() == expectedRank++ && entry.rank() > 0, "guild boss rank overflow/mismatch");
    }
  }

  private static void verifyGuildCompExtreme(P12WaveStateDao dao, L004PageRequest req) {
    GuildCompetitionPageResult res =
        L004GuildRankQuery.queryGuildCompetitionPage(dao, SELF_CHAR_ID, req);
    check(res.totalCount() == TOTAL_ROWS, "guild comp totalCount mismatch");
    check(!res.entries().isEmpty() && res.entries().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "guild comp row count out of bounds");
    check(res.warPoints().size() <= L004PageGuard.MAX_PAGE_SIZE + 1,
        "guild comp warPoints loaded too many guilds: " + res.warPoints().size());
    int expectedRank = res.window().rankStart();
    for (GuildRankEntry entry : res.entries()) {
      check(entry.rank() == expectedRank++ && entry.rank() > 0, "guild comp rank overflow/mismatch");
    }
  }

  private static void verifyMentorExtreme(P12WaveStateDao dao, L004PageRequest req) {
    MentorRankPageResult res = L004MentorRankQuery.queryMentorRankPage(dao, SELF_CHAR_ID, req);
    check(res.totalCount() == TOTAL_ROWS, "mentor totalCount mismatch");
    check(!res.entries().isEmpty() && res.entries().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "mentor row count out of bounds");
    check(res.selfRank() != null && res.selfRank().mentorId() == SELF_CHAR_ID,
        "mentor selfRank must be populated");
    int expectedRank = res.window().rankStart();
    for (MentorRankEntry entry : res.entries()) {
      check(entry.rank() == expectedRank++ && entry.rank() > 0, "mentor rank overflow/mismatch");
    }
  }

  private static void verifyRouterPacketsExtreme(Database db, Session session, int page, int count) {
    byte[] stdBody = pageBody(page, count);

    List<Packet> gbSink = new ArrayList<>();
    L004RankRouter.dispatchDetailed(
        db, session, new Packet(L004RankRouter.OP_GUILD_BOSS_RANK, stdBody), gbSink::add);
    L004DecodeResult<GuildBossRankListRes> gbDec =
        L004WireCodec.decodeGuildBossRankListReply(gbSink.get(0).body());
    check(gbDec.ok() && !gbDec.value().guildRanks().isEmpty()
        && gbDec.value().guildRanks().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "0x6CDA router reply bounded by MAX_PAGE_SIZE");

    List<Packet> gcSink = new ArrayList<>();
    L004RankRouter.dispatchDetailed(
        db, session, new Packet(L004RankRouter.OP_GUILD_COMP_RANK, stdBody), gcSink::add);
    L004DecodeResult<GuildCompetitionRankListRes> gcDec =
        L004WireCodec.decodeGuildCompetitionRankListReply(gcSink.get(0).body());
    check(gcDec.ok() && !gcDec.value().infos().isEmpty()
        && gcDec.value().infos().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "0x73E9 router reply bounded by MAX_PAGE_SIZE");

    List<Packet> mSink = new ArrayList<>();
    L004RankRouter.dispatchDetailed(
        db, session, new Packet(L004RankRouter.OP_MENTOR_RANK, stdBody), mSink::add);
    L004DecodeResult<MentorRankListRes> mDec =
        L004WireCodec.decodeMentorRankListReply(mSink.get(0).body());
    check(mDec.ok() && !mDec.value().ranks().isEmpty()
        && mDec.value().ranks().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "0x1E48 router reply bounded by MAX_PAGE_SIZE");

    List<Packet> wbSink = new ArrayList<>();
    L004RankRouter.dispatchDetailed(
        db, session, new Packet(L004RankRouter.OP_WB_CONTRIB, new PacketWriter().u32(0).toByteArray()),
        wbSink::add);
    L004DecodeResult<WorldBossContributionRes> wbDec =
        L004WireCodec.decodeWorldBossContributionReply(wbSink.get(0).body());
    check(wbDec.ok() && wbDec.value().guildRanks().size() <= L004PageGuard.MAX_PAGE_SIZE
        && wbDec.value().playerRanks().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "0x385F router reply bounded by MAX_PAGE_SIZE");
  }

  private static void testNormalMultiPageConsistency(P12WaveStateDao dao) {
    Instant now = Instant.now();
    WbIndivPageResult p1 = L004WorldBossRankQuery.queryIndividualPage(
        dao, SELF_CHAR_ID, false, L004PageRequest.of(1, 20), now);
    WbIndivPageResult p2 = L004WorldBossRankQuery.queryIndividualPage(
        dao, SELF_CHAR_ID, false, L004PageRequest.of(2, 20), now);
    check(p1.entries().size() == 20 && p2.entries().size() == 20, "wb indiv page sizes must be 20");
    check(p1.entries().get(0).rank() == 1 && p1.entries().get(19).rank() == 20, "p1 ranks 1..20");
    check(p2.entries().get(0).rank() == 21 && p2.entries().get(19).rank() == 40, "p2 ranks 21..40");
    Set<Long> seenIds = new HashSet<>();
    for (L004WorldBossRankQuery.WbIndivRankRow r : p1.entries()) {
      check(seenIds.add(r.characterId()), "duplicate wb indiv id on p1");
    }
    for (L004WorldBossRankQuery.WbIndivRankRow r : p2.entries()) {
      check(seenIds.add(r.characterId()), "duplicate wb indiv id across p1/p2");
    }

    WbGuildPageResult gpLast = L004WorldBossRankQuery.queryGuildPage(
        dao, L004PageRequest.of(104, 50), now);
    check(gpLast.entries().size() == 50, "last page of 5200/50 must have 50 rows");
    check(gpLast.entries().get(0).rank() == 5_151 && gpLast.entries().get(49).rank() == 5_200,
        "last page guild ranks must be 5151..5200");
  }

  private static void testGuildCompetitionScopedWarPoints(P12WaveStateDao dao) {
    GuildCompetitionPageResult page = L004GuildRankQuery.queryGuildCompetitionPage(
        dao, SELF_CHAR_ID, L004PageRequest.of(3, 25));
    check(page.entries().size() == 25, "guild comp page 3 size must be 25");
    check(page.entries().get(0).rank() == 51 && page.entries().get(24).rank() == 75,
        "guild comp page 3 ranks must be 51..75");
    check(page.selfGuild() != null && page.selfGuild().guildId() == SELF_CHAR_ID,
        "selfGuild must match SELF_CHAR_ID");
    check(page.warPoints().size() == 26,
        "warPoints must only load 25 page guilds + 1 self guild, got " + page.warPoints().size());
    for (GuildRankEntry entry : page.entries()) {
      long expectedWar = (long) entry.guildId() * 7L;
      check(page.warPoints().getOrDefault(entry.guildId(), -1L) == expectedWar,
          "warPoint mismatch for guild " + entry.guildId());
    }
    long expectedSelfWar = (long) SELF_CHAR_ID * 7L;
    check(page.warPoints().getOrDefault(SELF_CHAR_ID, -1L) == expectedSelfWar,
        "self warPoint mismatch");
  }

  private static void testMentorFullPaginationAndSelfRank(Database db, P12WaveStateDao dao) {
    byte[] body = pageBody(2, 25);
    List<Packet> sink = new ArrayList<>();
    L004DispatchOutcome out = L004RankRouter.dispatchDetailed(
        db, makeSession(SELF_CHAR_ID), new Packet(L004RankRouter.OP_MENTOR_RANK, body), sink::add);
    check(out.handled() && sink.size() == 1 && sink.get(0).opcode() == 0x2152, "router must handle 0x1E48");
    L004DecodeResult<MentorRankListRes> decoded =
        L004WireCodec.decodeMentorRankListReply(sink.get(0).body());
    check(decoded.ok() && decoded.value().ranks().size() == 25,
        "0x1E48 must return full page of 25 mentors instead of 1 self row");
    check(decoded.value().ranks().get(0).rank() == 26L && decoded.value().ranks().get(24).rank() == 50L,
        "0x1E48 page 2 ranks must be 26..50");

    MentorRankPageResult typed = L004MentorRankQuery.queryMentorRankPage(
        dao, SELF_CHAR_ID, L004PageRequest.of(2, 25));
    check(typed.entries().size() == 25, "typed mentor page size must be 25");
    check(typed.entries().get(0).rank() == 26 && typed.entries().get(24).rank() == 50,
        "typed mentor page 2 ranks must be 26..50");
    check(typed.selfRank() != null && typed.selfRank().mentorId() == SELF_CHAR_ID,
        "typed mentor selfRank must be present");
  }

  private static Session makeSession(int charId) {
    Session session = new Session("dos-" + charId, null, null);
    session.characterId(charId);
    session.accountId(charId);
    return session;
  }

  private static byte[] pageBody(int pageIndex, int pageCount) {
    return new PacketWriter().u32(pageIndex).u32(pageCount).toByteArray();
  }

  private static void seedFiveThousandRows(Database db) throws Exception {
    long nowSec = Instant.now().getEpochSecond();
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      createTables(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO wb_instances(instance_id,boss_index,boss_level,stage_id,npc_id,"
              + "max_hp,current_hp,status,window_start,window_end) VALUES(1,1,70,'S1','N1',1000000,500000,'ACTIVE',?,?)")) {
        ps.setLong(1, nowSec - 600L);
        ps.setLong(2, nowSec + 3600L);
        ps.executeUpdate();
      }
      seedWorldBossAndGuildRows(conn, nowSec);
      seedMentorRows(conn, nowSec);
      conn.commit();
    }
  }

  private static void createTables(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT, banned INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE wb_instances(instance_id INTEGER PRIMARY KEY, boss_index INTEGER, "
          + "boss_level INTEGER, stage_id TEXT, npc_id TEXT, max_hp INTEGER, current_hp INTEGER, "
          + "status TEXT, window_start INTEGER, window_end INTEGER, "
          + "finish_character_id INTEGER DEFAULT 0, finish_player_name TEXT DEFAULT '', "
          + "finish_guild_id INTEGER DEFAULT 0, finish_class_type INTEGER DEFAULT 0, killed_at INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE wb_damage_log(instance_id INTEGER, character_id INTEGER, "
          + "player_name TEXT, guild_id INTEGER, class_type INTEGER, total_damage INTEGER, "
          + "hit_count INTEGER DEFAULT 1, updated_at INTEGER, PRIMARY KEY(instance_id, character_id))");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, "
          + "notice_writer TEXT)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER, "
          + "joined_at INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, delete_at TEXT)");
      st.execute("CREATE TABLE p12_guild_competition(character_id INTEGER, mode TEXT, score INTEGER, "
          + "stage_cleared INTEGER, season_key TEXT, updated_at INTEGER, "
          + "PRIMARY KEY(character_id, mode, season_key))");
      st.execute("CREATE TABLE p12_mentor_registration(id INTEGER PRIMARY KEY, character_id INTEGER, "
          + "actor_name TEXT, active INTEGER)");
      st.execute("CREATE TABLE p12_mentor_binding(id INTEGER PRIMARY KEY, mentor_id INTEGER, "
          + "apprentice_id INTEGER, status TEXT, milestone_points INTEGER, graduation_claimed INTEGER, "
          + "updated_at INTEGER DEFAULT 0)");
    }
  }

  private static void seedWorldBossAndGuildRows(Connection conn, long nowSec) throws Exception {
    try (PreparedStatement acc = conn.prepareStatement(
            "INSERT INTO account(id,login,banned) VALUES(?,?,0)");
        PreparedStatement wb = conn.prepareStatement(
            "INSERT INTO wb_damage_log(instance_id,character_id,player_name,guild_id,class_type,total_damage,updated_at) VALUES(1,?,?,?,?,?,?)");
        PreparedStatement gg = conn.prepareStatement(
            "INSERT INTO game_guild(id,guild_id,level,notice_writer) VALUES(?,?,?,?)");
        PreparedStatement gm = conn.prepareStatement(
            "INSERT INTO guild_member(character_id,guild_id,joined_at) VALUES(?,?,0)");
        PreparedStatement gc = conn.prepareStatement(
            "INSERT INTO game_character(id,account_id,name,delete_at) VALUES(?,?,?,NULL)");
        PreparedStatement comp = conn.prepareStatement(
            "INSERT INTO p12_guild_competition(character_id,mode,score,stage_cleared,season_key,updated_at) VALUES(?,?,?,?,?,?)")) {
      for (int i = 1; i <= TOTAL_ROWS; i++) {
        long score = (long) (TOTAL_ROWS - i + 1) * 100L;
        acc.setInt(1, i);
        acc.setString(2, "acc_" + i);
        acc.addBatch();

        wb.setInt(1, i);
        wb.setString(2, "Player_" + i);
        wb.setInt(3, i);
        wb.setInt(4, (i % 5) + 1);
        wb.setLong(5, score);
        wb.setLong(6, nowSec);
        wb.addBatch();

        gg.setInt(1, i);
        gg.setString(2, "Guild_" + i);
        gg.setInt(3, (i % 20) + 1);
        gg.setString(4, "Master_" + i);
        gg.addBatch();

        gm.setInt(1, i);
        gm.setInt(2, i);
        gm.addBatch();

        gc.setInt(1, i);
        gc.setInt(2, i);
        gc.setString(3, "Char_" + i);
        gc.addBatch();

        addCompRow(comp, i, RankingPersistenceService.MODE_GUILD_COMPETITION, score, 0, nowSec);
        addCompRow(comp, i, RankingPersistenceService.MODE_GUILD_WAR_POINT, (long) i * 7L, 0, nowSec);
        addCompRow(comp, i, RankingPersistenceService.MODE_GUILD_BOSS, score, i % 10, nowSec);
      }
      acc.executeBatch();
      wb.executeBatch();
      gg.executeBatch();
      gm.executeBatch();
      gc.executeBatch();
      comp.executeBatch();
    }
  }

  private static void addCompRow(
      PreparedStatement ps, int charId, String mode, long score, int stage, long nowSec)
      throws Exception {
    ps.setInt(1, charId);
    ps.setString(2, mode);
    ps.setLong(3, score);
    ps.setInt(4, stage);
    ps.setString(5, RankingPersistenceService.DEFAULT_SEASON_KEY);
    ps.setLong(6, nowSec);
    ps.addBatch();
  }

  private static void seedMentorRows(Connection conn, long nowSec) throws Exception {
    try (PreparedStatement reg = conn.prepareStatement(
            "INSERT INTO p12_mentor_registration(id,character_id,actor_name,active) VALUES(?,?,?,1)");
        PreparedStatement bind = conn.prepareStatement(
            "INSERT INTO p12_mentor_binding(id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) VALUES(?,?,?,?,?,?,?)")) {
      for (int i = 1; i <= TOTAL_ROWS; i++) {
        reg.setInt(1, i);
        reg.setInt(2, i);
        reg.setString(3, "Mentor_" + i);
        reg.addBatch();

        bind.setInt(1, i);
        bind.setInt(2, i);
        bind.setInt(3, 100_000 + i);
        bind.setString(4, (i % 2 == 0) ? "GRADUATED" : "ACTIVE");
        bind.setInt(5, (TOTAL_ROWS - i + 1) * 10);
        bind.setInt(6, (i % 2 == 0) ? 1 : 0);
        bind.setLong(7, nowSec + i);
        bind.addBatch();
      }
      reg.executeBatch();
      bind.executeBatch();
    }
  }

  private static void deleteRecursive(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    } catch (Exception ignored) {
      // Best-effort cleanup of temp directory.
    }
  }
}
