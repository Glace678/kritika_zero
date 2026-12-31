// 【模块职责】提供商店单卖与批量出售共用的穿戴引用拦截与堆叠下界原子守卫胶囊。
// 【上游入口与下游输出】供 TownShopSync、P12TownConvenienceService 在活动事务内调用，读 character_equipment/p3_worn 并原子改写 character_inventory。
// 【线程模型与不变量】无状态纯事务辅助类；所有读写须在调用方 BEGIN IMMEDIATE 事务内执行，拒绝悬挂穿戴引用与负堆叠。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整穿戴表或堆叠扣减谓词后，重跑 L080SellEquippedRefGuardTest 验证回滚与极简库兼容。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

public final class L080SellEquippedRefGuard {
  private static final String CHECK_CHARACTER_EQUIPMENT_SQL =
      "SELECT 1 FROM character_equipment WHERE instance_id = ? LIMIT 1";
  private static final String CHECK_P3_WORN_SQL =
      "SELECT 1 FROM p3_worn WHERE instance = ? LIMIT 1";
  private static final String NOT_EXISTS_EQUIP_CLAUSE =
      " AND NOT EXISTS (SELECT 1 FROM character_equipment e"
          + " WHERE e.instance_id = character_inventory.id)";
  private static final String NOT_EXISTS_P3_WORN_CLAUSE =
      " AND NOT EXISTS (SELECT 1 FROM p3_worn w"
          + " WHERE w.instance = character_inventory.id)";
  private static final String DELETE_BASE_SQL =
      "DELETE FROM character_inventory"
          + " WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?"
          + NOT_EXISTS_EQUIP_CLAUSE;
  private static final String UPDATE_BASE_SQL =
      "UPDATE character_inventory SET stack_count = stack_count - ?"
          + " WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?"
          + NOT_EXISTS_EQUIP_CLAUSE;

  private L080SellEquippedRefGuard() {}

  public static void assertNotEquippedReferencedInTx(Connection connection, long instanceId)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (instanceId <= 0L) {
      throw new IllegalArgumentException("Invalid item instance id: " + instanceId);
    }
    if (hasRow(connection, CHECK_CHARACTER_EQUIPMENT_SQL, instanceId)) {
      throw new IllegalArgumentException(
          "Item is still referenced in character_equipment: instanceId=" + instanceId);
    }
    if (TradeModels.tableExists(connection, "p3_worn")
        && hasRow(connection, CHECK_P3_WORN_SQL, instanceId)) {
      throw new IllegalArgumentException(
          "Item is still referenced in p3_worn: instanceId=" + instanceId);
    }
  }

  public static void deleteOrDecrementAtomicInTx(
      Connection connection,
      long characterId,
      long instanceId,
      int currentStack,
      int sellCount)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    validateMutationArgs(characterId, instanceId, currentStack, sellCount);
    assertNotEquippedReferencedInTx(connection, instanceId);
    boolean hasP3Worn = TradeModels.tableExists(connection, "p3_worn");
    if (sellCount == currentStack) {
      deleteFullSlotAtomicInTx(connection, characterId, instanceId, sellCount, hasP3Worn);
      return;
    }
    decrementStackAtomicInTx(connection, characterId, instanceId, sellCount, hasP3Worn);
  }

  private static void validateMutationArgs(
      long characterId, long instanceId, int currentStack, int sellCount) {
    if (characterId <= 0L || instanceId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid characterId or instanceId: characterId="
              + characterId
              + ", instanceId="
              + instanceId);
    }
    if (currentStack <= 0 || sellCount <= 0 || sellCount > currentStack) {
      throw new IllegalArgumentException(
          "Invalid sell stack bounds: sellCount=" + sellCount + ", currentStack=" + currentStack);
    }
  }

  private static void deleteFullSlotAtomicInTx(
      Connection connection,
      long characterId,
      long instanceId,
      int expectedStack,
      boolean hasP3Worn)
      throws SQLException {
    String sql = hasP3Worn ? DELETE_BASE_SQL + NOT_EXISTS_P3_WORN_CLAUSE : DELETE_BASE_SQL;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, instanceId);
      stmt.setLong(2, characterId);
      stmt.setInt(3, expectedStack);
      int affected = stmt.executeUpdate();
      if (affected != 1) {
        throw new IllegalStateException(
            "Atomic inventory delete rejected: affected="
                + affected
                + ", instanceId="
                + instanceId);
      }
    }
  }

  private static void decrementStackAtomicInTx(
      Connection connection,
      long characterId,
      long instanceId,
      int sellCount,
      boolean hasP3Worn)
      throws SQLException {
    String sql = hasP3Worn ? UPDATE_BASE_SQL + NOT_EXISTS_P3_WORN_CLAUSE : UPDATE_BASE_SQL;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, sellCount);
      stmt.setLong(2, instanceId);
      stmt.setLong(3, characterId);
      stmt.setInt(4, sellCount);
      int affected = stmt.executeUpdate();
      if (affected != 1) {
        throw new IllegalStateException(
            "Atomic inventory decrement rejected: affected="
                + affected
                + ", instanceId="
                + instanceId);
      }
    }
  }

  private static boolean hasRow(Connection connection, String sql, long instanceId)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, instanceId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }
}
