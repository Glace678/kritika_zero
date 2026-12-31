/* 【模块职责】提供带 BEGIN IMMEDIATE 原子事务与完整边界校验的安全背包格位写入守卫胶囊。
 * 【上游入口与下游输出】由未来委托后的 InventoryDao 或管理/测试工具调用；单事务安全更新 character_inventory。
 * 【线程模型与不变量】无状态工具类；单事务内校验合法非 PENDING 页签、容量边界、堆叠上限与 equipped=0 隔离，并使用 SlotKey.of。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后构建服务端并运行 org.jfzr.redteam.fuzz.InventorySlotOverflowFuzzTest 验证跨页签与回滚不变量。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.SlotKey;

public final class L062_SafeInventoryPutGuard {
  private static final String VALID_TAB_SQL =
      "SELECT 1 FROM inventory_tab_map WHERE tab_value = ? AND code <> 'PENDING'";
  private static final String ITEM_MAX_STACK_SQL =
      "SELECT MaxStackCount FROM ItemInfo WHERE row_id = ?";
  private static final String DELETE_SLOT_SQL =
      "DELETE FROM character_inventory "
          + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0";
  private static final String INSERT_SLOT_SQL =
      "INSERT INTO character_inventory ("
          + "character_id, slot_key, slot_index, item_serial, item_serial_hi, "
          + "item_id, item_row_id, grade, durability, stack_count, equipped, tab"
          + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)";

  private L062_SafeInventoryPutGuard() {}

  public static void putChecked(
      Database database,
      long charId,
      int tab,
      int slotIndex,
      long itemSerial,
      long itemSerialHi,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount,
      int maxStack)
      throws SQLException {
    Objects.requireNonNull(database, "database");
    try (Connection connection = database.open()) {
      putCheckedInTx(
          connection,
          charId,
          tab,
          slotIndex,
          itemSerial,
          itemSerialHi,
          itemId,
          itemRowId,
          grade,
          durability,
          stackCount,
          maxStack);
    }
  }

  public static void putCheckedInTx(
      Connection connection,
      long charId,
      int tab,
      int slotIndex,
      long itemSerial,
      long itemSerialHi,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount)
      throws SQLException {
    validateCoreInputs(connection, charId, slotIndex, itemId, grade, durability);
    if (stackCount < 1) {
      throw new IllegalArgumentException("stackCount 必须大于 0: " + stackCount);
    }
    if (itemRowId <= 0) {
      throw new IllegalArgumentException("查表解析堆叠上限时 itemRowId 必须大于 0: " + itemRowId);
    }
    ensureAutocommitReady(connection);
    try (WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      int maxStack = resolveItemMaxStack(connection, itemRowId);
      validateStackBounds(stackCount, maxStack);
      executeCheckedWrite(
          connection,
          charId,
          tab,
          slotIndex,
          itemSerial,
          itemSerialHi,
          itemId,
          itemRowId,
          grade,
          durability,
          stackCount);
      tx.commit();
    }
  }

  public static void putCheckedInTx(
      Connection connection,
      long charId,
      int tab,
      int slotIndex,
      long itemSerial,
      long itemSerialHi,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount,
      int maxStack)
      throws SQLException {
    validateCoreInputs(connection, charId, slotIndex, itemId, grade, durability);
    validateStackBounds(stackCount, maxStack);
    ensureAutocommitReady(connection);
    try (WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      executeCheckedWrite(
          connection,
          charId,
          tab,
          slotIndex,
          itemSerial,
          itemSerialHi,
          itemId,
          itemRowId,
          grade,
          durability,
          stackCount);
      tx.commit();
    }
  }

  private static void executeCheckedWrite(
      Connection connection,
      long charId,
      int tab,
      int slotIndex,
      long itemSerial,
      long itemSerialHi,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount)
      throws SQLException {
    requireValidTab(connection, tab);
    int capacity = readCapacity(connection, charId, tab);
    if (slotIndex < 0 || slotIndex >= capacity) {
      throw new IllegalArgumentException(
          "slotIndex 越界: slot=" + slotIndex + ", capacity=" + capacity + ", tab=" + tab);
    }
    deleteTargetBagSlot(connection, charId, tab, slotIndex);
    insertTargetBagSlot(
        connection,
        charId,
        tab,
        slotIndex,
        itemSerial,
        itemSerialHi,
        itemId,
        itemRowId,
        grade,
        durability,
        stackCount);
  }

  private static void validateCoreInputs(
      Connection connection,
      long charId,
      int slotIndex,
      String itemId,
      String grade,
      double durability) {
    Objects.requireNonNull(connection, "connection");
    if (charId <= 0) {
      throw new IllegalArgumentException("charId 必须大于 0: " + charId);
    }
    if (slotIndex < 0) {
      throw new IllegalArgumentException("slotIndex 不能为负数: " + slotIndex);
    }
    if (itemId == null || itemId.isBlank()) {
      throw new IllegalArgumentException("itemId 不能为空");
    }
    if (grade == null || grade.isBlank()) {
      throw new IllegalArgumentException("grade 不能为空");
    }
    if (Double.isNaN(durability) || Double.isInfinite(durability) || durability < 0.0) {
      throw new IllegalArgumentException("durability 非法: " + durability);
    }
  }

  private static void validateStackBounds(int stackCount, int maxStack) {
    if (maxStack < 1) {
      throw new IllegalArgumentException("maxStack 必须大于等于 1: " + maxStack);
    }
    if (stackCount < 1 || stackCount > maxStack) {
      throw new IllegalArgumentException(
          "stackCount 越界: stackCount=" + stackCount + ", maxStack=" + maxStack);
    }
  }

  private static void ensureAutocommitReady(Connection connection) throws SQLException {
    if (!connection.getAutoCommit()) {
      throw new IllegalStateException("putCheckedInTx 需要自动提交连接以独占 BEGIN IMMEDIATE 事务");
    }
  }

  private static void requireValidTab(Connection connection, int tab) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(VALID_TAB_SQL)) {
      query.setInt(1, tab);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("非法或 PENDING 背包页签: " + tab);
        }
      }
    }
  }

  private static int readCapacity(Connection connection, long charId, int tab) throws SQLException {
    try {
      int capacity = InventoryCapacityDao.capacity(connection, charId, tab);
      if (capacity < 1) {
        throw new IllegalStateException("背包容量配置异常: " + capacity);
      }
      return capacity;
    } catch (IllegalArgumentException | IllegalStateException | SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new IllegalStateException("读取背包容量失败: charId=" + charId + ", tab=" + tab, failure);
    }
  }

  private static int resolveItemMaxStack(Connection connection, long itemRowId)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(ITEM_MAX_STACK_SQL)) {
      query.setLong(1, itemRowId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("ItemInfo 中不存在 itemRowId=" + itemRowId);
        }
        int maxStack = rows.getInt(1);
        if (maxStack < 1) {
          throw new IllegalArgumentException("ItemInfo.MaxStackCount 非法: " + maxStack);
        }
        return maxStack;
      }
    }
  }

  private static void deleteTargetBagSlot(
      Connection connection, long charId, int tab, int slotIndex) throws SQLException {
    try (PreparedStatement deleteStmt = connection.prepareStatement(DELETE_SLOT_SQL)) {
      deleteStmt.setLong(1, charId);
      deleteStmt.setInt(2, tab);
      deleteStmt.setInt(3, slotIndex);
      deleteStmt.executeUpdate();
    }
  }

  private static void insertTargetBagSlot(
      Connection connection,
      long charId,
      int tab,
      int slotIndex,
      long itemSerial,
      long itemSerialHi,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount)
      throws SQLException {
    try (PreparedStatement insertStmt = connection.prepareStatement(INSERT_SLOT_SQL)) {
      insertStmt.setLong(1, charId);
      insertStmt.setInt(2, SlotKey.of(slotIndex));
      insertStmt.setInt(3, slotIndex);
      insertStmt.setLong(4, itemSerial);
      insertStmt.setLong(5, itemSerialHi);
      insertStmt.setString(6, itemId);
      insertStmt.setLong(7, itemRowId);
      insertStmt.setString(8, grade);
      insertStmt.setDouble(9, durability);
      insertStmt.setInt(10, stackCount);
      insertStmt.setInt(11, tab);
      if (insertStmt.executeUpdate() != 1) {
        throw new IllegalStateException("写入 character_inventory 未影响预期行");
      }
    }
  }
}
