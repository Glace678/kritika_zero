// 【模块职责】维护 P12 装备养成扩展表的独立建表提交状态，避免业务回滚撤销 DDL。
// 【上游入口与下游输出】BaseStatusProgressionService 首次写入前调用 ensureBaseStatusSchema 建表。
// 【线程模型与不变量】按 Database 弱引用隔离，仅在独立事务 COMMIT 返回后发布 committed=true。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增表须先独立提交，改动后运行 BaseStatusProgressionRegression 验证回滚免疫。

package org.jfzr.feature;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

public final class BaseStatusSchema {
  private static final String CREATE_BASE_STATUS_STATE_SQL =
      "CREATE TABLE IF NOT EXISTS p12_base_status_state ("
          + "character_id INTEGER NOT NULL, "
          + "instance_id INTEGER NOT NULL, "
          + "base_status_id TEXT NOT NULL, "
          + "current_value REAL NOT NULL DEFAULT 0, "
          + "value REAL GENERATED ALWAYS AS (current_value) VIRTUAL, "
          + "increase_steps INTEGER NOT NULL DEFAULT 0, "
          + "override_count INTEGER NOT NULL DEFAULT 0, "
          + "block_expiration_ms INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, instance_id))";

  private static final String ADD_VALUE_COLUMN_SQL =
      "ALTER TABLE p12_base_status_state "
          + "ADD COLUMN value REAL GENERATED ALWAYS AS (current_value) VIRTUAL";

  private static final WeakHashMap<Database, BaseStatusSchema> GUARDS =
      new WeakHashMap<>();

  private volatile boolean baseStatusCommitted;

  private BaseStatusSchema() {}

  private static synchronized BaseStatusSchema forDatabase(Database database) {
    return GUARDS.computeIfAbsent(database, ignored -> new BaseStatusSchema());
  }

  public static void ensureBaseStatusSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    BaseStatusSchema guard = forDatabase(stateDao.database());
    if (!guard.baseStatusCommitted) {
      guard.commitBaseStatusSchema(stateDao);
    }
  }

  private synchronized void commitBaseStatusSchema(P12WaveStateDao stateDao) {
    if (baseStatusCommitted) {
      return;
    }
    stateDao.runAtomic(
        true,
        connection -> {
          try (Statement statement = connection.createStatement()) {
            statement.execute(CREATE_BASE_STATUS_STATE_SQL);
            if (!hasValueColumn(statement)) {
              statement.execute(ADD_VALUE_COLUMN_SQL);
            }
          }
          return null;
        });
    baseStatusCommitted = true;
  }

  private static boolean hasValueColumn(Statement statement) throws SQLException {
    try (ResultSet columns = statement.executeQuery("PRAGMA table_xinfo(p12_base_status_state)")) {
      while (columns.next()) {
        if ("value".equalsIgnoreCase(columns.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }
}
