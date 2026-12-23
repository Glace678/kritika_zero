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
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;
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
    this.db = inputDb;
  }

  public Report localizeAll() {
    if (!Locale.isLoaded()) {
      log.warn("中文本地化尚未载入，未对齐静态表");
      return new Report(0, 0, 0, 0);
    }
    long started = System.currentTimeMillis();
    int tablesFilled = 0;
    int columnsFilled = 0;
    long rowsFilled = 0;
    try (var connection = db.open()) {
      LocaleTextCatalog.write(connection);
      for (String table : tableNames(connection)) {
        TableResult result = localizeAndCommit(table);
        if (result.columns() > 0) {
          tablesFilled++;
          columnsFilled += result.columns();
          rowsFilled += result.rows();
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Unable to write or enumerate the static localization catalog", failure);
    }
    var report = new Report(tablesFilled, columnsFilled, rowsFilled + localizeStatusDefs(), Locale.size());
    log.info("中文对齐完成：{}（{} ms）", report, System.currentTimeMillis() - started);
    return report;
  }

  private static List<String> tableNames(Connection connection) throws SQLException {
    var names = new ArrayList<String>();
    String sql = "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name";
    try (var statement = connection.createStatement(); var tables = statement.executeQuery(sql)) {
      while (tables.next()) {
        names.add(tables.getString(1));
      }
    }
    return names;
  }

  private record TableResult(int columns, long rows) {}

  private TableResult localizeAndCommit(String table) {
    try (var connection = db.open()) {
      connection.setAutoCommit(false);
      try {
        var result = localizeTable(connection, table);
        connection.commit();
        return result;
      } catch (SQLException | RuntimeException failure) {
        connection.rollback();
        throw failure;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Localization transaction failed for table " + table, failure);
    }
  }

  private TableResult localizeTable(Connection connection, String table) throws SQLException {
    var columns = new ArrayList<String>();
    try (var schema = connection.createStatement();
        var rows = schema.executeQuery("PRAGMA table_info(" + quote(table) + ")")) {
      while (rows.next()) {
        columns.add(rows.getString("name"));
      }
    }
    var plans = new ArrayList<Plan>();
    for (String column : columns) {
      if (META.contains(column) || column.endsWith("_cn") || !TEXT_HINT.matcher(column).find()) {
        continue;
      }
      var plan = findTranslationPlan(connection, table, column);
      if (plan != null) {
        plans.add(plan);
      }
    }
    long rowsFilled = 0;
    for (var plan : plans) {
      rowsFilled += applyPlan(connection, plan, columns);
    }
    if (!plans.isEmpty()) {
      log.info("  {} : {} 列 / {} 行", table, plans.size(), rowsFilled);
    }
    return new TableResult(plans.size(), rowsFilled);
  }

  private static Plan findTranslationPlan(Connection connection, String table, String column)
      throws SQLException {
    String source = quote(column);
    String sql = "SELECT DISTINCT " + source + " FROM " + quote(table)
        + " WHERE " + source + " IS NOT NULL AND " + source + " <> ''";
    boolean matched = false;
    boolean hasPipedValues = false;
    try (var query = connection.createStatement(); var values = query.executeQuery(sql)) {
      while (values.next()) {
        String key = values.getString(1);
        if (Locale.zh(key) != null) {
          matched = true;
        } else if (key.indexOf('|') >= 0 && resolve(key) != null) {
          matched = true;
          hasPipedValues = true;
        }
      }
    }
    return matched ? new Plan(table, column, hasPipedValues) : null;
  }

  private long applyPlan(Connection connection, Plan plan, List<String> columns)
      throws SQLException {
    String table = quote(plan.table());
    String source = quote(plan.column());
    String name = plan.column() + "_cn";
    String translated = quote(name);
    try (var query = connection.createStatement()) {
      if (!columns.contains(name)) {
        query.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + translated + " TEXT");
      }
      String direct = "UPDATE " + table + " SET " + translated
          + " = (SELECT zh FROM locale_text WHERE key=" + table + "." + source + ")"
          + " WHERE " + source + " IN (SELECT key FROM locale_text)";
      query.executeUpdate(direct);
      if (plan.hasPipedValues()) {
        fillPiped(connection, plan, translated, source);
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
      String inputFillPipedKey)
      throws SQLException {
    try (PreparedStatement statement =
            connection.prepareStatement(
                "UPDATE "
                    + quote(plan.table())
                    + " SET "
                    + fillPipedKey
                    + " = ? WHERE "
                    + inputFillPipedKey
                    + " = ? AND "
                    + fillPipedKey
                    + " IS NULL");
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
        if (Locale.zh(currentText) != null) {
          continue;
        }

        String currentResolve = resolve(currentText);
        if (currentResolve != null) {
          statement.setString(1, currentResolve);
          statement.setString(2, currentText);
          statement.addBatch();
          if (++number % 2000 == 0) {
            statement.executeBatch();
          }
        }
      }

      statement.executeBatch();
    }
  }

  private int localizeStatusDefs() {
    int number = 0;
    String currentText =
        "UPDATE character_status_def SET cn_name =  (SELECT zh FROM locale_text WHERE key = 'UiAs.Enum.StatusType.StatusType.' || status_key) WHERE (cn_name IS NULL OR cn_name = '') AND EXISTS (SELECT 1 FROM locale_text  WHERE key = 'UiAs.Enum.StatusType.StatusType.' || status_key)";

    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {
      number = statement.executeUpdate(currentText);
    } catch (Exception failure) {
      log.warn("\u5c5e\u6027\u4e2d\u6587\u540d\u8865\u9f50\u5931\u8d25: {}", failure.toString());
      return 0;
    }

    try (Connection currentConnection = db.open()) {
      number += this.localizeStatusDefsSnake(currentConnection);
    } catch (Exception currentFailure) {
      log.warn(
          "\u5c5e\u6027\u4e2d\u6587\u540d(SNAKE)\u8865\u9f50\u5931\u8d25: {}",
          currentFailure.toString());
    }

    if (number > 0) {
      log.info("  character_status_def.cn_name : {} \u884c", number);
    }

    return number;
  }

  private int localizeStatusDefsSnake(Connection connection) throws Exception {
    int number = 0;

    try (Statement statement = connection.createStatement();
        ResultSet currentRows =
            statement.executeQuery(
                "SELECT status_key FROM character_status_def WHERE cn_name IS NULL OR cn_name = ''"); ) {
      var entries = new ArrayList<String>();

      while (currentRows.next()) {
        entries.add(currentRows.getString(1));
      }

      try (PreparedStatement updateCharacterStatusDef =
          connection.prepareStatement(
              "UPDATE character_status_def SET cn_name = ? WHERE status_key = ?")) {
        int currentNumber = 0;

        for (String currentText : entries) {
          String localText = Locale.zh("UiAs.Enum.StatusType.StatusType." + toSnake(currentText));
          if (localText == null) {
            continue;
          }

          updateCharacterStatusDef.setString(1, localText);
          updateCharacterStatusDef.setString(2, currentText);
          updateCharacterStatusDef.addBatch();
          if (++currentNumber % 500 == 0) {
            updateCharacterStatusDef.executeBatch();
          }

          number++;
        }

        updateCharacterStatusDef.executeBatch();
      }
    }

    return number;
  }

  private static String toSnake(String toSnakeKey) {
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

  private static String resolve(String key) {
    if (key == null || key.isEmpty()) {
      return null;
    }
    String direct = Locale.zh(key);
    if (direct != null || key.indexOf('|') < 0) {
      return direct;
    }
    var translated = new java.util.StringJoiner("|");
    for (String part : key.split("\\|", -1)) {
      String value = part.isEmpty() ? "" : Locale.zh(part);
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
