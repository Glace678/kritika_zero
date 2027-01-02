// 【模块职责】复现原版 WAL 批写队列溢出与 128 笔整批中止缺陷，并验证 L099 防线胶囊零丢单与单库复用。
// 【上游入口与下游输出】通过 main() 独立运行于临时 SQLite 库，输出基线复现与防线验证回执，不接触生产数据。
// 【线程模型与不变量】并发压测线程共享受测引擎并严格关闭所有临时连接与文件；防线路径 finalDropped 必须为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 server-source/build.py，再用 JDK 21 编译运行本测试类。
package org.jfzr.loadlab;

import io.netty.util.concurrent.DefaultEventExecutorGroup;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L099_SqliteBatchBackpressureGuard;

public final class L099_BatchBackpressureGuardTest {
  private L099_BatchBackpressureGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l099-guard-test-");
    try {
      testBurstOverflow2300(workDir);
      testBatchAbort128AndErrorCount(workDir);
      testExactPerItemErrorCounting(workDir);
      testSavepointBusyRetryAndHelpers(workDir);
      testSharedEngineSingletonReuse(workDir);
      testSharedEngineRefCountPreventsPrematureClose(workDir);
      testCreateEngineOffLoopInterruptedNoLeak(workDir);
      System.out.println("L099_GUARD_TEST_ALL_PASS");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void testBurstOverflow2300(Path workDir) throws Exception {
    final int totalWrites = 2300;
    final long lockHoldMs = 2800L;

    // 1. Reproduce baseline SqliteWriteBatchEngine queue overflow (2048 fixed non-blocking queue).
    Path baseDbPath = workDir.resolve("d1-overflow-baseline.db");
    int baselineDropped = 0;
    try (Database db = new Database(baseDbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 15, 2)) {
      initLedgerTable(engine);
      CountDownLatch lockHeld = new CountDownLatch(1);
      Thread locker = startExternalWriteLocker(db, lockHeld, lockHoldMs);
      assertTrue(lockHeld.await(5, TimeUnit.SECONDS), "baseline locker did not acquire lock");

      List<CompletableFuture<Integer>> futures = new ArrayList<>(totalWrites);
      for (int i = 0; i < totalWrites; i++) {
        futures.add(engine.submit(false, conn -> insertLedgerRow(conn, 1)));
      }
      locker.join();
      for (CompletableFuture<Integer> future : futures) {
        try {
          future.get(15, TimeUnit.SECONDS);
        } catch (Exception ex) {
          baselineDropped++;
        }
      }
      System.out.printf(
          "[D1-Overflow-Baseline] total=%d queueFullDropped=%d engineErrors=%d%n",
          totalWrites, baselineDropped, engine.errors());
      assertTrue(
          baselineDropped > 0,
          "Expected baseline SqliteWriteBatchEngine to drop writes under 2300 burst");
    }

    // 2. Verify L099_SqliteBatchBackpressureGuard achieves 0 drops under 3000ms lock hold.
    Path guardDbPath = workDir.resolve("d1-overflow-capsule.db");
    L099_SqliteBatchBackpressureGuard.Config cfg =
        new L099_SqliteBatchBackpressureGuard.Config(2048, 5, 2, 128, 15_000L, 12, 15L, 300L);
    try (Database db = new Database(guardDbPath.toString());
        L099_SqliteBatchBackpressureGuard guard =
            L099_SqliteBatchBackpressureGuard.open(db, cfg)) {
      guard.write(true, L099_BatchBackpressureGuardTest::createLedgerSchema);
      CountDownLatch lockHeld = new CountDownLatch(1);
      Thread locker = startExternalWriteLocker(db, lockHeld, 3000L);
      assertTrue(lockHeld.await(5, TimeUnit.SECONDS), "capsule locker did not acquire lock");

      List<CompletableFuture<Integer>> futures = new ArrayList<>(totalWrites);
      for (int i = 0; i < totalWrites; i++) {
        futures.add(guard.submit(false, conn -> insertLedgerRow(conn, 1)));
      }
      locker.join();
      int dropped = 0;
      for (CompletableFuture<Integer> future : futures) {
        try {
          future.get(20, TimeUnit.SECONDS);
        } catch (Exception ex) {
          dropped++;
        }
      }

      long[] stats = guard.read(L099_BatchBackpressureGuardTest::queryLedgerStats);
      System.out.printf(
          "[D1-Overflow-Capsule] total=%d finalDropped=%d backpressureWaits=%d "
              + "maxQueueDepth=%d dbRows=%d dbSum=%d%n",
          totalWrites,
          dropped,
          guard.backpressureWaits(),
          guard.maxQueueDepth(),
          stats[0],
          stats[1]);
      assertEquals(0, dropped, "Capsule must drop 0 writes under 2300 burst");
      assertTrue(guard.backpressureWaits() > 0, "Expected backpressure waits to engage");
      assertEquals(totalWrites, stats[0], "Committed row count must equal 2300");
      assertEquals(totalWrites, stats[1], "Committed ledger sum must equal 2300");
    }
  }

  private static void testBatchAbort128AndErrorCount(Path workDir) throws Exception {
    final int batchSize = 128;
    final long lockHoldMs = 900L;

    // 1. Reproduce baseline 128-batch abort with errors() == 1.
    Path baseDbPath = workDir.resolve("d2-abort-baseline.db");
    try (Database db = new Database(baseDbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 15, 1)) {
      initLedgerTable(engine);
      engine.write(true, conn -> setBusyTimeout(conn, 40));

      CountDownLatch lockHeld = new CountDownLatch(1);
      Thread locker = startExternalWriteLocker(db, lockHeld, lockHoldMs);
      assertTrue(lockHeld.await(5, TimeUnit.SECONDS), "baseline abort locker timeout");

      List<CompletableFuture<Integer>> futures = new ArrayList<>(batchSize);
      for (int i = 0; i < batchSize; i++) {
        futures.add(engine.submit(false, conn -> insertLedgerRow(conn, 10)));
      }
      int aborted = 0;
      for (CompletableFuture<Integer> f : futures) {
        try {
          f.get(10, TimeUnit.SECONDS);
        } catch (Exception ex) {
          aborted++;
        }
      }
      locker.join();
      System.out.printf(
          "[D2-BatchAbort-Baseline] batch=%d busyBatchAborted=%d engineErrors=%d%n",
          batchSize, aborted, engine.errors());
      assertTrue(aborted >= 64, "Expected baseline batch abort under SQLITE_BUSY");
      assertTrue(
          engine.errors() < aborted,
          "Expected baseline engine.errors() to under-count aborted batch items");
    }

    // 2. Verify capsule retries with Full-Jitter + binary split and drops 0 items.
    Path guardDbPath = workDir.resolve("d2-abort-capsule.db");
    L099_SqliteBatchBackpressureGuard.Config cfg =
        new L099_SqliteBatchBackpressureGuard.Config(2048, 15, 1, 128, 15_000L, 14, 20L, 220L);
    try (Database db = new Database(guardDbPath.toString());
        L099_SqliteBatchBackpressureGuard guard =
            L099_SqliteBatchBackpressureGuard.open(db, cfg)) {
      guard.write(true, L099_BatchBackpressureGuardTest::createLedgerSchema);
      guard.write(true, conn -> setBusyTimeout(conn, 40));

      CountDownLatch lockHeld = new CountDownLatch(1);
      Thread locker = startExternalWriteLocker(db, lockHeld, lockHoldMs);
      assertTrue(lockHeld.await(5, TimeUnit.SECONDS), "capsule abort locker timeout");

      List<CompletableFuture<Integer>> futures = new ArrayList<>(batchSize);
      for (int i = 0; i < batchSize; i++) {
        futures.add(guard.submit(false, conn -> insertLedgerRow(conn, 10)));
      }
      int dropped = 0;
      for (CompletableFuture<Integer> f : futures) {
        try {
          f.get(15, TimeUnit.SECONDS);
        } catch (Exception ex) {
          dropped++;
        }
      }
      locker.join();

      long[] stats = guard.read(L099_BatchBackpressureGuardTest::queryLedgerStats);
      System.out.printf(
          "[D2-BatchAbort-Capsule] batch=%d finalDropped=%d busyRetries=%d batchSplits=%d "
              + "dbRows=%d dbSum=%d%n",
          batchSize, dropped, guard.busyRetries(), guard.batchSplits(), stats[0], stats[1]);
      assertEquals(0, dropped, "Capsule must achieve 0 dropped writes under 128-batch BUSY");
      assertTrue(guard.busyRetries() > 0, "Expected Full-Jitter busy retries");
      assertTrue(guard.batchSplits() > 0, "Expected binary batch split under prolonged lock");
      assertEquals(batchSize, stats[0], "All 128 rows must commit");
      assertEquals(batchSize * 10L, stats[1], "Ledger sum must match 1280");
    }
  }

  private static void testExactPerItemErrorCounting(Path workDir) throws Exception {
    Path dbPath = workDir.resolve("d3-exact-errors.db");
    L099_SqliteBatchBackpressureGuard.Config cfg =
        new L099_SqliteBatchBackpressureGuard.Config(256, 15, 1, 16, 5_000L, 1, 5L, 10L);
    try (Database db = new Database(dbPath.toString());
        L099_SqliteBatchBackpressureGuard guard =
            L099_SqliteBatchBackpressureGuard.open(db, cfg)) {
      guard.write(true, L099_BatchBackpressureGuardTest::createLedgerSchema);
      guard.write(true, conn -> setBusyTimeout(conn, 10));

      CountDownLatch lockHeld = new CountDownLatch(1);
      Thread locker = startExternalWriteLocker(db, lockHeld, 2000L);
      assertTrue(lockHeld.await(5, TimeUnit.SECONDS), "exact-error locker timeout");

      int batch = 16;
      List<CompletableFuture<Integer>> futures = new ArrayList<>(batch);
      for (int i = 0; i < batch; i++) {
        futures.add(guard.submit(false, conn -> insertLedgerRow(conn, 1)));
      }
      int failed = 0;
      for (CompletableFuture<Integer> f : futures) {
        try {
          f.get(10, TimeUnit.SECONDS);
        } catch (Exception ex) {
          failed++;
        }
      }
      locker.join();
      System.out.printf(
          "[D3-ExactErrorCount] failed=%d guardErrors=%d batchSplits=%d%n",
          failed, guard.errors(), guard.batchSplits());
      assertEquals(batch, failed, "All 16 writes should fail when lock exceeds tiny retry budget");
      assertEquals(batch, guard.errors(), "guard.errors() must equal exact failed item count");
    }
  }

  private static void testSavepointBusyRetryAndHelpers(Path workDir) throws Exception {
    assertTrue(
        L099_SqliteBatchBackpressureGuard.isBusyOrLocked(new SQLException("busy", "HY000", 5)),
        "Code 5 must be recognized as busy");
    assertTrue(
        L099_SqliteBatchBackpressureGuard.isBusyOrLocked(new SQLException("locked", "HY000", 6)),
        "Code 6 must be recognized as locked");
    assertTrue(
        L099_SqliteBatchBackpressureGuard.isBusyOrLocked(new SQLException("snapshot", "HY000", 517)),
        "Extended code 517 (SQLITE_BUSY_SNAPSHOT) must be recognized");
    assertTrue(
        L099_SqliteBatchBackpressureGuard.isBusyOrLocked(
            new RuntimeException(new SQLException("database is locked", "HY000", 0))),
        "Wrapped English lock message must be recognized");
    assertTrue(
        !L099_SqliteBatchBackpressureGuard.isBusyOrLocked(
            new SQLException("UNIQUE constraint failed", "23000", 19)),
        "Constraint violation must NOT be treated as busy");

    for (int attempt = 0; attempt < 8; attempt++) {
      long cap = Math.min(200L, 10L * (1L << attempt));
      for (int sample = 0; sample < 64; sample++) {
        long delay = L099_SqliteBatchBackpressureGuard.computeFullJitterDelayMs(attempt, 10L, 200L);
        assertTrue(delay >= 1L && delay <= cap, "Full-Jitter delay out of bounds: " + delay);
      }
    }

    Path dbPath = workDir.resolve("d4-savepoint-busy.db");
    try (Database db = new Database(dbPath.toString());
        L099_SqliteBatchBackpressureGuard guard = L099_SqliteBatchBackpressureGuard.open(db)) {
      guard.write(true, L099_BatchBackpressureGuardTest::createLedgerSchema);
      AtomicInteger attempts = new AtomicInteger();
      int inserted =
          guard.write(
              true,
              conn -> {
                if (attempts.incrementAndGet() <= 2) {
                  throw new SQLException("SQLITE_BUSY: simulated savepoint lock", "HY000", 5);
                }
                return insertLedgerRow(conn, 77);
              });
      long[] stats = guard.read(L099_BatchBackpressureGuardTest::queryLedgerStats);
      System.out.printf(
          "[D4-SavepointBusyRetry] attempts=%d busyRetries=%d dbSum=%d%n",
          attempts.get(), guard.busyRetries(), stats[1]);
      assertEquals(1, inserted, "Savepoint busy job must succeed after retry");
      assertEquals(3, attempts.get(), "Expected 2 busy retries + 1 success");
      assertTrue(guard.busyRetries() >= 2, "Expected busyRetries >= 2");
      assertEquals(77L, stats[1], "Committed sum must equal 77");
    }
  }

  private static void testSharedEngineSingletonReuse(Path workDir) throws Exception {
    Path subDir = workDir.resolve("nested");
    Files.createDirectories(subDir);
    Path canonical = workDir.resolve("shared-registry.db");
    Path alias = subDir.resolve("../shared-registry.db");

    try (Database db1 = new Database(canonical.toString());
        Database db2 = new Database(alias.toString())) {
      int acquired = 0;
      try {
        SqliteWriteBatchEngine e1 = L099_SqliteBatchBackpressureGuard.sharedEngineFor(db1, 5, 2);
        acquired++;
        SqliteWriteBatchEngine e2 = L099_SqliteBatchBackpressureGuard.sharedEngineFor(db2, 8, 3);
        acquired++;
        assertTrue(e1 == e2, "sharedEngineFor must return the same engine for normalized DB path");
        assertEquals(1, L099_SqliteBatchBackpressureGuard.sharedEngineCount(), "Expected 1 entry");

        e1.write(true, L099_BatchBackpressureGuardTest::createLedgerSchema);
        e2.write(true, conn -> insertLedgerRow(conn, 42));
        long[] stats = e1.read(L099_BatchBackpressureGuardTest::queryLedgerStats);
        assertEquals(42L, stats[1], "Shared engine write/read mismatch");
        System.out.printf(
            "[D5-SharedRegistry] sameInstance=%s sharedCount=%d dbSum=%d%n",
            e1 == e2, L099_SqliteBatchBackpressureGuard.sharedEngineCount(), stats[1]);
      } finally {
        for (int i = 0; i < acquired; i++) {
          L099_SqliteBatchBackpressureGuard.releaseSharedEngine(db1);
        }
      }
      assertEquals(0, db1.openLeaseCounts()[0], "db1 leases must be 0 after paired release");
    }
    assertEquals(0, L099_SqliteBatchBackpressureGuard.sharedEngineCount(), "Registry must be empty");
  }

  private static void testSharedEngineRefCountPreventsPrematureClose(Path workDir)
      throws Exception {
    Path dbPath = workDir.resolve("shared-refcount.db");
    try (Database db = new Database(dbPath.toString())) {
      SqliteWriteBatchEngine callerA = L099_SqliteBatchBackpressureGuard.sharedEngineFor(db, 5, 2);
      SqliteWriteBatchEngine callerB = L099_SqliteBatchBackpressureGuard.sharedEngineFor(db, 5, 2);
      assertTrue(callerA == callerB, "Caller A and B must share the same batch engine");
      assertEquals(1, L099_SqliteBatchBackpressureGuard.sharedEngineCount(), "Expected 1 entry");

      callerA.write(true, L099_BatchBackpressureGuardTest::createLedgerSchema);
      L099_SqliteBatchBackpressureGuard.releaseSharedEngine(db);
      assertEquals(
          1,
          L099_SqliteBatchBackpressureGuard.sharedEngineCount(),
          "Engine must stay registered while caller B still holds a reference");

      callerB.write(true, conn -> insertLedgerRow(conn, 99));
      long[] stats = callerB.read(L099_BatchBackpressureGuardTest::queryLedgerStats);
      assertEquals(99L, stats[1], "Caller B must still be able to write/read after A releases");

      L099_SqliteBatchBackpressureGuard.releaseSharedEngine(db);
      assertEquals(
          0,
          L099_SqliteBatchBackpressureGuard.sharedEngineCount(),
          "Registry must be empty after last reference releases");
      assertEquals(0, db.openLeaseCounts()[0], "Checked-out leases must drop to 0 after close");

      boolean rejectedAfterFinalRelease = false;
      try {
        callerB.write(true, conn -> insertLedgerRow(conn, 1));
      } catch (RejectedExecutionException expected) {
        rejectedAfterFinalRelease = true;
      }
      assertTrue(rejectedAfterFinalRelease, "Engine must be closed after final release");
      System.out.printf(
          "[D6-SharedRefCount] sharedCount=%d openLeases=%d rejectedAfterClose=%s%n",
          L099_SqliteBatchBackpressureGuard.sharedEngineCount(),
          db.openLeaseCounts()[0],
          rejectedAfterFinalRelease);
    }
  }

  private static void testCreateEngineOffLoopInterruptedNoLeak(Path workDir) throws Exception {
    Path dbPath = workDir.resolve("offloop-interrupted.db");
    DefaultEventExecutorGroup group = new DefaultEventExecutorGroup(1);
    try (Database db = new Database(dbPath.toString())) {
      AtomicReference<Throwable> thrown = new AtomicReference<>();
      AtomicBoolean interruptPreserved = new AtomicBoolean(false);
      group
          .next()
          .submit(
              () -> {
                Thread.currentThread().interrupt();
                try {
                  L099_SqliteBatchBackpressureGuard.sharedEngineFor(db, 5, 3);
                } catch (Throwable ex) {
                  thrown.set(ex);
                } finally {
                  interruptPreserved.set(Thread.interrupted());
                }
              })
          .get(10, TimeUnit.SECONDS);

      assertTrue(
          thrown.get() instanceof SQLException,
          "Interrupted off-loop sharedEngineFor must throw SQLException, got: " + thrown.get());
      assertTrue(interruptPreserved.get(), "Caller thread interrupt flag must be preserved");
      awaitNoNamedThreads("l099-wal-init", 5_000L);
      awaitNoNamedThreads("p9-WAL-writer", 5_000L);

      int openLeases = db.openLeaseCounts()[0];
      int sharedCount = L099_SqliteBatchBackpressureGuard.sharedEngineCount();
      int aliveWalWriters = countAliveThreads("p9-WAL-writer");
      System.out.printf(
          "[D7-OffLoopInterrupted] thrown=%s sharedCount=%d openLeases=%d aliveWalWriters=%d%n",
          thrown.get().getClass().getSimpleName(), sharedCount, openLeases, aliveWalWriters);
      assertEquals(0, sharedCount, "Interrupted init must not leave entry in SHARED_ENGINES");
      assertEquals(0, openLeases, "Interrupted init must not leak checked-out DB leases");
      assertEquals(0, aliveWalWriters, "Interrupted init must not leak p9-WAL-writer threads");
    } finally {
      group.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void awaitNoNamedThreads(String name, long timeoutMs) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    while (countAliveThreads(name) > 0 && System.nanoTime() < deadline) {
      Thread.sleep(20L);
    }
  }

  private static int countAliveThreads(String name) {
    int count = 0;
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.isAlive() && name.equals(thread.getName())) {
        count++;
      }
    }
    return count;
  }

