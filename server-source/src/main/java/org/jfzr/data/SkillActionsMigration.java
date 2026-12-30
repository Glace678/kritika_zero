/* 【模块职责】为快捷栏、技能事件和转职后的重置边界创建数据表。
 * 【上游入口与下游输出】GameplayMigration 创建快捷栏和技能事件表，转职记录更新技能重置标记。
 * 【线程模型与不变量】触发器与历史补条由同一事务安装；已有标记保留。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成转职记录验证触发器、历史标记和故障回滚。
 */

package org.jfzr.data;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.dao.TransactionRollback;

public final class SkillActionsMigration {
  private SkillActionsMigration() {}

  public static void apply(Database database) {
    try (Connection connection = database.open()) {
      connection.setAutoCommit(false);
      try {
        install(connection);
        fillMissingMarkers(connection);
        connection.commit();
      } catch (SQLException | RuntimeException failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (SQLException | RuntimeException failure) {
      throw new IllegalStateException("Migrate skill actions failed", failure);
    }
  }

  private static void install(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute("""
          CREATE TABLE IF NOT EXISTS character_item_quick_slot(
            character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL DEFAULT 0,slot INTEGER NOT NULL,
            item_id TEXT NOT NULL,PRIMARY KEY(character_id,skill_tab,slot))
          """);
      statement.execute("""
          CREATE TABLE IF NOT EXISTS character_quick_slot_state(
            character_id INTEGER PRIMARY KEY,initialized INTEGER NOT NULL DEFAULT 1,
            manually_changed INTEGER NOT NULL DEFAULT 0)
          """);
      statement.execute("""
          CREATE TABLE IF NOT EXISTS character_skill_event(
            serial INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,
            skill_id TEXT NOT NULL,event_id TEXT NOT NULL,UNIQUE(character_id,skill_id,event_id))
          """);
      statement.execute("""
          CREATE TABLE IF NOT EXISTS character_skill_spending(
            id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,
            skill_id TEXT NOT NULL,old_level INTEGER NOT NULL,new_level INTEGER NOT NULL,
            sp_cost INTEGER NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)
          """);
      statement.execute("""
          CREATE TABLE IF NOT EXISTS character_skill_reset_mark(
            character_id INTEGER PRIMARY KEY,last_id INTEGER NOT NULL)
          """);
      statement.execute("""
          CREATE TRIGGER IF NOT EXISTS skill_reset_on_promotion
          AFTER INSERT ON character_class_change BEGIN
            INSERT INTO character_skill_reset_mark
            SELECT NEW.character_id,coalesce(max(id),0) FROM character_skill_spending
            WHERE character_id=NEW.character_id
            ON CONFLICT(character_id) DO UPDATE SET last_id=excluded.last_id;
          END
          """);
    }
  }

  private static Map<Long, Long> missingMarkers(Connection connection) throws SQLException {
    String sql = """
        SELECT h.character_id,coalesce(max(s.id),0)
        FROM character_class_change h
        LEFT JOIN character_skill_spending s ON s.character_id=h.character_id AND s.created_at<=h.created_at
        WHERE NOT EXISTS(SELECT 1 FROM character_skill_reset_mark m WHERE m.character_id=h.character_id)
        GROUP BY h.character_id
        """;
    var markers = new LinkedHashMap<Long, Long>();
    try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        markers.put(rows.getLong(1), rows.getLong(2));
      }
    }
    return markers;
  }

  private static void fillMissingMarkers(Connection connection) throws SQLException {
    var markers = missingMarkers(connection);
    if (markers.isEmpty()) {
      return;
    }
    try (var insert = connection.prepareStatement("INSERT INTO character_skill_reset_mark(character_id,last_id) VALUES(?,?)");
        var read = connection.prepareStatement("SELECT last_id FROM character_skill_reset_mark WHERE character_id=?")) {
      for (var marker : markers.entrySet()) {
        saveMarker(insert, read, marker.getKey(), marker.getValue());
      }
    }
  }

  private static void saveMarker(java.sql.PreparedStatement insert, java.sql.PreparedStatement read,
      long character, long spending) throws SQLException {
    insert.setLong(1, character);
    insert.setLong(2, spending);
    if (insert.executeUpdate() != 1) {
      throw new SQLException("Missing historical skill reset marker: " + character);
    }
    read.setLong(1, character);
    try (var row = read.executeQuery()) {
      if (!row.next() || row.getLong(1) != spending) {
        throw new SQLException("Changed historical skill reset marker: " + character);
      }
    }
  }
}
