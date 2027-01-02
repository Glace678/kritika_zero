// 【职责】为领域回归执行建表或准备语句，并从其隔离库读取单个值。
// 【入口与输出】角色、装备、宠物等测试传入隔离库与现有固定 SQL；不接收客户端数据。
// 【不变量】单条方法按调用打开连接；批量建立即用的同一连接并保留逐句提交；方法名标明无行时的值，有行时按 JDBC 原样读取。
// 【复核】如需覆盖多条语句的同一事务，应直接使用该用例的事务，而非本方法。
package org.jfzr.testing;

import org.jfzr.balance.SoloBalance;
import java.util.Comparator;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.Database;

public final class SqliteFixture {
  private SqliteFixture() {}

  public static void executeSql(Database database, String sql) throws SQLException {
    try (var connection = database.open();
        var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  /** Share one connection across setup statements; each keeps the existing autocommit boundary. */
  public static void executeSqlBatch(Database database, String... statements) throws SQLException {
    try (var connection = database.open(); var statement = connection.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
    }
  }

  public static long longOrZero(Database db, String sql, Object... args) throws SQLException {
    return first(db, sql, args, 0L, row -> row.getLong(1));
  }

  public static long longOrMinusOne(Database db, String sql, Object... args) throws SQLException {
    return first(db, sql, args, -1L, row -> row.getLong(1));
  }

  public static int intOrMinusOne(Database db, String sql, Object... args) throws SQLException {
    return first(db, sql, args, -1, row -> row.getInt(1));
  }

  public static String textOrNull(Database db, String sql, Object... args) throws SQLException {
    return first(db, sql, args, null, row -> row.getString(1));
  }

  public static String textOrEmpty(Database db, String sql, Object... args) throws SQLException {
    return first(db, sql, args, "", row -> row.getString(1));
  }

  @FunctionalInterface
  private interface Column<T> {
    T read(ResultSet row) throws SQLException;
  }

  private static <T> T first(Database db, String sql, Object[] args, T noRow, Column<T> column)
      throws SQLException {
    try (var connection = db.open(); var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }
      try (var row = statement.executeQuery()) {
        return row.next() ? column.read(row) : noRow;
      }
    }
  }

  public static int intOrZero(Database database, String sql, Object... args) throws SQLException {
    return first(database, sql, args, 0, row -> row.getInt(1));
  }

  public static Database openStandardGameDb(Path file) {
    return new Database(file.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  /** Only pass the temporary directory created by this fixture, after its SQLite connection closes. */
  public static void deleteOwnedTree(Path root) throws IOException {
    try (var stream = Files.walk(root)) {
      for (Path file : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(file);
      }
    }
  }
}
