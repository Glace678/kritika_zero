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

  private static void testPartyMiniGameRealScoring(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      stmt.execute("INSERT OR IGNORE INTO game_character(id, gold, dia) VALUES(500, 0, 0),(501, 0, 0),(502, 0, 0)");
    }
    for (int i = 0; i < 3; i++) {
      Map<String, Object> ov = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(dao, 500, null,
          new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), ov);
      check(!Integer.valueOf(0).equals(ov.get("Result")), "unstarted end packet rejected");
    }
    check(queryLong(dao, "SELECT COUNT(*) FROM minigame_match") == 0L, "unstarted end creates no room");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=500") == 0L, "unstarted end grants zero gold");

    long m = PartyMiniGameService.autoMatch(dao, 501, "M1", 1);
    long m2 = PartyMiniGameService.autoMatch(dao, 502, "M2", 1);
    check(m > 0 && m == m2, "minigame matched");
    check(PartyMiniGameService.autoMatch(dao, 501, "M1", 1) == m, "single active room per player");
    check(!PartyMiniGameService.selectMode(dao, m, 502, 2), "non-host cannot select mode");
    check(PartyMiniGameService.selectMode(dao, m, 501, 2), "host mode changed");
    check(PartyMiniGameService.setReady(dao, m, 501, true), "ready 501");
    check(!PartyMiniGameService.startMatch(dao, m, 501, 10000L), "cannot start until all ready");
    check(PartyMiniGameService.setReady(dao, m, 502, true), "ready 502");
    check(!PartyMiniGameService.startMatch(dao, m, 502, 10000L), "non-host cannot start");
    check(PartyMiniGameService.startMatch(dao, m, 501, 10000L), "host started");

    expectReject(() -> PartyMiniGameService.performAction(dao, m, 502, 2, 14000L), "out of turn action");
    var a1 = PartyMiniGameService.performAction(dao, m, 501, 6, 15000L);
    check(a1.newPos() == 6 && a1.deltaScore() == 105 && a1.nextActorId() == 502,
        "roll 6 -> tile 6 bonus 45 => 105 and rotates to 502");
    var a2 = PartyMiniGameService.performAction(dao, m, 502, 2, 16000L);
    check(a2.newPos() == 2 && a2.deltaScore() == 25 && a2.nextActorId() == 501,
        "roll 2 -> tile 2 => 25 and rotates to 501");
    expectReject(() -> PartyMiniGameService.goalEventStage(dao, m, 501, 20000L), "goal before lap");
    expectReject(() -> PartyMiniGameService.endEventStage(dao, m, 25000L), "early end rejected");

    PartyMiniGameService.performAction(dao, m, 501, 6, 21000L);
    PartyMiniGameService.performAction(dao, m, 502, 2, 22000L);
    PartyMiniGameService.performAction(dao, m, 501, 6, 23000L);
    PartyMiniGameService.performAction(dao, m, 502, 2, 24000L);
    var lapMove = PartyMiniGameService.performAction(dao, m, 501, 6, 25000L);
    check(lapMove.newPos() == 0, "501 completed full lap");
    var late = PartyMiniGameService.performAction(dao, m, 502, 4, 250000L);
    check(late.timeOverCount() == 1 && late.deltaScore() == 0, "timeout recorded");

    long lap = PartyMiniGameService.goalEventStage(dao, m, 501, 40000L);
    check(lap == 30000L, "real lap ms");
    long scoreAfterGoal = queryLong(dao,
        "SELECT score FROM minigame_player WHERE match_id=" + m + " AND character_id=501");
    expectReject(() -> PartyMiniGameService.goalEventStage(dao, m, 501, 41000L), "duplicate goal");
    check(queryLong(dao,
        "SELECT score FROM minigame_player WHERE match_id=" + m + " AND character_id=501") == scoreAfterGoal,
        "duplicate goal keeps score unchanged");

    PartyMiniGameService.performAction(dao, m, 501, 1, 42000L);
    PartyMiniGameService.performAction(dao, m, 502, 1, 43000L);
    expectReject(() -> PartyMiniGameService.performAction(dao, m, 501, 1, 44000L), "exceeds max_rounds");

    var end1 = PartyMiniGameService.endEventStage(dao, m, 50000L);
    var end2 = PartyMiniGameService.endEventStage(dao, m, 50000L);
    check(end1.newlySettled() && !end2.newlySettled(), "end stage idempotent");
    var winner = end1.rankings().get(0);
    check(winner.characterId() == 501 && winner.rewardGold() > end1.rankings().get(1).rewardGold(),
        "winner reward higher");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=501") == winner.rewardGold(),
        "winner gold credited once");

    long capRoom = PartyMiniGameService.autoMatch(dao, 511, "C1", 3);
    check(PartyMiniGameService.autoMatch(dao, 512, "C2", 3) == capRoom, "cap player 2");
    check(PartyMiniGameService.autoMatch(dao, 513, "C3", 3) == capRoom, "cap player 3");
    check(PartyMiniGameService.autoMatch(dao, 514, "C4", 3) == capRoom, "cap player 4");
    long overflowRoom = PartyMiniGameService.autoMatch(dao, 515, "C5", 3);
    check(overflowRoom > 0L && overflowRoom != capRoom, "5th player routed to new lobby");
  }

  private static long queryLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement stmt = conn.createStatement();
        var rs = stmt.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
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