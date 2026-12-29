// 【模块职责】管理正常印记装备、合成和分解的道具库存事务。
// 【上游入口与下游输出】Phase8GameplayRouter 提供角色和已解析的业务字段；钱包交给 ImprintingCoins。
// 【线程模型与不变量】所有归属、数量、品级、活动角色检查和事务顺序保持不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】用自有测试角色验证一次正常装备、合成、分解和重启读回。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.util.SlotKey;
import static org.jfzr.feature.Phase8GameplayRouter.COMPOSE_COIN_COST_PER_UNIT;
import static org.jfzr.feature.Phase8GameplayRouter.DISASM_COIN_YIELD_PER_UNIT;
import static org.jfzr.feature.Phase8GameplayRouter.MAX_IMPRINTING_GRADE;
import static org.jfzr.feature.Phase8GameplayRouter.MAX_IMPRINTING_SLOT;

final class ImprintingStore {
  private static final int IMPRINTING_TAB = 3;
  private static final int DEFAULT_MAX_STACK = 999;
  private static final String DEFAULT_GRADE = "LOW";
  private static final double DEFAULT_DURABILITY = 100.0;
  private static final String INSERT_IMPRINTING_STACK = """
      INSERT INTO character_inventory(
          character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level)
      VALUES(?,?,?,(SELECT COALESCE(MAX(item_serial),0)+1 FROM character_inventory),0,?,?,?,?,?,0,?,?)
      """;

  private record ItemMeta(long rowId, int maxStack, String grade, double durability) {}

  private record StackRow(long id, int stackCount) {}

  private ImprintingStore() {}

