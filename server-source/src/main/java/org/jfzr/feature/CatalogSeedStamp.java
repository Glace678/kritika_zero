// 【模块职责】识别原版商城目录原件以及已落库的目录版本。
// 【上游入口与下游输出】由 FeatureSchema 在同一数据库事务中检查、移除或记录状态。
// 【线程模型与不变量】只读来源和确定的目录字段；卖出数量不使目录缓存失效。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改来源范围或版本前跑双次迁移与失效验证，不改变公开表结构。
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.jfzr.data.Database;

final class CatalogSeedStamp {
  // Bump on any change to the catalog seed rules or their source-column dependencies.
  private static final String VERSION = "1";
  private static final String MARKER = "feature_schema_seed_version";
  private static final String SOURCES = "feature_schema_seed_source_sha256";
  private static final List<String> TABLES =
      List.of("ItemInfo", "CashOptionTable", "cash_product", "cash_shop_category");
  private static final List<String> VERBS = List.of("INSERT", "UPDATE", "DELETE");
  // sold_count is intentionally excluded: sales do not change any seeded catalog field.
  private static final String CATALOG_COLUMNS =
      "id,product_id,source,cash_option_id,item_row_id,item_id,"
          + "category,sub_category,price_point,on_shelf,purchase_limit,featured,memo,sort,category_id,"
          + "product_name,oid_product,discount_price,is_cash_usable,is_kpoint_usable,"
          + "product_type,product_tag,is_new,"
          + "sale_period_start,sale_period_end";

