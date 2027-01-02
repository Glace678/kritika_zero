// 【模块职责】L006 冠军唯一性防双冠/零决赛守卫与弃权跨赛季隔离确定性回归测试。
// 【上游入口与下游输出】使用独立临时 SQLite 库验证 L006TournamentGuardService 与 L006TournamentStore 的防覆写与边界拒绝对齐。
// 【线程模型与不变量】单线程确定性断言：存量 WINNER/ENDED 不可被覆写、roundNumber<=0 与 0 场已结算决赛必拒、seasonId<=0 弃权必拒且零写入。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L006TournamentGuardService 或 L006TournamentStore 后须与 L006TournamentAntiCheatTest 一并运行。
package org.jfzr.expansion;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006TournamentGuardService;
import org.jfzr.expansion.l006.L006TournamentGuardService.CrownLockRow;
import org.jfzr.expansion.l006.L006TournamentGuardService.CrownResult;
import org.jfzr.expansion.l006.L006TournamentGuardService.ForfeitAdvanceResult;
import org.jfzr.pvp.PvpMatchService;

public final class L006TournamentGuardHardeningTest {
  private L006TournamentGuardHardeningTest() {}

  public static void main(String[] args) throws Exception {
    runWithDb("l006-harden-legacy-", L006TournamentGuardHardeningTest::testLegacyChampionBlocksSecondCrown);
    runWithDb("l006-harden-round-", L006TournamentGuardHardeningTest::testRejectInvalidRoundAndZeroSettledMatches);
    runWithDb("l006-harden-forfeit-", L006TournamentGuardHardeningTest::testForfeitCrossSeasonIsolation);
    runWithDb("l006-harden-sched-", L006TournamentGuardHardeningTest::testConditionalScheduleUpdateGuard);
    System.out.println("PASS: L006TournamentGuardHardeningTest (all 4 suites passed)");
  }

  @FunctionalInterface
  private interface DbSuite {
    void run(P12WaveStateDao dao) throws Exception;
  }

