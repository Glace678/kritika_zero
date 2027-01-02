/* 【模块职责】提供 StockInventoryTransactions 发奖数量正数校验、持有上限兜底与单格堆叠上限守卫及拆堆切片计划。
 * 【上下游】供 StockInventoryTransactions.grantInventoryItemWithSlotInTx 单行接入；只读查询 ItemInfo、character_inventory 与 p8_bank_item。
 * 【线程模型与不变量】无状态纯函数与事务内只读查询；stackCount<=0、超有效持有上限、算术溢出或超单格 MaxStackCount 一律抛出 BusinessRejectionException，不修改数据库。
 * 【修改指南】修改后运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 及 L062_StockGrantBoundsFuzzTest 回归。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;

/**
 * L062 fail-closed guard capsule for {@code StockInventoryTransactions.grantInventoryItemWithSlotInTx}.
 *
 * <p>Closes three inventory grant boundary defects without mutating legacy classes:
 * <ul>
 *   <li>Rejects non-positive {@code stackCount} ({@code <= 0}) instead of coercing to {@code 1}.
 *   <li>Resolves {@code ItemInfo.MaxPossessionLimit} when callers pass {@code 0}, enforcing
 *       {@code Math.addExact(owned, stackCount) <= effectiveLimit}.
 *   <li>Enforces {@code ItemInfo.MaxStackCount} on single-slot grants and provides safe stack
 *       slicing via {@link #planGrantStacks(int, int)}.
 * </ul>
 */
public final class L062_StockGrantBoundsGuard {
  public static final int MAX_PLANNED_STACK_SLOTS = 256;

  private L062_StockGrantBoundsGuard() {}

  /** Resolved {@code ItemInfo} bounds; {@code 0} means unspecified or column absent. */
  public record ItemBounds(int maxPossessionLimit, int maxStackCount) {}

  /**
   * Single-line guard entry point for {@code StockInventoryTransactions.grantInventoryItemWithSlotInTx}.
   *
   * @return validated positive {@code stackCount} safe for single-slot insertion
   * @throws BusinessRejectionException when {@code stackCount <= 0}, possession limit is exceeded,
   *     addition overflows, or {@code stackCount > ItemInfo.MaxStackCount}
   * @throws SQLException on database query error
   */
  public static int validateGrantInTx(
      Connection connection,
      int characterId,
      String itemId,
      int stackCount,
      int callerMaxPossessionLimit)
      throws SQLException {
    ItemBounds bounds =
        validateGrantCommonInTx(
            connection, characterId, itemId, stackCount, callerMaxPossessionLimit);
    if (bounds.maxStackCount() > 0 && stackCount > bounds.maxStackCount()) {
      throw new BusinessRejectionException(
          "Grant stack count "
              + stackCount
              + " exceeds ItemInfo.MaxStackCount "
              + bounds.maxStackCount()
              + " for item "
              + itemId);
    }
    return stackCount;
  }

  /**
   * Validates positive quantity and effective possession limit, then slices {@code stackCount}
   * according to {@code ItemInfo.MaxStackCount} for multi-slot grant paths.
   */
  public static int[] planValidatedGrantStacksInTx(
      Connection connection,
      int characterId,
      String itemId,
      int stackCount,
      int callerMaxPossessionLimit)
      throws SQLException {
    ItemBounds bounds =
        validateGrantCommonInTx(
            connection, characterId, itemId, stackCount, callerMaxPossessionLimit);
    return planGrantStacks(stackCount, bounds.maxStackCount());
  }

  /**
   * Splits a positive {@code stackCount} into per-slot stack sizes bounded by {@code maxStackCount}.
   *
   * <p>When {@code maxStackCount <= 0} or {@code stackCount <= maxStackCount}, returns a single
   * slice {@code [stackCount]}. Rejects extreme slice counts above {@link #MAX_PLANNED_STACK_SLOTS}
   * to avoid unbounded memory allocation.
   */
  public static int[] planGrantStacks(int stackCount, int maxStackCount) {
    if (stackCount <= 0) {
      throw new BusinessRejectionException("Invalid grant stack count: " + stackCount);
    }
    if (maxStackCount <= 0 || stackCount <= maxStackCount) {
      return new int[] {stackCount};
    }
    long sliceCount = ((long) stackCount + (long) maxStackCount - 1L) / (long) maxStackCount;
    if (sliceCount > MAX_PLANNED_STACK_SLOTS) {
      throw new BusinessRejectionException(
          "Planned grant stacks exceed slot ceiling ("
              + sliceCount
              + " > "
              + MAX_PLANNED_STACK_SLOTS
              + ")");
    }
    int[] slices = new int[(int) sliceCount];
    int remaining = stackCount;
    for (int i = 0; i < slices.length; i++) {
      int chunk = Math.min(remaining, maxStackCount);
      slices[i] = chunk;
      remaining -= chunk;
    }
    return slices;
  }

