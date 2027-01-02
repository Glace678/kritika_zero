// 【模块职责】管理印记在 character_inventory tab=3 中的独立穿戴实例分配、卸下归还与堆叠扣减发放。
// 【上游入口与下游输出】ImprintingStore 在写事务内调用；序列号通过 InventorySerialAllocator 统一分配。
// 【线程模型与不变量】所有方法均在调用方已开启的 SQLite 写事务内执行；每条写语句严格校验影响行数 == 1。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 ProgressionReaderRegression 与 PhaseASecurityRegression 验证原子回滚与库存守恒。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.util.SlotKey;

final class ImprintingInventory {
  static final int IMPRINTING_TAB = 3;
  private static final int DEFAULT_MAX_STACK = 999;
  private static final String DEFAULT_GRADE = "LOW";
  private static final double DEFAULT_DURABILITY = 100.0;
  private static final String INSERT_INVENTORY_ROW = """
      INSERT INTO character_inventory(
          character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level)
      VALUES(?,?,?,?,0,?,?,?,?,?,?,?,?)
      """;
  private static final String INSERT_INVENTORY_ROW_WITH_EXPIRE = """
      INSERT INTO character_inventory(
          character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,expire_time)
      VALUES(?,?,?,?,0,?,?,?,?,?,?,?,?,?)
      """;
  private static final String UNEQUIPPED_SLOT_GUARD =
      " AND slot_index>=0"
          + " AND NOT EXISTS (SELECT 1 FROM p8_imprinting_slot s"
          + " WHERE s.character_id = character_inventory.character_id"
          + " AND s.instance_id = character_inventory.id)";
  private static final String BOUND_SLOT_EXISTS =
      " AND EXISTS (SELECT 1 FROM p8_imprinting_slot s"
          + " WHERE s.character_id = character_inventory.character_id"
          + " AND s.instance_id = character_inventory.id)";

  enum EquippedState { VALID, EXPIRED, MISSING }

  private record ItemMeta(long rowId, int maxStack, String grade, double durability) {}

  private record StackRow(long id, int stackCount) {}

  private record SourceStack(
      long id, int stackCount, long itemRowId, String grade, double durability, String expireTime) {}

  private record EquippedInstance(String expireTime, boolean expired) {
    boolean isTimed() {
      return expireTime != null && !expireTime.isBlank();
    }
  }

  private ImprintingInventory() {}

  static void requireOwnedIdentity(Connection connection, long owner, long rowId)
      throws SQLException {
    if (StockIdentity.hasIdentityColumns(connection)) {
      StockIdentity.owned(connection, owner, rowId);
    }
  }

  static Long tryAcquireEquippedInstance(
      Connection connection, long owner, String id, int grade) throws SQLException {
    SourceStack source = findFirstUnequippedStack(connection, owner, id, grade);
    if (source == null) {
      return null;
    }
    if (source.stackCount() == 1) {
      promoteSingleStackToEquipped(connection, owner, source.id());
      return source.id();
    }
    decrementStackForEquip(connection, owner, source.id());
    return insertEquippedInstance(connection, owner, id, grade, source);
  }

  static long acquireEquippedInstance(
      Connection connection, long owner, String id, int grade) throws SQLException {
    Long instanceId = tryAcquireEquippedInstance(connection, owner, id, grade);
    if (instanceId == null) {
      throw new IllegalArgumentException("Insufficient unequipped imprinting items");
    }
    return instanceId;
  }

  static EquippedState inspectEquippedInstance(
      Connection connection, long owner, long instanceId, String id, int grade) throws SQLException {
    EquippedInstance instance =
        findEquippedInstance(connection, owner, instanceId, id, grade, true);
    if (instance == null) {
      return EquippedState.MISSING;
    }
    return instance.expired() ? EquippedState.EXPIRED : EquippedState.VALID;
  }

  static void returnEquippedInstanceToBag(
      Connection connection, long owner, long instanceId, String id, int grade) throws Exception {
    EquippedInstance instance =
        findEquippedInstance(connection, owner, instanceId, id, grade, false);
    if (instance == null) {
      throw new SQLException("Imprinting equipped instance was not found");
    }
    requireOwnedIdentity(connection, owner, instanceId);
    if (instance.expired()) {
      deleteEquippedInstance(connection, owner, instanceId);
      return;
    }
    int capacity = resolveTabCapacity(connection, owner);
    if (!instance.isTimed()) {
      int maxStack = resolveMaxStack(connection, id);
      if (tryMergeIntoExistingStack(connection, owner, instanceId, id, grade, maxStack, capacity)) {
        return;
      }
    }
    int freeSlot = findFreeBagSlot(connection, owner, capacity);
    int changed = ProgressionSchema.exec(
        connection,
        "UPDATE character_inventory SET equipped=0, slot_index=?, slot_key=?"
            + " WHERE id=? AND character_id=? AND tab=? AND equipped=1 AND stack_count=1",
        freeSlot, SlotKey.of(freeSlot), instanceId, owner, IMPRINTING_TAB);
    if (changed != 1) {
      throw new SQLException("Imprinting instance was not returned to bag");
    }
  }

