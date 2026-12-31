/* 【模块职责】验证自定义房间强制非排位及入队、入房、结算全链路同账号互斥守卫。
 * 【上游入口与下游输出】经 P12WaveRouter 与 PvpMatchService 生产入口写入隔离 SQLite 并回读校验。
 * 【线程模型与不变量】OP_CREATE_ROOM 恒为非排位；同账号角色无法互配、同房或触发排位加扣分。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时 SQLite 库，修改 PvP 排位守卫后运行本回归。
 */
package org.jfzr.pvp.arena;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;

public final class PvpRankedIntegrityRegression {
  private static final byte[] EMPTY = new byte[0];

  private PvpRankedIntegrityRegression() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
  }

  private static Session session(int characterId, String accountName) {
    Session s = new Session("pvp-integrity-" + characterId, null, null);
    s.characterId(characterId);
    s.playerSerial(characterId + 60000);
    s.account(accountName);
    return s;
  }

  private static Map<String, Object> sendRouted(
      Database db, Session session, int opcode, byte[] body) {
    var replies = new ArrayList<Packet>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "dispatch handled opcode 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    var route = P12BinaryWireCodec.route(opcode);
    if (!route.emitsReply()) {
      return Map.of();
    }
    check(replies.size() == 1, "expected single reply for 0x" + Integer.toHexString(opcode));
    return PvpMatchService.decodeRoomReply(route, replies.getFirst().body());
  }

  private static Map<String, Object> sendDirect(
      P12WaveStateDao dao, int characterId, String accountName, int opcode, byte[] body) {
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, characterId, session(characterId, accountName),
        new Packet(opcode, body), out);
    return out;
  }

  private static int queryInt(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static String queryStr(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void seedCharactersWithAccounts(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
          + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id, account_id, gold, dia) VALUES "
          + "(1001, 100, 0, 0), (1002, 100, 0, 0), (2001, 200, 0, 0), (3001, 300, 0, 0)");
    }
  }

  private static void testCustomRoomIsUnranked(Path dir) throws Exception {
    Path dbFile = dir.resolve("custom_unranked.db");
    Database db = new Database(dbFile.toString());
    try {
      seedCharactersWithAccounts(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session host = session(1001, "Acct100A");
      Session guest = session(2001, "Acct200A");

      Map<String, Object> created = sendRouted(db, host, PvpMatchService.OP_CREATE_ROOM, EMPTY);
      check("SUCCESS".equals(created.get("Result")), "OP_CREATE_ROOM succeeded: " + created);
      check(Boolean.FALSE.equals(created.get("IsRankGame")),
          "CreateRoomResult IsRankGame must be false: " + created);
      int roomSerial = ((Number) created.get("RoomSerial")).intValue();
      check(roomSerial > 0, "valid roomSerial created");
      check(queryInt(db, "SELECT is_ranked FROM pvp_room WHERE room_serial=?", roomSerial) == 0,
          "pvp_room.is_ranked must be 0 for OP_CREATE_ROOM");

      Map<String, Object> joined = sendRouted(
          db, guest, PvpMatchService.OP_JOIN_ROOM, new PacketWriter().u32(roomSerial).toByteArray());
      check("OK".equals(joined.get("Result")), "different account joined custom room");

      sendRouted(db, guest, PvpMatchService.OP_READY, EMPTY);
      Map<String, Object> started = sendRouted(db, host, PvpMatchService.OP_START_PVP, EMPTY);
      check(((Number) started.get("Result")).intValue() == 0, "host started custom room");

      sendRouted(db, guest, PvpMatchService.OP_GIVE_UP, EMPTY);
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "custom room settled after guest forfeit");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", roomSerial) == 1,
          "custom room forfeit recorded match history");

      check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=?", 1001) == 1500,
          "host rating unchanged after custom room forfeit");
      check(queryInt(db, "SELECT wins + losses + draws FROM pvp_player_rating WHERE character_id=?", 1001) == 0,
          "host ranked match count remains 0 after custom room forfeit");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_player_rating WHERE character_id=?", 2001) == 0,
          "guest rating row not created/modified by custom room forfeit");

      check(PvpMatchService.closeSeason(dao, PvpMatchService.DEFAULT_SEASON_ID), "close season");
      var hostClaim = PvpMatchService.claimSeasonReward(dao, 1001, PvpMatchService.DEFAULT_SEASON_ID);
      var guestClaim = PvpMatchService.claimSeasonReward(dao, 2001, PvpMatchService.DEFAULT_SEASON_ID);
      check(!hostClaim.claimed() && hostClaim.goldReward() == 0L && hostClaim.diaReward() == 0L,
          "custom room winner cannot claim season reward");
      check(!guestClaim.claimed() && guestClaim.goldReward() == 0L && guestClaim.diaReward() == 0L,
          "custom room loser cannot claim season reward");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testSameAccountQueueGuard(Path dir) throws Exception {
    Path dbFile = dir.resolve("same_account_queue.db");
    try (Database db = new Database(dbFile.toString())) {
      seedCharactersWithAccounts(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      var qA = PvpMatchService.enqueue(dao, 1001, "Acct100A", "RANKED_1V1");
      check(!qA.matched() && "QUEUED".equals(qA.status()), "char A queued: " + qA);

      var qB = PvpMatchService.enqueue(dao, 1002, "Acct100B", "RANKED_1V1");
      check(!qB.matched() && "SAME_ACCOUNT_ACTIVE".equals(qB.status()),
          "same-account char B rejected while A queued: " + qB);
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_queue WHERE character_id=?", 1002) == 0,
          "char B not inserted into queue");

      var qC = PvpMatchService.enqueue(dao, 2001, "Acct200A", "RANKED_1V1");
      check(qC.matched() && "MATCHED".equals(qC.status()) && qC.opponentId() == 1001,
          "different-account char C matched with char A: " + qC);
      check(queryInt(db, "SELECT is_ranked FROM pvp_room WHERE room_serial=?", qC.roomSerial()) == 1,
          "queue-created room is ranked");

      var qBWhilePlaying = PvpMatchService.enqueue(dao, 1002, "Acct100B", "RANKED_1V1");
      check(!qBWhilePlaying.matched() && "SAME_ACCOUNT_ACTIVE".equals(qBWhilePlaying.status()),
          "same-account char B rejected while A is in active room: " + qBWhilePlaying);

      var settled = PvpMatchService.settleMatch(dao, qC.roomSerial(), 1001, 2001, false);
      check(settled.winnerAfter() > settled.winnerBefore() && settled.loserAfter() < settled.loserBefore(),
          "cross-account ranked match updates Glicko-2 ratings");

      var qBAfterSettle = PvpMatchService.enqueue(dao, 1002, "Acct100B", "RANKED_1V1");
      check(!qBAfterSettle.matched() && "QUEUED".equals(qBAfterSettle.status()),
          "char B allowed to queue after A room settled: " + qBAfterSettle);
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testSameAccountJoinRoomGuard(Path dir) throws Exception {
    Path dbFile = dir.resolve("same_account_join.db");
    try (Database db = new Database(dbFile.toString())) {
      seedCharactersWithAccounts(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      int room = PvpMatchService.createRoom(dao, 1001, "Acct100A", "Duel", "1V1", "Arena01", 2, 3, false);
      check(room > 0, "char A created room");

      check(!PvpMatchService.joinRoom(dao, room, 1002, "Acct100B", 2),
          "PvpMatchService.joinRoom rejects same-account char B");
      Map<String, Object> joinReply = sendDirect(
          dao, 1002, "Acct100B", PvpMatchService.OP_JOIN_ROOM, new PacketWriter().u32(room).toByteArray());
      check("FAIL".equals(joinReply.get("Result")),
          "OP_JOIN_ROOM returns FAIL for same-account char B: " + joinReply);

      check(PvpMatchService.joinRoom(dao, room, 1001, "Acct100A", 1),
          "idempotent rejoin by same character still succeeds");
      check(PvpMatchService.joinRoom(dao, room, 2001, "Acct200A", 2),
          "different-account char C joins room");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testSameAccountRankedSettlementDefense(Path dir) throws Exception {
    Path dbFile = dir.resolve("same_account_settle.db");
    try (Database db = new Database(dbFile.toString())) {
      seedCharactersWithAccounts(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long now = System.currentTimeMillis();

      // Initialize schema via a harmless call
      PvpMatchService.dequeue(dao, 1001);

      int dirtyRoom1 = insertDirtyPlayingRankedRoom(db, 1001, 1002, now);
      boolean rejected = false;
      try {
        PvpMatchService.settleMatch(dao, dirtyRoom1, 1001, 1002, false);
      } catch (BusinessRejectionException ex) {
        rejected = ex.getMessage() != null && ex.getMessage().contains("Same-account");
      }
      check(rejected, "settleMatch throws BusinessRejectionException for same-account ranked room");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_player_rating WHERE character_id IN (1001, 1002)") == 0,
          "rejected settleMatch does not write ratings");

      // Defensive secondary guard in recordResult via forfeit/disconnect
      PvpMatchService.onDisconnect(dao, 1002);
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", dirtyRoom1)),
          "dirty same-account ranked room closed on disconnect");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_player_rating WHERE character_id IN (1001, 1002)") == 0,
          "disconnect on dirty same-account ranked room does not alter ratings");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", dirtyRoom1) == 0,
          "disconnect on dirty same-account ranked room does not write ranked history");

      int dirtyRoom2 = insertDirtyPlayingRankedRoom(db, 1001, 1002, now + 1);
      sendDirect(dao, 1002, "Acct100B", PvpMatchService.OP_GIVE_UP, EMPTY);
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", dirtyRoom2)),
          "dirty same-account ranked room closed on forfeit");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_player_rating WHERE character_id IN (1001, 1002)") == 0,
          "forfeit on dirty same-account ranked room does not alter ratings");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static int insertDirtyPlayingRankedRoom(Database db, int charA, int charB, long now) throws Exception {
    try (Connection conn = db.open()) {
      int roomSerial;
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO pvp_room(room_name,host_id,mode,battle_type,map_id,max_players,"
              + "fight_end_score,is_ranked,is_playing,state,updated_at) "
              + "VALUES('DirtyRanked',?,'RANKED_1V1','1V1','Arena01',2,3,1,1,'PLAYING',?)",
          Statement.RETURN_GENERATED_KEYS)) {
        ps.setInt(1, charA);
        ps.setLong(2, now);
        ps.executeUpdate();
        try (ResultSet keys = ps.getGeneratedKeys()) {
          check(keys.next(), "dirty room inserted");
          roomSerial = keys.getInt(1);
        }
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO pvp_room_member(room_serial,character_id,player_name,team,slot_index,is_ready) "
              + "VALUES(?,?,?,1,0,1),(?,?,?,2,1,1)")) {
        ps.setInt(1, roomSerial);
        ps.setInt(2, charA);
        ps.setString(3, "Char" + charA);
        ps.setInt(4, roomSerial);
        ps.setInt(5, charB);
        ps.setString(6, "Char" + charB);
        ps.executeUpdate();
      }
      return roomSerial;
    }
  }

  private static void testSpectatorFilterAndLeaveIsolation(Path dir) throws Exception {
    Path dbFile = dir.resolve("spectator_filter_leave.db");
    try (Database db = new Database(dbFile.toString())) {
      seedCharactersWithAccounts(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 用例 C + B + A（OP_LEAVE_ROOM 对照）：Alice(1001) 与 Bob(2001) 排位开局 + SpectatorEve(3001)
      int room1 = startRankedMatchWithSpectator(db, dao, 1001, "Alice", 2001, "Bob", 3001, "SpectatorEve");
      var cd1 = PvpMatchService.completeCountdown(dao, 1001);
      var cd2 = PvpMatchService.completeCountdown(dao, 2001);
      check(cd1.accepted() && !cd1.allCompleted() && cd1.activeCount() == 2 && cd1.completedCount() == 1,
          "Alice countdown recorded with activeCount=2: " + cd1);
      check(cd2.accepted() && cd2.allCompleted() && cd2.activeCount() == 2 && cd2.completedCount() == 2,
          "Bob countdown completes match despite spectator: " + cd2);
      check(queryInt(db, "SELECT countdown_completed FROM pvp_room_round_state WHERE room_serial=?", room1) == 1,
          "countdown_completed=1 with spectator present");

      // 用例 B：SpectatorEve 离房不影响 PLAYING 状态、评分与战绩，并清理其倒计时记录
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "INSERT OR IGNORE INTO pvp_room_countdown(room_serial,round_number,character_id,completed_at) "
                  + "VALUES(?,1,?,?)")) {
        ps.setInt(1, room1);
        ps.setInt(2, 3001);
        ps.setLong(3, System.currentTimeMillis());
        ps.executeUpdate();
      }
      sendDirect(dao, 3001, "SpectatorEve", PvpMatchService.OP_LEAVE_ROOM, EMPTY);
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND character_id=3001", room1) == 0,
          "SpectatorEve member row removed on leave");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_countdown WHERE room_serial=? AND character_id=3001", room1) == 0,
          "SpectatorEve countdown row cleaned on leave");
      check("PLAYING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room1))
          && queryInt(db, "SELECT is_playing FROM pvp_room WHERE room_serial=?", room1) == 1,
          "room remains PLAYING after spectator leave");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", room1) == 0,
          "no match history written on spectator leave");

      // 重新写入观战者后由 Bob 发送 OP_LEAVE_ROOM -> 必须立即判负结算
      insertSpectator(db, room1, 3001, "SpectatorEve");
      sendDirect(dao, 2001, "Bob", PvpMatchService.OP_LEAVE_ROOM, EMPTY);
      assertRankedForfeitSettled(db, room1, 1001, 2001, 1, 1);

      // 用例 A（onDisconnect 对照）：有观战者在场时 Bob 断线同样立即判负扣分
      int room2 = startRankedMatchWithSpectator(db, dao, 1001, "Alice", 2001, "Bob", 3001, "SpectatorEve");
      PvpMatchService.onDisconnect(dao, 2001);
      assertRankedForfeitSettled(db, room2, 1001, 2001, 2, 2);
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static int startRankedMatchWithSpectator(
      Database db, P12WaveStateDao dao, int p1, String n1, int p2, String n2, int spec, String sName)
      throws Exception {
    var q1 = PvpMatchService.enqueue(dao, p1, n1, "RANKED_1V1");
    var q2 = PvpMatchService.enqueue(dao, p2, n2, "RANKED_1V1");
    check(!q1.matched() && q2.matched() && q2.roomSerial() > 0, "RANKED_1V1 matched");
    insertSpectator(db, q2.roomSerial(), spec, sName);
    return q2.roomSerial();
  }

  private static void insertSpectator(Database db, int roomSerial, int charId, String name) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO pvp_room_member(room_serial,character_id,player_name,team,slot_index,"
                + "is_ready,list_type,joined_at) VALUES(?,?,?,0,-1,0,1,?)")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, charId);
      ps.setString(3, name);
      ps.setLong(4, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static void assertRankedForfeitSettled(
      Database db, int roomSerial, int winnerId, int loserId, int expectedWins, int expectedLosses)
      throws Exception {
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
        "ranked room settled on forfeit");
    check(queryInt(db, "SELECT is_playing FROM pvp_room WHERE room_serial=?", roomSerial) == 0,
        "ranked room is_playing=0 after forfeit");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=? AND winner_id=? AND loser_id=?",
        roomSerial, winnerId, loserId) == 1, "ranked forfeit history written");
    check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=?", winnerId) > 1500
        && queryInt(db, "SELECT wins FROM pvp_player_rating WHERE character_id=?", winnerId) == expectedWins,
        "winner rating > 1500 and wins=" + expectedWins);
    check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=?", loserId) < 1500
        && queryInt(db, "SELECT losses FROM pvp_player_rating WHERE character_id=?", loserId) == expectedLosses,
        "loser rating < 1500 and losses=" + expectedLosses);
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-ranked-integrity-");
    try {
      testCustomRoomIsUnranked(dir);
      testSameAccountQueueGuard(dir);
      testSameAccountJoinRoomGuard(dir);
      testSameAccountRankedSettlementDefense(dir);
      testSpectatorFilterAndLeaveIsolation(dir);
      System.out.println("PASS: PvpRankedIntegrityRegression (all 5 suites passed)");
    } finally {
      Files.deleteIfExists(dir);
    }
  }
}
