/*
 * 【模块职责】构建直购展示目录和编码响应。
 * 【上游入口与下游输出】DirectPurchaseCodec 及 ShopBusinessFrames 从目录表取已启用商品及有序子记录。
 * 【线程模型与不变量】每次读取使用自身连接，按 ordinal 保留展示顺序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】检查禁用商品、缺子记录和排序，不当作下单或扣款。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.protocol.DirectPurchaseCodec;

public final class DirectPurchaseDao {
  private final Database database;

  public DirectPurchaseDao(Database inputDatabase) {
    this.database = Objects.requireNonNull(inputDatabase);
  }

  public Map<String, Object> catalog() {
    try {
      Map lookup;
      try (Connection connection = this.database.open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT p.* FROM direct_purchase_catalog_entry e JOIN direct_purchase_product p ON p.oid_product=e.oid_product WHERE p.enabled=1 ORDER BY e.ordinal"); ) {
        ArrayList entries = new ArrayList();

        while (rows.next()) {
          long oidProduct = rows.getLong("oid_product");
          LinkedHashMap orderedLookup = new LinkedHashMap();
          scalar(
              orderedLookup,
              rows,
              "OidProduct:oid_product",
              "Count:item_count",
              "UsableClass:usable_class",
              "Price:price",
              "DiscountPrice:discount_price",
              "Category:category",
              "ExpireProduct:expire_product",
              "KpointLimit:kpoint_limit",
              "AccountMaxQuantity:account_max_quantity",
              "PurchaseInterval:purchase_interval",
              "SalePeriod:sale_period_micros",
              "IsRefundable:is_refundable",
              "IsPresentable:is_presentable",
              "IsCashUsable:is_cash_usable",
              "IsKPointUsable:is_kpoint_usable",
              "IsMileageUsable:is_mileage_usable",
              "IsGoldUsable:is_gold_usable",
              "IsRelationProductSortDesc:is_relation_sort_desc",
              "ProductType:product_type",
              "ProductTag:product_tag",
              "LimitProductCount:limit_product_count",
              "SoldCount:sold_count",
              "OrderCategory:order_category",
              "IsBuyableVip:is_buyable_vip");
          text(
              orderedLookup,
              rows,
              "ProductId:product_id",
              "ProductName:product_name",
              "LimitWeek:limit_week",
              "LimitTime:limit_time");
          orderedLookup.put("PackageList", children(connection, oidProduct, false));
          orderedLookup.put("RelationList", children(connection, oidProduct, true));
          entries.add(Map.of("Value", orderedLookup));
        }

        lookup = Map.of("ProductList", List.copyOf(entries));
      }

      return lookup;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read direct-purchase business catalog failed", sqlFailure);
    }
  }

  public byte[] encodedCatalog() {
    return DirectPurchaseCodec.encode(this.catalog());
  }

  private static List<Map<String, Object>> children(
      Connection connection, long childrenId, boolean enabled) throws SQLException {
    String currentText = enabled ? "direct_purchase_relation" : "direct_purchase_package";
    ArrayList entries = new ArrayList();

    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT * FROM " + currentText + " WHERE parent_oid_product=? ORDER BY ordinal")) {
      statement.setLong(1, childrenId);

      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          LinkedHashMap orderedLookup = new LinkedHashMap();
          scalar(
              orderedLookup,
              rows,
              "OidProduct:oid_product",
              "ExpireProduct:expire_product",
              "Count:item_count");
          text(orderedLookup, rows, "ProductId:product_id", "ProductName:product_name");
          if (enabled) {
            scalar(
                orderedLookup,
                rows,
                "Price:price",
                "DiscountPrice:discount_price",
                "DiscountRate:discount_rate");
          } else {
            text(orderedLookup, rows, "Grade:grade");
          }

          entries.add(Map.of("Value", orderedLookup));
        }
      }
    }

    return List.copyOf(entries);
  }

  private static void scalar(Map<String, Object> lookup, ResultSet rows, String... parts)
      throws SQLException {
    for (String currentText : parts) {
      String[] split = currentText.split(":", 2);
      lookup.put(split[0], rows.getLong(split[1]));
    }
  }

  private static void text(Map<String, Object> lookup, ResultSet rows, String... parts)
      throws SQLException {
    for (String currentText : parts) {
      String[] split = currentText.split(":", 2);
      lookup.put(split[0], rows.getString(split[1]));
    }
  }
}
