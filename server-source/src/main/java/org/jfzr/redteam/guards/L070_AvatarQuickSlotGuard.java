/* 【模块职责】提供时装快捷栏登记与一键换装的只读安全防线胶囊，校验在线城镇存活、部位白名单、职业类别、等级区间、状态条件与背包页。
 * 【上游入口与下游输出】供 P12InventoryTransformService 与 P12TownAvatarQuickSlotService 在零冲突合并窗口单行接入，仅只读查询数据库不改写表状态。
 * 【线程模型与不变量】全静态无状态只读校验，不持有可变共享状态；部位白名单复用 AppearanceCatalog，穿戴契约对齐 Phase3Gear.verifyWearCandidate。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验规则后运行 L070_AvatarQuickSlotFuzzTest 与 AvatarQuickSlotTownConvenienceRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.feature.P12StockSaveBridge;

/**
 * 零冲突独立防御胶囊：封堵时装快捷栏（0x2483 / 0x951F）的跨职业、超等级、附加状态条件、非时装背包页源物品与非城镇存活换装绕过。
 */
public final class L070_AvatarQuickSlotGuard {
  public static final int AVATAR_LOOK_TAB = 2;
  public static final int DEFAULT_AVATAR_BAG_TAB = 4;
  private static final String EXPECTED_INVENTORY_TAB = "AVATAR_TAB";
  private static final String BLANK_EXPIRE_EXPR =
      "trim(coalesce(v.expire_time, ''), ' ' || char(9) || char(10) || char(13))";
  private static final Pattern LEVEL_RANGE = Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");

  private L070_AvatarQuickSlotGuard() {}

  /** 只读校验结果载体，调用方既可按结果分支处理也可通过 require* 抛出业务拒绝异常。 */
  public record GuardVerdict(boolean allowed, String code, String detail) {
    public static GuardVerdict allow() {
      return new GuardVerdict(true, "OK", "Eligible avatar quickslot operation");
    }

    public static GuardVerdict reject(String code, String detail) {
      return new GuardVerdict(false, code, detail);
    }
  }

  private record CandidateRow(
      int bagTab,
      boolean equipped,
      int stackCount,
      boolean notExpired,
      String inventoryTab,
      String equipPart,
      String equipCategory,
      String limitLevel,
      String statusConditionKey,
      int characterLevel,
      String classEquipCategories) {}

  /**
   * 对齐 P12InventoryTransformService.java:L355，校验 0x951F 快捷栏换装是否处于在线城镇存活状态。
   */
  public static GuardVerdict verifyTownAliveForQuickSlot(boolean onlineTownAlive) {
    if (!onlineTownAlive) {
      return GuardVerdict.reject(
          "TOWN_ALIVE_REQUIRED", "Avatar quickslot equip requires online town alive state");
    }
    return GuardVerdict.allow();
  }

  /**
   * 复刻 Phase3Gear.verifyWearCandidate（L174-L214）的权威穿戴契约，对时装快捷栏目标物品执行无副作用只读校验。
   */
  public static GuardVerdict verifyWearEligibility(
      Connection connection,
      int characterId,
      int partSlot,
      long itemSerial,
      boolean hasSerialHi,
      int expectedAvatarBagTab)
      throws SQLException {
    if (connection == null || characterId <= 0 || expectedAvatarBagTab < 0) {
      return GuardVerdict.reject(
          "INVALID_ARGUMENTS", "Connection, characterId, and expectedAvatarBagTab must be valid");
    }
    if (!AppearanceCatalog.isValidWearSlot(AVATAR_LOOK_TAB, partSlot)) {
      return GuardVerdict.reject(
          "INVALID_PART_SLOT", "Out-of-bounds avatar wear partSlot=" + partSlot);
    }
    String expectedPart = AppearanceCatalog.partForSlot(AVATAR_LOOK_TAB, partSlot);
    CandidateRow row = queryCandidate(connection, characterId, itemSerial, hasSerialHi);
    if (row == null) {
      return GuardVerdict.reject(
          "ITEM_OR_CHARACTER_NOT_FOUND", "Avatar item or character class record not found");
    }
    return evaluateCandidate(row, expectedPart, expectedAvatarBagTab);
  }

