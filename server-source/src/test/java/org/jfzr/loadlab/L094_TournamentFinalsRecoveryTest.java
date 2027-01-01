// 【模块职责】L094 锦标赛决赛断线解绑自愈胶囊的端到端 SQLite 复现与回归测试套件。
// 【上游入口与下游输出】在独立临时 SQLite 库上驱动存量 PvpMatchService 与 L094_TournamentFinalsRecoveryGuard，验证基线死锁与解绑自愈开赛。
// 【线程模型与不变量】单 JVM 串行执行 5 组隔离套件，覆盖基线复现、断线解绑、历史脏绑定自愈、PLAYING/SETTLED 保护、事务原子性与多轮压测。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L094_TournamentFinalsRecoveryGuard 或次日接线 PvpMatchService 后必须运行本测试确认退出码为 0。
package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.redteam.guards.L094_TournamentFinalsRecoveryGuard;
import org.jfzr.session.Session;

public final class L094_TournamentFinalsRecoveryTest {
  private static final int SEASON_ID = 1;

  private L094_TournamentFinalsRecoveryTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
  }

  public static void runAll() throws Exception {
    runIsolated("baseline-deadlock", L094_TournamentFinalsRecoveryTest::testBaselineReproducesSettledDeadlock);
    runIsolated("disconnect-unbind", L094_TournamentFinalsRecoveryTest::testDisconnectUnbindAndTwoPlayerRecovery);
    runIsolated("dirty-binding", L094_TournamentFinalsRecoveryTest::testHistoricalDirtyBindingAutoRecovery);
    runIsolated("playing-settled-guard", L094_TournamentFinalsRecoveryTest::testPlayingRoomAndSettledMatchProtected);
    runIsolated("txn-and-stress", L094_TournamentFinalsRecoveryTest::testTransactionAtomicityAndMultiRoundRecovery);
    System.out.println("PASS: L094_TournamentFinalsRecoveryTest (all 5 suites passed)");
  }

  @FunctionalInterface
  private interface DaoSuite {
    void run(P12WaveStateDao dao) throws Exception;
  }

  private static void runIsolated(String tag, DaoSuite suite) throws Exception {
    Path dir = Files.createTempDirectory("l094-recovery-" + tag + "-");
    Path dbPath = dir.resolve("l094-recovery.db");
    try (Database db = new Database(dbPath.toString())) {
      suite.run(new P12WaveStateDao(db));
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void testBaselineReproducesSettledDeadlock(P12WaveStateDao dao) throws Exception {
    int f1 = 3101;
    int f2 = 3103;
    qualifyTwoFinalists(dao, SEASON_ID, f1, 3102, f2, 3104);

    Map<String, Object> f1Join = send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(f1Join.get("Result")), "基线 F1 入房成功");
    int room1 = ((Number) f1Join.get("RoomSerial")).intValue();
    check("WAITING".equals(roomState(dao, room1)), "基线 R1 初始为 WAITING");
    check(roomIsPlaying(dao, room1) == 0, "基线 R1 初始 is_playing == 0");

    PvpMatchService.onDisconnect(dao, f1);
    check("SETTLED".equals(roomState(dao, room1)), "基线 F1 断线后 R1 变为 SETTLED");
    check(matchRoomSerial(dao, SEASON_ID, f1) == room1, "基线赛程仍脏绑定至 SETTLED R1");

    Map<String, Object> f2Join = send(dao, f2, "F2", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(f2Join.get("Result")), "基线 F2 入房返回 Result=0");
    check(Integer.valueOf(room1).equals(f2Join.get("RoomSerial")), "基线 F2 被写入已关闭 R1");
    check("SETTLED".equals(roomState(dao, room1)), "基线复现 stateAfterF2Join == SETTLED");
    check(Boolean.FALSE.equals(f2Join.get("IsPlaying")), "基线复现 f2JoinIsPlaying == false");
    check(roomIsPlaying(dao, room1) == 0, "基线复现数据库 is_playing == 0 永久卡死");
  }

  private static void testDisconnectUnbindAndTwoPlayerRecovery(P12WaveStateDao dao)
      throws Exception {
    int f1 = 3201;
    int f2 = 3203;
    qualifyTwoFinalists(dao, SEASON_ID, f1, 3202, f2, 3204);

    int room1 = joinFinalsRoomSerial(dao, f1, "F1");
    check(isWaitingAlive(dao, room1), "R1 处于活跃 WAITING 状态");

    PvpMatchService.onDisconnect(dao, f1);
    check("SETTLED".equals(roomState(dao, room1)), "F1 断线后 R1 标记 SETTLED");
    check(!isWaitingAlive(dao, room1), "R1 结算后 isWaitingRoomAlive 返回 false");

    int unbound = unbindRoom(dao, room1);
    check(unbound >= 2, "解绑同时清理 match 与 entry，实际受影响行数=" + unbound);
    check(unbindRoom(dao, room1) == 0, "重复解绑严格幂等返回 0");
    check(matchRoomSerial(dao, SEASON_ID, f1) == 0, "解绑后 pvp_tournament_match.room_serial == 0");
    check("SCHEDULED".equals(matchState(dao, SEASON_ID, f1)), "解绑后 match.state == SCHEDULED");
    check(entryRoomSerial(dao, SEASON_ID, f1) == 0, "解绑后 F1 entry.room_serial == 0");

    int room2 = joinFinalsRoomSerial(dao, f2, "F2");
    check(room2 > 0 && room2 != room1, "F2 自动新建有效 WAITING 房 R2 != R1");
    check(isWaitingAlive(dao, room2), "R2 满足 isWaitingRoomAlive == true");

    Map<String, Object> f1Rejoin = send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(f1Rejoin.get("Result")), "F1 重连入房成功");
    check(Integer.valueOf(room2).equals(f1Rejoin.get("RoomSerial")), "F1 加入 F2 创建的 R2");
    check("PLAYING".equals(roomState(dao, room2)), "双方齐备后 R2 切换至 PLAYING");
    check(roomIsPlaying(dao, room2) == 1, "双方齐备后数据库 is_playing == 1");
    check(Boolean.TRUE.equals(f1Rejoin.get("IsPlaying")), "响应包 IsPlaying == true");

    PvpMatchService.settleMatch(dao, room2, f2, f1, false);
    check("WINNER".equals(entryState(dao, SEASON_ID, f2)), "恢复开赛后 F2 正常夺冠");
    check("ELIMINATED".equals(entryState(dao, SEASON_ID, f1)), "恢复开赛后 F1 正常淘汰");
  }

  private static void testHistoricalDirtyBindingAutoRecovery(P12WaveStateDao dao) throws Exception {
    int f1 = 3301;
    int f2 = 3303;
    qualifyTwoFinalists(dao, SEASON_ID, f1, 3302, f2, 3304);

    int staleRoom = joinFinalsRoomSerial(dao, f1, "F1");
    PvpMatchService.onDisconnect(dao, f1);
    check("SETTLED".equals(roomState(dao, staleRoom)), "历史残留旧房为 SETTLED");
    check(matchRoomSerial(dao, SEASON_ID, f2) == staleRoom, "历史赛程仍残留脏 room_serial");

    boolean alive = dao.runAtomic(false, conn ->
        L094_TournamentFinalsRecoveryGuard.isRoomJoinableWaiting(conn, staleRoom));
    check(!alive, "入房入口检测到旧房间非 WAITING");

    int cleaned = dao.runAtomic(true, conn ->
        L094_TournamentFinalsRecoveryGuard.unbindSettledFinalsMatch(
            conn, staleRoom, System.currentTimeMillis()));
    check(cleaned >= 2, "入房侧自愈清理历史脏绑定");
    check(matchRoomSerial(dao, SEASON_ID, f2) == 0, "脏绑定清零成功");
    check("SCHEDULED".equals(matchState(dao, SEASON_ID, f2)), "赛程回退 SCHEDULED");

    int freshRoom = joinFinalsRoomSerial(dao, f2, "F2");
    check(freshRoom > 0 && freshRoom != staleRoom, "F2 重建干净新房");
    Map<String, Object> f1Join = send(dao, f1, "F1", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(freshRoom).equals(f1Join.get("RoomSerial")), "F1 重连进入新房");
    check("PLAYING".equals(roomState(dao, freshRoom)), "新房正常开赛 state == PLAYING");
    check(roomIsPlaying(dao, freshRoom) == 1, "新房数据库 is_playing == 1");
  }

  private static void testPlayingRoomAndSettledMatchProtected(P12WaveStateDao dao)
      throws Exception {
    int f1 = 3401;
    int f2 = 3403;
    qualifyTwoFinalists(dao, SEASON_ID, f1, 3402, f2, 3404);

    int room1 = joinFinalsRoomSerial(dao, f1, "F1");
    send(dao, f2, "F2", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check("PLAYING".equals(roomState(dao, room1)), "双人入房后处于 PLAYING");
    check(roomIsPlaying(dao, room1) == 1, "PLAYING 房间 is_playing == 1");
    check(!isWaitingAlive(dao, room1), "PLAYING 房间不是可加入的 WAITING 房");

    check(unbindRoom(dao, room1) == 0, "活跃 PLAYING 房间严禁被解绑");
    check(matchRoomSerial(dao, SEASON_ID, f1) == room1, "PLAYING 赛程绑定保持不变");

    PvpMatchService.onDisconnect(dao, f1);
    check("SETTLED".equals(roomState(dao, room1)), "PLAYING 断线触发正常弃权结算");
    check("SETTLED".equals(matchState(dao, SEASON_ID, f1)), "赛程进入 SETTLED 终态");
    check("WINNER".equals(entryState(dao, SEASON_ID, f2)), "F2 正常弃权夺冠");

    check(unbindRoom(dao, room1) == 0, "已 SETTLED 赛程严禁被重置回 SCHEDULED");
    check("SETTLED".equals(matchState(dao, SEASON_ID, f1)), "SETTLED 赛程状态不被污染");
  }

  private static void testTransactionAtomicityAndMultiRoundRecovery(P12WaveStateDao dao)
      throws Exception {
    int f1 = 3501;
    int f2 = 3503;
    qualifyTwoFinalists(dao, SEASON_ID, f1, 3502, f2, 3504);

    int room1 = joinFinalsRoomSerial(dao, f1, "F1");
    PvpMatchService.onDisconnect(dao, f1);

    try (Connection conn = dao.database().open()) {
      conn.setAutoCommit(false);
      int rows = L094_TournamentFinalsRecoveryGuard.unbindSettledFinalsRoom(
          conn, room1, System.currentTimeMillis());
      check(rows >= 2, "未提交事务内解绑成功");
      conn.rollback();
    }
    check(matchRoomSerial(dao, SEASON_ID, f1) == room1,
        "调用方 rollback 后解绑被撤销，证明胶囊不自行提交事务");

    for (int round = 0; round < 5; round++) {
      final int idx = round;
      runIsolated("stress-r" + idx, roundDao -> {
        int p1 = 4000 + idx * 10 + 1;
        int opp1 = 4000 + idx * 10 + 2;
        int p2 = 4000 + idx * 10 + 3;
        int opp2 = 4000 + idx * 10 + 4;
        qualifyTwoFinalists(roundDao, SEASON_ID, p1, opp1, p2, opp2);

        int r1 = joinFinalsRoomSerial(roundDao, p1, "P" + p1);
        PvpMatchService.onDisconnect(roundDao, p1);
        check(unbindRoom(roundDao, r1) >= 2, "压测轮次 " + idx + " 断线解绑成功");
        check(matchRoomSerial(roundDao, SEASON_ID, p1) == 0, "压测轮次 " + idx + " room_serial == 0");

        int r2 = joinFinalsRoomSerial(roundDao, p2, "P" + p2);
        check(r2 > 0 && r2 != r1, "压测轮次 " + idx + " F2 重建新房");
        Map<String, Object> f1Rejoin = send(roundDao, p1, "P" + p1, PvpMatchService.OP_JOIN_FINALS_ROOM);
        check(Integer.valueOf(r2).equals(f1Rejoin.get("RoomSerial")), "压测轮次 " + idx + " F1 重连汇合至 R2");
        check("PLAYING".equals(roomState(roundDao, r2)), "压测轮次 " + idx + " state == PLAYING");
        check(roomIsPlaying(roundDao, r2) == 1, "压测轮次 " + idx + " is_playing == 1");
      });
    }
  }

  private static boolean isWaitingAlive(P12WaveStateDao dao, int roomSerial) throws Exception {
    return dao.runAtomic(false, conn ->
        L094_TournamentFinalsRecoveryGuard.isWaitingRoomAlive(conn, roomSerial));
  }

  private static int unbindRoom(P12WaveStateDao dao, int roomSerial) throws Exception {
    return dao.runAtomic(true, conn ->
        L094_TournamentFinalsRecoveryGuard.unbindSettledFinalsRoom(
            conn, roomSerial, System.currentTimeMillis()));
  }

  private static int joinFinalsRoomSerial(P12WaveStateDao dao, int charId, String name) {
    Map<String, Object> resp = send(dao, charId, name, PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(resp.get("Result")), "决赛入房成功 charId=" + charId);
    return ((Number) resp.get("RoomSerial")).intValue();
  }

  private static void qualifyTwoFinalists(
      P12WaveStateDao dao, int seasonId, int f1, int opp1, int f2, int opp2) throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(
        dao, seasonId, "REGISTRATION", now - 60_000L, now + 300_000L, 2);
    for (int id : new int[] {f1, opp1, f2, opp2}) {
      PvpMatchService.TournamentOpResult apply =
          PvpMatchService.applyTournament(dao, seasonId, id, "P" + id);
      check(apply.success(), "报名锦标赛成功 id=" + id);
    }
    playPrelimPair(dao, seasonId, f1, "P" + f1, opp1, "P" + opp1);
    playPrelimPair(dao, seasonId, f1, "P" + f1, opp1, "P" + opp1);
    playPrelimPair(dao, seasonId, f2, "P" + f2, opp2, "P" + opp2);
    playPrelimPair(dao, seasonId, f2, "P" + f2, opp2, "P" + opp2);
    check("QUALIFIED_FINALS".equals(entryState(dao, seasonId, f1)), "F1 晋级决赛");
    check("QUALIFIED_FINALS".equals(entryState(dao, seasonId, f2)), "F2 晋级决赛");
  }

  private static void playPrelimPair(
      P12WaveStateDao dao, int seasonId, int winnerId, String winnerName, int loserId,
      String loserName) {
    PvpMatchService.TournamentOpResult first =
        PvpMatchService.joinTournamentPrelim(dao, seasonId, winnerId, winnerName);
    check(first.success(), "预赛首人匹配成功");
    PvpMatchService.TournamentOpResult second =
        PvpMatchService.joinTournamentPrelim(dao, seasonId, loserId, loserName);
    check(second.success() && second.roomSerial() > 0, "预赛次人开房成功");
    PvpMatchService.settleMatch(dao, second.roomSerial(), winnerId, loserId, false);
  }

  private static Map<String, Object> send(P12WaveStateDao dao, int id, String account, int op) {
    Session session = new Session("l094-rec-" + id, null, null);
    session.characterId(id);
    session.account(account);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, id, session, new Packet(op, new byte[0]), out);
    return out;
  }

  private static String roomState(P12WaveStateDao dao, int roomSerial) throws Exception {
    return queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomSerial);
  }

  private static int roomIsPlaying(P12WaveStateDao dao, int roomSerial) throws Exception {
    return queryInt(dao, "SELECT is_playing FROM pvp_room WHERE room_serial=" + roomSerial);
  }

  private static int matchRoomSerial(P12WaveStateDao dao, int seasonId, int charId)
      throws Exception {
    return queryInt(dao, "SELECT room_serial FROM pvp_tournament_match WHERE season_id=" + seasonId
        + " AND (red_character_id=" + charId + " OR blue_character_id=" + charId + ") LIMIT 1");
  }

  private static String matchState(P12WaveStateDao dao, int seasonId, int charId) throws Exception {
    return queryStr(dao, "SELECT state FROM pvp_tournament_match WHERE season_id=" + seasonId
        + " AND (red_character_id=" + charId + " OR blue_character_id=" + charId + ") LIMIT 1");
  }

  private static int entryRoomSerial(P12WaveStateDao dao, int seasonId, int charId)
      throws Exception {
    return queryInt(dao, "SELECT room_serial FROM pvp_tournament_entry WHERE season_id=" + seasonId
        + " AND character_id=" + charId);
  }

  private static String entryState(P12WaveStateDao dao, int seasonId, int charId) throws Exception {
    return queryStr(dao, "SELECT state FROM pvp_tournament_entry WHERE season_id=" + seasonId
        + " AND character_id=" + charId);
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
