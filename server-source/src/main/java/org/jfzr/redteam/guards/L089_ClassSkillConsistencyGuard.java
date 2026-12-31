/* 【模块职责】在 BEGIN IMMEDIATE 写事务内校验角色真实职业、重载初始技能并清理跨职业残留。
 * 【上游入口与下游输出】供 ClassSkillDao.ensureInitialSkills 单行委托或既有写事务调用，输出 ConsistencyResult。
 * 【线程模型与不变量】无进程内全局锁，依赖 SQLite BEGIN IMMEDIATE 串行化；严禁删除 RoleSkill_% 等系统技能。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 L089_ClassChangeSkillResetRaceTest 验证 32 线程转职交错与手动槽保留。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.SkillGrowthDao;
import org.jfzr.data.dao.TransactionRollback;

/**
 * 生产级防御胶囊：阻断 {@link ClassSkillDao#ensureInitialSkills(long, String)} 的事务外预读 TOCTOU 竞态。
 */
public final class L089_ClassSkillConsistencyGuard {
  private static final String RESOLVE_CLASS_SQL =
      "SELECT ch.class_id, ci.Id FROM game_character ch"
          + " JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER) = ch.class_id"
          + " WHERE ch.id = ? ORDER BY ci.row_id LIMIT 1";

  private static final String INITIAL_SKILLS_SQL =
      "SELECT DISTINCT Id FROM Skill"
          + " WHERE (OwnerClassType = ? OR ('|' || COALESCE(UsableClassTypeList, '') || '|'"
          + " LIKE '%|' || ? || '|%'))"
          + " AND CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER) <= 1"
          + " ORDER BY CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER), Id";

  private static final String DEFAULT_QUICK_SLOTS_SQL =
      "SELECT skill_id FROM promotion_default_quick_slot WHERE class_id = ? ORDER BY slot";

  private static final String CHARACTER_SKILLS_WITH_OWNER_SQL =
      "SELECT cs.skill_id, s.OwnerClassType, s.UsableClassTypeList"
          + " FROM character_skill cs LEFT JOIN Skill s ON s.Id = cs.skill_id"
          + " WHERE cs.character_id = ?";

  private L089_ClassSkillConsistencyGuard() {}

  public record ConsistencyResult(
      long characterId,
      String requestedClassCode,
      String authoritativeClassCode,
      int authoritativeClassId,
      boolean staleClassDetected,
      List<String> purgedStaleSkills,
      boolean applied) {
    static ConsistencyResult skipped(long characterId, String requestedClassCode) {
      return new ConsistencyResult(
          characterId, requestedClassCode, null, -1, false, List.of(), false);
    }
  }

  private record AuthoritativeClass(int classId, String classCode) {}

