// 【模块职责】提供 SQLite 一次性 Schema 幂等闸门与全扩展码抖动 Busy/Locked 重试防御胶囊。
// 【上游入口与下游输出】供 TradeTransactionService、TradeModels、BankService、InventoryActionDao 接线复用，不修改 Database 底层。
// 【线程模型与不变量】基于 WeakHashMap 按 Database 实例维度同步去重；初始化异常不落位，重试遇中断立即恢复标志并中止。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整重试退避或错误码识别后运行 TradeDoubleSpendRaceTest 验证 32 线程争用与扩展码覆盖。

package org.jfzr.redteam.guards;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;

public final class L076SqliteContentionGuard {
  public static final int SQLITE_BUSY_CODE = 5;
  public static final int SQLITE_LOCKED_CODE = 6;
  public static final int DEFAULT_MAX_ATTEMPTS = 8;
  public static final long DEFAULT_BASE_BACKOFF_MS = 10L;
  public static final long DEFAULT_MAX_BACKOFF_MS = 250L;

  private static final int PRIMARY_CODE_MASK = 0xFF;
  private static final Object SCHEMA_LOCK = new Object();
  private static final Set<Database> INITIALIZED_DATABASES =
      Collections.newSetFromMap(new WeakHashMap<>());

  private L076SqliteContentionGuard() {}

  @FunctionalInterface
  public interface SqlConsumer {
    void accept(Database db) throws Exception;
  }

  @FunctionalInterface
  public interface SqlSupplier<T> {
    T get() throws Exception;
  }

  /**
   * 按 Database 实例维度确保 Schema 初始化最多成功执行一次。
   * 若 initializer 抛出异常，不会将 db 标记为已初始化，后续调用仍可重试。
   */
  public static void ensureSchemaOnce(Database db, SqlConsumer initializer) throws Exception {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(initializer, "initializer");
    synchronized (SCHEMA_LOCK) {
      if (INITIALIZED_DATABASES.contains(db)) {
        return;
      }
      initializer.accept(db);
      INITIALIZED_DATABASES.add(db);
    }
  }

  public static boolean isSchemaInitialized(Database db) {
    if (db == null) {
      return false;
    }
    synchronized (SCHEMA_LOCK) {
      return INITIALIZED_DATABASES.contains(db);
    }
  }

  /**
   * 遍历完整 cause 链与 SQLException.nextException 链，识别 SQLite BUSY/LOCKED 及其全部扩展错误码。
   */
  public static boolean isSqliteBusyOrLocked(Throwable throwable) {
    if (throwable == null) {
      return false;
    }
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    Deque<Throwable> queue = new ArrayDeque<>();
    queue.add(throwable);
    while (!queue.isEmpty()) {
      Throwable current = queue.poll();
      if (current == null || !visited.add(current)) {
        continue;
      }
      if (matchesBusyOrLockedNode(current)) {
        return true;
      }
      enqueueLinkedThrowables(current, queue);
    }
    return false;
  }

  public static <T> T runWithBusyRetry(SqlSupplier<T> action) throws Exception {
    return runWithBusyRetry(
        DEFAULT_MAX_ATTEMPTS, DEFAULT_BASE_BACKOFF_MS, DEFAULT_MAX_BACKOFF_MS, action);
  }

  /**
   * 使用 Full Jitter（全抖动）指数退避执行可重试 SQLite 操作。
   * 非 Busy/Locked 异常立即抛出；重试休眠时若线程被中断，立即恢复中断标志并抛出 IllegalStateException。
   */
  public static <T> T runWithBusyRetry(
      int maxAttempts, long baseBackoffMs, long maxBackoffMs, SqlSupplier<T> action)
      throws Exception {
    validateRetryArguments(maxAttempts, baseBackoffMs, maxBackoffMs, action);
    for (int attempt = 1; ; attempt++) {
      try {
        return action.get();
      } catch (Exception failure) {
        if (!isSqliteBusyOrLocked(failure) || attempt >= maxAttempts) {
          throw failure;
        }
        sleepWithFullJitter(attempt, baseBackoffMs, maxBackoffMs);
      }
    }
  }

  public static long computeFullJitterDelayMs(
      int attempt, long baseBackoffMs, long maxBackoffMs) {
    if (baseBackoffMs <= 0L || maxBackoffMs <= 0L) {
      return 0L;
    }
    long cap = baseBackoffMs;
    int steps = Math.max(0, attempt - 1);
    for (int i = 0; i < steps && cap < maxBackoffMs; i++) {
      cap = cap > maxBackoffMs / 2L ? maxBackoffMs : cap * 2L;
    }
    long upperBound = cap == Long.MAX_VALUE ? Long.MAX_VALUE : cap + 1L;
    return ThreadLocalRandom.current().nextLong(0L, upperBound);
  }

  private static void validateRetryArguments(
      int maxAttempts, long baseBackoffMs, long maxBackoffMs, SqlSupplier<?> action) {
    Objects.requireNonNull(action, "action");
    if (maxAttempts < 1) {
      throw new IllegalArgumentException("maxAttempts must be >= 1: " + maxAttempts);
    }
    if (baseBackoffMs < 0L) {
      throw new IllegalArgumentException("baseBackoffMs must be >= 0: " + baseBackoffMs);
    }
    if (maxBackoffMs < baseBackoffMs) {
      throw new IllegalArgumentException(
          "maxBackoffMs must be >= baseBackoffMs: " + maxBackoffMs + " < " + baseBackoffMs);
    }
  }

  private static boolean matchesBusyOrLockedNode(Throwable current) {
    if (current instanceof SQLException sqlEx) {
      int primaryCode = sqlEx.getErrorCode() & PRIMARY_CODE_MASK;
      if (primaryCode == SQLITE_BUSY_CODE || primaryCode == SQLITE_LOCKED_CODE) {
        return true;
      }
    }
    String message = current.getMessage();
    if (message == null || message.isEmpty()) {
      return false;
    }
    String lower = message.toLowerCase(Locale.ROOT);
    return lower.contains("sqlite_busy")
        || lower.contains("sqlite_locked")
        || lower.contains("database is locked")
        || lower.contains("database table is locked");
  }

  private static void enqueueLinkedThrowables(Throwable current, Deque<Throwable> queue) {
    Throwable cause = current.getCause();
    if (cause != null) {
      queue.add(cause);
    }
    if (current instanceof SQLException sqlEx && sqlEx.getNextException() != null) {
      queue.add(sqlEx.getNextException());
    }
  }

  private static void sleepWithFullJitter(int attempt, long baseBackoffMs, long maxBackoffMs) {
    if (Thread.currentThread().isInterrupted()) {
      throw new IllegalStateException("Interrupted while waiting for SQLite lock retry");
    }
    long delayMs = computeFullJitterDelayMs(attempt, baseBackoffMs, maxBackoffMs);
    if (delayMs <= 0L) {
      return;
    }
    try {
      Thread.sleep(delayMs);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "Interrupted while waiting for SQLite lock retry", interrupted);
    }
  }
}
