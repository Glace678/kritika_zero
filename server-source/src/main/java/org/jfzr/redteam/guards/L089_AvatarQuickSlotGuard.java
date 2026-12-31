/* 【模块职责】提供时装快捷栏穿戴资格的零侵入无状态防御胶囊，补齐职业、等级区间与状态条件三重门禁。
 * 【上游入口与下游输出】供 P12TownAvatarQuickSlotService.findValidAvatarItem 在 P12WaveStateDao.runAtomic 写事务内调用，联表只读 character_inventory/ItemInfo/game_character/ClassInfo。
 * 【线程模型与不变量】完全无状态且复用调用方 JDBC Connection；缺表、缺行或畸形等级规则一律 fail-closed 拒绝，绝不泄露 NumberFormatException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验规则后执行 python3 server-source/build.py 并运行 org.jfzr.redteam.race.L089_ClassChangeSkillResetRaceTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

/**
 * Stateless drop-in wear eligibility guard for Avatar QuickSlot registration and equip flows.
 *
 * <p>Aligns {@code P12TownAvatarQuickSlotService.findValidAvatarItem} with the class-category,
 * level-range, and status-condition gates enforced by {@code Phase3Gear.verifyWearCandidate} and
 * {@code EquipmentActionDao.validateRequirements}.
 */
public final class L089_AvatarQuickSlotGuard {
  private static final Pattern LEVEL_RANGE_PATTERN =
      Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");

  private static final String ELIGIBILITY_QUERY_SQL =
      "SELECT i.EquipInfo_EquipCategory, i.EquipInfo_LimitLevel, i.StatusCondition_key,"
          + " ch.level, cl.EquipCategories "
          + "FROM character_inventory v "
          + "JOIN ItemInfo i ON (v.item_row_id > 0 AND i.row_id = v.item_row_id AND i.Id = v.item_id) "
          + "OR (v.item_row_id <= 0 AND i.Id = v.item_id) "
          + "JOIN game_character ch ON ch.id = v.character_id "
          + "JOIN ClassInfo cl ON CAST(cl.ClassType AS INTEGER) = ch.class_id "
          + "WHERE v.id = ? AND v.character_id = ? "
          + "ORDER BY cl.row_id LIMIT 1";

  private L089_AvatarQuickSlotGuard() {}

  /**
   * Checks whether the character is eligible to wear the avatar inventory row inside the caller's
   * active transaction connection. Fails closed on missing schema, missing rows, or malformed rules.
   */
  public static boolean isWearEligible(
      Connection connection, int characterId, long inventoryRowId) throws SQLException {
    return evaluateEligibility(connection, characterId, inventoryRowId) == null;
  }

  /**
   * Asserts wear eligibility and throws {@link BusinessRejectionException} on any gate violation so
   * {@code P12WaveStateDao.runAtomic} rolls back the enclosing write transaction cleanly.
   */
  public static void assertWearEligible(
      Connection connection, int characterId, long inventoryRowId) throws SQLException {
    String rejectionReason = evaluateEligibility(connection, characterId, inventoryRowId);
    if (rejectionReason != null) {
      throw new BusinessRejectionException(rejectionReason);
    }
  }

  private static String evaluateEligibility(
      Connection connection, int characterId, long inventoryRowId) throws SQLException {
    if (connection == null || characterId <= 0 || inventoryRowId <= 0L) {
      return "Invalid avatar wear guard arguments";
    }
    if (!hasRequiredSchema(connection)) {
      return "Missing required character/class/item schema for avatar wear guard";
    }
    try (PreparedStatement statement = connection.prepareStatement(ELIGIBILITY_QUERY_SQL)) {
      statement.setLong(1, inventoryRowId);
      statement.setInt(2, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return "Missing character, class, or avatar item metadata";
        }
        return checkWearGates(
            rows.getString(1),
            rows.getString(2),
            rows.getString(3),
            rows.getInt(4),
            rows.getString(5));
      }
    }
  }

  private static boolean hasRequiredSchema(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "character_inventory")
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "game_character")
        && TradeModels.tableExists(connection, "ClassInfo");
  }

  private static String checkWearGates(
      String equipCategory,
      String limitLevel,
      String statusCondition,
      int characterLevel,
      String allowedCategories) {
    if (!isCategoryAllowed(equipCategory, allowedCategories)) {
      return "Avatar equip category not allowed for class: " + equipCategory;
    }
    if (!isLevelAllowed(limitLevel, characterLevel)) {
      return "Character level " + characterLevel + " fails limit rule: " + limitLevel;
    }
    if (statusCondition != null && !statusCondition.isBlank()) {
      return "Avatar item has unsupported non-empty status condition: " + statusCondition;
    }
    return null;
  }

  private static boolean isCategoryAllowed(String equipCategory, String allowedCategories) {
    if (equipCategory == null || equipCategory.isBlank()) {
      return true;
    }
    if (allowedCategories == null || allowedCategories.isBlank()) {
      return false;
    }
    return Arrays.asList(allowedCategories.split("\\|")).contains(equipCategory);
  }

  private static boolean isLevelAllowed(String limitLevel, int characterLevel) {
    if (limitLevel == null || limitLevel.isBlank()) {
      return true;
    }
    Matcher matcher = LEVEL_RANGE_PATTERN.matcher(limitLevel.trim());
    if (!matcher.matches()) {
      return false;
    }
    try {
      int minLevel = Integer.parseInt(matcher.group(1));
      int maxLevel = Integer.parseInt(matcher.group(2));
      return minLevel <= maxLevel && characterLevel >= minLevel && characterLevel <= maxLevel;
    } catch (NumberFormatException invalidRange) {
      return false;
    }
  }
}
