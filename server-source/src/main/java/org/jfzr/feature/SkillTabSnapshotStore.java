/* 【模块职责】管理双技能页快照表、分页 SP 元信息与未结算消费账本的原子换页、升级增量同步与转职清理。
 * 【上游入口与下游输出】P12ProgressionMiscService 切页时调用 swapOnTabChange；CharacterProgressionDao 升级调用 addSkillPointsToInactiveTabs；RoleSaveProjection 调用 loadTabSkillPoints；CharacterPromotionDao 转职调用 clearSnapshots。
 * 【线程模型与不变量】所有写方法仅在调用方事务连接内执行，不执行 DDL；不删改历史已结算 character_skill_spending 审计记录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更快照列、SP 守恒或重放逻辑后运行 SkillTabSwitchRegression 与 L149SkillResetSyncTest。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.economy.TradeModels;

/**
 * 技能页快照表、分页 SP 与消费账本事务内读写辅助，保持 {@code character_skill} 作为当前激活页权威表。
 */
public final class SkillTabSnapshotStore {
  public static final String TABLE_NAME = "p12_character_skill_tab_snapshot";
  public static final String META_TABLE = "p12_character_skill_tab_meta";
  public static final String SPENDING_SNAPSHOT_TABLE =
      "p12_character_skill_tab_spending_snapshot";

  private static final String BASE_SKILL_PREDICATE =
      "source IN ('initial', 'Skill.initial', 'init', 'skill-auto-growth')"
          + " OR source LIKE 'promotion:%' OR skill_id LIKE 'RoleSkill_%'";

  private SkillTabSnapshotStore() {}

  /** 在单事务内保存旧页签的技能、SP 与消费账本快照，并恢复或初始化目标页签。 */
  static void swapOnTabChange(Connection connection, int characterId, int oldTab, int newTab)
      throws SQLException {
    if (oldTab == newTab || connection == null || characterId <= 0) {
      return;
    }
    if (!TradeModels.tableExists(connection, "character_skill")
        || !TradeModels.tableExists(connection, TABLE_NAME)) {
      return;
    }
    long nowMillis = System.currentTimeMillis();
    Integer oldSp = SkillTabLedgerSql.readProgressionSkillPoints(connection, characterId);
    long resetMark = SkillTabLedgerSql.readResetMark(connection, characterId);
    List<SkillTabLedgerSql.SpendingRow> oldSpending =
        SkillTabLedgerSql.readActiveSpendingRows(connection, characterId, resetMark);
    int oldActiveSpent = SkillTabLedgerSql.sumSpendingCost(oldSpending);

    saveActiveTabSnapshot(connection, characterId, oldTab);
    SkillTabLedgerSql.saveSpendingSnapshot(connection, characterId, oldTab, oldSpending);
    if (oldSp != null) {
      SkillTabLedgerSql.upsertTabMeta(connection, characterId, oldTab, oldSp, resetMark, nowMillis);
    }
    if (hasSnapshot(connection, characterId, newTab)) {
      restoreExistingTab(connection, characterId, newTab, oldSp, oldActiveSpent, nowMillis);
      return;
    }
    initializeBlankTab(
        connection, characterId, newTab, oldSp, oldActiveSpent, oldSpending, nowMillis);
  }

