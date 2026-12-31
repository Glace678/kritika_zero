/* 【模块职责】L094 PVP 观战者孤儿房实弹靶场测试，复现存量断线漏判负缺陷并验证防线胶囊与边界场景。
 * 【上游入口与下游输出】可独立运行或由 ChaosNetworkPartitionDropTest 调用；使用隔离 SQLite 验证状态机与重排解封。
 * 【线程模型与不变量】单 JVM 串行隔离临时库执行，不修改存量源码与持久数据目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】接线 PvpMatchStore 过滤器后，需同步更新存量缺陷复现断言。
 */
package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.redteam.guards.L094_PvpSpectatorForfeitGuard;
import org.jfzr.redteam.guards.L094_PvpSpectatorForfeitGuard.ForfeitAction;
import org.jfzr.redteam.guards.L094_PvpSpectatorForfeitGuard.ForfeitDecision;
import org.jfzr.redteam.guards.L094_PvpSpectatorForfeitGuard.PvpMemberSnapshot;
import org.jfzr.session.Session;

public final class L094_PvpSpectatorOrphanRoomTest {
  private L094_PvpSpectatorOrphanRoomTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
  }

  public static void runAll() throws Exception {
    Path dir = Files.createTempDirectory("l094-pvp-spectator-orphan-");
    Path dbPath = dir.resolve("l094_pvp.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      testLegacyOrphanRoomReproduction(dao);
      testGuardedDisconnectSettlesAndUnblocksBlue(dao);
      testMultiSpectatorsAndSpectatorDisconnect(dao);
      testTwoVsTwoSingleDisconnectContinues(dao);
      testMutualSimultaneousDisconnectReclaimsOrphanRoom(dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L094_PvpSpectatorOrphanRoomTest (all 5 suites passed)");
  }

  private static void testLegacyOrphanRoomReproduction(P12WaveStateDao dao) throws Exception {
    int red = 94101;
    int blue = 94102;
    int spectator = 94103;
    int room = startRanked1v1WithSpectators(dao, red, blue, List.of(spectator));

    PvpMatchService.onDisconnect(dao, red);

    String stateAfter = queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room);
    check("PLAYING".equals(stateAfter),
        "legacy baseline reproduces orphan PLAYING room, got: " + stateAfter);
    int historyCount = queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room);
    check(historyCount == 0, "legacy baseline wrote 0 forfeit history rows, got: " + historyCount);

    var enqueue = PvpMatchService.enqueue(dao, blue, "Blue94102", "RANKED_1V1");
    check("IN_ACTIVE_ROOM".equals(enqueue.status()),
        "legacy baseline traps blue in IN_ACTIVE_ROOM, got: " + enqueue.status());
  }

  private static void testGuardedDisconnectSettlesAndUnblocksBlue(P12WaveStateDao dao) throws Exception {
    int red = 94201;
    int blue = 94202;
    int spectator = 94203;
    int room = startRanked1v1WithSpectators(dao, red, blue, List.of(spectator));

    int sqlActiveTeams = dao.runAtomic(false,
        conn -> L094_PvpSpectatorForfeitGuard.countRemainingActiveTeamsSql(conn, room, red));
    check(sqlActiveTeams == 1, "guarded SQL counts only 1 active team (blue), got: " + sqlActiveTeams);

    ForfeitDecision decision = L094_PvpSpectatorForfeitGuard.applyGuardedDisconnect(dao, room, red);
    check(decision.action() == ForfeitAction.FORFEIT_WIN, "decision is FORFEIT_WIN: " + decision);
    check(decision.remainingActiveTeams() == 1, "remainingActiveTeams == 1");
    check(decision.winningTeam() == 2 && decision.winnerCharacterId() == blue,
        "blue team awarded win: " + decision);
    check(decision.shouldReclaimOrphanRoom(), "orphan room flagged for reclamation");

    String stateAfter = queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room);
    check("SETTLED".equals(stateAfter), "guarded room immediately SETTLED, got: " + stateAfter);
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room) == 1,
        "exactly 1 forfeit match history row created");
    check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + room) == blue,
        "winner_id is blue");
    check(queryInt(dao, "SELECT loser_id FROM pvp_match_history WHERE room_serial=" + room) == red,
        "loser_id is red");

    var enqueue = PvpMatchService.enqueue(dao, blue, "Blue94202", "RANKED_1V1");
    check("QUEUED".equals(enqueue.status()),
        "blue unblocked and re-queued, got: " + enqueue.status());
    PvpMatchService.dequeue(dao, blue);
  }

  private static void testMultiSpectatorsAndSpectatorDisconnect(P12WaveStateDao dao) throws Exception {
    int red = 94301;
    int blue = 94302;
    List<Integer> spectators = List.of(94303, 94304, 94305);
    int room = startRanked1v1WithSpectators(dao, red, blue, spectators);

    ForfeitDecision specDrop = L094_PvpSpectatorForfeitGuard.applyGuardedDisconnect(
        dao, room, spectators.getFirst());
    check(specDrop.action() == ForfeitAction.CONTINUE_MATCH,
        "spectator disconnect does not trigger forfeit: " + specDrop);
    check(specDrop.remainingActiveTeams() == 2, "both combatant teams still active");
    check(!specDrop.shouldReclaimOrphanRoom(), "room not reclaimed on spectator leave");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "room stays PLAYING after spectator leave");

    ForfeitDecision redDrop = L094_PvpSpectatorForfeitGuard.applyGuardedDisconnect(dao, room, red);
    check(redDrop.action() == ForfeitAction.FORFEIT_WIN,
        "red disconnect with 2 remaining spectators still triggers FORFEIT_WIN");
    check(redDrop.winnerCharacterId() == blue, "blue wins with multiple spectators present");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "room SETTLED with multiple spectators present");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room) == 1,
        "1 forfeit record written");
  }

  private static void testTwoVsTwoSingleDisconnectContinues(P12WaveStateDao dao) throws Exception {
    List<PvpMemberSnapshot> members = List.of(
        new PvpMemberSnapshot(94401, 1, 0, true),
        new PvpMemberSnapshot(94402, 1, 0, false),
        new PvpMemberSnapshot(94403, 2, 0, false),
        new PvpMemberSnapshot(94404, 2, 0, false),
        new PvpMemberSnapshot(94405, 0, 1, false),
        new PvpMemberSnapshot(94406, 0, 1, false));

    int remaining = L094_PvpSpectatorForfeitGuard.countRemainingActiveTeams(members);
    check(remaining == 2, "2v2 with 1 red disconnected still has 2 active teams, got: " + remaining);
    ForfeitDecision decision = L094_PvpSpectatorForfeitGuard.evaluateForfeitOnDisconnect(members);
    check(decision.action() == ForfeitAction.CONTINUE_MATCH,
        "2v2 single disconnect must continue match: " + decision);
    check(!decision.shouldReclaimOrphanRoom(), "2v2 room must not be reclaimed prematurely");

    int room = PvpMatchService.createRoom(dao, 94411, "R1", "Arena2v2", "PARTY", "Arena01", 4, 3, true);
    check(PvpMatchService.joinRoom(dao, room, 94412, "R2", 1), "R2 joined team 1");
    check(PvpMatchService.joinRoom(dao, room, 94413, "B1", 2), "B1 joined team 2");
    check(PvpMatchService.joinRoom(dao, room, 94414, "B2", 2), "B2 joined team 2");
    joinAsSpectator(dao, room, 94415, "Spec2v2");
    readyAndStart(dao, 94411, "R1", List.of(94412, 94413, 94414));

    ForfeitDecision live = L094_PvpSpectatorForfeitGuard.applyGuardedDisconnect(dao, room, 94412);
    check(live.action() == ForfeitAction.CONTINUE_MATCH, "live 2v2 continues after 1 drop");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "live 2v2 room remains PLAYING");
  }

  private static void testMutualSimultaneousDisconnectReclaimsOrphanRoom(
      P12WaveStateDao dao) throws Exception {
    int red = 94501;
    int blue = 94502;
    int spec1 = 94503;
    int spec2 = 94504;
    int room = startRanked1v1WithSpectators(dao, red, blue, List.of(spec1, spec2));

    ForfeitDecision decision = L094_PvpSpectatorForfeitGuard.applyGuardedDisconnect(
        dao, room, red, List.of(blue));
    check(decision.action() == ForfeitAction.CANCEL_DRAW_ORPHAN,
        "mutual disconnect returns CANCEL_DRAW_ORPHAN: " + decision);
    check(decision.remainingActiveTeams() == 0, "remainingActiveTeams == 0 on mutual drop");
    check(decision.winningTeam() == 0 && decision.winnerCharacterId() == 0,
        "no winner awarded on mutual disconnect");
    check(decision.shouldReclaimOrphanRoom(), "orphan room reclaimed on mutual disconnect");

    String stateAfter = queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room);
    check("SETTLED".equals(stateAfter), "mutual disconnect room SETTLED, got: " + stateAfter);
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room) == 0,
        "no forfeit win history written on mutual cancel");

    var qRed = PvpMatchService.enqueue(dao, red, "Red94501", "RANKED_1V1");
    check("QUEUED".equals(qRed.status()), "red unblocked after mutual reclaim: " + qRed.status());
    PvpMatchService.dequeue(dao, red);
    var qBlue = PvpMatchService.enqueue(dao, blue, "Blue94502", "RANKED_1V1");
    check("QUEUED".equals(qBlue.status()), "blue unblocked after mutual reclaim: " + qBlue.status());
    PvpMatchService.dequeue(dao, blue);
  }

  private static int startRanked1v1WithSpectators(
      P12WaveStateDao dao, int red, int blue, List<Integer> spectators) throws Exception {
    int room = PvpMatchService.createRoom(
        dao, red, "Red" + red, "L094Arena", "1V1", "Arena01", 2, 3, true);
    check(room > 0, "ranked room created");
    check(PvpMatchService.joinRoom(dao, room, blue, "Blue" + blue, 2), "blue joined team 2");
    for (int specId : spectators) {
      joinAsSpectator(dao, room, specId, "Spec" + specId);
    }
    readyAndStart(dao, red, "Red" + red, List.of(blue));
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "room entered PLAYING");
    return room;
  }

  private static void joinAsSpectator(P12WaveStateDao dao, int room, int specId, String name) {
    byte[] body = new PacketWriter()
        .u32(room)
        .bytes(RoleListBuilder.wstr(""))
        .u8(1)
        .toByteArray();
    Object res = send(dao, specId, name, PvpMatchService.OP_JOIN_ROOM, body);
    check("OK".equals(res), "spectator joined room: " + res);
  }

  private static void readyAndStart(
      P12WaveStateDao dao, int hostId, String hostName, List<Integer> nonHostIds) {
    for (int id : nonHostIds) {
      Object ready = send(dao, id, "P" + id, PvpMatchService.OP_READY, new byte[0]);
      check(Integer.valueOf(0).equals(ready), "member ready: " + id);
    }
    Object start = send(dao, hostId, hostName, PvpMatchService.OP_START_PVP, new byte[0]);
    check(Integer.valueOf(0).equals(start), "host started pvp");
  }

  private static Object send(P12WaveStateDao dao, int id, String account, int op, byte[] body) {
    Session session = new Session("l094-test-" + id, null, null);
    session.characterId(id);
    session.account(account);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, id, session, new Packet(op, body), out);
    return out.get("Result");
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
