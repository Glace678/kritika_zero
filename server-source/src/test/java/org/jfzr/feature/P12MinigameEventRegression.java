/* 【模块职责】定向回归纸飞机、按键连打与盖楼的状态持久化、每日限次、并发占坑、日切/回拨与原子回滚。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库，通过 P12WaveRouter 及服务入口派发 0x12BB/0x4B53/0x9734/0xA3D1 并核验库表。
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
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12MinigameEventService.MinigameState;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

/** Focused regression suite for P12 minigame limits, authoritative settlement, and wallet safety. */
public final class P12MinigameEventRegression {
  private static final int CHAR_MAIN = 9001;
  private static final int CHAR_BROKE = 9002;
  private static final int CHAR_LIMIT = 9003;
  private static final int CHAR_RACE = 9004;
  private static final int CHAR_CLOCK = 9005;
  private static final int CHAR_OVERFLOW = 9006;
  private static final int CHAR_CHALLENGE = 9007;
  private static final int CHAR_TICKET_BUILD = 9008;
  private static final byte[] EMPTY = new byte[0];
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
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

  private static long longField(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private static byte[] keypushPayloadForHits(
      long seed, int seqLength, int validHits, long intervalMs) {
    int[] expected = P12KeypushChallenge.expectedSequenceForSeed(seed, seqLength);
    List<P12KeypushChallenge.Sample> samples = new ArrayList<>(validHits);
    for (int i = 0; i < validHits; i++) {
      samples.add(new P12KeypushChallenge.Sample(100L + i * intervalMs, expected[i % expected.length]));
    }
    return P12KeypushChallenge.encodeSubmission(seed, samples);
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
        PreparedStatement ps = conn.prepareStatement(
            "SELECT progress_value FROM p12_event_progress WHERE character_id = ? AND event_key = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readDailyPlayCount(
      Database database, int characterId, String eventKey, String businessDay) throws Exception {
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT play_count FROM p12_event_daily_participation "
                + "WHERE character_id = ? AND event_key = ? AND business_day = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      ps.setString(3, businessDay);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long readTableRowCount(Database database, String tableName) throws Exception {
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM " + tableName);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void seedCharacters(Database database) throws Exception {
    database.applySchema();
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id, login) VALUES "
              + "(109001, 'MiniMain'), (109002, 'MiniBroke'), (109003, 'MiniLimit'), "
              + "(109004, 'MiniRace'), (109005, 'MiniClock'), (109006, 'MiniOverflow'), "
              + "(109007, 'MiniChallenge'), (109008, 'MiniTicketBuild')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, level, gold) VALUES "
              + "(9001, 109001, 0, 'PilotMain', 60, 50000), "
              + "(9002, 109002, 0, 'PilotBroke', 60, 0), "
              + "(9003, 109003, 0, 'PilotLimit', 60, 100000), "
              + "(9004, 109004, 0, 'PilotRace', 60, 100000), "
              + "(9005, 109005, 0, 'PilotClock', 60, 100000), "
              + "(9006, 109006, 0, 'PilotOverflow', 60, " + Integer.MAX_VALUE + "), "
              + "(9007, 109007, 0, 'PilotChallenge', 60, 100000), "
              + "(9008, 109008, 0, 'PilotTicketBuild', 60, 100000)");
    }
  }

  private static void enableAllMinigameEvents(P12WaveStateDao dao) {
    P12EventConfigStore.configureWindow(
        dao, P12MinigameEventService.EVENT_KEY_PAPER_AIRPLANE, true, 0L, 0L);
    P12EventConfigStore.configureWindow(
        dao, P12MinigameEventService.EVENT_KEY_KEYPUSH, true, 0L, 0L);
    P12EventConfigStore.configureWindow(
        dao, P12MinigameEventService.EVENT_KEY_BUILDING, true, 0L, 0L);
  }

  private static void verifyEventConfigGate(
      Database database, P12WaveStateDao dao, Session main) throws Exception {
    long goldBefore = readGold(database, CHAR_MAIN);
    check(
        intField(
                dispatchReply(database, main, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(320)),
                "Result")
            != 0,
        "0x12BB rejected when event config not enabled");
    check(
        intField(
                dispatchReply(database, main, P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY),
                "Result")
            != 0,
        "0x4B53 rejected when event config not enabled");
    check(
        intField(
                dispatchReply(database, main, P12EventSessionService.OP_EVENT_BUILDING, EMPTY),
                "Result")
            != 0,
        "0xA3D1 rejected when event config not enabled");
    check(readGold(database, CHAR_MAIN) == goldBefore, "inactive event does not deduct gold");

    // Configure explicitly disabled window and verify fail-closed.
    P12EventConfigStore.configureWindow(
        dao, P12MinigameEventService.EVENT_KEY_PAPER_AIRPLANE, false, 0L, 0L);
    check(
        intField(
                dispatchReply(database, main, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(320)),
                "Result")
            != 0,
        "0x12BB rejected when event explicitly disabled");
    enableAllMinigameEvents(dao);
  }

  private static void verifyPaperAirplaneAndIsolation(
      Database database, P12WaveStateDao dao, Session main) throws Exception {
    int expectedMax = 0;
    int expectedJackpots = 0;
    int expectedNormalTokens = 0;
    int expectedJackpotTokens = 0;
    for (int i = 0; i < 3; i++) {
      long goldBefore = readGold(database, CHAR_MAIN);
      Map<String, Object> reply =
          dispatchReply(database, main, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(1000));
      check(intField(reply, "Result") == 0, "0x12BB flight #" + (i + 1) + " accepted");
      int dist = intField(reply, "CurrentDistance");
      int maxDist = intField(reply, "MaxDistance");
      boolean jackpot = Boolean.TRUE.equals(reply.get("IsJackpot"));
      check(
          dist >= P12MinigameEventService.PAPER_AIRPLANE_MIN_DISTANCE
              && dist <= P12MinigameEventService.PAPER_AIRPLANE_MAX_DISTANCE,
          "0x12BB server distance within bounds");
      check(
          jackpot == (dist >= P12MinigameEventService.PAPER_AIRPLANE_JACKPOT_THRESHOLD),
          "0x12BB jackpot flag matches distance threshold");
      expectedMax = Math.max(expectedMax, dist);
      check(maxDist == expectedMax, "0x12BB MaxDistance monotonically non-decreasing");
      long expectedReward = jackpot
          ? P12MinigameEventService.PAPER_AIRPLANE_MAX_GOLD_REWARD
          : P12MinigameEventService.PAPER_AIRPLANE_NORMAL_GOLD_REWARD;
      check(
          readGold(database, CHAR_MAIN)
              == goldBefore - P12MinigameEventService.PAPER_AIRPLANE_GOLD_COST + expectedReward,
          "0x12BB bounded gold delta");
      if (jackpot) {
        expectedJackpots++;
        expectedJackpotTokens += 3;
      } else {
        expectedNormalTokens += 1;
      }
    }
    check(
        readEventToken(database, CHAR_MAIN, P12MinigameEventService.REWARD_PAPER_AIRPLANE)
            == expectedNormalTokens,
        "0x12BB normal reward tokens match");
    check(
        readEventToken(database, CHAR_MAIN, P12MinigameEventService.REWARD_PAPER_AIRPLANE_JACKPOT)
            == expectedJackpotTokens,
        "0x12BB jackpot reward tokens match");

    // Isolation: keypush and building rows must not exist, shared event_minigame_score must be 0.
    check(
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_KEYPUSH) == null,
        "paper airplane does not create KEYPUSH row");
    check(
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_BUILDING) == null,
        "paper airplane does not create BUILDING row");
    check(dao.loadEventProgress(CHAR_MAIN, "event_minigame_score") == 0, "legacy score unused");

    // Ticket consumption skips gold deduction and still enforces reward cap.
    dao.incrementEventProgress(CHAR_MAIN, P12MinigameEventService.TICKET_PAPER_AIRPLANE, 1);
    long goldBeforeTicket = readGold(database, CHAR_MAIN);
    Map<String, Object> r4 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(400));
    check(intField(r4, "Result") == 0, "0x12BB ticket flight accepted");
    boolean r4Jackpot = Boolean.TRUE.equals(r4.get("IsJackpot"));
    long r4Reward = r4Jackpot
        ? P12MinigameEventService.PAPER_AIRPLANE_MAX_GOLD_REWARD
        : P12MinigameEventService.PAPER_AIRPLANE_NORMAL_GOLD_REWARD;
    check(
        readEventToken(database, CHAR_MAIN, P12MinigameEventService.TICKET_PAPER_AIRPLANE) == 0,
        "0x12BB ticket consumed");
    check(
        readGold(database, CHAR_MAIN) == goldBeforeTicket + r4Reward,
        "0x12BB ticket flight did not deduct gold");
    if (r4Jackpot) {
      expectedJackpots++;
    }
    MinigameState paper =
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_PAPER_AIRPLANE);
    check(
        paper != null && paper.playCount() == 4 && paper.jackpotCount() == expectedJackpots,
        "0x12BB state tracks 4 plays and jackpots");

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
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_KEYPUSH) == null,
        "rejected 0x9734 writes no KEYPUSH state");

    // Round 1: start -> quota claimed at start -> duplicate start rejected -> elapsedMs=1 / interval cheat / legacy u32 rejected -> valid 5000.
    long startTime = System.currentTimeMillis();
    String today = DailyGrants.businessDay().toString();
    Map<String, Object> s1 = new LinkedHashMap<>();
    P12MinigameEventService.handleKeypushStart(
        dao, CHAR_MAIN, new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY), s1, startTime);
    long seed1 = longField(s1, "ChallengeSeed");
    long expires1 = longField(s1, "ExpiresAt");
    int seqLen1 = intField(s1, "SequenceLength");
    check(
        intField(s1, "Result") == 0
            && intField(s1, "PlayCount") == 1
            && seed1 != 0L
            && expires1 == startTime + P12KeypushChallenge.CHALLENGE_TTL_MS
            && seqLen1 == P12KeypushChallenge.SEQUENCE_LENGTH,
        "0x4B53 round 1 started with challenge seed and 60s expiry");
    check(
        readDailyPlayCount(database, CHAR_MAIN, P12MinigameEventService.EVENT_KEY_KEYPUSH, today) == 1,
        "0x4B53 claims daily quota at start before reward");

    Map<String, Object> dupStart =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY);
    check(intField(dupStart, "Result") != 0, "0x4B53 duplicate start rejected while active");

    // Legacy 4-byte u32 Score payload must be rejected even while session is active.
    boolean legacyRejected = false;
    try {
      P12MinigameEventService.handleKeypushReward(
          dao,
          CHAR_MAIN,
          new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, u32Body(8000)),
          new LinkedHashMap<>(),
          startTime + 10_000L);
    } catch (BusinessRejectionException expected) {
      legacyRejected = true;
    }
    check(legacyRejected, "0x9734 legacy raw u32 score payload rejected");

    byte[] round1Payload = keypushPayloadForHits(seed1, seqLen1, 50, 100L);
    boolean tooFastRejected = false;
    try {
      P12MinigameEventService.handleKeypushReward(
          dao,
          CHAR_MAIN,
          new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, round1Payload),
          new LinkedHashMap<>(),
          startTime + 1L);
    } catch (BusinessRejectionException expected) {
      tooFastRejected = true;
    }
    check(tooFastRejected, "0x9734 elapsedMs=1 rejected");

    byte[] rateCheatPayload = keypushPayloadForHits(seed1, seqLen1, 10, 10L);
    boolean rateCheatRejected = false;
    try {
      P12MinigameEventService.handleKeypushReward(
          dao,
          CHAR_MAIN,
          new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, rateCheatPayload),
          new LinkedHashMap<>(),
          startTime + 1_000L);
    } catch (BusinessRejectionException expected) {
      rateCheatRejected = true;
    }
    check(rateCheatRejected, "0x9734 sub-50ms sample interval cheat rejected");

    long goldBeforeClaim = readGold(database, CHAR_MAIN);
    Map<String, Object> c1 = new LinkedHashMap<>();
    P12MinigameEventService.handleKeypushReward(
        dao,
        CHAR_MAIN,
        new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, round1Payload),
        c1,
        startTime + 10_000L);
    check(intField(c1, "Result") == 0 && intField(c1, "HighestScore") == 5000, "0x9734 round 1=5000");
    long goldAfterC1 = readGold(database, CHAR_MAIN);
    check(
        goldAfterC1 == goldBeforeClaim + P12MinigameEventService.KEYPUSH_MAX_GOLD_REWARD,
        "0x9734 gold reward capped at KEYPUSH_MAX_GOLD_REWARD");

    Map<String, Object> dupClaim =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, round1Payload);
    check(intField(dupClaim, "Result") != 0, "0x9734 duplicate claim replay rejected");
    check(readGold(database, CHAR_MAIN) == goldAfterC1, "duplicate 0x9734 grants no gold");

    // Alternating low / high / low valid hit counts keep HighestScore monotonically non-decreasing.
    int[] hitCounts = {12, 85, 30};
    int[] expectedBest = {5000, 8500, 8500};
    long t = startTime + 20_000L;
    for (int i = 0; i < hitCounts.length; i++) {
      Map<String, Object> start = new LinkedHashMap<>();
      P12MinigameEventService.handleKeypushStart(
          dao, CHAR_MAIN, new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY), start, t);
      check(intField(start, "Result") == 0 && intField(start, "PlayCount") == i + 2, "0x4B53 start");
      long roundSeed = longField(start, "ChallengeSeed");
      int roundSeqLen = intField(start, "SequenceLength");
      byte[] payload = keypushPayloadForHits(roundSeed, roundSeqLen, hitCounts[i], 100L);
      Map<String, Object> claim = new LinkedHashMap<>();
      P12MinigameEventService.handleKeypushReward(
          dao,
          CHAR_MAIN,
          new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, payload),
          claim,
          t + 10_000L);
      check(
          intField(claim, "Result") == 0 && intField(claim, "HighestScore") == expectedBest[i],
          "0x9734 monotonic HighestScore=" + expectedBest[i]);
      t += 20_000L;
    }

    // Isolation check: paper airplane untouched and building still absent.
    MinigameState paperAfter =
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_PAPER_AIRPLANE);
    check(paperBefore.equals(paperAfter), "keypush rounds did not modify PAPER_AIRPLANE state");
    check(
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_BUILDING) == null,
        "keypush rounds did not create BUILDING state");
  }

  private static void verifyBuildingAndIsolation(
      Database database, P12WaveStateDao dao, Session main) throws Exception {
    MinigameState keypushBefore =
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_KEYPUSH);

    long g0 = readGold(database, CHAR_MAIN);
    Map<String, Object> b1 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_BUILDING, EMPTY);
    check(intField(b1, "Result") == 0 && intField(b1, "BuildingFloorCount") == 1, "0xA3D1 +1 floor");
    check(readGold(database, CHAR_MAIN) < g0, "0xA3D1 net gold is strictly negative");

    long g1 = readGold(database, CHAR_MAIN);
    Map<String, Object> b2 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_BUILDING, u32Body(3));
    check(intField(b2, "Result") == 0 && intField(b2, "BuildingFloorCount") == 4, "0xA3D1 +3 -> 4");
    check(readGold(database, CHAR_MAIN) < g1, "0xA3D1 step=3 net gold strictly negative");

    Map<String, Object> b3 =
        dispatchReply(database, main, P12EventSessionService.OP_EVENT_BUILDING, u32Body(2));
    check(intField(b3, "Result") == 0 && intField(b3, "BuildingFloorCount") == 6, "0xA3D1 +2 -> 6");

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

  private static void verifyDailyLimitsExhaustion(
      Database database, P12WaveStateDao dao) throws Exception {
    Session actor = makeSession(CHAR_LIMIT, "MiniLimit");
    String today = DailyGrants.businessDay().toString();

    // 1. Paper airplane: N plays succeed, N+1 rejected with gold & play_count unchanged.
    for (int i = 0; i < P12MinigameEventService.PAPER_AIRPLANE_DAILY_LIMIT; i++) {
      check(
          intField(
                  dispatchReply(
                      database, actor, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(500)),
                  "Result")
              == 0,
          "paper airplane within daily limit #" + (i + 1));
    }
    long goldAfterPaper = readGold(database, CHAR_LIMIT);
    check(
        intField(
                dispatchReply(
                    database, actor, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(500)),
                "Result")
            != 0,
        "paper airplane N+1 rejected");
    check(readGold(database, CHAR_LIMIT) == goldAfterPaper, "paper airplane N+1 keeps gold unchanged");
    check(
        readDailyPlayCount(
                database, CHAR_LIMIT, P12MinigameEventService.EVENT_KEY_PAPER_AIRPLANE, today)
            == P12MinigameEventService.PAPER_AIRPLANE_DAILY_LIMIT,
        "paper airplane play_count stays at daily limit");

    // 2. Building: N plays succeed, N+1 rejected with gold & play_count unchanged.
    for (int i = 0; i < P12MinigameEventService.BUILDING_DAILY_LIMIT; i++) {
      check(
          intField(
                  dispatchReply(database, actor, P12EventSessionService.OP_EVENT_BUILDING, EMPTY),
                  "Result")
              == 0,
          "building within daily limit #" + (i + 1));
    }
    long goldAfterBuilding = readGold(database, CHAR_LIMIT);
    check(
        intField(
                dispatchReply(database, actor, P12EventSessionService.OP_EVENT_BUILDING, EMPTY),
                "Result")
            != 0,
        "building N+1 rejected");
    check(readGold(database, CHAR_LIMIT) == goldAfterBuilding, "building N+1 keeps gold unchanged");
    check(
        readDailyPlayCount(
                database, CHAR_LIMIT, P12MinigameEventService.EVENT_KEY_BUILDING, today)
            == P12MinigameEventService.BUILDING_DAILY_LIMIT,
        "building play_count stays at daily limit");

    // 3. Keypush: N plays succeed, N+1 rejected with gold & play_count unchanged.
    long t = System.currentTimeMillis();
    for (int i = 0; i < P12MinigameEventService.KEYPUSH_DAILY_LIMIT; i++) {
      Map<String, Object> start = new LinkedHashMap<>();
      P12MinigameEventService.handleKeypushStart(
          dao,
          CHAR_LIMIT,
          new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY),
          start,
          t);
      long roundSeed = longField(start, "ChallengeSeed");
      int roundSeqLen = intField(start, "SequenceLength");
      P12MinigameEventService.handleKeypushReward(
          dao,
          CHAR_LIMIT,
          new Packet(
              P12EventSessionService.OP_EVENT_KEYPUSH_REWARD,
              keypushPayloadForHits(roundSeed, roundSeqLen, 10, 100L)),
          new LinkedHashMap<>(),
          t + 5_000L);
      t += 10_000L;
    }
    long goldAfterKeypush = readGold(database, CHAR_LIMIT);
    boolean keypushOverLimit = false;
    try {
      P12MinigameEventService.handleKeypushStart(
          dao,
          CHAR_LIMIT,
          new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY),
          new LinkedHashMap<>(),
          t);
    } catch (BusinessRejectionException expected) {
      keypushOverLimit = true;
    }
    check(keypushOverLimit, "keypush N+1 rejected");
    check(readGold(database, CHAR_LIMIT) == goldAfterKeypush, "keypush N+1 keeps gold unchanged");
    check(
        readDailyPlayCount(database, CHAR_LIMIT, P12MinigameEventService.EVENT_KEY_KEYPUSH, today)
            == P12MinigameEventService.KEYPUSH_DAILY_LIMIT,
        "keypush play_count stays at daily limit");
  }

  private static void verifyConcurrentLastQuotaSlot(Database database) throws Exception {
    Session racer = makeSession(CHAR_RACE, "MiniRace");
    String today = DailyGrants.businessDay().toString();
    // Consume N - 1 building slots first so exactly 1 slot remains.
    for (int i = 0; i < P12MinigameEventService.BUILDING_DAILY_LIMIT - 1; i++) {
      check(
          intField(
                  dispatchReply(database, racer, P12EventSessionService.OP_EVENT_BUILDING, EMPTY),
                  "Result")
              == 0,
          "race setup building #" + (i + 1));
    }
    long goldBeforeRace = readGold(database, CHAR_RACE);
    int threads = 12;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Boolean>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          Map<String, Object> reply =
              dispatchReply(database, racer, P12EventSessionService.OP_EVENT_BUILDING, EMPTY);
          return intField(reply, "Result") == 0;
        }));
      }
      ready.await();
      start.countDown();
      int succeeded = 0;
      for (Future<Boolean> future : futures) {
        if (future.get()) {
          succeeded++;
        }
      }
      check(succeeded == 1, "concurrent last quota slot succeeds exactly once, got " + succeeded);
      // Floor moves from 4 to 5 => tier = 1 + 5/5 = 2 => reward = 300 + 50*2 = 400; cost = 1000.
      long expectedGoldAfterRace = goldBeforeRace - P12MinigameEventService.BUILDING_GOLD_COST + 400L;
      check(
          readGold(database, CHAR_RACE) == expectedGoldAfterRace,
          "concurrent last slot applies single cost/reward delta");
      check(
          readDailyPlayCount(
                  database, CHAR_RACE, P12MinigameEventService.EVENT_KEY_BUILDING, today)
              == P12MinigameEventService.BUILDING_DAILY_LIMIT,
          "concurrent last slot increments play_count exactly once");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyBusinessDayRolloverAndClockRollback(
      Database database, P12WaveStateDao dao) throws Exception {
    TimeZone previous = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try {
      long beforeCut = ZonedDateTime.of(2026, 6, 15, 5, 59, 0, 0, SHANGHAI).toInstant().toEpochMilli();
      long atCut = ZonedDateTime.of(2026, 6, 15, 6, 0, 0, 0, SHANGHAI).toInstant().toEpochMilli();

      // Exhaust all 5 plays at 05:59 UTC+8 (business day 2026-06-14).
      for (int i = 0; i < P12MinigameEventService.BUILDING_DAILY_LIMIT; i++) {
        P12MinigameEventService.handleBuilding(
            dao,
            CHAR_CLOCK,
            new Packet(P12EventSessionService.OP_EVENT_BUILDING, EMPTY),
            new LinkedHashMap<>(),
            beforeCut + i * 1_000L);
      }
      check(
          readDailyPlayCount(
                  database, CHAR_CLOCK, P12MinigameEventService.EVENT_KEY_BUILDING, "2026-06-14")
              == P12MinigameEventService.BUILDING_DAILY_LIMIT,
          "05:59 UTC+8 maps to business day 2026-06-14");

      // 06:00 UTC+8 rolls over to 2026-06-15 with a fresh quota.
      for (int i = 0; i < P12MinigameEventService.BUILDING_DAILY_LIMIT; i++) {
        P12MinigameEventService.handleBuilding(
            dao,
            CHAR_CLOCK,
            new Packet(P12EventSessionService.OP_EVENT_BUILDING, EMPTY),
            new LinkedHashMap<>(),
            atCut + i * 1_000L);
      }
      check(
          readDailyPlayCount(
                  database, CHAR_CLOCK, P12MinigameEventService.EVENT_KEY_BUILDING, "2026-06-15")
              == P12MinigameEventService.BUILDING_DAILY_LIMIT,
          "06:00 UTC+8 rolls over to business day 2026-06-15");

      // System clock rollback to 05:59 (or earlier day 2026-06-13) must NOT bypass exhausted quota.
      long goldBeforeRollback = readGold(database, CHAR_CLOCK);
      long rolledBack = ZonedDateTime.of(2026, 6, 13, 12, 0, 0, 0, SHANGHAI).toInstant().toEpochMilli();
      boolean rollbackRejected = false;
      try {
        P12MinigameEventService.handleBuilding(
            dao,
            CHAR_CLOCK,
            new Packet(P12EventSessionService.OP_EVENT_BUILDING, EMPTY),
            new LinkedHashMap<>(),
            rolledBack);
      } catch (BusinessRejectionException expected) {
        rollbackRejected = true;
      }
      check(rollbackRejected, "clock rollback cannot bypass exhausted daily quota");
      check(
          readGold(database, CHAR_CLOCK) == goldBeforeRollback,
          "clock rollback rejection leaves gold unchanged");
      check(
          readDailyPlayCount(
                  database, CHAR_CLOCK, P12MinigameEventService.EVENT_KEY_BUILDING, "2026-06-13")
              == 0,
          "clock rollback does not create backdated quota row");
    } finally {
      TimeZone.setDefault(previous);
    }
  }

  private static void verifyAtomicRollbackAndOverflow(
      Database database, P12WaveStateDao dao) throws Exception {
    String today = DailyGrants.businessDay().toString();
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
    check(
        readDailyPlayCount(
                database, CHAR_BROKE, P12MinigameEventService.EVENT_KEY_PAPER_AIRPLANE, today)
            == 0,
        "rejected 0x12BB rolls back daily quota");
    check(readGold(database, CHAR_BROKE) == 0L, "0-gold character remains 0");

    // Wallet Integer.MAX_VALUE overflow rollback: ticket + max gold must fail-closed and roll back.
    dao.incrementEventProgress(CHAR_OVERFLOW, P12MinigameEventService.TICKET_PAPER_AIRPLANE, 1);
    Session overflowActor = makeSession(CHAR_OVERFLOW, "MiniOverflow");
    check(
        intField(
                dispatchReply(
                    database,
                    overflowActor,
                    P12EventSessionService.OP_EVENT_PAPER_AIRPLANE,
                    u32Body(500)),
                "Result")
            != 0,
        "0x12BB rejected when reward would overflow Integer.MAX_VALUE");
    check(readGold(database, CHAR_OVERFLOW) == Integer.MAX_VALUE, "overflow keeps gold intact");
    check(
        readEventToken(database, CHAR_OVERFLOW, P12MinigameEventService.TICKET_PAPER_AIRPLANE) == 1,
        "overflow rolls back ticket consumption");
    check(
        readDailyPlayCount(
                database, CHAR_OVERFLOW, P12MinigameEventService.EVENT_KEY_PAPER_AIRPLANE, today)
            == 0,
        "overflow rolls back daily quota");
    check(
        P12MinigameEventService.loadState(
                dao, CHAR_OVERFLOW, P12MinigameEventService.GAME_PAPER_AIRPLANE)
            == null,
        "overflow rolls back minigame state");

    // Missing character record must fail-closed and roll back quota/state.
    boolean missingCharRejected = false;
    try {
      P12MinigameEventService.handleBuilding(
          dao,
          99999,
          new Packet(P12EventSessionService.OP_EVENT_BUILDING, EMPTY),
          new LinkedHashMap<>());
    } catch (BusinessRejectionException expected) {
      missingCharRejected = true;
    }
    check(missingCharRejected, "missing game_character row fails closed");
    check(
        readDailyPlayCount(database, 99999, P12MinigameEventService.EVENT_KEY_BUILDING, today) == 0,
        "missing character rolls back daily quota");

    // Missing game_character table must fail-closed (never silently bypass cost) and leave no rows.
    verifyMissingCharacterTableFailClosed();

    // Mid-transaction SQL failure on reward grant must roll back state, quota, and gold.
    MinigameState beforeState =
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_BUILDING);
    int beforeDaily =
        readDailyPlayCount(database, CHAR_MAIN, P12MinigameEventService.EVENT_KEY_BUILDING, today);
    long beforeGold = readGold(database, CHAR_MAIN);
    P12WaveRouter.flushBatchEngine(database);
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TRIGGER fail_minigame_reward BEFORE UPDATE ON p12_event_progress "
              + "WHEN NEW.event_key = 'minigame_building_reward' "
              + "BEGIN SELECT RAISE(ABORT, 'simulated_reward_failure'); END;");
    }
    boolean threw = false;
    try {
      P12MinigameEventService.handleBuilding(
          new P12WaveStateDao(database),
          CHAR_MAIN,
          new Packet(P12EventSessionService.OP_EVENT_BUILDING, EMPTY),
          new LinkedHashMap<>());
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
        P12MinigameEventService.loadState(dao, CHAR_MAIN, P12MinigameEventService.GAME_BUILDING);
    check(beforeState.equals(afterState), "p12_minigame_state rolled back cleanly on SQL failure");
    check(
        readDailyPlayCount(database, CHAR_MAIN, P12MinigameEventService.EVENT_KEY_BUILDING, today)
            == beforeDaily,
        "p12_event_daily_participation rolled back cleanly on SQL failure");
    check(readGold(database, CHAR_MAIN) == beforeGold, "gold deduction rolled back on SQL failure");
  }

  private static void verifyMissingCharacterTableFailClosed() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-nochar-");
    Path dbPath = tempDir.resolve("nochar.db");
    try (Database noCharDb = new Database(dbPath.toString())) {
      P12WaveStateDao noCharDao = new P12WaveStateDao(noCharDb);
      enableAllMinigameEvents(noCharDao);
      boolean failed = false;
      try {
        P12MinigameEventService.handlePaperAirplane(
            noCharDao,
            CHAR_MAIN,
            new Packet(P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(500)),
            new LinkedHashMap<>());
      } catch (IllegalStateException expected) {
        failed = true;
      }
      check(failed, "missing game_character table fails closed instead of silent bypass");
      check(
          readTableRowCount(noCharDb, "p12_event_daily_participation") == 0L,
          "missing game_character table rolls back daily participation");
      check(
          readTableRowCount(noCharDb, "p12_minigame_state") == 0L,
          "missing game_character table rolls back minigame state");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyReloginPersistence(Path dbPath, long expectedGold) throws Exception {
    try (Database reopened = new Database(dbPath.toString())) {
      try {
        Session relogged = makeSession(CHAR_MAIN, "MiniMain");
        P12WaveStateDao dao = new P12WaveStateDao(reopened, P12WaveRouter.batchEngineFor(reopened));
        MinigameState paper = P12MinigameEventService.loadState(
            dao, CHAR_MAIN, P12MinigameEventService.GAME_PAPER_AIRPLANE);
        MinigameState keypush = P12MinigameEventService.loadState(
            dao, CHAR_MAIN, P12MinigameEventService.GAME_KEYPUSH);
        MinigameState building = P12MinigameEventService.loadState(
            dao, CHAR_MAIN, P12MinigameEventService.GAME_BUILDING);

        check(
            paper != null && paper.playCount() == 4 && paper.bestScore() >= paper.currentValue(),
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

  private static void verifyBuildingPerFloorTickets(
      Database database, P12WaveStateDao dao) throws Exception {
    Session builder = makeSession(CHAR_TICKET_BUILD, "MiniTicketBuild");
    // 1. Exact step=5 tickets: consumes 5 tickets and deducts 0 gold.
    dao.incrementEventProgress(CHAR_TICKET_BUILD, P12MinigameEventService.TICKET_BUILDING, 5);
    long goldBeforeExact = readGold(database, CHAR_TICKET_BUILD);
    Map<String, Object> exact =
        dispatchReply(database, builder, P12EventSessionService.OP_EVENT_BUILDING, u32Body(5));
    check(
        intField(exact, "Result") == 0 && intField(exact, "BuildingFloorCount") == 5,
        "0xA3D1 step=5 with 5 tickets succeeds");
    check(
        readEventToken(database, CHAR_TICKET_BUILD, P12MinigameEventService.TICKET_BUILDING) == 0,
        "0xA3D1 step=5 consumes all 5 tickets");
    // Floor 5 => tier = 1 + 5/5 = 2 => reward = 300 + 50*2 = 400 gold, 0 gold cost.
    check(
        readGold(database, CHAR_TICKET_BUILD) == goldBeforeExact + 400L,
        "0xA3D1 step=5 with tickets skips gold deduction");

    // 2. Partial tickets (2 < step=5): must NOT partially deduct tickets; deducts 5 * 1000 gold.
    dao.incrementEventProgress(CHAR_TICKET_BUILD, P12MinigameEventService.TICKET_BUILDING, 2);
    long goldBeforeFallback = readGold(database, CHAR_TICKET_BUILD);
    Map<String, Object> fallback =
        dispatchReply(database, builder, P12EventSessionService.OP_EVENT_BUILDING, u32Body(5));
    check(
        intField(fallback, "Result") == 0 && intField(fallback, "BuildingFloorCount") == 10,
        "0xA3D1 step=5 with 2 tickets falls back to gold");
    check(
        readEventToken(database, CHAR_TICKET_BUILD, P12MinigameEventService.TICKET_BUILDING) == 2,
        "0xA3D1 insufficient tickets must not partially consume tickets");
    // Floor 10 => tier = 1 + 10/5 = 3 => reward = 300 + 50*3 = 450; cost = 5 * 1000 = 5000.
    check(
        readGold(database, CHAR_TICKET_BUILD)
            == goldBeforeFallback - (5L * P12MinigameEventService.BUILDING_GOLD_COST) + 450L,
        "0xA3D1 fallback charges full step*BUILDING_GOLD_COST");

    // 3. Insufficient tickets + 0 gold must fail closed without partial ticket deduction or quota leak.
    Session broke = makeSession(CHAR_BROKE, "MiniBroke");
    String today = DailyGrants.businessDay().toString();
    dao.incrementEventProgress(CHAR_BROKE, P12MinigameEventService.TICKET_BUILDING, 2);
    Map<String, Object> brokeStep5 =
        dispatchReply(database, broke, P12EventSessionService.OP_EVENT_BUILDING, u32Body(5));
    check(intField(brokeStep5, "Result") != 0, "0xA3D1 step=5 rejected when 2 tickets and 0 gold");
    check(
        readEventToken(database, CHAR_BROKE, P12MinigameEventService.TICKET_BUILDING) == 2,
        "rejected 0xA3D1 leaves 2 tickets intact");
    check(
        readDailyPlayCount(database, CHAR_BROKE, P12MinigameEventService.EVENT_KEY_BUILDING, today)
            == 0,
        "rejected 0xA3D1 rolls back daily quota");
  }

  private static void verifyKeypushChallengeSecurity(
      Database database, P12WaveStateDao dao) throws Exception {
    Session challenger = makeSession(CHAR_CHALLENGE, "MiniChallenge");
    // 1. Wire round-trip via P12WaveRouter verifies ChallengeSeed, ExpiresAt, SequenceLength fields.
    Map<String, Object> wireStart =
        dispatchReply(database, challenger, P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY);
    long wireSeed = longField(wireStart, "ChallengeSeed");
    long wireExpires = longField(wireStart, "ExpiresAt");
    int wireSeqLen = intField(wireStart, "SequenceLength");
    check(
        intField(wireStart, "Result") == 0
            && intField(wireStart, "PlayCount") == 1
            && wireSeed != 0L
            && wireExpires > 0L
            && wireSeqLen == P12KeypushChallenge.SEQUENCE_LENGTH,
        "0x4B53 wire reply decodes ChallengeSeed, ExpiresAt, SequenceLength");

    MinigameState activeState =
        P12MinigameEventService.loadState(dao, CHAR_CHALLENGE, P12MinigameEventService.GAME_KEYPUSH);
    check(
        activeState != null
            && activeState.activeSession()
            && activeState.challengeNonce() == wireSeed
            && activeState.challengeExpiresAt() == wireExpires
            && !activeState.challengeParams().isEmpty(),
        "p12_minigame_state persists challenge_nonce, expires_at, challenge_params");

    long t0 = activeState.updatedAt();
    long goldBeforeAttacks = readGold(database, CHAR_CHALLENGE);

    // 2. Tampered challenge nonce rejected without reward.
    byte[] badNonce = keypushPayloadForHits(wireSeed ^ 1L, wireSeqLen, 20, 100L);
    boolean badNonceRejected = false;
    try {
      P12MinigameEventService.handleKeypushReward(
          dao,
          CHAR_CHALLENGE,
          new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, badNonce),
          new LinkedHashMap<>(),
          t0 + 5_000L);
    } catch (BusinessRejectionException expected) {
      badNonceRejected = true;
    }
    check(badNonceRejected, "0x9734 tampered challenge nonce rejected");

    // 3. Tampered digest byte rejected without reward.
    byte[] tamperedDigest = keypushPayloadForHits(wireSeed, wireSeqLen, 20, 100L);
    tamperedDigest[tamperedDigest.length - 1] ^= 0x5A;
    boolean tamperedDigestRejected = false;
    try {
      P12MinigameEventService.handleKeypushReward(
          dao,
          CHAR_CHALLENGE,
          new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, tamperedDigest),
          new LinkedHashMap<>(),
          t0 + 5_000L);
    } catch (BusinessRejectionException expected) {
      tamperedDigestRejected = true;
    }
    check(tamperedDigestRejected, "0x9734 tampered digest rejected");

    // 4. Sample timestamp outside elapsedMs rejected without reward.
    byte[] futureSample = keypushPayloadForHits(wireSeed, wireSeqLen, 10, 500L);
    boolean futureSampleRejected = false;
    try {
      P12MinigameEventService.handleKeypushReward(
          dao,
          CHAR_CHALLENGE,
          new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, futureSample),
          new LinkedHashMap<>(),
          t0 + 2_000L);
    } catch (BusinessRejectionException expected) {
      futureSampleRejected = true;
    }
    check(futureSampleRejected, "0x9734 sample timestamp beyond elapsedMs rejected");
    check(readGold(database, CHAR_CHALLENGE) == goldBeforeAttacks, "rejected attacks grant no gold");

    // 5. Wrong keys mixed with valid keys: server counts only valid sequence hits (3 hits => 300 score).
    int[] expectedSeq = P12KeypushChallenge.expectedSequenceForSeed(wireSeed, wireSeqLen);
    List<P12KeypushChallenge.Sample> mixed = List.of(
        new P12KeypushChallenge.Sample(200L, expectedSeq[0]),
        new P12KeypushChallenge.Sample(400L, (expectedSeq[1] + 1) % P12KeypushChallenge.KEY_ALPHABET_SIZE),
        new P12KeypushChallenge.Sample(600L, expectedSeq[1]),
        new P12KeypushChallenge.Sample(800L, expectedSeq[2]));
    byte[] settledPayload1 = P12KeypushChallenge.encodeSubmission(wireSeed, mixed);
    Map<String, Object> mixedReply = new LinkedHashMap<>();
    P12MinigameEventService.handleKeypushReward(
        dao,
        CHAR_CHALLENGE,
        new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, settledPayload1),
        mixedReply,
        t0 + 5_000L);
    check(
        intField(mixedReply, "Result") == 0 && intField(mixedReply, "HighestScore") == 300,
        "0x9734 authoritative score ignores wrong keys and computes 300");

    // 6. Start session 2 -> replay session 1 payload rejected -> expire session 2 (>60s) -> timeout rejected.
    long t2 = t0 + 10_000L;
    Map<String, Object> s2 = new LinkedHashMap<>();
    P12MinigameEventService.handleKeypushStart(
        dao, CHAR_CHALLENGE, new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY), s2, t2);
    long seed2 = longField(s2, "ChallengeSeed");
    int seqLen2 = intField(s2, "SequenceLength");
    check(seed2 != wireSeed, "new session issues fresh challenge seed");

    long goldBeforeReplay = readGold(database, CHAR_CHALLENGE);
    boolean crossSessionReplayRejected = false;
    try {
      P12MinigameEventService.handleKeypushReward(
          dao,
          CHAR_CHALLENGE,
          new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, settledPayload1),
          new LinkedHashMap<>(),
          t2 + 5_000L);
    } catch (BusinessRejectionException expected) {
      crossSessionReplayRejected = true;
    }
    check(crossSessionReplayRejected, "0x9734 historical session replay rejected");

    byte[] validForS2 = keypushPayloadForHits(seed2, seqLen2, 15, 100L);
    boolean timeoutRejected = false;
    try {
      P12MinigameEventService.handleKeypushReward(
          dao,
          CHAR_CHALLENGE,
          new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, validForS2),
          new LinkedHashMap<>(),
          t2 + P12KeypushChallenge.CHALLENGE_TTL_MS + 1L);
    } catch (BusinessRejectionException expected) {
      timeoutRejected = true;
    }
    check(timeoutRejected, "0x9734 submission after 60s timeout rejected");
    check(readGold(database, CHAR_CHALLENGE) == goldBeforeReplay, "replay and timeout grant no gold");

    // 7. After timeout (>60s), player can start a fresh session 3 and settle it normally.
    long t3 = t2 + P12KeypushChallenge.CHALLENGE_TTL_MS + 5_000L;
    Map<String, Object> s3 = new LinkedHashMap<>();
    P12MinigameEventService.handleKeypushStart(
        dao, CHAR_CHALLENGE, new Packet(P12EventSessionService.OP_EVENT_KEYPUSH_START, EMPTY), s3, t3);
    long seed3 = longField(s3, "ChallengeSeed");
    int seqLen3 = intField(s3, "SequenceLength");
    Map<String, Object> r3 = new LinkedHashMap<>();
    P12MinigameEventService.handleKeypushReward(
        dao,
        CHAR_CHALLENGE,
        new Packet(
            P12EventSessionService.OP_EVENT_KEYPUSH_REWARD,
            keypushPayloadForHits(seed3, seqLen3, 20, 100L)),
        r3,
        t3 + 5_000L);
    check(
        intField(r3, "Result") == 0 && intField(r3, "HighestScore") == 2000,
        "0x4B53 allows fresh session after previous timeout and settles 2000");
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
          P12WaveStateDao dao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
          verifyEventConfigGate(database, dao, main);
          verifyPaperAirplaneAndIsolation(database, dao, main);
          verifyKeypushTwoPhaseAndMonotonicBest(database, dao, main);
          verifyBuildingAndIsolation(database, dao, main);
          verifyKeypushChallengeSecurity(database, dao);
          verifyDailyLimitsExhaustion(database, dao);
          verifyConcurrentLastQuotaSlot(database);
          verifyBusinessDayRolloverAndClockRollback(database, dao);
          verifyAtomicRollbackAndOverflow(database, dao);
          verifyBuildingPerFloorTickets(database, dao);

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
