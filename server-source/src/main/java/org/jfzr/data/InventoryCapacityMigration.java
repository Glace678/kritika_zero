/*
 * 【模块职责】同步容量与扩容商品映射。
 * 【上游入口与下游输出】GameplayMigration 用 inventory_capacity_defaults.sql 初始化，并将 InventoryExpandInfo 对照直购价格。
 * 【线程模型与不变量】映射核查和写入在同一事务，缺价格不自动免费。
 * 【安全修改指南（供人类与轻量 AI 阅读）】验证缺商品和已有映射，规则不等于授予扩容。
 */
package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

public final class InventoryCapacityMigration {
  private InventoryCapacityMigration() {}

  public static void apply(Database database) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement();
        InputStream input =
            InventoryCapacityMigration.class.getResourceAsStream(
                "/inventory_capacity_defaults.sql"); ) {
      if (input == null) {
        throw new IllegalStateException("Missing inventory capacity schema");
      }

      connection.setAutoCommit(false);

      for (String text :
          Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
        statement.execute(text);
      }

      importExpansionProducts(connection, statement);

      connection.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Migrate inventory capacity failed", failure);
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
            connection.prepareStatement(
                "INSERT INTO inventory_expansion_product VALUES(?,?,?,?,?)"); ) {
      while (rows.next()) {
        long identifier = rows.getLong(1);
        int number = rows.getInt(3);
        int currentNumber = number > 0 ? 1000 + number : rows.getInt(2);
        findInventoryExpansionProduct.setInt(1, currentNumber);

        try (ResultSet currentRows = findInventoryExpansionProduct.executeQuery()) {
          if (currentRows.next()) {
            continue;
          }
        }

        findDirectPurchaseProduct.setLong(1, identifier);

        try (ResultSet localRows = findDirectPurchaseProduct.executeQuery()) {
          if (!localRows.next()) {
            throw new IllegalStateException(
                "Expansion product needs an authoritative configured price: " + identifier);
          }

          insertInventoryExpansionProduct.setInt(1, currentNumber);
          insertInventoryExpansionProduct.setLong(2, identifier);
          insertInventoryExpansionProduct.setInt(3, localRows.getInt(1));
          insertInventoryExpansionProduct.setInt(4, localRows.getInt(2));
          insertInventoryExpansionProduct.setString(
              5, "DirectPurchaseProductInfo.xml + direct_purchase_product business price");
          insertInventoryExpansionProduct.executeUpdate();
        }
      }
    }
  }
}
