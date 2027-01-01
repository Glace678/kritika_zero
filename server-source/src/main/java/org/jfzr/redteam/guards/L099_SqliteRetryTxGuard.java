/* 【模块职责】提供 SQLite 即时写事务有界 Full-Jitter 退避重试、账本 Schema 一次性缓存闸门与单语句幂等流水插入。
 * 【上游入口与下游输出】经济账本与写事务调用方传入 Database/Connection；输出已提交业务结果、幂等 tx_id 或规范异常。
 * 【线程模型与不变量】仅允许重试幂等或回滚后可安全重放的回调，禁止在提交前产生不可回滚外部副作用；按规范路径缓存 Schema。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 org.jfzr.loadlab.L099_SqliteRetryTxGuardTest 校验锁重试、快失败与账本耗时。
 */

package org.jfzr.redteam.guards;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.WriteTxn;

/**
 * 独立有界退避 SQLite 写事务防线胶囊与账本一次性 Schema 缓存闸门。
 *
 * <p><strong>回调安全契约</strong>：传入 {@link #runWriteWithRetry} 的 {@link SqlCallable}
 * 必须是幂等的，或在 SQLite 事务回滚后可安全重放。回调在事务正式 {@code COMMIT} 成功前，
 * <strong>不得</strong>产生不可回滚的外部副作用（例如发送网络回包、扣减外部服务额度或写外部文件）。
 */
public final class L099_SqliteRetryTxGuard {
  private static final int SQLITE_BUSY = 5;
  private static final int SQLITE_LOCKED = 6;
  private static final int SQLITE_CONSTRAINT = 19;
  private static final long NANOS_PER_MILLI = 1_000_000L;

  private static final String INSERT_LEDGER_TX_SQL =
      "INSERT INTO economy_ledger_tx(timestamp_ms,reason_opcode,request_key) "
          + "VALUES(?,?,?) ON CONFLICT(request_key) DO NOTHING RETURNING tx_id";
  private static final String EXISTS_REQUEST_KEY_SQL =
      "SELECT 1 FROM economy_ledger_tx WHERE request_key=? LIMIT 1";

  private static final Set<Path> INSTALLED_LEDGER_DBS = ConcurrentHashMap.newKeySet();
  private static final ConcurrentHashMap<Path, Object> SCHEMA_LOCKS = new ConcurrentHashMap<>();
  private static final ThreadLocal<List<Path>> TENTATIVE_SCHEMA_KEYS = new ThreadLocal<>();
  private static final Method LEDGER_SCHEMA_INSTALL = resolveLedgerSchemaInstall();

  private L099_SqliteRetryTxGuard() {}

  /**
   * 在 {@code BEGIN IMMEDIATE} 写事务内执行的业务回调。
   * 回调必须可安全回滚重放，不得在提交前产生不可回滚的外部副作用。
   */
  @FunctionalInterface
  public interface SqlCallable<T> {
    T call(Connection connection) throws SQLException;
  }

