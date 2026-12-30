/* 【模块职责】提供外围分级 SQLite WAL Checkpoint 调度、读租约钉死看门狗与备份前预刷辅助。
 * 【上游入口与下游输出】供外围调度器、DAO 读路径与 SaveGuardianService 调用；仅访问 Database 既有公开接口。
 * 【线程模型与不变量】并发安全；绝不强杀活跃 JDBC 连接，钉死时告警并降级 PASSIVE 避免 TRUNCATE 长尾阻塞。
 * 【修改后的验证入口】编译 build.py 并运行 org.jfzr.loadlab.L099_WalCheckpointWatchdogGuardTest。
 */

package org.jfzr.redteam.guards;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L099_WalCheckpointWatchdogGuard implements AutoCloseable {
  public static final String ENABLED_PROP = "jfzr.l099.walWatchdog.enabled";
  public static final String INTERVAL_MS_PROP = "jfzr.l099.walWatchdog.intervalMs";
  private static final int WAL_HEADER_BYTES = 32;
  private static final int WAL_FRAME_HEADER_BYTES = 24;
  private static final int MIN_BACKUP_BUSY_TIMEOUT_MS = 5_000;
  private static final long DEFAULT_INTERVAL_MS = 5_000L;
  private static final Logger log = LoggerFactory.getLogger(L099_WalCheckpointWatchdogGuard.class);

  public enum CheckpointMode {
    SKIPPED, PASSIVE, RESTART, TRUNCATE_IDLE
  }

  public record Config(
      int lowWatermarkPages, int highWatermarkPages, long maxLeaseHoldMs,
      int restartBusyTimeoutMs, int backupBusyTimeoutMs, int pageSizeBytes) {
    public Config {
      requireAtLeast(lowWatermarkPages, 1, "lowWatermarkPages");
      requireAtLeast(highWatermarkPages, lowWatermarkPages, "highWatermarkPages");
      requireAtLeast(maxLeaseHoldMs, 0L, "maxLeaseHoldMs");
      requireAtLeast(restartBusyTimeoutMs, 10, "restartBusyTimeoutMs");
      requireAtLeast(backupBusyTimeoutMs, MIN_BACKUP_BUSY_TIMEOUT_MS, "backupBusyTimeoutMs");
      requireAtLeast(pageSizeBytes, 512, "pageSizeBytes");
    }

    public static Config defaults() {
      return new Config(64, 512, 5_000L, 250, MIN_BACKUP_BUSY_TIMEOUT_MS, 4096);
    }
  }

  private static void requireAtLeast(long value, long min, String name) {
    if (value < min) {
      throw new IllegalArgumentException(name + " must be >= " + min);
    }
  }

  public record CheckpointMetrics(
      CheckpointMode mode, int busy, int logPages, int checkpointedPages,
      long elapsedMs, long walBytesBefore, long walBytesAfter) {
    public boolean isPinned() {
      return busy != 0 || (logPages > 0 && checkpointedPages < logPages);
    }
  }

  public record PinnedLeaseInfo(
      long leaseId, String callerTag, String threadName, long holdMs, long openedAtEpochMs) {}

  public record PinAlert(
      Path databasePath, int checkedOutLeases, int idleLeases, int logPages,
      int checkpointedPages, int consecutiveBusy, List<PinnedLeaseInfo> pinnedLeases,
      long detectedAtEpochMs) {}

  private record TrackedLeaseEntry(
      long leaseId, String callerTag, String threadName,
      long openedAtNanos, long openedAtEpochMs) {}

  private record RawCheckpoint(int busy, int logPages, int checkpointedPages) {}

  private final Config config;
  private final Consumer<PinAlert> alertListener;
  private final ConcurrentHashMap<Long, TrackedLeaseEntry> activeLeases = new ConcurrentHashMap<>();
  private final AtomicLong leaseSeq = new AtomicLong(1L);
  private final AtomicInteger consecutiveBusy = new AtomicInteger(0);
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private volatile ScheduledExecutorService scheduler;
  private volatile ScheduledFuture<?> scheduledTask;

  public L099_WalCheckpointWatchdogGuard() {
    this(Config.defaults(), null);
  }

  public L099_WalCheckpointWatchdogGuard(Config config, Consumer<PinAlert> alertListener) {
    this.config = Objects.requireNonNull(config, "config");
    this.alertListener = alertListener;
  }

  public static L099_WalCheckpointWatchdogGuard startDefaultIfEnabled(Database db) {
    Objects.requireNonNull(db, "db");
    if (!Boolean.parseBoolean(System.getProperty(ENABLED_PROP, "true"))) {
      return null;
    }
    long intervalMs = Math.max(500L, Long.getLong(INTERVAL_MS_PROP, DEFAULT_INTERVAL_MS));
    var guard = new L099_WalCheckpointWatchdogGuard();
    guard.startScheduled(db, intervalMs);
    return guard;
  }

  public Config config() {
    return config;
  }

  public int consecutiveBusyCount() {
    return consecutiveBusy.get();
  }

  public int activeTrackedLeaseCount() {
    return activeLeases.size();
  }

  public synchronized void startScheduled(Database db, long intervalMs) {
    Objects.requireNonNull(db, "db");
    if (intervalMs < 100L) {
      throw new IllegalArgumentException("intervalMs must be >= 100");
    }
    if (closed.get() || scheduler != null) {
      return;
    }
    ScheduledExecutorService pool = Executors.newSingleThreadScheduledExecutor(runnable -> {
      Thread thread = new Thread(runnable, "l099-wal-checkpoint-watchdog");
      thread.setDaemon(true);
      return thread;
    });
    this.scheduler = pool;
    this.scheduledTask = pool.scheduleWithFixedDelay(
        () -> runScheduledTick(db), intervalMs, intervalMs, TimeUnit.MILLISECONDS);
  }

  private void runScheduledTick(Database db) {
    try {
      checkpointStep(db);
    } catch (Exception failure) {
      log.warn("[L099] scheduled WAL checkpoint tick failed: {}", failure.getMessage());
    }
  }

  public CheckpointMetrics checkpointStep(Database db) throws SQLException {
    Objects.requireNonNull(db, "db");
    long startNanos = System.nanoTime();
    if (db.isReadOnlySnapshot()) {
      return new CheckpointMetrics(CheckpointMode.SKIPPED, 0, 0, 0, 0L, 0L, 0L);
    }
    long walBytesBefore = readWalBytes(db.file());
    int estimatedPages = estimateWalPages(walBytesBefore);
    int[] leaseCountsBefore = db.openLeaseCounts();
    int externalCheckedOut = leaseCountsBefore[0];
    int priorBusy = consecutiveBusy.get();
    if (estimatedPages < config.lowWatermarkPages() && priorBusy == 0) {
      return skippedMetrics(estimatedPages, startNanos, walBytesBefore);
    }
    CheckpointMode selectedMode = selectMode(estimatedPages, priorBusy, externalCheckedOut);
    return executeAndRecord(
        db, selectedMode, priorBusy > 0, externalCheckedOut, leaseCountsBefore[1],
        walBytesBefore, startNanos);
  }

  private CheckpointMode selectMode(int estimatedPages, int priorBusy, int externalCheckedOut) {
    boolean highWatermark = estimatedPages >= config.highWatermarkPages();
    boolean hasTrackedPinned = !detectPinnedLeases(config.maxLeaseHoldMs()).isEmpty();
    if (highWatermark && priorBusy == 0 && !hasTrackedPinned) {
      return CheckpointMode.RESTART;
    }
    if (priorBusy > 0 && externalCheckedOut == 0 && activeLeases.isEmpty()) {
      return CheckpointMode.RESTART;
    }
    return CheckpointMode.PASSIVE;
  }

  private CheckpointMetrics executeAndRecord(
      Database db,
      CheckpointMode mode,
      boolean wasPinned,
      int externalCheckedOut,
      int idleLeases,
      long walBytesBefore,
      long startNanos)
      throws SQLException {
    RawCheckpoint raw = executeCheckpoint(db, mode);
    CheckpointMode finalMode = mode;
    if (raw.busy() == 0 && shouldTruncateIdle(mode, wasPinned, externalCheckedOut)) {
      RawCheckpoint truncated = executeCheckpoint(db, CheckpointMode.TRUNCATE_IDLE);
      if (truncated.busy() == 0) {
        raw = truncated;
        finalMode = CheckpointMode.TRUNCATE_IDLE;
      }
    }
    handlePinState(db, raw, externalCheckedOut, idleLeases);
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    long walBytesAfter = readWalBytes(db.file());
    return new CheckpointMetrics(
        finalMode, raw.busy(), raw.logPages(), raw.checkpointedPages(),
        elapsedMs, walBytesBefore, walBytesAfter);
  }

  private boolean shouldTruncateIdle(
      CheckpointMode mode, boolean wasPinned, int externalCheckedOut) {
    if (externalCheckedOut != 0 || !activeLeases.isEmpty()) {
      return false;
    }
    return mode == CheckpointMode.RESTART || wasPinned;
  }

  private RawCheckpoint executeCheckpoint(Database db, CheckpointMode mode) throws SQLException {
    String pragma = switch (mode) {
      case PASSIVE -> "PRAGMA wal_checkpoint(PASSIVE)";
      case RESTART -> "PRAGMA wal_checkpoint(RESTART)";
      case TRUNCATE_IDLE -> "PRAGMA wal_checkpoint(TRUNCATE)";
      case SKIPPED -> throw new IllegalStateException("Cannot execute SKIPPED mode");
    };
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      if (mode == CheckpointMode.RESTART || mode == CheckpointMode.TRUNCATE_IDLE) {
        stmt.execute("PRAGMA busy_timeout=" + config.restartBusyTimeoutMs());
      }
      return readCheckpointResult(stmt, pragma);
    }
  }

  private RawCheckpoint readCheckpointResult(Statement stmt, String pragma) throws SQLException {
    try (ResultSet rs = stmt.executeQuery(pragma)) {
      if (rs.next()) {
        return new RawCheckpoint(rs.getInt(1), rs.getInt(2), rs.getInt(3));
      }
      return new RawCheckpoint(0, 0, 0);
    }
  }

  private void handlePinState(
      Database db, RawCheckpoint raw, int externalCheckedOut, int idleLeases) {
    boolean partialPin =
        raw.logPages() > config.lowWatermarkPages() && raw.checkpointedPages() < raw.logPages();
    if (raw.busy() == 0 && !partialPin) {
      consecutiveBusy.set(0);
      return;
    }
    int busyStreak = consecutiveBusy.incrementAndGet();
    boolean overThreshold = raw.logPages() > config.lowWatermarkPages() || raw.logPages() > 0;
    boolean hasHolders = externalCheckedOut > 0 || !activeLeases.isEmpty();
    if (!overThreshold || !hasHolders) {
      return;
    }
    List<PinnedLeaseInfo> pinned = detectPinnedLeases(config.maxLeaseHoldMs());
    if (pinned.isEmpty()) {
      pinned = detectPinnedLeases(0L);
    }
    PinAlert alert = new PinAlert(
        db.file(), externalCheckedOut, idleLeases, raw.logPages(),
        raw.checkpointedPages(), busyStreak, pinned, System.currentTimeMillis());
    emitPinAlert(alert);
  }

  private void emitPinAlert(PinAlert alert) {
    log.warn(
        "[L099] WAL checkpoint pinned: db={} checkedOut={} logPages={} ckpt={} streak={} holders={}",
        alert.databasePath(), alert.checkedOutLeases(), alert.logPages(),
        alert.checkpointedPages(), alert.consecutiveBusy(), alert.pinnedLeases());
    if (alertListener != null) {
      alertListener.accept(alert);
    }
  }

  public Connection openTrackedReadLease(Database db, String callerTag) throws SQLException {
    Objects.requireNonNull(db, "db");
    String normalizedTag = (callerTag == null || callerTag.isBlank()) ? "unknown" : callerTag;
    Connection delegate = db.open();
    long leaseId = leaseSeq.getAndIncrement();
    var entry = new TrackedLeaseEntry(
        leaseId, normalizedTag, Thread.currentThread().getName(),
        System.nanoTime(), System.currentTimeMillis());
    activeLeases.put(leaseId, entry);
    var handler = new TrackedConnectionHandler(delegate, leaseId, normalizedTag);
    return (Connection) Proxy.newProxyInstance(
        L099_WalCheckpointWatchdogGuard.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        handler);
  }

  public Connection guardedReadLease(Database db, String callerTag) throws SQLException {
    return openTrackedReadLease(db, callerTag);
  }

  public List<PinnedLeaseInfo> detectPinnedLeases(long maxHoldMs) {
    if (maxHoldMs < 0L) {
      throw new IllegalArgumentException("maxHoldMs must be >= 0");
    }
    long nowNanos = System.nanoTime();
    var result = new ArrayList<PinnedLeaseInfo>();
    for (TrackedLeaseEntry entry : activeLeases.values()) {
      long holdMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(nowNanos - entry.openedAtNanos()));
      if (holdMs >= maxHoldMs) {
        result.add(new PinnedLeaseInfo(
            entry.leaseId(), entry.callerTag(), entry.threadName(),
            holdMs, entry.openedAtEpochMs()));
      }
    }
    result.sort(Comparator.comparingLong(PinnedLeaseInfo::holdMs).reversed());
    return List.copyOf(result);
  }

  public CheckpointMetrics prepareForBackup(Database db) throws SQLException {
    Objects.requireNonNull(db, "db");
    long startNanos = System.nanoTime();
    if (db.isReadOnlySnapshot()) {
      return new CheckpointMetrics(CheckpointMode.SKIPPED, 0, 0, 0, 0L, 0L, 0L);
    }
    long walBytesBefore = readWalBytes(db.file());
    int timeoutMs = Math.max(MIN_BACKUP_BUSY_TIMEOUT_MS, config.backupBusyTimeoutMs());
    RawCheckpoint raw;
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA busy_timeout=" + timeoutMs);
      raw = readCheckpointResult(stmt, "PRAGMA wal_checkpoint(PASSIVE)");
    }
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    long walBytesAfter = readWalBytes(db.file());
    return new CheckpointMetrics(
        CheckpointMode.PASSIVE, raw.busy(), raw.logPages(), raw.checkpointedPages(),
        elapsedMs, walBytesBefore, walBytesAfter);
  }

  @Override
  public synchronized void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    ScheduledFuture<?> task = this.scheduledTask;
    this.scheduledTask = null;
    if (task != null) {
      task.cancel(false);
    }
    ScheduledExecutorService pool = this.scheduler;
    this.scheduler = null;
    if (pool == null) {
      return;
    }
    pool.shutdownNow();
    try {
      pool.awaitTermination(2L, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      log.warn("[L099] Interrupted while stopping WAL checkpoint watchdog scheduler");
    }
  }

  private CheckpointMetrics skippedMetrics(
      int estimatedPages, long startNanos, long walBytesBefore) {
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    return new CheckpointMetrics(
        CheckpointMode.SKIPPED, 0, estimatedPages, 0,
        elapsedMs, walBytesBefore, walBytesBefore);
  }

  private long readWalBytes(Path dbFile) {
    if (dbFile == null) {
      return 0L;
    }
    Path walPath = Path.of(dbFile.toString() + "-wal");
    try {
      return Files.isRegularFile(walPath) ? Files.size(walPath) : 0L;
    } catch (IOException failure) {
      log.debug("[L099] Failed to inspect WAL size for {}: {}", walPath, failure.getMessage());
      return 0L;
    }
  }

  private int estimateWalPages(long walBytes) {
    if (walBytes <= WAL_HEADER_BYTES) {
      return 0;
    }
    long frameBytes = (long) config.pageSizeBytes() + WAL_FRAME_HEADER_BYTES;
    return (int) Math.min(Integer.MAX_VALUE, (walBytes - WAL_HEADER_BYTES) / frameBytes);
  }

  private final class TrackedConnectionHandler implements InvocationHandler {
    private final Connection delegate;
    private final long leaseId;
    private final String callerTag;
    private final AtomicBoolean releaseDone = new AtomicBoolean(false);

    TrackedConnectionHandler(Connection delegate, long leaseId, String callerTag) {
      this.delegate = delegate;
      this.leaseId = leaseId;
      this.callerTag = callerTag;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      String name = method.getName();
      if (method.getDeclaringClass() == Object.class) {
        return handleObjectMethod(proxy, name, args);
      }
      if ("close".equals(name)) {
        if (releaseDone.compareAndSet(false, true)) {
          activeLeases.remove(leaseId);
        }
        return invokeDelegate(method, args);
      }
      return invokeDelegate(method, args);
    }

    private Object handleObjectMethod(Object proxy, String name, Object[] args) {
      return switch (name) {
        case "equals" -> proxy == args[0];
        case "hashCode" -> System.identityHashCode(proxy);
        default -> "TrackedReadLease[" + leaseId + ":" + callerTag + "]";
      };
    }

    private Object invokeDelegate(Method method, Object[] args) throws Throwable {
      try {
        return method.invoke(delegate, args);
      } catch (InvocationTargetException ex) {
        throw ex.getCause();
      }
    }
  }
}
