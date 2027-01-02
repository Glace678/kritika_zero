/* 【模块职责】提供 L096 怪物掉落与通关结算单写者异步微批队列、SAVEPOINT 故障隔离与 Schema/DAO 复用防线胶囊。
 * 【上游入口与下游输出】供 MonsterLootSync、StageSettlementSync 与 GroundLootPersistence 次日 1 行接线调用；后台单写线程批量经 Database.open() + WriteTxn.withFiveSecondWait 提交后回投原 EventLoop。
 * 【线程模型与不变量】严禁修改 Database.java；生产端采用无锁 MPSC 入队（ConcurrentLinkedQueue + LockSupport），按提交顺序串行落库，未 commit 成功绝不回调发包；单条任务异常仅回滚本 SAVEPOINT 并释放幂等键，停机 close() 排空后残留严格为 0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更批大小、聚合窗口、SAVEPOINT 隔离或幂等键淘汰策略后，运行 L096_LootSettlementAsyncWriteGuardTest 验证。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.feature.WriteTxn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L096_LootSettlementAsyncWriteGuard implements AutoCloseable {
  private static final Logger log =
      LoggerFactory.getLogger(L096_LootSettlementAsyncWriteGuard.class);

  public static final int DEFAULT_MAX_BATCH_SIZE = 32;
  public static final long DEFAULT_MAX_DELAY_MS = 2L;
  public static final int DEFAULT_MAX_IDEMPOTENCY_KEYS = 65_536;
  public static final long DEFAULT_SHUTDOWN_TIMEOUT_MS = 10_000L;

  private static final AtomicInteger WORKER_SEQ = new AtomicInteger();
  private static final Object SCHEMA_CACHE_LOCK = new Object();
  private static final WeakHashMap<Database, SchemaMetadata> SCHEMA_CACHE = new WeakHashMap<>();
  private static final Object DAO_CACHE_LOCK = new Object();
  private static final WeakHashMap<Database, MonsterLootDao> SHARED_LOOT_DAOS = new WeakHashMap<>();
  private static final Object GUARD_REGISTRY_LOCK = new Object();
  private static final WeakHashMap<Database, L096_LootSettlementAsyncWriteGuard> DEFAULT_GUARDS =
      new WeakHashMap<>();

  private static final RandomGenerator THREAD_LOCAL_RANDOM =
      new RandomGenerator() {
        @Override
        public long nextLong() {
          return ThreadLocalRandom.current().nextLong();
        }

        @Override
        public double nextDouble() {
          return ThreadLocalRandom.current().nextDouble();
        }

        @Override
        public int nextInt(int bound) {
          return ThreadLocalRandom.current().nextInt(bound);
        }

        @Override
        public int nextInt(int origin, int bound) {
          return ThreadLocalRandom.current().nextInt(origin, bound);
        }
      };

  public enum OpType {
    LOOT_DRAIN,
    LOOT_PICKUP,
    SETTLEMENT_OPEN,
    SETTLEMENT_CLAIM,
    CUSTOM
  }

  public record IdempotencyKey(long characterId, String runId, OpType opType, long seq) {
    public IdempotencyKey {
      if (characterId <= 0L) {
        throw new IllegalArgumentException("characterId must be positive");
      }
      if (runId == null || runId.isBlank()) {
        throw new IllegalArgumentException("runId must not be blank");
      }
      Objects.requireNonNull(opType, "opType");
    }
  }

  @FunctionalInterface
  public interface SqlWriteWork<T> {
    T execute(Connection connection) throws Exception;
  }

  public record SubmitHandle<T>(CompletableFuture<T> future, boolean deduplicated) {}

  private enum KeyState {
    IN_FLIGHT,
    COMMITTED
  }

  private static final class SchemaMetadata {
    volatile Boolean hasRunSerialColumn;
    volatile Boolean hasStatusSourceColumn;
    final AtomicInteger probeCount = new AtomicInteger();
  }

  private static final class WriteTask<T> {
    final IdempotencyKey idempotencyKey;
    final SqlWriteWork<T> work;
    final Executor callbackExecutor;
    final Consumer<T> onSuccess;
    final Consumer<Throwable> onError;
    final CompletableFuture<T> future = new CompletableFuture<>();
    T result;
    Throwable failure;
    boolean succeeded;

    WriteTask(
        IdempotencyKey idempotencyKey,
        SqlWriteWork<T> work,
        Executor callbackExecutor,
        Consumer<T> onSuccess,
        Consumer<Throwable> onError) {
      this.idempotencyKey = idempotencyKey;
      this.work = work;
      this.callbackExecutor = callbackExecutor;
      this.onSuccess = onSuccess;
      this.onError = onError;
    }

    void runWork(Connection connection) throws Exception {
      this.result = work.execute(connection);
    }

    void notifySuccess() {
      dispatchCallback(
          () -> {
            if (onSuccess != null) {
              onSuccess.accept(result);
            }
          });
      future.complete(result);
    }

    void notifyFailure(Throwable cause) {
      Throwable effective = cause == null ? new IllegalStateException("Write task failed") : cause;
      dispatchCallback(
          () -> {
            if (onError != null) {
              onError.accept(effective);
            }
          });
      future.completeExceptionally(effective);
    }

    private void dispatchCallback(Runnable action) {
      if (callbackExecutor != null) {
        try {
          callbackExecutor.execute(action);
          return;
        } catch (RuntimeException dispatchFailure) {
          log.warn("[L096-async-write] callback dispatch failed, running inline", dispatchFailure);
        }
      }
      try {
        action.run();
      } catch (Throwable callbackFailure) {
        log.warn("[L096-async-write] callback execution failed", callbackFailure);
      }
    }
  }

  private static final WriteTask<Void> POISON_PILL =
      new WriteTask<>(null, ignored -> null, null, null, null);

  private final Database database;
  private final int maxBatchSize;
  private final long maxDelayNanos;
  private final int maxIdempotencyKeys;
  private final ConcurrentLinkedQueue<WriteTask<?>> queue = new ConcurrentLinkedQueue<>();
  private final ConcurrentHashMap<IdempotencyKey, KeyState> seenKeys =
      new ConcurrentHashMap<>(1024);
  private final ConcurrentLinkedQueue<IdempotencyKey> committedKeyOrder =
      new ConcurrentLinkedQueue<>();
  private final AtomicInteger inFlightSubmits = new AtomicInteger();
  private final AtomicInteger pendingTasks = new AtomicInteger();
  private final AtomicInteger activeWorkers = new AtomicInteger();
  private final AtomicBoolean writerParked = new AtomicBoolean();
  private final AtomicBoolean closeRequested = new AtomicBoolean();
  private final LongAdder totalSubmitted = new LongAdder();
  private final LongAdder totalCommitted = new LongAdder();
  private final LongAdder totalFailed = new LongAdder();
  private final LongAdder totalDeduplicated = new LongAdder();
  private final LongAdder totalBatches = new LongAdder();
  private final LongAdder totalSavepointRollbacks = new LongAdder();
  private final Thread writerThread;
  private volatile boolean closed;

  public L096_LootSettlementAsyncWriteGuard(Database database) {
    this(database, DEFAULT_MAX_BATCH_SIZE, DEFAULT_MAX_DELAY_MS, DEFAULT_MAX_IDEMPOTENCY_KEYS);
  }

  public L096_LootSettlementAsyncWriteGuard(
      Database database, int maxBatchSize, long maxDelayMs) {
    this(database, maxBatchSize, maxDelayMs, DEFAULT_MAX_IDEMPOTENCY_KEYS);
  }

  public L096_LootSettlementAsyncWriteGuard(
      Database database, int maxBatchSize, long maxDelayMs, int maxIdempotencyKeys) {
    this.database = Objects.requireNonNull(database, "database");
    if (maxBatchSize <= 0) {
      throw new IllegalArgumentException("maxBatchSize must be positive");
    }
    if (maxDelayMs < 0L) {
      throw new IllegalArgumentException("maxDelayMs must be non-negative");
    }
    if (maxIdempotencyKeys <= 0) {
      throw new IllegalArgumentException("maxIdempotencyKeys must be positive");
    }
    this.maxBatchSize = maxBatchSize;
    this.maxDelayNanos = TimeUnit.MILLISECONDS.toNanos(maxDelayMs);
    this.maxIdempotencyKeys = maxIdempotencyKeys;
    this.writerThread =
        new Thread(this::writerLoop, "jfzr-l096-loot-writer-" + WORKER_SEQ.incrementAndGet());
    this.writerThread.setDaemon(true);
    this.activeWorkers.set(1);
    this.writerThread.start();
  }

  public static L096_LootSettlementAsyncWriteGuard defaultFor(Database database) {
    Objects.requireNonNull(database, "database");
    synchronized (GUARD_REGISTRY_LOCK) {
      L096_LootSettlementAsyncWriteGuard existing = DEFAULT_GUARDS.get(database);
      if (existing != null && !existing.isClosed()) {
        return existing;
      }
      L096_LootSettlementAsyncWriteGuard created = new L096_LootSettlementAsyncWriteGuard(database);
      DEFAULT_GUARDS.put(database, created);
      return created;
    }
  }

  public static MonsterLootDao sharedLootDao(Database database) {
    Objects.requireNonNull(database, "database");
    synchronized (DAO_CACHE_LOCK) {
      return SHARED_LOOT_DAOS.computeIfAbsent(
          database, db -> new MonsterLootDao(db, THREAD_LOCAL_RANDOM));
    }
  }

  public static boolean hasRunSerialColumn(Database database, Connection connection)
      throws SQLException {
    Objects.requireNonNull(database, "database");
    Objects.requireNonNull(connection, "connection");
    SchemaMetadata meta = schemaMetadata(database);
    Boolean cached = meta.hasRunSerialColumn;
    if (cached != null) {
      return cached;
    }
    synchronized (meta) {
      if (meta.hasRunSerialColumn == null) {
        meta.probeCount.incrementAndGet();
        meta.hasRunSerialColumn =
            probeTableHasColumn(connection, "monster_ground_loot", "run_serial");
      }
      return meta.hasRunSerialColumn;
    }
  }

  public static boolean hasStatusSourceColumn(Database database, Connection connection)
      throws SQLException {
    Objects.requireNonNull(database, "database");
    Objects.requireNonNull(connection, "connection");
    SchemaMetadata meta = schemaMetadata(database);
    Boolean cached = meta.hasStatusSourceColumn;
    if (cached != null) {
      return cached;
    }
    synchronized (meta) {
      if (meta.hasStatusSourceColumn == null) {
        meta.probeCount.incrementAndGet();
        meta.hasStatusSourceColumn =
            probeTableHasColumn(connection, "monster_ground_status", "source");
      }
      return meta.hasStatusSourceColumn;
    }
  }

  public static int schemaProbeCount(Database database) {
    Objects.requireNonNull(database, "database");
    synchronized (SCHEMA_CACHE_LOCK) {
      SchemaMetadata meta = SCHEMA_CACHE.get(database);
      return meta == null ? 0 : meta.probeCount.get();
    }
  }

  public static void invalidateSchemaCache(Database database) {
    if (database == null) {
      return;
    }
    synchronized (SCHEMA_CACHE_LOCK) {
      SCHEMA_CACHE.remove(database);
    }
  }

  public <T> SubmitHandle<T> submit(
      IdempotencyKey idempotencyKey,
      SqlWriteWork<T> work,
      Executor callbackExecutor,
      Consumer<T> onSuccess,
      Consumer<Throwable> onError) {
    Objects.requireNonNull(work, "work");
    inFlightSubmits.incrementAndGet();
    try {
      if (closed) {
        throw new RejectedExecutionException("L096_LootSettlementAsyncWriteGuard is closed");
      }
      if (idempotencyKey != null
          && seenKeys.putIfAbsent(idempotencyKey, KeyState.IN_FLIGHT) != null) {
        totalDeduplicated.increment();
        return new SubmitHandle<>(CompletableFuture.completedFuture(null), true);
      }
      WriteTask<T> task =
          new WriteTask<>(idempotencyKey, work, callbackExecutor, onSuccess, onError);
      pendingTasks.incrementAndGet();
      totalSubmitted.increment();
      queue.offer(task);
      wakeWriter();
      return new SubmitHandle<>(task.future, false);
    } finally {
      inFlightSubmits.decrementAndGet();
    }
  }

  public <T> CompletableFuture<T> submit(
      SqlWriteWork<T> work,
      Executor callbackExecutor,
      Consumer<T> onSuccess,
      Consumer<Throwable> onError) {
    return submit(null, work, callbackExecutor, onSuccess, onError).future();
  }

  public int pendingCount() {
    return pendingTasks.get();
  }

  public int activeWorkerCount() {
    return activeWorkers.get();
  }

  public boolean isClosed() {
    return closed;
  }

  public long totalSubmitted() {
    return totalSubmitted.sum();
  }

  public long totalCommitted() {
    return totalCommitted.sum();
  }

  public long totalFailed() {
    return totalFailed.sum();
  }

  public long totalDeduplicated() {
    return totalDeduplicated.sum();
  }

  public long totalBatches() {
    return totalBatches.sum();
  }

  public long totalSavepointRollbacks() {
    return totalSavepointRollbacks.sum();
  }

  @Override
  public void close() {
    if (!closeRequested.compareAndSet(false, true)) {
      joinWriterThread();
      return;
    }
    closed = true;
    while (inFlightSubmits.get() > 0) {
      Thread.onSpinWait();
    }
    queue.offer(POISON_PILL);
    wakeWriter();
    joinWriterThread();
  }

  private void wakeWriter() {
    if (writerParked.compareAndSet(true, false)) {
      LockSupport.unpark(writerThread);
    }
  }

  private void joinWriterThread() {
    if (Thread.currentThread() == writerThread) {
      return;
    }
    boolean interrupted = false;
    try {
      writerThread.join(DEFAULT_SHUTDOWN_TIMEOUT_MS);
      if (writerThread.isAlive()) {
        writerThread.interrupt();
        writerThread.join(2_000L);
      }
    } catch (InterruptedException ie) {
      interrupted = true;
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private void writerLoop() {
    List<WriteTask<?>> batch = new ArrayList<>(maxBatchSize);
    try {
      while (true) {
        batch.clear();
        boolean stopRequested = collectBatch(batch);
        if (!batch.isEmpty()) {
          executeBatch(batch);
        }
        if (stopRequested) {
          drainRemainingAfterStop(batch);
          break;
        }
      }
    } finally {
      activeWorkers.set(0);
    }
  }

  private WriteTask<?> awaitFirstTask() {
    while (true) {
      WriteTask<?> task = queue.poll();
      if (task != null) {
        return task;
      }
      if (closed && queue.isEmpty()) {
        return POISON_PILL;
      }
      writerParked.set(true);
      task = queue.poll();
      if (task != null) {
        writerParked.set(false);
        return task;
      }
      LockSupport.park();
      writerParked.set(false);
      if (Thread.interrupted() && closed) {
        return POISON_PILL;
      }
    }
  }

  private boolean collectBatch(List<WriteTask<?>> batch) {
    WriteTask<?> first = awaitFirstTask();
    if (first == POISON_PILL) {
      return true;
    }
    batch.add(first);
    if (maxBatchSize <= 1) {
      return false;
    }
    long deadline = System.nanoTime() + maxDelayNanos;
    while (batch.size() < maxBatchSize) {
      WriteTask<?> next = queue.poll();
      if (next != null) {
        if (next == POISON_PILL) {
          return true;
        }
        batch.add(next);
        continue;
      }
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0L) {
        break;
      }
      writerParked.set(true);
      next = queue.poll();
      if (next != null) {
        writerParked.set(false);
        if (next == POISON_PILL) {
          return true;
        }
        batch.add(next);
        continue;
      }
      LockSupport.parkNanos(remaining);
      writerParked.set(false);
      if (Thread.interrupted() && closed) {
        return true;
      }
    }
    return false;
  }

  private void drainRemainingAfterStop(List<WriteTask<?>> batch) {
    while (true) {
      batch.clear();
      while (batch.size() < maxBatchSize) {
        WriteTask<?> next = queue.poll();
        if (next == null) {
          break;
        }
        if (next != POISON_PILL) {
          batch.add(next);
        }
      }
      if (batch.isEmpty()) {
        return;
      }
      executeBatch(batch);
    }
  }

  private void executeBatch(List<WriteTask<?>> batch) {
    totalBatches.increment();
    Throwable batchFailure = null;
    try (Connection connection = database.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(connection)) {
      int succeededInBatch = runTasksWithSavepoints(connection, batch);
      if (succeededInBatch > 0) {
        txn.commit();
      } else {
        txn.rollback();
      }
    } catch (Throwable failure) {
      batchFailure = failure;
    }
    finalizeBatchCallbacks(batch, batchFailure);
  }

  private int runTasksWithSavepoints(Connection connection, List<WriteTask<?>> batch) {
    int succeeded = 0;
    for (int i = 0; i < batch.size(); i++) {
      WriteTask<?> task = batch.get(i);
      String savepoint = "l096_sp_" + i;
      try {
        executeSql(connection, "SAVEPOINT " + savepoint);
        task.runWork(connection);
        executeSql(connection, "RELEASE SAVEPOINT " + savepoint);
        task.succeeded = true;
        succeeded++;
      } catch (Throwable taskError) {
        task.succeeded = false;
        task.failure = taskError;
        totalSavepointRollbacks.increment();
        rollbackSavepointQuietly(connection, savepoint, taskError);
      }
    }
    return succeeded;
  }

  private void finalizeBatchCallbacks(List<WriteTask<?>> batch, Throwable batchFailure) {
    for (WriteTask<?> task : batch) {
      try {
        if (batchFailure == null && task.succeeded) {
          markIdempotencyCommitted(task.idempotencyKey);
          totalCommitted.increment();
          task.notifySuccess();
        } else {
          releaseIdempotencyKey(task.idempotencyKey);
          totalFailed.increment();
          Throwable effectiveFailure = task.failure != null ? task.failure : batchFailure;
          task.notifyFailure(effectiveFailure);
        }
      } finally {
        pendingTasks.decrementAndGet();
      }
    }
  }

  private void markIdempotencyCommitted(IdempotencyKey key) {
    if (key == null) {
      return;
    }
    seenKeys.put(key, KeyState.COMMITTED);
    committedKeyOrder.offer(key);
    while (seenKeys.size() > maxIdempotencyKeys) {
      IdempotencyKey oldest = committedKeyOrder.poll();
      if (oldest == null) {
        break;
      }
      seenKeys.remove(oldest, KeyState.COMMITTED);
    }
  }

  private void releaseIdempotencyKey(IdempotencyKey key) {
    if (key != null) {
      seenKeys.remove(key, KeyState.IN_FLIGHT);
    }
  }

  private static void executeSql(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static void rollbackSavepointQuietly(
      Connection connection, String savepoint, Throwable primary) {
    try {
      executeSql(connection, "ROLLBACK TO SAVEPOINT " + savepoint);
      executeSql(connection, "RELEASE SAVEPOINT " + savepoint);
    } catch (SQLException rollbackError) {
      if (rollbackError != primary) {
        primary.addSuppressed(rollbackError);
      }
    }
  }

  private static SchemaMetadata schemaMetadata(Database database) {
    synchronized (SCHEMA_CACHE_LOCK) {
      return SCHEMA_CACHE.computeIfAbsent(database, ignored -> new SchemaMetadata());
    }
  }

  private static boolean probeTableHasColumn(
      Connection connection, String tableName, String columnName) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }
}
