package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;

public final class SessionValuesDao {
  private final Database db;

  public SessionValuesDao(Database var1) {
    this.db = var1;
  }

  public SessionValuesDao.Fatigue fatigue(long var1, VipEffectsDao.Active var3) {
    return this.fatigue(var1, var3, DailyGrants.businessDay());
  }

  public SessionValuesDao.Fatigue fatigue(long var1, VipEffectsDao.Active var3, LocalDate var4) {
    try {
      SessionValuesDao.Fatigue var30;
      try (Connection var5 = this.db.open()) {
        try (PreparedStatement var6 = var5.prepareStatement(
            "INSERT INTO character_fatigue(character_id,business_day) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET business_day=excluded.business_day,base_spent=0,membership_spent=0 WHERE character_fatigue.business_day<>excluded.business_day"
          )) {
          var6.setLong(1, var1);
          var6.setString(2, var4.toString());
          var6.executeUpdate();
        }

        try (PreparedStatement var29 = var5.prepareStatement(
            "SELECT r.base_max,f.base_spent,f.membership_spent FROM character_fatigue f CROSS JOIN fatigue_rule r WHERE f.character_id=? AND r.id=1"
          )) {
          var29.setLong(1, var1);

          try (ResultSet var7 = var29.executeQuery()) {
            if (!var7.next()) {
              throw new IllegalStateException("Missing fatigue rule");
            }

            int var8 = var7.getInt(1);
            int var9 = var7.getInt(2);
            int var10 = var7.getInt(3);
            int var11 = -1;
            if (var3.membership()) {
              try (PreparedStatement var12 = var5.prepareStatement(
                  "SELECT f.bonus FROM vip_fatigue_rule f JOIN vip_level_rule r ON r.tier=f.vip_step AND r.sub=f.step_level WHERE r.level=?"
                )) {
                var12.setInt(1, var3.level());

                try (ResultSet var13 = var12.executeQuery()) {
                  if (!var13.next()) {
                    throw new IllegalStateException("Missing VIP fatigue rule");
                  }

                  var11 = var13.getInt(1);
                }
              }
            }

            if (this.db.solo().enabled()) { var9=0;var10=0; }
            var30 = new SessionValuesDao.Fatigue(Math.max(0, var8 - var9), var11 < 0 ? -1 : Math.max(0, var11 - var10), var8, var11, Math.addExact(var9, var10));
          }
        }
      }

      return var30;
    } catch (SQLException var28) {
      throw new IllegalStateException("Read character fatigue failed", var28);
    }
  }

  public int secondPasswordState(long var1) {
    try {
      int var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT is_configured FROM account_secondary_password_state WHERE account_id=?");
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() && var5.getInt(1) != 0 ? 0 : 3;
        }
      }

