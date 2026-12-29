/* 【模块职责】定向回归纸飞机、按键连打与盖楼的独立状态持久化、防重领、防作弊、重登与原子回滚。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库，通过 P12WaveRouter 派发 0x12BB/0x4B53/0x9734/0xA3D1 并核验库表。
 * 【线程模型与不变量】所有用例均在临时库运行，退出前关闭批引擎并清理临时文件；绝不访问正式存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后执行 java -ea org.jfzr.feature.P12MinigameEventRegression。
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
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12MinigameEventService.MinigameState;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

/** Focused regression suite for independent P12 minigame persistence and state machines. */
public final class P12MinigameEventRegression {
  private static final int CHAR_MAIN = 9001;
  private static final int CHAR_BROKE = 9002;
  private static final byte[] EMPTY = new byte[0];
  private static int assertions;

  private P12MinigameEventRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12MinigameEventRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("minigame-test-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(100_000L + characterId);
    session.account(account);
    session.playerSerial(50_000 + characterId);
    return session;
  }

  private static byte[] u32Body(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static Map<String, Object> dispatchReply(
      Database database, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(database, session, new Packet(opcode, body), sink::add);
    check(handled, "route handled op=0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single S2C reply op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(sink.get(0).opcode() == schema.s2cOpcode(), "matching S2C opcode");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, sink.get(0).body());
    check(decoded != null, "decoded reply non-null");
    return decoded;
  }

  private static int intField(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static long readGold(Database database, int characterId) throws Exception {
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character gold row exists for " + characterId);
        return rs.getLong(1);
      }
    }
  }

  private static int readEventToken(Database database, int characterId, String key)
      throws Exception {
    try (Connection conn = database.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT progress_value FROM p12_event_progress WHERE character_id = ? AND event_key = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void seedCharacters(Database database) throws Exception {
    database.applySchema();
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id, login) VALUES (109001, 'MiniMain'), (109002, 'MiniBroke')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, level, gold) VALUES "
              + "(9001, 109001, 0, 'PilotMain', 60, 50000), "
              + "(9002, 109002, 0, 'PilotBroke', 60, 0)");
    }
  }

  private static void verifyPaperAirplaneAndIsolation(
      Database database, P12WaveStateDao dao, Session main) throws Exception {
    long goldBefore = readGold(database, CHAR_MAIN);
    Map<String, Object> r1 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(320));
    check(intField(r1, "Result") == 0, "0x12BB normal flight accepted");
    check(intField(r1, "CurrentDistance") == 320, "0x12BB distance=320");
    check(intField(r1, "MaxDistance") == 320, "0x12BB maxDistance=320");
    check(Boolean.FALSE.equals(r1.get("IsJackpot")), "0x12BB 320 is not jackpot");
    check(readGold(database, CHAR_MAIN) == goldBefore - 1000L + 500L, "0x12BB normal gold delta");
    check(
        readEventToken(database, CHAR_MAIN, P12MinigameEventService.REWARD_PAPER_AIRPLANE) == 1,
        "0x12BB normal reward token=1");

    // Isolation: keypush and building rows must not exist, shared event_minigame_score must be 0.
    check(
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_KEYPUSH)
            == null,
        "paper airplane does not create KEYPUSH row");
    check(
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_BUILDING)
            == null,
        "paper airplane does not create BUILDING row");
    check(
        dao.loadEventProgress(CHAR_MAIN, "event_minigame_score") == 0,
        "legacy shared event_minigame_score unused");

    // Jackpot flight + subsequent shorter flight verifying monotonic MaxDistance.
    Map<String, Object> r2 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(900));
    check(intField(r2, "Result") == 0, "0x12BB jackpot flight accepted");
    check(intField(r2, "CurrentDistance") == 900, "0x12BB distance=900");
    check(intField(r2, "MaxDistance") == 900, "0x12BB maxDistance=900");
    check(Boolean.TRUE.equals(r2.get("IsJackpot")), "0x12BB 900 triggers jackpot");
    check(
        readEventToken(database, CHAR_MAIN, P12MinigameEventService.REWARD_PAPER_AIRPLANE_JACKPOT)
            == 5,
        "0x12BB jackpot reward tokens=5");

    Map<String, Object> r3 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(250));
    check(intField(r3, "Result") == 0, "0x12BB lower flight accepted");
    check(intField(r3, "CurrentDistance") == 250, "0x12BB currentDistance=250");
    check(intField(r3, "MaxDistance") == 900, "0x12BB maxDistance stays 900");
    check(Boolean.FALSE.equals(r3.get("IsJackpot")), "0x12BB 250 is not jackpot");

    // Ticket consumption skips gold deduction.
    dao.incrementEventProgress(CHAR_MAIN, P12MinigameEventService.TICKET_PAPER_AIRPLANE, 1);
    long goldBeforeTicket = readGold(database, CHAR_MAIN);
    Map<String, Object> r4 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(400));
    check(intField(r4, "Result") == 0, "0x12BB ticket flight accepted");
    check(
        readEventToken(database, CHAR_MAIN, P12MinigameEventService.TICKET_PAPER_AIRPLANE) == 0,
        "0x12BB ticket consumed");
    check(
        readGold(database, CHAR_MAIN) == goldBeforeTicket + 500L,
        "0x12BB ticket flight did not deduct gold");

    // Malformed / out-of-range power rejected.
    Map<String, Object> bad =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(1500));
    check(intField(bad, "Result") != 0, "0x12BB out-of-range power rejected");
  }

  private static void verifyKeypushTwoPhaseAndMonotonicBest(
      Database database, P12WaveStateDao dao, Session main) throws Exception {
    MinigameState paperBefore =
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_PAPER_AIRPLANE);

    // Claiming without starting or with empty body must be rejected safely.
    Map<String, Object> unstarted =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(2000));
    check(intField(unstarted, "Result") != 0, "0x9734 rejected without 0x4B53 start");
    Map<String, Object> emptyReward =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, EMPTY);
    check(intField(emptyReward, "Result") != 0, "0x9734 empty packet safely rejected");
    check(
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_KEYPUSH)
            == null,
        "rejected 0x9734 writes no KEYPUSH state");

    // Round 1: start -> duplicate start rejected -> cheat score rejected -> valid 5000 -> dup claim rejected.
    Map<String, Object> s1 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY);
    check(intField(s1, "Result") == 0 && intField(s1, "PlayCount") == 1, "0x4B53 round 1 started");

    Map<String, Object> dupStart =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY);
    check(intField(dupStart, "Result") != 0, "0x4B53 duplicate start rejected while active");

    Map<String, Object> cheatScore =
        dispatchReply(
            database,
            main,
            P12EventSessionService.OP_EVENT_KEYPUSH_REWARD,
            u32Body(P12MinigameEventService.KEYPUSH_MAX_SCORE + 1));
    check(intField(cheatScore, "Result") != 0, "0x9734 over-cap score rejected");

    Map<String, Object> c1 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(5000));
    check(intField(c1, "Result") == 0 && intField(c1, "HighestScore") == 5000, "0x9734 round 1=5000");

    long goldAfterC1 = readGold(database, CHAR_MAIN);
    Map<String, Object> dupClaim =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(5000));
    check(intField(dupClaim, "Result") != 0, "0x9734 duplicate claim rejected");
    check(readGold(database, CHAR_MAIN) == goldAfterC1, "duplicate 0x9734 grants no gold");

    // Alternating low / high / low scores keep HighestScore monotonically non-decreasing.
    int[] scores = {1200, 8500, 3000};
    int[] expectedBest = {5000, 8500, 8500};
    for (int i = 0; i < scores.length; i++) {
      Map<String, Object> start =
          dispatchReply(database, main, P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY);
      check(intField(start, "Result") == 0 && intField(start, "PlayCount") == i + 2, "0x4B53 start");
      Map<String, Object> claim =
          dispatchReply(
              database, main, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(scores[i]));
      check(
          intField(claim, "Result") == 0 && intField(claim, "HighestScore") == expectedBest[i],
          "0x9734 monotonic HighestScore=" + expectedBest[i]);
    }

    // Isolation check: paper airplane untouched and building still absent.
    MinigameState paperAfter =
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_PAPER_AIRPLANE);
    check(paperBefore.equals(paperAfter), "keypush rounds did not modify PAPER_AIRPLANE state");
    check(
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_BUILDING)
            == null,
        "keypush rounds did not create BUILDING state");
  }

  private static void verifyBuildingAndIsolation(
      Database database, P12WaveStateDao dao, Session main) throws Exception {
    MinigameState keypushBefore =
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_KEYPUSH);

    Map<String, Object> b1 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_BUILDING, EMPTY);
    check(
        intField(b1, "Result") == 0 && intField(b1, "BuildingFloorCount") == 1,
        "0xA3D1 default +1 floor");

    Map<String, Object> b2 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_BUILDING, u32Body(3));
    check(
        intField(b2, "Result") == 0 && intField(b2, "BuildingFloorCount") == 4,
        "0xA3D1 +3 floors -> 4");

    Map<String, Object> b3 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_BUILDING, u32Body(2));
    check(
        intField(b3, "Result") == 0 && intField(b3, "BuildingFloorCount") == 6,
        "0xA3D1 +2 floors -> 6");

    Map<String, Object> badStep =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_BUILDING, u32Body(99));
    check(intField(badStep, "Result") != 0, "0xA3D1 over-limit step rejected");

    MinigameState keypushAfter =
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_KEYPUSH);
    check(keypushBefore.equals(keypushAfter), "building did not modify KEYPUSH state");
    check(
        readEventToken(database, CHAR_MAIN, P12MinigameEventService.REWARD_BUILDING) >= 4,
        "0xA3D1 tiered rewards credited");
  }

  private static void verifyAtomicRollback(Database database, P12WaveStateDao dao) throws Exception {
    Session broke = makeSession(CHAR_BROKE, "MiniBroke");
    check(
        intField(
                dispatchReply(
                    database, broke, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(500)),
                "Result")
            != 0,
        "0x12BB rejected for 0-gold character");
    check(
        intField(
                dispatchReply(database, broke, P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY),
                "Result")
            != 0,
        "0x4B53 rejected for 0-gold character");
    check(
        intField(
                dispatchReply(database, broke, P12EventSessionService.OP_EVENT_BUILDING, EMPTY),
                "Result")
            != 0,
        "0xA3D1 rejected for 0-gold character");
    check(
        P12MinigameEventService.loadState(dao, CHAR_BROKE, P12MinigameEventService.GAME_PAPER_AIRPLANE)
            == null,
        "rejected 0x12BB leaves no state");
    check(readGold(database, CHAR_BROKE) == 0L, "0-gold character remains 0");

    // Simulate mid-transaction SQL failure on reward grant and verify full atomic rollback.
    Session main = makeSession(CHAR_MAIN, "MiniMain");
    MinigameState beforeState =
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_PAPER_AIRPLANE);
    long beforeGold = readGold(database, CHAR_MAIN);
    P12WaveRouter.flushBatchEngine(database);
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TRIGGER fail_minigame_reward BEFORE UPDATE ON p12_event_progress "
              + "WHEN NEW.event_key = 'minigame_paper_airplane_reward' "
              + "BEGIN SELECT RAISE(ABORT, 'simulated_reward_failure'); END;");
    }
    boolean threw = false;
    try {
      P12MinigameEventService.handlePaperAirplane(
          new P12WaveStateDao(database),
          CHAR_MAIN,
          new Packet(P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(600)),
          new java.util.LinkedHashMap<>());
    } catch (IllegalStateException expected) {
      threw = true;
    } finally {
      try (Connection conn = database.open();
          Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS fail_minigame_reward");
      }
    }
    check(threw, "mid-transaction SQL failure propagates instead of swallowing");
    MinigameState afterState =
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_PAPER_AIRPLANE);
    check(beforeState.equals(afterState), "p12_minigame_state rolled back cleanly on SQL failure");
    check(readGold(database, CHAR_MAIN) == beforeGold, "gold deduction rolled back on SQL failure");
  }

  private static void verifyReloginPersistence(Path dbPath, long expectedGold) throws Exception {
    try (Database reopened = new Database(dbPath.toString())) {
      try {
        Session relogged = makeSession(CHAR_MAIN, "MiniMain");
        P12WaveStateDao dao = new P12WaveStateDao(reopened, P12WaveRouter.batchEngineFor(reopened));
        MinigameState paper =
            P12MinigameEventService.loadState(
                dao, CHAR_MAIN, P12MinigameEventService.GAME_PAPER_AIRPLANE);
        MinigameState keypush =
            P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_KEYPUSH);
        MinigameState building =
            P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_BUILDING);

        check(
            paper != null
                && paper.playCount() == 4
                && paper.currentValue() == 400
                && paper.bestScore() == 900
                && paper.jackpotCount() == 1,
            "PAPER_AIRPLANE persisted across relogin");
        check(
            keypush != null
                && keypush.playCount() == 4
                && keypush.currentValue() == 3000
                && keypush.bestScore() == 8500
                && !keypush.activeSession(),
            "KEYPUSH persisted across relogin");
        check(
            building != null
                && building.playCount() == 3
                && building.currentValue() == 6
                && building.bestScore() == 6,
            "BUILDING persisted across relogin");
        check(readGold(reopened, CHAR_MAIN) == expectedGold, "gold persisted across relogin");

        Map<String, Object> nextFloor =
            dispatchReply(reopened, relogged, P12EventSessionService.OP_EVENT_BUILDING, EMPTY);
        check(
            intField(nextFloor, "Result") == 0 && intField(nextFloor, "BuildingFloorCount") == 7,
            "building continues seamlessly after relogin");
      } finally {
        P12WaveRouter.shutdownBatchEngine(reopened);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-minigame-");
    Path dbPath = tempDir.resolve("minigame.db");
    long goldBeforeLogout;
    try {
      try (Database database = new Database(dbPath.toString())) {
        try {
          seedCharacters(database);
          Session main = makeSession(CHAR_MAIN, "MiniMain");
          // Prime shared batch engine via router, then verify all 3 minigames.
          P12WaveStateDao dao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
          verifyPaperAirplaneAndIsolation(database, dao, main);
          verifyKeypushTwoPhaseAndMonotonicBest(database, dao, main);
          verifyBuildingAndIsolation(database, dao, main);
          verifyAtomicRollback(database, dao);

          SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(database);
          check(engine != null && engine.errors() == 0L, "shared batch engine has 0 WAL errors");
          P12WaveRouter.flushBatchEngine(database);
          goldBeforeLogout = readGold(database, CHAR_MAIN);
        } finally {
          P12WaveRouter.shutdownBatchEngine(database);
        }
      }
      verifyReloginPersistence(dbPath, goldBeforeLogout);
      System.out.println("{\"p12MinigameAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
