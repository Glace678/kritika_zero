/* 【模块职责】构建直购展示目录和编码响应。
 * 【上游入口与下游输出】DirectPurchaseCodec 及 ShopBusinessFrames 从目录表取已启用商品及有序子记录。
 * 【线程模型与不变量】每次读取使用自身连接，按 ordinal 保留展示顺序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】检查禁用商品、缺子记录和排序，不当作下单或扣款。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.protocol.DirectPurchaseCodec;

public final class DirectPurchaseDao {
  private static final String ENABLED_CATALOG = """
      FROM direct_purchase_catalog_entry e
      JOIN direct_purchase_product p ON p.oid_product=e.oid_product AND p.enabled=1
      """;
  private static final String PRODUCTS = "SELECT e.ordinal AS catalog_ordinal,p.* " + ENABLED_CATALOG
      + " ORDER BY e.ordinal";
  private final Database database;

  public DirectPurchaseDao(Database database) {
    this.database = Objects.requireNonNull(database);
  }

  public Map<String, Object> catalog() {
    try (var connection = database.open()) {
      return catalog(connection);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read direct-purchase business catalog failed", failure);
    }
  }

  // Hold the first product row while reading children: the three selections see one SQLite snapshot.
  static Map<String, Object> catalog(Connection connection) throws SQLException {
    try (var query = connection.createStatement(); var rows = query.executeQuery(PRODUCTS)) {
      if (!rows.next()) {
        return Map.of("ProductList", List.of());
      }
      var packages = children(connection, false);
      var relations = children(connection, true);
      var entries = new ArrayList<Map<String, Object>>();
      do {
        long ordinal = rows.getLong("catalog_ordinal");
        var product = product(rows);
        product.put("PackageList", List.copyOf(packages.getOrDefault(ordinal, List.of())));
        product.put("RelationList", List.copyOf(relations.getOrDefault(ordinal, List.of())));
        entries.add(Map.of("Value", product));
      } while (rows.next());
      return Map.of("ProductList", List.copyOf(entries));
    }
  }

  public byte[] encodedCatalog() {
    return DirectPurchaseCodec.encode(catalog());
  }

  private static Map<String, Object> product(ResultSet rows) throws SQLException {
    var item = new LinkedHashMap<String, Object>();
    item.put("OidProduct", rows.getLong("oid_product"));
    item.put("Count", rows.getLong("item_count"));
    item.put("UsableClass", rows.getLong("usable_class"));
    item.put("Price", rows.getLong("price"));
    item.put("DiscountPrice", rows.getLong("discount_price"));
    item.put("Category", rows.getLong("category"));
    item.put("ExpireProduct", rows.getLong("expire_product"));
    item.put("KpointLimit", rows.getLong("kpoint_limit"));
    item.put("AccountMaxQuantity", rows.getLong("account_max_quantity"));
    item.put("PurchaseInterval", rows.getLong("purchase_interval"));
    item.put("SalePeriod", rows.getLong("sale_period_micros"));
    item.put("IsRefundable", rows.getLong("is_refundable"));
    item.put("IsPresentable", rows.getLong("is_presentable"));
    item.put("IsCashUsable", rows.getLong("is_cash_usable"));
    item.put("IsKPointUsable", rows.getLong("is_kpoint_usable"));
    item.put("IsMileageUsable", rows.getLong("is_mileage_usable"));
    item.put("IsGoldUsable", rows.getLong("is_gold_usable"));
    item.put("IsRelationProductSortDesc", rows.getLong("is_relation_sort_desc"));
    item.put("ProductType", rows.getLong("product_type"));
    item.put("ProductTag", rows.getLong("product_tag"));
    item.put("LimitProductCount", rows.getLong("limit_product_count"));
    item.put("SoldCount", rows.getLong("sold_count"));
    item.put("OrderCategory", rows.getLong("order_category"));
    item.put("IsBuyableVip", rows.getLong("is_buyable_vip"));
    item.put("ProductId", rows.getString("product_id"));
    item.put("ProductName", rows.getString("product_name"));
    item.put("LimitWeek", rows.getString("limit_week"));
    item.put("LimitTime", rows.getString("limit_time"));
    return item;
  }

  private static Map<Long, List<Map<String, Object>>> children(Connection connection, boolean relation)
      throws SQLException {
    String table = relation ? "direct_purchase_relation" : "direct_purchase_package";
    String sql = "SELECT e.ordinal AS catalog_ordinal,c.* " + ENABLED_CATALOG
        + " JOIN " + table + " c ON c.parent_oid_product=p.oid_product ORDER BY e.ordinal,c.ordinal";
    var grouped = new HashMap<Long, List<Map<String, Object>>>();
    try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        // An item can appear twice in the catalog. Each occurrence keeps its own child rows.
        long ordinal = rows.getLong("catalog_ordinal");
        var entries = grouped.computeIfAbsent(ordinal, key -> new ArrayList<>());
        entries.add(Map.of("Value", child(rows, relation)));
      }
    }
    return grouped;
  }

  private static Map<String, Object> child(ResultSet rows, boolean relation) throws SQLException {
    var item = new LinkedHashMap<String, Object>();
    item.put("OidProduct", rows.getLong("oid_product"));
    item.put("ExpireProduct", rows.getLong("expire_product"));
    item.put("Count", rows.getLong("item_count"));
    item.put("ProductId", rows.getString("product_id"));
    item.put("ProductName", rows.getString("product_name"));
    if (relation) {
      item.put("Price", rows.getLong("price"));
      item.put("DiscountPrice", rows.getLong("discount_price"));
      item.put("DiscountRate", rows.getLong("discount_rate"));
    } else {
      item.put("Grade", rows.getString("grade"));
    }
    return item;
  }
}
