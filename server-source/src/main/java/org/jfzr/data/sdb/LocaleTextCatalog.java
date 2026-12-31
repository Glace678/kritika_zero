/* 【模块职责】从原始简体中文词典生成 SQLite locale_text，供启动迁移和完整本地化共用。
 * 【上下游】正常启动仅在已有静态目录缺少本地化表时补建；显式本地化仍按原规则覆盖词条。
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
      if (hasCatalog(connection)) {
        return;
      }
      var translations = Locale.loadEntries(resourceRoot);
      if (translations.isEmpty()) {
        var source = Path.of(resourceRoot, "Common", "Database", "FontConfig_zh-Hans.txt");
        throw new IllegalStateException("Cannot create locale_text without original translations: " + source);
      }
      try (var tx = new WriteTxn(connection)) {
        // A concurrent cold start may have already installed the table while we read the file.
        if (!hasCatalog(connection)) {
          writeRows(connection, translations);
        }
        tx.commit();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize the static localization catalog", failure);
    }
  }

  private static boolean hasCatalog(Connection connection) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='locale_text'";
    boolean exists;
    try (var check = connection.prepareStatement(sql); var row = check.executeQuery()) {
      exists = row.next();
    }
    if (!exists) {
      return false;
    }
    validateExistingCatalogSchema(connection);
    return true;
  }

  private static void validateExistingCatalogSchema(Connection connection) throws SQLException {
    boolean hasKey = false;
    boolean hasZh = false;
    boolean keyIsPk = false;
    int pkCount = 0;
    try (var stmt = connection.createStatement();
        var rows = stmt.executeQuery("PRAGMA table_info(locale_text)")) {
      while (rows.next()) {
        String name = rows.getString("name");
        int pk = rows.getInt("pk");
        if ("key".equalsIgnoreCase(name)) {
          hasKey = true;
          keyIsPk = pk == 1;
        } else if ("zh".equalsIgnoreCase(name)) {
          hasZh = true;
        }
        if (pk > 0) {
          pkCount++;
        }
      }
    }
    if (!hasKey || !hasZh) {
      throw new IllegalStateException(
          "Corrupted locale_text schema: missing required columns key/zh");
    }
    if (pkCount == 1 && keyIsPk) {
      return;
    }
    if (!hasSingleColumnUniqueIndexOnKey(connection)) {
      throw new IllegalStateException(
          "Corrupted locale_text schema: missing PRIMARY KEY or single-column UNIQUE constraint on key; "
              + "recreate locale_text(key TEXT PRIMARY KEY, zh TEXT) or add a UNIQUE index on (key)");
    }
  }

  private static boolean hasSingleColumnUniqueIndexOnKey(Connection connection)
      throws SQLException {
    try (var stmt = connection.createStatement();
        var indexes = stmt.executeQuery("PRAGMA index_list(locale_text)")) {
      while (indexes.next()) {
        if (indexes.getInt("unique") == 1
            && indexes.getInt("partial") == 0
            && isSingleKeyIndex(connection, indexes.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean isSingleKeyIndex(Connection connection, String indexName)
      throws SQLException {
    if (indexName == null || indexName.isEmpty()) {
      return false;
    }
    int columnCount = 0;
    boolean keyMatched = false;
    String sql = "PRAGMA index_info(" + SdbRelationSql.quote(indexName) + ")";
    try (var stmt = connection.createStatement(); var columns = stmt.executeQuery(sql)) {
      while (columns.next()) {
        columnCount++;
        int cid = columns.getInt("cid");
        String name = columns.getString("name");
        if (cid >= 0 && "key".equalsIgnoreCase(name)) {
          keyMatched = true;
        }
      }
    }
    return columnCount == 1 && keyMatched;
  }

  static void write(Connection connection, Map<String, String> translations) throws SQLException {
    try (var tx = new WriteTxn(connection)) {
      writeRows(connection, translations);
      tx.commit();
    }
  }

  private static void writeRows(Connection connection, Map<String, String> translations) throws SQLException {
    hasCatalog(connection);
    try (var schema = connection.createStatement()) {
      schema.executeUpdate(CREATE);
    }
    insertTranslations(connection, translations);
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
}
