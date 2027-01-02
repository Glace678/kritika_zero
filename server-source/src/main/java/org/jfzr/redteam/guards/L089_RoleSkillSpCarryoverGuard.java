/* 【模块职责】转职同事务内结转未结算的 RoleSkill_% 付费流水并清理 character_protocol_skill 旧职业孤儿行。
 * 【上游入口与下游输出】供 CharacterPromotionDao.grant 在 commitPromotionState 前后调用；读写 character_skill_spending 与 character_protocol_skill。
 * 【线程模型与不变量】完全无状态且严格复用调用方 SQLite WriteTxn Connection（禁止自开连接或提交/回滚）；结转行 id 必严格大于 reset 水位且末级与 character_skill 一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更逻辑后执行 python3 server-source/build.py 并运行 org.jfzr.redteam.race.L089_RoleSkillSpCarryoverRaceTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Zero-conflict guard capsule that preserves unsettled {@code RoleSkill_%} SP spending across
 * class promotions (despite {@code skill_reset_on_promotion} advancing the reset watermark) and
 * purges orphan rows from {@code character_protocol_skill}.
 */
public final class L089_RoleSkillSpCarryoverGuard {
  private static final String ROLE_SKILL_PREFIX = "RoleSkill_";

  private static final String SNAPSHOT_WITH_MARK_SQL =
      "SELECT id, skill_id, old_level, new_level, sp_cost FROM character_skill_spending"
          + " WHERE character_id = ? AND skill_id LIKE 'RoleSkill\\_%' ESCAPE '\\'"
          + " AND id > COALESCE((SELECT last_id FROM character_skill_reset_mark"
          + " WHERE character_id = ?), 0) ORDER BY id";

  private static final String SNAPSHOT_WITHOUT_MARK_SQL =
      "SELECT id, skill_id, old_level, new_level, sp_cost FROM character_skill_spending"
          + " WHERE character_id = ? AND skill_id LIKE 'RoleSkill\\_%' ESCAPE '\\' ORDER BY id";

  private static final String INSERT_SPENDING_SQL =
      "INSERT INTO character_skill_spending(character_id, skill_id, old_level, new_level, sp_cost)"
          + " VALUES(?, ?, ?, ?, ?)";

  private static final String PURGE_PROTOCOL_ORPHANS_SQL =
      "DELETE FROM character_protocol_skill WHERE character_id = ?"
          + " AND skill_id NOT IN (SELECT skill_id FROM character_skill WHERE character_id = ?)";

  /** Immutable snapshot of a single unsettled {@code RoleSkill_%} spending ledger entry. */
  public record CarryoverRow(
      long sourceId, String skillId, int oldLevel, int newLevel, int spCost) {
    public CarryoverRow {
      if (skillId == null || !skillId.startsWith(ROLE_SKILL_PREFIX)) {
        throw new IllegalStateException("Non-RoleSkill row cannot be carried over: " + skillId);
      }
      if (oldLevel < 0 || oldLevel >= newLevel || spCost < 0) {
        throw new IllegalStateException(
            "Invalid RoleSkill spending row for " + skillId + ": "
                + oldLevel + "->" + newLevel + " cost=" + spCost);
      }
    }
  }

  /** Summary of a completed carryover and protocol-orphan purge step. */
  public record CarryoverResult(
      int carriedRows,
      int carriedSp,
      long minNewId,
      long maxNewId,
      long resetWatermark,
      int purgedProtocolOrphans) {}

  private L089_RoleSkillSpCarryoverGuard() {}

