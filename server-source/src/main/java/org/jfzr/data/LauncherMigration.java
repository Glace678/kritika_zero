/*
 * 【模块职责】补启动器默认配置及经验事件字段。
 * 【上游入口与下游输出】GameplayMigration 写 gameplay_setting，检查 character_exp_event 再补列。
 * 【线程模型与不变量】种子与列变更一并提交，已有键保留。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成库测试旧字段和自定义项，不重算经验。
 */
package org.jfzr.data;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

public final class LauncherMigration {
  private LauncherMigration() {}

  public static void apply(Database database) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);
      statement.execute(
          "INSERT OR IGNORE INTO gameplay_setting(key,value,source)"
              + " VALUES('progression.experience_multiplier','3','ISSUE-081 launcher default')");
      add(connection, "base_amount", "INTEGER");
      add(connection, "multiplier", "INTEGER");
      connection.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Launcher migration failed", failure);
    }
  }

  private static void add(Connection connection, String addKey, String inputAddKey)
      throws Exception {
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(character_exp_event)"); ) {
      while (rows.next()) {
        if (rows.getString("name").equals(addKey)) {
          return;
        }
      }
    }

    try (Statement currentStatement = connection.createStatement()) {
      currentStatement.execute(
          "ALTER TABLE character_exp_event ADD COLUMN " + addKey + " " + inputAddKey);
    }
  }
}
