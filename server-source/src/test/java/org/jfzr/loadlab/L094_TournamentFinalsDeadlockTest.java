// 【模块职责】L094 锦标赛决赛 WAITING 断线死锁实弹复现与防线胶囊回归测试（供 ChaosNetworkPartitionDropTest 调用）。
// 【上游入口与下游输出】基于独立临时 SQLite 驱动真实 PvpMatchService 与 L094_TournamentFinalsDeadlockGuard，验证基线死锁与全边界修复。
// 【线程模型与不变量】单 JVM 串行执行 6 组套件并在并发子套件内以 CountDownLatch 压测双选手同时入房，确保仅建单房且无死锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L094_TournamentFinalsDeadlockGuard 或 PvpMatchService 决赛接线后必须运行本测试。
package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.redteam.guards.L094_TournamentFinalsDeadlockGuard;
import org.jfzr.redteam.guards.L094_TournamentFinalsDeadlockGuard.DisconnectResolution;
import org.jfzr.redteam.guards.L094_TournamentFinalsDeadlockGuard.JoinRoomAction;
import org.jfzr.redteam.guards.L094_TournamentFinalsDeadlockGuard.RebindDecision;
import org.jfzr.session.Session;

public final class L094_TournamentFinalsDeadlockTest {
  private static final int SEASON_ID = 1;

  private L094_TournamentFinalsDeadlockTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
  }

  public static void runAll() throws Exception {
    runIsolated("baseline", L094_TournamentFinalsDeadlockTest::testBaselineReproducesDeadlock);
    runIsolated("disconnect-unbind", L094_TournamentFinalsDeadlockTest::testGuardUnbindsOnDisconnect);
    runIsolated("rebind-settled", L094_TournamentFinalsDeadlockTest::testGuardRebindsStaleSettledRoom);
    runIsolated("f1-reconnect", L094_TournamentFinalsDeadlockTest::testF1ImmediateReconnect);
    runIsolated("concurrent-join", L094_TournamentFinalsDeadlockTest::testConcurrentJoinSingleRoom);
    runIsolated("playing-forfeit", L094_TournamentFinalsDeadlockTest::testPlayingDisconnectForfeitPath);
    System.out.println("PASS: L094_TournamentFinalsDeadlockTest (all 6 suites passed)");
  }

  @FunctionalInterface
  private interface DaoSuite {
    void run(P12WaveStateDao dao) throws Exception;
  }

  private static void runIsolated(String tag, DaoSuite suite) throws Exception {
    Path dir = Files.createTempDirectory("l094-finals-" + tag + "-");
    Path dbPath = dir.resolve("l094.db");
    try (Database db = new Database(dbPath.toString())) {
      suite.run(new P12WaveStateDao(db));
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void testBaselineReproducesDeadlock(P12WaveStateDao dao) throws Exception {
    int f1 = 2101;
    int f2 = 2103;
    qualifyTwoFinalists(dao, f1, 2102, f2, 2104);

    Map<String, Object> f1Join = send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(f1Join.get("Result")), "baseline F1 join succeeds");
    int room1 = ((Number) f1Join.get("RoomSerial")).intValue();
    check("WAITING".equals(roomState(dao, room1)), "baseline R1 is WAITING");

    PvpMatchService.onDisconnect(dao, f1);
    check("SETTLED".equals(roomState(dao, room1)), "baseline R1 settled on F1 disconnect");
    check(matchRoomSerial(dao, f1) == room1, "baseline match still bound to settled R1");

    Map<String, Object> f2Join = send(dao, f2, "F2", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(f2Join.get("Result")), "baseline F2 join returns Result=0");
    check(Integer.valueOf(room1).equals(f2Join.get("RoomSerial")), "baseline F2 trapped in settled R1");
    check("SETTLED".equals(roomState(dao, room1)), "finalsRoomStateAfterF2Join == SETTLED");
    check(Boolean.FALSE.equals(f2Join.get("IsPlaying")), "finalsDeadlockedInSettledRoom == true");
  }

  private static void testGuardUnbindsOnDisconnect(P12WaveStateDao dao) throws Exception {
    int f1 = 2201;
    int f2 = 2203;
    qualifyTwoFinalists(dao, f1, 2202, f2, 2204);

    Map<String, Object> f1Join = send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM);
    int room1 = ((Number) f1Join.get("RoomSerial")).intValue();
    check(room1 > 0 && "WAITING".equals(roomState(dao, room1)), "R1 created in WAITING");

    DisconnectResolution res = disconnectWithGuard(dao, f1, room1);
    check(res.settleRoom() && res.unbindFinalsMatch(), "guard requests unbind on empty WAITING finals");
    check("SETTLED".equals(roomState(dao, room1)), "R1 settled after F1 disconnect");
    check(matchRoomSerial(dao, f1) == 0, "pvp_tournament_match.room_serial reset to 0");
    check("SCHEDULED".equals(matchState(dao, f1)), "pvp_tournament_match.state reset to SCHEDULED");
    check(entryRoomSerial(dao, f1) == 0, "F1 tournament entry room_serial reset to 0");

    Map<String, Object> f2Join = send(dao, f2, "F2", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(f2Join.get("Result")), "F2 creates fresh finals room");
    int room2 = ((Number) f2Join.get("RoomSerial")).intValue();
    check(room2 > 0 && room2 != room1, "F2 got fresh room R2 != R1");
    check("WAITING".equals(roomState(dao, room2)), "R2 is WAITING");

    Map<String, Object> f1Rejoin = send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(f1Rejoin.get("Result")), "F1 reconnect joins R2");
    check(Integer.valueOf(room2).equals(f1Rejoin.get("RoomSerial")), "F1 joined same R2");
    check("PLAYING".equals(roomState(dao, room2)), "R2 transitions to PLAYING");
    check(Boolean.TRUE.equals(f1Rejoin.get("IsPlaying")), "R2 IsPlaying == true");

    PvpMatchService.settleMatch(dao, room2, f2, f1, false);
    check("WINNER".equals(entryState(dao, f2)), "F2 crowned WINNER after recovery");
    check("ELIMINATED".equals(entryState(dao, f1)), "F1 marked ELIMINATED after recovery");
  }

  private static void testGuardRebindsStaleSettledRoom(P12WaveStateDao dao) throws Exception {
    int f1 = 2301;
    int f2 = 2303;
    qualifyTwoFinalists(dao, f1, 2302, f2, 2304);

    int room1 = ((Number) send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM).get("RoomSerial"))
        .intValue();
    // Simulate unpatched disconnect leaving stale SETTLED room bound on match.
    PvpMatchService.onDisconnect(dao, f1);
    check("SETTLED".equals(roomState(dao, room1)), "R1 is SETTLED");
    check(matchRoomSerial(dao, f2) == room1, "stale binding remains before join guard");

    long matchId = activeMatchId(dao, f2);
    RebindDecision decision = dao.runAtomic(true, conn ->
        L094_TournamentFinalsDeadlockGuard.validateOrRebindFinalsRoom(
            conn, matchId, SEASON_ID, room1, System.currentTimeMillis()));
    check(decision.action() == JoinRoomAction.UNBIND_AND_RECREATE_WAITING_ROOM,
        "guard detects stale SETTLED room");
    check(decision.shouldCreateFreshRoom() && decision.rebound(), "guard unbinds stale room");
    check(matchRoomSerial(dao, f2) == 0, "match unbound after validateOrRebindFinalsRoom");

    Map<String, Object> f2Join = send(dao, f2, "F2", PvpMatchService.OP_JOIN_FINALS_ROOM);
    int room2 = ((Number) f2Join.get("RoomSerial")).intValue();
    check(room2 > 0 && room2 != room1 && "WAITING".equals(roomState(dao, room2)),
        "F2 creates fresh WAITING room R2");

    Map<String, Object> f1Rejoin = send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(room2).equals(f1Rejoin.get("RoomSerial")), "F1 joins R2");
    check("PLAYING".equals(roomState(dao, room2)), "R2 starts PLAYING");
  }

  private static void testF1ImmediateReconnect(P12WaveStateDao dao) throws Exception {
    int f1 = 2401;
    int f2 = 2403;
    qualifyTwoFinalists(dao, f1, 2402, f2, 2404);

    int room1 = ((Number) send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM).get("RoomSerial"))
        .intValue();
    disconnectWithGuard(dao, f1, room1);

    Map<String, Object> f1Reconnect = send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(f1Reconnect.get("Result")), "F1 immediate reconnect succeeds");
    int room2 = ((Number) f1Reconnect.get("RoomSerial")).intValue();
    check(room2 > 0 && room2 != room1 && "WAITING".equals(roomState(dao, room2)),
        "F1 reconnect creates fresh WAITING room R2");

    Map<String, Object> f2Join = send(dao, f2, "F2", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(room2).equals(f2Join.get("RoomSerial")), "F2 joins F1's R2");
    check("PLAYING".equals(roomState(dao, room2)), "R2 starts PLAYING after F2 joins");
  }

  private static void testConcurrentJoinSingleRoom(P12WaveStateDao dao) throws Exception {
    int f1 = 2501;
    int f2 = 2503;
    qualifyTwoFinalists(dao, f1, 2502, f2, 2504);

    int room1 = ((Number) send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM).get("RoomSerial"))
        .intValue();
    PvpMatchService.onDisconnect(dao, f1);
    long matchId = activeMatchId(dao, f1);

    CountDownLatch startGate = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Map<String, Object>> fut1 =
          pool.submit(() -> guardedJoinAfterGate(dao, matchId, f1, "F1", room1, startGate));
      Future<Map<String, Object>> fut2 =
          pool.submit(() -> guardedJoinAfterGate(dao, matchId, f2, "F2", room1, startGate));
      startGate.countDown();
      Map<String, Object> r1 = fut1.get(10, TimeUnit.SECONDS);
      Map<String, Object> r2 = fut2.get(10, TimeUnit.SECONDS);

      check(Integer.valueOf(0).equals(r1.get("Result")), "concurrent F1 join succeeds");
      check(Integer.valueOf(0).equals(r2.get("Result")), "concurrent F2 join succeeds");
      int serial1 = ((Number) r1.get("RoomSerial")).intValue();
      int serial2 = ((Number) r2.get("RoomSerial")).intValue();
      check(serial1 > 0 && serial1 != room1, "fresh room created beyond stale R1");
      check(serial1 == serial2, "concurrent joins converged on single room: " + serial1 + " vs " + serial2);
      check("PLAYING".equals(roomState(dao, serial1)), "converged room is PLAYING");
      check(countFinalsRooms(dao) == 2, "exactly 2 finals rooms total (stale R1 + single fresh R2)");
    } finally {
      pool.shutdownNow();
    }
  }

  private static Map<String, Object> guardedJoinAfterGate(
      P12WaveStateDao dao, long matchId, int charId, String name, int staleRoom,
      CountDownLatch gate) throws Exception {
    gate.await(5, TimeUnit.SECONDS);
    synchronized (dao) {
      dao.runAtomic(true, conn -> {
        L094_TournamentFinalsDeadlockGuard.validateOrRebindFinalsRoom(
            conn, matchId, SEASON_ID, staleRoom, System.currentTimeMillis());
        return null;
      });
      return send(dao, charId, name, PvpMatchService.OP_JOIN_FINALS_ROOM);
    }
  }

  private static void testPlayingDisconnectForfeitPath(P12WaveStateDao dao) throws Exception {
    int f1 = 2601;
    int f2 = 2603;
    qualifyTwoFinalists(dao, f1, 2602, f2, 2604);

    int room1 = ((Number) send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM).get("RoomSerial"))
        .intValue();
    send(dao, f2, "F2", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check("PLAYING".equals(roomState(dao, room1)), "finals room is PLAYING");

    DisconnectResolution playingDecision =
        L094_TournamentFinalsDeadlockGuard.resolveWaitingFinalsDisconnect(
            PvpMatchService.MODE_TOURN_FINALS, "PLAYING", 1);
    check(!playingDecision.unbindFinalsMatch() && playingDecision.preserveForfeitPath(),
        "PLAYING disconnect preserves forfeit path");

    long matchId = activeMatchId(dao, f1);
    RebindDecision playingRebind = dao.runAtomic(true, conn ->
        L094_TournamentFinalsDeadlockGuard.validateOrRebindFinalsRoom(
            conn, matchId, SEASON_ID, room1, System.currentTimeMillis()));
    check(playingRebind.action() == JoinRoomAction.REUSE_OR_BLOCK_PLAYING_ROOM
        && !playingRebind.rebound() && playingRebind.effectiveRoomSerial() == room1,
        "PLAYING room is never rebound");

    PvpMatchService.onDisconnect(dao, f1);
    check("SETTLED".equals(roomState(dao, room1)), "PLAYING room settled by forfeit");
    check("WINNER".equals(entryState(dao, f2)), "F2 wins by forfeit");
    check("ELIMINATED".equals(entryState(dao, f1)), "F1 eliminated by forfeit");

    RebindDecision settledMatchDecision = dao.runAtomic(true, conn ->
        L094_TournamentFinalsDeadlockGuard.validateOrRebindFinalsRoom(
            conn, matchId, SEASON_ID, room1, System.currentTimeMillis()));
    check(settledMatchDecision.rejected(), "settled finals match cannot be rebound");
  }

  private static DisconnectResolution disconnectWithGuard(
      P12WaveStateDao dao, int characterId, int roomSerial) throws Exception {
    String stateBefore = roomState(dao, roomSerial);
    PvpMatchService.onDisconnect(dao, characterId);
    int remaining = countRoomMembers(dao, roomSerial);
    return dao.runAtomic(true, conn ->
        L094_TournamentFinalsDeadlockGuard.resolveWaitingFinalsDisconnect(
            conn, PvpMatchService.MODE_TOURN_FINALS, stateBefore, roomSerial, remaining,
            System.currentTimeMillis()));
  }

  private static void qualifyTwoFinalists(
      P12WaveStateDao dao, int f1, int opp1, int f2, int opp2) throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, SEASON_ID, "REGISTRATION", now - 60_000L, now + 300_000L, 2);
    for (int id : new int[] {f1, opp1, f2, opp2}) {
      check(Integer.valueOf(0).equals(send(dao, id, "P" + id, PvpMatchService.OP_APPLY_TOURN).get("Result")),
          "apply tournament " + id);
    }
    playPrelimPair(dao, f1, "P" + f1, opp1, "P" + opp1);
    playPrelimPair(dao, f1, "P" + f1, opp1, "P" + opp1);
    playPrelimPair(dao, f2, "P" + f2, opp2, "P" + opp2);
    playPrelimPair(dao, f2, "P" + f2, opp2, "P" + opp2);
    check("QUALIFIED_FINALS".equals(entryState(dao, f1)), "F1 qualified");
    check("QUALIFIED_FINALS".equals(entryState(dao, f2)), "F2 qualified");
  }

  private static void playPrelimPair(
      P12WaveStateDao dao, int winnerId, String winnerName, int loserId, String loserName) {
    PvpMatchService.TournamentOpResult first =
        PvpMatchService.joinTournamentPrelim(dao, SEASON_ID, winnerId, winnerName);
    check(first.success(), "first prelim join ok");
    PvpMatchService.TournamentOpResult second =
        PvpMatchService.joinTournamentPrelim(dao, SEASON_ID, loserId, loserName);
    check(second.success() && second.roomSerial() > 0, "second prelim matched");
    PvpMatchService.settleMatch(dao, second.roomSerial(), winnerId, loserId, false);
  }

  private static Map<String, Object> send(P12WaveStateDao dao, int id, String account, int op) {
    Session session = new Session("l094-" + id, null, null);
    session.characterId(id);
    session.account(account);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, id, session, new Packet(op, new byte[0]), out);
    return out;
  }

  private static String roomState(P12WaveStateDao dao, int roomSerial) throws Exception {
    return queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomSerial);
  }

  private static int matchRoomSerial(P12WaveStateDao dao, int charId) throws Exception {
    return queryInt(dao, "SELECT room_serial FROM pvp_tournament_match WHERE season_id=" + SEASON_ID
        + " AND (red_character_id=" + charId + " OR blue_character_id=" + charId + ") LIMIT 1");
  }

  private static String matchState(P12WaveStateDao dao, int charId) throws Exception {
    return queryStr(dao, "SELECT state FROM pvp_tournament_match WHERE season_id=" + SEASON_ID
        + " AND (red_character_id=" + charId + " OR blue_character_id=" + charId + ") LIMIT 1");
  }

  private static long activeMatchId(P12WaveStateDao dao, int charId) throws Exception {
    return queryInt(dao, "SELECT match_id FROM pvp_tournament_match WHERE season_id=" + SEASON_ID
        + " AND (red_character_id=" + charId + " OR blue_character_id=" + charId + ") LIMIT 1");
  }

  private static int entryRoomSerial(P12WaveStateDao dao, int charId) throws Exception {
    return queryInt(dao, "SELECT room_serial FROM pvp_tournament_entry WHERE season_id=" + SEASON_ID
        + " AND character_id=" + charId);
  }

  private static String entryState(P12WaveStateDao dao, int charId) throws Exception {
    return queryStr(dao, "SELECT state FROM pvp_tournament_entry WHERE season_id=" + SEASON_ID
        + " AND character_id=" + charId);
  }

  private static int countRoomMembers(P12WaveStateDao dao, int roomSerial) throws Exception {
    return queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + roomSerial);
  }

  private static int countFinalsRooms(P12WaveStateDao dao) throws Exception {
    return queryInt(dao, "SELECT COUNT(*) FROM pvp_room WHERE mode='TOURNAMENT_FINALS'");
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
