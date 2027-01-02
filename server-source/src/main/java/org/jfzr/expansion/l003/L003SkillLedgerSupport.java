/* 【模块职责】封装 L003 职业转换校验、转职券原子扣减、SP/AP 账本反算与结构探测辅助方法。
 * 【上游入口与下游输出】仅由 L003SkillMigrationEngine 与 L003SkillStateSupport 在单笔 WriteTxn 内调用。
 * 【线程模型与不变量】严格复用调用方 Connection，不自建事务；SP/AP 账本反算在删除旧技能前完成。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更账本或扣券逻辑后必须运行 L003SkillRefundAndConcurrencyTest。
 */

package org.jfzr.expansion.l003;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Reason;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Rejected;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Request;

final class L003SkillLedgerSupport {
  private L003SkillLedgerSupport() {}

  record ClassTransition(
      int oldClassId,
      String oldClassCode,
      int newClassId,
      String newClassCode,
      String defaultSkills,
      String initialSkills) {}

  record RefundSummary(
      int spBefore,
      int spRefunded,
      int spAfter,
      int apBefore,
      int apRefunded,
      int apAfter,
      long highestSpendingId) {}

  private record ClassRow(String code, String defaultSkills, String initialSkills) {}

  private record LedgerTotals(int spRefund, int apRefund, long highId) {}

  static ClassTransition validateAndLoadTransition(Connection conn, Request request)
      throws SQLException {
    int actualClassId = readCharacterClassId(conn, request.characterId());
    if (actualClassId != request.expectedOldClassId()) {
      throw new Rejected(
          Reason.CLASS_MISMATCH,
          "Expected class_id " + request.expectedOldClassId() + " but found " + actualClassId);
    }
    if (request.expectedOldClassId() == request.targetClassId()) {
      throw new Rejected(Reason.INVALID_CLASS_TRANSITION, "Target class matches current class_id");
    }
    String oldCode = readClassCode(conn, request.expectedOldClassId());
    ClassRow nextClass = readClassRow(conn, request.targetClassId());
    if (oldCode == null || nextClass == null) {
      throw new Rejected(
          Reason.INVALID_CLASS_TRANSITION,
          "Unknown ClassInfo mapping for "
              + request.expectedOldClassId()
              + " -> "
              + request.targetClassId());
    }
    return new ClassTransition(
        request.expectedOldClassId(),
        oldCode,
        request.targetClassId(),
        nextClass.code(),
        nextClass.defaultSkills(),
        nextClass.initialSkills());
  }

