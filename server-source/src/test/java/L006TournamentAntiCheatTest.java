// 【模块职责】L006 原子赛程锁死引擎反作弊回归测试：覆盖赛中禁取消、WAITING/PLAYING 弃权推进与并发加冕压测。
// 【上游入口与下游输出】使用 java.io.tmpdir 隔离 SQLite 库验证 L006TournamentGuardService 与 l006_tourn_crown_lock 不变量。
// 【线程模型与不变量】覆盖单线程状态机与 16 线程并发交错压测，严格断言单赛季唯一非空冠军、零卡死、零洗白。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L006TournamentGuardService 或 L006TournamentStore 后必须运行本测试。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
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

public final class L006TournamentAntiCheatTest {
  private L006TournamentAntiCheatTest() {}

  public static void main(String[] args) throws Exception {
    runWithDb("l006-legal-", L006TournamentAntiCheatTest::testLegalRegistrationCancelAndS2cCodec);
    runWithDb("l006-locked-", L006TournamentAntiCheatTest::testBlockedCancelAcrossAllLockedPhasesAndStates);
    runWithDb("l006-forfeit-", L006TournamentAntiCheatTest::testFinalsWaitingAndPlayingForfeitAdvanceAndCrown);
    runWithDb("l006-crown-guard-", L006TournamentAntiCheatTest::testCrownGuardValidationAndCheckConstraint);
    runWithDb("l006-stress-", L006TournamentAntiCheatTest::testConcurrentCrownAndCancelStress);
    System.out.println("PASS: L006TournamentAntiCheatTest (all 5 suites passed)");
  }

  @FunctionalInterface
  private interface DbSuite {
    void run(P12WaveStateDao dao) throws Exception;
  }

  private static void runWithDb(String prefix, DbSuite suite) throws Exception {
    Path dir = Files.createTempDirectory(prefix);
    Path dbPath = dir.resolve("l006_tourn.db");
    try (Database db = new Database(dbPath.toString())) {
      suite.run(new P12WaveStateDao(db));
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void testLegalRegistrationCancelAndS2cCodec(P12WaveStateDao dao) throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 2);
    check(PvpMatchService.applyTournament(dao, season, 2001, "RegPlayer").success(), "apply succeeds");

    UpdateCancelResult ok = L006TournamentGuardService.handleUpdateCancel(dao, season, 2001, now);
    check(ok.cancelled(), "legal registration cancel succeeds");
    check(ok.resultCode() == 0, "legal cancel returns resultCode=0");
    check("CANCELLED".equals(ok.state()), "entry state becomes CANCELLED");
    assertS2cCancelPacket(ok.s2cPacket(), true);
    check("CANCELLED".equals(entryState(dao, season, 2001)), "DB reflects CANCELLED");

    UpdateCancelResult dup = L006TournamentGuardService.handleUpdateCancel(dao, season, 2001, now + 1);
    check(!dup.cancelled(), "duplicate cancel rejected");
    check(dup.resultCode() != 0, "duplicate cancel returns non-zero error");
    assertS2cCancelPacket(dup.s2cPacket(), false);
  }

