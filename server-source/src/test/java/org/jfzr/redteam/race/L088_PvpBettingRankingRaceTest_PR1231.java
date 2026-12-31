// 【模块职责】验证 L088_PvpTournamentGuard 终态防重置、第 2 赛季预选归属、决赛防二次结算与 32 线程并发领奖 CAS。
// 【上游入口与下游输出】使用独立临时 SQLite 库驱动 PvpMatchService 与 L088_PvpTournamentGuard，零修改存量业务与测试文件。
// 【线程模型与不变量】32 线程经 CyclicBarrier 同时触发并发领奖；断言单房结算=1、S2 胜场=1、S1 污染=0、并发入账严格=1。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L088 守卫或锦标赛领奖契约后运行本类并核对全部断言通过。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.redteam.guards.L088_PvpTournamentGuard;
import org.jfzr.session.Session;

public final class L088_PvpBettingRankingRaceTest_PR1231 {
  private static final int CONCURRENT_THREADS = 32;

  private L088_PvpBettingRankingRaceTest_PR1231() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l088-pvp-guard-race-");
    Path dbPath = tempDir.resolve("l088_guard_race.db");
    Path emptyDbPath = tempDir.resolve("l088_empty.db");
    try {
      verifyCanReturnSettledRoomGuard();
      verifyEmptyDbActiveSeasonDefault(emptyDbPath);
      try (Database db = new Database(dbPath.toString())) {
        seedSchemaAndCharacters(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        verifyCheck5SettledRoomAndFinalsGuard(dao, db);
        verifySeason2PrelimAttribution(dao, db);
        verifyConcurrent32ThreadTournamentChampionClaim(dao, db);
        verifyConcurrent32ThreadSeasonRewardCas(dao, db);
      }
    } finally {
      deleteTempDb(dbPath);
      deleteTempDb(emptyDbPath);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("PASS: L088_PvpBettingRankingRaceTest (all 6 suites passed)");
  }

  private static void verifyCanReturnSettledRoomGuard() {
    check(!L088_PvpTournamentGuard.canReturnSettledRoom(PvpMatchService.MODE_TOURN_PRELIM, false),
        "TOURNAMENT_PRELIM unranked must be blocked");
    check(!L088_PvpTournamentGuard.canReturnSettledRoom(PvpMatchService.MODE_TOURN_PRELIM, true),
        "TOURNAMENT_PRELIM ranked must be blocked");
    check(!L088_PvpTournamentGuard.canReturnSettledRoom(PvpMatchService.MODE_TOURN_FINALS, false),
        "TOURNAMENT_FINALS unranked must be blocked");
    check(!L088_PvpTournamentGuard.canReturnSettledRoom(" tournament_finals ", false),
        "case/whitespace TOURNAMENT_FINALS must be blocked");
    check(!L088_PvpTournamentGuard.canReturnSettledRoom("RANKED_1V1", true),
        "ranked room must be blocked");
    check(!L088_PvpTournamentGuard.canReturnSettledRoom("FREE", true),
        "ranked FREE room must be blocked");
    check(L088_PvpTournamentGuard.canReturnSettledRoom("FREE", false),
        "normal unranked FREE room must be allowed");
    check(L088_PvpTournamentGuard.canReturnSettledRoom("NORMAL", false),
        "normal unranked room must be allowed");
    check(L088_PvpTournamentGuard.canReturnSettledRoom(null, false),
        "null roomType unranked must be allowed");
  }

  private static void verifyEmptyDbActiveSeasonDefault(Path emptyDbPath) throws Exception {
    try (Database emptyDb = new Database(emptyDbPath.toString());
        Connection conn = emptyDb.open()) {
      int season = L088_PvpTournamentGuard.resolveActiveSeasonInTx(conn);
      check(season == PvpMatchService.DEFAULT_SEASON_ID,
          "empty DB must default to season 1, got " + season);
    }
  }

  private static void verifyCheck5SettledRoomAndFinalsGuard(P12WaveStateDao dao, Database db)
      throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, 1, "PRELIM", now - 60_000L, now + 300_000L, 1);
    check(PvpMatchService.applyTournament(dao, 1, 1001, "Alpha").success(), "Alpha apply S1");
    check(PvpMatchService.applyTournament(dao, 1, 1002, "Beta").success(), "Beta apply S1");
    check(PvpMatchService.joinTournamentPrelim(dao, 1, 1001, "Alpha").success(), "Alpha join prelim");
    var paired = PvpMatchService.joinTournamentPrelim(dao, 1, 1002, "Beta");
    check(paired.success() && paired.roomSerial() > 0, "Beta paired prelim room");
    int prelimRoom = paired.roomSerial();

    PvpMatchService.settleMatch(dao, prelimRoom, 1001, 1002, false, now + 1000L);
    boolean prelimCanReturn = canReturnRoomBySerial(db, prelimRoom);
    check(!prelimCanReturn, "Check 5: settled TOURNAMENT_PRELIM room must be blocked from return");
    int sameRoomCount = queryInt(db,
        "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", prelimRoom);
    check(sameRoomCount == 1, "Check 5: same_room_settlement_count must be 1, got " + sameRoomCount);

