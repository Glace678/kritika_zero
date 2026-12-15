/*
 * 【模块职责】初始化直购商品目录。
 * 【上游入口与下游输出】GameplayMigration 应用 direct_purchase_business_defaults.sql，写 direct_purchase_product。
 * 【线程模型与不变量】建表和种子同事务，已有种子来源则跳过。
 * 【安全修改指南（供人类与轻量 AI 阅读）】空库和重复启动对照；不执行购买或扣款。
 */
package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

public final class DirectPurchaseMigration {
  private DirectPurchaseMigration() {}

  public static void apply(Database database) {
    try (InputStream input =
            DirectPurchaseMigration.class.getResourceAsStream(
                "/direct_purchase_business_defaults.sql");
        Connection connection = database.open(); ) {
      if (input == null) {
        throw new IllegalStateException("Missing direct-purchase business seed");
      }

      connection.setAutoCommit(false);

      try (Statement statement = connection.createStatement()) {
        createCatalogTables(statement);
        boolean currentEnabled;
        try (ResultSet rows =
            statement.executeQuery("SELECT EXISTS(SELECT 1 FROM direct_purchase_seed_source)")) {
          currentEnabled = rows.next() && rows.getInt(1) != 0;
        }

        if (!currentEnabled) {
          for (String text :
              Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
            statement.execute(text);
          }
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Direct-purchase business migration failed", currentFailure);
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
