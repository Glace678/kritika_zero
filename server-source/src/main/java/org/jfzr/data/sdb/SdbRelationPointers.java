/* 【模块职责】按声明的真实查找次序原子重建一类行指针。
 * 【上游入口与下游输出】限定在自有 SQLite 工程库的导入后重建，不修改 XML 基线。
 * 【线程模型与不变量】同一连接内提交对应关系；顺序保留来源优先级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用现有导入重放、关系回滚与可查询视图回归验证修改。
 */
package org.jfzr.data.sdb;

import static org.jfzr.data.sdb.SdbRelationSql.*;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.sdb.SdbRelationLayout.Pointer;
import org.jfzr.feature.WriteTxn;

final class SdbRelationPointers {
  private static final Pattern TARGET_FILTER_COLUMN_PATTERN =
      Pattern.compile("(?i)\\bz\\.(?:\"((?:[^\"]|\"\")+)\"|([A-Za-z_][A-Za-z0-9_]*))");

  private SdbRelationPointers() {}

  static long fill(Connection connection, Pointer pointer) throws Exception {
    String source = pointer.table();
    if (!tableExists(connection, source)) {
      return 0L;
    }
    List<String> sourceColumns = columnsOf(connection, source);
    if (!hasColumn(sourceColumns, pointer.column())) {
      return 0L;
    }
    // Clearing stale rows is part of the replacement. An interrupted target lookup must keep the old mapping.
    try (var transaction = new WriteTxn(connection); var write = connection.createStatement()) {
      addColumn(connection, source, pointer.as(), "INTEGER");
      String secondary = "";
      if (pointer.tableAs() != null) {
        addColumn(connection, source, pointer.tableAs(), "TEXT");
        secondary = ", " + quote(pointer.tableAs()) + " = NULL";
      }
      write.executeUpdate("UPDATE " + quote(source) + " SET " + quote(pointer.as()) + " = NULL" + secondary);
      boolean hasTarget = false;
      for (String[] lookup : pointer.lookups()) {
        if (hasLookupColumns(connection, lookup)) {
          String filter = lookup.length > 2 && lookup[2] != null ? " AND (" + lookup[2] + ")" : "";
          write.executeUpdate(buildRemainingPointerSql(pointer, lookup[0], lookup[1], filter));
          hasTarget = true;
        }
      }
      if (hasTarget) {
        if (hasSelfLookup(pointer) && hasColumn(sourceColumns, "row_id")) {
          verifyNoSelfReferenceCycle(connection, pointer);
        }
        index(write, source, pointer.as());
        index(write, source, pointer.column());
      }
      long matched = scalar(connection, "SELECT COUNT(*) FROM " + quote(source)
          + " WHERE " + quote(pointer.as()) + " IS NOT NULL");
      transaction.commit();
      return matched;
    }
  }

  private static boolean hasLookupColumns(Connection connection, String[] lookup)
      throws SQLException {
    if (!tableExists(connection, lookup[0])) {
      return false;
    }
    List<String> targetColumns = columnsOf(connection, lookup[0]);
    if (!hasColumn(targetColumns, "row_id") || !hasColumn(targetColumns, lookup[1])) {
      return false;
    }
    if (lookup.length <= 2 || lookup[2] == null) {
      return true;
    }
    for (String filterColumn : extractFilterColumns(lookup[2])) {
      if (!hasColumn(targetColumns, filterColumn)) {
        return false;
      }
    }
    return true;
  }

  private static List<String> extractFilterColumns(String filterClause) {
    var columns = new ArrayList<String>();
    if (filterClause == null || filterClause.isBlank()) {
      return columns;
    }
    Matcher matcher = TARGET_FILTER_COLUMN_PATTERN.matcher(filterClause);
    while (matcher.find()) {
      String quoted = matcher.group(1);
      String column = quoted != null ? quoted.replace("\"\"", "\"") : matcher.group(2);
      if (column != null && !column.isEmpty()) {
        columns.add(column);
      }
    }
    return columns;
  }

