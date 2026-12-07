package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureConfig;

public final class InventoryCapacityDao {
  private final Database db;

  public InventoryCapacityDao(Database var1) {
    this.db = var1;
  }

  public InventoryCapacityDao.State state(long var1) {
    try {
      InventoryCapacityDao.State var4;
      try (Connection var3 = this.db.open()) {
        var4 = state(var3, var1);
      }

      return var4;
    } catch (Exception var8) {
      throw new IllegalStateException("Read inventory expansion failed", var8);
    }
  }

  public int capacity(long var1, int var3) {
    try {
      int var5;
      try (Connection var4 = this.db.open()) {
        var5 = capacity(var4, var1, var3);
      }

      return var5;
    } catch (Exception var9) {
      throw new IllegalStateException("Read inventory capacity failed", var9);
    }
  }

  public static InventoryCapacityDao.State state(Connection var0, long var1) throws Exception {
    int var4 = 0;

    int var3;
    try (PreparedStatement var5 = var0.prepareStatement(
        "SELECT ch.level,COALESCE(e.paid_expand_level,0) FROM game_character ch LEFT JOIN character_inventory_expansion e ON e.character_id=ch.id WHERE ch.id=?"
      )) {
      var5.setLong(1, var1);

      try (ResultSet var6 = var5.executeQuery()) {
        if (!var6.next()) {
          throw new IllegalArgumentException("Unknown inventory character");
        }

        var3 = var6.getInt(1);
        var4 = var6.getInt(2);
      }
    }

    if (org.jfzr.balance.SoloQuality.active(var0)) {
      // These are native expansion IDs (56 / 64); never shrink an already purchased bag.
      var4 = Math.max(var4,var3>=15?1002:1001);
    }
    int var20 = 0;

    try (
      Statement var21 = var0.createStatement();
      ResultSet var7 = var21.executeQuery(
        "SELECT ExpandLevel,SlotSize,CashInventoryNumber FROM InventoryExtendLevelInfo WHERE src_file='GeneralInfo_CN.xml' ORDER BY CAST(SlotSize AS INTEGER)"
      );
    ) {
      while (var7.next()) {
        int var8 = var7.getInt(1);
        int var9 = var7.getInt(2);
        int var10 = var7.getInt(3);
        if (var10 < 1 && var8 <= var3) {
          var4 = Math.max(var4, var8);
        }

        if (var10 < 1 && var8 <= var4 || var10 > 0 && var10 + 1000 <= var4) {
          var20 = Math.max(var20, var9);
        }
      }
    }

    if (var20 < 1) {
      throw new IllegalStateException("Missing configured inventory capacity");
    } else {
      return new InventoryCapacityDao.State(var4, var20);
    }
  }

  public static int capacity(Connection var0, long var1, int var3) throws Exception {
    int var12;
    try (PreparedStatement var4 = var0.prepareStatement("SELECT scope FROM inventory_tab_map WHERE tab_value=? AND code<>'PENDING'")) {
      var4.setInt(1, var3);

      try (ResultSet var5 = var4.executeQuery()) {
        if (!var5.next()) {
          return FeatureConfig.INVENTORY_CAP;
        }

        var12 = var5.getString(1).equals("ROLE") ? state(var0, var1).slots() : FeatureConfig.INVENTORY_CAP;
      }
    }

    return var12;
  }