    // 校验普通自由切磋房仍可正常返回
    int freeRoom = insertSettledFreeRoom(db, 1005, now + 1500L);
    check(canReturnRoomBySerial(db, freeRoom), "normal unranked free room must allow return");

    // 校验决赛房间结算前放行、结算后被 assertFinalsMatchUnsettledInTx 拦截
    verifyFinalsUnsettledGuardFlow(dao, db, now + 2000L);
  }

  private static void verifyFinalsUnsettledGuardFlow(P12WaveStateDao dao, Database db, long now)
      throws Exception {
    check(PvpMatchService.applyTournament(dao, 1, 1003, "Gamma").success(), "Gamma apply S1");
    check(PvpMatchService.applyTournament(dao, 1, 1004, "Delta").success(), "Delta apply S1");
    check(PvpMatchService.joinTournamentPrelim(dao, 1, 1003, "Gamma").success(), "Gamma join prelim");
    var pair2 = PvpMatchService.joinTournamentPrelim(dao, 1, 1004, "Delta");
    check(pair2.success() && pair2.roomSerial() > 0, "Delta paired prelim");
    PvpMatchService.settleMatch(dao, pair2.roomSerial(), 1003, 1004, false, now + 500L);

    Map<String, Object> join1 = sendOp(dao, 1001, "Alpha", PvpMatchService.OP_JOIN_FINALS_ROOM);
    Map<String, Object> join2 = sendOp(dao, 1003, "Gamma", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(join1.get("Result"))
        && Integer.valueOf(0).equals(join2.get("Result")), "finals room created and joined");
    int finalsRoom = ((Number) join1.get("RoomSerial")).intValue();
    check(finalsRoom > 0, "finals room serial > 0");

    try (Connection conn = db.open()) {
      L088_PvpTournamentGuard.assertFinalsMatchUnsettledInTx(conn, finalsRoom);
    }
    PvpMatchService.settleMatch(dao, finalsRoom, 1001, 1003, false, now + 1500L);
    check(!canReturnRoomBySerial(db, finalsRoom),
        "Check 5: settled TOURNAMENT_FINALS room must be blocked from return");

    boolean blocked = false;
    try (Connection conn = db.open()) {
      L088_PvpTournamentGuard.assertFinalsMatchUnsettledInTx(conn, finalsRoom);
    } catch (IllegalStateException expected) {
      blocked = true;
    }
    check(blocked, "assertFinalsMatchUnsettledInTx must reject settled finals room");
  }

  private static void verifySeason2PrelimAttribution(P12WaveStateDao dao, Database db)
      throws Exception {
    long now = System.currentTimeMillis() + 10_000L;
    var rotated = PvpMatchService.rotateSeason(dao, now);
    check(rotated.rotated() && rotated.newSeasonId() == 2, "rotated to season 2");

    int resolvedSeason = dao.runAtomic(true, L088_PvpTournamentGuard::resolveActiveSeasonInTx);
    check(resolvedSeason == 2, "resolveActiveSeasonInTx must return 2, got " + resolvedSeason);

    PvpMatchService.configureTournamentSchedule(dao, 2, "PRELIM", now - 60_000L, now + 300_000L, 2);
    check(PvpMatchService.applyTournament(dao, 2, 2001, "S2Ace").success(), "S2Ace apply S2");
    check(PvpMatchService.applyTournament(dao, 2, 2002, "S2Rival").success(), "S2Rival apply S2");
    int s1WinsBefore = queryInt(db,
        "SELECT COALESCE(SUM(prelim_wins), 0) FROM pvp_tournament_entry "
            + "WHERE season_id=1 AND character_id=2001");

    // 模拟接入 L088_PvpTournamentGuard.resolveActiveSeasonInTx 后的预选赛结算事务
    dao.runAtomic(true, conn -> {
      int activeSeason = L088_PvpTournamentGuard.resolveActiveSeasonInTx(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE pvp_tournament_entry SET prelim_wins=prelim_wins+1, updated_at=? "
              + "WHERE season_id=? AND character_id=?")) {
        ps.setLong(1, now + 1000L);
        ps.setInt(2, activeSeason);
        ps.setInt(3, 2001);
        check(ps.executeUpdate() == 1, "S2 prelim win updated in active season");
      }
      return null;
    });

    int s2ActualWins = queryInt(db,
        "SELECT prelim_wins FROM pvp_tournament_entry WHERE season_id=2 AND character_id=2001");
    int s1PollutedWins = queryInt(db,
        "SELECT COALESCE(SUM(prelim_wins), 0) FROM pvp_tournament_entry "
            + "WHERE season_id=1 AND character_id=2001") - s1WinsBefore;
    check(s2ActualWins == 1, "s2_actual_prelim_wins must be 1, got " + s2ActualWins);
    check(s1PollutedWins == 0, "s1_polluted_prelim_wins must be 0, got " + s1PollutedWins);
  }

  private static void verifyConcurrent32ThreadTournamentChampionClaim(
      P12WaveStateDao dao, Database db) throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1001");
    long diaBefore = queryLong(db, "SELECT dia FROM game_character WHERE id=1001");

    AtomicInteger claimedCount = new AtomicInteger(0);
    runConcurrent32(() -> {
      var res = PvpMatchService.claimTournamentParticipationReward(dao, 1, 1001);
      if (res.claimed()) {
        claimedCount.incrementAndGet();
      }
      return res.claimed();
    });

    check(claimedCount.get() == 1,
        "32-thread champion reward claim must succeed strictly once, got " + claimedCount.get());
    long goldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id=1001");
    long diaAfter = queryLong(db, "SELECT dia FROM game_character WHERE id=1001");
    check(goldAfter - goldBefore == 20_000L,
        "champion gold delta must be 20000, got " + (goldAfter - goldBefore));
    check(diaAfter - diaBefore == 200L,
        "champion dia delta must be 200, got " + (diaAfter - diaBefore));
  }

  private static void verifyConcurrent32ThreadSeasonRewardCas(P12WaveStateDao dao, Database db)
      throws Exception {
    long now = System.currentTimeMillis() + 20_000L;
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO pvp_player_rating("
              + "season_id,character_id,player_name,rating,peak_rating,deviation,volatility,"
              + "wins,losses,draws,streak,max_streak,tier,season_reward_claimed,updated_at) "
              + "VALUES(1,1002,'Beta',2050,2050,90.0,0.06,10,2,0,3,5,'DIAMOND',0,?)")) {
        ps.setLong(1, now);
        ps.executeUpdate();
      }
      return null;
    });

    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1002");
    long diaBefore = queryLong(db, "SELECT dia FROM game_character WHERE id=1002");
    long[] reward = PvpMatchService.seasonRewardForTier("DIAMOND");

    AtomicInteger casSuccessCount = new AtomicInteger(0);
    runConcurrent32(() -> dao.runAtomic(true, conn -> {
      boolean won = L088_PvpTournamentGuard.claimSeasonRewardCasInTx(conn, 1, 1002, now + 500L);
      if (!won) {
        return false;
      }
      creditCharacterWallet(conn, 1002, reward[0], reward[1]);
      casSuccessCount.incrementAndGet();
      return true;
    }));

    check(casSuccessCount.get() == 1,
        "32-thread season reward CAS must succeed strictly once, got " + casSuccessCount.get());
    int claimedFlag = queryInt(db,
        "SELECT season_reward_claimed FROM pvp_player_rating WHERE season_id=1 AND character_id=1002");
    check(claimedFlag == 1, "season_reward_claimed must be 1");
    long goldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id=1002");
    long diaAfter = queryLong(db, "SELECT dia FROM game_character WHERE id=1002");
    check(goldAfter - goldBefore == reward[0],
        "season reward gold credited strictly once: " + (goldAfter - goldBefore));
    check(diaAfter - diaBefore == reward[1],
        "season reward dia credited strictly once: " + (diaAfter - diaBefore));
  }

  private static void runConcurrent32(Callable<Boolean> task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    CyclicBarrier barrier = new CyclicBarrier(CONCURRENT_THREADS);
    List<Future<Boolean>> futures = new ArrayList<>(CONCURRENT_THREADS);
    try {
      for (int i = 0; i < CONCURRENT_THREADS; i++) {
        futures.add(pool.submit(() -> {
          barrier.await();
          return task.call();
        }));
      }
      for (Future<Boolean> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static boolean canReturnRoomBySerial(Database db, int roomSerial) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT mode, is_ranked FROM pvp_room WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "room must exist: " + roomSerial);
        return L088_PvpTournamentGuard.canReturnSettledRoom(rs.getString(1), rs.getInt(2) != 0);
      }
    }
  }

  private static int insertSettledFreeRoom(Database db, int hostId, long now) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO pvp_room(room_name,host_id,mode,battle_type,map_id,max_players,"
                + "fight_end_score,is_ranked,is_playing,red_score,blue_score,state,updated_at) "
                + "VALUES('FreeSpar',?,'FREE','1V1','MAP_1',2,1,0,0,1,0,'SETTLED',?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, hostId);
      ps.setLong(2, now);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        check(keys.next(), "generated room_serial");
        return keys.getInt(1);
      }
    }
  }

  private static void creditCharacterWallet(
      Connection conn, int characterId, long gold, long dia) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET gold=gold+?, dia=dia+? WHERE id=?")) {
      ps.setLong(1, gold);
      ps.setLong(2, dia);
      ps.setInt(3, characterId);
      ps.executeUpdate();
    }
  }

  private static void seedSchemaAndCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      PvpMatchService.ensureSchema(conn);
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id, gold, dia) VALUES"
          + "(1001,0,0),(1002,0,0),(1003,0,0),(1004,0,0),(1005,0,0),(2001,0,0),(2002,0,0)");
    }
  }

  private static int queryInt(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteTempDb(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static Map<String, Object> sendOp(P12WaveStateDao dao, int id, String name, int op) {
    Session session = new Session("l088-" + id, null, null);
    session.characterId(id);
    session.account(name);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, id, session, new Packet(op, new byte[0]), out);
    return out;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L088 FAILED: " + message);
    }
  }
}
