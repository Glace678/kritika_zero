// 【模块职责】严格 fail-closed 校验 0x9ECF 战令轨道奖励道具目录完整性，阻断道具静默丢失与永久领奖占位。
// 【上游入口与下游输出】供 BattlePassRewardService.grantTrackReward(L424) 1 行替换 resolveUsableItems 接入；只读 ItemInfo 与 inventory_tab_map。
// 【线程模型与不变量】无状态纯函数，复用调用方 BEGIN IMMEDIATE 事务连接；空道具映射（纯金币档）直接放行，任一配置道具缺失或为 PENDING 即抛 BusinessRejectionException 触发整笔回滚。
// 【安全修改指南】修改校验规则后执行 build.py 并运行 org.jfzr.redteam.fuzz.L069_BattlePassTrackRewardGuardTest 与 BattlePassRoyalAndReturnRegression。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

/**
 * Red-team fail-closed guard capsule for L069 ({@code 0x9ECF OP_REWARD_BATTLE_PASS} track reward
 * item validation).
 *
 * <p>Replaces the silent-drop behavior of {@code BattlePassRewardService.resolveUsableItems}: when
 * a battle-pass tier configures one or more reward items, both {@code ItemInfo} and {@code
 * inventory_tab_map} must exist and every configured {@code itemId} must resolve to a non-{@code
 * PENDING} tab mapping. Any missing table, missing item, or {@code PENDING} item throws {@link
 * BusinessRejectionException} to roll back {@code claimAtomic} before {@code
 * progression_reward_claim} is written.
 */
public final class L069_BattlePassTrackRewardGuard {
  private static final String USABLE_ITEM_SQL =
      "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab "
          + "AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";

  private L069_BattlePassTrackRewardGuard() {}

  /**
   * Validates that every configured track reward item is deliverable inside the active transaction.
   *
   * <p>Pure-gold tiers ({@code configured == null || configured.isEmpty()}) bypass item catalog
   * lookups and return an empty map so missing {@code ItemInfo}/{@code inventory_tab_map} tables do
   * not block gold-only rewards.
   *
   * @param conn active SQLite transaction connection
   * @param configured configured item-id to quantity map from {@code BattlePassTrackTable}
   * @return unmodifiable ordered map containing all validated items and quantities
   * @throws BusinessRejectionException if any catalog table is missing or any configured item is
   *     invalid, absent, or mapped to {@code PENDING}
   * @throws SQLException if SQLite metadata or catalog queries fail
   */
  public static Map<String, Integer> requireAllUsableItemsInTx(
      Connection conn, Map<String, Integer> configured) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (configured == null || configured.isEmpty()) {
      return Map.of();
    }
    requireCatalogTables(conn);
    Map<String, Integer> usable = new LinkedHashMap<>(configured.size());
    for (Map.Entry<String, Integer> entry : configured.entrySet()) {
      String itemId = requireValidItemId(entry.getKey());
      int quantity = requirePositiveQuantity(itemId, entry.getValue());
      if (!isItemUsable(conn, itemId)) {
        throw new BusinessRejectionException(
            "Battle pass track reward item unavailable or pending: " + itemId);
      }
      usable.put(itemId, quantity);
    }
    return Collections.unmodifiableMap(usable);
  }

  private static void requireCatalogTables(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")) {
      throw new BusinessRejectionException(
          "Battle pass track reward catalog unavailable: missing ItemInfo table");
    }
    if (!TradeModels.tableExists(conn, "inventory_tab_map")) {
      throw new BusinessRejectionException(
          "Battle pass track reward catalog unavailable: missing inventory_tab_map table");
    }
  }

  private static String requireValidItemId(String itemId) {
    if (itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Battle pass track reward itemId must not be blank");
    }
    return itemId;
  }

  private static int requirePositiveQuantity(String itemId, Integer quantity) {
    if (quantity == null || quantity <= 0) {
      throw new BusinessRejectionException(
          "Battle pass track reward quantity must be positive for item: " + itemId);
    }
    return quantity;
  }

  private static boolean isItemUsable(Connection conn, String itemId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(USABLE_ITEM_SQL)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