  /** 角色升级新增 SP 时，将增量同步递增至非激活页的元信息快照，保持双页总 SP 守恒。 */
  public static void addSkillPointsToInactiveTabs(
      Connection connection, long characterId, int spDelta) throws SQLException {
    if (connection == null
        || characterId <= 0L
        || spDelta <= 0
        || !TradeModels.tableExists(connection, META_TABLE)) {
      return;
    }
    int activeTab =
        P12ProgressionMiscService.loadSkillTabState(connection, (int) characterId)
            .selectedTabIndex();
    String sql =
        "UPDATE "
            + META_TABLE
            + " SET skill_points = skill_points + ?, updated_at = ?"
            + " WHERE character_id = ? AND skill_tab_index != ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, spDelta);
      stmt.setLong(2, System.currentTimeMillis());
      stmt.setLong(3, characterId);
      stmt.setInt(4, activeTab);
      stmt.executeUpdate();
    }
  }

  /** 只读查询角色双页 SP 投影 {@code [tab0Sp, tab1Sp]}，无副作用。 */
  public static int[] loadTabSkillPoints(
      Connection connection,
      int characterId,
      P12ProgressionMiscService.SkillTabState skillTab,
      int activeSkillPoints)
      throws SQLException {
    int safeActiveSp = Math.max(0, activeSkillPoints);
    if (skillTab == null || !skillTab.extendSkillTab() || connection == null || characterId <= 0) {
      return new int[] {safeActiveSp, 0};
    }
    int activeTab = skillTab.selectedTabIndex() == 1 ? 1 : 0;
    int inactiveTab = activeTab == 0 ? 1 : 0;
    Integer savedInactive =
        SkillTabLedgerSql.readTabMetaSkillPoints(connection, characterId, inactiveTab);
    int inactiveSp =
        savedInactive != null
            ? Math.max(0, savedInactive)
            : Math.addExact(safeActiveSp, SkillTabLedgerSql.readActiveSpentSp(connection, characterId));
    return activeTab == 0 ? new int[] {safeActiveSp, inactiveSp} : new int[] {inactiveSp, safeActiveSp};
  }

  /** 转职事务内清空全部双页快照表并将 {@code skill_tab_index} 重置为 0。 */
  public static void clearSnapshots(Connection connection, long characterId) throws SQLException {
    if (connection == null || characterId <= 0L) {
      return;
    }
    SkillTabLedgerSql.deleteCharacterRows(connection, TABLE_NAME, characterId);
    SkillTabLedgerSql.deleteCharacterRows(connection, META_TABLE, characterId);
    SkillTabLedgerSql.deleteCharacterRows(connection, SPENDING_SNAPSHOT_TABLE, characterId);
    if (!TradeModels.tableExists(connection, "p12_progression_state")) {
      return;
    }
    String resetTabSql =
        "UPDATE p12_progression_state SET state_value = 'TAB', level_value = 0, updated_at = ?"
            + " WHERE character_id = ? AND state_key = ?";
    try (PreparedStatement stmt = connection.prepareStatement(resetTabSql)) {
      stmt.setLong(1, System.currentTimeMillis());
      stmt.setLong(2, characterId);
      stmt.setString(3, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX);
      stmt.executeUpdate();
    }
  }

  private static void restoreExistingTab(
      Connection connection,
      int characterId,
      int newTab,
      Integer oldSp,
      int oldActiveSpent,
      long nowMillis)
      throws SQLException {
    restoreTabSnapshot(connection, characterId, newTab);
    Integer targetSp = SkillTabLedgerSql.readTabMetaSkillPoints(connection, characterId, newTab);
    if (targetSp == null && oldSp != null) {
      targetSp = Math.addExact(oldSp, oldActiveSpent);
    }
    if (targetSp != null) {
      SkillTabLedgerSql.updateProgressionSkillPoints(connection, characterId, targetSp);
    }
    long newResetMark = SkillTabLedgerSql.replaySpendingSnapshot(connection, characterId, newTab);
    if (targetSp != null) {
      SkillTabLedgerSql.upsertTabMeta(
          connection, characterId, newTab, targetSp, newResetMark, nowMillis);
    }
  }

  private static void initializeBlankTab(
      Connection connection,
      int characterId,
      int newTab,
      Integer oldSp,
      int oldActiveSpent,
      List<SkillTabLedgerSql.SpendingRow> oldSpending,
      long nowMillis)
      throws SQLException {
    revertPaidBaseSkillLevels(connection, characterId, oldSpending);
    initializeEmptyTargetTab(connection, characterId, newTab);
    Integer initialSp = oldSp != null ? Math.addExact(oldSp, oldActiveSpent) : null;
    if (initialSp != null) {
      SkillTabLedgerSql.updateProgressionSkillPoints(connection, characterId, initialSp);
    }
    long maxId = SkillTabLedgerSql.advanceResetMarkToMax(connection, characterId);
    SkillTabLedgerSql.saveSpendingSnapshot(connection, characterId, newTab, List.of());
    if (initialSp != null) {
      SkillTabLedgerSql.upsertTabMeta(connection, characterId, newTab, initialSp, maxId, nowMillis);
    }
  }

  private static void revertPaidBaseSkillLevels(
      Connection connection, int characterId, List<SkillTabLedgerSql.SpendingRow> oldSpending)
      throws SQLException {
    if (oldSpending.isEmpty()) {
      return;
    }
    Map<String, Integer> baseLevels = new LinkedHashMap<>();
    for (SkillTabLedgerSql.SpendingRow row : oldSpending) {
      baseLevels.putIfAbsent(row.skillId(), row.oldLevel());
    }
    String updateSql =
        "UPDATE character_skill SET level = ?, updated_at = CURRENT_TIMESTAMP"
            + " WHERE character_id = ? AND skill_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      for (Map.Entry<String, Integer> entry : baseLevels.entrySet()) {
        if (entry.getValue() <= 0) {
          continue;
        }
        stmt.setInt(1, entry.getValue());
        stmt.setInt(2, characterId);
        stmt.setString(3, entry.getKey());
        stmt.executeUpdate();
      }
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
        "INSERT INTO "
            + TABLE_NAME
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
            + "FROM "
            + TABLE_NAME
            + " WHERE character_id = ? AND skill_tab_index = ?";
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
