// 【模块职责】提供重鉴定同装备并发互斥、空基线 Fail-Closed 漂移校验、保护石/锁词条石乐观扣料及活跃交易锁联动守卫。
// 【上游入口与下游输出】供 RepairAndOptionService 与 EquipmentIdentificationValues 在既有 SQLite 写事务内调用；异常时由外层事务回滚。
// 【线程模型与不变量】无状态纯静态守卫，全部 SQL 复用调用方 BEGIN IMMEDIATE 连接；禁止同装备未确认暂存重入覆写与超扣，不改原版词条权重。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整守卫逻辑后运行 build.py 与 L081_ReidentifySameGearRaceTest 验证 16 线程并发、空基线与乐观 CAS。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import org.jfzr.economy.TradeModels;

/**
 * L081 standalone concurrency and fail-closed baseline guard capsule for equipment reidentification.
 */
public final class L081_ReidentifyConcurrencyGuard {
  public static final String PENDING_TABLE = "pending_reidentify_options";
  public static final String STATUS_TABLE = "equipment_instance_status";
  public static final String IDENTIFY_SOURCE = "p3:SDB-identify";

  private static final String SQL_LIST_PENDING =
      "SELECT instance_id FROM "
          + PENDING_TABLE
          + " WHERE character_id=? ORDER BY created_at_ms DESC, instance_id DESC";

  private static final String SQL_DELETE_PENDING =
      "DELETE FROM " + PENDING_TABLE + " WHERE character_id=? AND instance_id=?";

  private static final String SQL_READ_IDENTIFIED_OPTIONS =
      "SELECT status_key, value FROM "
          + STATUS_TABLE
          + " WHERE instance_id=? AND kind='STATUS' AND source=? ORDER BY status_key";

  private static final String SQL_DELETE_STACK_OPTIMISTIC =
      "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?";

  private static final String SQL_UPDATE_STACK_OPTIMISTIC =
      "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=? AND stack_count=?";

  private L081_ReidentifyConcurrencyGuard() {}