  /**
   * 单行热点接线便捷入口：校验不通过时抛出 BusinessRejectionException，触发 P12WaveStateDao.runAtomic 事务回滚。
   */
  public static void requireWearEligibility(
      Connection connection,
      int characterId,
      int partSlot,
      long itemSerial,
      boolean hasSerialHi,
      int expectedAvatarBagTab)
      throws SQLException {
    GuardVerdict verdict =
        verifyWearEligibility(
            connection, characterId, partSlot, itemSerial, hasSerialHi, expectedAvatarBagTab);
    if (!verdict.allowed()) {
      throw new BusinessRejectionException(verdict.code() + ": " + verdict.detail());
    }
  }

  /**
   * 对照 P12TownAvatarQuickSlotService.java:L647-L651，确保被替换的原时装始终退回合法时装背包页。
   */
  public static int resolveSafeReturnTab(
      int incomingTab, boolean incomingWasWorn, int avatarBagTab) {
    int safeAvatarTab = avatarBagTab >= 0 ? avatarBagTab : DEFAULT_AVATAR_BAG_TAB;
    if (incomingWasWorn || incomingTab != safeAvatarTab) {
      return safeAvatarTab;
    }
    return incomingTab;
  }

  /**
   * 判定提交后同步覆盖表是否请求触发 WearSync 推送（对齐 P12StockSaveBridge.WEAR_SYNC_KEY）。
   */
  public static boolean requiresWearSyncFlush(Map<String, Object> overrides) {
    return overrides != null
        && Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.WEAR_SYNC_KEY));
  }

  /**
   * 校验 0x951F 换装提交后的 WearSync 契约：wearChanged 为真时必须写入 WEAR_SYNC_KEY，否则不得误触发。
   */
  public static GuardVerdict verifyPostCommitWearSyncContract(
      boolean wearChanged, Map<String, Object> overrides) {
    boolean signaled = requiresWearSyncFlush(overrides);
    if (wearChanged && !signaled) {
      return GuardVerdict.reject(
          "WEAR_SYNC_KEY_MISSING",
          "wearChanged=true requires P12StockSaveBridge.WEAR_SYNC_KEY=true in overrides");
    }
    if (!wearChanged && signaled) {
      return GuardVerdict.reject(
          "UNEXPECTED_WEAR_SYNC_KEY",
          "wearChanged=false must not set P12StockSaveBridge.WEAR_SYNC_KEY");
    }
    return GuardVerdict.allow();
  }

  /**
   * 校验下游 PostCommitSync 是否按 WEAR_SYNC_KEY 契约消费并调用 WearSync.publish。
   */
  public static GuardVerdict verifyWearSyncPublished(
      boolean wearSyncRequested, boolean wearSyncPublished) {
    if (wearSyncRequested && !wearSyncPublished) {
      return GuardVerdict.reject(
          "WEAR_SYNC_NOT_CONSUMED",
          "WEAR_SYNC_KEY was signaled but downstream PostCommitSync did not invoke WearSync.publish");
    }
    if (!wearSyncRequested && wearSyncPublished) {
      return GuardVerdict.reject(
          "UNEXPECTED_WEAR_SYNC_PUBLISH",
          "WearSync.publish was invoked without WEAR_SYNC_KEY signal");
    }
    return GuardVerdict.allow();
  }

  private static CandidateRow queryCandidate(
      Connection connection, int characterId, long itemSerial, boolean hasSerialHi)
      throws SQLException {
    String serialExpr =
        hasSerialHi
            ? "((COALESCE(v.item_serial_hi, 0) << 32) | (v.item_serial & 4294967295))"
            : "v.item_serial";
    String sql =
        "SELECT v.tab, v.equipped, v.stack_count,"
            + " CASE WHEN "
            + BLANK_EXPIRE_EXPR
            + " = ''"
            + " OR julianday(v.expire_time) > julianday('now') THEN 1 ELSE 0 END,"
            + " i.InventoryTab, i.EquipInfo_EquipPart, i.EquipInfo_EquipCategory,"
            + " i.EquipInfo_LimitLevel, i.StatusCondition_key, ch.level, cl.EquipCategories"
            + " FROM character_inventory v"
            + " JOIN ItemInfo i ON (v.item_row_id > 0 AND i.row_id = v.item_row_id AND i.Id = v.item_id)"
            + " OR (v.item_row_id <= 0 AND i.Id = v.item_id)"
            + " JOIN game_character ch ON ch.id = v.character_id AND ch.delete_at IS NULL"
            + " JOIN ClassInfo cl ON CAST(cl.ClassType AS INTEGER) = ch.class_id"
            + " WHERE v.character_id = ? AND "
            + serialExpr
            + " = ?"
            + " ORDER BY cl.rowid LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, itemSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new CandidateRow(
            rs.getInt(1),
            rs.getInt(2) != 0,
            rs.getInt(3),
            rs.getInt(4) != 0,
            rs.getString(5),
            rs.getString(6),
            rs.getString(7),
            rs.getString(8),
            rs.getString(9),
            rs.getInt(10),
            rs.getString(11));
      }
    }
  }

  private static GuardVerdict evaluateCandidate(
      CandidateRow row, String expectedPart, int expectedAvatarBagTab) {
    if (row.stackCount() != 1
        || !EXPECTED_INVENTORY_TAB.equals(row.inventoryTab())
        || !expectedPart.equals(row.equipPart())) {
      return GuardVerdict.reject(
          "PART_OR_TAB_MISMATCH",
          "Item stack/inventoryTab/equipPart mismatch for expectedPart=" + expectedPart);
    }
    if (!row.notExpired()) {
      return GuardVerdict.reject("ITEM_EXPIRED", "Avatar item has expired");
    }
    if (!row.equipped() && row.bagTab() != expectedAvatarBagTab) {
      return GuardVerdict.reject(
          "INVALID_SOURCE_BAG_TAB",
          "Unworn avatar item resides in non-avatar tab=" + row.bagTab());
    }
    if (!matchesClassCategory(row.classEquipCategories(), row.equipCategory())) {
      return GuardVerdict.reject(
          "CLASS_MISMATCH",
          "Class cannot equip category=" + Objects.toString(row.equipCategory(), ""));
    }
    if (!matchesLevelRange(row.limitLevel(), row.characterLevel())) {
      return GuardVerdict.reject(
          "LEVEL_OUT_OF_RANGE",
          "Character level="
              + row.characterLevel()
              + " outside limit="
              + Objects.toString(row.limitLevel(), ""));
    }
    if (!Objects.toString(row.statusConditionKey(), "").isBlank()) {
      return GuardVerdict.reject(
          "STATUS_CONDITION_RESTRICTED",
          "Unverified StatusCondition_key=" + row.statusConditionKey());
    }
    return GuardVerdict.allow();
  }

  private static boolean matchesClassCategory(String classCategories, String itemCategory) {
    if (itemCategory == null || itemCategory.isBlank()) {
      return false;
    }
    String raw = Objects.toString(classCategories, "");
    return Arrays.asList(raw.split("\\|")).contains(itemCategory);
  }

  private static boolean matchesLevelRange(String limitLevel, int characterLevel) {
    Matcher matcher = LEVEL_RANGE.matcher(Objects.toString(limitLevel, ""));
    if (!matcher.matches()) {
      return false;
    }
    int minLevel = Integer.parseInt(matcher.group(1));
    int maxLevel = Integer.parseInt(matcher.group(2));
    return characterLevel >= minLevel && characterLevel <= maxLevel;
  }
}
