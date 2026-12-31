// 【模块职责】独立回归测试：验证 OP_LEAVE_ROOM 与断线共享原子退房状态机。
// 【上游入口与下游输出】使用 java.io.tmpdir 隔离 SQLite 验证排位判负、非排位关闭、房主移交与空房结算。
// 【线程模型与不变量】单 JVM 串行断言状态转移、幂等性、非阻塞重排与队列隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 PvpMatchService.leaveRoom 或 OP_LEAVE_ROOM 后必须运行本测试。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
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
      testMultiplayerTrialRoomSkipsHistoryAndDailyProgress(dao);
      testMultiplayerNormalRoomRecordsHistoryAndDailyProgress(dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PvpLeaveRoomRegression (all 10 suites passed)");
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

  private static void testMultiplayerTrialRoomSkipsHistoryAndDailyProgress(P12WaveStateDao dao)
      throws Exception {
    int host = 9801;
    int ally = 9802;
    int victim = 9803;
    seedDistinctAccounts(dao, host, 19801L, ally, 19802L, victim, 19803L);
    long nowMs = 1_767_225_600_000L; // 2026-01-01T00:00:00Z

    Map<String, Object> createOut = sendMap(dao, host, "TrialHost9801", PvpMatchService.OP_TRIAL,
        buildCreateRoomBody("TrialTeam2v1", "PARTY", "Arena01", 1, 4));
    check(Integer.valueOf(0).equals(createOut.get("Result")), "OP_TRIAL created room");
    int room = ((Number) createOut.get("RoomSerial")).intValue();
    check(room > 0, "trial room serial valid");
    check(queryInt(dao, "SELECT is_trial FROM pvp_room WHERE room_serial=" + room) == 1,
        "trial room stored with is_trial=1");

    check("OK".equals(send(dao, ally, "TrialAlly9802", PvpMatchService.OP_JOIN_ROOM,
        buildJoinRoomBody(room, 1))), "ally joined trial room team 1");
    check("OK".equals(send(dao, victim, "TrialVictim9803", PvpMatchService.OP_JOIN_ROOM,
        buildJoinRoomBody(room, 2))), "victim joined trial room team 2");
    check(Integer.valueOf(0).equals(send(dao, ally, "TrialAlly9802", PvpMatchService.OP_READY, new byte[0])),
        "ally ready in trial room");
    check(Integer.valueOf(0).equals(send(dao, victim, "TrialVictim9803", PvpMatchService.OP_READY, new byte[0])),
        "victim ready in trial room");
    check(Integer.valueOf(0).equals(send(dao, host, "TrialHost9801", PvpMatchService.OP_START_PVP, new byte[0])),
        "trial room started");

    var killRes = PvpMatchService.recordCombatKill(dao, room, host, victim, List.of(), nowMs);
    check(killRes.accepted() && killRes.settled(), "trial 2v1 kill settled match");
    check(killRes.settlement() != null && killRes.settlement().matchId() == 0L,
        "trial 2v1 settlement returns matchId=0");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "trial room marked SETTLED");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room) == 0,
        "trial room wrote 0 pvp_match_history rows");
    for (int cid : new int[] {host, ally, victim}) {
      check(queryInt(dao, "SELECT COALESCE(SUM(matches_played),0) FROM pvp_daily_reward_progress "
          + "WHERE character_id=" + cid) == 0, "trial daily matches_played=0 for " + cid);
      check(queryInt(dao, "SELECT COALESCE(SUM(wins),0) FROM pvp_daily_reward_progress "
          + "WHERE character_id=" + cid) == 0, "trial daily wins=0 for " + cid);
      var claim = PvpMatchService.claimDailyPvpReward(dao, cid, nowMs);
      check(!claim.claimed() && claim.grantedGold() == 0L, "trial daily claim rejected for " + cid);
    }
    check(queryInt(dao, "SELECT rating FROM pvp_player_rating WHERE character_id=" + host) == 1500,
        "trial host rating unchanged");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_player_rating WHERE character_id IN ("
        + ally + "," + victim + ")") == 0, "trial joiners rating rows untouched");
  }

  private static void testMultiplayerNormalRoomRecordsHistoryAndDailyProgress(P12WaveStateDao dao)
      throws Exception {
    int host = 9811;
    int ally = 9812;
    int victim = 9813;
    seedDistinctAccounts(dao, host, 19811L, ally, 19812L, victim, 19813L);
    long nowMs = 1_767_312_000_000L; // 2026-01-02T00:00:00Z

    Map<String, Object> createOut = sendMap(dao, host, "NormHost9811", PvpMatchService.OP_CREATE_ROOM,
        buildCreateRoomBody("NormTeam2v1", "PARTY", "Arena01", 1, 4));
    check("SUCCESS".equals(createOut.get("Result")), "OP_CREATE_ROOM created normal room");
    int room = ((Number) createOut.get("RoomSerial")).intValue();
    check(room > 0 && queryInt(dao, "SELECT is_trial FROM pvp_room WHERE room_serial=" + room) == 0,
        "normal room stored with is_trial=0");

    check("OK".equals(send(dao, ally, "NormAlly9812", PvpMatchService.OP_JOIN_ROOM,
        buildJoinRoomBody(room, 1))), "ally joined normal room team 1");
    check("OK".equals(send(dao, victim, "NormVictim9813", PvpMatchService.OP_JOIN_ROOM,
        buildJoinRoomBody(room, 2))), "victim joined normal room team 2");
    check(Integer.valueOf(0).equals(send(dao, ally, "NormAlly9812", PvpMatchService.OP_READY, new byte[0])),
        "ally ready in normal room");
    check(Integer.valueOf(0).equals(send(dao, victim, "NormVictim9813", PvpMatchService.OP_READY, new byte[0])),
        "victim ready in normal room");
    check(Integer.valueOf(0).equals(send(dao, host, "NormHost9811", PvpMatchService.OP_START_PVP, new byte[0])),
        "normal room started");

    var killRes = PvpMatchService.recordCombatKill(dao, room, host, victim, List.of(), nowMs);
    check(killRes.accepted() && killRes.settled(), "normal 2v1 kill settled match");
    check(killRes.settlement() != null && killRes.settlement().matchId() > 0L,
        "normal 2v1 settlement returns positive matchId");
    check("SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "normal room marked SETTLED");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=" + room) == 2,
        "normal 2v1 wrote 2 pvp_match_history rows");
    for (int cid : new int[] {host, ally}) {
      check(queryInt(dao, "SELECT matches_played FROM pvp_daily_reward_progress WHERE character_id=" + cid) == 1
          && queryInt(dao, "SELECT wins FROM pvp_daily_reward_progress WHERE character_id=" + cid) == 1,
          "winner received participation and first-win progress: " + cid);
      var claim = PvpMatchService.claimDailyPvpReward(dao, cid, nowMs);
      check(claim.claimed() && claim.participationClaimed() && claim.firstWinClaimed(),
          "winner claimed daily participation and first-win reward: " + cid);
    }
    check(queryInt(dao, "SELECT matches_played FROM pvp_daily_reward_progress WHERE character_id=" + victim) == 1
        && queryInt(dao, "SELECT wins FROM pvp_daily_reward_progress WHERE character_id=" + victim) == 0,
        "loser received participation progress without win");
    var loserClaim = PvpMatchService.claimDailyPvpReward(dao, victim, nowMs);
    check(loserClaim.claimed() && loserClaim.participationClaimed() && !loserClaim.firstWinClaimed(),
        "loser claimed daily participation reward only");
  }

  private static void seedDistinctAccounts(
      P12WaveStateDao dao, int c1, long a1, int c2, long a2, int c3, long a3) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 0,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR REPLACE INTO game_character(id, account_id, gold, dia) VALUES"
          + "(" + c1 + "," + a1 + ",0,0),(" + c2 + "," + a2 + ",0,0),(" + c3 + "," + a3 + ",0,0)");
    }
  }

  private static byte[] buildCreateRoomBody(
      String roomName, String battleType, String mapId, int fightEndScore, int maxPlayers) {
    var w = new PacketWriter();
    writeWstrInto(w, roomName);
    writeWstrInto(w, "");
    w.u8(0);
    writeWstrInto(w, battleType);
    writeWstrInto(w, mapId);
    w.u32(fightEndScore);
    w.u32(maxPlayers);
    w.u8(0);
    return w.toByteArray();
  }

  private static byte[] buildJoinRoomBody(int roomSerial, int preferredTeam) {
    var w = new PacketWriter();
    w.u32(roomSerial);
    writeWstrInto(w, "");
    w.u8(0);
    w.u8(preferredTeam);
    return w.toByteArray();
  }

  private static void writeWstrInto(PacketWriter w, String text) {
    w.u16(text.length());
    for (int i = 0; i < text.length(); i++) {
      w.u16(text.charAt(i));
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
