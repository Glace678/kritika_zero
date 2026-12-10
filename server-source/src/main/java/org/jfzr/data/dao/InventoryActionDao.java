package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map.Entry;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryActionCodec;
import org.jfzr.util.SlotKey;

public final class InventoryActionDao {
  private final Database database;

  public InventoryActionDao(Database var1) {
    this.database = var1;
  }

  public void rearrange(long var1, int var3, List<InventoryActionCodec.Swap> var4) {
    try {
      try (Connection var5 = this.database.open(); org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(var5)) {

        try {
          requireTab(var5, var3);
          HashMap var6 = new HashMap();

          try (PreparedStatement var7 = var5.prepareStatement("SELECT id,slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0")) {
            var7.setLong(1, var1);
            var7.setInt(2, var3);

            try (ResultSet var8 = var7.executeQuery()) {
              while (var8.next()) {
                int var9 = var8.getInt(2);
                if (var9 >= 0 && var6.put(var9, var8.getLong(1)) != null) {
                  throw new IllegalArgumentException("Duplicate inventory slot");
                }
              }
            }
          }

          HashMap var23 = new HashMap(var6);
          int var24 = InventoryCapacityDao.capacity(var5, var1, var3);

          for (InventoryActionCodec.Swap var10 : var4) {
            checkSlot(var10.source(), var24);
            checkSlot(var10.target(), var24);
            Long var11 = (Long)var6.remove(var10.source());
            Long var12 = (Long)var6.remove(var10.target());
            if (var11 != null) {
              var6.put(var10.target(), var11);
            }

            if (var12 != null) {
              var6.put(var10.source(), var12);
            }
          }

          try (PreparedStatement var26 = var5.prepareStatement(
              "UPDATE character_inventory SET slot_index=?,slot_key=? WHERE id=? AND character_id=? AND tab=? AND equipped=0"
            )) {
            for (Entry var28 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var6.entrySet())) {
              if (!((Long)var28.getValue()).equals(var23.get(var28.getKey()))) {
                var26.setInt(1, (Integer)var28.getKey());
                var26.setInt(2, SlotKey.of((Integer)var28.getKey()));
                var26.setLong(3, (Long)var28.getValue());
                var26.setLong(4, var1);
                var26.setInt(5, var3);
                if (var26.executeUpdate() != 1) {
                  throw new IllegalStateException("Inventory row changed while sorting");
                }
              }
            }
          }

          tx.commit();
        } catch (Exception var20) {
          tx.rollback();
          throw var20;
        }
      }
    } catch (Exception var22) {
      throw new IllegalStateException("Inventory sort rolled back", var22);
    }
  }

  public InventoryActionDao.Removal remove(long var1, String var3, int var4, int var5) {
    if (var5 <= 0) {
      return new InventoryActionDao.Removal("INVALID_QUANTITY", null, 0);
    } else {
      try {
        InventoryActionDao.Removal var34;
        try (Connection var6 = this.database.open(); org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(var6)) {

          try {
            int var7;
            String var8;
            try (PreparedStatement var9 = var6.prepareStatement("SELECT tab_value,scope FROM inventory_tab_map WHERE code=? AND code<>'PENDING'")) {
              var9.setString(1, var3);

              try (ResultSet var10 = var9.executeQuery()) {
                if (!var10.next()) {
                  tx.rollback();
                  return new InventoryActionDao.Removal("INVALID_TAB", null, 0);
                }

                var7 = var10.getInt(1);
                var8 = var10.getString(2);
              }
            }

            checkSlot(var4, InventoryCapacityDao.capacity(var6, var1, var7));

            FeatureDb.InvRow var31;
            String var32;
            String var33;
            try (PreparedStatement var12 = var6.prepareStatement(
                "SELECT v.id,v.item_row_id,v.item_id,v.stack_count,v.option_choice,i.Discardable,i.InventoryTab FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0"
              )) {
              var12.setLong(1, var1);
              var12.setInt(2, var7);
              var12.setInt(3, var4);

              try (ResultSet var13 = var12.executeQuery()) {
                if (!var13.next()) {
                  tx.rollback();
                  return new InventoryActionDao.Removal("NO_ITEM", null, 0);
                }

                var31 = new FeatureDb.InvRow(var13.getLong(1), var4, var7, var13.getLong(2), var13.getString(3), var13.getInt(4), false, var13.getString(5));
                var32 = var13.getString(6);
                var33 = var13.getString(7);
                if (var13.next()) {
                  throw new IllegalStateException("Duplicate inventory slot");
                }
              }
            }

            if (!"AVATAR".equals(var8)
              && var3.equals(var33)
              && (var32 == null || var32.isBlank() || "true".equalsIgnoreCase(var32.trim()) || "1".equals(var32.trim()))) {
              if (org.jfzr.feature.p5.P5FeatureService.isItemLocked(var6, var1, var31.id())) {
                tx.rollback();
                return new InventoryActionDao.Removal("CANNOT_DISCARD", var31, var31.count());
              }
              if (var5 > var31.count()) {
                tx.rollback();
                return new InventoryActionDao.Removal("INVALID_QUANTITY", var31, var31.count());
              }

              int var35 = var31.count() - var5;
              String var37 = var35 == 0
                ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND tab=? AND equipped=0"
                : "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=? AND tab=? AND equipped=0";

              try (PreparedStatement var38 = var6.prepareStatement(var37)) {
                int var15 = 1;
                if (var35 > 0) {
                  var38.setInt(var15++, var35);
                }

                var38.setLong(var15++, var31.id());
                var38.setLong(var15++, var1);
                var38.setInt(var15, var7);
                if (var38.executeUpdate() != 1) {
                  throw new IllegalStateException("Removal row changed");
                }
              }

              tx.commit();
              return new InventoryActionDao.Removal("SUCCESS", var31, var35);
            }

            tx.rollback();
            var34 = new InventoryActionDao.Removal("CANNOT_DISCARD", var31, var31.count());
          } catch (Exception var28) {
            tx.rollback();
            throw var28;
          }
        }

        return var34;
      } catch (Exception var30) {
        throw new IllegalStateException("Inventory removal rolled back", var30);
      }
    }
  }

  private static void requireTab(Connection var0, int var1) throws SQLException {
    try (PreparedStatement var2 = var0.prepareStatement("SELECT 1 FROM inventory_tab_map WHERE tab_value=? AND code<>'PENDING'")) {
      var2.setInt(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        if (!var3.next()) {
          throw new IllegalArgumentException("Unknown inventory tab");
        }
      }
    }
  }

  private static void checkSlot(int var0, int var1) {
    if (var0 < 0 || var0 >= var1) {
      throw new IllegalArgumentException("Slot outside inventory capacity");
    }
  }

  public static record Removal(String code, FeatureDb.InvRow before, int remaining) {
    public boolean ok() {
      return "SUCCESS".equals(this.code);
    }
  }
}
