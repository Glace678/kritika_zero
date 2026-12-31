/* 【模块职责】中断关闭调用者时仍排空已接收写入，归还每个自有 SQLite 连接。
 * 【上游入口与下游输出】由 Phase D 注册入口在临时库运行，不接触玩家记录或外部服务。
 * 【线程模型与不变量】关闭结束后调用者中断标记不丢，已接收事务只提交一次。
 * 【安全修改指南】只回收当前用例实际创建且持有的连接。
 */
package org.jfzr.admin;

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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

public final class SqliteBatchCloseRegression {
  private SqliteBatchCloseRegression() {}

  public static void check(Path folder) throws Exception {
    checkSavepoint(folder);
    checkSavepointRollbackCallbacks(folder);
    checkTwoClosers(folder);
    checkCallback(folder);
    checkWriterRecovery(folder);
    checkReaderRecovery(folder);
    checkPostCommitCleanup(folder);
    checkWorkerFatalNoHang(folder);
    checkBusyRetry(folder);
    checkShutdownDrainAndClosedSubmit(folder);
    Path file = folder.resolve("batch-owner-shutdown.db");
    try (Database db = new Database(file.toString())) {
      checkResources(db);
    } finally {
      Files.deleteIfExists(file);
    }
    System.out.println("BATCH_CLOSE inflight commit once, both leases closed, interrupt preserved");
  }

  public static void main(String[] args) throws Exception {
    Path folder = Path.of(args[0]);
    switch (args[1]) {
      case "savepoint" -> checkSavepoint(folder);
      case "rollback-callbacks" -> checkSavepointRollbackCallbacks(folder);
      case "close" -> checkTwoClosers(folder);
      case "callback" -> checkCallback(folder);
      case "recovery" -> checkWriterRecovery(folder);
      case "reader-recovery" -> checkReaderRecovery(folder);
      case "post-commit-cleanup" -> checkPostCommitCleanup(folder);
      case "worker-fatal" -> checkWorkerFatalNoHang(folder);
      case "busy" -> checkBusyRetry(folder);
      case "drain" -> checkShutdownDrainAndClosedSubmit(folder);
      case "all" -> check(folder);
      default -> throw new IllegalArgumentException(args[1]);
    }
  }

  private static void checkSavepoint(Path folder) throws Exception {
    Path path = folder.resolve("batch-request-failure.db");
    try (Database db = new Database(path.toString());
        var engine = new SqliteWriteBatchEngine(db, 15, 1)) {
      engine.write(true, link -> execute(link, "CREATE TABLE awarded(value INTEGER)"));
      engine.write(true, link -> execute(link, "CREATE TRIGGER refused BEFORE INSERT ON awarded "
          + "WHEN new.value=99 BEGIN SELECT RAISE(ROLLBACK,'owned batch primary'); END"));
      checkRejectedBatch(engine);
      engine.write(true, link -> execute(link, "DROP TRIGGER refused"));
      engine.write(true, link -> execute(link, "INSERT INTO awarded VALUES(1),(2)"));
      if (engine.read(link -> scalar(link, "SELECT sum(value) FROM awarded")) != 3) {
        throw new AssertionError("normal retry omitted or duplicated work");
      }
    } finally {
      Files.deleteIfExists(path);
    }
    System.out.println("WAL_SAVEPOINT primary error, independent rejection, empty rollback and retry");
  }

  private static void checkSavepointRollbackCallbacks(Path folder) throws Exception {
    Path path = folder.resolve("batch-savepoint-rollback-callbacks.db");
    try (Database db = new Database(path.toString());
        var engine = new SqliteWriteBatchEngine(db, 15, 1)) {
      engine.write(true, link -> execute(link, "CREATE TABLE biz(v INTEGER)"));
      engine.write(true, link -> execute(link, "CREATE TABLE audit(tag TEXT)"));
      checkSingleTaskRollbackCallback(engine);
      checkMixedBatchRollbackCallbacks(engine);
      checkFailingRollbackCallbackIsolation(engine);
      checkOuterBatchFailureDetachedCallbackOnce(engine);
    } finally {
      Files.deleteIfExists(path);
    }
    System.out.println("WAL_SAVEPOINT_CALLBACKS single, mixed, failing-callback isolation, and outer-abort verified");
  }