  /**
   * 有界 Full-Jitter 退避策略。
   *
   * @param maxAttempts 最大尝试次数（含首次执行，必须 >= 1）
   * @param initialDelayMs 初始退避基准毫秒（必须 >= 1）
   * @param maxDelayMs 单次退避上限毫秒（必须 >= initialDelayMs）
   * @param maxTotalBudgetMs 总重试时间预算毫秒（默认 10000ms，满足 >= 8s 上界）
   * @param perAttemptBusyTimeoutMs 可选单次尝试 PRAGMA busy_timeout 毫秒；0 表示复用连接默认配置不重复下发 PRAGMA
   */
  public record RetryPolicy(
      int maxAttempts,
      long initialDelayMs,
      long maxDelayMs,
      long maxTotalBudgetMs,
      int perAttemptBusyTimeoutMs) {

    public static final RetryPolicy DEFAULT = new RetryPolicy(12, 25L, 1_000L, 10_000L, 0);

    public RetryPolicy {
      if (maxAttempts < 1) {
        throw new IllegalArgumentException("maxAttempts must be >= 1");
      }
      if (initialDelayMs < 1L || maxDelayMs < initialDelayMs) {
        throw new IllegalArgumentException("Invalid backoff delay bounds");
      }
      if (maxTotalBudgetMs < 0L) {
        throw new IllegalArgumentException("maxTotalBudgetMs must be >= 0");
      }
      if (perAttemptBusyTimeoutMs < 0) {
        throw new IllegalArgumentException("perAttemptBusyTimeoutMs must be >= 0");
      }
    }

    public static RetryPolicy bounded(
        int maxAttempts, long initialDelayMs, long maxDelayMs, long maxTotalBudgetMs) {
      return new RetryPolicy(maxAttempts, initialDelayMs, maxDelayMs, maxTotalBudgetMs, 0);
    }

    public RetryPolicy withPerAttemptBusyTimeoutMs(int busyTimeoutMs) {
      return new RetryPolicy(
          maxAttempts, initialDelayMs, maxDelayMs, maxTotalBudgetMs, busyTimeoutMs);
    }
  }

  /** 使用默认有界退避策略（预算 10s）在 {@code BEGIN IMMEDIATE} 事务中执行可重放写入。 */
  public static <T> T runWriteWithRetry(Database db, SqlCallable<T> body) throws SQLException {
    return runWriteWithRetry(db, body, RetryPolicy.DEFAULT);
  }