  private static void runWithDb(String prefix, DbSuite suite) throws Exception {
    Path dir = Files.createTempDirectory(prefix);
    Path dbPath = dir.resolve("l006_harden.db");
    try (Database db = new Database(dbPath.toString())) {
      suite.run(new P12WaveStateDao(db));
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void testLegacyChampionBlocksSecondCrown(P12WaveStateDao dao) throws Exception {
    long now = System.currentTimeMillis();

    // Case 1: Both entry state='WINNER' and schedule phase='ENDED' exist without l006_tourn_crown_lock
    int s1 = 101;
    PvpMatchService.configureTournamentSchedule(dao, s1, "ENDED", now - 60_000L, now + 600_000L, 1);
    execSql(dao, "UPDATE pvp_tournament_schedule SET current_round=2, winner_character_id=6001, "
        + "winner_player_name='LegacyChamp' WHERE season_id=" + s1);
    insertEntry(dao, s1, 6001, "LegacyChamp", "WINNER", 2, 1, now);
    insertEntry(dao, s1, 6002, "RivalB", "QUALIFIED_FINALS", 2, 0, now);
    insertSettledMatch(dao, s1, 2, 0, 6001, "LegacyChamp", 6002, "RivalB", 6001, "LegacyChamp", now);

    CrownResult res1 = L006TournamentGuardService.crownWinnerAtomic(dao, s1, 2, 6002, "RivalB", now + 10);
    check(!res1.crowned() && res1.alreadyCrowned(), "case1: second crown rejected as alreadyCrowned");
    check("ALREADY_CROWNED".equals(res1.reason()), "case1: reason is ALREADY_CROWNED, got " + res1.reason());
    check(res1.winnerOid() == 6001 && "LegacyChamp".equals(res1.winnerName()),
        "case1: returns original champion");
    CrownLockRow lock1 = L006TournamentGuardService.loadCrownedWinner(dao, s1);
    check(lock1 != null && lock1.winnerOid() == 6001 && "LegacyChamp".equals(lock1.winnerName()),
        "case1: crown lock backfilled with LegacyChamp");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_entry WHERE season_id=" + s1
        + " AND state='WINNER'") == 1, "case1: still exactly 1 WINNER entry");
    check("QUALIFIED_FINALS".equals(entryState(dao, s1, 6002)), "case1: RivalB not promoted to WINNER");
    check(queryInt(dao, "SELECT winner_character_id FROM pvp_tournament_schedule WHERE season_id=" + s1) == 6001,
        "case1: schedule winner_character_id untouched");
    check("LegacyChamp".equals(queryStr(dao, "SELECT winner_player_name FROM pvp_tournament_schedule WHERE season_id=" + s1)),
        "case1: schedule winner_player_name untouched");

    // Case 2: Entry-only legacy WINNER (schedule still FINALS, no lock)
    int s2 = 102;
    PvpMatchService.configureTournamentSchedule(dao, s2, "FINALS", now - 60_000L, now + 600_000L, 1);
    insertEntry(dao, s2, 6101, "EntryChamp", "WINNER", 1, 1, now);
    insertEntry(dao, s2, 6102, "RivalC", "QUALIFIED_FINALS", 1, 0, now);
    insertSettledMatch(dao, s2, 1, 0, 6101, "EntryChamp", 6102, "RivalC", 6101, "EntryChamp", now);

    CrownResult res2 = L006TournamentGuardService.crownWinnerAtomic(dao, s2, 1, 6102, "RivalC", now + 20);
    check(!res2.crowned() && res2.alreadyCrowned() && "ALREADY_CROWNED".equals(res2.reason()),
        "case2: entry-only legacy WINNER blocks RivalC");
    check(res2.winnerOid() == 6101 && "EntryChamp".equals(res2.winnerName()),
        "case2: returns EntryChamp");
    check("QUALIFIED_FINALS".equals(entryState(dao, s2, 6102)), "case2: RivalC untouched");

    // Case 3: Schedule-only legacy ENDED champion (no WINNER entry, no lock)
    int s3 = 103;
    PvpMatchService.configureTournamentSchedule(dao, s3, "ENDED", now - 60_000L, now + 600_000L, 1);
    execSql(dao, "UPDATE pvp_tournament_schedule SET current_round=1, winner_character_id=6201, "
        + "winner_player_name='SchedChamp' WHERE season_id=" + s3);
    insertEntry(dao, s3, 6202, "RivalD", "QUALIFIED_FINALS", 1, 0, now);
    insertSettledMatch(dao, s3, 1, 0, 6201, "SchedChamp", 6202, "RivalD", 6201, "SchedChamp", now);

    CrownResult res3 = L006TournamentGuardService.crownWinnerAtomic(dao, s3, 1, 6202, "RivalD", now + 30);
    check(!res3.crowned() && res3.alreadyCrowned() && "ALREADY_CROWNED".equals(res3.reason()),
        "case3: schedule-only ENDED champion blocks RivalD");
    check(res3.winnerOid() == 6201 && "SchedChamp".equals(res3.winnerName()),
        "case3: returns SchedChamp");
    check(queryInt(dao, "SELECT winner_character_id FROM pvp_tournament_schedule WHERE season_id=" + s3) == 6201,
        "case3: schedule winner_character_id untouched");
  }

