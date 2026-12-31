/* 【模块职责】管理双技能页快照表 p12_character_skill_tab_snapshot 的原子换页与转职清理。
 * 【上游入口与下游输出】P12ProgressionMiscService 切页时调用 swapOnTabChange；CharacterPromotionDao 转职时调用 clearSnapshots。
 * 【线程模型与不变量】所有写方法仅在调用方事务连接内执行，不执行 DDL；保留 character_skill 主键与战斗热路径不变。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更快照列或初始页保留条件后运行 SkillTabSwitchRegression 与 ActorMiscRoutesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;

/**
 * 技能页快照表事务内读写辅助，保持 {@code character_skill} 作为当前激活页权威表。
 */
public final class SkillTabSnapshotStore {
  public static final String TABLE_NAME = "p12_character_skill_tab_snapshot";

  private static final String BASE_SKILL_PREDICATE =
      "source IN ('initial', 'Skill.initial', 'init', 'skill-auto-growth')"
          + " OR source LIKE 'promotion:%' OR skill_id LIKE 'RoleSkill_%'";

  private SkillTabSnapshotStore() {}

  /** 在单事务内保存旧页签的 character_skill 快照，并恢复或初始化目标页签。 */
  static void swapOnTabChange(Connection connection, int characterId, int oldTab, int newTab)
      throws SQLException {
    if (oldTab == newTab || connection == null || characterId <= 0) {
      return;
    }
    if (!TradeModels.tableExists(connection, "character_skill")
        || !TradeModels.tableExists(connection, TABLE_NAME)) {
      return;
    }
    saveActiveTabSnapshot(connection, characterId, oldTab);
    if (hasSnapshot(connection, characterId, newTab)) {
      restoreTabSnapshot(connection, characterId, newTab);
      return;
    }
    initializeEmptyTargetTab(connection, characterId, newTab);
  }

  /** 转职事务内清空该角色的技能页快照，防止切页还原转职前旧职业技能。 */
  public static void clearSnapshots(Connection connection, long characterId) throws SQLException {
    if (connection == null || characterId <= 0 || !TradeModels.tableExists(connection, TABLE_NAME)) {
      return;
    }
    try (PreparedStatement stmt =
        connection.prepareStatement("DELETE FROM " + TABLE_NAME + " WHERE character_id = ?")) {
      stmt.setLong(1, characterId);
      stmt.executeUpdate();
    }
  }

  private static void saveActiveTabSnapshot(Connection connection, int characterId, int tabIndex)
      throws SQLException {
    try (PreparedStatement deleteOld =
        connection.prepareStatement(
            "DELETE FROM " + TABLE_NAME + " WHERE character_id = ? AND skill_tab_index = ?")) {
      deleteOld.setInt(1, characterId);
      deleteOld.setInt(2, tabIndex);
      deleteOld.executeUpdate();
    }
    String copySql =
        "INSERT INTO " + TABLE_NAME
            + " (character_id, skill_tab_index, skill_id, level, source, slot_order, updated_at) "
            + "SELECT character_id, ?, skill_id, level, source, slot_order,"
            + " COALESCE(updated_at, datetime('now')) "
            + "FROM character_skill WHERE character_id = ?";
    try (PreparedStatement copy = connection.prepareStatement(copySql)) {
      copy.setInt(1, tabIndex);
      copy.setInt(2, characterId);
      copy.executeUpdate();
    }
  }

  private static boolean hasSnapshot(Connection connection, int characterId, int tabIndex)
      throws SQLException {
    String sql =
        "SELECT 1 FROM " + TABLE_NAME + " WHERE character_id = ? AND skill_tab_index = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, tabIndex);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void restoreTabSnapshot(Connection connection, int characterId, int tabIndex)
      throws SQLException {
    try (PreparedStatement clearActive =
        connection.prepareStatement("DELETE FROM character_skill WHERE character_id = ?")) {
      clearActive.setInt(1, characterId);
      clearActive.executeUpdate();
    }
    String restoreSql =
        "INSERT INTO character_skill "
            + "(character_id, skill_id, level, source, slot_order, created_at, updated_at) "
            + "SELECT character_id, skill_id, level, source, slot_order,"
            + " COALESCE(updated_at, datetime('now')), COALESCE(updated_at, datetime('now')) "
            + "FROM " + TABLE_NAME + " WHERE character_id = ? AND skill_tab_index = ?";
    try (PreparedStatement restore = connection.prepareStatement(restoreSql)) {
      restore.setInt(1, characterId);
      restore.setInt(2, tabIndex);
      restore.executeUpdate();
    }
  }

  private static void initializeEmptyTargetTab(Connection connection, int characterId, int tabIndex)
      throws SQLException {
    String trimSql =
        "DELETE FROM character_skill WHERE character_id = ? AND NOT (" + BASE_SKILL_PREDICATE + ")";
    try (PreparedStatement trim = connection.prepareStatement(trimSql)) {
      trim.setInt(1, characterId);
      trim.executeUpdate();
    }
    saveActiveTabSnapshot(connection, characterId, tabIndex);
  }
}
