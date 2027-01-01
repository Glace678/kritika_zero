// 【模块职责】验证 L006 决赛加冕门禁、奇数轮空配对、弃权原子写序回滚与 Connection 级事务重载无死锁。
// 【上游入口与下游输出】使用 java.io.tmpdir 隔离 SQLite 库驱动 L006TournamentGuardService 与 PvpMatchService 完整链路。
// 【线程模型与不变量】覆盖预赛期零误加冕、3/5 人奇数决赛树零卡死、非成员拒入零污染、异常全回滚与嵌套事务零死锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L006TournamentGuardService 或 L006TournamentStore 后必须运行本测试。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006TournamentGuardService;
import org.jfzr.expansion.l006.L006TournamentGuardService.CrownLockRow;
import org.jfzr.expansion.l006.L006TournamentGuardService.CrownResult;
import org.jfzr.expansion.l006.L006TournamentGuardService.ForfeitAdvanceResult;
import org.jfzr.expansion.l006.L006TournamentGuardService.UpdateCancelResult;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;

public final class L006FinalsBracketGuardTest {
  private L006FinalsBracketGuardTest() {}

  public static void main(String[] args) throws Exception {
    runWithDb("l006-reg-gate-", L006FinalsBracketGuardTest::testRegistrationPhaseEarlyForfeitDoesNotCrown);
    runWithDb("l006-odd-3-", L006FinalsBracketGuardTest::testThreePlayerOddBracketByePairingAndCrown);
    runWithDb("l006-odd-5-", L006FinalsBracketGuardTest::testFivePlayerOddBracketByePairingAndCrown);
    runWithDb("l006-member-tx-", L006FinalsBracketGuardTest::testMemberCheckIdempotencyAndAtomicRollback);
    runWithDb("l006-conn-overload-", L006FinalsBracketGuardTest::testConnectionOverloadsInsideOuterRunAtomic);
    System.out.println("PASS: L006FinalsBracketGuardTest (all 5 suites passed)");
  }

  @FunctionalInterface
  private interface DbSuite {
    void run(P12WaveStateDao dao) throws Exception;
  }

