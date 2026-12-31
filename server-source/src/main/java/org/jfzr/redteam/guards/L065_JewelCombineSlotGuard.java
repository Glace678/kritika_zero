// 【模块职责】封装 L065 宝石合成合法槽位堆叠、目录最大堆叠解析与打孔/升孔材料永久性守卫。
// 【上游入口与下游输出】供 JewelSocketSchema.tryStackExistingJewelInTx 与 JewelSocketService.consumeOptionalMaterial 单行接线。
// 【线程模型与不变量】无状态纯静态方法，运行在调用方 SQLite 事务内；严格保证 slot_index >= 0、排除 p8_imprinting_slot 且拒收限时材料。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整堆叠或永久性规则后须运行 L065_JewelCombineSlotFuzzTest 与 JewelSocketServiceRegression。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.Optional;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;

public final class L065_JewelCombineSlotGuard {
  public static final int DEFAULT_FALLBACK_MAX_STACK = 999;
  public static final int MAX_ALLOWED_STACK_CEILING = 9999;

  private static final String TABLE_INVENTORY = "character_inventory";
  private static final String TABLE_ITEM_INFO = "ItemInfo";
  private static final String TABLE_IMPRINTING_SLOT = "p8_imprinting_slot";
  private static final String IMPRINTING_NOT_BOUND_CLAUSE =
      "AND NOT EXISTS (SELECT 1 FROM p8_imprinting_slot p "
          + "WHERE p.character_id = character_inventory.character_id "
          + "AND p.instance_id = character_inventory.id) ";

  public record StackTarget(long rowId, int slotIndex, int currentStack, int maxStack) {}

  private L065_JewelCombineSlotGuard() {}

