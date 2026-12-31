/* 【模块职责】维护觉醒点数独立消费辅助台账并在洗点/转职事务内执行原子返还与守恒校验。
 * 【上游入口与下游输出】SkillLearningDao.learnInTransaction 记账，SkillResetSync 与 CharacterPromotionDao 返还并回写 AwakeningProgressionDao。
 * 【线程模型与不变量】所有写方法严格复用调用方 SQLite 事务连接，禁止私自建连或提交；满足 available+spent==legalCap 且同游标不重放。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 org.jfzr.redteam.race.L089_ClassChangeSkillResetRaceTest 核对 32 线程洗点、历史兜底、防重放与回滚。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.AwakeningProgressionDao;

/**
 * 零冲突觉醒点数（AP）守恒防御胶囊。
 *
 * <p>在不改动存量 Migration 或表结构的前提下，通过独立辅助台账表 {@code l089_skill_ap_spending} 与游标表
 * {@code l089_skill_ap_reset_cursor} 在调用方现有 SQLite 事务内原子记录并返还觉醒点数。
 */
public final class L089_AwakeningPointConservationGuard {
  public static final String AP_SPENDING_TABLE = "l089_skill_ap_spending";
  public static final String AP_CURSOR_TABLE = "l089_skill_ap_reset_cursor";

