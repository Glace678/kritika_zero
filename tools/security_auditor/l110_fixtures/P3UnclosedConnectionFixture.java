// 【模块职责】L110 P3 合成正样本：未纳入 try-with-resources 且无 finally close() 的连接泄漏。
// 【上游入口与下游输出】供 test_l110_tx_atomicity_audit.py 静态扫描校验。
// 【线程模型与不变量】同时包含应排除的 Connection 工厂方法与 finally close 对照方法。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证工厂方法与 finally close 不产生误报。
package fixtures.l110;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

public final class P3UnclosedConnectionFixture {
  interface Db {
    Connection open() throws SQLException;
  }

  public int leakedDbOpen(Db db) throws SQLException {
    Connection conn = db.open();
    try (var st = conn.createStatement()) {
      st.executeQuery("SELECT 1");
    }
    return 1;
  }

  public int leakedDriverManager(String url) throws SQLException {
    var conn = DriverManager.getConnection(url);
    try (var st = conn.createStatement()) {
      st.executeQuery("SELECT 1");
    }
    return 1;
  }

  public Connection factoryReturnsConnection(String url) throws SQLException {
    var conn = DriverManager.getConnection(url);
    if (conn.isReadOnly()) {
      return conn;
    }
    conn.close();
    throw new SQLException("Expected read-only connection");
  }

  public int closedInFinally(Db db) throws SQLException {
    Connection conn = db.open();
    try {
      return 1;
    } finally {
      conn.close();
    }
  }
}
