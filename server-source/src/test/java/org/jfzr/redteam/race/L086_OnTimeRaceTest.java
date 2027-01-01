/* 【模块职责】实时复现 P12OnTimeAndPeriodEventService 并发滞后时钟放大与移除跨日领奖绕过，并验证 L086_OnTimeStateGuard 100% 拦截。
 * 【上游入口与下游输出】main 在独立临时 SQLite 库上驱动真实服务与守卫胶囊，输出 P3c/P3a/P3b 与边界探针 JSON 证据。
 * 【线程模型与不变量】并发探针使用 CountDownLatch 精确编排交错时序与 32 线程并发压测，退出前清理临时库文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】次日完成 P12OnTimeAndPeriodEventService 一行接线后，将 P3c/P3a 漏洞复现基线断言翻转为拦截断言。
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12OnTimeAndPeriodEventService;
import org.jfzr.feature.P12OnTimeAndPeriodEventService.OnTimeState;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L086_OnTimeStateGuard;
import org.jfzr.redteam.guards.L086_OnTimeStateGuard.ActivationResolution;
import org.jfzr.redteam.guards.L086_OnTimeStateGuard.DisconnectPauseResolution;

/** Live concurrency PoC and guard verification suite for L086 OnTime state machine vulnerabilities. */
public final class L086_OnTimeRaceTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static int assertions;

  private L086_OnTimeRaceTest() {}

  private static final class CoordinatedClock extends Clock {
    private final AtomicReference<Instant> current;
    private volatile Thread pausedThread;
    private volatile CountDownLatch sampledLatch;
    private volatile CountDownLatch releaseLatch;

    private CoordinatedClock(Instant initial) {
      this.current = new AtomicReference<>(initial);
    }

    private void setInstant(Instant next) {
      this.current.set(next);
    }

    private void advanceSeconds(long seconds) {
      this.current.updateAndGet(now -> now.plusSeconds(seconds));
    }

    private void armInterleaving(Thread target, CountDownLatch sampled, CountDownLatch release) {
      this.sampledLatch = sampled;
      this.releaseLatch = release;
      this.pausedThread = target;
    }

    private void clearInterleaving() {
      this.pausedThread = null;
      this.sampledLatch = null;
      this.releaseLatch = null;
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
      Instant snapshot = current.get();
      if (Thread.currentThread() == pausedThread) {
        CountDownLatch sampled = sampledLatch;
        CountDownLatch release = releaseLatch;
        clearInterleaving();
        if (sampled != null) {
          sampled.countDown();
        }
        if (release != null) {
          try {
            if (!release.await(10, TimeUnit.SECONDS)) {
              throw new IllegalStateException("Timed out waiting for concurrent interleaving");
            }
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during interleaving", interrupted);
          }
        }
      }
      return snapshot;
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L086_OnTimeRaceTest failed: " + message);
    }
  }

  private static byte[] wstrBody(String eventKey) {
    return RoleListBuilder.wstr(eventKey);
  }

  private static byte[] wstrAndTierBody(String eventKey, int tier) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(eventKey)).u32(tier).toByteArray();
  }

  private static Map<String, Object> call(
      P12OnTimeAndPeriodEventService service,
      P12WaveStateDao dao,
      int actorId,
      int opcode,
      byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled = service.handle(dao, actorId, opcode, new Packet(opcode, body), overrides);
    check(handled, "opcode handled: 0x" + Integer.toHexString(opcode));
    return overrides;
  }

  private static int resultOf(Map<String, Object> map) {
    return ((Number) map.get("Result")).intValue();
  }

  private static void seedCharacterTable(Database db, int actorId, long initialGold) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, level, gold, dia) "
              + "VALUES (" + actorId + ", 1, 'L086Hero', 60, " + initialGold + ", 0)");
    }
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

  private static int queryClaimRows(Database db, int actorId, String eventKey) throws SQLException {
    String sql = "SELECT COUNT(*) FROM p12_event_period_claim WHERE character_id = ? AND event_key = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, actorId);
      ps.setString(2, eventKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  /** P3c: Live stale-clock amplification on current service vs strict <=5s bound in guard. */
  private static void verifyProbeP3cStaleClockAmplification(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-p3c.db");
    Instant t0 = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    Instant t1 = t0.plusSeconds(5);
    CoordinatedClock clock = new CoordinatedClock(t0);
    P12OnTimeAndPeriodEventService service = new P12OnTimeAndPeriodEventService(clock);
    int actorId = 9001;
    String eventKey = "EVT_L086_P3C";

    try (Database db = new Database(dbPath.toString())) {
      seedCharacterTable(db, actorId, 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(
          dao, eventKey, true, t0.minusSeconds(3600).toEpochMilli(), t0.plusSeconds(86400 * 7L).toEpochMilli());
      P12OnTimeAndPeriodEventService.configureReward(dao, eventKey, 0, "", 0, 500L, 60);

      // Step 1: Initial activation at T0.
      check(
          resultOf(call(service, dao, actorId,
              P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody(eventKey))) == 0,
          "P3c initial activate ok");

      // Step 2: Thread A samples stale clock T0 outside runAtomic, then pauses before write lock.
      CountDownLatch sampledAtT0 = new CountDownLatch(1);
      CountDownLatch endedAtT1 = new CountDownLatch(1);
      AtomicReference<Throwable> workerError = new AtomicReference<>();
      Thread staleActivateThread =
          new Thread(
              () -> {
                try {
                  int res =
                      resultOf(
                          call(
                              service,
                              dao,
                              actorId,
                              P12OnTimeAndPeriodEventService.OP_START_KEEP_CONNECTION_EVENT,
                              wstrBody(eventKey)));
                  check(res == 0, "P3c stale activate thread Result=0");
                } catch (Throwable failure) {
                  workerError.set(failure);
                }
              },
              "l086-stale-activate");
      clock.armInterleaving(staleActivateThread, sampledAtT0, endedAtT1);
      staleActivateThread.start();
      check(sampledAtT0.await(10, TimeUnit.SECONDS), "P3c stale thread sampled T0");

      // Step 3: Wall clock advances 5s to T1; endKeepConnection settles 5s -> PAUSED.
      clock.setInstant(t1);
      check(
          resultOf(call(service, dao, actorId,
              P12OnTimeAndPeriodEventService.OP_END_KEEP_CONNECTION_EVENT,
              wstrAndTierBody(eventKey, 0))) == 0,
          "P3c first endKeepConnection at T1 ok");
      OnTimeState stateAfterFirstEnd = service.loadStateReadOnly(dao, actorId, eventKey);
      check(
          stateAfterFirstEnd != null
              && "PAUSED".equals(stateAfterFirstEnd.status())
              && stateAfterFirstEnd.accumulatedSeconds() == 5L,
          "P3c state after first end is PAUSED with 5s");

      // Step 4: Release stale activate thread -> writes started_at_ms=T0 over PAUSED(acc=5).
      endedAtT1.countDown();
      staleActivateThread.join(10_000L);
      check(workerError.get() == null, "P3c stale thread completed without error");

      // Step 5: Second endKeepConnection at same wall clock T1 must NOT amplify 5s into 10s.
      check(
          resultOf(call(service, dao, actorId,
              P12OnTimeAndPeriodEventService.OP_END_KEEP_CONNECTION_EVENT,
              wstrAndTierBody(eventKey, 0))) == 0,
          "P3c second endKeepConnection at T1 ok");
      OnTimeState stateAfterSecondEnd = service.loadStateReadOnly(dao, actorId, eventKey);
      long wallElapsedSec = t1.getEpochSecond() - t0.getEpochSecond();
      long accAfterStale = stateAfterSecondEnd == null ? -1L : stateAfterSecondEnd.accumulatedSeconds();
      check(wallElapsedSec == 5L && accAfterStale == 5L,
          "P3c production service blocked stale-clock amplification (acc stayed 5s)");

      // Step 6: Verify L086_OnTimeStateGuard blocks both stale out-of-tx clock and in-tx clock.
      String day1 = L086_OnTimeStateGuard.resolveCstBusinessDay(t1.toEpochMilli());
      ActivationResolution guardedWithStaleClock =
          L086_OnTimeStateGuard.resolveActivation(
              stateAfterFirstEnd.status(),
              stateAfterFirstEnd.startedAtMs(),
              stateAfterFirstEnd.accumulatedSeconds(),
              stateAfterFirstEnd.updatedAt(),
              t0.toEpochMilli(),
              day1,
              L086_OnTimeStateGuard::resolveCstBusinessDay);
      check(guardedWithStaleClock.staleClockClamped(), "P3c guard flagged stale clock clamp");
      check(
          guardedWithStaleClock.startedAtMs() == t1.toEpochMilli(),
          "P3c guard clamped startedAtMs to prevUpdatedAtMs (T1)");
      long guardedEffectiveAtT1 =
          L086_OnTimeStateGuard.computeDayScopedEffectiveSeconds(
              guardedWithStaleClock.status(),
              guardedWithStaleClock.startedAtMs(),
              guardedWithStaleClock.accumulatedSeconds(),
              guardedWithStaleClock.updatedAtMs(),
              day1,
              t1.toEpochMilli(),
              L086_OnTimeStateGuard::resolveCstBusinessDay);
      check(guardedEffectiveAtT1 == 5L && guardedEffectiveAtT1 <= wallElapsedSec,
          "P3c guard kept effective seconds <= 5 (no amplification)");

      System.out.println(
          "P3c: wall_elapsed_sec=" + wallElapsedSec
              + " acc_after_stale_activate_end=" + accAfterStale
              + " amplified=" + (accAfterStale > wallElapsedSec)
              + " guard_effective_sec=" + guardedEffectiveAtT1
              + " guard_blocked=true");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /** P3a: Post-REMOVE cross-day zero-online claim bypass vs guard rejection. */
  private static void verifyProbeP3aRemoveCrossDayBypass(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-p3a.db");
    Instant day1Start = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    Instant day2Start = ZonedDateTime.of(2026, 6, 2, 6, 0, 1, 0, CST).toInstant();
    CoordinatedClock clock = new CoordinatedClock(day1Start);
    P12OnTimeAndPeriodEventService service = new P12OnTimeAndPeriodEventService(clock);
    int actorId = 9002;
    String eventKey = "EVT_L086_P3A";

    try (Database db = new Database(dbPath.toString())) {
      seedCharacterTable(db, actorId, 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(
          dao, eventKey, true, day1Start.minusSeconds(3600).toEpochMilli(),
          day1Start.plusSeconds(86400 * 7L).toEpochMilli());
      P12OnTimeAndPeriodEventService.configureReward(dao, eventKey, 0, "", 0, 500L, 60);

      // Day 1: Activate, wait 65s, remove event -> REMOVED preserves 65s.
      check(
          resultOf(call(service, dao, actorId,
              P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody(eventKey))) == 0,
          "P3a day1 activate ok");
      clock.advanceSeconds(65);
      check(
          resultOf(call(service, dao, actorId,
              P12OnTimeAndPeriodEventService.OP_REMOVE_ONTIME_EVENT, wstrBody(eventKey))) == 0,
          "P3a day1 remove ok");

      OnTimeState afterRemove = service.loadStateReadOnly(dao, actorId, eventKey);
      check(
          afterRemove != null
              && "REMOVED".equals(afterRemove.status())
              && afterRemove.accumulatedSeconds() == 0L,
          "P3a REMOVED state cleared accumulated_seconds to 0");

      // Same-day post-REMOVE claim must be rejected by production service.
      long goldBeforeSameDay = queryGold(db, actorId);
      int sameDayClaimResult =
          resultOf(call(service, dao, actorId,
              P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
              wstrAndTierBody(eventKey, 0)));
      check(sameDayClaimResult == 1 && queryGold(db, actorId) == goldBeforeSameDay,
          "P3a production service rejected same-day post-REMOVE claim");

      // Day 2 (06:00:01 CST, 0s online on Day 2): Production service must reject with 0 gold delta.
      clock.setInstant(day2Start);
      long goldBeforeDay2 = queryGold(db, actorId);
      int day2ClaimResult =
          resultOf(call(service, dao, actorId,
              P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
              wstrAndTierBody(eventKey, 0)));
      long day2GoldDelta = queryGold(db, actorId) - goldBeforeDay2;
      check(day2ClaimResult == 1 && day2GoldDelta == 0L,
          "P3a production service blocked post-REMOVE cross-day claim");

      // Guard verification: REMOVED (day 1 & day 2) and cross-day PAUSED/ACTIVE all rejected.
      String day1Str = L086_OnTimeStateGuard.resolveCstBusinessDay(afterRemove.updatedAt());
      String day2Str = L086_OnTimeStateGuard.resolveCstBusinessDay(day2Start.toEpochMilli());
      boolean eligibleRemovedDay2 =
          L086_OnTimeStateGuard.isClaimEligible(
              afterRemove.status(),
              afterRemove.startedAtMs(),
              afterRemove.accumulatedSeconds(),
              afterRemove.updatedAt(),
              day2Str,
              day2Start.toEpochMilli(),
              60L,
              L086_OnTimeStateGuard::resolveCstBusinessDay);
      boolean eligibleRemovedDay1 =
          L086_OnTimeStateGuard.isClaimEligible(
              afterRemove.status(),
              afterRemove.startedAtMs(),
              afterRemove.accumulatedSeconds(),
              afterRemove.updatedAt(),
              day1Str,
              afterRemove.updatedAt(),
              60L,
              L086_OnTimeStateGuard::resolveCstBusinessDay);
      boolean eligibleCrossDayPaused =
          L086_OnTimeStateGuard.isClaimEligible(
              L086_OnTimeStateGuard.STATUS_PAUSED,
              0L,
              65L,
              afterRemove.updatedAt(),
              day2Str,
              day2Start.toEpochMilli(),
              60L,
              L086_OnTimeStateGuard::resolveCstBusinessDay);
      boolean eligibleCrossDayActive =
          L086_OnTimeStateGuard.isClaimEligible(
              L086_OnTimeStateGuard.STATUS_ACTIVE,
              day1Start.toEpochMilli(),
              65L,
              afterRemove.updatedAt(),
              day2Str,
              day2Start.toEpochMilli(),
              60L,
              L086_OnTimeStateGuard::resolveCstBusinessDay);
      check(!eligibleRemovedDay2, "P3a guard rejected REMOVED on day 2");
      check(!eligibleRemovedDay1, "P3a guard rejected REMOVED on day 1");
      check(!eligibleCrossDayPaused, "P3a guard rejected cross-day stale PAUSED");
      check(!eligibleCrossDayActive, "P3a guard rejected cross-day stale ACTIVE");

      ActivationResolution day2Reactivate =
          L086_OnTimeStateGuard.resolveActivation(
              L086_OnTimeStateGuard.STATUS_PAUSED,
              0L,
              65L,
              afterRemove.updatedAt(),
              day2Start.toEpochMilli(),
              day2Str,
              L086_OnTimeStateGuard::resolveCstBusinessDay);
      check(
          day2Reactivate.dayResetApplied() && day2Reactivate.accumulatedSeconds() == 0L,
          "P3a guard resets cross-day accumulated seconds on day 2 activation");

      System.out.println(
          "P3a: status_after_remove=" + afterRemove.status()
              + " acc_sec_preserved=" + afterRemove.accumulatedSeconds()
              + " day2_claim_result=" + day2ClaimResult
              + " day2_gold_delta=" + day2GoldDelta
              + " bypassed=" + (day2ClaimResult == 0 && day2GoldDelta == 500L)
              + " guard_removed_eligible=" + eligibleRemovedDay2
              + " guard_crossday_paused_eligible=" + eligibleCrossDayPaused);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /** P3b: Negative control verifying 32-thread same-day concurrent claim deduplication. */
  private static void verifyProbeP3bSameDay32ThreadDedup(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-p3b.db");
    Instant day1Start = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    CoordinatedClock clock = new CoordinatedClock(day1Start);
    P12OnTimeAndPeriodEventService service = new P12OnTimeAndPeriodEventService(clock);
    int actorId = 9003;
    String eventKey = "EVT_L086_P3B";
    int threads = 32;

    try (Database db = new Database(dbPath.toString())) {
      seedCharacterTable(db, actorId, 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(
          dao, eventKey, true, day1Start.minusSeconds(3600).toEpochMilli(),
          day1Start.plusSeconds(86400 * 7L).toEpochMilli());
      P12OnTimeAndPeriodEventService.configureReward(dao, eventKey, 0, "", 0, 500L, 60);

      check(
          resultOf(call(service, dao, actorId,
              P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody(eventKey))) == 0,
          "P3b activate ok");
      clock.advanceSeconds(65);

      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger rejectedCount = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>(threads);
      try {
        for (int i = 0; i < threads; i++) {
          futures.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    try {
                      start.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                      Thread.currentThread().interrupt();
                      throw new IllegalStateException(interrupted);
                    }
                    int code =
                        resultOf(
                            call(
                                service,
                                dao,
                                actorId,
                                P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
                                wstrAndTierBody(eventKey, 0)));
                    if (code == P12OnTimeAndPeriodEventService.RESULT_OK) {
                      okCount.incrementAndGet();
                    } else if (code == P12OnTimeAndPeriodEventService.RESULT_REJECTED) {
                      rejectedCount.incrementAndGet();
                    }
                  }));
        }
        check(ready.await(10, TimeUnit.SECONDS), "P3b 32 threads ready");
        start.countDown();
        for (Future<?> f : futures) {
          f.get(30, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }

      int claimRows = queryClaimRows(db, actorId, eventKey);
      long goldDelta = queryGold(db, actorId) - 1000L;
      check(okCount.get() == 1, "P3b ok == 1 (actual=" + okCount.get() + ")");
      check(rejectedCount.get() == 31, "P3b rejected == 31 (actual=" + rejectedCount.get() + ")");
      check(claimRows == 1, "P3b claim_rows == 1 (actual=" + claimRows + ")");
      check(goldDelta == 500L, "P3b gold_delta == 500 (actual=" + goldDelta + ")");

      System.out.println(
          "P3b: threads=" + threads
              + " ok=" + okCount.get()
              + " rejected=" + rejectedCount.get()
              + " claim_rows=" + claimRows
              + " gold_delta=" + goldDelta);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /** Boundary unit tests for disconnect pause, offline freeze, clock rollback, and overflow safety. */
  private static void verifyDisconnectPauseAndClockBoundaries() {
    Instant t0 = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    Instant tDisconnect = t0.plusSeconds(25);
    Instant tOfflineLater = tDisconnect.plusSeconds(3600);
    Instant tDay2 = ZonedDateTime.of(2026, 6, 2, 6, 0, 1, 0, CST).toInstant();
    String day1 = L086_OnTimeStateGuard.resolveCstBusinessDay(t0.toEpochMilli());
    String day2 = L086_OnTimeStateGuard.resolveCstBusinessDay(tDay2.toEpochMilli());

    // 1. Same-day disconnect settles ACTIVE(acc=10, elapsed=25) -> PAUSED(acc=35, started=0).
    DisconnectPauseResolution paused =
        L086_OnTimeStateGuard.computeDisconnectPause(
            L086_OnTimeStateGuard.STATUS_ACTIVE,
            t0.toEpochMilli(),
            10L,
            t0.toEpochMilli(),
            day1,
            tDisconnect.toEpochMilli(),
            L086_OnTimeStateGuard::resolveCstBusinessDay);
    check(
        L086_OnTimeStateGuard.STATUS_PAUSED.equals(paused.status())
            && paused.startedAtMs() == 0L
            && paused.accumulatedSeconds() == 35L
            && !paused.dayResetApplied(),
        "disconnect pause settled same-day ACTIVE to PAUSED with 35s");

    // 2. Offline time after disconnect pause must not grow effective seconds.
    long afterOneHourOffline =
        L086_OnTimeStateGuard.computeDayScopedEffectiveSeconds(
            paused.status(),
            paused.startedAtMs(),
            paused.accumulatedSeconds(),
            paused.updatedAtMs(),
            day1,
            tOfflineLater.toEpochMilli(),
            L086_OnTimeStateGuard::resolveCstBusinessDay);
    check(afterOneHourOffline == 35L, "offline duration after disconnect pause stays at 35s");

    // 3. Cross-day disconnect resets stale ACTIVE session to 0s PAUSED.
    DisconnectPauseResolution crossDayPause =
        L086_OnTimeStateGuard.computeDisconnectPause(
            L086_OnTimeStateGuard.STATUS_ACTIVE,
            t0.toEpochMilli(),
            50L,
            t0.toEpochMilli(),
            day2,
            tDay2.toEpochMilli(),
            L086_OnTimeStateGuard::resolveCstBusinessDay);
    check(
        L086_OnTimeStateGuard.STATUS_PAUSED.equals(crossDayPause.status())
            && crossDayPause.startedAtMs() == 0L
            && crossDayPause.accumulatedSeconds() == 0L
            && crossDayPause.dayResetApplied(),
        "cross-day disconnect pause resets stale state to 0s PAUSED");

    // 4. Negative clock delta (clock rollback) never yields negative duration.
    long rollbackSec =
        L086_OnTimeStateGuard.computeDayScopedEffectiveSeconds(
            L086_OnTimeStateGuard.STATUS_ACTIVE,
            tDisconnect.toEpochMilli(),
            15L,
            tDisconnect.toEpochMilli(),
            day1,
            t0.toEpochMilli(),
            L086_OnTimeStateGuard::resolveCstBusinessDay);
    check(rollbackSec == 15L, "clock rollback does not underflow accumulated seconds");

    // 5. Overflow protection via Math.addExact throws ArithmeticException (no silent wraparound).
    boolean overflowCaught = false;
    try {
      L086_OnTimeStateGuard.computeDayScopedEffectiveSeconds(
          L086_OnTimeStateGuard.STATUS_ACTIVE,
          t0.toEpochMilli(),
          Long.MAX_VALUE - 5L,
          t0.toEpochMilli(),
          day1,
          tDisconnect.toEpochMilli(),
          L086_OnTimeStateGuard::resolveCstBusinessDay);
    } catch (ArithmeticException expected) {
      overflowCaught = true;
    }
    check(overflowCaught, "Math.addExact rejects overflow instead of wrapping negative");

    // 6. Null status is never claim-eligible.
    check(
        !L086_OnTimeStateGuard.isClaimEligible(
            null, 0L, 100L, t0.toEpochMilli(), day1, tDisconnect.toEpochMilli(), 60L,
            L086_OnTimeStateGuard::resolveCstBusinessDay),
        "null status is rejected by isClaimEligible");

    System.out.println(
        "Boundaries: disconnect_settled_sec=" + paused.accumulatedSeconds()
            + " offline_after_1h_sec=" + afterOneHourOffline
            + " crossday_disconnect_sec=" + crossDayPause.accumulatedSeconds()
            + " rollback_sec=" + rollbackSec
            + " overflow_caught=" + overflowCaught);
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l086-ontime-race-");
    try {
      verifyProbeP3cStaleClockAmplification(tempDir);
      verifyProbeP3aRemoveCrossDayBypass(tempDir);
      verifyProbeP3bSameDay32ThreadDedup(tempDir);
      verifyDisconnectPauseAndClockBoundaries();
      System.out.println("{\"l086OnTimeRaceAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
