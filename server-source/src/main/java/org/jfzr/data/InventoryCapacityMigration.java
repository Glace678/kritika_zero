/* 【模块职责】同步容量与扩容商品映射。
 * 【上游入口与下游输出】GameplayMigration 用 inventory_capacity_defaults.sql 初始化，并将 InventoryExpandInfo 对照直购价格。
 * 【线程模型与不变量】映射核查和写入在同一事务，缺价格不自动免费。
 * 【安全修改指南（供人类与轻量 AI 阅读）】验证缺商品和已有映射，规则不等于授予扩容。
 */

package org.jfzr.data;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

public final class InventoryCapacityMigration {
  private InventoryCapacityMigration() {}

  public static void apply(Database database) {
    InventoryStartupStep.CAPACITY.apply(database);
  }

  static void populate(Connection connection) throws Exception {
    try (var statement = connection.createStatement()) {
      InventoryStartupStep.executeResource(
          statement, "/inventory_capacity_defaults.sql", "Missing inventory capacity schema");
      importExpansionProducts(connection, statement);
    }
  }

  private static void importExpansionProducts(Connection connection, Statement statement)
      throws Exception {
    try (ResultSet rows =
            statement.executeQuery(
                "SELECT OidProduct,ExpandLevel,CashInventoryNumber FROM InventoryExpandInfo WHERE"
                    + " src_file='DirectPurchaseProductInfo.xml' AND OidProduct IS NOT NULL AND"
                    + " (COALESCE(ExpandLevel,'')<>'' OR CAST(COALESCE(CashInventoryNumber,'0')"
                    + " AS INTEGER)>0)");
        PreparedStatement findInventoryExpansionProduct =
            connection.prepareStatement(
                "SELECT oid_product FROM inventory_expansion_product WHERE expand_level=?");
        PreparedStatement findDirectPurchaseProduct =
            connection.prepareStatement(
                "SELECT CASE WHEN discount_price>0 THEN discount_price ELSE price"
                    + " END,product_type FROM direct_purchase_product WHERE oid_product=? AND"
                    + " is_cash_usable<>0 AND enabled=1");
        PreparedStatement insertInventoryExpansionProduct =
            connection.prepareStatement("INSERT INTO inventory_expansion_product VALUES(?,?,?,?,?)");
        PreparedStatement verifyInventoryExpansionProduct = connection.prepareStatement("""
            SELECT 1 FROM inventory_expansion_product WHERE expand_level=? AND oid_product=?
            AND price_point=? AND product_type=? AND source=?
            """)) {
      while (rows.next()) {
        long identifier = rows.getLong(1);
        int bagNumber = rows.getInt(3);
        int expandLevel = bagNumber > 0 ? 1000 + bagNumber : rows.getInt(2);
        if (mappingExists(findInventoryExpansionProduct, expandLevel)) {
          continue;
        }
        var price = configuredPrice(findDirectPurchaseProduct, identifier);
        saveExpansionProduct(insertInventoryExpansionProduct, verifyInventoryExpansionProduct,
            expandLevel, identifier, price);
      }
    }
  }

  private static boolean mappingExists(PreparedStatement query, int level) throws SQLException {
    query.setInt(1, level);
    try (var rows = query.executeQuery()) {
      return rows.next();
    }
  }

  private record ProductPrice(int points, int type) {}

  private static ProductPrice configuredPrice(PreparedStatement query, long id) throws SQLException {
    query.setLong(1, id);
    try (var rows = query.executeQuery()) {
      if (!rows.next()) {
        throw new IllegalStateException("Expansion product needs an authoritative configured price: " + id);
      }
      return new ProductPrice(rows.getInt(1), rows.getInt(2));
    }
  }

  private static void bindProduct(PreparedStatement statement, int level, long id, ProductPrice price)
      throws SQLException {
    statement.setInt(1, level);
    statement.setLong(2, id);
    statement.setInt(3, price.points());
    statement.setInt(4, price.type());
    statement.setString(5, "DirectPurchaseProductInfo.xml + direct_purchase_product business price");
  }

  private static void saveExpansionProduct(PreparedStatement insert, PreparedStatement verify,
      int level, long id, ProductPrice price) throws SQLException {
    bindProduct(insert, level, id, price);
    if (insert.executeUpdate() != 1) {
      throw new SQLException("Inventory expansion product write affected no row");
    }
    bindProduct(verify, level, id, price);
    try (var rows = verify.executeQuery()) {
      if (!rows.next()) {
        throw new SQLException("Inventory expansion product differs from the configured price");
      }
    }
  }
}