  /**
   * 对齐 {@link ClassSkillDao#ensureInitialSkills(long, String)} 的独立事务入口。
   */
  public static ConsistencyResult ensureInitialSkillsConsistent(
      Database db, long characterId, String requestedClassCode) {
    Objects.requireNonNull(db, "Database must not be null");
    try (Connection connection = db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("PRAGMA busy_timeout=5000");
      tx.execute("BEGIN IMMEDIATE");
      try {
        ConsistencyResult result =
            ensureInitialSkillsConsistent(connection, characterId, requestedClassCode);
        tx.execute("COMMIT");
        return result;
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Initialize character skills failed", currentFailure);
    }
  }

  /**
   * 复用调用方已开启的 SQLite 写事务连接执行职业一致性校验与初始技能幂等修复。
   */
  public static ConsistencyResult ensureInitialSkillsConsistent(
      Connection connection, long characterId, String requestedClassCode) throws Exception {
    Objects.requireNonNull(connection, "Connection must not be null");
    AuthoritativeClass authoritative = resolveAuthoritativeClass(connection, characterId);
    if (authoritative == null) {
      return ConsistencyResult.skipped(characterId, requestedClassCode);
    }

    String authoritativeClass = authoritative.classCode();
    boolean staleRequest =
        requestedClassCode == null || !requestedClassCode.equals(authoritativeClass);

    List<String> entries = loadInitialSkillIds(connection, authoritativeClass);
    LinkedHashMap<String, Integer> orderedLookup = new LinkedHashMap<>();
    List<String> defaultSlots = loadDefaultQuickSlotSkills(connection, authoritativeClass);
    for (int index = 0; index < defaultSlots.size(); index++) {
      String skillId = defaultSlots.get(index);
      orderedLookup.put(skillId, index + 1);
      if (!entries.contains(skillId)) {
        entries.add(skillId);
      }
    }

    List<String> purgedSkills = purgeForeignClassSkills(connection, characterId, authoritativeClass);
    if (hasCharacterSkills(connection, characterId)) {
      repairInitialSkillRows(connection, characterId, entries);
      initializeMissingDefaultSlots(connection, characterId, orderedLookup);
      SkillGrowthDao.synchronize(connection, characterId);
    } else {
      seedInitialSkills(connection, characterId, entries, orderedLookup);
      SkillGrowthDao.synchronize(connection, characterId);
      initializeMissingDefaultSlots(connection, characterId, orderedLookup);
    }

    return new ConsistencyResult(
        characterId,
        requestedClassCode,
        authoritativeClass,
        authoritative.classId(),
        staleRequest,
        List.copyOf(purgedSkills),
        true);
  }

  private static AuthoritativeClass resolveAuthoritativeClass(
      Connection connection, long characterId) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(RESOLVE_CLASS_SQL)) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String classCode = rows.getString(2);
        if (classCode == null || classCode.isBlank()) {
          return null;
        }
        return new AuthoritativeClass(rows.getInt(1), classCode);
      }
    }
  }

  private static List<String> loadInitialSkillIds(Connection connection, String classCode)
      throws SQLException {
    var entries = new ArrayList<String>();
    try (PreparedStatement query = connection.prepareStatement(INITIAL_SKILLS_SQL)) {
      query.setString(1, classCode);
      query.setString(2, classCode);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }
    }
    return entries;
  }

  private static List<String> loadDefaultQuickSlotSkills(Connection connection, String classCode)
      throws SQLException {
    var entries = new ArrayList<String>();
    try (PreparedStatement query = connection.prepareStatement(DEFAULT_QUICK_SLOTS_SQL)) {
      query.setString(1, classCode);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }
    }
    return entries;
  }

  private static List<String> purgeForeignClassSkills(
      Connection connection, long characterId, String authoritativeClass) throws SQLException {
    var toDelete = new ArrayList<String>();
    try (PreparedStatement query = connection.prepareStatement(CHARACTER_SKILLS_WITH_OWNER_SQL)) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          String skillId = rows.getString(1);
          String ownerClass = rows.getString(2);
          String usableList = rows.getString(3);
          if (isForeignClassSkill(skillId, ownerClass, usableList, authoritativeClass)) {
            toDelete.add(skillId);
          }
        }
      }
    }
    if (toDelete.isEmpty()) {
      return toDelete;
    }
    try (PreparedStatement delete =
        connection.prepareStatement(
            "DELETE FROM character_skill WHERE character_id = ? AND skill_id = ?")) {
      for (String skillId : toDelete) {
        delete.setLong(1, characterId);
        delete.setString(2, skillId);
        delete.addBatch();
      }
      delete.executeBatch();
    }
    return toDelete;
  }

  private static boolean isForeignClassSkill(
      String skillId, String ownerClass, String usableList, String authoritativeClass) {
    if (ClassSkillDao.isSystemSkill(skillId)) {
      return false;
    }
    if (ownerClass == null || ownerClass.isBlank() || "UNKNOWN".equals(ownerClass)) {
      return false;
    }
    if (authoritativeClass.equals(ownerClass)) {
      return false;
    }
    if (usableList != null && !usableList.isBlank()) {
      String wrapped = "|" + usableList + "|";
      if (wrapped.contains("|" + authoritativeClass + "|")) {
        return false;
      }
    }
    return true;
  }

  private static boolean hasCharacterSkills(Connection connection, long characterId)
      throws SQLException {
    try (PreparedStatement query =
        connection.prepareStatement("SELECT 1 FROM character_skill WHERE character_id = ? LIMIT 1")) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void repairInitialSkillRows(
      Connection connection, long characterId, List<String> entries) throws SQLException {
    String guardSql =
        "SELECT 1 FROM character_quick_slot_state WHERE character_id = ?"
            + " UNION ALL SELECT 1 FROM character_skill WHERE character_id = ?"
            + " AND source NOT IN ('initial','Skill.initial','skill-auto-growth') LIMIT 1";
    try (PreparedStatement check = connection.prepareStatement(guardSql)) {
      check.setLong(1, characterId);
      check.setLong(2, characterId);
      try (ResultSet rows = check.executeQuery()) {
        if (rows.next()) {
          return;
        }
      }
    }
    String insertSql =
        "INSERT OR IGNORE INTO"
            + " character_skill(character_id,skill_id,level,source,created_at,updated_at)"
            + " VALUES(?,?,1,'Skill.initial',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)";
    try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
      for (String skillId : entries) {
        insert.setLong(1, characterId);
        insert.setString(2, skillId);
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  private static void seedInitialSkills(
      Connection connection,
      long characterId,
      List<String> entries,
      Map<String, Integer> orderedLookup)
      throws SQLException {
    String insertSql =
        "INSERT OR IGNORE INTO"
            + " character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at)"
            + " VALUES(?,?,1,'Skill.initial',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)";
    try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
      for (String skillId : entries) {
        insert.setLong(1, characterId);
        insert.setString(2, skillId);
        Integer slot = orderedLookup.get(skillId);
        if (slot == null) {
          insert.setNull(3, Types.INTEGER);
        } else {
          insert.setInt(3, slot);
        }
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  private static void initializeMissingDefaultSlots(
      Connection connection, long characterId, Map<String, Integer> orderedLookup)
      throws SQLException {
    if (hasQuickSlotState(connection, characterId)) {
      return;
    }
    boolean alreadyConfigured =
        hasExistingQuickSlotAssignment(connection, characterId)
            || hasUserAdjustedDefaultSlots(connection, characterId, orderedLookup);
    if (!alreadyConfigured) {
      applyDefaultQuickSlots(connection, characterId, orderedLookup);
    }
    try (PreparedStatement insert =
        connection.prepareStatement(
            "INSERT INTO character_quick_slot_state(character_id) VALUES(?)")) {
      insert.setLong(1, characterId);
      insert.executeUpdate();
    }
  }

  private static boolean hasQuickSlotState(Connection connection, long characterId)
      throws SQLException {
    try (PreparedStatement query =
        connection.prepareStatement(
            "SELECT 1 FROM character_quick_slot_state WHERE character_id = ?")) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasExistingQuickSlotAssignment(Connection connection, long characterId)
      throws SQLException {
    String sql =
        "SELECT 1 FROM character_skill WHERE character_id = ? AND slot_order IS NOT NULL"
            + " UNION ALL SELECT 1 FROM character_item_quick_slot WHERE character_id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setLong(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasUserAdjustedDefaultSlots(
      Connection connection, long characterId, Map<String, Integer> orderedLookup)
      throws SQLException {
    String sql =
        "SELECT 1 FROM character_skill WHERE character_id = ? AND skill_id = ?"
            + " AND updated_at > created_at";
    for (String skillId : orderedLookup.keySet()) {
      try (PreparedStatement query = connection.prepareStatement(sql)) {
        query.setLong(1, characterId);
        query.setString(2, skillId);
        try (ResultSet rows = query.executeQuery()) {
          if (rows.next()) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static void applyDefaultQuickSlots(
      Connection connection, long characterId, Map<String, Integer> orderedLookup)
      throws SQLException {
    String sql =
        "UPDATE character_skill SET slot_order = ? WHERE character_id = ? AND skill_id = ?"
            + " AND level > 0";
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      for (Map.Entry<String, Integer> entry : orderedLookup.entrySet()) {
        update.setInt(1, entry.getValue());
        update.setLong(2, characterId);
        update.setString(3, entry.getKey());
        update.executeUpdate();
      }
    }
  }
}
