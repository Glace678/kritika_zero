// 【模块职责】查询角色动作族与武器模板，按职业唯一解析新手装备。
// 【上游入口与下游输出】由 ClassInfo 与 ItemInfo 生成展示 ID 与原生 UID，和创建角色使用同一入口。
// 【线程模型与不变量】静态数据库与服务端生命周期绑定，只读定义，不分配实际道具。
// 【安全修改指南（供人类与轻量 AI 阅读）】模板变更需复跑 ZenithStarterWeaponRegression 并检查新建角色佩戴槽。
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
import org.jfzr.data.dao.StarterWeapon;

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

  private static StarterWeapon startingWeapon(String classCode) {
    try (Connection connection = database().open()) {
      return StarterWeapon.byCode(connection, classCode);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read default weapon definition failed", failure);
    }
  }

  public static int defaultWeaponItemId(String classCode) {
    StarterWeapon weapon = startingWeapon(classCode);
    return weapon == null ? 0 : weapon.itemRow();
  }

  public static String classCodeOf(byte[] payload) {
    return RoleStaticCodec.decode(payload).staticInfo().classType();
  }

  public static int[] weaponUidForClass(String classCode) {
    StarterWeapon weapon = startingWeapon(classCode);
    if (weapon == null) {
      return null;
    }
    int hash = ItemHash.of(weapon.itemId());
    return new int[] {hash & 65535, hash >>> 16, 0};
  }

  public static String weaponUidHex(int[] numbers) {
    return numbers == null
        ? "(none)"
        : String.format("0x%04X%04X%04X", numbers[2], numbers[1], numbers[0]);
  }

  public static record Group(
      String classCode, int brief, int detail, int equip, int appearance, int attrs) {}
}
