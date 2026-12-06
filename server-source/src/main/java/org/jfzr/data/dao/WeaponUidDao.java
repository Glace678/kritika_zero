package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;

public final class WeaponUidDao {
  private final Database db;

  public WeaponUidDao(Database var1) {
    this.db = var1;
  }

  public WeaponUidDao.Entry findByItemId(long var1) {
    try {
      WeaponUidDao.Entry var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT item_id, uid_lo, uid_mid, uid_hi, class_code, attack_power FROM weapon_uid_map WHERE item_id = ?"
        );
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          if (!var5.next()) {
            return null;
          }

          var6 = new WeaponUidDao.Entry(
            var5.getLong(1), var5.getInt(2), var5.getInt(3), var5.getInt(4), var5.getString(5), var5.getObject(6) == null ? null : var5.getDouble(6)
          );
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u8bfb\u6b66\u5668 uid \u6620\u5c04\u5931\u8d25: " + var1, var14);
    }
  }

  public WeaponUidDao.Entry findWeaponFromEquipIds(String var1) {
    if (var1 != null && !var1.isBlank()) {
      for (String var5 : var1.split(",")) {
        String var6 = var5.trim();
        if (!var6.isEmpty()) {
          long var7;
          try {
            var7 = Long.parseLong(var6);
          } catch (NumberFormatException var10) {
            continue;
          }

          WeaponUidDao.Entry var9 = this.findByItemId(var7);
          if (var9 != null) {
            return var9;
          }
        }
      }

      return null;
    } else {
      return null;
    }
  }

  public Map<Long, WeaponUidDao.Entry> all() {
    LinkedHashMap var1 = new LinkedHashMap();

    try {
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT item_id, uid_lo, uid_mid, uid_hi, class_code, attack_power FROM weapon_uid_map ORDER BY item_id");
        ResultSet var4 = var3.executeQuery();
      ) {
        while (var4.next()) {
          var1.put(
            var4.getLong(1),
            new WeaponUidDao.Entry(
              var4.getLong(1), var4.getInt(2), var4.getInt(3), var4.getInt(4), var4.getString(5), var4.getObject(6) == null ? null : var4.getDouble(6)
            )
          );
        }
      }

      return var1;
    } catch (Exception var13) {
      throw new IllegalStateException("\u8bfb\u6b66\u5668 uid \u6620\u5c04\u8868\u5931\u8d25", var13);
    }
  }

  public List<WeaponUidDao.Attr> attrsOf(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT attr_key, attr_value FROM weapon_attr_map WHERE item_id = ? ORDER BY attr_key");
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            Object var7 = var6.getObject(2);
            var3.add(new WeaponUidDao.Attr(var6.getString(1), var7 == null ? 0.0 : ((Number)var7).doubleValue()));
          }
        }
      }

      return var3;
    } catch (Exception var15) {
      throw new IllegalStateException("\u8bfb\u6b66\u5668\u5c5e\u6027\u5931\u8d25: " + var1, var15);
    }
  }

  public static record Attr(String key, double value) {
  }

  public static record Entry(long itemId, int uidLo, int uidMid, int uidHi, String classCode, Double attackPower) {
    public int[] uid() {
      return new int[]{this.uidLo, this.uidMid, this.uidHi};
    }

    public boolean hasAttackPower() {
      return this.attackPower != null;
    }
  }
}
