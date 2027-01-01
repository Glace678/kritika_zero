// 【模块职责】定向回归验证 8 条 DPS/骑士团榜单拆分映射、SQL 分页、周期归档与战斗上报委托写入。
// 【上游入口与下游输出】直接调用 RankingPersistenceService 与 P12BinaryWireCodec，使用临时 SQLite 数据库。
// 【线程模型与不变量】单线程独立临时库，验证空库零假数据、归档幂等冻结、阈值校验与节流约束。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 RankingPersistenceService 路由或归档契约后运行本回归。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyTimer;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;

public final class DpsKnightsRankingArchiveRegression {
  private static int assertions;

  private DpsKnightsRankingArchiveRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("dps-knights-archive-reg-");
    Path dbPath = tempDir.resolve("ranking_split.db");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyEmptyBoardsHonestZero(dao);
      seedMultiClassStageAndKirenos(dao);
      verifyNormalDpsRoutes(dao);
      verifyStageDpsRoutes(dao);
      verifyKirenosRoutes(dao);
      verifyArchiveAndPastRoutes(dao);
      verifyCombatReportDelegation(dao);
      verifyProductionUplinkAndDailyArchiveE2E(db, dao);
      verifyConcurrentThrottleSafety(dao);
      verifyMultiCharUplinkTop2AndKirenosClaimE2E();
      verifyCashShopVipRankingWriteChainE2E();
      System.out.println("{\"dpsKnightsArchiveAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      RankingPersistenceService.resetCombatReportThrottleForTest();
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyEmptyBoardsHonestZero(P12WaveStateDao dao) {
    Map<String, Object> pastEmpty = dispatchAndEncode(
        dao, 1001, RankingPersistenceService.OP_PAST_DPS, new byte[0]);
    check(Long.valueOf(0L).equals(pastEmpty.get("MaxPage")), "empty past dps maxPage=0");
    check(arraySize(pastEmpty.get("Ranks")) == 0, "empty past dps ranks=0");

    Map<String, Object> kirenosPastEmpty = dispatchAndEncode(
        dao, 1001, RankingPersistenceService.OP_KIRENOS_PAST, new byte[0]);
    check(Long.valueOf(0L).equals(kirenosPastEmpty.get("MaxPage")), "empty kirenos past maxPage=0");
    check(arraySize(kirenosPastEmpty.get("Ranks")) == 0, "empty kirenos past ranks=0");

    byte[] stageBody = new PacketWriter()
        .u32(0)
        .bytes(RoleListBuilder.wstr("EMPTY_STAGE"))
        .u32(1)
        .toByteArray();
    Map<String, Object> stageEmpty = dispatchAndEncode(
        dao, 1001, RankingPersistenceService.OP_TOP100_DPS_STAGE, stageBody);
    check(Long.valueOf(0L).equals(stageEmpty.get("PageIndex")), "empty stage pageIndex=0");
    check(Long.valueOf(0L).equals(stageEmpty.get("PageCount")), "empty stage pageCount=0");
    check(Long.valueOf(0L).equals(stageEmpty.get("DpsInStage")), "empty stage dpsInStage=0");
    check(arraySize(stageEmpty.get("RankList")) == 0, "empty stage rankList=0");
  }

  private static void seedMultiClassStageAndKirenos(P12WaveStateDao dao) {
    // 15 GLOBAL rows: 9 class=1, 6 class=2 -> all classes: 2 pages (10 + 5)
    for (int i = 0; i < 15; i++) {
      int cls = (i % 5 < 3) ? 1 : 2;
      RankingPersistenceService.recordDps(
          dao, 1001 + i, "GlobalHero" + i, cls, 70 + (i % 5),
          RankingPersistenceService.STAGE_GROUP_GLOBAL, "GuildG" + (i % 3),
          200_000L - (i * 5_000L), 30_000L + (i * 100L), (i % 2 == 0));
    }
    // 14 DUNGEON_A rows: 12 class=2, 2 class=1 -> class=2 has 2 pages (10 + 2)
    for (int i = 0; i < 14; i++) {
      int cls = i < 12 ? 2 : 1;
      RankingPersistenceService.recordDps(
          dao, 2001 + i, "StageHero" + i, cls, 75,
          "DUNGEON_A", "StageGuild", 500_000L - (i * 10_000L), 25_000L + i, i == 10);
    }
    // 3 DUNGEON_B rows to verify stage isolation
    for (int i = 0; i < 3; i++) {
      RankingPersistenceService.recordDps(
          dao, 2501 + i, "OtherStage" + i, 2, 72,
          "DUNGEON_B", "OtherGuild", 900_000L - (i * 10_000L), 20_000L, true);
    }
    // 13 KIRENOS rows -> 2 pages (10 + 3)
    for (int i = 0; i < 13; i++) {
      RankingPersistenceService.recordDps(
          dao, 3001 + i, "Knight" + i, 3, 80 + i,
          RankingPersistenceService.STAGE_GROUP_KIRENOS, "OrderOfDawn",
          800_000L - (i * 20_000L), 40_000L + i, (i % 3 == 0));
    }
  }

  private static void verifyNormalDpsRoutes(P12WaveStateDao dao) {
    // 0xDBB2: all classes, page 2 -> 5 rows, PageCount=2, self=1001 (rank 1, class 1, overcome=true)
    byte[] topPage2 = new PacketWriter().u32(0).u32(2).toByteArray();
    Map<String, Object> ovTop2 = dispatchAndEncode(
        dao, 1001, RankingPersistenceService.OP_TOP100_DPS, topPage2);
    check(Long.valueOf(2L).equals(ovTop2.get("PageIndex")), "0xDBB2 pageIndex=2");
    check(Long.valueOf(2L).equals(ovTop2.get("PageCount")), "0xDBB2 pageCount=2");
    check(arraySize(ovTop2.get("RankList")) == 5, "0xDBB2 page2 size=5");
    check(elemType16(ovTop2.get("RankList")) == RankingPersistenceService.DPS_RANK_ELEM_TYPE16,
        "0xDBB2 elemType16=26202");
    check(Long.valueOf(1L).equals(ovTop2.get("RankNumber")), "0xDBB2 self rank=1");
    check(Long.valueOf(200_000L).equals(ovTop2.get("Dps")), "0xDBB2 self dps");
    check(Integer.valueOf(0).equals(ovTop2.get("ClassType_1")), "0xDBB2 filter class=0");
    check(Integer.valueOf(1).equals(ovTop2.get("ClassType_8")), "0xDBB2 self class=1");
    check(Boolean.TRUE.equals(ovTop2.get("IsOvercome")), "0xDBB2 self overcome=true");
    check(((Long) ovTop2.get("CreatedDateTime")) > 0L, "0xDBB2 CreatedDateTime ticks > 0");
    check(((Long) ovTop2.get("UpdateDateTime")) > 0L, "0xDBB2 UpdateDateTime ticks > 0");

    // 0x0492: class=2 filter -> 6 rows, PageCount=1, self=1004 (2nd class=2 row: i=3,4 -> i=4 is rank 2)
    byte[] myClass2 = new PacketWriter().u32(2).toByteArray();
    Map<String, Object> ovMy = dispatchAndEncode(
        dao, 1005, RankingPersistenceService.OP_MY_DPS, myClass2);
    check(Long.valueOf(6L).equals(ovMy.get("TotalCount")), "0x0492 class=2 total=6");
    check(Long.valueOf(1L).equals(ovMy.get("PageCount")), "0x0492 class=2 pageCount=1");
    check(arraySize(ovMy.get("RankList")) == 6, "0x0492 class=2 list size=6");
    check(Long.valueOf(2L).equals(ovMy.get("RankNumber")), "0x0492 class=2 self rank=2");
    check(Integer.valueOf(2).equals(ovMy.get("ClassType_1")), "0x0492 filter class=2");
    check(Integer.valueOf(2).equals(ovMy.get("ClassType_8")), "0x0492 self class=2");
    check(((Long) ovMy.get("CreatedDateTime")) > 0L, "0x0492 CreatedDateTime > 0");
  }

  private static void verifyStageDpsRoutes(P12WaveStateDao dao) {
    // 0x26F3: class=2, stage=DUNGEON_A, page=2 -> 12 rows total, page2 has 2 rows
    byte[] reqTopStage = new PacketWriter()
        .u32(2)
        .bytes(RoleListBuilder.wstr("DUNGEON_A"))
        .u32(2)
        .toByteArray();
    Map<String, Object> ovTop = dispatchAndEncode(
        dao, 2011, RankingPersistenceService.OP_TOP100_DPS_STAGE, reqTopStage);
    check(Long.valueOf(12L).equals(ovTop.get("TotalCount")), "0x26F3 DUNGEON_A class=2 total=12");
    check(Long.valueOf(2L).equals(ovTop.get("PageIndex")), "0x26F3 pageIndex=2");
    check(Long.valueOf(2L).equals(ovTop.get("PageCount")), "0x26F3 pageCount=2");
    check(arraySize(ovTop.get("RankList")) == 2, "0x26F3 page2 size=2");
    check(elemType16(ovTop.get("RankList")) == RankingPersistenceService.STAGE_DPS_RANK_ELEM_TYPE16,
        "0x26F3 elemType16=21824");
    check("DUNGEON_A".equals(ovTop.get("StageGroupId_2")), "0x26F3 filter stageGroupId");
    check("DUNGEON_A".equals(ovTop.get("StageGroupId_9")), "0x26F3 myInfo stageGroupId");
    check(Long.valueOf(11L).equals(ovTop.get("RankNumber")), "0x26F3 self rank=11");
    check(Long.valueOf(400_000L).equals(ovTop.get("DpsInStage")), "0x26F3 DpsInStage exact");
    check(Boolean.TRUE.equals(ovTop.get("IsOvercome")), "0x26F3 IsOvercome=true");
    check(((Long) ovTop.get("UpdateDateTime")) > 0L, "0x26F3 UpdateDateTime > 0");

    // 0x21C4: class=2, stage=DUNGEON_A, no page -> auto-centers on self (rank 11 -> page 2, 2 rows)
    byte[] reqMyStage = new PacketWriter()
        .u32(2)
        .bytes(RoleListBuilder.wstr("DUNGEON_A"))
        .toByteArray();
    Map<String, Object> ovMy = dispatchAndEncode(
        dao, 2011, RankingPersistenceService.OP_MY_DPS_STAGE, reqMyStage);
    check(Long.valueOf(2L).equals(ovMy.get("PageIndex")), "0x21C4 centers on page 2");
    check(arraySize(ovMy.get("RankList")) == 2, "0x21C4 page2 size=2");
    check(Long.valueOf(400_000L).equals(ovMy.get("DpsInStage")), "0x21C4 DpsInStage exact");
    check(Boolean.TRUE.equals(ovMy.get("IsOvercome")), "0x21C4 IsOvercome=true");
  }

  private static void verifyKirenosRoutes(P12WaveStateDao dao) {
    // 0x9F43: page 2 -> 13 rows total, page2 has 3 rows, self=3001 (rank 1, level=80, dps=800000, overcome=true)
    byte[] reqTop = new PacketWriter().u32(2).toByteArray();
    Map<String, Object> ovTop = dispatchAndEncode(
        dao, 3001, RankingPersistenceService.OP_KIRENOS_TOP100, reqTop);
    check(Long.valueOf(13L).equals(ovTop.get("TotalCount")), "0x9F43 total=13");
    check(Long.valueOf(2L).equals(ovTop.get("PageIndex")), "0x9F43 pageIndex=2");
    check(Long.valueOf(2L).equals(ovTop.get("PageCount")), "0x9F43 pageCount=2");
    check(arraySize(ovTop.get("RankList")) == 3, "0x9F43 page2 size=3");
    check(Long.valueOf(80L).equals(ovTop.get("KnightsLevel")), "0x9F43 KnightsLevel=80");
    check(Long.valueOf(800_000L).equals(ovTop.get("KnightsDps")), "0x9F43 KnightsDps=800000");
    check(((Long) ovTop.get("DpsUpdatedDateTime")) > 0L, "0x9F43 DpsUpdatedDateTime > 0");
    check(((Long) ovTop.get("UpdateDateTime")) > 0L, "0x9F43 UpdateDateTime > 0");
    check(Boolean.TRUE.equals(ovTop.get("IsOvercome")), "0x9F43 IsOvercome=true");
    check("OrderOfDawn".equals(ovTop.get("GuildName")), "0x9F43 GuildName exact");

    // 0xA521: self=3013 (rank 13, page 2, level=92, dps=560000, overcome=true)
    Map<String, Object> ovMy = dispatchAndEncode(
        dao, 3013, RankingPersistenceService.OP_KIRENOS_MY, new byte[0]);
    check(Long.valueOf(13L).equals(ovMy.get("RankNumber")), "0xA521 self rank=13");
    check(Long.valueOf(2L).equals(ovMy.get("PageIndex")), "0xA521 centers on page 2");
    check(arraySize(ovMy.get("RankList")) == 3, "0xA521 page2 size=3");
    check(Long.valueOf(92L).equals(ovMy.get("KnightsLevel")), "0xA521 KnightsLevel=92");
    check(Long.valueOf(560_000L).equals(ovMy.get("KnightsDps")), "0xA521 KnightsDps=560000");
    check(((Long) ovMy.get("DpsUpdatedDateTime")) > 0L, "0xA521 DpsUpdatedDateTime > 0");
    check(Boolean.TRUE.equals(ovMy.get("IsOvercome")), "0xA521 IsOvercome=true");
  }

  private static void verifyArchiveAndPastRoutes(P12WaveStateDao dao) {
    // Reject archiving into CURRENT
    check(RankingPersistenceService.archiveCurrentSeason(dao, "CURRENT") == 0,
        "archive into CURRENT rejected");
    int archived = RankingPersistenceService.archiveCurrentSeason(dao, "2026-W52");
    check(archived == 45, "archived all 45 CURRENT rows (15+14+3+13), got " + archived);
    int idempotent = RankingPersistenceService.archiveCurrentSeason(dao, "2026-W52");
    check(idempotent == 0, "repeat archiveCurrentSeason is idempotent");
    List<String> seasons = RankingPersistenceService.listArchivedSeasons(dao);
    check(seasons.size() == 1 && "2026-W52".equals(seasons.get(0)), "listArchivedSeasons exact");

    // Mutate CURRENT after archive: archived snapshot must remain frozen
    RankingPersistenceService.recordDps(
        dao, 9999, "PostArchive", 1, 99, RankingPersistenceService.STAGE_GROUP_GLOBAL,
        "NewGuild", 9_999_999L, 1000L, true);

    // 0xEDAE: query archived 2026-W52 page 2 -> 15 rows -> MaxPage=2, page 2 has 5 rows
    byte[] pastDpsReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("2026-W52"))
        .u32(2)
        .toByteArray();
    Map<String, Object> ovPastDps = dispatchAndEncode(
        dao, 1001, RankingPersistenceService.OP_PAST_DPS, pastDpsReq);
    check(Long.valueOf(2L).equals(ovPastDps.get("MaxPage")), "0xEDAE 2026-W52 MaxPage=2");
    check(Long.valueOf(15L).equals(ovPastDps.get("TotalCount")), "0xEDAE frozen at 15 rows");
    check(arraySize(ovPastDps.get("Ranks")) == 5, "0xEDAE page2 size=5");

    // 0xB8FA: query archived 2026-W52 page 2 -> 13 rows -> MaxPage=2, page 2 has 3 rows
    byte[] pastKirenosReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("2026-W52"))
        .u32(2)
        .toByteArray();
    Map<String, Object> ovPastKirenos = dispatchAndEncode(
        dao, 3001, RankingPersistenceService.OP_KIRENOS_PAST, pastKirenosReq);
    check(Long.valueOf(2L).equals(ovPastKirenos.get("MaxPage")), "0xB8FA 2026-W52 MaxPage=2");
    check(Long.valueOf(13L).equals(ovPastKirenos.get("TotalCount")), "0xB8FA frozen at 13 rows");
    check(arraySize(ovPastKirenos.get("Ranks")) == 3, "0xB8FA page2 size=3");

