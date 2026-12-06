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

  public DirectPurchaseDao(Database var1) {
    this.database = Objects.requireNonNull(var1);
  }

  public Map<String, Object> catalog() {
    try {
      Map var15;
      try (
        Connection var1 = this.database.open();
        Statement var2 = var1.createStatement();
        ResultSet var3 = var2.executeQuery(
          "SELECT p.* FROM direct_purchase_catalog_entry e JOIN direct_purchase_product p ON p.oid_product=e.oid_product WHERE p.enabled=1 ORDER BY e.ordinal"
        );
      ) {
        ArrayList var4 = new ArrayList();

        while (var3.next()) {
          long var5 = var3.getLong("oid_product");
          LinkedHashMap var7 = new LinkedHashMap();
          scalar(
            var7,
            var3,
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
            "IsBuyableVip:is_buyable_vip"
          );
          text(var7, var3, "ProductId:product_id", "ProductName:product_name", "LimitWeek:limit_week", "LimitTime:limit_time");
          var7.put("PackageList", children(var1, var5, false));
          var7.put("RelationList", children(var1, var5, true));
          var4.add(Map.of("Value", var7));
        }

        var15 = Map.of("ProductList", List.copyOf(var4));
      }

      return var15;
    } catch (SQLException var14) {
      throw new IllegalStateException("Read direct-purchase business catalog failed", var14);
    }
  }

  public byte[] encodedCatalog() {
    return DirectPurchaseCodec.encode(this.catalog());
  }

  private static List<Map<String, Object>> children(Connection var0, long var1, boolean var3) throws SQLException {
    String var4 = var3 ? "direct_purchase_relation" : "direct_purchase_package";
    ArrayList var5 = new ArrayList();

    try (PreparedStatement var6 = var0.prepareStatement("SELECT * FROM " + var4 + " WHERE parent_oid_product=? ORDER BY ordinal")) {
      var6.setLong(1, var1);

      try (ResultSet var7 = var6.executeQuery()) {
        while (var7.next()) {
          LinkedHashMap var8 = new LinkedHashMap();
          scalar(var8, var7, "OidProduct:oid_product", "ExpireProduct:expire_product", "Count:item_count");
          text(var8, var7, "ProductId:product_id", "ProductName:product_name");
          if (var3) {
            scalar(var8, var7, "Price:price", "DiscountPrice:discount_price", "DiscountRate:discount_rate");
          } else {
            text(var8, var7, "Grade:grade");
          }

          var5.add(Map.of("Value", var8));
        }
      }
    }

    return List.copyOf(var5);
  }

  private static void scalar(Map<String, Object> var0, ResultSet var1, String... var2) throws SQLException {
    for (String var6 : var2) {
      String[] var7 = var6.split(":", 2);
      var0.put(var7[0], var1.getLong(var7[1]));
    }
  }

  private static void text(Map<String, Object> var0, ResultSet var1, String... var2) throws SQLException {
    for (String var6 : var2) {
      String[] var7 = var6.split(":", 2);
      var0.put(var7[0], var1.getString(var7[1]));
    }
  }
}