  private static void testBlockedCancelAcrossAllLockedPhasesAndStates(P12WaveStateDao dao)
      throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);
    check(PvpMatchService.applyTournament(dao, season, 2101, "Alpha").success(), "Alpha apply");
    check(PvpMatchService.applyTournament(dao, season, 2102, "Beta").success(), "Beta apply");
    check(PvpMatchService.applyTournament(dao, season, 2103, "Gamma").success(), "Gamma apply");

    // 1. PRELIM_MATCHING state blocked
    check(PvpMatchService.joinTournamentPrelim(dao, season, 2101, "Alpha").success(), "Alpha prelim");
    UpdateCancelResult prelimRej = L006TournamentGuardService.handleUpdateCancel(dao, season, 2101, now);
    check(!prelimRej.cancelled() && prelimRej.resultCode() != 0, "PRELIM_MATCHING cancel rejected");
    assertS2cCancelPacket(prelimRej.s2cPacket(), false);
    check("PRELIM_MATCHING".equals(entryState(dao, season, 2101)), "Alpha stays PRELIM_MATCHING");

    // Pair Alpha vs Beta in prelim -> both have room_serial > 0
    var betaPrelim = PvpMatchService.joinTournamentPrelim(dao, season, 2102, "Beta");
    check(betaPrelim.success() && betaPrelim.roomSerial() > 0, "Alpha & Beta matched into prelim room");
    PvpMatchService.settleMatch(dao, betaPrelim.roomSerial(), 2101, 2102, false);
    check("QUALIFIED_FINALS".equals(entryState(dao, season, 2101)), "Alpha qualified finals");

    // 2. QUALIFIED_FINALS state blocked
    UpdateCancelResult qualRej = L006TournamentGuardService.handleUpdateCancel(dao, season, 2101, now);
    check(!qualRej.cancelled() && qualRej.resultCode() != 0, "QUALIFIED_FINALS cancel rejected");
    assertS2cCancelPacket(qualRej.s2cPacket(), false);
    check("QUALIFIED_FINALS".equals(entryState(dao, season, 2101)), "Alpha stays QUALIFIED_FINALS");

    // 3. IN_ROOM / room_serial > 0 / active pvp_tournament_match blocked even if entry row is REGISTERED
    execSql(dao, "UPDATE pvp_tournament_entry SET room_serial=999 WHERE season_id=1 AND character_id=2103");
    UpdateCancelResult roomSerialRej = L006TournamentGuardService.handleUpdateCancel(dao, season, 2103, now);
    check(!roomSerialRej.cancelled() && roomSerialRej.resultCode() != 0, "room_serial > 0 cancel rejected");
    assertS2cCancelPacket(roomSerialRej.s2cPacket(), false);

    execSql(dao, "UPDATE pvp_tournament_entry SET room_serial=0 WHERE season_id=1 AND character_id=2103");
    execSql(dao, "INSERT INTO pvp_tournament_match(season_id,round_number,slot_index,"
        + "red_character_id,red_player_name,blue_character_id,blue_player_name,state,updated_at) "
        + "VALUES(1,1,9,2103,'Gamma',2101,'Alpha','IN_ROOM'," + now + ")");
    UpdateCancelResult matchRej = L006TournamentGuardService.handleUpdateCancel(dao, season, 2103, now);
    check(!matchRej.cancelled() && matchRej.resultCode() != 0, "IN_ROOM match cancel rejected");
    assertS2cCancelPacket(matchRej.s2cPacket(), false);
    execSql(dao, "DELETE FROM pvp_tournament_match WHERE season_id=1 AND slot_index=9");

    // 4. FINALS schedule phase blocked even for REGISTERED player
    PvpMatchService.configureTournamentSchedule(dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
    UpdateCancelResult finalsPhaseRej = L006TournamentGuardService.handleUpdateCancel(dao, season, 2103, now);
    check(!finalsPhaseRej.cancelled() && finalsPhaseRej.resultCode() != 0, "FINALS phase cancel rejected");
    assertS2cCancelPacket(finalsPhaseRej.s2cPacket(), false);

    // 5. ENDED schedule phase blocked
    PvpMatchService.configureTournamentSchedule(dao, season, "ENDED", now - 60_000L, now + 600_000L, 1);
    UpdateCancelResult endedPhaseRej = L006TournamentGuardService.handleUpdateCancel(dao, season, 2103, now);
    check(!endedPhaseRej.cancelled() && endedPhaseRej.resultCode() != 0, "ENDED phase cancel rejected");
    assertS2cCancelPacket(endedPhaseRej.s2cPacket(), false);
  }

  private static void testFinalsWaitingAndPlayingForfeitAdvanceAndCrown(P12WaveStateDao dao)
      throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);
    // Qualify 4 players: 3001(A), 3002(B), 3003(C), 3004(D) via 1-win prelims against dummies
    qualifyPlayer(dao, season, 3001, "FinA", 3101, "Dum1");
    qualifyPlayer(dao, season, 3002, "FinB", 3102, "Dum2");
    qualifyPlayer(dao, season, 3003, "FinC", 3103, "Dum3");
    qualifyPlayer(dao, season, 3004, "FinD", 3104, "Dum4");
    PvpMatchService.configureTournamentSchedule(dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
    execSql(dao, "UPDATE pvp_tournament_entry SET state='ELIMINATED' WHERE season_id=1 AND state='REGISTERED'");

    // Verify 2 Round-1 matches were paired
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=1 AND round_number=1") == 2,
        "2 round-1 finals matches created");

    // Match 1 (3001 vs 3002): 3001 joins room -> room is WAITING (only 1 player inside)
    int room1 = joinFinalsRoom(dao, season, 3001, "FinA");
    check(room1 > 0, "FinA created WAITING finals room 1");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room1)),
        "room 1 is WAITING");

    // 3001 rage-quits during WAITING -> 3002 must win by forfeit and advance to Round 2
    ForfeitAdvanceResult f1 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, room1, 3001, now + 10);
    check(f1.settled(), "WAITING forfeit settled");
    check(!f1.crowned(), "not crowned while match 2 still unsettled");
    check(f1.winnerId() == 3002 && "FinB".equals(f1.winnerName()), "FinB awarded WAITING forfeit win");
    check(f1.nextRound() == 2, "FinB advanced to round 2");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room1)),
        "room 1 settled");
    check("ELIMINATED".equals(entryState(dao, season, 3001)), "FinA marked ELIMINATED");
    check(queryInt(dao, "SELECT finals_round FROM pvp_tournament_entry WHERE season_id=1 AND character_id=3002") == 2,
        "FinB finals_round=2 in DB");

    // Duplicate leave on settled room is idempotent
    ForfeitAdvanceResult dupF1 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, room1, 3001, now + 11);
    check(!dupF1.settled(), "duplicate WAITING forfeit ignored idempotently");

    // Match 2 (3003 vs 3004): both join -> room transitions to PLAYING
    int room2 = joinFinalsRoom(dao, season, 3003, "FinC");
    int room2b = joinFinalsRoom(dao, season, 3004, "FinD");
    check(room2 > 0 && room2 == room2b, "FinC and FinD share finals room 2");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room2)),
        "room 2 is PLAYING");

    // 3004 disconnects during PLAYING -> 3003 wins, advances to Round 2, and auto-pairs with 3002!
    ForfeitAdvanceResult f2 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, room2, 3004, now + 20);
    check(f2.settled() && !f2.crowned(), "PLAYING forfeit settled and advanced");
    check(f2.winnerId() == 3003 && f2.nextRound() == 2, "FinC advanced to round 2");
    check("ELIMINATED".equals(entryState(dao, season, 3004)), "FinD marked ELIMINATED");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=1 AND round_number=2 AND state='SCHEDULED'") == 1,
        "Round 2 final match auto-paired between FinB and FinC");

    // Round 2 (Final: 3002 vs 3003): 3002 joins (WAITING) and quits -> 3003 crowned unique champion!
    int finalRoom = joinFinalsRoom(dao, season, 3002, "FinB");
    check(finalRoom > 0, "FinB created Round 2 WAITING room");
    ForfeitAdvanceResult f3 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, finalRoom, 3002, now + 30);
    check(f3.settled() && f3.crowned(), "Final WAITING forfeit crowned FinC");
    check(f3.winnerId() == 3003 && "FinC".equals(f3.winnerName()), "FinC is champion");
    check("WINNER".equals(entryState(dao, season, 3003)), "FinC entry is WINNER");
    check("ENDED".equals(queryStr(dao, "SELECT phase FROM pvp_tournament_schedule WHERE season_id=1")),
        "schedule phase is ENDED");
    CrownLockRow lock = L006TournamentGuardService.loadCrownedWinner(dao, season);
    check(lock != null && lock.winnerOid() == 3003 && "FinC".equals(lock.winnerName()),
        "l006_tourn_crown_lock holds FinC");
  }

  private static void testCrownGuardValidationAndCheckConstraint(P12WaveStateDao dao)
      throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);
    qualifyPlayer(dao, season, 4001, "ChampA", 4101, "DumA");
    qualifyPlayer(dao, season, 4002, "ChampB", 4102, "DumB");

    // Unsettled match exists -> crownWinnerAtomic MUST reject
    CrownResult unsettledRej = L006TournamentGuardService.crownWinnerAtomic(dao, season, 1, 4001, "ChampA", now);
    check(!unsettledRej.crowned() && "UNSETTLED_MATCHES_REMAIN".equals(unsettledRej.reason()),
        "crowning rejected while unsettled matches remain");

    // Invalid empty winner rejected
    CrownResult emptyRej = L006TournamentGuardService.crownWinnerAtomic(dao, season, 1, 4001, "   ", now);
    check(!emptyRej.crowned() && "INVALID_WINNER".equals(emptyRej.reason()), "blank winner name rejected");
    CrownResult zeroOidRej = L006TournamentGuardService.crownWinnerAtomic(dao, season, 1, 0, "ChampA", now);
    check(!zeroOidRej.crowned() && "INVALID_WINNER".equals(zeroOidRej.reason()), "zero winner oid rejected");

    // Direct SQL CHECK constraint verification on l006_tourn_crown_lock
    boolean checkFailedOnEmpty = false;
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO l006_tourn_crown_lock(season_id,winner_oid,winner_name,crowned_at) VALUES(999,1,'',1)");
    } catch (SQLException expected) {
      checkFailedOnEmpty = true;
    }
    check(checkFailedOnEmpty, "SQLite CHECK constraint blocks empty winner_name");

    boolean checkFailedOnZeroOid = false;
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO l006_tourn_crown_lock(season_id,winner_oid,winner_name,crowned_at) VALUES(998,0,'X',1)");
    } catch (SQLException expected) {
      checkFailedOnZeroOid = true;
    }
    check(checkFailedOnZeroOid, "SQLite CHECK constraint blocks winner_oid <= 0");
  }

  private static void testConcurrentCrownAndCancelStress(P12WaveStateDao dao) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(16);
    try {
      for (int trial = 0; trial < 8; trial++) {
        int season = 200 + trial;
        int winnerId = 5000 + trial * 10 + 1;
        int loserId = 5000 + trial * 10 + 2;
        String winnerName = "Champion_" + trial;
        String loserName = "RunnerUp_" + trial;
        long now = System.currentTimeMillis();

        PvpMatchService.configureTournamentSchedule(dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
        execSql(dao, "INSERT INTO pvp_tournament_entry(season_id,character_id,player_name,state,"
            + "prelim_wins,prelim_losses,reward_claimed,finals_round,finals_rank,room_serial,updated_at) "
            + "VALUES(" + season + "," + winnerId + ",'" + winnerName + "','QUALIFIED_FINALS',2,0,0,1,0,0," + now + "),"
            + "(" + season + "," + loserId + ",'" + loserName + "','ELIMINATED',2,1,0,1,2,0," + now + ")");
        execSql(dao, "INSERT INTO pvp_tournament_match(season_id,round_number,slot_index,"
            + "red_character_id,red_player_name,blue_character_id,blue_player_name,"
            + "winner_character_id,winner_player_name,red_wins,blue_wins,room_serial,state,started_at,updated_at) "
            + "VALUES(" + season + ",1,0," + winnerId + ",'" + winnerName + "'," + loserId + ",'" + loserName + "',"
            + winnerId + ",'" + winnerName + "',1,0,0,'SETTLED'," + now + "," + now + ")");

        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger crownedCount = new AtomicInteger();
        AtomicInteger cancelledCount = new AtomicInteger();
        List<Callable<Void>> tasks = new ArrayList<>();

        // 8 concurrent crowning threads (valid winner + forged rival attempts)
        for (int i = 0; i < 8; i++) {
          final int idx = i;
          tasks.add(() -> {
            startGate.await();
            int candId = (idx % 3 == 0) ? winnerId : (idx % 3 == 1 ? loserId : winnerId);
            String candName = (candId == winnerId) ? winnerName : loserName;
            CrownResult res = L006TournamentGuardService.crownWinnerAtomic(
                dao, season, 1, candId, candName, now + idx);
            if (res.crowned()) {
              crownedCount.incrementAndGet();
            }
            return null;
          });
        }

        // 8 concurrent 0x65F4 cancel threads targeting both finalists
        for (int i = 0; i < 8; i++) {
          final int idx = i;
          tasks.add(() -> {
            startGate.await();
            int targetId = (idx % 2 == 0) ? winnerId : loserId;
            UpdateCancelResult res = L006TournamentGuardService.handleUpdateCancel(
                dao, season, targetId, now + 100 + idx);
            if (res.cancelled()) {
              cancelledCount.incrementAndGet();
            }
            check(res.s2cPacket() != null && res.s2cPacket().opcode() == 0x2BB2, "0x2BB2 returned");
            check(!L006TournamentGuardService.decodeUpdateCancelS2c(res.s2cPacket().body()),
                "concurrent cancel 0x2BB2 IsCancel=false");
            return null;
          });
        }

        List<Future<Void>> futures = new ArrayList<>();
        for (Callable<Void> task : tasks) {
          futures.add(pool.submit(task));
        }
        startGate.countDown();
        for (Future<Void> f : futures) {
          f.get();
        }

        check(crownedCount.get() == 1, "trial " + trial + ": exactly 1 crown succeeded, got " + crownedCount.get());
        check(cancelledCount.get() == 0, "trial " + trial + ": 0 cancels succeeded");
        check(queryInt(dao, "SELECT COUNT(*) FROM l006_tourn_crown_lock WHERE season_id=" + season) == 1,
            "trial " + trial + ": exactly 1 crown lock row");
        check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_entry WHERE season_id=" + season
            + " AND state='WINNER'") == 1, "trial " + trial + ": exactly 1 WINNER entry");
        CrownLockRow lock = L006TournamentGuardService.loadCrownedWinner(dao, season);
        check(lock != null && lock.winnerOid() == winnerId && winnerName.equals(lock.winnerName()),
            "trial " + trial + ": non-empty unique champion matches winnerId");
        check("ENDED".equals(queryStr(dao, "SELECT phase FROM pvp_tournament_schedule WHERE season_id=" + season)),
            "trial " + trial + ": schedule phase ENDED");
        check(queryInt(dao, "SELECT winner_character_id FROM pvp_tournament_schedule WHERE season_id=" + season) == winnerId,
            "trial " + trial + ": schedule winner_character_id matches");
        check(winnerName.equals(queryStr(dao, "SELECT winner_player_name FROM pvp_tournament_schedule WHERE season_id=" + season)),
            "trial " + trial + ": schedule winner_player_name matches");
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void qualifyPlayer(
      P12WaveStateDao dao, int season, int winnerId, String winnerName, int dummyId, String dummyName) {
    check(PvpMatchService.applyTournament(dao, season, winnerId, winnerName).success(), "apply " + winnerName);
    check(PvpMatchService.applyTournament(dao, season, dummyId, dummyName).success(), "apply " + dummyName);
    check(PvpMatchService.joinTournamentPrelim(dao, season, winnerId, winnerName).success(), "join prelim " + winnerName);
    var res = PvpMatchService.joinTournamentPrelim(dao, season, dummyId, dummyName);
    check(res.success() && res.roomSerial() > 0, "matched prelim room for " + winnerName);
    PvpMatchService.settleMatch(dao, res.roomSerial(), winnerId, dummyId, false);
  }

  private static int joinFinalsRoom(P12WaveStateDao dao, int season, int charId, String name) {
    // Ensure season is active so PvpPacketHandler picks up the right seasonId
    execSqlUnchecked(dao, "INSERT INTO pvp_season_state(season_id,is_ended,ended_at,is_active,started_at) "
        + "VALUES(" + season + ",0,0,1,1) ON CONFLICT(season_id) DO UPDATE SET is_active=1, is_ended=0");
    execSqlUnchecked(dao, "UPDATE pvp_season_state SET is_active=0 WHERE season_id<>" + season);
    Session session = new Session("l006-test-" + charId, null, null);
    session.characterId(charId);
    session.account(name);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, charId, session, new Packet(PvpMatchService.OP_JOIN_FINALS_ROOM, new byte[0]), out);
    check(Integer.valueOf(0).equals(out.get("Result")), "join finals room ok for " + name + ": " + out);
    return ((Number) out.get("RoomSerial")).intValue();
  }

  private static void assertS2cCancelPacket(Packet packet, boolean expectedIsCancel) {
    check(packet != null, "S2C 0x2BB2 packet is non-null");
    check(packet.opcode() == 0x2BB2, "S2C opcode is 0x2BB2, got " + packet.opcodeHex());
    check(packet.bodyLength() == 1, "S2C 0x2BB2 body is 1-byte bool8");
    check(L006TournamentGuardService.decodeUpdateCancelS2c(packet.body()) == expectedIsCancel,
        "S2C 0x2BB2 IsCancel expected=" + expectedIsCancel);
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
