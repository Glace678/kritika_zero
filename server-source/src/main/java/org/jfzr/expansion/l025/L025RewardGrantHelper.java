// 【模块职责】在 L025 首通领奖事务内执行严格 ItemInfo 入包校验与数量核对。
// 【上游入口与下游输出】L025ChaosFirstClearLedger 在 BEGIN IMMEDIATE 事务内调用；复用 RewardInventory，不管理经验或事务提交。
// 【线程模型与不变量】沿用外层 SQLite 写事务连接，不自行提交；配置缺失、满包或入包数不符时抛 BusinessRejectionException 触发整单回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更入包逻辑后运行 L025ChaosFirstClearLedgerTest 与 StageGradedRewardAtomicityRegression。

package org.jfzr.expansion.l025;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class L025RewardGrantHelper {
  static final String REJECT_INVENTORY_FULL = "INVENTORY_FULL:";
  static final String REJECT_REWARD_MISSING = "REWARD_MISSING:";
  private static final Logger log = LoggerFactory.getLogger(L025RewardGrantHelper.class);

  private L025RewardGrantHelper() {}

  static List<FeatureDb.InventoryChange> grantInventoryItemStrict(
      Connection conn, int characterId, String itemId, int itemCount) throws SQLException {
    if (itemId == null || itemId.isEmpty() || itemCount <= 0) {
      return List.of();
    }
    if (!hasValidItemDefinition(conn, itemId)) {
      log.warn(
          "[l025-chaos] item missing in ItemInfo/inventory_tab_map, rolling back: char={} item={}",
          characterId,
          itemId);
      throw new BusinessRejectionException(
          REJECT_REWARD_MISSING + "Item missing in ItemInfo: " + itemId);
    }
    List<FeatureDb.InventoryChange> changes =
        invokeRewardInventoryGive(conn, characterId, itemId, itemCount);
    int granted = 0;
    for (FeatureDb.InventoryChange change : changes) {
      granted = Math.addExact(granted, change.added());
    }
    if (granted != itemCount) {
      log.warn(
          "[l025-chaos] inventory grant mismatch, rolling back: char={} item={} expected={} actual={}",
          characterId,
          itemId,
          itemCount,
          granted);
      throw new BusinessRejectionException(
          REJECT_INVENTORY_FULL + "Inventory grant mismatch: " + itemId);
    }
    return List.copyOf(changes);
  }

  private static List<FeatureDb.InventoryChange> invokeRewardInventoryGive(
      Connection conn, int characterId, String itemId, int itemCount) throws SQLException {
    try {
      return RewardInventory.give(conn, characterId, itemId, itemCount);
    } catch (RewardInventory.Full full) {
      log.warn("[l025-chaos] inventory full, rolling back: char={} item={}", characterId, itemId);
      throw new BusinessRejectionException(REJECT_INVENTORY_FULL + "Inventory full: " + itemId);
    } catch (IllegalArgumentException invalid) {
      log.warn(
          "[l025-chaos] invalid item grant, rolling back: char={} item={} reason={}",
          characterId,
          itemId,
          invalid.getMessage());
      throw new BusinessRejectionException(REJECT_REWARD_MISSING + "Invalid item: " + itemId);
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new SQLException("Failed to grant L025 chaos first-clear item " + itemId, failure);
    }
  }

  private static boolean hasValidItemDefinition(Connection conn, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")
        || !TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.tableExists(conn, "inventory_tab_map")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab "
            + "AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
