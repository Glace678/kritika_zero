// 【模块职责】验证 SqliteWriteBatchEngine 的只读连接归还重置、onCommit 异常隔离、onRollback 钩子与排空期忙重试。
// 【上游入口与下游输出】独立 main 入口在临时 SQLite 库运行，断言引擎状态与落库结果一致。
// 【线程模型与不变量】所有测试在临时目录隔离运行，结束后清理连接与临时文件，不依赖外部服务。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改引擎提交、回滚、读池或排空策略后必须重新运行本回归测试。
package org.jfzr;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;

public final class SqliteWriteBatchEngineRegression {
  private SqliteWriteBatchEngineRegression() {}

  public static void main(String[] args) throws Exception {
    Path folder = args.length > 0
        ? Path.of(args[0])
        : Files.createTempDirectory("sqlite-batch-engine-reg-");
    boolean ownFolder = args.length == 0;
    try {
      checkDirtyReaderAutoReset(folder);
      checkBrokenReaderRetiredAndRebuilt(folder);
      checkOnCommitRuntimeExceptionIsolated(folder);
      checkOnCommitErrorReportedWithoutAbortingCommittedBatch(folder);
      checkOnRollbackWholeBatchAndSavepoint(folder);
      checkShutdownDrainBusyRetrySucceeds(folder);
      System.out.println("SQLITE_WRITE_BATCH_ENGINE_REGRESSION ALL_PASSED");
    } finally {
      if (ownFolder) {
        deleteDirectoryQuietly(folder);
      }
    }
  }

  private static void checkDirtyReaderAutoReset(Path folder) throws Exception {
    Path path = folder.resolve("dirty-reader-reset.db");
    try (Database db = new Database(path.toString());
        var engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      engine.write(true, link -> execute(link, "CREATE TABLE items(value INTEGER)"));
      engine.write(true, link -> execute(link, "INSERT INTO items VALUES(7)"));

      engine.read(link -> {
        link.setAutoCommit(false);
        execute(link, "PRAGMA query_only=OFF");
        return scalar(link, "SELECT count(*) FROM items");
      });

      assertReaderCleanAndReadOnly(engine);

      engine.read(link -> {
        link.setAutoCommit(false);
        return 0;
      });
      assertReaderCleanAndReadOnly(engine);
    } finally {
      deleteDbFiles(path);
    }
    System.out.println("CHECK_DIRTY_READER_AUTO_RESET OK");
  }

  private static void assertReaderCleanAndReadOnly(SqliteWriteBatchEngine engine) throws Exception {
    boolean autoCommit = engine.read(Connection::getAutoCommit);
    int queryOnly = engine.read(link -> scalar(link, "PRAGMA query_only"));
    if (!autoCommit || queryOnly != 1) {
      throw new AssertionError(
          "dirty reader was not reset: autoCommit=" + autoCommit + ", query_only=" + queryOnly);
    }
    try {
      engine.read(link -> execute(link, "INSERT INTO items VALUES(99)"));
      throw new AssertionError("reader connection allowed write after reset");
    } catch (SQLException expected) {
      // Expected: PRAGMA query_only=ON blocks writes.
    }
  }

  private static void checkBrokenReaderRetiredAndRebuilt(Path folder) throws Exception {
    Path path = folder.resolve("broken-reader-retire.db");
    Connection rebuiltReader;
    try (Database db = new Database(path.toString())) {
      try (var engine = new SqliteWriteBatchEngine(db, 5, 1)) {
        Queue<Connection> pool = readerPool(engine);
        Connection real = pool.poll();
        Connection broken = wrapBrokenResetReader(real);
        pool.add(broken);

        engine.read(link -> {
          link.setAutoCommit(false);
          return scalar(link, "SELECT 1");
        });

        if (!real.isClosed() || !pool.isEmpty()) {
          throw new AssertionError("broken reader was not closed and evicted on return");
        }
        int probe = engine.read(link -> scalar(link, "SELECT 1"));
        rebuiltReader = engine.read(link -> link);
        if (probe != 1
            || rebuiltReader == real
            || rebuiltReader.isClosed()
            || !rebuiltReader.getAutoCommit()
            || engine.read(link -> scalar(link, "PRAGMA query_only")) != 1) {
          throw new AssertionError("engine did not rebuild healthy reader on demand");
        }
      }
      if (!rebuiltReader.isClosed()) {
        throw new AssertionError("rebuilt reader was not closed on engine shutdown");
      }
    } finally {
      deleteDbFiles(path);
    }
    System.out.println("CHECK_BROKEN_READER_RETIRED_AND_REBUILT OK");
  }

