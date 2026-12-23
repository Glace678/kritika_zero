/* 【模块职责】从原始简体中文词典生成 SQLite locale_text，供启动迁移和完整本地化共用。
 * 【上下游】正常启动仅在已有静态目录缺少本地化表时补建；显式本地化仍按原规则覆盖词条。
 * 【事务】建表和所有词条一次提交；已有表原样保留，不覆盖管理员修改或编造译文。
 * 【验证】使用独立原始词典、新空表与已有定制表验证冷、热两条路径。
 */
package org.jfzr.data.sdb;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;

public final class LocaleTextCatalog {
  private static final String CREATE =
      "CREATE TABLE IF NOT EXISTS locale_text (key TEXT PRIMARY KEY, zh TEXT)";
  private static final String UPSERT =
      "INSERT INTO locale_text(key, zh) VALUES (?, ?) "
          + "ON CONFLICT(key) DO UPDATE SET zh=excluded.zh";

  private LocaleTextCatalog() {}

  public static void ensurePresent(Database database, String resourceRoot) {
    try (var connection = database.open()) {
      try (var query = connection.prepareStatement(
              "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='locale_text'");
          var row = query.executeQuery()) {
        if (row.next()) {
          return;
        }
      }
      Locale.load(resourceRoot);
      if (!Locale.isLoaded() || Locale.entries().isEmpty()) {
        var source = Path.of(resourceRoot, "Common", "Database", "FontConfig_zh-Hans.txt");
        throw new IllegalStateException("Cannot create locale_text without original translations: " + source);
      }
      write(connection);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize the static localization catalog", failure);
    }
  }

  static void write(Connection connection) throws SQLException {
    connection.setAutoCommit(false);
    try (var schema = connection.createStatement()) {
      schema.executeUpdate(CREATE);
      insertTranslations(connection);
      connection.commit();
    } catch (SQLException failure) {
      connection.rollback();
      throw failure;
    }
  }

  private static void insertTranslations(Connection connection) throws SQLException {
    try (var upsert = connection.prepareStatement(UPSERT)) {
      int queued = 0;
      for (var translation : Locale.entries().entrySet()) {
        upsert.setString(1, translation.getKey());
        upsert.setString(2, translation.getValue());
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
