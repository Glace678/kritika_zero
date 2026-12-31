/* 【模块职责】双技能页 SP 守恒与快照清理防御胶囊，消除空页签付费等级复制、Tab 1 洗点报废与转职页签残留。
 * 【上游入口与下游输出】供 P12ProgressionMiscService 切页、SkillResetSync 洗点与 CharacterPromotionDao 转职在既有写事务内调用。
 * 【线程模型与不变量】无状态静态入口，严格复用调用方 Connection，不另开连接、不执行 DDL、不引入进程内全局锁；保留 extend_skill_tab 权限不变。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 SQL 或谓词后构建 server.jar 并运行 org.jfzr.redteam.race.L089_SkillTabResetRaceTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.SkillTabSnapshotStore;

/**
 * L089 双技能页 SP 守恒与快照清理防御胶囊。
 */
public final class L089_SkillTabConservationGuard {
  private static final String SNAPSHOT_TABLE = SkillTabSnapshotStore.TABLE_NAME;
  private static final String PROGRESSION_STATE_TABLE = "p12_progression_state";
  private static final String STATE_SKILL_TAB_INDEX =
      P12ProgressionMiscService.STATE_SKILL_TAB_INDEX;

  private static final String BASE_SKILL_PREDICATE =
      "source IN ('initial', 'Skill.initial', 'init', 'skill-auto-growth')"
          + " OR source LIKE 'promotion:%' OR skill_id LIKE 'RoleSkill_%'";

  private L089_SkillTabConservationGuard() {}

  /**
   * 事务内安全切页：保存旧页快照；若目标页已有快照则恢复，否则先将已付费升级的基础技能回退至未付费基础等级再初始化目标页快照。
   */
  public static void swapOnTabChangeSafe(
      Connection connection, int characterId, int oldTab, int newTab) throws SQLException {
    if (oldTab == newTab || connection == null || characterId <= 0) {
      return;
    }
    if ((oldTab != 0 && oldTab != 1) || (newTab != 0 && newTab != 1)) {
      throw new IllegalArgumentException("Unsupported skill tab index");
    }
    if (!TradeModels.tableExists(connection, "character_skill")
        || !TradeModels.tableExists(connection, SNAPSHOT_TABLE)) {
      return;
    }
    saveActiveTabSnapshot(connection, characterId, oldTab);
    if (hasSnapshot(connection, characterId, newTab)) {
      restoreTabSnapshot(connection, characterId, newTab);
      return;
    }
    initializeEmptyTargetTabSafe(connection, characterId, newTab);
  }

  /**
   * 洗点写事务内预归一化与快照清理：若当前激活页为 Tab 1 且存在 Tab 0 快照，先恢复 Tab 0 至 character_skill，
   * 随后清空所有技能页快照并将 skill_tab_index 重置为 0（外层 WriteTxn 失败时随事务一并回滚）。
   */
  public static void prepareAndPurgeOnReset(Connection connection, long characterId)
      throws SQLException {
    if (connection == null || characterId <= 0) {
      return;
    }
    if (TradeModels.tableExists(connection, PROGRESSION_STATE_TABLE)
        && TradeModels.tableExists(connection, "character_skill")
        && TradeModels.tableExists(connection, SNAPSHOT_TABLE)) {
      int currentTab = querySkillTabIndex(connection, characterId);
      if (currentTab == 1 && hasSnapshot(connection, characterId, 0)) {
        restoreTabSnapshot(connection, characterId, 0);
      }
    }
    clearSnapshotsAndResetTabIndex(connection, characterId, System.currentTimeMillis());
  }

