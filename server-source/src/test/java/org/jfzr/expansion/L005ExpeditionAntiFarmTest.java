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
import java.time.Instant;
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
import org.jfzr.expansion.l005.L005GuildAuthorityGuard;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.RaidInstanceService;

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
      testAllMembersLeftZeroDividendNoDeadlock(db, dao);
      testSoftDeletedCharacterExcludedFromSplitAndScore(db, dao);
      testRevokedSiegeAuthorityManagerRejected(db, dao);
      testDiamondDualWriteToCharacterWallet(db, dao);
      testNegativeStageHashWeeklyLockBlocked(db, dao);
      testCrossWeekExpiredRunDamageRejected(db, dao);

      System.out.println("PASS: L005ExpeditionAntiFarmTest (all 13 red-team scenarios passed)");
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

    AntiFarmSettlementOutcome zeroDia =
        L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, reopenRun, 50L, charMicro, WEEK_CURRENT, NOW_MS + 1000L);
    require(zeroDia.split().diamondPool() == 0L && zeroDia.split().shares().isEmpty(),
        "reopen with all locked contributors must clear with 0 diamond pool instead of deadlocking");
    require(zeroDia.scoreResult().totalAwardedPoints() == 0L, "reopen by locked member must award 0 pts");
    require(zeroDia.scoreResult().blockedByWeeklyLock() == 1, "reopen must report 1 blocked member");
    require(queryLong(db, "SELECT settled FROM guild_expedition_run WHERE run_id=" + reopenRun) == 1L,
        "zero-dividend cleared run must be marked settled=1");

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

  private static void testAllMembersLeftZeroDividendNoDeadlock(Database db, P12WaveStateDao dao)
      throws Exception {
    int masterId = 3001;
    int leaverId = 3002;
    insertCharacter(db, masterId, "ZeroDivMaster");
    insertCharacter(db, leaverId, "ZeroDivLeaver");
    int guildId = insertGuild(db, "ZeroDivGuild", masterId, 5);
    insertMember(db, masterId, guildId, "MASTER");
    insertMember(db, leaverId, guildId, "NORMAL");

    long runId = GuildExpeditionService.startExpedition(dao, guildId, "ZeroDivGuild", STAGE_ALPHA, 1000L);
    require(runId > 0L, "run must start");
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, runId, leaverId, "ZeroDivLeaver", 1000L);
    exec(db, "UPDATE guild_expedition_contrib SET clear_points = 99 WHERE run_id = " + runId);
    exec(db, "DELETE FROM guild_member WHERE character_id = " + leaverId);

    AntiFarmSettlementOutcome outcome =
        L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, runId, 200L, masterId, WEEK_CURRENT, NOW_MS + 5000L);
    require(outcome.split().diamondPool() == 0L && outcome.split().shares().isEmpty(),
        "all-left settlement must clear with 0 diamonds");
    require(outcome.scoreResult().totalAwardedPoints() == 0L, "all-left settlement must award 0 points");
    require(queryLong(db, "SELECT settled FROM guild_expedition_run WHERE run_id=" + runId) == 1L,
        "run must be settled=1");
    require(queryLong(db, "SELECT diamond_pool FROM guild_expedition_run WHERE run_id=" + runId) == 0L,
        "run diamond_pool must be 0");
    require(queryLong(db, "SELECT COALESCE(SUM(clear_points),0) FROM guild_expedition_contrib WHERE run_id=" + runId) == 0L,
        "invalid historical clear_points must be cleared to 0");

    long reopenedRun = GuildExpeditionService.startExpedition(dao, guildId, "ZeroDivGuild", STAGE_ALPHA, 1000L);
    require(reopenedRun > 0L, "stage must not be deadlocked after zero-dividend clear");

    // A run with zero historical damage must still be rejected
    exec(db, "UPDATE guild_expedition_run SET boss_remaining_hp = 0, state = 'BOSS_DEFEATED' WHERE run_id = " + reopenedRun);
    boolean rejectedNoDamage = false;
    try {
      L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, reopenedRun, 100L, masterId, WEEK_CURRENT, NOW_MS + 6000L);
    } catch (BusinessRejectionException expected) {
      rejectedNoDamage = true;
    }
    require(rejectedNoDamage, "settlement with 0 historical damage must throw BusinessRejectionException");
  }

  private static void testSoftDeletedCharacterExcludedFromSplitAndScore(Database db, P12WaveStateDao dao)
      throws Exception {
    int masterId = 3011;
    int aliveId = 3012;
    int deletedId = 3013;
    int deletedOfficerId = 3014;
    insertCharacter(db, masterId, "SoftDelMaster");
    insertCharacter(db, aliveId, "SoftDelAlive");
    insertCharacter(db, deletedId, "SoftDelVictim");
    insertCharacter(db, deletedOfficerId, "SoftDelOfficer");
    int guildId = insertGuild(db, "SoftDelGuild", masterId, 5);
    insertMember(db, masterId, guildId, "MASTER");
    insertMember(db, aliveId, guildId, "NORMAL");
    insertMember(db, deletedId, guildId, "NORMAL");
    insertMember(db, deletedOfficerId, guildId, "MANAGER");

    long runId = GuildExpeditionService.startExpedition(dao, guildId, "SoftDelGuild", STAGE_ALPHA, 1000L);
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, runId, aliveId, "SoftDelAlive", 500L);
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, runId, deletedId, "SoftDelVictim", 500L);

    exec(db, "UPDATE game_character SET delete_at = '2026-12-31T00:00:00Z' WHERE id IN ("
        + deletedId + "," + deletedOfficerId + ")");

    boolean deletedOfficerRejected = false;
    try {
      L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, runId, 100L, deletedOfficerId, WEEK_CURRENT, NOW_MS + 7000L);
    } catch (BusinessRejectionException expected) {
      deletedOfficerRejected = true;
    }
    require(deletedOfficerRejected, "soft-deleted officer must not settle expedition");

    AntiFarmSettlementOutcome outcome =
        L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, runId, 100L, masterId, WEEK_CURRENT, NOW_MS + 7100L);
    require(outcome.split().shares().size() == 1, "soft-deleted member must not dilute diamond split");
    require(outcome.split().shares().get(0).characterId() == aliveId
        && outcome.split().shares().get(0).diamonds() == 100L,
        "surviving member must receive 100% of diamonds");
    require(outcome.scoreResult().totalAwardedPoints() == 5L,
        "only surviving member's 500 damage (5 pts) must be scored");

    long activeRun = GuildExpeditionService.startExpedition(dao, guildId, "SoftDelGuild", STAGE_BETA, 1000L);
    boolean deletedDamageRejected = false;
    try {
      L005ExpeditionAntiFarmGuard.recordBossDamage(dao, activeRun, deletedId, "SoftDelVictim", 100L);
    } catch (BusinessRejectionException expected) {
      deletedDamageRejected = true;
    }
    require(deletedDamageRejected, "soft-deleted member must be rejected on damage report");
  }

  private static void testRevokedSiegeAuthorityManagerRejected(Database db, P12WaveStateDao dao)
      throws Exception {
    int masterId = 3021;
    int managerId = 3022;
    insertCharacter(db, masterId, "AuthMaster");
    insertCharacter(db, managerId, "AuthManager");
    int guildId = insertGuild(db, "AuthMatrixGuild", masterId, 5);
    insertMember(db, masterId, guildId, "MASTER");
    insertMember(db, managerId, guildId, "MANAGER");

    try (Connection conn = db.open()) {
      L005GuildAuthorityGuard.UpdateResult update = L005GuildAuthorityGuard.applyAuthorityUpdate(
          conn, guildId, masterId,
          Map.of(L005GuildAuthorityGuard.AUTH_KEY_SIEGE, L005GuildAuthorityGuard.AUTH_MASK_MASTER),
          NOW_MS, null);
      require(update.accepted(), "master revoking MANAGER SIEGE authority must succeed");
    }

    long runId = GuildExpeditionService.startExpedition(dao, guildId, "AuthMatrixGuild", STAGE_ALPHA, 1000L);
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, runId, managerId, "AuthManager", 1000L);

    boolean managerRejected = false;
    try {
      L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, runId, 100L, managerId, WEEK_CURRENT, NOW_MS + 8000L);
    } catch (BusinessRejectionException expected) {
      managerRejected = true;
    }
    require(managerRejected, "manager with revoked AUTH_KEY_SIEGE must be rejected at settlement");

    AntiFarmSettlementOutcome masterOut =
        L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, runId, 100L, masterId, WEEK_CURRENT, NOW_MS + 8100L);
    require(masterOut.split().shares().size() == 1 && masterOut.split().shares().get(0).diamonds() == 100L,
        "master must still be able to settle after revoking manager authority");
  }

  private static void testDiamondDualWriteToCharacterWallet(Database db, P12WaveStateDao dao)
      throws Exception {
    int masterId = 3031;
    insertCharacter(db, masterId, "DualWriteHero");
    int guildId = insertGuild(db, "DualWriteGuild", masterId, 5);
    insertMember(db, masterId, guildId, "MASTER");

    long runId = GuildExpeditionService.startExpedition(dao, guildId, "DualWriteGuild", STAGE_ALPHA, 1000L);
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, runId, masterId, "DualWriteHero", 1000L);
    L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, runId, 250L, masterId, WEEK_CURRENT, NOW_MS + 9000L);

    require(queryLong(db, "SELECT diamonds FROM guild_expedition_wallet WHERE character_id=" + masterId) == 250L,
        "guild_expedition_wallet must receive 250 diamonds");
    require(queryLong(db, "SELECT dia FROM game_character WHERE id=" + masterId) == 250L,
        "game_character.dia must dual-write 250 diamonds");

    // Verify int32 overflow clamp on game_character.dia
    exec(db, "UPDATE game_character SET dia = 2147483640 WHERE id = " + masterId);
    long runClamp = GuildExpeditionService.startExpedition(dao, guildId, "DualWriteGuild", STAGE_BETA, 1000L);
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, runClamp, masterId, "DualWriteHero", 1000L);
    L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, runClamp, 100L, masterId, WEEK_CURRENT, NOW_MS + 9100L);
    require(queryLong(db, "SELECT dia FROM game_character WHERE id=" + masterId) == 2147483647L,
        "game_character.dia must clamp at Integer.MAX_VALUE on overflow");
  }

  private static void testNegativeStageHashWeeklyLockBlocked(Database db, P12WaveStateDao dao)
      throws Exception {
    int negStage = -12345;
    int negZeroPoolStage = -12346;
    int masterId = 3041;
    int memberId = 3042;
    insertCharacter(db, masterId, "NegHashMaster");
    insertCharacter(db, memberId, "NegHashMember");
    int guildId = insertGuild(db, "NegHashGuild", masterId, 5);
    insertMember(db, masterId, guildId, "MASTER");
    insertMember(db, memberId, guildId, "NORMAL");

    long now = System.currentTimeMillis();
    String liveWeek = RaidInstanceService.weekKey(Instant.ofEpochMilli(now));

    long run1 = GuildExpeditionService.startExpedition(dao, guildId, "NegHashGuild", negStage, 1000L);
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, run1, memberId, "NegHashMember", 1000L);
    L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, run1, 100L, masterId, liveWeek, now);

    try (Connection conn = db.open()) {
      require(L005ExpeditionAntiFarmGuard.hasWeeklyStageLock(conn, memberId, negStage, liveWeek, 0L),
          "hasWeeklyStageLock must return true for negative stageHash=" + negStage);
    }

    long run2 = GuildExpeditionService.startExpedition(dao, guildId, "NegHashGuild", negStage, 1000L);
    boolean damageBlocked = false;
    try {
      L005ExpeditionAntiFarmGuard.recordBossDamage(dao, run2, memberId, "NegHashMember", 500L);
    } catch (BusinessRejectionException expected) {
      damageBlocked = true;
    }
    require(damageBlocked, "recordBossDamage must reject locked member on negative stageHash=-12345");

    // Verify diamondPool == 0L writes guild_expedition_claim_lock consistently
    long runZero = GuildExpeditionService.startExpedition(dao, guildId, "NegHashGuild", negZeroPoolStage, 1000L);
    L005ExpeditionAntiFarmGuard.recordBossDamage(dao, runZero, memberId, "NegHashMember", 1000L);
    L005ExpeditionAntiFarmGuard.settleWithAntiFarm(dao, runZero, 0L, masterId, liveWeek, now);
    long lockCount = queryLong(db,
        "SELECT COUNT(*) FROM guild_expedition_claim_lock WHERE character_id=" + memberId
            + " AND stage_hash=" + negZeroPoolStage + " AND week_key='" + liveWeek + "'");
    require(lockCount == 1L, "diamondPool=0 settlement must persist weekly claim_lock consistently");
  }

  private static void testCrossWeekExpiredRunDamageRejected(Database db, P12WaveStateDao dao)
      throws Exception {
    int masterId = 3051;
    insertCharacter(db, masterId, "CrossWeekHero");
    int guildId = insertGuild(db, "CrossWeekGuild", masterId, 5);
    insertMember(db, masterId, guildId, "MASTER");

    long runId = GuildExpeditionService.startExpedition(dao, guildId, "CrossWeekGuild", STAGE_ALPHA, 1000L);
    exec(db, "UPDATE guild_expedition_run SET week_key = '" + WEEK_PREVIOUS + "' WHERE run_id = " + runId);

    boolean expiredRejected = false;
    try {
      L005ExpeditionAntiFarmGuard.recordBossDamage(dao, runId, masterId, "CrossWeekHero", 500L);
    } catch (BusinessRejectionException expected) {
      expiredRejected = true;
    }
    require(expiredRejected, "recordBossDamage must reject cross-week expired expedition run");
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
