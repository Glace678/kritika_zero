// 【模块职责】封装基础属性养成的 SQLite 事务内归属校验、材料扣减、状态表更新与 STATUS 终值同步。
// 【上游入口与下游输出】仅由 BaseStatusProgressionService 在 runAtomic 单事务内调用。
// 【线程模型与不变量】依赖上层事务原子回滚；只写 kind='STATUS' 且 source='P12_BASE_STATUS'，遇他源主键冲突即拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 SQL 后运行 BaseStatusProgressionRegression 验证回滚、归属与防覆盖契约。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

final class BaseStatusPersistence {
  static final String STATUS_SOURCE = "P12_BASE_STATUS";
  private static final String UNEXPIRED_CLAUSE =
      " AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now'))";

  private BaseStatusPersistence() {}

  record OwnedEquipment(
      long instanceId, String baseStatusGroupId, int tab, int slotIndex, boolean equipped) {}

  record BaseStatusState(
      String baseStatusId,
      float currentValue,
      int increaseSteps,
      int overrideCount,
      long blockExpirationMs) {}

  private record StackRow(long id, int stackCount, int tab, int slotIndex) {}

  static void requireStockTables(Connection conn) throws SQLException {
    boolean ok =
        TradeModels.tableExists(conn, "game_character")
            && TradeModels.tableExists(conn, "character_inventory")
            && TradeModels.tableExists(conn, "equipment_instance_status")
            && TradeModels.tableExists(conn, "ItemInfo");
    if (!ok) {
      throw new BusinessRejectionException("Required stock equipment tables unavailable");
    }
  }

