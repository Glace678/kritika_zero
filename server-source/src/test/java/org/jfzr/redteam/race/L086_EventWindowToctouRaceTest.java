/* 【模块职责】以可控可变时钟与多线程写队列屏障，验证 L086 事务外窗口 TOCTOU、跨 06:00 CST 分裂读钟、跨日倒填与时钟回拨守卫拦截。
 * 【上游入口与下游输出】独立运行 main，在 /tmp 临时 SQLite WAL 库与 SqliteWriteBatchEngine 上实测 L086_InTxClockWindowGuard。
 * 【线程模型与不变量】所有测试基准时间均基于独立未来业务日单调前推，避免污染同 JVM 回归高水位；结束时关闭批引擎并清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L086_InTxClockWindowGuard 或 P12EventConfigStore 后编译并运行本类 main。
 */

package org.jfzr.redteam.race;

import java.io.IOException;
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
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Comparator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.redteam.guards.L086_InTxClockWindowGuard;
import org.jfzr.redteam.guards.L086_InTxClockWindowGuard.TxClockSnapshot;

/**
 * Concurrency and clock-boundary verification suite for {@link L086_InTxClockWindowGuard}.
 */
public final class L086_EventWindowToctouRaceTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L086_EventWindowToctouRaceTest() {}

  private static final class MutableClock extends Clock {
    private final AtomicReference<Instant> current;

    MutableClock(Instant initial) {
      this.current = new AtomicReference<>(initial);
    }

    void set(Instant next) {
      this.current.set(next);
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
      return current.get();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("kz-l086-race-");
    Database database = new Database(tempDir.resolve("l086_race.db").toString());
    try (SqliteWriteBatchEngine batchEngine = new SqliteWriteBatchEngine(database, 5, 2)) {
      P12WaveStateDao stateDao = new P12WaveStateDao(database, batchEngine);
      seedTestTables(stateDao);

      long baseAnchor =
          Math.max(System.currentTimeMillis(), Instant.parse("2026-05-02T00:00:00Z").toEpochMilli());
      LocalDate boundaryDay = DailyGrants.businessDay(Instant.ofEpochMilli(baseAnchor)).plusDays(2);
      MutableClock clock =
          new MutableClock(cstInstant(boundaryDay, LocalTime.of(5, 0, 0, 0)));

      testAdminDisableToctouBarrier(stateDao, clock, boundaryDay);
      testWindowAndEntitlementExpiryToctou(stateDao, clock, boundaryDay);
      testCompatFallbackWithoutConfigRow(stateDao, clock);
      testSplitClockAcrossSixAmBoundary(clock, boundaryDay);
      testMonotonicBusinessDayBlocksBackfill(stateDao, boundaryDay);
      testClockRollbackStaysMonotonic(clock, boundaryDay);

      System.out.println(
          "PASS: L086_EventWindowToctouRaceTest (" + CHECKS.get() + " assertions passed)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void seedTestTables(P12WaveStateDao stateDao) {
    stateDao.runAtomic(
        true,
        conn -> {
          try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS l086_reward_ledger ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "character_id INTEGER NOT NULL, "
                    + "event_key TEXT NOT NULL, "
                    + "claimed_at INTEGER NOT NULL)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p14_school_attendance ("
                    + "account_id INTEGER NOT NULL, "
                    + "event_id TEXT NOT NULL, "
                    + "server_day TEXT NOT NULL, "
                    + "PRIMARY KEY(account_id, event_id, server_day)) WITHOUT ROWID");
            st.execute(
                "CREATE TABLE IF NOT EXISTS p12_puzzle_attendance ("
                    + "character_id INTEGER NOT NULL, "
                    + "event_id TEXT NOT NULL, "
                    + "business_day TEXT NOT NULL, "
                    + "PRIMARY KEY(character_id, event_id, business_day)) WITHOUT ROWID");
          }
          return Boolean.TRUE;
        });
  }

  /**
   * 场景 1a：请求线程通过锁前 isEventActive 校验后，在进入 runAtomic 写锁前管理员线程将活动停用；
   * 获锁后由 requireEventAllowedInTx 100% 拒绝并回滚事务。
   */
  private static void testAdminDisableToctouBarrier(
      P12WaveStateDao stateDao, MutableClock clock, LocalDate boundaryDay) throws Exception {
    String eventKey = "l086_school_toctou";
    long tStart = cstMillis(boundaryDay, LocalTime.of(5, 0, 0, 0));
    long tEnd = cstMillis(boundaryDay, LocalTime.of(5, 30, 0, 0));
    clock.set(Instant.ofEpochMilli(tStart + 1_000L));
    P12EventConfigStore.configureWindow(stateDao, eventKey, true, tStart, tEnd);

    CountDownLatch preCheckPassed = new CountDownLatch(1);
    CountDownLatch adminDisabled = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Boolean> playerFuture =
          pool.submit(
              () -> {
                long preLockNow = clock.millis();
                check(
                    P12EventConfigStore.isEventActive(stateDao, eventKey, preLockNow),
                    "锁前只读校验应通过以复现 TOCTOU 窗口");
                preCheckPassed.countDown();
                check(
                    adminDisabled.await(5, TimeUnit.SECONDS),
                    "等待管理员并发停用活动超时");
                try {
                  stateDao.runAtomic(
                      true,
                      conn -> {
                        insertLedgerRow(conn, 1001, eventKey, preLockNow);
                        TxClockSnapshot snap = L086_InTxClockWindowGuard.captureInTx(clock);
                        L086_InTxClockWindowGuard.requireEventAllowedInTx(
                            conn, eventKey, true, snap.monotonicNowMillis(), "event disabled in tx");
                        return Boolean.TRUE;
                      });
                  return Boolean.FALSE;
                } catch (BusinessRejectionException rejected) {
                  return Boolean.TRUE;
                }
              });

      Future<Void> adminFuture =
          pool.submit(
              () -> {
                check(
                    preCheckPassed.await(5, TimeUnit.SECONDS),
                    "等待请求线程完成锁前校验超时");
                P12EventConfigStore.configureWindow(stateDao, eventKey, false, tStart, tEnd);
                adminDisabled.countDown();
                return null;
              });

      adminFuture.get(5, TimeUnit.SECONDS);
      check(
          Boolean.TRUE.equals(playerFuture.get(5, TimeUnit.SECONDS)),
          "管理员停用后，事务内 requireEventAllowedInTx 必须拒绝发奖");
      check(
          countLedgerRows(stateDao, 1001, eventKey) == 0L,
          "被守卫拒绝的事务必须完整回滚，不得残留账本记录");
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * 场景 1b：锁前通过校验后写队列排队期间时钟越过活动 end_at 与付费权益/限时挑战 expireAtMs，
   * 获锁后由 requireEventAllowedInTx 与 isNotExpiredInTx 100% 拦截。
   */
  private static void testWindowAndEntitlementExpiryToctou(
      P12WaveStateDao stateDao, MutableClock clock, LocalDate boundaryDay) {
    String eventKey = "l086_ontime_expiry";
    long tStart = cstMillis(boundaryDay, LocalTime.of(5, 10, 0, 0));
    long tEnd = cstMillis(boundaryDay, LocalTime.of(5, 20, 0, 0));
    long expireAtMs = cstMillis(boundaryDay, LocalTime.of(5, 20, 0, 0));
    P12EventConfigStore.configureWindow(stateDao, eventKey, true, tStart, tEnd);

    long preLockNow = tEnd - 500L;
    clock.set(Instant.ofEpochMilli(preLockNow));
    check(
        P12EventConfigStore.isEventActive(stateDao, eventKey, preLockNow),
        "到期前锁外校验应通过");

    // 模拟写队列排队 2 秒后获锁，此时已越过 end_at 与 expireAtMs
    clock.set(Instant.ofEpochMilli(tEnd + 1_500L));
    boolean windowRejected = false;
    try {
      stateDao.runAtomic(
          true,
          conn -> {
            insertLedgerRow(conn, 1002, eventKey, preLockNow);
            TxClockSnapshot snap = L086_InTxClockWindowGuard.captureInTx(clock);
            check(
                !L086_InTxClockWindowGuard.isNotExpiredInTx(expireAtMs, snap),
                "越过 expireAtMs 后 isNotExpiredInTx 必须返回 false");
            check(
                L086_InTxClockWindowGuard.isNotExpiredInTx(0L, snap),
                "expireAtMillis <= 0 表示无过期上限，isNotExpiredInTx 应返回 true");
            L086_InTxClockWindowGuard.requireEventAllowedInTx(
                conn, eventKey, false, snap.monotonicNowMillis(), "event window expired");
            return Boolean.TRUE;
          });
    } catch (BusinessRejectionException rejected) {
      windowRejected = true;
    }
    check(windowRejected, "排队越过 end_at 后，requireEventAllowedInTx 必须拒绝");
    check(
        countLedgerRows(stateDao, 1002, eventKey) == 0L,
        "窗口过期拒绝后，事务账本必须完整回滚");
  }

  /** 验证无配置行时严格按 defaultCompatAllowed 回退。 */
  private static void testCompatFallbackWithoutConfigRow(
      P12WaveStateDao stateDao, MutableClock clock) {
    String missingKey = "l086_unconfigured_compat_event";
    boolean compatAllowedPassed =
        stateDao.runAtomic(
            true,
            conn -> {
              TxClockSnapshot snap = L086_InTxClockWindowGuard.captureInTx(clock);
              L086_InTxClockWindowGuard.requireEventAllowedInTx(
                  conn, missingKey, true, snap.monotonicNowMillis(), "should allow compat");
              return Boolean.TRUE;
            });
    check(compatAllowedPassed, "无配置行且 defaultCompatAllowed=true 时应放行");

    boolean compatDeniedRejected = false;
    try {
      stateDao.runAtomic(
          true,
          conn -> {
            TxClockSnapshot snap = L086_InTxClockWindowGuard.captureInTx(clock);
            L086_InTxClockWindowGuard.requireEventAllowedInTx(
                conn, missingKey, false, snap.monotonicNowMillis(), "unregistered event");
            return Boolean.TRUE;
          });
    } catch (BusinessRejectionException rejected) {
      compatDeniedRejected = true;
    }
    check(compatDeniedRejected, "无配置行且 defaultCompatAllowed=false 时必须拒绝");
  }

  /**
   * 场景 2：05:59:59.999 CST -> 06:00:00.001 CST 跨日跃迁下，
   * 验证分裂读钟错位与 TxClockSnapshot 单次采样一致性。
   */
  private static void testSplitClockAcrossSixAmBoundary(
      MutableClock clock, LocalDate boundaryDay) {
    Instant beforeCut = cstInstant(boundaryDay, LocalTime.of(5, 59, 59, 999_000_000));
    Instant afterCut = cstInstant(boundaryDay, LocalTime.of(6, 0, 0, 1_000_000));

    clock.set(beforeCut);
    long splitMillis = clock.millis();
    clock.set(afterCut);
    LocalDate splitDay = DailyGrants.businessDay(clock.instant());
    check(
        !DailyGrants.businessDay(Instant.ofEpochMilli(splitMillis)).equals(splitDay),
        "分裂读钟反例：毫秒属前一日而业务日已跳至次日");

    // 单次快照：跃迁前采样
    clock.set(beforeCut);
    TxClockSnapshot snapBefore = L086_InTxClockWindowGuard.captureInTx(clock);
    check(
        snapBefore.monotonicNowMillis() == beforeCut.toEpochMilli(),
        "05:59:59.999 CST 单次采样毫秒值应准确无误");
    check(
        snapBefore.businessDay().equals(boundaryDay.minusDays(1)),
        "05:59:59.999 CST 业务日应为前一日");
    check(
        DailyGrants.businessDay(snapBefore.localStamp()).equals(snapBefore.businessDay()),
        "跃迁前 localStamp 派生业务日必须与 businessDay 完全一致");
    check(
        snapBefore.instant().toEpochMilli() == snapBefore.monotonicNowMillis(),
        "跃迁前 instant 与 monotonicNowMillis 必须完全一致");

    // 单次快照：跃迁后采样
    clock.set(afterCut);
    TxClockSnapshot snapAfter = L086_InTxClockWindowGuard.captureInTx(clock);
    check(
        snapAfter.monotonicNowMillis() == afterCut.toEpochMilli(),
        "06:00:00.001 CST 单次采样毫秒值应准确无误");
    check(
        snapAfter.businessDay().equals(boundaryDay),
        "06:00:00.001 CST 业务日应切换为当日");
    check(
        DailyGrants.businessDay(snapAfter.localStamp()).equals(snapAfter.businessDay()),
        "跃迁后 localStamp 派生业务日必须与 businessDay 完全一致");
    check(
        snapAfter.instant().toEpochMilli() == snapAfter.monotonicNowMillis(),
        "跃迁后 instant 与 monotonicNowMillis 必须完全一致");
  }

  /**
   * 场景 3：次日已签到后提交前一日（倒填）或同日（重复）businessDay 时，
   * requireMonotonicBusinessDay 必须拒绝，提交更晚日期时放行。
   */
  private static void testMonotonicBusinessDayBlocksBackfill(
      P12WaveStateDao stateDao, LocalDate boundaryDay) {
    long accountId = 90001L;
    String eventId = "SCHOOL_EVT_2026";
    stateDao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO p14_school_attendance(account_id, event_id, server_day) "
                      + "VALUES(?, ?, ?)")) {
            ps.setLong(1, accountId);
            ps.setString(2, eventId);
            ps.setString(3, boundaryDay.toString());
            ps.executeUpdate();
          }
          return Boolean.TRUE;
        });

    boolean backfillRejected = false;
    try {
      stateDao.runAtomic(
          true,
          conn -> {
            L086_InTxClockWindowGuard.requireMonotonicBusinessDay(
                conn,
                "p14_school_attendance",
                "account_id",
                accountId,
                "event_id",
                eventId,
                "server_day",
                boundaryDay.minusDays(1),
                "backfill rejected");
            return Boolean.TRUE;
          });
    } catch (BusinessRejectionException rejected) {
      backfillRejected = true;
    }
    check(backfillRejected, "次日已签到后提交前一日 businessDay 必须被 requireMonotonicBusinessDay 拒绝");

    boolean sameDayRejected = false;
    try {
      stateDao.runAtomic(
          true,
          conn -> {
            L086_InTxClockWindowGuard.requireMonotonicBusinessDay(
                conn,
                "p14_school_attendance",
                "account_id",
                accountId,
                "event_id",
                eventId,
                "server_day",
                boundaryDay,
                "same day rejected");
            return Boolean.TRUE;
          });
    } catch (BusinessRejectionException rejected) {
      sameDayRejected = true;
    }
    check(sameDayRejected, "同日重复签到必须被 requireMonotonicBusinessDay 拒绝");

    boolean nextDayAllowed =
        stateDao.runAtomic(
            true,
            conn -> {
              L086_InTxClockWindowGuard.requireMonotonicBusinessDay(
                  conn,
                  "p14_school_attendance",
                  "account_id",
                  accountId,
                  "event_id",
                  eventId,
                  "server_day",
                  boundaryDay.plusDays(1),
                  "next day should pass");
              return Boolean.TRUE;
            });
    check(nextDayAllowed, "严格晚于历史最大签到日的次日请求应放行");
  }

  /**
   * 场景 4：时钟回拨阴性对照。先推进时钟再回拨，验证 captureInTx 经由 monotonicNowMillis 保持单调不减，
   * 且已过期的 expireAtMillis 无法通过回拨绕过。
   */
  private static void testClockRollbackStaysMonotonic(
      MutableClock clock, LocalDate boundaryDay) {
    Instant highMark = cstInstant(boundaryDay, LocalTime.of(6, 10, 0, 0));
    Instant rolledBack = highMark.minusSeconds(30);
    long expireAt = highMark.minusSeconds(10).toEpochMilli();

    clock.set(highMark);
    TxClockSnapshot snapHigh = L086_InTxClockWindowGuard.captureInTx(clock);
    check(
        snapHigh.monotonicNowMillis() == highMark.toEpochMilli(),
        "推进至高水位时 captureInTx 应返回最新毫秒时间戳");
    check(
        !L086_InTxClockWindowGuard.isNotExpiredInTx(expireAt, snapHigh),
        "高水位已越过 expireAt，应判为过期");

    clock.set(rolledBack);
    TxClockSnapshot snapAfterRollback = L086_InTxClockWindowGuard.captureInTx(clock);
    check(
        snapAfterRollback.monotonicNowMillis() >= snapHigh.monotonicNowMillis(),
        "时钟回拨 30s 后，captureInTx 返回时间戳必须单调不减");
    check(
        !L086_InTxClockWindowGuard.isNotExpiredInTx(expireAt, snapAfterRollback),
        "时钟回拨不得使已过期的 expireAt 重新生效");
  }

  private static void insertLedgerRow(
      Connection conn, int characterId, String eventKey, long claimedAt) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO l086_reward_ledger(character_id, event_key, claimed_at) VALUES(?, ?, ?)")) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      ps.setLong(3, claimedAt);
      ps.executeUpdate();
    }
  }

  private static long countLedgerRows(P12WaveStateDao stateDao, int characterId, String eventKey) {
    return stateDao.runRead(
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "SELECT COUNT(*) FROM l086_reward_ledger "
                      + "WHERE character_id = ? AND event_key = ?")) {
            ps.setInt(1, characterId);
            ps.setString(2, eventKey);
            try (ResultSet rs = ps.executeQuery()) {
              return rs.next() ? rs.getLong(1) : 0L;
            }
          }
        });
  }

  private static Instant cstInstant(LocalDate date, LocalTime time) {
    return ZonedDateTime.of(date, time, CST).toInstant();
  }

  private static long cstMillis(LocalDate date, LocalTime time) {
    return cstInstant(date, time).toEpochMilli();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  System.err.println("Warn: failed to clean temp path " + path);
                }
              });
    }
  }
}
