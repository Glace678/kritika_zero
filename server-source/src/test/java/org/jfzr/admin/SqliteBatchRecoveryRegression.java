// 【职责】同库真实 SQLite 连接的重建、忙重试、提交回执和停服排空回归。
// 【入口】由 SqliteBatchCloseRegression 调用；只使用用例自建的数据库。
// 【不变量】按原始请求顺序保留提交回执与实际失败原因。
// 【验证】与关闭用例共用相同的 SQL、计时和异常断言。
package org.jfzr.admin;

import static org.jfzr.admin.SqliteBatchCloseRegression.*;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;

final class SqliteBatchRecoveryRegression {
  private SqliteBatchRecoveryRegression() {}

  static void checkWriterRecovery(Path folder) throws Exception {
    Path path = folder.resolve("batch-writer-recovery.db");
    try (Database db = new Database(path.toString());
        var engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      engine.write(true, link -> execute(link, "CREATE TABLE recovered(value INTEGER)"));
      Connection firstWriter = engine.write(true, link -> link);
      firstWriter.close();
      engine.write(true, link -> execute(link, "INSERT INTO recovered VALUES(1)"));
      Connection dirtyWriter = engine.write(true, link -> link);
      if (dirtyWriter == firstWriter) {
        throw new AssertionError("closed writer was not replaced");
      }
      execute(dirtyWriter, "BEGIN IMMEDIATE");
      Throwable dirtyFailure = failure(engine.submit(true,
          link -> execute(link, "INSERT INTO recovered VALUES(2)")));
      if (dirtyFailure == null) {
        throw new AssertionError("expected dirty transaction failure");
      }
      engine.write(true, link -> execute(link, "INSERT INTO recovered VALUES(3)"));
      if (!dirtyWriter.isClosed()) {
        throw new AssertionError("dirty writer connection was not retired");
      }
      if (engine.read(link -> scalar(link, "SELECT sum(value) FROM recovered")) != 4) {
        throw new AssertionError("writer recovery lost or duplicated writes");
      }
    } finally {
      Files.deleteIfExists(path);
    }
    System.out.println("WAL_WRITER_RECOVERY closed and dirty-transaction writer rebuilt cleanly");
  }

