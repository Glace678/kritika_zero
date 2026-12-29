// 【模块职责】管理正常印记装备、合成和分解的道具库存事务。
// 【上游入口与下游输出】Phase8GameplayRouter 提供角色和已解析的业务字段；钱包交给 ImprintingCoins。
// 【线程模型与不变量】所有归属、数量、品级、活动角色检查和事务顺序保持不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】用自有测试角色验证一次正常装备、合成、分解和重启读回。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import static org.jfzr.feature.Phase8GameplayRouter.COMPOSE_COIN_COST_PER_UNIT;
import static org.jfzr.feature.Phase8GameplayRouter.DISASM_COIN_YIELD_PER_UNIT;
import static org.jfzr.feature.Phase8GameplayRouter.MAX_IMPRINTING_GRADE;
import static org.jfzr.feature.Phase8GameplayRouter.MAX_IMPRINTING_SLOT;

final class ImprintingStore {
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
            + " WHERE character_id=? AND item_id=? AND enhance_level=? AND tab=3 AND equipped=0";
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
            + " WHERE character_id=? AND item_id=? AND tab=3 AND enhance_level=? AND equipped=0 ORDER BY id ASC";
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

  private static Long existingStack(Connection connection, long owner, String id, int grade)
      throws SQLException {
    String sql = "SELECT id FROM character_inventory WHERE character_id=? AND item_id=?"
        + " AND tab=3 AND enhance_level=? AND equipped=0 ORDER BY id ASC LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, id);
      query.setInt(3, grade);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : null;
      }
    }
  }

  private static void grantComposedImprintingInTx(
      Connection connection, long owner, String id, int grade, int count) throws SQLException {
    Long existing = existingStack(connection, owner, id, grade);
    if (existing != null) {
      int changed = ProgressionSchema.exec(connection,
          "UPDATE character_inventory SET stack_count=stack_count+? WHERE id=? AND character_id=?",
          count, existing, owner);
      if (changed != 1) {
        throw new SQLException("Imprinting result was not added");
      }
      return;
    }
    int nextSlot = 0;
    try (PreparedStatement stmt =
        connection.prepareStatement(
            "SELECT COALESCE(MAX(slot_index), -1) + 1 FROM character_inventory WHERE character_id=? AND tab=3")) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          nextSlot = rows.getInt(1);
        }
      }
    }
    int changed = ProgressionSchema.exec(
        connection,
        "INSERT INTO character_inventory(character_id,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level)"
            + " VALUES(?,0,?,3,?,?,0,?)",
        owner,
        id,
        nextSlot,
        count,
        grade);
    if (changed != 1) {
      throw new SQLException("Imprinting result was not inserted");
    }
  }
}
