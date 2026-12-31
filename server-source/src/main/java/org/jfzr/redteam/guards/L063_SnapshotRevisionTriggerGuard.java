// 【模块职责】幂等补齐槽位解锁表与角色等级/职业变更的 p3_status_revision 自增触发器。
// 【上游入口与下游输出】供 GearRevisionSchema.revisions 接线调用；基于已有 SQLite 连接安装触发器。
// 【线程模型与不变量】无状态静态工具类，所有触发器使用 IF NOT EXISTS 且带 game_character 存在性检查防外键冲突。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L063_EquipmentSwapStatFuzzTest 验证解锁、升级、转职与缺表跳过路径。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

/**
 * 防御胶囊（L063）：补齐 {@code character_quest_equip_unlock} 与 {@code game_character(level, class_id)}
 * 缺失的 {@code p3_status_revision} 递增触发器，防止 {@code EquipmentLoadoutSnapshot} 返回陈旧缓存。
 */
public final class L063_SnapshotRevisionTriggerGuard {
  private static final String TRIGGER_UNLOCK_INSERT =
      "CREATE TRIGGER IF NOT EXISTS p3_rev_character_quest_equip_unlock_INSERT"
          + " AFTER INSERT ON character_quest_equip_unlock"
          + " BEGIN INSERT INTO p3_status_revision SELECT NEW.character_id,1"
          + " WHERE EXISTS(SELECT 1 FROM game_character WHERE id=NEW.character_id)"
          + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END";

  private static final String TRIGGER_UNLOCK_DELETE =
      "CREATE TRIGGER IF NOT EXISTS p3_rev_character_quest_equip_unlock_DELETE"
          + " AFTER DELETE ON character_quest_equip_unlock"
          + " BEGIN INSERT INTO p3_status_revision SELECT OLD.character_id,1"
          + " WHERE EXISTS(SELECT 1 FROM game_character WHERE id=OLD.character_id)"
          + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END";

  private static final String TRIGGER_CHARACTER_LEVEL_CLASS =
      "CREATE TRIGGER IF NOT EXISTS p3_rev_game_character_level_class"
          + " AFTER UPDATE OF level, class_id ON game_character"
          + " WHEN OLD.level<>NEW.level OR OLD.class_id<>NEW.class_id"
          + " BEGIN INSERT INTO p3_status_revision SELECT NEW.id,1"
          + " WHERE EXISTS(SELECT 1 FROM game_character WHERE id=NEW.id)"
          + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END";

  private L063_SnapshotRevisionTriggerGuard() {}

  /**
   * 检测依赖表与列存在后，幂等安装缺失的状态修订号递增触发器。
   *
   * <p>最小化测试库缺少 {@code p3_status_revision}、{@code game_character} 或 {@code
   * character_quest_equip_unlock} 时按表粒度安全跳过，不抛出异常。
   */
  public static void installMissingRevisionTriggers(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (!TradeModels.tableExists(conn, "p3_status_revision")
        || !TradeModels.tableExists(conn, "game_character")) {
      return;
    }

    boolean hasUnlockTable = TradeModels.tableExists(conn, "character_quest_equip_unlock");
    boolean hasLevelAndClass =
        TradeModels.columnExists(conn, "game_character", "level")
            && TradeModels.columnExists(conn, "game_character", "class_id");

    if (!hasUnlockTable && !hasLevelAndClass) {
      return;
    }

    try (Statement statement = conn.createStatement()) {
      if (hasUnlockTable) {
        statement.execute(TRIGGER_UNLOCK_INSERT);
        statement.execute(TRIGGER_UNLOCK_DELETE);
      }
      if (hasLevelAndClass) {
        statement.execute(TRIGGER_CHARACTER_LEVEL_CLASS);
      }
    }
  }
}
