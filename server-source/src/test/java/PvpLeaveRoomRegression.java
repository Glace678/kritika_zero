// 【模块职责】独立回归测试：验证 OP_LEAVE_ROOM 与断线共享原子退房状态机。
// 【上游入口与下游输出】使用 java.io.tmpdir 隔离 SQLite 验证排位判负、非排位关闭、房主移交与空房结算。
// 【线程模型与不变量】单 JVM 串行断言状态转移、幂等性、非阻塞重排与队列隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 PvpMatchService.leaveRoom 或 OP_LEAVE_ROOM 后必须运行本测试。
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
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;

public final class PvpLeaveRoomRegression {
  private PvpLeaveRoomRegression() {}

  public static void main(String[] args) throws Exception {
    runSuite("ranked-leave-", PvpLeaveRoomRegression::testRankedPlayingLeaveForfeitsAndUnblocks);
    runSuite("unranked-leave-", PvpLeaveRoomRegression::testUnrankedPlayingLeaveSettlesWithoutRatingChange);
    runSuite("waiting-host-", PvpLeaveRoomRegression::testWaitingHostLeaveTransfersHost);
    runSuite("waiting-last-", PvpLeaveRoomRegression::testWaitingLastMemberLeaveSettlesRoom);
    runSuite("leave-queue-", PvpLeaveRoomRegression::testLeaveRoomDoesNotDeleteMatchQueue);
    runSuite("host-balance-", PvpLeaveRoomRegression::testWaitingHostTransferAutoBalancesNewJoinerAndCanStart);
    runSuite("party-host-", PvpLeaveRoomRegression::testWaitingPartyHostLeavePromotesNewHostToTeam1WithoutNewJoiner);
    runSuite("spectator-", PvpLeaveRoomRegression::testSpectatorDoesNotBlockCountdownOrForfeit);
    runSuite("finals-wait-", PvpLeaveRoomRegression::testFinalsWaitingLeaveResetsBindingAndAllowsReentryToCrown);
    runSuite("finals-dirty-", PvpLeaveRoomRegression::testFinalsDirtySettledRoomBindingSelfHealsOnReentry);
    runSuite("finals-play-", PvpLeaveRoomRegression::testFinalsPlayingLeaveStillForfeitsAndAdvances);
    System.out.println("PASS: PvpLeaveRoomRegression (all 11 suites passed)");
  }

  @FunctionalInterface
  private interface Suite {
    void run(P12WaveStateDao dao) throws Exception;
  }