      return var6;
    } catch (SQLException var14) {
      throw new IllegalStateException("Read account secondary-password state failed", var14);
    }
  }

  public static void ensureSecurityOption(Connection var0, long var1) throws SQLException {
    try (PreparedStatement var3 = var0.prepareStatement(
        "UPDATE account_protocol_option SET json_value=json_insert(json_value,'$.OP[#]',json_object('Name','SecondPassword_NotUse','Value','true')),updated_at=CURRENT_TIMESTAMP WHERE account_id=? AND NOT EXISTS(SELECT 1 FROM account_secondary_password_state s WHERE s.account_id=? AND s.is_configured=1) AND NOT EXISTS(SELECT 1 FROM json_each(account_protocol_option.json_value,'$.OP') WHERE json_extract(value,'$.Name')='SecondPassword_NotUse')"
      )) {
      var3.setLong(1, var1);
      var3.setLong(2, var1);
      var3.executeUpdate();
    }
  }

  public int dyePoints(long var1) {
    try {
      int var4;
      try (Connection var3 = this.db.open()) {
        var4 = dyePoints(var3, var1);
      }

      return var4;
    } catch (SQLException var8) {
      throw new IllegalStateException("Read dye points failed", var8);
    }
  }

  private static int dyePoints(Connection var0, long var1) throws SQLException {
    int var5;
    try (PreparedStatement var3 = var0.prepareStatement("SELECT points FROM account_dye_point WHERE account_id=?")) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        var5 = var4.next() ? var4.getInt(1) : 0;
      }
    }

    return var5;
  }

  public SessionValuesDao.DyePurchase buyDye(long var1, long var3) {
    try {
      SessionValuesDao.DyePurchase var37;
      try (
        Connection var5 = this.db.open();
        Statement var6 = var5.createStatement();
      ) {
        var6.execute("PRAGMA busy_timeout=5000");
        var6.execute("BEGIN IMMEDIATE");

        try {
          int var7 = dyePoints(var5, var1);

          int var8;
          try (PreparedStatement var9 = var5.prepareStatement("SELECT cash_point FROM account WHERE id=?")) {
            var9.setLong(1, var1);

            try (ResultSet var10 = var9.executeQuery()) {
              if (!var10.next()) {
                throw new IllegalArgumentException("Unknown purchase account");
              }

              var8 = var10.getInt(1);
            }
          }

          int var35;
          int var36;
          try (PreparedStatement var11 = var5.prepareStatement(
              "SELECT d.points,CASE WHEN p.discount_price>0 THEN p.discount_price ELSE p.price END FROM dye_point_product d JOIN direct_purchase_product p ON p.oid_product=d.oid_product WHERE d.oid_product=? AND p.enabled=1 AND p.is_cash_usable=1"
            )) {
            var11.setLong(1, var3);

            try (ResultSet var12 = var11.executeQuery()) {
              if (!var12.next()) {
                var6.execute("ROLLBACK");
                return new SessionValuesDao.DyePurchase(false, var7, var7, 0, var8);
              }

              var35 = var12.getInt(1);
              var36 = var12.getInt(2);
            }
          }

          if (var36 >= 0 && var35 > 0 && var8 >= var36 && (long)var7 + (long)var35 <= 2147483647L) {
            int var38 = Math.addExact(var7, var35);

            try (PreparedStatement var39 = var5.prepareStatement("UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?")) {
              var39.setInt(1, var36);
              var39.setLong(2, var1);
              var39.setInt(3, var36);
              if (var39.executeUpdate() != 1) {
                throw new IllegalStateException("Dye purchase cash changed");
              }
            }

            try (PreparedStatement var40 = var5.prepareStatement(
                "INSERT INTO account_dye_point VALUES(?,?) ON CONFLICT(account_id) DO UPDATE SET points=excluded.points"
              )) {
              var40.setLong(1, var1);
              var40.setInt(2, var38);
              var40.executeUpdate();
            }

            try (PreparedStatement var41 = var5.prepareStatement(
                "INSERT INTO dye_point_purchase(account_id,oid_product,cash_cost,points_added,old_points,new_points) VALUES(?,?,?,?,?,?)"
              )) {
              var41.setLong(1, var1);
              var41.setLong(2, var3);
              var41.setInt(3, var36);
              var41.setInt(4, var35);
              var41.setInt(5, var7);
              var41.setInt(6, var38);
              var41.executeUpdate();
            }

            var6.execute("COMMIT");
            return new SessionValuesDao.DyePurchase(true, var7, var38, var36, var8 - var36);
          }

          var6.execute("ROLLBACK");
          var37 = new SessionValuesDao.DyePurchase(false, var7, var7, 0, var8);
        } catch (Exception var31) {
          var6.execute("ROLLBACK");
          throw var31;
        }
      }

      return var37;
    } catch (SQLException var34) {
      throw new IllegalStateException("Purchase dye points failed", var34);
    }
  }

  public static record DyePurchase(boolean success, int before, int after, int price, int cash) {
  }

  public static record Fatigue(int base, int membership, int baseMax, int membershipMax, int spent) {
  }
}
