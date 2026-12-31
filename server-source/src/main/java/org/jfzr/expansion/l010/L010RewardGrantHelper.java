/* 【模块职责】在 L010 领奖事务内执行活动配置读取、按业务日幂等去重与金币/库存原子发放。
 * 【上游入口与下游输出】仅由同包 L010ExpansionRouter_PR1002 在 runAtomic(true) 事务内调用，返回同步标记。
 * 【线程模型与不变量】所有写入共享上层 SQLite 写事务；去重依赖 p12_event_period_claim 复合主键 INSERT OR IGNORE。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动钱包 CAS 或库存发放后运行 L010OnTimeLifecycleTest 与 build.py。
 */

package org.jfzr.expansion.l010;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12OnTimeAndPeriodEventService.EventRewardConfig;
import org.jfzr.feature.P12StockSaveBridge;

/** Package-private transactional reward claim and delivery helper for L010. */
final class L010RewardGrantHelper {
  private static final String TABLE_REWARD_CFG = "p12_event_reward_config";

  record GrantSync(boolean goldUpdated, List<P12StockSaveBridge.InventorySlotSync> slots) {
    static final GrantSync NONE = new GrantSync(false, List.of());
  }

  private L010RewardGrantHelper() {}

  static EventRewardConfig selectRewardConfig(
      Connection conn, String eventKey, int rewardTier) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_REWARD_CFG)) {
      return null;
    }
    String sql =
        "SELECT item_id, item_count, gold_amount, min_online_seconds "
            + "FROM p12_event_reward_config WHERE event_key = ? AND reward_tier = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, eventKey);
      ps.setInt(2, rewardTier);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new EventRewardConfig(
            eventKey, rewardTier, rs.getString(1), rs.getInt(2), rs.getLong(3), rs.getInt(4));
      }
    }
  }

  static boolean tryInsertClaimRow(
      Connection conn, int characterId, EventRewardConfig reward, String businessDay, long nowMs)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO p12_event_period_claim "
            + "(character_id, event_key, reward_tier, business_day_cst, item_id, item_count, "
            + "gold_amount, claimed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, reward.eventKey());
      ps.setInt(3, reward.rewardTier());
      ps.setString(4, businessDay);
      ps.setString(5, reward.itemId());
      ps.setInt(6, reward.itemCount());
      ps.setLong(7, reward.goldAmount());
      ps.setLong(8, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  static GrantSync deliverRewardInTx(
      Connection conn, int characterId, EventRewardConfig reward) throws SQLException {
    boolean goldUpdated = false;
    if (reward.goldAmount() > 0L && hasStockCharacter(conn, characterId)) {
      adjustGoldCasInTx(conn, characterId, reward.goldAmount());
      goldUpdated = true;
    }
    List<P12StockSaveBridge.InventorySlotSync> slots = deliverItemInTx(conn, characterId, reward);
    return new GrantSync(goldUpdated, slots);
  }

  private static List<P12StockSaveBridge.InventorySlotSync> deliverItemInTx(
      Connection conn, int characterId, EventRewardConfig reward) throws SQLException {
    if (reward.itemCount() <= 0 || reward.itemId().isEmpty() || !hasStockInventory(conn)) {
      return List.of();
    }
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots = new ArrayList<>();
    try {
      for (FeatureDb.InventoryChange change :
          RewardInventory.give(conn, characterId, reward.itemId(), reward.itemCount())) {
        syncedSlots.add(new P12StockSaveBridge.InventorySlotSync(
            change.item().tab(), change.item().slot(), change.added()));
      }
      return List.copyOf(syncedSlots);
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("inventory full for event reward");
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new BusinessRejectionException("event reward grant failed: " + failure.getMessage());
    }
  }

  private static void adjustGoldCasInTx(Connection conn, int characterId, long goldDelta)
      throws SQLException {
    long currentGold = readCharacterGold(conn, characterId);
    long nextGold;
    try {
      nextGold = Math.addExact(currentGold, goldDelta);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("wallet overflow");
    }
    if (nextGold < 0L || nextGold > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("wallet ceiling exceeded");
    }
    String updateSql =
        "UPDATE game_character SET gold = ?, updated_at = datetime('now') "
            + "WHERE id = ? AND gold = ?";
    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
      ps.setLong(1, nextGold);
      ps.setInt(2, characterId);
      ps.setLong(3, currentGold);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("concurrent wallet mutation");
      }
    }
  }

  private static long readCharacterGold(Connection conn, int characterId) throws SQLException {
    String sql =
        "SELECT gold FROM game_character WHERE id = ? AND typeof(gold) = 'integer' "
            + "AND gold BETWEEN 0 AND 2147483647";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("unknown stock character: " + characterId);
        }
        return rs.getLong(1);
      }
    }
  }

  private static boolean hasStockCharacter(Connection conn, int characterId) throws SQLException {
    if (!P12StockSaveBridge.isEnabled()
        || !TradeModels.tableExists(conn, "game_character")
        || !TradeModels.columnExists(conn, "game_character", "gold")) {
      return false;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM game_character WHERE id = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasStockInventory(Connection conn) throws SQLException {
    return P12StockSaveBridge.isEnabled()
        && TradeModels.tableExists(conn, "character_inventory")
        && TradeModels.tableExists(conn, "character_inventory_expansion")
        && TradeModels.tableExists(conn, "InventoryExtendLevelInfo")
        && TradeModels.tableExists(conn, "ItemInfo")
        && TradeModels.tableExists(conn, "inventory_tab_map");
  }
}
