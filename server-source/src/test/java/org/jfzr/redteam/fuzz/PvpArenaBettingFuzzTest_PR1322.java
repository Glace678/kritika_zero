// 【模块职责】L073 排位结算实弹回归靶场：验证 0 秒/不足 15 秒认输阻断、2v2 全员结算、16 线程并发幂等与阴性对照。
// 【上游入口与下游输出】经 P12WaveRouter 与 PvpMatchService 生产入口写入隔离临时 SQLite，并对照 L073_PvpSettlementGuard 校验。
// 【线程模型与不变量】每组实弹场景使用独立临时库并在 finally 中关闭批引擎与清理文件，不污染存量库或源码。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 PvpPacketHandler.settleForfeit 或 L073 守卫接线后必须运行本回归。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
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
      testP1Team2v2ForfeitGuardAndFullSettlement(dir);
      testConcurrent16ThreadValidGiveUp(dir);
      testP8NegativeControlAddScoreAndWinSubstage(dir);
      testLegitimateFreeRoomRematchAndValidForfeit(dir);
      testFuzzReturnRoomMatrix();
      testFuzzGiveUpMatrix();
      System.out.println(
          "PASS: PvpArenaBettingFuzzTest (ranked 0s/15s guard, 2v2 team settlement, 16-thread race, P8 negative control, legitimate flows, fuzz matrix)");
    } finally {
      Files.deleteIfExists(dir);
    }
  }

  /** 排位 1v1 认输回归：倒计时未完成拒绝 -> 开战不足 15s 拒绝 -> 满 15s 结算一次且重放与回房均拒绝。 */
  private static void testP1RankedZeroSecReturnRoomReplayAndGuard(Path dir) throws Exception {
    Path dbFile = dir.resolve("p1_ranked_replay.db");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      var q1 = PvpMatchService.enqueue(dao, 9101, "RedTeamAlpha", "RANKED_1V1");
      var q2 = PvpMatchService.enqueue(dao, 9102, "RedTeamBeta", "RANKED_1V1");
      check(!q1.matched() && q2.matched(), "ranked 1v1 queue matched");
      int roomSerial = q2.roomSerial();

      // 1. countdown_completed=0 时发送 OP_GIVE_UP -> Result=1，保持 PLAYING，历史 0，评分 1500
      check(!PvpMatchService.isCountdownCompleted(dao, roomSerial), "countdown initially incomplete");
      check(handleOp(dao, 9102, "RedTeamBeta", PvpMatchService.OP_GIVE_UP) == 1,
          "0s give-up before countdown must return Result=1");
      assertRoomStateAndHistory(db, roomSerial, "PLAYING", 0);
      check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=9101") == 1500,
          "winner rating stays 1500 after blocked 0s give-up");
      check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=9102") == 1500,
          "loser rating stays 1500 after blocked 0s give-up");

      // 2. 全员完成倒计时但 combat_started_at < 15_000ms -> Result=1，保持 PLAYING，历史 0
      var c1 = PvpMatchService.completeCountdown(dao, 9101);
      var c2 = PvpMatchService.completeCountdown(dao, 9102);
      check(c1.accepted() && c2.accepted() && c2.allCompleted(), "both completed countdown");
      check(handleOp(dao, 9102, "RedTeamBeta", PvpMatchService.OP_GIVE_UP) == 1,
          "give-up before 15s combat duration must return Result=1");
      assertRoomStateAndHistory(db, roomSerial, "PLAYING", 0);

      // 3. 满 15_000ms 后首次 OP_GIVE_UP 成功，重放 OP_GIVE_UP 与 OP_RETURN_ROOM 均返回 Result=1
      backdateCombatStartedAt(db, roomSerial, System.currentTimeMillis() - 16_000L);
      check(handleOp(dao, 9102, "RedTeamBeta", PvpMatchService.OP_GIVE_UP) == 0,
          "valid give-up >= 15s must return Result=0");
      assertRoomStateAndHistory(db, roomSerial, "SETTLED", 1);
      check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=9101") > 1500,
          "winner rating increased after valid forfeit");
      check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=9102") < 1500,
          "loser rating decreased after valid forfeit");
      check(handleOp(dao, 9102, "RedTeamBeta", PvpMatchService.OP_GIVE_UP) == 1,
          "replay give-up after SETTLED must return Result=1");
      assertRoomStateAndHistory(db, roomSerial, "SETTLED", 1);
      check(handleOp(dao, 9101, "RedTeamAlpha", PvpMatchService.OP_RETURN_ROOM) == 1,
          "ranked SETTLED OP_RETURN_ROOM must return Result=1");
    } finally {
      cleanup(db, dbFile);
    }
  }

  /** 多人队制 2v2 认输回归：队友存活时单人认输被拒；仅余最后 1 人认输时全员落库评分与胜负。 */
  private static void testP1Team2v2ForfeitGuardAndFullSettlement(Path dir) throws Exception {
    Path dbFile = dir.resolve("p1_2v2_forfeit.db");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int roomSerial = createStarted2v2RankedRoom(db, dao);

      // 1. A1 在队友 A2 存活时发送 OP_GIVE_UP -> Result=1，房间保持 PLAYING，无胜负变更
      check(handleOp(dao, 9401, "TeamA1", PvpMatchService.OP_GIVE_UP) == 1,
          "2v2 single-member give-up with active teammate must return Result=1");
      assertRoomStateAndHistory(db, roomSerial, "PLAYING", 0);
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_player_rating WHERE character_id IN (9402,9403,9404) AND (wins>0 OR losses>0)") == 0,
          "no teammate wins/losses mutated after rejected single-member forfeit");

      // 2. A1 离房后仅余 A2 对 B1/B2，A2 发送 OP_GIVE_UP -> Result=0，B1 与 B2 均计胜且加分，A2 计负
      PvpMatchService.leaveRoom(dao, 9401);
      check(handleOp(dao, 9402, "TeamA2", PvpMatchService.OP_GIVE_UP) == 0,
          "last remaining team member give-up must return Result=0");
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "2v2 room transitioned to SETTLED");
      check(queryInt(db, "SELECT wins FROM pvp_player_rating WHERE character_id=9403") == 1,
          "B1 recorded 1 win");
      check(queryInt(db, "SELECT wins FROM pvp_player_rating WHERE character_id=9404") == 1,
          "B2 recorded 1 win");
      check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=9403") > 1500,
          "B1 rating increased");
      check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=9404") > 1500,
          "B2 rating increased");
      check(queryInt(db, "SELECT losses FROM pvp_player_rating WHERE character_id=9402") == 1,
          "A2 recorded 1 loss");
      check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=9402") < 1500,
          "A2 rating decreased");
    } finally {
      cleanup(db, dbFile);
    }
  }

  private static int createStarted2v2RankedRoom(Database db, P12WaveStateDao dao) throws Exception {
    int roomSerial = PvpMatchService.createRoom(
        dao, 9401, "TeamA1", "Ranked2v2", "PARTY", "Arena01", 4, 3, true);
    check(roomSerial > 0, "2v2 room created");
    check(PvpMatchService.joinRoom(dao, roomSerial, 9402, "TeamA2", 1), "A2 joined red team");
    check(PvpMatchService.joinRoom(dao, roomSerial, 9403, "TeamB1", 2), "B1 joined blue team");
    check(PvpMatchService.joinRoom(dao, roomSerial, 9404, "TeamB2", 2), "B2 joined blue team");
    check(handleOp(dao, 9402, "TeamA2", PvpMatchService.OP_READY) == 0, "A2 ready");
    check(handleOp(dao, 9403, "TeamB1", PvpMatchService.OP_READY) == 0, "B1 ready");
    check(handleOp(dao, 9404, "TeamB2", PvpMatchService.OP_READY) == 0, "B2 ready");
    check(handleOp(dao, 9401, "TeamA1", PvpMatchService.OP_START_PVP) == 0, "2v2 started");
    check(PvpMatchService.completeCountdown(dao, 9401).accepted(), "A1 countdown");
    check(PvpMatchService.completeCountdown(dao, 9402).accepted(), "A2 countdown");
    check(PvpMatchService.completeCountdown(dao, 9403).accepted(), "B1 countdown");
    check(PvpMatchService.completeCountdown(dao, 9404).allCompleted(), "B2 completed countdown");
    backdateCombatStartedAt(db, roomSerial, System.currentTimeMillis() - 20_000L);
    return roomSerial;
  }

  /** 并发 16 线程同时发送合法 OP_GIVE_UP：恰好 1 路返回 Result=0，其余 15 路返回 Result=1，历史表无重复。 */
  private static void testConcurrent16ThreadValidGiveUp(Path dir) throws Exception {
    Path dbFile = dir.resolve("concurrent_giveup.db");
    Database db = new Database(dbFile.toString());
    ExecutorService pool = Executors.newFixedThreadPool(16);
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      var q1 = PvpMatchService.enqueue(dao, 9501, "RaceAlpha", "RANKED_1V1");
      var q2 = PvpMatchService.enqueue(dao, 9502, "RaceBeta", "RANKED_1V1");
      check(!q1.matched() && q2.matched(), "race room matched");
      int roomSerial = q2.roomSerial();
      check(PvpMatchService.completeCountdown(dao, 9501).accepted(), "race A countdown");
      check(PvpMatchService.completeCountdown(dao, 9502).allCompleted(), "race B countdown");
      backdateCombatStartedAt(db, roomSerial, System.currentTimeMillis() - 20_000L);

      CountDownLatch ready = new CountDownLatch(16);
      CountDownLatch go = new CountDownLatch(1);
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger rejCount = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < 16; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            go.await();
          } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return;
          }
          int res = handleOp(dao, 9502, "RaceBeta", PvpMatchService.OP_GIVE_UP);
          if (res == 0) {
            okCount.incrementAndGet();
          } else if (res == 1) {
            rejCount.incrementAndGet();
          }
        }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
      check(okCount.get() == 1, "exactly 1 concurrent give-up succeeds, got " + okCount.get());
      check(rejCount.get() == 15, "remaining 15 concurrent give-ups rejected, got " + rejCount.get());
      assertRoomStateAndHistory(db, roomSerial, "SETTLED", 1);
    } finally {
      pool.shutdownNow();
      cleanup(db, dbFile);
    }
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
      cleanup(db, dbFile);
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
      backdateCombatStartedAt(db, roomSerial, System.currentTimeMillis() - 20_000L);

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
      cleanup(db, dbFile);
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

  private static void assertRoomStateAndHistory(
      Database db, int roomSerial, String expectedState, int expectedHistCount) throws Exception {
    String actualState = queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial);
    int histCount = queryInt(
        db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", roomSerial);
    check(expectedState.equals(actualState),
        "room state expected=" + expectedState + " got=" + actualState);
    check(histCount == expectedHistCount,
        "history count expected=" + expectedHistCount + " got=" + histCount);
  }

  private static void backdateCombatStartedAt(Database db, int roomSerial, long startedAtMs)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE pvp_room_round_state SET combat_started_at=? WHERE room_serial=?")) {
      ps.setLong(1, startedAtMs);
      ps.setInt(2, roomSerial);
      check(ps.executeUpdate() == 1, "backdated combat_started_at for room " + roomSerial);
    }
  }

  private static void cleanup(Database db, Path dbFile) throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    db.close();
    Files.deleteIfExists(dbFile);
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
