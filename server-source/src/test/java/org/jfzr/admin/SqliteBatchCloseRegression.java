/* 【模块职责】中断关闭调用者时仍排空已接收写入，归还每个自有 SQLite 连接。
 * 【上游入口与下游输出】由 Phase D 注册入口在临时库运行，不接触玩家记录或外部服务。
 * 【线程模型与不变量】关闭结束后调用者中断标记不丢，已接收事务只提交一次。
 * 【安全修改指南】只回收当前用例实际创建且持有的连接。
 */
package org.jfzr.admin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;

public final class SqliteBatchCloseRegression {
  private SqliteBatchCloseRegression() {}

  public static void check(Path folder) throws Exception {
    checkSavepoint(folder);
    checkQueuedCancellation(folder);
    checkStartedInterruption(folder);
    checkTwoClosers(folder);
    checkCallback(folder);
    SqliteBatchRecoveryRegression.checkWriterRecovery(folder);
    SqliteBatchRecoveryRegression.checkReaderRecovery(folder);
    SqliteBatchRecoveryRegression.checkPostCommitCleanup(folder);
    SqliteBatchRecoveryRegression.checkWorkerFatalNoHang(folder);
    SqliteBatchRecoveryRegression.checkBusyRetry(folder);
    SqliteBatchRecoveryRegression.checkShutdownDrainAndClosedSubmit(folder);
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
      case "queued-cancel" -> checkQueuedCancellation(folder);
      case "started-interrupt" -> checkStartedInterruption(folder);
      case "savepoint" -> checkSavepoint(folder);
      case "close" -> checkTwoClosers(folder);
      case "callback" -> checkCallback(folder);
      case "recovery" -> SqliteBatchRecoveryRegression.checkWriterRecovery(folder);
      case "reader-recovery" -> SqliteBatchRecoveryRegression.checkReaderRecovery(folder);
      case "post-commit-cleanup" -> SqliteBatchRecoveryRegression.checkPostCommitCleanup(folder);
      case "worker-fatal" -> SqliteBatchRecoveryRegression.checkWorkerFatalNoHang(folder);
      case "busy" -> SqliteBatchRecoveryRegression.checkBusyRetry(folder);
      case "drain" -> SqliteBatchRecoveryRegression.checkShutdownDrainAndClosedSubmit(folder);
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

  static Throwable failure(java.util.concurrent.CompletableFuture<?> result) throws Exception {
    try {
      result.get(5, TimeUnit.SECONDS);
      throw new AssertionError("request falsely confirmed");
    } catch (java.util.concurrent.ExecutionException rejected) {
      return rejected.getCause();
    }
  }

  static int execute(Connection link, String command) throws Exception {
    try (var sql = link.createStatement()) {
      return sql.executeUpdate(command);
    }
  }

  static int scalar(Connection link, String command) throws Exception {
    try (var sql = link.createStatement(); var row = sql.executeQuery(command)) {
      if (!row.next()) {
        throw new AssertionError("expected a stored scalar");
      }
      return row.getInt(1);
    }
  }

  static void await(CountDownLatch latch) throws InterruptedException {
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

  static void waitUntilBlockedOrDone(Thread thread) throws InterruptedException {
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

  private static void checkQueuedCancellation(Path folder) throws Exception {
    Path file = folder.resolve("batch-request-cancel.db");
    try (var db = new Database(file.toString()); var engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      engine.write(true, link -> execute(link, "CREATE TABLE ledger(id INTEGER)"));
      var entered = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var holder = engine.submit(true, link -> {
        entered.countDown();
        await(release);
        return execute(link, "INSERT INTO ledger VALUES(1)");
      });
      await(entered);
      var callbacks = new java.util.concurrent.atomic.AtomicInteger();
      try {
        var result = new AtomicReference<Exception>();
        Thread waiting = Thread.ofPlatform().start(() -> {
          try {
            engine.write(true, link -> execute(link, "INSERT INTO ledger VALUES(10)"), n -> callbacks.incrementAndGet());
          } catch (Exception error) {
            result.set(error);
          }
        });
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (engine.queued() == 0 && System.nanoTime() < limit) {
          Thread.sleep(2);
        }
        if (engine.queued() == 0) {
          throw new AssertionError("pending writer never reached queue");
        }
        waiting.interrupt();
        waiting.join(3000);
        if (waiting.isAlive() || !(result.get() instanceof InterruptedException)) {
          throw new AssertionError("queued caller did not cancel", result.get());
        }
        var async = engine.submit(false, link -> execute(link, "INSERT INTO ledger VALUES(100)"), n -> callbacks.incrementAndGet());
        if (!async.cancel(false) || !async.isCancelled()) {
          throw new AssertionError("queued async write not cancelled");
        }
      } finally {
        release.countDown();
      }
      holder.get(5, TimeUnit.SECONDS);
      engine.write(true, link -> execute(link, "INSERT INTO ledger VALUES(2)"));
      int total = engine.read(link -> scalar(link, "SELECT sum(id) FROM ledger"));
      if (total != 3 || callbacks.get() != 0) {
        throw new AssertionError("queued cancellations produced rows or callbacks: " + total + "/" + callbacks.get());
      }
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void checkStartedInterruption(Path folder) throws Exception {
    Path file = folder.resolve("batch-started-interrupt.db");
    try (var db = new Database(file.toString()); var engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      engine.write(true, link -> execute(link, "CREATE TABLE ledger(id INTEGER)"));
      var entered = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var restored = new AtomicBoolean();
      var callback = new AtomicBoolean();
      var outcome = new AtomicReference<Object>();
      var caller = Thread.ofPlatform().start(() -> {
        try {
          int updated = engine.write(true, link -> {
            entered.countDown();
            await(release);
            return execute(link, "INSERT INTO ledger VALUES(7)");
          }, value -> callback.set(value == 1));
          outcome.set(updated);
          restored.set(Thread.currentThread().isInterrupted());
        } catch (Exception error) {
          outcome.set(error);
        }
      });
      try {
        await(entered);
        caller.interrupt();
        caller.join(150);
        if (!caller.isAlive()) {
          throw new AssertionError("started write returned before its commit: " + outcome.get());
        }
      } finally {
        release.countDown();
      }
      caller.join(4000);
      int total = engine.read(link -> scalar(link, "SELECT sum(id) FROM ledger"));
      if (caller.isAlive() || !Integer.valueOf(1).equals(outcome.get()) || !restored.get() || !callback.get() || total != 7) {
        throw new AssertionError("started write lost its authoritative outcome or interrupt");
      }
    } finally {
      Files.deleteIfExists(file);
    }
  }
}
