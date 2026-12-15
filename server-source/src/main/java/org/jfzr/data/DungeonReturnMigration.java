/*
 * 【模块职责】补齐副本登记的返回坐标列。
 * 【上游入口与下游输出】GameplayMigration 检查 character_dungeon_entry 表结构再加列。
 * 【线程模型与不变量】单个事务提交；缺表时报错回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成库验证缺表和部分列存在，不查真实角色落点。
 */
package org.jfzr.data;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;

public final class DungeonReturnMigration {
  private DungeonReturnMigration() {}

  public static void apply(Database database) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        HashSet members = new HashSet();

        try (ResultSet rows =
            statement.executeQuery("PRAGMA table_info(character_dungeon_entry)")) {
          while (rows.next()) {
            members.add(rows.getString("name"));
          }
        }

        if (members.isEmpty()) {
          throw new IllegalStateException(
              "Dungeon-entry schema must exist before return-point migration");
        }

        for (String text :
            List.of("origin_sector TEXT", "origin_x REAL", "origin_y REAL", "origin_z REAL")) {
          if (!members.contains(text.split(" ")[0])) {
            statement.execute("ALTER TABLE character_dungeon_entry ADD COLUMN " + text);
          }
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate dungeon return coordinates failed", currentFailure);
    }
  }
}
