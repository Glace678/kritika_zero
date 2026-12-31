/* 【模块职责】验证 L010 按业务日分片、断线暂停、宕机孤儿恢复、06:00 CST 跨日清零及并发双线程零双花。
 * 【上游入口与下游输出】main 在隔离临时 SQLite 库驱动 L010OnTimeSessionGuard 与 L010ExpansionRouter_PR1002，输出断言总数。
 * 【线程模型与不变量】每组测试独占临时库与可控时钟/单调时钟；并发测试用 CyclicBarrier 同步双线程冲刺校验严格幂等。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea org.jfzr.expansion.l010.L010OnTimeLifecycleTest 验证全链路。
 */

package org.jfzr.expansion.l010;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l010.L010OnTimeSessionGuard.DailyOnTimeState;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12OnTimeAndPeriodEventService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/** Lifecycle, crash-recovery, cross-day boundary, and concurrency tests for L010 on-time guard. */
public final class L010OnTimeLifecycleTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final long NANOS_PER_SEC = 1_000_000_000L;
  private static int assertions;

  private L010OnTimeLifecycleTest() {}

  private static final class MutableClock extends Clock {
    private Instant current;

    private MutableClock(Instant initial) {
      this.current = initial;
    }

    private void advanceSeconds(long seconds) {
      this.current = this.current.plusSeconds(seconds);
    }

    private void setInstant(Instant next) {
      this.current = next;
    }

    @Override
    public ZoneId getZone() {
      return CST;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current;
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L010OnTimeLifecycleTest failed: " + label);
    }
  }

  private static byte[] wstrBody(String eventKey) {
    return RoleListBuilder.wstr(eventKey);
  }

  private static byte[] wstrAndTierBody(String eventKey, int tier) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(eventKey)).u32(tier).toByteArray();
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static Map<String, Object> call(
      L010ExpansionRouter_PR1002 router,
      P12WaveStateDao dao,
      int actorId,
      String sessionToken,
      int opcode,
      byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled = router.handleP12(dao, actorId, sessionToken, opcode, new Packet(opcode, body), overrides);
    check(handled, "opcode handled: 0x" + Integer.toHexString(opcode));
    return overrides;
  }

  private static long queryGold(Database db, int actorId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, actorId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static long queryItemCount(Database db, int actorId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, actorId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int queryClaimCount(Database db, int actorId, String eventKey, String day) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM l010_period_event_claim "
                + "WHERE scope_key = ? AND event_key = ? AND business_day_cst = ?")) {
      ps.setString(1, "CHR:" + actorId);
      ps.setString(2, eventKey);
      ps.setString(3, day);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void seedStockTables(Database db, int actorId) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, level, gold, dia) "
              + "VALUES (" + actorId + ", 1, 'L010Hero', 60, 1000, 0)");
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
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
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
          "INSERT INTO ItemInfo VALUES (101, 'Event_OnTime_Box', 'MATERIAL', 99, 99, 'RARE', 100.0)");
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  /**
   * Case 1: Activate -> disconnect for 10800s (3h) -> reconnect.
   * Verifies both immediate disconnect (0s online -> strictly 0s after 3h offline) and
   * 1800s online -> disconnect -> 10800s offline -> reconnect -> resumes smoothly from 1800s.
   */
  private static void verifyDisconnectPauseAndReconnectResume(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l010-disconnect.db");
    Instant start = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    MutableClock clock = new MutableClock(start);
    AtomicLong mono = new AtomicLong(100_000_000_000L);
    L010OnTimeSessionGuard guard = new L010OnTimeSessionGuard(clock, mono::get);
    L010ExpansionRouter_PR1002 router = new L010ExpansionRouter_PR1002(guard);
    int actorId = 9101;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long winStart = start.minusSeconds(3600).toEpochMilli();
      long winEnd = start.plusSeconds(86400 * 7L).toEpochMilli();
      P12EventConfigStore.configureWindow(dao, "EVT_ZERO_OFF", true, winStart, winEnd);
      P12EventConfigStore.configureWindow(dao, "EVT_RESUME", true, winStart, winEnd);
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_ZERO_OFF", 0, "Event_OnTime_Box", 1, 500L, 60);

      // 1a. Activate -> immediate disconnect -> 3h (10800s) offline -> reconnect => strictly 0s.
      check(intVal(call(router, dao, actorId, "sess-1",
          P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody("EVT_ZERO_OFF")), "Result") == 0,
          "activate EVT_ZERO_OFF");
      check(guard.handleDisconnect(dao, actorId, "sess-1") == 1, "disconnect paused 1 row");
      clock.advanceSeconds(10_800L);
      mono.addAndGet(10_800L * NANOS_PER_SEC);
      guard.handleConnect(dao, actorId, "sess-2");
      long secAfter3hOffline = guard.loadEffectiveOnlineSecondsReadOnly(dao, actorId, "EVT_ZERO_OFF", "sess-2");
      check(secAfter3hOffline == 0L, "immediate disconnect + 3h offline yields strictly 0s");
      check(intVal(call(router, dao, actorId, "sess-2",
          P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD, wstrAndTierBody("EVT_ZERO_OFF", 0)), "Result") == 1,
          "reward rejected at 0s after 3h offline");

      // 1b. Activate -> 1800s online -> disconnect -> 10800s offline -> reconnect -> +60s online => 1860s.
      check(intVal(call(router, dao, actorId, "sess-2",
          P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody("EVT_RESUME")), "Result") == 0,
          "activate EVT_RESUME");
      clock.advanceSeconds(1800L);
      mono.addAndGet(1800L * NANOS_PER_SEC);
      check(guard.handleDisconnect(dao, actorId, "sess-2") >= 1, "disconnect settled EVT_RESUME");
      DailyOnTimeState paused = guard.loadTodayStateReadOnly(dao, actorId, "EVT_RESUME");
      check(paused != null && "PAUSED".equals(paused.status()) && paused.accumulatedSeconds() == 1800L,
          "paused state holds exact 1800s");

      clock.advanceSeconds(10_800L);
      mono.addAndGet(10_800L * NANOS_PER_SEC);
      guard.handleConnect(dao, actorId, "sess-3");
      check(guard.loadEffectiveOnlineSecondsReadOnly(dao, actorId, "EVT_RESUME", "sess-3") == 1800L,
          "right after reconnect effective online seconds == 1800");
      clock.advanceSeconds(60L);
      mono.addAndGet(60L * NANOS_PER_SEC);
      check(guard.loadEffectiveOnlineSecondsReadOnly(dao, actorId, "EVT_RESUME", "sess-3") == 1860L,
          "60s after reconnect effective online seconds == 1860");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /**
   * Case 2: Server crash leaves stale ACTIVE row with old session_token.
   * Reconnecting with a new session_token after JVM restart (new monotonic clock origin) must
   * cap at updated_at, transition to PAUSED, and count 0 downtime/offline seconds.
   */
  private static void verifyCrashOrphanRecovery(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l010-crash.db");
    Instant start = ZonedDateTime.of(2026, 6, 1, 11, 0, 0, 0, CST).toInstant();
    MutableClock clock = new MutableClock(start);
    AtomicLong mono = new AtomicLong(500_000_000_000L);
    L010OnTimeSessionGuard guard = new L010OnTimeSessionGuard(clock, mono::get);
    L010ExpansionRouter_PR1002 router = new L010ExpansionRouter_PR1002(guard);
    int actorId = 9102;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long winStart = start.minusSeconds(3600).toEpochMilli();
      long winEnd = start.plusSeconds(86400 * 7L).toEpochMilli();
      P12EventConfigStore.configureWindow(dao, "EVT_CRASH", true, winStart, winEnd);
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_CRASH", 0, "Event_OnTime_Box", 1, 500L, 600);

      // Accumulate 300s cleanly, disconnect, reconnect so row is ACTIVE with acc=300 under old session.
      call(router, dao, actorId, "sess-before-crash-1",
          P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody("EVT_CRASH"));
      clock.advanceSeconds(300L);
      mono.addAndGet(300L * NANOS_PER_SEC);
      guard.handleDisconnect(dao, actorId, "sess-before-crash-1");
      guard.handleConnect(dao, actorId, "sess-before-crash-2");

      // Simulate hard crash: NO onDisconnect! 7200s wall time elapses and monotonic clock resets.
      clock.advanceSeconds(7200L);
      mono.set(9_000_000_000L); // arbitrary new JVM nanoTime origin

      guard.handleConnect(dao, actorId, "sess-after-restart");
      DailyOnTimeState recovered = guard.loadTodayStateReadOnly(dao, actorId, "EVT_CRASH");
      check(recovered != null && "PAUSED".equals(recovered.status()),
          "crash orphan transitioned to PAUSED");
      check(recovered != null && recovered.startedMonoNs() == 0L && recovered.accumulatedSeconds() == 300L,
          "crash orphan kept 300s and added 0 downtime seconds");
      check(guard.loadEffectiveOnlineSecondsReadOnly(dao, actorId, "EVT_CRASH", "sess-after-restart") == 300L,
          "effective seconds after crash recovery == 300");
      check(intVal(call(router, dao, actorId, "sess-after-restart",
          P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD, wstrAndTierBody("EVT_CRASH", 0)), "Result") == 1,
          "600s reward rejected when only 300s real online before crash");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /**
   * Case 3: Cross-day 05:59:59 -> 06:00:00 CST boundary.
   * Day 1 accumulates 10800s (180m) and claims reward at 05:59:59 CST.
   * Advancing 1s to 06:00:00 CST resets today's duration to 0 and rejects 0s claim 100%.
   * Also verifies 86400s single-day clamp and 0x78AA / 0xD55C / 0x0ABE / 0x920A.
   */
  private static void verifyCrossDayBoundaryAndDailyCap(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l010-crossday.db");
    Instant day1Start = ZonedDateTime.of(2026, 6, 2, 2, 59, 59, 0, CST).toInstant();
    MutableClock clock = new MutableClock(day1Start);
    AtomicLong mono = new AtomicLong(10_000_000_000L);
    L010OnTimeSessionGuard guard = new L010OnTimeSessionGuard(clock, mono::get);
    L010ExpansionRouter_PR1002 router = new L010ExpansionRouter_PR1002(guard);
    int actorId = 9103;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long winStart = day1Start.minusSeconds(86400).toEpochMilli();
      long winEnd = day1Start.plusSeconds(86400 * 7L).toEpochMilli();
      P12EventConfigStore.configureWindow(dao, "EVT_180M", true, winStart, winEnd);
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_180M", 0, "Event_OnTime_Box", 1, 1000L, 10_800);

      // Day 1 (business day 2026-06-01): activate at 02:59:59 CST, stay online 180m until 05:59:59 CST.
      check("2026-06-01".equals(guard.currentBusinessDay()), "02:59:59 CST belongs to 2026-06-01");
      call(router, dao, actorId, "sess-d1",
          P12OnTimeAndPeriodEventService.OP_START_KEEP_CONNECTION_EVENT, wstrBody("EVT_180M"));
      clock.advanceSeconds(10_800L); // 2026-06-02 05:59:59 CST
      mono.addAndGet(10_800L * NANOS_PER_SEC);
      check("2026-06-01".equals(guard.currentBusinessDay()), "05:59:59 CST still belongs to 2026-06-01");

      Map<String, Object> day1Claim = call(router, dao, actorId, "sess-d1",
          P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD, wstrAndTierBody("EVT_180M", 0));
      check(intVal(day1Claim, "Result") == 0, "day 1 claim at 05:59:59 CST succeeded");
      check(queryGold(db, actorId) == 2000L, "day 1 gold +1000");
      check(queryItemCount(db, actorId, "Event_OnTime_Box") == 1L, "day 1 item +1");

      // Advance 1 second -> 06:00:00 CST (business day 2026-06-02).
      clock.advanceSeconds(1L);
      mono.addAndGet(NANOS_PER_SEC);
      check("2026-06-02".equals(guard.currentBusinessDay()), "06:00:00 CST switches to 2026-06-02");
      check(guard.loadEffectiveOnlineSecondsReadOnly(dao, actorId, "EVT_180M", "sess-d1") == 0L,
          "day 2 effective online seconds reset to 0");

      // 0s claim on Day 2 MUST be rejected!
      Map<String, Object> day2ZeroClaim = call(router, dao, actorId, "sess-d1",
          P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD, wstrAndTierBody("EVT_180M", 0));
      check(intVal(day2ZeroClaim, "Result") == 1, "day 2 0s claim rejected");
      check(queryGold(db, actorId) == 2000L, "day 2 rejected claim did not change gold");
      check(queryItemCount(db, actorId, "Event_OnTime_Box") == 1L, "day 2 rejected claim did not change items");

      // 0x78AA returns empty on day 2 until re-activated on day 2.
      Map<String, Object> queryDay2 = call(router, dao, actorId, "sess-d1",
          P12OnTimeAndPeriodEventService.OP_REQUEST_ONTIME_EVENT, new byte[0]);
      check(((List<?>) queryDay2.get("RegistOnTimeEvent")).isEmpty(), "day 2 0x78AA empty before activation");

      // Re-activate on day 2 and verify 86400s clamp.
      call(router, dao, actorId, "sess-d2",
          P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody("EVT_180M"));
      mono.addAndGet(200_000L * NANOS_PER_SEC); // way above 86400s while still in same business day
      check(guard.loadEffectiveOnlineSecondsReadOnly(dao, actorId, "EVT_180M", "sess-d2") == 86_400L,
          "single-day online seconds clamped to 86400");

      // 0xD55C endKeepConnection settles to 86400 and grants day 2 reward once.
      Map<String, Object> endKeep = call(router, dao, actorId, "sess-d2",
          P12OnTimeAndPeriodEventService.OP_END_KEEP_CONNECTION_EVENT, wstrAndTierBody("EVT_180M", 0));
      check(intVal(endKeep, "Result") == 0, "day 2 0xD55C succeeded");
      check(queryGold(db, actorId) == 3000L, "day 2 0xD55C granted +1000 gold");
      check(guard.loadTodayStateReadOnly(dao, actorId, "EVT_180M").accumulatedSeconds() == 86_400L,
          "persisted accumulated_seconds clamped at 86400");

      // 0x920A remove effective event returns EventId.
      Map<String, Object> removeEff = call(router, dao, actorId, "sess-d2",
          P12OnTimeAndPeriodEventService.OP_REMOVE_EFFECTIVE_EVENT, wstrBody("EVT_180M"));
      check(intVal(removeEff, "Result") == 0 && "EVT_180M".equals(removeEff.get("EventId")),
          "0x920A removed today's row with EventId");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /**
   * Case 4: Two concurrent threads racing at the exact 06:00:00 CST cross-day boundary to claim
   * the same reward must be 100% idempotent with zero double-spend.
   */
  private static void verifyConcurrentCrossDayRushIdempotency(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l010-concurrent.db");
    Instant boundary = ZonedDateTime.of(2026, 6, 2, 6, 0, 0, 0, CST).toInstant();
    MutableClock clock = new MutableClock(boundary);
    AtomicLong mono = new AtomicLong(50_000_000_000L);
    L010OnTimeSessionGuard guard = new L010OnTimeSessionGuard(clock, mono::get);
    L010ExpansionRouter_PR1002 router = new L010ExpansionRouter_PR1002(guard);
    int actorId = 9104;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long winStart = boundary.minusSeconds(86400).toEpochMilli();
      long winEnd = boundary.plusSeconds(86400 * 7L).toEpochMilli();
      P12EventConfigStore.configureWindow(dao, "EVT_RUSH", true, winStart, winEnd);
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_RUSH", 0, "Event_OnTime_Box", 2, 777L, 60);

      // Activate at 06:00:00 CST and accumulate 60s so claim is eligible.
      call(router, dao, actorId, "sess-rush",
          P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody("EVT_RUSH"));
      clock.advanceSeconds(60L);
      mono.addAndGet(60L * NANOS_PER_SEC);

      CyclicBarrier barrier = new CyclicBarrier(2);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        Future<Integer> t1 = pool.submit(() -> {
          barrier.await();
          Map<String, Object> res = call(router, dao, actorId, "sess-rush",
              P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD, wstrAndTierBody("EVT_RUSH", 0));
          return intVal(res, "Result");
        });
        Future<Integer> t2 = pool.submit(() -> {
          barrier.await();
          Map<String, Object> res = call(router, dao, actorId, "sess-rush",
              P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD, wstrAndTierBody("EVT_RUSH", 0));
          return intVal(res, "Result");
        });
        int r1 = t1.get();
        int r2 = t2.get();
        int okCount = (r1 == 0 ? 1 : 0) + (r2 == 0 ? 1 : 0);
        int rejCount = (r1 == 1 ? 1 : 0) + (r2 == 1 ? 1 : 0);
        check(okCount == 1 && rejCount == 1,
            "concurrent rush yields strictly 1 ok and 1 rejected (got " + r1 + ", " + r2 + ")");
      } finally {
        pool.shutdownNow();
      }
      check(queryGold(db, actorId) == 1777L, "concurrent rush granted gold strictly once");
      check(queryItemCount(db, actorId, "Event_OnTime_Box") == 2L, "concurrent rush granted items strictly once");
      check(queryClaimCount(db, actorId, "EVT_RUSH", "2026-06-02") == 1,
          "l010_period_event_claim has strictly 1 row for 2026-06-02");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l010-ontime-test-");
    try {
      verifyDisconnectPauseAndReconnectResume(tempDir);
      verifyCrashOrphanRecovery(tempDir);
      verifyCrossDayBoundaryAndDailyCap(tempDir);
      verifyConcurrentCrossDayRushIdempotency(tempDir);
      System.out.println("L010OnTimeLifecycleTest PASS (" + assertions + " assertions)");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