  private static Connection wrapBrokenResetReader(Connection delegate) {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (proxy, method, args) -> {
          if ("rollback".equals(method.getName())) {
            throw new SQLException("simulated reader rollback failure");
          }
          return invokeUnwrapped(delegate, method, args);
        });
  }

  private static void checkOnCommitRuntimeExceptionIsolated(Path folder) throws Exception {
    Path path = folder.resolve("oncommit-runtime-isolated.db");
    try (Database db = new Database(path.toString());
        var engine = new SqliteWriteBatchEngine(db, 15, 1)) {
      engine.write(true, link -> execute(link, "CREATE TABLE commits(value INTEGER)"));

      var started = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var holding = holdWriter(engine, started, release);
      await(started);

      var secondCallbackValue = new AtomicInteger();
      var f1 = engine.submit(
          false,
          link -> execute(link, "INSERT INTO commits VALUES(10)"),
          val -> {
            throw new IllegalStateException("simulated onCommit cache failure");
          });
      var f2 = engine.submit(
          true,
          link -> {
            execute(link, "INSERT INTO commits VALUES(20)");
            return 20;
          },
          secondCallbackValue::set);

      release.countDown();
      holding.get(5, TimeUnit.SECONDS);

      if (f1.get(5, TimeUnit.SECONDS) != 1 || f2.get(5, TimeUnit.SECONDS) != 20) {
        throw new AssertionError("committed futures did not return expected values");
      }
      if (secondCallbackValue.get() != 20) {
        throw new AssertionError("sibling onCommit callback was skipped after first failure");
      }
      if (!engine.isCacheRefreshRequired()
          || !engine.consumeCacheRefreshRequired()
          || engine.isCacheRefreshRequired()) {
        throw new AssertionError("cacheRefreshRequired flag did not toggle as expected");
      }
      if (engine.read(link -> scalar(link, "SELECT sum(value) FROM commits")) != 30) {
        throw new AssertionError("committed rows missing from SQLite");
      }
      engine.write(true, link -> execute(link, "INSERT INTO commits VALUES(5)"));
      if (engine.read(link -> scalar(link, "SELECT sum(value) FROM commits")) != 35) {
        throw new AssertionError("engine was unusable after onCommit RuntimeException");
      }
    } finally {
      deleteDbFiles(path);
    }
    System.out.println("CHECK_ONCOMMIT_RUNTIME_ISOLATED OK");
  }

  private static void checkOnCommitErrorReportedWithoutAbortingCommittedBatch(Path folder)
      throws Exception {
    Path path = folder.resolve("oncommit-error-reported.db");
    try (Database db = new Database(path.toString());
        var engine = new SqliteWriteBatchEngine(db, 15, 1)) {
      engine.write(true, link -> execute(link, "CREATE TABLE fatal_commits(value INTEGER)"));

      var started = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var holding = holdWriter(engine, started, release);
      await(started);

      var siblingRan = new AtomicBoolean();
      var boom = new AssertionError("simulated fatal onCommit Error");
      var f1 = engine.submit(
          false,
          link -> execute(link, "INSERT INTO fatal_commits VALUES(1)"),
          val -> {
            throw boom;
          });
      var f2 = engine.submit(
          true,
          link -> execute(link, "INSERT INTO fatal_commits VALUES(2)"),
          val -> siblingRan.set(true));

      release.countDown();
      holding.get(5, TimeUnit.SECONDS);

      if (f1.get(5, TimeUnit.SECONDS) != 1 || f2.get(5, TimeUnit.SECONDS) != 1) {
        throw new AssertionError("committed batch futures were overwritten by onCommit Error");
      }
      if (!siblingRan.get() || !engine.isCacheRefreshRequired()) {
        throw new AssertionError("sibling onCommit did not run or cacheRefreshRequired not set");
      }
      if (engine.read(link -> scalar(link, "SELECT sum(value) FROM fatal_commits")) != 3) {
        throw new AssertionError("committed rows missing after onCommit Error");
      }
      assertWorkerRecordedFatal(engine, boom);
    } finally {
      deleteDbFiles(path);
    }
    System.out.println("CHECK_ONCOMMIT_ERROR_REPORTED OK");
  }

  private static void assertWorkerRecordedFatal(SqliteWriteBatchEngine engine, Error expected)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (System.nanoTime() < deadline) {
      Throwable cause = failureOf(engine.submit(true, link -> 1));
      if (cause instanceof IllegalStateException && cause.getCause() == expected) {
        return;
      }
      if (cause == expected) {
        return;
      }
      Thread.sleep(5);
    }
    throw new AssertionError("worker did not record fatal onCommit Error");
  }

  private static void checkOnRollbackWholeBatchAndSavepoint(Path folder) throws Exception {
    Path path = folder.resolve("onrollback-hooks.db");
    try (Database db = new Database(path.toString());
        var engine = new SqliteWriteBatchEngine(db, 15, 1)) {
      engine.write(true, link -> execute(link, "CREATE TABLE rb_items(value INTEGER)"));
      engine.write(true, link -> execute(link, "CREATE TRIGGER rb_guard BEFORE INSERT ON rb_items "
          + "WHEN new.value=99 BEGIN SELECT RAISE(ROLLBACK,'whole batch rollback'); END"));

      verifyWholeBatchRollbackCallbacks(engine);
      verifySavepointRollbackCallback(engine);
    } finally {
      deleteDbFiles(path);
    }
    System.out.println("CHECK_ONROLLBACK_HOOKS OK");
  }

  private static void verifyWholeBatchRollbackCallbacks(SqliteWriteBatchEngine engine)
      throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var holding = holdWriter(engine, started, release);
    await(started);

    var commitCount = new AtomicInteger();
    var rb1 = new AtomicReference<Throwable>();
    var rb2 = new AtomicReference<Throwable>();
    var f1 = engine.submit(
        false,
        link -> execute(link, "INSERT INTO rb_items VALUES(1)"),
        val -> commitCount.incrementAndGet(),
        err -> {
          rb1.set(err);
          throw new RuntimeException("simulated onRollback failure");
        });
    var f2 = engine.submit(
        true,
        link -> execute(link, "INSERT INTO rb_items VALUES(99)"),
        val -> commitCount.incrementAndGet(),
        rb2::set);

    release.countDown();
    holding.get(5, TimeUnit.SECONDS);

    Throwable err1 = failureOf(f1);
    Throwable err2 = failureOf(f2);
    if (commitCount.get() != 0 || rb1.get() != err2 || rb2.get() != err2 || err1 != err2) {
      throw new AssertionError("whole-batch onRollback did not fire consistently for all jobs");
    }
    if (engine.read(link -> scalar(link, "SELECT count(*) FROM rb_items")) != 0) {
      throw new AssertionError("rolled-back batch left rows in database");
    }
  }

  private static void verifySavepointRollbackCallback(SqliteWriteBatchEngine engine)
      throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var holding = holdWriter(engine, started, release);
    await(started);

    var failedJobCommit = new AtomicBoolean();
    var failedJobRollback = new AtomicReference<Throwable>();
    var okJobCommit = new AtomicInteger();
    var okJobRollback = new AtomicBoolean();

    var f1 = engine.submit(
        false,
        link -> {
          execute(link, "INSERT INTO rb_items VALUES(11)");
          throw new IllegalStateException("single savepoint reject");
        },
        val -> failedJobCommit.set(true),
        failedJobRollback::set);
    var f2 = engine.submit(
        true,
        link -> {
          execute(link, "INSERT INTO rb_items VALUES(22)");
          return 22;
        },
        okJobCommit::set,
        err -> okJobRollback.set(true));

    release.countDown();
    holding.get(5, TimeUnit.SECONDS);

    Throwable f1Err = failureOf(f1);
    if (f2.get(5, TimeUnit.SECONDS) != 22
        || failedJobCommit.get()
        || failedJobRollback.get() != f1Err
        || okJobCommit.get() != 22
        || okJobRollback.get()) {
      throw new AssertionError("savepoint rollback/commit callback dispatch mismatch");
    }
    if (engine.read(link -> scalar(link, "SELECT sum(value) FROM rb_items")) != 22) {
      throw new AssertionError("committed sibling row not preserved after savepoint rollback");
    }
  }

  private static void checkShutdownDrainBusyRetrySucceeds(Path folder) throws Exception {
    Path path = folder.resolve("shutdown-drain-busy.db");
    try (Database db = new Database(path.toString())) {
      runDrainBusyScenario(db);
      try (Connection fresh = db.open()) {
        if (scalar(fresh, "SELECT sum(value) FROM drain_busy") != 6) {
          throw new AssertionError("drained writes were not persisted after busy retry");
        }
      }
    } finally {
      deleteDbFiles(path);
    }
    System.out.println("CHECK_SHUTDOWN_DRAIN_BUSY_RETRY OK");
  }

  private static void runDrainBusyScenario(Database db) throws Exception {
    var engine = new SqliteWriteBatchEngine(db, 10, 1);
    try (Connection blocker = db.open()) {
      engine.write(true, link -> execute(link, "CREATE TABLE drain_busy(value INTEGER)"));
      engine.write(true, link -> execute(link, "PRAGMA busy_timeout=0"));

      var started = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var lockError = new AtomicReference<Exception>();
      var releaserRef = new AtomicReference<Thread>();
      var holding = engine.submit(
          true,
          link -> {
            started.countDown();
            await(release);
            return 0;
          },
          val -> acquireBlockerAndScheduleRelease(blocker, lockError, releaserRef));
      await(started);

      List<CompletableFuture<Integer>> pending = new ArrayList<>();
      for (int i = 1; i <= 3; i++) {
        int val = i;
        pending.add(engine.submit(false, link -> execute(link, "INSERT INTO drain_busy VALUES(" + val + ")")));
      }

      var closeError = new AtomicReference<Exception>();
      Thread closer = startEngineCloser(engine, closeError);
      waitUntilStopped(engine);
      release.countDown();
      awaitDrainCompletion(closer, releaserRef, closeError, lockError);
      verifyDrainedFutures(engine, holding, pending);
    } finally {
      engine.close();
    }
  }

  private static Thread startEngineCloser(
      SqliteWriteBatchEngine engine, AtomicReference<Exception> closeError) {
    return Thread.ofPlatform().name("test-drain-busy-closer").start(() -> {
      try {
        engine.close();
      } catch (Exception ex) {
        closeError.set(ex);
      }
    });
  }

  private static void awaitDrainCompletion(
      Thread closer,
      AtomicReference<Thread> releaserRef,
      AtomicReference<Exception> closeError,
      AtomicReference<Exception> lockError)
      throws InterruptedException {
    closer.join(5000);
    Thread releaser = releaserRef.get();
    if (releaser != null) {
      releaser.join(5000);
    }
    if (closer.isAlive() || closeError.get() != null
        || (releaser != null && releaser.isAlive()) || lockError.get() != null) {
      throw new AssertionError(
          "shutdown drain with transient SQLITE_BUSY failed",
          closeError.get() != null ? closeError.get() : lockError.get());
    }
  }

  private static void verifyDrainedFutures(
      SqliteWriteBatchEngine engine,
      CompletableFuture<Integer> holding,
      List<CompletableFuture<Integer>> pending)
      throws Exception {
    holding.get(5, TimeUnit.SECONDS);
    for (var future : pending) {
      if (future.get(5, TimeUnit.SECONDS) != 1) {
        throw new AssertionError("drained write did not insert 1 row");
      }
    }
    if (engine.errors() != 0) {
      throw new AssertionError("unexpected engine errors during drain busy retry: " + engine.errors());
    }
  }

  private static void acquireBlockerAndScheduleRelease(
      Connection blocker, AtomicReference<Exception> lockError, AtomicReference<Thread> releaserRef) {
    try {
      execute(blocker, "BEGIN IMMEDIATE");
      Thread releaser = Thread.ofPlatform().name("test-drain-busy-releaser").start(() -> {
        try {
          Thread.sleep(35);
          execute(blocker, "ROLLBACK");
        } catch (Exception ex) {
          lockError.compareAndSet(null, ex);
        }
      });
      releaserRef.set(releaser);
    } catch (Exception ex) {
      lockError.compareAndSet(null, ex);
    }
  }

  private static CompletableFuture<Integer> holdWriter(
      SqliteWriteBatchEngine engine, CountDownLatch started, CountDownLatch release) {
    return engine.submit(true, link -> {
      started.countDown();
      await(release);
      return 0;
    });
  }

  private static void waitUntilStopped(SqliteWriteBatchEngine engine) throws Exception {
    Field stoppedField = SqliteWriteBatchEngine.class.getDeclaredField("stopped");
    stoppedField.setAccessible(true);
    AtomicBoolean stopped = (AtomicBoolean) stoppedField.get(engine);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (!stopped.get()) {
      if (System.nanoTime() >= deadline) {
        throw new AssertionError("engine did not enter stopped state");
      }
      Thread.sleep(1);
    }
  }

  @SuppressWarnings("unchecked")
  private static Queue<Connection> readerPool(SqliteWriteBatchEngine engine) throws Exception {
    Field readersField = SqliteWriteBatchEngine.class.getDeclaredField("readers");
    readersField.setAccessible(true);
    return (Queue<Connection>) readersField.get(engine);
  }

  private static Throwable failureOf(CompletableFuture<?> future) throws Exception {
    try {
      future.get(5, TimeUnit.SECONDS);
      throw new AssertionError("expected future to fail");
    } catch (ExecutionException expected) {
      return expected.getCause();
    }
  }

  private static int execute(Connection link, String sql) throws SQLException {
    try (Statement statement = link.createStatement()) {
      return statement.executeUpdate(sql);
    }
  }

  private static int scalar(Connection link, String sql) throws SQLException {
    try (Statement statement = link.createStatement();
        ResultSet row = statement.executeQuery(sql)) {
      if (!row.next()) {
        throw new AssertionError("expected scalar result");
      }
      return row.getInt(1);
    }
  }

  private static void await(CountDownLatch latch) throws InterruptedException {
    if (!latch.await(8, TimeUnit.SECONDS)) {
      throw new AssertionError("timed out waiting for latch");
    }
  }

  private static Object invokeUnwrapped(
      Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException failure) {
      throw failure.getTargetException();
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath.toString() + "-wal"));
    Files.deleteIfExists(Path.of(dbPath.toString() + "-shm"));
  }

  private static void deleteDirectoryQuietly(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
