// 【模块职责】提供宠物花园作物加速肥料槽位查询与有效期（expire_time）防线，阻断已过期限时肥料被消费。
// 【上游入口与下游输出】供 Phase9HomesteadActivities.consumePlantFoodAtSlot 单行接线委托；查询并扣减 character_inventory。
// 【线程模型与不变量】无状态纯静态工具类，复用调用方 SQLite 事务连接；强制槽位 [0,4096)、单次数量 (0,100] 及未过期谓词，缺列时平滑降级。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改谓词后须与 HomesteadInventoryBridge.expireClause 对齐，并回归 L070_GardenPlantFoodFuzzTest 与 test.py。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Objects;

public final class L070_GardenPlantFoodGuard {
  public static final int MAX_INVENTORY_SLOT = 4096;
  public static final int MAX_TOTAL_PLANT_FOOD = 100;
  public static final long PLANT_FOOD_ACCELERATE_SECONDS = 15L;

  private static final String BASE_QUERY =
      "SELECT rowid,item_id,stack_count FROM character_inventory"
          + " WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0 AND stack_count>=?";
  private static final String EXPIRE_EPOCH_CLAUSE =
      " AND (trim(coalesce(expire_time,''))='' OR julianday(expire_time)>julianday(?,'unixepoch'))";
  private static final String EXPIRE_NOW_CLAUSE =
      " AND (trim(coalesce(expire_time,''))='' OR julianday(expire_time)>julianday('now'))";
  private static final String ORDER_LIMIT_CLAUSE = " ORDER BY rowid LIMIT 1";

  public record PlantFoodRow(long rowId, String itemId, int stackCount) {}

  private L070_GardenPlantFoodGuard() {}

  public static boolean hasExpireTimeColumn(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info('character_inventory')")) {
      while (rs.next()) {
        String name = rs.getString("name");
        if (name != null && "expire_time".equalsIgnoreCase(name)) {
          return true;
        }
      }
    }
    return false;
  }

  public static String buildUnexpiredPlantFoodQuery(Connection conn, boolean useEpochNow)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    boolean hasExpire = hasExpireTimeColumn(conn);
    return buildQueryForSchema(hasExpire, useEpochNow);
  }

  public static PlantFoodRow findValidPlantFoodRow(
      Connection conn, long owner, int tab, int invSlot, int count, long nowEpochSeconds)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    validateSlotAndCount(tab, invSlot, count);
    boolean hasExpire = hasExpireTimeColumn(conn);
    return findValidPlantFoodRowInternal(
        conn, owner, tab, invSlot, count, hasExpire, nowEpochSeconds);
  }

  public static boolean isPlantFoodItem(String foodItemId) {
    if (foodItemId == null || foodItemId.isBlank()) {
      return false;
    }
    String lower = foodItemId.toLowerCase(Locale.ROOT);
    int plantPos = lower.indexOf("plant");
    return plantPos >= 0 && lower.indexOf("food", plantPos + 5) >= 0;
  }

  public static void consumeValidPlantFoodAtSlot(
      Connection conn, long owner, int tab, int invSlot, int count, long nowEpochSeconds)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    validateSlotAndCount(tab, invSlot, count);
    boolean hasExpire = hasExpireTimeColumn(conn);
    PlantFoodRow row =
        findValidPlantFoodRowInternal(
            conn, owner, tab, invSlot, count, hasExpire, nowEpochSeconds);
    if (row == null || !isPlantFoodItem(row.itemId())) {
      throw new IllegalArgumentException("Invalid or expired plant food at slot");
    }
    deductRow(conn, owner, row, count, hasExpire, nowEpochSeconds);
  }

  private static PlantFoodRow findValidPlantFoodRowInternal(
      Connection conn,
      long owner,
      int tab,
      int invSlot,
      int count,
      boolean hasExpire,
      long nowEpochSeconds)
      throws SQLException {
    boolean useEpochNow = hasExpire && nowEpochSeconds > 0L;
    String sql = buildQueryForSchema(hasExpire, useEpochNow);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, tab);
      ps.setInt(3, invSlot);
      ps.setInt(4, count);
      if (useEpochNow) {
        ps.setLong(5, nowEpochSeconds);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new PlantFoodRow(rs.getLong(1), rs.getString(2), rs.getInt(3));
      }
    }
  }

  private static String resolveExpireClause(boolean hasExpire, boolean useEpochNow) {
    if (!hasExpire) {
      return "";
    }
    return useEpochNow ? EXPIRE_EPOCH_CLAUSE : EXPIRE_NOW_CLAUSE;
  }

  private static String buildQueryForSchema(boolean hasExpire, boolean useEpochNow) {
    return BASE_QUERY + resolveExpireClause(hasExpire, useEpochNow) + ORDER_LIMIT_CLAUSE;
  }

  private static void validateSlotAndCount(int tab, int invSlot, int count) {
    if (tab < 0 || invSlot < 0 || invSlot >= MAX_INVENTORY_SLOT) {
      throw new IllegalArgumentException("Invalid inventory tab or slot_index");
    }
    if (count <= 0 || count > MAX_TOTAL_PLANT_FOOD) {
      throw new IllegalArgumentException("Invalid plant food consume count");
    }
  }

  public static void deductRow(
      Connection conn,
      long owner,
      PlantFoodRow row,
      int count,
      boolean hasExpire,
      long nowEpochSeconds)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    Objects.requireNonNull(row, "row");
    if (count <= 0 || count > MAX_TOTAL_PLANT_FOOD || count > row.stackCount()) {
      throw new IllegalArgumentException("Invalid plant food consume count");
    }
    boolean useEpochNow = hasExpire && nowEpochSeconds > 0L;
    String expireClause = resolveExpireClause(hasExpire, useEpochNow);
    if (row.stackCount() == count) {
      String sql =
          "DELETE FROM character_inventory"
              + " WHERE rowid=? AND character_id=? AND equipped=0 AND slot_index>=0"
              + " AND stack_count=?"
              + expireClause;
      int deleted =
          execDelete(conn, sql, row.rowId(), owner, count, useEpochNow, nowEpochSeconds);
      if (deleted != 1) {
        throw new IllegalArgumentException("Failed to delete exact plant food stack");
      }
      return;
    }
    String sql =
        "UPDATE character_inventory SET stack_count=stack_count-?"
            + " WHERE rowid=? AND character_id=? AND equipped=0 AND slot_index>=0"
            + " AND stack_count>?"
            + expireClause;
    int updated =
        execUpdate(conn, sql, count, row.rowId(), owner, count, useEpochNow, nowEpochSeconds);
    if (updated != 1) {
      throw new IllegalArgumentException("Failed to deduct partial plant food stack");
    }
  }

  private static int execDelete(
      Connection conn,
      String sql,
      long rowId,
      long owner,
      int expectedCount,
      boolean useEpochNow,
      long nowEpochSeconds)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, rowId);
      ps.setLong(2, owner);
      ps.setInt(3, expectedCount);
      if (useEpochNow) {
        ps.setLong(4, nowEpochSeconds);
      }
      return ps.executeUpdate();
    }
  }

  private static int execUpdate(
      Connection conn,
      String sql,
      int count,
      long rowId,
      long owner,
      int minCount,
      boolean useEpochNow,
      long nowEpochSeconds)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, count);
      ps.setLong(2, rowId);
      ps.setLong(3, owner);
      ps.setInt(4, minCount);
      if (useEpochNow) {
        ps.setLong(5, nowEpochSeconds);
      }
      return ps.executeUpdate();
    }
  }
}