  public InventoryCapacityDao.Purchase purchase(long var1, long var3, String var5) {
    if (var5 != null && !var5.isBlank()) {
      try (
        Connection var6 = this.db.open();
        Statement var7 = var6.createStatement();
      ) {
        var7.execute("PRAGMA busy_timeout=5000");
        var7.execute("BEGIN IMMEDIATE");

        try {
          int var8;
          try (PreparedStatement var9 = var6.prepareStatement(
              "SELECT a.cash_point FROM game_character ch JOIN account a ON a.id=ch.account_id WHERE ch.id=? AND a.id=?"
            )) {
            var9.setLong(1, var1);
            var9.setLong(2, var3);

            try (ResultSet var10 = var9.executeQuery()) {
              if (!var10.next()) {
                throw new IllegalArgumentException("Expansion account ownership mismatch");
              }

              var8 = var10.getInt(1);
            }
          }

          InventoryCapacityDao.State var45 = state(var6, var1);

          try (PreparedStatement var46 = var6.prepareStatement(
              "SELECT p.product_type FROM inventory_expansion_request r JOIN inventory_expansion_product e ON e.expand_level=r.expand_level JOIN direct_purchase_product p ON p.oid_product=e.oid_product WHERE r.character_id=? AND r.request_key=?"
            )) {
            var46.setLong(1, var1);
            var46.setString(2, var5);

            try (ResultSet var11 = var46.executeQuery()) {
              if (var11.next()) {
                InventoryCapacityDao.Purchase var12 = new InventoryCapacityDao.Purchase("OK", false, var45, var8, var11.getInt(1));
                var7.execute("ROLLBACK");
                return var12;
              }
            }
          }

          int var47;
          int var48;
          int var49;
          long var50;
          try (PreparedStatement var15 = var6.prepareStatement(
              "SELECT e.expand_level,e.oid_product,CASE WHEN p.discount_price>0 THEN p.discount_price ELSE p.price END,p.product_type,p.enabled,p.is_cash_usable FROM inventory_expansion_product e LEFT JOIN direct_purchase_product p ON p.oid_product=e.oid_product WHERE e.expand_level>? ORDER BY e.expand_level LIMIT 1"
            )) {
            var15.setInt(1, var45.wireLevel());

            try (ResultSet var16 = var15.executeQuery()) {
              if (!var16.next()) {
                var7.execute("ROLLBACK");
                return new InventoryCapacityDao.Purchase("MAXIMUM", false, var45, var8, 0);
              }

              if (var16.getObject(3) == null || var16.getInt(5) != 1 || var16.getInt(6) != 1) {
                var7.execute("ROLLBACK");
                return new InventoryCapacityDao.Purchase("UNAVAILABLE", false, var45, var8, 0);
              }

              var47 = var16.getInt(1);
              var50 = var16.getLong(2);
              var48 = var16.getInt(3);
              var49 = var16.getInt(4);
            }
          }

          if (var8 < var48) {
            var7.execute("ROLLBACK");
            return new InventoryCapacityDao.Purchase("NO_CASH", false, var45, var8, var49);
          } else {
            try (PreparedStatement var51 = var6.prepareStatement("UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?")) {
              var51.setInt(1, var48);
              var51.setLong(2, var3);
              var51.setInt(3, var48);
              if (var51.executeUpdate() != 1) {
                throw new IllegalStateException("Expansion cash changed during purchase");
              }
            }

            try (PreparedStatement var52 = var6.prepareStatement(
                "INSERT INTO character_inventory_expansion(character_id,paid_expand_level) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET paid_expand_level=MAX(paid_expand_level,excluded.paid_expand_level),updated_at=CURRENT_TIMESTAMP"
              )) {
              var52.setLong(1, var1);
              var52.setInt(2, var47);
              var52.executeUpdate();
            }

            try (PreparedStatement var53 = var6.prepareStatement(
                "INSERT INTO inventory_expansion_purchase(character_id,expand_level,oid_product,cash_price) VALUES(?,?,?,?)"
              )) {
              var53.setLong(1, var1);
              var53.setInt(2, var47);
              var53.setLong(3, var50);
              var53.setInt(4, var48);
              var53.executeUpdate();
            }

            try (PreparedStatement var54 = var6.prepareStatement("INSERT INTO inventory_expansion_request VALUES(?,?,?)")) {
              var54.setLong(1, var1);
              var54.setString(2, var5);
              var54.setInt(3, var47);
              var54.executeUpdate();
            }

            InventoryCapacityDao.State var55 = state(var6, var1);
            var7.execute("COMMIT");
            return new InventoryCapacityDao.Purchase("OK", true, var55, var8 - var48, var49);
          }
        } catch (Exception var41) {
          var7.execute("ROLLBACK");
          throw var41;
        }
      } catch (Exception var44) {
        throw new IllegalStateException("Inventory expansion purchase failed", var44);
      }
    } else {
      throw new IllegalArgumentException("Expansion request identity is required");
    }
  }

  public static record Purchase(String code, boolean changed, InventoryCapacityDao.State state, int cash, int productType) {
    public boolean ok() {
      return this.code.equals("OK");
    }
  }

  public static record State(int wireLevel, int slots) {
  }
}
