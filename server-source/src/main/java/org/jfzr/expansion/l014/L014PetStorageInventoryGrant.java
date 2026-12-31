// 【模块职责】承担宠物保管箱领取时的单账本背包发放、堆叠合并与容量保护。
// 【上游入口与下游输出】仅由 L014PetStorageService 在写事务内调用；写入 character_inventory，极简库回退 p9_goods。
// 【线程模型与不变量】不自行提交事务；优先单账本直发背包且绝不双写，满包抛出 InventoryFullException 触发外层回滚。
// 【修改后的验证入口】运行 L014PetMutexAndStorageTest 验证直发背包、单账本与满包回滚不丢记录。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.economy.TradeModels;

/** Package-private single-ledger inventory grant helper for {@link L014PetStorageService}. */
final class L014PetStorageInventoryGrant {
  static final int DEFAULT_MATERIAL_TAB = 2;
  static final int DEFAULT_MAX_STACK = 9999;
  static final int DEFAULT_TAB_CAPACITY = 48;

  private static final String TABLE_INVENTORY = "character_inventory";
  private static final String TABLE_GOODS = "p9_goods";

  static final class InventoryFullException extends RuntimeException {
    InventoryFullException(String message) {
      super(message);
    }
  }

  private L014PetStorageInventoryGrant() {}

  static void grantSingleLedger(Connection conn, long owner, String itemId, int count)
      throws SQLException {
    if (TradeModels.tableExists(conn, TABLE_INVENTORY)) {
      grantIntoCharacterInventory(conn, owner, itemId, count);
      return;
    }
    if (TradeModels.tableExists(conn, TABLE_GOODS)) {
      grantIntoGoodsFallback(conn, owner, itemId, count);
      return;
    }
    throw new IllegalStateException("Neither character_inventory nor p9_goods table exists");
  }

  private static void grantIntoCharacterInventory(
      Connection conn, long owner, String itemId, int count) throws SQLException {
    int tab = resolveMaterialTab(conn);
    boolean hasTab = TradeModels.columnExists(conn, TABLE_INVENTORY, "tab");
    boolean hasSlot = TradeModels.columnExists(conn, TABLE_INVENTORY, "slot_index");
    int remaining = stackOntoExistingRows(conn, owner, itemId, count, tab, hasTab);
    if (remaining <= 0) {
      return;
    }
    int capacity = resolveTabCapacity(conn, owner, tab);
    if (!hasSlot) {
      insertMinimalRows(conn, owner, itemId, remaining, capacity);
      return;
    }
    insertSlottedRows(conn, owner, itemId, remaining, tab, hasTab, capacity);
  }

