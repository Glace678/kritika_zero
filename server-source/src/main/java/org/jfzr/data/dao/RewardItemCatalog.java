// 【模块职责】按原版物品表和库存分页映射读取奖励投放条件与堆叠定义。
// 【上下游】限时挑战、签到轮盘和 RewardInventory 在自己的连接与事务上查询。
// 【不变量】缺少老库可选表不假装能投放，PENDING 不可入包，业务 SQL 故障不吞掉。
// 【复核】核对正常投放、缺表、悬空表结构和重复物品行的既有选择顺序。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;

public final class RewardItemCatalog {
  record Definition(long rowId, int tab, int maxStack, int maxPossession, String grade, double durability) {}

  private static final String ITEM_TAB =
      " FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab"
          + " AND m.code<>'PENDING' WHERE i.Id=?";
  private static final String REQUIRED_TABLES = """
      SELECT COUNT(*) FROM sqlite_master
      WHERE type='table' AND name IN ('character_inventory', 'character_inventory_expansion',
          'InventoryExtendLevelInfo', 'ItemInfo', 'inventory_tab_map')
      """;

  private RewardItemCatalog() {}

  public static boolean canGrant(Connection connection, String itemId) throws SQLException {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    try (var schema = connection.createStatement(); var rows = schema.executeQuery(REQUIRED_TABLES)) {
      rows.next();
      if (rows.getInt(1) != 5) {
        return false;
      }
    }
    try (var item = connection.prepareStatement("SELECT 1" + ITEM_TAB + " LIMIT 1")) {
      item.setString(1, itemId);
      try (var rows = item.executeQuery()) {
        return rows.next();
      }
    }
  }

  static Definition require(Connection connection, String itemId) throws SQLException {
    String sql = "SELECT i.row_id, m.tab_value, i.MaxStackCount, i.MaxPossessionLimit,"
        + " i.Grade, i.EquipInfo_MaxDurability" + ITEM_TAB + " ORDER BY i.row_id LIMIT 1";
    try (var item = connection.prepareStatement(sql)) {
      item.setString(1, itemId);
      try (var row = item.executeQuery()) {
        if (!row.next()) {
          throw new IllegalArgumentException("Unknown reward item or inventory tab: " + itemId);
        }
        return new Definition(row.getLong(1), row.getInt(2), Math.max(1, row.getInt(3)),
            row.getInt(4), row.getString(5), row.getDouble(6));
      }
    }
  }
}