  private static void runWithDb(String prefix, DbSuite suite) throws Exception {
    Path dir = Files.createTempDirectory(prefix);
    Path dbPath = dir.resolve("l006_bracket.db");
    try (Database db = new Database(dbPath.toString())) {
      suite.run(new P12WaveStateDao(db));
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void testRegistrationPhaseEarlyForfeitDoesNotCrown(P12WaveStateDao dao)
      throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(
        dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);

    // Qualify first 2 players while another player remains REGISTERED / PRELIM_MATCHING
    qualifyPlayer(dao, season, 6001, "EarlyA", 6101, "PrelimLoserA");
    qualifyPlayer(dao, season, 6002, "EarlyB", 6102, "PrelimLoserB");
    check(PvpMatchService.applyTournament(dao, season, 6003, "StillPrelim").success(), "apply 6003");
    check(PvpMatchService.joinTournamentPrelim(dao, season, 6003, "StillPrelim").success(), "prelim 6003");
    check("PRELIM_MATCHING".equals(entryState(dao, season, 6003)), "6003 is PRELIM_MATCHING");

    int room1 = joinFinalsRoom(dao, season, 6001, "EarlyA");
    int room1b = joinFinalsRoom(dao, season, 6002, "EarlyB");
    check(room1 > 0 && room1 == room1b, "EarlyA and EarlyB entered R1 finals room");

    ForfeitAdvanceResult res = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, room1, 6001, now + 10);
    check(res.settled(), "early forfeit settled");
    check(!res.crowned(), "early forfeit during REGISTRATION must NOT crown");
    check(res.winnerId() == 6002 && "EarlyB".equals(res.winnerName()), "EarlyB awarded win");
    check(L006TournamentGuardService.loadCrownedWinner(dao, season) == null, "no crown lock written");
    check("REGISTRATION".equals(queryStr(dao, "SELECT phase FROM pvp_tournament_schedule WHERE season_id=1")),
        "schedule phase stays REGISTRATION");
    check("QUALIFIED_FINALS".equals(entryState(dao, season, 6002)), "EarlyB stays QUALIFIED_FINALS");
    check(queryInt(dao, "SELECT room_serial FROM pvp_tournament_entry WHERE season_id=1 AND character_id=6002") == 0,
        "EarlyB room_serial cleared to 0");
    check("ELIMINATED".equals(entryState(dao, season, 6001)), "EarlyA marked ELIMINATED");

    // Direct crownWinnerAtomic also rejected during REGISTRATION
    CrownResult phaseRej = L006TournamentGuardService.crownWinnerAtomic(
        dao, season, 1, 6002, "EarlyB", now + 20);
    check(!phaseRej.crowned() && "PHASE_NOT_FINALS".equals(phaseRej.reason()),
        "crown rejected while phase is REGISTRATION: " + phaseRej);

    // Even if schedule switches to FINALS, remaining REGISTERED/PRELIM_MATCHING still blocks crowning
    PvpMatchService.configureTournamentSchedule(
        dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
    CrownResult prelimRej = L006TournamentGuardService.crownWinnerAtomic(
        dao, season, 1, 6002, "EarlyB", now + 30);
    check(!prelimRej.crowned() && "PRELIM_OR_REGISTERED_REMAIN".equals(prelimRej.reason()),
        "crown rejected while REGISTERED/PRELIM_MATCHING remain: " + prelimRej);
    check(L006TournamentGuardService.loadCrownedWinner(dao, season) == null, "still no crown lock");
  }

  private static void testThreePlayerOddBracketByePairingAndCrown(P12WaveStateDao dao)
      throws Exception {
    int season = 2;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(
        dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);

    // Qualify 3 players: 7001 vs 7002 paired in R1; 7003 gets a R1 bye (finals_round=1)
    qualifyPlayer(dao, season, 7001, "OddA", 7101, "Dum1");
    qualifyPlayer(dao, season, 7002, "OddB", 7102, "Dum2");
    qualifyPlayer(dao, season, 7003, "OddC", 7103, "Dum3");
    PvpMatchService.configureTournamentSchedule(
        dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
    execSql(dao, "UPDATE pvp_tournament_entry SET state='ELIMINATED' WHERE season_id=2 AND state='REGISTERED'");

    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=2 AND round_number=1") == 1,
        "exactly 1 round-1 match for 3 finalists");
    check(queryInt(dao, "SELECT finals_round FROM pvp_tournament_entry WHERE season_id=2 AND character_id=7003") == 1,
        "OddC starts at finals_round=1 with bye");

    // R1: 7001 joins WAITING room and forfeits -> 7002 advances to R2 and auto-pairs with bye player 7003!
    int r1Room = joinFinalsRoom(dao, season, 7001, "OddA");
    ForfeitAdvanceResult f1 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, r1Room, 7001, now + 10);
    check(f1.settled() && !f1.crowned(), "R1 forfeit settled without crowning");
    check(f1.winnerId() == 7002 && f1.nextRound() == 2, "OddB advances to round 2");
    check(queryInt(dao, "SELECT finals_round FROM pvp_tournament_entry WHERE season_id=2 AND character_id=7003") == 2,
        "bye player OddC aligned to finals_round=2");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=2 AND round_number=2 AND state='SCHEDULED'") == 1,
        "R2 match auto-paired between OddC and OddB");

