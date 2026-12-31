/* 【模块职责】提供星纹刻印(0x1BF1/0xD7DA)目标装备严格白名单与永久可见材料扫描/原子扣减零冲突守卫胶囊。
 * 【上游入口与下游输出】供 StarEngraveService 4 处核心方法单行接线与红队靶场复测复用；校验失败统一抛出 BusinessRejectionException。
 * 【线程模型与不变量】无共享可变状态，仅在调用方数据库事务内执行；放行 tab=0 合法已穿戴/背包装备，材料强约束 tab>=0、slot_index>=0、equipped=0、非印记槽、永久有效。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更目标或材料谓词后运行 L065_StarEngraveBypassFuzzTest 与 StarEngraveServiceRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.StarEngraveRuleCatalog;

/**
 * 零冲突星刻目标白名单与永久可见材料守卫胶囊（L065）。
 *
 * <p>同时封堵 F2 实弹探针证实的两类高危绕过：
 * <ol>
 *   <li>目标装备宽松 {@code OR} 绕过：收紧为 {@code tab = 0}、排除 {@code p8_imprinting_slot}，并对目录表
 *       {@code ItemInfo} 执行 {@code InventoryTab = 'EQUIPMENT_TAB' AND EquipInfo_EquipPart <> ''} 严格 {@code AND} 校验；</li>
 *   <li>材料扫描与扣减缺口：强制 {@code tab >= 0}、{@code slot_index >= 0}、{@code equipped = 0}、排除
 *       {@code p8_imprinting_slot} 以及 {@code COALESCE(trim(expire_time), '') = ''} 永久性约束。</li>
 * </ol>
 */
public final class L065_StarEngraveMaterialAndTargetGuard {
  public static final int EQUIPMENT_TAB_INDEX = 0;
  public static final String EQUIPMENT_INVENTORY_TAB = "EQUIPMENT_TAB";

  private static final String IMPRINTING_SLOT_TABLE = "p8_imprinting_slot";
  private static final String UNEXPIRED_TARGET_SQL =
      " AND (expire_time IS NULL OR trim(expire_time) = '' OR datetime(expire_time) > datetime('now'))";
  private static final String PERMANENT_MATERIAL_SQL = " AND COALESCE(trim(expire_time), '') = ''";
  private static final String NOT_IMPRINTING_BOUND_SQL =
      " AND NOT EXISTS (SELECT 1 FROM p8_imprinting_slot p"
          + " WHERE p.character_id = character_inventory.character_id"
          + " AND p.instance_id = character_inventory.id)";

  private L065_StarEngraveMaterialAndTargetGuard() {}

  /** 合法可消耗的永久可见材料行快照。 */
  public record MaterialRow(long rowId, int tab, int slotIndex, int stackCount) {}

  /** 纯元数据校验：目标行必须位于装备页签且目录表同时满足 EQUIPMENT_TAB 与非空 EquipInfo_EquipPart。 */
  public static boolean isStrictEquipmentRow(int tab, String inventoryTab, String equipPart) {
    if (tab != EQUIPMENT_TAB_INDEX) {
      return false;
    }
    if (inventoryTab == null || !EQUIPMENT_INVENTORY_TAB.equals(inventoryTab.trim())) {
      return false;
    }
    return equipPart != null && !equipPart.isBlank();
  }

  /** 纯元数据校验：材料行必须可见、未穿戴、非负页签与槽位、非印记槽绑定且无限时。 */
  public static boolean isSafeMaterialRow(
      int tab,
      int slotIndex,
      int equipped,
      int stackCount,
      String expireTime,
      boolean boundInImprintingSlot) {
    if (tab < 0 || slotIndex < 0 || equipped != 0 || stackCount <= 0) {
      return false;
    }
    if (boundInImprintingSlot) {
      return false;
    }
    return expireTime == null || expireTime.isBlank();
  }