  static void ensureChangeKeyUnused(Connection conn, long characterId, String changeKey)
      throws SQLException {
    String sql = "SELECT 1 FROM character_class_change WHERE character_id=? AND quest_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, changeKey);
      try (ResultSet rows = ps.executeQuery()) {
        if (rows.next()) {
          throw new Rejected(
              Reason.DUPLICATE_VOUCHER_UID, "Class change key already applied: " + changeKey);
        }
      }
    }
  }

  static void debitVoucherIfPresent(Connection conn, long characterId, Long voucherInventoryId)
      throws SQLException {
    if (voucherInventoryId == null) {
      return;
    }
    if (voucherInventoryId <= 0L) {
      throw new Rejected(Reason.VOUCHER_UNAVAILABLE, "Invalid voucher inventory id");
    }
    int stackCount = readAvailableVoucherStack(conn, characterId, voucherInventoryId);
    String sql =
        stackCount == 1
            ? "DELETE FROM character_inventory"
                + " WHERE id=? AND character_id=? AND stack_count=1 AND equipped=0"
            : "UPDATE character_inventory SET stack_count=stack_count-1"
                + " WHERE id=? AND character_id=? AND stack_count=? AND equipped=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, voucherInventoryId);
      ps.setLong(2, characterId);
      if (stackCount > 1) {
        ps.setInt(3, stackCount);
      }
      if (ps.executeUpdate() != 1) {
        throw new Rejected(Reason.VOUCHER_UNAVAILABLE, "Voucher debit CAS conflict");
      }
    }
  }

  static RefundSummary refundLedgerSpAndAp(Connection conn, long characterId) throws Exception {
    long lastId = readResetMarkLastId(conn, characterId);
    int spBefore = CharacterProgressionDao.state(conn, characterId).skillPoints();
    int apBefore = AwakeningProgressionDao.read(conn, characterId).awakeningPoints();
    LedgerTotals totals = sumSpendingAfterWatermark(conn, characterId, lastId);
    int spAfter = Math.addExact(spBefore, totals.spRefund());
    persistSkillPoints(conn, characterId, spAfter);
    if (totals.apRefund() > 0) {
      AwakeningProgressionDao.addAwakeningPoints(conn, characterId, totals.apRefund());
    }
    int apAfter = Math.addExact(apBefore, totals.apRefund());
    return new RefundSummary(
        spBefore, totals.spRefund(), spAfter, apBefore, totals.apRefund(), apAfter, totals.highId());
  }

  static long readResetMarkLastId(Connection conn, long characterId) throws SQLException {
    String sql =
        "SELECT COALESCE((SELECT last_id FROM character_skill_reset_mark WHERE character_id=?), 0)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=? COLLATE NOCASE";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    }
  }

  static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    String sql =
        "SELECT 1 FROM sqlite_schema s, pragma_table_info(s.name) p"
            + " WHERE s.type='table' AND s.name=? COLLATE NOCASE AND p.name=? COLLATE NOCASE";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      ps.setString(2, columnName);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int readCharacterClassId(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT class_id FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new Rejected(Reason.INVALID_REQUEST, "Unknown character: " + characterId);
        }
        return rows.getInt(1);
      }
    }
  }

  private static String readClassCode(Connection conn, int classId) throws SQLException {
    String sql =
        "SELECT Id FROM ClassInfo WHERE CAST(ClassType AS INTEGER)=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, classId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static ClassRow readClassRow(Connection conn, int classId) throws SQLException {
    String defaultExpr = hasColumn(conn, "ClassInfo", "DefaultSkills") ? "DefaultSkills" : "''";
    String initialExpr = hasColumn(conn, "ClassInfo", "InitialSkills") ? "InitialSkills" : "''";
    String sql =
        "SELECT Id, "
            + defaultExpr
            + ", "
            + initialExpr
            + " FROM ClassInfo WHERE CAST(ClassType AS INTEGER)=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, classId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new ClassRow(rows.getString(1), rows.getString(2), rows.getString(3));
      }
    }
  }

  private static int readAvailableVoucherStack(
      Connection conn, long characterId, long voucherInventoryId) throws SQLException {
    String sql =
        "SELECT stack_count, equipped FROM character_inventory WHERE id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, voucherInventoryId);
      ps.setLong(2, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new Rejected(Reason.VOUCHER_UNAVAILABLE, "Voucher not found in inventory");
        }
        int stack = rows.getInt(1);
        int equipped = rows.getInt(2);
        if (equipped != 0 || stack < 1) {
          throw new Rejected(Reason.VOUCHER_UNAVAILABLE, "Voucher unavailable or equipped");
        }
        return stack;
      }
    }
  }

  private static LedgerTotals sumSpendingAfterWatermark(
      Connection conn, long characterId, long lastId) throws SQLException {
    boolean hasApColumn = hasColumn(conn, "Skill", "SkillDetailInfo_AwakeningPointToLearn");
    String apExpr =
        hasApColumn
            ? "COALESCE((SELECT s.SkillDetailInfo_AwakeningPointToLearn FROM Skill s"
                + " WHERE s.Id=sp.skill_id ORDER BY s.row_id LIMIT 1), 0)"
            : "0";
    String sql =
        "SELECT sp.id, sp.skill_id, sp.old_level, sp.new_level, sp.sp_cost, "
            + apExpr
            + " FROM character_skill_spending sp"
            + " WHERE sp.character_id=? AND sp.id>?"
            + " ORDER BY sp.id";
    int spRefund = 0;
    int apRefund = 0;
    long highId = lastId;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, lastId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          highId = Math.max(highId, rows.getLong(1));
          String skillId = rows.getString(2);
          if (ClassSkillDao.isSystemSkill(skillId)) {
            continue;
          }
          int oldLevel = rows.getInt(3);
          int newLevel = rows.getInt(4);
          int spCost = rows.getInt(5);
          int apPerLevel = rows.getInt(6);
          if (oldLevel < 0 || newLevel < oldLevel || spCost < 0 || apPerLevel < 0) {
            throw new IllegalStateException("Corrupt character_skill_spending row");
          }
          spRefund = Math.addExact(spRefund, spCost);
          apRefund = Math.addExact(apRefund, Math.multiplyExact(newLevel - oldLevel, apPerLevel));
        }
      }
    }
    return new LedgerTotals(spRefund, apRefund, highId);
  }

  private static void persistSkillPoints(Connection conn, long characterId, int skillPoints)
      throws SQLException {
    boolean hasUpdatedAt = hasColumn(conn, "character_progression", "updated_at");
    String sql =
        hasUpdatedAt
            ? "INSERT INTO character_progression(character_id,skill_points) VALUES(?,?)"
                + " ON CONFLICT(character_id) DO UPDATE SET"
                + " skill_points=excluded.skill_points,updated_at=CURRENT_TIMESTAMP"
            : "INSERT INTO character_progression(character_id,skill_points) VALUES(?,?)"
                + " ON CONFLICT(character_id) DO UPDATE SET skill_points=excluded.skill_points";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, skillPoints);
      ps.executeUpdate();
    }
  }
}