  private static void runSuite(String prefix, Suite suite) throws Exception {
    Path dir = Files.createTempDirectory("pvp-leave-room-" + prefix);
    Path dbPath = dir.resolve("pvp_leave_room.db");
    try (Database db = new Database(dbPath.toString())) {
      suite.run(new P12WaveStateDao(db));
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void testRankedPlayingLeaveForfeitsAndUnblocks(P12WaveStateDao dao) throws Exception {
    int leaver = 9101;
    int opponent = 9102;
    int room = PvpMatchService.createRoom(dao, leaver, "Leaver", "RankedArena", "1V1", "Arena01", 2, 3, true);
    check(room > 0, "ranked room created");
    check(PvpMatchService.joinRoom(dao, room, opponent, "Opponent", 2), "opponent joined ranked room");
    check(Integer.valueOf(0).equals(send(dao, opponent, "Opponent", PvpMatchService.OP_READY, new byte[0])),
        "opponent ready");
    check(Integer.valueOf(0).equals(send(dao, leaver, "Leaver", PvpMatchService.OP_START_PVP, new byte[0])),
        "ranked room started");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "ranked room is PLAYING");

    Object res = send(dao, leaver, "Leaver", PvpMatchService.OP_LEAVE_ROOM, new byte[0]);
    check(Integer.valueOf(0).equals(res), "leave room returns Result=0");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "ranked room settled on leave");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room) == 1,
        "exactly 1 match history row written");
    check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + room) == opponent,
        "opponent awarded win");
    check(queryInt(dao, "SELECT loser_id FROM pvp_match_history WHERE room_serial=" + room) == leaver,
        "leaver recorded as loser");

    int opponentRating = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + opponent);
    int leaverRating = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + leaver);
    check(opponentRating > 1500, "opponent rating increased: " + opponentRating);
    check(leaverRating < 1500, "leaver rating decreased: " + leaverRating);

    // Duplicate OP_LEAVE_ROOM must be idempotent without double deduction.
    Object dupRes = send(dao, leaver, "Leaver", PvpMatchService.OP_LEAVE_ROOM, new byte[0]);
    check(Integer.valueOf(0).equals(dupRes), "duplicate leave returns Result=0");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room) == 1,
        "duplicate leave did not add history row");
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + opponent) == opponentRating,
        "duplicate leave did not change opponent rating");
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + leaver) == leaverRating,
        "duplicate leave did not change leaver rating");

    // Neither player is blocked by hasActiveRoomOtherThan.
    var qOpp = PvpMatchService.enqueue(dao, opponent, "Opponent", "RANKED_1V1");
    check("QUEUED".equals(qOpp.status()), "opponent not blocked from enqueueing: " + qOpp.status());
    PvpMatchService.dequeue(dao, opponent);
    var qLeaver = PvpMatchService.enqueue(dao, leaver, "Leaver", "RANKED_1V1");
    check("QUEUED".equals(qLeaver.status()), "leaver not blocked from enqueueing: " + qLeaver.status());
    PvpMatchService.dequeue(dao, leaver);
  }

  private static void testUnrankedPlayingLeaveSettlesWithoutRatingChange(P12WaveStateDao dao) throws Exception {
    int host = 9201;
    int guest = 9202;
    int room = PvpMatchService.createRoom(dao, host, "UHost", "PracticeArena", "1V1", "Arena01", 2, 3, false);
    check(room > 0, "unranked room created");
    check(PvpMatchService.joinRoom(dao, room, guest, "UGuest", 2), "guest joined unranked room");
    check(Integer.valueOf(0).equals(send(dao, guest, "UGuest", PvpMatchService.OP_READY, new byte[0])),
        "guest ready");
    check(Integer.valueOf(0).equals(send(dao, host, "UHost", PvpMatchService.OP_START_PVP, new byte[0])),
        "unranked room started");

    int hostBefore = queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + host);
    check(hostBefore == 1500, "host starts at 1500");

    Object res = send(dao, guest, "UGuest", PvpMatchService.OP_LEAVE_ROOM, new byte[0]);
    check(Integer.valueOf(0).equals(res), "unranked leave returns Result=0");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "unranked room settled");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room) == 0,
        "unranked leave wrote no match history");
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + host) == 1500,
        "host rating unchanged");
    check(queryInt(dao, "SELECT wins + losses + draws FROM pvp_player_rating WHERE character_id=" + host) == 0,
        "host match count unchanged");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_player_rating WHERE character_id=" + guest) == 0,
        "guest rating row not created or altered");
  }

  private static void testWaitingHostLeaveTransfersHost(P12WaveStateDao dao) throws Exception {
    int host = 9301;
    int memberA = 9302;
    int memberB = 9303;
    int memberC = 9304;
    int room = PvpMatchService.createRoom(dao, host, "Host9301", "WaitTransfer", "PARTY", "Arena01", 4, 3, false);
    check(room > 0, "waiting room created");
    check(PvpMatchService.joinRoom(dao, room, memberA, "MemberA", 1), "memberA joined");
    check(PvpMatchService.joinRoom(dao, room, memberB, "MemberB", 2), "memberB joined");
    check(PvpMatchService.joinRoom(dao, room, memberC, "MemberC", 2), "memberC joined");

    Object res = send(dao, host, "Host9301", PvpMatchService.OP_LEAVE_ROOM, new byte[0]);
    check(Integer.valueOf(0).equals(res), "host leave returns Result=0");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + host) == 0, "old host removed from pvp_room_member");
    check(queryInt(dao, "SELECT host_id FROM pvp_room WHERE room_serial=" + room) == memberA,
        "host transferred to memberA");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "room stays WAITING after host transfer");

    // New host can kick memberB.
    byte[] kickBody = writeWstr("MemberB");
    Object kickRes = send(dao, memberA, "MemberA", PvpMatchService.OP_KICK, kickBody);
    check("SUCCESS".equals(kickRes), "new host successfully kicked memberB: " + kickRes);
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + memberB) == 0, "memberB removed by new host");

    // New host can start match once remaining opposing member is ready.
    check(Integer.valueOf(0).equals(send(dao, memberC, "MemberC", PvpMatchService.OP_READY, new byte[0])),
        "memberC ready");
    check(Integer.valueOf(0).equals(send(dao, memberA, "MemberA", PvpMatchService.OP_START_PVP, new byte[0])),
        "new host started pvp");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "room transitioned to PLAYING by new host");
  }

  private static void testWaitingLastMemberLeaveSettlesRoom(P12WaveStateDao dao) throws Exception {
    int solo = 9401;
    int lateJoiner = 9402;
    int room = PvpMatchService.createRoom(dao, solo, "Solo9401", "SoloWait", "1V1", "Arena01", 2, 3, false);
    check(room > 0, "solo waiting room created");

    Object res = send(dao, solo, "Solo9401", PvpMatchService.OP_LEAVE_ROOM, new byte[0]);
    check(Integer.valueOf(0).equals(res), "solo leave returns Result=0");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + solo) == 0, "solo member removed");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "empty waiting room settled");

    byte[] joinBody = new PacketWriter().u32(room).toByteArray();
    Object joinRes = send(dao, lateJoiner, "Late9402", PvpMatchService.OP_JOIN_ROOM, joinBody);
    check("FAIL".equals(joinRes), "joining settled room rejected: " + joinRes);
  }

  private static void testLeaveRoomDoesNotDeleteMatchQueue(P12WaveStateDao dao) throws Exception {
    int queued = 9501;
    var q = PvpMatchService.enqueue(dao, queued, "Q9501", "RANKED_1V1");
    check("QUEUED".equals(q.status()), "9501 queued");
    Object res = send(dao, queued, "Q9501", PvpMatchService.OP_LEAVE_ROOM, new byte[0]);
    check(Integer.valueOf(0).equals(res), "leave room while queued returns Result=0");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_queue WHERE character_id=" + queued) == 1,
        "leaveRoom did not remove queue entry");
    PvpMatchService.dequeue(dao, queued);
  }

  private static void testWaitingHostTransferAutoBalancesNewJoinerAndCanStart(P12WaveStateDao dao)
      throws Exception {
    int hostA = 9601;
    int playerB = 9602;
    int playerC = 9603;

    Map<String, Object> createOut = sendMap(
        dao, hostA, "HostA9601", PvpMatchService.OP_CREATE_ROOM, writeWstr("AutoBal1v1"));
    check("SUCCESS".equals(createOut.get("Result")), "A created room via OP_CREATE_ROOM");
    int room = ((Number) createOut.get("RoomSerial")).intValue();
    check(room > 0, "valid room serial created");
    check(queryInt(dao, "SELECT team FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + hostA) == 1, "hostA placed in team=1");

    byte[] joinBody = new PacketWriter().u32(room).toByteArray();
    check("OK".equals(send(dao, playerB, "PlayerB9602", PvpMatchService.OP_JOIN_ROOM, joinBody)),
        "B joined room via OP_JOIN_ROOM");
    check(queryInt(dao, "SELECT team FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + playerB) == 2, "playerB auto-balanced to team=2");

    check(Integer.valueOf(0).equals(send(dao, hostA, "HostA9601", PvpMatchService.OP_LEAVE_ROOM, new byte[0])),
        "hostA left WAITING room");
    check(queryInt(dao, "SELECT host_id FROM pvp_room WHERE room_serial=" + room) == playerB,
        "host transferred to playerB");
    check(queryInt(dao, "SELECT team FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + playerB) == 1, "new host playerB promoted to team=1");

    check("OK".equals(send(dao, playerC, "PlayerC9603", PvpMatchService.OP_JOIN_ROOM, joinBody)),
        "C joined room via OP_JOIN_ROOM");
    check(queryInt(dao, "SELECT team FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + playerC) == 2, "playerC auto-balanced to team=2");

    check(Integer.valueOf(0).equals(send(dao, playerC, "PlayerC9603", PvpMatchService.OP_READY, new byte[0])),
        "playerC ready");
    // Repeated OP_JOIN_ROOM must remain idempotent and keep original team and readiness.
    check("OK".equals(send(dao, playerC, "PlayerC9603", PvpMatchService.OP_JOIN_ROOM, joinBody)),
        "repeated OP_JOIN_ROOM by playerC returns OK");
    check(queryInt(dao, "SELECT team FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + playerC) == 2, "repeated join preserved playerC team=2");
    check(queryInt(dao, "SELECT is_ready FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + playerC) == 1, "repeated join preserved playerC is_ready=1");

    check(Integer.valueOf(0).equals(send(dao, playerB, "PlayerB9602", PvpMatchService.OP_START_PVP, new byte[0])),
        "new host playerB started pvp with Result=0");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "room transitioned to PLAYING after host transfer and auto-balance");
  }

  private static void testWaitingPartyHostLeavePromotesNewHostToTeam1WithoutNewJoiner(
      P12WaveStateDao dao) throws Exception {
    int hostA = 9701;
    int playerB = 9702;
    int playerC = 9703;
    int room = PvpMatchService.createRoom(dao, hostA, "HostA9701", "PartyFallback", "PARTY", "Arena01", 4, 3, false);
    check(room > 0, "party waiting room created");
    check(PvpMatchService.joinRoom(dao, room, playerB, "PlayerB9702", 2), "playerB joined team=2");
    check(PvpMatchService.joinRoom(dao, room, playerC, "PlayerC9703", 2), "playerC joined team=2");

    check(Integer.valueOf(0).equals(send(dao, hostA, "HostA9701", PvpMatchService.OP_LEAVE_ROOM, new byte[0])),
        "hostA left party waiting room");
    check(queryInt(dao, "SELECT host_id FROM pvp_room WHERE room_serial=" + room) == playerB,
        "host transferred to playerB");
    check(queryInt(dao, "SELECT team FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + playerB) == 1, "new host playerB moved to team=1 when team=1 became empty");
    check(queryInt(dao, "SELECT team FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + playerC) == 2, "playerC remained on team=2");

    check(Integer.valueOf(0).equals(send(dao, playerC, "PlayerC9703", PvpMatchService.OP_READY, new byte[0])),
        "playerC ready");
    check(Integer.valueOf(0).equals(send(dao, playerB, "PlayerB9702", PvpMatchService.OP_START_PVP, new byte[0])),
        "new host playerB started party room without new joiner");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "party room transitioned to PLAYING");
  }

  private static void testSpectatorDoesNotBlockCountdownOrForfeit(P12WaveStateDao dao) throws Exception {
    // 1. Custom PLAYING room with spectator: countdown completes for combatants, spectator leave is isolated.
    int host = 9601;
    int guest = 9602;
    int watcher = 9603;
    int customRoom = PvpMatchService.createRoom(dao, host, "CHost", "WatchCustom", "1V1", "Arena01", 2, 3, false);
    check(customRoom > 0, "custom room created");
    check(PvpMatchService.joinRoom(dao, customRoom, guest, "CGuest", 2), "guest joined custom room");
    check(Integer.valueOf(0).equals(send(dao, guest, "CGuest", PvpMatchService.OP_READY, new byte[0])),
        "custom guest ready");
    check(Integer.valueOf(0).equals(send(dao, host, "CHost", PvpMatchService.OP_START_PVP, new byte[0])),
        "custom room started");

    byte[] watchBody = new PacketWriter().u32(customRoom).u16(0).u8(1).toByteArray();
    check("OK".equals(send(dao, watcher, "CWatcher", PvpMatchService.OP_JOIN_ROOM, watchBody)),
        "spectator joined custom playing room");
    check(queryInt(dao, "SELECT list_type FROM pvp_room_member WHERE room_serial=" + customRoom
        + " AND character_id=" + watcher) == 1, "spectator stored with list_type=1");

    check(Integer.valueOf(0).equals(send(dao, host, "CHost", PvpMatchService.OP_COUNTDOWN_END, new byte[0])),
        "host countdown end");
    check(Integer.valueOf(0).equals(send(dao, guest, "CGuest", PvpMatchService.OP_COUNTDOWN_END, new byte[0])),
        "guest countdown end");
    check(queryInt(dao, "SELECT countdown_completed FROM pvp_room_round_state WHERE room_serial="
        + customRoom) == 1, "countdown_completed=1 despite spectator not reporting");

    check(Integer.valueOf(0).equals(send(dao, watcher, "CWatcher", PvpMatchService.OP_LEAVE_ROOM, new byte[0])),
        "spectator leave returns Result=0");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + customRoom
        + " AND character_id=" + watcher) == 0, "spectator removed on leave");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + customRoom)),
        "spectator leave did not settle room");
    check(queryInt(dao, "SELECT host_id FROM pvp_room WHERE room_serial=" + customRoom) == host,
        "spectator leave did not change host");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + customRoom) == 0,
        "spectator leave did not write match history");

    // 2. Ranked PLAYING room with spectator row: combatant leave must still forfeit via recordResult.
    int rLeaver = 9611;
    int rOpponent = 9612;
    int rWatcher = 9613;
    int rankedRoom = PvpMatchService.createRoom(dao, rLeaver, "RLeaver", "WatchRanked", "1V1", "Arena01", 2, 3, true);
    check(rankedRoom > 0, "ranked watch room created");
    check(PvpMatchService.joinRoom(dao, rankedRoom, rOpponent, "ROpp", 2), "ranked opp joined");
    check(Integer.valueOf(0).equals(send(dao, rOpponent, "ROpp", PvpMatchService.OP_READY, new byte[0])),
        "ranked opp ready");
    check(Integer.valueOf(0).equals(send(dao, rLeaver, "RLeaver", PvpMatchService.OP_START_PVP, new byte[0])),
        "ranked watch room started");
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO pvp_room_member(room_serial,character_id,player_name,team,slot_index,"
                + "is_ready,list_type,joined_at) VALUES(?,?,?,0,-1,0,1,?)")) {
      ps.setInt(1, rankedRoom);
      ps.setInt(2, rWatcher);
      ps.setString(3, "RWatcher");
      ps.setLong(4, System.currentTimeMillis());
      ps.executeUpdate();
    }

    check(Integer.valueOf(0).equals(send(dao, rLeaver, "RLeaver", PvpMatchService.OP_COUNTDOWN_END, new byte[0])),
        "ranked leaver countdown end");
    check(Integer.valueOf(0).equals(send(dao, rOpponent, "ROpp", PvpMatchService.OP_COUNTDOWN_END, new byte[0])),
        "ranked opp countdown end");
    check(queryInt(dao, "SELECT countdown_completed FROM pvp_room_round_state WHERE room_serial="
        + rankedRoom) == 1, "ranked countdown_completed=1 with spectator present");

    check(Integer.valueOf(0).equals(send(dao, rLeaver, "RLeaver", PvpMatchService.OP_LEAVE_ROOM, new byte[0])),
        "ranked combatant leave returns Result=0");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + rankedRoom)),
        "ranked room settled on combatant leave despite spectator");
    check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + rankedRoom) == rOpponent,
        "ranked opponent awarded win despite spectator");
    check(queryInt(dao, "SELECT loser_id FROM pvp_match_history WHERE room_serial=" + rankedRoom) == rLeaver,
        "ranked leaver recorded as loser despite spectator");
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + rLeaver) < 1500,
        "ranked leaver rating penalized despite spectator");
  }

  private static void testFinalsWaitingLeaveResetsBindingAndAllowsReentryToCrown(P12WaveStateDao dao)
      throws Exception {
    int season = 91;
    int playerA = 9801;
    int playerB = 9802;
    prepareTwoFinalists(dao, season, playerA, "FinA9801", playerB, "FinB9802", 9811, 9812);

    // 场景 A：A 建房进入 WAITING 后主动离房，随后 B 与 A 二次入场并完赛加冕
    int room1 = joinFinalsRoom(dao, season, playerA, "FinA9801");
    check(room1 > 0, "FinA created finals room R1");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room1)),
        "R1 starts in WAITING");

    check(Integer.valueOf(0).equals(send(dao, playerA, "FinA9801", PvpMatchService.OP_LEAVE_ROOM, new byte[0])),
        "FinA OP_LEAVE_ROOM returns Result=0");
    assertFinalsRoomResetAfterWaitingLeave(dao, season, room1, playerA, playerB);

    // B 首次入场创建新房 R2，再模拟断线清理也应同样重置
    int roomTemp = joinFinalsRoom(dao, season, playerB, "FinB9802");
    check(roomTemp > 0 && roomTemp != room1, "FinB created new WAITING room after R1 reset");
    PvpMatchService.onDisconnect(dao, playerB);
    assertFinalsRoomResetAfterWaitingLeave(dao, season, roomTemp, playerA, playerB);

    // B 与 A 依次二次入场，生成 R2 并切换为 PLAYING
    int room2ByB = joinFinalsRoom(dao, season, playerB, "FinB9802");
    check(room2ByB > 0 && room2ByB != room1 && room2ByB != roomTemp, "FinB created fresh room R2");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room2ByB)),
        "R2 is WAITING with only FinB");
    int room2ByA = joinFinalsRoom(dao, season, playerA, "FinA9801");
    check(room2ByA == room2ByB, "FinA joined same R2");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room2ByB)),
        "R2 transitioned to PLAYING when both finalists entered");
    check(findActiveRoomSql(dao, playerA) == room2ByB, "findActiveRoom(A) returns R2");
    check(findActiveRoomSql(dao, playerB) == room2ByB, "findActiveRoom(B) returns R2");

    // 正常结算后产生冠军
    PvpMatchService.settleMatch(dao, room2ByB, playerB, playerA, false);
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room2ByB)),
        "R2 settled");
    check("WINNER".equals(queryStr(dao, "SELECT state FROM pvp_tournament_entry WHERE season_id="
        + season + " AND character_id=" + playerB)), "FinB crowned WINNER");
    check("ELIMINATED".equals(queryStr(dao, "SELECT state FROM pvp_tournament_entry WHERE season_id="
        + season + " AND character_id=" + playerA)), "FinA marked ELIMINATED");
  }

  private static void testFinalsDirtySettledRoomBindingSelfHealsOnReentry(P12WaveStateDao dao)
      throws Exception {
    int season = 92;
    int playerA = 9821;
    int playerB = 9822;
    prepareTwoFinalists(dao, season, playerA, "DirtyA", playerB, "DirtyB", 9831, 9832);

    // 场景 B：人工构造历史脏数据（match.state='IN_ROOM' 指向一个已 SETTLED 的房间）
    int staleRoom = joinFinalsRoom(dao, season, playerA, "DirtyA");
    check(staleRoom > 0, "stale room created");
    execSql(dao, "DELETE FROM pvp_room_member WHERE room_serial=" + staleRoom);
    execSql(dao, "UPDATE pvp_room SET state='SETTLED', is_playing=0 WHERE room_serial=" + staleRoom);
    execSql(dao, "UPDATE pvp_tournament_match SET room_serial=" + staleRoom
        + ", state='IN_ROOM' WHERE season_id=" + season);
    execSql(dao, "UPDATE pvp_tournament_entry SET room_serial=" + staleRoom
        + " WHERE season_id=" + season + " AND character_id=" + playerA);

    int rebuiltRoom = joinFinalsRoom(dao, season, playerB, "DirtyB");
    check(rebuiltRoom > 0 && rebuiltRoom != staleRoom, "dirty binding rebuilt new room: " + rebuiltRoom);
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + rebuiltRoom)),
        "rebuilt room is WAITING");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + staleRoom) == 0,
        "no member inserted into stale SETTLED room");
    check(queryInt(dao, "SELECT room_serial FROM pvp_tournament_match WHERE season_id=" + season)
        == rebuiltRoom, "match room_serial updated to rebuilt room");
    check(queryInt(dao, "SELECT room_serial FROM pvp_tournament_entry WHERE season_id=" + season
        + " AND character_id=" + playerA) == 0, "other player stale entry room_serial cleared to 0");
    check(queryInt(dao, "SELECT room_serial FROM pvp_tournament_entry WHERE season_id=" + season
        + " AND character_id=" + playerB) == rebuiltRoom, "joining player entry room_serial updated");

    int joinedA = joinFinalsRoom(dao, season, playerA, "DirtyA");
    check(joinedA == rebuiltRoom, "DirtyA joined rebuilt room");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + rebuiltRoom)),
        "rebuilt room transitioned to PLAYING");
    check(findActiveRoomSql(dao, playerA) == rebuiltRoom, "findActiveRoom(DirtyA) returns rebuilt room");
    check(findActiveRoomSql(dao, playerB) == rebuiltRoom, "findActiveRoom(DirtyB) returns rebuilt room");
  }

  private static void testFinalsPlayingLeaveStillForfeitsAndAdvances(P12WaveStateDao dao)
      throws Exception {
    int season = 93;
    int playerA = 9841;
    int playerB = 9842;
    prepareTwoFinalists(dao, season, playerA, "PlayA", playerB, "PlayB", 9851, 9852);

    // 场景 C：双方入场进入 PLAYING 后 A 离房，仍触发 recordResult 判 B 胜并推进赛程
    int roomA = joinFinalsRoom(dao, season, playerA, "PlayA");
    int roomB = joinFinalsRoom(dao, season, playerB, "PlayB");
    check(roomA > 0 && roomA == roomB, "PlayA and PlayB share finals room");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomA)),
        "finals room is PLAYING");

    check(Integer.valueOf(0).equals(send(dao, playerA, "PlayA", PvpMatchService.OP_LEAVE_ROOM, new byte[0])),
        "PlayA leave during PLAYING returns Result=0");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomA)),
        "finals room settled on PLAYING leave");
    check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + roomA) == playerB,
        "PlayB recorded as match history winner");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_tournament_match WHERE season_id="
        + season)), "finals match settled");
    check(queryInt(dao, "SELECT winner_character_id FROM pvp_tournament_match WHERE season_id="
        + season) == playerB, "PlayB recorded as finals match winner");
    check("WINNER".equals(queryStr(dao, "SELECT state FROM pvp_tournament_entry WHERE season_id="
        + season + " AND character_id=" + playerB)), "PlayB advanced/crowned WINNER");
    check("ELIMINATED".equals(queryStr(dao, "SELECT state FROM pvp_tournament_entry WHERE season_id="
        + season + " AND character_id=" + playerA)), "PlayA marked ELIMINATED");
  }

  private static void assertFinalsRoomResetAfterWaitingLeave(
      P12WaveStateDao dao, int season, int settledRoom, int playerA, int playerB) throws Exception {
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + settledRoom)),
        "empty finals WAITING room marked SETTLED");
    check(queryInt(dao, "SELECT room_serial FROM pvp_tournament_match WHERE season_id=" + season) == 0,
        "pvp_tournament_match.room_serial reset to 0");
    check("PENDING".equals(queryStr(dao, "SELECT state FROM pvp_tournament_match WHERE season_id="
        + season)), "pvp_tournament_match.state reset to PENDING");
    check(queryInt(dao, "SELECT room_serial FROM pvp_tournament_entry WHERE season_id=" + season
        + " AND character_id=" + playerA) == 0, "playerA entry room_serial reset to 0");
    check(queryInt(dao, "SELECT room_serial FROM pvp_tournament_entry WHERE season_id=" + season
        + " AND character_id=" + playerB) == 0, "playerB entry room_serial reset to 0");
  }

  private static void prepareTwoFinalists(
      P12WaveStateDao dao, int season, int playerA, String nameA, int playerB, String nameB,
      int dummyA, int dummyB) throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);
    activateSeason(dao, season);
    qualifyFinalist(dao, season, playerA, nameA, dummyA, "Dum" + dummyA);
    qualifyFinalist(dao, season, playerB, nameB, dummyB, "Dum" + dummyB);
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=" + season
        + " AND round_number=1") == 1, "1 finals match paired for season " + season);
  }

  private static void activateSeason(P12WaveStateDao dao, int season) throws Exception {
    execSql(dao, "INSERT INTO pvp_season_state(season_id,is_ended,ended_at,is_active,started_at) "
        + "VALUES(" + season + ",0,0,1,1) ON CONFLICT(season_id) DO UPDATE SET is_active=1, is_ended=0");
    execSql(dao, "UPDATE pvp_season_state SET is_active=0 WHERE season_id<>" + season);
  }

  private static void qualifyFinalist(
      P12WaveStateDao dao, int season, int winnerId, String winnerName, int dummyId, String dummyName) {
    check(PvpMatchService.applyTournament(dao, season, winnerId, winnerName).success(), "apply " + winnerName);
    check(PvpMatchService.applyTournament(dao, season, dummyId, dummyName).success(), "apply " + dummyName);
    check(PvpMatchService.joinTournamentPrelim(dao, season, winnerId, winnerName).success(),
        "join prelim " + winnerName);
    var res = PvpMatchService.joinTournamentPrelim(dao, season, dummyId, dummyName);
    check(res.success() && res.roomSerial() > 0, "matched prelim for " + winnerName);
    PvpMatchService.settleMatch(dao, res.roomSerial(), winnerId, dummyId, false);
  }

  private static int joinFinalsRoom(P12WaveStateDao dao, int season, int charId, String name)
      throws Exception {
    activateSeason(dao, season);
    Map<String, Object> out = sendMap(dao, charId, name, PvpMatchService.OP_JOIN_FINALS_ROOM, new byte[0]);
    check(Integer.valueOf(0).equals(out.get("Result")), "OP_JOIN_FINALS_ROOM ok for " + name + ": " + out);
    return ((Number) out.get("RoomSerial")).intValue();
  }

  private static int findActiveRoomSql(P12WaveStateDao dao, int characterId) throws Exception {
    int found = queryInt(dao, "SELECT r.room_serial FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE m.character_id=" + characterId + " AND r.state<>'SETTLED' "
        + "ORDER BY r.room_serial DESC LIMIT 1");
    return Math.max(0, found);
  }

  private static void execSql(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.executeUpdate();
    }
  }

  private static Object send(P12WaveStateDao dao, int id, String account, int op, byte[] body) {
    return sendMap(dao, id, account, op, body).get("Result");
  }

  private static Map<String, Object> sendMap(
      P12WaveStateDao dao, int id, String account, int op, byte[] body) {
    Session session = new Session("leave-test-" + id, null, null);
    session.characterId(id);
    session.account(account);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, id, session, new Packet(op, body), out);
    return out;
  }

  private static byte[] writeWstr(String text) {
    var w = new PacketWriter();
    w.u16(text.length());
    for (int i = 0; i < text.length(); i++) {
      w.u16(text.charAt(i));
    }
    return w.toByteArray();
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
