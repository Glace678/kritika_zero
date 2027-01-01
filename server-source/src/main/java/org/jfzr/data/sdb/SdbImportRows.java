/* 【模块职责】将一个导入会话的已解析记录写入 SQLite，保持来源列、父行键和命名映射。
 * 【上游入口与下游输出】SdbImporter 管源文件事务和 XML，本类只管数据库表结构、预编译插入和计数。
 * 【线程模型与不变量】同一源的写入保持文档顺序；父子关联使用该次 INSERT 返回的行号。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用父子次序、重复来源、列名碰撞和真实 XML 抽样比对。
 */
package org.jfzr.data.sdb;

import static org.jfzr.data.sdb.SdbImporter.colName;
import static org.jfzr.data.sdb.SdbImporter.tableNameOf;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

final class SdbImportRows {
  static final int MAX_CACHED_STATEMENTS = 128;
  private static final List<String> PARENT_COLUMNS = List.of("_parent_type", "_parent_row_id", "_ordinal");
  private static final Set<String> RESERVED_TABLES = Set.of("locale_text", "character_status_def");
  private final Map<String, LinkedHashSet<String>> schema = new LinkedHashMap<>();
  private final Map<String, Integer> rowCount = new LinkedHashMap<>();
  private final Map<String, String> sourceOf = new LinkedHashMap<>();
  private final Map<String, Map<String, String>> fieldNames = new HashMap<>();
  private final Map<String, Set<String>> occupiedColumns = new HashMap<>();
  private final Map<String, String> canonicalTables = new HashMap<>();
  private final Set<String> createdTables = new LinkedHashSet<>();
  private final Set<String> checkedLegacySources = new LinkedHashSet<>();

  List<SdbImporter.TableResult> report() {
    var results = new ArrayList<SdbImporter.TableResult>();
    schema.forEach((table, columns) -> results.add(new SdbImporter.TableResult(table,
        sourceOf.getOrDefault(table, "?"), rowCount.getOrDefault(table, 0), columns.size())));
    results.sort(java.util.Comparator.comparingInt(SdbImporter.TableResult::rows).reversed());
    return results;
  }

  static final class Row {
    final String type;
    private final LinkedHashMap<String, CharSequence> cols = new LinkedHashMap<>();

    Row(String inputType) {
      this.type = inputType;
    }

    int put(String field, String value) {
      if (value == null) {
        return 0;
      }
      CharSequence current = cols.putIfAbsent(field, value);
      return current == null ? value.length() : current.length();
    }

    int append(String field, String value) {
      if (value == null) {
        return 0;
      }
      CharSequence existing = cols.get(field);
      if (existing == null) {
        cols.put(field, value);
        return value.length();
      }
      if (existing instanceof StringBuilder builder) {
        builder.append('|').append(value);
        return builder.length();
      }
      StringBuilder builder = new StringBuilder(existing.length() + 1 + value.length());
      builder.append(existing).append('|').append(value);
      cols.put(field, builder);
      return builder.length();
    }

    Set<String> fieldKeys() {
      return Collections.unmodifiableSet(cols.keySet());
    }

    int fieldCount() {
      return cols.size();
    }

    String valueOf(String field) {
      CharSequence value = cols.get(field);
      return value == null ? null : value.toString();
    }
  }

  Set<String> tables() {
    return new TreeSet<>(schema.keySet());
  }

  SdbImportRows snapshot() {
    var copy = new SdbImportRows();
    schema.forEach((table, cols) -> copy.schema.put(table, new LinkedHashSet<>(cols)));
    copy.rowCount.putAll(rowCount);
    copy.sourceOf.putAll(sourceOf);
    fieldNames.forEach((table, names) -> copy.fieldNames.put(table, new HashMap<>(names)));
    occupiedColumns.forEach(
        (table, cols) -> copy.occupiedColumns.put(table, new java.util.HashSet<>(cols)));
    copy.canonicalTables.putAll(canonicalTables);
    copy.createdTables.addAll(createdTables);
    copy.checkedLegacySources.addAll(checkedLegacySources);
    return copy;
  }

