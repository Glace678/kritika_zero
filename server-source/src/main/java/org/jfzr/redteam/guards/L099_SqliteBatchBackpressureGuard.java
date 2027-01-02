// 【模块职责】提供 SQLite WAL 批写有界背压入队、Full-Jitter 退避拆批重试与单库引擎注册复用防线。
// 【上游入口与下游输出】供批写入口与压测套件调用；向下管理独占写连接、只读连接池与共享引擎注册表。
// 【线程模型与不变量】单写线程串行落盘且不丢已受理写单；背压入队不持对象锁，关闭前排空队列并准确逐笔计错。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 build.py、L099_BatchBackpressureGuardTest 与 SqliteLockContentionWalBenchmark。
package org.jfzr.redteam.guards;

import io.netty.util.internal.ThreadExecutorMap;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Standalone WAL batch backpressure, Full-Jitter retry/split, and shared-engine guard capsule. */
public final class L099_SqliteBatchBackpressureGuard implements AutoCloseable {
  private static final Logger log =
      LoggerFactory.getLogger(L099_SqliteBatchBackpressureGuard.class);
  private static final long BACKPRESSURE_SLICE_MS = 20L;
  private static final int SPLIT_TRIGGER_ATTEMPTS = 3;
  private static final ConcurrentHashMap<Path, SqliteWriteBatchEngine> SHARED_ENGINES =
      new ConcurrentHashMap<>();

  public record Config(
      int queueCapacity,
      int windowMs,
      int readerCount,
      int maxBatchSize,
      long maxBackpressureWaitMs,
      int maxBusyRetries,
      long baseRetryDelayMs,
      long maxRetryDelayMs) {
    public Config {
      if (queueCapacity < 16 || windowMs < 1 || windowMs > 50 || readerCount < 1
          || readerCount > 32 || maxBatchSize < 1 || maxBatchSize > 512
          || maxBackpressureWaitMs < 0 || maxBusyRetries < 0
          || baseRetryDelayMs < 1 || maxRetryDelayMs < baseRetryDelayMs) {
        throw new IllegalArgumentException("Invalid L099 backpressure guard config");
      }
    }

    public static Config defaults() {
      return new Config(2048, 5, 4, 128, 15_000L, 12, 10L, 400L);
    }
  }

  private static final class Work<T> {
    final SqliteWriteBatchEngine.Job<T> fn;
    final boolean urgent;
    final Consumer<T> onCommit;
    final CompletableFuture<T> future = new CompletableFuture<>();
    T value;
    Throwable failure;
    boolean sqlError;

    Work(SqliteWriteBatchEngine.Job<T> fn, boolean urgent, Consumer<T> onCommit) {
      this.fn = fn;
      this.urgent = urgent;
      this.onCommit = onCommit;
    }

    void resetAttempt() {
      value = null;
      failure = null;
      sqlError = false;
    }

    void run(Connection connection) throws Exception {
      value = fn.run(connection);
    }

    void applyOnCommit() {
      if (failure == null && onCommit != null) {
        onCommit.accept(value);
      }
    }

    void abort(Throwable cause) {
      if (failure == null) {
        failure = cause;
      } else if (failure != cause) {
        failure.addSuppressed(cause);
      }
    }

    void finish() {
      if (failure == null) {
        future.complete(value);
      } else {
        future.completeExceptionally(failure);
      }
    }
  }

  private final Work<Void> shutdown = new Work<>(connection -> null, true, null);
  private final Database db;
  private final Config config;
  private final BlockingQueue<Work<?>> queue;
  private final ConcurrentLinkedQueue<Connection> readers = new ConcurrentLinkedQueue<>();
  private final List<Connection> leases = new ArrayList<>();
  private final Semaphore permits;
  private final Object closeMonitor = new Object();
  private final AtomicBoolean stopped = new AtomicBoolean();
  private final AtomicBoolean workerExited = new AtomicBoolean();
  private final LongAdder commits = new LongAdder();
  private final LongAdder bad = new LongAdder();
  private final LongAdder busyRetries = new LongAdder();
  private final LongAdder batchSplits = new LongAdder();
  private final LongAdder backpressureWaits = new LongAdder();
  private final AtomicInteger maxQueueDepth = new AtomicInteger();
  private volatile Connection writer;
  private volatile Throwable workerFailure;
  private final Thread worker;

