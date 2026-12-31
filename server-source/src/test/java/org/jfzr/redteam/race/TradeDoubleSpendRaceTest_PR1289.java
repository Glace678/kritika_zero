// 【模块职责】验证 L076SqliteContentionGuard 的一次性 Schema 缓存、扩展错误码识别、32 线程锁争用与中断语义。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 库，验证 L076SqliteContentionGuard 与真实 DatabaseLease 复用行为。
// 【线程模型与不变量】覆盖 32 并发线程争用、517/262 扩展码、初始化异常不落位、中断标志恢复与金额守恒，不碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L076SqliteContentionGuard 后运行本测试类并确认全部断言通过。

package org.jfzr.redteam.race;

import io.netty.channel.DefaultEventLoop;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L076SqliteContentionGuard;

public final class TradeDoubleSpendRaceTest_PR1289 {
  private static final int WORKER_THREADS = 32;
  private static final int SQLITE_BUSY_SNAPSHOT = 517;
  private static final int SQLITE_LOCKED_SHAREDCACHE = 262;
  private static final int SQLITE_BUSY_RECOVERY = 261;
  private static final int SQLITE_CONSTRAINT = 19;
  private static int checks;

  private TradeDoubleSpendRaceTest_PR1289() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS TradeDoubleSpendRaceTest checks=" + checks);
  }

  public static void runAll() throws Exception {
    testExtendedErrorCodesAndCauseChains();
    testDeterministicExtendedCodeRetry();
    testEnsureSchemaOnceIdempotencyAndFailureRecovery();
    testEnsureSchemaOnceRestoresDatabaseLeaseReuse();
    test32ThreadSimulatedBusyAndLockedContention();
    test32ThreadRealSqliteDoubleSpendContention();
    testInterruptRestoresFlagAndAbortsRetry();
    testNonBusyFastFailAndMaxAttemptsExhaustion();
  }

  private static void testExtendedErrorCodesAndCauseChains() {
    SQLException busySnapshot = new SQLException("snapshot conflict", null, SQLITE_BUSY_SNAPSHOT);
    SQLException lockedShared =
        new SQLException("shared cache lock", null, SQLITE_LOCKED_SHAREDCACHE);
    SQLException busyRecovery = new SQLException("wal recovery", null, SQLITE_BUSY_RECOVERY);
    check(L076SqliteContentionGuard.isSqliteBusyOrLocked(busySnapshot), "517 扩展码应识别为 BUSY");
    check(L076SqliteContentionGuard.isSqliteBusyOrLocked(lockedShared), "262 扩展码应识别为 LOCKED");
    check(L076SqliteContentionGuard.isSqliteBusyOrLocked(busyRecovery), "261 扩展码应识别为 BUSY");
    check(
        L076SqliteContentionGuard.isSqliteBusyOrLocked(new SQLException("busy", null, 5)),
        "主错误码 5 应识别为 BUSY");
    check(
        L076SqliteContentionGuard.isSqliteBusyOrLocked(new SQLException("locked", null, 6)),
        "主错误码 6 应识别为 LOCKED");

    RuntimeException wrapped = new IllegalStateException("Inventory removal rolled back", busySnapshot);
    check(L076SqliteContentionGuard.isSqliteBusyOrLocked(wrapped), "包装异常 cause 链应穿透识别 517");

    SQLException chained = new SQLException("outer generic error", null, 1);
    chained.setNextException(lockedShared);
    check(L076SqliteContentionGuard.isSqliteBusyOrLocked(chained), "SQLException.nextException 链应识别 262");

    check(
        L076SqliteContentionGuard.isSqliteBusyOrLocked(new SQLException("SQLITE_BUSY: retry")),
        "SQLITE_BUSY 文本应命中");
    check(
        L076SqliteContentionGuard.isSqliteBusyOrLocked(new SQLException("SQLITE_LOCKED: table")),
        "SQLITE_LOCKED 文本应命中");
    check(
        L076SqliteContentionGuard.isSqliteBusyOrLocked(new RuntimeException("database is locked")),
        "database is locked 文本应命中");
    check(
        L076SqliteContentionGuard.isSqliteBusyOrLocked(
            new RuntimeException("database table is locked")),
        "database table is locked 文本应命中");

    check(!L076SqliteContentionGuard.isSqliteBusyOrLocked(null), "null 不应识别为锁争用");
    check(
        !L076SqliteContentionGuard.isSqliteBusyOrLocked(
            new SQLException("UNIQUE constraint failed", null, SQLITE_CONSTRAINT)),
        "非锁错误码 19 不应误判");
  }

  private static void testDeterministicExtendedCodeRetry() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    String result =
        L076SqliteContentionGuard.runWithBusyRetry(
            5,
            1L,
            8L,
            () -> {
              int n = attempts.incrementAndGet();
              if (n == 1) {
                throw new SQLException("snapshot conflict", null, SQLITE_BUSY_SNAPSHOT);
              }
              if (n == 2) {
                throw new IllegalStateException(
                    "wrapped locked",
                    new SQLException("shared cache lock", null, SQLITE_LOCKED_SHAREDCACHE));
              }
              return "OK";
            });
    check("OK".equals(result), "517 与 262 重试后应返回成功结果");
    check(attempts.get() == 3, "517 -> 262 -> 成功应恰好尝试 3 次: actual=" + attempts.get());
    long jitter = L076SqliteContentionGuard.computeFullJitterDelayMs(3, 10L, 25L);
    check(jitter >= 0L && jitter <= 25L, "Full Jitter 延迟应落在 [0, maxBackoffMs]: actual=" + jitter);
  }

  private static void testEnsureSchemaOnceIdempotencyAndFailureRecovery() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l076-schema-");
    try (Database db = new Database(dir.resolve("schema.db").toString(), SoloBalance.VANILLA)) {
      AtomicInteger calls = new AtomicInteger();
      boolean threw = false;
      try {
        L076SqliteContentionGuard.ensureSchemaOnce(
            db,
            ignored -> {
              calls.incrementAndGet();
              throw new SQLException("transient ddl failure", null, SQLITE_BUSY_SNAPSHOT);
            });
      } catch (SQLException expected) {
        threw = true;
      }
      check(threw, "首次初始化抛异常应透传");
      check(!L076SqliteContentionGuard.isSchemaInitialized(db), "首次失败不得标记 db 为已初始化");
      check(calls.get() == 1, "首次失败仅调用一次 initializer");

      run32ConcurrentSchemaInitializers(db, calls);
      check(L076SqliteContentionGuard.isSchemaInitialized(db), "成功初始化后应标记为已初始化");
      check(calls.get() == 2, "32 线程并发初始化仅应再执行 1 次真实建表");
    }
  }

  private static void run32ConcurrentSchemaInitializers(Database db, AtomicInteger calls)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(WORKER_THREADS);
    CountDownLatch startGate = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(WORKER_THREADS);
    try {
      for (int i = 0; i < WORKER_THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  startGate.await();
                  L076SqliteContentionGuard.ensureSchemaOnce(db, ignored -> calls.incrementAndGet());
                  return null;
                }));
      }
      startGate.countDown();
      for (Future<?> future : futures) {
        future.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testEnsureSchemaOnceRestoresDatabaseLeaseReuse() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l076-lease-");
    DefaultEventLoop eventLoop = new DefaultEventLoop();
    try (Database db = new Database(dir.resolve("lease.db").toString(), SoloBalance.VANILLA)) {
      long cacheHits =
          eventLoop
              .submit(
                  () -> {
                    for (int i = 0; i < 6; i++) {
                      L076SqliteContentionGuard.ensureSchemaOnce(
                          db, TradeDoubleSpendRaceTest_PR1289::createProbeTable);
                      readProbeRow(db);
                    }
                    return db.statementCacheHits();
                  })
              .get(15, TimeUnit.SECONDS);
      check(cacheHits >= 5L, "一次性 Schema 门控后只读查询应复用 DatabaseLease 缓存: hits=" + cacheHits);
    } finally {
      eventLoop.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void createProbeTable(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE IF NOT EXISTS l076_probe (id INTEGER PRIMARY KEY, val INTEGER)");
      stmt.execute("INSERT OR REPLACE INTO l076_probe(id, val) VALUES (1, 42)");
    }
  }

  private static void readProbeRow(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT val FROM l076_probe WHERE id=?")) {
      ps.setInt(1, 1);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next() && rs.getInt(1) == 42, "只读查询应返回预期值 42");
      }
    }
  }

  private static void test32ThreadSimulatedBusyAndLockedContention() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(WORKER_THREADS);
    CountDownLatch startGate = new CountDownLatch(1);
    AtomicBoolean lockHeld = new AtomicBoolean(false);
    AtomicLong balance = new AtomicLong(0L);
    AtomicInteger injectedFaults = new AtomicInteger(0);
    List<Future<Long>> futures = new ArrayList<>(WORKER_THREADS);
    try {
      for (int i = 0; i < WORKER_THREADS; i++) {
        final int workerId = i;
        futures.add(
            pool.submit(
                () -> {
                  startGate.await();
                  return L076SqliteContentionGuard.runWithBusyRetry(
                      32,
                      1L,
                      16L,
                      () -> executeSimulatedCriticalTransfer(workerId, lockHeld, balance, injectedFaults));
                }));
      }
      startGate.countDown();
      for (Future<Long> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
      check(balance.get() == WORKER_THREADS * 100L, "32 线程锁争用重试后总账必须精确守恒");
      check(injectedFaults.get() > 0, "32 线程争用期间应实际触发 517/262 故障注入并完成抖动重试");
    } finally {
      pool.shutdownNow();
    }
  }

  private static long executeSimulatedCriticalTransfer(
      int workerId, AtomicBoolean lockHeld, AtomicLong balance, AtomicInteger injectedFaults)
      throws SQLException {
    if (!lockHeld.compareAndSet(false, true)) {
      int faultIndex = injectedFaults.incrementAndGet();
      int code = (faultIndex & 1) == 0 ? SQLITE_BUSY_SNAPSHOT : SQLITE_LOCKED_SHAREDCACHE;
      throw new SQLException("simulated contention worker=" + workerId, null, code);
    }
    try {
      Thread.yield();
      return balance.addAndGet(100L);
    } finally {
      lockHeld.set(false);
    }
  }

  private static void test32ThreadRealSqliteDoubleSpendContention() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l076-sqlite32-");
    try (Database db = new Database(dir.resolve("race.db").toString(), SoloBalance.VANILLA)) {
      L076SqliteContentionGuard.ensureSchemaOnce(db, TradeDoubleSpendRaceTest_PR1289::initWalletTable);
      ExecutorService pool = Executors.newFixedThreadPool(WORKER_THREADS);
      CountDownLatch startGate = new CountDownLatch(1);
      AtomicInteger successes = new AtomicInteger();
      List<Future<Boolean>> futures = new ArrayList<>(WORKER_THREADS);
      try {
        for (int i = 0; i < WORKER_THREADS; i++) {
          futures.add(
              pool.submit(
                  () -> {
                    startGate.await();
                    boolean debited =
                        L076SqliteContentionGuard.runWithBusyRetry(
                            16, 2L, 32L, () -> tryAtomicDebit(db, 100L));
                    if (debited) {
                      successes.incrementAndGet();
                    }
                    return debited;
                  }));
        }
        startGate.countDown();
        for (Future<Boolean> future : futures) {
          future.get(30, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }
      long alice = readWalletGold(db, 1L);
      long bob = readWalletGold(db, 2L);
      check(successes.get() == 10, "余额 1000 每次扣 100 在 32 并发下必须恰好成功 10 次: actual=" + successes.get());
      check(alice == 0L && bob == 1000L, "32 线程真实 SQLite 并发转账不能双花: alice=" + alice + ", bob=" + bob);
    }
  }

  private static void initWalletTable(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE IF NOT EXISTS race_wallets (id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
      stmt.execute("INSERT OR REPLACE INTO race_wallets(id, gold) VALUES (1, 1000)");
      stmt.execute("INSERT OR REPLACE INTO race_wallets(id, gold) VALUES (2, 0)");
    }
  }

  private static boolean tryAtomicDebit(Database db, long amount) throws SQLException {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      long current = readWalletGoldInTx(conn, 1L);
      if (current < amount) {
        tx.commit();
        return false;
      }
      updateWalletGold(conn, 1L, -amount);
      updateWalletGold(conn, 2L, amount);
      tx.commit();
      return true;
    }
  }

  private static long readWalletGold(Database db, long id) throws SQLException {
    try (Connection conn = db.open()) {
      return readWalletGoldInTx(conn, id);
    }
  }

  private static long readWalletGoldInTx(Connection conn, long id) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM race_wallets WHERE id=?")) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "钱包行必须存在: id=" + id);
        return rs.getLong(1);
      }
    }
  }

  private static void updateWalletGold(Connection conn, long id, long delta) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE race_wallets SET gold = gold + ? WHERE id=?")) {
      ps.setLong(1, delta);
      ps.setLong(2, id);
      ps.executeUpdate();
    }
  }

  private static void testInterruptRestoresFlagAndAbortsRetry() {
    AtomicInteger attempts = new AtomicInteger();
    Thread.currentThread().interrupt();
    boolean aborted = false;
    try {
      L076SqliteContentionGuard.runWithBusyRetry(
          5,
          20L,
          100L,
          () -> {
            attempts.incrementAndGet();
            throw new SQLException("busy", null, SQLITE_BUSY_SNAPSHOT);
          });
    } catch (IllegalStateException expected) {
      aborted = true;
    } catch (Exception unexpected) {
      throw new AssertionError("中断场景应抛出 IllegalStateException", unexpected);
    }
    boolean stillInterrupted = Thread.interrupted();
    check(aborted, "线程中断时应立即中止重试并抛出 IllegalStateException");
    check(stillInterrupted, "线程中断标志必须保留恢复");
    check(attempts.get() == 1, "中断后不得继续后续重试: attempts=" + attempts.get());
  }

  private static void testNonBusyFastFailAndMaxAttemptsExhaustion() {
    AtomicInteger nonBusyAttempts = new AtomicInteger();
    boolean nonBusyThrew = false;
    try {
      L076SqliteContentionGuard.runWithBusyRetry(
          5,
          1L,
          5L,
          () -> {
            nonBusyAttempts.incrementAndGet();
            throw new SQLException("constraint", null, SQLITE_CONSTRAINT);
          });
    } catch (SQLException expected) {
      nonBusyThrew = expected.getErrorCode() == SQLITE_CONSTRAINT;
    } catch (Exception unexpected) {
      throw new AssertionError("非锁异常应原样抛出", unexpected);
    }
    check(nonBusyThrew && nonBusyAttempts.get() == 1, "非 Busy/Locked 异常必须 1 次即快速失败");

    AtomicInteger busyAttempts = new AtomicInteger();
    boolean exhausted = false;
    try {
      L076SqliteContentionGuard.runWithBusyRetry(
          4,
          1L,
          2L,
          () -> {
            busyAttempts.incrementAndGet();
            throw new SQLException("still busy", null, SQLITE_BUSY_SNAPSHOT);
          });
    } catch (SQLException expected) {
      exhausted = expected.getErrorCode() == SQLITE_BUSY_SNAPSHOT;
    } catch (Exception unexpected) {
      throw new AssertionError("耗尽重试后应抛出原始 SQLException", unexpected);
    }
    check(exhausted && busyAttempts.get() == 4, "持续 517 锁冲突应恰好尝试 maxAttempts 次后抛出");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    checks++;
  }
}
