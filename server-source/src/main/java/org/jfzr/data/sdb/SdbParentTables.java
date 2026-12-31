// 【模块职责】补齐旧SdbImporter盖章静态行的父表标识，保持真正原始父子关系。
// 【上游与输出】Database正常schema或SdbImporter导入入口；仅处理明确源盖章的静态目录。
// 【不变量】源类型与同源父row_id必须精确匹配；旧非空父表不改，根记录保持NULL。
// 【修改指南】在调用者事务内逐表迁移；版本标记与修复一同提交，失败不假通过。
package org.jfzr.data.sdb;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class SdbParentTables {
  private static final Set<String> IMPORT_COLUMNS =
      Set.of("row_id", "src_file", "_parent_type", "_parent_row_id", "_ordinal");
  private static final String STAMPED =
      "src_file IN (SELECT source_file FROM sdb_source_import_state)";
  private static final String MARKER = "sdb_source_parent_layout";

  private SdbParentTables() {}

  public static void repair(Connection connection) throws SQLException {
    if (physicalTable(connection, "sdb_source_import_state") == null || current(connection)) {
      return;
    }
    if (exists(connection, "SELECT 1 FROM sdb_source_import_state LIMIT 1")) {
      for (String table : importTables(connection)) {
        repairTable(connection, table);
      }
    }
    try (var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE " + MARKER + "(version INTEGER PRIMARY KEY)");
      statement.execute("INSERT INTO " + MARKER + " VALUES(1)");
    }
  }

  private static boolean current(Connection connection) throws SQLException {
    if (physicalTable(connection, MARKER) == null) {
      return false;
    }
    if (!exists(connection, "SELECT 1 FROM " + MARKER + " WHERE version=1")) {
      throw new SQLException("Unknown SDB parent layout version");
    }
    return true;
  }

  static String physicalTable(Connection connection, String name) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT name FROM sqlite_schema WHERE type='table' AND name=? COLLATE NOCASE")) {
      query.setString(1, name);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static Set<String> columns(Connection connection, String table) throws SQLException {
    var result = new HashSet<String>();
    try (var query = connection.prepareStatement("SELECT name FROM pragma_table_info(?)")) {
      query.setString(1, table);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          result.add(rows.getString(1).toLowerCase(Locale.ROOT));
        }
      }
    }
    return result;
  }

  private static List<String> importTables(Connection connection) throws SQLException {
    var names = new ArrayList<String>();
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT name FROM sqlite_schema WHERE type='table' ORDER BY name")) {
      while (rows.next()) {
        names.add(rows.getString(1));
      }
    }
    var result = new ArrayList<String>();
    for (String name : names) {
      if (columns(connection, name).containsAll(IMPORT_COLUMNS)) {
        result.add(name);
      }
    }
    return result;
  }

  private static String quote(String name) {
    return "\"" + name.replace("\"", "\"\"") + "\"";
  }

  private static boolean exists(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      return rows.next();
    }
  }

  private static void repairTable(Connection connection, String table) throws SQLException {
    if (!exists(connection, "SELECT 1 FROM " + quote(table) + " WHERE " + STAMPED + " LIMIT 1")) {
      return;
    }
    rejectRawFieldCollision(connection, table);
    if (!columns(connection, table).contains("_parent_table")) {
      try (var statement = connection.createStatement()) {
        statement.execute("ALTER TABLE " + quote(table) + " ADD COLUMN _parent_table TEXT");
      }
    }
    for (String type : missingTypes(connection, table)) {
      repairType(connection, table, type);
    }
  }

  private static void rejectRawFieldCollision(Connection connection, String table) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM sdb_source_field_map WHERE table_name=? AND column_name='_parent_table'")) {
      query.setString(1, table);
      try (var rows = query.executeQuery()) {
        if (rows.next()) {
          throw new SQLException("SDB source field conflicts with parent metadata; rebuild separately: " + table);
        }
      }
    }
  }

  private static List<String> missingTypes(Connection connection, String table) throws SQLException {
    String sql = "SELECT DISTINCT _parent_type FROM " + quote(table)
        + " WHERE _parent_table IS NULL AND _parent_type<>'' AND " + STAMPED;
    var types = new ArrayList<String>();
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        types.add(rows.getString(1));
      }
    }
    return types;
  }

  private static void repairType(Connection connection, String child, String type) throws SQLException {
    String parent = physicalTable(connection, SdbImporter.tableNameOf(type, "record"));
    if (parent == null || !columns(connection, parent).containsAll(Set.of("row_id", "src_file"))) {
      throw new SQLException("Missing SDB parent table for " + child + ": " + type);
    }
    String missing = "_parent_table IS NULL AND _parent_type=? AND " + STAMPED;
    String update = "UPDATE " + quote(child) + " AS child SET _parent_table=? WHERE "
        + missing + " AND EXISTS(SELECT 1 FROM " + quote(parent)
        + " AS parent WHERE CAST(parent.row_id AS TEXT)=child._parent_row_id"
        + " AND parent.src_file=child.src_file)";
    try (var query = connection.prepareStatement(update)) {
      query.setString(1, parent);
      query.setString(2, type);
      query.executeUpdate();
    }
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM " + quote(child) + " WHERE " + missing + " LIMIT 1")) {
      query.setString(1, type);
      try (var rows = query.executeQuery()) {
        if (rows.next()) {
          throw new SQLException("Missing same-source SDB parent row in " + child + ": " + type);
        }
      }
    }
  }
}
