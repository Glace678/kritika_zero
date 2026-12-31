/* 【模块职责】初始化直购商品目录。
 * 【上游入口与下游输出】GameplayMigration 应用 direct_purchase_business_defaults.sql，写 direct_purchase_product。
 * 【线程模型与不变量】单事务只补当前已登记来源缺行；既有本地编辑及不同种子来源保持。
 * 【安全修改指南（供人类与轻量 AI 阅读）】空库和重复启动对照；不执行购买或扣款。
 */

package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

public final class DirectPurchaseMigration {
  private DirectPurchaseMigration() {}

  public static void apply(Database database) {
    InventoryStartupStep.SHOP.apply(database);
  }

  static void populate(Connection connection) throws Exception {
    try (var input = DirectPurchaseMigration.class.getResourceAsStream("/direct_purchase_business_defaults.sql");
        var statement = connection.createStatement()) {
      if (input == null) {
        throw new IllegalStateException("Missing direct-purchase business seed");
      }
      createCatalogTables(statement);
      byte[] raw = input.readAllBytes();
      if (generatedKeysComplete(statement, raw)) {
        return;
      }
      String sql = new String(raw, StandardCharsets.UTF_8);
      for (String text : Database.splitStatements(sql)) {
        statement.execute(text);
      }
      if (differentRegisteredSource(statement)) {
        return;
      }
      for (SeedTable table : AUTHORSHIP) {
        installMissing(statement, table);
      }
    }
  }

  private record SeedTable(String table, List<String> keys) {
    String view() {
      return "authored_" + table;
    }

    String keyMatch() {
      return keys.stream().map(key -> "actual." + key + "=authored." + key)
          .collect(Collectors.joining(" AND "));
    }

    String missing() {
      return " FROM temp." + view() + " authored WHERE NOT EXISTS(SELECT 1 FROM "
          + table + " actual WHERE " + keyMatch() + ")";
    }
  }

  private static final List<SeedTable> AUTHORSHIP = List.of(
      new SeedTable("direct_purchase_product", List.of("oid_product")),
      new SeedTable("direct_purchase_catalog_entry", List.of("ordinal")),
      new SeedTable("direct_purchase_relation", List.of("parent_oid_product", "ordinal")),
      new SeedTable("direct_purchase_seed_source", List.of("source_sha256")));

  private static boolean generatedKeysComplete(Statement statement, byte[] source) throws Exception {
    try (var index = DirectPurchaseMigration.class.getResourceAsStream("/direct_purchase_seed_key_index.sql")) {
      if (index == null) {
        return false; // Loose/older bytecode builds still run the complete authored-row path.
      }
      String sql = new String(index.readAllBytes(), StandardCharsets.UTF_8);
      String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
      if (!sql.startsWith("-- direct-purchase-source-sha256 " + digest + "\n")) {
        return false; // A stale generated index is never a reason to skip verification.
      }
      try (var rows = statement.executeQuery(sql)) {
        requireRegisteredIdentity(rows);
        boolean registered = rows.getBoolean(1);
        boolean ownSource = rows.getBoolean(2);
        return (registered && !ownSource) || (ownSource && rows.getBoolean(4));
      }
    }
  }

  private static void requireRegisteredIdentity(java.sql.ResultSet rows) throws SQLException {
    if (!rows.next()) {
      throw new SQLException("Missing authored direct-purchase seed identity");
    }
    if (rows.getBoolean(2) && !rows.getBoolean(3)) {
      throw new SQLException("Registered direct-purchase seed metadata differs from its identity");
    }
  }

  private static boolean differentRegisteredSource(Statement statement) throws SQLException {
    String sql = """
        SELECT EXISTS(SELECT 1 FROM direct_purchase_seed_source),
               actual.source_sha256 IS NOT NULL,
               actual.source_body_sha256=authored.source_body_sha256
                   AND actual.entry_count=authored.entry_count
                   AND actual.product_count=authored.product_count
        FROM temp.authored_direct_purchase_seed_source authored
        LEFT JOIN direct_purchase_seed_source actual USING(source_sha256)
        """;
    try (var rows = statement.executeQuery(sql)) {
      requireRegisteredIdentity(rows);
      return rows.getBoolean(1) && !rows.getBoolean(2);
    }
  }

  private static List<String> columns(Statement statement, SeedTable table) throws SQLException {
    var names = new ArrayList<String>();
    try (var rows = statement.executeQuery("PRAGMA temp.table_info(" + table.view() + ")")) {
      while (rows.next()) {
        names.add(rows.getString("name"));
      }
    }
    return names;
  }

  private static void installMissing(Statement statement, SeedTable table) throws SQLException {
    try (var missing = statement.executeQuery("SELECT 1" + table.missing() + " LIMIT 1")) {
      if (!missing.next()) {
        return;
      }
    }
    // Retain only absent authored rows for this transaction. Existing customization is not compared.
    String pending = "pending_" + table.table();
    List<String> fields = columns(statement, table);
    String names = String.join(",", fields);
    // Use the target's SQLite affinities, just as the former direct INSERT did for authored literals.
    statement.execute("CREATE TEMP TABLE " + pending + " AS SELECT " + names
        + " FROM " + table.table() + " WHERE 0");
    statement.executeUpdate("INSERT INTO temp." + pending + "(" + names + ") SELECT authored.*"
        + table.missing());
    statement.executeUpdate("INSERT INTO " + table.table() + "(" + names + ") SELECT " + names
        + " FROM temp." + pending);
    verifyStored(statement, table, pending, fields);
    statement.execute("DROP TABLE temp." + pending);
  }

