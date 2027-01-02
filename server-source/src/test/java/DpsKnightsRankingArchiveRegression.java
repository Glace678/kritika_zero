// 【模块职责】定向回归验证 8 条 DPS/骑士团榜单拆分映射、SQL 分页、周期归档与战斗上报委托写入。
// 【上游入口与下游输出】直接调用 RankingPersistenceService 与 P12BinaryWireCodec，使用临时 SQLite 数据库。
// 【线程模型与不变量】单线程独立临时库，验证空库零假数据、归档幂等冻结、阈值校验与节流约束。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 RankingPersistenceService 路由或归档契约后运行本回归。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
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
import org.jfzr.feature.P12CombatReports;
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
      verifyPastIntegerPaginationNoCollision(tempDir);
      verifyCombatReportDelegation(dao);
      verifyProductionUplinkAndDailyArchiveE2E(db, dao);
      verifyConcurrentThrottleSafety(dao);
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

  private static void verifyPastIntegerPaginationNoCollision(Path tempDir) throws Exception {
    Path pageDbPath = tempDir.resolve("past_pagination.db");
    Database pageDb = new Database(pageDbPath.toString());
    try {
      P12WaveStateDao pageDao = new P12WaveStateDao(pageDb);
      seedSixtyFiveRowsForArchive(pageDao, 1_000_000L);
      check(RankingPersistenceService.archiveCurrentSeason(pageDao, "2026-W50") == 130,
          "archived 130 rows (65 GLOBAL + 65 KIRENOS) into 2026-W50");
      seedSixtyFiveRowsForArchive(pageDao, 1_200_000L);
      check(RankingPersistenceService.archiveCurrentSeason(pageDao, "2026-W51") == 130,
          "archived 130 rows (65 GLOBAL + 65 KIRENOS) into 2026-W51");

      String[] expectedSeasons = {"2026-W51", "2026-W50"};
      for (int seasonOffset = 0; seasonOffset <= 1; seasonOffset++) {
        String expectedSeason = expectedSeasons[seasonOffset];
        verifyPastIntegerPagesForSeason(pageDao, seasonOffset, expectedSeason);
      }

      // Explicit invalid wide strings must still return empty instead of falling back to offset 0
      byte[] badKeyReq = new PacketWriter().bytes(RoleListBuilder.wstr("!")).toByteArray();
      Map<String, Object> badKeyResp = dispatchAndEncode(
          pageDao, 5001, RankingPersistenceService.OP_PAST_DPS, badKeyReq);
      check(Long.valueOf(0L).equals(badKeyResp.get("MaxPage")), "explicit invalid key MaxPage=0");
      check(arraySize(badKeyResp.get("Ranks")) == 0, "explicit invalid key Ranks empty");
    } finally {
      pageDb.close();
      Files.deleteIfExists(pageDbPath);
    }
  }

  private static void seedSixtyFiveRowsForArchive(P12WaveStateDao dao, long baseDps) {
    for (int i = 0; i < 65; i++) {
      int cls = i < 40 ? 1 : 2;
      RankingPersistenceService.recordDps(
          dao, 5001 + i, "PastGlobal" + i, cls, 80,
          RankingPersistenceService.STAGE_GROUP_GLOBAL, "PastGuild",
          baseDps - (i * 1_000L), 20_000L + i, (i % 2 == 0));
      RankingPersistenceService.recordDps(
          dao, 6001 + i, "PastKnight" + i, 3, 85,
          RankingPersistenceService.STAGE_GROUP_KIRENOS, "PastOrder",
          baseDps - (i * 1_000L), 25_000L + i, (i % 3 == 0));
    }
  }

  private static void verifyPastIntegerPagesForSeason(
      P12WaveStateDao dao, int seasonOffset, String expectedSeason) {
    for (int page = 1; page <= 7; page++) {
      int expectedSize = page < 7 ? 10 : 5;
      byte[] body12All = new PacketWriter().u32(page).u32(seasonOffset).u32(0).toByteArray();
      assertPastPage(dao, RankingPersistenceService.OP_PAST_DPS, body12All,
          page, 7L, 65L, expectedSize, expectedSeason, "0xEDAE 12B class=0");
      assertPastPage(dao, RankingPersistenceService.OP_KIRENOS_PAST, body12All,
          page, 7L, 65L, expectedSize, expectedSeason, "0xB8FA 12B class=0");

      byte[] body12Cls1 = new PacketWriter().u32(page).u32(seasonOffset).u32(1).toByteArray();
      int clampedCls1Page = Math.min(page, 4);
      assertPastPage(dao, RankingPersistenceService.OP_PAST_DPS, body12Cls1,
          clampedCls1Page, 4L, 40L, 10, expectedSeason, "0xEDAE 12B class=1");
      assertPastPage(dao, RankingPersistenceService.OP_KIRENOS_PAST, body12Cls1,
          page, 7L, 65L, expectedSize, expectedSeason, "0xB8FA 12B class=1");
    }

    for (int page = 2; page <= 3; page++) {
      byte[] body8 = new PacketWriter().u32(page).u32(seasonOffset).toByteArray();
      assertPastPage(dao, RankingPersistenceService.OP_PAST_DPS, body8,
          page, 7L, 65L, 10, expectedSeason, "0xEDAE 8B");
      assertPastPage(dao, RankingPersistenceService.OP_KIRENOS_PAST, body8,
          page, 7L, 65L, 10, expectedSeason, "0xB8FA 8B");
    }
  }

  private static void assertPastPage(
      P12WaveStateDao dao, int opcode, byte[] body, int expectedPage,
      long expectedMaxPage, long expectedTotal, int expectedSize,
      String expectedSeason, String tag) {
    Map<String, Object> ov = dispatchAndEncode(dao, 5001, opcode, body);
    String ctx = tag + " season=" + expectedSeason + " page=" + expectedPage;
    check(Long.valueOf(expectedMaxPage).equals(ov.get("MaxPage")), ctx + " MaxPage");
    check(Long.valueOf(expectedTotal).equals(ov.get("TotalCount")), ctx + " TotalCount");
    check(Long.valueOf(expectedPage).equals(ov.get("PageIndex")), ctx + " PageIndex");
    check(arraySize(ov.get("Ranks")) == expectedSize, ctx + " Ranks size");
    check(expectedSeason.equals(ov.get("SeasonKey")), ctx + " SeasonKey");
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
