package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.util.SlotKey;

public final class EquipmentActionDao {
  private static final Pattern LEVEL = Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
  private final Database db;

  public EquipmentActionDao(Database var1) {
    this.db = var1;
  }

  public EquipmentActionDao.Change change(long var1, EquipmentActionCodec.Request var3, boolean var4) {
    try {
      EquipmentActionDao.Change var43;
      try (
        Connection var5 = this.db.open();
        Statement var6 = var5.createStatement();
      ) {
        var6.execute("PRAGMA busy_timeout=5000");
        var6.execute("BEGIN IMMEDIATE");

        try {
          String var7;
          String var8;
          int var9;
          try (PreparedStatement var10 = var5.prepareStatement(
              "SELECT m.slot,m.required_unlock,t.tab_value FROM equipment_slot_map m JOIN inventory_tab_map t ON t.code=m.inventory_tab WHERE m.equip_tab=? AND m.slot_index=? AND m.tab_index=0 AND m.inventory_tab=? AND t.scope='ROLE' AND t.code='EQUIPMENT_TAB' AND m.enabled=1"
            )) {
            var10.setString(1, var3.equipTab());
            var10.setInt(2, var3.equipSlot());
            var10.setString(3, var3.inventoryTab());

            try (ResultSet var11 = var10.executeQuery()) {
              if (!var11.next()) {
                throw new IllegalArgumentException("Unsupported equipment location");
              }

              var7 = var11.getString(1);
              var8 = var11.getString(2);
              var9 = var11.getInt(3);
            }
          }

          if (var8 != null && !var8.isBlank() && !unlocked(var5, var1, var8)) {
            throw new IllegalArgumentException("Equipment slot is locked");
          }

          int var37 = InventoryCapacityDao.capacity(var5, var1, var9);
          if (var3.inventorySlot() < 0 || var3.inventorySlot() >= var37) {
            throw new IllegalArgumentException("Inventory slot is locked");
          }

          FeatureDb.InvRow var38 = bag(var5, var1, var9, var3.inventorySlot());
          Long var12 = null;

          try (PreparedStatement var13 = var5.prepareStatement("SELECT instance_id FROM character_equipment WHERE character_id=? AND slot=?")) {
            var13.setLong(1, var1);
            var13.setString(2, var7);

            try (ResultSet var14 = var13.executeQuery()) {
              if (var14.next()) {
                var12 = var14.getLong(1);
              }
            }
          }

          if (var4) {
            if (var38 == null || var38.count() != 1) {
              throw new IllegalArgumentException("No single equipment instance at source");
            }

            validate(var5, var1, var38, var7);
            if (var12 != null) {
              moveToBag(var5, var1, var12, var9, var3.inventorySlot());
            }

            try (PreparedStatement var40 = var5.prepareStatement(
                "UPDATE character_inventory SET equipped=1,slot_index=-1,slot_key=0 WHERE id=? AND character_id=? AND equipped=0"
              )) {
              var40.setLong(1, var38.id());
              var40.setLong(2, var1);
              if (var40.executeUpdate() != 1) {
                throw new IllegalStateException("Equipment source changed");
              }
            }

            try (PreparedStatement var41 = var5.prepareStatement(
                "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source) VALUES(?,?,?,?,'inventory-equip') ON CONFLICT(character_id,slot) DO UPDATE SET equip_id=excluded.equip_id,instance_id=excluded.instance_id,source=excluded.source,updated_at=CURRENT_TIMESTAMP"
              )) {
              var41.setLong(1, var1);
              var41.setString(2, var7);
              var41.setLong(3, var38.itemRowId());
              var41.setLong(4, var38.id());
              var41.executeUpdate();
            }
          } else {
            if (var12 == null || var12 <= 0L || var38 != null) {
              throw new IllegalArgumentException("Unequip requires an equipped instance and an empty destination");
            }

            moveToBag(var5, var1, var12, var9, var3.inventorySlot());

            try (PreparedStatement var39 = var5.prepareStatement("DELETE FROM character_equipment WHERE character_id=? AND slot=? AND instance_id=?")) {
              var39.setLong(1, var1);
              var39.setString(2, var7);
              var39.setLong(3, var12);
              if (var39.executeUpdate() != 1) {
                throw new IllegalStateException("Equipment changed");
              }
            }
          }

          FeatureDb.InvRow var42 = bag(var5, var1, var9, var3.inventorySlot());
          var6.execute("COMMIT");
          var43 = new EquipmentActionDao.Change(var4, var7, var9, var3.inventorySlot(), var42, var4 ? var38.id() : 0L);
        } catch (Exception var33) {
          var6.execute("ROLLBACK");
          throw var33;
        }
      }

      return var43;
    } catch (Exception var36) {
      throw new IllegalStateException("Equipment change rolled back", var36);
    }
  }