  static void validateTargetTableName(String table) {
    if (table == null || table.isEmpty()) {
      throw new IllegalArgumentException("SDB target table name must not be empty");
    }
    if (table.charAt(0) >= '0' && table.charAt(0) <= '9') {
      throw new IllegalArgumentException("SDB target table name must not start with digit: " + table);
    }
    for (int i = 0; i < table.length(); i++) {
      if (!SdbImporter.isAsciiIdentChar(table.charAt(i))) {
        throw new IllegalArgumentException("SDB target table name contains non-ASCII identifier char: " + table);
      }
    }
    String key = asciiKey(table);
    if (key.startsWith("sqlite_") || key.startsWith("sdb_") || RESERVED_TABLES.contains(key)) {
      throw new IllegalArgumentException("Reserved SDB target table name is forbidden: " + table);
    }
  }

  private static String asciiKey(String name) {
    StringBuilder key = new StringBuilder(name.length());
    for (int index = 0; index < name.length(); index++) {
      char ch = name.charAt(index);
      key.append(ch >= 'A' && ch <= 'Z' ? (char) (ch + ('a' - 'A')) : ch);
    }
    return key.toString();
  }

  private String columnFor(Connection connection, String table, String raw, Set<String> schema)
      throws SQLException {
    Map<String, String> names = columnMap(connection, table, schema);
    if (names.containsKey(raw)) {
      return names.get(raw);
    }

    String base = colName(raw.replace('/', '_'));
    if (Set.of("row_id", "src_file", "_parent_type", "_parent_row_id", "_ordinal")
        .contains(asciiKey(base))) {
      base = "f_" + base;
    }

    String candidate = base;
    Set<String> occupied = occupiedColumns.get(table);
    // A pre-existing catalog column may be adopted only by its exact spelling.
    if (occupied.contains(asciiKey(candidate))
        && (!schema.contains(candidate) || names.containsValue(candidate))) {
      int suffix = 2;
      do {
        candidate = base + "_" + suffix++;
      } while (occupied.contains(asciiKey(candidate)));
    }
    try (var save = connection.prepareStatement("INSERT INTO sdb_source_field_map VALUES(?,?,?)")) {
      save.setString(1, table);
      save.setString(2, raw);
      save.setString(3, candidate);
      save.executeUpdate();
    }
    occupied.add(asciiKey(candidate));
    names.put(raw, candidate);
    return candidate;
  }

  private Map<String, String> columnMap(Connection connection, String table, Set<String> schema)
      throws SQLException {
    Map<String, String> names = fieldNames.get(table);
    if (names != null) {
      return names;
    }
    names = new HashMap<>();
    Set<String> occupied = new java.util.HashSet<>();
    for (String col : schema) {
      occupied.add(asciiKey(col));
    }

    try (var findMapping =
        connection.prepareStatement(
            "SELECT raw_path,column_name FROM sdb_source_field_map WHERE table_name=?")) {
      findMapping.setString(1, table);
      try (var rows = findMapping.executeQuery()) {
        while (rows.next()) {
          names.put(rows.getString(1), rows.getString(2));
          occupied.add(asciiKey(rows.getString(2)));
        }
      }
    }
    fieldNames.put(table, names);
    occupiedColumns.put(table, occupied);
    return names;
  }

  long writeRow(
      Connection connection,
      Map<String, PreparedStatement> statements,
      Row row,
      String sourceFile,
      String parentType,
      long parentId,
      int ordinal)
      throws SQLException {
    String proposed = tableNameOf(row.type, "record");
    validateTargetTableName(proposed);
    // SQLite treats ASCII case variants as one physical table. All state for
    // both spellings must therefore share one key, including the source stamp check.
    String table = canonicalTables.computeIfAbsent(asciiKey(proposed), ignored -> proposed);
    var columns =
        this.schema.computeIfAbsent(table, ignored -> new LinkedHashSet<>());
    this.sourceOf.putIfAbsent(table, sourceFile);

    columns.addAll(PARENT_COLUMNS);

    boolean firstVisit = this.createdTables.add(table);
    if (firstVisit) {
      try (Statement probe = connection.createStatement();
          ResultSet declared = probe.executeQuery("PRAGMA table_info(" + quote(table) + ")")) {
        while (declared.next()) {
          columns.add(declared.getString("name"));
        }
      }
    }
    var added = new ArrayList<String>();
    var fieldColumns = new LinkedHashMap<String, String>();

    for (String raw : row.fieldKeys()) {
      String column = columnFor(connection, table, raw, columns);
      fieldColumns.put(raw, column);
      if (columns.add(column)) {
        added.add(column);
      }
    }

    ensureRowTableShape(connection, table, firstVisit, columns, added);

    checkLegacyCatalogRows(connection, table, sourceFile);
    return insertCatalogRow(connection, statements, row, sourceFile, parentType,
        parentId, ordinal, table, fieldColumns);
  }

