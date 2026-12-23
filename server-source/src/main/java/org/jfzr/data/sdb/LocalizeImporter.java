/* 【模块职责】将简体译文和可解析引用写入静态目录镜像。
 * 【上游入口与下游输出】Bootstrap 或 ServerEntry 触发 localizeAll，填 locale_text 和表中的本地化列。
 * 【线程模型与不变量】字典和工作表分阶段提交，不能把单表成功当全局一次事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成表验证缺译文、无匹配列及重复运行，只在自有静态库测试。
 */

package org.jfzr.data.sdb;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map.Entry;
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

  public LocalizeImporter.Report localizeAll() {
    if (!Locale.isLoaded()) {
      log.warn(
          "\u4e2d\u6587\u672c\u5730\u5316\u672a\u8f7d\u5165 \u2014\u2014 \u8df3\u8fc7\u4e2d\u6587\u5bf9\u9f50");
      return new LocalizeImporter.Report(0, 0, 0L, 0);
    } else {
      LocalizeImporter.Report report = localizeAvailableTables();
      return report;
    }
  }

  private LocalizeImporter.Report localizeAvailableTables() {
    long currentTimeMillis = System.currentTimeMillis();
    int[] numbers = new int[] {0, 0};
    long[] ids = new long[] {0L};
    ArrayList entries = new ArrayList();

    try (Connection connection = this.db.open()) {
      this.storeLocaleTable(connection);

      try (Statement statement = connection.createStatement();
          ResultSet currentRows =
              statement.executeQuery(
                  "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name"); ) {
        while (currentRows.next()) {
          entries.add(currentRows.getString(1));
        }
      }

      for (String currentText : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
        try (Connection currentConnection = this.db.open()) {
          currentConnection.setAutoCommit(false);
          String currentLocalizeTable = this.localizeTable(currentConnection, currentText);
          currentConnection.commit();
          if (currentLocalizeTable != null) {
            numbers[0]++;
            int number =
                Integer.parseInt(
                    currentLocalizeTable.substring(currentLocalizeTable.lastIndexOf(35) + 1));
            numbers[1] += number;
            ids[0] +=
                Long.parseLong(currentLocalizeTable.substring(0, currentLocalizeTable.indexOf(35)));
          }
        } catch (Exception failure) {
          log.debug(
              "\u4e2d\u6587\u5bf9\u9f50 {} \u5931\u8d25: {}", currentText, failure.toString());
        }
      }
    } catch (Exception currentFailure) {
      log.error("\u4e2d\u6587\u5bf9\u9f50\u5931\u8d25: {}", currentFailure.toString());
    }

    int currentLocalizeStatusDefs = this.localizeStatusDefs();
    LocalizeImporter.Report report =
        new LocalizeImporter.Report(
            numbers[0], numbers[1], ids[0] + (long) currentLocalizeStatusDefs, Locale.size());
    log.info(
        "\u4e2d\u6587\u5bf9\u9f50\u5b8c\u6210\uff1a{}\uff08{} ms\uff09",
        report,
        System.currentTimeMillis() - currentTimeMillis);
    return report;
  }

  private void storeLocaleTable(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement()) {
      statement.executeUpdate(
          "CREATE TABLE IF NOT EXISTS locale_text (key TEXT PRIMARY KEY, zh TEXT)");
    }

    connection.setAutoCommit(false);

    try (PreparedStatement insertLocaleText =
        connection.prepareStatement(
            "INSERT INTO locale_text(key, zh) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET zh=excluded.zh")) {
      int number = 0;

      for (Entry entry : Locale.entries().entrySet()) {
        insertLocaleText.setString(1, (String) entry.getKey());
        insertLocaleText.setString(2, (String) entry.getValue());
        insertLocaleText.addBatch();
        if (++number % 20000 == 0) {
          insertLocaleText.executeBatch();
        }
      }

      insertLocaleText.executeBatch();
    }

    connection.commit();
  }

  private String localizeTable(Connection connection, String localizeTableKey) throws Exception {
    ArrayList entries = new ArrayList();

    try (Statement statement = connection.createStatement();
        ResultSet currentRows =
            statement.executeQuery("PRAGMA table_info(" + quote(localizeTableKey) + ")"); ) {
      while (currentRows.next()) {
        entries.add(currentRows.getString("name"));
      }
    }

    if (entries.isEmpty()) {
      return null;
    }

    ArrayList currentEntries = new ArrayList();
    Iterator iterator = entries.iterator();

    while (true) {
      String currentText;

      LinkedHashMap orderedLookup;
      while (true) {
        if (!iterator.hasNext()) {
          if (currentEntries.isEmpty()) {
            return null;
          }

          long localIdentifier =
              countLocalizationMatches(currentEntries, entries, connection, localizeTableKey);

          log.info(
              "  {} : {} \u5217 / {} \u884c",
              new Object[] {pad(localizeTableKey), currentEntries.size(), localIdentifier});
          return localIdentifier + "#" + currentEntries.size();
        }

        currentText = (String) iterator.next();
        if (!(!META.contains(currentText)
            && !currentText.endsWith("_cn")
            && TEXT_HINT.matcher(currentText).find())) {
          continue;
        }

        orderedLookup = new LinkedHashMap();

        try (Statement statement3 = connection.createStatement();
            ResultSet rows2 =
                statement3.executeQuery(
                    "SELECT "
                        + quote(currentText)
                        + " AS v, COUNT(*) AS n FROM "
                        + quote(localizeTableKey)
                        + " WHERE "
                        + quote(currentText)
                        + " IS NOT NULL AND "
                        + quote(currentText)
                        + " <> '' GROUP BY 1"); ) {
          while (rows2.next()) {
            orderedLookup.put(rows2.getString(1), rows2.getLong(2));
          }
          break;
        } catch (java.sql.SQLException unavailableColumn) {
          log.debug("Skipping unavailable localization column {}.{}", localizeTableKey, currentText,
              unavailableColumn);
        }
      }

      LocalizeImporter.Plan plan = localizationPlan(localizeTableKey, currentText, orderedLookup);
      if (plan != null) {
        currentEntries.add(plan);
      }
    }
  }

  private long countLocalizationMatches(
      ArrayList currentEntries, ArrayList entries, Connection connection, String localizeTableKey)
      throws Exception {
    int currentNumber = 0;

    for (LocalizeImporter.Plan plan :
        (java.lang.Iterable<LocalizeImporter.Plan>) (java.lang.Iterable<?>) (currentEntries)) {
      String localText = plan.column() + "_cn";
      if (!entries.contains(localText)) {
        try (Statement currentStatement = connection.createStatement()) {
          currentStatement.executeUpdate(
              "ALTER TABLE "
                  + quote(localizeTableKey)
                  + " ADD COLUMN "
                  + quote(localText)
                  + " TEXT");
          currentNumber++;
        } catch (Exception failure) {
          log.debug(
              "\u52a0\u5217 {}.{} \u5931\u8d25: {}",
              new Object[] {localizeTableKey, localText, failure.toString()});
        }
      }
    }

    long localIdentifier = 0L;

    for (LocalizeImporter.Plan currentPlan :
        (java.lang.Iterable<LocalizeImporter.Plan>) (java.lang.Iterable<?>) (currentEntries)) {
      String currentQuote = quote(currentPlan.column() + "_cn");
      String localQuote = quote(currentPlan.column());
      String text2 =
          "UPDATE "
              + quote(localizeTableKey)
              + " SET "
              + currentQuote
              + " = (SELECT m.zh FROM locale_text m WHERE m.key = "
              + quote(localizeTableKey)
              + "."
              + localQuote
              + ") WHERE "
              + localQuote
              + " IN (SELECT key FROM locale_text)";

      try (Statement localStatement = connection.createStatement()) {
        localStatement.executeUpdate(text2);
      }

      if (currentPlan.pipeValues() > 0) {
        this.fillPiped(connection, currentPlan, currentQuote, localQuote);
      }

      try (Statement statement2 = connection.createStatement();
          ResultSet localRows =
              statement2.executeQuery(
                  "SELECT COUNT(*) FROM "
                      + quote(localizeTableKey)
                      + " WHERE "
                      + currentQuote
                      + " IS NOT NULL AND "
                      + currentQuote
                      + " <> ''"); ) {
        localIdentifier += localRows.next() ? localRows.getLong(1) : 0L;
      }
    }
    return localIdentifier;
  }

  private void fillPiped(
      Connection connection,
      LocalizeImporter.Plan plan,
      String fillPipedKey,
      String inputFillPipedKey)
      throws Exception {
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
        if (!(Locale.zh(currentText) == null)) {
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

    try (Connection currentConnection = this.db.open();
        Statement currentStatement = currentConnection.createStatement(); ) {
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
      ArrayList entries = new ArrayList();

      while (currentRows.next()) {
        entries.add(currentRows.getString(1));
      }

      try (PreparedStatement updateCharacterStatusDef =
          connection.prepareStatement(
              "UPDATE character_status_def SET cn_name = ? WHERE status_key = ?")) {
        int currentNumber = 0;

        for (String currentText : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
          String localText = Locale.zh("UiAs.Enum.StatusType.StatusType." + toSnake(currentText));
          if (!(localText != null)) {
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

  private static String resolve(String resolveKey) {
    if (!(resolveKey != null && !resolveKey.isEmpty())) {
      return null;
    }

    String currentText = Locale.zh(resolveKey);
    if (currentText != null) {
      return currentText;
    } else if (resolveKey.indexOf(124) < 0) {
      return null;
    } else {
      StringBuilder textBuilder = null;
      int number = 0;

      for (int index = 0; index <= resolveKey.length(); index++) {
        if (index >= resolveKey.length() || resolveKey.charAt(index) == '|') {
          String localText = resolveKey.substring(number, index);
          number = index + 1;
          String isEmpty = localText.isEmpty() ? "" : Locale.zh(localText);
          if (isEmpty == null) {
            return null;
          }

          if (textBuilder == null) {
            textBuilder = new StringBuilder(resolveKey.length());
          } else {
            textBuilder.append('|');
          }

          textBuilder.append(isEmpty);
        }
      }

      return textBuilder == null ? null : textBuilder.toString();
    }
  }

  private static String quote(String quoteKey) {
    return "\"" + quoteKey.replace("\"", "\"\"") + "\"";
  }

  private static String pad(String padKey) {
    return padKey.length() >= 30 ? padKey : padKey + " ".repeat(30 - padKey.length());
  }

  private static record Plan(
      String table, String column, long rows, long hitRows, int pipeValues) {}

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

  private static LocalizeImporter.Plan localizationPlan(
      String localizeTableKey, String currentText, LinkedHashMap orderedLookup) {
    long identifier = 0L;
    long currentIdentifier = 0L;
    int number = 0;
    for (Entry entry :
        (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (orderedLookup.entrySet())) {
      identifier += (Long) entry.getValue();
      String currentResolve = resolve((String) entry.getKey());
      if (!(currentResolve != null)) {
        continue;
      }

      currentIdentifier += (Long) entry.getValue();
      if (Locale.zh((String) entry.getKey()) == null) {
        number++;
      }
    }
    if (currentIdentifier <= 0L) {
      return null;
    }
    return new LocalizeImporter.Plan(
        localizeTableKey, currentText, identifier, currentIdentifier, number);
  }
}
