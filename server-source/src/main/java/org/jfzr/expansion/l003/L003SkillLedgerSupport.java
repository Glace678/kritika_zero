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
import java.sql.Statement;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Reason;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Rejected;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Request;
import org.jfzr.redteam.guards.L089_AwakeningPointConservationGuard;

final class L003SkillLedgerSupport {
  static final String L003_AP_RESET_MARK_TABLE = "l003_skill_ap_reset_mark";

  private static final String NON_ROLE_SKILL_PREDICATE =
      "sp.skill_id NOT LIKE 'RoleSkill\\_%' ESCAPE '\\'";
  private static final String CREATE_L089_AP_CURSOR_DDL =
      "CREATE TABLE IF NOT EXISTS "
          + L089_AwakeningPointConservationGuard.AP_CURSOR_TABLE
          + " (character_id INTEGER PRIMARY KEY,"
          + "last_refunded_id INTEGER NOT NULL,"
          + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)";
  private static final String CREATE_L003_AP_MARK_DDL =
      "CREATE TABLE IF NOT EXISTS "
          + L003_AP_RESET_MARK_TABLE
          + " (character_id INTEGER PRIMARY KEY,"
          + "last_id INTEGER NOT NULL,"
          + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)";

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

  private record RefundDelta(int refund, long highId) {}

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
    long spLastId = readResetMarkLastId(conn, characterId);
    int spBefore = CharacterProgressionDao.state(conn, characterId).skillPoints();
    int apBefore = AwakeningProgressionDao.read(conn, characterId).awakeningPoints();
    RefundDelta spDelta = sumSpSpendingAfterWatermark(conn, characterId, spLastId);
    RefundDelta apDelta = refundApLedgerAndAdvanceWatermark(conn, characterId);
    int spAfter = Math.addExact(spBefore, spDelta.refund());
    persistSkillPoints(conn, characterId, spAfter);
    if (apDelta.refund() > 0) {
      AwakeningProgressionDao.addAwakeningPoints(conn, characterId, apDelta.refund());
    }
    int apAfter = Math.addExact(apBefore, apDelta.refund());
    long highestSpendingId = Math.max(spDelta.highId(), apDelta.highId());
    return new RefundSummary(
        spBefore, spDelta.refund(), spAfter, apBefore, apDelta.refund(), apAfter, highestSpendingId);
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

  private static RefundDelta sumSpSpendingAfterWatermark(
      Connection conn, long characterId, long lastId) throws SQLException {
    String sql =
        "SELECT sp.id, sp.old_level, sp.new_level, sp.sp_cost"
            + " FROM character_skill_spending sp"
            + " WHERE sp.character_id=? AND sp.id>? AND "
            + NON_ROLE_SKILL_PREDICATE
            + " ORDER BY sp.id";
    int spRefund = 0;
    long highId = lastId;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, lastId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          highId = Math.max(highId, rows.getLong(1));
          int oldLevel = rows.getInt(2);
          int newLevel = rows.getInt(3);
          int spCost = rows.getInt(4);
          if (oldLevel < 0 || newLevel < oldLevel || spCost < 0) {
            throw new IllegalStateException("Corrupt character_skill_spending row");
          }
          spRefund = Math.addExact(spRefund, spCost);
        }
      }
    }
    return new RefundDelta(spRefund, highId);
  }

  private static RefundDelta refundApLedgerAndAdvanceWatermark(Connection conn, long characterId)
      throws SQLException {
    boolean hasL089Ledger =
        tableExists(conn, L089_AwakeningPointConservationGuard.AP_SPENDING_TABLE);
    long apWatermark =
        hasL089Ledger
            ? Math.max(readL089ApCursor(conn, characterId), readL003ApWatermark(conn, characterId))
            : readL003ApWatermark(conn, characterId);
    RefundDelta apDelta =
        hasL089Ledger
            ? sumApFromL089Ledger(conn, characterId, apWatermark)
            : sumApFromStaticSkillTable(conn, characterId, apWatermark);
    long maxSpendingId = Math.max(apDelta.highId(), readMaxSpendingId(conn, characterId));
    long nextWatermark = Math.max(apWatermark, maxSpendingId);
    if (nextWatermark > apWatermark) {
      if (hasL089Ledger) {
        upsertWatermark(
            conn,
            CREATE_L089_AP_CURSOR_DDL,
            L089_AwakeningPointConservationGuard.AP_CURSOR_TABLE,
            "last_refunded_id",
            characterId,
            nextWatermark);
      } else {
        upsertWatermark(
            conn,
            CREATE_L003_AP_MARK_DDL,
            L003_AP_RESET_MARK_TABLE,
            "last_id",
            characterId,
            nextWatermark);
      }
    }
    return new RefundDelta(apDelta.refund(), nextWatermark);
  }

  private static RefundDelta sumApFromL089Ledger(
      Connection conn, long characterId, long apWatermark) throws SQLException {
    String apExpr = staticApCostExpr(conn);
    String sql =
        "SELECT sp.id, sp.skill_id, sp.old_level, sp.new_level, "
            + apExpr
            + ", a.ap_cost, a.skill_id, a.old_level, a.new_level"
            + " FROM character_skill_spending sp"
            + " LEFT JOIN "
            + L089_AwakeningPointConservationGuard.AP_SPENDING_TABLE
            + " a ON a.spending_id=sp.id"
            + " WHERE sp.character_id=? AND sp.id>? AND "
            + NON_ROLE_SKILL_PREDICATE
            + " ORDER BY sp.id";
    int apRefund = 0;
    long highId = apWatermark;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, apWatermark);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          highId = Math.max(highId, rows.getLong(1));
          apRefund = Math.addExact(apRefund, resolveL089RowApCost(rows));
        }
      }
    }
    return new RefundDelta(apRefund, highId);
  }

  private static int resolveL089RowApCost(ResultSet rows) throws SQLException {
    String skillId = rows.getString(2);
    int oldLevel = rows.getInt(3);
    int newLevel = rows.getInt(4);
    int apPerLevel = rows.getInt(5);
    if (skillId == null || oldLevel < 0 || newLevel < oldLevel || apPerLevel < 0) {
      throw new IllegalStateException("Corrupt character_skill_spending row");
    }
    int recordedAp = rows.getInt(6);
    if (!rows.wasNull()) {
      String ledgerSkill = rows.getString(7);
      int ledgerOld = rows.getInt(8);
      int ledgerNew = rows.getInt(9);
      if (recordedAp < 0
          || !skillId.equals(ledgerSkill)
          || ledgerOld != oldLevel
          || ledgerNew != newLevel) {
        throw new IllegalStateException("Tampered l089_skill_ap_spending row for " + skillId);
      }
      return recordedAp;
    }
    return Math.multiplyExact(newLevel - oldLevel, apPerLevel);
  }

  private static RefundDelta sumApFromStaticSkillTable(
      Connection conn, long characterId, long apWatermark) throws SQLException {
    String apExpr = staticApCostExpr(conn);
    String sql =
        "SELECT sp.id, sp.old_level, sp.new_level, "
            + apExpr
            + " FROM character_skill_spending sp"
            + " WHERE sp.character_id=? AND sp.id>? AND "
            + NON_ROLE_SKILL_PREDICATE
            + " ORDER BY sp.id";
    int apRefund = 0;
    long highId = apWatermark;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, apWatermark);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          highId = Math.max(highId, rows.getLong(1));
          int oldLevel = rows.getInt(2);
          int newLevel = rows.getInt(3);
          int apPerLevel = rows.getInt(4);
          if (oldLevel < 0 || newLevel < oldLevel || apPerLevel < 0) {
            throw new IllegalStateException("Corrupt character_skill_spending row");
          }
          apRefund = Math.addExact(apRefund, Math.multiplyExact(newLevel - oldLevel, apPerLevel));
        }
      }
    }
    return new RefundDelta(apRefund, highId);
  }

  private static String staticApCostExpr(Connection conn) throws SQLException {
    if (!hasColumn(conn, "Skill", "SkillDetailInfo_AwakeningPointToLearn")) {
      return "0";
    }
    return "COALESCE((SELECT s.SkillDetailInfo_AwakeningPointToLearn FROM Skill s"
        + " WHERE s.Id=sp.skill_id ORDER BY s.row_id LIMIT 1), 0)";
  }

  private static long readL089ApCursor(Connection conn, long characterId) throws SQLException {
    return readWatermarkColumn(
        conn, L089_AwakeningPointConservationGuard.AP_CURSOR_TABLE, "last_refunded_id", characterId);
  }

  private static long readL003ApWatermark(Connection conn, long characterId) throws SQLException {
    return readWatermarkColumn(conn, L003_AP_RESET_MARK_TABLE, "last_id", characterId);
  }

  private static long readWatermarkColumn(
      Connection conn, String table, String column, long characterId) throws SQLException {
    if (!tableExists(conn, table)) {
      return 0L;
    }
    String sql = "SELECT " + column + " FROM " + table + " WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
      }
    }
  }

  private static void upsertWatermark(
      Connection conn, String ddl, String table, String column, long characterId, long lastId)
      throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(ddl);
    }
    String sql =
        "INSERT INTO "
            + table
            + "(character_id,"
            + column
            + ",updated_at) VALUES(?,?,CURRENT_TIMESTAMP)"
            + " ON CONFLICT(character_id) DO UPDATE SET "
            + column
            + "=MAX("
            + column
            + ",excluded."
            + column
            + "), updated_at=CURRENT_TIMESTAMP";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, lastId);
      ps.executeUpdate();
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