  private static int stackOntoExistingRows(
      Connection conn, long owner, String itemId, int count, int tab, boolean hasTab)
      throws SQLException {
    String sql =
        "SELECT rowid, stack_count FROM " + TABLE_INVENTORY
            + " WHERE character_id = ? AND item_id = ?"
            + (hasTab ? " AND tab = ?" : "")
            + " AND stack_count < ? ORDER BY rowid";
    int remaining = count;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, itemId);
      if (hasTab) {
        ps.setInt(3, tab);
        ps.setInt(4, DEFAULT_MAX_STACK);
      } else {
        ps.setInt(3, DEFAULT_MAX_STACK);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next() && remaining > 0) {
          int current = rs.getInt(2);
          int add = Math.min(remaining, DEFAULT_MAX_STACK - current);
          if (add > 0) {
            updateStack(conn, rs.getLong(1), Math.addExact(current, add));
            remaining -= add;
          }
        }
      }
    }
    return remaining;
  }

  private static void updateStack(Connection conn, long rowId, int newStack) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE " + TABLE_INVENTORY + " SET stack_count = ? WHERE rowid = ?")) {
      ps.setInt(1, newStack);
      ps.setLong(2, rowId);
      ps.executeUpdate();
    }
  }

  private static void insertMinimalRows(
      Connection conn, long owner, String itemId, int remaining, int capacity) throws SQLException {
    int used = countInventoryRows(conn, owner);
    int slotsNeeded = (remaining + DEFAULT_MAX_STACK - 1) / DEFAULT_MAX_STACK;
    if (used + slotsNeeded > capacity) {
      throw new InventoryFullException("Inventory full for owner=" + owner);
    }
    int left = remaining;
    while (left > 0) {
      int chunk = Math.min(left, DEFAULT_MAX_STACK);
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO " + TABLE_INVENTORY + "(character_id, item_id, stack_count) VALUES(?, ?, ?)")) {
        ps.setLong(1, owner);
        ps.setString(2, itemId);
        ps.setInt(3, chunk);
        ps.executeUpdate();
      }
      left -= chunk;
    }
  }

  private static void insertSlottedRows(
      Connection conn, long owner, String itemId, int remaining, int tab, boolean hasTab, int cap)
      throws SQLException {
    Set<Integer> usedSlots = loadOccupiedSlots(conn, owner, tab, hasTab);
    int left = remaining;
    int slot = 0;
    while (left > 0) {
      while (slot < cap && usedSlots.contains(slot)) {
        slot++;
      }
      if (slot >= cap) {
        throw new InventoryFullException("Inventory tab full for owner=" + owner + " tab=" + tab);
      }
      int chunk = Math.min(left, DEFAULT_MAX_STACK);
      insertSingleSlottedRow(conn, owner, itemId, chunk, slot, tab, hasTab);
      usedSlots.add(slot++);
      left -= chunk;
    }
  }

  private static void insertSingleSlottedRow(
      Connection conn, long owner, String itemId, int chunk, int slot, int tab, boolean hasTab)
      throws SQLException {
    String sql =
        hasTab
            ? "INSERT INTO " + TABLE_INVENTORY
                + "(character_id, slot_index, item_id, stack_count, tab) VALUES(?, ?, ?, ?, ?)"
            : "INSERT INTO " + TABLE_INVENTORY
                + "(character_id, slot_index, item_id, stack_count) VALUES(?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, slot);
      ps.setString(3, itemId);
      ps.setInt(4, chunk);
      if (hasTab) {
        ps.setInt(5, tab);
      }
      ps.executeUpdate();
    }
  }

  private static Set<Integer> loadOccupiedSlots(
      Connection conn, long owner, int tab, boolean hasTab) throws SQLException {
    Set<Integer> used = new HashSet<>();
    String sql =
        "SELECT slot_index FROM " + TABLE_INVENTORY
            + " WHERE character_id = ?" + (hasTab ? " AND tab = ?" : "");
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      if (hasTab) {
        ps.setInt(2, tab);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          used.add(rs.getInt(1));
        }
      }
    }
    return used;
  }

  private static int countInventoryRows(Connection conn, long owner) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT count(*) FROM " + TABLE_INVENTORY + " WHERE character_id = ?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int resolveMaterialTab(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "inventory_tab_map")) {
      return DEFAULT_MATERIAL_TAB;
    }
    String sql = "SELECT tab_value FROM inventory_tab_map WHERE code = 'MATERIAL_TAB' ORDER BY tab_value LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : DEFAULT_MATERIAL_TAB;
    }
  }

  private static int resolveTabCapacity(Connection conn, long owner, int tab) throws SQLException {
    if (!TradeModels.tableExists(conn, "inventory_tab_map")
        || !TradeModels.tableExists(conn, "InventoryExtendLevelInfo")
        || !TradeModels.tableExists(conn, "game_character")) {
      return DEFAULT_TAB_CAPACITY;
    }
    try {
      return InventoryCapacityDao.capacity(conn, owner, tab);
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception ex) {
      throw new SQLException("Failed to resolve inventory tab capacity", ex);
    }
  }

  private static void grantIntoGoodsFallback(
      Connection conn, long owner, String itemId, int count) throws SQLException {
    String sql =
        "INSERT INTO " + TABLE_GOODS + "(owner, item, n) VALUES(?, ?, ?)"
            + " ON CONFLICT(owner, item) DO UPDATE SET n = n + excluded.n";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, itemId);
      ps.setInt(3, count);
      ps.executeUpdate();
    }
  }
}
