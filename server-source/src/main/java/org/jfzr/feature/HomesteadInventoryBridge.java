// 【模块职责】维护家园种植与钓鱼奖励在 character_inventory 中的列映射、容量保护与原子消耗。
// 【上游入口与下游输出】Phase9HomesteadActivities 在写事务内调用；直接读写 character_inventory。
// 【线程模型与不变量】不自行提交事务；满包或消耗不足抛出 IllegalArgumentException 触发外层回滚。
// 【修改后的验证入口】运行 Phase9EndgameAndWaterRegression、PhaseFLifeGmRegression 与 LoopG06HomesteadLifecycleRegression。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.util.SlotKey;

final class HomesteadInventoryBridge {
  private static final int DEFAULT_MAX_STACK = 9999;

  private record ItemMeta(long rowId, int maxStack, double durability) {}

  private record StackRow(long rowId, int stackCount) {}

  private HomesteadInventoryBridge() {}

  static void grantItem(
      Connection connection, long owner, String itemId, String tabCode, String grade, int count)
      throws Exception {
    Phase9Endgame.require(owner > 0 && itemId != null && !itemId.isBlank() && count > 0);
    Set<String> cols = inventoryColumns(connection);
    if (cols.isEmpty() || !cols.contains("character_id") || !cols.contains("item_id")) {
      return;
    }
    int tab = InventoryTabIndex.of(tabCode);
    int capacity = resolveCapacity(connection, owner, tab);
    if (!cols.contains("slot_index") || !cols.contains("tab")) {
      grantMinimal(connection, owner, itemId, count, capacity);
      return;
    }
    ItemMeta meta = resolveItemMeta(connection, itemId);
    if (topUpSingleStack(connection, cols, owner, itemId, tab, count, capacity, meta.maxStack())) {
      return;
    }
    int freeSlot = findFreeSlot(connection, cols, owner, tab, capacity);
    if (freeSlot < 0) {
      throw new IllegalArgumentException("INVENTORY_FULL: tab=" + tabCode);
    }
    insertSlottedRow(connection, cols, owner, itemId, tab, freeSlot, grade, count, meta);
  }

  static boolean consumeItemById(Connection connection, long owner, String itemId, int count)
      throws SQLException {
    Phase9Endgame.require(owner > 0 && itemId != null && !itemId.isBlank() && count > 0);
    Set<String> cols = inventoryColumns(connection);
    if (cols.isEmpty() || !cols.contains("character_id") || !cols.contains("item_id")) {
      return false;
    }
    StackRow target = findConsumableRow(connection, cols, owner, itemId, count);
    if (target == null) {
      return false;
    }
    deductRow(connection, target, count);
    return true;
  }

  static boolean consumeAnySeed(
      Connection connection, long owner, String plantId, String seedItemId) throws SQLException {
    if (consumeItemById(connection, owner, seedItemId, 1)) {
      return true;
    }
    return consumeItemById(connection, owner, plantId, 1);
  }

  static String consumeBaitAtSlot(Connection connection, long owner, int slotIndex)
      throws SQLException {
    Phase9Endgame.require(owner > 0 && slotIndex >= 0);
    int tab = resolveTabValue(connection, "CONSUME_TAB");
    return consumeBaitAtSlot(connection, owner, slotIndex, tab);
  }

