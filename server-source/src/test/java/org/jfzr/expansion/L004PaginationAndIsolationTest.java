// 【模块职责】统一验证 L004 5200+ 行极端分页防 DoS、0x1018 战果语义与世界 Boss/公会/师徒防刷榜隔离及稳定排序。
// 【上游入口与下游输出】在隔离临时 SQLite 库中通过 L004RankRouter 与权威查询服务执行全量断言，结束后自动清理临时目录。
// 【线程模型与不变量】单 JVM 串行隔离测试，不修改共享业务表结构或生产库；空库零建表零异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L004 分页、快照、归属账本或路由后运行本测试确保全绿。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004GuildRankQueryService;
import org.jfzr.expansion.l004.L004GuildRankQueryService.GuildBossPageResult;
import org.jfzr.expansion.l004.L004GuildRankQueryService.GuildCompetitionPageResult;
import org.jfzr.expansion.l004.L004GuildRankQueryService.GuildRankRow;
import org.jfzr.expansion.l004.L004GuildScoreAttributionStore;
import org.jfzr.expansion.l004.L004MentorRankQueryService;
import org.jfzr.expansion.l004.L004MentorRankQueryService.MentorRankPageResult;
import org.jfzr.expansion.l004.L004MentorRankQueryService.MentorRankRow;
import org.jfzr.expansion.l004.L004PageGuard;
import org.jfzr.expansion.l004.L004PageGuard.L004PageRequest;
import org.jfzr.expansion.l004.L004PageGuard.PageWindow;
import org.jfzr.expansion.l004.L004RankRouter;
import org.jfzr.expansion.l004.L004WireCodec;
import org.jfzr.expansion.l004.L004WorldBossModels.ContributionPageView;
import org.jfzr.expansion.l004.L004WorldBossModels.GuildSnapshotEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.IndividualRankEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.WorldBossResultView;
import org.jfzr.expansion.l004.L004WorldBossSnapshotReader;
import org.jfzr.expansion.l004.L004WorldBossSnapshotStore;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L004PaginationAndIsolationTest {
  private static final int TOTAL_ROWS = 5_200;
  private static final int SELF_CHAR_ID = 4_000;
  private static final int[] EXTREME_PAGES = {-1, 0, Integer.MIN_VALUE, Integer.MAX_VALUE};
  private static final int[] EXTREME_COUNTS = {-5, 0, 1_000_000};
  private static int assertions;

  private L004PaginationAndIsolationTest() {}

  public static void main(String[] args) throws Exception {
    testPageGuardBoundaries();
    Path tempRoot = Files.createTempDirectory("l004-pagination-isolation-");
    try {
      testEmptyDatabaseZeroTableSafety(tempRoot);
      test0x1018ResultSemanticsAndWorldBossIsolation(tempRoot);
      testFiveThousandRowExtremePaginationDos(tempRoot);
      testGuildLeaveZeroMigrationBanDeleteAndTieBreak(tempRoot);
      testMentorFilterAndTieBreakWithPagination(tempRoot);
      System.out.println("PASS: L004PaginationAndIsolationTest assertions=" + assertions);
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L004PaginationAndIsolationTest failed: " + message);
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
              "offset mismatch: " + w);
          check(w.rankStart() >= 1 && (long) w.rankStart() == w.offset() + 1L,
              "rankStart overflow or mismatch: " + w);
        }
      }
    }
    PageWindow cap = L004PageGuard.clampWindow(Integer.MAX_VALUE, 1_000_000, 50_000L);
    check(cap.pageIndex() == L004PageGuard.MAX_ALLOWED_PAGE
        && cap.pageSize() == L004PageGuard.MAX_PAGE_SIZE
        && cap.offset() == 9_950L && cap.rankStart() == 9_951, "max window cap mismatch");
  }

  private static void testEmptyDatabaseZeroTableSafety(Path tempRoot) throws Exception {
    try (Database db = new Database(tempRoot.resolve("empty.db").toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      byte[] extremeBody = pageBody(Integer.MAX_VALUE, 1_000_000);
      int[] ops = {
        L004RankRouter.OP_WB_RESULT_MD5,
        L004RankRouter.OP_WB_RESULT_WIRE,
        L004RankRouter.OP_WB_CONTRIB_MD5,
        L004RankRouter.OP_WB_CONTRIB_WIRE,
        L004RankRouter.OP_GUILD_BOSS_RANK,
        L004RankRouter.OP_GUILD_COMP_RANK,
        L004RankRouter.OP_MENTOR_RANK
      };
      for (int op : ops) {
        Map<String, Object> overrides = new HashMap<>();
        check(L004RankRouter.handlePacket(dao, SELF_CHAR_ID, new Packet(op, extremeBody), overrides),
            "router must handle 0x" + Integer.toHexString(op));
        if (op == L004RankRouter.OP_WB_RESULT_MD5 || op == L004RankRouter.OP_WB_RESULT_WIRE) {
          check(overrides.containsKey("Index") && overrides.containsKey("Rank_10")
              && overrides.containsKey("Rank_14"), "0x1018/0xB010 must emit 0xA1D7 fields");
          check(!overrides.containsKey("Ranks") && !overrides.containsKey("PageIndex"),
              "0x1018/0xB010 must not emit personal pagination fields");
        } else {
          check(Integer.valueOf(0).equals(overrides.get("Result")), "empty DB Result must be 0");
        }
      }
      try (Connection conn = db.open()) {
        check(!hasTable(conn, L004WorldBossSnapshotStore.SNAPSHOT_TABLE),
            "empty DB must not create l004_wb_guild_snapshot");
        check(!hasTable(conn, L004GuildScoreAttributionStore.TABLE_ATTRIBUTION),
            "empty DB must not create l004_guild_score_attribution");
      }
    }
  }

  private static void test0x1018ResultSemanticsAndWorldBossIsolation(Path tempRoot) throws Exception {
    Path dbPath = tempRoot.resolve("wb_isolation.db");
    try (Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT UNIQUE, level INTEGER)");
        st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER, joined_at INTEGER)");
        st.execute("INSERT INTO game_guild VALUES(10,'Alpha',1),(20,'Beta',99),(30,'Gamma',50),(40,'Delta',5)");
        st.execute("INSERT INTO guild_member VALUES(101,10,100),(201,20,100),(301,30,100),(401,40,100)");
      }
      Instant start = Instant.ofEpochSecond(1_700_001_000L);
      WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
          db, 0, 70, "WB_S1", "WB_N1", 10_000L, start, start.plusSeconds(600), start);
      WorldBossService.recordDamage(db, inst.instanceId(), 101L, "HeroA", 10L, 1, 1500L, start.plusSeconds(10));
      WorldBossService.recordDamage(db, inst.instanceId(), 201L, "HeroB", 20L, 2, 1500L, start.plusSeconds(20));
      WorldBossService.recordDamage(db, inst.instanceId(), 301L, "HeroC", 30L, 3, 1500L, start.plusSeconds(20));
      WorldBossService.recordDamage(db, inst.instanceId(), 401L, "HeroD", 40L, 4, 5500L, start.plusSeconds(30));

      Instant settled = start.plusSeconds(35);
      ContributionPageView beforeSwitch =
          L004WorldBossSnapshotReader.readContributionPage(db, 0, L004PageRequest.of(1, 10), settled);
      List<GuildSnapshotEntry> guilds = beforeSwitch.guildRanks();
      check(guilds.size() == 4, "settled wb has 4 guilds");
      check(guilds.get(0).guildId() == 40L && guilds.get(1).guildId() == 10L
          && guilds.get(2).guildId() == 20L && guilds.get(3).guildId() == 30L,
          "wb tie-break must be total_damage DESC, first_achieved_at ASC, guild_id ASC");

      // Post-battle guild leave/switch must migrate 0 damage.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE guild_member SET guild_id=30 WHERE character_id=401");
        st.executeUpdate("DELETE FROM guild_member WHERE character_id=101");
      }
      ContributionPageView afterSwitch = L004WorldBossSnapshotReader.readContributionPage(
          db, 0, L004PageRequest.of(1, 10), settled.plusSeconds(60));
      check(afterSwitch.guildRanks().equals(guilds), "frozen wb snapshot must remain immutable");

      // Verify 0x1018 via L004RankRouter returns GetWorldBossResult (0xA1D7) and NOT personal list.
      Map<String, Object> overrides = new LinkedHashMap<>();
      byte[] extremeBody = pageBody(Integer.MAX_VALUE, 1_000_000);
      check(L004RankRouter.handlePacket(
          dao, 401, new Packet(L004RankRouter.OP_WB_RESULT_MD5, extremeBody), overrides),
          "0x1018 handled by L004RankRouter");
      check(!overrides.containsKey("Ranks") && !overrides.containsKey("PageIndex"),
          "0x1018 must not return personal pagination fields");
      var route = P12BinaryWireCodec.route(L004RankRouter.OP_WB_RESULT_WIRE);
      Packet encoded = P12BinaryWireCodec.encodeReply(route, overrides);
      WorldBossResultView decoded = L004WireCodec.decodeResultReply(encoded.body());
      check(decoded.overcome() && "HeroD".equals(decoded.finishPlayerName())
          && decoded.individualRank() == 1 && decoded.individualDamage() == 5500L
          && decoded.guildRank() == 1 && decoded.guildTotal() == 4L && decoded.guildDamage() == 5500L,
          "0x1018 decoded 0xA1D7 result mismatch: " + decoded);
    }
  }

  private static void testFiveThousandRowExtremePaginationDos(Path tempRoot) throws Exception {
    try (Database db = new Database(tempRoot.resolve("dos_5200.db").toString())) {
      seedFiveThousandRows(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Instant now = Instant.now();

      for (int page : EXTREME_PAGES) {
        for (int count : EXTREME_COUNTS) {
          L004PageRequest req = L004PageRequest.of(page, count);
          verifyWbContribExtreme(db, req, now);
          verifyGuildBossExtreme(dao, req);
          verifyGuildCompExtreme(dao, req);
          verifyMentorExtreme(dao, req);
          verifyRouterPacketsExtreme(dao, page, count);
        }
      }
      verifyNormalMultiPageConsistency(db, dao, now);
    }
  }

  private static void verifyWbContribExtreme(Database db, L004PageRequest req, Instant now) {
    ContributionPageView both = L004WorldBossSnapshotReader.readContributionPage(db, 0, req, now);
    check(both.playerTotalCount() == TOTAL_ROWS && both.guildTotalCount() == TOTAL_ROWS,
        "wb contrib totals mismatch");
    check(!both.playerRanks().isEmpty() && both.playerRanks().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "wb player slice out of bounds");
    check(!both.guildRanks().isEmpty() && both.guildRanks().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "wb guild slice out of bounds");
    int expectedPRank = both.playerWindow().rankStart();
    for (IndividualRankEntry row : both.playerRanks()) {
      check(row.rank() == expectedPRank++ && row.rank() > 0, "wb player rank mismatch");
    }
    int expectedGRank = both.guildWindow().rankStart();
    for (GuildSnapshotEntry row : both.guildRanks()) {
      check(row.rank() == expectedGRank++ && row.rank() > 0, "wb guild rank mismatch");
    }
    ContributionPageView type1 = L004WorldBossSnapshotReader.readContributionPage(db, 1, req, now);
    check(!type1.playerRanks().isEmpty() && type1.guildRanks().isEmpty(), "type=1 players only");
    ContributionPageView type2 = L004WorldBossSnapshotReader.readContributionPage(db, 2, req, now);
    check(type2.playerRanks().isEmpty() && !type2.guildRanks().isEmpty(), "type=2 guilds only");
  }

  private static void verifyGuildBossExtreme(P12WaveStateDao dao, L004PageRequest req) {
    GuildBossPageResult res = L004GuildRankQueryService.queryGuildBossPage(dao, SELF_CHAR_ID, req);
    check(res.totalCount() == TOTAL_ROWS, "guild boss totalCount mismatch");
    check(!res.guildEntries().isEmpty() && res.guildEntries().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "guild boss slice out of bounds");
    check(res.memberEntries().size() <= L004PageGuard.MAX_PAGE_SIZE, "member slice out of bounds");
    int expectedRank = res.window().rankStart();
    for (GuildRankRow row : res.guildEntries()) {
      check(row.rank() == expectedRank++ && row.rank() > 0, "guild boss rank mismatch");
    }
  }

  private static void verifyGuildCompExtreme(P12WaveStateDao dao, L004PageRequest req) {
    GuildCompetitionPageResult res =
        L004GuildRankQueryService.queryGuildCompetitionPage(dao, SELF_CHAR_ID, req);
    check(res.totalCount() == TOTAL_ROWS, "guild comp totalCount mismatch");
    check(!res.entries().isEmpty() && res.entries().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "guild comp slice out of bounds");
    check(res.warPoints().size() <= L004PageGuard.MAX_PAGE_SIZE + 1,
        "warPoints loaded too many guilds: " + res.warPoints().size());
    int expectedRank = res.window().rankStart();
    for (GuildRankRow row : res.entries()) {
      check(row.rank() == expectedRank++ && row.rank() > 0, "guild comp rank mismatch");
    }
  }

  private static void verifyMentorExtreme(P12WaveStateDao dao, L004PageRequest req) {
    MentorRankPageResult res = L004MentorRankQueryService.queryMentorRankPage(dao, SELF_CHAR_ID, req);
    check(res.totalCount() == TOTAL_ROWS, "mentor totalCount mismatch");
    check(!res.entries().isEmpty() && res.entries().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "mentor slice out of bounds");
    check(res.selfRank() != null && res.selfRank().mentorId() == SELF_CHAR_ID,
        "mentor selfRank must be populated");
    int expectedRank = res.window().rankStart();
    for (MentorRankRow row : res.entries()) {
      check(row.rank() == expectedRank++ && row.rank() > 0, "mentor rank mismatch");
    }
  }

  private static void verifyRouterPacketsExtreme(P12WaveStateDao dao, int page, int count) {
    byte[] stdBody = pageBody(page, count);
    byte[] contribBody = contribBody(0, page, count);
    Map<String, Object> wbRes = new HashMap<>();
    check(L004RankRouter.handlePacket(
        dao, SELF_CHAR_ID, new Packet(L004RankRouter.OP_WB_RESULT_MD5, stdBody), wbRes),
        "router handles 0x1018");
    check(wbRes.containsKey("Rank_10") && wbRes.containsKey("Rank_14")
        && !wbRes.containsKey("Ranks"), "0x1018 returns result not paginated list");
    verifyBoundedPayload(dao, L004RankRouter.OP_WB_CONTRIB_MD5, contribBody, "GuildRank");
    verifyBoundedPayload(dao, L004RankRouter.OP_GUILD_BOSS_RANK, stdBody, "GuildRanks");
    verifyBoundedPayload(dao, L004RankRouter.OP_GUILD_COMP_RANK, stdBody, "Infos");
    verifyBoundedPayload(dao, L004RankRouter.OP_MENTOR_RANK, stdBody, "Rank");
  }

  private static void verifyBoundedPayload(
      P12WaveStateDao dao, int opcode, byte[] body, String payloadKey) {
    Map<String, Object> overrides = new HashMap<>();
    check(L004RankRouter.handlePacket(dao, SELF_CHAR_ID, new Packet(opcode, body), overrides),
        "router failed 0x" + Integer.toHexString(opcode));
    check(Integer.valueOf(0).equals(overrides.get("Result")), "Result must be 0");
    ContainerPayload payload = (ContainerPayload) overrides.get(payloadKey);
    check(payload != null && !payload.arrayItems().isEmpty()
        && payload.arrayItems().size() <= L004PageGuard.MAX_PAGE_SIZE,
        "payload out of bounds for 0x" + Integer.toHexString(opcode));
  }

  private static void verifyNormalMultiPageConsistency(
      Database db, P12WaveStateDao dao, Instant now) {
    ContributionPageView p1 =
        L004WorldBossSnapshotReader.readContributionPage(db, 0, L004PageRequest.of(1, 20), now);
    ContributionPageView p2 =
        L004WorldBossSnapshotReader.readContributionPage(db, 0, L004PageRequest.of(2, 20), now);
    check(p1.playerRanks().size() == 20 && p2.playerRanks().size() == 20, "wb p1/p2 size=20");
    check(p1.playerRanks().get(0).rank() == 1 && p2.playerRanks().get(0).rank() == 21,
        "wb p1/p2 rank start");
    Set<Long> seen = new HashSet<>();
    for (IndividualRankEntry e : p1.playerRanks()) {
      check(seen.add(e.characterId()), "duplicate wb p1 id");
    }
    for (IndividualRankEntry e : p2.playerRanks()) {
      check(seen.add(e.characterId()), "duplicate wb p1/p2 id");
    }
    ContributionPageView last =
        L004WorldBossSnapshotReader.readContributionPage(db, 2, L004PageRequest.of(104, 50), now);
    check(last.guildRanks().size() == 50 && last.guildRanks().get(0).rank() == 5_151
        && last.guildRanks().get(49).rank() == 5_200, "wb last page 5151..5200");

    GuildCompetitionPageResult comp = L004GuildRankQueryService.queryGuildCompetitionPage(
        dao, SELF_CHAR_ID, L004PageRequest.of(3, 25));
    check(comp.entries().size() == 25 && comp.entries().get(0).rank() == 51
        && comp.entries().get(24).rank() == 75, "guild comp page 3 ranks 51..75");
    check(comp.selfGuild() != null && comp.selfGuild().guildId() == SELF_CHAR_ID,
        "guild comp selfGuild match");
    check(comp.warPoints().size() == 26, "warPoints scoped to 25 page + 1 self");
    check(comp.warPoints().getOrDefault(SELF_CHAR_ID, -1L) == (long) SELF_CHAR_ID * 7L,
        "self warPoint value match");
  }

  private static void testGuildLeaveZeroMigrationBanDeleteAndTieBreak(Path tempRoot)
      throws Exception {
    try (Database db = new Database(tempRoot.resolve("guild_iso.db").toString())) {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT UNIQUE, "
            + "level INTEGER, notice_writer TEXT)");
        st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER, "
            + "joined_at INTEGER)");
        insertAccountAndChar(conn, 1, 0, 101, "G10_M1", null);
        insertAccountAndChar(conn, 2, 0, 102, "G10_M2", null);
        insertAccountAndChar(conn, 3, 0, 201, "G20_M1", null);
        insertAccountAndChar(conn, 4, 0, 301, "G30_M1", null);
        insertAccountAndChar(conn, 5, 1, 401, "Banned", null);
        insertAccountAndChar(conn, 6, 0, 402, "Deleted", "2026-01-01T00:00:00Z");
        st.execute("INSERT INTO game_guild VALUES(10,'G10',10,'M10'),(20,'G20',1,'M20'),"
            + "(30,'G30',9,'M30'),(40,'G40',99,'M40')");
        st.execute("INSERT INTO guild_member VALUES(101,10,100),(102,10,100),(201,20,100),"
            + "(301,30,100),(401,40,100),(402,40,100)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L004GuildScoreAttributionStore.recordScoreForCurrentGuild(dao, 101, "GUILD_BOSS", "CURRENT", 300L, 1, 100L);
      L004GuildScoreAttributionStore.recordScoreForCurrentGuild(dao, 102, "GUILD_BOSS", "CURRENT", 300L, 1, 250L);
      L004GuildScoreAttributionStore.recordScoreForCurrentGuild(dao, 201, "GUILD_BOSS", "CURRENT", 600L, 2, 200L);
      L004GuildScoreAttributionStore.recordScoreForCurrentGuild(dao, 301, "GUILD_BOSS", "CURRENT", 600L, 2, 200L);
      L004GuildScoreAttributionStore.recordScoreForCurrentGuild(dao, 401, "GUILD_BOSS", "CURRENT", 9999L, 9, 50L);
      L004GuildScoreAttributionStore.recordScoreForCurrentGuild(dao, 402, "GUILD_BOSS", "CURRENT", 8888L, 8, 60L);

      // 201 leaves Guild 20 and joins Guild 40 -> Guild 20 retains 600, Guild 40 gets 0.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DELETE FROM guild_member WHERE character_id=201");
        st.execute("INSERT INTO guild_member VALUES(201,40,500)");
      }
      GuildBossPageResult page =
          L004GuildRankQueryService.queryGuildBossPage(dao, 101, L004PageRequest.of(1, 10));
      check(page.totalCount() == 4 && page.guildEntries().size() == 4, "4 guilds paginated");
      check(page.guildEntries().get(0).guildId() == 20 && page.guildEntries().get(0).totalScore() == 600L,
          "rank 1 is G20 (t=200, id=20) with 0 migration");
      check(page.guildEntries().get(1).guildId() == 30 && page.guildEntries().get(1).totalScore() == 600L,
          "rank 2 is G30 (t=200, id=30)");
      check(page.guildEntries().get(2).guildId() == 10 && page.guildEntries().get(2).totalScore() == 600L,
          "rank 3 is G10 (t=250)");
      check(page.guildEntries().get(3).guildId() == 40 && page.guildEntries().get(3).totalScore() == 0L,
          "G40 banned/deleted scores filtered to 0 and 0 migrated from 201");
    }
  }

  private static void testMentorFilterAndTieBreakWithPagination(Path tempRoot) throws Exception {
    try (Database db = new Database(tempRoot.resolve("mentor_iso.db").toString())) {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE p12_mentor_binding(id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "mentor_id INTEGER, apprentice_id INTEGER, status TEXT, milestone_points INTEGER, "
            + "graduation_claimed INTEGER, updated_at INTEGER)");
        insertAccountAndChar(conn, 1, 0, 501, "M501", null);
        insertAccountAndChar(conn, 2, 0, 502, "M502", null);
        insertAccountAndChar(conn, 3, 0, 503, "M503", null);
        insertAccountAndChar(conn, 4, 0, 504, "M504_Broken", null);
        insertAccountAndChar(conn, 5, 1, 505, "M505_Banned", null);
        insertAccountAndChar(conn, 6, 0, 506, "M506_Deleted", "2026-01-02T00:00:00Z");
        st.execute("INSERT INTO p12_mentor_binding VALUES(1,501,901,'GRADUATED',100,1,1000)");
        st.execute("INSERT INTO p12_mentor_binding VALUES(2,502,902,'GRADUATED',100,1,1200)");
        st.execute("INSERT INTO p12_mentor_binding VALUES(3,503,903,'GRADUATED',100,1,1200)");
        st.execute("INSERT INTO p12_mentor_binding VALUES(4,504,904,'BROKEN',999,1,100)");
        st.execute("INSERT INTO p12_mentor_binding VALUES(5,504,905,'PENDING',999,0,100)");
        st.execute("INSERT INTO p12_mentor_binding VALUES(6,505,906,'GRADUATED',999,1,100)");
        st.execute("INSERT INTO p12_mentor_binding VALUES(7,506,907,'GRADUATED',999,1,100)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      MentorRankPageResult page =
          L004MentorRankQueryService.queryMentorRankPage(dao, 503L, L004PageRequest.of(1, 2));
      check(page.totalCount() == 3 && page.totalPages() == 2 && page.entries().size() == 2,
          "only 3 eligible mentors counted and paged");
      check(page.entries().get(0).mentorId() == 501L && page.entries().get(1).mentorId() == 502L,
          "page 1 orders 501 (t=1000) then 502 (t=1200, id=502)");
      check(page.selfRank() != null && page.selfRank().rank() == 3, "self 503 rank=3");

      MentorRankPageResult p2 =
          L004MentorRankQueryService.queryMentorRankPage(dao, 505L, L004PageRequest.of(2, 2));
      check(p2.entries().size() == 1 && p2.entries().get(0).mentorId() == 503L
          && p2.entries().get(0).rank() == 3, "page 2 returns 503 at rank 3");
      check(p2.selfRank() == null, "banned mentor 505 has null selfRank");
    }
  }

  private static void seedFiveThousandRows(Database db) throws Exception {
    long nowSec = Instant.now().getEpochSecond();
    db.applySchema();
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE wb_instances(instance_id INTEGER PRIMARY KEY, boss_index INTEGER, "
            + "boss_level INTEGER, stage_id TEXT, npc_id TEXT, max_hp INTEGER, current_hp INTEGER, "
            + "status TEXT, window_start INTEGER, window_end INTEGER, "
            + "finish_character_id INTEGER DEFAULT 0, finish_player_name TEXT DEFAULT '', "
            + "finish_guild_id INTEGER DEFAULT 0, finish_class_type INTEGER DEFAULT 0, killed_at INTEGER DEFAULT 0)");
        st.execute("CREATE TABLE wb_damage_log(instance_id INTEGER, character_id INTEGER, "
            + "player_name TEXT, guild_id INTEGER, class_type INTEGER, total_damage INTEGER, "
            + "hit_count INTEGER DEFAULT 1, updated_at INTEGER, PRIMARY KEY(instance_id, character_id))");
        st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
        st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER, joined_at INTEGER)");
        st.execute("CREATE TABLE p12_guild_competition(character_id INTEGER, mode TEXT, score INTEGER, "
            + "stage_cleared INTEGER, season_key TEXT, updated_at INTEGER, PRIMARY KEY(character_id, mode, season_key))");
        st.execute("CREATE TABLE p12_mentor_binding(id INTEGER PRIMARY KEY, mentor_id INTEGER, "
            + "apprentice_id INTEGER, status TEXT, milestone_points INTEGER, graduation_claimed INTEGER, updated_at INTEGER)");
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO wb_instances(instance_id,boss_index,boss_level,stage_id,npc_id,"
              + "max_hp,current_hp,status,window_start,window_end) VALUES(1,1,70,'S1','N1',1000000,500000,'ACTIVE',?,?)")) {
        ps.setLong(1, nowSec - 600L);
        ps.setLong(2, nowSec + 3600L);
        ps.executeUpdate();
      }
      seedBulkRows(conn, nowSec);
      conn.commit();
    }
  }

  private static void seedBulkRows(Connection conn, long nowSec) throws Exception {
    try (PreparedStatement acc = conn.prepareStatement("INSERT INTO account(id,login,banned) VALUES(?,?,0)");
        PreparedStatement gc = conn.prepareStatement("INSERT INTO game_character(id,account_id,slot_index,name,delete_at) VALUES(?,?,?,?,NULL)");
        PreparedStatement wb = conn.prepareStatement("INSERT INTO wb_damage_log(instance_id,character_id,player_name,guild_id,class_type,total_damage,updated_at) VALUES(1,?,?,?,?,?,?)");
        PreparedStatement gg = conn.prepareStatement("INSERT INTO game_guild(id,guild_id,level,notice_writer) VALUES(?,?,?,?)");
        PreparedStatement gm = conn.prepareStatement("INSERT INTO guild_member(character_id,guild_id,joined_at) VALUES(?,?,?)");
        PreparedStatement comp = conn.prepareStatement("INSERT INTO p12_guild_competition(character_id,mode,score,stage_cleared,season_key,updated_at) VALUES(?,?,?,?,?,?)");
        PreparedStatement bind = conn.prepareStatement("INSERT INTO p12_mentor_binding(id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) VALUES(?,?,?,?,?,?,?)")) {
      for (int i = 1; i <= TOTAL_ROWS; i++) {
        long score = (long) (TOTAL_ROWS - i + 1) * 100L;
        acc.setInt(1, i);
        acc.setString(2, "u_" + i);
        acc.addBatch();
        gc.setInt(1, i);
        gc.setInt(2, i);
        gc.setInt(3, i);
        gc.setString(4, "Char_" + i);
        gc.addBatch();
        wb.setInt(1, i);
        wb.setString(2, "Player_" + i);
        wb.setInt(3, i);
        wb.setInt(4, (i % 5) + 1);
        wb.setLong(5, score);
        wb.setLong(6, nowSec + i);
        wb.addBatch();
        gg.setInt(1, i);
        gg.setString(2, "Guild_" + i);
        gg.setInt(3, (i % 20) + 1);
        gg.setString(4, "Master_" + i);
        gg.addBatch();
        gm.setInt(1, i);
        gm.setInt(2, i);
        gm.setLong(3, nowSec - 100L);
        gm.addBatch();
        addComp(comp, i, L004GuildScoreAttributionStore.MODE_GUILD_COMPETITION, score, 0, nowSec);
        addComp(comp, i, L004GuildScoreAttributionStore.MODE_GUILD_WAR_POINT, (long) i * 7L, 0, nowSec);
        addComp(comp, i, L004GuildScoreAttributionStore.MODE_GUILD_BOSS, score, i % 10, nowSec);
        bind.setInt(1, i);
        bind.setInt(2, i);
        bind.setInt(3, 100_000 + i);
        bind.setString(4, (i % 2 == 0) ? "GRADUATED" : "ACTIVE");
        bind.setInt(5, (TOTAL_ROWS - i + 1) * 10);
        bind.setInt(6, (i % 2 == 0) ? 1 : 0);
        bind.setLong(7, nowSec + i);
        bind.addBatch();
      }
      acc.executeBatch();
      gc.executeBatch();
      wb.executeBatch();
      gg.executeBatch();
      gm.executeBatch();
      comp.executeBatch();
      bind.executeBatch();
    }
  }

  private static void addComp(
      PreparedStatement ps, int charId, String mode, long score, int stage, long nowSec)
      throws Exception {
    ps.setInt(1, charId);
    ps.setString(2, mode);
    ps.setLong(3, score);
    ps.setInt(4, stage);
    ps.setString(5, L004GuildScoreAttributionStore.DEFAULT_SEASON_KEY);
    ps.setLong(6, nowSec);
    ps.addBatch();
  }

  private static void insertAccountAndChar(
      Connection conn, int accId, int banned, int charId, String name, String deleteAt)
      throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT OR IGNORE INTO account(id, login, banned) VALUES(?, ?, ?)")) {
      ps.setInt(1, accId);
      ps.setString(2, "login_" + accId);
      ps.setInt(3, banned);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO game_character(id, account_id, slot_index, name, delete_at) VALUES(?, ?, ?, ?, ?)")) {
      ps.setInt(1, charId);
      ps.setInt(2, accId);
      ps.setInt(3, charId);
      ps.setString(4, name);
      ps.setString(5, deleteAt);
      ps.executeUpdate();
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static byte[] pageBody(int pageIndex, int pageCount) {
    return new PacketWriter().u32(pageIndex).u32(pageCount).toByteArray();
  }

  private static byte[] contribBody(int type, int pageIndex, int pageCount) {
    return new PacketWriter().u32(type).u32(pageIndex).u32(pageCount).toByteArray();
  }

  private static void deleteRecursive(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    } catch (Exception ignored) {
      // Best-effort cleanup of temp directory.
    }
  }
}