  /**
   * Purges orphan pending rows for {@code owner} and rejects staging whenever any valid
   * unconfirmed pending record exists—including when {@code pendingId == targetGearId}.
   */
  public static void assertNoActivePendingForOwner(
      Connection connection, long owner, long targetGearId, Predicate<Long> gearExists)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(gearExists, "gearExists");
    requirePositiveId("owner", owner);
    requirePositiveId("targetGearId", targetGearId);
    if (!TradeModels.tableExists(connection, PENDING_TABLE)) {
      return;
    }
    List<Long> pendingIds = listPendingInstanceIds(connection, owner);
    Long activePendingId = null;
    for (long pendingId : pendingIds) {
      if (!gearExists.test(pendingId)) {
        deletePendingRow(connection, owner, pendingId);
        continue;
      }
      if (activePendingId == null) {
        activePendingId = pendingId;
      }
    }
    if (activePendingId != null) {
      throw new IllegalArgumentException(buildPendingConflictMessage(activePendingId, targetGearId));
    }
  }

  /**
   * Fail-closed baseline drift check. Treats {@code null} or empty {@code baselineOptions} as
   * expecting no currently identified options; if current identified options are non-empty,
   * returns {@code true} so the caller clears the stale pending record ({@code STALE_CLEARED}).
   */
  public static boolean hasBaselineDriftedStrict(
      Connection connection, long gearId, Map<String, Double> baselineOptions) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositiveId("gearId", gearId);
    Map<String, Double> currentOptions = readIdentifiedOptions(connection, gearId);
    if (baselineOptions == null || baselineOptions.isEmpty()) {
      return !currentOptions.isEmpty();
    }
    return !optionsEqualStrict(currentOptions, baselineOptions);
  }

  /**
   * Optimistically decrements a consumable stack (protector / lock stone / catalyst) with
   * {@code WHERE id=? AND character_id=? AND stack_count=?}. Throws {@link IllegalStateException}
   * when affected rows != 1 so the caller's transaction rolls back atomically.
   */
  public static void decrementStackOptimistic(
      Connection connection, long owner, long rowId, int expectedStack, int amount)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requirePositiveId("owner", owner);
    requirePositiveId("rowId", rowId);
    if (expectedStack < 1 || amount < 1 || amount > expectedStack) {
      throw new IllegalArgumentException(
          "Invalid optimistic stack decrement parameters: expectedStack="
              + expectedStack
              + ", amount="
              + amount);
    }
    int remaining = expectedStack - amount;
    int updated =
        remaining == 0
            ? executeDeleteOptimistic(connection, rowId, owner, expectedStack)
            : executeUpdateOptimistic(connection, remaining, rowId, owner, expectedStack);
    if (updated != 1) {
      throw new IllegalStateException(
          "Optimistic stack decrement conflict: owner="
              + owner
              + ", rowId="
              + rowId
              + ", expectedStack="
              + expectedStack
              + ", updated="
              + updated);
    }
  }

  /**
   * Rejects identify, reidentify staging, or pending confirmation while the target equipment row
   * is locked in an active trade.
   */
  public static void assertNotInActiveTrade(long gearRowId) {
    requirePositiveId("gearRowId", gearRowId);
    L081_TradeLockRevisionGuard.assertNotTradeLockedByRowId(gearRowId);
  }

  /**
   * Rejects identify, reidentify staging, or pending confirmation when either the inventory row ID
   * or canonical item UID is locked in an active trade.
   */
  public static void assertNotInActiveTrade(long gearRowId, long itemUid) {
    assertNotInActiveTrade(gearRowId);
    if (itemUid > 0L) {
      L081_TradeLockRevisionGuard.assertNotTradeLocked(itemUid);
    }
  }

  /**
   * Combined entry guard for {@code stageReidentifyTx}: verifies the gear is not in an active
   * trade and the owner has no valid unconfirmed pending record.
   */
  public static void assertReidentifyStageAllowed(
      Connection connection, long owner, long targetGearId, Predicate<Long> gearExists)
      throws SQLException {
    assertNotInActiveTrade(targetGearId);
    assertNoActivePendingForOwner(connection, owner, targetGearId, gearExists);
  }

  private static List<Long> listPendingInstanceIds(Connection connection, long owner)
      throws SQLException {
    List<Long> ids = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(SQL_LIST_PENDING)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getLong(1));
        }
      }
    }
    return ids;
  }

  private static void deletePendingRow(Connection connection, long owner, long instanceId)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_DELETE_PENDING)) {
      ps.setLong(1, owner);
      ps.setLong(2, instanceId);
      ps.executeUpdate();
    }
  }

  private static Map<String, Double> readIdentifiedOptions(Connection connection, long gearId)
      throws SQLException {
    Map<String, Double> result = new LinkedHashMap<>();
    if (!TradeModels.tableExists(connection, STATUS_TABLE)) {
      return result;
    }
    try (PreparedStatement ps = connection.prepareStatement(SQL_READ_IDENTIFIED_OPTIONS)) {
      ps.setLong(1, gearId);
      ps.setString(2, IDENTIFY_SOURCE);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          result.put(rs.getString(1), normalizeZero(rs.getDouble(2)));
        }
      }
    }
    return result;
  }

  private static boolean optionsEqualStrict(
      Map<String, Double> currentOptions, Map<String, Double> baselineOptions) {
    if (currentOptions.size() != baselineOptions.size()) {
      return false;
    }
    for (Map.Entry<String, Double> entry : baselineOptions.entrySet()) {
      String key = entry.getKey();
      Double expected = entry.getValue();
      if (key == null || expected == null || !Double.isFinite(expected)) {
        return false;
      }
      Double actual = currentOptions.get(key);
      if (actual == null || Double.compare(normalizeZero(actual), normalizeZero(expected)) != 0) {
        return false;
      }
    }
    return true;
  }

  private static int executeDeleteOptimistic(
      Connection connection, long rowId, long owner, int expectedStack) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_DELETE_STACK_OPTIMISTIC)) {
      ps.setLong(1, rowId);
      ps.setLong(2, owner);
      ps.setInt(3, expectedStack);
      return ps.executeUpdate();
    }
  }

  private static int executeUpdateOptimistic(
      Connection connection, int remaining, long rowId, long owner, int expectedStack)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_UPDATE_STACK_OPTIMISTIC)) {
      ps.setInt(1, remaining);
      ps.setLong(2, rowId);
      ps.setLong(3, owner);
      ps.setInt(4, expectedStack);
      return ps.executeUpdate();
    }
  }

  private static String buildPendingConflictMessage(long activePendingId, long targetGearId) {
    if (activePendingId == targetGearId) {
      return "Equipment "
          + targetGearId
          + " already has an active pending reidentify; please confirm or cancel it first";
    }
    return "Another equipment ("
        + activePendingId
        + ") has a pending reidentify; please confirm or cancel it first";
  }

  private static void requirePositiveId(String name, long value) {
    if (value <= 0L) {
      throw new IllegalArgumentException("Invalid " + name + ": " + value);
    }
  }

  private static double normalizeZero(double value) {
    return value == 0.0d ? 0.0d : value;
  }
}
