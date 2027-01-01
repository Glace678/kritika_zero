// 【模块职责】以确定性红队对抗用例验证 L005 远征积分守恒、跨会周锁、幽灵公会除名、stageHash 白名单与 LIMIT 截断。
// 【上游入口与下游输出】在隔离临时 SQLite 中直接驱动 L005ExpeditionAntiFarmGuard 与 L005BoundedExpeditionRankQuery。
// 【线程模型与不变量】单线程隔离临时库，不修改存量类或全局状态，每项对抗场景均可重复确定性复现。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增风控规则或榜单边界后在本测试补充对应红队断言并运行全套回归。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l005.L005BoundedExpeditionRankQuery;
import org.jfzr.expansion.l005.L005BoundedExpeditionRankQuery.GuildRankRow;
import org.jfzr.expansion.l005.L005BoundedExpeditionRankQuery.StageRankQueryResult;
import org.jfzr.expansion.l005.L005ExpeditionAntiFarmGuard;
import org.jfzr.expansion.l005.L005ExpeditionAntiFarmGuard.AntiFarmSettlementOutcome;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;

public final class L005ExpeditionAntiFarmTest {
  private static final int STAGE_ALPHA = 9401;
  private static final int STAGE_BETA = 9402;
  private static final String WEEK_CURRENT = "2026-W52";
  private static final String WEEK_PREVIOUS = "2026-W51";
  private static final long NOW_MS = 1_798_500_000_000L;
  private static long fixtureAccountId;

  private L005ExpeditionAntiFarmTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l005-expedition-anti-farm-");
    Path dbPath = dir.resolve("l005_redteam.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      setupTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      testMicroDamage1000SplitConservation(db, dao);
      testSameGuildReopenBlocked(db, dao);
      testLeaveAndSwitchGuildReplayBlocked(db, dao);
      testDisbandedGuildPurgedFromAllBoards(db, dao);
      testInvalidStageHashRejectedBeforeSql(dao);
      testHistoricalWeekIsolated(db);
      testMassiveGuildTableLimitTruncation(db, dao);
      testNativeTrailerAndFlexibleStageHash(db, dao);
      testRank101OutsideTop100AndGuards(db, dao);

      System.out.println("PASS: L005ExpeditionAntiFarmTest (all 9 red-team scenarios passed)");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void testMicroDamage1000SplitConservation(Database db, P12WaveStateDao dao)
      throws Exception {
    require(L005ExpeditionAntiFarmGuard.computeClearPoints(0L) == 0L, "0 dmg -> 0 pts");
    require(L005ExpeditionAntiFarmGuard.computeClearPoints(99L) == 0L, "99 dmg -> 0 pts");
    require(L005ExpeditionAntiFarmGuard.computeClearPoints(1000L) == 10L, "1000 dmg -> 10 pts");

    int charMicro = 101;
    int charBurst = 102;
    insertCharacter(db, charMicro, "MicroSplitter");
    insertCharacter(db, charBurst, "BurstAttacker");
    int guildMicro = insertGuild(db, "MicroGuild", charMicro, 5);
    int guildBurst = insertGuild(db, "BurstGuild", charBurst, 5);
    insertMember(db, charMicro, guildMicro, "MASTER");
    insertMember(db, charBurst, guildBurst, "MASTER");

    long runMicro = GuildExpeditionService.startExpedition(dao, guildMicro, "MicroGuild", STAGE_ALPHA, 1000L);
    long runBurst = GuildExpeditionService.startExpedition(dao, guildBurst, "BurstGuild", STAGE_ALPHA, 1000L);
    require(runMicro > 0L && runBurst > 0L, "both runs must start");

    for (int i = 0; i < 1000; i++) {
      L005ExpeditionAntiFarmGuard.recordBossDamage(dao, runMicro, charMicro, "MicroSplitter", 1L);
    }
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, runBurst, charBurst, "BurstAttacker", 1000L);

    long unsettledPts = queryLong(db, "SELECT clear_points FROM guild_expedition_contrib WHERE run_id=" + runMicro);
    require(unsettledPts == 0L, "unsettled run must have 0 clear_points");

    try (Connection conn = db.open()) {
      List<GuildRankRow> beforeSettle =
          L005BoundedExpeditionRankQuery.queryGlobalRankBoard(conn, WEEK_CURRENT, 100);
      require(beforeSettle.isEmpty(), "unsettled runs must not appear on leaderboard");
    }

    AntiFarmSettlementOutcome microOut =
        L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, runMicro, 100L, charMicro, WEEK_CURRENT, NOW_MS);
    AntiFarmSettlementOutcome burstOut =
        L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, runBurst, 100L, charBurst, WEEK_CURRENT, NOW_MS);

    require(microOut.scoreResult().totalAwardedPoints() == 10L, "1000x1 dmg must yield 10 pts");
    require(burstOut.scoreResult().totalAwardedPoints() == 10L, "1x1000 dmg must yield 10 pts");
    require(microOut.scoreResult().totalAwardedPoints() == burstOut.scoreResult().totalAwardedPoints(),
        "micro-damage split vs single hit must have 0 error");
  }

  private static void testSameGuildReopenBlocked(Database db, P12WaveStateDao dao) throws Exception {
    int charMicro = 101;
    int guildMicro = queryInt(db, "SELECT id FROM game_guild WHERE guild_id='MicroGuild'");

    long reopenRun = GuildExpeditionService.startExpedition(dao, guildMicro, "MicroGuild", STAGE_ALPHA, 1000L);
    require(reopenRun > 0L, "same guild reopen should start after previous run settled");
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, reopenRun, charMicro, "MicroSplitter", 1000L);

    boolean diamondRejected = false;
    try {
      L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, reopenRun, 50L, charMicro, WEEK_CURRENT, NOW_MS + 1000L);
    } catch (BusinessRejectionException expected) {
      diamondRejected = true;
    }
    require(diamondRejected, "reopen with locked member and diamondPool>0 must be rejected");

    AntiFarmSettlementOutcome zeroDia =
        L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, reopenRun, 0L, charMicro, WEEK_CURRENT, NOW_MS + 2000L);
    require(zeroDia.scoreResult().totalAwardedPoints() == 0L, "reopen by locked member must award 0 pts");
    require(zeroDia.scoreResult().blockedByWeeklyLock() == 1, "reopen must report 1 blocked member");

    try (Connection conn = db.open()) {
      GuildRankRow row = L005BoundedExpeditionRankQuery.queryMyRankInfo(conn, guildMicro, WEEK_CURRENT, 100);
      require(row != null && row.clearPoint() == 10L, "MicroGuild total points must remain 10");
    }
  }

  private static void testLeaveAndSwitchGuildReplayBlocked(Database db, P12WaveStateDao dao)
      throws Exception {
    int hopperChar = 101;
    int freshChar = 103;
    insertCharacter(db, freshChar, "FreshAlly");
    int targetGuild = insertGuild(db, "TargetHopperGuild", freshChar, 5);
    insertMember(db, freshChar, targetGuild, "MASTER");

    // Hopper leaves MicroGuild and joins TargetHopperGuild in the same week
    exec(db, "DELETE FROM guild_member WHERE character_id = " + hopperChar);
    insertMember(db, hopperChar, targetGuild, "MANAGER");

    // Case A: solo replay by hopper in TargetHopperGuild -> 0 increment
    long soloHopRun = GuildExpeditionService.startExpedition(dao, targetGuild, "TargetHopperGuild", STAGE_ALPHA, 5000L);
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, soloHopRun, hopperChar, "MicroSplitter", 5000L);
    AntiFarmSettlementOutcome soloOut =
        L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, soloHopRun, 0L, hopperChar, WEEK_CURRENT, NOW_MS + 3000L);
    require(soloOut.scoreResult().totalAwardedPoints() == 0L, "hopper solo replay must award 0 pts");
    require(soloOut.scoreResult().blockedByWeeklyLock() == 1, "hopper must be blocked by weekly lock");

    try (Connection conn = db.open()) {
      GuildRankRow row = L005BoundedExpeditionRankQuery.queryMyRankInfo(conn, targetGuild, WEEK_CURRENT, 100);
      require(row == null, "TargetHopperGuild with 0 points must have 0 rank board increment");
    }

    // Case B: mixed replay (hopper 5000 dmg + fresh ally 2000 dmg) -> only fresh ally's 20 pts count
    long mixedRun = GuildExpeditionService.startExpedition(dao, targetGuild, "TargetHopperGuild", STAGE_ALPHA, 7000L);
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, mixedRun, hopperChar, "MicroSplitter", 5000L);
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, mixedRun, freshChar, "FreshAlly", 2000L);
    AntiFarmSettlementOutcome mixedOut =
        L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, mixedRun, 100L, freshChar, WEEK_CURRENT, NOW_MS + 4000L);
    require(mixedOut.scoreResult().totalAwardedPoints() == 20L, "only fresh ally's 2000 dmg -> 20 pts");
    require(mixedOut.scoreResult().eligibleContributors() == 1, "only 1 eligible contributor");
    require(mixedOut.scoreResult().blockedByWeeklyLock() == 1, "hopper must remain blocked");
    require(mixedOut.split().shares().size() == 1 && mixedOut.split().shares().get(0).characterId() == freshChar,
        "diamond weekly lock must still grant diamonds only to fresh ally");

    try (Connection conn = db.open()) {
      GuildRankRow row = L005BoundedExpeditionRankQuery.queryMyRankInfo(conn, targetGuild, WEEK_CURRENT, 100);
      require(row != null && row.clearPoint() == 20L && row.joinMemberCount() == 1L,
          "TargetHopperGuild must reflect strictly 20 pts and 1 scoring member");
    }
  }

  private static void testDisbandedGuildPurgedFromAllBoards(Database db, P12WaveStateDao dao)
      throws Exception {
    int burstGuildId = queryInt(db, "SELECT id FROM game_guild WHERE guild_id='BurstGuild'");
    exec(db, "DELETE FROM game_guild WHERE id = " + burstGuildId);

    try (Connection conn = db.open()) {
      List<GuildRankRow> global = L005BoundedExpeditionRankQuery.queryGlobalRankBoard(conn, WEEK_CURRENT, 100);
      for (GuildRankRow row : global) {
        require(row.oidGuild() != burstGuildId, "disbanded guild must not appear in global board");
      }
      StageRankQueryResult stage =
          L005BoundedExpeditionRankQuery.queryStageTopBoard(conn, STAGE_ALPHA, WEEK_CURRENT, 20);
      require(stage.ok(), "valid stage query must succeed");
      for (GuildRankRow row : stage.rows()) {
        require(row.oidGuild() != burstGuildId, "disbanded guild must not appear in stage board");
      }
      require(L005BoundedExpeditionRankQuery.queryMyRankInfo(conn, burstGuildId, WEEK_CURRENT, 100) == null,
          "disbanded guild must not appear in myRankInfo");
    }

    Map<String, Object> myRankList = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillMyRankListOverrides(
        dao, 102, new Packet(GuildExpeditionService.OP_MY_RANK_LIST, new byte[0]),
        WEEK_CURRENT, L005BoundedExpeditionRankQuery.DEFAULT_ALLOWED_STAGE_HASHES, myRankList);
    require(Long.valueOf(0L).equals(myRankList.get("OidGuild")), "disbanded guild member gets OidGuild=0");
  }

  private static void testInvalidStageHashRejectedBeforeSql(P12WaveStateDao dao) throws Exception {
    int[] invalidHashes = {0, -1, Integer.MIN_VALUE, 999999};
    Set<Integer> whitelist = L005BoundedExpeditionRankQuery.DEFAULT_ALLOWED_STAGE_HASHES;

    for (int bad : invalidHashes) {
      require(!L005BoundedExpeditionRankQuery.isValidStageHash(bad, whitelist),
          "stageHash=" + bad + " must be rejected by whitelist");

      StageRankQueryResult res =
          L005BoundedExpeditionRankQuery.queryStageTopBoard(null, bad, WEEK_CURRENT, 20, whitelist);
      require(!res.ok() && res.resultCode() == L005BoundedExpeditionRankQuery.RESULT_INVALID_STAGE_HASH,
          "0xD65A query must reject bad stageHash=" + bad + " before SQL");
      require(res.rows().isEmpty(), "rejected stage query must return empty list");

      byte[] badBody = new PacketWriter().u32(bad).toByteArray();

      Map<String, Object> d65a = new LinkedHashMap<>();
      L005BoundedExpeditionRankQuery.fillStageTopRecordOverrides(
          dao, new Packet(GuildExpeditionService.OP_STAGE_TOP_RECORDS, badBody),
          WEEK_CURRENT, whitelist, d65a);
      require(Integer.valueOf(L005BoundedExpeditionRankQuery.RESULT_INVALID_STAGE_HASH).equals(d65a.get("Result")),
          "0xD65A overrides must return failure code for bad stageHash=" + bad);

      Map<String, Object> r2773 = new LinkedHashMap<>();
      L005BoundedExpeditionRankQuery.fillMyRankListOverrides(
          dao, 103, new Packet(GuildExpeditionService.OP_MY_RANK_LIST, badBody),
          WEEK_CURRENT, whitelist, r2773);
      require(Integer.valueOf(L005BoundedExpeditionRankQuery.RESULT_INVALID_STAGE_HASH).equals(r2773.get("Result")),
          "0x2773 overrides must return failure code for bad stageHash=" + bad);

      Map<String, Object> r6e65 = new LinkedHashMap<>();
      L005BoundedExpeditionRankQuery.fillMyRankInfoOverrides(
          dao, 103, new Packet(GuildExpeditionService.OP_MY_RANK_INFO, badBody),
          WEEK_CURRENT, whitelist, r6e65);
      require(Integer.valueOf(L005BoundedExpeditionRankQuery.RESULT_INVALID_STAGE_HASH).equals(r6e65.get("Result")),
          "0x6E65 overrides must return failure code for bad stageHash=" + bad);
    }
  }

  private static void testHistoricalWeekIsolated(Database db) throws Exception {
    int oldChar = 200;
    insertCharacter(db, oldChar, "OldWeekHero");
    int oldGuild = insertGuild(db, "OldWeekGuild", oldChar, 5);
    insertMember(db, oldChar, oldGuild, "MASTER");
    try (Connection conn = db.open()) {
      seedSettledRun(conn, oldGuild, "OldWeekGuild", STAGE_ALPHA, WEEK_PREVIOUS, oldChar, "OldWeekHero", 999_900L);
      List<GuildRankRow> currentBoard =
          L005BoundedExpeditionRankQuery.queryGlobalRankBoard(conn, WEEK_CURRENT, 100);
      for (GuildRankRow row : currentBoard) {
        require(row.oidGuild() != oldGuild, "previous week settled run must not appear in current week board");
      }
      List<GuildRankRow> prevBoard =
          L005BoundedExpeditionRankQuery.queryGlobalRankBoard(conn, WEEK_PREVIOUS, 100);
      require(prevBoard.size() == 1 && prevBoard.get(0).oidGuild() == oldGuild,
          "previous week query should still see previous week data");
    }
  }

  private static void testMassiveGuildTableLimitTruncation(Database db, P12WaveStateDao dao)
      throws Exception {
    String sql = L005BoundedExpeditionRankQuery.buildBoundedRankSql(true, false);
    require(sql.contains("INNER JOIN game_guild g ON g.id = r.guild_id"), "SQL must INNER JOIN game_guild");
    require(sql.contains("r.settled = 1 AND r.week_key = ?"), "SQL must filter settled=1 and week_key");
    require(sql.contains("LIMIT ?"), "SQL must enforce LIMIT");
    require(!sql.contains("WHERE r2.guild_id = r.guild_id"), "SQL must not contain correlated per-row subquery");

    int seededGuilds = 250;
    int topMasterChar = 0;
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      for (int i = 1; i <= seededGuilds; i++) {
        int charId = 1000 + i;
        String cname = "BulkHero" + i;
        String gname = "BulkGuild" + i;
        insertCharacterConn(conn, charId, cname);
        int gid = insertGuildConn(conn, gname, charId, 4);
        insertMemberConn(conn, charId, gid, "MASTER");
        long dmg = (long) i * 1000L;
        seedSettledRun(conn, gid, gname, STAGE_BETA, WEEK_CURRENT, charId, cname, dmg);
        if (i == seededGuilds) {
          topMasterChar = charId;
        }
      }
      conn.commit();

      List<GuildRankRow> globalOver =
          L005BoundedExpeditionRankQuery.queryGlobalRankBoard(conn, WEEK_CURRENT, 500);
      require(globalOver.size() == L005BoundedExpeditionRankQuery.DEFAULT_GLOBAL_RANK_LIMIT,
          "global board must hard-cap at 100 rows, got " + globalOver.size());
      require(globalOver.get(0).clearPoint() == 2500L, "rank #1 must be highest point guild (2500 pts)");
      require(globalOver.get(99).clearPoint() == 1510L, "rank #100 must be 1510 pts");

      List<GuildRankRow> globalZero =
          L005BoundedExpeditionRankQuery.queryGlobalRankBoard(conn, WEEK_CURRENT, 0);
      require(globalZero.size() == L005BoundedExpeditionRankQuery.DEFAULT_GLOBAL_RANK_LIMIT,
          "global board with limit=0 must default to bounded 100 rows");

      StageRankQueryResult stageOver =
          L005BoundedExpeditionRankQuery.queryStageTopBoard(conn, STAGE_BETA, WEEK_CURRENT, 500);
      require(stageOver.ok(), "stage board query must succeed");
      require(stageOver.rows().size() == L005BoundedExpeditionRankQuery.DEFAULT_STAGE_RANK_LIMIT,
          "stage board must hard-cap at 20 rows, got " + stageOver.rows().size());
      require(stageOver.rows().get(0).clearPoint() == 2500L, "stage rank #1 must be 2500 pts");
    }

    Map<String, Object> myRankList = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillMyRankListOverrides(
        dao, topMasterChar, new Packet(GuildExpeditionService.OP_MY_RANK_LIST, new byte[0]),
        WEEK_CURRENT, L005BoundedExpeditionRankQuery.DEFAULT_ALLOWED_STAGE_HASHES, myRankList);
    ContainerPayload listPayload = (ContainerPayload) myRankList.get("MyRankList");
    require(listPayload != null && listPayload.arrayItems().size() == 20,
        "0x2773 MyRankList payload must be bounded to 20 items");

    Map<String, Object> stageTop = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillStageTopRecordOverrides(
        dao, new Packet(GuildExpeditionService.OP_STAGE_TOP_RECORDS,
            new PacketWriter().u32(STAGE_BETA).toByteArray()),
        WEEK_CURRENT, L005BoundedExpeditionRankQuery.DEFAULT_ALLOWED_STAGE_HASHES, stageTop);
    ContainerPayload stagePayload = (ContainerPayload) stageTop.get("TopRecordList");
    require(stagePayload != null && stagePayload.arrayItems().size() == 20,
        "0xD65A TopRecordList payload must be bounded to 20 items");
  }

  private static void testNativeTrailerAndFlexibleStageHash(Database db, P12WaveStateDao dao)
      throws Exception {
    // Default validation rejects 0 and allows non-zero positive & negative 32-bit hashes
    require(!L005BoundedExpeditionRankQuery.isValidStageHash(0), "stageHash=0 must be rejected");
    require(!L005BoundedExpeditionRankQuery.isValidStageHash(0, null), "stageHash=0 rejected (null)");
    require(!L005BoundedExpeditionRankQuery.isValidStageHash(0, Set.of(0)), "stageHash=0 rejected even if in set");
    require(L005BoundedExpeditionRankQuery.isValidStageHash(-1), "negative stageHash=-1 allowed by default");
    require(L005BoundedExpeditionRankQuery.isValidStageHash(Integer.MIN_VALUE, null), "MIN_VALUE allowed when null");
    require(L005BoundedExpeditionRankQuery.isValidStageHash(777, Set.of()), "777 allowed when empty set");
    require(L005BoundedExpeditionRankQuery.isValidStageHash(9001), "9001 allowed by default");

    int charId = 2501;
    insertCharacter(db, charId, "TrailerHero");
    int guildId = insertGuild(db, "TrailerGuild", charId, 6);
    insertMember(db, charId, guildId, "MASTER");
    String trailerWeek = "2026-W49";
    int negStage = -9001;
    try (Connection conn = db.open()) {
      seedSettledRun(conn, guildId, "TrailerGuild", negStage, trailerWeek, charId, "TrailerHero", 3000L);
      seedSettledRun(conn, guildId, "TrailerGuild", 777, trailerWeek, charId, "TrailerHero", 2000L);
      seedSettledRun(conn, guildId, "TrailerGuild", 9001, trailerWeek, charId, "TrailerHero", 1000L);

      StageRankQueryResult negRes =
          L005BoundedExpeditionRankQuery.queryStageTopBoard(conn, negStage, trailerWeek, 20);
      require(negRes.ok() && negRes.rows().size() == 1 && negRes.rows().get(0).clearPoint() == 30L,
          "negative stageHash query must succeed with default whitelist");
      StageRankQueryResult s777 =
          L005BoundedExpeditionRankQuery.queryStageTopBoard(conn, 777, trailerWeek, 20, null);
      require(s777.ok() && s777.rows().size() == 1 && s777.rows().get(0).clearPoint() == 20L,
          "stageHash=777 query must succeed");
      StageRankQueryResult s9001 =
          L005BoundedExpeditionRankQuery.queryStageTopBoard(conn, 9001, trailerWeek, 20, Set.of());
      require(s9001.ok() && s9001.rows().size() == 1 && s9001.rows().get(0).clearPoint() == 10L,
          "stageHash=9001 query must succeed");
    }

    // 3-byte NativeRequestEnvelope trailer: body.length == 3 (empty payload + 3-byte trailer)
    Packet p2773EmptyTrailer = withTrailer(GuildExpeditionService.OP_MY_RANK_LIST, new byte[0]);
    require(p2773EmptyTrailer.body().length == 3, "empty + 3-byte trailer length == 3");
    Map<String, Object> r2773 = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillMyRankListOverrides(
        dao, charId, p2773EmptyTrailer, trailerWeek, null, r2773);
    require(Integer.valueOf(L005BoundedExpeditionRankQuery.RESULT_OK).equals(r2773.get("Result")),
        "0x2773 with 3-byte trailer must return Result=0");
    require(Long.valueOf(60L).equals(r2773.get("ClearPoint")),
        "0x2773 with 3-byte trailer must return real ClearPoint=60");

    Packet p6e65EmptyTrailer = withTrailer(GuildExpeditionService.OP_MY_RANK_INFO, new byte[0]);
    require(p6e65EmptyTrailer.body().length == 3, "0x6E65 empty + 3-byte trailer length == 3");
    Map<String, Object> r6e65 = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillMyRankInfoOverrides(
        dao, charId, p6e65EmptyTrailer, trailerWeek, null, r6e65);
    require(Integer.valueOf(L005BoundedExpeditionRankQuery.RESULT_OK).equals(r6e65.get("Result")),
        "0x6E65 with 3-byte trailer must return Result=0");
    require(Long.valueOf(1L).equals(r6e65.get("RankNumber"))
        && Long.valueOf(60L).equals(r6e65.get("TotalPoint")),
        "0x6E65 with 3-byte trailer must return RankNumber=1 and TotalPoint=60");

    // 4 + 3 = 7-byte trailer with negative stageHash and 777
    byte[] negPayload = new PacketWriter().u32(negStage).toByteArray();
    Packet p2773StageTrailer = withTrailer(GuildExpeditionService.OP_MY_RANK_LIST, negPayload);
    require(p2773StageTrailer.body().length == 7, "stageHash + 3-byte trailer length == 7");
    Map<String, Object> r2773Stage = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillMyRankListOverrides(
        dao, charId, p2773StageTrailer, trailerWeek, null, r2773Stage);
    require(Integer.valueOf(L005BoundedExpeditionRankQuery.RESULT_OK).equals(r2773Stage.get("Result")),
        "0x2773 with 7-byte negative stageHash trailer must succeed");

    Packet p6e65StageTrailer = withTrailer(
        GuildExpeditionService.OP_MY_RANK_INFO, new PacketWriter().u32(777).toByteArray());
    require(p6e65StageTrailer.body().length == 7, "0x6E65 4+3 trailer length == 7");
    Map<String, Object> r6e65Stage = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillMyRankInfoOverrides(
        dao, charId, p6e65StageTrailer, trailerWeek, null, r6e65Stage);
    require(Integer.valueOf(L005BoundedExpeditionRankQuery.RESULT_OK).equals(r6e65Stage.get("Result")),
        "0x6E65 with 7-byte stageHash=777 trailer must succeed");

    Packet pD65aStageTrailer = withTrailer(GuildExpeditionService.OP_STAGE_TOP_RECORDS, negPayload);
    Map<String, Object> rD65a = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillStageTopRecordOverrides(
        dao, pD65aStageTrailer, trailerWeek, null, rD65a);
    require(Integer.valueOf(L005BoundedExpeditionRankQuery.RESULT_OK).equals(rD65a.get("Result"))
        && Integer.valueOf(negStage).equals(rD65a.get("StageHash")),
        "0xD65A with 7-byte negative stageHash trailer must succeed");

    // Malformed 3-byte trailer (bad CRC) must still be rejected
    Packet bad3 = new Packet(GuildExpeditionService.OP_MY_RANK_INFO, new byte[] {1, 0, 0});
    Map<String, Object> rBad = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillMyRankInfoOverrides(dao, charId, bad3, trailerWeek, null, rBad);
    require(Integer.valueOf(L005BoundedExpeditionRankQuery.RESULT_INVALID_STAGE_HASH).equals(rBad.get("Result")),
        "malformed 3-byte trailer must be rejected");
  }

  private static void testRank101OutsideTop100AndGuards(Database db, P12WaveStateDao dao)
      throws Exception {
    String sql = L005BoundedExpeditionRankQuery.buildBoundedRankSql(true, false);
    require(sql.contains("g.novice = 0"), "SQL must filter g.novice = 0");
    require(sql.contains("r.state = 'CLEARED'"), "SQL must filter r.state = 'CLEARED'");
    require(sql.contains("m.join_members, m.total_points"), "SQL must have complete GROUP BY");

    String rankWeek = "2026-W50";
    int rank101CharId = 0;
    int rank101GuildId = 0;
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      // Seed 105 formal guilds: i=105 has 1050 pts (rank #1), ..., i=5 has 50 pts (rank #101)
      for (int i = 1; i <= 105; i++) {
        int charId = 4000 + i;
        String cname = "Rank105Hero" + i;
        String gname = "Rank105Guild" + i;
        insertCharacterConn(conn, charId, cname);
        int gid = insertGuildConn(conn, gname, charId, 5);
        insertMemberConn(conn, charId, gid, "MASTER");
        seedSettledRun(conn, gid, gname, STAGE_ALPHA, rankWeek, charId, cname, (long) i * 1000L);
        if (i == 5) {
          rank101CharId = charId;
          rank101GuildId = gid;
        }
      }
      // Seed a novice guild with huge points (9999900 dmg) -> must be excluded from rank!
      int noviceChar = 4990;
      insertCharacterConn(conn, noviceChar, "NoviceHighHero");
      int noviceGuild;
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO game_guild(guild_id, master_character_id, level, novice) VALUES(?,?,?,1)",
          Statement.RETURN_GENERATED_KEYS)) {
        ps.setString(1, "NoviceHighGuild");
        ps.setInt(2, noviceChar);
        ps.setInt(3, 5);
        ps.executeUpdate();
        try (ResultSet rs = ps.getGeneratedKeys()) {
          require(rs.next(), "novice guild key");
          noviceGuild = rs.getInt(1);
        }
      }
      insertMemberConn(conn, noviceChar, noviceGuild, "MASTER");
      seedSettledRun(conn, noviceGuild, "NoviceHighGuild", STAGE_ALPHA, rankWeek, noviceChar, "NoviceHighHero", 9_999_900L);
      conn.commit();

      GuildRankRow row101 =
          L005BoundedExpeditionRankQuery.queryMyRankInfo(conn, rank101GuildId, rankWeek, 100);
      require(row101 != null && row101.rankNumber() == 101L && row101.clearPoint() == 50L,
          "rank #101 guild must return exact rank=101 and points=50, got " + row101);
      require(L005BoundedExpeditionRankQuery.queryMyRankInfo(conn, noviceGuild, rankWeek, 100) == null,
          "novice guild must not appear in formal expedition rank");
    }

    // 0x6E65 with 3-byte trailer for rank #101 guild
    Map<String, Object> r6e65 = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillMyRankInfoOverrides(
        dao, rank101CharId, withTrailer(GuildExpeditionService.OP_MY_RANK_INFO, new byte[0]),
        rankWeek, null, r6e65);
    require(Long.valueOf(101L).equals(r6e65.get("RankNumber"))
        && Long.valueOf(50L).equals(r6e65.get("TotalPoint")),
        "0x6E65 for rank #101 must return RankNumber=101 and TotalPoint=50, got " + r6e65);

    // 0x2773 with 3-byte trailer for rank #101 guild
    Map<String, Object> r2773 = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillMyRankListOverrides(
        dao, rank101CharId, withTrailer(GuildExpeditionService.OP_MY_RANK_LIST, new byte[0]),
        rankWeek, null, r2773);
    require(Long.valueOf(101L).equals(r2773.get("RankNumber"))
        && Long.valueOf(50L).equals(r2773.get("ClearPoint")),
        "0x2773 for rank #101 must return RankNumber=101 and ClearPoint=50");

    // Soft-deleted character must be excluded by resolveActiveCharacterGuildId
    exec(db, "UPDATE game_character SET delete_at = '2026-12-31T00:00:00Z' WHERE id = " + rank101CharId);
    Map<String, Object> deletedRes = new LinkedHashMap<>();
    L005BoundedExpeditionRankQuery.fillMyRankInfoOverrides(
        dao, rank101CharId, withTrailer(GuildExpeditionService.OP_MY_RANK_INFO, new byte[0]),
        rankWeek, null, deletedRes);
    require(Long.valueOf(0L).equals(deletedRes.get("RankNumber"))
        && Long.valueOf(0L).equals(deletedRes.get("OidGuild")),
        "soft-deleted character must receive zeroed rank info");
  }

  private static Packet withTrailer(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 1;
    int crc = computeNativeChecksum(opcode, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int computeNativeChecksum(int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int v = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    int value = stepCrc(table, stepCrc(table, stepCrc(table, stepCrc(table,
        stepCrc(table, stepCrc(table, 0, total), total >>> 8), stream), stream >>> 8),
        opcode), opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      value = stepCrc(table, value, body[i]);
    }
    return value;
  }

  private static int stepCrc(int[] table, int value, int input) {
    return ((value << 8) & 0xFFFF) ^ table[(value >>> 8) ^ (input & 0xFF)];
  }

  private static void setupTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT NOT NULL UNIQUE, "
          + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, "
          + "level INTEGER NOT NULL DEFAULT 1, capacity INTEGER NOT NULL DEFAULT 50, "
          + "novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 1)");
      L005ExpeditionAntiFarmGuard.ensureSchema(conn);
    }
    fixtureAccountId = new AccountDao(db).findOrCreate("l005_redteam", "").id();
  }

  private static void seedSettledRun(
      Connection conn, int guildId, String guildName, int stageHash, String weekKey,
      int charId, String playerName, long damage) throws Exception {
    long runId;
    String runSql = "INSERT INTO guild_expedition_run("
        + "guild_id,guild_name,stage_hash,boss_max_hp,boss_remaining_hp,state,"
        + "clear_time_sec,diamond_pool,settled,started_at,completed_at,week_key) "
        + "VALUES(?,?,?,?,0,'CLEARED',10,0,1,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(runSql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, guildId);
      ps.setString(2, guildName);
      ps.setInt(3, stageHash);
      ps.setLong(4, damage);
      ps.setLong(5, NOW_MS - 10_000L);
      ps.setLong(6, NOW_MS);
      ps.setString(7, weekKey);
      ps.executeUpdate();
      try (ResultSet rs = ps.getGeneratedKeys()) {
        require(rs.next(), "seeded run key");
        runId = rs.getLong(1);
      }
    }
    String contribSql = "INSERT INTO guild_expedition_contrib("
        + "run_id,character_id,player_name,damage_dealt,clear_points,diamonds_awarded,updated_at) "
        + "VALUES(?,?,?,?,?,0,?)";
    try (PreparedStatement ps = conn.prepareStatement(contribSql)) {
      ps.setLong(1, runId);
      ps.setInt(2, charId);
      ps.setString(3, playerName);
      ps.setLong(4, damage);
      ps.setLong(5, L005ExpeditionAntiFarmGuard.computeClearPoints(damage));
      ps.setLong(6, NOW_MS);
      ps.executeUpdate();
    }
  }

  private static void insertCharacter(Database db, int id, String name) throws Exception {
    try (Connection conn = db.open()) {
      insertCharacterConn(conn, id, name);
    }
  }

  private static void insertCharacterConn(Connection conn, int id, String name) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id) "
            + "VALUES(?, ?, ?, ?, 11)")) {
      ps.setInt(1, id);
      ps.setLong(2, fixtureAccountId);
      ps.setInt(3, id);
      ps.setString(4, name);
      ps.executeUpdate();
    }
  }

  private static int insertGuild(Database db, String name, int masterCharId, int level)
      throws Exception {
    try (Connection conn = db.open()) {
      return insertGuildConn(conn, name, masterCharId, level);
    }
  }

  private static int insertGuildConn(Connection conn, String name, int masterCharId, int level)
      throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO game_guild(guild_id, master_character_id, level, novice) VALUES(?,?,?,0)",
        Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, name);
      ps.setInt(2, masterCharId);
      ps.setInt(3, level);
      ps.executeUpdate();
      try (ResultSet rs = ps.getGeneratedKeys()) {
        require(rs.next(), "guild generated key");
        return rs.getInt(1);
      }
    }
  }

  private static void insertMember(Database db, int charId, int guildId, String grade)
      throws Exception {
    try (Connection conn = db.open()) {
      insertMemberConn(conn, charId, guildId, grade);
    }
  }

  private static void insertMemberConn(Connection conn, int charId, int guildId, String grade)
      throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES(?,?,?,1)")) {
      ps.setInt(1, charId);
      ps.setInt(2, guildId);
      ps.setString(3, grade);
      ps.executeUpdate();
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    return Math.toIntExact(queryLong(db, sql));
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L005 red-team assertion failed: " + message);
    }
  }
}
