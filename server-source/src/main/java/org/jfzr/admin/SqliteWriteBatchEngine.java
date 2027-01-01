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
import org.jfzr.redteam.guards.L099_SqliteBatchBackpressureGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One writer, bounded backlog, separate query-only WAL readers. No result before COMMIT. */
public final class SqliteWriteBatchEngine implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(SqliteWriteBatchEngine.class);
  private static final long BACKPRESSURE_WAIT_MS = 15_000L;
  private static final int MAX_BUSY_RETRIES = 12;
  private static final int SPLIT_TRIGGER_ATTEMPTS = 3;
  private static final long BASE_RETRY_DELAY_MS = 10L;
  private static final long MAX_RETRY_DELAY_MS = 400L;
  @FunctionalInterface
  public interface Job<T> {
    T run(Connection connection) throws Exception;
  }

  private static final class Work<T> {
    final Job<T> fn;
    final boolean urgent;
    final Consumer<T> onCommit;
    final CompletableFuture<T> future = new CompletableFuture<>();
    T value;
    Throwable failure;

    Work(Job<T> fn, boolean urgent, Consumer<T> onCommit) {
      this.fn = fn;
      this.urgent = urgent;
      this.onCommit = onCommit;
    }

    void resetAttempt() {
      value = null;
      failure = null;
    }

    void run(Connection connection) throws Exception {
      value = fn.run(connection);
    }

    void applyOnCommit() {
      if (failure == null && onCommit != null) {
        onCommit.accept(value);
      }
    }

    void abortBatch(Throwable batchFailure) {
      if (failure == null) {
        failure = batchFailure;
      } else if (failure != batchFailure) {
        failure.addSuppressed(batchFailure);
      }
    }

    void done() {
      if (failure == null) {
        future.complete(value);
      } else {
        future.completeExceptionally(failure);
      }
    }
  }

  private final Work<Void> shutdown = new Work<>(connection -> null, true, null);
  private final BlockingQueue<Work<?>> queue = new ArrayBlockingQueue<>(2048);
  private final ConcurrentLinkedQueue<Connection> readers = new ConcurrentLinkedQueue<>();
  private final Semaphore permits;
  private final int readerCount;
  private final List<Connection> leases = new ArrayList<>();
  private final Thread worker;
  private final Database db;
  private final Object closeMonitor = new Object();
  private final ThreadLocal<Boolean> reading = new ThreadLocal<>();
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
    this.readerCount = readerCount;
    permits = new Semaphore(readerCount);
    window = milliseconds;
    writer = this.db.open();
    try {
      for (int i = 0; i < readerCount; i++) {
        readers.add(openReader());
      }
    } catch (SQLException failure) {
      throw closeConnections(failure);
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
    var work = new Work<>(fn, immediate, onCommit);
    if (stopped.get()) {
      bad.increment();
      work.future.completeExceptionally(new RejectedExecutionException("WAL batch engine closed"));
    } else if (workerFailure != null) {
      bad.increment();
      work.future.completeExceptionally(
          new IllegalStateException("WAL batch writer failed", workerFailure));
    } else if (!L099_SqliteBatchBackpressureGuard.offerWithBackpressure(
        queue, work, stopped::get, BACKPRESSURE_WAIT_MS)) {
      bad.increment();
      work.future.completeExceptionally(
          new RejectedExecutionException("WAL queue backpressure timeout"));
    }

    return work.future;
  }

  public <T> T write(boolean immediate, Job<T> job) throws Exception {
    return write(immediate, job, null);
  }

  public <T> T write(boolean immediate, Job<T> job, Consumer<T> onCommit) throws Exception {
    if (Thread.currentThread() == worker) {
      throw new IllegalStateException("recursive submission");
    }

    try {
      return submit(immediate, job, onCommit).get();
    } catch (ExecutionException executionException) {
      if (executionException.getCause() instanceof Exception ex) {
        throw ex;
      }
      throw executionException;
    }
  }

  public <T> T read(Job<T> fn) throws Exception {
    requireOpen();
    boolean nested = reading.get() != null;
    acquireReader(nested);
    try {
      requireOpen();
      return runReader(fn, nested);
    } finally {
      permits.release();
    }
  }

  private void requireOpen() {
    if (stopped.get()) {
      throw new IllegalStateException("closed");
    }
  }

  private void acquireReader(boolean nested) throws InterruptedException {
    if (!nested) {
      permits.acquire();
      return;
    }
    // A reader cannot wait for the same lease its own callback still holds.
    if (!permits.tryAcquire()) {
      throw new IllegalStateException("Nested SQLite read needs a free reader");
    }
  }

  private <T> T runReader(Job<T> fn, boolean nested) throws Exception {
    Connection connection = borrowReader();
    if (!nested) {
      reading.set(true);
    }
    try {
      return fn.run(connection);
    } finally {
      if (!nested) {
        reading.remove();
      }
      returnReader(connection);
    }
  }

  private Connection borrowReader() throws SQLException {
    Connection connection = readers.poll();
    if (isReaderUsable(connection)) {
      return connection;
    }
    retireReader(connection);
    requireOpen();
    return openReader();
  }

  private void returnReader(Connection connection) {
    if (isReaderUsable(connection)) {
      readers.add(connection);
      return;
    }
    retireReader(connection);
    if (stopped.get()) {
      return;
    }
    try {
      readers.add(openReader());
    } catch (SQLException failure) {
      log.warn("Could not rebuild closed SQLite reader connection immediately", failure);
    }
  }

  private Connection openReader() throws SQLException {
    Connection connection = db.open();
    try (var statement = connection.createStatement()) {
      statement.execute("PRAGMA query_only=ON");
    } catch (SQLException failure) {
      closeQuietly(connection);
      throw failure;
    }
    synchronized (leases) {
      leases.add(connection);
    }
    return connection;
  }

  private static boolean isReaderUsable(Connection connection) {
    if (connection == null) {
      return false;
    }
    try {
      return !connection.isClosed();
    } catch (SQLException failure) {
      log.debug("SQLite reader health check failed; replacing reader connection", failure);
      return false;
    }
  }

  private void retireReader(Connection connection) {
    if (connection == null) {
      return;
    }
    synchronized (leases) {
      leases.removeIf(lease -> lease == connection);
    }
    closeQuietly(connection);
  }

  private void loop() {
    var batch = new ArrayList<Work<?>>(128);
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

  private void failWorker(List<Work<?>> batch, Throwable fatal) {
    log.error("SQLite batch writer thread terminated unexpectedly", fatal);
    bad.increment();
    List<Work<?>> pending = new ArrayList<>(batch);
    batch.clear();
    synchronized (this) {
      workerFailure = fatal;
      queue.drainTo(pending);
    }
    for (Work<?> work : pending) {
      if (work != shutdown) {
        work.future.completeExceptionally(fatal);
      }
    }
  }

  private boolean runNextBatch(List<Work<?>> batch) {
    batch.clear();
    try {
      Work<?> first = queue.take();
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

  private void collectBatch(List<Work<?>> batch, Work<?> first) throws InterruptedException {
    batch.add(first);
    if (stopped.get()) {
      drainQueuedBatch(batch);
      return;
    }
    Work<?> last = first;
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

  private void drainQueuedBatch(List<Work<?>> batch) {
    while (batch.size() < 128) {
      Work<?> next = queue.poll();
      if (next == null || next == shutdown) {
        return;
      }
      batch.add(next);
    }
  }

  // Business rejections are not WAL errors. Count only failures reported by JDBC.
  private void recordSqlFailure(Exception failure) {
    if (failure instanceof SQLException) {
      bad.increment();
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
        if (!shouldRetryBusy(failure, attempt, MAX_BUSY_RETRIES)) {
          throw failure;
        }
        sleepBeforeRetry(
            L099_SqliteBatchBackpressureGuard.computeFullJitterDelayMs(
                attempt, BASE_RETRY_DELAY_MS, MAX_RETRY_DELAY_MS),
            failure);
        attempt++;
      }
    }
  }

  private boolean shouldRetryBusy(Throwable failure, int attempt, int retryLimit) {
    if (attempt >= retryLimit
        || stopped.get()
        || Thread.currentThread().isInterrupted()) {
      return false;
    }
    return L099_SqliteBatchBackpressureGuard.isBusyOrLocked(failure);
  }

  private static void sleepBeforeRetry(long delayMs, Throwable cause) {
    try {
      Thread.sleep(delayMs);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      cause.addSuppressed(interrupted);
    }
  }

  private void apply(List<Work<?>> items) {
    int retryLimit =
        items.size() > 1 ? Math.min(MAX_BUSY_RETRIES, SPLIT_TRIGGER_ATTEMPTS) : MAX_BUSY_RETRIES;
    int attempt = 0;
    while (true) {
      Throwable problem = executeBatchOnce(items);
      if (problem == null) {
        return;
      }
      if (shouldRetryBusy(problem, attempt, retryLimit)) {
        sleepBeforeRetry(
            L099_SqliteBatchBackpressureGuard.computeFullJitterDelayMs(
                attempt++, BASE_RETRY_DELAY_MS, MAX_RETRY_DELAY_MS),
            problem);
        continue;
      }
      if (L099_SqliteBatchBackpressureGuard.isBusyOrLocked(problem) && items.size() > 1) {
        int mid = items.size() / 2;
        apply(new ArrayList<>(items.subList(0, mid)));
        apply(new ArrayList<>(items.subList(mid, items.size())));
        return;
      }
      bad.add(items.size());
      for (var job : items) {
        job.abortBatch(problem);
        job.done();
      }
      return;
    }
  }

  private Throwable executeBatchOnce(List<Work<?>> items) {
    WriteTxn tx = null;
    Statement statement = null;
    Connection connection = null;
    boolean committed = false;
    for (var job : items) {
      job.resetAttempt();
    }
    try {
      tx = beginBatchTxn();
      connection = writer;
      statement = connection.createStatement();
      for (var job : items) {
        runSavepoint(connection, statement, job);
      }
      tx.commit();
      committed = true;
      commits.increment();
      return null;
    } catch (Throwable problem) {
      if (!committed) {
        rollbackQuietly(tx, problem);
        recoverWriterAfterFailure();
        return problem;
      }
      log.warn("Post-commit failure in SQLite batch engine; keeping committed result", problem);
      return null;
    } finally {
      cleanupBatchResources(statement, connection, committed);
      if (committed) {
        runCommitCallbacks(items);
        for (var job : items) {
          job.done();
        }
      }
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

  private static void runCommitCallbacks(List<Work<?>> items) {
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
    closeQuietly(current);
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

  private static void closeQuietly(Connection lease) {
    try {
      lease.close();
    } catch (SQLException failure) {
      log.debug("Discarded unhealthy SQLite writer connection", failure);
    }
  }

  private void runSavepoint(Connection connection, Statement transaction, Work<?> job)
      throws Throwable {
    transaction.execute("SAVEPOINT p9_request");
    try {
      job.run(connection);
    } catch (Exception rejected) {
      rollbackRequest(transaction, rejected);
      if (L099_SqliteBatchBackpressureGuard.isBusyOrLocked(rejected)) {
        throw rejected;
      }
      job.failure = rejected;
      recordSqlFailure(rejected);
    } catch (Throwable fatal) {
      rollbackFatal(transaction, fatal);
      throw fatal;
    }
    transaction.execute("RELEASE p9_request");
  }

  private static void rollbackFatal(Statement transaction, Throwable fatal) {
    try {
      transaction.execute("ROLLBACK TO p9_request");
    } catch (SQLException cleanup) {
      fatal.addSuppressed(cleanup);
    }
  }

  private static void rollbackRequest(Statement transaction, Exception rejected) throws Exception {
    try {
      transaction.execute("ROLLBACK TO p9_request");
    } catch (SQLException cleanup) {
      // RAISE(ROLLBACK) already ended the transaction. Preserve that original SQLite diagnosis.
      rejected.addSuppressed(cleanup);
      throw rejected;
    }
  }

  private SQLException closeConnections(SQLException failure) {
    List<Connection> snapshot;
    synchronized (leases) {
      snapshot = new ArrayList<>(leases);
      leases.clear();
    }
    readers.clear();
    for (Connection reader : snapshot) {
      failure = closeLease(reader, failure);
    }
    return closeLease(writer, failure);
  }

  private static SQLException closeLease(Connection lease, SQLException failure) {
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
    if (Thread.currentThread() == worker || reading.get() != null) {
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
    permits.acquireUninterruptibly(readerCount);
    try {
      SQLException failure = closeConnections(null);
      if (failure != null) {
        throw failure;
      }
    } finally {
      permits.release(readerCount);
    }
  }
}
