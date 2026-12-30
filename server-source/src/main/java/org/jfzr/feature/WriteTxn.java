// 【模块职责】管理 SQLite 即时写事务的提交、回滚及关闭。
// 【上游入口与下游输出】DAO 与离线校验传入连接，事务启动后才能读取将修改的状态。
// 【线程模型与不变量】完成动作一次，未提交的提前退出回滚；此类不创建网络回复。
// 【安全修改指南（供人类与轻量 AI 阅读）】改异常处理需覆盖提交失败、显式回滚和关闭前未提交。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Acquires SQLite's writer reservation before reading mutable state; early exits roll back. */
public final class WriteTxn implements AutoCloseable {
  private final Connection connection;
  private boolean active;

  public WriteTxn(Connection connection) throws SQLException {
    this.connection = connection;
    execute("BEGIN IMMEDIATE");
    active = true;
  }

  /** Ordinary game writes wait up to five seconds for SQLite's writer before starting. */
  public static WriteTxn withFiveSecondWait(Connection connection) throws SQLException {
    try (var settings = connection.createStatement()) {
      settings.execute("PRAGMA busy_timeout=5000");
    }
    return new WriteTxn(connection);
  }

  private void execute(String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  public void commit() throws SQLException {
    if (!active) {
      throw new SQLException("Already finished");
    }

    execute("COMMIT");
    active = false;
  }

  public void rollback() throws SQLException {
    if (active) {
      try {
        execute("ROLLBACK");
      } finally {
        active = false;
      }
    }
  }

  @Override
  public void close() throws SQLException {
    rollback();
  }
}
