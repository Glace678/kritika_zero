/* 【模块职责】提供星纹刻印(0x1BF1/0xD7DA)严格 AND 装备资格守卫胶囊，拒绝非装备页签与无部位目录项。
 * 【上游入口与下游输出】供 StarEngraveService 事务校验接线与红队靶场单测复用；失败抛出 BusinessRejectionException。
 * 【线程模型与不变量】无共享可变状态，仅在调用方数据库事务内只读校验；严格要求 tab==0 且 EQUIPMENT_TAB 与非空 EquipInfo_EquipPart 同时成立。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更判定谓词后运行 JewelImprintCraftFuzzTest 与 StarEngraveServiceRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

/**
 * 零冲突星刻装备资格守卫胶囊（L065）。
 *
 * <p>与 {@code JewelSocketSchema.verifyEquipmentCatalogIfPresent()} 基线对齐，强制采用严格 {@code AND}
 * 校验：背包行必须位于装备页签（{@code tab == 0}），且目录表 {@code ItemInfo} 必须同时满足
 * {@code InventoryTab = 'EQUIPMENT_TAB'} 与非空 {@code EquipInfo_EquipPart}。
 */
public final class L065_StarEngraveEquipmentGuard {
  public static final int EQUIPMENT_TAB_INDEX = 0;
  public static final String EQUIPMENT_INVENTORY_TAB = "EQUIPMENT_TAB";

  private static final String UNEXPIRED_SQL =
      " AND (expire_time IS NULL OR trim(expire_time) = '' OR datetime(expire_time) > datetime('now'))";

  private L065_StarEngraveEquipmentGuard() {}

  /** 判断单行物品元数据是否满足严格星刻装备资格（tab==0 且 EQUIPMENT_TAB 且非空 EquipInfo_EquipPart）。 */
  public static boolean isStrictEquipmentRow(int tab, String inventoryTab, String equipPart) {
    if (tab != EQUIPMENT_TAB_INDEX) {
      return false;
    }
    if (inventoryTab == null || !EQUIPMENT_INVENTORY_TAB.equals(inventoryTab.trim())) {
      return false;
    }
    return equipPart != null && !equipPart.isBlank();
  }

  /** 断言单行物品元数据满足严格星刻装备资格，不满足时抛出 {@link BusinessRejectionException}。 */
  public static void assertStrictEquipmentRow(int tab, String inventoryTab, String equipPart) {
    if (!isStrictEquipmentRow(tab, inventoryTab, equipPart)) {
      throw new BusinessRejectionException(
          "Target item is not strict equipment: tab="
              + tab
              + ", inventoryTab="
              + inventoryTab
              + ", equipPart="
              + equipPart);
    }
  }

  /**
   * 在当前事务连接内校验角色持有且未过期的单件装备行，并联动校验 {@code ItemInfo} 目录资格。
   *
   * <p>与现役 {@code StarEngraveService.assertOwnsItemInTx} 的核心差异：将 {@code AND (tab = 0 OR equipped = 1)}
   * 收紧为 {@code AND tab = 0}，从而继续放行已穿戴装备（{@code tab=0, equipped=1}）与背包装备（{@code tab=0, equipped=0}），
   * 同时拒绝已穿戴时装（{@code tab=4}）与已穿戴宠物（{@code tab=3}）。
   */
  public static String assertOwnsStrictEquipmentInTx(
      Connection conn, int characterId, long itemRowId) throws SQLException {
    if (conn == null || characterId <= 0 || itemRowId <= 0L) {
      throw new BusinessRejectionException("Invalid StarEngrave equipment guard arguments");
    }
    String tabClause =
        TradeModels.columnExists(conn, "character_inventory", "tab") ? " AND tab = 0" : "";
    String expireClause =
        TradeModels.columnExists(conn, "character_inventory", "expire_time") ? UNEXPIRED_SQL : "";
    String sql =
        "SELECT item_id FROM character_inventory "
            + "WHERE id = ? AND character_id = ? AND stack_count = 1"
            + tabClause
            + expireClause
            + " LIMIT 1";
    String itemId = queryOwnedItemId(conn, sql, itemRowId, characterId);
    if (itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Target item id is blank");
    }
    assertStrictEquipmentInItemInfo(conn, itemId);
    return itemId;
  }

  /**
   * 校验 {@code ItemInfo} 目录中目标物品是否为合法装备（严格 {@code AND}）。
   *
   * <p>对齐 {@code JewelSocketSchema.java:173-175}：当 {@code InventoryTab} 与 {@code EquipInfo_EquipPart}
   * 同时存在时，必须同时满足 {@code InventoryTab = 'EQUIPMENT_TAB' AND COALESCE(trim(EquipInfo_EquipPart), '') <> ''}。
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