  private static void validate(Connection var0, long var1, FeatureDb.InvRow var3, String var4) throws Exception {
    try (PreparedStatement var5 = var0.prepareStatement(
        "SELECT i.EquipInfo_EquipPart,i.EquipInfo_EquipCategory,i.EquipInfo_LimitLevel,i.StatusCondition_key,ch.level,ci.EquipCategories FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id JOIN game_character ch ON ch.id=v.character_id JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE v.id=? AND v.character_id=?"
      )) {
      var5.setLong(1, var3.id());
      var5.setLong(2, var1);

      try (ResultSet var6 = var5.executeQuery()) {
        if (var6.next() && var4.equals(var6.getString(1))) {
          String var7 = var6.getString(6);
          String var8 = var6.getString(2);
          if (var8 == null || var8.isBlank() || var7 != null && Arrays.asList(var7.split("\\|")).contains(var8)) {
            String var9 = var6.getString(3);
            if (var9 != null && !var9.isBlank()) {
              Matcher var10 = LEVEL.matcher(var9);
              if (!var10.matches()) {
                throw new IllegalArgumentException("Unsupported equipment level rule");
              }

              if (var6.getInt(5) < Integer.parseInt(var10.group(1)) || var6.getInt(5) > Integer.parseInt(var10.group(2))) {
                throw new IllegalArgumentException("Equipment level requirement");
              }
            }

            if (var6.getString(4) != null && !var6.getString(4).isBlank()) {
              throw new IllegalArgumentException("Equipment has an unsupported nonempty status condition");
            }
          } else {
            throw new IllegalArgumentException("Equipment category is not allowed for this class");
          }
        } else {
          throw new IllegalArgumentException("Equipment part mismatch");
        }
      }
    }
  }

  private static FeatureDb.InvRow bag(Connection var0, long var1, int var3, int var4) throws Exception {
    FeatureDb.InvRow var8;
    try (PreparedStatement var5 = var0.prepareStatement(
        "SELECT id,item_row_id,item_id,stack_count,option_choice FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0"
      )) {
      var5.setLong(1, var1);
      var5.setInt(2, var3);
      var5.setInt(3, var4);

      try (ResultSet var6 = var5.executeQuery()) {
        if (!var6.next()) {
          return null;
        }

        FeatureDb.InvRow var13 = new FeatureDb.InvRow(var6.getLong(1), var4, var3, var6.getLong(2), var6.getString(3), var6.getInt(4), false, var6.getString(5));
        if (var6.next()) {
          throw new IllegalStateException("Duplicate bag slot");
        }

        var8 = var13;
      }
    }

    return var8;
  }

  private static void moveToBag(Connection var0, long var1, long var3, int var5, int var6) throws Exception {
    try (PreparedStatement var7 = var0.prepareStatement(
        "UPDATE character_inventory SET equipped=0,tab=?,slot_index=?,slot_key=? WHERE id=? AND character_id=? AND equipped=1"
      )) {
      var7.setInt(1, var5);
      var7.setInt(2, var6);
      var7.setInt(3, SlotKey.of(var6));
      var7.setLong(4, var3);
      var7.setLong(5, var1);
      if (var7.executeUpdate() != 1) {
        throw new IllegalStateException("Equipped instance missing");
      }
    }
  }

  private static boolean unlocked(Connection var0, long var1, String var3) throws Exception {
    boolean var6;
    try (PreparedStatement var4 = var0.prepareStatement("SELECT 1 FROM character_quest_equip_unlock WHERE character_id=? AND equip_part=? LIMIT 1")) {
      var4.setLong(1, var1);
      var4.setString(2, var3);

      try (ResultSet var5 = var4.executeQuery()) {
        var6 = var5.next();
      }
    }

    return var6;
  }

  public static record Change(boolean equip, String slot, int tab, int bagSlot, FeatureDb.InvRow bagItem, long equippedInstance) {
  }
}
