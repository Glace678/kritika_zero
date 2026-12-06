package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

public final class InventoryCapacityMigration {
  private InventoryCapacityMigration() {
  }

  public static void apply(Database var0) {
    try {
      try (
        Connection var1 = var0.open();
        Statement var2 = var1.createStatement();
        InputStream var3 = InventoryCapacityMigration.class.getResourceAsStream("/inventory_capacity_defaults.sql");
      ) {
        if (var3 == null) {
          throw new IllegalStateException("Missing inventory capacity schema");
        }

        var1.setAutoCommit(false);

        for (String var5 : Database.splitStatements(new String(var3.readAllBytes(), StandardCharsets.UTF_8))) {
          var2.execute(var5);
        }

        try (
          ResultSet var34 = var2.executeQuery(
            "SELECT OidProduct,ExpandLevel,CashInventoryNumber FROM InventoryExpandInfo WHERE src_file='DirectPurchaseProductInfo.xml' AND OidProduct IS NOT NULL AND (COALESCE(ExpandLevel,'')<>'' OR CAST(COALESCE(CashInventoryNumber,'0') AS INTEGER)>0)"
          );
          PreparedStatement var35 = var1.prepareStatement("SELECT oid_product FROM inventory_expansion_product WHERE expand_level=?");
          PreparedStatement var6 = var1.prepareStatement(
            "SELECT CASE WHEN discount_price>0 THEN discount_price ELSE price END,product_type FROM direct_purchase_product WHERE oid_product=? AND is_cash_usable<>0 AND enabled=1"
          );
          PreparedStatement var7 = var1.prepareStatement("INSERT INTO inventory_expansion_product VALUES(?,?,?,?,?)");
        ) {
          while (var34.next()) {
            long var8 = var34.getLong(1);
            int var10 = var34.getInt(3);
            int var11 = var10 > 0 ? 1000 + var10 : var34.getInt(2);
            var35.setInt(1, var11);

            try (ResultSet var12 = var35.executeQuery()) {
              if (var12.next()) {
                continue;
              }
            }

            var6.setLong(1, var8);

            try (ResultSet var36 = var6.executeQuery()) {
              if (!var36.next()) {
                throw new IllegalStateException("Expansion product needs an authoritative configured price: " + var8);
              }

              var7.setInt(1, var11);
              var7.setLong(2, var8);
              var7.setInt(3, var36.getInt(1));
              var7.setInt(4, var36.getInt(2));
              var7.setString(5, "DirectPurchaseProductInfo.xml + direct_purchase_product business price");
              var7.executeUpdate();
            }
          }
        }

        var1.commit();
      }
    } catch (Exception var33) {
      throw new IllegalStateException("Migrate inventory capacity failed", var33);
    }
  }
}