  /**
   * Probes {@code ItemInfo} for {@code MaxPossessionLimit} and {@code MaxStackCount}, tolerating
   * minimal test schemas that omit the {@code ItemInfo} table or either column.
   */
  public static ItemBounds resolveItemBoundsInTx(Connection connection, String itemId)
      throws SQLException {
    requireConnection(connection);
    if (itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Item id is required");
    }
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "Id")) {
      return new ItemBounds(0, 0);
    }
    boolean hasPossession = TradeModels.columnExists(connection, "ItemInfo", "MaxPossessionLimit");
    boolean hasMaxStack = TradeModels.columnExists(connection, "ItemInfo", "MaxStackCount");
    if (!hasPossession && !hasMaxStack) {
      return new ItemBounds(0, 0);
    }
    boolean hasRowId = TradeModels.columnExists(connection, "ItemInfo", "row_id");
    String possessionExpr =
        hasPossession ? "COALESCE(CAST(MaxPossessionLimit AS INTEGER), 0)" : "0";
    String maxStackExpr = hasMaxStack ? "COALESCE(CAST(MaxStackCount AS INTEGER), 0)" : "0";
    String orderClause = hasRowId ? " ORDER BY row_id" : "";
    String sql =
        "SELECT "
            + possessionExpr
            + ", "
            + maxStackExpr
            + " FROM ItemInfo WHERE Id = ?"
            + orderClause
            + " LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return new ItemBounds(0, 0);
        }
        return new ItemBounds(clampBound(rows.getLong(1)), clampBound(rows.getLong(2)));
      }
    }
  }

  private static ItemBounds validateGrantCommonInTx(
      Connection connection,
      int characterId,
      String itemId,
      int stackCount,
      int callerMaxPossessionLimit)
      throws SQLException {
    requireConnection(connection);
    if (characterId <= 0) {
      throw new BusinessRejectionException("Invalid character id: " + characterId);
    }
    if (itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Item id is required");
    }
    if (stackCount <= 0) {
      throw new BusinessRejectionException("Invalid grant stack count: " + stackCount);
    }
    ItemBounds bounds = resolveItemBoundsInTx(connection, itemId);
    int effectiveLimit =
        callerMaxPossessionLimit > 0 ? callerMaxPossessionLimit : bounds.maxPossessionLimit();
    if (effectiveLimit > 0) {
      enforcePossessionLimitInTx(connection, characterId, itemId, stackCount, effectiveLimit);
    }
    return bounds;
  }

  private static void enforcePossessionLimitInTx(
      Connection connection, int characterId, String itemId, int stackCount, int effectiveLimit)
      throws SQLException {
    long owned = countOwnedInTx(connection, characterId, itemId);
    long nextOwned;
    try {
      nextOwned = Math.addExact(owned, (long) stackCount);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Possession limit arithmetic overflow");
    }
    if (nextOwned > effectiveLimit) {
      throw new BusinessRejectionException(
          "Possession limit exceeded for item "
              + itemId
              + " (owned="
              + owned
              + ", grant="
              + stackCount
              + ", limit="
              + effectiveLimit
              + ")");
    }
  }

  private static long countOwnedInTx(Connection connection, int characterId, String itemId)
      throws SQLException {
    try {
      return RewardInventory.totalCount(connection, characterId, itemId);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Possession limit arithmetic overflow");
    } catch (SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new SQLException("Failed to count owned items for item " + itemId, failure);
    }
  }

  private static int clampBound(long raw) {
    if (raw <= 0L) {
      return 0;
    }
    return raw > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) raw;
  }

  private static void requireConnection(Connection connection) {
    if (connection == null) {
      throw new BusinessRejectionException("Database connection is required");
    }
  }
}
