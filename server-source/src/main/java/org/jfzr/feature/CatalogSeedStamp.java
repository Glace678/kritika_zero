// 【职责】核对商品源指纹、数据库目录和变更触发器，决定能否跳过预热。
// 【上下游】由 FeatureSchema 在原有 SQLite 事务中使用。
// 【不变量】不跨连接提交或改动原职业、数值与玩家资产。
// 【复核】比较空库、重复启动与中间行改变后的结果。
package org.jfzr.feature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.HashMap;
import java.util.Map;

final class CatalogSeedStamp {
  private CatalogSeedStamp() {}
  // Bump on any change to the catalog seed rules or their source-column dependencies.
  private static final String VERSION = "1";
  private static final String MARKER = "feature_schema_seed_version";
  private static final String SOURCES = "feature_schema_seed_source_sha256";
  private static final List<String> TABLES =
      List.of("ItemInfo", "CashOptionTable", "cash_product", "cash_shop_category");
  private static final List<String> VERBS = List.of("INSERT", "UPDATE", "DELETE");
  private static final Map<String, String> REQUIRED_TRIGGERS = expectedOwners();
  private static final String TRIGGER_SLOTS =
      String.join(",", java.util.Collections.nCopies(REQUIRED_TRIGGERS.size(), "?"));
  // sold_count is intentionally excluded: sales do not change any seeded catalog field.
  private static final String CATALOG_COLUMNS =
      "id,product_id,source,cash_option_id,item_row_id,item_id,"
          + "category,sub_category,price_point,on_shelf,purchase_limit,featured,memo,sort,category_id,"
          + "product_name,oid_product,discount_price,is_cash_usable,is_kpoint_usable,"
          + "product_type,product_tag,is_new,"
          + "sale_period_start,sale_period_end";

  private record Source(String name, long bytes, long modifiedMillis) {}

  static String sourceDigest(String root) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    if (root != null && !root.isBlank()) {
      for (Source source : catalogSources(Path.of(root).resolve("Common/Database"))) {
        field(digest, source.name());
        field(digest, Long.toString(source.bytes()));
        field(digest, Long.toString(source.modifiedMillis()));
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static List<Source> catalogSources(Path database) throws IOException {
    var sources = new ArrayList<Source>();
    if (!Files.isDirectory(database)) {
      return sources;
    }
    try (var children = Files.newDirectoryStream(database)) {
      for (Path file : children) {
        if (catalogSource(file) && Files.isRegularFile(file)) {
          remember(database, file, Files.readAttributes(file, BasicFileAttributes.class), sources);
        }
      }
    }
    for (String directory : List.of("Item", "CashOption", "CashOptionTable")) {
      appendXmlFiles(database, database.resolve(directory), sources);
    }
    sources.sort(Comparator.comparing(Source::name));
    return sources;
  }

  private static void remember(Path root, Path file, BasicFileAttributes attrs, List<Source> sources) {
    String name = portable(root.relativize(file));
    sources.add(new Source(name, attrs.size(), attrs.lastModifiedTime().toMillis()));
  }

  private static void appendXmlFiles(Path root, Path directory, List<Source> sources) throws IOException {
    if (!Files.isDirectory(directory)) {
      return;
    }
    Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
        if (file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml")) {
          rememberXml(root, file, attrs, sources);
        }
        return FileVisitResult.CONTINUE;
      }
    });
  }

  private static void rememberXml(Path root, Path file, BasicFileAttributes attrs, List<Source> sources)
      throws IOException {
    // The tree walk does not follow directory links. Ordinary file links still use their target metadata.
    if (attrs.isSymbolicLink() && Files.isRegularFile(file)) {
      attrs = Files.readAttributes(file, BasicFileAttributes.class);
    }
    if (attrs.isRegularFile()) {
      remember(root, file, attrs, sources);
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
    // All source fields are present; retain the existing non-null field marker.
    digest.update((byte) 1);
    byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
    int n = utf8.length;
    for (int shift = 24; shift >= 0; shift -= 8) {
      digest.update((byte) (n >>> shift));
    }
    digest.update(utf8);
  }

  private static Map<String, String> expectedOwners() {
    var owners = new HashMap<String, String>();
    for (String table : TABLES) {
      for (String verb : VERBS) {
        owners.put(trigger(table, verb), table.toLowerCase(Locale.ROOT));
      }
    }
    return Map.copyOf(owners);
  }

  private static Map<String, String> actualOwners(Connection connection) throws SQLException {
    var owners = new HashMap<String, String>();
    String sql = "SELECT lower(name), lower(tbl_name) FROM sqlite_master"
        + " WHERE type='trigger' AND lower(name) IN (" + TRIGGER_SLOTS + ")";
    try (var query = connection.prepareStatement(sql)) {
      int position = 1;
      for (String name : REQUIRED_TRIGGERS.keySet()) {
        query.setString(position++, name);
      }
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          owners.put(rows.getString(1), rows.getString(2));
        }
      }
    }
    return owners;
  }

  static boolean matches(Connection connection, String source) throws Exception {
    String sql = "SELECT count(*) FROM feature_state WHERE (k=? AND v=?) OR (k=? AND v=?)";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, MARKER);
      query.setString(2, VERSION);
      query.setString(3, SOURCES);
      query.setString(4, source);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || rows.getInt(1) != 2) {
          return false;
        }
      }
    }
    return REQUIRED_TRIGGERS.equals(actualOwners(connection));
  }

  private static String trigger(String table, String verb) {
    return "feature_seed_invalidate_"
        + table.toLowerCase(Locale.ROOT)
        + "_"
        + verb.toLowerCase(Locale.ROOT);
  }

  static void installInvalidators(Connection connection) throws Exception {
    var installed = actualOwners(connection);
    try (var statement = connection.createStatement()) {
      for (String table : TABLES) {
        for (String verb : VERBS) {
          installGuard(statement, installed, table, verb);
        }
      }
    }
  }

  private static void installGuard(Statement statement, Map<String, String> installed,
      String table, String verb) throws SQLException {
    String name = trigger(table, verb);
    String prior = installed.get(name);
    if (table.equalsIgnoreCase(prior)) {
      return;
    }
    // SQLite moves named triggers with a renamed table. Repair only this owned name.
    if (prior != null) {
      statement.execute("DROP TRIGGER " + name);
    }
    String operation = verb;
    if (table.equals("cash_product") && verb.equals("UPDATE")) {
      operation = "UPDATE OF " + CATALOG_COLUMNS;
    }
    statement.execute("CREATE TRIGGER " + name + " AFTER " + operation + " ON " + table
        + " WHEN EXISTS(SELECT 1 FROM feature_state WHERE k='" + MARKER
        + "') BEGIN DELETE FROM feature_state WHERE k IN ('" + MARKER + "','" + SOURCES + "'); END");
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