  static String sourceDigest(String root) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    if (root != null && !root.isBlank()) {
      Path db = Path.of(root).resolve("Common/Database");
      var paths = catalogFiles(db);
      paths.sort(Comparator.comparing(inputPath -> portable(db.relativize(inputPath))));
      for (Path source : paths) {
        field(digest, portable(db.relativize(source)));
        field(digest, Long.toString(Files.size(source)));
        field(digest, Long.toString(Files.getLastModifiedTime(source).toMillis()));
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static ArrayList<Path> catalogFiles(Path database) throws Exception {
    var files = new ArrayList<Path>();
    if (!Files.isDirectory(database)) {
      return files;
    }
    try (var children = Files.list(database)) {
      children.filter(Files::isRegularFile).filter(CatalogSeedStamp::catalogSource).forEach(files::add);
    }
    for (String name : List.of("Item", "CashOption", "CashOptionTable")) {
      Path child = database.resolve(name);
      if (Files.isDirectory(child)) {
        collectXml(child, files);
      }
    }
    return files;
  }

  private static void collectXml(Path directory, List<Path> files) throws Exception {
    try (var children = Files.walk(directory)) {
      children.filter(Files::isRegularFile)
          .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml"))
          .forEach(files::add);
    }
  }

  private static String portable(Path relative) {
    return relative.toString().replace(java.io.File.separatorChar, '/');
  }

  private static boolean catalogSource(Path source) {
    String name = source.getFileName().toString().toLowerCase(Locale.ROOT);
    return name.equals("dblist.xml")
        || name.startsWith("fontconfig") && name.endsWith(".txt")
        || name.endsWith(".xml") && (name.startsWith("cash") || name.startsWith("item"));
  }

  private static void field(MessageDigest digest, String value) {
    if (value == null) {
      digest.update((byte) 0);
      return;
    }
    digest.update((byte) 1);
    byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
    int n = utf8.length;
    for (int shift = 24; shift >= 0; shift -= 8) {
      digest.update((byte) (n >>> shift));
    }
    digest.update(utf8);
  }

  private static String catalogDigest(Connection connection) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    try (var statement = connection.createStatement()) {
      rows(digest, statement, "SELECT " + CATALOG_COLUMNS + " FROM cash_product ORDER BY id");
      boolean categoryTable;
      try (var currentRows =
          statement.executeQuery(
              "SELECT 1 FROM sqlite_master WHERE type='table' AND name='cash_shop_category'")) {
        categoryTable = currentRows.next();
      }
      if (categoryTable) {
        rows(digest, statement, "SELECT id,name FROM cash_shop_category ORDER BY id");
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void rows(MessageDigest digest, Statement statement, String sql)
      throws Exception {
    field(digest, sql);
    try (var rows = statement.executeQuery(sql)) {
      int columns = rows.getMetaData().getColumnCount();
      while (rows.next()) {
        for (int i = 1; i <= columns; i++) {
          field(digest, rows.getString(i));
        }
      }
    }
  }

  private static boolean triggerExists(PreparedStatement findSqliteMaster, String name)
      throws Exception {
    findSqliteMaster.setString(1, name);
    try (var rows = findSqliteMaster.executeQuery()) {
      return rows.next();
    }
  }

  private static boolean triggersPresent(Connection connection) throws Exception {
    try (var statement = connection.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name=?")) {
      for (String table : TABLES) {
        if (!tableTriggersPresent(statement, table)) {
          return false;
        }
      }
      return true;
    }
  }

  private static boolean tableTriggersPresent(PreparedStatement statement, String table) throws Exception {
    for (String verb : VERBS) {
      if (!triggerExists(statement, trigger(table, verb))) {
        return false;
      }
    }
    return true;
  }

  static boolean matches(Connection connection, String source) throws Exception {
    try (var findFeatureState =
        connection.prepareStatement("SELECT v FROM feature_state WHERE k=?")) {
      if (!VERSION.equals(read(findFeatureState, MARKER))
          || !source.equals(read(findFeatureState, SOURCES))) {
        return false;
      }
    }
    return triggersPresent(connection);
  }

  private static String read(PreparedStatement query, String key) throws Exception {
    query.setString(1, key);
    try (var rows = query.executeQuery()) {
      return rows.next() ? rows.getString(1) : null;
    }
  }

  private static String trigger(String table, String verb) {
    return "feature_seed_invalidate_"
        + table.toLowerCase(Locale.ROOT)
        + "_"
        + verb.toLowerCase(Locale.ROOT);
  }

  static void installInvalidators(Connection connection) throws Exception {
    try (var statement = connection.createStatement()) {
      for (String table : TABLES) {
        for (String verb : VERBS) {
          String operation =
              table.equals("cash_product") && verb.equals("UPDATE")
                  ? "UPDATE OF " + CATALOG_COLUMNS
                  : verb;
          // Only constant SQL identifiers are interpolated. The marker is written after seeding.
          statement.execute(
              "CREATE TRIGGER IF NOT EXISTS "
                  + trigger(table, verb)
                  + " AFTER "
                  + operation
                  + " ON "
                  + table
                  + " WHEN EXISTS(SELECT 1 FROM feature_state WHERE k='"
                  + MARKER
                  + "') BEGIN DELETE FROM feature_state WHERE k IN ('"
                  + MARKER
                  + "','"
                  + SOURCES
                  + "'); END");
        }
      }
    }
  }

  static void clear(Connection connection) throws Exception {
    try (var deleteFeatureState =
        connection.prepareStatement("DELETE FROM feature_state WHERE k IN (?,?)")) {
      deleteFeatureState.setString(1, MARKER);
      deleteFeatureState.setString(2, SOURCES);
      deleteFeatureState.executeUpdate();
    }
  }

  static void store(Connection connection, String source) throws Exception {
    try (var insertFeatureState =
        connection.prepareStatement("INSERT OR REPLACE INTO feature_state(k,v) VALUES(?,?)")) {
      insertFeatureState.setString(1, MARKER);
      insertFeatureState.setString(2, VERSION);
      insertFeatureState.executeUpdate();
      insertFeatureState.setString(1, SOURCES);
      insertFeatureState.setString(2, source);
      insertFeatureState.executeUpdate();
    }
  }
}