    // R2 (Final): 7002 and 7003 join -> 7003 forfeits -> 7002 crowned unique champion!
    int r2RoomA = joinFinalsRoom(dao, season, 7002, "OddB");
    int r2RoomB = joinFinalsRoom(dao, season, 7003, "OddC");
    check(r2RoomA > 0 && r2RoomA == r2RoomB, "OddB and OddC share R2 finals room");
    ForfeitAdvanceResult f2 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, r2RoomA, 7003, now + 20);
    check(f2.settled() && f2.crowned(), "R2 forfeit crowns unique champion");
    check(f2.winnerId() == 7002 && "OddB".equals(f2.winnerName()), "OddB crowned");
    check("WINNER".equals(entryState(dao, season, 7002)), "OddB entry is WINNER");
    check("ENDED".equals(queryStr(dao, "SELECT phase FROM pvp_tournament_schedule WHERE season_id=2")),
        "season 2 schedule ENDED");
    CrownLockRow lock = L006TournamentGuardService.loadCrownedWinner(dao, season);
    check(lock != null && lock.winnerOid() == 7002 && "OddB".equals(lock.winnerName()),
        "crown lock holds OddB");
  }

  private static void testFivePlayerOddBracketByePairingAndCrown(P12WaveStateDao dao)
      throws Exception {
    int season = 3;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(
        dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);

    for (int i = 1; i <= 5; i++) {
      qualifyPlayer(dao, season, 7500 + i, "Five" + i, 7600 + i, "Dum" + i);
    }
    PvpMatchService.configureTournamentSchedule(
        dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
    execSql(dao, "UPDATE pvp_tournament_entry SET state='ELIMINATED' WHERE season_id=3 AND state='REGISTERED'");

    // R1 has 2 matches (7501 vs 7502, 7503 vs 7504) and 7505 gets bye
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=3 AND round_number=1") == 2,
        "2 round-1 matches for 5 finalists");

    // Match 1: 7501 forfeits -> 7502 advances to R2 and auto-pairs with bye 7505
    int m1Room = joinFinalsRoom(dao, season, 7501, "Five1");
    ForfeitAdvanceResult r1 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, m1Room, 7501, now + 10);
    check(r1.settled() && !r1.crowned(), "5-player M1 settled");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=3 AND round_number=2 AND state='SCHEDULED'") == 1,
        "5-player R2 match created between bye 7505 and M1 winner 7502");

    // Match 2: 7503 forfeits -> 7504 advances to R2 (waits for M3)
    int m2Room = joinFinalsRoom(dao, season, 7503, "Five3");
    ForfeitAdvanceResult r2 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, m2Room, 7503, now + 20);
    check(r2.settled() && !r2.crowned(), "5-player M2 settled");

    // Match 3 (R2: 7505 vs 7502): 7502 forfeits -> 7505 advances to R3 and auto-pairs with 7504 (R2 -> R3)!
    int m3Room = joinFinalsRoom(dao, season, 7502, "Five2");
    ForfeitAdvanceResult r3 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, m3Room, 7502, now + 30);
    check(r3.settled() && !r3.crowned(), "5-player R2 settled");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=3 AND round_number=3 AND state='SCHEDULED'") == 1,
        "5-player R3 final auto-paired between 7504 and 7505");

    // Match 4 (R3: 7504 vs 7505): 7504 forfeits -> 7505 crowned!
    int m4Room = joinFinalsRoom(dao, season, 7504, "Five4");
    ForfeitAdvanceResult r4 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, m4Room, 7504, now + 40);
    check(r4.settled() && r4.crowned() && r4.winnerId() == 7505, "5-player champion 7505 crowned");
  }

  private static void testMemberCheckIdempotencyAndAtomicRollback(P12WaveStateDao dao)
      throws Exception {
    int season = 4;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(
        dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);
    qualifyPlayer(dao, season, 8001, "MemA", 8101, "DumA");
    qualifyPlayer(dao, season, 8002, "MemB", 8102, "DumB");
    PvpMatchService.configureTournamentSchedule(
        dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
    execSql(dao, "UPDATE pvp_tournament_entry SET state='ELIMINATED' WHERE season_id=4 AND state='REGISTERED'");

    // Only 8001 joins WAITING room; 8002 has NOT joined yet
    int roomSerial = joinFinalsRoom(dao, season, 8001, "MemA");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomSerial)),
        "room is WAITING");

    // 1. Forged forfeit by outsider 8999 -> rejected, zero room/match pollution
    ForfeitAdvanceResult outsiderRej = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, roomSerial, 8999, now + 5);
    check(!outsiderRej.settled() && "NOT_ROOM_MEMBER".equals(outsiderRej.reason()),
        "outsider forged forfeit rejected: " + outsiderRej);

    // 2. Forged forfeit targeting unjoined opponent 8002 -> rejected (unjoined opponent NOT penalized!)
    ForfeitAdvanceResult unjoinedRej = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, roomSerial, 8002, now + 6);
    check(!unjoinedRej.settled() && "NOT_ROOM_MEMBER".equals(unjoinedRej.reason()),
        "unjoined opponent forfeit rejected: " + unjoinedRej);
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomSerial)),
        "room stays WAITING after rejected forfeits");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + roomSerial) == 1,
        "room member intact after rejected forfeits");
    check("QUALIFIED_FINALS".equals(entryState(dao, season, 8001))
        && "QUALIFIED_FINALS".equals(entryState(dao, season, 8002)),
        "both finalists remain QUALIFIED_FINALS");

    // 3. Controlled rollback test: temporarily delete winner entry row -> 0-row winner update must roll back match & loser!
    execSql(dao, "DELETE FROM pvp_tournament_entry WHERE season_id=4 AND character_id=8002");
    ForfeitAdvanceResult rollbackRes = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, roomSerial, 8001, now + 7);
    check(!rollbackRes.settled() && "FORFEIT_WINNER_UPDATE_FAILED".equals(rollbackRes.reason()),
        "missing winner entry triggers controlled rollback: " + rollbackRes);
    check(!"SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_tournament_match WHERE room_serial=" + roomSerial)),
        "match settlement rolled back completely");
    check("QUALIFIED_FINALS".equals(entryState(dao, season, 8001)),
        "loser elimination rolled back completely");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomSerial)),
        "room remains WAITING after rollback");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + roomSerial) == 1,
        "room member remains intact after rollback");

    // Restore 8002 entry row
    execSql(dao, "INSERT INTO pvp_tournament_entry(season_id,character_id,player_name,state,"
        + "prelim_wins,prelim_losses,reward_claimed,finals_round,finals_rank,room_serial,updated_at) "
        + "VALUES(4,8002,'MemB','QUALIFIED_FINALS',1,0,0,1,0,0," + now + ")");

    // 4. Concurrently already-settled match -> idempotent reject with zero room/member mutation
    execSql(dao, "UPDATE pvp_tournament_match SET state='SETTLED' WHERE room_serial=" + roomSerial);
    ForfeitAdvanceResult alreadySettled = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, roomSerial, 8001, now + 8);
    check(!alreadySettled.settled() && "MATCH_NOT_ACTIVE".equals(alreadySettled.reason()),
        "already settled match rejected idempotently: " + alreadySettled);
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomSerial)),
        "room untouched when match already settled");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + roomSerial) == 1,
        "room member untouched when match already settled");

    // Restore match to IN_ROOM, then 8001 (in-room member) leaves WAITING room -> 8002 wins cleanly
    execSql(dao, "UPDATE pvp_tournament_match SET state='IN_ROOM' WHERE room_serial=" + roomSerial);
    ForfeitAdvanceResult ok = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, roomSerial, 8001, now + 9);
    check(ok.settled() && ok.crowned() && ok.winnerId() == 8002,
        "in-room WAITING leaver 8001 forfeits to unjoined opponent 8002");
  }

  private static void testConnectionOverloadsInsideOuterRunAtomic(P12WaveStateDao dao)
      throws Exception {
    int season = 5;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(
        dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);
    check(PvpMatchService.applyTournament(dao, season, 9009, "RegCancel").success(), "apply 9009");

    // 1. Call handleUpdateCancelInTxn inside outer dao.runAtomic without deadlock
    UpdateCancelResult cancelRes = dao.runAtomic(true, conn ->
        L006TournamentGuardService.handleUpdateCancelInTxn(conn, season, 9009, now + 1));
    check(cancelRes.cancelled() && "CANCELLED".equals(entryState(dao, season, 9009)),
        "handleUpdateCancelInTxn commits cleanly inside outer runAtomic");

    // 2. Call handleFinalsForfeitInTxn inside outer dao.runAtomic without deadlock
    qualifyPlayer(dao, season, 9001, "TxnA", 9101, "Dum1");
    qualifyPlayer(dao, season, 9002, "TxnB", 9102, "Dum2");
    PvpMatchService.configureTournamentSchedule(
        dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
    execSql(dao, "UPDATE pvp_tournament_entry SET state='ELIMINATED' WHERE season_id=5 AND state='REGISTERED'");
    int roomSerial = joinFinalsRoom(dao, season, 9001, "TxnA");

    ForfeitAdvanceResult forfeitRes = dao.runAtomic(true, conn ->
        L006TournamentGuardService.handleFinalsForfeitInTxn(conn, season, roomSerial, 9001, now + 10));
    check(forfeitRes.settled() && forfeitRes.crowned() && forfeitRes.winnerId() == 9002,
        "handleFinalsForfeitInTxn commits cleanly inside outer runAtomic");

    // 3. Call crownWinnerInTxn & loadCrownedWinnerInTxn inside outer dao.runAtomic without deadlock
    CrownResult alreadyCrowned = dao.runAtomic(true, conn -> {
      CrownLockRow lock = L006TournamentGuardService.loadCrownedWinnerInTxn(conn, season);
      check(lock != null && lock.winnerOid() == 9002, "loadCrownedWinnerInTxn sees winner 9002");
      return L006TournamentGuardService.crownWinnerInTxn(conn, season, 1, 9002, "TxnB", now + 20);
    });
    check(!alreadyCrowned.crowned() && alreadyCrowned.alreadyCrowned() && alreadyCrowned.winnerOid() == 9002,
        "crownWinnerInTxn idempotent inside outer runAtomic");
  }

  private static void qualifyPlayer(
      P12WaveStateDao dao, int season, int winnerId, String winnerName, int dummyId, String dummyName) {
    activateSeason(dao, season);
    check(PvpMatchService.applyTournament(dao, season, winnerId, winnerName).success(), "apply " + winnerName);
    check(PvpMatchService.applyTournament(dao, season, dummyId, dummyName).success(), "apply " + dummyName);
    check(PvpMatchService.joinTournamentPrelim(dao, season, winnerId, winnerName).success(), "prelim " + winnerName);
    var res = PvpMatchService.joinTournamentPrelim(dao, season, dummyId, dummyName);
    check(res.success() && res.roomSerial() > 0, "matched prelim for " + winnerName);
    PvpMatchService.settleMatch(dao, res.roomSerial(), winnerId, dummyId, false);
  }

  private static void activateSeason(P12WaveStateDao dao, int season) {
    execSqlUnchecked(dao, "INSERT INTO pvp_season_state(season_id,is_ended,ended_at,is_active,started_at) "
        + "VALUES(" + season + ",0,0,1,1) ON CONFLICT(season_id) DO UPDATE SET is_active=1, is_ended=0");
    execSqlUnchecked(dao, "UPDATE pvp_season_state SET is_active=0 WHERE season_id<>" + season);
  }

  private static int joinFinalsRoom(P12WaveStateDao dao, int season, int charId, String name) {
    activateSeason(dao, season);
    Session session = new Session("l006-bracket-" + charId, null, null);
    session.characterId(charId);
    session.account(name);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(
        dao, charId, session, new Packet(PvpMatchService.OP_JOIN_FINALS_ROOM, new byte[0]), out);
    check(Integer.valueOf(0).equals(out.get("Result")), "join finals room ok for " + name + ": " + out);
    return ((Number) out.get("RoomSerial")).intValue();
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

  private static void execSqlUnchecked(P12WaveStateDao dao, String sql) {
    try {
      execSql(dao, sql);
    } catch (Exception e) {
      throw new IllegalStateException(e);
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