  private static void testRejectInvalidRoundAndZeroSettledMatches(P12WaveStateDao dao)
      throws Exception {
    long now = System.currentTimeMillis();

    // Case 1: roundNumber <= 0 rejected even with 1 settled finals match
    int s1 = 201;
    PvpMatchService.configureTournamentSchedule(dao, s1, "FINALS", now - 60_000L, now + 600_000L, 1);
    insertEntry(dao, s1, 7001, "SoloA", "QUALIFIED_FINALS", 1, 0, now);
    insertEntry(dao, s1, 7002, "LoserA", "ELIMINATED", 1, 2, now);
    insertSettledMatch(dao, s1, 1, 0, 7001, "SoloA", 7002, "LoserA", 7001, "SoloA", now);

    CrownResult zeroRound = L006TournamentGuardService.crownWinnerAtomic(dao, s1, 0, 7001, "SoloA", now);
    check(!zeroRound.crowned() && !zeroRound.alreadyCrowned() && "INVALID_ROUND".equals(zeroRound.reason()),
        "roundNumber=0 rejected with INVALID_ROUND");
    CrownResult negRound = L006TournamentGuardService.crownWinnerAtomic(dao, s1, -2, 7001, "SoloA", now);
    check(!negRound.crowned() && !negRound.alreadyCrowned() && "INVALID_ROUND".equals(negRound.reason()),
        "roundNumber=-2 rejected with INVALID_ROUND");
    check(L006TournamentGuardService.loadCrownedWinner(dao, s1) == null, "no crown lock created on invalid round");
    check("QUALIFIED_FINALS".equals(entryState(dao, s1, 7001)), "SoloA stays QUALIFIED_FINALS");

    // Case 2: 0 settled finals matches rejected even when roundNumber > 0 and 1 contender exists
    int s2 = 202;
    PvpMatchService.configureTournamentSchedule(dao, s2, "FINALS", now - 60_000L, now + 600_000L, 1);
    insertEntry(dao, s2, 7101, "NoMatchHero", "QUALIFIED_FINALS", 1, 0, now);

    CrownResult zeroMatches = L006TournamentGuardService.crownWinnerAtomic(dao, s2, 1, 7101, "NoMatchHero", now);
    check(!zeroMatches.crowned() && !zeroMatches.alreadyCrowned()
        && "NO_SETTLED_FINALS_MATCH".equals(zeroMatches.reason()),
        "0 settled finals matches rejected with NO_SETTLED_FINALS_MATCH, got " + zeroMatches.reason());
    check(L006TournamentGuardService.loadCrownedWinner(dao, s2) == null, "no crown lock created on 0 matches");
    check("QUALIFIED_FINALS".equals(entryState(dao, s2, 7101)), "NoMatchHero stays QUALIFIED_FINALS");
    check("FINALS".equals(queryStr(dao, "SELECT phase FROM pvp_tournament_schedule WHERE season_id=" + s2)),
        "schedule phase stays FINALS");
  }

  private static void testForfeitCrossSeasonIsolation(P12WaveStateDao dao) throws Exception {
    int season = 5;
    int roomSerial = 9055;
    long now = System.currentTimeMillis();

    PvpMatchService.configureTournamentSchedule(dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
    insertEntry(dao, season, 8001, "RedA", "QUALIFIED_FINALS", 1, 0, now);
    insertEntry(dao, season, 8002, "BlueB", "QUALIFIED_FINALS", 1, 0, now);
    execSql(dao, "INSERT INTO pvp_room(room_serial,room_name,host_id,mode,battle_type,map_id,"
        + "max_players,fight_end_score,is_ranked,is_playing,state,updated_at) "
        + "VALUES(" + roomSerial + ",'Finals',8001,'TOURNAMENT_FINALS','DEATH_MATCH','PVP_MAP_1',"
        + "2,1,1,0,'WAITING'," + now + ")");
    execSql(dao, "INSERT INTO pvp_room_member(room_serial,character_id,player_name,team,slot_index,is_ready,joined_at) "
        + "VALUES(" + roomSerial + ",8001,'RedA',1,0,1," + now + ")");
    execSql(dao, "INSERT INTO pvp_tournament_match(season_id,round_number,slot_index,"
        + "red_character_id,red_player_name,blue_character_id,blue_player_name,"
        + "winner_character_id,winner_player_name,red_wins,blue_wins,room_serial,state,started_at,updated_at) "
        + "VALUES(" + season + ",1,0,8001,'RedA',8002,'BlueB',0,'',0,0," + roomSerial + ",'IN_ROOM'," + now + "," + now + ")");

    ForfeitAdvanceResult zeroSeason = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, 0, roomSerial, 8001, now + 1);
    check(!zeroSeason.settled() && "INVALID_ARGUMENT".equals(zeroSeason.reason()),
        "seasonId=0 rejected with INVALID_ARGUMENT, got " + zeroSeason.reason());

    ForfeitAdvanceResult negSeason = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, -1, roomSerial, 8001, now + 2);
    check(!negSeason.settled() && "INVALID_ARGUMENT".equals(negSeason.reason()),
        "seasonId=-1 rejected with INVALID_ARGUMENT, got " + negSeason.reason());

