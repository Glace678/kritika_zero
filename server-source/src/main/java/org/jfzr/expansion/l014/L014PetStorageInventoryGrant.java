// 【模块职责】承担宠物保管箱领取时的单账本背包发放、堆叠合并与容量保护。
// 【上游入口与下游输出】仅由 L014PetStorageService 在写事务内调用；完整生产库委托 RewardInventory.give，无 ItemInfo 极简库列探测回退写入 character_inventory 或 p9_goods。
// 【线程模型与不变量】不自行提交事务；优先单账本直发背包且绝不双写，满包抛出 InventoryFullException 触发外层 SAVEPOINT/事务回滚。
// 【修改后的验证入口】运行 L014PetMutexAndStorageTest 验证生产 DDL 直发背包、序列号唯一、单账本与满包回滚不丢记录。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.util.SlotKey;

/** Package-private single-ledger inventory grant helper for {@link L014PetStorageService}. */
final class L014PetStorageInventoryGrant {
  static final int DEFAULT_MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  static final int DEFAULT_MAX_STACK = 9999;
  static final int DEFAULT_TAB_CAPACITY = 48;

  private static final String DEFAULT_TAB_CODE = "MATERIAL_TAB";
  private static final String DEFAULT_GRADE = "HIGH";
  private static final String TABLE_INVENTORY = "character_inventory";
  private static final String TABLE_GOODS = "p9_goods";

  static final class InventoryFullException extends RuntimeException {
    InventoryFullException(String message) {
      super(message);
    }

    InventoryFullException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  private record ItemMeta(
      long rowId, int maxStack, double durability, String grade, String inventoryTab) {}

  private record StackRow(long rowId, int stackCount) {}

  private L014PetStorageInventoryGrant() {}

  static void grantSingleLedger(Connection conn, long owner, String itemId, int count)
      throws SQLException {
    if (TradeModels.tableExists(conn, TABLE_INVENTORY)) {
      if (canUseAuthoritativeRewardInventory(conn, itemId)) {
        grantViaRewardInventory(conn, owner, itemId, count);
        return;
      }
      grantIntoCharacterInventory(conn, owner, itemId, count);
      return;
    }
    if (TradeModels.tableExists(conn, TABLE_GOODS)) {
      grantIntoGoodsFallback(conn, owner, itemId, count);
      return;
    }
    throw new IllegalStateException("Neither character_inventory nor p9_goods table exists");
  }