  static OwnedEquipment resolveOwnedEquipmentInstance(
      Connection conn, int characterId, int tab, int slot) throws SQLException {
    boolean hasTab = StockLedgerRows.hasColumn(conn, "character_inventory", "tab");
    boolean hasExpire = StockLedgerRows.hasColumn(conn, "character_inventory", "expire_time");
    boolean hasBaseStatusId = hasItemInfoBaseStatusColumn(conn);
    String tabCol = hasTab ? "v.tab" : "0";
    String selectCols =
        (hasBaseStatusId ? "v.id, i.EquipInfo_BaseStatusId" : "v.id, NULL")
            + ", " + tabCol + ", v.slot_index, v.equipped";
    StringBuilder sql =
        new StringBuilder(
            "SELECT "
                + selectCols
                + " FROM character_inventory v "
                + "JOIN ItemInfo i ON i.row_id = v.item_row_id AND i.Id = v.item_id "
                + "WHERE v.character_id = ? ");
    if (hasTab) {
      sql.append("AND v.tab = ? ");
    }
    sql.append(
        "AND v.slot_index = ? AND v.slot_index >= 0 "
            + "AND v.equipped = 0 AND v.stack_count = 1 "
            + "AND i.InventoryTab = 'EQUIPMENT_TAB' "
            + "AND COALESCE(i.EquipInfo_EquipPart, '') <> '' ");
    if (hasExpire) {
      sql.append(
          "AND (COALESCE(v.expire_time, '') = '' OR julianday(v.expire_time) > julianday('now')) ");
    }
    sql.append("LIMIT 2");
    try (PreparedStatement query = conn.prepareStatement(sql.toString())) {
      query.setInt(1, characterId);
      if (hasTab) {
        query.setInt(2, tab);
        query.setInt(3, slot);
      } else {
        query.setInt(2, slot);
      }
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target equipment not owned by character");
        }
        long instanceId = rows.getLong(1);
        String baseStatusGroupId = rows.getString(2);
        int resolvedTab = rows.getInt(3);
        int resolvedSlot = rows.getInt(4);
        boolean equipped = rows.getInt(5) != 0;
        if (rows.next()) {
          throw new BusinessRejectionException("Ambiguous target equipment slot");
        }
        if (baseStatusGroupId == null || baseStatusGroupId.isBlank()) {
          throw new BusinessRejectionException(
              "Target equipment has no configured EquipInfo_BaseStatusId");
        }
        return new OwnedEquipment(
            instanceId, baseStatusGroupId.trim(), resolvedTab, resolvedSlot, equipped);
      }
    }
  }

  private static boolean hasItemInfoBaseStatusColumn(Connection conn) throws SQLException {
    try (Statement statement = conn.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(ItemInfo)")) {
      while (rows.next()) {
        if ("EquipInfo_BaseStatusId".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  static String resolveStoneItemIdAtSlot(
      Connection conn, int characterId, long targetInstanceId, int stoneTab, int stoneSlot)
      throws SQLException {
    boolean hasTab = StockLedgerRows.hasColumn(conn, "character_inventory", "tab");
    boolean hasExpire = StockLedgerRows.hasColumn(conn, "character_inventory", "expire_time");
    StringBuilder sql =
        new StringBuilder("SELECT id, item_id FROM character_inventory WHERE character_id = ? ");
    if (hasTab) {
      sql.append("AND tab = ? ");
    }
    sql.append("AND slot_index = ? AND slot_index >= 0 AND equipped = 0 AND stack_count > 0");
    if (hasExpire) {
      sql.append(UNEXPIRED_CLAUSE);
    }
    sql.append(" LIMIT 2");
    try (PreparedStatement query = conn.prepareStatement(sql.toString())) {
      query.setInt(1, characterId);
      if (hasTab) {
        query.setInt(2, stoneTab);
        query.setInt(3, stoneSlot);
      } else {
        query.setInt(2, stoneSlot);
      }
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Override stone slot empty");
        }
        long stoneId = rows.getLong(1);
        String itemId = rows.getString(2);
        if (rows.next() || stoneId == targetInstanceId || itemId == null || itemId.isBlank()) {
          throw new BusinessRejectionException("Invalid override stone slot");
        }
        return itemId;
      }
    }
  }

  static boolean deductGold(Connection conn, int characterId, long goldCost) throws SQLException {
    if (goldCost <= 0L) {
      return false;
    }
    StockLedgerRows.adjustCharacterWallet(conn, characterId, -goldCost, 0L);
    return true;
  }

  static List<P12StockSaveBridge.InventorySlotSync> consumeStoneAtSlot(
      Connection conn,
      int characterId,
      long targetInstanceId,
      int stoneTab,
      int stoneSlot,
      String stoneItemId,
      int needed)
      throws SQLException {
    if (needed <= 0) {
      throw new BusinessRejectionException("Invalid override stone count");
    }
    boolean hasTab = StockLedgerRows.hasColumn(conn, "character_inventory", "tab");
    boolean hasExpire = StockLedgerRows.hasColumn(conn, "character_inventory", "expire_time");
    StringBuilder sql =
        new StringBuilder(
            hasTab
                ? "SELECT id, stack_count, tab, slot_index FROM character_inventory WHERE character_id = ? AND tab = ? "
                : "SELECT id, stack_count, 0, slot_index FROM character_inventory WHERE character_id = ? ");
    sql.append(
        "AND slot_index = ? AND slot_index >= 0 AND item_id = ? AND equipped = 0 AND stack_count > 0");
    if (hasExpire) {
      sql.append(UNEXPIRED_CLAUSE);
    }
    sql.append(" LIMIT 2");
    try (PreparedStatement query = conn.prepareStatement(sql.toString())) {
      query.setInt(1, characterId);
      int idx = 2;
      if (hasTab) {
        query.setInt(idx++, stoneTab);
      }
      query.setInt(idx++, stoneSlot);
      query.setString(idx, stoneItemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Override stone missing");
        }
        long rowId = rows.getLong(1);
        int stack = rows.getInt(2);
        int resolvedTab = rows.getInt(3);
        int resolvedSlot = rows.getInt(4);
        if (rows.next() || rowId == targetInstanceId || stack < needed) {
          throw new BusinessRejectionException("Insufficient override stone stack");
        }
        deductInventoryStack(conn, characterId, rowId, stack, needed, hasExpire);
        return List.of(new P12StockSaveBridge.InventorySlotSync(resolvedTab, resolvedSlot, 0));
      }
    }
  }

  static List<P12StockSaveBridge.InventorySlotSync> consumeMaterialById(
      Connection conn, int characterId, long excludeInstanceId, String itemId, int needed)
      throws SQLException {
    if (needed <= 0) {
      return List.of();
    }
    if (itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Missing configured material item ID");
    }
    boolean hasExpire = StockLedgerRows.hasColumn(conn, "character_inventory", "expire_time");
    List<StackRow> stacks = loadMaterialStacks(conn, characterId, excludeInstanceId, itemId, hasExpire);
    Set<P12StockSaveBridge.InventorySlotSync> synced = new LinkedHashSet<>();
    int remaining = needed;
    for (StackRow stack : stacks) {
      if (remaining <= 0) {
        break;
      }
      int take = Math.min(remaining, stack.stackCount());
      deductInventoryStack(conn, characterId, stack.id(), stack.stackCount(), take, hasExpire);
      synced.add(new P12StockSaveBridge.InventorySlotSync(stack.tab(), stack.slotIndex(), 0));
      remaining -= take;
    }
    if (remaining > 0) {
      throw new BusinessRejectionException("Insufficient material: " + itemId);
    }
    return List.copyOf(synced);
  }

  private static List<StackRow> loadMaterialStacks(
      Connection conn, int characterId, long excludeInstanceId, String itemId, boolean hasExpire)
      throws SQLException {
    boolean hasTab = StockLedgerRows.hasColumn(conn, "character_inventory", "tab");
    StringBuilder sql =
        new StringBuilder(
            hasTab
                ? "SELECT id, stack_count, tab, slot_index FROM character_inventory "
                : "SELECT id, stack_count, 0, slot_index FROM character_inventory ");
    sql.append(
        "WHERE character_id = ? AND item_id = ? AND equipped = 0 "
            + "AND stack_count > 0 AND slot_index >= 0 AND id <> ?");
    if (hasExpire) {
      sql.append(UNEXPIRED_CLAUSE);
    }
    sql.append(" ORDER BY id ASC");
    List<StackRow> stacks = new ArrayList<>();
    try (PreparedStatement query = conn.prepareStatement(sql.toString())) {
      query.setInt(1, characterId);
      query.setString(2, itemId);
      query.setLong(3, excludeInstanceId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          stacks.add(new StackRow(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getInt(4)));
        }
      }
    }
    return stacks;
  }

  private static void deductInventoryStack(
      Connection conn, int characterId, long rowId, int currentStack, int take, boolean hasExpire)
      throws SQLException {
    StringBuilder updateSql =
        new StringBuilder(
            "UPDATE character_inventory SET stack_count = stack_count - ? "
                + "WHERE id = ? AND character_id = ? AND equipped = 0 "
                + "AND slot_index >= 0 AND stack_count > 0 AND stack_count >= ?");
    if (hasExpire) {
      updateSql.append(UNEXPIRED_CLAUSE);
    }
    try (PreparedStatement update = conn.prepareStatement(updateSql.toString())) {
      update.setInt(1, take);
      update.setLong(2, rowId);
      update.setInt(3, characterId);
      update.setInt(4, take);
      if (update.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent material consumption detected");
      }
    }
    if (currentStack == take) {
      StringBuilder deleteSql =
          new StringBuilder(
              "DELETE FROM character_inventory "
                  + "WHERE id = ? AND character_id = ? AND equipped = 0 "
                  + "AND slot_index >= 0 AND stack_count = 0");
      if (hasExpire) {
        deleteSql.append(UNEXPIRED_CLAUSE);
      }
      try (PreparedStatement delete = conn.prepareStatement(deleteSql.toString())) {
        delete.setLong(1, rowId);
        delete.setInt(2, characterId);
        delete.executeUpdate();
      }
    }
  }

  static BaseStatusState loadState(Connection conn, int characterId, long instanceId)
      throws SQLException {
    String sql =
        "SELECT base_status_id, current_value, increase_steps, override_count, block_expiration_ms "
            + "FROM p12_base_status_state WHERE character_id = ? AND instance_id = ?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setLong(2, instanceId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new BaseStatusState(
            rows.getString(1), rows.getFloat(2), rows.getInt(3), rows.getInt(4), rows.getLong(5));
      }
    }
  }

  static void upsertState(
      Connection conn,
      int characterId,
      long instanceId,
      String statusId,
      float value,
      int increaseSteps,
      int overrideCount,
      long blockExpirationMs,
      long nowMs)
      throws SQLException {
    String sql =
        "INSERT INTO p12_base_status_state "
            + "(character_id, instance_id, base_status_id, current_value, "
            + "increase_steps, override_count, block_expiration_ms, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, instance_id) DO UPDATE SET "
            + "base_status_id = excluded.base_status_id, "
            + "current_value = excluded.current_value, "
            + "increase_steps = excluded.increase_steps, "
            + "override_count = excluded.override_count, "
            + "block_expiration_ms = excluded.block_expiration_ms, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, instanceId);
      stmt.setString(3, statusId);
      stmt.setDouble(4, value);
      stmt.setInt(5, increaseSteps);
      stmt.setInt(6, overrideCount);
      stmt.setLong(7, blockExpirationMs);
      stmt.setLong(8, nowMs);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Base status state upsert failed");
      }
    }
  }

  static void syncInstanceStatus(
      Connection conn, long instanceId, String statusKey, float value) throws SQLException {
    try (PreparedStatement deleteOld =
        conn.prepareStatement(
            "DELETE FROM equipment_instance_status "
                + "WHERE instance_id = ? AND kind = 'STATUS' AND source = ?")) {
      deleteOld.setLong(1, instanceId);
      deleteOld.setString(2, STATUS_SOURCE);
      deleteOld.executeUpdate();
    }
    try (PreparedStatement checkConflict =
        conn.prepareStatement(
            "SELECT source FROM equipment_instance_status "
                + "WHERE instance_id = ? AND kind = 'STATUS' AND status_key = ? LIMIT 1")) {
      checkConflict.setLong(1, instanceId);
      checkConflict.setString(2, statusKey);
      try (ResultSet rows = checkConflict.executeQuery()) {
        if (rows.next()) {
          throw new BusinessRejectionException(
              "Status key occupied by another subsystem: " + rows.getString(1));
        }
      }
    }
    try (PreparedStatement insert =
        conn.prepareStatement(
            "INSERT INTO equipment_instance_status "
                + "(instance_id, kind, status_key, value, source) VALUES (?, 'STATUS', ?, ?, ?)")) {
      insert.setLong(1, instanceId);
      insert.setString(2, statusKey);
      insert.setDouble(3, value);
      insert.setString(4, STATUS_SOURCE);
      if (insert.executeUpdate() != 1) {
        throw new BusinessRejectionException("Failed to persist resolved STATUS row");
      }
    }
  }
}
