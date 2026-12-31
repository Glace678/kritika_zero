// 【模块职责】提供无副作用的印记穿戴态只读守卫，排除 p8_imprinting_slot 已绑定实例并拦截非法消耗。
// 【上游入口与下游输出】供 EquipmentInstances.clearStaleEquipped 与 ImprintingInventory 扣减路径一键接线调用。
// 【线程模型与不变量】无状态纯静态只读查询，严格按 character_id 隔离，不执行任何写 SQL 或 DDL，兼容缺少 p8_imprinting_slot 的最小库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更查询条件后运行 JewelImprintCraftFuzzTest 验证孤立行清理、双用拦截与卸下闭环。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * L065 zero-conflict production guard capsule protecting equipped imprinting instances from:
 * 1) Being reset to equipped=0 by EquipmentInstances.clearStaleEquipped(), and
 * 2) Being consumed as unequipped materials by ImprintingInventory.consumeUnequippedItems().
 */
public final class L065_ImprintingEquipGuard {
  private static final String IMPRINTING_SLOT_TABLE = "p8_imprinting_slot";
  private static final String CHECK_TABLE_SQL =
      "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
  private static final String SELECT_BOUND_IDS_SQL =
      "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=? AND instance_id IS NOT NULL";
  private static final String EXISTS_BOUND_ID_SQL =
      "SELECT 1 FROM p8_imprinting_slot WHERE character_id=? AND instance_id=? LIMIT 1";
  private static final String CHECK_INVENTORY_CONSUMABLE_SQL =
      "SELECT equipped, slot_index, stack_count FROM character_inventory"
          + " WHERE id=? AND character_id=? LIMIT 1";
  private static final String NOT_BOUND_EXISTS_SQL =
      " AND NOT EXISTS(SELECT 1 FROM p8_imprinting_slot p"
          + " WHERE p.character_id=character_inventory.character_id"
          + " AND p.instance_id=character_inventory.id)";

  private L065_ImprintingEquipGuard() {}

  /** Returns true if p8_imprinting_slot exists in the current SQLite connection. */
  public static boolean hasImprintingSlotTable(Connection connection) throws SQLException {
    requireConnection(connection);
    try (PreparedStatement stmt = connection.prepareStatement(CHECK_TABLE_SQL)) {
      stmt.setString(1, IMPRINTING_SLOT_TABLE);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  /**
   * Returns an immutable set of all non-null instance_ids currently bound in p8_imprinting_slot
   * for the given character. Legacy rows with instance_id IS NULL are safely ignored.
   */
  public static Set<Long> findBoundImprintingInstanceIds(Connection connection, long characterId)
      throws SQLException {
    requireConnection(connection);
    if (characterId <= 0L || !hasImprintingSlotTable(connection)) {
      return Set.of();
    }
    Set<Long> boundIds = new HashSet<>();
    try (PreparedStatement stmt = connection.prepareStatement(SELECT_BOUND_IDS_SQL)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          boundIds.add(rows.getLong(1));
        }
      }
    }
    return Collections.unmodifiableSet(boundIds);
  }

  /** Returns true if the given inventory instance is actively bound in p8_imprinting_slot. */
  public static boolean isBoundToImprintingSlot(
      Connection connection, long characterId, long instanceId) throws SQLException {
    requireConnection(connection);
    if (characterId <= 0L || instanceId <= 0L || !hasImprintingSlotTable(connection)) {
      return false;
    }
    try (PreparedStatement stmt = connection.prepareStatement(EXISTS_BOUND_ID_SQL)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, instanceId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  /**
   * Filters EquipmentInstances.clearStaleEquipped() candidate instance IDs so that any instance
   * bound in p8_imprinting_slot is excluded from being reset to equipped=0.
   *
   * <p>Accepts {@code Collection<?>} to integrate cleanly in 1 line with legacy raw ArrayList
   * callers without unchecked warnings.
   */
  public static List<Long> filterClearStaleCandidates(
      Connection connection, long characterId, Collection<?> candidateInstanceIds)
      throws SQLException {
    requireConnection(connection);
    if (candidateInstanceIds == null || candidateInstanceIds.isEmpty()) {
      return List.of();
    }
    Set<Long> boundIds = findBoundImprintingInstanceIds(connection, characterId);
    List<Long> staleIds = new ArrayList<>(candidateInstanceIds.size());
    for (Object item : candidateInstanceIds) {
      if (item instanceof Number number) {
        long instanceId = number.longValue();
        if (!boundIds.contains(instanceId)) {
          staleIds.add(instanceId);
        }
      }
    }
    return Collections.unmodifiableList(staleIds);
  }

  /**
   * Returns a SQL predicate fragment excluding p8_imprinting_slot-bound rows for
   * EquipmentInstances.clearStaleEquipped(), or an empty string on minimal DBs without the table.
   */
  public static String staleEquippedExclusionSql(Connection connection) throws SQLException {
    if (!hasImprintingSlotTable(connection)) {
      return "";
    }
    return NOT_BOUND_EXISTS_SQL;
  }

  /**
   * Returns a SQL predicate fragment for ImprintingInventory unequipped stock queries
   * (sumUnequippedStock & consumeUnequippedItems), enforcing slot_index>=0 and excluding
   * p8_imprinting_slot-bound instances.
   */
  public static String unequippedConsumeSqlFilter(Connection connection) throws SQLException {
    if (!hasImprintingSlotTable(connection)) {
      return " AND slot_index>=0";
    }
    return " AND slot_index>=0" + NOT_BOUND_EXISTS_SQL;
  }

  /**
   * Verifies that a character_inventory instance is genuinely an unequipped bag item eligible for
   * disassembly/composition: equipped==0, slot_index>=0, stack_count>0, and NOT bound in
   * p8_imprinting_slot.
   */
  public static boolean isConsumableUnequippedInstance(
      Connection connection, long characterId, long instanceId) throws SQLException {
    requireConnection(connection);
    if (characterId <= 0L || instanceId <= 0L) {
      return false;
    }
    if (isBoundToImprintingSlot(connection, characterId, instanceId)) {
      return false;
    }
    try (PreparedStatement stmt = connection.prepareStatement(CHECK_INVENTORY_CONSUMABLE_SQL)) {
      stmt.setLong(1, instanceId);
      stmt.setLong(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        int equipped = rows.getInt(1);
        int slotIndex = rows.getInt(2);
        int stackCount = rows.getInt(3);
        return equipped == 0 && slotIndex >= 0 && stackCount > 0;
      }
    }
  }

  /**
   * Fail-closed guard for ImprintingInventory.consumeUnequippedItems() before calling
   * consumeStack(). Throws IllegalArgumentException if the instance is equipped, slot_index<0,
   * empty, or still bound in p8_imprinting_slot.
   */
  public static void requireConsumableUnequippedInstance(
      Connection connection, long characterId, long instanceId) throws SQLException {
    if (!isConsumableUnequippedInstance(connection, characterId, instanceId)) {
      throw new IllegalArgumentException(
          "Refused to consume equipped or slot-bound imprinting instance: " + instanceId);
    }
  }

  private static void requireConnection(Connection connection) {
    if (connection == null) {
      throw new IllegalArgumentException("SQLite connection must not be null");
    }
  }
}