  private static void initLedgerTable(SqliteWriteBatchEngine engine) throws Exception {
    engine.write(true, L099_BatchBackpressureGuardTest::createLedgerSchema);
  }

  private static Integer createLedgerSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS ledger("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, amount INTEGER NOT NULL)");
    }
    return 0;
  }

  private static Integer setBusyTimeout(Connection conn, int ms) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA busy_timeout=" + ms);
    }
    return ms;
  }

  private static Integer insertLedgerRow(Connection conn, int amount) throws SQLException {
    try (var ps = conn.prepareStatement("INSERT INTO ledger(amount) VALUES(?)")) {
      ps.setInt(1, amount);
      return ps.executeUpdate();
    }
  }

  private static long[] queryLedgerStats(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*), COALESCE(SUM(amount), 0) FROM ledger")) {
      rs.next();
      return new long[] {rs.getLong(1), rs.getLong(2)};
    }
  }

  private static Thread startExternalWriteLocker(
      Database db, CountDownLatch lockHeld, long holdMs) {
    return Thread.ofPlatform()
        .name("l099-external-locker")
        .daemon(true)
        .start(
            () -> {
              try (Connection conn = db.open();
                  Statement st = conn.createStatement()) {
                st.execute("BEGIN IMMEDIATE");
                st.execute("INSERT INTO ledger(amount) VALUES(0)");
                lockHeld.countDown();
                Thread.sleep(holdMs);
                st.execute("ROLLBACK");
              } catch (Exception ex) {
                lockHeld.countDown();
                throw new RuntimeException("External write locker failed", ex);
              }
            });
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void deleteTree(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
      // Temp directory cleanup best-effort.
    }
  }
}