    // Unarchived season & CURRENT must return empty + MaxPage=0
    byte[] missingReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("2026-W99"))
        .u32(1)
        .toByteArray();
    Map<String, Object> ovMissing = dispatchAndEncode(
        dao, 1001, RankingPersistenceService.OP_PAST_DPS, missingReq);
    check(Long.valueOf(0L).equals(ovMissing.get("MaxPage")), "unarchived season MaxPage=0");
    check(arraySize(ovMissing.get("Ranks")) == 0, "unarchived season Ranks empty");

    byte[] currentReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("CURRENT"))
        .u32(1)
        .toByteArray();
    Map<String, Object> ovCurrentRejected = dispatchAndEncode(
        dao, 3001, RankingPersistenceService.OP_KIRENOS_PAST, currentReq);
    check(Long.valueOf(0L).equals(ovCurrentRejected.get("MaxPage")), "past route rejects CURRENT");
    check(arraySize(ovCurrentRejected.get("Ranks")) == 0, "past route CURRENT returns empty");
  }

  private static void verifyCombatReportDelegation(P12WaveStateDao dao) throws Exception {
    RankingPersistenceService.resetCombatReportThrottleForTest();
    try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, name TEXT, class_id INTEGER, level INTEGER)");
      stmt.execute("CREATE TABLE IF NOT EXISTS game_guild ("
          + "id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS guild_member ("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
      stmt.execute("INSERT OR REPLACE INTO game_character VALUES(7701,'BladeRunner',4,85)");
      stmt.execute("INSERT OR REPLACE INTO game_guild VALUES(77,'CrimsonVanguard',10,'Leader')");
      stmt.execute("INSERT OR REPLACE INTO guild_member VALUES(7701,77)");
    }

    // Illegal bounds rejected
    check(!RankingPersistenceService.recordDpsFromCombatReport(
        dao, null, 7701, "COMBAT_TEST", 0L, 10_000L, false, 1_000_000L, 1_000L), "zero dps rejected");
    check(!RankingPersistenceService.recordDpsFromCombatReport(
        dao, null, 7701, "COMBAT_TEST", Long.MAX_VALUE, 10_000L, false, 1_000_000L, 1_000L), "overflow dps rejected");
    check(!RankingPersistenceService.recordDpsFromCombatReport(
        dao, null, 7701, "BAD STAGE!", 50_000L, 10_000L, false, 1_000_000L, 1_000L), "bad stage rejected");
    check(!RankingPersistenceService.recordDpsFromCombatReport(
        dao, null, 0, "COMBAT_TEST", 50_000L, 10_000L, false, 1_000_000L, 1_000L), "zero charId rejected");

    // Valid first write
    check(RankingPersistenceService.recordDpsFromCombatReport(
        dao, null, 7701, "COMBAT_TEST", 120_000L, 45_000L, false, 2_000_000L, 1_000L), "first write accepted");

    // Throttled within 1000ms window
    check(!RankingPersistenceService.recordDpsFromCombatReport(
        dao, null, 7701, "COMBAT_TEST", 150_000L, 30_000L, true, 2_000_500L, 1_000L), "throttled within window");

    // Lower DPS after throttle window does NOT overwrite higher DPS
    check(RankingPersistenceService.recordDpsFromCombatReport(
        dao, null, 7701, "COMBAT_TEST", 80_000L, 10_000L, true, 2_002_000L, 1_000L), "lower dps evaluated");
    var afterLower = RankingPersistenceService.dpsLeaderboard(dao, "COMBAT_TEST", 10);
    check(afterLower.size() == 1 && afterLower.get(0).dps() == 120_000L
        && afterLower.get(0).clearTimeMs() == 45_000L
        && !afterLower.get(0).overcome()
        && "BladeRunner".equals(afterLower.get(0).playerName())
        && afterLower.get(0).classType() == 4
        && afterLower.get(0).level() == 85
        && "CrimsonVanguard".equals(afterLower.get(0).guildName()),
        "lower dps preserved higher record and resolved character/guild meta");

    // Equal DPS with shorter positive clear_time_ms wins
    check(RankingPersistenceService.recordDpsFromCombatReport(
        dao, null, 7701, "COMBAT_TEST", 120_000L, 28_000L, true, 2_004_000L, 1_000L), "faster tie accepted");
    var afterTie = RankingPersistenceService.dpsLeaderboard(dao, "COMBAT_TEST", 10);
    check(afterTie.size() == 1 && afterTie.get(0).dps() == 120_000L
        && afterTie.get(0).clearTimeMs() == 28_000L && afterTie.get(0).overcome(),
        "tie-breaker faster clear_time_ms won");

    // Equal DPS with zero clear_time_ms does NOT overwrite positive clear_time_ms
    check(RankingPersistenceService.recordDpsFromCombatReport(
        dao, null, 7701, "COMBAT_TEST", 120_000L, 0L, false, 2_006_000L, 1_000L), "zero clear time evaluated");
    var afterZeroTime = RankingPersistenceService.dpsLeaderboard(dao, "COMBAT_TEST", 10);
    check(afterZeroTime.get(0).clearTimeMs() == 28_000L && afterZeroTime.get(0).overcome(),
        "zero clear_time_ms did not overwrite positive clear_time_ms");
  }

  private static void verifyProductionUplinkAndDailyArchiveE2E(Database db, P12WaveStateDao dao)
      throws Exception {
    RankingPersistenceService.resetCombatReportThrottleForTest();
    try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
      stmt.execute("INSERT OR REPLACE INTO game_character VALUES(8801,'UplinkHero',2,88)");
      stmt.execute("INSERT OR REPLACE INTO game_character VALUES(8802,'KnightUplink',3,90)");
    }

    // 1. Normal stage OP_UPDATE_DPS -> populates both GLOBAL (0xDBB2/0x0492) and stage (0x26F3/0x21C4)
    Session normalSession = new Session("dps-e2e-normal", null, null);
    normalSession.characterId(8801);
    normalSession.account("UplinkHero");
    normalSession.currentStage("STAGE_E2E_01");
    normalSession.dungeonDifficulty(5);
    byte[] normalBody = new PacketWriter()
        .u64(3_500_000L)
        .u32(Float.floatToRawIntBits(10.0F))
        .toByteArray();
    check(
        P12CombatReports.handle(db, normalSession, new Packet(P12CombatReports.OP_UPDATE_DPS, normalBody), null, null),
        "OP_UPDATE_DPS normal stage handled");

    Map<String, Object> globalMy = dispatchAndEncode(
        dao, 8801, RankingPersistenceService.OP_MY_DPS, new PacketWriter().u32(0).toByteArray());
    check(Long.valueOf(350_000L).equals(globalMy.get("Dps"))
        && ((Long) globalMy.get("RankNumber")) > 0L,
        "0x0492 reflects OP_UPDATE_DPS GLOBAL write");

    byte[] stageReq = new PacketWriter()
        .u32(0)
        .bytes(RoleListBuilder.wstr("STAGE_E2E_01"))
        .u32(1)
        .toByteArray();
    Map<String, Object> stageTop = dispatchAndEncode(
        dao, 8801, RankingPersistenceService.OP_TOP100_DPS_STAGE, stageReq);
    check(arraySize(stageTop.get("RankList")) == 1
        && Long.valueOf(350_000L).equals(stageTop.get("DpsInStage")),
        "0x26F3 reflects OP_UPDATE_DPS single-stage write");

    // 2. Kirenos stage OP_UPDATE_DPS -> populates KIRENOS (0x9F43/0xA521)
    Session kirenosSession = new Session("dps-e2e-kirenos", null, null);
    kirenosSession.characterId(8802);
    kirenosSession.account("KnightUplink");
    kirenosSession.currentStage("Kirenos_Trial_01");
    kirenosSession.dungeonDifficulty(4);
    byte[] kirenosBody = new PacketWriter()
        .u64(9_500_000L)
        .u32(Float.floatToRawIntBits(10.0F))
        .toByteArray();
    check(
        P12CombatReports.handle(db, kirenosSession, new Packet(P12CombatReports.OP_UPDATE_DPS, kirenosBody), null, null),
        "OP_UPDATE_DPS kirenos stage handled");

    Map<String, Object> kirenosMy = dispatchAndEncode(
        dao, 8802, RankingPersistenceService.OP_KIRENOS_MY, new byte[0]);
    check(Long.valueOf(950_000L).equals(kirenosMy.get("KnightsDps"))
        && Long.valueOf(1L).equals(kirenosMy.get("RankNumber")),
        "0xA521 reflects OP_UPDATE_DPS KIRENOS write at rank 1");

    // 3. Weekly archive via DailyTimer -> readable via 0xEDAE and 0xB8FA
    int archived = DailyTimer.archiveSeasonForBusinessDay(db, LocalDate.of(2026, 12, 20));
    check(archived > 0, "DailyTimer.archiveSeasonForBusinessDay archived CURRENT rows");
    byte[] pastReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("2026-W51"))
        .u32(1)
        .toByteArray();
    Map<String, Object> pastGlobal = dispatchAndEncode(
        dao, 8801, RankingPersistenceService.OP_PAST_DPS, pastReq);
    check(arraySize(pastGlobal.get("Ranks")) > 0, "0xEDAE reads DailyTimer archived 2026-W51");
    Map<String, Object> pastKirenos = dispatchAndEncode(
        dao, 8802, RankingPersistenceService.OP_KIRENOS_PAST, pastReq);
    check(arraySize(pastKirenos.get("Ranks")) > 0, "0xB8FA reads DailyTimer archived 2026-W51");
  }

  private static void verifyConcurrentThrottleSafety(P12WaveStateDao dao) throws Exception {
    RankingPersistenceService.resetCombatReportThrottleForTest();
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    AtomicInteger accepted = new AtomicInteger();
    AtomicInteger errors = new AtomicInteger();
    for (int i = 0; i < threads; i++) {
      final long dps = 50_000L + i * 1_000L;
      pool.submit(() -> {
        try {
          start.await();
          if (RankingPersistenceService.recordDpsFromCombatReport(
              dao, null, 7701, "CONCURRENT_STAGE", dps, 15_000L, false, 9_000_000L, 1_000L)) {
            accepted.incrementAndGet();
          }
        } catch (Throwable ex) {
          errors.incrementAndGet();
        } finally {
          done.countDown();
        }
      });
    }
    start.countDown();
    done.await();
    pool.shutdownNow();
    check(errors.get() == 0, "concurrent combat report throttle throws zero exceptions");
    check(accepted.get() == 1, "concurrent combat report throttle allows exactly 1 write, got " + accepted.get());
  }

  private static void verifyMultiCharUplinkTop2AndKirenosClaimE2E() throws Exception {
    RankingPersistenceService.resetCombatReportThrottleForTest();
    Path tempDir = Files.createTempDirectory("dps-multi-e2e-");
    Path dbPath = tempDir.resolve("multi_e2e.db");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE IF NOT EXISTS game_character ("
            + "id INTEGER PRIMARY KEY, name TEXT, class_id INTEGER, level INTEGER,"
            + " gold INTEGER DEFAULT 0, delete_at TEXT)");
        stmt.execute("CREATE TABLE IF NOT EXISTS game_guild ("
            + "id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
        stmt.execute("CREATE TABLE IF NOT EXISTS guild_member ("
            + "character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
        for (int i = 1; i <= 12; i++) {
          stmt.execute("INSERT OR REPLACE INTO game_character VALUES("
              + (5000 + i) + ",'MultiHero" + i + "'," + ((i % 2) + 1) + ",80,1000,NULL)");
        }
        stmt.execute("INSERT OR REPLACE INTO game_character VALUES(6001,'KnightAlpha',3,90,1000,NULL)");
        stmt.execute("INSERT OR REPLACE INTO game_character VALUES(6002,'KnightBeta',3,88,1000,NULL)");
      }

      // 12 characters report OP_UPDATE_DPS on STAGE_MULTI_01:
      // char 5001: 600_000 DPS in 20s; char 5002: tied 600_000 DPS in 10s (faster clearTimeMs -> rank 1!)
      sendDpsUplink(db, 5001, "MultiHero1", "STAGE_MULTI_01", 4, 12_000_000L, 20.0F);
      sendDpsUplink(db, 5002, "MultiHero2", "STAGE_MULTI_01", 5, 6_000_000L, 10.0F);
      for (int i = 3; i <= 12; i++) {
        long dps = 500_000L - (i * 10_000L);
        sendDpsUplink(db, 5000 + i, "MultiHero" + i, "STAGE_MULTI_01", 2, dps * 10L, 10.0F);
      }
      // Out-of-bounds DPS (0 and Long.MAX_VALUE) must be rejected without corrupting leaderboard
      sendDpsUplink(db, 5012, "MultiHero12", "STAGE_MULTI_01", 5, 0L, 10.0F);
      sendDpsUplink(db, 5012, "MultiHero12", "STAGE_MULTI_01", 5, Long.MAX_VALUE, 1.0F);

      // 0xA135 top-2 pair: MultiHero2 (faster tie) then MultiHero1
      var top2 = RankingPersistenceService.queryWeeklyDpsTopRankerPair(db);
      check("MultiHero2".equals(top2.first()) && "MultiHero1".equals(top2.second()),
          "0xA135 reflects OP_UPDATE_DPS top-2 tie-break order: " + top2);

      // 0xDBB2 out-of-range page (99) clamps to PageCount=2 with 2 remaining rows; self=5012 rank=12
      Map<String, Object> clampedTop = dispatchAndEncode(
          dao, 5012, RankingPersistenceService.OP_TOP100_DPS,
          new PacketWriter().u32(0).u32(99).toByteArray());
      check(Long.valueOf(2L).equals(clampedTop.get("PageCount")), "0xDBB2 multi pageCount=2");
      check(Long.valueOf(2L).equals(clampedTop.get("PageIndex")), "0xDBB2 page 99 clamped to 2");
      check(arraySize(clampedTop.get("RankList")) == 2, "0xDBB2 clamped page 2 has 2 rows");
      check(Long.valueOf(12L).equals(clampedTop.get("RankNumber")), "0xDBB2 self highlight rank=12");

      // 0x0492 self auto-center for char 5011 (rank 11 -> page 2)
      Map<String, Object> myGlobal = dispatchAndEncode(
          dao, 5011, RankingPersistenceService.OP_MY_DPS, new PacketWriter().u32(0).toByteArray());
      check(Long.valueOf(11L).equals(myGlobal.get("RankNumber"))
          && Long.valueOf(2L).equals(myGlobal.get("PageIndex")),
          "0x0492 auto-centers char 5011 on page 2 at rank 11");

      // 0x26F3 & 0x21C4 single-stage pagination and self-center
      byte[] stageTopReq = new PacketWriter()
          .u32(0).bytes(RoleListBuilder.wstr("STAGE_MULTI_01")).u32(99).toByteArray();
      Map<String, Object> stageClamped = dispatchAndEncode(
          dao, 5002, RankingPersistenceService.OP_TOP100_DPS_STAGE, stageTopReq);
      check(Long.valueOf(2L).equals(stageClamped.get("PageIndex"))
          && Long.valueOf(1L).equals(stageClamped.get("RankNumber")),
          "0x26F3 clamps page 99 to 2 and highlights faster tie-break rank 1");

      byte[] stageMyReq = new PacketWriter()
          .u32(0).bytes(RoleListBuilder.wstr("STAGE_MULTI_01")).toByteArray();
      Map<String, Object> stageMy = dispatchAndEncode(
          dao, 5012, RankingPersistenceService.OP_MY_DPS_STAGE, stageMyReq);
      check(Long.valueOf(12L).equals(stageMy.get("RankNumber"))
          && Long.valueOf(2L).equals(stageMy.get("PageIndex")),
          "0x21C4 auto-centers char 5012 on page 2 at rank 12");

      // Kirenos OP_UPDATE_DPS for 2 knights -> 0x9F43 / 0xA521
      sendDpsUplink(db, 6001, "KnightAlpha", "Kirenos_Arena_01", 5, 8_000_000L, 10.0F);
      sendDpsUplink(db, 6002, "KnightBeta", "Kirenos_Arena_01", 4, 5_000_000L, 10.0F);
      Map<String, Object> kTop = dispatchAndEncode(
          dao, 6001, RankingPersistenceService.OP_KIRENOS_TOP100, new PacketWriter().u32(1).toByteArray());
      check(arraySize(kTop.get("RankList")) == 2 && Long.valueOf(1L).equals(kTop.get("RankNumber")),
          "0x9F43 reflects 2 Kirenos uplinks with rank 1 highlight");

      // Weekly archive via DailyTimer -> 0xEDAE, 0xB8FA, and 0x9914 atomic idempotent claim
      int archived = DailyTimer.archiveSeasonForBusinessDay(db, LocalDate.of(2026, 12, 27));
      check(archived == 26, "DailyTimer archived 12 GLOBAL + 12 STAGE + 2 KIRENOS = 26, got " + archived);
      byte[] seasonReq = new PacketWriter().bytes(RoleListBuilder.wstr("2026-W52")).u32(1).toByteArray();
      Map<String, Object> pastGlobal = dispatchAndEncode(
          dao, 5002, RankingPersistenceService.OP_PAST_DPS, seasonReq);
      check(Long.valueOf(12L).equals(pastGlobal.get("TotalCount")), "0xEDAE 2026-W52 has 12 rows");
      Map<String, Object> pastKirenos = dispatchAndEncode(
          dao, 6001, RankingPersistenceService.OP_KIRENOS_PAST, seasonReq);
      check(Long.valueOf(2L).equals(pastKirenos.get("TotalCount")), "0xB8FA 2026-W52 has 2 rows");

      Map<String, Object> claim1 = dispatchAndEncode(
          dao, 6001, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
      check(Integer.valueOf(0).equals(claim1.get("Result")), "0x9914 Kirenos rank-1 first claim succeeds");
      check(readCharGold(db, 6001) == 1000L + RankingPersistenceService.KIRENOS_REWARD_GOLD_RANK_1,
          "0x9914 credited default tier rank-1 gold (+500000)");
      Map<String, Object> claimDup = dispatchAndEncode(
          dao, 6001, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
      check(Integer.valueOf(4).equals(claimDup.get("Result")), "0x9914 duplicate claim rejected (Result=4)");
      check(readCharGold(db, 6001) == 1000L + RankingPersistenceService.KIRENOS_REWARD_GOLD_RANK_1,
          "0x9914 duplicate claim did not double-credit gold");
      Map<String, Object> nonKirenosClaim = dispatchAndEncode(
          dao, 5002, RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
      check(Integer.valueOf(3).equals(nonKirenosClaim.get("Result")),
          "0x9914 GLOBAL-only player rejected (Result=3)");
    } finally {
      RankingPersistenceService.resetCombatReportThrottleForTest();
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyCashShopVipRankingWriteChainE2E() throws Exception {
    Path tempDir = Files.createTempDirectory("vip-cash-e2e-");
    Path dbPath = tempDir.resolve("vip_cash.db");
    Database db = new Database(dbPath.toString());
    try {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE IF NOT EXISTS cash_product("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, product_id TEXT NOT NULL UNIQUE,"
            + " source TEXT NOT NULL DEFAULT 'CashOptionTable', cash_option_id TEXT,"
            + " item_row_id INTEGER NOT NULL, item_id TEXT,"
            + " category TEXT NOT NULL DEFAULT 'AVATAR', sub_category TEXT NOT NULL DEFAULT '',"
            + " item_count INTEGER NOT NULL DEFAULT 1,"
            + " price_point INTEGER NOT NULL DEFAULT 1, discount_price INTEGER NOT NULL DEFAULT 0,"
            + " on_shelf INTEGER NOT NULL DEFAULT 1, purchase_limit INTEGER NOT NULL DEFAULT 0,"
            + " account_max_quantity INTEGER NOT NULL DEFAULT 0, usable_class INTEGER NOT NULL DEFAULT 0,"
            + " product_type INTEGER NOT NULL DEFAULT 1, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
            + " is_gold_usable INTEGER NOT NULL DEFAULT 0,"
            + " purchase_interval INTEGER NOT NULL DEFAULT 0, sale_period_start TEXT DEFAULT '',"
            + " sale_period_end TEXT DEFAULT '', limit_product_count INTEGER NOT NULL DEFAULT 0,"
            + " sold_count INTEGER NOT NULL DEFAULT 0, limit_week TEXT DEFAULT '',"
            + " limit_time TEXT DEFAULT '', is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
            + " featured INTEGER NOT NULL DEFAULT 0, memo TEXT DEFAULT '', sort INTEGER NOT NULL DEFAULT 0)");
        stmt.execute("CREATE TABLE IF NOT EXISTS character_cash_storage("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " item_row_id INTEGER NOT NULL, item_id TEXT, product_id TEXT,"
            + " status TEXT NOT NULL DEFAULT 'STORED', purchased_at TEXT DEFAULT CURRENT_TIMESTAMP,"
            + " claimed_at TEXT, tab TEXT NOT NULL DEFAULT 'PURCHASE',"
            + " slot_index INTEGER NOT NULL DEFAULT -1, stack_count INTEGER NOT NULL DEFAULT 1)");
        stmt.execute("CREATE TABLE IF NOT EXISTS cash_purchase_log("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL,"
            + " character_id INTEGER NOT NULL, product_id TEXT NOT NULL,"
            + " price_point INTEGER NOT NULL, cash_point_after INTEGER NOT NULL,"
            + " result TEXT NOT NULL, at TEXT DEFAULT CURRENT_TIMESTAMP)");
        stmt.execute("INSERT OR REPLACE INTO account(id,login,password_hash,cash_point) "
            + "VALUES(9001,'vip_acc_a','hash',2000)");
        stmt.execute("INSERT OR REPLACE INTO account(id,login,password_hash,cash_point) "
            + "VALUES(9002,'vip_acc_b','hash',4000)");
        stmt.execute("INSERT OR REPLACE INTO account(id,login,password_hash,cash_point) "
            + "VALUES(9003,'vip_acc_c','hash',5000)");
        stmt.execute("INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(9101,9001,0,'VipBuyerA',1,70,0)");
        stmt.execute("INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(9102,9002,0,'VipBuyerB',2,75,0)");
        stmt.execute("INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(9103,9003,0,'VipBuyerC',3,80,0)");
        stmt.execute("INSERT OR REPLACE INTO cash_product("
            + "product_id,item_row_id,item_id,category,price_point,on_shelf,purchase_limit,memo) "
            + "VALUES('PROD_VIP_1200',10001,'ITEM_VIP_1200','AVATAR',1200,1,0,'')");
        stmt.execute("INSERT OR REPLACE INTO cash_product("
            + "product_id,item_row_id,item_id,category,price_point,on_shelf,purchase_limit,memo) "
            + "VALUES('PROD_VIP_3500',10002,'ITEM_VIP_3500','AVATAR',3500,1,0,'')");
        stmt.execute("INSERT OR REPLACE INTO cash_product("
            + "product_id,item_row_id,item_id,category,price_point,on_shelf,purchase_limit,memo) "
            + "VALUES('entitlement_player_slot',10003,'ITEM_SLOT','AVATAR',2600,1,0,'premium_player_slot')");
      }

      FeatureDb featureDb = new FeatureDb(db);
      FeatureService service = new FeatureService(featureDb);

      // 1. Committed FeatureService.purchase -> FeatureLedger.purchase writes VIP ranking (1200)
      FeatureService.Result okA = service.purchase(9001L, 9101L, "PROD_VIP_1200");
      check(okA.ok(), "FeatureService.purchase succeeded for VipBuyerA: " + okA.code() + " " + okA.message());

      // Failed purchase (insufficient cash: 800 remaining < 3500) must NOT write to VIP board
      FeatureService.Result failA = service.purchase(9001L, 9101L, "PROD_VIP_3500");
      check(!failA.ok(), "Insufficient cash purchase failed as expected");

      Map<String, Object> vipAfterA = dispatchAndEncode(
          dao, 9101, RankingPersistenceService.OP_VIP_RANK, new byte[0]);
      check(Long.valueOf(1L).equals(vipAfterA.get("RankNumber"))
          && "VipBuyerA".equals(vipAfterA.get("PlayerName"))
          && Long.valueOf(1200L).equals(vipAfterA.get("UseCashAmount"))
          && arraySize(vipAfterA.get("TopRanks")) == 1,
          "0x3E93 reflects committed FeatureLedger purchase (1200) and excludes failed purchase");

      // 2. Second character buys 3500 -> becomes rank 1; VipBuyerA shifts to rank 2
      FeatureService.Result okB = service.purchase(9002L, 9102L, "PROD_VIP_3500");
      check(okB.ok(), "FeatureService.purchase succeeded for VipBuyerB (3500)");

      Map<String, Object> vipForB = dispatchAndEncode(
          dao, 9102, RankingPersistenceService.OP_VIP_RANK, new byte[0]);
      check(Long.valueOf(1L).equals(vipForB.get("RankNumber"))
          && "VipBuyerB".equals(vipForB.get("PlayerName"))
          && Long.valueOf(3500L).equals(vipForB.get("UseCashAmount"))
          && arraySize(vipForB.get("TopRanks")) == 2,
          "0x3E93 ranks VipBuyerB at #1 with 3500");

      Map<String, Object> vipForA2 = dispatchAndEncode(
          dao, 9101, RankingPersistenceService.OP_VIP_RANK, new byte[0]);
      check(Long.valueOf(2L).equals(vipForA2.get("RankNumber"))
          && Long.valueOf(1200L).equals(vipForA2.get("UseCashAmount")),
          "0x3E93 self-rank highlights VipBuyerA at #2");

      // 3. P12CashShop entitlement purchase (0x0040 OP_CASHSHOP_ADD_PLAYER_SLOT -> 2600 cash)
      try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
        stmt.execute("UPDATE cash_product SET product_id='entitlement_"
            + Integer.toHexString(P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT)
            + "' WHERE product_id='entitlement_player_slot'");
      }
      Session sessionC = new Session("vip-e2e-c", null, null);
      sessionC.characterId(9103);
      sessionC.account("vip_acc_c");
      Map<String, Object> entOv = new LinkedHashMap<>();
      P12EconomyService.handleWave2(
          dao, 9103, sessionC, "CashShopSystem",
          new Packet(P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]), entOv);
      check(entOv.get("PremiumPlayerSlot") != null,
          "P12CashShop OP_CASHSHOP_ADD_PLAYER_SLOT committed for VipBuyerC");

      Map<String, Object> vipForC = dispatchAndEncode(
          dao, 9103, RankingPersistenceService.OP_VIP_RANK, new byte[0]);
      check(Long.valueOf(2L).equals(vipForC.get("RankNumber"))
          && "VipBuyerC".equals(vipForC.get("PlayerName"))
          && Long.valueOf(2600L).equals(vipForC.get("UseCashAmount"))
          && arraySize(vipForC.get("TopRanks")) == 3,
          "0x3E93 reflects P12CashShop entitlement cash spend (2600) at #2 between 3500 and 1200");
    } finally {
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void sendDpsUplink(
      Database db, int charId, String name, String stage, int difficulty, long totalDamage, float seconds) {
    Session session = new Session("uplink-" + charId, null, null);
    session.characterId(charId);
    session.account(name);
    session.currentStage(stage);
    session.dungeonDifficulty(difficulty);
    byte[] body = new PacketWriter()
        .u64(totalDamage)
        .u32(Float.floatToRawIntBits(seconds))
        .toByteArray();
    check(P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_UPDATE_DPS, body), null, null),
        "OP_UPDATE_DPS handled for char " + charId);
  }

  private static long readCharGold(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static Map<String, Object> dispatchAndEncode(
      P12WaveStateDao dao, int characterId, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    RankingPersistenceService.handlePacket(dao, characterId, null, new Packet(opcode, body), overrides);
    Packet encoded = P12BinaryWireCodec.encodeReply(P12BinaryWireCodec.route(opcode), overrides);
    check(encoded != null && encoded.body().length > 0, "wire encodeReply succeeded for 0x"
        + Integer.toHexString(opcode));
    return overrides;
  }

  private static int arraySize(Object value) {
    return value instanceof ContainerPayload payload ? payload.arrayItems().size() : -1;
  }

  private static int elemType16(Object value) {
    return value instanceof ContainerPayload payload ? payload.elemType16() : -1;
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }
}