  private L099_SqliteBatchBackpressureGuard(Database db, Config config) throws SQLException {
    this.db = Objects.requireNonNull(db, "db");
    this.config = Objects.requireNonNull(config, "config");
    this.queue = new ArrayBlockingQueue<>(config.queueCapacity());
    this.permits = new Semaphore(config.readerCount());
    this.writer = db.open();
    try {
      for (int i = 0; i < config.readerCount(); i++) {
        readers.add(openReader());
      }
    } catch (SQLException failure) {
      throw closeConnections(failure);
    }
    this.worker =
        Thread.ofPlatform().name("l099-wal-guarded-writer").daemon(true).start(this::loop);
  }

  public static L099_SqliteBatchBackpressureGuard open(Database db) throws SQLException {
    return open(db, Config.defaults());
  }

  public static L099_SqliteBatchBackpressureGuard open(Database db, Config config)
      throws SQLException {
    return new L099_SqliteBatchBackpressureGuard(db, config);
  }

  /** Bounded timed backpressure enqueue; safe 1-line replacement for non-blocking queue.offer. */
  public static <E> boolean offerWithBackpressure(
      BlockingQueue<E> targetQueue, E item, BooleanSupplier isStopped, long maxWaitMs) {
    if (targetQueue.offer(item)) {
      return true;
    }
    if (maxWaitMs <= 0L || isStopped.getAsBoolean()) {
      return false;
    }
    long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
    while (!isStopped.getAsBoolean()) {
      long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
      if (remainingMs <= 0L) {
        return false;
      }
      long sliceMs = Math.min(BACKPRESSURE_SLICE_MS, remainingMs);
      try {
        if (targetQueue.offer(item, sliceMs, TimeUnit.MILLISECONDS)) {
          return true;
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return false;
  }

  /** Recognizes SQLite BUSY/LOCKED (primary codes 5/6, extended codes, and English messages). */
  public static boolean isBusyOrLocked(Throwable failure) {
    for (Throwable cur = failure; cur != null; cur = cur.getCause()) {
      if (cur instanceof SQLException sqlEx) {
        int primary = sqlEx.getErrorCode() & 0xFF;
        if (primary == 5 || primary == 6) {
          return true;
        }
      }
      String msg = cur.getMessage();
      if (msg != null && isBusyMessage(msg)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isBusyMessage(String msg) {
    String lower = msg.toLowerCase(Locale.ROOT);
    return lower.contains("sqlite_busy")
        || lower.contains("sqlite_locked")
        || lower.contains("database is locked")
        || lower.contains("database table is locked");
  }

  /** Full-Jitter exponential backoff in [1, min(maxDelayMs, baseDelayMs * 2^attempt)]. */
  public static long computeFullJitterDelayMs(int attempt, long baseDelayMs, long maxDelayMs) {
    int shift = Math.min(Math.max(attempt, 0), 10);
    long exp = baseDelayMs * (1L << shift);
    long cap = Math.min(maxDelayMs, Math.max(baseDelayMs, exp));
    return ThreadLocalRandom.current().nextLong(1L, cap + 1L);
  }

  /** Returns a singleton SqliteWriteBatchEngine indexed by normalized database file path. */
  public static SqliteWriteBatchEngine sharedEngineFor(Database db) throws SQLException {
    return sharedEngineFor(db, 5, 3);
  }

  public static SqliteWriteBatchEngine sharedEngineFor(
      Database db, int windowMs, int readerCount) throws SQLException {
    Path key = normalizeKey(db);
    SqliteWriteBatchEngine existing = SHARED_ENGINES.get(key);
    if (existing != null) {
      return existing;
    }
    synchronized (SHARED_ENGINES) {
      existing = SHARED_ENGINES.get(key);
      if (existing != null) {
        return existing;
      }
      SqliteWriteBatchEngine created = createEngineOffLoop(db, windowMs, readerCount);
      SHARED_ENGINES.put(key, created);
      return created;
    }
  }

  public static void releaseSharedEngine(Database db) throws SQLException {
    Path key = normalizeKey(db);
    SqliteWriteBatchEngine removed;
    synchronized (SHARED_ENGINES) {
      removed = SHARED_ENGINES.remove(key);
    }
    if (removed != null) {
      removed.close();
    }
  }

  public static int sharedEngineCount() {
    return SHARED_ENGINES.size();
  }

  private static Path normalizeKey(Database db) {
    Objects.requireNonNull(db, "db");
    return db.file().toAbsolutePath().normalize();
  }

  private static SqliteWriteBatchEngine createEngineOffLoop(
      Database db, int windowMs, int readerCount) throws SQLException {
    if (ThreadExecutorMap.currentExecutor() == null) {
      return new SqliteWriteBatchEngine(db, windowMs, readerCount);
    }
    AtomicReference<SqliteWriteBatchEngine> holder = new AtomicReference<>();
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread init = Thread.ofPlatform().name("l099-wal-init").daemon(true).start(() -> {
      try {
        holder.set(new SqliteWriteBatchEngine(db, windowMs, readerCount));
      } catch (Throwable failure) {
        error.set(failure);
      }
    });
    joinQuietly(init, error);
    return unwrapInitResult(holder.get(), error.get());
  }

  private static void joinQuietly(Thread init, AtomicReference<Throwable> error) {
    try {
      init.join();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      error.compareAndSet(null, interrupted);
    }
  }

  private static SqliteWriteBatchEngine unwrapInitResult(
      SqliteWriteBatchEngine engine, Throwable failure) throws SQLException {
    if (failure instanceof SQLException sqlEx) {
      throw sqlEx;
    }
    if (failure != null) {
      throw new SQLException("Failed to initialize shared SqliteWriteBatchEngine", failure);
    }
    return engine;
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

  public long busyRetries() {
    return busyRetries.sum();
  }

  public long batchSplits() {
    return batchSplits.sum();
  }

  public long backpressureWaits() {
    return backpressureWaits.sum();
  }

  public int maxQueueDepth() {
    return maxQueueDepth.get();
  }

  public <T> CompletableFuture<T> submit(boolean immediate, SqliteWriteBatchEngine.Job<T> fn) {
    return submit(immediate, fn, null);
  }

  public <T> CompletableFuture<T> submit(
      boolean immediate, SqliteWriteBatchEngine.Job<T> fn, Consumer<T> onCommit) {
    Work<T> work = new Work<>(Objects.requireNonNull(fn, "fn"), immediate, onCommit);
    if (stopped.get() || workerExited.get()) {
      bad.increment();
      work.future.completeExceptionally(new RejectedExecutionException("WAL batch engine closed"));
      return work.future;
    }
    if (workerFailure != null) {
      bad.increment();
      work.future.completeExceptionally(
          new IllegalStateException("WAL batch writer failed", workerFailure));
      return work.future;
    }
    boolean offered = enqueueWithMetrics(work);
    if (!offered) {
      bad.increment();
      String reason =
          (stopped.get() || workerExited.get())
              ? "WAL batch engine closed"
              : "WAL queue backpressure timeout";
      work.future.completeExceptionally(new RejectedExecutionException(reason));
      return work.future;
    }
    if ((stopped.get() || workerExited.get()) && queue.remove(work)) {
      rejectAsClosed(work);
    }
    return work.future;
  }

  private boolean enqueueWithMetrics(Work<?> work) {
    if (queue.offer(work)) {
      recordQueueDepth();
      return true;
    }
    backpressureWaits.increment();
    boolean ok =
        offerWithBackpressure(
            queue,
            work,
            () -> stopped.get() || workerExited.get(),
            config.maxBackpressureWaitMs());
    if (ok) {
      recordQueueDepth();
    }
    return ok;
  }

  private void recordQueueDepth() {
    int depth = queue.size();
    maxQueueDepth.accumulateAndGet(depth, Math::max);
  }

  public <T> T write(boolean immediate, SqliteWriteBatchEngine.Job<T> job) throws Exception {
    return write(immediate, job, null);
  }

  public <T> T write(
      boolean immediate, SqliteWriteBatchEngine.Job<T> job, Consumer<T> onCommit)
      throws Exception {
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

  public <T> T read(SqliteWriteBatchEngine.Job<T> fn) throws Exception {
    if (stopped.get()) {
      throw new IllegalStateException("closed");
    }
    permits.acquire();
    try {
      if (stopped.get()) {
        throw new IllegalStateException("closed");
      }
      Connection connection = borrowReader();
      try {
        return fn.run(connection);
      } finally {
        returnReader(connection);
      }
    } finally {
      permits.release();
    }
  }

  private Connection borrowReader() throws SQLException {
    Connection connection = readers.poll();
    if (connection != null && !connection.isClosed()) {
      return connection;
    }
    retireReader(connection);
    if (stopped.get()) {
      throw new IllegalStateException("closed");
    }
    return openReader();
  }

  private void returnReader(Connection connection) {
    if (stopped.get()) {
      retireReader(connection);
      return;
    }
    try {
      if (connection != null && !connection.isClosed()) {
        readers.add(connection);
        return;
      }
    } catch (SQLException failure) {
      log.debug("Reader health check failed", failure);
    }
    retireReader(connection);
    if (!stopped.get()) {
      try {
        readers.add(openReader());
      } catch (SQLException failure) {
        log.warn("Could not rebuild SQLite reader connection", failure);
      }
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

  private Connection openReader() throws SQLException {
    Connection connection = db.open();
    try (Statement statement = connection.createStatement()) {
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

  private void loop() {
    List<Work<?>> batch = new ArrayList<>(config.maxBatchSize());
    try {
      while (!stopped.get() || !queue.isEmpty()) {
        if (!runNextBatch(batch)) {
          return;
        }
      }
    } catch (Throwable fatal) {
      failWorker(batch, fatal);
    } finally {
      workerExited.set(true);
      drainPendingAsRejected();
    }
  }

  private boolean runNextBatch(List<Work<?>> batch) {
    batch.clear();
    try {
      Work<?> first = stopped.get() ? queue.poll() : queue.take();
      if (first == null || first == shutdown) {
        return false;
      }
      boolean sawShutdown = collectBatch(batch, first);
      applyWithRetryAndSplit(batch);
      return !sawShutdown;
    } catch (InterruptedException interrupted) {
      if (!batch.isEmpty()) {
        applyWithRetryAndSplit(batch);
      }
      return !(stopped.get() && queue.isEmpty());
    }
  }

  private boolean collectBatch(List<Work<?>> batch, Work<?> first) throws InterruptedException {
    batch.add(first);
    Work<?> last = first;
    long until = System.nanoTime() + config.windowMs() * 1_000_000L;
    while (batch.size() < config.maxBatchSize() && !last.urgent && !stopped.get()) {
      long remaining = until - System.nanoTime();
      if (remaining <= 0L) {
        return false;
      }
      last = queue.poll(remaining, TimeUnit.NANOSECONDS);
      if (last == null) {
        return false;
      }
      if (last == shutdown) {
        return true;
      }
      batch.add(last);
    }
    while (stopped.get() && batch.size() < config.maxBatchSize()) {
      Work<?> next = queue.poll();
      if (next == null) {
        return false;
      }
      if (next == shutdown) {
        return true;
      }
      batch.add(next);
    }
    return false;
  }

  private void drainPendingAsRejected() {
    Work<?> item;
    while ((item = queue.poll()) != null) {
      if (item != shutdown) {
        rejectAsClosed(item);
      }
    }
  }

  private void rejectAsClosed(Work<?> item) {
    if (item.future.completeExceptionally(
        new RejectedExecutionException("WAL batch engine closed"))) {
      bad.increment();
    }
  }

  private void applyWithRetryAndSplit(List<Work<?>> items) {
    int retryLimit = items.size() > 1
        ? Math.min(config.maxBusyRetries(), SPLIT_TRIGGER_ATTEMPTS)
        : config.maxBusyRetries();
    int attempt = 0;
    while (true) {
      Throwable problem = executeBatchOnce(items);
      if (problem == null) {
        return;
      }
      if (canRetryBusy(problem, attempt, retryLimit)) {
        busyRetries.increment();
        sleepJitter(attempt++, problem);
        continue;
      }
      if (isBusyOrLocked(problem) && items.size() > 1) {
        splitAndApply(items);
        return;
      }
      abortBatch(items, problem);
      return;
    }
  }

  private Throwable executeBatchOnce(List<Work<?>> items) {
    WriteTxn tx = null;
    Statement statement = null;
    boolean committed = false;
    for (Work<?> item : items) {
      item.resetAttempt();
    }
    try {
      Connection connection = ensureWriter();
      tx = new WriteTxn(connection);
      statement = connection.createStatement();
      for (Work<?> item : items) {
        runSavepoint(connection, statement, item);
      }
      tx.commit();
      committed = true;
      finishCommittedBatch(items);
      return null;
    } catch (Throwable problem) {
      if (!committed) {
        rollbackQuietly(tx, problem);
        recoverWriterAfterFailure();
        return problem;
      }
      log.warn("Post-commit callback warning in L099 guard", problem);
      return null;
    } finally {
      closeStatementQuietly(statement);
    }
  }

  private void runSavepoint(Connection connection, Statement statement, Work<?> item)
      throws Throwable {
    statement.execute("SAVEPOINT l099_req");
    try {
      item.run(connection);
    } catch (Exception rejected) {
      rollbackSavepoint(statement, rejected);
      if (isBusyOrLocked(rejected)) {
        throw rejected;
      }
      item.failure = rejected;
      item.sqlError = rejected instanceof SQLException;
    }
    statement.execute("RELEASE l099_req");
  }

  private static void rollbackSavepoint(Statement statement, Exception rejected) throws Exception {
    try {
      statement.execute("ROLLBACK TO l099_req");
    } catch (SQLException cleanup) {
      rejected.addSuppressed(cleanup);
      throw rejected;
    }
  }

  private void finishCommittedBatch(List<Work<?>> items) {
    commits.increment();
    for (Work<?> item : items) {
      if (item.sqlError) {
        bad.increment();
      }
      runOnCommit(item);
      item.finish();
    }
  }

  private static void runOnCommit(Work<?> item) {
    try {
      item.applyOnCommit();
    } catch (Throwable problem) {
      item.abort(problem);
    }
  }

  private boolean canRetryBusy(Throwable problem, int attempt, int retryLimit) {
    return attempt < retryLimit
        && !Thread.currentThread().isInterrupted()
        && isBusyOrLocked(problem);
  }

  private void sleepJitter(int attempt, Throwable cause) {
    long delayMs =
        computeFullJitterDelayMs(attempt, config.baseRetryDelayMs(), config.maxRetryDelayMs());
    try {
      Thread.sleep(delayMs);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      cause.addSuppressed(interrupted);
    }
  }

  private void splitAndApply(List<Work<?>> items) {
    batchSplits.increment();
    int mid = items.size() / 2;
    applyWithRetryAndSplit(new ArrayList<>(items.subList(0, mid)));
    applyWithRetryAndSplit(new ArrayList<>(items.subList(mid, items.size())));
  }

  private void abortBatch(List<Work<?>> items, Throwable problem) {
    bad.add(items.size());
    for (Work<?> item : items) {
      item.abort(problem);
      item.finish();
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

  private void recoverWriterAfterFailure() {
    Connection current = writer;
    if (current == null) {
      return;
    }
    try {
      if (!current.isClosed() && current.getAutoCommit()) {
        return;
      }
    } catch (SQLException failure) {
      log.debug("Writer health check failed after rollback; reopening", failure);
    }
    writer = null;
    closeQuietly(current);
  }

  private void failWorker(List<Work<?>> batch, Throwable fatal) {
    log.error("L099 guarded SQLite writer terminated unexpectedly", fatal);
    workerFailure = fatal;
    List<Work<?>> pending = new ArrayList<>(batch);
    queue.drainTo(pending);
    int failed = 0;
    for (Work<?> item : pending) {
      if (item != shutdown) {
        failed++;
        item.future.completeExceptionally(fatal);
      }
    }
    bad.add(Math.max(1, failed));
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

  private static void closeStatementQuietly(Statement statement) {
    if (statement == null) {
      return;
    }
    try {
      statement.close();
    } catch (SQLException failure) {
      log.debug("Failed to close L099 batch statement", failure);
    }
  }

  private static void closeQuietly(Connection lease) {
    if (lease == null) {
      return;
    }
    try {
      lease.close();
    } catch (SQLException failure) {
      log.debug("Failed to close SQLite lease", failure);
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

  @Override
  public void close() throws SQLException {
    if (Thread.currentThread() == worker) {
      throw new IllegalStateException("Cannot close guard from writer thread");
    }
    synchronized (closeMonitor) {
      if (!stopped.compareAndSet(false, true)) {
        return;
      }
      queue.offer(shutdown);
      awaitWorker();
      drainPendingAsRejected();
      permits.acquireUninterruptibly(config.readerCount());
      try {
        SQLException failure = closeConnections(null);
        if (failure != null) {
          throw failure;
        }
      } finally {
        permits.release(config.readerCount());
      }
    }
  }

  private void awaitWorker() {
    boolean interrupted = false;
    while (worker.isAlive()) {
      try {
        worker.join(20L);
        if (worker.isAlive()) {
          queue.offer(shutdown);
        }
      } catch (InterruptedException duringDrain) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
