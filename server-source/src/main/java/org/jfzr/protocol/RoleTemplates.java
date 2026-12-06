package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;

public final class RoleTemplates {
  private static volatile Database database;

  private RoleTemplates() {
  }

  public static void bindDatabase(Database var0) {
    database = Objects.requireNonNull(var0);
  }

  private static Database database() {
    if (database == null) {
      throw new IllegalStateException("Role definitions require an initialized server database");
    } else {
      return database;
    }
  }

  private static RoleTemplates.Group group(String var0) {
    return new RoleTemplates.Group(var0, 15240, 15724, 56648, 16326, 48117);
  }

  public static Map<String, RoleTemplates.Group> byClassCode() {
    LinkedHashMap var0 = new LinkedHashMap();

    try {
      Map var13;
      try (
        Connection var1 = database().open();
        Statement var2 = var1.createStatement();
        ResultSet var3 = var2.executeQuery(
          "SELECT DISTINCT ActionListId FROM ClassInfo WHERE ActionListId IS NOT NULL AND ActionListId<>'' ORDER BY ActionListId"
        );
      ) {
        while (var3.next()) {
          String var4 = var3.getString(1);
          var0.put(var4, group(var4));
        }

        var13 = Collections.unmodifiableMap(var0);
      }

      return var13;
    } catch (SQLException var12) {
      throw new IllegalStateException("Read class action families failed", var12);
    }
  }

  public static RoleTemplates.Group forClass(String var0) {
    if (var0 == null) {
      return null;
    } else {
      try {
        RoleTemplates.Group var4;
        try (
          Connection var1 = database().open();
          PreparedStatement var2 = var1.prepareStatement("SELECT ActionListId FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1");
        ) {
          var2.setString(1, var0);

          try (ResultSet var3 = var2.executeQuery()) {
            var4 = var3.next() ? group(var3.getString(1)) : null;
          }
        }

        return var4;
      } catch (SQLException var12) {
        throw new IllegalStateException("Read class family failed", var12);
      }
    }
  }

  public static int defaultWeaponItemId(String var0) {
    try {
      int var4;
      try (
        Connection var1 = database().open();
        PreparedStatement var2 = var1.prepareStatement(
          "SELECT MIN(i.row_id) FROM class_default_equipment d JOIN ItemInfo i ON i.Id=d.item_id WHERE d.class_code=? AND d.slot='MAIN_WEAPON'"
        );
      ) {
        var2.setString(1, var0);

        try (ResultSet var3 = var2.executeQuery()) {
          var4 = var3.next() ? var3.getInt(1) : 0;
        }
      }

      return var4;
    } catch (SQLException var12) {
      throw new IllegalStateException("Read default weapon definition failed", var12);
    }
  }

  public static String classCodeOf(byte[] var0) {
    return RoleStaticCodec.decode(var0).staticInfo().classType();
  }

  public static int[] weaponUidForClass(String var0) {
    try {
      int[] var5;
      try (
        Connection var1 = database().open();
        PreparedStatement var2 = var1.prepareStatement("SELECT item_id FROM class_default_equipment WHERE class_code=? AND slot='MAIN_WEAPON'");
      ) {
        var2.setString(1, var0);

        try (ResultSet var3 = var2.executeQuery()) {
          if (!var3.next()) {
            return null;
          }

          int var4 = ItemHash.of(var3.getString(1));
          var5 = new int[]{var4 & 65535, var4 >>> 16, 0};
        }
      }

      return var5;
    } catch (SQLException var12) {
      throw new IllegalStateException("Read weapon prototype failed", var12);
    }
  }

  public static String weaponUidHex(int[] var0) {
    return var0 == null ? "(none)" : String.format("0x%04X%04X%04X", var0[2], var0[1], var0[0]);
  }

  public static record Group(String classCode, int brief, int detail, int equip, int appearance, int attrs) {
  }
}