  /**
   * 对应 {@code StarEngraveService.assertOwnsItemInTx} 的单行替换守卫。
   *
   * <p>继续放行已穿戴战斗装备（{@code tab=0, equipped=1}）与背包战斗装备（{@code tab=0, equipped=0}），
   * 同时拒绝已穿戴时装（{@code tab=4}）、已穿戴宠物（{@code tab=3}）及印记槽绑定物品。
   */
  public static String assertOwnsStrictEquipmentInTx(
      Connection conn, int characterId, long itemRowId) throws SQLException {
    if (conn == null || characterId <= 0 || itemRowId <= 0L) {
      throw new BusinessRejectionException("Invalid StarEngrave target guard arguments");
    }
    String sql =
        "SELECT item_id FROM character_inventory "
            + "WHERE id = ? AND character_id = ? AND stack_count = 1"
            + targetTabClause(conn)
            + imprintingExclusionClause(conn)
            + targetUnexpiredClause(conn)
            + " LIMIT 1";
    String itemId = queryOwnedItemId(conn, sql, itemRowId, characterId);
    if (itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Target item id is blank");
    }
    assertStrictEquipmentInItemInfo(conn, itemId);
    return itemId;
  }

  /**
   * 对应 {@code StarEngraveService.assertEquipmentInItemInfo} 的单行替换守卫。
   *
   * <p>与 {@code JewelSocketSchema.verifyEquipmentCatalogIfPresent} 对齐，执行严格 {@code AND} 目录白名单校验。
   */
  public static void assertStrictEquipmentInItemInfo(Connection conn, String itemId)
      throws SQLException {
    if (conn == null || itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Target item id is blank");
    }
    if (!TradeModels.tableExists(conn, "ItemInfo")) {
      return;
    }
    String predicate = buildStrictCatalogPredicate(conn);
    if (predicate == null) {
      return;
    }
    String sql = "SELECT 1 FROM ItemInfo WHERE Id = ? AND " + predicate + " LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target item is not strict equipment: " + itemId);
        }
      }
    }
  }

  /**
   * 对应 {@code StarEngraveService.findMaterialRowsInTx} 的单行替换安全扫描器。
   *
   * <p>仅选取 {@code tab >= 0}、{@code slot_index >= 0}、{@code equipped = 0}、非印记槽且永久有效的背包材料。
   */
  public static List<MaterialRow> findSafeMaterialRowsInTx(
      Connection conn, int characterId, long targetItemRowId, String itemId) throws SQLException {
    if (conn == null || characterId <= 0 || itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Invalid StarEngrave material scan arguments");
    }
    String tabExpr = TradeModels.columnExists(conn, "character_inventory", "tab") ? "tab" : "0";
    String sql =
        "SELECT id, "
            + tabExpr
            + ", slot_index, stack_count FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND id <> ? AND stack_count > 0"
            + safeMaterialWhereClause(conn)
            + " ORDER BY slot_index ASC, id ASC";
    List<MaterialRow> result = new ArrayList<>();
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setString(2, itemId);
      query.setLong(3, targetItemRowId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          result.add(
              new MaterialRow(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getInt(4)));
        }
      }
    }
    return result;
  }

  /**
   * 对应 {@code StarEngraveService.deductMaterialRowInTx} 的单行替换原子扣减执行器。
   *
   * <p>在 UPDATE/DELETE 的 WHERE 子句中复核全部安全谓词（{@code equipped = 0}、{@code slot_index >= 0}、
   * {@code tab >= 0}、非印记槽、永久有效），防止并发变造或直接传参越权消耗。
   */
  public static void deductSafeMaterialRowInTx(
      Connection conn, int characterId, long rowId, int currentStack, int take) throws SQLException {
    if (conn == null || characterId <= 0 || rowId <= 0L || take <= 0 || currentStack < take) {
      throw new BusinessRejectionException("Invalid StarEngrave material deduction arguments");
    }
    String safeFilter = safeMaterialWhereClause(conn);
    if (take < currentStack) {
      executeSafePartialDeduct(conn, characterId, rowId, take, safeFilter);
      return;
    }
    executeSafeFullDelete(conn, characterId, rowId, take, safeFilter);
  }

  /** 组合执行材料安全扫描与原子扣减，任一材料不足时抛出 {@link BusinessRejectionException} 触发整事务回滚。 */
  public static List<P12StockSaveBridge.InventorySlotSync> consumeSafeMaterialsInTx(
      Connection conn,
      int characterId,
      long targetItemRowId,
      List<StarEngraveRuleCatalog.MaterialCost> materials)
      throws SQLException {
    if (materials == null || materials.isEmpty()) {
      return List.of();
    }
    Set<P12StockSaveBridge.InventorySlotSync> synced = new LinkedHashSet<>();
    for (StarEngraveRuleCatalog.MaterialCost cost : materials) {
      consumeSingleSafeMaterialInTx(
          conn, characterId, targetItemRowId, cost.itemId(), cost.count(), synced);
    }
    return List.copyOf(synced);
  }

  private static void consumeSingleSafeMaterialInTx(
      Connection conn,
      int characterId,
      long targetItemRowId,
      String itemId,
      int requiredCount,
      Set<P12StockSaveBridge.InventorySlotSync> synced)
      throws SQLException {
    List<MaterialRow> rows = findSafeMaterialRowsInTx(conn, characterId, targetItemRowId, itemId);
    int remaining = requiredCount;
    for (MaterialRow row : rows) {
      if (remaining <= 0) {
        break;
      }
      int take = Math.min(remaining, row.stackCount());
      deductSafeMaterialRowInTx(conn, characterId, row.rowId(), row.stackCount(), take);
      synced.add(new P12StockSaveBridge.InventorySlotSync(row.tab(), row.slotIndex(), 0));
      remaining -= take;
    }
    if (remaining > 0) {
      throw new BusinessRejectionException("Insufficient permanent visible material: " + itemId);
    }
  }

  private static void executeSafePartialDeduct(
      Connection conn, int characterId, long rowId, int take, String safeFilter)
      throws SQLException {
    String sql =
        "UPDATE character_inventory SET stack_count = stack_count - ? "
            + "WHERE id = ? AND character_id = ? AND stack_count >= ?"
            + safeFilter;
    try (PreparedStatement update = conn.prepareStatement(sql)) {
      update.setInt(1, take);
      update.setLong(2, rowId);
      update.setInt(3, characterId);
      update.setInt(4, take);
      if (update.executeUpdate() != 1) {
        throw new BusinessRejectionException("Unsafe or concurrent material update rejected");
      }
    }
  }

  private static void executeSafeFullDelete(
      Connection conn, int characterId, long rowId, int take, String safeFilter)
      throws SQLException {
    String sql =
        "DELETE FROM character_inventory "
            + "WHERE id = ? AND character_id = ? AND stack_count = ?"
            + safeFilter;
    try (PreparedStatement delete = conn.prepareStatement(sql)) {
      delete.setLong(1, rowId);
      delete.setInt(2, characterId);
      delete.setInt(3, take);
      if (delete.executeUpdate() != 1) {
        throw new BusinessRejectionException("Unsafe or concurrent material delete rejected");
      }
    }
  }

  private static String queryOwnedItemId(
      Connection conn, String sql, long itemRowId, int characterId) throws SQLException {
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, itemRowId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target item not eligible for StarEngrave");
        }
        return rows.getString(1);
      }
    }
  }

  private static String targetTabClause(Connection conn) throws SQLException {
    return TradeModels.columnExists(conn, "character_inventory", "tab") ? " AND tab = 0" : "";
  }

  private static String targetUnexpiredClause(Connection conn) throws SQLException {
    return TradeModels.columnExists(conn, "character_inventory", "expire_time")
        ? UNEXPIRED_TARGET_SQL
        : "";
  }

  private static String imprintingExclusionClause(Connection conn) throws SQLException {
    return TradeModels.tableExists(conn, IMPRINTING_SLOT_TABLE) ? NOT_IMPRINTING_BOUND_SQL : "";
  }

  private static String safeMaterialWhereClause(Connection conn) throws SQLException {
    StringBuilder clause = new StringBuilder(" AND equipped = 0 AND slot_index >= 0");
    if (TradeModels.columnExists(conn, "character_inventory", "tab")) {
      clause.append(" AND tab >= 0");
    }
    if (TradeModels.tableExists(conn, IMPRINTING_SLOT_TABLE)) {
      clause.append(NOT_IMPRINTING_BOUND_SQL);
    }
    if (TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
      clause.append(PERMANENT_MATERIAL_SQL);
    }
    return clause.toString();
  }

  private static String buildStrictCatalogPredicate(Connection conn) throws SQLException {
    boolean hasTab = TradeModels.columnExists(conn, "ItemInfo", "InventoryTab");
    boolean hasEquipPart = TradeModels.columnExists(conn, "ItemInfo", "EquipInfo_EquipPart");
    if (hasTab && hasEquipPart) {
      return "InventoryTab = 'EQUIPMENT_TAB' AND COALESCE(trim(EquipInfo_EquipPart), '') <> ''";
    }
    if (hasTab) {
      return "InventoryTab = 'EQUIPMENT_TAB'";
    }
    if (hasEquipPart) {
      return "COALESCE(trim(EquipInfo_EquipPart), '') <> ''";
    }
    return null;
  }
}
