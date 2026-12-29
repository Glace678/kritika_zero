/* 【模块职责】管理 P12 物品改造域扩展表的独立提交 DDL 初始化守卫。
 * 【上游入口与下游输出】供 StarEngraveService 等同包服务在业务事务前调用，提交 p12_item_star_engrave 系列表结构。
 * 【线程模型与不变量】按 Database 维度弱引用缓存 SchemaGuard；DDL 经独立 runAtomic 提交后才置位 committed，防止业务回滚撤销建表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构后运行 StarEngraveServiceRegression 验证首次拒写回滚后表仍持久存在。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

final class P12TransformStateSchema {
  private static final WeakHashMap<Database, SchemaGuard> GUARDS = new WeakHashMap<>();

  private static final String[] STAR_ENGRAVE_DDL = {
    "CREATE TABLE IF NOT EXISTS p12_item_star_engrave ("
        + "character_id INTEGER NOT NULL,"
        + "item_row_id INTEGER NOT NULL,"
        + "star_level INTEGER NOT NULL DEFAULT 0 CHECK(star_level >= 0),"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, item_row_id))",
    "CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces ("
        + "character_id INTEGER NOT NULL,"
        + "item_row_id INTEGER NOT NULL,"
        + "piece_slot INTEGER NOT NULL CHECK(piece_slot >= 0),"
        + "active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0, 1)),"
        + "attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count >= 0),"
        + "updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY (character_id, item_row_id, piece_slot))"
  };

  private P12TransformStateSchema() {}

  private static final class SchemaGuard {
    private volatile boolean starEngraveCommitted;
  }

  private static synchronized SchemaGuard guardFor(Database database) {
    return GUARDS.computeIfAbsent(database, ignored -> new SchemaGuard());
  }

  static void ensureStarEngraveSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    SchemaGuard guard = guardFor(stateDao.database());
    if (guard.starEngraveCommitted) {
      return;
    }
    synchronized (guard) {
      if (guard.starEngraveCommitted) {
        return;
      }
      stateDao.runAtomic(
          true,
          connection -> {
            executeDdl(connection, STAR_ENGRAVE_DDL);
            return null;
          });
      guard.starEngraveCommitted = true;
    }
  }

  private static void executeDdl(Connection connection, String[] statements) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      for (String ddl : statements) {
        statement.execute(ddl);
      }
    }
  }
}
