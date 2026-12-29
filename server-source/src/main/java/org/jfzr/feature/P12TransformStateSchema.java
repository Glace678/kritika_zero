/* 【模块职责】管理 P12 装备槽解锁审计表的独立提交 DDL 初始化。
 * 【上游入口与下游输出】EquipSlotUnlockService 在业务事务前调用，向 P12WaveStateDao 提交审计表结构。
 * 【线程模型与不变量】按 Database 维护 WeakHashMap 守卫；仅在独立 runAtomic 成功返回后置 committed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增表 DDL 必须幂等且先于可回滚业务事务提交，运行 EquipSlotUnlockRegression 验证。
 */

package org.jfzr.feature;

import java.sql.Statement;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

final class P12TransformStateSchema {
  private static final String EQUIP_SLOT_UNLOCK_AUDIT_DDL =
      "CREATE TABLE IF NOT EXISTS p12_equip_slot_unlock_audit ("
          + "character_id INTEGER NOT NULL,"
          + "equip_part TEXT NOT NULL,"
          + "tab_index INTEGER NOT NULL,"
          + "slot_index INTEGER NOT NULL,"
          + "gold_cost INTEGER NOT NULL DEFAULT 0,"
          + "item_id TEXT NOT NULL DEFAULT '',"
          + "item_count INTEGER NOT NULL DEFAULT 0,"
          + "unlocked_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, equip_part))";

  private static final WeakHashMap<Database, SchemaGuard> GUARDS = new WeakHashMap<>();

  private P12TransformStateSchema() {}

  static void ensureEquipSlotUnlockSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    guardFor(stateDao.database()).ensureEquipSlotUnlock(stateDao);
  }

  private static synchronized SchemaGuard guardFor(Database database) {
    return GUARDS.computeIfAbsent(database, ignored -> new SchemaGuard());
  }

  private static final class SchemaGuard {
    private volatile boolean equipSlotUnlockCommitted;

    void ensureEquipSlotUnlock(P12WaveStateDao stateDao) {
      if (equipSlotUnlockCommitted) {
        return;
      }
      synchronized (this) {
        if (equipSlotUnlockCommitted) {
          return;
        }
        stateDao.runAtomic(
            true,
            connection -> {
              try (Statement statement = connection.createStatement()) {
                statement.execute(EQUIP_SLOT_UNLOCK_AUDIT_DDL);
              }
              return null;
            });
        equipSlotUnlockCommitted = true;
      }
    }
  }
}
