/* 【模块职责】管理 P12 道具变换域附加表结构与每库首次独立 DDL 提交。
 * 【上游入口与下游输出】供 ReforgeDiceService 在业务事务前独立建表，输出 p12_dice_reforge_state。
 * 【线程模型与不变量】按 Database 隔离同步初始化；仅在独立 runAtomic 提交返回后发布 committed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增表须保持纯附加并跑 ReforgeDiceRegression 的回滚免疫用例。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

final class P12TransformStateSchema {
  private static final String DICE_REFORGE_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS p12_dice_reforge_state ("
          + "character_id INTEGER NOT NULL,"
          + "instance_id INTEGER NOT NULL,"
          + "option_slot INTEGER NOT NULL,"
          + "event_option_id TEXT NOT NULL,"
          + "reforge_count INTEGER NOT NULL DEFAULT 1,"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, instance_id, option_slot))";

  private static final WeakHashMap<Database, P12TransformStateSchema> DATABASES =
      new WeakHashMap<>();

  private volatile boolean diceReforgeCommitted;

  private P12TransformStateSchema() {}

  private static synchronized P12TransformStateSchema forDatabase(Database database) {
    return DATABASES.computeIfAbsent(database, ignored -> new P12TransformStateSchema());
  }

  static void ensureDiceReforgeSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    P12TransformStateSchema guard = forDatabase(stateDao.database());
    if (!guard.diceReforgeCommitted) {
      guard.commitDiceReforgeOnce(stateDao);
    }
  }

  private synchronized void commitDiceReforgeOnce(P12WaveStateDao stateDao) {
    if (diceReforgeCommitted) {
      return;
    }
    stateDao.runAtomic(
        true,
        connection -> {
          createDiceReforgeTable(connection);
          return null;
        });
    diceReforgeCommitted = true;
  }

  private static void createDiceReforgeTable(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(DICE_REFORGE_TABLE_DDL);
    }
  }
}