  private static void checkSingleTaskRollbackCallback(SqliteWriteBatchEngine engine) throws Exception {
    var fired = new AtomicInteger();
    var expected = new IllegalStateException("single-task-reject");
    try {
      engine.write(true, link -> {
        execute(link, "INSERT INTO biz VALUES(10)");
        boolean registered = WriteTxn.onRollback(conn -> {
          execute(conn, "INSERT INTO audit VALUES('single')");
          fired.incrementAndGet();
        });
        if (!registered) {
          throw new AssertionError("WriteTxn.onRollback returned false inside batch job");
        }
        throw expected;
      });
      throw new AssertionError("single failed write unexpectedly succeeded");
    } catch (IllegalStateException caught) {
      if (caught != expected) {
        throw new AssertionError("unexpected exception from single failed write", caught);
      }
    }
    if (fired.get() != 1
        || engine.read(link -> scalar(link, "SELECT count(*) FROM biz")) != 0
        || engine.read(link -> scalar(link, "SELECT count(*) FROM audit WHERE tag='single'")) != 1) {
      throw new AssertionError("single task rollback callback did not run once or persist audit");
    }
  }

  private static void checkMixedBatchRollbackCallbacks(SqliteWriteBatchEngine engine) throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var holding = engine.submit(true, link -> {
      started.countDown();
      await(release);
      return 0;
    });
    await(started);
    var strayFired = new AtomicInteger();
    var mixedFired = new AtomicInteger();
    var commitA = new AtomicInteger();
    var commitC = new AtomicInteger();
    var expectedB = new IllegalStateException("mixed-task-b-reject");
    var taskA = engine.submit(false, link -> {
      execute(link, "INSERT INTO biz VALUES(100)");
      WriteTxn.onRollback(conn -> strayFired.incrementAndGet());
      return 100;
    }, v -> commitA.incrementAndGet());
    var taskB = engine.submit(false, link -> {
      execute(link, "INSERT INTO biz VALUES(200)");
      WriteTxn.onRollback(conn -> {
        execute(conn, "INSERT INTO audit VALUES('mixed-b')");
        mixedFired.incrementAndGet();
      });
      throw expectedB;
    });
    var taskC = engine.submit(true, link -> {
      execute(link, "INSERT INTO biz VALUES(300)");
      return 300;
    }, v -> commitC.incrementAndGet());
    release.countDown();
    holding.get(5, TimeUnit.SECONDS);
    Throwable causeB = failure(taskB);
    int firedAtDone = mixedFired.get();
    if (taskA.get(5, TimeUnit.SECONDS) != 100
        || taskC.get(5, TimeUnit.SECONDS) != 300
        || causeB != expectedB
        || firedAtDone != 1
        || strayFired.get() != 0
        || commitA.get() != 1
        || commitC.get() != 1
        || engine.read(link -> scalar(link, "SELECT sum(v) FROM biz")) != 400
        || engine.read(link -> scalar(link, "SELECT count(*) FROM audit WHERE tag='mixed-b'")) != 1) {
      throw new AssertionError("mixed batch rollback callback or commit isolation failed", causeB);
    }
  }

  private static void checkFailingRollbackCallbackIsolation(SqliteWriteBatchEngine engine)
      throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var holding = engine.submit(true, link -> {
      started.countDown();
      await(release);
      return 0;
    });
    await(started);
    var sameTaskAfterBoom = new AtomicInteger();
    var nextTaskFired = new AtomicInteger();
    var biz1 = new IllegalStateException("biz-failure-1");
    var biz2 = new IllegalStateException("biz-failure-2");
    var task1 = engine.submit(false, link -> {
      WriteTxn.onRollback(conn -> {
        throw new SQLException("simulated rollback callback failure");
      });
      WriteTxn.onRollback(conn -> {
        execute(conn, "INSERT INTO audit VALUES('after-boom-same-task')");
        sameTaskAfterBoom.incrementAndGet();
      });
      throw biz1;
    });
    var task2 = engine.submit(true, link -> {
      WriteTxn.onRollback(conn -> {
        execute(conn, "INSERT INTO audit VALUES('subsequent-task')");
        nextTaskFired.incrementAndGet();
      });
      throw biz2;
    });
    release.countDown();
    holding.get(5, TimeUnit.SECONDS);
    Throwable cause1 = failure(task1);
    Throwable cause2 = failure(task2);
    if (cause1 != biz1
        || cause2 != biz2
        || sameTaskAfterBoom.get() != 1
        || nextTaskFired.get() != 1
        || engine.read(link -> scalar(link, "SELECT count(*) FROM audit WHERE tag='after-boom-same-task'")) != 1
        || engine.read(link -> scalar(link, "SELECT count(*) FROM audit WHERE tag='subsequent-task'")) != 1) {
      throw new AssertionError("failing rollback callback blocked sibling callbacks or masked cause");
    }
  }

  private static void checkOuterBatchFailureDetachedCallbackOnce(SqliteWriteBatchEngine engine)
      throws Exception {
    engine.write(true, link -> execute(link, "CREATE TRIGGER abort_outer BEFORE INSERT ON biz "
        + "WHEN new.v=999 BEGIN SELECT RAISE(ROLLBACK,'outer-abort'); END"));
    try {
      var started = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var holding = engine.submit(true, link -> {
        started.countDown();
        await(release);
        return 0;
      });
      await(started);
      var outerDetachedFired = new AtomicInteger();
      var earlierBiz = new IllegalStateException("earlier-savepoint-failure");
      var earlier = engine.submit(false, link -> {
        execute(link, "INSERT INTO biz VALUES(55)");
        WriteTxn.onRollback(conn -> {
          execute(conn, "INSERT INTO audit VALUES('outer-detached')");
          outerDetachedFired.incrementAndGet();
        });
        throw earlierBiz;
      });
      var aborter = engine.submit(true, link -> execute(link, "INSERT INTO biz VALUES(999)"));
      release.countDown();
      holding.get(5, TimeUnit.SECONDS);
      Throwable earlierCause = failure(earlier);
      Throwable abortCause = failure(aborter);
      if (earlierCause != earlierBiz
          || !abortCause.getMessage().contains("outer-abort")
          || outerDetachedFired.get() != 1
          || engine.read(link -> scalar(link, "SELECT count(*) FROM audit WHERE tag='outer-detached'")) != 1) {
        throw new AssertionError("detached rollback callback did not execute once after outer batch failure");
      }
    } finally {
      engine.write(true, link -> execute(link, "DROP TRIGGER abort_outer"));
    }
  }

  private static void checkRejectedBatch(SqliteWriteBatchEngine engine) throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var holding = engine.submit(true, link -> {
      started.countDown();
      await(release);
      return 0;
    });
    await(started);
    var earlier = engine.submit(false, link -> {
      execute(link, "INSERT INTO awarded VALUES(1)");
      throw new IllegalStateException("owned precondition");
    });
    var sibling = engine.submit(false, link -> execute(link, "INSERT INTO awarded VALUES(2)"));
    var failed = engine.submit(true, link -> execute(link, "INSERT INTO awarded VALUES(99)"));
    release.countDown();
    holding.get(5, TimeUnit.SECONDS);
    Throwable earlierFailure = failure(earlier);
    Throwable primary = failure(failed);
    if (!"owned precondition".equals(earlierFailure.getMessage()) || failure(sibling) != primary
        || !primary.getMessage().contains("owned batch primary")
        || !java.util.Arrays.asList(earlierFailure.getSuppressed()).contains(primary)
        || java.util.Arrays.stream(primary.getSuppressed()).noneMatch(e -> e.getMessage().contains("savepoint"))) {
      throw new AssertionError("batch lost an original request or SQLite cause", primary);
    }
    if (engine.read(link -> scalar(link, "SELECT count(*) FROM awarded")) != 0) {
      throw new AssertionError("rolled-back batch left rows");
    }
  }

  private static Throwable failure(java.util.concurrent.CompletableFuture<?> result) throws Exception {
    try {
      result.get(5, TimeUnit.SECONDS);
      throw new AssertionError("request falsely confirmed");
    } catch (java.util.concurrent.ExecutionException rejected) {
      return rejected.getCause();
    }
  }

  private static int execute(Connection link, String command) throws SQLException {
    try (var sql = link.createStatement()) {
      return sql.executeUpdate(command);
    }
  }

  private static int scalar(Connection link, String command) throws Exception {
    try (var sql = link.createStatement(); var row = sql.executeQuery(command)) {
      if (!row.next()) {
        throw new AssertionError("expected a stored scalar");
      }
      return row.getInt(1);
    }
  }

  private static void await(CountDownLatch latch) throws InterruptedException {
    if (!latch.await(8, TimeUnit.SECONDS)) {
      throw new AssertionError("owned writer/closer did not reach expected state");
    }
  }

  private static void checkTwoClosers(Path folder) throws Exception {
    Path path = folder.resolve("batch-two-external-closers.db");
    try (Database db = new Database(path.toString());
        var engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      Connection writer = engine.write(true, link -> link);
      Connection reader = engine.read(link -> link);
      var ready = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var job = engine.submit(true, link -> {
        ready.countDown();
        await(release);
        return execute(link, "CREATE TABLE once_only(value INTEGER)");
      });
      await(ready);
      checkCloseBarrier(engine, release);
      job.get(5, TimeUnit.SECONDS);
      if (!writer.isClosed() || !reader.isClosed()) {
        throw new AssertionError("both calls returned before closing the JDBC leases");
      }
      try (var link = db.open()) {
        if (scalar(link, "SELECT count(*) FROM sqlite_schema WHERE name='once_only'") != 1) {
          throw new AssertionError("accepted write not committed");
        }
      }
    } finally {
      Files.deleteIfExists(path);
    }
    System.out.println("WAL_TWO_CLOSERS both returned only after the accepted write and JDBC release");
  }

  private static void checkCloseBarrier(SqliteWriteBatchEngine engine, CountDownLatch release) throws Exception {
    var error = new AtomicReference<Exception>();
    Runnable closing = () -> {
      try {
        engine.close();
      } catch (Exception failure) {
        error.compareAndSet(null, failure);
      }
    };
    Thread first = Thread.ofPlatform().start(closing);
    Thread next = null;
    boolean returnedEarly = false;
    try {
      waitUntilBlockedOrDone(first);
      next = Thread.ofPlatform().start(closing);
      waitUntilBlockedOrDone(next);
      returnedEarly = !next.isAlive();
    } finally {
      release.countDown();
      first.join(5000);
      if (next != null) {
        next.join(5000);
      }
    }
    if (returnedEarly || first.isAlive() || next == null || next.isAlive() || error.get() != null) {
      throw new AssertionError("concurrent close returned before the accepted write was drained", error.get());
    }
  }

  private static void waitUntilBlockedOrDone(Thread thread) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (thread.isAlive()) {
      Thread.State state = thread.getState();
      if (state == Thread.State.WAITING || state == Thread.State.BLOCKED) {
        return;
      }
      if (System.nanoTime() >= deadline) {
        throw new AssertionError("close did not reach its drain boundary");
      }
      Thread.sleep(1);
    }
  }

  private static void checkCallback(Path folder) throws Exception {
    Path path = folder.resolve("batch-callback-owner.db");
    try (Database db = new Database(path.toString());
        var engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      engine.write(true, link -> rejectSelfClose(engine));
      engine.read(link -> engine.read(nested -> {
        if (link == nested) {
          throw new AssertionError("an available nested read must keep its separate lease");
        }
        checkNestedLimit(engine);
        return rejectSelfClose(engine);
      }));
      engine.write(true, link -> execute(link, "CREATE TABLE still_open(value INTEGER)"));
      if (engine.read(link -> scalar(link, "SELECT count(*) FROM sqlite_schema WHERE name='still_open'")) != 1) {
        throw new AssertionError("rejected self-close left the writer unusable");
      }
    } finally {
      Files.deleteIfExists(path);
    }
    System.out.println("WAL_CALLBACK owner returns before external shutdown; engine remains usable");
  }

  private static void checkNestedLimit(SqliteWriteBatchEngine engine) throws Exception {
    try {
      engine.read(unavailable -> 1);
      throw new AssertionError("nested read ran without a free lease");
    } catch (IllegalStateException expected) {
      if (!expected.getMessage().contains("free reader")) {
        throw expected;
      }
    }
  }

  private static int rejectSelfClose(SqliteWriteBatchEngine engine) throws Exception {
    try {
      engine.close();
      throw new AssertionError("self-close falsely reported completion");
    } catch (IllegalStateException expected) {
      if (!expected.getMessage().contains("database callback")) {
        throw expected;
      }
      return 1;
    }
  }

  private static void checkResources(Database db) throws Exception {
    SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 1);
    Connection writer = engine.write(true, link -> {
      try (var sql = link.createStatement()) {
        sql.execute("CREATE TABLE awarded(value INTEGER)");
      }
      return link;
    });
    Connection reader = engine.read(link -> link);
    try {
      checkInterrupt(engine, writer, reader);
      verifyAward(db);
    } finally {
      engine.close();
      if (!writer.isClosed()) {
        writer.close();
      }
      if (!reader.isClosed()) {
        reader.close();
      }
    }
  }

  private static void verifyAward(Database db) throws Exception {
    try (var fresh = db.open();
        var sql = fresh.createStatement();
        var row = sql.executeQuery("SELECT count(*),sum(value) FROM awarded")) {
      if (!row.next() || row.getInt(1) != 1 || row.getInt(2) != 19) {
        throw new AssertionError("accepted work must commit exactly once");
      }
    }
  }

  private static void checkInterrupt(SqliteWriteBatchEngine engine, Connection writer, Connection reader)
      throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var accepted = engine.submit(true, link -> {
      started.countDown();
      if (!release.await(8, TimeUnit.SECONDS)) {
        throw new AssertionError("writer was not released");
      }
      try (var sql = link.createStatement()) {
        return sql.executeUpdate("INSERT INTO awarded VALUES(19)");
      }
    });
    if (!started.await(5, TimeUnit.SECONDS)) {
      throw new AssertionError("private writer never started");
    }
    var problem = new AtomicReference<Exception>();
    var interrupted = new AtomicBoolean();
    Thread closer = Thread.ofPlatform().name("private-test-batch-close").start(() -> {
      Thread.currentThread().interrupt();
      try {
        engine.close();
      } catch (Exception failure) {
        problem.set(failure);
      }
      interrupted.set(Thread.currentThread().isInterrupted());
    });
    try {
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
      while (closer.isAlive() && closer.getState() != Thread.State.WAITING && System.nanoTime() < until) {
        Thread.sleep(1);
      }
    } finally {
      release.countDown();
    }
    closer.join(5000);
    if (closer.isAlive() || accepted.get(5, TimeUnit.SECONDS) != 1 || problem.get() != null
        || !interrupted.get() || !writer.isClosed() || !reader.isClosed()) {
      throw new AssertionError("interrupted close did not drain and release its owned connections",
          problem.get());
    }
  }

  private static void checkWriterRecovery(Path folder) throws Exception {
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

  private static void checkBusyRetry(Path folder) throws Exception {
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

  private static void checkShutdownDrainAndClosedSubmit(Path folder) throws Exception {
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

  private static void checkReaderRecovery(Path folder) throws Exception {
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

  private static void checkPostCommitCleanup(Path folder) throws Exception {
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

  private static void checkWorkerFatalNoHang(Path folder) throws Exception {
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