  /**
   * 封装 {@code BEGIN IMMEDIATE -> body -> COMMIT}，仅在捕获 {@code SQLITE_BUSY/SQLITE_LOCKED} 时
   * 安全回滚并按 Full-Jitter 指数退避重试；业务拒单与约束冲突立即透传不重试。
   */
  public static <T> T runWriteWithRetry(Database db, SqlCallable<T> body, RetryPolicy policy)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(body, "body");
    RetryPolicy effective = policy == null ? RetryPolicy.DEFAULT : policy;
    return executeWithRetry(() -> executeSingleAttempt(db, body, effective), effective);
  }

  /**
   * 复用调用方已打开连接执行 {@code BEGIN IMMEDIATE -> body -> COMMIT} 有界退避重试（用于兼容 SqliteTx 接线）。
   */
  public static <T> T runWriteWithRetry(
      Connection connection, SqlCallable<T> body, RetryPolicy policy) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(body, "body");
    RetryPolicy effective = policy == null ? RetryPolicy.DEFAULT : policy;
    return executeWithRetry(() -> executeOnConnection(connection, body, effective), effective);
  }

  /**
   * 按 {@code Database.file().toAbsolutePath().normalize()} 缓存账本 Schema 安装状态，
   * 同一数据库文件生命周期仅执行一次 {@code LedgerSchema.install(conn)}。
   */
  public static void ensureLedgerSchemaOnce(Database db, Connection conn) throws SQLException {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(conn, "conn");
    ensureLedgerSchemaByKey(normalizeKey(db), conn);
  }

  /**
   * 仅凭已打开的 SQLite 连接解析规范化路径并缓存账本 Schema 安装状态（供 UnifiedGameLedgerRepository 直接接入）。
   * 若首次安装发生在 WriteTxn 内，回滚时会自动失效缓存；若处于无 WriteTxn 托管的手动事务则不写入全局缓存。
   */
  public static void ensureLedgerSchemaOnce(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    Path key = resolveConnectionKey(conn);
    if (key == null) {
      invokeLedgerSchemaInstall(conn);
      return;
    }
    ensureLedgerSchemaByKey(key, conn);
  }

  private static void ensureLedgerSchemaByKey(Path key, Connection conn) throws SQLException {
    if (INSTALLED_LEDGER_DBS.contains(key)) {
      return;
    }
    Object lock = SCHEMA_LOCKS.computeIfAbsent(key, unused -> new Object());
    synchronized (lock) {
      if (INSTALLED_LEDGER_DBS.contains(key)) {
        return;
      }
      invokeLedgerSchemaInstall(conn);
      boolean rollbackTracked = registerSchemaRollbackGuard(key);
      if (rollbackTracked || conn.getAutoCommit()) {
        INSTALLED_LEDGER_DBS.add(key);
      }
    }
  }

  private static boolean registerSchemaRollbackGuard(Path key) {
    boolean tracked = false;
    List<Path> current = TENTATIVE_SCHEMA_KEYS.get();
    if (current != null) {
      current.add(key);
      tracked = true;
    }
    if (WriteTxn.onRollback(ignored -> INSTALLED_LEDGER_DBS.remove(key))) {
      tracked = true;
    }
    return tracked;
  }

  private static Path resolveConnectionKey(Connection conn) {
    try {
      String url = conn.getMetaData().getURL();
      if (url == null || !url.startsWith("jdbc:sqlite:")) {
        return null;
      }
      String raw = url.substring("jdbc:sqlite:".length());
      if (raw.isEmpty() || raw.startsWith(":") || raw.startsWith("file:")) {
        return null;
      }
      return Path.of(raw).toAbsolutePath().normalize();
    } catch (Exception ignored) {
      return null;
    }
  }

  /** 检查指定数据库路径是否已命中一次性账本 Schema 缓存。 */
  public static boolean isLedgerSchemaCached(Database db) {
    Objects.requireNonNull(db, "db");
    return INSTALLED_LEDGER_DBS.contains(normalizeKey(db));
  }

  /** 在数据库重建或调用方显式回滚首次 DDL 事务后，清除对应路径的 Schema 缓存。 */
  public static void invalidateLedgerSchemaCache(Database db) {
    Objects.requireNonNull(db, "db");
    INSTALLED_LEDGER_DBS.remove(normalizeKey(db));
  }

  /**
   * 面向热路径的单语句幂等账本流水插入：
   * 直接执行 {@code INSERT ... ON CONFLICT(request_key) DO NOTHING RETURNING tx_id}，
   * 省去冗余 {@code SELECT COUNT(*)}；无行返回或触发重复键拦截时统一抛出
   * {@code BusinessRejectionException("Duplicate settlement")}。
   */
  public static long insertLedgerTxIdempotent(
      Connection conn, long timestampMs, int reasonOpcode, String requestKey) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    try (PreparedStatement statement = conn.prepareStatement(INSERT_LEDGER_TX_SQL)) {
      statement.setLong(1, timestampMs);
      statement.setInt(2, reasonOpcode);
      bindNullableString(statement, 3, requestKey);
      return readReturnedTxId(statement);
    } catch (SQLException failure) {
      if (isDuplicateLedgerTrigger(conn, requestKey, failure)) {
        throw new BusinessRejectionException("Duplicate settlement");
      }
      throw failure;
    }
  }

  /** 公共分类器：判定异常链是否属于可重试的 SQLite 锁争用（错误码 5/6 或 BUSY/LOCKED 消息）。 */
  public static boolean isBusyOrLocked(Throwable throwable) {
    if (throwable == null || throwable instanceof BusinessRejectionException) {
      return false;
    }
    var visited = new IdentityHashMap<Throwable, Boolean>();
    for (Throwable current = throwable; current != null; current = current.getCause()) {
      if (visited.put(current, Boolean.TRUE) != null) {
        return false;
      }
      if (current instanceof BusinessRejectionException) {
        return false;
      }
      if (matchesBusyOrLocked(current)) {
        return true;
      }
    }
    return false;
  }

  /** 公共分类器：判定异常链是否属于 SQLite 约束冲突（错误码 19 或 SQLITE_CONSTRAINT 消息）。 */
  public static boolean isConstraintViolation(Throwable throwable) {
    if (throwable == null) {
      return false;
    }
    var visited = new IdentityHashMap<Throwable, Boolean>();
    for (Throwable current = throwable; current != null; current = current.getCause()) {
      if (visited.put(current, Boolean.TRUE) != null) {
        return false;
      }
      if (matchesConstraint(current)) {
        return true;
      }
    }
    return false;
  }

  @FunctionalInterface
  private interface AttemptSupplier<T> {
    T run() throws SQLException;
  }

  private static <T> T executeWithRetry(AttemptSupplier<T> attemptSupplier, RetryPolicy policy)
      throws SQLException {
    long deadlineNanos = System.nanoTime() + policy.maxTotalBudgetMs() * NANOS_PER_MILLI;
    for (int attempt = 0; attempt < policy.maxAttempts(); attempt++) {
      try {
        return attemptSupplier.run();
      } catch (SQLException failure) {
        if (!shouldRetry(failure, attempt, policy, deadlineNanos)) {
          throw failure;
        }
        sleepFullJitter(policy, attempt, deadlineNanos);
      } catch (RuntimeException failure) {
        if (!shouldRetry(failure, attempt, policy, deadlineNanos)) {
          throw failure;
        }
        sleepFullJitter(policy, attempt, deadlineNanos);
      }
    }
    throw new SQLException("SQLite write transaction exhausted retry budget");
  }

  private static <T> T executeSingleAttempt(
      Database db, SqlCallable<T> body, RetryPolicy policy) throws SQLException {
    try (Connection conn = db.open()) {
      return executeOnConnection(conn, body, policy);
    }
  }

  private static <T> T executeOnConnection(
      Connection conn, SqlCallable<T> body, RetryPolicy policy) throws SQLException {
    applyBusyTimeoutIfConfigured(conn, policy.perAttemptBusyTimeoutMs());
    List<Path> priorTentative = TENTATIVE_SCHEMA_KEYS.get();
    List<Path> currentTentative = new ArrayList<>(1);
    TENTATIVE_SCHEMA_KEYS.set(currentTentative);
    boolean committed = false;
    try (WriteTxn tx = new WriteTxn(conn)) {
      T result = body.call(conn);
      tx.commit();
      committed = true;
      return result;
    } finally {
      restoreTentativeKeys(priorTentative, currentTentative, committed);
    }
  }

  private static void applyBusyTimeoutIfConfigured(Connection conn, int busyTimeoutMs)
      throws SQLException {
    if (busyTimeoutMs <= 0) {
      return;
    }
    try (Statement statement = conn.createStatement()) {
      statement.execute("PRAGMA busy_timeout=" + busyTimeoutMs);
    }
  }

  private static void restoreTentativeKeys(
      List<Path> priorTentative, List<Path> currentTentative, boolean committed) {
    if (priorTentative == null) {
      TENTATIVE_SCHEMA_KEYS.remove();
    } else {
      TENTATIVE_SCHEMA_KEYS.set(priorTentative);
    }
    if (!committed && !currentTentative.isEmpty()) {
      INSTALLED_LEDGER_DBS.removeAll(currentTentative);
    }
  }

  private static void recordTentativeInstall(Path key) {
    List<Path> current = TENTATIVE_SCHEMA_KEYS.get();
    if (current != null) {
      current.add(key);
    }
  }

  private static boolean shouldRetry(
      Throwable failure, int attempt, RetryPolicy policy, long deadlineNanos) {
    if (!isBusyOrLocked(failure)) {
      return false;
    }
    if (attempt + 1 >= policy.maxAttempts()) {
      return false;
    }
    return remainingBudgetMs(deadlineNanos) > 0L;
  }

  private static void sleepFullJitter(RetryPolicy policy, int attempt, long deadlineNanos)
      throws SQLException {
    long remainingMs = remainingBudgetMs(deadlineNanos);
    if (remainingMs <= 0L) {
      return;
    }
    long capMs = computeBackoffCap(policy, attempt);
    long jitterMs = ThreadLocalRandom.current().nextLong(capMs + 1L);
    long sleepMs = Math.min(jitterMs, remainingMs);
    if (sleepMs <= 0L) {
      Thread.yield();
      return;
    }
    try {
      Thread.sleep(sleepMs);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new SQLException("Interrupted while waiting for SQLite retry backoff", interrupted);
    }
  }

  private static long computeBackoffCap(RetryPolicy policy, int attempt) {
    long delay = policy.initialDelayMs();
    int shift = Math.min(attempt, 30);
    for (int i = 0; i < shift; i++) {
      if (delay >= policy.maxDelayMs() / 2L) {
        return policy.maxDelayMs();
      }
      delay *= 2L;
    }
    return Math.min(delay, policy.maxDelayMs());
  }

  private static long remainingBudgetMs(long deadlineNanos) {
    long remainingNanos = deadlineNanos - System.nanoTime();
    return remainingNanos <= 0L ? 0L : (remainingNanos + NANOS_PER_MILLI - 1L) / NANOS_PER_MILLI;
  }

  private static long readReturnedTxId(PreparedStatement statement) throws SQLException {
    try (ResultSet rows = statement.executeQuery()) {
      if (!rows.next()) {
        throw new BusinessRejectionException("Duplicate settlement");
      }
      long txId = rows.getLong(1);
      if (rows.wasNull() || rows.next()) {
        throw new BusinessRejectionException("Missing or ambiguous ledger tx_id");
      }
      return txId;
    }
  }

  private static boolean isDuplicateLedgerTrigger(
      Connection conn, String requestKey, SQLException failure) throws SQLException {
    if (requestKey == null || !isConstraintViolation(failure)) {
      return false;
    }
    String message = failure.getMessage();
    if (message == null || !message.contains("Immutable economy record")) {
      return false;
    }
    try (PreparedStatement check = conn.prepareStatement(EXISTS_REQUEST_KEY_SQL)) {
      check.setString(1, requestKey);
      try (ResultSet rows = check.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void bindNullableString(PreparedStatement statement, int index, String value)
      throws SQLException {
    if (value == null) {
      statement.setNull(index, Types.VARCHAR);
    } else {
      statement.setString(index, value);
    }
  }

  private static boolean matchesBusyOrLocked(Throwable throwable) {
    if (throwable instanceof SQLException sqlEx) {
      int primaryCode = sqlEx.getErrorCode() & 0xFF;
      if (primaryCode == SQLITE_BUSY || primaryCode == SQLITE_LOCKED) {
        return true;
      }
    }
    String message = throwable.getMessage();
    if (message == null || message.isEmpty()) {
      return false;
    }
    String upper = message.toUpperCase(Locale.ROOT);
    return upper.contains("SQLITE_BUSY")
        || upper.contains("SQLITE_LOCKED")
        || upper.contains("DATABASE IS LOCKED")
        || upper.contains("DATABASE TABLE IS LOCKED");
  }

  private static boolean matchesConstraint(Throwable throwable) {
    if (throwable instanceof SQLException sqlEx) {
      int primaryCode = sqlEx.getErrorCode() & 0xFF;
      if (primaryCode == SQLITE_CONSTRAINT) {
        return true;
      }
    }
    String message = throwable.getMessage();
    if (message == null || message.isEmpty()) {
      return false;
    }
    return message.toUpperCase(Locale.ROOT).contains("SQLITE_CONSTRAINT");
  }

  private static Path normalizeKey(Database db) {
    return db.file().toAbsolutePath().normalize();
  }

  private static Method resolveLedgerSchemaInstall() {
    try {
      Class<?> schemaClass = Class.forName("org.jfzr.economy.zenith.LedgerSchema");
      Method method = schemaClass.getDeclaredMethod("install", Connection.class);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  private static void invokeLedgerSchemaInstall(Connection conn) throws SQLException {
    try {
      LEDGER_SCHEMA_INSTALL.invoke(null, conn);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (cause instanceof SQLException sqlEx) {
        throw sqlEx;
      }
      if (cause instanceof RuntimeException runtimeEx) {
        throw runtimeEx;
      }
      throw new SQLException("LedgerSchema.install failed", cause);
    } catch (IllegalAccessException failure) {
      throw new SQLException("Cannot access LedgerSchema.install", failure);
    }
  }
}
