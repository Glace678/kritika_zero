// 【模块职责】L110 P3 安全对照负样本：finally rollbackReadOnly、WriteTxn、SqliteTx 与字符串 BEGIN。
// 【上游入口与下游输出】供 test_l110_tx_atomicity_audit.py 断言零误报。
// 【线程模型与不变量】覆盖 AutoCloseable 自动回滚、TransactionRollback 与非事务 BEGIN 字面量。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增负样本须确保审计器输出 0 告警。
package fixtures.l110;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

public final class P3SafeControlsFixture {
  interface Db {
    Connection open() throws SQLException;
  }

  public static final class FakeWriteTxn implements AutoCloseable {
    private final Connection connection;
    private boolean active;

    public FakeWriteTxn(Connection connection) throws SQLException {
      this.connection = connection;
      try (Statement st = connection.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
      }
      this.active = true;
    }

    public void commit() throws SQLException {
      try (Statement st = connection.createStatement()) {
        st.execute("COMMIT");
      }
      this.active = false;
    }

    public void rollback() throws SQLException {
      if (active) {
        try (Statement st = connection.createStatement()) {
          st.execute("ROLLBACK");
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

  public String appearanceSnapshotWithFinallyRollback(Db db) {
    try (Connection connection = db.open()) {
      connection.setAutoCommit(false);
      Throwable primary = null;
      try {
        return "APPEARANCE_OK";
      } catch (Throwable failure) {
        primary = failure;
        throw failure;
      } finally {
        rollbackReadOnly(connection, primary);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read appearance failed", failure);
    }
  }

  public String safeWithWriteTxn(Db db, boolean reject) throws SQLException {
    try (Connection conn = db.open();
        FakeWriteTxn txn = new FakeWriteTxn(conn)) {
      if (reject) {
        return "REJECTED";
      }
      txn.commit();
      return "COMMITTED";
    }
  }

  public boolean isWriteTransactionSql(String sql) {
    if (sql == null) {
      return false;
    }
    String trimmed = sql.stripLeading();
    return trimmed.startsWith("BEGIN") || trimmed.startsWith("SAVEPOINT");
  }

  public void createTriggerWithBeginKeyword(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TRIGGER IF NOT EXISTS tr_guard BEFORE DELETE ON t "
              + "BEGIN SELECT RAISE(ABORT, 'BLOCKED'); END");
    }
  }

  private static void rollbackReadOnly(Connection connection, Throwable primary) {
    try {
      connection.rollback();
    } catch (SQLException rollbackFailure) {
      if (primary != null) {
        primary.addSuppressed(rollbackFailure);
      }
    }
  }
}
