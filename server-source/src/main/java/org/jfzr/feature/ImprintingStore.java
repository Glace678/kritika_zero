// 【模块职责】管理正常印记穿戴、卸下、合成和分解的事务，并将穿戴槽位与独立 equipped=1 实例一一绑定。
// 【上游入口与下游输出】Phase8GameplayRouter 提供角色和已解析的业务字段；背包实例交给 ImprintingInventory，钱包交给 ImprintingCoins。
// 【线程模型与不变量】所有归属、数量、品级、活动角色检查和事务顺序保持不变；每次写操作校验受影响行数 == 1，失败整事务回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】用自有测试角色验证穿戴、替换、卸下、合成、分解、丢弃拦截与历史软预留补绑。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.economy.EconomyTransaction;
import org.jfzr.economy.TradeModels;
import static org.jfzr.feature.Phase8GameplayRouter.COMPOSE_COIN_COST_PER_UNIT;
import static org.jfzr.feature.Phase8GameplayRouter.DISASM_COIN_YIELD_PER_UNIT;
import static org.jfzr.feature.Phase8GameplayRouter.MAX_IMPRINTING_GRADE;
import static org.jfzr.feature.Phase8GameplayRouter.MAX_IMPRINTING_SLOT;

final class ImprintingStore {
  private record SlotBinding(int slotType, String imprintingId, int imprintingGrade, Long instanceId) {}

  private ImprintingStore() {}

