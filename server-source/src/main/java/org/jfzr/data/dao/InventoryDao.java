package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class InventoryDao {
  private static final Logger log = LoggerFactory.getLogger(InventoryDao.class);
  public static final int SLOT_KEY_BASE = 21346;
  public static final int SLOT_COUNT = 32;
  private final Database db;

  public InventoryDao(Database var1) {
    this.db = var1;
  }

  public List<InventoryDao.Item> listByCharacter(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped FROM character_inventory WHERE character_id = ? ORDER BY slot_index"
        );
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.add(
              new InventoryDao.Item(
                var6.getLong("id"),
                var6.getLong("character_id"),
                var6.getInt("slot_key"),
                var6.getInt("slot_index"),
                var6.getLong("item_serial"),
                var6.getLong("item_serial_hi"),
                var6.getString("item_id"),
                var6.getLong("item_row_id"),
                var6.getString("grade"),
                var6.getDouble("durability"),
                var6.getInt("stack_count"),
                var6.getInt("equipped") != 0
              )
            );
          }
        }
      }

      return var3;
    } catch (Exception var15) {
      throw new IllegalStateException("\u67e5\u8be2\u80cc\u5305\u5931\u8d25: " + var1, var15);
    }
  }

  public InventoryDao.Item at(long var1, int var3) {
    for (InventoryDao.Item var5 : this.listByCharacter(var1)) {
      if (var5.slotIndex() == var3) {
        return var5;
      }
    }

    return null;
  }

  public void clear(long var1) {
    try {
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("DELETE FROM character_inventory WHERE character_id = ?");
      ) {
        var4.setLong(1, var1);
        var4.executeUpdate();
      }
    } catch (Exception var11) {
      throw new IllegalStateException("\u6e05\u7a7a\u80cc\u5305\u5931\u8d25: " + var1, var11);
    }
  }

  public void put(long var1, int var3, long var4, long var6, String var8, long var9, String var11, double var12, int var14) {
    try {
      try (Connection var15 = this.db.open()) {
        try (PreparedStatement var16 = var15.prepareStatement("DELETE FROM character_inventory WHERE character_id = ? AND slot_index = ?")) {
          var16.setLong(1, var1);
          var16.setInt(2, var3);
          var16.executeUpdate();
        }

        try (PreparedStatement var26 = var15.prepareStatement(
            "INSERT INTO character_inventory (character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped) VALUES (?,?,?,?,?,?,?,?,?,?,0)"
          )) {
          var26.setLong(1, var1);
          var26.setInt(2, 21346 + var3);
          var26.setInt(3, var3);
          var26.setLong(4, var4);
          var26.setLong(5, var6);
          var26.setString(6, var8);
          var26.setLong(7, var9);
          var26.setString(8, var11);
          var26.setDouble(9, var12);
          var26.setInt(10, var14);
          var26.executeUpdate();
        }
      }
    } catch (Exception var25) {
      throw new IllegalStateException("\u5199\u5165\u80cc\u5305\u5931\u8d25: " + var1 + "/" + var3, var25);
    }
  }

  public static record Item(
    long id,
    long characterId,
    int slotKey,
    int slotIndex,
    long serial,
    long serialHi,
    String itemId,
    long rowId,
    String grade,
    double durability,
    int stackCount,
    boolean equipped
  ) {
    public long serial64() {
      return this.serialHi << 32 | this.serial & 4294967295L;
    }
  }
}
