// 【模块职责】建立升级奖励、印记槽位和钱包三张既有表。
// 【上游入口与下游输出】升级与印记事务提交前复用这组固定 SQL。
// 【线程模型与不变量】只操作调用者提供的连接，不自行提交或打开额外事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】在空隔离库和已有记录的库中验证幂等；按完整 SQL 保存约束。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;

final class ProgressionSchema {
  private ProgressionSchema() {}

  static void ensureSchema(Connection connection) throws SQLException {
    try (var st = connection.createStatement()) {
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_levelup_reward (
                    character_id INTEGER NOT NULL,
                    reward_level INTEGER NOT NULL,
                    claimed_at INTEGER NOT NULL,
                    PRIMARY KEY (character_id, reward_level)
                )
                """);
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_imprinting_slot (
                    character_id INTEGER NOT NULL,
                    slot_type INTEGER NOT NULL,
                    imprinting_id TEXT NOT NULL,
                    imprinting_grade INTEGER NOT NULL,
                    instance_id INTEGER,
                    PRIMARY KEY (character_id, slot_type)
                )
                """);
      ensureImprintingSlotInstanceColumn(connection);
      st.execute(
          """
                CREATE UNIQUE INDEX IF NOT EXISTS idx_p8_imprinting_slot_instance
                    ON p8_imprinting_slot(instance_id)
                    WHERE instance_id IS NOT NULL
                """);
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_imprinting_wallet (
                    character_id INTEGER PRIMARY KEY,
                    coin_count INTEGER NOT NULL DEFAULT 0 CHECK(coin_count >= 0)
                )
                """);
    }
  }

  private static void ensureImprintingSlotInstanceColumn(Connection connection) throws SQLException {
    try (var st = connection.createStatement();
        var cols = st.executeQuery("PRAGMA table_info(p8_imprinting_slot)")) {
      while (cols.next()) {
        if ("instance_id".equalsIgnoreCase(cols.getString("name"))) {
          return;
        }
      }
      st.execute("ALTER TABLE p8_imprinting_slot ADD COLUMN instance_id INTEGER");
    }
  }

  static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }

      return statement.executeUpdate();
    }
  }
}
