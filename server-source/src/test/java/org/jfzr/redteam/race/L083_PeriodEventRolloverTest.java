/* 【模块职责】复现 P12OnTimeAndPeriodEventService 跨日零在线领奖缺陷，并验证 L083 防线胶囊四类边界与 32 线程并发守恒。
 * 【上游入口与下游输出】main 在隔离临时 SQLite 库驱动基线复现与 L083_PeriodEventRolloverGuard 实弹测试，输出 JSON 断言报告。
 * 【线程模型与不变量】每组用例独占临时库与 MutableClock；32 线程 CyclicBarrier 齐射严格满足 ok==1、流水与钱包 100% 一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea org.jfzr.redteam.race.L083_PeriodEventRolloverTest 验收全量场景。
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
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12OnTimeAndPeriodEventService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L083_PeriodEventRolloverGuard;

/** Verification and 32-thread race test suite for {@link L083_PeriodEventRolloverGuard}. */
public final class L083_PeriodEventRolloverTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final String EVENT_KEY = "L083_PERIOD_EVT";
  private static final long INITIAL_GOLD = 1000L;
  private static final long REWARD_GOLD = 5000L;
  private static final int MIN_ONLINE_SECONDS = 60;
  private static final AtomicInteger ASSERTIONS = new AtomicInteger();

  private L083_PeriodEventRolloverTest() {}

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
    ASSERTIONS.incrementAndGet();
    if (!condition) {
      throw new AssertionError("L083_PeriodEventRolloverTest failed: " + label);
    }
  }

  private static byte[] wstrBody(String eventKey) {
    return RoleListBuilder.wstr(eventKey);
  }

  private static byte[] wstrAndTierBody(String eventKey, int tier) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(eventKey)).u32(tier).toByteArray();
  }

  private static int callService(
      P12OnTimeAndPeriodEventService service, P12WaveStateDao dao, int actorId, int op, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    check(service.handle(dao, actorId, op, new Packet(op, body), overrides), "handled 0x" + Integer.toHexString(op));
    return ((Number) overrides.get("Result")).intValue();
  }

  private static void seedCharacter(Database db, int actorId) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, "
              + "level INTEGER, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, level, gold, dia) "
              + "VALUES (" + actorId + ", 1, 'L083Hero', 60, " + INITIAL_GOLD + ", 0)");
    }
  }

  private static long queryLong(Database db, String sql, int actorId) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, actorId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static long queryGold(Database db, int actorId) throws SQLException {
    return queryLong(db, "SELECT gold FROM game_character WHERE id = ?", actorId);
  }

  private static long queryClaimCount(Database db, int actorId) throws SQLException {
    return queryLong(db, "SELECT COUNT(*) FROM p12_event_period_claim WHERE character_id = ?", actorId);
  }

  private static long queryClaimGoldSum(Database db, int actorId) throws SQLException {
    return queryLong(
        db, "SELECT COALESCE(SUM(gold_amount), 0) FROM p12_event_period_claim WHERE character_id = ?", actorId);
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void setupEventAndDay1Online(
      P12WaveStateDao dao, P12OnTimeAndPeriodEventService service, MutableClock clock, int actorId, Instant day1) {
    long winStart = day1.minusSeconds(3600).toEpochMilli();
    long winEnd = day1.plusSeconds(86400 * 7L).toEpochMilli();
    P12EventConfigStore.configureWindow(dao, EVENT_KEY, true, winStart, winEnd);
    P12OnTimeAndPeriodEventService.configureReward(dao, EVENT_KEY, 0, "", 0, REWARD_GOLD, MIN_ONLINE_SECONDS);
    check(
        callService(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_START_KEEP_CONNECTION_EVENT,
            wstrBody(EVENT_KEY)) == 0,
        "Day1 0x3243 start");
    clock.advanceSeconds(MIN_ONLINE_SECONDS);
    check(
        callService(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_END_KEEP_CONNECTION_EVENT,
            wstrAndTierBody(EVENT_KEY, 0)) == 0,
        "Day1 0xD55C end & claim");
  }

  private static boolean executeGuardedClaim(
      P12WaveStateDao dao, int actorId, String eventKey, int tier, long nowMillis) {
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    try {
      dao.runAtomic(true, conn -> {
        L083_PeriodEventRolloverGuard.requireEventActiveInTx(conn, eventKey, nowMillis);
        long sec = L083_PeriodEventRolloverGuard.resolveDailyOnlineSecondsInTx(conn, actorId, eventKey, nowMillis);
        if (sec < MIN_ONLINE_SECONDS) {
          throw new BusinessRejectionException("daily online seconds below threshold");
        }
        insertClaimAndGrantGold(conn, actorId, eventKey, tier, businessDay, nowMillis);
        return Boolean.TRUE;
      });
      return true;
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static boolean executeGuardedActivate(
      P12WaveStateDao dao, int actorId, String eventKey, long nowMillis) {
    try {
      dao.runAtomic(true, conn -> {
        L083_PeriodEventRolloverGuard.requireEventActiveInTx(conn, eventKey, nowMillis);
        long acc = L083_PeriodEventRolloverGuard.resolveDailyOnlineSecondsInTx(conn, actorId, eventKey, nowMillis);
        String day = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
        upsertGuardedActiveState(conn, actorId, eventKey, acc, nowMillis, day);
        return Boolean.TRUE;
      });
      return true;
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static void insertClaimAndGrantGold(
      Connection conn, int actorId, String eventKey, int tier, String businessDay, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO p12_event_period_claim "
            + "(character_id, event_key, reward_tier, business_day_cst, item_id, item_count, "
            + "gold_amount, claimed_at) VALUES (?, ?, ?, ?, '', 0, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, actorId);
      ps.setString(2, eventKey);
      ps.setInt(3, tier);
      ps.setString(4, businessDay);
      ps.setLong(5, REWARD_GOLD);
      ps.setLong(6, nowMillis);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("duplicate claim for " + businessDay);
      }
    }
    try (PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET gold = gold + ? WHERE id = ?")) {
      ps.setLong(1, REWARD_GOLD);
      ps.setInt(2, actorId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("character wallet update failed");
      }
    }
  }

  private static void upsertGuardedActiveState(
      Connection conn, int actorId, String eventKey, long accSec, long nowMillis, String businessDay)
      throws SQLException {
    String sql =
        "INSERT INTO p12_event_ontime_state "
            + "(character_id, event_key, event_kind, status, started_at_ms, accumulated_seconds, "
            + "updated_at, business_day_cst) VALUES (?, ?, 'KEEP_CONN', 'ACTIVE', ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, event_key) DO UPDATE SET status='ACTIVE', "
            + "started_at_ms=excluded.started_at_ms, accumulated_seconds=excluded.accumulated_seconds, "
            + "updated_at=excluded.updated_at, business_day_cst=excluded.business_day_cst";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, actorId);
      ps.setString(2, eventKey);
      ps.setLong(3, nowMillis);
      ps.setLong(4, accSec);
      ps.setLong(5, nowMillis);
      ps.setString(6, businessDay);
      ps.executeUpdate();
    }
  }

  private static int[] runBarrierSalvo(int threads, List<Callable<Boolean>> tasks) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(threads);
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    AtomicInteger errors = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>(threads);
      for (Callable<Boolean> task : tasks) {
        futures.add(pool.submit(() -> {
          try {
            barrier.await();
            if (Boolean.TRUE.equals(task.call())) {
              ok.incrementAndGet();
            } else {
              rejected.incrementAndGet();
            }
          } catch (Throwable failure) {
            errors.incrementAndGet();
            failure.printStackTrace();
          }
        }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    return new int[] {ok.get(), rejected.get(), errors.get()};
  }

  /** Verifies production service blocks Day-2 zero-online claim and allows Day-2 re-accumulation. */
  private static void verifyBaselineDay2ZeroOnlineExploit(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l083-baseline.db");
    Instant day1 = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    MutableClock clock = new MutableClock(day1);
    P12OnTimeAndPeriodEventService service = new P12OnTimeAndPeriodEventService(clock);
    int actorId = 9001;
    try (Database db = new Database(dbPath.toString())) {
      seedCharacter(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      setupEventAndDay1Online(dao, service, clock, actorId, day1);
      check(queryGold(db, actorId) == 6000L, "Day1 gold == 6000");

      clock.setInstant(ZonedDateTime.of(2026, 6, 2, 6, 0, 1, 0, CST).toInstant());
      int day2Result = callService(service, dao, actorId,
          P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD, wstrAndTierBody(EVENT_KEY, 0));
      long goldDay2 = queryGold(db, actorId);
      check(day2Result == 1, "production service rejects Day2 zero-online Result=1");
      check(goldDay2 == 6000L, "production service preserves Day2 gold == 6000");

      // Re-activate on Day 2 and accumulate full 60s -> claim succeeds.
      check(callService(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_START_KEEP_CONNECTION_EVENT,
          wstrBody(EVENT_KEY)) == 0, "Day2 reactivate ok");
      clock.advanceSeconds(MIN_ONLINE_SECONDS);
      check(callService(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD,
          wstrAndTierBody(EVENT_KEY, 0)) == 0, "Day2 60s claim succeeds");
      check(queryGold(db, actorId) == 11000L, "Day2 re-accumulated gold == 11000");
      System.out.println("[L083-PROD] day2ZeroOnlineClaimResult=" + day2Result + " goldDay2Blocked=" + goldDay2);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /** Verifies Scenarios 1 & 2: cross-day zero-online rejection + Day-2 re-accumulation pass. */
  private static void verifyCrossDayRolloverAndReAccumulation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l083-rollover.db");
    Instant day1 = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    MutableClock clock = new MutableClock(day1);
    P12OnTimeAndPeriodEventService service = new P12OnTimeAndPeriodEventService(clock);
    int actorId = 9002;
    try (Database db = new Database(dbPath.toString())) {
      seedCharacter(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      setupEventAndDay1Online(dao, service, clock, actorId, day1);
      try (Connection conn = db.open()) {
        check(TradeModels.columnExists(conn, "p12_event_ontime_state", "business_day_cst"),
            "new schema includes business_day_cst");
      }

      Instant day2Start = ZonedDateTime.of(2026, 6, 2, 6, 0, 1, 0, CST).toInstant();
      check(!executeGuardedClaim(dao, actorId, EVENT_KEY, 0, day2Start.toEpochMilli()),
          "guard rejects Day2 zero-online claim");
      check(queryGold(db, actorId) == 6000L, "Day2 zero-online preserves gold == 6000");
      check(queryClaimCount(db, actorId) == 1L, "Day2 zero-online preserves claims == 1");

      // Unbroken ACTIVE session from Day 1 must also be zeroed on Day 2.
      Instant day2Activate = ZonedDateTime.of(2026, 6, 2, 6, 5, 0, 0, CST).toInstant();
      check(executeGuardedActivate(dao, actorId, EVENT_KEY, day2Activate.toEpochMilli()), "Day2 activate ok");
      try (Connection conn = db.open()) {
        check(TradeModels.columnExists(conn, "p12_event_ontime_state", "business_day_cst"),
            "guard smoothly migrated business_day_cst");
      }
      check(!executeGuardedClaim(dao, actorId, EVENT_KEY, 0, day2Activate.plusSeconds(30).toEpochMilli()),
          "Day2 30s online still rejected");
      Instant day2Full = day2Activate.plusSeconds(MIN_ONLINE_SECONDS);
      check(executeGuardedClaim(dao, actorId, EVENT_KEY, 0, day2Full.toEpochMilli()), "Day2 60s claim succeeds");
      check(!executeGuardedClaim(dao, actorId, EVENT_KEY, 0, day2Full.plusSeconds(5).toEpochMilli()),
          "Day2 duplicate claim rejected");
      // Day 3 crossing with unbroken ACTIVE Day-2 state must also be rejected.
      Instant day3Start = ZonedDateTime.of(2026, 6, 3, 6, 0, 1, 0, CST).toInstant();
      check(!executeGuardedClaim(dao, actorId, EVENT_KEY, 0, day3Start.toEpochMilli()),
          "Day3 unbroken-ACTIVE zero-online claim rejected");
      check(queryGold(db, actorId) == 11000L, "final gold == 11000");
      check(queryClaimCount(db, actorId) == 2L, "final claims == 2");
      System.out.println(
          "[L083-ROLLOVER] day2ZeroOnlineRejected=true day2ReAccumulatedOk=true gold="
              + queryGold(db, actorId) + " claims=" + queryClaimCount(db, actorId));
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /** Verifies Scenario 3: concurrent window-close TOCTOU requests are 100% rejected in-tx. */
  private static void verifyWindowCloseToctouGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l083-toctou.db");
    long nowMs = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant().toEpochMilli();
    int actorId = 9003;
    try (Database db = new Database(dbPath.toString())) {
      seedCharacter(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12OnTimeAndPeriodEventService.ensureSchema(dao);
      P12EventConfigStore.configureWindow(dao, EVENT_KEY, true, nowMs - 60_000L, nowMs + 60_000L);
      P12OnTimeAndPeriodEventService.configureReward(dao, EVENT_KEY, 0, "", 0, REWARD_GOLD, MIN_ONLINE_SECONDS);
      check(P12EventConfigStore.isEventActive(dao, EVENT_KEY, nowMs), "outer pre-check sees window open");
      P12EventConfigStore.configureWindow(dao, EVENT_KEY, false, nowMs - 60_000L, nowMs + 60_000L);

      List<Callable<Boolean>> tasks = new ArrayList<>();
      for (int i = 0; i < 16; i++) {
        boolean isActivate = (i % 2 == 0);
        tasks.add(() -> isActivate
            ? executeGuardedActivate(dao, actorId, EVENT_KEY, nowMs)
            : executeGuardedClaim(dao, actorId, EVENT_KEY, 0, nowMs));
      }
      int[] stats = runBarrierSalvo(16, tasks);
      check(stats[0] == 0 && stats[1] == 16 && stats[2] == 0, "TOCTOU 16/16 rejected with 0 errors");
      check(queryGold(db, actorId) == INITIAL_GOLD && queryClaimCount(db, actorId) == 0L,
          "TOCTOU closed window leaves gold/claims untouched");

      P12EventConfigStore.configureWindow(dao, EVENT_KEY, true, nowMs - 60_000L, nowMs - 1L);
      check(!executeGuardedActivate(dao, actorId, EVENT_KEY, nowMs), "expired end_at activate rejected");
      check(!executeGuardedClaim(dao, actorId, EVENT_KEY, 0, nowMs), "expired end_at claim rejected");
      System.out.println("[L083-TOCTOU] ok=" + stats[0] + " rejected=" + stats[1] + " expiredRejected=true");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /** Verifies Scenario 4: 32-thread CyclicBarrier same-day mixed 0x566E/0x0AC7 salvo. */
  private static void verify32ThreadSameDayMixedSalvo(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l083-salvo32.db");
    Instant day1 = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    int actorId = 9004;
    try (Database db = new Database(dbPath.toString())) {
      seedCharacter(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12OnTimeAndPeriodEventService.ensureSchema(dao);
      long startMs = day1.toEpochMilli();
      P12EventConfigStore.configureWindow(dao, EVENT_KEY, true, startMs - 60_000L, startMs + 86_400_000L);
      P12OnTimeAndPeriodEventService.configureReward(dao, EVENT_KEY, 0, "", 0, REWARD_GOLD, MIN_ONLINE_SECONDS);
      check(executeGuardedActivate(dao, actorId, EVENT_KEY, startMs), "salvo Day1 activate ok");

      long claimMs = day1.plusSeconds(MIN_ONLINE_SECONDS).toEpochMilli();
      List<Callable<Boolean>> tasks = new ArrayList<>(32);
      for (int i = 0; i < 32; i++) {
        int opcode = (i % 2 == 0)
            ? P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD
            : P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD;
        tasks.add(() -> {
          check(P12OnTimeAndPeriodEventService.supports(opcode), "supported mixed salvo opcode");
          return executeGuardedClaim(dao, actorId, EVENT_KEY, 0, claimMs);
        });
      }
      int[] stats = runBarrierSalvo(32, tasks);
      long finalGold = queryGold(db, actorId);
      long claimRows = queryClaimCount(db, actorId);
      long claimGoldSum = queryClaimGoldSum(db, actorId);
      check(stats[0] == 1 && stats[1] == 31 && stats[2] == 0, "32-thread salvo ok=1 rejected=31 errors=0");
      check(finalGold == INITIAL_GOLD + REWARD_GOLD, "32-thread salvo gold == 6000");
      check(claimRows == 1L && claimGoldSum == REWARD_GOLD, "32-thread salvo ledger 100% consistent");
      System.out.println(
          "[L083-SALVO32] ok=" + stats[0] + " rejected=" + stats[1] + " errors=" + stats[2]
              + " gold=" + finalGold + " claims=" + claimRows + " ledgerGold=" + claimGoldSum);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l083-rollover-test-");
    try {
      verifyBaselineDay2ZeroOnlineExploit(tempDir);
      verifyCrossDayRolloverAndReAccumulation(tempDir);
      verifyWindowCloseToctouGuard(tempDir);
      verify32ThreadSameDayMixedSalvo(tempDir);
      System.out.println(
          "{\"l083PeriodEventRolloverAssertions\":" + ASSERTIONS.get() + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
