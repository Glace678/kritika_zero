package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.jfzr.feature.FeatureDb;
import org.jfzr.util.SlotKey;

public final class RewardInventory {
  private RewardInventory() {
  }

  public static List<FeatureDb.InventoryChange> give(Connection var0, long var1, String var3, int var4) throws Exception {
    if (var4 <= 0) {
      throw new IllegalArgumentException("Nonpositive item reward");
    } else {
      long var5;
      int var7;
      int var8;
      int var9;
      String var10;
      double var11;
      try (PreparedStatement var13 = var0.prepareStatement(
          "SELECT i.row_id,m.tab_value,i.MaxStackCount,i.MaxPossessionLimit,i.Grade,i.EquipInfo_MaxDurability FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab AND m.code<>'PENDING' WHERE i.Id=? ORDER BY i.row_id LIMIT 1"
        )) {
        var13.setString(1, var3);

        try (ResultSet var14 = var13.executeQuery()) {
          if (!var14.next()) {
            throw new IllegalArgumentException("Unknown reward item or inventory tab: " + var3);
          }

          var5 = var14.getLong(1);
          var7 = var14.getInt(2);
          var8 = Math.max(1, var14.getInt(3));
          var9 = var14.getInt(4);
          var10 = var14.getString(5);
          var11 = var14.getDouble(6);
        }
      }

      if (var9 > 0 && count(var0, var1, var3) + (long)var4 > (long)var9) {
        throw new RewardInventory.Full();
      } else {
        int var42 = InventoryCapacityDao.capacity(var0, var1, var7);
        ArrayList var43 = new ArrayList();
        int var15 = var4;

        for (FeatureDb.InvRow var18 : rows(var0, var1, var3)) {
          if (var15 == 0) {
            break;
          }

          if (!var18.equipped()
            && var18.tab() == var7
            && var18.slot() >= 0
            && var18.slot() < var42
            && var18.count() < var8
            && (var18.optionChoice() == null || var18.optionChoice().isBlank())) {
            int var19 = Math.min(var15, var8 - var18.count());

            try (PreparedStatement var20 = var0.prepareStatement("UPDATE character_inventory SET stack_count=stack_count+? WHERE id=?")) {
              var20.setInt(1, var19);
              var20.setLong(2, var18.id());
              var20.executeUpdate();
            }

            FeatureDb.InvRow var49 = new FeatureDb.InvRow(var18.id(), var18.slot(), var7, var5, var3, var18.count() + var19, false, var18.optionChoice());
            var43.add(new FeatureDb.InventoryChange(var49, var19));
            var15 -= var19;
          }
        }

        HashSet var44 = new HashSet();

        try (PreparedStatement var45 = var0.prepareStatement("SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0")) {
          var45.setLong(1, var1);
          var45.setInt(2, var7);

          try (ResultSet var47 = var45.executeQuery()) {
            while (var47.next()) {
              var44.add(var47.getInt(1));
            }
          }
        }

        while (var15 > 0) {
          int var46 = 0;

          while (var46 < var42 && var44.contains(var46)) {
            var46++;
          }

          if (var46 >= var42) {
            throw new RewardInventory.Full();
          }

          int var48 = Math.min(var15, var8);

          try (PreparedStatement var22 = var0.prepareStatement(
              "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES(?,?,?,(SELECT COALESCE(MAX(item_serial),0)+1 FROM character_inventory),0,?,?,?,?,?,0,?)"
            )) {
            var22.setLong(1, var1);
            var22.setInt(2, SlotKey.of(var46));
            var22.setInt(3, var46);
            var22.setString(4, var3);
            var22.setLong(5, var5);
            var22.setString(6, var10);
            var22.setDouble(7, var11);
            var22.setInt(8, var48);
            var22.setInt(9, var7);
            var22.executeUpdate();
          }

          long var50;
          try (
            Statement var51 = var0.createStatement();
            ResultSet var23 = var51.executeQuery("SELECT last_insert_rowid()");
          ) {
            var23.next();
            var50 = var23.getLong(1);
          }

          var43.add(new FeatureDb.InventoryChange(new FeatureDb.InvRow(var50, var46, var7, var5, var3, var48, false, null), var48));
          var44.add(var46);
          var15 -= var48;
        }

        return var43;
      }
    }
  }

  public static List<RewardInventory.Removed> remove(Connection var0, long var1, String var3, int var4) throws Exception {
    if (var4 >= 0 && count(var0, var1, var3) >= (long)var4) {
      ArrayList var5 = new ArrayList();
      int var6 = var4;

      for (FeatureDb.InvRow var8 : rows(var0, var1, var3)) {
        if (var6 == 0) {
          break;
        }

        if (!var8.equipped() && var8.slot() >= 0) {
          int var9 = Math.min(var6, var8.count());
          FeatureDb.InvRow var10 = null;
          if (var9 == var8.count()) {
            try (PreparedStatement var11 = var0.prepareStatement("DELETE FROM character_inventory WHERE id=?")) {
              var11.setLong(1, var8.id());
              var11.executeUpdate();
            }
          } else {
            try (PreparedStatement var18 = var0.prepareStatement("UPDATE character_inventory SET stack_count=stack_count-? WHERE id=?")) {
              var18.setInt(1, var9);
              var18.setLong(2, var8.id());
              var18.executeUpdate();
            }

            var10 = new FeatureDb.InvRow(var8.id(), var8.slot(), var8.tab(), var8.itemRowId(), var8.itemId(), var8.count() - var9, false, var8.optionChoice());
          }

          var5.add(new RewardInventory.Removed(var8, var10));
          var6 -= var9;
        }
      }

      if (var6 != 0) {
        throw new IllegalArgumentException("Required unequipped items missing: " + var3);
      } else {
        return var5;
      }
    } else {
      throw new IllegalArgumentException("Required reward item missing: " + var3);
    }
  }

  public static long count(Connection var0, long var1, String var3) throws Exception {
    long var6;
    try (PreparedStatement var4 = var0.prepareStatement(
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0 AND slot_index>=0"
      )) {
      var4.setLong(1, var1);
      var4.setString(2, var3);

      try (ResultSet var5 = var4.executeQuery()) {
        var5.next();
        var6 = var5.getLong(1);
      }
    }

    return var6;
  }

  private static List<FeatureDb.InvRow> rows(Connection var0, long var1, String var3) throws Exception {
    ArrayList var4 = new ArrayList();

    try (PreparedStatement var5 = var0.prepareStatement(
        "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice FROM character_inventory WHERE character_id=? AND item_id=? ORDER BY tab,slot_index,id"
      )) {
      var5.setLong(1, var1);
      var5.setString(2, var3);

      try (ResultSet var6 = var5.executeQuery()) {
        while (var6.next()) {
          var4.add(
            new FeatureDb.InvRow(
              var6.getLong(1), var6.getInt(2), var6.getInt(3), var6.getLong(4), var6.getString(5), var6.getInt(6), var6.getInt(7) != 0, var6.getString(8)
            )
          );
        }
      }
    }

    return var4;
  }

  public static final class Full extends Exception {
    public Full() {
      super("INVENTORY_SLOTCOUNT_DEFICIENCY");
    }
  }

  public static record Removed(FeatureDb.InvRow before, FeatureDb.InvRow after) {
  }
}