  private static void verifyStored(Statement statement, SeedTable table, String pending,
      List<String> fields) throws SQLException {
    String names = String.join(",", fields);
    String stored = fields.stream().map(name -> "actual." + name).collect(Collectors.joining(","));
    String sql = "SELECT " + names + " FROM temp." + pending + " EXCEPT SELECT " + stored
        + " FROM " + table.table() + " actual JOIN temp." + pending + " authored ON "
        + table.keyMatch();
    try (var rows = statement.executeQuery(sql)) {
      if (rows.next()) {
        throw new SQLException("New direct-purchase seed row differs: " + table.table());
      }
    }
  }

  private static void createCatalogTables(Statement statement) throws Exception {
    statement.execute(
        "CREATE TABLE IF NOT EXISTS direct_purchase_product(oid_product INTEGER PRIMARY KEY"
            + " CHECK(oid_product>0),product_id TEXT NOT NULL,product_name TEXT NOT"
            + " NULL,item_count INTEGER NOT NULL CHECK(item_count>=0),usable_class INTEGER NOT"
            + " NULL,price INTEGER NOT NULL CHECK(price>=0),discount_price INTEGER NOT NULL"
            + " CHECK(discount_price>=0),category INTEGER NOT NULL,expire_product INTEGER NOT"
            + " NULL,kpoint_limit INTEGER NOT NULL,account_max_quantity INTEGER NOT"
            + " NULL,purchase_interval INTEGER NOT NULL,sale_period_micros INTEGER NOT"
            + " NULL,is_refundable INTEGER NOT NULL CHECK(is_refundable IN(0,1)),is_presentable"
            + " INTEGER NOT NULL CHECK(is_presentable IN(0,1)),is_cash_usable INTEGER NOT NULL"
            + " CHECK(is_cash_usable IN(0,1)),is_kpoint_usable INTEGER NOT NULL"
            + " CHECK(is_kpoint_usable IN(0,1)),is_mileage_usable INTEGER NOT NULL"
            + " CHECK(is_mileage_usable IN(0,1)),is_gold_usable INTEGER NOT NULL"
            + " CHECK(is_gold_usable IN(0,1)),is_relation_sort_desc INTEGER NOT NULL"
            + " CHECK(is_relation_sort_desc IN(0,1)),product_type INTEGER NOT NULL,product_tag"
            + " INTEGER NOT NULL,limit_product_count INTEGER NOT NULL,sold_count INTEGER NOT"
            + " NULL,order_category INTEGER NOT NULL,limit_week TEXT NOT NULL,limit_time TEXT"
            + " NOT NULL,is_buyable_vip INTEGER NOT NULL CHECK(is_buyable_vip IN(0,1)),enabled"
            + " INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN(0,1)),source_sha256 TEXT NOT"
            + " NULL,source TEXT NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS direct_purchase_catalog_entry(ordinal INTEGER PRIMARY KEY"
            + " CHECK(ordinal>=0),oid_product INTEGER NOT NULL REFERENCES"
            + " direct_purchase_product(oid_product))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS direct_purchase_package(parent_oid_product INTEGER NOT NULL"
            + " REFERENCES direct_purchase_product(oid_product) ON DELETE CASCADE,ordinal"
            + " INTEGER NOT NULL CHECK(ordinal>=0),oid_product INTEGER NOT NULL,product_id TEXT"
            + " NOT NULL,product_name TEXT NOT NULL,grade TEXT NOT NULL,expire_product INTEGER"
            + " NOT NULL,item_count INTEGER NOT NULL CHECK(item_count>=0),PRIMARY"
            + " KEY(parent_oid_product,ordinal))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS direct_purchase_relation(parent_oid_product INTEGER NOT"
            + " NULL REFERENCES direct_purchase_product(oid_product) ON DELETE CASCADE,ordinal"
            + " INTEGER NOT NULL CHECK(ordinal>=0),oid_product INTEGER NOT NULL,product_id TEXT"
            + " NOT NULL,product_name TEXT NOT NULL,expire_product INTEGER NOT NULL,item_count"
            + " INTEGER NOT NULL CHECK(item_count>=0),price INTEGER NOT NULL"
            + " CHECK(price>=0),discount_price INTEGER NOT NULL"
            + " CHECK(discount_price>=0),discount_rate INTEGER NOT NULL,PRIMARY"
            + " KEY(parent_oid_product,ordinal))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS direct_purchase_seed_source(source_sha256 TEXT PRIMARY"
            + " KEY,source_body_sha256 TEXT NOT NULL,entry_count INTEGER NOT NULL,product_count"
            + " INTEGER NOT NULL,imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    statement.execute(
        "CREATE INDEX IF NOT EXISTS idx_direct_purchase_product_definition ON"
            + " direct_purchase_product(product_id)");
  }
}
