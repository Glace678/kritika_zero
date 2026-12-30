// 【模块职责】统一解析新建角色主武器，以 ClassInfo 的显式槽位为准，禁止按历史行号猜物品。
// 【上游入口与下游输出】装备创建和角色预览共用同一解析器；只返回唯一、可在 1 级装备的主武器定义。
// 【线程模型与不变量】只读调用者的连接；缺配置、重名或矛盾均不授予，无权改写既有仓库和装备。
// 【安全修改指南（供人类与轻量 AI 阅读）】先跑 ZenithStarterWeaponRegression，再核验并发选角和不同职业的实际装备与面板。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;

public record StarterWeapon(int itemRow, String itemId) {
  private static final String SLOT = "MAIN_WEAPON";
  private static final String FIELDS =
      "SELECT Id,ClassType,ActionListId,DefaultEquipment_key,DefaultEquipment_value_key FROM ClassInfo WHERE ";
  private static final Pattern LIMIT = Pattern.compile("\\(\\s*1\\s*,\\s*[1-9]\\d*\\s*\\)");

  private record Definition(String code, String family, String slots, String items) {}

  public static StarterWeapon byType(Connection connection, int type) throws SQLException {
    return find(connection, FIELDS + "CAST(ClassType AS TEXT)=?", Integer.toString(type));
  }

  public static StarterWeapon byCode(Connection connection, String code) throws SQLException {
    return find(connection, FIELDS + "Id=?", code);
  }

  private static StarterWeapon find(Connection connection, String query, String key) throws SQLException {
    Definition row;
    try (var statement = connection.prepareStatement(query)) {
      statement.setString(1, key);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        row = new Definition(rows.getString(1), rows.getString(3), rows.getString(4), rows.getString(5));
        if (rows.next()) {
          return null;
        }
      }
    }
    if (row.slots == null && row.items == null) {
      return inherited(connection, row);
    }
    String id = mainSlot(row.slots, row.items);
    return id == null ? null : lookup(connection, id);
  }

  private static String mainSlot(String slotText, String itemText) {
    if (slotText == null || itemText == null) {
      return null;
    }
    String[] slots = slotText.split("\\|", -1);
    String[] items = itemText.split("\\|", -1);
    if (slots.length != items.length) {
      return null;
    }
    String chosen = null;
    for (int i = 0; i < slots.length; i++) {
      if (SLOT.equals(slots[i])) {
        if (chosen != null || items[i].isBlank()) {
          return null;
        }
        chosen = items[i];
      }
    }
    return chosen;
  }

  private static StarterWeapon inherited(Connection connection, Definition row) throws SQLException {
    if (row.code == null || row.family == null || row.family.equals(row.code)) {
      return null;
    }
    String present = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='class_template'";
    try (var check = connection.prepareStatement(present); var exists = check.executeQuery()) {
      if (!exists.next()) {
        return null;
      }
    }
    String query = "SELECT t.main_weapon,t.promotions,c.DefaultEquipment_key,c.DefaultEquipment_value_key"
        + " FROM class_template t JOIN ClassInfo c ON c.Id=t.class_code"
        + " AND CAST(c.ClassType AS INT)=t.class_type WHERE t.class_code=?";
    try (var family = connection.prepareStatement(query)) {
      family.setString(1, row.family);
      try (var rows = family.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String item = mainSlot(rows.getString(3), rows.getString(4));
        String promotions = rows.getString(2);
        if (item == null || !item.equals(rows.getString(1)) || promotions == null || rows.next()) {
          return null;
        }
        String expected = normalizeClassCode(row.code);
        boolean matched = !expected.isEmpty() && Arrays.stream(promotions.split(";"))
            .anyMatch(entry -> normalizeClassCode(entry).equals(expected));
        if (!matched) {
          return null;
        }
        return lookup(connection, item);
      }
    }
  }

  private static String normalizeClassCode(String code) {
    return code.replace("_", "").toUpperCase(Locale.ROOT);
  }

  private static StarterWeapon lookup(Connection connection, String id) throws SQLException {
    String sql = "SELECT row_id,EquipInfo_EquipPart,EquipInfo_LimitLevel FROM ItemInfo WHERE Id=?";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setString(1, id);
      try (var rows = statement.executeQuery()) {
        if (!rows.next() || !SLOT.equals(rows.getString(2))) {
          return null;
        }
        int itemRow = rows.getInt(1);
        String limit = rows.getString(3);
        if (itemRow < 1 || limit == null || !LIMIT.matcher(limit).matches() || rows.next()) {
          return null;
        }
        return new StarterWeapon(itemRow, id);
      }
    }
  }
}
