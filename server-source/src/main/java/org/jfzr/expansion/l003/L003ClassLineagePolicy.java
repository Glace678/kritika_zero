/* 【模块职责】查 ClassInfo 与 AwakeningProgressionDao 强校验转职同母系、已一转与阶位一致不变量。
 * 【上游入口与下游输出】由 L003ClassChangeAuthenticator 在写事务内调用，输出已验证的 LineageDecision。
 * 【线程模型与不变量】只读复用调用方事务连接，默认拒绝未一转、外传、跨母系、同职及越阶二转。
 * 【安全修改指南（供人类与轻量 AI 阅读）】校验顺序不可跳过外传与阶位检查；变更后运行 L003VoucherAndLineageTest。
 */

package org.jfzr.expansion.l003;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.economy.TradeModels;

public final class L003ClassLineagePolicy {
  public record LineageDecision(
      long characterId,
      int characterLevel,
      String oldClassId,
      int oldClassType,
      String nextClassId,
      int nextClassType,
      String actionListId,
      int promotionTier,
      boolean awakened) {}

  private record ClassRow(
      String id, int classType, String actionListId, boolean createable) {}

  private record CharacterRow(long id, int classId, int level) {}

  private L003ClassLineagePolicy() {}

  public static LineageDecision verifyInTx(
      Connection conn, long characterId, String targetClassId) throws SQLException {
    if (conn == null || characterId <= 0L || targetClassId == null || targetClassId.isBlank()) {
      throw new L003RejectionException(
          L003ErrorCode.INVALID_REQUEST, "Invalid characterId or targetClassId");
    }
    ensureTablesPresent(conn);
    CharacterRow character = loadCharacter(conn, characterId);
    ClassRow oldClass = loadClassByType(conn, character.classId());
    ClassRow nextClass = loadClassById(conn, targetClassId.trim());
    validateOldClass(oldClass);
    validateNextClass(nextClass);
    validateSameLineageAndDistinct(oldClass, nextClass);
    AwakeningProgressionDao.State awakening = AwakeningProgressionDao.read(conn, characterId);
    int tier = validateTierAndAwakening(oldClass, nextClass, awakening);
    return new LineageDecision(
        character.id(),
        character.level(),
        oldClass.id(),
        oldClass.classType(),
        nextClass.id(),
        nextClass.classType(),
        oldClass.actionListId(),
        tier,
        awakening.awakened());
  }