  static int equipImprinting(
      Database db, long owner, int requestedSlot, String id, int grade) throws Exception {
    if (owner <= 0L || id == null || id.isBlank() || grade < 0 || grade > MAX_IMPRINTING_GRADE) {
      throw new IllegalArgumentException("Invalid imprinting equip parameters");
    }
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ProgressionSchema.ensureSchema(connection);
      requireActiveCharacter(connection, owner);
      requireInventoryTable(connection);
      requireImprintingCatalog(connection, id);
      int slotType = resolveAndValidateImprintingSlot(connection, requestedSlot, id);
      requireEquipStockAvailable(connection, owner, id, grade, slotType);
      int changed = ProgressionSchema.exec(
          connection,
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade) VALUES(?,?,?,?) "
              + "ON CONFLICT(character_id,slot_type) DO UPDATE SET imprinting_id=excluded.imprinting_id,imprinting_grade=excluded.imprinting_grade",
          owner,
          slotType,
          id,
          grade);
      if (changed != 1) {
        throw new SQLException("Imprinting slot was not saved");
      }
      txn.commit();
      return slotType;
    }
  }

  static int composeImprinting(
      Database db, long owner, String id, int grade, int count) throws Exception {
    validateImprintingRequest(owner, id, grade, 1, count);
    long costLong = Math.multiplyExact((long) count, (long) COMPOSE_COIN_COST_PER_UNIT * (grade + 1L));
    int coinCost = Math.toIntExact(costLong);
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ProgressionSchema.ensureSchema(connection);
      requireActiveCharacter(connection, owner);
      requireInventoryTable(connection);
      requireImprintingCatalog(connection, id);
      consumeOwnedImprintingItems(connection, owner, id, grade - 1, Math.multiplyExact(count, 2));
      int remainingCoins = ImprintingCoins.deductImprintingCoinsInTx(connection, owner, coinCost);
      grantComposedImprintingInTx(connection, owner, id, grade, count);
      txn.commit();
      return remainingCoins;
    }
  }

  static int disassembleImprinting(
      Database db, long owner, String id, int grade, int count) throws Exception {
    validateImprintingRequest(owner, id, grade, 0, count);
    int rewardCoins = Math.multiplyExact(count, DISASM_COIN_YIELD_PER_UNIT);
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ProgressionSchema.ensureSchema(connection);
      requireActiveCharacter(connection, owner);
      requireInventoryTable(connection);
      requireImprintingCatalog(connection, id);
      consumeOwnedImprintingItems(connection, owner, id, grade, count);
      int coins = ImprintingCoins.creditImprintingCoinsInTx(connection, owner, rewardCoins);
      txn.commit();
      return coins;
    }
  }

  private static void validateImprintingRequest(
      long owner, String id, int grade, int minGrade, int count) {
    if (owner <= 0L
        || id == null
        || id.isBlank()
        || grade < minGrade
        || grade > MAX_IMPRINTING_GRADE
        || count < 1
        || count > 100) {
      throw new IllegalArgumentException("Invalid imprinting request");
    }
  }

  private static void requireActiveCharacter(Connection connection, long owner)
      throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL")) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character");
        }
      }
    }
  }

  private static void requireInventoryTable(Connection connection) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_inventory")) {
      throw new IllegalArgumentException("Inventory table unavailable");
    }
  }

  private static int resolveAndValidateImprintingSlot(
      Connection connection, int requestedSlot, String id) throws SQLException {
    if (!TradeModels.tableExists(connection, "ImprintingInfo")) {
      throw new IllegalArgumentException("ImprintingInfo catalog unavailable");
    }
    int derivedSlot = catalogSlot(connection, id);
    if (requestedSlot < 0) {
      return derivedSlot;
    }
    if (requestedSlot > MAX_IMPRINTING_SLOT || requestedSlot != derivedSlot) {
      throw new IllegalArgumentException("Invalid imprinting slotType");
    }
    return requestedSlot;
  }

  private static int catalogSlot(Connection connection, String id) throws SQLException {
    try (var query = connection.prepareStatement("SELECT BigImprintingTag FROM ImprintingInfo WHERE Id=? LIMIT 1")) {
      query.setString(1, id);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown imprinting id");
        }
        String tag = rows.getString(1);
        return tag != null && !tag.isBlank() ? 1 : 0;
      }
    }
  }

  private static void requireImprintingCatalog(Connection connection, String id)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "ImprintingInfo")) {
      throw new IllegalArgumentException("Imprinting catalog unavailable");
    }
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT 1 FROM ImprintingInfo WHERE Id=? LIMIT 1")) {
      stmt.setString(1, id);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown imprinting id");
        }
      }
    }
  }

  private static void requireEquipStockAvailable(
      Connection connection, long owner, String id, int grade, int slotType) throws SQLException {
    long equippedOtherSlots = countEquippedOtherSlots(connection, owner, id, grade, slotType);
    long owned = sumUnequippedImprintingStock(connection, owner, id, grade);
    if (owned < equippedOtherSlots + 1L) {
      throw new IllegalArgumentException("Insufficient unequipped imprinting items");
    }
  }

  private static long sumUnequippedImprintingStock(
      Connection connection, long owner, String id, int grade) throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory"
            + " WHERE character_id=? AND item_id=? AND enhance_level=? AND tab=3 AND equipped=0"
            + expireFilter(connection);
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, id);
      stmt.setInt(3, grade);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long countEquippedImprintingSlots(
      Connection connection, long owner, String id, int grade) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM p8_imprinting_slot"
            + " WHERE character_id=? AND imprinting_id=? AND imprinting_grade=?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, id);
      stmt.setInt(3, grade);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long countEquippedOtherSlots(
      Connection connection, long owner, String id, int grade, int slotType) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM p8_imprinting_slot"
            + " WHERE character_id=? AND imprinting_id=? AND imprinting_grade=? AND slot_type<>?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, id);
      stmt.setInt(3, grade);
      stmt.setInt(4, slotType);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static void consumeOwnedImprintingItems(
      Connection connection, long owner, String id, int grade, int count) throws SQLException {
    long owned = sumUnequippedImprintingStock(connection, owner, id, grade);
    if (owned < count) {
      throw new IllegalArgumentException("Insufficient owned imprinting items");
    }
    long equippedCount = countEquippedImprintingSlots(connection, owner, id, grade);
    if (owned - equippedCount < count) {
      throw new IllegalArgumentException("Imprinting item is currently equipped");
    }
    int remaining = count;
    String selectSql =
        "SELECT id, stack_count FROM character_inventory"
            + " WHERE character_id=? AND item_id=? AND tab=3 AND enhance_level=? AND equipped=0"
            + expireFilter(connection)
            + " ORDER BY id ASC";
    try (PreparedStatement stmt = connection.prepareStatement(selectSql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, id);
      stmt.setInt(3, grade);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next() && remaining > 0) {
          long rowId = rows.getLong(1);
          int stack = rows.getInt(2);
          int take = Math.min(remaining, stack);
          consumeStack(connection, owner, rowId, stack, take);
          remaining -= take;
        }
      }
    }
    if (remaining != 0) {
      throw new IllegalArgumentException("Failed to consume imprinting items");
    }
  }

  private static void consumeStack(Connection connection, long owner, long rowId, int stack, int take)
      throws SQLException {
    int changed = take >= stack
        ? ProgressionSchema.exec(connection, "DELETE FROM character_inventory WHERE id=? AND character_id=?",
            rowId, owner)
        : ProgressionSchema.exec(connection,
            "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=? AND character_id=?",
            take, rowId, owner);
    if (changed != 1) {
      throw new SQLException("Imprinting material was not consumed");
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
    String permanentOnly = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND COALESCE(expire_time,'')=''" : "";
    String sql = "SELECT id, stack_count FROM character_inventory"
        + " WHERE character_id=? AND item_id=? AND enhance_level=? AND tab=?"
        + " AND equipped=0 AND slot_index>=0 AND slot_index<?" + permanentOnly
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
      int add = Math.min(remaining, space);
      int changed = ProgressionSchema.exec(
          connection,
          "UPDATE character_inventory SET stack_count=stack_count+? WHERE id=? AND character_id=?",
          add,
          row.id(),
          owner);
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
    try (var insert = connection.prepareStatement(INSERT_IMPRINTING_STACK)) {
      while (remaining > 0) {
        while (slot < capacity && occupied.contains(slot)) {
          slot++;
        }
        if (slot >= capacity) {
          throw new IllegalArgumentException("Inventory capacity exceeded");
        }
        int stack = Math.min(remaining, meta.maxStack());
        insertImprintingStack(insert, owner, id, grade, meta, slot, stack);
        remaining -= stack;
        slot++;
      }
    }
  }

  private static void insertImprintingStack(
      PreparedStatement insert,
      long owner,
      String id,
      int grade,
      ItemMeta meta,
      int slot,
      int stack)
      throws SQLException {
    insert.setLong(1, owner);
    insert.setInt(2, SlotKey.of(slot));
    insert.setInt(3, slot);
    insert.setString(4, id);
    insert.setLong(5, meta.rowId());
    insert.setString(6, meta.grade());
    insert.setDouble(7, meta.durability());
    insert.setInt(8, stack);
    insert.setInt(9, IMPRINTING_TAB);
    insert.setInt(10, grade);
    if (insert.executeUpdate() != 1) {
      throw new SQLException("Imprinting result was not inserted");
    }
  }

  private static void grantComposedImprintingInTx(
      Connection connection, long owner, String id, int grade, int count) throws Exception {
    ItemMeta meta = readItemMeta(connection, id);
    int capacity = resolveTabCapacity(connection, owner);
    int remaining =
        fillExistingStacks(connection, owner, id, grade, count, meta.maxStack(), capacity);
    if (remaining > 0) {
      allocateNewStacks(connection, owner, id, grade, remaining, meta, capacity);
    }
  }

  private static String expireFilter(Connection connection) throws SQLException {
    return TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(expire_time,'')='' OR julianday(expire_time)>julianday('now'))" : "";
  }
}