  static void checkBusyRetry(Path folder) throws Exception {
    Path path = folder.resolve("batch-busy-retry.db");
    try (Database db = new Database(path.toString());
        var engine = new SqliteWriteBatchEngine(db, 10, 1)) {
      engine.write(true, link -> execute(link, "CREATE TABLE busy_items(value INTEGER)"));
      engine.write(true, link -> execute(link, "PRAGMA busy_timeout=0"));
      var unlockError = new AtomicReference<Exception>();
      try (Connection blocker = db.open()) {
        execute(blocker, "BEGIN IMMEDIATE");
        Thread releaser = Thread.ofPlatform().name("test-busy-releaser").start(() -> {
          try {
            Thread.sleep(60);
            execute(blocker, "ROLLBACK");
          } catch (Exception failure) {
            unlockError.set(failure);
          }
        });
        List<CompletableFuture<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
          int value = i + 1;
          futures.add(engine.submit(false, link -> execute(link, "INSERT INTO busy_items VALUES(" + value + ")")));
        }
        futures.add(engine.submit(true, link -> execute(link, "INSERT INTO busy_items VALUES(8)")));
        for (CompletableFuture<Integer> future : futures) {
          future.get(5, TimeUnit.SECONDS);
        }
        releaser.join(5000);
        if (releaser.isAlive() || unlockError.get() != null) {
          throw new AssertionError("busy lock releaser failed", unlockError.get());
        }
      }
      if (engine.errors() != 0 || engine.read(link -> scalar(link, "SELECT count(*) FROM busy_items")) != 8) {
        throw new AssertionError("transient SQLITE_BUSY retry failed or dropped batch items");
      }
    } finally {
      Files.deleteIfExists(path);
    }
    System.out.println("WAL_BUSY_RETRY transient SQLITE_BUSY recovered without failing batch");
  }

  static void checkShutdownDrainAndClosedSubmit(Path folder) throws Exception {
    Path path = folder.resolve("batch-shutdown-drain.db");
    try (Database db = new Database(path.toString())) {
      var engine = new SqliteWriteBatchEngine(db, 10, 1);
      long commitsAfterDrain;
      try {
        engine.write(true, link -> execute(link, "CREATE TABLE drained(value INTEGER)"));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holding = engine.submit(true, link -> {
          started.countDown();
          await(release);
          return 0;
        });
        await(started);
        List<CompletableFuture<Integer>> pending = new ArrayList<>(200);
        for (int i = 1; i <= 200; i++) {
          int value = i;
          pending.add(engine.submit(false, link -> execute(link, "INSERT INTO drained VALUES(" + value + ")")));
        }
        var closeError = new AtomicReference<Exception>();
        Thread closer = Thread.ofPlatform().name("test-shutdown-drain-closer").start(() -> {
          try {
            engine.close();
          } catch (Exception failure) {
            closeError.set(failure);
          }
        });
        try {
          waitUntilBlockedOrDone(closer);
        } finally {
          release.countDown();
        }
        closer.join(5000);
        if (closer.isAlive() || closeError.get() != null) {
          throw new AssertionError("shutdown drain close failed", closeError.get());
        }
        holding.get(5, TimeUnit.SECONDS);
        for (CompletableFuture<Integer> future : pending) {
          future.get(5, TimeUnit.SECONDS);
        }
        commitsAfterDrain = engine.commits();
        if (commitsAfterDrain > 10) {
          throw new AssertionError("shutdown drain degraded to per-item commits: " + commitsAfterDrain);
        }
        assertClosedSubmit(engine);
      } finally {
        engine.close();
      }
      try (Connection fresh = db.open()) {
        if (scalar(fresh, "SELECT count(*) FROM drained") != 200) {
          throw new AssertionError("shutdown drain did not persist all 200 writes");
        }
      }
      System.out.println("WAL_SHUTDOWN_DRAIN batched drain commits=" + commitsAfterDrain
          + " closed submit rejected cleanly");
    } finally {
      Files.deleteIfExists(path);
    }
  }

  private static void assertClosedSubmit(SqliteWriteBatchEngine engine) throws Exception {
    long errorsBefore = engine.errors();
    Throwable closedCause = failure(engine.submit(true, link -> 1));
    if (!(closedCause instanceof RejectedExecutionException)
        || !"WAL batch engine closed".equals(closedCause.getMessage())
        || engine.errors() != errorsBefore + 1) {
      throw new AssertionError("closed submit did not report expected message or increment errors", closedCause);
    }
  }

  static void checkReaderRecovery(Path folder) throws Exception {
    Path path = folder.resolve("batch-reader-recovery.db");
    Connection finalReader;
    try (Database db = new Database(path.toString())) {
      try (var engine = new SqliteWriteBatchEngine(db, 5, 1)) {
        Connection firstReader = engine.read(link -> link);
        firstReader.close();
        int probe = engine.read(link -> scalar(link, "SELECT 1"));
        Connection rebuilt = engine.read(link -> link);
        if (probe != 1 || rebuilt == firstReader || rebuilt.isClosed()
            || engine.read(link -> scalar(link, "PRAGMA query_only")) != 1) {
          throw new AssertionError("closed reader was not rebuilt as query_only connection");
        }
        int callbackValue = engine.read(link -> {
          link.close();
          return 7;
        });
        int afterCallbackProbe = engine.read(link -> scalar(link, "SELECT 1"));
        finalReader = engine.read(link -> link);
        if (callbackValue != 7 || afterCallbackProbe != 1 || finalReader == rebuilt
            || finalReader.isClosed()
            || engine.read(link -> scalar(link, "PRAGMA query_only")) != 1) {
          throw new AssertionError("reader closed inside callback was not rebuilt cleanly");
        }
      }
      if (!finalReader.isClosed()) {
        throw new AssertionError("rebuilt reader lease was not closed on engine shutdown");
      }
    } finally {
      Files.deleteIfExists(path);
    }
    System.out.println("WAL_READER_RECOVERY closed reader rebuilt with query_only=ON");
  }

  static void checkPostCommitCleanup(Path folder) throws Exception {
    Path path = folder.resolve("batch-post-commit-cleanup.db");
    try (Database db = new Database(path.toString());
        var engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      engine.write(true, link -> execute(link, "CREATE TABLE post_commit_ok(value INTEGER)"));
      Connection realWriter = engine.write(true, link -> link);
      var statementClosed = new AtomicBoolean();
      var autoCommitState = new AtomicBoolean(false);
      var rollbackAfterCommit = new AtomicBoolean();
      var committedSeen = new AtomicBoolean();
      Connection proxy = wrapPostCommitWriter(
          realWriter, statementClosed, autoCommitState, committedSeen, rollbackAfterCommit);
      long commitsBefore = engine.commits();
      long errorsBefore = engine.errors();
      setWriterField(engine, proxy);
      try {
        int inserted = engine.write(true, link -> execute(link, "INSERT INTO post_commit_ok VALUES(42)"));
        if (inserted != 1 || !statementClosed.get() || !committedSeen.get()
            || rollbackAfterCommit.get() || !autoCommitState.get()
            || engine.commits() != commitsBefore + 1 || engine.errors() != errorsBefore
            || engine.read(link -> scalar(link, "SELECT sum(value) FROM post_commit_ok")) != 42) {
          throw new AssertionError("post-commit cleanup failure corrupted batch result or autoCommit");
        }
      } finally {
        setWriterField(engine, realWriter);
      }
    } finally {
      Files.deleteIfExists(path);
    }
    System.out.println("WAL_POST_COMMIT_CLEANUP commit preserved, no rollback, autoCommit restored");
  }

  private static Connection wrapPostCommitWriter(
      Connection delegate,
      AtomicBoolean statementClosed,
      AtomicBoolean autoCommitState,
      AtomicBoolean committedSeen,
      AtomicBoolean rollbackAfterCommit) {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (proxy, method, args) -> {
          String name = method.getName();
          if ("getAutoCommit".equals(name)) {
            return autoCommitState.get();
          }
          if ("setAutoCommit".equals(name)) {
            autoCommitState.set((Boolean) args[0]);
            return null;
          }
          if ("createStatement".equals(name) && (args == null || args.length == 0)) {
            Statement realStatement = delegate.createStatement();
            return wrapPostCommitStatement(
                realStatement, statementClosed, committedSeen, rollbackAfterCommit);
          }
          return invokeUnwrapped(delegate, method, args);
        });
  }

  private static Statement wrapPostCommitStatement(
      Statement delegate,
      AtomicBoolean statementClosed,
      AtomicBoolean committedSeen,
      AtomicBoolean rollbackAfterCommit) {
    var batchStatement = new AtomicBoolean();
    return (Statement) Proxy.newProxyInstance(
        Statement.class.getClassLoader(),
        new Class<?>[] {Statement.class},
        (proxy, method, args) -> {
          String name = method.getName();
          if ("execute".equals(name) && args != null && args.length == 1 && args[0] instanceof String sql) {
            if (sql.startsWith("SAVEPOINT")) {
              batchStatement.set(true);
            } else if ("COMMIT".equalsIgnoreCase(sql)) {
              committedSeen.set(true);
            } else if ("ROLLBACK".equalsIgnoreCase(sql) && committedSeen.get()) {
              rollbackAfterCommit.set(true);
            }
          }
          if ("close".equals(name) && batchStatement.get()) {
            statementClosed.set(true);
            delegate.close();
            throw new SQLException("simulated post-commit statement close failure");
          }
          return invokeUnwrapped(delegate, method, args);
        });
  }

  static void checkWorkerFatalNoHang(Path folder) throws Exception {
    Path path = folder.resolve("batch-worker-fatal.db");
    try (Database db = new Database(path.toString())) {
      var engine = new SqliteWriteBatchEngine(db, 5, 1);
      Connection realWriter = engine.write(true, link -> link);
      var armFatal = new AtomicBoolean();
      Connection fatalWriter = (Connection) Proxy.newProxyInstance(
          Connection.class.getClassLoader(),
          new Class<?>[] {Connection.class},
          (proxy, method, args) -> {
            if ("isClosed".equals(method.getName()) && armFatal.get()) {
              throw new AssertionError("simulated fatal writer error");
            }
            return invokeUnwrapped(realWriter, method, args);
          });
      setWriterField(engine, fatalWriter);
      try {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holding = engine.submit(true, link -> {
          started.countDown();
          await(release);
          return 0;
        });
        await(started);
        var trigger = engine.submit(true, link -> {
          armFatal.set(true);
          throw new Error("trigger fatal recovery");
        });
        var queued1 = engine.submit(false, link -> 1);
        var queued2 = engine.submit(false, link -> 2);
        release.countDown();
        holding.get(5, TimeUnit.SECONDS);
        Throwable triggerCause = failure(trigger);
        Throwable queued1Cause = failure(queued1);
        Throwable queued2Cause = failure(queued2);
        Throwable afterFatal = failure(engine.submit(true, link -> 3));
        if (!(triggerCause instanceof AssertionError)
            || !triggerCause.getMessage().contains("simulated fatal writer error")
            || queued1Cause != triggerCause
            || queued2Cause != triggerCause
            || !(afterFatal instanceof IllegalStateException)
            || afterFatal.getCause() != triggerCause) {
          throw new AssertionError("fatal writer loop did not fail all pending and new futures", triggerCause);
        }
      } finally {
        armFatal.set(false);
        setWriterField(engine, realWriter);
        engine.close();
      }
      if (!realWriter.isClosed()) {
        throw new AssertionError("writer connection was not closed after fatal loop exit");
      }
    } finally {
      Files.deleteIfExists(path);
    }
    System.out.println("WAL_WORKER_FATAL pending and subsequent futures failed without hanging");
  }

  private static void setWriterField(SqliteWriteBatchEngine engine, Connection value) throws Exception {
    Field writerField = SqliteWriteBatchEngine.class.getDeclaredField("writer");
    writerField.setAccessible(true);
    writerField.set(engine, value);
  }

  private static Object invokeUnwrapped(
      Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException failure) {
      throw failure.getTargetException();
    }
  }
}
