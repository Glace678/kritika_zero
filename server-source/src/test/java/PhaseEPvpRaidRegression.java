// 【模块职责】Phase E1 独立回归测试：验证 SQLite PVP/Raid/排行榜/公会远征/小游戏真实闭环。
// 【上游入口与下游输出】使用 java.io.tmpdir 临时库，绝不触碰 ser/data/jfzr.db。
// 【线程模型与不变量】单 JVM 串行断言每项守恒、幂等、空库零假值与锁定拒入规则。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增 Phase E1 业务分支后在此补充正向与异常断言。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12RaidQueries;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RankingPersistenceService;

public final class PhaseEPvpRaidRegression {
  private PhaseEPvpRaidRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("phase-e1-test-");
    Path dbPath = dir.resolve("phase_e1.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      testEmptyLeaderboardsAndReadOnlyRaid(dao);
      testPvpLifecycleAndElo(dao);
      testRaidLockoutAndLoot(dao);
      raidMemberReplayAndFinishOrder(dao);
      testPopulatedLeaderboards(dao);
      testRankingBoundsSeasonAndSelfRank(dao);
      testGuildExpeditionDiamondConservation(dao);
      testPartyMiniGameRealScoring(dao);
      testOpcodeCoverageCounts();
      org.jfzr.pvp.arena.RoomSeatRegression.run(dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PhaseEPvpRaidRegression (all 7 suites passed)");
  }

  private static void testEmptyLeaderboardsAndReadOnlyRaid(P12WaveStateDao dao) {
    check(RankingPersistenceService.dpsLeaderboard(dao, "GLOBAL", 50).isEmpty(), "empty dps");
    check(RankingPersistenceService.combatPowerLeaderboard(dao, 50).isEmpty(), "empty cp");
    check(RankingPersistenceService.guildLeaderboard(dao, 50).isEmpty(), "empty guild");
    check(PvpMatchService.leaderboard(dao, 50).isEmpty(), "empty pvp");
    Map<String, Object> ov = new LinkedHashMap<>();
    RankingPersistenceService.handlePacket(dao, 99, null,
        new Packet(RankingPersistenceService.OP_TOP100_DPS, new byte[0]), ov);
    check(Long.valueOf(0L).equals(ov.get("TotalCount")), "zero total on empty db");
    check(Long.valueOf(0L).equals(ov.get("RankNumber")), "zero rank on empty db");
    check("".equals(ov.get("GuildName")), "no AetherGuild on empty db");
    check(Long.valueOf(0L).equals(ov.get("Dps")), "no fake 10000 DPS");
    List<Packet> replies = new ArrayList<>();
    var schema = P12BinaryWireCodec.route(RaidInstanceService.OP_REQ_RAID_LIST);
    P12RaidQueries.respond(dao, schema, replies::add);
    check(replies.size() == 1, "raid list reply emitted");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, replies.get(0).body());
    check(Boolean.FALSE.equals(decoded.get("IsSuccess")), "no table -> IsSuccess=false");
  }

  private static void testPvpLifecycleAndElo(P12WaveStateDao dao) {
    var q1 = PvpMatchService.enqueue(dao, 101, "Alpha", "RANKED_1V1");
    check(!q1.matched() && "QUEUED".equals(q1.status()), "first queued");
    var q2 = PvpMatchService.enqueue(dao, 102, "Beta", "RANKED_1V1");
    check(q2.matched() && q2.roomSerial() > 0 && q2.opponentId() == 101, "pair matched");
    var s = PvpMatchService.settleMatch(dao, q2.roomSerial(), 101, 102, false);
    check(s.winnerAfter() > s.winnerBefore(), "winner rating rises");
    check(s.loserAfter() < s.loserBefore(), "loser rating drops");
    expectReject(() -> PvpMatchService.settleMatch(dao, q2.roomSerial(), 101, 102, false), "double settle");
    expectReject(() -> PvpMatchService.settleMatch(dao, q2.roomSerial(), 101, 101, false), "self match");
    var hist = PvpMatchService.history(dao, 101, 10);
    check(hist.size() == 1 && hist.get(0).winnerId() == 101, "history persisted");
    var lb = PvpMatchService.leaderboard(dao, 10);
    check(lb.size() == 2 && lb.get(0).characterId() == 101 && lb.get(0).rank() == 1, "pvp lb order");
    var r1 = PvpMatchService.claimSeasonReward(dao, 101, PvpMatchService.DEFAULT_SEASON_ID);
    var r2 = PvpMatchService.claimSeasonReward(dao, 101, PvpMatchService.DEFAULT_SEASON_ID);
    check(r1.claimed() && r1.goldReward() > 0 && !r2.claimed(), "season reward idempotent");
  }