  static void consumeUnequippedItems(
      Connection connection, long owner, String id, int grade, int count, boolean permanentOnly)
      throws SQLException {
    long owned = sumUnequippedStock(connection, owner, id, grade, permanentOnly);
    if (owned < count) {
      throw new IllegalArgumentException("Insufficient unequipped imprinting items");
    }
    int remaining = count;
    String selectSql =
        "SELECT id, stack_count FROM character_inventory"
            + " WHERE character_id=? AND item_id=? AND tab=? AND enhance_level=? AND equipped=0"
            + UNEQUIPPED_SLOT_GUARD + unequippedBagGuard(connection)
            + " AND stack_count>0" + stockFilter(connection, permanentOnly) + " ORDER BY id ASC";
    try (PreparedStatement stmt = connection.prepareStatement(selectSql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, id);
      stmt.setInt(3, IMPRINTING_TAB);
      stmt.setInt(4, grade);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next() && remaining > 0) {
          int stack = rows.getInt(2);
          int take = Math.min(remaining, stack);
          consumeStack(connection, owner, rows.getLong(1), stack, take);
          remaining -= take;
        }
      }
    }
    if (remaining != 0) {
      throw new IllegalArgumentException("Failed to consume imprinting items");
    }
  }

  static void grantComposedItems(
      Connection connection, long owner, String id, int grade, int count) throws Exception {
    ItemMeta meta = readItemMeta(connection, id);
    int capacity = resolveTabCapacity(connection, owner);
    int remaining =
        fillExistingStacks(connection, owner, id, grade, count, meta.maxStack(), capacity);
    if (remaining > 0) {
      allocateNewStacks(connection, owner, id, grade, remaining, meta, capacity);
    }
  }

  private static EquippedInstance findEquippedInstance(
      Connection connection,
      long owner,
      long instanceId,
      String id,
      int grade,
      boolean requireSlotBinding)
      throws SQLException {
    EquippedInstance active =
        queryEquippedInstance(connection, owner, instanceId, id, grade, " AND equipped=1");
    if (active != null) {
      return active;
    }
    String fallbackFilter =
        " AND equipped=0 AND slot_index=-1" + (requireSlotBinding ? BOUND_SLOT_EXISTS : "");
    EquippedInstance damaged =
        queryEquippedInstance(connection, owner, instanceId, id, grade, fallbackFilter);
    if (damaged == null) {
      return null;
    }
    healDamagedEquippedInstance(connection, owner, instanceId);
    return damaged;
  }

  private static EquippedInstance queryEquippedInstance(
      Connection connection,
      long owner,
      long instanceId,
      String id,
      int grade,
      String stateFilter)
      throws SQLException {
    boolean hasExpire = hasExpireColumn(connection);
    String cols = hasExpire
        ? "expire_time, CASE WHEN expire_time IS NULL OR trim(expire_time)=''"
            + " OR datetime(expire_time) > datetime('now') THEN 0 ELSE 1 END"
        : "NULL, 0";
    String sql = "SELECT " + cols + " FROM character_inventory"
        + " WHERE id=? AND character_id=? AND item_id=? AND enhance_level=?"
        + " AND tab=?" + stateFilter + " AND stack_count=1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, instanceId);
      stmt.setLong(2, owner);
      stmt.setString(3, id);
      stmt.setInt(4, grade);
      stmt.setInt(5, IMPRINTING_TAB);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? new EquippedInstance(rows.getString(1), rows.getInt(2) != 0) : null;
      }
    }
  }

  private static void healDamagedEquippedInstance(
      Connection connection, long owner, long instanceId) throws SQLException {
    requireOwnedIdentity(connection, owner, instanceId);
    int healed = ProgressionSchema.exec(
        connection,
        "UPDATE character_inventory SET equipped=1"
            + " WHERE id=? AND character_id=? AND tab=? AND equipped=0 AND slot_index=-1"
            + " AND stack_count=1",
        instanceId, owner, IMPRINTING_TAB);
    if (healed != 1) {
      throw new SQLException("Damaged imprinting equipped instance was not healed");
    }
  }

  private static void deleteEquippedInstance(Connection connection, long owner, long instanceId)
      throws SQLException {
    int deleted = ProgressionSchema.exec(
        connection,
        "DELETE FROM character_inventory"
            + " WHERE id=? AND character_id=? AND tab=? AND equipped=1 AND stack_count=1",
        instanceId, owner, IMPRINTING_TAB);
    if (deleted != 1) {
      throw new SQLException("Expired imprinting equipped instance was not deleted");
    }
  }

  private static SourceStack findFirstUnequippedStack(
      Connection connection, long owner, String id, int grade) throws SQLException {
    boolean hasExpire = hasExpireColumn(connection);
    String sql =
        "SELECT id, stack_count, item_row_id, grade, durability"
            + (hasExpire ? ", expire_time" : "") + " FROM character_inventory"
            + " WHERE character_id=? AND item_id=? AND enhance_level=? AND tab=?"
            + " AND equipped=0" + UNEQUIPPED_SLOT_GUARD + unequippedBagGuard(connection) + " AND stack_count>=1"
            + expireFilter(connection) + " ORDER BY id ASC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, id);
      stmt.setInt(3, grade);
      stmt.setInt(4, IMPRINTING_TAB);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String rawGrade = rows.getString(4);
        String itemGrade = (rawGrade == null || rawGrade.isBlank()) ? DEFAULT_GRADE : rawGrade;
        String expireTime = hasExpire ? rows.getString(6) : null;
        return new SourceStack(
            rows.getLong(1), rows.getInt(2), rows.getLong(3), itemGrade, rows.getDouble(5),
            expireTime);
      }
    }
  }

  private static void promoteSingleStackToEquipped(
      Connection connection, long owner, long rowId) throws SQLException {
    requireOwnedIdentity(connection, owner, rowId);
    int changed = ProgressionSchema.exec(
        connection,
        "UPDATE character_inventory SET equipped=1, slot_index=-1, slot_key=0"
            + " WHERE id=? AND character_id=? AND tab=? AND equipped=0"
            + UNEQUIPPED_SLOT_GUARD + " AND stack_count=1",
        rowId, owner, IMPRINTING_TAB);
    if (changed != 1) {
      throw new SQLException("Imprinting instance was not equipped");
    }
  }

  private static void decrementStackForEquip(
      Connection connection, long owner, long rowId) throws SQLException {
    requireOwnedIdentity(connection, owner, rowId);
    int changed = ProgressionSchema.exec(
        connection,
        "UPDATE character_inventory SET stack_count=stack_count-1"
            + " WHERE id=? AND character_id=? AND tab=? AND equipped=0"
            + UNEQUIPPED_SLOT_GUARD + " AND stack_count>1",
        rowId, owner, IMPRINTING_TAB);
    if (changed != 1) {
      throw new SQLException("Imprinting stack was not decremented for equip");
    }
  }

  private static long insertEquippedInstance(
      Connection connection, long owner, String id, int grade, SourceStack source)
      throws SQLException {
    long serial = InventorySerialAllocator.nextLowSerial(connection);
    boolean hasExpire = hasExpireColumn(connection);
    String sql = hasExpire ? INSERT_INVENTORY_ROW_WITH_EXPIRE : INSERT_INVENTORY_ROW;
    try (PreparedStatement insert =
        connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      bindInventoryRow(
          insert, owner, 0, -1, serial, id, source.itemRowId(), source.grade(),
          source.durability(), 1, 1, grade);
      if (hasExpire) {
        if (source.expireTime() == null) {
          insert.setNull(13, Types.VARCHAR);
        } else {
          insert.setString(13, source.expireTime());
        }
      }
      if (insert.executeUpdate() != 1) {
        throw new SQLException("Imprinting equipped instance was not inserted");
      }
      try (ResultSet keys = insert.getGeneratedKeys()) {
        if (!keys.next()) {
          throw new SQLException("Imprinting equipped instance id unavailable");
        }
        return keys.getLong(1);
      }
    }
  }

  private static boolean tryMergeIntoExistingStack(
      Connection connection, long owner, long instanceId, String id, int grade,
      int maxStack, int capacity) throws SQLException {
    for (StackRow row : existingStacks(connection, owner, id, grade, capacity)) {
      if (row.stackCount() >= maxStack) {
        continue;
      }
      requireOwnedIdentity(connection, owner, row.id());
      int updated = ProgressionSchema.exec(
          connection,
          "UPDATE character_inventory SET stack_count=stack_count+1"
              + " WHERE id=? AND character_id=? AND tab=? AND equipped=0"
              + UNEQUIPPED_SLOT_GUARD,
          row.id(), owner, IMPRINTING_TAB);
      if (updated != 1) {
        throw new SQLException("Imprinting stack was not merged on unequip");
      }
      int deleted = ProgressionSchema.exec(
          connection,
          "DELETE FROM character_inventory"
              + " WHERE id=? AND character_id=? AND tab=? AND equipped=1 AND stack_count=1",
          instanceId, owner, IMPRINTING_TAB);
      if (deleted != 1) {
        throw new SQLException("Imprinting equipped instance was not deleted on merge");
      }
      return true;
    }
    return false;
  }

  private static int findFreeBagSlot(Connection connection, long owner, int capacity)
      throws SQLException {
    Set<Integer> occupied = occupiedSlots(connection, owner);
    for (int slot = 0; slot < capacity; slot++) {
      if (!occupied.contains(slot)) {
        return slot;
      }
    }
    throw new IllegalArgumentException("Inventory capacity exceeded");
  }

  private static long sumUnequippedStock(
      Connection connection, long owner, String id, int grade, boolean permanentOnly)
      throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory"
            + " WHERE character_id=? AND item_id=? AND enhance_level=? AND tab=? AND equipped=0"
            + UNEQUIPPED_SLOT_GUARD + unequippedBagGuard(connection) + " AND stack_count>0" + stockFilter(connection, permanentOnly);
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, id);
      stmt.setInt(3, grade);
      stmt.setInt(4, IMPRINTING_TAB);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static void consumeStack(
      Connection connection, long owner, long rowId, int stack, int take) throws SQLException {
    requireOwnedIdentity(connection, owner, rowId);
    String guard = unequippedBagGuard(connection);
    int changed = take >= stack
        ? ProgressionSchema.exec(
            connection,
            "DELETE FROM character_inventory"
                + " WHERE id=? AND character_id=? AND tab=? AND equipped=0"
                + UNEQUIPPED_SLOT_GUARD + guard,
            rowId,
            owner,
            IMPRINTING_TAB)
        : ProgressionSchema.exec(
            connection,
            "UPDATE character_inventory SET stack_count=stack_count-?"
                + " WHERE id=? AND character_id=? AND tab=? AND equipped=0"
                + UNEQUIPPED_SLOT_GUARD + guard,
            take,
            rowId,
            owner,
            IMPRINTING_TAB);
    if (changed != 1) {
      throw new SQLException("Imprinting material was not consumed");
    }
  }

  private static int resolveMaxStack(Connection connection, String id) throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")) {
      return DEFAULT_MAX_STACK;
    }
    String sql = "SELECT MaxStackCount FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, id);
      try (var rows = query.executeQuery()) {
        return rows.next() ? Math.max(1, rows.getInt(1)) : DEFAULT_MAX_STACK;
      }
    }
  }

  private static ItemMeta readItemMeta(Connection connection, String id) throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")) {
      return new ItemMeta(0L, DEFAULT_MAX_STACK, DEFAULT_GRADE, DEFAULT_DURABILITY);
    }
    String sql = "SELECT row_id, MaxStackCount, Grade, EquipInfo_MaxDurability"
        + " FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, id);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown imprinting item: " + id);
        }
        String rawGrade = rows.getString(3);
        String itemGrade = (rawGrade == null || rawGrade.isBlank()) ? DEFAULT_GRADE : rawGrade;
        return new ItemMeta(
            rows.getLong(1), Math.max(1, rows.getInt(2)), itemGrade, rows.getDouble(4));
      }
    }
  }

  private static int resolveTabCapacity(Connection connection, long owner) throws Exception {
    if (!TradeModels.tableExists(connection, "inventory_tab_map")) {
      return FeatureConfig.INVENTORY_CAP;
    }
    return InventoryCapacityDao.capacity(connection, owner, IMPRINTING_TAB);
  }

  private static List<StackRow> existingStacks(
      Connection connection, long owner, String id, int grade, int capacity) throws SQLException {
    String sql = "SELECT id, stack_count FROM character_inventory"
        + " WHERE character_id=? AND item_id=? AND enhance_level=? AND tab=?"
        + " AND equipped=0" + UNEQUIPPED_SLOT_GUARD + " AND slot_index<?"
        + permanentFilter(connection)
        + " ORDER BY slot_index ASC, id ASC";
    var stacks = new ArrayList<StackRow>();
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, id);
      query.setInt(3, grade);
      query.setInt(4, IMPRINTING_TAB);
      query.setInt(5, capacity);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          stacks.add(new StackRow(rows.getLong(1), rows.getInt(2)));
        }
      }
    }
    return stacks;
  }

  private static int fillExistingStacks(
      Connection connection, long owner, String id, int grade, int count, int maxStack, int capacity)
      throws SQLException {
    int remaining = count;
    for (StackRow row : existingStacks(connection, owner, id, grade, capacity)) {
      if (remaining <= 0) {
        break;
      }
      int space = maxStack - row.stackCount();
      if (space <= 0) {
        continue;
      }
      requireOwnedIdentity(connection, owner, row.id());
      int add = Math.min(remaining, space);
      int changed = ProgressionSchema.exec(
          connection,
          "UPDATE character_inventory SET stack_count=stack_count+?"
              + " WHERE id=? AND character_id=? AND tab=? AND equipped=0"
              + UNEQUIPPED_SLOT_GUARD,
          add,
          row.id(),
          owner,
          IMPRINTING_TAB);
      if (changed != 1) {
        throw new SQLException("Imprinting result was not added");
      }
      remaining -= add;
    }
    return remaining;
  }

  private static Set<Integer> occupiedSlots(Connection connection, long owner) throws SQLException {
    var occupied = new HashSet<Integer>();
    String sql =
        "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setInt(2, IMPRINTING_TAB);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          occupied.add(rows.getInt(1));
        }
      }
    }
    return occupied;
  }

  private static void allocateNewStacks(
      Connection connection,
      long owner,
      String id,
      int grade,
      int remaining,
      ItemMeta meta,
      int capacity)
      throws SQLException {
    var occupied = occupiedSlots(connection, owner);
    int slot = 0;
    try (var insert = connection.prepareStatement(INSERT_INVENTORY_ROW)) {
      while (remaining > 0) {
        while (slot < capacity && occupied.contains(slot)) {
          slot++;
        }
        if (slot >= capacity) {
          throw new IllegalArgumentException("Inventory capacity exceeded");
        }
        int stack = Math.min(remaining, meta.maxStack());
        insertUnequippedStack(connection, insert, owner, id, grade, meta, slot, stack);
        remaining -= stack;
        slot++;
      }
    }
  }

  private static void insertUnequippedStack(
      Connection connection, PreparedStatement insert, long owner, String id, int grade,
      ItemMeta meta, int slot, int stack) throws SQLException {
    long serial = InventorySerialAllocator.nextLowSerial(connection);
    bindInventoryRow(
        insert, owner, SlotKey.of(slot), slot, serial, id, meta.rowId(), meta.grade(),
        meta.durability(), stack, 0, grade);
    if (insert.executeUpdate() != 1) {
      throw new SQLException("Imprinting result was not inserted");
    }
  }

  private static void bindInventoryRow(
      PreparedStatement insert, long owner, int slotKey, int slotIndex, long serial,
      String id, long itemRowId, String itemGrade, double durability,
      int stack, int equipped, int grade) throws SQLException {
    insert.setLong(1, owner);
    insert.setInt(2, slotKey);
    insert.setInt(3, slotIndex);
    insert.setLong(4, serial);
    insert.setString(5, id);
    insert.setLong(6, itemRowId);
    insert.setString(7, itemGrade);
    insert.setDouble(8, durability);
    insert.setInt(9, stack);
    insert.setInt(10, equipped);
    insert.setInt(11, IMPRINTING_TAB);
    insert.setInt(12, grade);
  }

  private static boolean hasExpireColumn(Connection connection) throws SQLException {
    return TradeModels.columnExists(connection, "character_inventory", "expire_time");
  }

  private static String unequippedBagGuard(Connection connection) throws SQLException {
    String unboundFilter = TradeModels.tableExists(connection, "p8_imprinting_slot")
        ? " AND NOT EXISTS (SELECT 1 FROM p8_imprinting_slot p"
            + " WHERE p.character_id=character_inventory.character_id"
            + " AND p.instance_id=character_inventory.id)"
        : "";
    return " AND slot_index>=0" + unboundFilter;
  }

  private static String stockFilter(Connection connection, boolean permanentOnly)
      throws SQLException {
    return expireFilter(connection) + (permanentOnly ? permanentFilter(connection) : "");
  }

  private static String permanentFilter(Connection connection) throws SQLException {
    return hasExpireColumn(connection) ? " AND COALESCE(expire_time,'')=''" : "";
  }

  private static String expireFilter(Connection connection) throws SQLException {
    if (!hasExpireColumn(connection)) {
      return "";
    }
    return " AND (expire_time IS NULL OR trim(expire_time)='' OR datetime(expire_time) > datetime('now'))";
  }
}
