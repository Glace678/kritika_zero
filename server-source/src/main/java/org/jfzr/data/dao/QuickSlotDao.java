package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.data.Database;

public final class QuickSlotDao {
  private final Database db;

  public QuickSlotDao(Database var1) {
    this.db = var1;
  }

  public Map<Integer, QuickSlotDao.Entry> entries(long var1) {
    TreeMap var3 = new TreeMap();
    new ClassSkillDao(this.db).slotOrderMap(var1).forEach((var1x, var2) -> var3.put(var1x, new QuickSlotDao.Entry("SKILL", var2)));

    try {
      TreeMap var16;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT slot,item_id FROM character_item_quick_slot WHERE character_id=? AND skill_tab=0 ORDER BY slot");
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.put(var6.getInt(1), new QuickSlotDao.Entry("ITEM", var6.getString(2)));
          }
        }

        var16 = var3;
      }

      return var16;
    } catch (Exception var15) {
      throw new IllegalStateException("Read item quick slots failed", var15);
    }
  }

  public void set(long var1, int var3, int var4, int var5, String var6) {
    if (var1 > 0L && var4 == 0 && var3 >= 0 && var3 <= 32 && var5 >= -1 && var5 <= 1) {
      try {
        try (
          Connection var7 = this.db.open();
          Statement var8 = var7.createStatement();
        ) {
          var8.execute("PRAGMA busy_timeout=5000");
          var8.execute("BEGIN IMMEDIATE");

          try {
            if (var5 == 1 && !Objects.<String>requireNonNullElse(var6, "").isBlank()) {
              try (PreparedStatement var46 = var7.prepareStatement("SELECT 1 FROM character_skill WHERE character_id=? AND skill_id=? AND level>0")) {
                var46.setLong(1, var1);
                var46.setString(2, var6);

                try (ResultSet var48 = var46.executeQuery()) {
                  if (!var48.next()) {
                    throw new IllegalArgumentException("Unlearned quick slot skill");
                  }
                }
              }
            } else if (var5 == 0 && !Objects.<String>requireNonNullElse(var6, "").isBlank()) {
              try (PreparedStatement var9 = var7.prepareStatement(
                  "SELECT 1 FROM character_inventory WHERE character_id=? AND item_id=? AND stack_count>0 AND equipped=0"
                )) {
                var9.setLong(1, var1);
                var9.setString(2, var6);

                try (ResultSet var10 = var9.executeQuery()) {
                  if (!var10.next()) {
                    throw new IllegalArgumentException("Missing quick slot item");
                  }
                }
              }
            }

            Integer var47 = null;
            String var49 = null;
            Integer var11 = null;
            if (var5 == 1) {
              try (PreparedStatement var12 = var7.prepareStatement("SELECT slot_order FROM character_skill WHERE character_id=? AND skill_id=?")) {
                var12.setLong(1, var1);
                var12.setString(2, var6);

                try (ResultSet var13 = var12.executeQuery()) {
                  if (var13.next()) {
                    var47 = (Integer)var13.getObject(1);
                  }
                }
              }
            }

            if (var3 > 0) {
              try (PreparedStatement var50 = var7.prepareStatement("SELECT skill_id FROM character_skill WHERE character_id=? AND slot_order=?")) {
                var50.setLong(1, var1);
                var50.setInt(2, var3);

                try (ResultSet var54 = var50.executeQuery()) {
                  if (var54.next()) {
                    var49 = var54.getString(1);
                    var11 = 1;
                  }
                }
              }

              try (PreparedStatement var51 = var7.prepareStatement(
                  "SELECT item_id FROM character_item_quick_slot WHERE character_id=? AND slot=? AND skill_tab=?"
                )) {
                var51.setLong(1, var1);
                var51.setInt(2, var3);
                var51.setInt(3, var4);

                try (ResultSet var55 = var51.executeQuery()) {
                  if (var55.next()) {
                    var49 = var55.getString(1);
                    var11 = 0;
                  }
                }
              }

              clear(var7, var1, var3, var4);
            }

            if (var5 == 1) {
              try (PreparedStatement var52 = var7.prepareStatement(
                  "UPDATE character_skill SET slot_order=NULL,updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND skill_id=?"
                )) {
                var52.setLong(1, var1);
                var52.setString(2, var6);
                var52.executeUpdate();
              }
            }

            if (var47 != null && var47 != var3 && var49 != null && var5 == 1) {
              clear(var7, var1, var47, var4);
              put(var7, var1, var47, var4, var11, var49);
            }

            if (var3 > 0 && var5 >= 0 && !Objects.<String>requireNonNullElse(var6, "").isBlank()) {
              put(var7, var1, var3, var4, var5, var6);
            }

            try (PreparedStatement var53 = var7.prepareStatement(
                "INSERT INTO character_quick_slot_state(character_id,manually_changed) VALUES(?,1) ON CONFLICT(character_id) DO UPDATE SET manually_changed=1"
              )) {
              var53.setLong(1, var1);
              var53.executeUpdate();
            }

            var8.execute("COMMIT");
          } catch (Exception var42) {
            var8.execute("ROLLBACK");
            throw var42;
          }
        }
      } catch (Exception var45) {
        throw new IllegalStateException("Set quick slot failed", var45);
      }
    } else {
      throw new IllegalArgumentException("Invalid quick slot");
    }
  }

  private static void clear(Connection var0, long var1, int var3, int var4) throws Exception {
    try (PreparedStatement var5 = var0.prepareStatement(
        "UPDATE character_skill SET slot_order=NULL,updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND slot_order=?"
      )) {
      var5.setLong(1, var1);
      var5.setInt(2, var3);
      var5.executeUpdate();
    }

    try (PreparedStatement var12 = var0.prepareStatement("DELETE FROM character_item_quick_slot WHERE character_id=? AND skill_tab=? AND slot=?")) {
      var12.setLong(1, var1);
      var12.setInt(2, var4);
      var12.setInt(3, var3);
      var12.executeUpdate();
    }
  }

  private static void put(Connection var0, long var1, int var3, int var4, int var5, String var6) throws Exception {
    if (var5 == 1) {
      try (PreparedStatement var7 = var0.prepareStatement(
          "UPDATE character_skill SET slot_order=?,updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND skill_id=?"
        )) {
        var7.setInt(1, var3);
        var7.setLong(2, var1);
        var7.setString(3, var6);
        var7.executeUpdate();
      }
    } else {
      try (PreparedStatement var14 = var0.prepareStatement("INSERT INTO character_item_quick_slot(character_id,skill_tab,slot,item_id) VALUES(?,?,?,?)")) {
        var14.setLong(1, var1);
        var14.setInt(2, var4);
        var14.setInt(3, var3);
        var14.setString(4, var6);
        var14.executeUpdate();
      }
    }
  }

  public static record Entry(String type, String command) {
  }
}
