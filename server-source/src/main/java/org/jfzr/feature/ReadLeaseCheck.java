// 【模块职责】离线验证数据库读取租约的句柄寿命及快照隔离。
// 【上游入口与下游输出】CLI 要求新测试库，用事件执行器及 WriteTxn 操作合成表 n。
// 【线程模型与不变量】旧 Statement、ResultSet 在租约结束后不能继续使用；测试自己关闭资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅用新 scratch 库，保留读写交错与失效句柄断言。

package org.jfzr.feature;

import io.netty.util.concurrent.DefaultEventExecutorGroup;
import java.nio.file.*;
import java.sql.*;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;

/** Isolated executable invariant test; refuses to touch an existing database. */
public final class ReadLeaseCheck {
  private static void require(boolean b) throws SQLException {
    if (!b) {
      throw new SQLException("Read lease invariant");
    }
  }

  private static void verifyExpiredHandles(
      PreparedStatement[] old, ResultSet[] cursor, PreparedStatement findN) throws SQLException {
    try {
      old[0].executeQuery();
      throw new AssertionError("Old statement escaped");
    } catch (SQLException expected) {
      require(old[0].isClosed() && "SQLite lease is closed".equals(expected.getMessage()));
    }
    try {
      cursor[0].next();
      throw new AssertionError("Old cursor escaped");
    } catch (SQLException expected) {
      require(cursor[0].isClosed() && "SQLite lease is closed".equals(expected.getMessage()));
    }
    try (var missing = findN.executeQuery()) {
      require(!missing.next());
    }
  }

  private static void verifyChildClosures(Connection active) throws SQLException {
    PreparedStatement lookup = active.prepareStatement("SELECT k FROM n WHERE k=1");
    try (lookup) {
      ResultSet result = lookup.executeQuery();
      try (result) {
        require(result.next() && result.getInt(1) == 1);
      }
      try {
        result.next();
        throw new AssertionError("Read from closed cursor");
      } catch (SQLException expected) {
        require(result.isClosed() && "Result set lease is closed".equals(expected.getMessage()));
      }
      require(!lookup.isClosed() && !active.isClosed());
    }
    try {
      lookup.executeQuery();
      throw new AssertionError("Read from closed statement");
    } catch (SQLException expected) {
      require(lookup.isClosed() && "Statement lease is closed".equals(expected.getMessage()));
    }
    require(!active.isClosed());
  }

  private static void verifyReadTurns(Database db, io.netty.util.concurrent.EventExecutor loop) throws Exception {
    final PreparedStatement[] old = new PreparedStatement[1];
    final ResultSet[] cursor = new ResultSet[1];
    for (int index = 1; index <= 2; index++) {
      final int value = index;
      loop.submit(() -> {
        verifyReadTurn(db, value, old, cursor);
        return null;
      }).get(10, TimeUnit.SECONDS);
    }
  }

  private static void verifyReadTurn(Database db, int value, PreparedStatement[] old, ResultSet[] cursor)
      throws SQLException {
    try (var connection = db.open(); var find = connection.prepareStatement("SELECT k FROM n WHERE k=?")) {
      if (value == 2) {
        verifyExpiredHandles(old, cursor, find);
        verifyChildClosures(connection);
      }
      find.setInt(1, value);
      try (var rows = find.executeQuery()) {
        require(rows.next() && rows.getInt(1) == value && !rows.next());
        old[0] = find;
        cursor[0] = rows;
      }
    }
  }

  private static void writeThirdRow(Database db, io.netty.util.concurrent.EventExecutor loop) throws Exception {
    loop.submit(() -> {
      try (var connection = db.open(); var insert = connection.prepareStatement("INSERT INTO n VALUES(3)")) {
        insert.executeUpdate();
      }
      return null;
    }).get();
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 1 || Files.exists(Path.of(args[0]))) {
      throw new IllegalArgumentException("Use a new scratch database");
    }

    var db = new Database(args[0]);
    var group = new DefaultEventExecutorGroup(1);
    var loop = group.next();
    try {
      try (var connection = db.open();
          var writeTxn = new WriteTxn(connection);
          var currentStatement = connection.createStatement()) {
        currentStatement.execute("CREATE TABLE n(k INTEGER PRIMARY KEY)");
        currentStatement.execute("INSERT INTO n VALUES (1),(2)");
        writeTxn.commit();
      }
      verifyReadTurns(db, loop);
      require(db.statementCacheHits() > 0 && db.openLeaseCounts()[0] == 0);
      writeThirdRow(db, loop);
      require(
          db.openLeaseCounts()[0] == 0
              && db.openLeaseCounts()[1] == 0
              && db.openLeaseCounts()[2] == 0);
    } finally {
      db.close();
      group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
    for (int n : db.openLeaseCounts()) {
      require(n == 0);
    }

    System.out.println(
        "ReadLeaseCheck: cleared bindings, expired JDBC handles, writer retired and zero handles"
            + " after close");
  }
}
