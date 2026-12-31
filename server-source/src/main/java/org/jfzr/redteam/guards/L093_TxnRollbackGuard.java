// 【模块职责】提供零冲突 SQLite 事务回滚守卫、僵尸连接熔断关闭与安全写事务封装。
// 【上游入口与下游输出】供 DAO、迁移脚本及 WriteTxn/TransactionRollback 接线调用，输出回滚状态并保留主异常。
// 【线程模型与不变量】无共享可变静态状态；重试次数<=3、单次退避<=20ms；回滚失败必熔断关闭且绝不覆盖主异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 build.py 及 org.jfzr.loadlab.L093_ChaosMidTxCrashRecoveryTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/**
 * Guards SQLite rollback paths against zombie transactions left by SQLITE_BUSY / SQLITE_IOERR
 * failures and against JDBC autoCommit traps on raw BEGIN IMMEDIATE connections.
 */
public final class L093_TxnRollbackGuard {
  public static final int DEFAULT_MAX_RETRIES = 3;
  public static final int MAX_ALLOWED_RETRIES = 3;
  public static final long DEFAULT_RETRY_BACKOFF_MS = 5L;
  public static final long MAX_ALLOWED_BACKOFF_MS = 20L;

  private static final int SQLITE_BUSY_CODE = 5;

  private L093_TxnRollbackGuard() {}

  /** Convenience overload using bounded default retry policy (3 retries, 5ms backoff). */
  public static boolean rollbackOrPoisonClose(Connection conn, Throwable primaryFailure)
      throws SQLException {
    return rollbackOrPoisonClose(
        conn, primaryFailure, DEFAULT_MAX_RETRIES, DEFAULT_RETRY_BACKOFF_MS);
  }

  /**
   * Non-checked rollback entry for catch blocks that must preserve {@code primaryFailure}
   * (including {@link Error}) without declaring {@link SQLException}.
   */
  public static boolean rollbackQuietly(Connection conn, Throwable primaryFailure) {
    try {
      return rollbackOrPoisonClose(
          conn, primaryFailure, DEFAULT_MAX_RETRIES, DEFAULT_RETRY_BACKOFF_MS);
    } catch (SQLException ex) {
      if (primaryFailure != null) {
        attachSuppressed(primaryFailure, ex);
        return false;
      }
      throw new IllegalStateException("Rollback failed without primary failure", ex);
    }
  }

  /**
   * Rolls back an active transaction using native SQL {@code ROLLBACK} when {@code autoCommit} is
   * {@code true} or JDBC {@link Connection#rollback()} when {@code autoCommit} is {@code false}.
   *
   * <p>Retries {@code SQLITE_BUSY} up to {@code min(maxRetries, 3)} times with {@code
   * min(retryBackoffMs, 20)} ms backoff. If rollback still fails (e.g. persistent {@code
   * SQLITE_IOERR} or lock deadlock), force-closes {@code conn} to prevent zombie transaction reuse.
   *
   * @return {@code true} if rollback succeeded (or no transaction was active / connection already
   *     closed), {@code false} if rollback failed and the connection was poison-closed while
   *     preserving a non-null {@code primaryFailure}.
   * @throws SQLException when {@code primaryFailure == null} and rollback fails.
   */
  public static boolean rollbackOrPoisonClose(
      Connection conn, Throwable primaryFailure, int maxRetries, long retryBackoffMs)
      throws SQLException {
    if (conn == null || isClosedQuietly(conn)) {
      return true;
    }

    int retries = clampRetries(maxRetries);
    long backoffMs = clampBackoffMs(retryBackoffMs);
    Throwable lastFailure = null;

    for (int attempt = 0; attempt <= retries; attempt++) {
      try {
        executeRollbackOnce(conn);
        return true;
      } catch (Throwable rollbackErr) {
        lastFailure = rollbackErr;
        if (isNoActiveTransaction(rollbackErr)) {
          return handleNoActiveTransaction(primaryFailure, rollbackErr);
        }
        if (attempt < retries && isSqliteBusy(rollbackErr)) {
          if (!sleepBackoff(backoffMs)) {
            break;
          }
          continue;
        }
        break;
      }
    }

    poisonClose(conn, primaryFailure, lastFailure);
    if (primaryFailure == null) {
      rethrowFailure(lastFailure);
    }
    return false;
  }

  /**
   * Safely probes whether {@code conn} currently holds an open SQLite transaction (including a raw
   * {@code BEGIN IMMEDIATE} transaction on an {@code autoCommit=true} connection).
   */
  public static boolean isTransactionActive(Connection conn) {
    if (conn == null || isClosedQuietly(conn)) {
      return false;
    }
    try (Statement st = conn.createStatement()) {
      st.execute("BEGIN DEFERRED");
      st.execute("ROLLBACK");
      return false;
    } catch (SQLException ex) {
      return isNestedTransactionError(ex);
    }
  }

  private static void executeRollbackOnce(Connection conn) throws SQLException {
    if (conn.getAutoCommit()) {
      try (Statement st = conn.createStatement()) {
        st.execute("ROLLBACK");
      }
      return;
    }
    conn.rollback();
  }

  private static boolean handleNoActiveTransaction(
      Throwable primaryFailure, Throwable rollbackErr) throws SQLException {
    if (primaryFailure != null) {
      attachSuppressed(primaryFailure, rollbackErr);
      return true;
    }
    rethrowFailure(rollbackErr);
    return true;
  }

