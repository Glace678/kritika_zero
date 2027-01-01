/* 【模块职责】管理双技能页快照表、分页 SP 元信息与洗点消费账本快照的原子换页与转职清理。
 * 【上游入口与下游输出】P12ProgressionMiscService 切页时调用 swapOnTabChange；CharacterProgressionDao 升级同步 SP；RoleSaveProjection 投影双页 SP；CharacterPromotionDao 转职调用 clearSnapshots。
 * 【线程模型与不变量】所有写方法仅在调用方事务连接内执行，不执行 DDL；保留 character_skill 主键与战斗热路径不变；不删除历史 character_skill_spending 审计行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更快照列或初始页保留条件后运行 SkillTabSwitchRegression、L149SkillResetSyncTest 与 L089_ClassChangeSkillResetRaceTest。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.economy.TradeModels;

/**
 * 技能页快照表事务内读写辅助，保持 {@code character_skill} 作为当前激活页权威表，
 * 并同步隔离双页 SP 余额与未结算洗点消费账本。
 */
public final class SkillTabSnapshotStore {
  public static final String TABLE_NAME = "p12_character_skill_tab_snapshot";
  public static final String META_TABLE_NAME = "p12_character_skill_tab_meta";
  public static final String SPENDING_TABLE_NAME = "p12_character_skill_tab_spending_snapshot";

  private static final String BASE_SKILL_PREDICATE =
      "source IN ('initial', 'Skill.initial', 'init', 'skill-auto-growth')"
          + " OR source LIKE 'promotion:%' OR skill_id LIKE 'RoleSkill_%'";

  /** 切页原子交换结果，供提交后 S2C 刷新推送使用。 */
  public record SwapResult(
      int oldTab,
      int newTab,
      int oldSp,
      int newSp,
      List<String> removedSkills,
      List<Integer> clearedQuickSlots) {}

  private record SpendingEntry(
      String skillId, int oldLevel, int newLevel, int spCost, String createdAt) {}

  private SkillTabSnapshotStore() {}

  /** 在单事务内保存旧页签的技能、SP 与消费账本快照，并恢复或初始化目标页签。 */
  static SwapResult swapOnTabChange(Connection connection, int characterId, int oldTab, int newTab)
      throws SQLException {
    if (oldTab == newTab || connection == null || characterId <= 0) {
      return null;
    }
    if (!TradeModels.tableExists(connection, "character_skill")
        || !TradeModels.tableExists(connection, TABLE_NAME)) {
      return null;
    }
    long nowMillis = System.currentTimeMillis();
    Set<String> oldSkills = readActiveSkillIds(connection, characterId);
    Set<Integer> oldSlots = readActiveQuickSlots(connection, characterId);
    Integer currentSp = readProgressionSkillPoints(connection, characterId);
    long resetMarkLastId = readResetMarkLastId(connection, characterId);
    List<SpendingEntry> activeSpendings = readActiveSpendings(connection, characterId, resetMarkLastId);

    saveActiveTabSnapshot(connection, characterId, oldTab);
    if (currentSp != null) {
      upsertTabMeta(connection, characterId, oldTab, currentSp, resetMarkLastId, nowMillis);
    }
    saveSpendingSnapshot(connection, characterId, oldTab, activeSpendings);

    int newSp;
    if (hasSnapshot(connection, characterId, newTab)) {
      restoreTabSnapshot(connection, characterId, newTab);
      newSp = restoreTabMetaAndLedger(connection, characterId, newTab, currentSp, nowMillis);
    } else {
      initializeEmptyTargetTab(connection, characterId, newTab);
      newSp =
          initializeTabMetaAndLedger(
              connection, characterId, newTab, currentSp, activeSpendings, nowMillis);
    }

    Set<String> newSkills = readActiveSkillIds(connection, characterId);
    Set<Integer> newSlots = readActiveQuickSlots(connection, characterId);
    List<String> removedSkills = diffSkills(oldSkills, newSkills);
    List<Integer> clearedSlots = diffSlots(oldSlots, newSlots);
    int oldSp = currentSp != null ? currentSp : 0;
    return new SwapResult(oldTab, newTab, oldSp, newSp, removedSkills, clearedSlots);
  }

