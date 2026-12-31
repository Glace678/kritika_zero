// 【模块职责】在 L003 切职 SQLite 写事务内主动递增 p3_status_revision，确保无卸装切职也能失效属性快照缓存。
// 【上游入口与下游输出】由 L003SkillStateSupport 与 L003EquipmentCompatibilityService 在写事务内调用；更新 p3_status_revision 表。
// 【线程模型与不变量】严格复用调用方 Connection/WriteTxn，不自建事务或建表；表缺失时安全空操作，事务回滚时自动撤销递增。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L003EquipmentRollbackTest 与 L003SafeZoneAndAoiTest 验证无卸装切职修订号递增。

package org.jfzr.expansion.l003;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;

final class L003StatusRevisionSupport {
  private static final String TABLE_STATUS_REVISION = "p3_status_revision";
  private static final String UPSERT_REVISION_SQL =
      "INSERT INTO p3_status_revision(character_id, revision) VALUES(?, 1)"
          + " ON CONFLICT(character_id) DO UPDATE SET revision = revision + 1";

  private L003StatusRevisionSupport() {}

  static boolean bumpStatusRevisionInTxn(Connection connection, long characterId)
      throws SQLException {
    if (connection == null || characterId <= 0L) {
      return false;
    }
    if (!TradeModels.tableExists(connection, TABLE_STATUS_REVISION)) {
      return false;
    }
    try (PreparedStatement ps = connection.prepareStatement(UPSERT_REVISION_SQL)) {
      ps.setLong(1, characterId);
      ps.executeUpdate();
      return true;
    }
  }
}
