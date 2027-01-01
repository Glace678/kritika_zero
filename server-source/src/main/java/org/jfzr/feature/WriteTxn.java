// 【模块职责】管理 SQLite 即时写事务的提交、回滚及关闭。
// 【上游入口与下游输出】DAO 与离线校验传入连接，事务启动后才能读取将修改的状态。
// 【线程模型与不变量】完成动作一次，未提交的提前退出回滚；此类不创建网络回复。
// 【安全修改指南（供人类与轻量 AI 阅读）】改异常处理需覆盖提交失败、显式回滚和关闭前未提交。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.redteam.guards.L093_SavepointAutoCommitGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Acquires SQLite's writer reservation before reading mutable state; early exits roll back. */
public final class WriteTxn implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(WriteTxn.class);
  private static final ThreadLocal<WriteTxn> CURRENT = new ThreadLocal<>();

  /** Callback invoked on the open auto-commit connection immediately after ROLLBACK succeeds. */
  @FunctionalInterface
  public interface SqlConnectionConsumer {
    void accept(Connection connection) throws SQLException;
  }

  private final Connection connection;
  private final Boolean initialAutoCommit;
  private final WriteTxn previous;
  private boolean active;
  private List<SqlConnectionConsumer> rollbackCallbacks;

  public WriteTxn(Connection connection) throws SQLException {
    this.connection = connection;
    this.initialAutoCommit = captureAutoCommit(connection);
    try {
      execute("BEGIN IMMEDIATE");
    } catch (Throwable failure) {
      restoreAutoCommit(failure);
      throw failure;
    }
    this.active = true;
    this.previous = CURRENT.get();
    CURRENT.set(this);
  }

  /** Ordinary game writes wait up to five seconds for SQLite's writer before starting. */
  public static WriteTxn withFiveSecondWait(Connection connection) throws SQLException {
    try (var settings = connection.createStatement()) {
      settings.execute("PRAGMA busy_timeout=5000");
    }
    return new WriteTxn(connection);
  }

  /** Registers a post-rollback callback on the current thread's active WriteTxn. */
  public static boolean onRollback(SqlConnectionConsumer callback) {
    if (callback == null) {
      return false;
    }
    WriteTxn current = CURRENT.get();
    if (current == null || !current.active) {
      return false;
    }
    if (current.rollbackCallbacks == null) {
      current.rollbackCallbacks = new ArrayList<>(2);
    }
    current.rollbackCallbacks.add(callback);
    return true;
  }

  private void execute(String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private void restoreCurrent() {
    if (CURRENT.get() == this) {
      if (previous == null) {
        CURRENT.remove();
      } else {
        CURRENT.set(previous);
      }
    }
  }

  private List<SqlConnectionConsumer> detachCallbacks() {
    List<SqlConnectionConsumer> callbacks = rollbackCallbacks;
    rollbackCallbacks = null;
    return callbacks;
  }

  private void runRollbackCallbacks(List<SqlConnectionConsumer> callbacks) {
    for (SqlConnectionConsumer callback : callbacks) {
      try {
        callback.accept(connection);
      } catch (Throwable failure) {
        LOG.warn("WriteTxn post-rollback callback failed", failure);
      }
    }
  }

  private static Boolean captureAutoCommit(Connection connection) throws SQLException {
    if (connection == null) {
      return null;
    }
    try {
      return connection.getAutoCommit();
    } catch (UnsupportedOperationException ignored) {
      return null;
    }
  }

  private void restoreAutoCommit(Throwable primaryFailure) throws SQLException {
    if (initialAutoCommit == null) {
      return;
    }
    L093_SavepointAutoCommitGuard.restoreAutoCommitIfDrifted(
        connection, initialAutoCommit, primaryFailure);
  }

  public void commit() throws SQLException {
    if (!active) {
      throw new SQLException("Already finished");
    }

    execute("COMMIT");
    active = false;
    rollbackCallbacks = null;
    restoreCurrent();
    restoreAutoCommit(null);
  }

  public void rollback() throws SQLException {
    if (!active) {
      return;
    }
    List<SqlConnectionConsumer> callbacks = detachCallbacks();
    boolean rolledBack = false;
    Throwable primary = null;
    try {
      execute("ROLLBACK");
      rolledBack = true;
    } catch (Throwable failure) {
      primary = failure;
      throw failure;
    } finally {
      active = false;
      restoreCurrent();
      restoreAutoCommit(primary);
    }
    if (rolledBack && callbacks != null) {
      runRollbackCallbacks(callbacks);
    }
  }

  @Override
  public void close() throws SQLException {
    rollback();
  }
}
