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
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;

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
      testPvpStateMachineAndRewardHardening(dir);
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
    var beforeClose = PvpMatchService.claimSeasonReward(dao, 101, PvpMatchService.DEFAULT_SEASON_ID);
    check(!beforeClose.claimed() && beforeClose.goldReward() == 0L && beforeClose.diaReward() == 0L,
        "season reward blocked before season close");
    check(PvpMatchService.closeSeason(dao, PvpMatchService.DEFAULT_SEASON_ID), "season closed");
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

  private static void testPvpStateMachineAndRewardHardening(Path dir) throws Exception {
    Path dbPath = dir.resolve("pvp_hardening.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character VALUES(801,0,0),(802,0,0),(803,0,0),(804,0,0),(805,0,0),(806,0,0)");
      }
      verifyZeroMatchAndSeasonRewardGates(dao);
      verifyWaitingUnrankedAndScoreGuards(dao);
      verifyRoomExclusivityAndKickGuards(dao);
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void verifyZeroMatchAndSeasonRewardGates(P12WaveStateDao dao) throws Exception {
    int zeroMatchRoom = PvpMatchService.createRoom(dao, 801, "ZeroMatch", "Practice", "1V1", "Arena01", 2, 3, false);
    check(zeroMatchRoom > 0, "zero-match room created");
    var beforeEnd = PvpMatchService.claimSeasonReward(dao, 801, PvpMatchService.DEFAULT_SEASON_ID);
    check(!beforeEnd.claimed() && beforeEnd.goldReward() == 0L && beforeEnd.diaReward() == 0L, "zero-match claim blocked");
    check(Integer.valueOf(1).equals(sendPvp(dao, 801, "ZeroMatch", PvpMatchService.OP_TOURN_PART_REWARD, new byte[0])),
        "zero-match tourn reward blocked");
    check(walletTotal(dao, 801) == 0L, "zero-match wallet unchanged before close");
    var q1 = PvpMatchService.enqueue(dao, 802, "RankedA", "RANKED_1V1");
    var q2 = PvpMatchService.enqueue(dao, 803, "RankedB", "RANKED_1V1");
    check(!q1.matched() && q2.matched(), "ranked pair matched");
    PvpMatchService.settleMatch(dao, q2.roomSerial(), 802, 803, false);
    var activeSeasonClaim = PvpMatchService.claimSeasonReward(dao, 802, PvpMatchService.DEFAULT_SEASON_ID);
    check(!activeSeasonClaim.claimed() && walletTotal(dao, 802) == 0L, "active season claim blocked");
    check(PvpMatchService.closeSeason(dao, PvpMatchService.DEFAULT_SEASON_ID), "close season 1");
    var zeroAfterClose = PvpMatchService.claimSeasonReward(dao, 801, PvpMatchService.DEFAULT_SEASON_ID);
    check(!zeroAfterClose.claimed() && walletTotal(dao, 801) == 0L, "zero-match still blocked after close");
    var validClaim = PvpMatchService.claimSeasonReward(dao, 802, PvpMatchService.DEFAULT_SEASON_ID);
    var repeatClaim = PvpMatchService.claimSeasonReward(dao, 802, PvpMatchService.DEFAULT_SEASON_ID);
    check(validClaim.claimed() && !repeatClaim.claimed() && walletTotal(dao, 802) > 0L, "valid claim idempotent");
  }

  private static void verifyWaitingUnrankedAndScoreGuards(P12WaveStateDao dao) throws Exception {
    int room = PvpMatchService.createRoom(dao, 804, "Host804", "Casual", "PARTY", "Arena01", 4, 3, false);
    check(room > 0, "casual room created");
    check(PvpMatchService.joinRoom(dao, room, 805, "Mate805", 1), "same team joined");
    check(Integer.valueOf(1).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_START_PVP, new byte[0])),
        "start blocked without opposing team");
    check(PvpMatchService.joinRoom(dao, room, 806, "Opp806", 2), "opposing team joined");
    check(Integer.valueOf(1).equals(sendPvp(dao, 806, "Opp806", PvpMatchService.OP_START_PVP, new byte[0])),
        "non-host start blocked");
    check(Integer.valueOf(1).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_START_PVP, new byte[0])),
        "unready start blocked");
    expectReject(() -> PvpMatchService.settleMatch(dao, room, 804, 806, false), "settle WAITING room");
    check(Integer.valueOf(1).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_GIVE_UP, new byte[0])),
        "forfeit WAITING room rejected");
    check(matchHistoryCount(dao, room) == 0, "no history written for WAITING room");
    sendPvp(dao, 805, "Mate805", PvpMatchService.OP_READY, new byte[0]);
    sendPvp(dao, 806, "Opp806", PvpMatchService.OP_READY, new byte[0]);
    check(Integer.valueOf(0).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_START_PVP, new byte[0])),
        "host starts ready room");
    check(Integer.valueOf(1).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_ADD_SCORE, new byte[0])),
        "OP_ADD_SCORE rejected");
    check(Integer.valueOf(1).equals(sendPvp(dao, 804, "Host804", PvpMatchService.OP_WIN_SUBSTAGE, new byte[0])),
        "OP_WIN_SUBSTAGE rejected");
    check(memberScore(dao, room, 804) == 0, "client score forgery kept score at 0");
    expectReject(() -> PvpMatchService.settleMatch(dao, room, 804, 805, false), "same-team settle rejected");
    expectReject(() -> PvpMatchService.settleMatch(dao, room, 804, 801, false), "cross-room settle rejected");
    var unranked = PvpMatchService.settleMatch(dao, room, 804, 806, false);
    check(unranked.winnerAfter() == unranked.winnerBefore() && unranked.loserAfter() == unranked.loserBefore(),
        "unranked settle preserves rating");
    check(ratingStatsUnchanged(dao, 804) && ratingRowAbsent(dao, 806), "unranked settle does not touch ratings");
    check(matchHistoryCount(dao, room) == 1, "unranked settle records history");
  }

  private static void verifyRoomExclusivityAndKickGuards(P12WaveStateDao dao) {
    int roomA = PvpMatchService.createRoom(dao, 810, "Host810", "RoomA", "1V1", "Arena01", 2, 3, false);
    check(roomA > 0, "roomA created");
    check(PvpMatchService.createRoom(dao, 810, "Host810", "RoomB", "1V1", "Arena01", 2, 3, false) == 0,
        "active member cannot create second room");
    check("IN_ACTIVE_ROOM".equals(PvpMatchService.enqueue(dao, 810, "Host810", "RANKED_1V1").status()),
        "active member cannot enqueue");
    byte[] kickSelf = RoleListBuilder.wstr("Host810");
    check("FAIL".equals(sendPvp(dao, 810, "Host810", PvpMatchService.OP_KICK, kickSelf)),
        "host cannot kick self");
    check(PvpMatchService.joinRoom(dao, roomA, 811, "Guest811", 2), "guest joined roomA");
    int roomC = PvpMatchService.createRoom(dao, 812, "Host812", "RoomC", "1V1", "Arena01", 2, 3, false);
    check(roomC > 0 && !PvpMatchService.joinRoom(dao, roomC, 811, "Guest811", 2),
        "active member cannot join second room");
    sendPvp(dao, 811, "Guest811", PvpMatchService.OP_READY, new byte[0]);
    check(Integer.valueOf(0).equals(sendPvp(dao, 810, "Host810", PvpMatchService.OP_START_PVP, new byte[0])),
        "roomA started");
    byte[] kickGuest = RoleListBuilder.wstr("Guest811");
    check("FAIL".equals(sendPvp(dao, 810, "Host810", PvpMatchService.OP_KICK, kickGuest)),
        "cannot kick in PLAYING room");
    check(!PvpMatchService.joinRoom(dao, roomA, 813, "Late813", 2), "cannot join PLAYING room");
    var queued = PvpMatchService.enqueue(dao, 814, "Queued814", "RANKED_1V1");
    check(!queued.matched() && "QUEUED".equals(queued.status()), "814 queued");
    check(PvpMatchService.createRoom(dao, 814, "Queued814", "QueuedRoom", "1V1", "Arena01", 2, 3, false) == 0,
        "queued player cannot create room");
    check(!PvpMatchService.joinRoom(dao, roomC, 814, "Queued814", 2), "queued player cannot join room");
  }

  private static Object sendPvp(P12WaveStateDao dao, int id, String account, int op, byte[] body) {
    Session session = new Session("pvp-" + id, null, null);
    session.characterId(id);
    session.account(account);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, id, session, new Packet(op, body), out);
    return out.get("Result");
  }

  private static long walletTotal(P12WaveStateDao dao, int id) throws Exception {
    try (var conn = dao.database().open();
        var ps = conn.prepareStatement("SELECT gold + dia FROM game_character WHERE id=?")) {
      ps.setInt(1, id);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int matchHistoryCount(P12WaveStateDao dao, int room) throws Exception {
    try (var conn = dao.database().open();
        var ps = conn.prepareStatement("SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?")) {
      ps.setInt(1, room);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int memberScore(P12WaveStateDao dao, int room, int id) throws Exception {
    try (var conn = dao.database().open();
        var ps = conn.prepareStatement("SELECT score FROM pvp_room_member WHERE room_serial=? AND character_id=?")) {
      ps.setInt(1, room);
      ps.setInt(2, id);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static boolean ratingStatsUnchanged(P12WaveStateDao dao, int id) throws Exception {
    try (var conn = dao.database().open();
        var ps = conn.prepareStatement("SELECT rating, wins, losses, draws FROM pvp_player_rating WHERE character_id=?")) {
      ps.setInt(1, id);
      try (var rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1500 && rs.getInt(2) == 0 && rs.getInt(3) == 0 && rs.getInt(4) == 0;
      }
    }
  }

  private static boolean ratingRowAbsent(P12WaveStateDao dao, int id) throws Exception {
    try (var conn = dao.database().open();
        var ps = conn.prepareStatement("SELECT 1 FROM pvp_player_rating WHERE character_id=?")) {
      ps.setInt(1, id);
      try (var rs = ps.executeQuery()) {
        return !rs.next();
      }
    }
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