  /**
   * 清空角色全部技能页快照，并在 p12_progression_state 存在时将 skill_tab_index 原子重置为 0（保留 extend_skill_tab）。
   */
  public static void clearSnapshotsAndResetTabIndex(
      Connection connection, long characterId, long nowMillis) throws SQLException {
    if (connection == null || characterId <= 0) {
      return;
    }
    SkillTabSnapshotStore.clearSnapshots(connection, characterId);
    if (!TradeModels.tableExists(connection, PROGRESSION_STATE_TABLE)) {
      return;
    }
    String upsertSql =
        "INSERT INTO " + PROGRESSION_STATE_TABLE
            + " (character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, 'TAB', 0, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, level_value = 0, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsertSql)) {
      stmt.setLong(1, characterId);
      stmt.setString(2, STATE_SKILL_TAB_INDEX);
      stmt.setLong(3, nowMillis);
      stmt.executeUpdate();
    }
  }

  private static void initializeEmptyTargetTabSafe(
      Connection connection, long characterId, int tabIndex) throws SQLException {
    revertPaidBaseSkills(connection, characterId);
    String trimSql =
        "DELETE FROM character_skill WHERE character_id = ? AND NOT ("
            + BASE_SKILL_PREDICATE + ")";
    try (PreparedStatement trim = connection.prepareStatement(trimSql)) {
      trim.setLong(1, characterId);
      trim.executeUpdate();
    }
    saveActiveTabSnapshot(connection, characterId, tabIndex);
  }

  private static void revertPaidBaseSkills(Connection connection, long characterId)
      throws SQLException {
    Map<String, Integer> unpaidBaseLevels = readUnpaidBaseLevels(connection, characterId);
    if (unpaidBaseLevels.isEmpty()) {
      return;
    }
    String downgradeSql =
        "UPDATE character_skill SET level = ?, updated_at = CURRENT_TIMESTAMP "
            + "WHERE character_id = ? AND skill_id = ? AND level > ? AND ("
            + BASE_SKILL_PREDICATE + ")";
    String removeSql =
        "DELETE FROM character_skill WHERE character_id = ? AND skill_id = ? AND ("
            + BASE_SKILL_PREDICATE + ")";
    try (PreparedStatement downgrade = connection.prepareStatement(downgradeSql);
        PreparedStatement remove = connection.prepareStatement(removeSql)) {
      for (Map.Entry<String, Integer> entry : unpaidBaseLevels.entrySet()) {
        applyBaseRevert(downgrade, remove, characterId, entry.getKey(), entry.getValue());
      }
    }
  }

  private static void applyBaseRevert(
      PreparedStatement downgrade,
      PreparedStatement remove,
      long characterId,
      String skillId,
      int baseLevel) throws SQLException {
    if (baseLevel > 0) {
      downgrade.setInt(1, baseLevel);
      downgrade.setLong(2, characterId);
      downgrade.setString(3, skillId);
      downgrade.setInt(4, baseLevel);
      downgrade.executeUpdate();
      return;
    }
    remove.setLong(1, characterId);
    remove.setString(2, skillId);
    remove.executeUpdate();
  }

  private static Map<String, Integer> readUnpaidBaseLevels(
      Connection connection, long characterId) throws SQLException {
    Map<String, Integer> baseLevels = new LinkedHashMap<>();
    if (!TradeModels.tableExists(connection, "character_skill_spending")) {
      return baseLevels;
    }
    long watermark = readResetWatermark(connection, characterId);
    String sql =
        "SELECT skill_id, MIN(old_level) FROM character_skill_spending "
            + "WHERE character_id = ? AND id > ? GROUP BY skill_id";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, watermark);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          baseLevels.put(rows.getString(1), Math.max(0, rows.getInt(2)));
        }
      }
    }
    return baseLevels;
  }

  private static long readResetWatermark(Connection connection, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_skill_reset_mark")) {
      return 0L;
    }
    String sql = "SELECT last_id FROM character_skill_reset_mark WHERE character_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static int querySkillTabIndex(Connection connection, long characterId)
      throws SQLException {
    String sql =
        "SELECT level_value FROM " + PROGRESSION_STATE_TABLE
            + " WHERE character_id = ? AND state_key = ? "
            + "AND typeof(level_value) = 'integer' LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setString(2, STATE_SKILL_TAB_INDEX);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void saveActiveTabSnapshot(Connection connection, long characterId, int tabIndex)
      throws SQLException {
    try (PreparedStatement deleteOld =
        connection.prepareStatement(
            "DELETE FROM " + SNAPSHOT_TABLE + " WHERE character_id = ? AND skill_tab_index = ?")) {
      deleteOld.setLong(1, characterId);
      deleteOld.setInt(2, tabIndex);
      deleteOld.executeUpdate();
    }
    String copySql =
        "INSERT INTO " + SNAPSHOT_TABLE
            + " (character_id, skill_tab_index, skill_id, level, source, slot_order, updated_at) "
            + "SELECT character_id, ?, skill_id, level, COALESCE(source, ''), slot_order,"
            + " COALESCE(updated_at, datetime('now')) "
            + "FROM character_skill WHERE character_id = ?";
    try (PreparedStatement copy = connection.prepareStatement(copySql)) {
      copy.setInt(1, tabIndex);
      copy.setLong(2, characterId);
      copy.executeUpdate();
    }
  }

  private static boolean hasSnapshot(Connection connection, long characterId, int tabIndex)
      throws SQLException {
    String sql =
        "SELECT 1 FROM " + SNAPSHOT_TABLE
            + " WHERE character_id = ? AND skill_tab_index = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setInt(2, tabIndex);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void restoreTabSnapshot(Connection connection, long characterId, int tabIndex)
      throws SQLException {
    try (PreparedStatement clearActive =
        connection.prepareStatement("DELETE FROM character_skill WHERE character_id = ?")) {
      clearActive.setLong(1, characterId);
      clearActive.executeUpdate();
    }
    String restoreSql =
        "INSERT INTO character_skill "
            + "(character_id, skill_id, level, source, slot_order, created_at, updated_at) "
            + "SELECT character_id, skill_id, level, source, slot_order,"
            + " COALESCE(updated_at, datetime('now')), COALESCE(updated_at, datetime('now')) "
            + "FROM " + SNAPSHOT_TABLE + " WHERE character_id = ? AND skill_tab_index = ?";
    try (PreparedStatement restore = connection.prepareStatement(restoreSql)) {
      restore.setLong(1, characterId);
      restore.setInt(2, tabIndex);
      restore.executeUpdate();
    }
  }
}