    ForfeitAdvanceResult wrongSeason = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, 99, roomSerial, 8001, now + 3);
    check(!wrongSeason.settled() && "SEASON_MISMATCH".equals(wrongSeason.reason()),
        "mismatched seasonId=99 rejected with SEASON_MISMATCH, got " + wrongSeason.reason());

    // Verify zero DB mutations occurred across all 3 rejected calls
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomSerial)),
        "room stays WAITING after rejected forfeits");
    check("IN_ROOM".equals(queryStr(dao, "SELECT state FROM pvp_tournament_match WHERE room_serial=" + roomSerial)),
        "match stays IN_ROOM after rejected forfeits");
    check("QUALIFIED_FINALS".equals(entryState(dao, season, 8001)),
        "RedA stays QUALIFIED_FINALS after rejected forfeits");

    // Matching seasonId settles and crowns normally
    ForfeitAdvanceResult ok = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, roomSerial, 8001, now + 4);
    check(ok.settled() && ok.crowned() && ok.winnerId() == 8002,
        "matching seasonId=5 settles forfeit and crowns BlueB");
  }

  private static void testConditionalScheduleUpdateGuard(P12WaveStateDao dao) throws Exception {
    int season = 301;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, season, "ENDED", now - 60_000L, now + 600_000L, 1);
    execSql(dao, "UPDATE pvp_tournament_schedule SET current_round=2, winner_character_id=9001, "
        + "winner_player_name='OrigChamp' WHERE season_id=" + season);

    Class<?> storeClass = Class.forName("org.jfzr.expansion.l006.L006TournamentStore");
    Method method = storeClass.getDeclaredMethod(
        "recordScheduleWinnerEnded",
        Connection.class, int.class, int.class, int.class, String.class, long.class);
    method.setAccessible(true);

    dao.runAtomic(true, conn -> {
      try {
        method.invoke(null, conn, season, 3, 9002, "Hijacker", now + 100);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
      return null;
    });

    check(queryInt(dao, "SELECT winner_character_id FROM pvp_tournament_schedule WHERE season_id=" + season) == 9001,
        "conditional ON CONFLICT DO UPDATE preserves existing winner_character_id");
    check("OrigChamp".equals(queryStr(dao, "SELECT winner_player_name FROM pvp_tournament_schedule WHERE season_id=" + season)),
        "conditional ON CONFLICT DO UPDATE preserves existing winner_player_name");
  }

  private static void insertEntry(
      P12WaveStateDao dao, int season, int charId, String name, String state,
      int finalsRound, int finalsRank, long now) throws Exception {
    execSql(dao, "INSERT INTO pvp_tournament_entry(season_id,character_id,player_name,state,"
        + "prelim_wins,prelim_losses,reward_claimed,finals_round,finals_rank,room_serial,updated_at) "
        + "VALUES(" + season + "," + charId + ",'" + name + "','" + state + "',2,0,0,"
        + finalsRound + "," + finalsRank + ",0," + now + ")");
  }

  private static void insertSettledMatch(
      P12WaveStateDao dao, int season, int round, int slot,
      int redId, String redName, int blueId, String blueName,
      int winnerId, String winnerName, long now) throws Exception {
    execSql(dao, "INSERT INTO pvp_tournament_match(season_id,round_number,slot_index,"
        + "red_character_id,red_player_name,blue_character_id,blue_player_name,"
        + "winner_character_id,winner_player_name,red_wins,blue_wins,room_serial,state,started_at,updated_at) "
        + "VALUES(" + season + "," + round + "," + slot + "," + redId + ",'" + redName + "',"
        + blueId + ",'" + blueName + "'," + winnerId + ",'" + winnerName + "',1,0,0,'SETTLED',"
        + now + "," + now + ")");
  }

  private static String entryState(P12WaveStateDao dao, int season, int charId) throws Exception {
    return queryStr(dao, "SELECT state FROM pvp_tournament_entry WHERE season_id=" + season
        + " AND character_id=" + charId);
  }

  private static void execSql(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