  private static void ensureTablesPresent(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")
        || !TradeModels.tableExists(conn, "ClassInfo")) {
      throw new L003RejectionException(
          L003ErrorCode.CHARACTER_NOT_FOUND, "Required character or ClassInfo table missing");
    }
  }

  private static CharacterRow loadCharacter(Connection conn, long characterId)
      throws SQLException {
    boolean hasDeleteAt = TradeModels.columnExists(conn, "game_character", "delete_at");
    String sql =
        hasDeleteAt
            ? "SELECT id, class_id, level FROM game_character WHERE id = ? AND delete_at IS NULL LIMIT 1"
            : "SELECT id, class_id, level FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new L003RejectionException(
              L003ErrorCode.CHARACTER_NOT_FOUND, "Character not found: " + characterId);
        }
        return new CharacterRow(rows.getLong(1), rows.getInt(2), rows.getInt(3));
      }
    }
  }

  private static ClassRow loadClassByType(Connection conn, int classType) throws SQLException {
    String sql =
        "SELECT Id, CAST(ClassType AS INTEGER), ActionListId, IsCreateableClass "
            + "FROM ClassInfo WHERE CAST(ClassType AS INTEGER) = ? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, classType);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new L003RejectionException(
              L003ErrorCode.CHARACTER_NOT_FOUND, "Unknown character class_id: " + classType);
        }
        return toClassRow(rows);
      }
    }
  }

  private static ClassRow loadClassById(Connection conn, String targetClassId) throws SQLException {
    String sql =
        "SELECT Id, CAST(ClassType AS INTEGER), ActionListId, IsCreateableClass "
            + "FROM ClassInfo WHERE Id = ? COLLATE NOCASE ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, targetClassId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new L003RejectionException(
              L003ErrorCode.UNKNOWN_TARGET_CLASS, "Unknown target class: " + targetClassId);
        }
        return toClassRow(rows);
      }
    }
  }

  private static ClassRow toClassRow(ResultSet rows) throws SQLException {
    String id = L003VanillaLineageCatalog.normalizeId(rows.getString(1));
    int type = rows.getInt(2);
    String actionList = L003VanillaLineageCatalog.normalizeId(rows.getString(3));
    boolean createable = "true".equalsIgnoreCase(rows.getString(4));
    return new ClassRow(id, type, actionList, createable);
  }

  private static void validateOldClass(ClassRow oldClass) {
    if (L003VanillaLineageCatalog.isSideCharacter(oldClass.id(), oldClass.actionListId())) {
      throw new L003RejectionException(
          L003ErrorCode.SIDE_CHARACTER_FORBIDDEN,
          "Side character cannot change class: " + oldClass.id());
    }
    if (oldClass.createable()) {
      throw new L003RejectionException(
          L003ErrorCode.UNPROMOTED_BASE_CLASS,
          "Unpromoted base class cannot use class change voucher: " + oldClass.id());
    }
    if (!L003VanillaLineageCatalog.isConvertibleFamily(oldClass.actionListId())
        || !L003VanillaLineageCatalog.isOpenVanillaBranch(oldClass.actionListId(), oldClass.id())) {
      throw new L003RejectionException(
          L003ErrorCode.UNSUPPORTED_CLASS_BRANCH,
          "Unsupported source class branch: " + oldClass.id());
    }
  }

  private static void validateNextClass(ClassRow nextClass) {
    if (L003VanillaLineageCatalog.isSideCharacter(nextClass.id(), nextClass.actionListId())) {
      throw new L003RejectionException(
          L003ErrorCode.SIDE_CHARACTER_FORBIDDEN,
          "Target side character is forbidden: " + nextClass.id());
    }
    if (nextClass.createable()) {
      throw new L003RejectionException(
          L003ErrorCode.TARGET_IS_BASE_CLASS,
          "Cannot revert to base class: " + nextClass.id());
    }
    if (!L003VanillaLineageCatalog.isConvertibleFamily(nextClass.actionListId())
        || !L003VanillaLineageCatalog.isOpenVanillaBranch(
            nextClass.actionListId(), nextClass.id())) {
      throw new L003RejectionException(
          L003ErrorCode.UNSUPPORTED_CLASS_BRANCH,
          "Unsupported target class branch: " + nextClass.id());
    }
  }

  private static void validateSameLineageAndDistinct(ClassRow oldClass, ClassRow nextClass) {
    if (oldClass.actionListId().isBlank()
        || !oldClass.actionListId().equals(nextClass.actionListId())) {
      throw new L003RejectionException(
          L003ErrorCode.CROSS_LINEAGE_FORBIDDEN,
          "Cross-lineage class change forbidden: "
              + oldClass.actionListId()
              + " -> "
              + nextClass.actionListId());
    }
    if (oldClass.classType() == nextClass.classType() || oldClass.id().equals(nextClass.id())) {
      throw new L003RejectionException(
          L003ErrorCode.SAME_CLASS_FORBIDDEN,
          "Same-class change forbidden: " + oldClass.id());
    }
  }

  private static int validateTierAndAwakening(
      ClassRow oldClass, ClassRow nextClass, AwakeningProgressionDao.State awakening) {
    int oldTier = L003VanillaLineageCatalog.isExClass(oldClass.id()) ? 2 : 1;
    int nextTier = L003VanillaLineageCatalog.isExClass(nextClass.id()) ? 2 : 1;
    if (oldTier != nextTier) {
      throw new L003RejectionException(
          L003ErrorCode.TIER_MISMATCH_FORBIDDEN,
          "Promotion tier mismatch: tier " + oldTier + " -> tier " + nextTier);
    }
    if (oldTier == 2 && !awakening.awakened()) {
      throw new L003RejectionException(
          L003ErrorCode.AWAKENING_STATE_MISMATCH,
          "EX/2nd-tier class change requires awakened progression state");
    }
    return oldTier;
  }
}
