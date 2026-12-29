/* 【模块职责】回归纸飞机、按键连打与盖楼小游戏的独立状态表、单调最高分、会话门禁、重登持久化与回滚。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库，通过 P12WaveRouter 派发 0x12BB/0x4B53/0x9734/0xA3D1 并解码 S2C 回执。
 * 【线程模型与不变量】所有用例独占临时库，验证 WAL 零报错、跨玩法零串扰、防作弊上限及失败事务回滚不破坏建表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整小游戏逻辑或协议字段后运行本回归与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12MinigameEventRegression {
  private static final byte[] EMPTY = new byte[0];
  private final AtomicInteger assertions = new AtomicInteger();

  private P12MinigameEventRegression() {}

  private void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("P12MinigameEventRegression failed: " + label);
    }
    assertions.incrementAndGet();
  }

  private static Session makeSession(int characterId, String accountName) {
    Session session = new Session("minigame-test-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(90000L + characterId);
    session.account(accountName);
    session.playerSerial(50000 + characterId);
    return session;
  }

  private Map<String, Object> send(Database db, Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), emitted::add);
    check(handled, "route handled 0x" + Integer.toHexString(opcode));
    check(emitted.size() == 1, "single S2C reply for 0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(emitted.getFirst().opcode() == schema.s2cOpcode(), "matching S2C opcode");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, emitted.getFirst().body());
    check(decoded != null, "reply decoded for 0x" + Integer.toHexString(opcode));
    return decoded;
  }

  private Map<String, Object> expectResult(
      Database db, Session session, int opcode, byte[] body, boolean success) {
    Map<String, Object> reply = send(db, session, opcode, body);
    int result = ((Number) reply.get("Result")).intValue();
    check((result == 0) == success, "unexpected Result=" + result + " for 0x" + Integer.toHexString(opcode));
    return reply;
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static byte[] u32Body(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      check(rs.next(), "query returned row: " + sql);
      return rs.getInt(1);
    }
  }

  private int entitlementQuantity(Database db, int characterId, String key) throws Exception {
    String sql =
        "SELECT progress_value FROM p12_event_progress WHERE character_id = ? AND event_key = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private void seedTicket(Database db, int characterId, String ticketKey, int qty) {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          String sql =
              "INSERT INTO p12_event_progress "
                  + "(character_id, event_key, progress_value, updated_at) "
                  + "VALUES (?, ?, ?, ?) "
                  + "ON CONFLICT(character_id, event_key) DO UPDATE SET "
                  + "progress_value = excluded.progress_value, updated_at = excluded.updated_at";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, characterId);
            ps.setString(2, ticketKey);
            ps.setInt(3, qty);
            ps.setLong(4, System.currentTimeMillis());
            ps.executeUpdate();
          }
          return null;
        });
  }

  private void verifyRejectFirstPreservesSchemaAndRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("minigame-reject-first.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        Session actor = makeSession(201, "RejectFirst");
        // First ever call on a brand-new DB is a rejected 0x9734 (no active session)
        expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(1500), false);
        // Schema must still exist because ensureSchema committed outside business runAtomic
        int tableCount =
            queryInt(
                db,
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_minigame_state'");
        check(tableCount == 1, "p12_minigame_state survives first-request business rejection");
        check(
            queryInt(db, "SELECT count(*) FROM p12_minigame_state") == 0,
            "rejected first 0x9734 wrote no state row");

        // Verify ticket consumption + mid-tx rollback atomicity: building floor cap rejection
        seedTicket(db, 201, P12MinigameEventService.TICKET_BUILDING, 5);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        dao.runAtomic(
            true,
            conn -> {
              try (PreparedStatement ps =
                  conn.prepareStatement(
                      "INSERT INTO p12_minigame_state "
                          + "(character_id, game_type, play_count, current_value, best_score,"
                          + " active_session, jackpot_count, last_play_date, updated_at) "
                          + "VALUES (201, 'BUILDING', 1, 998, 998, 0, 0, '2026-12-28', 1)")) {
                ps.executeUpdate();
              }
              return null;
            });
        // Requesting +5 steps would exceed MAX_BUILDING_FLOOR (1000); ticket debit must roll back!
        expectResult(db, actor, P12EventSessionService.OP_EVENT_BUILDING, u32Body(5), false);
        check(
            entitlementQuantity(db, 201, P12MinigameEventService.TICKET_BUILDING) == 5,
            "rolled-back building request restored ticket balance");
        check(
            P12MinigameEventService.loadState(dao, 201, P12MinigameEventService.GAME_BUILDING)
                    .currentValue()
                == 998,
            "rolled-back building request preserved floor count");
        P12WaveRouter.flushBatchEngine(db);
        check(P12WaveRouter.batchEngineFor(db).errors() == 0, "reject-first DB has 0 WAL errors");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private void verifyFullLifecycleAndRelogin(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("minigame-lifecycle.db");
    Session actor = makeSession(301, "MiniPlayer");
    int expectedAirplaneBest;
    int expectedAirplanePlays;
    int expectedAirplaneJackpots;

    try (Database db = new Database(dbPath.toString())) {
      try {
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

        // 1. Paper Airplane: play multiple times, verify monotonic MaxDistance, jackpot rule, isolation
        int runningMax = 0;
        int jackpotsSeen = 0;
        boolean sawDrop = false;
        int prevDist = -1;
        for (int i = 1; i <= 25; i++) {
          Map<String, Object> reply =
              expectResult(
                  db, actor, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(i), true);
          int dist = intVal(reply, "CurrentDistance");
          int maxDist = intVal(reply, "MaxDistance");
          boolean jackpot = Boolean.TRUE.equals(reply.get("IsJackpot"));
          check(
              dist >= P12MinigameEventService.PAPER_AIRPLANE_MIN_DISTANCE
                  && dist <= P12MinigameEventService.PAPER_AIRPLANE_MAX_DISTANCE,
              "airplane distance in range: " + dist);
          runningMax = Math.max(runningMax, dist);
          check(maxDist == runningMax, "airplane MaxDistance monotonic max");
          check(
              jackpot == (dist >= P12MinigameEventService.PAPER_AIRPLANE_JACKPOT_THRESHOLD),
              "airplane IsJackpot matches threshold");
          if (jackpot) {
            jackpotsSeen++;
          }
          if (prevDist > 0 && dist < prevDist) {
            sawDrop = true;
          }
          prevDist = dist;
        }
        check(sawDrop, "airplane distances vary across flights");
        expectedAirplaneBest = runningMax;
        expectedAirplanePlays = 25;
        expectedAirplaneJackpots = jackpotsSeen;

        // Verify cross-game isolation: KEYPUSH and BUILDING rows do not exist yet
        check(
            P12MinigameEventService.loadState(dao, 301, P12MinigameEventService.GAME_KEYPUSH)
                == null,
            "paper airplane did not pollute KEYPUSH");
        check(
            P12MinigameEventService.loadState(dao, 301, P12MinigameEventService.GAME_BUILDING)
                == null,
            "paper airplane did not pollute BUILDING");
        check(
            dao.loadEventProgress(301, "event_minigame_score") == 0,
            "legacy shared event_minigame_score is unused");

        // Ticket depletion check on Paper Airplane
        seedTicket(db, 301, P12MinigameEventService.TICKET_PAPER_AIRPLANE, 1);
        expectResult(db, actor, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, EMPTY, true);
        expectedAirplanePlays++;
        P12MinigameEventService.MinigameState afterTicket =
            P12MinigameEventService.loadState(dao, 301, P12MinigameEventService.GAME_PAPER_AIRPLANE);
        expectedAirplaneBest = afterTicket.bestScore();
        expectedAirplaneJackpots = afterTicket.jackpotCount();
        expectResult(db, actor, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, EMPTY, false);
        check(
            entitlementQuantity(db, 301, P12MinigameEventService.TICKET_PAPER_AIRPLANE) == 0,
            "airplane ticket depleted to 0");

        // 2. Keypush: direct 0x9734 without 0x4B53 rejected; empty/malformed/oversized rejected
        expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(2000), false);
        expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, EMPTY, false);

        // Start 1 -> invalid high score rejected (anti-cheat) -> valid score 5000 accepted -> duplicate rejected
        Map<String, Object> s1 =
            expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY, true);
        check(intVal(s1, "PlayCount") == 1, "keypush start 1 PlayCount=1");
        expectResult(
            db,
            actor,
            P12EventSessionService.OP_EVENT_KEYPUSH_REWARD,
            u32Body(P12MinigameEventService.MAX_KEYPUSH_SCORE + 1),
            false);
        expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(0), false);
        expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(-5), false);
        Map<String, Object> r1 =
            expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(5000), true);
        check(intVal(r1, "HighestScore") == 5000, "keypush reward 1 HighestScore=5000");
        // Duplicate claim must fail
        expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(9000), false);

        // Start 2 -> lower score 1200 -> HighestScore stays 5000
        Map<String, Object> s2 =
            expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY, true);
        check(intVal(s2, "PlayCount") == 2, "keypush start 2 PlayCount=2");
        Map<String, Object> r2 =
            expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(1200), true);
        check(intVal(r2, "HighestScore") == 5000, "lower score preserves HighestScore=5000");

        // Start 3 -> higher score 8500 -> HighestScore becomes 8500
        Map<String, Object> s3 =
            expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY, true);
        check(intVal(s3, "PlayCount") == 3, "keypush start 3 PlayCount=3");
        Map<String, Object> r3 =
            expectResult(db, actor, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(8500), true);
        check(intVal(r3, "HighestScore") == 8500, "higher score updates HighestScore=8500");

        check(
            entitlementQuantity(db, 301, P12MinigameEventService.REWARD_KEYPUSH_TIER_2) == 1
                && entitlementQuantity(db, 301, P12MinigameEventService.REWARD_KEYPUSH_TIER_1) == 1
                && entitlementQuantity(db, 301, P12MinigameEventService.REWARD_KEYPUSH_TIER_3) == 1,
            "keypush tiered rewards granted accurately without duplicate");

        // 3. Building: independent floor tracking + milestone rewards + ticket check
        seedTicket(db, 301, P12MinigameEventService.TICKET_BUILDING, 6);
        Map<String, Object> b1 =
            expectResult(db, actor, P12EventSessionService.OP_EVENT_BUILDING, u32Body(3), true);
        check(intVal(b1, "BuildingFloorCount") == 3, "building step 1 floor=3");
        Map<String, Object> b2 =
            expectResult(db, actor, P12EventSessionService.OP_EVENT_BUILDING, u32Body(3), true);
        check(intVal(b2, "BuildingFloorCount") == 6, "building step 2 floor=6");
        expectResult(db, actor, P12EventSessionService.OP_EVENT_BUILDING, u32Body(1), false);
        check(
            entitlementQuantity(db, 301, P12MinigameEventService.REWARD_BUILDING_FLOOR) == 6
                && entitlementQuantity(db, 301, P12MinigameEventService.REWARD_BUILDING_MILESTONE)
                    == 1,
            "building floor and milestone rewards granted");

        // Cross-check Paper Airplane & Keypush were untouched by Building
        P12MinigameEventService.MinigameState planeState =
            P12MinigameEventService.loadState(dao, 301, P12MinigameEventService.GAME_PAPER_AIRPLANE);
        P12MinigameEventService.MinigameState keypushState =
            P12MinigameEventService.loadState(dao, 301, P12MinigameEventService.GAME_KEYPUSH);
        check(planeState.playCount() == expectedAirplanePlays, "airplane playCount isolated");
        check(planeState.bestScore() == expectedAirplaneBest, "airplane bestScore isolated");
        check(keypushState.playCount() == 3 && keypushState.bestScore() == 8500, "keypush isolated");

        P12WaveRouter.flushBatchEngine(db);
        check(P12WaveRouter.batchEngineFor(db).errors() == 0, "lifecycle DB has 0 WAL errors");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }

    // 4. Relogin check: reopen fresh Database on same file and verify full persistence
    try (Database reopened = new Database(dbPath.toString())) {
      try {
        P12WaveStateDao dao = new P12WaveStateDao(reopened, P12WaveRouter.batchEngineFor(reopened));
        P12MinigameEventService.MinigameState plane =
            P12MinigameEventService.loadState(dao, 301, P12MinigameEventService.GAME_PAPER_AIRPLANE);
        P12MinigameEventService.MinigameState keypush =
            P12MinigameEventService.loadState(dao, 301, P12MinigameEventService.GAME_KEYPUSH);
        P12MinigameEventService.MinigameState building =
            P12MinigameEventService.loadState(dao, 301, P12MinigameEventService.GAME_BUILDING);
        check(
            plane != null
                && plane.playCount() == expectedAirplanePlays
                && plane.bestScore() == expectedAirplaneBest
                && plane.jackpotCount() == expectedAirplaneJackpots,
            "paper airplane persisted across relogin");
        check(
            keypush != null
                && keypush.playCount() == 3
                && keypush.bestScore() == 8500
                && keypush.activeSession() == 0,
            "keypush persisted across relogin");
        check(
            building != null
                && building.playCount() == 2
                && building.currentValue() == 6
                && building.bestScore() == 6,
            "building persisted across relogin");
        check(
            "ok".equals(queryString(reopened, "PRAGMA quick_check")),
            "reopened DB quick_check ok");
      } finally {
        P12WaveRouter.shutdownBatchEngine(reopened);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      check(rs.next(), "queryString returned row: " + sql);
      return rs.getString(1);
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-minigame-");
    try {
      P12MinigameEventRegression runner = new P12MinigameEventRegression();
      runner.verifyRejectFirstPreservesSchemaAndRollback(tempDir);
      runner.verifyFullLifecycleAndRelogin(tempDir);
      System.out.println(
          "{\"p12MinigameAssertions\":" + runner.assertions.get() + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
