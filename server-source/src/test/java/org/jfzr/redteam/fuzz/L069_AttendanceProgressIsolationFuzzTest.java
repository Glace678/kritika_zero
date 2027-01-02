/* 【模块职责】复现 0x06D8 与 0x4D29 跨活动覆写 continuous_attend 缺陷并复用 L083_AttendanceProgressKeyGuard 验证隔离。
 * 【上游入口与下游输出】main 在独立临时 SQLite 库中驱动 P12AttendanceRouletteService 与 L083_AttendanceProgressKeyGuard。
 * 【线程模型与不变量】每组测试独占临时库并在退出时清理；DEFAULT 保持 continuous_attend 兼容，非默认活动严格隔离。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 build.py 后编译并执行 org.jfzr.redteam.fuzz.L069_AttendanceProgressIsolationFuzzTest。
 */

package org.jfzr.redteam.fuzz;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L083_AttendanceProgressKeyGuard;

/** Live-fire penetration and fuzz suite for L069 attendance progress isolation via L083 guard. */
public final class L069_AttendanceProgressIsolationFuzzTest {
  private static final byte[] EMPTY = new byte[0];
  private static final String DEFAULT_EVENT = P12AttendanceRouletteService.DEFAULT_EVENT_ID;
  private static final String REGULAR_EVENT = P12AttendanceRouletteService.REGULAR_EVENT_ID;
  private static final String LEGACY_KEY = L083_AttendanceProgressKeyGuard.BASE_PROGRESS_KEY;
  private static final String REGULAR_KEY =
      L083_AttendanceProgressKeyGuard.progressKeyForEvent(REGULAR_EVENT);

  private static int assertions;

  private L069_AttendanceProgressIsolationFuzzTest() {}

  private static final class MutableClock extends Clock {
    private final ZoneId zone;
    private Instant current;

    private MutableClock(LocalDate date, ZoneId zone) {
      this.zone = zone;
      this.current = date.atTime(10, 0).atZone(zone).toInstant();
    }

    private void advanceDays(long days) {
      this.current = this.current.plusSeconds(days * 86400L);
    }

    @Override
    public ZoneId getZone() {
      return zone;
    }

    @Override
    public Clock withZone(ZoneId nextZone) {
      return new MutableClock(LocalDate.ofInstant(current, nextZone), nextZone);
    }

    @Override
    public Instant instant() {
      return current;
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L069_AttendanceProgressIsolationFuzzTest failed: " + label);
    }
  }

