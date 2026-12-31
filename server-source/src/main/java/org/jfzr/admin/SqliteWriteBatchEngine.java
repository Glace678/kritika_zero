// 【模块职责】把写任务聚合到专用 SQLite 写入线程并记录提交状态。
// 【上游入口与下游输出】调用方提交任务，工作线程完成事务后通过 Future 返还结果。
// 【线程模型与不变量】写线程独占批次；异步完成必须与事务结束次序匹配。
// 【安全修改指南（供人类与轻量 AI 阅读）】改提交策略要在新建库对照成功回执和关闭排空。
package org.jfzr.admin;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One writer, bounded backlog, separate query-only WAL readers. No result before COMMIT. */
public final class SqliteWriteBatchEngine implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(SqliteWriteBatchEngine.class);
  private static final long[] BUSY_RETRY_DELAYS_MS = {15L, 30L, 60L, 120L};
  @FunctionalInterface
  public interface Job<T> {
    T run(Connection connection) throws Exception;
  }

  private final SqliteBatchRequest<Void> shutdown = new SqliteBatchRequest<>(connection -> null, true, null);
  private final BlockingQueue<SqliteBatchRequest<?>> queue = new ArrayBlockingQueue<>(2048);
  private final SqliteBatchReaders readers;
  private final Thread worker;
  private final Database db;
  private final Object closeMonitor = new Object();
  private volatile Connection writer;
  private volatile Throwable workerFailure;
  private final AtomicBoolean stopped = new AtomicBoolean();
  private final LongAdder commits = new LongAdder(), bad = new LongAdder();
  private final int window;

  public SqliteWriteBatchEngine(Database db, int milliseconds, int readerCount)
      throws SQLException {
    if (milliseconds < 5 || milliseconds > 15 || readerCount < 1 || readerCount > 16) {
      throw new IllegalArgumentException();
    }

    this.db = Objects.requireNonNull(db, "db");
    window = milliseconds;
    writer = this.db.open();
    try {
      readers = new SqliteBatchReaders(this.db, stopped, readerCount);
    } catch (SQLException failure) {
      throw closeLease(writer, failure);
    }
    worker = Thread.ofPlatform().name("p9-WAL-writer").daemon(true).start(this::loop);
  }

  public int queued() {
    return queue.size();
  }

  public long commits() {
    return commits.sum();
  }

  public long errors() {
    return bad.sum();
  }

  public <T> CompletableFuture<T> submit(boolean immediate, Job<T> fn) {
    return submit(immediate, fn, null);
  }

  public <T> CompletableFuture<T> submit(
      boolean immediate, Job<T> fn, Consumer<T> onCommit) {
    return enqueue(immediate, fn, onCommit);
  }

  private synchronized <T> SqliteBatchRequest<T> enqueue(boolean immediate, Job<T> fn, Consumer<T> onCommit) {
    var work = new SqliteBatchRequest<>(fn, immediate, onCommit);
    if (stopped.get()) {
      bad.increment();
      work.failBeforeResult(new RejectedExecutionException("WAL batch engine closed"));
    } else if (workerFailure != null) {
      bad.increment();
      work.failBeforeResult(
          new IllegalStateException("WAL batch writer failed", workerFailure));
    } else if (!queue.offer(work)) {
      bad.increment();
      work.failBeforeResult(new RejectedExecutionException("WAL queue full"));
    }

    return work;
  }

  public <T> T write(boolean immediate, Job<T> job) throws Exception {
    return write(immediate, job, null);
  }

  public <T> T write(boolean immediate, Job<T> job, Consumer<T> onCommit) throws Exception {
    if (Thread.currentThread() == worker) {
      throw new IllegalStateException("recursive submission");
    }

    return enqueue(immediate, job, onCommit).awaitOutcome();
  }

  public <T> T read(Job<T> job) throws Exception {
    return readers.read(job);
  }

  private void loop() {
    var batch = new ArrayList<SqliteBatchRequest<?>>(128);
    try {
      while (!stopped.get() || !queue.isEmpty()) {
        if (!runNextBatch(batch)) {
          return;
        }
      }
    } catch (Throwable fatal) {
      failWorker(batch, fatal);
    }
  }

  private void failWorker(List<SqliteBatchRequest<?>> batch, Throwable fatal) {
    log.error("SQLite batch writer thread terminated unexpectedly", fatal);
    bad.increment();
    List<SqliteBatchRequest<?>> pending = new ArrayList<>(batch);
    batch.clear();
    synchronized (this) {
      workerFailure = fatal;
      queue.drainTo(pending);
    }
    for (SqliteBatchRequest<?> work : pending) {
      if (work != shutdown) {
        work.failBeforeResult(fatal);
      }
    }
  }

  private boolean runNextBatch(List<SqliteBatchRequest<?>> batch) {
    batch.clear();
    try {
      SqliteBatchRequest<?> first = queue.take();
      if (first == shutdown) {
        return false;
      }
      collectBatch(batch, first);
      apply(batch);
    } catch (InterruptedException duringCollection) {
      if (!batch.isEmpty()) {
        apply(batch);
      }
    }
    batch.clear();
    return true;
  }

  private void collectBatch(List<SqliteBatchRequest<?>> batch, SqliteBatchRequest<?> first) throws InterruptedException {
    batch.add(first);
    if (stopped.get()) {
      drainQueuedBatch(batch);
      return;
    }
    SqliteBatchRequest<?> last = first;
    long until = System.nanoTime() + window * 1_000_000L;
    while (batch.size() < 128 && !last.urgent && !stopped.get()) {
      long remaining = until - System.nanoTime();
      if (remaining <= 0) {
        return;
      }
      last = queue.poll(remaining, TimeUnit.NANOSECONDS);
      if (last == null || last == shutdown) {
        return;
      }
      batch.add(last);
    }
    if (stopped.get()) {
      drainQueuedBatch(batch);
    }
  }

  private void drainQueuedBatch(List<SqliteBatchRequest<?>> batch) {
    while (batch.size() < 128) {
      SqliteBatchRequest<?> next = queue.poll();
      if (next == null || next == shutdown) {
        return;
      }
      batch.add(next);
    }
  }

  private Connection ensureWriter() throws SQLException {
    Connection current = writer;
    if (current != null && !current.isClosed()) {
      return current;
    }
    Connection reopened = db.open();
    writer = reopened;
    return reopened;
  }

  private WriteTxn beginBatchTxn() throws SQLException {
    int attempt = 0;
    while (true) {
      try {
        return new WriteTxn(ensureWriter());
      } catch (SQLException failure) {
        if (!shouldRetryBusy(failure, attempt)) {
          throw failure;
        }
        sleepBeforeRetry(BUSY_RETRY_DELAYS_MS[attempt], failure);
        attempt++;
      }
    }
  }

  private boolean shouldRetryBusy(SQLException failure, int attempt) {
    if (attempt >= BUSY_RETRY_DELAYS_MS.length
        || stopped.get()
        || Thread.currentThread().isInterrupted()) {
      return false;
    }
    return isBusyOrLocked(failure);
  }

  private static boolean isBusyOrLocked(SQLException failure) {
    int primaryCode = failure.getErrorCode() & 0xFF;
    if (primaryCode == 5 || primaryCode == 6) {
      return true;
    }
    String message = failure.getMessage();
    if (message == null) {
      return false;
    }
    String lower = message.toLowerCase(Locale.ROOT);
    return lower.contains("sqlite_busy")
        || lower.contains("sqlite_locked")
        || lower.contains("database is locked")
        || lower.contains("database table is locked");
  }

  private static void sleepBeforeRetry(long delayMs, SQLException cause) throws SQLException {
    try {
      Thread.sleep(delayMs);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      cause.addSuppressed(interrupted);
      throw cause;
    }
  }

  private void apply(List<SqliteBatchRequest<?>> items) {
    WriteTxn tx = null;
    Statement statement = null;
    Connection connection = null;
    boolean committed = false;
    try {
      tx = beginBatchTxn();
      connection = writer;
      statement = connection.createStatement();
      for (var job : items) {
        job.run(connection, statement, bad);
      }
      tx.commit();
      committed = true;
      commits.increment();
    } catch (Throwable problem) {
      if (!committed) {
        rollbackQuietly(tx, problem);
        bad.increment();
        recoverWriterAfterFailure();
        for (var job : items) {
          job.abortBatch(problem);
        }
      } else {
        log.warn("Post-commit failure in SQLite batch engine; keeping committed result", problem);
      }
    } finally {
      cleanupBatchResources(statement, connection, committed);
    }
    if (committed) {
      runCommitCallbacks(items);
    }
    for (var job : items) {
      job.done();
    }
  }

  private static void rollbackQuietly(WriteTxn tx, Throwable primary) {
    if (tx == null) {
      return;
    }
    try {
      tx.rollback();
    } catch (Throwable rollbackFailure) {
      if (rollbackFailure != primary) {
        primary.addSuppressed(rollbackFailure);
      }
    }
  }

  private static void cleanupBatchResources(
      Statement statement, Connection connection, boolean committed) {
    if (statement != null) {
      try {
        statement.close();
      } catch (Throwable failure) {
        log.warn("Failed to close SQLite batch statement (committed={})", committed, failure);
      }
    }
    restoreAutoCommit(connection);
  }

  private static void restoreAutoCommit(Connection connection) {
    if (connection == null) {
      return;
    }
    try {
      if (!connection.isClosed() && !connection.getAutoCommit()) {
        connection.setAutoCommit(true);
      }
    } catch (Throwable failure) {
      log.warn("Failed to restore SQLite writer autoCommit=true", failure);
    }
  }

  private static void runCommitCallbacks(List<SqliteBatchRequest<?>> items) {
    for (var job : items) {
      try {
        job.applyOnCommit();
      } catch (Throwable problem) {
        job.abortBatch(problem);
      }
    }
  }

  private void recoverWriterAfterFailure() {
    Connection current = writer;
    if (current == null || isWriterHealthyAfterFailure(current)) {
      return;
    }
    writer = null;
    closeDiscarded(current);
  }

  private static boolean isWriterHealthyAfterFailure(Connection current) {
    try {
      if (current.isClosed() || !current.getAutoCommit()) {
        return false;
      }
      try (Statement probe = current.createStatement()) {
        probe.execute("ROLLBACK");
      }
      log.debug("Rolled back dangling SQLite transaction; recreating writer connection");
      return false;
    } catch (SQLException probeFailure) {
      String message = probeFailure.getMessage();
      if (message != null && message.toLowerCase(Locale.ROOT).contains("no transaction is active")) {
        return true;
      }
      log.debug("SQLite writer connection failed post-failure probe; recreating", probeFailure);
      return false;
    }
  }

  static void closeDiscarded(Connection lease) {
    try {
      lease.close();
    } catch (SQLException failure) {
      log.debug("Discarded unhealthy SQLite connection", failure);
    }
  }

  static SQLException closeLease(Connection lease, SQLException failure) {
    if (lease == null) {
      return failure;
    }
    try {
      lease.close();
    } catch (SQLException closing) {
      if (failure == null) {
        return closing;
      }
      failure.addSuppressed(closing);
    }
    return failure;
  }

  private void awaitWriter() {
    boolean interrupted = false;
    while (worker.isAlive()) {
      try {
        worker.join();
      } catch (InterruptedException duringDrain) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void close() throws SQLException {
    if (Thread.currentThread() == worker || readers.inReadCallback()) {
      throw new IllegalStateException("Close the SQLite batch engine after returning from its database callback");
    }
    // Other close callers wait for the actual drain, without making submit hold up the worker.
    synchronized (closeMonitor) {
      drainAndClose();
    }
  }

  private void drainAndClose() throws SQLException {
    synchronized (this) {
      if (!stopped.compareAndSet(false, true)) {
        return;
      }

      // Never interrupt an in-flight commit. A full queue already guarantees a wake-up.
      queue.offer(shutdown);
    }
    awaitWriter();
    SQLException failure = closeLease(writer, readers.close(null));
    if (failure != null) {
      throw failure;
    }
  }
}
