// 【模块职责】提供宠物花园作物加速肥料槽位有效期防线与按道具 ID 消耗的非负槽位（slot_index>=0）查询防线。
// 【上游入口与下游输出】供 Phase9HomesteadActivities.consumePlantFoodAtSlot 及 HomesteadInventoryBridge.findConsumableRow 接线参考；读写 character_inventory。
// 【线程模型与不变量】无状态纯静态工具类，复用调用方 SQLite 事务连接；强制非负槽位、未装备及未过期谓词，缺列时平滑降级。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改谓词后须与 HomesteadInventoryBridge.findConsumableRow 对齐，并回归 L070_GardenPlantFoodFuzzTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

public final class L070_GardenPlantFoodGuard {
  public static final int MAX_INVENTORY_SLOT = 4096;
  public static final int MAX_TOTAL_PLANT_FOOD = 100;
  public static final long PLANT_FOOD_ACCELERATE_SECONDS = 15L;

  private static final String BASE_QUERY =
      "SELECT rowid,item_id,stack_count FROM character_inventory"
          + " WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0 AND stack_count>=?";
  private static final String BASE_ITEM_ID_QUERY =
      "SELECT rowid,item_id,stack_count FROM character_inventory"
          + " WHERE character_id=? AND item_id=? AND stack_count>=?";
  private static final String EXPIRE_EPOCH_CLAUSE =
      " AND (trim(coalesce(expire_time,''))='' OR julianday(expire_time)>julianday(?,'unixepoch'))";
  private static final String EXPIRE_NOW_CLAUSE =
      " AND (trim(coalesce(expire_time,''))='' OR julianday(expire_time)>julianday('now'))";
  private static final String ORDER_LIMIT_CLAUSE = " ORDER BY rowid LIMIT 1";
  private static final String SLOT_ORDER_LIMIT_CLAUSE = " ORDER BY slot_index,rowid LIMIT 1";

  public record PlantFoodRow(long rowId, String itemId, int stackCount) {}

  private L070_GardenPlantFoodGuard() {}