  private static byte[] encodeSocialId(String eventId) {
    byte[] utf16 = eventId.getBytes(StandardCharsets.UTF_16LE);
    int units = eventId.length() + 1;
    ByteBuffer buf = ByteBuffer.allocate(2 + utf16.length + 2).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) units);
    buf.put(utf16);
    buf.putShort((short) 0);
    return buf.array();
  }

  private static Map<String, Object> call(
      P12AttendanceRouletteService service,
      P12WaveStateDao dao,
      int characterId,
      int opcode,
      byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled = service.handle(dao, characterId, opcode, new Packet(opcode, body), overrides);
    check(handled, "opcode handled: 0x" + Integer.toHexString(opcode));
    return overrides;
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static int readContinuousDaysFromState(Database db, int characterId, String eventId)
      throws SQLException {
    String sql =
        "SELECT continuous_days FROM p12_attendance_roulette WHERE character_id=? AND event_id=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, eventId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void syncGuardedProgress(
      P12WaveStateDao dao, int characterId, String eventId, int continuousDays, long nowMillis) {
    Boolean synced =
        dao.runAtomic(
            true,
            conn ->
                L083_AttendanceProgressKeyGuard.syncEventProgressInTx(
                    conn, characterId, eventId, continuousDays, nowMillis));
    check(Boolean.TRUE.equals(synced), "guarded sync succeeded for " + eventId);
  }

  private static void verifyDefaultCompatibilityAndKeyNormalization(Path tempDir) throws Exception {
    check(LEGACY_KEY.equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent(null)), "null->legacy");
    check(LEGACY_KEY.equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent("")), "empty->legacy");
    check(LEGACY_KEY.equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent("   ")), "blank->legacy");
    check(
        LEGACY_KEY.equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent(DEFAULT_EVENT)),
        "DEFAULT->legacy");
    check(
        LEGACY_KEY.equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent("  DEFAULT  ")),
        "trimmed DEFAULT->legacy");
    check(
        "continuous_attend:REGULAR_ATTENDANCE".equals(REGULAR_KEY),
        "REGULAR_ATTENDANCE isolated key");
    check(
        "continuous_attend:SPRING_FESTIVAL"
            .equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent("  SPRING_FESTIVAL  ")),
        "custom eventId trimmed and isolated");
    check(!LEGACY_KEY.equals(REGULAR_KEY), "DEFAULT and REGULAR_ATTENDANCE keys never collide");

    Path noTableDb = tempDir.resolve("l069-missing-progress-table.db");
    try (Database db = new Database(noTableDb.toString()); Connection conn = db.open()) {
      boolean synced =
          L083_AttendanceProgressKeyGuard.syncEventProgressInTx(
              conn, 6900, REGULAR_EVENT, 1, System.currentTimeMillis());
      check(!synced, "missing p12_event_progress table returns false cleanly");
    } finally {
      deleteDbFiles(noTableDb);
    }
  }

  private static void reproduceBaselineCrossEventOverwrite(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l069-baseline-overwrite.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 7, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 6901;
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, DEFAULT_EVENT, true, 0L, 0L);
      P12AttendanceRouletteService.configureEventWindow(dao, REGULAR_EVENT, true, 0L, 0L);

      for (int day = 1; day <= 3; day++) {
        Map<String, Object> spin =
            call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY);
        check(intVal(spin, "Result") == P12AttendanceRouletteService.RESULT_OK, "0x06D8 day " + day);
        if (day < 3) {
          clock.advanceDays(1);
        }
      }
      int beforeRegular = dao.loadEventProgress(actorId, LEGACY_KEY);
      check(beforeRegular == 3, "baseline continuous_attend after 3-day 0x06D8 == 3");

      Map<String, Object> regular =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTENDANCE, EMPTY);
      check(intVal(regular, "Result") == P12AttendanceRouletteService.RESULT_OK, "0x4D29 day 1 ok");

      int afterRegular = dao.loadEventProgress(actorId, LEGACY_KEY);
      check(
          readContinuousDaysFromState(db, actorId, DEFAULT_EVENT) == 3,
          "state table DEFAULT continuous_days still 3");
      check(
          readContinuousDaysFromState(db, actorId, REGULAR_EVENT) == 1,
          "state table REGULAR_ATTENDANCE continuous_days == 1");
      check(
          afterRegular == 1,
          "baseline bug confirmed: 0x4D29 overwrote continuous_attend from 3 to " + afterRegular);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyGuardedCrossEventIsolationAfter3Days(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l069-guarded-isolation.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 7, 10), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 6902;
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, DEFAULT_EVENT, true, 0L, 0L);
      P12AttendanceRouletteService.configureEventWindow(dao, REGULAR_EVENT, true, 0L, 0L);
      P12AttendanceRouletteService.configureEventWindow(dao, "SPRING_FESTIVAL", true, 0L, 0L);

      // Days 1..3: 0x06D8 (DEFAULT) consecutive roulette attendance.
      for (int day = 1; day <= 3; day++) {
        Map<String, Object> spin =
            call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY);
        check(intVal(spin, "Result") == P12AttendanceRouletteService.RESULT_OK, "guarded 0x06D8 d" + day);
        int streak = readContinuousDaysFromState(db, actorId, DEFAULT_EVENT);
        syncGuardedProgress(dao, actorId, DEFAULT_EVENT, streak, clock.millis());
        if (day < 3) {
          clock.advanceDays(1);
        }
      }
      check(dao.loadEventProgress(actorId, LEGACY_KEY) == 3, "DEFAULT progress == 3 before 0x4D29");

      // Day 3: cross-trigger 0x4D29 (REGULAR_ATTENDANCE); guarded sync restores isolated write contract.
      Map<String, Object> regularDay1 =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTENDANCE, EMPTY);
      check(intVal(regularDay1, "Result") == P12AttendanceRouletteService.RESULT_OK, "0x4D29 d1 ok");
      syncGuardedProgress(
          dao, actorId, DEFAULT_EVENT, readContinuousDaysFromState(db, actorId, DEFAULT_EVENT), clock.millis());
      syncGuardedProgress(
          dao, actorId, REGULAR_EVENT, readContinuousDaysFromState(db, actorId, REGULAR_EVENT), clock.millis());

      check(dao.loadEventProgress(actorId, LEGACY_KEY) == 3, "DEFAULT continuous_attend preserved at 3");
      check(dao.loadEventProgress(actorId, REGULAR_KEY) == 1, "REGULAR_ATTENDANCE isolated at 1");

      verifyDay4Interleaved(db, dao, service, clock, actorId);
      verifyDay5AndQueryConsistency(db, dao, service, clock, actorId);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyDay4Interleaved(
      Database db,
      P12WaveStateDao dao,
      P12AttendanceRouletteService service,
      MutableClock clock,
      int actorId)
      throws SQLException {
    // Day 4: both 0x06D8 and 0x4D29 advance independently (DEFAULT=4, REGULAR_ATTENDANCE=2).
    clock.advanceDays(1);
    check(
        intVal(call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY), "Result")
            == P12AttendanceRouletteService.RESULT_OK,
        "Day 4 0x06D8 ok");
    check(
        intVal(call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTENDANCE, EMPTY), "Result")
            == P12AttendanceRouletteService.RESULT_OK,
        "Day 4 0x4D29 ok");
    syncGuardedProgress(
        dao, actorId, DEFAULT_EVENT, readContinuousDaysFromState(db, actorId, DEFAULT_EVENT), clock.millis());
    syncGuardedProgress(
        dao, actorId, REGULAR_EVENT, readContinuousDaysFromState(db, actorId, REGULAR_EVENT), clock.millis());
    check(dao.loadEventProgress(actorId, LEGACY_KEY) == 4, "Day 4 DEFAULT progress == 4");
    check(dao.loadEventProgress(actorId, REGULAR_KEY) == 2, "Day 4 REGULAR_ATTENDANCE progress == 2");
  }

  private static void verifyDay5AndQueryConsistency(
      Database db,
      P12WaveStateDao dao,
      P12AttendanceRouletteService service,
      MutableClock clock,
      int actorId)
      throws SQLException {
    // Day 5: only 0x4D29 + custom SPRING_FESTIVAL payload; DEFAULT must stay 4.
    clock.advanceDays(1);
    check(
        intVal(call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTENDANCE, EMPTY), "Result")
            == P12AttendanceRouletteService.RESULT_OK,
        "Day 5 0x4D29 REGULAR_ATTENDANCE ok");
    check(
        intVal(
                call(
                    service,
                    dao,
                    actorId,
                    P12EventSessionService.OP_EVENT_ATTENDANCE,
                    encodeSocialId("SPRING_FESTIVAL")),
                "Result")
            == P12AttendanceRouletteService.RESULT_OK,
        "Day 5 0x4D29 SPRING_FESTIVAL ok");
    syncGuardedProgress(
        dao, actorId, DEFAULT_EVENT, readContinuousDaysFromState(db, actorId, DEFAULT_EVENT), clock.millis());
    syncGuardedProgress(
        dao, actorId, REGULAR_EVENT, readContinuousDaysFromState(db, actorId, REGULAR_EVENT), clock.millis());
    syncGuardedProgress(
        dao,
        actorId,
        "SPRING_FESTIVAL",
        readContinuousDaysFromState(db, actorId, "SPRING_FESTIVAL"),
        clock.millis());

    check(dao.loadEventProgress(actorId, LEGACY_KEY) == 4, "Day 5 DEFAULT remains 4");
    check(dao.loadEventProgress(actorId, REGULAR_KEY) == 3, "Day 5 REGULAR_ATTENDANCE == 3");
    check(
        dao.loadEventProgress(
                actorId, L083_AttendanceProgressKeyGuard.progressKeyForEvent("SPRING_FESTIVAL"))
            == 1,
        "Day 5 SPRING_FESTIVAL == 1");

    Map<String, Object> queryCont =
        call(service, dao, actorId, P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND, EMPTY);
    Map<String, Object> queryTotal =
        call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_COUNT, EMPTY);
    check(intVal(queryCont, "ContinuousAttendCount") == 4, "0x1725 reports DEFAULT streak 4");
    check(intVal(queryTotal, "AttendCount") == 4, "0x175A reports DEFAULT total 4");
  }

  private static void fuzzInterleavedMultiEventAttendance(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l069-interleaved-fuzz.db");
    String[] events = {DEFAULT_EVENT, REGULAR_EVENT, "WINTER_LOGIN", "ANNIVERSARY_SIGNIN"};
    int[] actors = {6911, 6912, 6913};
    Random rng = new Random(0x4C303639L);
    Map<String, Integer> expectedStreak = new HashMap<>();
    Map<String, Integer> lastDaySeen = new HashMap<>();
    long baseMillis = Instant.parse("2026-08-01T10:00:00Z").toEpochMilli();

    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      for (int day = 1; day <= 30; day++) {
        long nowMillis = baseMillis + (day - 1L) * 86_400_000L;
        for (int actor : actors) {
          fuzzActorDay(dao, actor, day, nowMillis, events, rng, expectedStreak, lastDaySeen);
        }
      }
      verifyAllOracleProgress(dao, actors, events, expectedStreak);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void fuzzActorDay(
      P12WaveStateDao dao,
      int actor,
      int day,
      long nowMillis,
      String[] events,
      Random rng,
      Map<String, Integer> expectedStreak,
      Map<String, Integer> lastDaySeen) {
    for (String event : events) {
      if (!rng.nextBoolean()) {
        continue;
      }
      String stateKey = actor + "#" + event;
      int prevDay = lastDaySeen.getOrDefault(stateKey, -1);
      int nextStreak = prevDay == day - 1 ? expectedStreak.getOrDefault(stateKey, 0) + 1 : 1;
      lastDaySeen.put(stateKey, day);
      expectedStreak.put(stateKey, nextStreak);
      syncGuardedProgress(dao, actor, event, nextStreak, nowMillis);
    }
    for (String event : events) {
      String stateKey = actor + "#" + event;
      int expected = expectedStreak.getOrDefault(stateKey, 0);
      int actual =
          dao.loadEventProgress(actor, L083_AttendanceProgressKeyGuard.progressKeyForEvent(event));
      check(
          actual == expected,
          "fuzz day=" + day + " actor=" + actor + " event=" + event + " expected=" + expected
              + " actual=" + actual);
    }
  }

  private static void verifyAllOracleProgress(
      P12WaveStateDao dao, int[] actors, String[] events, Map<String, Integer> expectedStreak) {
    for (int actor : actors) {
      for (String event : events) {
        int expected = expectedStreak.getOrDefault(actor + "#" + event, 0);
        String key = L083_AttendanceProgressKeyGuard.progressKeyForEvent(event);
        if (DEFAULT_EVENT.equals(event)) {
          check(LEGACY_KEY.equals(key), "DEFAULT fuzz key remains legacy continuous_attend");
        }
        check(
            dao.loadEventProgress(actor, key) == expected,
            "final oracle match for actor=" + actor + " event=" + event);
      }
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l069-attendance-isolation-");
    try {
      verifyDefaultCompatibilityAndKeyNormalization(tempDir);
      reproduceBaselineCrossEventOverwrite(tempDir);
      verifyGuardedCrossEventIsolationAfter3Days(tempDir);
      fuzzInterleavedMultiEventAttendance(tempDir);
      System.out.println(
          "{\"l069AttendanceProgressIsolationAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