  private static void poisonClose(
      Connection conn, Throwable primaryFailure, Throwable rollbackFailure) {
    Throwable sink = primaryFailure != null ? primaryFailure : rollbackFailure;
    if (primaryFailure != null && rollbackFailure != null) {
      attachSuppressed(primaryFailure, rollbackFailure);
    }
    try {
      conn.close();
    } catch (Throwable closeErr) {
      if (sink != null) {
        attachSuppressed(sink, closeErr);
      }
    }
  }

  private static void rethrowFailure(Throwable failure) throws SQLException {
    if (failure instanceof SQLException sqlEx) {
      throw sqlEx;
    }
    if (failure instanceof RuntimeException runtimeEx) {
      throw runtimeEx;
    }
    if (failure instanceof Error error) {
      throw error;
    }
    throw new SQLException("Rollback failed; connection poison-closed", failure);
  }

  private static void attachSuppressed(Throwable target, Throwable suppressed) {
    if (target != null && suppressed != null && target != suppressed) {
      target.addSuppressed(suppressed);
    }
  }

  private static boolean isClosedQuietly(Connection conn) {
    try {
      return conn.isClosed();
    } catch (Throwable ex) {
      return false;
    }
  }

  private static int clampRetries(int maxRetries) {
    if (maxRetries <= 0) {
      return 0;
    }
    return Math.min(maxRetries, MAX_ALLOWED_RETRIES);
  }

  private static long clampBackoffMs(long retryBackoffMs) {
    if (retryBackoffMs <= 0L) {
      return 0L;
    }
    return Math.min(retryBackoffMs, MAX_ALLOWED_BACKOFF_MS);
  }

  private static boolean sleepBackoff(long backoffMs) {
    if (backoffMs <= 0L) {
      return true;
    }
    try {
      Thread.sleep(backoffMs);
      return true;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  static boolean isSqliteBusy(Throwable failure) {
    for (Throwable cur = failure; cur != null; cur = cur.getCause()) {
      if (cur instanceof SQLException sqlEx) {
        int code = sqlEx.getErrorCode();
        if (code == SQLITE_BUSY_CODE || (code & 0xFF) == SQLITE_BUSY_CODE) {
          return true;
        }
      }
      String msg = lowerMessage(cur);
      if (msg.contains("sqlite_busy")
          || msg.contains("database is locked")
          || msg.contains("database table is locked")) {
        return true;
      }
    }
    return false;
  }

  static boolean isNoActiveTransaction(Throwable failure) {
    for (Throwable cur = failure; cur != null; cur = cur.getCause()) {
      String msg = lowerMessage(cur);
      if (msg.contains("no transaction is active")) {
        return true;
      }
    }
    return false;
  }

  private static boolean isNestedTransactionError(SQLException ex) {
    return lowerMessage(ex).contains("cannot start a transaction within a transaction");
  }

  private static String lowerMessage(Throwable failure) {
    String msg = failure.getMessage();
    return msg == null ? "" : msg.toLowerCase(Locale.ROOT);
  }

  /**
   * Zero-conflict replacement wrapper for {@code WriteTxn}: clears {@code active} only after
   * {@code COMMIT} or {@code ROLLBACK} actually succeeds, and poison-closes on rollback failure.
   */
  public static final class SafeWriteTxn implements AutoCloseable {
    private final Connection connection;
    private final int maxRetries;
    private final long retryBackoffMs;
    private boolean active;
    private boolean poisoned;

    public SafeWriteTxn(Connection connection) throws SQLException {
      this(connection, DEFAULT_MAX_RETRIES, DEFAULT_RETRY_BACKOFF_MS);
    }

    public SafeWriteTxn(Connection connection, int maxRetries, long retryBackoffMs)
        throws SQLException {
      this.connection = connection;
      this.maxRetries = clampRetries(maxRetries);
      this.retryBackoffMs = clampBackoffMs(retryBackoffMs);
      executeSql("BEGIN IMMEDIATE");
      this.active = true;
    }

    public static SafeWriteTxn withFiveSecondWait(Connection connection) throws SQLException {
      try (Statement settings = connection.createStatement()) {
        settings.execute("PRAGMA busy_timeout=5000");
      }
      return new SafeWriteTxn(connection);
    }

    public boolean isActive() {
      return active;
    }

    public boolean isPoisoned() {
      return poisoned;
    }

    public void commit() throws SQLException {
      if (!active) {
        throw new SQLException("Already finished");
      }
      executeSql("COMMIT");
      active = false;
    }

    public void rollback() throws SQLException {
      rollback(null);
    }

    public void rollback(Throwable primaryFailure) throws SQLException {
      if (!active || poisoned) {
        return;
      }
      try {
        boolean rolledBack =
            rollbackOrPoisonClose(connection, primaryFailure, maxRetries, retryBackoffMs);
        if (rolledBack) {
          active = false;
        } else {
          poisoned = true;
        }
      } catch (Throwable failure) {
        if (isNoActiveTransaction(failure)) {
          active = false;
        } else {
          poisoned = true;
        }
        throw failure;
      }
    }

    @Override
    public void close() throws SQLException {
      if (active && !poisoned) {
        rollback();
      }
    }

    private void executeSql(String sql) throws SQLException {
      try (Statement statement = connection.createStatement()) {
        statement.execute(sql);
      }
    }
  }
}