  private static final String CREATE_AP_SPENDING_DDL =
      "CREATE TABLE IF NOT EXISTS l089_skill_ap_spending ("
          + "spending_id INTEGER PRIMARY KEY,"
          + "character_id INTEGER NOT NULL,"
          + "skill_id TEXT NOT NULL,"
          + "old_level INTEGER NOT NULL,"
          + "new_level INTEGER NOT NULL,"
          + "ap_cost INTEGER NOT NULL,"
          + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)";

  private static final String CREATE_AP_SPENDING_IDX_DDL =
      "CREATE INDEX IF NOT EXISTS idx_l089_skill_ap_spending_char "
          + "ON l089_skill_ap_spending(character_id, spending_id)";

  private static final String CREATE_AP_CURSOR_DDL =
      "CREATE TABLE IF NOT EXISTS l089_skill_ap_reset_cursor ("
          + "character_id INTEGER PRIMARY KEY,"
          + "last_refunded_id INTEGER NOT NULL,"
          + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)";

  public record RefundReceipt(
      int apRefunded,
      int beforeAvailable,
      int afterAvailable,
      int beforeSpent,
      int afterSpent,
      long prevWatermark,
      long newWatermark) {}

  private L089_AwakeningPointConservationGuard() {}

  /**
   * 在 SkillLearningDao.learnInTransaction 同一事务内记录本次学技消耗的觉醒点数。
   *
   * <p>校验每项技能的静态表 {@code SkillDetailInfo_AwakeningPointToLearn * (newLevel - oldLevel)}
   * 与 {@code spentAwakening} 严格一致，不一致时抛出 {@link IllegalStateException} 触发事务回滚。
   */
  public static int recordAwakeningSpend(
      Connection conn,
      long characterId,
      Map<String, Integer> requested,
      Map<String, Integer> known,
      int spentAwakening)
      throws SQLException {
    requireConnectionAndCharacter(conn, characterId);
    Objects.requireNonNull(requested, "requested must not be null");
    Objects.requireNonNull(known, "known must not be null");
    if (spentAwakening < 0) {
      throw new IllegalArgumentException("Negative spentAwakening: " + spentAwakening);
    }
    if (requested.isEmpty()) {
      if (spentAwakening != 0) {
        throw new IllegalStateException("Non-zero spentAwakening with empty requested map");
      }
      return 0;
    }
    ensureTables(conn);
    int computedTotal = 0;
    for (Map.Entry<String, Integer> entry : requested.entrySet()) {
      String skillId = entry.getKey();
      int newLevel = entry.getValue();
      int oldLevel = known.getOrDefault(skillId, 0);
      if (skillId == null || skillId.isBlank() || oldLevel < 0 || newLevel <= oldLevel) {
        throw new IllegalArgumentException("Invalid skill level delta for " + skillId);
      }
      int unitAp = readSkillUnitApCost(conn, skillId);
      int skillApCost = Math.multiplyExact(unitAp, newLevel - oldLevel);
      long spendingId = findUnrecordedSpendingId(conn, characterId, skillId, oldLevel, newLevel);
      insertApSpendingRow(conn, spendingId, characterId, skillId, oldLevel, newLevel, skillApCost);
      computedTotal = Math.addExact(computedTotal, skillApCost);
    }
    if (computedTotal != spentAwakening) {
      throw new IllegalStateException(
          "AP spend mismatch: computed=" + computedTotal + ", spentAwakening=" + spentAwakening);
    }
    return computedTotal;
  }

  /**
   * 1 行接线便捷重载：在 SkillResetSync.reset 推进重置游标前自动读取 prevWatermark 并以快照守恒模式返还 AP。
   */
  public static RefundReceipt refundAndVerifyInReset(
      Connection conn, long characterId, long newWatermark) throws SQLException {
    long prevWatermark = readResetWatermark(conn, characterId);
    return refundAndVerifyInReset(conn, characterId, prevWatermark, newWatermark, null);
  }

  /**
   * 明确指定合法 AP 上限的洗点返还与严格守恒校验入口（满足 available + spent == legalCap）。
   */
  public static RefundReceipt refundAndVerifyInReset(
      Connection conn, long characterId, long prevWatermark, long newWatermark, int legalCap)
      throws SQLException {
    return refundAndVerifyInReset(
        conn, characterId, prevWatermark, newWatermark, Integer.valueOf(legalCap));
  }

  /**
   * 在洗点 WriteTxn 同一事务内原子返还 (prevWatermark, newWatermark] 区间 AP 并执行守恒校验。
   */
  public static RefundReceipt refundAndVerifyInReset(
      Connection conn, long characterId, long prevWatermark, long newWatermark, Integer legalCap)
      throws SQLException {
    requireConnectionAndCharacter(conn, characterId);
    if (prevWatermark < 0L || newWatermark < 0L) {
      throw new IllegalArgumentException("Negative watermark");
    }
    ensureTables(conn);
    long lastRefunded = readLastRefundedCursor(conn, characterId);
    long effectivePrev = Math.max(prevWatermark, lastRefunded);
    if (newWatermark <= effectivePrev) {
      throw new IllegalArgumentException(
          "Duplicate or empty AP reset watermark: prev=" + effectivePrev + ", new=" + newWatermark);
    }
    return executeRefundAndVerify(conn, characterId, prevWatermark, newWatermark, false, legalCap);
  }

  /**
   * 转职重置路径 AP 返还与守恒校验（快照守恒模式），应在插入 character_class_change 触发器前调用。
   */
  public static RefundReceipt refundAndVerifyInPromotion(Connection conn, long characterId)
      throws SQLException {
    return refundAndVerifyInPromotion(conn, characterId, null);
  }

  /**
   * 转职重置路径 AP 返还与守恒校验（可选显式 legalCap），仅返还非 RoleSkill_ 技能消耗并与触发器游标对齐。
   */
  public static RefundReceipt refundAndVerifyInPromotion(
      Connection conn, long characterId, Integer legalCap) throws SQLException {
    requireConnectionAndCharacter(conn, characterId);
    ensureTables(conn);
    long prevWatermark = Math.max(
        readResetWatermark(conn, characterId), readLastRefundedCursor(conn, characterId));
    long maxSpendingId = readMaxSpendingId(conn, characterId);
    if (maxSpendingId <= prevWatermark) {
      int available = AwakeningProgressionDao.read(conn, characterId).awakeningPoints();
      verifyConservation(available, 0, available, 0, legalCap);
      return new RefundReceipt(0, available, available, 0, 0, prevWatermark, prevWatermark);
    }
    return executeRefundAndVerify(conn, characterId, prevWatermark, maxSpendingId, true, legalCap);
  }

  /** 只读查询角色当前 character_skill_reset_mark.last_id，不隐式建表。 */
  public static long readResetWatermark(Connection conn, long characterId) throws SQLException {
    requireConnectionAndCharacter(conn, characterId);
    if (!tableExists(conn, "character_skill_reset_mark")) {
      return 0L;
    }
    String sql = "SELECT last_id FROM character_skill_reset_mark WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
      }
    }
  }

  /** 只读计算角色当前重置游标之后的在用（未返还）AP 总额，不隐式建表。 */
  public static int computeActiveSpentAp(Connection conn, long characterId) throws SQLException {
    requireConnectionAndCharacter(conn, characterId);
    long watermark = readResetWatermark(conn, characterId);
    return sumSpentApInRange(conn, characterId, watermark, Long.MAX_VALUE, false);
  }

  private static RefundReceipt executeRefundAndVerify(
      Connection conn,
      long characterId,
      long prevWatermark,
      long newWatermark,
      boolean excludeRoleSkills,
      Integer legalCap)
      throws SQLException {
    int beforeAvailable = AwakeningProgressionDao.read(conn, characterId).awakeningPoints();
    int beforeSpent = sumSpentApInRange(conn, characterId, prevWatermark, Long.MAX_VALUE, false);
    int apRefund =
        sumSpentApInRange(conn, characterId, prevWatermark, newWatermark, excludeRoleSkills);
    int retainedRoleSkillAp = excludeRoleSkills
        ? sumRoleSkillApInRange(conn, characterId, prevWatermark, newWatermark)
        : 0;
    int tailSpent = sumSpentApInRange(conn, characterId, newWatermark, Long.MAX_VALUE, false);
    int afterSpent = Math.addExact(retainedRoleSkillAp, tailSpent);

    if (apRefund > 0) {
      AwakeningProgressionDao.addAwakeningPoints(conn, characterId, apRefund);
    }
    upsertLastRefundedCursor(conn, characterId, newWatermark);
    int afterAvailable = AwakeningProgressionDao.read(conn, characterId).awakeningPoints();
    verifyConservation(beforeAvailable, beforeSpent, afterAvailable, afterSpent, legalCap);
    return new RefundReceipt(
        apRefund, beforeAvailable, afterAvailable, beforeSpent, afterSpent,
        prevWatermark, newWatermark);
  }

  private static void verifyConservation(
      int beforeAvailable,
      int beforeSpent,
      int afterAvailable,
      int afterSpent,
      Integer legalCap) {
    if (beforeAvailable < 0 || beforeSpent < 0 || afterAvailable < 0 || afterSpent < 0) {
      throw new IllegalStateException("Negative AP balance detected during conservation check");
    }
    int beforeTotal = Math.addExact(beforeAvailable, beforeSpent);
    int afterTotal = Math.addExact(afterAvailable, afterSpent);
    if (beforeTotal != afterTotal) {
      throw new IllegalStateException(
          "AP snapshot conservation violated: beforeTotal=" + beforeTotal
              + ", afterTotal=" + afterTotal);
    }
    if (legalCap != null) {
      if (legalCap < 0 || afterTotal != legalCap) {
        throw new IllegalStateException(
            "AP cap conservation violated: available=" + afterAvailable
                + ", spent=" + afterSpent + ", legalCap=" + legalCap);
      }
    }
  }

  private static int sumSpentApInRange(
      Connection conn,
      long characterId,
      long afterIdExclusive,
      long upToIdInclusive,
      boolean excludeRoleSkills)
      throws SQLException {
    if (!tableExists(conn, "character_skill_spending")) {
      return 0;
    }
    boolean hasLedger = tableExists(conn, AP_SPENDING_TABLE);
    String roleFilter = excludeRoleSkills ? " AND s.skill_id NOT LIKE 'RoleSkill_%'" : "";
    String sql = hasLedger
        ? "SELECT s.skill_id,s.old_level,s.new_level,a.ap_cost,a.skill_id,a.old_level,a.new_level"
            + " FROM character_skill_spending s"
            + " LEFT JOIN l089_skill_ap_spending a ON a.spending_id=s.id"
            + " WHERE s.character_id=? AND s.id>? AND s.id<=?" + roleFilter + " ORDER BY s.id"
        : "SELECT s.skill_id,s.old_level,s.new_level"
            + " FROM character_skill_spending s"
            + " WHERE s.character_id=? AND s.id>? AND s.id<=?" + roleFilter + " ORDER BY s.id";
    int total = 0;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, afterIdExclusive);
      ps.setLong(3, upToIdInclusive);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          int rowAp = resolveRowApCost(conn, rows, hasLedger);
          total = Math.addExact(total, rowAp);
        }
      }
    }
    return total;
  }

  private static int sumRoleSkillApInRange(
      Connection conn, long characterId, long afterIdExclusive, long upToIdInclusive)
      throws SQLException {
    int allAp = sumSpentApInRange(conn, characterId, afterIdExclusive, upToIdInclusive, false);
    int nonRoleAp = sumSpentApInRange(conn, characterId, afterIdExclusive, upToIdInclusive, true);
    return Math.subtractExact(allAp, nonRoleAp);
  }

  private static int resolveRowApCost(Connection conn, ResultSet rows, boolean hasLedger)
      throws SQLException {
    String skillId = rows.getString(1);
    int oldLevel = rows.getInt(2);
    int newLevel = rows.getInt(3);
    if (skillId == null || oldLevel < 0 || newLevel <= oldLevel) {
      throw new IllegalStateException("Corrupted spending history row for " + skillId);
    }
    if (hasLedger) {
      int recordedAp = rows.getInt(4);
      if (!rows.wasNull()) {
        String ledgerSkill = rows.getString(5);
        int ledgerOld = rows.getInt(6);
        int ledgerNew = rows.getInt(7);
        if (recordedAp < 0 || !skillId.equals(ledgerSkill)
            || ledgerOld != oldLevel || ledgerNew != newLevel) {
          throw new IllegalStateException("Tampered AP ledger row for " + skillId);
        }
        return recordedAp;
      }
    }
    int unitAp = readSkillUnitApCost(conn, skillId);
    return Math.multiplyExact(unitAp, newLevel - oldLevel);
  }

  private static int readSkillUnitApCost(Connection conn, String skillId) throws SQLException {
    String sql =
        "SELECT COALESCE(SkillDetailInfo_AwakeningPointToLearn, 0) FROM Skill"
            + " WHERE Id=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, skillId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Unknown skill definition for AP lookup: " + skillId);
        }
        int cost = rows.getInt(1);
        if (cost < 0) {
          throw new IllegalStateException("Negative configured AP cost for skill: " + skillId);
        }
        return cost;
      }
    }
  }

  private static long findUnrecordedSpendingId(
      Connection conn, long characterId, String skillId, int oldLevel, int newLevel)
      throws SQLException {
    String sql =
        "SELECT s.id FROM character_skill_spending s"
            + " LEFT JOIN l089_skill_ap_spending a ON a.spending_id=s.id"
            + " WHERE s.character_id=? AND s.skill_id=? AND s.old_level=? AND s.new_level=?"
            + " AND a.spending_id IS NULL ORDER BY s.id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, skillId);
      ps.setInt(3, oldLevel);
      ps.setInt(4, newLevel);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing character_skill_spending row for " + skillId);
        }
        return rows.getLong(1);
      }
    }
  }

  private static void insertApSpendingRow(
      Connection conn,
      long spendingId,
      long characterId,
      String skillId,
      int oldLevel,
      int newLevel,
      int apCost)
      throws SQLException {
    String sql =
        "INSERT INTO l089_skill_ap_spending"
            + "(spending_id,character_id,skill_id,old_level,new_level,ap_cost)"
            + " VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, spendingId);
      ps.setLong(2, characterId);
      ps.setString(3, skillId);
      ps.setInt(4, oldLevel);
      ps.setInt(5, newLevel);
      ps.setInt(6, apCost);
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Failed to insert AP spending row for " + skillId);
      }
    }
  }

  private static long readLastRefundedCursor(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT last_refunded_id FROM l089_skill_ap_reset_cursor WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
      }
    }
  }

  private static void upsertLastRefundedCursor(
      Connection conn, long characterId, long lastRefundedId) throws SQLException {
    String sql =
        "INSERT INTO l089_skill_ap_reset_cursor(character_id,last_refunded_id,updated_at)"
            + " VALUES(?,?,CURRENT_TIMESTAMP)"
            + " ON CONFLICT(character_id) DO UPDATE SET"
            + " last_refunded_id=excluded.last_refunded_id,updated_at=CURRENT_TIMESTAMP";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, lastRefundedId);
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Failed to update AP reset cursor");
      }
    }
  }

  private static long readMaxSpendingId(Connection conn, long characterId) throws SQLException {
    if (!tableExists(conn, "character_skill_spending")) {
      return 0L;
    }
    String sql = "SELECT COALESCE(MAX(id), 0) FROM character_skill_spending WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
      }
    }
  }

  private static void ensureTables(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_AP_SPENDING_DDL);
      st.execute(CREATE_AP_SPENDING_IDX_DDL);
      st.execute(CREATE_AP_CURSOR_DDL);
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql =
        "SELECT 1 FROM sqlite_schema WHERE name=? COLLATE NOCASE AND type IN ('table','view')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void requireConnectionAndCharacter(Connection conn, long characterId) {
    Objects.requireNonNull(conn, "conn must not be null");
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid characterId: " + characterId);
    }
  }
}
