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

  private RoleTemplates() {}

  public static void bindDatabase(Database inputDatabase) {
    database = Objects.requireNonNull(inputDatabase);
  }

  private static Database database() {
    if (database == null) {
      throw new IllegalStateException("Role definitions require an initialized server database");
    } else {
      return database;
    }
  }

  private static RoleTemplates.Group group(String groupKey) {
    return new RoleTemplates.Group(groupKey, 15240, 15724, 56648, 16326, 48117);
  }

  public static Map<String, RoleTemplates.Group> byClassCode() {
    LinkedHashMap orderedLookup = new LinkedHashMap();

    try {
      Map lookup;
      try (Connection connection = database().open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT DISTINCT ActionListId FROM ClassInfo WHERE ActionListId IS NOT NULL AND ActionListId<>'' ORDER BY ActionListId"); ) {
        while (rows.next()) {
          String text = rows.getString(1);
          orderedLookup.put(text, group(text));
        }

        lookup = Collections.unmodifiableMap(orderedLookup);
      }

      return lookup;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read class action families failed", sqlFailure);
    }
  }

  public static RoleTemplates.Group forClass(String forClassKey) {
    if (forClassKey == null) {
      return null;
    } else {
      try {
        RoleTemplates.Group currentGroup;
        try (Connection connection = database().open();
            PreparedStatement findClassInfo =
                connection.prepareStatement(
                    "SELECT ActionListId FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1"); ) {
          findClassInfo.setString(1, forClassKey);

          try (ResultSet rows = findClassInfo.executeQuery()) {
            currentGroup = rows.next() ? group(rows.getString(1)) : null;
          }
        }

        return currentGroup;
      } catch (SQLException sqlFailure) {
        throw new IllegalStateException("Read class family failed", sqlFailure);
      }
    }
  }

  public static int defaultWeaponItemId(String defaultWeaponItemIdKey) {
    try {
      int number;
      try (Connection connection = database().open();
          PreparedStatement findClassDefaultEquipment =
              connection.prepareStatement(
                  "SELECT MIN(i.row_id) FROM class_default_equipment d JOIN ItemInfo i ON i.Id=d.item_id WHERE d.class_code=? AND d.slot='MAIN_WEAPON'"); ) {
        findClassDefaultEquipment.setString(1, defaultWeaponItemIdKey);

        try (ResultSet rows = findClassDefaultEquipment.executeQuery()) {
          number = rows.next() ? rows.getInt(1) : 0;
        }
      }

      return number;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read default weapon definition failed", sqlFailure);
    }
  }

  public static String classCodeOf(byte[] payload) {
    return RoleStaticCodec.decode(payload).staticInfo().classType();
  }

  public static int[] weaponUidForClass(String weaponUidForClassKey) {
    try {
      int[] numbers;
      try (Connection connection = database().open();
          PreparedStatement findClassDefaultEquipment =
              connection.prepareStatement(
                  "SELECT item_id FROM class_default_equipment WHERE class_code=? AND slot='MAIN_WEAPON'"); ) {
        findClassDefaultEquipment.setString(1, weaponUidForClassKey);

        try (ResultSet rows = findClassDefaultEquipment.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          int number = ItemHash.of(rows.getString(1));
          numbers = new int[] {number & 65535, number >>> 16, 0};
        }
      }

      return numbers;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read weapon prototype failed", sqlFailure);
    }
  }

  public static String weaponUidHex(int[] numbers) {
    return numbers == null
        ? "(none)"
        : String.format("0x%04X%04X%04X", numbers[2], numbers[1], numbers[0]);
  }

  public static record Group(
      String classCode, int brief, int detail, int equip, int appearance, int attrs) {}
}
