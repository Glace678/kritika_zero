// 【模块职责】L067 在线交易退回堆叠合并防误绑守卫胶囊，阻止未绑定物品合入已绑定格位并校验绑定守恒。
// 【上游入口与下游输出】供 TradeModels.findMergeTargets 解锁期 1 行委托调用；只读查询 character_inventory 并经 TradeModels.columnExists 探测旧表兼容。
// 【线程模型与不变量】无状态纯只读 SQL 守卫，复用调用方事务连接；存在 is_bound 列时强制 COALESCE(is_bound, 0) = 0，退回前后绑定与未绑定数量各自守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改过滤条件或守恒断言后，必须编译 server.jar 并复跑 org.jfzr.redteam.fuzz.L067_TradeRefundBindFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.economy.TradeModels;

public final class L067_TradeRefundBindGuard {
  private static final String MERGE_BASE_PREFIX =
      "SELECT id,stack_count FROM character_inventory "
          + "WHERE character_id=? AND tab=? AND equipped=0 AND slot_index>=0 "
          + "AND item_id=? AND item_row_id=? AND COALESCE(grade,'LOW')=? "
          + "AND COALESCE(enhance_level,0)=0 AND COALESCE(option_choice,'')=? "
          + "AND expire_time IS NULL AND stack_count<? ";

  private static final String UNBOUND_FILTER = "AND COALESCE(is_bound, 0) = 0 ";

  private static final String MERGE_ORDER_SUFFIX =
      "ORDER BY CASE "
          + "WHEN COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)=? THEN 0 "
          + "WHEN slot_index=? THEN 1 ELSE 2 END, slot_index ASC, id ASC";

  private static final String BIND_TOTALS_WITH_COLUMN_SQL =
      "SELECT "
          + "COALESCE(SUM(CASE WHEN COALESCE(is_bound, 0) != 0 THEN stack_count ELSE 0 END), 0), "
          + "COALESCE(SUM(CASE WHEN COALESCE(is_bound, 0) = 0 THEN stack_count ELSE 0 END), 0) "
          + "FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0";

  private static final String BIND_TOTALS_LEGACY_SQL =
      "SELECT 0, COALESCE(SUM(stack_count), 0) "
          + "FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0";

  private L067_TradeRefundBindGuard() {}

  /**
   * 查询允许合并退回堆叠物品的未绑定目标槽位列表；
   * 当 character_inventory 存在 is_bound 列时强制附加 AND COALESCE(is_bound, 0) = 0，
   * 兼容缺失 is_bound 列的旧测试库表时降级回原过滤条件。
   */
  public static List<long[]> findUnboundMergeTargets(
      Connection conn,
      long ownerId,
      int tab,
      String itemId,
      long itemRowId,
      String grade,
      String optionChoice,
      int maxStack,
      long originUid,
      int originSlot)
      throws SQLException {
    validateMergeArgs(conn, ownerId, tab, itemId);
    if (maxStack <= 1) {
      return List.of();
    }
    boolean hasIsBound = TradeModels.columnExists(conn, "character_inventory", "is_bound");
    String sql = buildMergeQuery(hasIsBound);
    String resolvedGrade = grade == null ? "LOW" : grade;
    String resolvedOption = optionChoice == null ? "" : optionChoice;
    var targets = new ArrayList<long[]>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, tab);
      stmt.setString(3, itemId);
      stmt.setLong(4, itemRowId);
      stmt.setString(5, resolvedGrade);
      stmt.setString(6, resolvedOption);
      stmt.setInt(7, maxStack);
      stmt.setLong(8, originUid);
      stmt.setInt(9, originSlot);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          targets.add(new long[] {rows.getLong(1), rows.getInt(2)});
        }
      }
    }
    return targets;
  }

  /**
   * 断言指定角色背包中该物品的绑定总数与未绑定总数严格等于预期值，
   * 一旦发生未绑定堆叠被误合入绑定格位的污染，立即抛出 IllegalStateException。
   */
  public static void assertNoBindPollution(
      Connection conn,
      long ownerId,
      String itemId,
      int expectedBoundCount,
      int expectedUnboundCount)
      throws SQLException {
    validateAssertionArgs(conn, ownerId, itemId, expectedBoundCount, expectedUnboundCount);
    boolean hasIsBound = TradeModels.columnExists(conn, "character_inventory", "is_bound");
    String sql = hasIsBound ? BIND_TOTALS_WITH_COLUMN_SQL : BIND_TOTALS_LEGACY_SQL;
    int actualBound = 0;
    int actualUnbound = 0;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setString(2, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          actualBound = rows.getInt(1);
          actualUnbound = rows.getInt(2);
        }
      }
    }
    if (actualBound != expectedBoundCount || actualUnbound != expectedUnboundCount) {
      throw new IllegalStateException(
          "Bind pollution detected for ownerId="
              + ownerId
              + " itemId="
              + itemId
              + " expected(bound="
              + expectedBoundCount
              + ", unbound="
              + expectedUnboundCount
              + ") actual(bound="
              + actualBound
              + ", unbound="
              + actualUnbound
              + ")");
    }
  }

  private static String buildMergeQuery(boolean hasIsBound) {
    if (hasIsBound) {
      return MERGE_BASE_PREFIX + UNBOUND_FILTER + MERGE_ORDER_SUFFIX;
    }
    return MERGE_BASE_PREFIX + MERGE_ORDER_SUFFIX;
  }

  private static void validateMergeArgs(Connection conn, long ownerId, int tab, String itemId) {
    if (conn == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (ownerId <= 0L || tab < 0) {
      throw new IllegalArgumentException(
          "Invalid merge target coordinates: ownerId=" + ownerId + ", tab=" + tab);
    }
    if (itemId == null || itemId.isBlank()) {
      throw new IllegalArgumentException("Item id is required");
    }
  }

  private static void validateAssertionArgs(
      Connection conn,
      long ownerId,
      String itemId,
      int expectedBoundCount,
      int expectedUnboundCount) {
    if (conn == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (ownerId <= 0L) {
      throw new IllegalArgumentException("Invalid ownerId: " + ownerId);
    }
    if (itemId == null || itemId.isBlank()) {
      throw new IllegalArgumentException("Item id is required");
    }
    if (expectedBoundCount < 0 || expectedUnboundCount < 0) {
      throw new IllegalArgumentException(
          "Expected counts must be non-negative: bound="
              + expectedBoundCount
              + ", unbound="
              + expectedUnboundCount);
    }
  }
}