  private static void grantViaRewardInventory(
      Connection conn, long owner, String itemId, int count) throws SQLException {
    try {
      RewardInventory.give(conn, owner, itemId, count);
    } catch (RewardInventory.Full full) {
      throw new InventoryFullException(
          "Inventory full for owner=" + owner + " item=" + itemId, full);
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (RuntimeException rtEx) {
      throw rtEx;
    } catch (Exception ex) {
      throw new SQLException("Failed to grant item via RewardInventory: " + itemId, ex);
    }
  }

  private static boolean canUseAuthoritativeRewardInventory(Connection conn, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.tableExists(conn, "inventory_tab_map")
        || !TradeModels.tableExists(conn, "character_inventory_expansion")
        || !TradeModels.tableExists(conn, "game_character")
        || !TradeModels.columnExists(conn, "game_character", "level")) {
      return false;
    }
    Set<String> invCols = tableColumns(conn, TABLE_INVENTORY);
    Set<String> itemCols = tableColumns(conn, "ItemInfo");
    Set<String> tabCols = tableColumns(conn, "inventory_tab_map");
    if (!invCols.containsAll(
            Set.of(
                "id",
                "character_id",
                "slot_key",
                "slot_index",
                "item_serial",
                "item_serial_hi",
                "item_id",
                "item_row_id",
                "grade",
                "durability",
                "stack_count",
                "equipped",
                "tab",
                "option_choice"))
        || !itemCols.containsAll(
            Set.of(
                "row_id",
                "id",
                "inventorytab",
                "maxstackcount",
                "maxpossessionlimit",
                "grade",
                "equipinfo_maxdurability"))
        || !tabCols.containsAll(Set.of("code", "tab_value", "scope"))) {
      return false;
    }
    String sql =
        "SELECT m.scope FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab"
            + " AND m.code<>'PENDING' WHERE i.Id=? ORDER BY i.row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        String scope = rs.getString(1);
        return !"ROLE".equals(scope)
            || (TradeModels.tableExists(conn, "InventoryExtendLevelInfo")
                && hasGeneralCapacityConfig(conn));
      }
    }
  }

  private static void grantIntoCharacterInventory(
      Connection conn, long owner, String itemId, int count) throws SQLException {
    Set<String> cols = tableColumns(conn, TABLE_INVENTORY);
    if (!cols.contains("character_id") || !cols.contains("item_id")) {
      throw new IllegalStateException(
          "character_inventory missing required columns: character_id, item_id");
    }
    ItemMeta meta = resolveItemMeta(conn, itemId);
    int tab = resolveTab(conn, meta.inventoryTab());
    int capacity = resolveTabCapacity(conn, owner, tab);
    boolean hasSlot = cols.contains("slot_index");
    if (!hasSlot) {
      grantMinimal(conn, cols, owner, itemId, count, tab, capacity, meta);
      return;
    }
    grantSlotted(conn, cols, owner, itemId, count, tab, capacity, meta);
  }

  private static void grantMinimal(
      Connection conn,
      Set<String> cols,
      long owner,
      String itemId,
      int count,
      int tab,
      int capacity,
      ItemMeta meta)
      throws SQLException {
    int maxStack = Math.max(1, meta.maxStack());
    boolean hasTab = cols.contains("tab");
    List<StackRow> stackable =
        findStackableRows(conn, cols, owner, itemId, tab, hasTab, false, capacity, maxStack);
    int neededRows = requiredNewSlots(stackable, count, maxStack);
    if (neededRows > 0) {
      int used = countInventoryRows(conn, cols, owner, tab, hasTab);
      if (used + neededRows > capacity) {
        throw new InventoryFullException("Inventory full for owner=" + owner);
      }
    }
    int remaining = topUpRows(conn, stackable, count, maxStack);
    while (remaining > 0) {
      int chunk = Math.min(remaining, maxStack);
      insertDynamicRow(conn, cols, owner, itemId, chunk, -1, tab, meta);
      remaining -= chunk;
    }
  }

  private static void grantSlotted(
      Connection conn,
      Set<String> cols,
      long owner,
      String itemId,
      int count,
      int tab,
      int capacity,
      ItemMeta meta)
      throws SQLException {
    int maxStack = Math.max(1, meta.maxStack());
    boolean hasTab = cols.contains("tab");
    List<StackRow> stackable =
        findStackableRows(conn, cols, owner, itemId, tab, hasTab, true, capacity, maxStack);
    int neededSlots = requiredNewSlots(stackable, count, maxStack);
    List<Integer> freeSlots =
        neededSlots == 0
            ? List.of()
            : findFreeSlots(conn, cols, owner, tab, hasTab, capacity, neededSlots);
    if (freeSlots.size() < neededSlots) {
      throw new InventoryFullException("Inventory tab full for owner=" + owner + " tab=" + tab);
    }
    int remaining = topUpRows(conn, stackable, count, maxStack);
    for (int slot : freeSlots) {
      if (remaining <= 0) {
        break;
      }
      int chunk = Math.min(remaining, maxStack);
      insertDynamicRow(conn, cols, owner, itemId, chunk, slot, tab, meta);
      remaining -= chunk;
    }
  }

  private static List<StackRow> findStackableRows(
      Connection conn,
      Set<String> cols,
      long owner,
      String itemId,
      int tab,
      boolean hasTab,
      boolean hasSlot,
      int capacity,
      int maxStack)
      throws SQLException {
    StringBuilder sql =
        new StringBuilder(
            "SELECT rowid, stack_count FROM "
                + TABLE_INVENTORY
                + " WHERE character_id = ? AND item_id = ?");
    if (hasTab) {
      sql.append(" AND tab = ?");
    }
    if (cols.contains("equipped")) {
      sql.append(" AND equipped = 0");
    }
    if (cols.contains("expire_time")) {
      sql.append(" AND trim(coalesce(expire_time, '')) = ''");
    }
    if (hasSlot) {
      sql.append(" AND slot_index >= 0 AND slot_index < ?");
    }
    sql.append(" AND stack_count < ? ORDER BY ");
    sql.append(hasSlot ? "slot_index, rowid" : "rowid");

    List<StackRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
      int idx = 1;
      ps.setLong(idx++, owner);
      ps.setString(idx++, itemId);
      if (hasTab) {
        ps.setInt(idx++, tab);
      }
      if (hasSlot) {
        ps.setInt(idx++, capacity);
      }
      ps.setInt(idx, maxStack);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new StackRow(rs.getLong(1), rs.getInt(2)));
        }
      }
    }
    return rows;
  }

  private static int requiredNewSlots(List<StackRow> rows, int count, int maxStack) {
    long space = 0L;
    for (StackRow row : rows) {
      space += Math.max(0, maxStack - Math.max(0, row.stackCount()));
    }
    long overflow = Math.max(0L, (long) count - space);
    return overflow == 0L ? 0 : (int) ((overflow + maxStack - 1L) / maxStack);
  }

  private static int topUpRows(Connection conn, List<StackRow> rows, int count, int maxStack)
      throws SQLException {
    int remaining = count;
    for (StackRow row : rows) {
      if (remaining <= 0) {
        break;
      }
      int add = Math.min(remaining, Math.max(0, maxStack - Math.max(0, row.stackCount())));
      if (add <= 0) {
        continue;
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "UPDATE " + TABLE_INVENTORY + " SET stack_count = ? WHERE rowid = ?")) {
        ps.setInt(1, Math.addExact(row.stackCount(), add));
        ps.setLong(2, row.rowId());
        ps.executeUpdate();
      }
      remaining -= add;
    }
    return remaining;
  }

  private static List<Integer> findFreeSlots(
      Connection conn,
      Set<String> cols,
      long owner,
      int tab,
      boolean hasTab,
      int capacity,
      int needed)
      throws SQLException {
    Set<Integer> used = new HashSet<>();
    String sql =
        "SELECT slot_index FROM "
            + TABLE_INVENTORY
            + " WHERE character_id = ?"
            + (hasTab ? " AND tab = ?" : "")
            + (cols.contains("equipped") ? " AND equipped = 0" : "");
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      if (hasTab) {
        ps.setInt(2, tab);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int slot = rs.getInt(1);
          if (!rs.wasNull() && slot >= 0) {
            used.add(slot);
          }
        }
      }
    }
    List<Integer> free = new ArrayList<>(needed);
    for (int slot = 0; slot < capacity && free.size() < needed; slot++) {
      if (!used.contains(slot)) {
        free.add(slot);
      }
    }
    return free;
  }

  private static void insertDynamicRow(
      Connection conn,
      Set<String> cols,
      long owner,
      String itemId,
      int chunk,
      int slot,
      int tab,
      ItemMeta meta)
      throws SQLException {
    List<String> names = new ArrayList<>();
    List<Object> values = new ArrayList<>();
    names.add("character_id");
    values.add(owner);
    if (cols.contains("slot_key")) {
      names.add("slot_key");
      values.add(slot >= 0 ? SlotKey.of(slot) : 0);
    }
    if (slot >= 0 && cols.contains("slot_index")) {
      names.add("slot_index");
      values.add(slot);
    }
    if (cols.contains("item_serial")) {
      names.add("item_serial");
      values.add(allocateSerial(conn, cols));
    }
    if (cols.contains("item_serial_hi")) {
      names.add("item_serial_hi");
      values.add(0);
    }
    names.add("item_id");
    values.add(itemId);
    if (cols.contains("item_row_id")) {
      names.add("item_row_id");
      values.add(meta.rowId());
    }
    if (cols.contains("grade")) {
      names.add("grade");
      values.add(meta.grade());
    }
    if (cols.contains("durability")) {
      names.add("durability");
      values.add(meta.durability());
    }
    names.add("stack_count");
    values.add(chunk);
    if (cols.contains("equipped")) {
      names.add("equipped");
      values.add(0);
    }
    if (cols.contains("tab")) {
      names.add("tab");
      values.add(tab);
    }

    String placeholders = String.join(",", Collections.nCopies(names.size(), "?"));
    String sql =
        "INSERT INTO "
            + TABLE_INVENTORY
            + "("
            + String.join(",", names)
            + ") VALUES("
            + placeholders
            + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < values.size(); i++) {
        ps.setObject(i + 1, values.get(i));
      }
      ps.executeUpdate();
    }
  }

  private static long allocateSerial(Connection conn, Set<String> cols) throws SQLException {
    if (cols.contains("item_serial_hi")) {
      return InventorySerialAllocator.nextLowSerial(conn);
    }
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery("SELECT COALESCE(MAX(item_serial), 0) + 1 FROM " + TABLE_INVENTORY)) {
      return rs.next() ? Math.max(1L, rs.getLong(1)) : 1L;
    }
  }

  private static int countInventoryRows(
      Connection conn, Set<String> cols, long owner, int tab, boolean hasTab) throws SQLException {
    String sql =
        "SELECT count(*) FROM "
            + TABLE_INVENTORY
            + " WHERE character_id = ?"
            + (hasTab ? " AND tab = ?" : "")
            + (cols.contains("equipped") ? " AND equipped = 0" : "");
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      if (hasTab) {
        ps.setInt(2, tab);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static ItemMeta resolveItemMeta(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")) {
      return new ItemMeta(0L, DEFAULT_MAX_STACK, 100.0, DEFAULT_GRADE, null);
    }
    Set<String> cols = tableColumns(conn, "ItemInfo");
    if (!cols.contains("id")) {
      return new ItemMeta(0L, DEFAULT_MAX_STACK, 100.0, DEFAULT_GRADE, null);
    }
    String rowIdExpr = cols.contains("row_id") ? "coalesce(row_id, 0)" : "0";
    String stackExpr = cols.contains("maxstackcount") ? "coalesce(MaxStackCount, 9999)" : "9999";
    String durExpr =
        cols.contains("equipinfo_maxdurability") ? "coalesce(EquipInfo_MaxDurability, 100)" : "100";
    String gradeExpr = cols.contains("grade") ? "Grade" : "'" + DEFAULT_GRADE + "'";
    String tabExpr = cols.contains("inventorytab") ? "InventoryTab" : "NULL";
    String orderClause = cols.contains("row_id") ? " ORDER BY row_id" : "";
    String sql =
        "SELECT "
            + rowIdExpr
            + ", "
            + stackExpr
            + ", "
            + durExpr
            + ", "
            + gradeExpr
            + ", "
            + tabExpr
            + " FROM ItemInfo WHERE Id = ?"
            + orderClause
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new ItemMeta(0L, DEFAULT_MAX_STACK, 100.0, DEFAULT_GRADE, null);
        }
        int stack = rs.getInt(2);
        String rawGrade = rs.getString(4);
        String grade = rawGrade == null || rawGrade.isBlank() ? DEFAULT_GRADE : rawGrade.trim();
        String rawTab = rs.getString(5);
        String invTab = rawTab == null || rawTab.isBlank() ? null : rawTab.trim();
        return new ItemMeta(
            rs.getLong(1), stack > 0 ? stack : DEFAULT_MAX_STACK, rs.getDouble(3), grade, invTab);
      }
    }
  }

  private static int resolveTab(Connection conn, String itemTabCode) throws SQLException {
    if (TradeModels.tableExists(conn, "inventory_tab_map")) {
      Integer mapped = lookupTabValue(conn, itemTabCode);
      if (mapped != null) {
        return mapped;
      }
      Integer fallbackMapped = lookupTabValue(conn, DEFAULT_TAB_CODE);
      if (fallbackMapped != null) {
        return fallbackMapped;
      }
    }
    if (itemTabCode != null && !itemTabCode.isBlank()) {
      int named = InventoryTabIndex.of(itemTabCode);
      if (InventoryTabIndex.isValidNamedTab(named)) {
        return named;
      }
    }
    return DEFAULT_MATERIAL_TAB;
  }

  private static Integer lookupTabValue(Connection conn, String code) throws SQLException {
    if (code == null || code.isBlank()) {
      return null;
    }
    String sql =
        "SELECT tab_value FROM inventory_tab_map WHERE code = ? AND code <> 'PENDING'"
            + " ORDER BY tab_value LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, code.trim());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : null;
      }
    }
  }

  private static int resolveTabCapacity(Connection conn, long owner, int tab) throws SQLException {
    if (!TradeModels.tableExists(conn, "inventory_tab_map")
        || !TradeModels.tableExists(conn, "InventoryExtendLevelInfo")
        || !TradeModels.tableExists(conn, "character_inventory_expansion")
        || !TradeModels.tableExists(conn, "game_character")
        || !TradeModels.columnExists(conn, "game_character", "level")
        || !hasGeneralCapacityConfig(conn)) {
      return DEFAULT_TAB_CAPACITY;
    }
    try {
      int cap = InventoryCapacityDao.capacity(conn, owner, tab);
      return cap > 0 ? cap : DEFAULT_TAB_CAPACITY;
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception ex) {
      throw new SQLException("Failed to resolve inventory tab capacity", ex);
    }
  }

  private static boolean hasGeneralCapacityConfig(Connection conn) throws SQLException {
    if (!tableColumns(conn, "InventoryExtendLevelInfo").contains("src_file")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM InventoryExtendLevelInfo WHERE src_file = 'GeneralInfo_CN.xml' LIMIT 1";
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next();
    }
  }

  private static Set<String> tableColumns(Connection conn, String tableName) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info('" + tableName + "')")) {
      while (rs.next()) {
        String name = rs.getString("name");
        if (name != null) {
          cols.add(name.toLowerCase(Locale.ROOT));
        }
      }
    }
    return cols;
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
