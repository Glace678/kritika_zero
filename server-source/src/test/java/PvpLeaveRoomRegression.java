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
import java.util.List;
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
    Path dir = Files.createTempDirectory("pvp-leave-room-test-");
    Path dbPath = dir.resolve("pvp_leave_room.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      testRankedPlayingLeaveForfeitsAndUnblocks(dao);
      testUnrankedPlayingLeaveSettlesWithoutRatingChange(dao);
      testWaitingHostLeaveTransfersHost(dao);
      testWaitingLastMemberLeaveSettlesRoom(dao);
      testLeaveRoomDoesNotDeleteMatchQueue(dao);
      testWaitingHostTransferAutoBalancesNewJoinerAndCanStart(dao);
      testWaitingPartyHostLeavePromotesNewHostToTeam1WithoutNewJoiner(dao);
      testSpectatorDoesNotBlockCountdownOrForfeit(dao);
      test2v2SingleForfeitKeepsPlayingAndAllowsTeamFinish(dao);
      test2v2LastMemberForfeitSettlesFullTeam(dao);
      testSpectatorForfeitRejectedAnd1v1ForfeitPreserved(dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PvpLeaveRoomRegression (all 11 suites passed)");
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
    int host = 9621;
    int guest = 9622;
    int watcher = 9623;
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

  private static void test2v2SingleForfeitKeepsPlayingAndAllowsTeamFinish(P12WaveStateDao dao)
      throws Exception {
    int redA = 9801;
    int redB = 9802;
    int blueC = 9803;
    int blueD = 9804;
    int room = PvpMatchService.createRoom(dao, redA, "RedA", "Team2v2A", "PARTY", "Arena01", 4, 2, true);
    check(room > 0, "2v2 room A created");
    check(PvpMatchService.joinRoom(dao, room, redB, "RedB", 1), "redB joined team 1");
    check(PvpMatchService.joinRoom(dao, room, blueC, "BlueC", 2), "blueC joined team 2");
    check(PvpMatchService.joinRoom(dao, room, blueD, "BlueD", 2), "blueD joined team 2");
    check(Integer.valueOf(0).equals(send(dao, redB, "RedB", PvpMatchService.OP_READY, new byte[0])), "redB ready");
    check(Integer.valueOf(0).equals(send(dao, blueC, "BlueC", PvpMatchService.OP_READY, new byte[0])), "blueC ready");
    check(Integer.valueOf(0).equals(send(dao, blueD, "BlueD", PvpMatchService.OP_READY, new byte[0])), "blueD ready");
    check(Integer.valueOf(0).equals(send(dao, redA, "RedA", PvpMatchService.OP_START_PVP, new byte[0])), "2v2 room started");

    check(Integer.valueOf(0).equals(send(dao, redA, "RedA", PvpMatchService.OP_GIVE_UP, new byte[0])),
        "single 2v2 forfeit returns Result=0");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "2v2 room stays PLAYING after single forfeit");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=" + redA) == 0, "forfeiting member redA removed");
    check(queryInt(dao, "SELECT host_id FROM pvp_room WHERE room_serial=" + room) == redB,
        "host transferred from redA to redB");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room) == 0,
        "no match history written after single forfeit");

    long now = System.currentTimeMillis();
    var kill1 = PvpMatchService.recordCombatKill(dao, room, blueC, redB, List.of(blueD), now);
    check(kill1.accepted() && !kill1.settled(), "first kill accepted without settling");
    var kill2 = PvpMatchService.recordCombatKill(dao, room, blueD, redB, List.of(blueC), now + 1000L);
    check(kill2.accepted() && kill2.settled(), "second kill settles 2v2 room");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "2v2 room SETTLED after normal team finish");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room
        + " AND winner_id=" + blueC) == 1, "blueC recorded in match history");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room
        + " AND winner_id=" + blueD) == 1, "blueD recorded in match history");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room
        + " AND loser_id=" + redB) >= 1, "redB recorded as loser in match history");
    check(queryInt(dao, "SELECT wins FROM pvp_daily_reward_progress WHERE character_id=" + blueC) == 1,
        "blueC daily win progress recorded");
    check(queryInt(dao, "SELECT wins FROM pvp_daily_reward_progress WHERE character_id=" + blueD) == 1,
        "blueD daily win progress recorded");
    check(queryInt(dao, "SELECT matches_played FROM pvp_daily_reward_progress WHERE character_id=" + redB) == 1,
        "redB daily match progress recorded");
  }

  private static void test2v2LastMemberForfeitSettlesFullTeam(P12WaveStateDao dao) throws Exception {
    int redA = 9811;
    int redB = 9812;
    int blueC = 9813;
    int blueD = 9814;
    int room = PvpMatchService.createRoom(dao, redA, "RedA2", "Team2v2B", "PARTY", "Arena01", 4, 3, true);
    check(room > 0, "2v2 room B created");
    check(PvpMatchService.joinRoom(dao, room, redB, "RedB2", 1), "redB2 joined team 1");
    check(PvpMatchService.joinRoom(dao, room, blueC, "BlueC2", 2), "blueC2 joined team 2");
    check(PvpMatchService.joinRoom(dao, room, blueD, "BlueD2", 2), "blueD2 joined team 2");
    check(Integer.valueOf(0).equals(send(dao, redB, "RedB2", PvpMatchService.OP_READY, new byte[0])), "redB2 ready");
    check(Integer.valueOf(0).equals(send(dao, blueC, "BlueC2", PvpMatchService.OP_READY, new byte[0])), "blueC2 ready");
    check(Integer.valueOf(0).equals(send(dao, blueD, "BlueD2", PvpMatchService.OP_READY, new byte[0])), "blueD2 ready");
    check(Integer.valueOf(0).equals(send(dao, redA, "RedA2", PvpMatchService.OP_START_PVP, new byte[0])), "2v2 room B started");

    check(Integer.valueOf(0).equals(send(dao, redA, "RedA2", PvpMatchService.OP_GIVE_UP, new byte[0])),
        "first red forfeit returns Result=0");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "room stays PLAYING after first red forfeit");

    check(Integer.valueOf(0).equals(send(dao, redB, "RedB2", PvpMatchService.OP_GIVE_UP, new byte[0])),
        "last red member forfeit returns Result=0");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "room SETTLED when last red member forfeits");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room
        + " AND winner_id=" + blueC) == 1, "blueC2 awarded win in match history");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room
        + " AND winner_id=" + blueD) == 1, "blueD2 awarded win in match history");
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + blueC) > 1500,
        "blueC2 rating increased");
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + blueD) > 1500,
        "blueD2 rating increased");
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + redB) < 1500,
        "redB2 rating decreased");
    check(queryInt(dao, "SELECT wins FROM pvp_daily_reward_progress WHERE character_id=" + blueC) == 1,
        "blueC2 daily first-win progress recorded");
    check(queryInt(dao, "SELECT wins FROM pvp_daily_reward_progress WHERE character_id=" + blueD) == 1,
        "blueD2 daily first-win progress recorded");
    check(queryInt(dao, "SELECT matches_played FROM pvp_daily_reward_progress WHERE character_id=" + redB) == 1,
        "redB2 daily participation progress recorded");
  }

  private static void testSpectatorForfeitRejectedAnd1v1ForfeitPreserved(P12WaveStateDao dao)
      throws Exception {
    int p1 = 9821;
    int p2 = 9822;
    int watcher = 9823;
    int room = PvpMatchService.createRoom(dao, p1, "SoloA", "Forfeit1v1", "1V1", "Arena01", 2, 3, true);
    check(room > 0, "1v1 forfeit room created");
    check(PvpMatchService.joinRoom(dao, room, p2, "SoloB", 2), "p2 joined 1v1 room");
    check(Integer.valueOf(0).equals(send(dao, p2, "SoloB", PvpMatchService.OP_READY, new byte[0])), "p2 ready");
    check(Integer.valueOf(0).equals(send(dao, p1, "SoloA", PvpMatchService.OP_START_PVP, new byte[0])), "1v1 room started");

    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO pvp_room_member(room_serial,character_id,player_name,team,slot_index,"
                + "is_ready,list_type,joined_at) VALUES(?,?,?,0,-1,0,1,?)")) {
      ps.setInt(1, room);
      ps.setInt(2, watcher);
      ps.setString(3, "Spec9823");
      ps.setLong(4, System.currentTimeMillis());
      ps.executeUpdate();
    }

    check(Integer.valueOf(1).equals(send(dao, watcher, "Spec9823", PvpMatchService.OP_GIVE_UP, new byte[0])),
        "spectator OP_GIVE_UP rejected with Result=1");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "spectator OP_GIVE_UP leaves room PLAYING");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room) == 0,
        "spectator OP_GIVE_UP writes no history");

    check(Integer.valueOf(0).equals(send(dao, p1, "SoloA", PvpMatchService.OP_GIVE_UP, new byte[0])),
        "1v1 combatant OP_GIVE_UP returns Result=0");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "1v1 room SETTLED on forfeit");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room) == 1,
        "1v1 forfeit writes exactly 1 match history row");
    check(queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + room) == p2,
        "1v1 opponent awarded win");
    check(queryInt(dao, "SELECT loser_id FROM pvp_match_history WHERE room_serial=" + room) == p1,
        "1v1 forfeiter recorded as loser");
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + p2) > 1500,
        "1v1 winner rating increased");
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + p1) < 1500,
        "1v1 loser rating decreased");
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
