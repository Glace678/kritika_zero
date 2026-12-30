/* 【模块职责】提供 L063 时装快捷栏全链路准入校验、城镇存活守卫与跨槽位外观/面板重算同步判定胶囊。
 * 【上游入口与下游输出】供 P12TownAvatarQuickSlotService 与 P12InventoryTransformService 接线调用，只读校验 character_inventory、ItemInfo、game_character、ClassInfo 与 p3_worn。
 * 【线程模型与不变量】无状态纯函数与只读 SQL 守卫；对职业、等级、状态条件、在包位置及穿戴槽位执行 fail-closed 校验，绝不放行越权时装。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动后执行 build.py 与 org.jfzr.redteam.fuzz.L063_EquipmentSwapStatFuzzTest，确保零冲突文件锁。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

/**
 * L063 defense capsule for avatar quickslot registration, equip eligibility, town-alive checks,
 * and cross-tab appearance/status resync decisions.
 */
public final class L063_AvatarQuickSlotAuthorityGuard {
  public static final int AVATAR_STAT_TAB = 1;
  public static final int AVATAR_LOOK_TAB = 2;
  public static final int DEFAULT_AVATAR_BAG_TAB = 4;

  private static final List<String> AVATAR_PARTS =
      List.of(
          "FACE",
          "HEAD",
          "UPPERACC",
          "HAND",
          "UPPER",
          "BACK",
          "FOOT",
          "LOWER",
          "LOWERACC",
          "EVENT",
          "EVENT",
          "EVENT",
          "EVENT",
          "EVENT_WEAPON",
          "FOOTPRINT");

  private static final Pattern LIMIT_LEVEL_PATTERN =
      Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");

  private L063_AvatarQuickSlotAuthorityGuard() {}

  /** Validated avatar candidate ready for quickslot registration or wardrobe swap. */
  public record AvatarCandidate(
      long id,
      int tab,
      int slotIndex,
      boolean equipped,
      Integer wornTab,
      Integer wornSlot) {
    /** Returns true when the candidate currently resides in the stat-bearing avatar tab (tab=1). */
    public boolean isWornInStatAvatarTab() {
      return wornTab != null && wornTab == AVATAR_STAT_TAB;
    }
  }

  /** Sync directive indicating which post-swap broadcasts must be emitted. */
  public record SyncDirective(boolean wearSyncRequired, boolean statusResyncRequired) {}

  private record WornPosition(int tab, int slot) {}

