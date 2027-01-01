/* 【模块职责】将简体译文和可解析引用写入静态目录镜像。
 * 【上游入口与下游输出】Bootstrap 或 ServerEntry 触发 localizeAll，填 locale_text 和表中的本地化列。
 * 【线程模型与不变量】字典和工作表分阶段提交，不能把单表成功当全局一次事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成表验证缺译文、无匹配列及重复运行，只在自有静态库测试。
 */

package org.jfzr.data.sdb;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;
import org.jfzr.feature.WriteTxn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LocalizeImporter {
  private static final Logger log = LoggerFactory.getLogger(LocalizeImporter.class);
  private static final Pattern TEXT_HINT =
      Pattern.compile(
          ("(?i)(name|desc|title|description|tooltip|text|message|lines|content|nic"
              + "kname|word|notice|reason|header|balloon|speech|dialog|label)"));
  private static final Set<String> META =
      Set.of("row_id", "src_file", "_parent_type", "_parent_row_id", "_ordinal");
  public static final String LOCALE_TABLE = "locale_text";
  private final Database db;

  public LocalizeImporter(Database inputDb) {
    this.db = Objects.requireNonNull(inputDb, "database must not be null");
  }

  public Report localizeAll() {
    var translations = Locale.entries();
    if (translations.isEmpty()) {
      log.warn("中文本地化尚未载入，未对齐静态表");
      return new Report(0, 0, 0, 0);
    }
    long started = System.currentTimeMillis();
    int tablesFilled = 0;
    int columnsFilled = 0;
    long rowsFilled = 0;
    try (var connection = db.open()) {
      LocaleTextCatalog.write(connection, translations);
      for (String table : tableNames(connection)) {
        TableResult result = localizeAndCommit(table, translations);
        if (result.columns() > 0) {
          tablesFilled++;
          columnsFilled += result.columns();
          rowsFilled += result.rows();
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Unable to write or enumerate the static localization catalog", failure);
    }
    rowsFilled += localizeStatusDefs(translations);
    var report = new Report(tablesFilled, columnsFilled, rowsFilled, translations.size());
    log.info("中文对齐完成：{}（{} ms）", report, System.currentTimeMillis() - started);
    return report;
  }

  private static List<String> tableNames(Connection connection) throws SQLException {
    var candidates = new ArrayList<String>();
    String sql =
        "SELECT name FROM sqlite_master WHERE type='table'"
            + " AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\'"
            + " AND name NOT LIKE 'sdb\\_%' ESCAPE '\\'"
            + " AND name <> 'locale_text'"
            + " AND name <> 'character_status_def'"
            + " ORDER BY name";
    try (var statement = connection.createStatement(); var tables = statement.executeQuery(sql)) {
      while (tables.next()) {
        candidates.add(tables.getString(1));
      }
    }
    Set<String> mappedTables = loadMappedCatalogTables(connection);
    var names = new ArrayList<String>();
    for (String table : candidates) {
      if (isStaticCatalogTable(connection, table, mappedTables)) {
        names.add(table);
      }
    }
    return names;
  }

  private static Set<String> loadMappedCatalogTables(Connection connection) throws SQLException {
    if (!hasTable(connection, "sdb_source_field_map")) {
      return Set.of();
    }
    var mapped = new HashSet<String>();
    String sql = "SELECT DISTINCT table_name FROM sdb_source_field_map";
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        String tableName = rows.getString(1);
        if (tableName != null) {
          mapped.add(normalizeAscii(tableName));
        }
      }
    }
    return mapped;
  }

  private static boolean isStaticCatalogTable(
      Connection connection, String table, Set<String> mappedTables) throws SQLException {
    if (mappedTables.contains(normalizeAscii(table))) {
      return true;
    }
    List<String> columns = SdbRelationSql.columnsOf(connection, table);
    return SdbRelationSql.hasColumn(columns, "row_id")
        && SdbRelationSql.hasColumn(columns, "src_file");
  }

  private static String normalizeAscii(String text) {
    var out = new StringBuilder(text.length());
    for (int index = 0; index < text.length(); index++) {
      char ch = text.charAt(index);
      out.append(ch >= 'A' && ch <= 'Z' ? (char) (ch + ('a' - 'A')) : ch);
    }
    return out.toString();
  }

  private record TableResult(int columns, long rows) {}

  private TableResult localizeAndCommit(String table, Map<String, String> translations) {
    try (var connection = db.open(); var tx = new WriteTxn(connection)) {
      var result = localizeTable(connection, table, translations);
      tx.commit();
      return result;
    } catch (SQLException failure) {
      throw new IllegalStateException("Localization transaction failed for table " + table, failure);
    }
  }

  private TableResult localizeTable(Connection connection, String table, Map<String, String> translations)
      throws SQLException {
    var columns = new ArrayList<String>();
    try (var schema = connection.createStatement();
        var rows = schema.executeQuery("PRAGMA table_info(" + quote(table) + ")")) {
      while (rows.next()) {
        columns.add(rows.getString("name"));
      }
    }
    var plans = new ArrayList<Plan>();
    for (String column : columns) {
      if (META.contains(column)
          || SdbRelationSql.asciiEndsWith(column, "_cn")
          || !TEXT_HINT.matcher(column).find()) {
        continue;
      }
      var plan = findTranslationPlan(connection, table, column, translations);
      if (plan != null) {
        plans.add(plan);
      }
    }
    long rowsFilled = 0;
    for (var plan : plans) {
      rowsFilled += applyPlan(connection, plan, columns, translations);
    }
    if (!plans.isEmpty()) {
      log.info("  {} : {} 列 / {} 行", table, plans.size(), rowsFilled);
    }
    return new TableResult(plans.size(), rowsFilled);
  }

  private static Plan findTranslationPlan(
      Connection connection, String table, String column, Map<String, String> translations)
      throws SQLException {
    String source = quote(column);
    String sql = "SELECT DISTINCT " + source + " FROM " + quote(table)
        + " WHERE " + source + " IS NOT NULL AND " + source + " <> ''";
    boolean matched = false;
    boolean hasPipedValues = false;
    try (var query = connection.createStatement(); var values = query.executeQuery(sql)) {
      while (values.next()) {
        String key = values.getString(1);
        if (translations.get(key) != null) {
          matched = true;
        } else if (key.indexOf('|') >= 0 && resolve(key, translations) != null) {
          matched = true;
          hasPipedValues = true;
        }
      }
    }
    return matched ? new Plan(table, column, hasPipedValues) : null;
  }

  private long applyPlan(
      Connection connection, Plan plan, List<String> columns, Map<String, String> translations)
      throws SQLException {
    String table = quote(plan.table());
    String source = quote(plan.column());
    String name = plan.column() + "_cn";
    String translated = quote(name);
    try (var query = connection.createStatement()) {
      if (!SdbRelationSql.hasColumn(columns, name)) {
        query.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + translated + " TEXT");
        columns.add(name);
      }
      String direct = "UPDATE " + table + " SET " + translated
          + " = (SELECT zh FROM locale_text WHERE key=" + table + "." + source + ")"
          + " WHERE " + source + " IN (SELECT key FROM locale_text)";
      query.executeUpdate(direct);
      if (plan.hasPipedValues()) {
        fillPiped(connection, plan, translated, source, translations);
      }
      String count = "SELECT COUNT(*) FROM " + table + " WHERE "
          + translated + " IS NOT NULL AND " + translated + " <> ''";
      try (var result = query.executeQuery(count)) {
        return result.next() ? result.getLong(1) : 0;
      }
    }
  }

  private static void fillPiped(
      Connection connection,
      LocalizeImporter.Plan plan,
      String fillPipedKey,
      String inputFillPipedKey,
      Map<String, String> translations)
      throws SQLException {
    try (PreparedStatement statement =
            connection.prepareStatement(
                "UPDATE "
                    + quote(plan.table())
                    + " SET "
                    + fillPipedKey
                    + " = ? WHERE "
                    + inputFillPipedKey
                    + " = ?");
        Statement currentStatement = connection.createStatement();
        ResultSet currentRows =
            currentStatement.executeQuery(
                "SELECT "
                    + inputFillPipedKey
                    + " FROM "
                    + quote(plan.table())
                    + " WHERE "
                    + inputFillPipedKey
                    + " LIKE '%|%' AND "
                    + inputFillPipedKey
                    + " <> '' GROUP BY 1"); ) {
      int number = 0;

      while (currentRows.next()) {
        String currentText = currentRows.getString(1);
        if (translations.get(currentText) != null) {
          continue;
        }

        String currentResolve = resolve(currentText, translations);
        if (currentResolve == null) {
          continue;
        }
        statement.setString(1, currentResolve);
        statement.setString(2, currentText);
        statement.addBatch();
        if (++number % 2000 == 0) {
          statement.executeBatch();
        }
      }

      statement.executeBatch();
    }
  }

  private int localizeStatusDefs(Map<String, String> translations) {
    try (Connection connection = this.db.open()) {
      if (!hasTable(connection, "character_status_def")) {
        return 0;
      }
      var statusColumns = SdbRelationSql.columnsOf(connection, "character_status_def");
      if (!SdbRelationSql.hasColumn(statusColumns, "status_key")
          || !SdbRelationSql.hasColumn(statusColumns, "cn_name")) {
        log.warn("跳过 character_status_def 本地化：缺少 status_key 或 cn_name 列");
        return 0;
      }
      int number;
      try (var tx = new WriteTxn(connection)) {
        number = updateStatusDefsDirect(connection);
        number += this.localizeStatusDefsSnake(connection, translations);
        tx.commit();
      }
      if (number > 0) {
        log.info("  character_status_def.cn_name : {} \u884c", number);
      }
      return number;
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "Localization transaction failed for table character_status_def", failure);
    }
  }

  private static boolean hasTable(Connection connection, String table) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, table);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int updateStatusDefsDirect(Connection connection) throws SQLException {
    String sql =
        "UPDATE character_status_def SET cn_name = "
            + "(SELECT zh FROM locale_text WHERE key = 'UiAs.Enum.StatusType.StatusType.' || status_key) "
            + "WHERE (cn_name IS NULL OR cn_name = '') "
            + "AND status_key IS NOT NULL AND status_key <> '' "
            + "AND EXISTS (SELECT 1 FROM locale_text WHERE key = 'UiAs.Enum.StatusType.StatusType.' || status_key)";
    try (Statement statement = connection.createStatement()) {
      return statement.executeUpdate(sql);
    }
  }

  private int localizeStatusDefsSnake(Connection connection, Map<String, String> translations)
      throws SQLException {
    var keys = new ArrayList<String>();
    String missing =
        "SELECT status_key FROM character_status_def "
            + "WHERE (cn_name IS NULL OR cn_name = '') "
            + "AND status_key IS NOT NULL AND status_key <> ''";
    try (var query = connection.createStatement(); var rows = query.executeQuery(missing)) {
      while (rows.next()) {
        keys.add(rows.getString(1));
      }
    }
    int updates = 0;
    String sql = "UPDATE character_status_def SET cn_name = ? WHERE status_key = ?";
    try (var update = connection.prepareStatement(sql)) {
      for (String key : keys) {
        String snakeKey = toSnake(key);
        if (snakeKey.isEmpty()) {
          continue;
        }
        String translated = translations.get("UiAs.Enum.StatusType.StatusType." + snakeKey);
        if (translated == null) {
          continue;
        }
        update.setString(1, translated);
        update.setString(2, key);
        update.addBatch();
        if (++updates % 500 == 0) {
          update.executeBatch();
        }
      }
      update.executeBatch();
    }
    return updates;
  }

  private static String toSnake(String toSnakeKey) {
    if (toSnakeKey == null || toSnakeKey.isBlank()) {
      return "";
    }
    StringBuilder textBuilder = new StringBuilder(toSnakeKey.length() + 4);

    for (int index = 0; index < toSnakeKey.length(); index++) {
      char character = toSnakeKey.charAt(index);
      if (Character.isUpperCase(character)
          && index > 0
          && Character.isLowerCase(toSnakeKey.charAt(index - 1))) {
        textBuilder.append('_');
      }

      textBuilder.append(Character.toUpperCase(character));
    }

    return textBuilder.toString();
  }

  private static String resolve(String key, Map<String, String> translations) {
    if (key == null || key.isEmpty()) {
      return null;
    }
    String direct = translations.get(key);
    if (direct != null || key.indexOf('|') < 0) {
      return direct;
    }
    var translated = new java.util.StringJoiner("|");
    for (String part : key.split("\\|", -1)) {
      String value = part.isEmpty() ? "" : translations.get(part);
      if (value == null) {
        return null;
      }
      translated.add(value);
    }
    return translated.toString();
  }

  private static String quote(String quoteKey) {
    return "\"" + quoteKey.replace("\"", "\"\"") + "\"";
  }

  private record Plan(String table, String column, boolean hasPipedValues) {}

  public static record Report(int tables, int columns, long rowsFilled, int localeEntries) {
    @Override
    public String toString() {
      return this.tables
          + " \u8868 / "
          + this.columns
          + " \u5217 / "
          + this.rowsFilled
          + " \u884c\uff08\u672c\u5730\u5316 "
          + this.localeEntries
          + " \u6761\uff09";
    }
  }
}
