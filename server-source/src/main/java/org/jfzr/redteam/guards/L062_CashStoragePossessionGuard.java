/* 【模块职责】提供商城保存箱领取（0xB9DC）入包前的道具持有上限（MaxPossessionLimit）防线守卫。
 * 【上游入口与下游输出】供 CashStorageStacks.transferStorageStacksWithSerials 单行接入；只读查询 ItemInfo、character_inventory 与 p8_bank_item。
 * 【线程模型与不变量】无状态纯静态只读校验，复用调用方事务连接；quantity<=0 或溢出/超限一律 fail-closed 返回 false，极简旧库缺列/缺表安全降级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 并执行 L062_CashStoragePossessionFuzzTest 与 CashStorageStacksMergeRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.RewardInventory;

/**
 * L062 stateless guard capsule enforcing {@code ItemInfo.MaxPossessionLimit} before cash storage
 * claim transfers items into {@code character_inventory}.
 */
public final class L062_CashStoragePossessionGuard {
  private static final String TABLE_EXISTS_SQL =
      "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
  private static final String ITEM_LIMIT_SQL =
      "SELECT COALESCE(MaxPossessionLimit, 0) FROM ItemInfo WHERE row_id=? LIMIT 1";

  private L062_CashStoragePossessionGuard() {}

  /**
   * Validates whether granting {@code quantity} of {@code (itemRowId, itemId)} to {@code
   * characterId} stays within {@code ItemInfo.MaxPossessionLimit}.
   *
   * <p>Reuses {@link RewardInventory#totalCount(Connection, long, String)} to aggregate both
   * {@code character_inventory} (including equipped items) and personal bank {@code p8_bank_item}
   * ({@code category = 0}), and guards addition with {@link Math#addExact(long, long)}.
   */
  public static boolean isWithinPossessionLimit(
      Connection connection, long characterId, long itemRowId, String itemId, int quantity)
      throws Exception {
    requireConnection(connection);
    if (quantity <= 0 || characterId <= 0L || itemId == null || itemId.isBlank()) {
      return false;
    }
    int maxPossessionLimit = readMaxPossessionLimit(connection, itemRowId);
    if (maxPossessionLimit <= 0) {
      return true;
    }
    try {
      long owned = RewardInventory.totalCount(connection, characterId, itemId);
      if (owned < 0L) {
        return false;
      }
      long projected = Math.addExact(owned, (long) quantity);
      return projected <= (long) maxPossessionLimit;
    } catch (ArithmeticException overflow) {
      return false;
    }
  }

  /**
   * Reads {@code ItemInfo.MaxPossessionLimit} for {@code itemRowId}, returning {@code 0} when the
   * item is unlimited, absent, or running against a minimal legacy schema without the column.
   */
  public static int readMaxPossessionLimit(Connection connection, long itemRowId)
      throws SQLException {
    requireConnection(connection);
    if (itemRowId <= 0L || !hasMaxPossessionColumn(connection)) {
      return 0;
    }
    try (PreparedStatement query = connection.prepareStatement(ITEM_LIMIT_SQL)) {
      query.setLong(1, itemRowId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }
        return Math.max(0, rows.getInt(1));
      }
    }
  }

  private static boolean hasMaxPossessionColumn(Connection connection) throws SQLException {
    if (!tableExists(connection, "ItemInfo")) {
      return false;
    }
    try (PreparedStatement query = connection.prepareStatement("PRAGMA table_info(ItemInfo)");
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        if ("MaxPossessionLimit".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(TABLE_EXISTS_SQL)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void requireConnection(Connection connection) {
    if (connection == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
  }
}