  private long insertCatalogRow(
      Connection connection, Map<String, PreparedStatement> statements, Row row,
      String source, String parentType, long parentId, int ordinal, String table,
      LinkedHashMap<String, String> fields) throws SQLException {
    var columns = new ArrayList<>(List.of("src_file", "_parent_type", "_parent_row_id", "_ordinal"));
    columns.addAll(fields.values());
    String signature = table + "|" + String.join(",", columns);
    var insert = statements.get(signature);
    if (insert == null) {
      evictOldestStatements(statements);
      String sql = "INSERT INTO " + quote(table) + " ("
          + String.join(",", columns.stream().map(SdbImportRows::quote).toList())
          + ") VALUES (" + String.join(",", Collections.nCopies(columns.size(), "?"))
          + ") RETURNING row_id";
      insert = connection.prepareStatement(sql);
      statements.put(signature, insert);
    }

    insert.setString(1, source);
    insert.setString(2, parentType);
    insert.setString(3, String.valueOf(parentId));
    insert.setString(4, String.valueOf(ordinal));
    int index = 5;
    for (var entry : fields.entrySet()) {
      String normalized = SdbScalarOverrides.normalizeImportedValue(table, entry.getValue(),
          row.valueOf(entry.getKey()));
      insert.setString(index++, normalized);
    }
    try (var result = insert.executeQuery()) {
      if (!result.next()) {
        throw new SQLException("Catalog insert returned no row in " + table);
      }
      long id = result.getLong(1);
      rowCount.merge(table, 1, Integer::sum);
      return id;
    }
  }

  private static String quote(String identifier) {
    return "\"" + identifier.replace("\"", "\"\"") + "\"";
  }

  private static void ensureRowTableShape(
      Connection connection, String table, boolean firstVisit, LinkedHashSet<String> columns, List<String> added)
      throws SQLException {
    if (!firstVisit && added.isEmpty()) {
      return;
    }
    try (Statement ddl = connection.createStatement()) {
      if (firstVisit && !columns.contains("row_id")) {
        StringBuilder create =
            new StringBuilder(
                "CREATE TABLE IF NOT EXISTS "
                    + quote(table)
                    + " (row_id INTEGER PRIMARY KEY AUTOINCREMENT, src_file TEXT");

        for (String column : columns) {
          create.append(", ").append(quote(column)).append(" TEXT");
        }

        create.append(')');
        ddl.execute(create.toString());
      } else {
        for (String column : added) {
          ddl.execute(
              "ALTER TABLE " + quote(table) + " ADD COLUMN " + quote(column) + " TEXT");
        }
      }
    }
  }

  private static void evictOldestStatements(Map<String, PreparedStatement> statements)
      throws SQLException {
    SQLException closeFailure = null;
    var iterator = statements.entrySet().iterator();
    while (statements.size() >= MAX_CACHED_STATEMENTS && iterator.hasNext()) {
      var oldest = iterator.next();
      iterator.remove();
      closeFailure = closeEvictedStatement(oldest.getValue(), closeFailure);
    }
    if (closeFailure != null) {
      throw closeFailure;
    }
  }

  private static SQLException closeEvictedStatement(
      PreparedStatement statement, SQLException previous) {
    try {
      statement.close();
    } catch (SQLException ex) {
      if (previous == null) {
        return ex;
      }
      if (previous != ex) {
        previous.addSuppressed(ex);
      }
    }
    return previous;
  }

  private void checkLegacyCatalogRows(
      Connection connection,
      String table,
      String source)
      throws SQLException {
    String legacyKey = table + "|legacy-file-check|" + source;
    if (checkedLegacySources.contains(legacyKey)) {
      return;
    }
    try (PreparedStatement prior =
        connection.prepareStatement("SELECT 1 FROM " + quote(table) + " WHERE src_file=? LIMIT 1")) {
      prior.setString(1, source);
      try (ResultSet rows = prior.executeQuery()) {
        if (rows.next()) {
          throw new SQLException(
              "Catalog contains rows for this source without an import stamp; rebuild separately");
        }
      }
    }
    checkedLegacySources.add(legacyKey);
  }
}
