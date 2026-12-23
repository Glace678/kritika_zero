/* 【模块职责】按声明的真实查找次序原子重建一类行指针。
 * 【上游入口与下游输出】限定在自有 SQLite 工程库的导入后重建，不修改 XML 基线。
 * 【线程模型与不变量】同一连接内提交对应关系；顺序保留来源优先级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用现有导入重放、关系回滚与可查询视图回归验证修改。
 */
package org.jfzr.data.sdb;

import static org.jfzr.data.sdb.SdbRelationSql.*;

import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.sdb.SdbRelationLayout.Pointer;
import org.jfzr.feature.WriteTxn;

final class SdbRelationPointers {
  private SdbRelationPointers() {}

  static long fill(Connection connection, Pointer pointer) throws Exception {
    String source = pointer.table();
    if (!tableExists(connection, source) || !columnsOf(connection, source).contains(pointer.column())) {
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
        if (tableExists(connection, lookup[0]) && columnsOf(connection, lookup[0]).contains(lookup[1])) {
          String filter = lookup.length > 2 && lookup[2] != null ? " AND (" + lookup[2] + ")" : "";
          write.executeUpdate(buildRemainingPointerSql(pointer, lookup[0], lookup[1], filter));
          hasTarget = true;
        }
      }
      if (hasTarget) {
        index(write, source, pointer.as());
        index(write, source, pointer.column());
      }
      long matched = scalar(connection, "SELECT COUNT(*) FROM " + quote(source)
          + " WHERE " + quote(pointer.as()) + " IS NOT NULL");
      transaction.commit();
      return matched;
    }
  }

  private static void index(Statement write, String table, String column) throws Exception {
    write.executeUpdate("CREATE INDEX IF NOT EXISTS " + quote("idx_" + table + "_" + column)
        + " ON " + quote(table) + " (" + quote(column) + ")");
  }

  private static String buildRemainingPointerSql(
      Pointer pointer, String text, String currentText, String localText)
      throws Exception {
    StringBuilder textBuilder = new StringBuilder();

    for (String text2 : pointer.ignore()) {
      textBuilder
          .append(" AND ")
          .append(quote(pointer.column()))
          .append(" <> '")
          .append(text2)
          .append("'");
    }

    String text3 =
        "UPDATE "
            + quote(pointer.table())
            + " SET "
            + quote(pointer.as())
            + " = (SELECT z.row_id FROM "
            + quote(text)
            + " z WHERE z."
            + quote(currentText)
            + " = "
            + quote(pointer.table())
            + "."
            + quote(pointer.column())
            + localText
            + " ORDER BY z.row_id LIMIT 1)"
            + (pointer.tableAs() != null
                ? ", " + quote(pointer.tableAs()) + " = '" + text + "'"
                : "")
            + " WHERE "
            + quote(pointer.column())
            + " IS NOT NULL AND "
            + quote(pointer.column())
            + " <> ''"
            + textBuilder
            + " AND "
            + quote(pointer.as())
            + " IS NULL AND EXISTS (SELECT 1 FROM "
            + quote(text)
            + " z WHERE z."
            + quote(currentText)
            + " = "
            + quote(pointer.table())
            + "."
            + quote(pointer.column())
            + localText
            + ")";
    return text3;
  }

}
