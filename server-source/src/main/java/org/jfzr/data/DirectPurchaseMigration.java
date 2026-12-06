package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

public final class DirectPurchaseMigration {
  private DirectPurchaseMigration() {
  }

  public static void apply(Database var0) {
    try {
      try (
        InputStream var1 = DirectPurchaseMigration.class.getResourceAsStream("/direct_purchase_business_defaults.sql");
        Connection var2 = var0.open();
      ) {
        if (var1 == null) {
          throw new IllegalStateException("Missing direct-purchase business seed");
        }

        var2.setAutoCommit(false);

        try (Statement var3 = var2.createStatement()) {
          var3.execute(
            "CREATE TABLE IF NOT EXISTS direct_purchase_product(oid_product INTEGER PRIMARY KEY CHECK(oid_product>0),product_id TEXT NOT NULL,product_name TEXT NOT NULL,item_count INTEGER NOT NULL CHECK(item_count>=0),usable_class INTEGER NOT NULL,price INTEGER NOT NULL CHECK(price>=0),discount_price INTEGER NOT NULL CHECK(discount_price>=0),category INTEGER NOT NULL,expire_product INTEGER NOT NULL,kpoint_limit INTEGER NOT NULL,account_max_quantity INTEGER NOT NULL,purchase_interval INTEGER NOT NULL,sale_period_micros INTEGER NOT NULL,is_refundable INTEGER NOT NULL CHECK(is_refundable IN(0,1)),is_presentable INTEGER NOT NULL CHECK(is_presentable IN(0,1)),is_cash_usable INTEGER NOT NULL CHECK(is_cash_usable IN(0,1)),is_kpoint_usable INTEGER NOT NULL CHECK(is_kpoint_usable IN(0,1)),is_mileage_usable INTEGER NOT NULL CHECK(is_mileage_usable IN(0,1)),is_gold_usable INTEGER NOT NULL CHECK(is_gold_usable IN(0,1)),is_relation_sort_desc INTEGER NOT NULL CHECK(is_relation_sort_desc IN(0,1)),product_type INTEGER NOT NULL,product_tag INTEGER NOT NULL,limit_product_count INTEGER NOT NULL,sold_count INTEGER NOT NULL,order_category INTEGER NOT NULL,limit_week TEXT NOT NULL,limit_time TEXT NOT NULL,is_buyable_vip INTEGER NOT NULL CHECK(is_buyable_vip IN(0,1)),enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN(0,1)),source_sha256 TEXT NOT NULL,source TEXT NOT NULL)"
          );
          var3.execute(
            "CREATE TABLE IF NOT EXISTS direct_purchase_catalog_entry(ordinal INTEGER PRIMARY KEY CHECK(ordinal>=0),oid_product INTEGER NOT NULL REFERENCES direct_purchase_product(oid_product))"
          );
          var3.execute(
            "CREATE TABLE IF NOT EXISTS direct_purchase_package(parent_oid_product INTEGER NOT NULL REFERENCES direct_purchase_product(oid_product) ON DELETE CASCADE,ordinal INTEGER NOT NULL CHECK(ordinal>=0),oid_product INTEGER NOT NULL,product_id TEXT NOT NULL,product_name TEXT NOT NULL,grade TEXT NOT NULL,expire_product INTEGER NOT NULL,item_count INTEGER NOT NULL CHECK(item_count>=0),PRIMARY KEY(parent_oid_product,ordinal))"
          );
          var3.execute(
            "CREATE TABLE IF NOT EXISTS direct_purchase_relation(parent_oid_product INTEGER NOT NULL REFERENCES direct_purchase_product(oid_product) ON DELETE CASCADE,ordinal INTEGER NOT NULL CHECK(ordinal>=0),oid_product INTEGER NOT NULL,product_id TEXT NOT NULL,product_name TEXT NOT NULL,expire_product INTEGER NOT NULL,item_count INTEGER NOT NULL CHECK(item_count>=0),price INTEGER NOT NULL CHECK(price>=0),discount_price INTEGER NOT NULL CHECK(discount_price>=0),discount_rate INTEGER NOT NULL,PRIMARY KEY(parent_oid_product,ordinal))"
          );
          var3.execute(
            "CREATE TABLE IF NOT EXISTS direct_purchase_seed_source(source_sha256 TEXT PRIMARY KEY,source_body_sha256 TEXT NOT NULL,entry_count INTEGER NOT NULL,product_count INTEGER NOT NULL,imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)"
          );
          var3.execute("CREATE INDEX IF NOT EXISTS idx_direct_purchase_product_definition ON direct_purchase_product(product_id)");

          boolean var4;
          try (ResultSet var5 = var3.executeQuery("SELECT EXISTS(SELECT 1 FROM direct_purchase_seed_source)")) {
            var4 = var5.next() && var5.getInt(1) != 0;
          }

          if (!var4) {
            for (String var6 : Database.splitStatements(new String(var1.readAllBytes(), StandardCharsets.UTF_8))) {
              var3.execute(var6);
            }
          }

          var2.commit();
        } catch (Exception var14) {
          var2.rollback();
          throw var14;
        }
      }
    } catch (Exception var17) {
      throw new IllegalStateException("Direct-purchase business migration failed", var17);
    }
  }
}