  /** 转职事务内清空该角色的全部双页快照表并将 skill_tab_index 归零。 */
  public static void clearSnapshots(Connection connection, long characterId) throws SQLException {
    if (connection == null || characterId <= 0) {
      return;
    }
    deleteCharacterRows(connection, TABLE_NAME, characterId);
    deleteCharacterRows(connection, META_TABLE_NAME, characterId);
    deleteCharacterRows(connection, SPENDING_TABLE_NAME, characterId);
    if (!TradeModels.tableExists(connection, "p12_progression_state")) {
      return;
    }
    String resetSql =
        "UPDATE p12_progression_state SET state_value = 'TAB', level_value = 0, updated_at = ? "
            + "WHERE character_id = ? AND state_key = ?";
    try (PreparedStatement stmt = connection.prepareStatement(resetSql)) {
      stmt.setLong(1, System.currentTimeMillis());
      stmt.setLong(2, characterId);
      stmt.setString(3, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX);
      stmt.executeUpdate();
    }
  }

  /** 角色升级获得新 SP 时，在同事务内同步递增非激活页快照 SP 池以保持双页总 SP 守恒。 */
  public static void addInactiveTabSkillPoints(
      Connection connection, long characterId, int spDelta) throws SQLException {
    if (connection == null
        || characterId <= 0
        || spDelta <= 0
        || !TradeModels.tableExists(connection, META_TABLE_NAME)) {
      return;
    }
    int activeTab =
        P12ProgressionMiscService.loadSkillTabState(connection, (int) characterId)
                    .selectedTabIndex()
                == 1
            ? 1
            : 0;
    int inactiveTab = activeTab == 0 ? 1 : 0;
    String sql =
        "UPDATE "
            + META_TABLE_NAME
            + " SET skill_points = skill_points + ?, updated_at = ? "
            + "WHERE character_id = ? AND skill_tab_index = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, spDelta);
      stmt.setLong(2, System.currentTimeMillis());
      stmt.setLong(3, characterId);
      stmt.setInt(4, inactiveTab);
      stmt.executeUpdate();
    }
  }

  /** 读取双技能页 SP 投影 [tab0Sp, tab1Sp]，供 RoleSaveProjection 填充 GameSps。 */
  public static int[] loadTabSkillPoints(
      Connection connection,
      int characterId,
      P12ProgressionMiscService.SkillTabState skillTab,
      int activeSkillPoints)
      throws SQLException {
    int activeSp = Math.max(0, activeSkillPoints);
    if (connection == null || characterId <= 0 || skillTab == null || !skillTab.extendSkillTab()) {
      return new int[] {activeSp, 0};
    }
    int activeTab = skillTab.selectedTabIndex() == 1 ? 1 : 0;
    int inactiveTab = activeTab == 0 ? 1 : 0;
    Integer metaSp = readTabMetaSkillPoints(connection, characterId, inactiveTab);
    int inactiveSp;
    if (metaSp != null) {
      inactiveSp = Math.max(0, metaSp);
    } else {
      inactiveSp = Math.addExact(activeSp, readActiveSpentSp(connection, characterId));
    }
    return activeTab == 0 ? new int[] {activeSp, inactiveSp} : new int[] {inactiveSp, activeSp};
  }

  private static int restoreTabMetaAndLedger(
      Connection connection, int characterId, int newTab, Integer fallbackSp, long nowMillis)
      throws SQLException {
    Integer savedSp = readTabMetaSkillPoints(connection, characterId, newTab);
    int newSp = savedSp != null ? Math.max(0, savedSp) : (fallbackSp != null ? fallbackSp : 0);
    if (fallbackSp != null || savedSp != null) {
      upsertProgressionSkillPoints(connection, characterId, newSp);
    }
    long replayCursor = replaySpendingSnapshot(connection, characterId, newTab);
    if (fallbackSp != null || savedSp != null) {
      upsertTabMeta(connection, characterId, newTab, newSp, replayCursor, nowMillis);
    }
    return newSp;
  }

  private static int initializeTabMetaAndLedger(
      Connection connection,
      int characterId,
      int newTab,
      Integer currentSp,
      List<SpendingEntry> oldActiveSpendings,
      long nowMillis)
      throws SQLException {
    int spentSum = 0;
    for (SpendingEntry entry : oldActiveSpendings) {
      spentSum = Math.addExact(spentSum, Math.max(0, entry.spCost()));
    }
    int newSp = currentSp != null ? Math.addExact(Math.max(0, currentSp), spentSum) : 0;
    if (currentSp != null) {
      upsertProgressionSkillPoints(connection, characterId, newSp);
    }
    long maxId = advanceResetMarkToMax(connection, characterId);
    deleteSpendingSnapshot(connection, characterId, newTab);
    if (currentSp != null) {
      upsertTabMeta(connection, characterId, newTab, newSp, maxId, nowMillis);
    }
    return newSp;
  }

  private static long replaySpendingSnapshot(Connection connection, int characterId, int tabIndex)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_skill_spending")
        || !TradeModels.tableExists(connection, "character_skill_reset_mark")) {
      return 0L;
    }
    long baseMaxId = advanceResetMarkToMax(connection, characterId);
    if (!TradeModels.tableExists(connection, SPENDING_TABLE_NAME)) {
      return baseMaxId;
    }
    String readSql =
        "SELECT skill_id, old_level, new_level, sp_cost, created_at FROM "
            + SPENDING_TABLE_NAME
            + " WHERE character_id = ? AND skill_tab_index = ? ORDER BY seq ASC";
    String insertSql =
        "INSERT INTO character_skill_spending "
            + "(character_id, skill_id, old_level, new_level, sp_cost, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?)";
    try (PreparedStatement reader = connection.prepareStatement(readSql);
        PreparedStatement writer = connection.prepareStatement(insertSql)) {
      reader.setInt(1, characterId);
      reader.setInt(2, tabIndex);
      try (ResultSet rows = reader.executeQuery()) {
        while (rows.next()) {
          writer.setInt(1, characterId);
          writer.setString(2, rows.getString(1));
          writer.setInt(3, rows.getInt(2));
          writer.setInt(4, rows.getInt(3));
          writer.setInt(5, rows.getInt(4));
          writer.setString(6, rows.getString(5));
          writer.executeUpdate();
        }
      }
    }
    return baseMaxId;
  }

  private static long advanceResetMarkToMax(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_skill_spending")
        || !TradeModels.tableExists(connection, "character_skill_reset_mark")) {
      return 0L;
    }
    long maxId = readMaxSpendingId(connection, characterId);
    String upsert =
        "INSERT INTO character_skill_reset_mark(character_id, last_id) VALUES(?, ?) "
            + "ON CONFLICT(character_id) DO UPDATE SET last_id = excluded.last_id";
    try (PreparedStatement stmt = connection.prepareStatement(upsert)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, maxId);
      stmt.executeUpdate();
    }
    return maxId;
  }

  private static void saveSpendingSnapshot(
      Connection connection, int characterId, int tabIndex, List<SpendingEntry> entries)
      throws SQLException {
    if (!TradeModels.tableExists(connection, SPENDING_TABLE_NAME)) {
      return;
    }
    deleteSpendingSnapshot(connection, characterId, tabIndex);
    if (entries.isEmpty()) {
      return;
    }
    String insertSql =
        "INSERT INTO "
            + SPENDING_TABLE_NAME
            + " (character_id, skill_tab_index, seq, skill_id, old_level, new_level, sp_cost, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(insertSql)) {
      int seq = 1;
      for (SpendingEntry entry : entries) {
        stmt.setInt(1, characterId);
        stmt.setInt(2, tabIndex);
        stmt.setInt(3, seq++);
        stmt.setString(4, entry.skillId());
        stmt.setInt(5, entry.oldLevel());
        stmt.setInt(6, entry.newLevel());
        stmt.setInt(7, entry.spCost());
        stmt.setString(8, entry.createdAt());
        stmt.executeUpdate();
      }
    }
  }

  private static void deleteSpendingSnapshot(Connection connection, int characterId, int tabIndex)
      throws SQLException {
    if (!TradeModels.tableExists(connection, SPENDING_TABLE_NAME)) {
      return;
    }
    String sql =
        "DELETE FROM "
            + SPENDING_TABLE_NAME
            + " WHERE character_id = ? AND skill_tab_index = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, tabIndex);
      stmt.executeUpdate();
    }
  }

  private static void upsertTabMeta(
      Connection connection,
      int characterId,
      int tabIndex,
      int skillPoints,
      long resetMarkLastId,
      long updatedAt)
      throws SQLException {
    if (!TradeModels.tableExists(connection, META_TABLE_NAME)) {
      return;
    }
    String sql =
        "INSERT INTO "
            + META_TABLE_NAME
            + " (character_id, skill_tab_index, skill_points, reset_mark_last_id, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, skill_tab_index) DO UPDATE SET "
            + "skill_points = excluded.skill_points, "
            + "reset_mark_last_id = excluded.reset_mark_last_id, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, tabIndex);
      stmt.setInt(3, Math.max(0, skillPoints));
      stmt.setLong(4, Math.max(0L, resetMarkLastId));
      stmt.setLong(5, updatedAt);
      stmt.executeUpdate();
    }
  }

  private static Integer readTabMetaSkillPoints(
      Connection connection, int characterId, int tabIndex) throws SQLException {
    if (!TradeModels.tableExists(connection, META_TABLE_NAME)) {
      return null;
    }
    String sql =
        "SELECT skill_points FROM "
            + META_TABLE_NAME
            + " WHERE character_id = ? AND skill_tab_index = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, tabIndex);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : null;
      }
    }
  }

  private static Integer readProgressionSkillPoints(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_progression")) {
      return null;
    }
    String sql = "SELECT skill_points FROM character_progression WHERE character_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : null;
      }
    }
  }

  private static void upsertProgressionSkillPoints(
      Connection connection, int characterId, int skillPoints) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_progression")) {
      return;
    }
    String sql =
        "INSERT INTO character_progression(character_id, skill_points) VALUES(?, ?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "skill_points = excluded.skill_points, updated_at = CURRENT_TIMESTAMP";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, Math.max(0, skillPoints));
      stmt.executeUpdate();
    }
  }

  private static long readResetMarkLastId(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_skill_reset_mark")) {
      return 0L;
    }
    String sql = "SELECT last_id FROM character_skill_reset_mark WHERE character_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
      }
    }
  }

  private static long readMaxSpendingId(Connection connection, int characterId)
      throws SQLException {
    String sql = "SELECT COALESCE(MAX(id), 0) FROM character_skill_spending WHERE character_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
      }
    }
  }

  private static List<SpendingEntry> readActiveSpendings(
      Connection connection, int characterId, long afterIdExclusive) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_skill_spending")) {
      return List.of();
    }
    String sql =
        "SELECT skill_id, old_level, new_level, sp_cost, COALESCE(created_at, CURRENT_TIMESTAMP) "
            + "FROM character_skill_spending WHERE character_id = ? AND id > ? ORDER BY id ASC";
    List<SpendingEntry> entries = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, afterIdExclusive);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          entries.add(
              new SpendingEntry(
                  rows.getString(1),
                  rows.getInt(2),
                  rows.getInt(3),
                  rows.getInt(4),
                  rows.getString(5)));
        }
      }
    }
    return entries;
  }

  private static int readActiveSpentSp(Connection connection, int characterId) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_skill_spending")) {
      return 0;
    }
    long lastId = readResetMarkLastId(connection, characterId);
    String sql =
        "SELECT COALESCE(SUM(sp_cost), 0) FROM character_skill_spending "
            + "WHERE character_id = ? AND id > ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, lastId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? Math.max(0, rows.getInt(1)) : 0;
      }
    }
  }

  private static Set<String> readActiveSkillIds(Connection connection, int characterId)
      throws SQLException {
    Set<String> skills = new LinkedHashSet<>();
    String sql = "SELECT skill_id FROM character_skill WHERE character_id = ? ORDER BY skill_id";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          skills.add(rows.getString(1));
        }
      }
    }
    return skills;
  }

  private static Set<Integer> readActiveQuickSlots(Connection connection, int characterId)
      throws SQLException {
    Set<Integer> slots = new LinkedHashSet<>();
    String sql =
        "SELECT slot_order FROM character_skill WHERE character_id = ? AND slot_order IS NOT NULL "
            + "ORDER BY slot_order";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          slots.add(rows.getInt(1));
        }
      }
    }
    return slots;
  }

  private static List<String> diffSkills(Set<String> before, Set<String> after) {
    List<String> removed = new ArrayList<>();
    for (String skill : before) {
      if (!after.contains(skill)) {
        removed.add(skill);
      }
    }
    return List.copyOf(removed);
  }

  private static List<Integer> diffSlots(Set<Integer> before, Set<Integer> after) {
    List<Integer> cleared = new ArrayList<>();
    for (Integer slot : before) {
      if (!after.contains(slot)) {
        cleared.add(slot);
      }
    }
    return List.copyOf(cleared);
  }

  private static void deleteCharacterRows(
      Connection connection, String tableName, long characterId) throws SQLException {
    if (!TradeModels.tableExists(connection, tableName)) {
      return;
    }
    try (PreparedStatement stmt =
        connection.prepareStatement("DELETE FROM " + tableName + " WHERE character_id = ?")) {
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
