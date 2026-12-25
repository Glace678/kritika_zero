/* 【模块职责】初始化装备槽映射和解锁条件。
 * 【上游入口与下游输出】GameplayMigration 从 equipment_slot_defaults.sql 写 equipment_slot_map。
 * 【线程模型与不变量】建表、补 required_unlock 和导入都在单连接事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】检验旧列兼容及缺资源；目录不等于穿戴授权。
 */

package org.jfzr.data;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

public final class EquipmentActionMigration {
  private EquipmentActionMigration() {}

  private static boolean hasUnlockColumn(Statement statement) throws SQLException {
    try (var columns = statement.executeQuery("PRAGMA table_info(equipment_slot_map)")) {
      while (columns.next()) {
        if ("required_unlock".equalsIgnoreCase(columns.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  public static void apply(Database database) {
    InventoryStartupStep.EQUIPMENT.apply(database);
  }

  static void populate(Connection connection) throws Exception {
    try (var statement = connection.createStatement()) {
      statement.execute(
          ("CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT NOT NULL,"
              + "tab_index INTEGER NOT NULL,slot_index INTEGER NOT NULL,inventory_tab TEXT NOT NULL,"
              + "enabled INTEGER NOT NULL DEFAULT 0,required_unlock TEXT,UNIQUE(tab_index,slot_index))"));

      if (!hasUnlockColumn(statement)) {
        statement.execute("ALTER TABLE equipment_slot_map ADD COLUMN required_unlock TEXT");
      }
      InventoryStartupStep.executeResource(
          statement, "/equipment_slot_defaults.sql", "Missing equipment slot definitions");
    }
  }
}