  public static Set<String> inventoryColumns(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    Set<String> cols = new HashSet<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info('character_inventory')")) {
      while (rs.next()) {
        String name = rs.getString("name");
        if (name != null && !name.isBlank()) {
          cols.add(name.toLowerCase(Locale.ROOT));
        }
      }
    }
    return cols;
  }

  public static boolean hasExpireTimeColumn(Connection conn) throws SQLException {
    return inventoryColumns(conn).contains("expire_time");
  }

  public static String buildConsumableByItemIdQuery(
      Connection conn, int tabFilter, boolean useEpochNow) throws SQLException {
    Set<String> cols = inventoryColumns(conn);
    boolean useTab = tabFilter >= 0 && cols.contains("tab");
    boolean useNow = cols.contains("expire_time") && useEpochNow;
    return buildItemIdQueryForSchema(cols, useTab, useNow);
  }

  public static PlantFoodRow findConsumableRowByItemId(
      Connection conn,
      long owner,
      String itemId,
      int count,
      int tabFilter,
      long nowEpochSeconds)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    validateItemIdConsumeArgs(owner, itemId, count);
    Set<String> cols = inventoryColumns(conn);
    if (!cols.contains("character_id")
        || !cols.contains("item_id")
        || !cols.contains("stack_count")) {
      return null;
    }
    boolean useTab = tabFilter >= 0 && cols.contains("tab");
    boolean useNow = cols.contains("expire_time") && nowEpochSeconds > 0L;
    String sql = buildItemIdQueryForSchema(cols, useTab, useNow);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      ps.setLong(idx++, owner);
      ps.setString(idx++, itemId);
      ps.setInt(idx++, count);
      if (useTab) {
        ps.setInt(idx++, tabFilter);
      }
      if (useNow) {
        ps.setLong(idx, nowEpochSeconds);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new PlantFoodRow(rs.getLong(1), rs.getString(2), rs.getInt(3));
      }
    }
  }

  public static boolean consumeConsumableByItemId(
      Connection conn,
      long owner,
      String itemId,
      int count,
      int tabFilter,
      long nowEpochSeconds)
      throws SQLException {
    PlantFoodRow row =
        findConsumableRowByItemId(conn, owner, itemId, count, tabFilter, nowEpochSeconds);
    if (row == null) {
      return false;
    }
    deductRow(conn, owner, row, count);
    return true;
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
    PlantFoodRow row = findValidPlantFoodRow(conn, owner, tab, invSlot, count, nowEpochSeconds);
    if (row == null || !isPlantFoodItem(row.itemId())) {
      throw new IllegalArgumentException("Invalid or expired plant food at slot");
    }
    deductRow(conn, owner, row, count);
  }

  private static String buildQueryForSchema(boolean hasExpire, boolean useEpochNow) {
    if (!hasExpire) {
      return BASE_QUERY + ORDER_LIMIT_CLAUSE;
    }
    String expireClause = useEpochNow ? EXPIRE_EPOCH_CLAUSE : EXPIRE_NOW_CLAUSE;
    return BASE_QUERY + expireClause + ORDER_LIMIT_CLAUSE;
  }

  private static String buildItemIdQueryForSchema(
      Set<String> cols, boolean useTab, boolean useEpochNow) {
    String tabClause = useTab ? " AND tab=?" : "";
    String equipClause = cols.contains("equipped") ? " AND equipped=0" : "";
    String slotClause = cols.contains("slot_index") ? " AND slot_index>=0" : "";
    String expireClause = buildExpireClause(cols.contains("expire_time"), useEpochNow);
    String orderClause =
        cols.contains("slot_index") ? SLOT_ORDER_LIMIT_CLAUSE : ORDER_LIMIT_CLAUSE;
    return BASE_ITEM_ID_QUERY
        + tabClause
        + equipClause
        + slotClause
        + expireClause
        + orderClause;
  }

  private static String buildExpireClause(boolean hasExpire, boolean useEpochNow) {
    if (!hasExpire) {
      return "";
    }
    return useEpochNow ? EXPIRE_EPOCH_CLAUSE : EXPIRE_NOW_CLAUSE;
  }

  private static void validateItemIdConsumeArgs(long owner, String itemId, int count) {
    if (owner <= 0L || itemId == null || itemId.isBlank() || count <= 0) {
      throw new IllegalArgumentException("Invalid owner, itemId, or consume count");
    }
  }

  private static void validateSlotAndCount(int tab, int invSlot, int count) {
    if (tab < 0 || invSlot < 0 || invSlot >= MAX_INVENTORY_SLOT) {
      throw new IllegalArgumentException("Invalid inventory tab or slot_index");
    }
    if (count <= 0 || count > MAX_TOTAL_PLANT_FOOD) {
      throw new IllegalArgumentException("Invalid plant food consume count");
    }
  }

  private static void deductRow(Connection conn, long owner, PlantFoodRow row, int count)
      throws SQLException {
    if (row.stackCount() == count) {
      int deleted =
          execDelete(
              conn,
              "DELETE FROM character_inventory WHERE rowid=? AND character_id=? AND stack_count=?",
              row.rowId(),
              owner,
              count);
      if (deleted != 1) {
        throw new IllegalArgumentException("Failed to delete exact plant food stack");
      }
      return;
    }
    int updated =
        execUpdate(
            conn,
            "UPDATE character_inventory SET stack_count=stack_count-?"
                + " WHERE rowid=? AND character_id=? AND stack_count>?",
            count,
            row.rowId(),
            owner,
            count);
    if (updated != 1) {
      throw new IllegalArgumentException("Failed to deduct partial plant food stack");
    }
  }

  private static int execDelete(
      Connection conn, String sql, long rowId, long owner, int expectedCount) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, rowId);
      ps.setLong(2, owner);
      ps.setInt(3, expectedCount);
      return ps.executeUpdate();
    }
  }

  private static int execUpdate(
      Connection conn, String sql, int count, long rowId, long owner, int minCount)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, count);
      ps.setLong(2, rowId);
      ps.setLong(3, owner);
      ps.setInt(4, minCount);
      return ps.executeUpdate();
    }
  }
}