  static String consumeBaitAtSlot(Connection connection, long owner, int slotIndex, int tab)
      throws SQLException {
    Phase9Endgame.require(owner > 0 && slotIndex >= 0 && tab >= 0);
    Set<String> cols = inventoryColumns(connection);
    Phase9Endgame.require(cols.contains("character_id") && cols.contains("item_id"));
    Phase9Endgame.require(cols.contains("slot_index"));
    boolean hasTab = cols.contains("tab");
    String tabClause = hasTab ? " AND tab=?" : "";
    String equipClause = cols.contains("equipped") ? " AND equipped=0" : "";
    String sql =
        "SELECT rowid,item_id,stack_count FROM character_inventory "
            + "WHERE character_id=? AND slot_index=?"
            + tabClause
            + " AND item_id LIKE '%Bait%' AND stack_count>=1"
            + equipClause
            + " ORDER BY rowid LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, slotIndex);
      if (hasTab) {
        ps.setInt(3, tab);
      }
      try (ResultSet rs = ps.executeQuery()) {
        Phase9Endgame.require(rs.next());
        StackRow row = new StackRow(rs.getLong(1), rs.getInt(3));
        String baitId = rs.getString(2);
        deductRow(connection, row, 1);
        return baitId;
      }
    }
  }

  static int resolveTabValue(Connection connection, String tabCode) throws SQLException {
    int fallback = InventoryTabIndex.of(tabCode);
    if (!hasTable(connection, "inventory_tab_map")) {
      return fallback;
    }
    Set<String> mapCols = tableColumns(connection, "inventory_tab_map");
    if (!mapCols.contains("code") || !mapCols.contains("tab_value")) {
      return fallback;
    }
    String sql =
        "SELECT tab_value FROM inventory_tab_map WHERE code=? AND code<>'PENDING' LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, tabCode);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : fallback;
      }
    }
  }

  private static void grantMinimal(
      Connection connection, long owner, String itemId, int count, int capacity)
      throws SQLException {
    String findSql =
        "SELECT rowid,stack_count FROM character_inventory "
            + "WHERE character_id=? AND item_id=? ORDER BY rowid LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(findSql)) {
      ps.setLong(1, owner);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          long rowId = rs.getLong(1);
          Phase9Endgame.require(
              Phase9Endgame.exec(
                      connection,
                      "UPDATE character_inventory SET stack_count=stack_count+? WHERE rowid=?",
                      count,
                      rowId)
                  == 1);
          return;
        }
      }
    }
    long used =
        Phase9Endgame.one(
            connection, "SELECT count(*) FROM character_inventory WHERE character_id=?", owner);
    if (used >= capacity) {
      throw new IllegalArgumentException("INVENTORY_FULL");
    }
    Phase9Endgame.exec(
        connection,
        "INSERT INTO character_inventory(character_id,item_id,stack_count) VALUES(?,?,?)",
        owner,
        itemId,
        count);
  }

  private static boolean topUpSingleStack(
      Connection connection,
      Set<String> cols,
      long owner,
      String itemId,
      int tab,
      int count,
      int capacity,
      int maxStack)
      throws SQLException {
    String equipClause = cols.contains("equipped") ? " AND equipped=0" : "";
    String sql =
        "SELECT rowid,stack_count FROM character_inventory "
            + "WHERE character_id=? AND item_id=? AND tab=?"
            + equipClause
            + " AND slot_index>=0 AND slot_index<? AND stack_count+?<="
            + maxStack
            + " ORDER BY slot_index,rowid LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, itemId);
      ps.setInt(3, tab);
      ps.setInt(4, capacity);
      ps.setInt(5, count);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        long rowId = rs.getLong(1);
        Phase9Endgame.require(
            Phase9Endgame.exec(
                    connection,
                    "UPDATE character_inventory SET stack_count=stack_count+? WHERE rowid=?",
                    count,
                    rowId)
                == 1);
        return true;
      }
    }
  }

  private static int findFreeSlot(
      Connection connection, Set<String> cols, long owner, int tab, int capacity)
      throws SQLException {
    Set<Integer> occupied = new HashSet<>();
    String equipClause = cols.contains("equipped") ? " AND equipped=0" : "";
    String sql =
        "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=?" + equipClause;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, tab);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int slot = rs.getInt(1);
          if (!rs.wasNull() && slot >= 0) {
            occupied.add(slot);
          }
        }
      }
    }
    for (int slot = 0; slot < capacity; slot++) {
      if (!occupied.contains(slot)) {
        return slot;
      }
    }
    return -1;
  }

  private static void insertSlottedRow(
      Connection connection,
      Set<String> cols,
      long owner,
      String itemId,
      int tab,
      int slot,
      String grade,
      int count,
      ItemMeta meta)
      throws SQLException {
    List<String> names = new ArrayList<>();
    List<Object> values = new ArrayList<>();
    addColumn(names, values, "character_id", owner);
    addOptional(cols, names, values, "slot_key", SlotKey.of(slot));
    addColumn(names, values, "slot_index", slot);
    if (cols.contains("item_serial")) {
      long serial =
          Math.max(
              1L,
              Phase9Endgame.one(
                  connection, "SELECT coalesce(max(item_serial),0)+1 FROM character_inventory"));
      addColumn(names, values, "item_serial", serial);
    }
    addOptional(cols, names, values, "item_serial_hi", 0);
    addColumn(names, values, "item_id", itemId);
    addOptional(cols, names, values, "item_row_id", meta.rowId());
    addOptional(cols, names, values, "grade", grade == null || grade.isBlank() ? "HIGH" : grade);
    addOptional(cols, names, values, "durability", meta.durability());
    addColumn(names, values, "stack_count", count);
    addOptional(cols, names, values, "equipped", 0);
    addColumn(names, values, "tab", tab);
    String placeholders = String.join(",", java.util.Collections.nCopies(names.size(), "?"));
    String sql =
        "INSERT INTO character_inventory("
            + String.join(",", names)
            + ") VALUES("
            + placeholders
            + ")";
    Phase9Endgame.require(Phase9Endgame.exec(connection, sql, values.toArray()) == 1);
  }

  private static void addColumn(List<String> names, List<Object> values, String col, Object val) {
    names.add(col);
    values.add(val);
  }

  private static void addOptional(
      Set<String> cols, List<String> names, List<Object> values, String col, Object val) {
    if (cols.contains(col)) {
      names.add(col);
      values.add(val);
    }
  }

  private static StackRow findConsumableRow(
      Connection connection, Set<String> cols, long owner, String itemId, int count)
      throws SQLException {
    String equipClause = cols.contains("equipped") ? " AND equipped=0" : "";
    String orderClause = cols.contains("slot_index") ? " ORDER BY slot_index,rowid" : " ORDER BY rowid";
    String sql =
        "SELECT rowid,stack_count FROM character_inventory "
            + "WHERE character_id=? AND item_id=? AND stack_count>=?"
            + equipClause
            + orderClause
            + " LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, itemId);
      ps.setInt(3, count);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new StackRow(rs.getLong(1), rs.getInt(2)) : null;
      }
    }
  }

  private static void deductRow(Connection connection, StackRow row, int count)
      throws SQLException {
    if (row.stackCount() == count) {
      Phase9Endgame.require(
          Phase9Endgame.exec(
                  connection,
                  "DELETE FROM character_inventory WHERE rowid=? AND stack_count=?",
                  row.rowId(),
                  count)
              == 1);
      return;
    }
    Phase9Endgame.require(
        Phase9Endgame.exec(
                connection,
                "UPDATE character_inventory SET stack_count=stack_count-? "
                    + "WHERE rowid=? AND stack_count>=?",
                count,
                row.rowId(),
                count)
            == 1);
  }

  static int resolveCapacity(Connection connection, long owner, int tab) throws Exception {
    if (hasTable(connection, "inventory_tab_map")
        && hasTable(connection, "InventoryExtendLevelInfo")) {
      int cap = InventoryCapacityDao.capacity(connection, owner, tab);
      if (cap > 0) {
        return cap;
      }
    }
    return Math.max(1, FeatureConfig.INVENTORY_CAP);
  }

  private static ItemMeta resolveItemMeta(Connection connection, String itemId)
      throws SQLException {
    if (!hasTable(connection, "ItemInfo")) {
      return new ItemMeta(0L, DEFAULT_MAX_STACK, 100.0);
    }
    Set<String> cols = tableColumns(connection, "ItemInfo");
    if (!cols.contains("id")) {
      return new ItemMeta(0L, DEFAULT_MAX_STACK, 100.0);
    }
    String rowIdExpr = cols.contains("row_id") ? "coalesce(row_id,0)" : "0";
    String stackExpr = cols.contains("maxstackcount") ? "coalesce(MaxStackCount,9999)" : "9999";
    String durExpr =
        cols.contains("equipinfo_maxdurability") ? "coalesce(EquipInfo_MaxDurability,100)" : "100";
    String sql =
        "SELECT " + rowIdExpr + "," + stackExpr + "," + durExpr + " FROM ItemInfo WHERE Id=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new ItemMeta(0L, DEFAULT_MAX_STACK, 100.0);
        }
        int stack = rs.getInt(2);
        return new ItemMeta(rs.getLong(1), stack > 0 ? stack : DEFAULT_MAX_STACK, rs.getDouble(3));
      }
    }
  }

  private static boolean hasTable(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Set<String> inventoryColumns(Connection connection) throws SQLException {
    return tableColumns(connection, "character_inventory");
  }

  private static Set<String> tableColumns(Connection connection, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info('" + tableName + "')")) {
      while (rs.next()) {
        cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }
}