  /**
   * Validates that an avatar item is owned by {@code characterId}, matches {@code partSlot},
   * satisfies class/level/status-condition/expiry/stack rules, and resides in either the legal
   * avatar bag tab or the character's {@code p3_worn} avatar wardrobe.
   */
  public static AvatarCandidate validateAvatarCandidate(
      Connection conn, int characterId, int partSlot, long itemSerial, boolean hasSerialHi)
      throws SQLException {
    if (conn == null || characterId <= 0 || itemSerial == 0L) {
      return null;
    }
    String expectedPart = resolveAvatarPart(partSlot);
    if (expectedPart == null || !hasRequiredTables(conn)) {
      return null;
    }
    String sql = buildCandidateQuery(conn, hasSerialHi);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, itemSerial);
      ps.setString(3, expectedPart);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return evaluateCandidateRow(conn, characterId, expectedPart, rs);
      }
    }
  }

  /**
   * Returns true when an avatar quickslot swap touched {@code tab=1} (stat-bearing avatar slot)
   * and therefore must publish {@code ActorEquipmentStatusSync} in addition to {@code WearSync}.
   */
  public static boolean requiresStatusResync(boolean touchedStatAvatarTab) {
    return touchedStatAvatarTab;
  }

  /** Computes the required appearance and stat sync actions after a quickslot swap. */
  public static SyncDirective planSwapSync(boolean swappedAny, boolean touchedStatAvatarTab) {
    boolean statusNeeded = requiresStatusResync(touchedStatAvatarTab);
    return new SyncDirective(swappedAny || statusNeeded, statusNeeded);
  }

  /** Guards town-only quickslot mutations against combat, dead, or non-town sessions. */
  public static void requireTownAlive(boolean onlineTownAlive) {
    if (!onlineTownAlive) {
      throw new BusinessRejectionException("Avatar quickslot requires an alive town session");
    }
  }

  private static String resolveAvatarPart(int partSlot) {
    if (partSlot < 0 || partSlot >= AVATAR_PARTS.size()) {
      return null;
    }
    return AVATAR_PARTS.get(partSlot);
  }

  private static boolean hasRequiredTables(Connection conn) throws SQLException {
    return TradeModels.tableExists(conn, "character_inventory")
        && TradeModels.tableExists(conn, "ItemInfo")
        && TradeModels.tableExists(conn, "game_character")
        && TradeModels.tableExists(conn, "ClassInfo");
  }

  private static String buildCandidateQuery(Connection conn, boolean hasSerialHi)
      throws SQLException {
    String serialExpr =
        hasSerialHi
            ? "((COALESCE(v.item_serial_hi, 0) << 32) | (v.item_serial & 4294967295))"
            : "v.item_serial";
    boolean hasExpire = TradeModels.columnExists(conn, "character_inventory", "expire_time");
    String expirePredicate =
        hasExpire
            ? " AND (COALESCE(v.expire_time, '') = '' OR julianday(v.expire_time) > julianday('now'))"
            : "";
    return "SELECT v.id, v.tab, v.slot_index, v.equipped,"
        + " i.EquipInfo_EquipCategory, i.EquipInfo_LimitLevel, i.StatusCondition_key,"
        + " ch.level, ci.EquipCategories"
        + " FROM character_inventory v"
        + " JOIN ItemInfo i ON (v.item_row_id > 0 AND i.row_id = v.item_row_id AND i.Id = v.item_id)"
        + " OR (v.item_row_id <= 0 AND i.Id = v.item_id)"
        + " JOIN game_character ch ON ch.id = v.character_id"
        + " JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER) = ch.class_id"
        + " WHERE v.character_id = ? AND "
        + serialExpr
        + " = ? AND v.stack_count = 1"
        + " AND i.InventoryTab = 'AVATAR_TAB' AND i.EquipInfo_EquipPart = ?"
        + expirePredicate
        + " LIMIT 1";
  }

  private static AvatarCandidate evaluateCandidateRow(
      Connection conn, int characterId, String expectedPart, ResultSet rs) throws SQLException {
    long instanceId = rs.getLong(1);
    int bagTab = rs.getInt(2);
    int slotIndex = rs.getInt(3);
    boolean equipped = rs.getInt(4) != 0;
    String equipCategory = rs.getString(5);
    String limitLevel = rs.getString(6);
    String statusCondition = rs.getString(7);
    int charLevel = rs.getInt(8);
    String classCategories = rs.getString(9);

    if (!isCategoryAllowed(equipCategory, classCategories)) {
      return null;
    }
    if (!isLevelAllowed(charLevel, limitLevel)) {
      return null;
    }
    if (statusCondition != null && !statusCondition.isBlank()) {
      return null;
    }
    return verifyLocation(conn, characterId, expectedPart, instanceId, bagTab, slotIndex, equipped);
  }

  private static boolean isCategoryAllowed(String equipCategory, String classCategories) {
    if (equipCategory == null || equipCategory.isBlank()) {
      return true;
    }
    if (classCategories == null || classCategories.isBlank()) {
      return false;
    }
    String target = equipCategory.trim();
    for (String token : classCategories.split("\\|")) {
      if (target.equals(token.trim())) {
        return true;
      }
    }
    return false;
  }

  private static boolean isLevelAllowed(int charLevel, String limitLevel) {
    if (limitLevel == null || limitLevel.isBlank()) {
      return true;
    }
    Matcher matcher = LIMIT_LEVEL_PATTERN.matcher(limitLevel.trim());
    if (!matcher.matches()) {
      return false;
    }
    int minLevel = Integer.parseInt(matcher.group(1));
    int maxLevel = Integer.parseInt(matcher.group(2));
    if (minLevel > maxLevel) {
      return false;
    }
    return charLevel >= minLevel && charLevel <= maxLevel;
  }

  private static AvatarCandidate verifyLocation(
      Connection conn,
      int characterId,
      String expectedPart,
      long instanceId,
      int bagTab,
      int slotIndex,
      boolean equipped)
      throws SQLException {
    if (!equipped) {
      int avatarBagTab = resolveAvatarBagTab(conn);
      if (slotIndex < 0 || bagTab != avatarBagTab) {
        return null;
      }
      return new AvatarCandidate(instanceId, bagTab, slotIndex, false, null, null);
    }
    WornPosition worn = findWornAvatar(conn, characterId, instanceId);
    if (worn == null) {
      return null;
    }
    String wornPart = resolveAvatarPart(worn.slot());
    if (!expectedPart.equals(wornPart)) {
      return null;
    }
    return new AvatarCandidate(instanceId, bagTab, slotIndex, true, worn.tab(), worn.slot());
  }

  private static int resolveAvatarBagTab(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "inventory_tab_map")) {
      return DEFAULT_AVATAR_BAG_TAB;
    }
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT tab_value FROM inventory_tab_map WHERE code='AVATAR_TAB' LIMIT 1")) {
      return rs.next() ? rs.getInt(1) : DEFAULT_AVATAR_BAG_TAB;
    }
  }

  private static WornPosition findWornAvatar(Connection conn, int characterId, long instanceId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p3_worn")) {
      return null;
    }
    String sql =
        "SELECT tab, slot FROM p3_worn"
            + " WHERE character_id = ? AND instance = ? AND tab IN (?, ?) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, instanceId);
      ps.setInt(3, AVATAR_STAT_TAB);
      ps.setInt(4, AVATAR_LOOK_TAB);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new WornPosition(rs.getInt(1), rs.getInt(2)) : null;
      }
    }
  }
}