  private static void index(Statement write, String table, String column) throws Exception {
    write.executeUpdate("CREATE INDEX IF NOT EXISTS " + quote("idx_" + table + "_" + column)
        + " ON " + quote(table) + " (" + quote(column) + ")");
  }

  private static String buildRemainingPointerSql(
      Pointer pointer, String targetTable, String targetColumn, String extraFilter) {
    StringBuilder ignoreClause = new StringBuilder();
    for (String ignored : pointer.ignore()) {
      ignoreClause
          .append(" AND ")
          .append(quote(pointer.column()))
          .append(" <> ")
          .append(quoteLiteral(ignored));
    }

    String tableTagClause =
        pointer.tableAs() != null
            ? ", " + quote(pointer.tableAs()) + " = " + quoteLiteral(targetTable)
            : "";
    return "UPDATE "
        + quote(pointer.table())
        + " SET "
        + quote(pointer.as())
        + " = (SELECT z.row_id FROM "
        + quote(targetTable)
        + " z WHERE z."
        + quote(targetColumn)
        + " = "
        + quote(pointer.table())
        + "."
        + quote(pointer.column())
        + extraFilter
        + " ORDER BY z.row_id LIMIT 1)"
        + tableTagClause
        + " WHERE "
        + quote(pointer.column())
        + " IS NOT NULL AND "
        + quote(pointer.column())
        + " <> ''"
        + ignoreClause
        + " AND "
        + quote(pointer.as())
        + " IS NULL AND EXISTS (SELECT 1 FROM "
        + quote(targetTable)
        + " z WHERE z."
        + quote(targetColumn)
        + " = "
        + quote(pointer.table())
        + "."
        + quote(pointer.column())
        + extraFilter
        + ")";
  }

  private static boolean hasSelfLookup(Pointer pointer) {
    for (String[] lookup : pointer.lookups()) {
      if (pointer.table().equals(lookup[0])) {
        return true;
      }
    }
    return false;
  }

  private static void verifyNoSelfReferenceCycle(Connection connection, Pointer pointer)
      throws SQLException {
    Map<Long, Long> edges = loadSelfEdges(connection, pointer);
    detectCycles(pointer, edges);
  }

  private static Map<Long, Long> loadSelfEdges(Connection connection, Pointer pointer)
      throws SQLException {
    String sql =
        "SELECT row_id, "
            + quote(pointer.as())
            + " FROM "
            + quote(pointer.table())
            + " WHERE "
            + quote(pointer.as())
            + " IS NOT NULL"
            + (pointer.tableAs() != null
                ? " AND " + quote(pointer.tableAs()) + " = " + quoteLiteral(pointer.table())
                : "");
    var edges = new HashMap<Long, Long>();
    try (Statement read = connection.createStatement();
        ResultSet rows = read.executeQuery(sql)) {
      while (rows.next()) {
        edges.put(rows.getLong(1), rows.getLong(2));
      }
    }
    return edges;
  }

  private static void detectCycles(Pointer pointer, Map<Long, Long> edges) {
    var state = new HashMap<Long, Integer>(edges.size() * 2 + 1);
    var path = new ArrayList<Long>();
    for (Long start : edges.keySet()) {
      if (state.getOrDefault(start, 0) == 0) {
        walkAndCheckCycle(pointer, edges, state, path, start);
      }
    }
  }

  private static void walkAndCheckCycle(
      Pointer pointer,
      Map<Long, Long> edges,
      Map<Long, Integer> state,
      List<Long> path,
      Long start) {
    path.clear();
    Long current = start;
    while (current != null) {
      int color = state.getOrDefault(current, 0);
      if (color == 1) {
        throw new IllegalStateException(
            "检测到自引用指针环路: "
                + pointer.table()
                + "."
                + pointer.column()
                + " 环节点 row_id="
                + current);
      }
      if (color == 2) {
        break;
      }
      state.put(current, 1);
      path.add(current);
      current = edges.get(current);
    }
    for (Long node : path) {
      state.put(node, 2);
    }
  }

}
