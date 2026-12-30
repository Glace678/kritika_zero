/* 【模块职责】统一封装活动服务调用 RewardInventory 发奖、满包回滚与在线资产同步标记写入。
 * 【上游入口与下游输出】供 P12 活动服务在 runAtomic 事务内外调用，返回 InventorySlotSync 并写 overrides 同步键。
 * 【线程模型与不变量】无状态工具类；发奖不自行提交，RewardInventory.Full 一律转为 BusinessRejectionException 触发整单回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更库存判定或同步键后运行 5 大活动回归与 P12EventDailyLimitProof。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;

final class P12EventRewardBridge {
  private P12EventRewardBridge() {}

  static boolean canGrantRewardItem(Connection connection, int characterId, String itemId)
      throws SQLException {
    if (characterId <= 0 || itemId == null || itemId.isBlank()) {
      return false;
    }
    if (!hasFullRewardSchema(connection)) {
      return false;
    }
    return characterExists(connection, characterId) && hasUsableItemDefinition(connection, itemId);
  }

  static List<InventorySlotSync> grantRewardItemInTx(
      Connection connection,
      int characterId,
      String itemId,
      int quantity,
      Runnable onFull,
      String fullMessage)
      throws SQLException {
    if (quantity <= 0 || !canGrantRewardItem(connection, characterId, itemId)) {
      return List.of();
    }
    try {
      return toAcquiredSlots(RewardInventory.give(connection, characterId, itemId, quantity));
    } catch (RewardInventory.Full full) {
      if (onFull != null) {
        onFull.run();
      }
      throw new BusinessRejectionException(fullMessage);
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new BusinessRejectionException("event reward grant failed: " + failure.getMessage());
    }
  }

  static List<InventorySlotSync> toAcquiredSlots(List<FeatureDb.InventoryChange> changes) {
    if (changes == null || changes.isEmpty()) {
      return List.of();
    }
    List<InventorySlotSync> slots = new ArrayList<>(changes.size());
    for (FeatureDb.InventoryChange change : changes) {
      if (change != null && change.item() != null) {
        slots.add(new InventorySlotSync(change.item().tab(), change.item().slot(), change.added()));
      }
    }
    return List.copyOf(slots);
  }

  static List<InventorySlotSync> toRemovedSlots(List<RewardInventory.Removed> removed) {
    if (removed == null || removed.isEmpty()) {
      return List.of();
    }
    List<InventorySlotSync> slots = new ArrayList<>(removed.size());
    for (RewardInventory.Removed entry : removed) {
      if (entry != null && entry.before() != null) {
        slots.add(new InventorySlotSync(entry.before().tab(), entry.before().slot(), 0));
      }
    }
    return List.copyOf(slots);
  }

  static void markInventorySync(
      Map<String, Object> overrides, List<InventorySlotSync> syncedSlots) {
    if (overrides != null && syncedSlots != null && !syncedSlots.isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, List.copyOf(syncedSlots));
    }
  }

  static void markGoldSync(Map<String, Object> overrides) {
    if (overrides != null) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
  }

  private static boolean hasFullRewardSchema(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "game_character")
        && TradeModels.tableExists(connection, "character_inventory")
        && TradeModels.tableExists(connection, "character_inventory_expansion")
        && TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "inventory_tab_map");
  }

  private static boolean characterExists(Connection connection, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasUsableItemDefinition(Connection connection, String itemId)
      throws SQLException {
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m "
            + "ON m.code = i.InventoryTab AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }
}