  private static void testRaidLockoutAndLoot(P12WaveStateDao dao) {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 201, 201L, "Lead", "SkyFort", "SKY_RAID", 3);
    check(raid > 0, "raid created");
    check(RaidInstanceService.joinRaid(dao, raid, 202, 202L, "Mate", 2, wk), "mate joined");
    check(RaidInstanceService.startRaid(dao, raid, 201, wk), "raid started");
    check(RaidInstanceService.advancePhase(dao, raid, 50) == 2, "phase 2");
    var clear = RaidInstanceService.completeRaidClear(dao, raid, wk, 1001L, 101L, "BossCore");
    long goldSum = clear.grants().stream().mapToLong(RaidInstanceService.RaidLootGrant::goldReward).sum();
    long diaSum = clear.grants().stream().mapToLong(RaidInstanceService.RaidLootGrant::diaReward).sum();
    check(goldSum == 1001L && diaSum == 101L, "raid loot exact conservation");
    check(RaidInstanceService.isLockedOut(dao, 201, "SKY_RAID", wk), "leader locked");
    expectReject(() -> RaidInstanceService.completeRaidClear(dao, raid, wk, 500L, 50L, "BossCore"),
        "double clear");
    int raid2 = RaidInstanceService.createRaid(dao, 203, 203L, "Fresh", "SkyFort2", "SKY_RAID", 3);
    check(!RaidInstanceService.joinRaid(dao, raid2, 201, 201L, "Lead", 1, wk), "locked member blocked");
    List<Packet> replies = new ArrayList<>();
    var schema = P12BinaryWireCodec.route(RaidInstanceService.OP_REQ_RAID_LIST);
    P12RaidQueries.respond(dao, schema, replies::add);
    var decoded = P12BinaryWireCodec.decodeReply(schema, replies.get(0).body());
    check(Boolean.TRUE.equals(decoded.get("IsSuccess")), "authoritative table -> IsSuccess=true");
  }

  private static void raidMemberReplayAndFinishOrder(P12WaveStateDao dao) throws Exception {
    String week = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 207, 207L, "Party", "Daily", "DAILY", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 208, 208L, "Two", 2, week), "first join");
    sendMemberAction(dao, 208, RaidInstanceService.OP_CHANGE_READY);
    sendMemberAction(dao, 208, RaidInstanceService.OP_JOIN_WAITING);
    check(RaidInstanceService.joinRaid(dao, raid, 208, 208L, "Two", 2, week), "ack repeated join");
    boolean keptSeat;
    try (var conn = dao.database().open(); var stmt = conn.prepareStatement(
        "SELECT is_ready,in_waiting_village FROM raid_member WHERE raid_serial=? AND character_id=208")) {
      stmt.setInt(1, raid);
      try (var rows = stmt.executeQuery()) {
        keptSeat = rows.next() && rows.getInt(1) == 1 && rows.getInt(2) == 1 && !rows.next();
      }
    }
    check(RaidInstanceService.startRaid(dao, raid, 207, week), "normal start");
    check(RaidInstanceService.failRaid(dao, raid), "normal failed outcome");
    boolean stayedFailed;
    try {
      RaidInstanceService.completeRaidClear(dao, raid, week, 21L, 3L, "Badge");
      stayedFailed = false;
    } catch (BusinessRejectionException rejected) {
      stayedFailed = rejected.getMessage() != null;
    }
    try (var conn = dao.database().open(); var stmt = conn.prepareStatement(
        "SELECT state, (SELECT count(*) FROM raid_loot_log WHERE raid_serial=?), "
            + "(SELECT count(*) FROM raid_weekly_lockout WHERE last_raid_serial=?) "
            + "FROM raid_instance WHERE raid_serial=?")) {
      for (int column = 1; column <= 3; column++) {
        stmt.setInt(column, raid);
      }
      try (var rows = stmt.executeQuery()) {
        stayedFailed &= rows.next() && "FAILED".equals(rows.getString(1))
            && rows.getInt(2) == 0 && rows.getInt(3) == 0;
      }
    }
    check(keptSeat && stayedFailed, "raid join kept ready/waiting=" + keptSeat
        + "; delayed clear kept failure=" + stayedFailed);
  }

  private static void sendMemberAction(P12WaveStateDao dao, int actor, int action) {
    RaidInstanceService.handlePacket(dao, actor, null, new Packet(action, new byte[0]), new LinkedHashMap<>());
  }

  private static void testPopulatedLeaderboards(P12WaveStateDao dao) throws Exception {
    RankingPersistenceService.recordDps(dao, 301, "FastLow", 1, 55, "GLOBAL", "RealGuildA", 50000L, 40000L, false);
    RankingPersistenceService.recordDps(dao, 302, "TopDps", 2, 65, "GLOBAL", "RealGuildB", 80000L, 35000L, true);
    RankingPersistenceService.recordDps(dao, 303, "TieFaster", 3, 60, "GLOBAL",
        "RealGuildA", 80000L, 29000L, true);
    var dps = RankingPersistenceService.dpsLeaderboard(dao, "GLOBAL", 10);
    check(dps.size() == 3 && dps.get(0).characterId() == 303 && dps.get(0).rank() == 1, "dps+time tiebreak");
    check(dps.get(1).characterId() == 302 && dps.get(2).characterId() == 301, "dps ranking order");
    RankingPersistenceService.recordCombatPower(dao, 301, "FastLow", 1, 55, "RealGuildA", 12000L);
    RankingPersistenceService.recordCombatPower(dao, 302, "TopDps", 2, 65, "RealGuildB", 25000L);
    var cp = RankingPersistenceService.combatPowerLeaderboard(dao, 10);
    check(cp.size() == 2 && cp.get(0).characterId() == 302 && cp.get(0).combatPower() == 25000L, "cp rank");
    try (Connection connection = dao.database().open(); Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT,"
          + " level INTEGER, notice_writer TEXT)");
      statement.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
      statement.execute("INSERT INTO game_guild VALUES(1,'IronWing',5,'BossA'),(2,'DawnBlade',8,'BossB')");
      statement.execute("INSERT INTO guild_member VALUES(301,1),(302,2)");
    }
    dao.upsertGuildCompetition(301, "COMPETITION", 900, 3);
    dao.upsertGuildCompetition(302, "COMPETITION", 400, 1);
    var gRank = RankingPersistenceService.guildLeaderboard(dao, 10);
    check(gRank.size() == 2 && "IronWing".equals(gRank.get(0).guildName())
        && gRank.get(0).totalScore() == 900L, "guild agg");
    Map<String, Object> ov = new LinkedHashMap<>();
    RankingPersistenceService.handleStageRank(dao, 302, null,
        RankingPersistenceService.OP_STAGE_REQUEST_ARENA_RANK, ov);
    check(Long.valueOf(2L).equals(ov.get("RankNumber"))
        && Long.valueOf(80000L).equals(ov.get("AttackPowerForSecond")), "stage rank real");
  }

  private static void testRankingBoundsSeasonAndSelfRank(P12WaveStateDao dao) throws Exception {
    testRankingBoundsAndAtomicUpsert(dao);
    testRankingSeasonAndSelfRank(dao);
  }

  private static void testRankingBoundsAndAtomicUpsert(P12WaveStateDao dao) {
    RankingPersistenceService.recordDps(dao, 9001, "MaxDps", 1, 60, "BOUNDS_TEST", "G", Long.MAX_VALUE, 1000L, false);
    RankingPersistenceService.recordDps(dao, 9002, "ZeroDps", 1, 60, "BOUNDS_TEST", "G", 0L, 1000L, false);
    RankingPersistenceService.recordDps(dao, 9003, "Slow", 1, 60, "BOUNDS_TEST", "G", 1000L, 86_400_001L, false);
    RankingPersistenceService.recordDps(dao, 9004, "BadLvl", 1, 201, "BOUNDS_TEST", "G", 1000L, 1000L, false);
    RankingPersistenceService.recordDps(dao, 9005, "BadCls", 101, 60, "BOUNDS_TEST", "G", 1000L, 1000L, false);
    RankingPersistenceService.recordDps(dao, 9006, "BadStage", 1, 60, "BAD STAGE!", "G", 1000L, 1000L, false);
    check(RankingPersistenceService.dpsLeaderboard(dao, "BOUNDS_TEST", 20).isEmpty(), "dps bounds rejected");
    check(RankingPersistenceService.dpsLeaderboard(dao, "BAD STAGE!", 20).isEmpty(), "bad stage rejected");
    RankingPersistenceService.recordCombatPower(dao, 9001, "MaxCp", 1, 60, "G", Long.MAX_VALUE);
    RankingPersistenceService.recordCombatPower(dao, 9002, "ZeroCp", 1, 60, "G", 0L);
    RankingPersistenceService.recordCombatPower(dao, 9003, "BadLvlCp", 1, 0, "G", 5000L);
    check(RankingPersistenceService.combatPowerLeaderboard(dao, 20).size() == 2, "cp bounds rejected");

    RankingPersistenceService.recordDps(dao, 310, "Hero", 2, 70, "ATOMIC_TEST", "G1", 90000L, 45000L, true);
    RankingPersistenceService.recordDps(dao, 310, "HeroNew", 2, 71, "ATOMIC_TEST", "G2", 50000L, 12000L, false);
    var atomic = RankingPersistenceService.dpsLeaderboard(dao, "ATOMIC_TEST", 10);
    check(atomic.size() == 1 && atomic.get(0).dps() == 90000L && atomic.get(0).clearTimeMs() == 45000L
        && atomic.get(0).overcome() && "HeroNew".equals(atomic.get(0).playerName()), "no cross-run mix");
    RankingPersistenceService.recordDps(dao, 310, "HeroNew", 2, 71, "ATOMIC_TEST", "G2", 90000L, 30000L, false);
    var faster = RankingPersistenceService.dpsLeaderboard(dao, "ATOMIC_TEST", 10);
    check(faster.size() == 1 && faster.get(0).clearTimeMs() == 30000L && !faster.get(0).overcome(),
        "same dps faster replaces atomically");
    RankingPersistenceService.recordDps(dao, 310, "HeroNew", 2, 71, "ATOMIC_TEST", "G2", 90000L, 0L, true);
    var keepPositive = RankingPersistenceService.dpsLeaderboard(dao, "ATOMIC_TEST", 10);
    check(keepPositive.get(0).clearTimeMs() == 30000L && !keepPositive.get(0).overcome(),
        "zero clear time does not overwrite positive");
  }

  private static void testRankingSeasonAndSelfRank(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("INSERT INTO rank_dps_record VALUES(310,'OldSeason',2,70,'ATOMIC_TEST','G1',95000,20000,1,'S0',1)");
    }
    var seasonFiltered = RankingPersistenceService.dpsLeaderboard(dao, "ATOMIC_TEST", 10);
    check(seasonFiltered.size() == 1 && seasonFiltered.get(0).dps() == 90000L, "season filter excludes S0");

    for (int i = 0; i < 102; i++) {
      RankingPersistenceService.recordDps(dao, 6001 + i, "Ranker" + i, 1, 60, "GLOBAL", "G",
          40000L - (i * 100L), 30000L, false);
    }
    long expectedDps = 40000L - (101 * 100L);
    Map<String, Object> stageOv = new LinkedHashMap<>();
    RankingPersistenceService.handleStageRank(dao, 6102, null,
        RankingPersistenceService.OP_STAGE_REQUEST_ARENA_RANK, stageOv);
    check(Long.valueOf(105L).equals(stageOv.get("RankNumber"))
        && Boolean.TRUE.equals(stageOv.get("IsMyRank"))
        && Long.valueOf(expectedDps).equals(stageOv.get("AttackPowerForSecond"))
        && Long.valueOf(105L).equals(stageOv.get("TotalRankCount")), "stage rank 105 exact");
    Map<String, Object> myDpsOv = new LinkedHashMap<>();
    RankingPersistenceService.handlePacket(dao, 6102, null,
        new Packet(RankingPersistenceService.OP_MY_DPS, new byte[0]), myDpsOv);
    check(Long.valueOf(105L).equals(myDpsOv.get("RankNumber"))
        && Long.valueOf(expectedDps).equals(myDpsOv.get("Dps"))
        && Long.valueOf(105L).equals(myDpsOv.get("TotalCount")), "OP_MY_DPS rank 105 exact");
  }

  private static void testGuildExpeditionDiamondConservation(P12WaveStateDao dao) {
    Map<String, Object> qOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, 401, null,
        new Packet(GuildExpeditionService.OP_MY_STAGE_RECORDS, new byte[0]), qOv);
    check("".equals(qOv.get("GuildName")) && Long.valueOf(0L).equals(qOv.get("RankNumber")),
        "empty exped zero fake");
    long run = GuildExpeditionService.startExpedition(dao, 1, "IronWing", 777, 1000L);
    check(GuildExpeditionService.recordBossDamage(dao, run, 401, "P1", 333L) == 667L, "dmg1");
    check(GuildExpeditionService.recordBossDamage(dao, run, 402, "P2", 333L) == 334L, "dmg2");
    check(GuildExpeditionService.recordBossDamage(dao, run, 403, "P3", 334L) == 0L, "boss defeated");
    var split = GuildExpeditionService.settleAndDistributeDiamonds(dao, run, 101L);
    long sum = split.shares().stream().mapToLong(GuildExpeditionService.MemberShare::diamonds).sum();
    check(sum == 101L && split.totalDamage() == 1000L, "diamond exact conservation 101");
    long wSum = GuildExpeditionService.walletDiamonds(dao, 401)
        + GuildExpeditionService.walletDiamonds(dao, 402)
        + GuildExpeditionService.walletDiamonds(dao, 403);
    check(wSum == 101L, "wallet conservation 101");
    expectReject(() -> GuildExpeditionService.settleAndDistributeDiamonds(dao, run, 101L), "double exped settle");
  }

  private static void testPartyMiniGameRealScoring(P12WaveStateDao dao) {
    long m = PartyMiniGameService.autoMatch(dao, 501, "M1", 1);
    long m2 = PartyMiniGameService.autoMatch(dao, 502, "M2", 1);
    check(m > 0 && m == m2, "minigame matched");
    check(PartyMiniGameService.selectMode(dao, m, 2), "mode changed");
    check(PartyMiniGameService.setReady(dao, m, 501, true), "ready 501");
    check(PartyMiniGameService.startMatch(dao, m, 501, 10000L), "started");
    var a1 = PartyMiniGameService.performAction(dao, m, 501, 6, 15000L);
    check(a1.newPos() == 6 && a1.deltaScore() == 105, "roll 6 -> tile 6 bonus 45 => 105 (not 100)");
    var a2 = PartyMiniGameService.performAction(dao, m, 502, 2, 16000L);
    check(a2.newPos() == 2 && a2.deltaScore() == 25, "roll 2 -> tile 2 => 25");
    var late = PartyMiniGameService.performAction(dao, m, 502, 4, 250000L);
    check(late.timeOverCount() == 1 && late.deltaScore() == 0, "timeout recorded");
    long lap = PartyMiniGameService.goalEventStage(dao, m, 501, 40000L);
    check(lap == 30000L, "real lap ms");
    var end1 = PartyMiniGameService.endEventStage(dao, m, 50000L);
    var end2 = PartyMiniGameService.endEventStage(dao, m, 50000L);
    check(end1.newlySettled() && !end2.newlySettled(), "end stage idempotent");
    var winner = end1.rankings().get(0);
    check(winner.characterId() == 501 && winner.rewardGold() > end1.rankings().get(1).rewardGold(),
        "winner reward higher");
  }

  private static void testOpcodeCoverageCounts() {
    check(PvpMatchService.SUPPORTED_OPCODES.size() == 57, "57 unique PvpSystem ops (62 wire rows)");
    check(RaidInstanceService.SUPPORTED_OPCODES.size() == 28, "28 RaidSystem ops");
    check(RankingPersistenceService.SUPPORTED_OPCODES.size() == 25, "25 RankSystem ops");
    check(GuildExpeditionService.SUPPORTED_OPCODES.size() == 6, "6 GuildExpeditionSystem ops");
    check(PartyMiniGameService.SUPPORTED_OPCODES.size() == 7, "7 PartyMiniGameSystem ops");
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAILED: " + msg);
    }
  }

  private static void expectReject(Runnable action, String label) {
    try {
      action.run();
      throw new AssertionError("Expected rejection for: " + label);
    } catch (BusinessRejectionException expected) {
      if (expected.getMessage() == null || expected.getMessage().isBlank()) {
        throw new AssertionError("Empty rejection message for: " + label);
      }
    }
  }
}