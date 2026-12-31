/* 【模块职责】从原始简体中文词典生成 SQLite locale_text，供启动迁移和完整本地化共用。
 * 【上下游】正常启动补齐缺失或空的本地化目录；非空目录只读，显式本地化仍按原规则覆盖词条。
 * 【事务】建表和所有词条一次提交；已有表原样保留，不覆盖管理员修改或编造译文。
 * 【验证】使用独立原始词典、新空表与已有定制表验证冷、热两条路径。
 */
package org.jfzr.data.sdb;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;
import org.jfzr.feature.WriteTxn;

public final class LocaleTextCatalog {
  private static final String CREATE =
      "CREATE TABLE IF NOT EXISTS locale_text (key TEXT PRIMARY KEY, zh TEXT)";
  private static final String UPSERT =
      "INSERT INTO locale_text(key, zh) VALUES (?, ?) "
          + "ON CONFLICT(key) DO UPDATE SET zh=excluded.zh";

  private LocaleTextCatalog() {}

  public static void ensurePresent(Database database, String resourceRoot) {
    if (database == null) {
      throw new IllegalArgumentException("database must not be null");
    }
    if (resourceRoot == null || resourceRoot.isBlank()) {
      throw new IllegalArgumentException("resourceRoot must not be null or blank");
    }
    try (var connection = database.open()) {
      if (hasTranslations(connection)) {
        return;
      }
      var translations = Locale.loadEntries(resourceRoot);
      if (translations.isEmpty()) {
        var source = Path.of(resourceRoot, "Common", "Database", "FontConfig_zh-Hans.txt");
        throw new IllegalStateException("Cannot create locale_text without original translations: " + source);
      }
      try (var tx = new WriteTxn(connection)) {
        // Another initializer may have inserted the first translations while we read the source.
        if (!hasTranslations(connection)) {
          writeRows(connection, translations);
        }
        tx.commit();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize the static localization catalog", failure);
    }
  }

  private static boolean hasTranslations(Connection connection) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='locale_text'";
    try (var check = connection.prepareStatement(sql); var rows = check.executeQuery()) {
      if (!rows.next()) {
        return false;
      }
    }
    var columns = SdbRelationSql.columnsOf(connection, "locale_text");
    if (!SdbRelationSql.hasColumn(columns, "key") || !SdbRelationSql.hasColumn(columns, "zh")) {
      throw new IllegalStateException(
          "Corrupted locale_text schema: missing required columns key/zh");
    }
    try (var query = connection.createStatement();
        var rows = query.executeQuery("SELECT 1 FROM locale_text LIMIT 1")) {
      return rows.next();
    }
  }

  static void write(Connection connection, Map<String, String> translations) throws SQLException {
    try (var tx = new WriteTxn(connection)) {
      writeRows(connection, translations);
      tx.commit();
    }
  }

  private static void writeRows(Connection connection, Map<String, String> translations) throws SQLException {
    try (var schema = connection.createStatement()) {
      schema.executeUpdate(CREATE);
    }
    insertTranslations(connection, translations);
    verifyTranslations(connection, translations);
  }

  private static void insertTranslations(Connection connection, Map<String, String> translations)
      throws SQLException {
    if (translations == null || translations.isEmpty()) {
      return;
    }
    try (var upsert = connection.prepareStatement(UPSERT)) {
      int queued = 0;
      for (var translation : translations.entrySet()) {
        String key = translation.getKey();
        String value = translation.getValue();
        if (key == null || key.isBlank() || value == null) {
          continue;
        }
        upsert.setString(1, key);
        upsert.setString(2, value);
        upsert.addBatch();
        if (++queued == 20_000) {
          upsert.executeBatch();
          queued = 0;
        }
      }
      if (queued != 0) {
        upsert.executeBatch();
      }
    }
  }

  private static void verifyTranslations(Connection connection, Map<String, String> translations)
      throws SQLException {
    int matched = 0;
    try (var query = connection.createStatement();
        var rows = query.executeQuery("SELECT key, zh FROM locale_text")) {
      while (rows.next()) {
        String key = rows.getString(1);
        String expected = translations.get(key);
        if (expected == null) {
          continue;
        }
        if (!expected.equals(rows.getString(2))) {
          throw new SQLException("Stored localization text differs for " + key);
        }
        matched++;
      }
    }
    if (matched != translations.size()) {
      throw new SQLException("Incomplete localization catalog: " + matched + "/" + translations.size());
    }
  }
}