  static int equipImprinting(
      Database db, long owner, int requestedSlot, String id, int grade) throws Exception {
    if (owner <= 0L || id == null || id.isBlank() || grade < 0 || grade > MAX_IMPRINTING_GRADE) {
      throw new IllegalArgumentException("Invalid imprinting equip parameters");
    }
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      prepareImprintingTxn(connection, owner);
      requireImprintingCatalog(connection, id);
      int slotType = resolveAndValidateImprintingSlot(connection, requestedSlot, id);
      reconcileLegacySlots(connection, owner);
      SlotBinding existing = readSlotBinding(connection, owner, slotType);
      if (isSameValidBinding(connection, owner, existing, id, grade)) {
        txn.commit();
        return slotType;
      }
      long newInstanceId = ImprintingInventory.acquireEquippedInstance(connection, owner, id, grade);
      if (existing != null) {
        replaceBoundSlot(connection, owner, existing, id, grade, newInstanceId);
      } else {
        insertBoundSlot(connection, owner, slotType, id, grade, newInstanceId);
      }
      txn.commit();
      return slotType;
    }
  }

  static void unequipImprinting(Database db, long owner, int slotType) throws Exception {
    if (owner <= 0L || slotType < 0 || slotType > MAX_IMPRINTING_SLOT) {
      throw new IllegalArgumentException("Invalid imprinting unequip parameters");
    }
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      prepareImprintingTxn(connection, owner);
      reconcileLegacySlots(connection, owner);
      SlotBinding existing = readSlotBinding(connection, owner, slotType);
      if (existing == null) {
        txn.commit();
        return;
      }
      int deleted = ProgressionSchema.exec(
          connection,
          "DELETE FROM p8_imprinting_slot WHERE character_id=? AND slot_type=?",
          owner,
          slotType);
      if (deleted != 1) {
        throw new SQLException("Imprinting slot was not cleared");
      }
      if (existing.instanceId() == null) {
        throw new SQLException("Imprinting slot binding missing instance_id");
      }
      ImprintingInventory.returnEquippedInstanceToBag(
          connection, owner, existing.instanceId(), existing.imprintingId(), existing.imprintingGrade());
      txn.commit();
    }
  }

  static int composeImprinting(
      Database db, long owner, String id, int grade, int count) throws Exception {
    validateImprintingRequest(owner, id, grade, 1, count);
    long costLong = Math.multiplyExact((long) count, (long) COMPOSE_COIN_COST_PER_UNIT * (grade + 1L));
    int coinCost = Math.toIntExact(costLong);
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      prepareImprintingTxn(connection, owner);
      requireImprintingCatalog(connection, id);
      reconcileLegacySlots(connection, owner);
      ImprintingInventory.consumeUnequippedItems(
          connection, owner, id, grade - 1, Math.multiplyExact(count, 2), true);
      int remainingCoins = ImprintingCoins.deductImprintingCoinsInTx(connection, owner, coinCost);
      ImprintingInventory.grantComposedItems(connection, owner, id, grade, count);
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
      prepareImprintingTxn(connection, owner);
      requireImprintingCatalog(connection, id);
      reconcileLegacySlots(connection, owner);
      ImprintingInventory.consumeUnequippedItems(connection, owner, id, grade, count, true);
      int coins = ImprintingCoins.creditImprintingCoinsInTx(connection, owner, rewardCoins);
      txn.commit();
      return coins;
    }
  }

  private static void prepareImprintingTxn(Connection connection, long owner) throws SQLException {
    ProgressionSchema.ensureSchema(connection);
    requireActiveCharacter(connection, owner);
    EconomyTransaction.assertNoActiveTradeEscrow(connection, owner, "imprinting");
    requireInventoryTable(connection);
  }

  private static boolean isSameValidBinding(
      Connection connection, long owner, SlotBinding existing, String id, int grade)
      throws SQLException {
    if (existing == null || existing.instanceId() == null) {
      return false;
    }
    if (!id.equals(existing.imprintingId()) || grade != existing.imprintingGrade()) {
      return false;
    }
    ImprintingInventory.EquippedState state = ImprintingInventory.inspectEquippedInstance(
        connection, owner, existing.instanceId(), id, grade);
    if (state == ImprintingInventory.EquippedState.MISSING) {
      throw new SQLException("Imprinting equipped instance state mismatch");
    }
    return state == ImprintingInventory.EquippedState.VALID;
  }

  private static void insertBoundSlot(
      Connection connection, long owner, int slotType, String id, int grade, long instanceId)
      throws SQLException {
    int changed = ProgressionSchema.exec(
        connection,
        "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,instance_id)"
            + " VALUES(?,?,?,?,?)",
        owner,
        slotType,
        id,
        grade,
        instanceId);
    if (changed != 1) {
      throw new SQLException("Imprinting slot was not saved");
    }
  }

  private static void replaceBoundSlot(
      Connection connection,
      long owner,
      SlotBinding existing,
      String newId,
      int newGrade,
      long newInstanceId)
      throws Exception {
    if (existing.instanceId() == null) {
      throw new SQLException("Imprinting slot binding missing instance_id");
    }
    ImprintingInventory.returnEquippedInstanceToBag(
        connection, owner, existing.instanceId(), existing.imprintingId(), existing.imprintingGrade());
    int changed = ProgressionSchema.exec(
        connection,
        "UPDATE p8_imprinting_slot SET imprinting_id=?, imprinting_grade=?, instance_id=?"
            + " WHERE character_id=? AND slot_type=?",
        newId,
        newGrade,
        newInstanceId,
        owner,
        existing.slotType());
    if (changed != 1) {
      throw new SQLException("Imprinting slot was not replaced");
    }
  }

  private static void reconcileLegacySlots(Connection connection, long owner) throws SQLException {
    List<SlotBinding> legacy = readLegacySlots(connection, owner);
    for (SlotBinding slot : legacy) {
      Long instanceId = ImprintingInventory.tryAcquireEquippedInstance(
          connection, owner, slot.imprintingId(), slot.imprintingGrade());
      if (instanceId == null) {
        int deleted = ProgressionSchema.exec(
            connection,
            "DELETE FROM p8_imprinting_slot WHERE character_id=? AND slot_type=? AND instance_id IS NULL",
            owner,
            slot.slotType());
        if (deleted != 1) {
          throw new SQLException("Imprinting orphan legacy slot was not deleted");
        }
        continue;
      }
      int updated = ProgressionSchema.exec(
          connection,
          "UPDATE p8_imprinting_slot SET instance_id=?"
              + " WHERE character_id=? AND slot_type=? AND instance_id IS NULL",
          instanceId,
          owner,
          slot.slotType());
      if (updated != 1) {
        throw new SQLException("Imprinting legacy slot was not bound");
      }
    }
  }

  private static List<SlotBinding> readLegacySlots(Connection connection, long owner)
      throws SQLException {
    String sql =
        "SELECT slot_type, imprinting_id, imprinting_grade FROM p8_imprinting_slot"
            + " WHERE character_id=? AND instance_id IS NULL ORDER BY slot_type ASC";
    var legacy = new ArrayList<SlotBinding>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          legacy.add(new SlotBinding(rows.getInt(1), rows.getString(2), rows.getInt(3), null));
        }
      }
    }
    return legacy;
  }

  private static SlotBinding readSlotBinding(Connection connection, long owner, int slotType)
      throws SQLException {
    String sql =
        "SELECT imprinting_id, imprinting_grade, instance_id FROM p8_imprinting_slot"
            + " WHERE character_id=? AND slot_type=? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setInt(2, slotType);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long rawId = rows.getLong(3);
        Long instanceId = rows.wasNull() ? null : rawId;
        return new SlotBinding(slotType, rows.getString(1), rows.getInt(2), instanceId);
      }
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
}
