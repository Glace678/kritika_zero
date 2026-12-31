// 【模块职责】L073 排位结算实弹回归靶场：复现 P1 0 秒投降+回房重放刷分、验证 P8 阴性对照与守卫正反例。
// 【上游入口与下游输出】经 P12WaveRouter 与 PvpMatchService 生产入口写入隔离临时 SQLite，并对照 L073_PvpSettlementGuard 校验。
// 【线程模型与不变量】每组实弹场景使用独立临时库并在 finally 中关闭批引擎与清理文件，不污染存量库或源码。
// 【安全修改指南（供人类与轻量 AI 阅读）】次日接入 3 处单行接线后，P1 实弹复现段应转为全部拦截，届时同步更新断言。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.redteam.guards.L073_PvpSettlementGuard;
import org.jfzr.redteam.guards.L073_PvpSettlementGuard.GuardDecision;
import org.jfzr.session.Session;

public final class PvpArenaBettingFuzzTest_PR1322 {
  private static final byte[] EMPTY = new byte[0];

  private PvpArenaBettingFuzzTest_PR1322() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l073-pvp-fuzz-");
    try {
      testP1RankedZeroSecReturnRoomReplayAndGuard(dir);
      testP8NegativeControlAddScoreAndWinSubstage(dir);
      testLegitimateFreeRoomRematchAndValidForfeit(dir);
      testFuzzReturnRoomMatrix();
      testFuzzGiveUpMatrix();
      System.out.println(
          "PASS: PvpArenaBettingFuzzTest (P1 live probe + guard, P8 negative control, legitimate flows, fuzz matrix)");
    } finally {
      Files.deleteIfExists(dir);
    }
  }

  /** 实弹复现 P1_PVP_RANKED_0S_RETURN_ROOM_REPLAY 并验证 L073_PvpSettlementGuard 100% 拦截。 */
  private static void testP1RankedZeroSecReturnRoomReplayAndGuard(Path dir) throws Exception {
    Path dbFile = dir.resolve("p1_ranked_replay.db");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      var q1 = PvpMatchService.enqueue(dao, 9101, "RedTeamAlpha", "RANKED_1V1");
      var q2 = PvpMatchService.enqueue(dao, 9102, "RedTeamBeta", "RANKED_1V1");
      check(!q1.matched() && q2.matched(), "ranked 1v1 queue matched");
      int roomSerial = q2.roomSerial();
      check(roomSerial == 1, "initial ranked roomSerial=1, got " + roomSerial);

      int[] guardBlocks = executeThreeRoundZeroSecReplay(dao, roomSerial);
      int histCount = queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", roomSerial);
      int winsA = queryInt(db, "SELECT wins FROM pvp_player_rating WHERE character_id=9101");
      int ratingA = queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=9101");
      System.out.println("P1_LIVE_EVIDENCE: roomSerial=" + roomSerial
          + " histCount=" + histCount + " winsA=" + winsA + " ratingA=" + ratingA);

      check(histCount == 3, "baseline probe reproduced histCount=3, got " + histCount);
      check(winsA == 3, "baseline probe reproduced winsA=3, got " + winsA);
      check(ratingA > 1500, "baseline probe boosted ratingA above 1500, got " + ratingA);
      check(guardBlocks[0] == 3, "guard blocked all 3 zero-sec give-ups");
      check(guardBlocks[1] == 2, "guard blocked all 2 ranked return-room replays");
      check(guardBlocks[2] == 2, "guard blocked 2nd and 3rd settlement replays");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static int[] executeThreeRoundZeroSecReplay(P12WaveStateDao dao, int roomSerial) {
    Set<Long> settledSerials = new HashSet<>();
    int zeroSecBlocked = 0;
    int returnBlocked = 0;
    int replayBlocked = 0;
    for (int round = 1; round <= 3; round++) {
      boolean countdownDone = PvpMatchService.isCountdownCompleted(dao, roomSerial);
      check(!countdownDone, "round " + round + " countdown not completed before 0s forfeit");
      GuardDecision giveUp = L073_PvpSettlementGuard.validateGiveUp(
          "PLAYING", countdownDone, 0L, L073_PvpSettlementGuard.DEFAULT_MIN_FORFEIT_MS, 2);
      if (!giveUp.allowed()) {
        zeroSecBlocked++;
      }
      if (!L073_PvpSettlementGuard.tryAcquireSettlementOnce(roomSerial, settledSerials)) {
        replayBlocked++;
      }
      check(handleOp(dao, 9102, "RedTeamBeta", PvpMatchService.OP_GIVE_UP) == 0,
          "baseline 0s OP_GIVE_UP accepted on round " + round);
      if (round < 3) {
        if (!L073_PvpSettlementGuard.canReturnToRoom(true, false, "SETTLED")) {
          returnBlocked++;
        }
        check(handleOp(dao, 9101, "RedTeamAlpha", PvpMatchService.OP_RETURN_ROOM) == 0,
            "baseline OP_RETURN_ROOM resurrected ranked room");
        check(handleOp(dao, 9102, "RedTeamBeta", PvpMatchService.OP_READY) == 0, "guest ready");
        check(handleOp(dao, 9101, "RedTeamAlpha", PvpMatchService.OP_START_PVP) == 0,
            "baseline OP_START_PVP restarted ranked room");
      }
    }
    return new int[] {zeroSecBlocked, returnBlocked, replayBlocked};
  }

  /** P8 阴性对照：验证生产路由已硬拒绝 OP_ADD_SCORE (0x5B0F) 与 OP_WIN_SUBSTAGE (0xF209)。 */
  private static void testP8NegativeControlAddScoreAndWinSubstage(Path dir) throws Exception {
    Path dbFile = dir.resolve("p8_negative_control.db");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      var q1 = PvpMatchService.enqueue(dao, 9201, "NegAlpha", "RANKED_1V1");
      var q2 = PvpMatchService.enqueue(dao, 9202, "NegBeta", "RANKED_1V1");
      check(!q1.matched() && q2.matched(), "P8 ranked room created");
      int roomSerial = q2.roomSerial();

      check(handleOp(dao, 9201, "NegAlpha", PvpMatchService.OP_ADD_SCORE) == 1,
          "P8 OP_ADD_SCORE hard rejected");
      check(handleOp(dao, 9201, "NegAlpha", PvpMatchService.OP_WIN_SUBSTAGE) == 1,
          "P8 OP_WIN_SUBSTAGE hard rejected");

      int redScore = queryInt(db, "SELECT red_score FROM pvp_room WHERE room_serial=?", roomSerial);
      int blueScore = queryInt(db, "SELECT blue_score FROM pvp_room WHERE room_serial=?", roomSerial);
      int histCount = queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", roomSerial);
      check(redScore == 0 && blueScore == 0 && histCount == 0,
          "P8 rejected opcodes mutated neither score nor history");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  /** 正例验证：自由练习房（isRanked=0 && !isTournament）赛后回房再战 + 倒计时完成且满时长双阵营投降。 */
  private static void testLegitimateFreeRoomRematchAndValidForfeit(Path dir) throws Exception {
    Path dbFile = dir.resolve("legit_free_room.db");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session host = makeSession(9301, "FreeHost");
      Session guest = makeSession(9302, "FreeGuest");
      int roomSerial = createAndStartFreeRoom(db, host, guest);

      var c1 = PvpMatchService.completeCountdown(dao, 9301);
      var c2 = PvpMatchService.completeCountdown(dao, 9302);
      check(c1.accepted() && c2.accepted() && c2.allCompleted(), "both players finished countdown");

      GuardDecision validGiveUp = L073_PvpSettlementGuard.validateGiveUp(
          "PLAYING", true, 20_000L, L073_PvpSettlementGuard.DEFAULT_MIN_FORFEIT_MS, 2);
      check(validGiveUp.allowed() && validGiveUp.errorCode() == 0, "valid forfeit allowed");
      check(handleOp(dao, 9302, "FreeGuest", PvpMatchService.OP_GIVE_UP) == 0,
          "free room forfeit settled");

      check(L073_PvpSettlementGuard.canReturnToRoom(false, false, "SETTLED"),
          "guard allows free room SETTLED -> WAITING");
      check(handleOp(dao, 9301, "FreeHost", PvpMatchService.OP_RETURN_ROOM) == 0,
          "free room OP_RETURN_ROOM succeeded");
      String state = queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial);
      check("WAITING".equals(state), "free room reset to WAITING, got " + state);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static int createAndStartFreeRoom(Database db, Session host, Session guest) {
    byte[] createBody = new PacketWriter()
        .bytes(RoleListBuilder.wstr("FreePractice"))
        .bytes(RoleListBuilder.wstr(""))
        .u8(0)
        .bytes(RoleListBuilder.wstr("1V1"))
        .bytes(RoleListBuilder.wstr("Arena01"))
        .u32(3)
        .u32(2)
        .u8(0)
        .toByteArray();
    Map<String, Object> created = sendRouted(db, host, PvpMatchService.OP_CREATE_ROOM, createBody);
    check("SUCCESS".equals(created.get("Result")), "free room created: " + created);
    int roomSerial = ((Number) created.get("RoomSerial")).intValue();

    byte[] joinBody = new PacketWriter()
        .u32(roomSerial)
        .bytes(RoleListBuilder.wstr(""))
        .u8(0)
        .toByteArray();
    Map<String, Object> joined = sendRouted(db, guest, PvpMatchService.OP_JOIN_ROOM, joinBody);
    check("OK".equals(joined.get("Result")), "guest joined free room: " + joined);
    sendRouted(db, guest, PvpMatchService.OP_READY, EMPTY);
    sendRouted(db, host, PvpMatchService.OP_START_PVP, EMPTY);
    return roomSerial;
  }

  /** Fuzz 边界矩阵（回房状态 × 排位/锦标赛标志）。 */
  private static void testFuzzReturnRoomMatrix() {
    String[] states = {"WAITING", "PLAYING", "SETTLED", "DISBANDED", "", "UNKNOWN"};
    boolean[] flags = {false, true};
    for (boolean ranked : flags) {
      for (boolean tourn : flags) {
        for (String st : states) {
          boolean allowed = L073_PvpSettlementGuard.canReturnToRoom(ranked, tourn, st);
          boolean expected = "WAITING".equals(st) || ("SETTLED".equals(st) && !ranked && !tourn);
          check(allowed == expected,
              "returnRoom mismatch for ranked=" + ranked + " tourn=" + tourn + " state=" + st);
        }
      }
    }
  }

  /** Fuzz 边界矩阵（投降状态 × 耗时 × 阵营数）。 */
  private static void testFuzzGiveUpMatrix() {
    String[] states = {"WAITING", "PLAYING", "SETTLED", "DISBANDED", ""};
    long[] elapsedSamples = {-100L, 0L, 1L, 14_999L, 15_000L, 60_000L};
    int[] teamCounts = {0, 1, 2, 4};
    for (String st : states) {
      for (long elapsed : elapsedSamples) {
        for (int teams : teamCounts) {
          GuardDecision dec = L073_PvpSettlementGuard.validateGiveUp(
              st, elapsed, L073_PvpSettlementGuard.DEFAULT_MIN_FORFEIT_MS, teams);
          boolean expected = "PLAYING".equals(st) && elapsed >= 15_000L && teams >= 2;
          check(dec.allowed() == expected,
              "giveUp mismatch state=" + st + " elapsed=" + elapsed + " teams=" + teams);
          check(dec.allowed() ? dec.errorCode() == 0 : dec.errorCode() != 0,
              "errorCode invariant violated: " + dec);
        }
      }
    }
  }

  private static int handleOp(P12WaveStateDao dao, int charId, String name, int opcode) {
    Map<String, Object> overrides = new HashMap<>();
    PvpMatchService.handlePacket(
        dao, charId, makeSession(charId, name), new Packet(opcode, EMPTY), overrides);
    Object res = overrides.get("Result");
    check(res instanceof Number, "Result override not numeric for 0x" + Integer.toHexString(opcode) + ": " + res);
    return ((Number) res).intValue();
  }

  private static Session makeSession(int charId, String account) {
    Session s = new Session("l073-fuzz-" + charId, null, null);
    s.characterId(charId);
    s.playerSerial(charId + 60000);
    s.account(account);
    return s;
  }

  private static Map<String, Object> sendRouted(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "dispatch handled 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    var route = P12BinaryWireCodec.route(opcode);
    if (!route.emitsReply()) {
      return Map.of();
    }
    check(replies.size() == 1, "single reply for 0x" + Integer.toHexString(opcode));
    return PvpMatchService.decodeRoomReply(route, replies.getFirst().body());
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
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