  public static int resolveMaxStackCount(Connection conn, String itemId) throws SQLException {
    requireConnection(conn);
    if (itemId == null || itemId.isBlank()) {
      return 1;
    }
    if (!TradeModels.tableExists(conn, TABLE_ITEM_INFO)
        || !TradeModels.columnExists(conn, TABLE_ITEM_INFO, "MaxStackCount")) {
      return DEFAULT_FALLBACK_MAX_STACK;
    }
    String sql = "SELECT MaxStackCount FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return DEFAULT_FALLBACK_MAX_STACK;
        }
        return parseCatalogMaxStack(rows.getString(1));
      }
    }
  }

  public static Optional<StackTarget> findSafeStackTarget(
      Connection conn, int characterId, String itemId, int count, int targetTab, boolean hasTab)
      throws SQLException {
    requireConnection(conn);
    if (characterId <= 0 || itemId == null || itemId.isBlank() || count <= 0) {
      return Optional.empty();
    }
    int maxStack = resolveMaxStackCount(conn, itemId);
    int maxExistingStack = maxStack - count;
    if (maxExistingStack < 1) {
      return Optional.empty();
    }
    boolean hasExpire = TradeModels.columnExists(conn, TABLE_INVENTORY, "expire_time");
    boolean hasImprinting = TradeModels.tableExists(conn, TABLE_IMPRINTING_SLOT);
    String sql = buildSelectSafeTargetSql(hasTab, hasExpire, hasImprinting);
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      int idx = 1;
      query.setInt(idx++, characterId);
      if (hasTab) {
        query.setInt(idx++, targetTab);
      }
      query.setString(idx++, itemId);
      query.setInt(idx, maxExistingStack);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        return Optional.of(new StackTarget(
            rows.getLong(1), rows.getInt(2), rows.getInt(3), maxStack));
      }
    }
  }

  public static InventorySlotSync tryStackExistingJewelInTx(
      Connection conn, int characterId, String itemId, int count, int targetTab, boolean hasTab)
      throws SQLException {
    Optional<StackTarget> found =
        findSafeStackTarget(conn, characterId, itemId, count, targetTab, hasTab);
    if (found.isEmpty()) {
      return null;
    }
    StackTarget target = found.get();
    if (target.rowId() <= 0L || target.slotIndex() < 0) {
      return null;
    }
    boolean hasExpire = TradeModels.columnExists(conn, TABLE_INVENTORY, "expire_time");
    boolean hasImprinting = TradeModels.tableExists(conn, TABLE_IMPRINTING_SLOT);
    int maxExistingStack = target.maxStack() - count;
    String updateSql = buildUpdateSafeTargetSql(hasTab, hasExpire, hasImprinting);
    try (PreparedStatement update = conn.prepareStatement(updateSql)) {
      int idx = 1;
      update.setInt(idx++, count);
      update.setLong(idx++, target.rowId());
      update.setInt(idx++, characterId);
      if (hasTab) {
        update.setInt(idx++, targetTab);
      }
      update.setInt(idx, maxExistingStack);
      if (update.executeUpdate() != 1) {
        return null;
      }
      int effectiveTab = hasTab ? targetTab : 0;
      return new InventorySlotSync(effectiveTab, target.slotIndex(), count);
    }
  }

  public static void assertSocketMaterialPermanent(String expireTime) {
    if (expireTime != null && !expireTime.isBlank()) {
      throw new BusinessRejectionException("Time-limited socket material is not permitted");
    }
  }

  public static void assertSocketMaterialSlotPermanent(
      Connection conn, int characterId, int matTab, int matSlot) throws SQLException {
    if (conn == null || characterId <= 0 || matTab < 0 || matSlot < 0) {
      throw new BusinessRejectionException("Invalid inventory slot for permanent socket material");
    }
    boolean hasExpire = TradeModels.columnExists(conn, TABLE_INVENTORY, "expire_time");
    boolean hasTab = TradeModels.columnExists(conn, TABLE_INVENTORY, "tab");
    boolean hasImprinting = TradeModels.tableExists(conn, TABLE_IMPRINTING_SLOT);
    String sql = buildMaterialInspectSql(hasTab, hasExpire);
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      int idx = 1;
      query.setInt(idx++, characterId);
      if (hasTab) {
        query.setInt(idx++, matTab);
      }
      query.setInt(idx, matSlot);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          long rowId = rows.getLong(1);
          assertSocketMaterialPermanent(rows.getString(2));
          if (hasImprinting && isBoundInImprintingSlot(conn, characterId, rowId)) {
            throw new BusinessRejectionException("Imprinting-bound item cannot be consumed as socket material");
          }
        }
      }
    }
  }

  public static boolean hasNegativeSlotSync(Collection<InventorySlotSync> syncedSlots) {
    if (syncedSlots == null || syncedSlots.isEmpty()) {
      return false;
    }
    for (InventorySlotSync sync : syncedSlots) {
      if (sync != null && sync.slot() < 0) {
        return true;
      }
    }
    return false;
  }

  private static String buildSelectSafeTargetSql(
      boolean hasTab, boolean hasExpire, boolean hasImprinting) {
    String tabFilter = hasTab ? "AND tab = ? " : "";
    String expireFilter = hasExpire ? "AND COALESCE(expire_time, '') = '' " : "";
    String imprintFilter = hasImprinting ? IMPRINTING_NOT_BOUND_CLAUSE : "";
    return "SELECT id, slot_index, stack_count FROM character_inventory "
        + "WHERE character_id = ? " + tabFilter
        + "AND item_id = ? AND equipped = 0 AND slot_index >= 0 "
        + expireFilter + imprintFilter
        + "AND stack_count >= 1 AND stack_count <= ? "
        + "ORDER BY slot_index ASC, id ASC LIMIT 1";
  }

  private static String buildUpdateSafeTargetSql(
      boolean hasTab, boolean hasExpire, boolean hasImprinting) {
    String tabFilter = hasTab ? "AND tab = ? " : "";
    String expireFilter = hasExpire ? "AND COALESCE(expire_time, '') = '' " : "";
    String imprintFilter = hasImprinting ? IMPRINTING_NOT_BOUND_CLAUSE : "";
    return "UPDATE character_inventory SET stack_count = stack_count + ? "
        + "WHERE id = ? AND character_id = ? " + tabFilter
        + "AND equipped = 0 AND slot_index >= 0 "
        + expireFilter + imprintFilter
        + "AND stack_count >= 1 AND stack_count <= ?";
  }

  private static String buildMaterialInspectSql(boolean hasTab, boolean hasExpire) {
    String expireCol = hasExpire ? "expire_time" : "NULL";
    String tabFilter = hasTab ? "AND tab = ? " : "";
    return "SELECT id, " + expireCol + " FROM character_inventory "
        + "WHERE character_id = ? " + tabFilter
        + "AND slot_index = ? AND slot_index >= 0 AND equipped = 0 LIMIT 2";
  }

  private static boolean isBoundInImprintingSlot(
      Connection conn, int characterId, long instanceId) throws SQLException {
    String sql = "SELECT 1 FROM p8_imprinting_slot WHERE character_id = ? AND instance_id = ? LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setLong(2, instanceId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int parseCatalogMaxStack(String raw) {
    if (raw == null || raw.isBlank()) {
      return 1;
    }
    try {
      int parsed = Integer.parseInt(raw.trim());
      if (parsed < 1) {
        return 1;
      }
      return Math.min(parsed, MAX_ALLOWED_STACK_CEILING);
    } catch (NumberFormatException invalid) {
      return 1;
    }
  }

  private static void requireConnection(Connection conn) {
    if (conn == null) {
      throw new IllegalArgumentException("SQLite connection must not be null");
    }
  }
}
