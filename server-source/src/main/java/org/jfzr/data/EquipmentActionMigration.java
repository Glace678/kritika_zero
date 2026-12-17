/*
 * 【模块职责】初始化装备槽映射和解锁条件。
 * 【上游入口与下游输出】GameplayMigration 从 equipment_slot_defaults.sql 写 equipment_slot_map。
 * 【线程模型与不变量】建表、补 required_unlock 和导入都在单连接事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】检验旧列兼容及缺资源；目录不等于穿戴授权。
 */
package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
    try {
      try (Connection connection = database.open();
          Statement statement = connection.createStatement(); ) {
        connection.setAutoCommit(false);
        statement.execute(
            "CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT NOT NULL,tab_index INTEGER NOT NULL,slot_index INTEGER NOT NULL,inventory_tab TEXT NOT NULL,enabled INTEGER NOT NULL DEFAULT 0,required_unlock TEXT,UNIQUE(tab_index,slot_index))");

        if (!hasUnlockColumn(statement)) {
          statement.execute("ALTER TABLE equipment_slot_map ADD COLUMN required_unlock TEXT");
        }

        try (InputStream input =
            EquipmentActionMigration.class.getResourceAsStream("/equipment_slot_defaults.sql")) {
          if (input == null) {
            throw new IllegalStateException("Missing equipment slot definitions");
          }

          for (String text :
              Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
            statement.execute(text);
          }
        }

        connection.commit();
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Equipment slot migration failed", currentFailure);
    }
  }
}
