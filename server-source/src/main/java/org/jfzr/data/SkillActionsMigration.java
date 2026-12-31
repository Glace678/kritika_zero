/* 【模块职责】为快捷栏、技能事件和转职后的重置边界创建数据表。
 * 【上游入口与下游输出】GameplayMigration 建 character_item_quick_slot 等，并在 character_class_change 后记录技能重置标记。
 * 【线程模型与不变量】触发器与历史补条由同一事务安装；失败回滚，已有标记不覆盖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成转职记录验证触发器与已有历史，不能实际重置玩家技能。
 */

package org.jfzr.data;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

public final class SkillActionsMigration {
  private SkillActionsMigration() {}

  public static void apply(Database database) {
    try {
      try (Connection connection = database.open();
          Statement statement = connection.createStatement(); ) {
        connection.setAutoCommit(false);

        try {
          statement.execute(
              "CREATE TABLE IF NOT EXISTS character_item_quick_slot(character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL DEFAULT 0,slot INTEGER NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(character_id,skill_tab,slot))");
          statement.execute(
              "CREATE TABLE IF NOT EXISTS character_quick_slot_state(character_id INTEGER PRIMARY KEY,initialized INTEGER NOT NULL DEFAULT 1,manually_changed INTEGER NOT NULL DEFAULT 0)");
          statement.execute(
              "CREATE TABLE IF NOT EXISTS character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,event_id TEXT NOT NULL,UNIQUE(character_id,skill_id,event_id))");
          statement.execute(
              "CREATE TABLE IF NOT EXISTS character_skill_spending(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,old_level INTEGER NOT NULL,new_level INTEGER NOT NULL,sp_cost INTEGER NOT NULL,awakening_point_cost INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
          ensureAwakeningPointCostColumn(connection);
          statement.execute(
              "CREATE TABLE IF NOT EXISTS character_skill_reset_mark(character_id INTEGER PRIMARY KEY,last_id INTEGER NOT NULL)");
          statement.execute(
              "CREATE TRIGGER IF NOT EXISTS skill_reset_on_promotion AFTER INSERT ON character_class_change BEGIN INSERT INTO character_skill_reset_mark SELECT NEW.character_id,coalesce(max(id),0) FROM character_skill_spending WHERE character_id=NEW.character_id ON CONFLICT(character_id) DO UPDATE SET last_id=excluded.last_id; END");
          statement.execute(
              "INSERT OR IGNORE INTO character_skill_reset_mark SELECT h.character_id,coalesce(max(s.id),0) FROM character_class_change h LEFT JOIN character_skill_spending s ON s.character_id=h.character_id AND s.created_at<=h.created_at GROUP BY h.character_id");
          connection.commit();
        } catch (Exception failure) {
          connection.rollback();
          throw failure;
        }
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate skill actions failed", currentFailure);
    }
  }

  public static boolean hasSpendingColumn(Connection connection, String columnName)
      throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet columns = statement.executeQuery("PRAGMA table_info(character_skill_spending)")) {
      while (columns.next()) {
        if (columnName.equalsIgnoreCase(columns.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }

  public static void ensureAwakeningPointCostColumn(Connection connection) throws SQLException {
    if (hasSpendingColumn(connection, "awakening_point_cost")) {
      return;
    }
    try (Statement statement = connection.createStatement()) {
      statement.execute(
          "ALTER TABLE character_skill_spending ADD COLUMN awakening_point_cost INTEGER NOT NULL DEFAULT 0");
    }
  }
}
