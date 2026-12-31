// 【模块职责】L006 原子赛程锁死与殿堂联动回归测试：覆盖禁取消、弃权推进、同事务加冕归档、0x658E 瞬时可见与并发压测。
// 【上游入口与下游输出】使用隔离临时 SQLite 库验证 L006TournamentGuardService、L006TournamentArchiveService 与 L006WireCodec。
// 【线程模型与不变量】覆盖单线程状态机与 16 线程并发交错压测，断言单赛季唯一冠军、双表同事务落盘与 0x65F4 SEASON_CROWNED 拒收。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L006 锦标赛守卫、归档或编解码后必须运行本测试。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006Opcodes;
import org.jfzr.expansion.l006.L006PacketDispatcher;
import org.jfzr.expansion.l006.L006TournamentArchiveService;
import org.jfzr.expansion.l006.L006TournamentGuardService;
import org.jfzr.expansion.l006.L006TournamentGuardService.CrownLockRow;
import org.jfzr.expansion.l006.L006TournamentGuardService.CrownResult;
import org.jfzr.expansion.l006.L006TournamentGuardService.ForfeitAdvanceResult;
import org.jfzr.expansion.l006.L006TournamentGuardService.UpdateCancelResult;
import org.jfzr.expansion.l006.L006TournamentWireCodec;
import org.jfzr.expansion.l006.L006TournamentWireCodec.HallOfFameEntry;
import org.jfzr.expansion.l006.L006WireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L006TournamentAntiCheatTest {
  private L006TournamentAntiCheatTest() {}

  public static void main(String[] args) throws Exception {
    runWithDb("l006-legal-", L006TournamentAntiCheatTest::testLegalRegistrationCancelAndCodecParity);
    runWithDb("l006-locked-", L006TournamentAntiCheatTest::testBlockedCancelAcrossLockedStates);
    runWithDb("l006-forfeit-", L006TournamentAntiCheatTest::testFinalsForfeitAdvanceAndCrownArchive);
    runWithDb("l006-crown-guard-", L006TournamentAntiCheatTest::testCrownGuardValidationAndChecks);
    runWithDb("l006-crown-hof-", L006TournamentAntiCheatTest::testCrownArchiveAndConcurrent658E);
    runWithDb("l006-stress-", L006TournamentAntiCheatTest::testConcurrentCrownAndCancelStress);
    System.out.println("PASS: org.jfzr.expansion.L006TournamentAntiCheatTest (all 6 suites passed)");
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

  private static void testLegalRegistrationCancelAndCodecParity(P12WaveStateDao dao)
      throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 2);
    check(PvpMatchService.applyTournament(dao, season, 2001, "RegPlayer").success(), "apply ok");

    UpdateCancelResult ok = L006TournamentGuardService.handleUpdateCancel(dao, season, 2001, now);
    check(ok.cancelled() && ok.resultCode() == 0 && "CANCELLED".equals(ok.state()), "legal cancel ok");
    assertS2cCancelPacket(ok.s2cPacket(), true);
    check("CANCELLED".equals(entryState(dao, season, 2001)), "DB reflects CANCELLED");

    UpdateCancelResult dup = L006TournamentGuardService.handleUpdateCancel(dao, season, 2001, now + 1);
    check(!dup.cancelled() && dup.resultCode() != 0, "duplicate cancel rejected");
    assertS2cCancelPacket(dup.s2cPacket(), false);

    // Codec delegation parity with L006WireCodec across 0x2BB2, 0x8515, 0x9758
    check(Arrays.equals(
        L006TournamentGuardService.encodeUpdateCancelS2c(true).body(),
        L006WireCodec.encodeTournamentCancel(true).body()), "0x2BB2 delegates to L006WireCodec");
    check(Arrays.equals(
        L006TournamentWireCodec.encodeFinalPlayerIds("RedA", "BlueB").body(),
        L006WireCodec.encodeFinalPlayerIds("RedA", "BlueB").body()), "0x8515 delegates to L006WireCodec");
    check(Arrays.equals(
        L006TournamentWireCodec.encodeTournamentWinner("ChampZ").body(),
        L006WireCodec.encodeTournamentWinner("ChampZ").body()), "0x9758 delegates to L006WireCodec");
  }

  private static void testBlockedCancelAcrossLockedStates(P12WaveStateDao dao) throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);
    check(PvpMatchService.applyTournament(dao, season, 2101, "Alpha").success(), "Alpha apply");
    check(PvpMatchService.applyTournament(dao, season, 2102, "Beta").success(), "Beta apply");
    check(PvpMatchService.applyTournament(dao, season, 2103, "Gamma").success(), "Gamma apply");

    check(PvpMatchService.joinTournamentPrelim(dao, season, 2101, "Alpha").success(), "Alpha prelim");
    assertCancelRejected(L006TournamentGuardService.handleUpdateCancel(dao, season, 2101, now), "PRELIM_MATCHING");

    var betaPrelim = PvpMatchService.joinTournamentPrelim(dao, season, 2102, "Beta");
    check(betaPrelim.success() && betaPrelim.roomSerial() > 0, "Alpha & Beta matched");
    PvpMatchService.settleMatch(dao, betaPrelim.roomSerial(), 2101, 2102, false);
    assertCancelRejected(L006TournamentGuardService.handleUpdateCancel(dao, season, 2101, now), "QUALIFIED_FINALS");

    execSql(dao, "UPDATE pvp_tournament_entry SET room_serial=999 WHERE season_id=1 AND character_id=2103");
    assertCancelRejected(L006TournamentGuardService.handleUpdateCancel(dao, season, 2103, now), "room_serial > 0");

    execSql(dao, "UPDATE pvp_tournament_entry SET room_serial=0 WHERE season_id=1 AND character_id=2103");
    execSql(dao, "INSERT INTO pvp_tournament_match(season_id,round_number,slot_index,"
        + "red_character_id,red_player_name,blue_character_id,blue_player_name,state,updated_at) "
        + "VALUES(1,1,9,2103,'Gamma',2101,'Alpha','IN_ROOM'," + now + ")");
    assertCancelRejected(L006TournamentGuardService.handleUpdateCancel(dao, season, 2103, now), "IN_ROOM match");
    execSql(dao, "DELETE FROM pvp_tournament_match WHERE season_id=1 AND slot_index=9");

    PvpMatchService.configureTournamentSchedule(dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
    assertCancelRejected(L006TournamentGuardService.handleUpdateCancel(dao, season, 2103, now), "FINALS phase");

    PvpMatchService.configureTournamentSchedule(dao, season, "ENDED", now - 60_000L, now + 600_000L, 1);
    assertCancelRejected(L006TournamentGuardService.handleUpdateCancel(dao, season, 2103, now), "ENDED phase");
  }

  private static void testFinalsForfeitAdvanceAndCrownArchive(P12WaveStateDao dao)
      throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);
    qualifyPlayer(dao, season, 3001, "FinA", 3101, "Dum1");
    qualifyPlayer(dao, season, 3002, "FinB", 3102, "Dum2");
    qualifyPlayer(dao, season, 3003, "FinC", 3103, "Dum3");
    qualifyPlayer(dao, season, 3004, "FinD", 3104, "Dum4");

    int room1 = joinFinalsRoom(dao, season, 3001, "FinA");
    ForfeitAdvanceResult f1 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, room1, 3001, now + 10);
    check(f1.settled() && !f1.crowned() && f1.winnerId() == 3002 && f1.nextRound() == 2, "WAITING forfeit ok");
    check(!L006TournamentGuardService.handleFinalsForfeitAndAdvance(dao, season, room1, 3001, now + 11).settled(),
        "duplicate forfeit idempotent");

    int room2 = joinFinalsRoom(dao, season, 3003, "FinC");
    check(room2 == joinFinalsRoom(dao, season, 3004, "FinD"), "shared finals room 2");
    ForfeitAdvanceResult f2 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, room2, 3004, now + 20);
    check(f2.settled() && !f2.crowned() && f2.winnerId() == 3003 && f2.nextRound() == 2, "PLAYING forfeit ok");

    int finalRoom = joinFinalsRoom(dao, season, 3002, "FinB");
    ForfeitAdvanceResult f3 = L006TournamentGuardService.handleFinalsForfeitAndAdvance(
        dao, season, finalRoom, 3002, now + 30);
    check(f3.settled() && f3.crowned() && f3.winnerId() == 3003, "final forfeit crowned FinC");
    CrownLockRow lock = L006TournamentGuardService.loadCrownedWinner(dao, season);
    check(lock != null && lock.winnerOid() == 3003 && "FinC".equals(lock.winnerName()), "crown lock holds FinC");
    Optional<HallOfFameEntry> hof = L006TournamentArchiveService.resolveWinnerDisplay(dao, season, now + 30);
    check(hof.isPresent() && hof.get().winnerOid() == 3003 && "FinC".equals(hof.get().winnerNameFrozen()),
        "forfeit crown auto-archived Hall of Fame");
  }

  private static void testCrownGuardValidationAndChecks(P12WaveStateDao dao) throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);
    qualifyPlayer(dao, season, 4001, "ChampA", 4101, "DumA");
    qualifyPlayer(dao, season, 4002, "ChampB", 4102, "DumB");

    CrownResult unsettled = L006TournamentGuardService.crownWinnerAtomic(dao, season, 1, 4001, "ChampA", now);
    check(!unsettled.crowned() && "UNSETTLED_MATCHES_REMAIN".equals(unsettled.reason()), "unsettled rejected");
    CrownResult blank = L006TournamentGuardService.crownWinnerAtomic(dao, season, 1, 4001, "   ", now);
    check(!blank.crowned() && "INVALID_WINNER".equals(blank.reason()), "blank winner rejected");
    CrownResult badWindow = L006TournamentGuardService.crownWinnerAtomic(dao, season, 1, 4001, "ChampA", now, -1L);
    check(!badWindow.crowned() && "INVALID_DISPLAY_WINDOW".equals(badWindow.reason()), "negative window rejected");

    assertSqlCheckFails(dao, "INSERT INTO l006_tourn_crown_lock(season_id,winner_oid,winner_name,crowned_at) VALUES(999,1,'',1)");
    assertSqlCheckFails(dao, "INSERT INTO l006_tourn_crown_lock(season_id,winner_oid,winner_name,crowned_at) VALUES(998,0,'X',1)");
  }

  private static void testCrownArchiveAndConcurrent658E(P12WaveStateDao dao) throws Exception {
    int season = 88;
    int winnerId = 6001;
    int loserId = 6002;
    String winnerName = "GrandChamp88";
    long now = 5_000_000L;
    seedSettledFinalSeason(dao, season, winnerId, winnerName, loserId, "RunnerUp88", 3, 1, now);

    // Crowning alone (no manual archiveSeasonChampion) must atomically populate crown lock + Hall of Fame
    CrownResult crowned = L006TournamentGuardService.crownWinnerAtomic(
        dao, season, 2, winnerId, winnerName, now);
    check(crowned.crowned() && "CROWNED".equals(crowned.reason()), "atomic crown succeeded");

    Optional<HallOfFameEntry> displayed =
        L006TournamentArchiveService.resolveWinnerDisplay(dao, season, now);
    check(displayed.isPresent(), "resolveWinnerDisplay immediately visible after crownWinnerAtomic");
    check(displayed.get().seasonId() == season && displayed.get().winnerOid() == winnerId, "hof identity matches");
    check(winnerName.equals(displayed.get().winnerNameFrozen()), "hof frozen name matches");
    check(displayed.get().finalsWins() == 3 && displayed.get().finalsLosses() == 1, "hof finals record matches");
    check(displayed.get().displayUntil()
        == now + L006TournamentArchiveService.DEFAULT_HALL_OF_FAME_DISPLAY_WINDOW_MS, "default 14d window");

    // 0x658E via archive packet builder & L006PacketDispatcher immediately returns GrandChamp88
    Packet hofWinnerPkt = L006TournamentArchiveService.buildWinnerPacket(dao, season, now);
    check(winnerName.equals(L006WireCodec.decodeTournamentWinner(hofWinnerPkt.body()).winnerPlayerId()),
        "buildWinnerPacket(dao) returns crowned winner");
    List<Packet> dispatched = new ArrayList<>();
    Session viewer = new Session("l006-viewer", null, Stage.GAME);
    viewer.characterId(loserId);
    viewer.account("RunnerUp88");
    check(L006PacketDispatcher.dispatch(dao, viewer, new Packet(L006Opcodes.C2S_GET_PVP_TOURNAMENT_WINNER, new byte[0]), dispatched::add),
        "0x658E dispatched");
    check(dispatched.size() == 1
        && winnerName.equals(L006WireCodec.decodeTournamentWinner(dispatched.get(0).body()).winnerPlayerId()),
        "0x658E dispatcher immediately returns crowned winner");

    // Post-crown 0x65F4 must be rejected with SEASON_CROWNED
    UpdateCancelResult cancelAfterCrown =
        L006TournamentGuardService.handleUpdateCancel(dao, season, winnerId, now + 10);
    check(!cancelAfterCrown.cancelled() && "SEASON_CROWNED".equals(cancelAfterCrown.reason()),
        "0x65F4 rejected with SEASON_CROWNED");
    assertS2cCancelPacket(cancelAfterCrown.s2cPacket(), false);

    // Verify P12WaveStateDao write/read overloads on L006TournamentArchiveService
    check(L006TournamentArchiveService.freezeMatchSnapshot(
        dao, season, 2, 0, winnerId, winnerName, loserId, "RunnerUp88", 3, 1, now), "dao freeze ok");
    check(L006TournamentArchiveService.querySnapshot(dao, season, 2, 0).isPresent(), "dao querySnapshot ok");
    check(L006TournamentArchiveService.resolveWinnerDisplay(
        dao, season, displayed.get().displayUntil() + 1L).isEmpty(), "window expiry clears display");
  }

  private static void testConcurrentCrownAndCancelStress(P12WaveStateDao dao) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(16);
    try {
      for (int trial = 0; trial < 8; trial++) {
        runConcurrentStressTrial(dao, pool, trial);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runConcurrentStressTrial(
      P12WaveStateDao dao, ExecutorService pool, int trial) throws Exception {
    int season = 200 + trial;
    int winnerId = 5000 + trial * 10 + 1;
    int loserId = 5000 + trial * 10 + 2;
    String winnerName = "Champion_" + trial;
    String loserName = "RunnerUp_" + trial;
    long now = System.currentTimeMillis();
    seedSettledFinalSeason(dao, season, winnerId, winnerName, loserId, loserName, 1, 0, now);

    CountDownLatch startGate = new CountDownLatch(1);
    AtomicInteger crownedCount = new AtomicInteger();
    AtomicInteger cancelledCount = new AtomicInteger();
    List<Callable<Void>> tasks = buildStressTasks(
        dao, startGate, season, winnerId, winnerName, loserId, loserName, now, crownedCount, cancelledCount);
    List<Future<Void>> futures = new ArrayList<>();
    for (Callable<Void> task : tasks) {
      futures.add(pool.submit(task));
    }
    startGate.countDown();
    for (Future<Void> f : futures) {
      f.get();
    }

    check(crownedCount.get() == 1, "trial " + trial + ": exactly 1 crown succeeded");
    check(cancelledCount.get() == 0, "trial " + trial + ": 0 cancels succeeded");
    CrownLockRow lock = L006TournamentGuardService.loadCrownedWinner(dao, season);
    check(lock != null && lock.winnerOid() == winnerId && winnerName.equals(lock.winnerName()),
        "trial " + trial + ": crown lock matches");
    Optional<HallOfFameEntry> hof =
        L006TournamentArchiveService.resolveWinnerDisplay(dao, season, now + 500);
    check(hof.isPresent() && hof.get().winnerOid() == winnerId
        && winnerName.equals(hof.get().winnerNameFrozen()),
        "trial " + trial + ": Hall of Fame matches crown lock atomically");
    UpdateCancelResult postCancel =
        L006TournamentGuardService.handleUpdateCancel(dao, season, winnerId, now + 500);
    check(!postCancel.cancelled() && "SEASON_CROWNED".equals(postCancel.reason()),
        "trial " + trial + ": post-crown cancel returns SEASON_CROWNED");
  }

  private static List<Callable<Void>> buildStressTasks(
      P12WaveStateDao dao, CountDownLatch startGate, int season,
      int winnerId, String winnerName, int loserId, String loserName, long now,
      AtomicInteger crownedCount, AtomicInteger cancelledCount) {
    List<Callable<Void>> tasks = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      final int idx = i;
      tasks.add(() -> {
        startGate.await();
        int candId = (idx % 3 == 1) ? loserId : winnerId;
        String candName = (candId == winnerId) ? winnerName : loserName;
        if (L006TournamentGuardService.crownWinnerAtomic(dao, season, 1, candId, candName, now + idx).crowned()) {
          crownedCount.incrementAndGet();
        }
        return null;
      });
    }
    for (int i = 0; i < 8; i++) {
      final int idx = i;
      tasks.add(() -> {
        startGate.await();
        int targetId = (idx % 2 == 0) ? winnerId : loserId;
        UpdateCancelResult res = L006TournamentGuardService.handleUpdateCancel(dao, season, targetId, now + 100 + idx);
        if (res.cancelled()) {
          cancelledCount.incrementAndGet();
        }
        assertS2cCancelPacket(res.s2cPacket(), false);
        return null;
      });
    }
    return tasks;
  }

  private static void seedSettledFinalSeason(
      P12WaveStateDao dao, int season, int winnerId, String winnerName,
      int loserId, String loserName, int redWins, int blueWins, long now) throws Exception {
    PvpMatchService.configureTournamentSchedule(dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
    execSql(dao, "INSERT INTO pvp_season_state(season_id,is_ended,ended_at,is_active,started_at) "
        + "VALUES(" + season + ",0,0,1,1) ON CONFLICT(season_id) DO UPDATE SET is_active=1, is_ended=0");
    execSql(dao, "UPDATE pvp_season_state SET is_active=0 WHERE season_id<>" + season);
    execSql(dao, "INSERT INTO pvp_tournament_entry(season_id,character_id,player_name,state,"
        + "prelim_wins,prelim_losses,reward_claimed,finals_round,finals_rank,room_serial,updated_at) "
        + "VALUES(" + season + "," + winnerId + ",'" + winnerName + "','QUALIFIED_FINALS',2,0,0,1,0,0," + now + "),"
        + "(" + season + "," + loserId + ",'" + loserName + "','ELIMINATED',2,1,0,1,2,0," + now + ")");
    execSql(dao, "INSERT INTO pvp_tournament_match(season_id,round_number,slot_index,"
        + "red_character_id,red_player_name,blue_character_id,blue_player_name,"
        + "winner_character_id,winner_player_name,red_wins,blue_wins,room_serial,state,started_at,updated_at) "
        + "VALUES(" + season + ",1,0," + winnerId + ",'" + winnerName + "'," + loserId + ",'" + loserName + "',"
        + winnerId + ",'" + winnerName + "'," + redWins + "," + blueWins + ",0,'SETTLED'," + now + "," + now + ")");
  }

  private static void qualifyPlayer(
      P12WaveStateDao dao, int season, int winnerId, String winnerName, int dummyId, String dummyName) {
    check(PvpMatchService.applyTournament(dao, season, winnerId, winnerName).success(), "apply " + winnerName);
    check(PvpMatchService.applyTournament(dao, season, dummyId, dummyName).success(), "apply " + dummyName);
    check(PvpMatchService.joinTournamentPrelim(dao, season, winnerId, winnerName).success(), "prelim " + winnerName);
    var res = PvpMatchService.joinTournamentPrelim(dao, season, dummyId, dummyName);
    check(res.success() && res.roomSerial() > 0, "matched prelim room");
    PvpMatchService.settleMatch(dao, res.roomSerial(), winnerId, dummyId, false);
  }

  private static int joinFinalsRoom(P12WaveStateDao dao, int season, int charId, String name)
      throws Exception {
    execSql(dao, "INSERT INTO pvp_season_state(season_id,is_ended,ended_at,is_active,started_at) "
        + "VALUES(" + season + ",0,0,1,1) ON CONFLICT(season_id) DO UPDATE SET is_active=1, is_ended=0");
    execSql(dao, "UPDATE pvp_season_state SET is_active=0 WHERE season_id<>" + season);
    Session session = new Session("l006-test-" + charId, null, null);
    session.characterId(charId);
    session.account(name);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, charId, session, new Packet(PvpMatchService.OP_JOIN_FINALS_ROOM, new byte[0]), out);
    check(Integer.valueOf(0).equals(out.get("Result")), "join finals room ok: " + out);
    return ((Number) out.get("RoomSerial")).intValue();
  }

  private static void assertCancelRejected(UpdateCancelResult res, String label) {
    check(!res.cancelled() && res.resultCode() != 0, label + " cancel rejected");
    assertS2cCancelPacket(res.s2cPacket(), false);
  }

  private static void assertS2cCancelPacket(Packet packet, boolean expectedIsCancel) {
    check(packet != null && packet.opcode() == 0x2BB2 && packet.bodyLength() == 1, "valid 0x2BB2 packet");
    check(L006TournamentGuardService.decodeUpdateCancelS2c(packet.body()) == expectedIsCancel,
        "0x2BB2 IsCancel=" + expectedIsCancel);
  }

  private static void assertSqlCheckFails(P12WaveStateDao dao, String sql) {
    boolean failed = false;
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    } catch (SQLException expected) {
      failed = true;
    }
    check(failed, "SQLite CHECK constraint rejected: " + sql);
  }

  private static String entryState(P12WaveStateDao dao, int season, int charId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM pvp_tournament_entry WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, season);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void execSql(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
