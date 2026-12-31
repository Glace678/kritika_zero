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
      testGuildSiegeSystemManagedRoomBlocksRegularManagement(dao);
      testTournamentFinalsSystemManagedRoomBlocksRegularManagement(dao);
      testCustomRoomRegularManagementStillWorks(dao);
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
    int host = 9751;
    int guest = 9752;
    int watcher = 9753;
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

  private static void testGuildSiegeSystemManagedRoomBlocksRegularManagement(P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild ("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 10, novice INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR REPLACE INTO game_guild(id,level,novice) VALUES(9001,10,0),(9002,10,0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member ("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR REPLACE INTO guild_member(character_id,guild_id,grade) VALUES"
          + "(9801,9001,'NORMAL'),(9802,9002,'NORMAL'),(9803,9001,'MANAGER'),(9804,9001,'NORMAL')");
    }
    Map<String, Object> joinA = sendMap(dao, 9801, "SiegeMemberA",
        PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(1, 9001L, 0));
    check(Integer.valueOf(0).equals(joinA.get("Result")), "guild A member joins siege zone 1");
    int room = ((Number) joinA.get("RoomNumber")).intValue();
    check(room > 0, "siege room created");
    check(Integer.valueOf(0).equals(send(dao, 9802, "SiegeMemberB",
        PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(1, 9002L, 0))),
        "guild B member joins siege zone 1");
    check(queryInt(dao, "SELECT host_id FROM pvp_room WHERE room_serial=" + room) == 9801,
        "first joiner recorded as host_id");

    // 全部 6 类常规管理与手动开赛协议均必须被拒绝且不改动数据库。
    check("FAIL".equals(send(dao, 9801, "SiegeMemberA", PvpMatchService.OP_KICK, writeWstr("SiegeMemberB"))),
        "siege OP_KICK rejected");
    check(Integer.valueOf(1).equals(send(dao, 9801, "SiegeMemberA",
        PvpMatchService.OP_SLOT_CLOSE, slotCloseBody(2, true))), "siege OP_SLOT_CLOSE rejected");
    check(Integer.valueOf(1).equals(send(dao, 9801, "SiegeMemberA", PvpMatchService.OP_CHANGE_ROOM_INFO,
        changeRoomInfoBody(1, "Arena99", 9, "LockedSiege", "pw123", true))),
        "siege OP_CHANGE_ROOM_INFO rejected");
    check(Integer.valueOf(1).equals(send(dao, 9801, "SiegeMemberA",
        PvpMatchService.OP_CHANGE_LEADER, writeWstr("SiegeMemberB"))), "siege OP_CHANGE_LEADER rejected");
    check(Integer.valueOf(1).equals(send(dao, 9801, "SiegeMemberA",
        PvpMatchService.OP_CHANGE_LIST_TYPE, changeListTypeBody(1, 0, -1))), "siege spectate switch rejected");
    check(Integer.valueOf(1).equals(send(dao, 9801, "SiegeMemberA",
        PvpMatchService.OP_CHANGE_LIST_TYPE, changeListTypeBody(0, 2, -1))), "siege team switch rejected");
    check(Integer.valueOf(1).equals(send(dao, 9801, "SiegeMemberA",
        PvpMatchService.OP_START_PVP, new byte[0])), "siege OP_START_PVP rejected");

    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=9802") == 1, "enemy guild member still in siege room");
    check(queryInt(dao, "SELECT closed_slots_mask FROM pvp_room WHERE room_serial=" + room) == 0,
        "siege closed_slots_mask unchanged");
    check(queryInt(dao, "SELECT is_secret FROM pvp_room WHERE room_serial=" + room) == 0,
        "siege is_secret unchanged");
    check("SIEGE_Z1".equals(queryStr(dao, "SELECT battle_type FROM pvp_room WHERE room_serial=" + room)),
        "siege battle_type unchanged");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "siege state remains WAITING");

    // 后续同公会官员与成员仍可正常入场，且同公会官员可通过 OP_KICK_SIEGE_ENTRY 合法踢人。
    check(Integer.valueOf(0).equals(send(dao, 9803, "SiegeOfficerA",
        PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(1, 9001L, 0))), "officer joins siege");
    check(Integer.valueOf(0).equals(send(dao, 9804, "SiegeNormalA2",
        PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(1, 9001L, 0))), "normal member joins siege");
    check(Integer.valueOf(0).equals(send(dao, 9803, "SiegeOfficerA",
        PvpMatchService.OP_KICK_SIEGE_ENTRY, siegeKickBody(1, 9001L, "SiegeNormalA2"))),
        "same-guild officer OP_KICK_SIEGE_ENTRY succeeds");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + room
        + " AND character_id=9804") == 0, "kicked guild member removed from siege room");
  }

  private static void testTournamentFinalsSystemManagedRoomBlocksRegularManagement(P12WaveStateDao dao)
      throws Exception {
    int f1 = 9811;
    int f2 = 9813;
    qualifyTwoFinalists(dao, PvpMatchService.DEFAULT_SEASON_ID, f1, 9812, f2, 9814);
    Map<String, Object> f1Join = sendMap(dao, f1, "FinalsP1", PvpMatchService.OP_JOIN_FINALS_ROOM, new byte[0]);
    check(Integer.valueOf(0).equals(f1Join.get("Result")), "first finalist joined finals room");
    int room = ((Number) f1Join.get("RoomSerial")).intValue();
    check(room > 0, "finals room created");
    int initScore = queryInt(dao, "SELECT fight_end_score FROM pvp_room WHERE room_serial=" + room);
    String initMap = queryStr(dao, "SELECT map_id FROM pvp_room WHERE room_serial=" + room);

    check("FAIL".equals(send(dao, f1, "FinalsP1", PvpMatchService.OP_KICK, writeWstr("FinalsP2"))),
        "finals OP_KICK rejected");
    check(Integer.valueOf(1).equals(send(dao, f1, "FinalsP1",
        PvpMatchService.OP_SLOT_CLOSE, slotCloseBody(1, true))), "finals OP_SLOT_CLOSE rejected");
    check(Integer.valueOf(1).equals(send(dao, f1, "FinalsP1", PvpMatchService.OP_CHANGE_ROOM_INFO,
        changeRoomInfoBody(2, "TamperedMap", 99, "TamperedFinals", "pw", true))),
        "finals OP_CHANGE_ROOM_INFO rejected");
    check(Integer.valueOf(1).equals(send(dao, f1, "FinalsP1",
        PvpMatchService.OP_CHANGE_LEADER, writeWstr("FinalsP2"))), "finals OP_CHANGE_LEADER rejected");
    check(Integer.valueOf(1).equals(send(dao, f1, "FinalsP1",
        PvpMatchService.OP_CHANGE_LIST_TYPE, changeListTypeBody(1, 0, -1))), "finals OP_CHANGE_LIST_TYPE rejected");
    check(Integer.valueOf(1).equals(send(dao, f1, "FinalsP1",
        PvpMatchService.OP_START_PVP, new byte[0])), "finals OP_START_PVP rejected");

    check(queryInt(dao, "SELECT fight_end_score FROM pvp_room WHERE room_serial=" + room) == initScore,
        "finals fight_end_score unchanged");
    check(initMap.equals(queryStr(dao, "SELECT map_id FROM pvp_room WHERE room_serial=" + room)),
        "finals map_id unchanged");
    check("WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "finals room remains WAITING before opponent joins");

    Map<String, Object> f2Join = sendMap(dao, f2, "FinalsP2", PvpMatchService.OP_JOIN_FINALS_ROOM, new byte[0]);
    check(Integer.valueOf(0).equals(f2Join.get("Result")), "second finalist joined finals room");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "finals room auto-transitioned to PLAYING");
  }

  private static void testCustomRoomRegularManagementStillWorks(P12WaveStateDao dao) throws Exception {
    int host = 9821;
    int guest = 9822;
    int guest2 = 9823;
    int room = PvpMatchService.createRoom(dao, host, "CHost9821", "CustomRoom", "PARTY", "Arena01", 4, 3, false);
    check(room > 0, "custom room created");
    check(PvpMatchService.joinRoom(dao, room, guest, "CGuest9822", 2), "guest joined custom room");

    check(Integer.valueOf(0).equals(send(dao, host, "CHost9821", PvpMatchService.OP_CHANGE_ROOM_INFO,
        changeRoomInfoBody(4, "Arena02", 5, "UpdatedCustom", "pass", true))),
        "custom OP_CHANGE_ROOM_INFO succeeds");
    check("Arena02".equals(queryStr(dao, "SELECT map_id FROM pvp_room WHERE room_serial=" + room)),
        "custom map_id updated");
    check(Integer.valueOf(0).equals(send(dao, host, "CHost9821",
        PvpMatchService.OP_SLOT_CLOSE, slotCloseBody(3, true))), "custom OP_SLOT_CLOSE succeeds");
    check(queryInt(dao, "SELECT closed_slots_mask FROM pvp_room WHERE room_serial=" + room) == (1 << 3),
        "custom slot 3 closed");
    check("SUCCESS".equals(send(dao, host, "CHost9821", PvpMatchService.OP_KICK, writeWstr("CGuest9822"))),
        "custom OP_KICK succeeds");
    byte[] joinWithPw = new PacketWriter().u32(room).bytes(writeWstr("pass")).u8(0).u8(2).toByteArray();
    check("OK".equals(send(dao, guest2, "CGuest9823", PvpMatchService.OP_JOIN_ROOM, joinWithPw)),
        "guest2 joined password-protected custom room");
    check(Integer.valueOf(0).equals(send(dao, guest2, "CGuest9823",
        PvpMatchService.OP_CHANGE_LIST_TYPE, changeListTypeBody(1, 0, -1))),
        "custom OP_CHANGE_LIST_TYPE to spectator succeeds");
    check(Integer.valueOf(0).equals(send(dao, guest2, "CGuest9823",
        PvpMatchService.OP_CHANGE_LIST_TYPE, changeListTypeBody(0, 2, -1))),
        "custom OP_CHANGE_LIST_TYPE back to combatant succeeds");
    check(Integer.valueOf(0).equals(send(dao, guest2, "CGuest9823", PvpMatchService.OP_READY, new byte[0])),
        "guest2 ready");
    check(Integer.valueOf(0).equals(send(dao, host, "CHost9821", PvpMatchService.OP_START_PVP, new byte[0])),
        "custom OP_START_PVP succeeds");
    check("PLAYING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + room)),
        "custom room transitioned to PLAYING");
  }

  private static void qualifyTwoFinalists(
      P12WaveStateDao dao, int seasonId, int f1, int opp1, int f2, int opp2) {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, seasonId, "REGISTRATION", now - 60_000L, now + 300_000L, 2);
    for (int id : new int[] {f1, opp1, f2, opp2}) {
      check(PvpMatchService.applyTournament(dao, seasonId, id, "TP" + id).success(), "apply tourn " + id);
    }
    for (int i = 0; i < 2; i++) {
      var j1 = PvpMatchService.joinTournamentPrelim(dao, seasonId, f1, "TP" + f1);
      check(j1.success(), "prelim join f1 ok");
      var m1 = PvpMatchService.joinTournamentPrelim(dao, seasonId, opp1, "TP" + opp1);
      check(m1.success() && m1.roomSerial() > 0, "prelim match 1 created");
      PvpMatchService.settleMatch(dao, m1.roomSerial(), f1, opp1, false);
      var j2 = PvpMatchService.joinTournamentPrelim(dao, seasonId, f2, "TP" + f2);
      check(j2.success(), "prelim join f2 ok");
      var m2 = PvpMatchService.joinTournamentPrelim(dao, seasonId, opp2, "TP" + opp2);
      check(m2.success() && m2.roomSerial() > 0, "prelim match 2 created");
      PvpMatchService.settleMatch(dao, m2.roomSerial(), f2, opp2, false);
    }
  }

  private static byte[] siegeJoinBody(int zoneIndex, long guildId, int isWatch) {
    return new PacketWriter().u32(zoneIndex).u64(guildId).u32(isWatch).toByteArray();
  }

  private static byte[] siegeKickBody(int zoneIndex, long guildId, String targetName) {
    return new PacketWriter().u32(zoneIndex).u64(guildId).bytes(writeWstr(targetName)).toByteArray();
  }

  private static byte[] changeRoomInfoBody(
      int battleTypeCode, String mapId, int fightEndScore, String roomName, String password, boolean secret) {
    return new PacketWriter()
        .u32(battleTypeCode)
        .bytes(writeWstr(mapId))
        .u32(fightEndScore)
        .bytes(writeWstr(roomName))
        .bytes(writeWstr(password))
        .u8(secret ? 1 : 0)
        .toByteArray();
  }

  private static byte[] changeListTypeBody(int listType, int reqTeam, int reqSlot) {
    return new PacketWriter().u32(listType).u32(reqTeam).u32(reqSlot).toByteArray();
  }

  private static byte[] slotCloseBody(int slotIndex, boolean close) {
    return new PacketWriter().u32(slotIndex).u8(close ? 1 : 0).toByteArray();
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