  /**
   * Captures all unsettled {@code RoleSkill_%} spending rows for {@code characterId} before
   * {@code CharacterPromotionDao.commitPromotionState} inserts into {@code character_class_change}
   * and triggers {@code skill_reset_on_promotion}.
   */
  public static List<CarryoverRow> snapshotUnsettledRoleSkillSpending(
      Connection db, long characterId) throws SQLException {
    requireConnectionAndCharacter(db, characterId);
    if (!tableExists(db, "character_skill_spending")) {
      return List.of();
    }
    boolean hasMark = tableExists(db, "character_skill_reset_mark");
    String sql = hasMark ? SNAPSHOT_WITH_MARK_SQL : SNAPSHOT_WITHOUT_MARK_SQL;
    List<CarryoverRow> rows = new ArrayList<>();
    Map<String, Integer> previousLevels = new HashMap<>();
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      if (hasMark) {
        query.setLong(2, characterId);
      }
      try (ResultSet rs = query.executeQuery()) {
        while (rs.next()) {
          CarryoverRow row = new CarryoverRow(
              rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getInt(5));
          validateChainContinuity(previousLevels, row);
          rows.add(row);
        }
      }
    }
    return List.copyOf(rows);
  }

  /**
   * Re-inserts retained {@code RoleSkill_%} spending rows after {@code skill_reset_on_promotion}
   * has advanced {@code character_skill_reset_mark.last_id}, verifies conservation and watermark
   * invariants, and purges stale rows from {@code character_protocol_skill}.
   */
  public static CarryoverResult carryoverAndPurgeOrphans(
      Connection db, long characterId, List<CarryoverRow> rows) throws SQLException {
    requireConnectionAndCharacter(db, characterId);
    long watermark = readResetWatermark(db, characterId);
    List<CarryoverRow> retained = filterAndValidateRetained(db, characterId, rows);
    int carriedRows = 0;
    int carriedSp = 0;
    long minNewId = 0L;
    long maxNewId = 0L;
    if (!retained.isEmpty()) {
      ensureNoDuplicateCarryover(db, characterId, watermark);
      long[] rangeAndSp = insertCarryoverRows(db, characterId, retained, watermark);
      carriedRows = retained.size();
      carriedSp = Math.toIntExact(rangeAndSp[0]);
      minNewId = rangeAndSp[1];
      maxNewId = rangeAndSp[2];
      long postWatermark = readResetWatermark(db, characterId);
      if (minNewId <= postWatermark) {
        throw new IllegalStateException(
            "Carryover spending id " + minNewId + " is not strictly greater than reset watermark "
                + postWatermark);
      }
      watermark = postWatermark;
    }
    int purgedOrphans = purgeProtocolSkillOrphans(db, characterId);
    return new CarryoverResult(
        carriedRows, carriedSp, minNewId, maxNewId, watermark, purgedOrphans);
  }

  private static List<CarryoverRow> filterAndValidateRetained(
      Connection db, long characterId, List<CarryoverRow> rows) throws SQLException {
    if (rows == null || rows.isEmpty()) {
      return List.of();
    }
    Map<String, Integer> currentSkills = readCurrentRoleSkillLevels(db, characterId);
    List<CarryoverRow> retained = new ArrayList<>(rows.size());
    Map<String, Integer> lastLevelBySkill = new LinkedHashMap<>();
    for (CarryoverRow row : rows) {
      if (row == null) {
        throw new IllegalStateException("Null CarryoverRow passed to carryoverAndPurgeOrphans");
      }
      Integer currentLevel = currentSkills.get(row.skillId());
      if (currentLevel == null || currentLevel <= 0) {
        continue;
      }
      validateChainContinuity(lastLevelBySkill, row);
      retained.add(row);
    }
    for (Map.Entry<String, Integer> entry : lastLevelBySkill.entrySet()) {
      int actualLevel = currentSkills.getOrDefault(entry.getKey(), 0);
      if (entry.getValue() != actualLevel) {
        throw new IllegalStateException(
            "Carryover final level mismatch for " + entry.getKey()
                + ": carryover=" + entry.getValue() + ", character_skill=" + actualLevel);
      }
    }
    return retained;
  }

  private static void validateChainContinuity(
      Map<String, Integer> previousLevels, CarryoverRow row) {
    Integer expectedOld = previousLevels.get(row.skillId());
    if (expectedOld != null && expectedOld != row.oldLevel()) {
      throw new IllegalStateException(
          "Discontinuous RoleSkill spending history for " + row.skillId()
              + ": expected old_level=" + expectedOld + ", actual=" + row.oldLevel());
    }
    previousLevels.put(row.skillId(), row.newLevel());
  }

  private static void ensureNoDuplicateCarryover(
      Connection db, long characterId, long watermark) throws SQLException {
    if (!tableExists(db, "character_skill_spending")) {
      throw new IllegalStateException("Missing character_skill_spending table during carryover");
    }
    String sql =
        "SELECT 1 FROM character_skill_spending"
            + " WHERE character_id = ? AND skill_id LIKE 'RoleSkill\\_%' ESCAPE '\\'"
            + " AND id > ? LIMIT 1";
    try (PreparedStatement check = db.prepareStatement(sql)) {
      check.setLong(1, characterId);
      check.setLong(2, watermark);
      try (ResultSet rs = check.executeQuery()) {
        if (rs.next()) {
          throw new IllegalStateException(
              "Duplicate RoleSkill carryover detected above reset watermark " + watermark);
        }
      }
    }
  }

  private static long[] insertCarryoverRows(
      Connection db, long characterId, List<CarryoverRow> retained, long watermark)
      throws SQLException {
    long totalSp = 0L;
    long minId = Long.MAX_VALUE;
    long maxId = 0L;
    try (PreparedStatement insert = db.prepareStatement(INSERT_SPENDING_SQL);
        PreparedStatement lastIdQuery = db.prepareStatement("SELECT last_insert_rowid()")) {
      for (CarryoverRow row : retained) {
        insert.setLong(1, characterId);
        insert.setString(2, row.skillId());
        insert.setInt(3, row.oldLevel());
        insert.setInt(4, row.newLevel());
        insert.setInt(5, row.spCost());
        if (insert.executeUpdate() != 1) {
          throw new IllegalStateException("Failed to insert carryover row for " + row.skillId());
        }
        long newId = readSingleLong(lastIdQuery);
        if (newId <= watermark) {
          throw new IllegalStateException(
              "Inserted carryover row id " + newId + " <= reset watermark " + watermark);
        }
        minId = Math.min(minId, newId);
        maxId = Math.max(maxId, newId);
        totalSp = Math.addExact(totalSp, row.spCost());
      }
    }
    return new long[] {totalSp, minId, maxId};
  }

  private static int purgeProtocolSkillOrphans(Connection db, long characterId)
      throws SQLException {
    if (!tableExists(db, "character_protocol_skill") || !tableExists(db, "character_skill")) {
      return 0;
    }
    try (PreparedStatement delete = db.prepareStatement(PURGE_PROTOCOL_ORPHANS_SQL)) {
      delete.setLong(1, characterId);
      delete.setLong(2, characterId);
      return delete.executeUpdate();
    }
  }

  private static Map<String, Integer> readCurrentRoleSkillLevels(Connection db, long characterId)
      throws SQLException {
    if (!tableExists(db, "character_skill")) {
      return Map.of();
    }
    Map<String, Integer> levels = new LinkedHashMap<>();
    String sql =
        "SELECT skill_id, level FROM character_skill"
            + " WHERE character_id = ? AND skill_id LIKE 'RoleSkill\\_%' ESCAPE '\\'";
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (ResultSet rs = query.executeQuery()) {
        while (rs.next()) {
          levels.put(rs.getString(1), rs.getInt(2));
        }
      }
    }
    return levels;
  }

  private static long readResetWatermark(Connection db, long characterId) throws SQLException {
    if (!tableExists(db, "character_skill_reset_mark")) {
      return 0L;
    }
    try (PreparedStatement query = db.prepareStatement(
        "SELECT last_id FROM character_skill_reset_mark WHERE character_id = ?")) {
      query.setLong(1, characterId);
      try (ResultSet rs = query.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long readSingleLong(PreparedStatement query) throws SQLException {
    try (ResultSet rs = query.executeQuery()) {
      if (!rs.next()) {
        throw new IllegalStateException("Expected scalar row from last_insert_rowid()");
      }
      return rs.getLong(1);
    }
  }

  private static boolean tableExists(Connection db, String tableName) throws SQLException {
    try (PreparedStatement query = db.prepareStatement(
        "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = ?")) {
      query.setString(1, tableName);
      try (ResultSet rs = query.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void requireConnectionAndCharacter(Connection db, long characterId) {
    if (db == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    if (characterId <= 0L) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
  }
}
