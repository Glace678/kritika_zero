/* 【模块职责】读取和索引 SQLite 表结构，统一转义项目表名。
 * 【上游入口与下游输出】限定在自有 SQLite 工程库的导入后重建，不修改 XML 基线。
 * 【线程模型与不变量】同一连接内提交对应关系；顺序保留来源优先级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用现有导入重放、关系回滚与可查询视图回归验证修改。
 */
package org.jfzr.data.sdb;

import static org.jfzr.data.sdb.SdbRelationLayout.CORE_TARGETS;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.feature.WriteTxn;

public final class SdbRelationSql {
  private static final Set<String> ALLOWED_COLUMN_TYPES =
      Set.of("TEXT", "INTEGER", "REAL", "BLOB", "NUMERIC");

  private SdbRelationSql() {}

  static int indexIds(Connection connection) throws SQLException {
    int indexed = 0;
    try (var tx = new WriteTxn(connection); Statement statement = connection.createStatement()) {
      var candidates = new LinkedHashSet<>(CORE_TARGETS);
      candidates.addAll(tables(connection));
      for (String name : candidates) {
        if (indexTableId(connection, statement, name)) {
          indexed++;
        }
      }
      tx.commit();
    }
    return indexed;
  }

  private static boolean indexTableId(Connection connection, Statement statement, String name)
      throws SQLException {
    if (!columnsOf(connection, name).contains("Id")) {
      return false;
    }
    String table = quote(name);
    if (scalar(connection, "SELECT EXISTS(SELECT 1 FROM " + table
        + " WHERE Id IS NOT NULL AND Id <> '')") == 0) {
      return false;
    }
    statement.executeUpdate("CREATE INDEX IF NOT EXISTS " + quote("idx_" + name + "_Id")
        + " ON " + table + " (Id)");
    return true;
  }

  static List<String> tablesWithColumns(Connection connection, String... required) throws SQLException {
    var matching = new ArrayList<String>();
    for (String table : tables(connection)) {
      if (columnsOf(connection, table).containsAll(List.of(required))) {
        matching.add(table);
      }
    }
    return matching;
  }

  private static List<String> tables(Connection connection) throws SQLException {
    var result = new ArrayList<String>();
    String sql =
        "SELECT name FROM sqlite_master WHERE type='table'"
            + " AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' ORDER BY name";
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        result.add(rows.getString(1));
      }
    }
    return result;
  }

  static List<String> columnsOf(Connection connection, String name) throws SQLException {
    var result = new ArrayList<String>();
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("PRAGMA table_info(" + quote(name) + ")")) {
      while (rows.next()) {
        result.add(rows.getString("name"));
      }
    }
    return result;
  }

  static boolean tableExists(Connection connection, String name) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name=? LIMIT 1";
    try (PreparedStatement find = connection.prepareStatement(sql)) {
      find.setString(1, name);
      try (ResultSet rows = find.executeQuery()) {
        return rows.next();
      }
    }
  }

  static long scalar(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }

  public static String quote(String name) {
    if (name == null || name.isEmpty() || name.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("SQL 标识符不能为空且不能包含 NUL 字符");
    }
    return "\"" + name.replace("\"", "\"\"") + "\"";
  }

  public static String quoteLiteral(String value) {
    if (value == null || value.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("SQL 字符串字面量不能为 null 或包含 NUL 字符");
    }
    return "'" + value.replace("'", "''") + "'";
  }

  static boolean hasAllColumns(Connection connection, String table, String... required)
      throws SQLException {
    if (!tableExists(connection, table)) {
      return false;
    }
    List<String> columns = columnsOf(connection, table);
    for (String column : required) {
      if (!hasColumn(columns, column)) {
        return false;
      }
    }
    return true;
  }

  static String positiveParentRowIdSql(String expr) {
    return expr
        + " IS NOT NULL AND CAST("
        + expr
        + " AS INTEGER) > 0 AND CAST(CAST("
        + expr
        + " AS INTEGER) AS TEXT) = CAST("
        + expr
        + " AS TEXT)";
  }

  static boolean hasColumn(Collection<String> columns, String target) {
    if (columns == null || target == null) {
      return false;
    }
    for (String column : columns) {
      if (asciiEquals(column, target)) {
        return true;
      }
    }
    return false;
  }

  static boolean hasColumn(Connection connection, String table, String column) throws SQLException {
    return hasColumn(columnsOf(connection, table), column);
  }

  static boolean asciiEndsWith(String text, String suffix) {
    if (text == null || suffix == null || text.length() < suffix.length()) {
      return false;
    }
    int offset = text.length() - suffix.length();
    for (int index = 0; index < suffix.length(); index++) {
      if (asciiLower(text.charAt(offset + index)) != asciiLower(suffix.charAt(index))) {
        return false;
      }
    }
    return true;
  }

  private static boolean asciiEquals(String left, String right) {
    if (left == null || right == null || left.length() != right.length()) {
      return false;
    }
    for (int index = 0; index < left.length(); index++) {
      if (asciiLower(left.charAt(index)) != asciiLower(right.charAt(index))) {
        return false;
      }
    }
    return true;
  }

  private static char asciiLower(char ch) {
    return ch >= 'A' && ch <= 'Z' ? (char) (ch + ('a' - 'A')) : ch;
  }

  public static void addColumn(
      Connection connection,
      String table,
      String column,
      String columnType)
      throws Exception {
    String normalizedType = validateColumnType(columnType);
    if (!hasColumn(connection, table, column)) {
      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate(
            "ALTER TABLE "
                + quote(table)
                + " ADD COLUMN "
                + quote(column)
                + " "
                + normalizedType);
      }
    }
  }

  private static String validateColumnType(String columnType) {
    if (columnType == null) {
      throw new IllegalArgumentException("SQLite 列类型不能为空");
    }
    String normalized = columnType.trim().toUpperCase(Locale.ROOT);
    if (!ALLOWED_COLUMN_TYPES.contains(normalized)) {
      throw new IllegalArgumentException("不支持的 SQLite 列类型: " + columnType);
    }
    return normalized;
  }

}
