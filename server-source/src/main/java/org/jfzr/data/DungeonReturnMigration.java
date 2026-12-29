/* 【模块职责】补齐副本登记的返回坐标列。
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
import java.util.Set;
import org.jfzr.data.dao.TransactionRollback;

public final class DungeonReturnMigration {
  private DungeonReturnMigration() {}

  public static void apply(Database database) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        Set<String> members = columns(statement);

        if (members.isEmpty()) {
          throw new IllegalStateException(
              "Dungeon-entry schema must exist before return-point migration");
        }

        addMissingColumns(statement, members);

        connection.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate dungeon return coordinates failed", currentFailure);
    }
  }

  private static void addMissingColumns(Statement statement, Set<String> members)
      throws java.sql.SQLException {
    for (String text :
        List.of("origin_sector TEXT", "origin_x REAL", "origin_y REAL", "origin_z REAL")) {
      if (!members.contains(text.split(" ")[0])) {
        statement.execute("ALTER TABLE character_dungeon_entry ADD COLUMN " + text);
      }
    }
  }

  private static Set<String> columns(Statement statement) throws java.sql.SQLException {
    Set<String> members = new HashSet<>();
    try (ResultSet rows = statement.executeQuery("PRAGMA table_info(character_dungeon_entry)")) {
      while (rows.next()) {
        members.add(rows.getString("name"));
      }
    }
    return members;
  }
}
