/* 【模块职责】复现跨签到活动覆写 continuous_attend 缺陷并验证 L083 防线胶囊、先验后建表与 32 线程并发单次发奖。
 * 【上游入口与下游输出】main 在独立临时 SQLite 库中驱动 P12AttendanceRouletteService 与 L083_AttendanceProgressKeyGuard。
 * 【线程模型与不变量】每个用例独占临时库并在 finally 清理；32 线程并发用例使用 CountDownLatch 同步起跑。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea org.jfzr.redteam.race.L083_AttendanceProgressKeyTest 验证全部断言。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L083_AttendanceProgressKeyGuard;

/** Reproduction and defense verification suite for L083 attendance progress key isolation. */
public final class L083_AttendanceProgressKeyTest {
  private static final byte[] EMPTY = new byte[0];
  private static final int CONCURRENT_THREADS = 32;
  private static int assertions;

  private L083_AttendanceProgressKeyTest() {}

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
      throw new AssertionError("L083_AttendanceProgressKeyTest failed: " + label);
    }
  }

  private static Map<String, Object> call(
      P12AttendanceRouletteService service, P12WaveStateDao dao, int characterId, int opcode) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled = service.handle(dao, characterId, opcode, new Packet(opcode, EMPTY), overrides);
    check(handled, "opcode handled: 0x" + Integer.toHexString(opcode));
    return overrides;
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static int scalarInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void verifyProgressKeyNormalizationAndIsolation() {
    check(
        "continuous_attend".equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent(null)),
        "null eventId maps to legacy continuous_attend");
    check(
        "continuous_attend".equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent("")),
        "empty eventId maps to legacy continuous_attend");
    check(
        "continuous_attend".equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent("   ")),
        "blank eventId maps to legacy continuous_attend");
    check(
        "continuous_attend"
            .equals(
                L083_AttendanceProgressKeyGuard.progressKeyForEvent(
                    P12AttendanceRouletteService.DEFAULT_EVENT_ID)),
        "DEFAULT maps to legacy continuous_attend");
    check(
        "continuous_attend".equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent("  DEFAULT  ")),
        "trimmed DEFAULT maps to legacy continuous_attend");
    check(
        "continuous_attend:REGULAR_ATTENDANCE"
            .equals(
                L083_AttendanceProgressKeyGuard.progressKeyForEvent(
                    P12AttendanceRouletteService.REGULAR_EVENT_ID)),
        "REGULAR_ATTENDANCE maps to isolated key");
    check(
        "continuous_attend:REGULAR_ATTENDANCE"
            .equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent("  REGULAR_ATTENDANCE  ")),
        "trimmed REGULAR_ATTENDANCE maps to isolated key");
    check(
        "continuous_attend:SPRING_FESTIVAL"
            .equals(L083_AttendanceProgressKeyGuard.progressKeyForEvent("SPRING_FESTIVAL")),
        "custom eventId maps to isolated key");
  }

  private static void reproduceBaselineCrossEventOverwrite(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l083-baseline-overwrite.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 6, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 8301;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 999);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(
          dao, P12AttendanceRouletteService.DEFAULT_EVENT_ID, true, 0L, 0L);
      P12AttendanceRouletteService.configureEventWindow(
          dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, true, 0L, 0L);

      for (int day = 1; day <= 3; day++) {
        Map<String, Object> spin =
            call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
        check(intVal(spin, "Result") == P12AttendanceRouletteService.RESULT_OK, "day " + day + " spin ok");
        if (day < 3) {
          clock.advanceDays(1);
        }
      }
      int before = dao.loadEventProgress(actorId, "continuous_attend");
      check(before == 3, "baseline continuous_attend before regular claim == 3");

      // Same-day Day 1 regular attendance overwrites hardcoded 'continuous_attend' from 3 to 1.
      Map<String, Object> regular =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTENDANCE);
      check(intVal(regular, "Result") == P12AttendanceRouletteService.RESULT_OK, "regular day1 ok");
      int afterRegularDay1 = dao.loadEventProgress(actorId, "continuous_attend");
      check(
          afterRegularDay1 == 1,
          "baseline bug reproduced: continuous_attend regressed from 3 to 1 (actual="
              + afterRegularDay1
              + ")");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyGuardedProgressKeyIsolation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l083-guarded-isolation.db");
    long nowMillis = Instant.parse("2026-06-03T10:00:00Z").toEpochMilli();
    int actorId = 8302;
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      dao.runAtomic(
          true,
          connection -> {
            L083_AttendanceProgressKeyGuard.syncEventProgressInTx(
                connection, actorId, P12AttendanceRouletteService.DEFAULT_EVENT_ID, 3, nowMillis);
            L083_AttendanceProgressKeyGuard.syncEventProgressInTx(
                connection, actorId, P12AttendanceRouletteService.REGULAR_EVENT_ID, 1, nowMillis);
            L083_AttendanceProgressKeyGuard.syncEventProgressInTx(
                connection, actorId, "SPRING_FESTIVAL", 2, nowMillis);
            return Boolean.TRUE;
          });

      int defaultProgress =
          dao.loadEventProgress(
              actorId,
              L083_AttendanceProgressKeyGuard.progressKeyForEvent(
                  P12AttendanceRouletteService.DEFAULT_EVENT_ID));
      int regularProgress =
          dao.loadEventProgress(
              actorId,
              L083_AttendanceProgressKeyGuard.progressKeyForEvent(
                  P12AttendanceRouletteService.REGULAR_EVENT_ID));
      int customProgress =
          dao.loadEventProgress(
              actorId, L083_AttendanceProgressKeyGuard.progressKeyForEvent("SPRING_FESTIVAL"));

      check(defaultProgress == 3, "guarded DEFAULT continuous_attend preserved at 3");
      check(regularProgress == 1, "guarded REGULAR_ATTENDANCE isolated at 1");
      check(customProgress == 2, "guarded SPRING_FESTIVAL isolated at 2");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyEnsureSchemaOnlyWhenActiveContract(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l083-ddl-guard.db");
    long nowMillis = Instant.parse("2026-06-10T10:00:00Z").toEpochMilli();
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. Unconfigured window -> rejects with zero DDL (both 3-arg and 2-arg overloads).
      assertGuardRejectsWithoutDdl(
          db, dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, nowMillis, "unconfigured");
      boolean rejected2Arg = false;
      try {
        L083_AttendanceProgressKeyGuard.ensureSchemaOnlyWhenActive(
            dao, P12AttendanceRouletteService.REGULAR_EVENT_ID);
      } catch (BusinessRejectionException expected) {
        rejected2Arg = true;
      }
      check(rejected2Arg, "2-arg ensureSchemaOnlyWhenActive rejects unconfigured event");
      assertAttendanceTablesAbsent(db, "2-arg unconfigured");

      // 2. Disabled window -> rejects with zero DDL.
      P12AttendanceRouletteService.configureEventWindow(
          dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, false, 0L, 0L);
      assertGuardRejectsWithoutDdl(
          db, dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, nowMillis, "disabled");

      // 3. Not-yet-started window -> rejects with zero DDL.
      P12AttendanceRouletteService.configureEventWindow(
          dao,
          P12AttendanceRouletteService.REGULAR_EVENT_ID,
          true,
          nowMillis + 60_000L,
          nowMillis + 120_000L);
      assertGuardRejectsWithoutDdl(
          db, dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, nowMillis, "not-yet-started");

      // 4. Expired window -> rejects with zero DDL.
      P12AttendanceRouletteService.configureEventWindow(
          dao,
          P12AttendanceRouletteService.REGULAR_EVENT_ID,
          true,
          nowMillis - 120_000L,
          nowMillis - 60_000L);
      assertGuardRejectsWithoutDdl(
          db, dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, nowMillis, "expired");

      // 5. Active window -> creates attendance tables.
      P12AttendanceRouletteService.configureEventWindow(
          dao,
          P12AttendanceRouletteService.REGULAR_EVENT_ID,
          true,
          nowMillis - 60_000L,
          nowMillis + 60_000L);
      L083_AttendanceProgressKeyGuard.ensureSchemaOnlyWhenActive(
          dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, nowMillis);
      check(
          scalarInt(
                  db,
                  "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette'")
              == 1,
          "active window creates p12_attendance_roulette");
      check(
          scalarInt(
                  db,
                  "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette_reward_log'")
              == 1,
          "active window creates p12_attendance_roulette_reward_log");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void assertGuardRejectsWithoutDdl(
      Database db, P12WaveStateDao dao, String eventId, long nowMillis, String phase)
      throws SQLException {
    boolean rejected = false;
    try {
      L083_AttendanceProgressKeyGuard.ensureSchemaOnlyWhenActive(dao, eventId, nowMillis);
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, phase + " throws BusinessRejectionException");
    assertAttendanceTablesAbsent(db, phase);
  }

  private static void assertAttendanceTablesAbsent(Database db, String phase) throws SQLException {
    check(
        scalarInt(
                db,
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette'")
            == 0,
        phase + " does not create p12_attendance_roulette");
    check(
        scalarInt(
                db,
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette_reward_log'")
            == 0,
        phase + " does not create p12_attendance_roulette_reward_log");
  }

  private static void verify32ThreadSameDayConcurrentRoulette(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l083-32thread-race.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 6, 15), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 8303;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 999);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);
      L083_AttendanceProgressKeyGuard.ensureSchemaOnlyWhenActive(
          dao, P12AttendanceRouletteService.DEFAULT_EVENT_ID, clock.millis());

      ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
      CountDownLatch ready = new CountDownLatch(CONCURRENT_THREADS);
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger dupCount = new AtomicInteger();
      try {
        List<Future<Void>> futures = new ArrayList<>();
        for (int i = 0; i < CONCURRENT_THREADS; i++) {
          futures.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    start.await();
                    Map<String, Object> result =
                        call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
                    int code = intVal(result, "Result");
                    if (code == P12AttendanceRouletteService.RESULT_OK) {
                      okCount.incrementAndGet();
                    } else if (code == P12AttendanceRouletteService.RESULT_ALREADY_ATTENDED_TODAY) {
                      dupCount.incrementAndGet();
                    }
                    return null;
                  }));
        }
        ready.await();
        start.countDown();
        for (Future<Void> future : futures) {
          future.get();
        }
      } finally {
        pool.shutdownNow();
      }

      check(okCount.get() == 1, "32-thread race grants exactly once (ok=" + okCount.get() + ")");
      check(
          dupCount.get() == CONCURRENT_THREADS - 1,
          "32-thread race rejects 31 duplicates (dup=" + dupCount.get() + ")");
      check(
          scalarInt(
                  db, "SELECT total_days FROM p12_attendance_roulette WHERE character_id=" + actorId)
              == 1,
          "32-thread race persists total_days=1");
      check(
          scalarInt(
                  db,
                  "SELECT continuous_days FROM p12_attendance_roulette WHERE character_id=" + actorId)
              == 1,
          "32-thread race persists continuous_days=1");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 1,
          "32-thread race persists single reward ledger row");
      check(
          dao.loadEventProgress(actorId, L083_AttendanceProgressKeyGuard.BASE_PROGRESS_KEY) == 1,
          "32-thread race records continuous_attend=1");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void seedStockTables(Database db, int actorId, int maxPossessionLimit)
      throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, level, gold, dia) "
              + "VALUES (" + actorId + ", 1, 'L083Hero', 60, 1000, 0)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
      st.execute(
          "CREATE TABLE inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("INSERT INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES (101, 'Event_Bind_EnhanceStone', 'MATERIAL', 99, "
              + maxPossessionLimit
              + ", 'RARE', 100.0)");
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l083-attendance-progress-key-");
    try {
      verifyProgressKeyNormalizationAndIsolation();
      reproduceBaselineCrossEventOverwrite(tempDir);
      verifyGuardedProgressKeyIsolation(tempDir);
      verifyEnsureSchemaOnlyWhenActiveContract(tempDir);
      verify32ThreadSameDayConcurrentRoulette(tempDir);
      System.out.println(
          "{\"l083AttendanceProgressKeyAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
