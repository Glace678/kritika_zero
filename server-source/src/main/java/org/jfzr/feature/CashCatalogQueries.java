// 【模块职责】读取原版货架、分类和同一组商品展示字段。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

final class CashCatalogQueries {
  static final String PRODUCT_SELECT = "SELECT id, product_id, item_row_id, item_id, category, sub_category, price_point,"
      + " on_shelf, purchase_limit, featured, memo, oid_product, product_name,"
      + " item_count, usable_class, discount_price, category_id, expire_product,"
      + " kpoint_limit, account_max_quantity, purchase_interval, sale_period_start,"
      + " sale_period_end, is_refundable, is_presentable, is_cash_usable,"
      + " is_kpoint_usable, is_mileage_usable, is_gold_usable, is_relation_sort_desc,"
      + " product_type, product_tag, limit_product_count, sold_count, order_category,"
      + " limit_week, limit_time, is_buyable_vip FROM ";

  static List<FeatureDb.Product> products(FeatureDb owner,
      String productsKey, String inputProductsKey, boolean enabled, int productsIndex) {
    StringBuilder textBuilder =
        new StringBuilder(
            CashCatalogQueries.PRODUCT_SELECT
                + owner.catalog()
                + " WHERE on_shelf=1");
    if (productsKey != null && !productsKey.isEmpty()) {
      textBuilder.append(" AND category=?");
    }

    if (inputProductsKey != null && !inputProductsKey.isEmpty()) {
      textBuilder.append(" AND sub_category=?");
    }

    if (enabled) {
      textBuilder.append(" AND featured=1");
    }

    textBuilder.append(" ORDER BY featured DESC, sub_category, sort LIMIT ?");
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = owner.db.open();
          PreparedStatement statement = connection.prepareStatement(textBuilder.toString()); ) {
        int number = 1;
        if (productsKey != null && !productsKey.isEmpty()) {
          statement.setString(number++, productsKey);
        }

        if (inputProductsKey != null && !inputProductsKey.isEmpty()) {
          statement.setString(number++, inputProductsKey);
        }

        statement.setInt(number++, Math.max(1, productsIndex));

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            entries.add(readProduct(rows));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u67e5\u8be2\u5546\u54c1\u5931\u8d25", currentFailure);
    }
  }

  static FeatureDb.Product product(FeatureDb owner, String productKey) {
    try {
      FeatureDb.Product currentProduct;
      try (Connection connection = owner.db.open();
          PreparedStatement statement =
              connection.prepareStatement(
                  CashCatalogQueries.PRODUCT_SELECT
                      + owner.catalog()
                      + " WHERE product_id=?"); ) {
        statement.setString(1, productKey);

        try (ResultSet rows = statement.executeQuery()) {
          currentProduct = rows.next() ? readProduct(rows) : null;
        }
      }

      return currentProduct;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + productKey, currentFailure);
    }
  }

  static FeatureDb.Product productByOid(FeatureDb owner, long productByOidId) {
    try {
      FeatureDb.Product currentProduct;
      try (Connection connection = owner.db.open();
          PreparedStatement statement =
              connection.prepareStatement(
                  CashCatalogQueries.PRODUCT_SELECT
                      + owner.catalog()
                      + " WHERE oid_product=?"); ) {
        statement.setLong(1, productByOidId);

        try (ResultSet rows = statement.executeQuery()) {
          currentProduct = rows.next() ? readProduct(rows) : null;
        }
      }

      return currentProduct;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6309 oid \u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + productByOidId, currentFailure);
    }
  }

  static FeatureDb.Product productByItemRow(FeatureDb owner, long productByItemRowId) {
    try {
      FeatureDb.Product currentProduct;
      try (Connection connection = owner.db.open();
          PreparedStatement statement =
              connection.prepareStatement(
                  CashCatalogQueries.PRODUCT_SELECT
                      + owner.catalog()
                      + " WHERE item_row_id=? LIMIT 1"); ) {
        statement.setLong(1, productByItemRowId);

        try (ResultSet rows = statement.executeQuery()) {
          currentProduct = rows.next() ? readProduct(rows) : null;
        }
      }

      return currentProduct;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6309 item_row_id \u67e5\u8be2\u5546\u54c1\u5931\u8d25: " + productByItemRowId,
          currentFailure);
    }
  }

  static List<String> productIds(FeatureDb owner) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = owner.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("SELECT product_id FROM " + owner.catalog()); ) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u8bfb\u53d6\u5546\u54c1 Id \u5931\u8d25", currentFailure);
    }
  }

  static FeatureDb.Product readProduct(ResultSet rows) throws Exception {
    return new FeatureDb.Product(
        rows.getLong("id"),
        rows.getString("product_id"),
        rows.getLong("item_row_id"),
        rows.getString("item_id"),
        rows.getString("category"),
        rows.getString("sub_category"),
        rows.getInt("price_point"),
        rows.getInt("on_shelf"),
        rows.getInt("purchase_limit"),
        rows.getInt("featured"),
        rows.getString("memo"),
        rows.getLong("oid_product"),
        rows.getString("product_name"),
        rows.getInt("item_count"),
        rows.getInt("usable_class"),
        rows.getInt("discount_price"),
        rows.getInt("category_id"),
        rows.getInt("expire_product"),
        rows.getInt("kpoint_limit"),
        rows.getInt("account_max_quantity"),
        rows.getInt("purchase_interval"),
        rows.getString("sale_period_start"),
        rows.getString("sale_period_end"),
        rows.getInt("is_refundable"),
        rows.getInt("is_presentable"),
        rows.getInt("is_cash_usable"),
        rows.getInt("is_kpoint_usable"),
        rows.getInt("is_mileage_usable"),
        rows.getInt("is_gold_usable"),
        rows.getInt("is_relation_sort_desc"),
        rows.getInt("product_type"),
        rows.getInt("product_tag"),
        rows.getInt("limit_product_count"),
        rows.getInt("sold_count"),
        rows.getInt("order_category"),
        rows.getString("limit_week"),
        rows.getString("limit_time"),
        rows.getInt("is_buyable_vip"));
  }

  static List<FeatureDb.Product> productsByCategoryId(FeatureDb owner,
      int productsByCategoryIdIndex,
      int inputProductsByCategoryIdIndex,
      boolean enabled,
      int localProductsByCategoryIdIndex) {
    StringBuilder textBuilder =
        new StringBuilder(
            CashCatalogQueries.PRODUCT_SELECT
                + owner.catalog()
                + " WHERE on_shelf=1");
    if (productsByCategoryIdIndex > 0) {
      textBuilder.append(" AND category_id=?");
    }

    if (enabled) {
      textBuilder.append(" AND (is_new IS NULL OR is_new = 0)");
    }

    textBuilder.append(" ORDER BY featured DESC, sub_category, sort LIMIT ? OFFSET ?");
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = owner.db.open();
          PreparedStatement statement = connection.prepareStatement(textBuilder.toString()); ) {
        int number = 1;
        if (productsByCategoryIdIndex > 0) {
          statement.setInt(number++, productsByCategoryIdIndex);
        }

        statement.setInt(number++, Math.max(1, inputProductsByCategoryIdIndex));
        statement.setInt(number, Math.max(0, localProductsByCategoryIdIndex));

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            entries.add(readProduct(rows));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot query cash_product by category", currentFailure);
    }
  }

  static List<Integer> allCategoryIds(FeatureDb owner) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = owner.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery("SELECT id FROM cash_shop_category ORDER BY id"); ) {
        while (rows.next()) {
          entries.add(rows.getInt(1));
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot read cash_shop_category ids", currentFailure);
    }
  }

  static int countFeatured(FeatureDb owner) {
    try {
      int number;
      try (Connection connection = owner.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT count(*) FROM " + owner.catalog() + " WHERE on_shelf=1 AND featured=1"); ) {
        number = rows.next() ? rows.getInt(1) : 0;
      }

      return number;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot count featured", currentFailure);
    }
  }

  static List<FeatureDb.Product> productsFeatured(FeatureDb owner,
      int productsFeaturedIndex, int inputProductsFeaturedIndex) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = owner.db.open();
          PreparedStatement statement =
              connection.prepareStatement(
                  CashCatalogQueries.PRODUCT_SELECT
                      + owner.catalog()
                      + " WHERE on_shelf=1 AND featured=1 ORDER BY sort LIMIT ? OFFSET ?"); ) {
        statement.setInt(1, Math.max(1, productsFeaturedIndex));
        statement.setInt(2, Math.max(0, inputProductsFeaturedIndex));

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            entries.add(readProduct(rows));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot query featured products", currentFailure);
    }
  }

  static List<FeatureDb.Product> productsNew(FeatureDb owner, int productsNewIndex, int inputProductsNewIndex) {
    StringBuilder textBuilder =
        new StringBuilder(
            CashCatalogQueries.PRODUCT_SELECT
                + owner.catalog()
                + " WHERE on_shelf=1 AND is_new = 1 ORDER BY id DESC LIMIT ? OFFSET ?");
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = owner.db.open();
          PreparedStatement statement = connection.prepareStatement(textBuilder.toString()); ) {
        statement.setInt(1, Math.max(1, productsNewIndex));
        statement.setInt(2, Math.max(0, inputProductsNewIndex));

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            entries.add(readProduct(rows));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot query cash_product by tag", currentFailure);
    }
  }

  static int countByCategoryId(FeatureDb owner, int countByCategoryIdIndex) {
    String text =
        "SELECT count(*) FROM "
            + owner.catalog()
            + " WHERE on_shelf=1"
            + (countByCategoryIdIndex > 0 ? " AND category_id=?" : "");

    try {
      int number;
      try (Connection connection = owner.db.open();
          PreparedStatement statement = connection.prepareStatement(text); ) {
        if (countByCategoryIdIndex > 0) {
          statement.setInt(1, countByCategoryIdIndex);
        }

        try (ResultSet rows = statement.executeQuery()) {
          number = rows.next() ? rows.getInt(1) : 0;
        }
      }

      return number;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot count cash_product by category", currentFailure);
    }
  }

  static String categoryName(FeatureDb owner, int categoryNameIndex) {
    try {
      String text;
      try (Connection connection = owner.db.open();
          PreparedStatement findCashShopCategory =
              connection.prepareStatement("SELECT name FROM cash_shop_category WHERE id=?"); ) {
        findCashShopCategory.setInt(1, categoryNameIndex);

        try (ResultSet rows = findCashShopCategory.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Cannot read cash_shop_category", currentFailure);
    }
  }
}
