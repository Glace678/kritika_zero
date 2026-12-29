// 【模块职责】Phase E1 独立回归测试：验证 SQLite PVP/Raid/排行榜/公会远征/小游戏真实闭环。
// 【上游入口与下游输出】使用 java.io.tmpdir 临时库，绝不触碰 ser/data/jfzr.db。
// 【线程模型与不变量】单 JVM 串行断言每项守恒、幂等、空库零假值与锁定拒入规则。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增 Phase E1 业务分支后在此补充正向与异常断言。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12RaidQueries;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;

public final class PhaseEPvpRaidRegression {
  private PhaseEPvpRaidRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("phase-e1-test-");
    Path dbPath = dir.resolve("phase_e1.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      testEmptyLeaderboardsAndReadOnlyRaid(dao);
      testDisconnectEmptyDbNoTables(dao);
      testPvpLifecycleAndElo(dao);
      testRaidLockoutAndLoot(dao);
      raidMemberReplayAndFinishOrder(dao);
      testPopulatedLeaderboards(dao);
      testGuildExpeditionDiamondConservation(dao);
      testPartyMiniGameRealScoring(dao);
      testOpcodeCoverageCounts();
      org.jfzr.pvp.arena.RoomSeatRegression.run(dao);
      testDisconnectCleanupAndForfeit(dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PhaseEPvpRaidRegression (all 9 suites passed)");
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

  private static void testDisconnectEmptyDbNoTables(P12WaveStateDao dao) throws Exception {
    PvpMatchService.onDisconnect(dao, 999);
    RaidInstanceService.onDisconnect(dao, 999);
    PartyMiniGameService.onDisconnect(dao, 999);
    AutoBattleRooms.onDisconnect(dao, 999);
    P12ProgressionMiscService.clearAutoBattleState(999);
    try (Connection conn = dao.database().open()) {
      for (String table : List.of("pvp_match_queue", "pvp_room", "raid_instance",
          "minigame_match", "p14_auto_room", "p14_auto_seat")) {
        check(!PvpMatchService.hasTable(conn, table), "empty disconnect created table " + table);
      }
    }
  }

  private static void testDisconnectCleanupAndForfeit(P12WaveStateDao dao) throws Exception {
    testPvpDisconnect(dao);
    testRaidDisconnect(dao);
    testMiniGameDisconnect(dao);
    testAutoBattleDisconnect(dao);
  }

  private static void testPvpDisconnect(P12WaveStateDao dao) throws Exception {
    PvpMatchService.enqueue(dao, 801, "Q801", "RANKED_1V1");
    check(queryInt(dao, "SELECT count(*) FROM pvp_match_queue WHERE character_id=801") == 1, "queued 801");
    PvpMatchService.onDisconnect(dao, 801);
    PvpMatchService.onDisconnect(dao, 801);
    check(queryInt(dao, "SELECT count(*) FROM pvp_match_queue WHERE character_id=801") == 0, "dequeued 801");

    int waitRoom = PvpMatchService.createRoom(dao, 802, "H802", "Wait", "1V1", "Arena01", 2, 3, true);
    check(PvpMatchService.joinRoom(dao, waitRoom, 803, "G803", 2), "803 joined wait room");
    PvpMatchService.onDisconnect(dao, 802);
    check(queryInt(dao, "SELECT host_id FROM pvp_room WHERE room_serial=" + waitRoom) == 803, "host transferred");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + waitRoom)), "still waiting");
    PvpMatchService.onDisconnect(dao, 803);
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + waitRoom)), "empty settled");

    int rankedRoom = PvpMatchService.createRoom(dao, 804, "R804", "Ranked", "1V1", "Arena01", 2, 3, true);
    check(PvpMatchService.joinRoom(dao, rankedRoom, 805, "R805", 2), "805 joined ranked");
    PvpMatchService.handlePacket(dao, 804, null, new Packet(PvpMatchService.OP_START_PVP, new byte[0]),
        new LinkedHashMap<>());
    PvpMatchService.onDisconnect(dao, 804);
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + rankedRoom)),
        "ranked playing settled");
    check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + rankedRoom) == 805,
        "opponent awarded win");
    int r805 = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=805");
    int r804 = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=804");
    check(r805 > 1500 && r804 < 1500, "ranked disconnect updated Glicko-2");
    PvpMatchService.onDisconnect(dao, 804);
    check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + rankedRoom) == 1,
        "ranked disconnect idempotent");

    int unrankedRoom = PvpMatchService.createRoom(dao, 806, "U806", "Practice", "1V1", "Arena01", 2, 3, false);
    check(PvpMatchService.joinRoom(dao, unrankedRoom, 807, "U807", 2), "807 joined unranked");
    PvpMatchService.handlePacket(dao, 806, null, new Packet(PvpMatchService.OP_START_PVP, new byte[0]),
        new LinkedHashMap<>());
    PvpMatchService.onDisconnect(dao, 806);
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + unrankedRoom)),
        "unranked settled");
    check(queryInt(dao, "SELECT count(*) FROM pvp_match_history WHERE room_serial=" + unrankedRoom) == 0,
        "unranked disconnect no rating settlement");
  }

  private static void testRaidDisconnect(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 811, 8110L, "RL1", "DiscRaid", "DISC_R1", 3);
    check(RaidInstanceService.joinRaid(dao, raid, 812, 8120L, "RM2", 2, wk), "812 joined raid");
    try (Connection conn = dao.database().open(); PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO raid_join_requester(raid_serial,character_id,account_id,player_name,region_id,"
            + "level,class_type,requested_at) VALUES(?,813,8130,'Req','DISC_R1',50,1,1)")) {
      ps.setInt(1, raid);
      ps.executeUpdate();
    }
    RaidInstanceService.onDisconnect(dao, 813);
    check(queryInt(dao, "SELECT count(*) FROM raid_join_requester WHERE character_id=813") == 0, "requester cleared");
    RaidInstanceService.onDisconnect(dao, 811);
    check(queryInt(dao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raid) == 812, "leader transferred");
    check(queryInt(dao, "SELECT leader_account_id FROM raid_instance WHERE raid_serial=" + raid) == 8120,
        "leader account transferred");
    RaidInstanceService.onDisconnect(dao, 812);
    check("DISBANDED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + raid)),
        "empty raid disbanded");
    check(queryInt(dao, "SELECT is_recruit FROM raid_instance WHERE raid_serial=" + raid) == 0, "recruit closed");

    int prog = RaidInstanceService.createRaid(dao, 814, 8140L, "RL3", "ProgRaid", "DISC_R2", 3);
    check(RaidInstanceService.startRaid(dao, prog, 814, wk), "prog raid started");
    RaidInstanceService.onDisconnect(dao, 814);
    RaidInstanceService.onDisconnect(dao, 814);
    check("FAILED".equals(queryStr(dao, "SELECT state FROM raid_instance WHERE raid_serial=" + prog)),
        "empty in-progress raid failed");
    check(queryInt(dao, "SELECT count(*) FROM raid_loot_log WHERE raid_serial=" + prog) == 0, "no raid loot");
    check(queryInt(dao, "SELECT count(*) FROM raid_weekly_lockout WHERE last_raid_serial=" + prog) == 0,
        "no weekly lockout");
  }

  private static void testMiniGameDisconnect(P12WaveStateDao dao) throws Exception {
    long lobby = PartyMiniGameService.autoMatch(dao, 821, "MG1", 9);
    PartyMiniGameService.onDisconnect(dao, 821);
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + lobby)),
        "empty lobby ended");
    check(queryInt(dao, "SELECT reward_granted FROM minigame_match WHERE match_id=" + lobby) == 1,
        "empty lobby closed without reward");

    long play = PartyMiniGameService.autoMatch(dao, 822, "MG2", 10);
    PartyMiniGameService.autoMatch(dao, 823, "MG3", 10);
    PartyMiniGameService.autoMatch(dao, 824, "MG4", 10);
    check(PartyMiniGameService.startMatch(dao, play, 822, 1000L), "minigame started");
    PartyMiniGameService.onDisconnect(dao, 822);
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + play)),
        "minigame continues with 2 players");
    check(queryInt(dao, "SELECT active_actor_id FROM minigame_match WHERE match_id=" + play) == 823,
        "turn advanced to next player");
    PartyMiniGameService.onDisconnect(dao, 823);
    PartyMiniGameService.onDisconnect(dao, 823);
    check("ENDED".equals(queryStr(dao, "SELECT state FROM minigame_match WHERE match_id=" + play)),
        "minigame ended when <2 players");
    check(queryInt(dao, "SELECT reward_granted FROM minigame_match WHERE match_id=" + play) == 1,
        "minigame marked reward_granted on abort");
  }

  private static void testAutoBattleDisconnect(P12WaveStateDao dao) throws Exception {
    dao.runAtomic(true, conn -> {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS p14_auto_room("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, stage_id TEXT NOT NULL,"
            + "owner_id INTEGER NOT NULL UNIQUE, cost INTEGER NOT NULL CHECK(cost=0))");
        st.execute("CREATE TABLE IF NOT EXISTS p14_auto_seat("
            + "character_id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + "room_id INTEGER NOT NULL REFERENCES p14_auto_room(id) ON DELETE CASCADE,"
            + "seat INTEGER NOT NULL CHECK(seat IN(0,1)), state TEXT NOT NULL,"
            + "UNIQUE(room_id,seat), UNIQUE(room_id,account_id))");
        st.execute("CREATE TABLE IF NOT EXISTS p14_auto_card("
            + "character_id INTEGER NOT NULL REFERENCES p14_auto_seat(character_id) ON DELETE CASCADE,"
            + "card_id TEXT NOT NULL, pos_x INTEGER NOT NULL, pos_y INTEGER NOT NULL,"
            + "PRIMARY KEY(character_id,card_id), UNIQUE(character_id,pos_x,pos_y))");
        st.execute("INSERT INTO p14_auto_room(id,title,stage_id,owner_id,cost) VALUES(50,'Duel','RgCd01_St01',831,0)");
        st.execute("INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) VALUES"
            + "(831,8310,50,0,'LOCKED'),(832,8320,50,1,'POSITIONED')");
        st.execute("INSERT INTO p14_auto_card(character_id,card_id,pos_x,pos_y) VALUES"
            + "(831,'CardA',0,0),(832,'CardB',0,0)");
      }
      return null;
    });
    AutoBattleRooms.onDisconnect(dao, 832);
    P12ProgressionMiscService.clearAutoBattleState(832);
    check("IDLE".equals(P12ProgressionMiscService.currentAutoBattleState(832)), "autobattle cache cleared");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_seat WHERE character_id=832") == 0, "guest seat freed");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM p14_auto_seat WHERE character_id=831")),
        "owner reset to WAITING");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_card") == 0, "all cards cleared");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=50 AND winner_id=831"
        + " AND loser_id=832 AND seed_hex='FORFEIT_DISCONNECT'") == 1, "forfeit battle log recorded");
    check(queryInt(dao, "SELECT rating FROM p14_auto_rating WHERE character_id=831") > 1000, "owner elo up");
    check(queryInt(dao, "SELECT rating FROM p14_auto_rating WHERE character_id=832") < 1000, "guest elo down");
    check("LEFT".equals(queryStr(dao, "SELECT status FROM p12_autobattle_session WHERE character_id=832")),
        "guest session LEFT");
    check("ROOM_OPEN".equals(queryStr(dao, "SELECT status FROM p12_autobattle_session WHERE character_id=831")),
        "owner session ROOM_OPEN");

    dao.runAtomic(true, conn -> {
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) VALUES"
            + "(832,8320,50,1,'WAITING')");
      }
      return null;
    });
    AutoBattleRooms.onDisconnect(dao, 831);
    AutoBattleRooms.onDisconnect(dao, 831);
    P12ProgressionMiscService.clearAutoBattleState(831);
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_room WHERE id=50") == 0, "owner disconnect disbanded room");
    check(queryInt(dao, "SELECT count(*) FROM p14_auto_seat WHERE room_id=50") == 0, "all seats cascaded");
    check("LEFT".equals(queryStr(dao, "SELECT status FROM p12_autobattle_session WHERE character_id=831")),
        "owner session LEFT");
    check("LEFT".equals(queryStr(dao, "SELECT status FROM p12_autobattle_session WHERE character_id=832")),
        "disbanded guest session LEFT");
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for: " + sql);
      return rs.getInt(1);
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for: " + sql);
      return rs.getString(1);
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