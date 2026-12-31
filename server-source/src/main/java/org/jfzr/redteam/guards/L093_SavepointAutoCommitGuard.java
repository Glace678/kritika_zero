/* 【模块职责】提供原生 SQL 保存点守卫与 WriteTxn 退出路径 autoCommit 漂移恢复，绕开 sqlite-jdbc setSavepoint 对连接状态的隐式篡改。
 * 【上游入口与下游输出】供 Phase9MarketActivities 发货保存点与 WriteTxn 事务边界调用；仅操作传入 Connection，不自行开启或提交外层事务。
 * 【线程模型与不变量】无共享状态；保存点名严格限定 [A-Za-z0-9_]+；清理或恢复失败时以 addSuppressed 挂入主异常，绝不覆盖主因。
 * 【修改后的验证入口】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 并运行 org.jfzr.loadlab.L093_MarketSavepointAutoCommitTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.sqlite.SQLiteConnection;

/**
 * Executes nested savepoints via raw SQL statements so {@code sqlite-jdbc} never silently flips
 * {@link Connection#getAutoCommit()}, and provides defensive autoCommit drift restoration for
 * {@code WriteTxn} exit paths.
 */
public final class L093_SavepointAutoCommitGuard {
  private static final Pattern SAFE_SAVEPOINT_NAME = Pattern.compile("^[A-Za-z0-9_]+$");

  @FunctionalInterface
  public interface SavepointAction {
    void run() throws Exception;
  }

  private L093_SavepointAutoCommitGuard() {}

  /** Matches {@code HomesteadInventoryBridge.grantItem} full-bag rejection exceptions. */
  public static boolean isInventoryFullBridgeException(Throwable ex) {
    if (!(ex instanceof IllegalArgumentException)) {
      return false;
    }
    String message = ex.getMessage();
    return message != null && message.startsWith("INVENTORY_FULL");
  }

  /**
   * Runs {@code action} inside a raw SQL {@code SAVEPOINT}, rolling back and releasing the
   * savepoint when an instance of {@code rollbackExceptionType} is thrown.
   *
   * @return {@code true} if {@code action} succeeded; {@code false} if {@code rollbackExceptionType}
   *     was caught and the savepoint was cleanly rolled back and released
   */
  public static boolean runInRawSavepoint(
      Connection connection,
      String savepointName,
      SavepointAction action,
      Class<? extends Throwable> rollbackExceptionType)
      throws Exception {
    Objects.requireNonNull(rollbackExceptionType, "rollbackExceptionType");
    return runInRawSavepoint(connection, savepointName, action, rollbackExceptionType::isInstance);
  }

  /**
   * Runs {@code action} inside a raw SQL {@code SAVEPOINT}.
   *
   * <p>If {@code action} throws an exception matched by {@code rollbackOnException}, the savepoint
   * is rolled back and released and {@code false} is returned. If savepoint cleanup itself fails
   * (for example due to {@code SQLITE_IOERR} or a closed connection), the cleanup failure is
   * attached via {@link Throwable#addSuppressed(Throwable)} and the primary exception is rethrown
   * so the outer {@code WriteTxn} rolls back the entire transaction.
   */
  public static boolean runInRawSavepoint(
      Connection connection,
      String savepointName,
      SavepointAction action,
      Predicate<Throwable> rollbackOnException)
      throws Exception {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(action, "action");
    Objects.requireNonNull(rollbackOnException, "rollbackOnException");
    String validName = requireSafeSavepointName(savepointName);

    executeRaw(connection, "SAVEPOINT " + validName);
    try {
      action.run();
    } catch (Exception primary) {
      boolean cleaned = rollbackAndRelease(connection, validName, primary);
      if (cleaned && rollbackOnException.test(primary)) {
        return false;
      }
      throw primary;
    }
    executeRaw(connection, "RELEASE SAVEPOINT " + validName);
    return true;
  }

  /**
   * Restores {@code connection}'s {@code autoCommit} flag to {@code expectedAutoCommit} if it
   * drifted during a raw SQL transaction. Preserves {@code false} if the caller originally entered
   * with {@code autoCommit=false}.
   */
  public static void restoreAutoCommitIfDrifted(
      Connection connection, boolean expectedAutoCommit) throws SQLException {
    if (connection == null || connection.isClosed()) {
      return;
    }
    if (connection.getAutoCommit() == expectedAutoCommit) {
      return;
    }
    try {
      connection.setAutoCommit(expectedAutoCommit);
    } catch (SQLException ex) {
      if (expectedAutoCommit && isNoActiveTxnCommitError(ex) && connection.getAutoCommit()) {
        clearSqliteTransactionMode(connection);
        return;
      }
      throw ex;
    }
  }

  /**
   * Defensive overload for exit paths that already have a {@code primaryFailure} in flight; any
   * failure while restoring {@code autoCommit} is attached via {@link
   * Throwable#addSuppressed(Throwable)} instead of masking {@code primaryFailure}.
   */
  public static void restoreAutoCommitIfDrifted(
      Connection connection, boolean expectedAutoCommit, Throwable primaryFailure)
      throws SQLException {
    try {
      restoreAutoCommitIfDrifted(connection, expectedAutoCommit);
    } catch (SQLException | RuntimeException restoreFailure) {
      if (primaryFailure == null) {
        throw restoreFailure;
      }
      attachSuppressed(primaryFailure, restoreFailure);
    }
  }

  static String requireSafeSavepointName(String savepointName) {
    if (savepointName == null || !SAFE_SAVEPOINT_NAME.matcher(savepointName).matches()) {
      throw new IllegalArgumentException(
          "Unsafe savepoint name (expected [A-Za-z0-9_]+): " + savepointName);
    }
    return savepointName;
  }

  private static boolean rollbackAndRelease(
      Connection connection, String savepointName, Throwable primary) {
    try {
      executeRaw(connection, "ROLLBACK TO SAVEPOINT " + savepointName);
      executeRaw(connection, "RELEASE SAVEPOINT " + savepointName);
      return true;
    } catch (Exception cleanupFailure) {
      attachSuppressed(primary, cleanupFailure);
      return false;
    }
  }

  private static void executeRaw(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static void attachSuppressed(Throwable primary, Throwable suppressed) {
    if (suppressed != null && suppressed != primary) {
      primary.addSuppressed(suppressed);
    }
  }

  private static boolean isNoActiveTxnCommitError(SQLException ex) {
    String message = ex.getMessage();
    return message != null && message.contains("cannot commit - no transaction is active");
  }

  private static void clearSqliteTransactionMode(Connection connection) {
    if (connection instanceof SQLiteConnection sqliteConn) {
      sqliteConn.setCurrentTransactionMode(null);
    }
  }
}
