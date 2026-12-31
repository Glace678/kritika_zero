/* 【模块职责】提供默认拒绝（fail-closed）的背包页签容量解析、页签码校验与格位边界守卫。
 * 【上游入口与下游输出】供 InventoryCapacityDao、InventoryTabIndex、ConsumableUseDao、SkillResetSync、StockInventoryTransactions、HomesteadInventoryBridge 与 FeatureInventoryMoves 单行接入；读取 inventory_tab_map 与角色扩容状态。
 * 【线程模型与不变量】无状态纯函数与单连接只读查询；负数/PENDING/未注册页签一律返回 0 或抛出 IllegalArgumentException，合法非 ROLE 页签保留原版默认容量。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 及 L062_TabCapacityGuardTest、InventorySlotOverflowFuzzTest 回归。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.feature.FeatureConfig;

/**
 * L062 fail-closed guard capsule for inventory tab resolution and slot capacity enforcement.
 *
 * <p>Eliminates two fail-open behaviors without mutating legacy classes:
 * <ul>
 *   <li>Unregistered, negative, or {@code PENDING} tabs never inherit {@link FeatureConfig#INVENTORY_CAP}.
 *   <li>Unknown or blank tab code strings never silently map to {@code 12} ({@code PENDING}).
 * </ul>
 */
public final class L062_InventoryTabCapacityGuard {
  public static final int PENDING_TAB_INDEX = 12;

  private static final String ACTIVE_TAB_SCOPE_SQL =
      "SELECT scope FROM inventory_tab_map"
          + " WHERE tab_value=? AND code IS NOT NULL"
          + " AND TRIM(code)<>'' AND UPPER(TRIM(code))<>'PENDING' LIMIT 1";

  private static final String ACTIVE_TAB_VALUE_SQL =
      "SELECT tab_value FROM inventory_tab_map"
          + " WHERE UPPER(TRIM(code))=? AND UPPER(TRIM(code))<>'PENDING' LIMIT 1";

  private L062_InventoryTabCapacityGuard() {}

  /**
   * Resolves slot capacity with strict fail-closed semantics.
   *
   * <p>Only tabs registered in {@code inventory_tab_map} with a non-blank {@code code <> 'PENDING'}
   * and non-blank {@code scope} are permitted:
   * <ul>
   *   <li>{@code ROLE} scope returns {@link InventoryCapacityDao#state(Connection, long)}.slots().
   *   <li>Other registered scopes (e.g. {@code AVATAR}, {@code QUEST}, {@code PET}) preserve
   *       {@link FeatureConfig#INVENTORY_CAP}.
   *   <li>Negative, {@code PENDING}, or unregistered tabs fail closed with {@code 0}.
   * </ul>
   */
  public static int resolveStrictCapacity(Connection connection, long characterId, int tab)
      throws Exception {
    requireConnection(connection);
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Character id must be positive: " + characterId);
    }
    if (tab < 0) {
      return 0;
    }
    String scope = queryActiveTabScope(connection, tab);
    if (scope == null) {
      return 0;
    }
    if ("ROLE".equalsIgnoreCase(scope)) {
      return InventoryCapacityDao.state(connection, characterId).slots();
    }
    return Math.max(0, FeatureConfig.INVENTORY_CAP);
  }

  /**
   * Strict variant of {@link #resolveStrictCapacity(Connection, long, int)} that throws
   * {@link IllegalArgumentException} instead of returning {@code 0} for invalid tabs.
   */
  public static int resolveStrictCapacityOrThrow(Connection connection, long characterId, int tab)
      throws Exception {
    int capacity = resolveStrictCapacity(connection, characterId, tab);
    if (capacity <= 0) {
      throw new IllegalArgumentException("Unregistered or PENDING inventory tab: " + tab);
    }
    return capacity;
  }

  /**
   * Strictly parses a tab code string into its canonical tab index {@code [0, 11]}.
   *
   * <p>Rejects {@code null}, blank, {@code PENDING}, and unknown codes by throwing
   * {@link IllegalArgumentException} instead of silently returning {@code 12}.
   */
  public static int parseStrictTabIndex(String rawTabCode) {
    if (rawTabCode == null || rawTabCode.isBlank()) {
      throw new IllegalArgumentException("Inventory tab code is required");
    }
    String normalized = rawTabCode.strip().toUpperCase(Locale.ROOT);
    if ("PENDING".equals(normalized)) {
      throw new IllegalArgumentException("PENDING inventory tab is forbidden");
    }
    return switch (normalized) {
      case "EQUIPMENT_TAB" -> 0;
      case "CONSUME_TAB" -> 1;
      case "JEWEL_TAB" -> 2;
      case "MATERIAL_TAB" -> 3;
      case "QUEST_TAB" -> 4;
      case "CRYSTAL_TAB" -> 5;
      case "AVATAR_TAB" -> 6;
      case "PET_EQUIPMENT_TAB" -> 7;
      case "PET_MATERIAL_TAB" -> 8;
      case "PET_CONSUME_TAB" -> 9;
      case "PET_EXTEND_TAB" -> 10;
      case "PET_TAB" -> 11;
      default -> throw new IllegalArgumentException("Unknown inventory tab code: " + rawTabCode);
    };
  }

  /**
   * Resolves a tab code against {@code inventory_tab_map} with strict fallback to
   * {@link #parseStrictTabIndex(String)} (never falling back to {@code PENDING(12)}).
   */
  public static int resolveStrictTabValue(Connection connection, String rawTabCode)
      throws SQLException {
    requireConnection(connection);
    int canonical = parseStrictTabIndex(rawTabCode);
    String normalized = rawTabCode.strip().toUpperCase(Locale.ROOT);
    try (PreparedStatement query = connection.prepareStatement(ACTIVE_TAB_VALUE_SQL)) {
      query.setString(1, normalized);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return canonical;
        }
        int mapped = rows.getInt(1);
        if (mapped < 0 || mapped == PENDING_TAB_INDEX) {
          throw new IllegalArgumentException(
              "Invalid mapped tab_value=" + mapped + " for code=" + normalized);
        }
        return mapped;
      }
    }
  }

  /**
   * Single-line entry point for callers validating {@code (tab, slot)} before reading or mutating
   * {@code character_inventory}.
   *
   * @return resolved strict capacity when {@code slot} is within {@code [0, capacity - 1]}
   * @throws IllegalArgumentException if the tab is unregistered/PENDING/negative or slot is out of
   *     bounds
   */
  public static int requireSlotWithinStrictCapacity(
      Connection connection, long characterId, int tab, int slot) throws Exception {
    int capacity = resolveStrictCapacityOrThrow(connection, characterId, tab);
    if (slot < 0 || slot >= capacity) {
      throw new IllegalArgumentException(
          "Inventory slot out of strict capacity: tab="
              + tab
              + ", slot="
              + slot
              + ", capacity="
              + capacity);
    }
    return capacity;
  }

  /**
   * Checks whether {@code tab} is an active, non-negative, non-{@code PENDING} tab in
   * {@code inventory_tab_map}.
   */
  public static boolean isRegisteredActiveTab(Connection connection, int tab) throws SQLException {
    requireConnection(connection);
    if (tab < 0) {
      return false;
    }
    return queryActiveTabScope(connection, tab) != null;
  }

  private static String queryActiveTabScope(Connection connection, int tab) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(ACTIVE_TAB_SCOPE_SQL)) {
      query.setInt(1, tab);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String scope = rows.getString(1);
        if (scope == null || scope.isBlank()) {
          return null;
        }
        return scope.trim();
      }
    }
  }

  private static void requireConnection(Connection connection) {
    if (connection == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
  }
}
