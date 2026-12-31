/* 【模块职责】封装个人仓与共享仓跨区移动及逆向交换的对称持有上限与部分交换防线胶囊。
 * 【上游入口与下游输出】供 BankService.moveItemWithSnapshot 次日接线调用；下游查询 ItemInfo 与 RewardInventory。
 * 【线程模型与不变量】无状态纯静态方法，复用调用方数据库写事务连接；使用 Math.addExact 防止整数溢出绕过。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 org.jfzr.redteam.fuzz.L062_BankReverseSwapFuzzTest 验证双方向边界。
 */
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.BankService;
import org.jfzr.economy.TradeModels;

public final class L062_BankReverseSwapPossessionGuard {
  private static final String PARTIAL_SWAP_ERROR = "Partial swap unsupported";
  private static final String POSSESSION_LIMIT_ERROR = "Bank move exceeds max possession limit";

  private L062_BankReverseSwapPossessionGuard() {}

  public static void validateCrossCategoryMove(
      int fromCat,
      int toCat,
      int sourceStack,
      int moveCount,
      boolean hasTarget,
      int targetStack,
      int currentPersonalAndBagCount,
      int maxPossessionLimit,
      boolean sameItemSwap) {
    validateBaseArgs(
        fromCat, toCat, sourceStack, moveCount, hasTarget, targetStack, currentPersonalAndBagCount);
    if (hasTarget && moveCount != sourceStack) {
      throw new IllegalArgumentException(PARTIAL_SWAP_ERROR);
    }
    if (fromCat == 0 && toCat >= 1) {
      if (!hasTarget || maxPossessionLimit <= 0) {
        return;
      }
      int released = sameItemSwap ? moveCount : 0;
      requireProjectedWithinLimit(
          currentPersonalAndBagCount, released, targetStack, maxPossessionLimit);
      return;
    }
    if (fromCat >= 1 && toCat == 0) {
      if (maxPossessionLimit <= 0) {
        return;
      }
      int released = (hasTarget && sameItemSwap) ? targetStack : 0;
      requireProjectedWithinLimit(
          currentPersonalAndBagCount, released, moveCount, maxPossessionLimit);
    }
  }

  public static void requireReverseSwapWithinPossessionLimit(
      Connection connection,
      long characterId,
      BankService.BankItem source,
      BankService.BankItem target,
      int moveCount)
      throws Exception {
    if (target == null) {
      return;
    }
    if (connection == null || characterId <= 0L || source == null) {
      throw new IllegalArgumentException("Invalid reverse swap context");
    }
    if (moveCount != source.stackCount()) {
      throw new IllegalArgumentException(PARTIAL_SWAP_ERROR);
    }
    int maxLimit = queryMaxPossessionLimit(connection, target);
    int currentCount = 0;
    if (maxLimit > 0) {
      long total = RewardInventory.totalCount(connection, characterId, target.itemId());
      currentCount = toSafeIntOrRejectLimit(total);
    }
    boolean sameItemSwap = Objects.equals(source.itemId(), target.itemId());
    validateCrossCategoryMove(
        0,
        1,
        source.stackCount(),
        moveCount,
        true,
        target.stackCount(),
        currentCount,
        maxLimit,
        sameItemSwap);
  }

  private static void validateBaseArgs(
      int fromCat,
      int toCat,
      int sourceStack,
      int moveCount,
      boolean hasTarget,
      int targetStack,
      int currentPersonalAndBagCount) {
    if (fromCat < 0 || toCat < 0) {
      throw new IllegalArgumentException("Invalid bank category");
    }
    if (sourceStack <= 0 || moveCount <= 0 || moveCount > sourceStack) {
      throw new IllegalArgumentException("Invalid bank move");
    }
    if (hasTarget && targetStack <= 0) {
      throw new IllegalArgumentException("Invalid target bank stack");
    }
    if (currentPersonalAndBagCount < 0) {
      throw new IllegalArgumentException("Invalid current possession count");
    }
  }

  private static void requireProjectedWithinLimit(
      int currentCount, int releasedCount, int incomingCount, int maxPossessionLimit) {
    int baseCount = Math.subtractExact(currentCount, releasedCount);
    if (baseCount < 0) {
      throw new IllegalArgumentException("Invalid current possession count");
    }
    final int projected;
    try {
      projected = Math.addExact(baseCount, incomingCount);
    } catch (ArithmeticException overflow) {
      throw new IllegalArgumentException(POSSESSION_LIMIT_ERROR, overflow);
    }
    if (projected > maxPossessionLimit) {
      throw new IllegalArgumentException(POSSESSION_LIMIT_ERROR);
    }
  }

  private static int toSafeIntOrRejectLimit(long total) {
    if (total < 0L) {
      throw new IllegalArgumentException("Invalid current possession count");
    }
    if (total > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(POSSESSION_LIMIT_ERROR);
    }
    return (int) total;
  }

  private static int queryMaxPossessionLimit(Connection connection, BankService.BankItem item)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !hasTableColumn(connection, "ItemInfo", "MaxPossessionLimit")) {
      return 0;
    }
    if (item.itemRowId() > 0L) {
      String byRowId = "SELECT MaxPossessionLimit FROM ItemInfo WHERE row_id=? LIMIT 1";
      try (PreparedStatement query = connection.prepareStatement(byRowId)) {
        query.setLong(1, item.itemRowId());
        try (ResultSet rows = query.executeQuery()) {
          return rows.next() ? rows.getInt(1) : 0;
        }
      }
    }
    if (!hasTableColumn(connection, "ItemInfo", "Id")
        || item.itemId() == null
        || item.itemId().isBlank()) {
      return 0;
    }
    String byItemId = "SELECT MaxPossessionLimit FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(byItemId)) {
      query.setString(1, item.itemId());
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static boolean hasTableColumn(Connection connection, String table, String column)
      throws SQLException {
    try (var st = connection.createStatement();
        ResultSet rows = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        if (column.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }
}
