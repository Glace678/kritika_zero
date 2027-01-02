// 【模块职责】解析分级奖励配置表/原版表条目并执行严格 ItemInfo 校验与原子入包。
// 【上游入口与下游输出】StageGradedRewardStore 委派；读 g12_graded_reward_config、GradedRewardInfo、ItemInfo，写 character_inventory。
// 【线程模型与不变量】沿用外层 SQLite 写事务连接；配置物品在 ItemInfo 缺失或满包时抛 BusinessRejectionException 触发整单回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更奖励解析或入包校验后运行 StageGradedRewardAtomicityRegression 与 LoopG12StageRankingEventRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class StageGradedRewardCatalog {
  private static final Logger log = LoggerFactory.getLogger(StageGradedRewardCatalog.class);

  record TierReward(long expGranted, String itemId, int itemCount) {}

  private StageGradedRewardCatalog() {}

  static String normalizeConfigStageId(String rawStageId) {
    if (rawStageId == null || rawStageId.isBlank()) {
      return StageGradedRewardStore.DEFAULT_GRADED_STAGE;
    }
    String trimmed = rawStageId.trim();
    String upper = trimmed.toUpperCase(Locale.ROOT);
    if (StageGradedRewardStore.DEFAULT_GRADED_STAGE.equals(upper)) {
      return StageGradedRewardStore.DEFAULT_GRADED_STAGE;
    }
    if (isMonsterWaveStage(upper)) {
      return null;
    }
    return trimmed;
  }

  static String resolveClaimStageId(Connection conn, String parsedStage, Session session)
      throws SQLException {
    if (!parsedStage.isEmpty()) {
      return resolveStorageStageId(conn, parsedStage);
    }
    String sessionStage = session == null ? null : session.currentStage();
    String resolved = resolveStorageStageId(conn, sessionStage);
    return resolved != null ? resolved : StageGradedRewardStore.DEFAULT_GRADED_STAGE;
  }

  static String resolveStorageStageId(Connection conn, String rawStageId) throws SQLException {
    if (rawStageId == null || rawStageId.isBlank()) {
      return null;
    }
    String trimmed = rawStageId.trim();
    if (StageGradedRewardStore.DEFAULT_GRADED_STAGE.equalsIgnoreCase(trimmed)) {
      return StageGradedRewardStore.DEFAULT_GRADED_STAGE;
    }
    if (hasConfiguredStage(conn, trimmed)) {
      return trimmed;
    }
    return canonicalizeGradedStageId(trimmed);
  }

  static String canonicalizeGradedStageId(String rawStageId) {
    if (rawStageId == null || rawStageId.isBlank()) {
      return null;
    }
    String upper = rawStageId.trim().toUpperCase(Locale.ROOT);
    if (StageGradedRewardStore.DEFAULT_GRADED_STAGE.equals(upper)) {
      return StageGradedRewardStore.DEFAULT_GRADED_STAGE;
    }
    if (isMonsterWaveStage(upper) || upper.contains("CHAOS") || upper.contains("TOWER")) {
      return null;
    }
    if (upper.contains("ARENA") || upper.contains("GRADED") || upper.contains("INFINITE")) {
      return StageGradedRewardStore.DEFAULT_GRADED_STAGE;
    }
    return null;
  }

  private static boolean isMonsterWaveStage(String upper) {
    return upper.contains("MONSTERWAVE")
        || upper.contains("MONSTER_WAVE")
        || upper.startsWith("WAVE")
        || upper.contains("_WAVE");
  }

  static boolean hasConfiguredStage(Connection conn, String stageId) throws SQLException {
    if (stageId == null || stageId.isBlank()) {
      return false;
    }
    if (StageEventLimitStore.tableExists(conn, "g12_graded_reward_config")) {
      String cfgSql = "SELECT 1 FROM g12_graded_reward_config WHERE stage_id = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(cfgSql)) {
        ps.setString(1, stageId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return true;
          }
        }
      }
    }
    if (!TradeModels.tableExists(conn, "GradedRewardInfo")
        || !TradeModels.columnExists(conn, "GradedRewardInfo", "StageId")) {
      return false;
    }
    String stockSql = "SELECT 1 FROM GradedRewardInfo WHERE StageId = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(stockSql)) {
      ps.setString(1, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static TierReward resolveTierReward(Connection conn, String stageId, int tier)
      throws SQLException {
    TierReward configured = loadConfiguredTierReward(conn, stageId, tier);
    if (configured != null) {
      return configured;
    }
    TierReward stock = loadStockGradedReward(conn, stageId, tier);
    if (stock != null) {
      return stock;
    }
    if (!StageGradedRewardStore.DEFAULT_GRADED_STAGE.equals(stageId)) {
      TierReward fallback =
          loadConfiguredTierReward(conn, StageGradedRewardStore.DEFAULT_GRADED_STAGE, tier);
      if (fallback != null) {
        return fallback;
      }
    }
    return new TierReward(Math.multiplyExact(StageGradedRewardStore.BASE_TIER_EXP, tier), "", 0);
  }

  static List<FeatureDb.InventoryChange> grantInventoryItemStrict(
      Connection conn, int characterId, String itemId, int itemCount) throws SQLException {
    if (itemId == null || itemId.isEmpty() || itemCount <= 0) {
      return List.of();
    }
    if (!hasValidItemDefinition(conn, itemId)) {
      log.warn(
          "[graded-reward] configured item missing in ItemInfo/inventory_tab_map, rolling back: char={} item={}",
          characterId,
          itemId);
      throw new BusinessRejectionException("Graded reward item missing in ItemInfo: " + itemId);
    }
    List<FeatureDb.InventoryChange> changes =
        invokeRewardInventoryGive(conn, characterId, itemId, itemCount);
    int granted = 0;
    for (FeatureDb.InventoryChange change : changes) {
      granted = Math.addExact(granted, change.added());
    }
    if (granted != itemCount) {
      log.warn(
          "[graded-reward] inventory grant count mismatch, rolling back: char={} item={} expected={} actual={}",
          characterId,
          itemId,
          itemCount,
          granted);
      throw new BusinessRejectionException("Graded reward inventory grant mismatch: " + itemId);
    }
    return List.copyOf(changes);
  }

  private static TierReward loadConfiguredTierReward(Connection conn, String stageId, int tier)
      throws SQLException {
    if (!StageEventLimitStore.tableExists(conn, "g12_graded_reward_config")) {
      return null;
    }
    String sql =
        "SELECT exp_granted, item_id, item_count FROM g12_graded_reward_config "
            + "WHERE stage_id = ? AND reward_tier = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageId);
      ps.setInt(2, tier);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        long exp = Math.max(0L, rs.getLong(1));
        String rawItem = rs.getString(2);
        String itemId = rawItem == null ? "" : rawItem.trim();
        int itemCount = itemId.isEmpty() ? 0 : Math.max(0, rs.getInt(3));
        return new TierReward(exp, itemId, itemCount);
      }
    }
  }

  private static TierReward loadStockGradedReward(Connection conn, String stageId, int tier)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "GradedRewardInfo")
        || !TradeModels.columnExists(conn, "GradedRewardInfo", "ItemId")
        || !TradeModels.columnExists(conn, "GradedRewardInfo", "Tier")) {
      return null;
    }
    boolean hasStage = TradeModels.columnExists(conn, "GradedRewardInfo", "StageId");
    String expCol = TradeModels.columnExists(conn, "GradedRewardInfo", "Exp") ? "Exp" : "0";
    String cntCol =
        TradeModels.columnExists(conn, "GradedRewardInfo", "ItemCount") ? "ItemCount" : "1";
    String sql =
        hasStage
            ? "SELECT " + expCol + ", ItemId, " + cntCol
                + " FROM GradedRewardInfo WHERE StageId = ? AND CAST(Tier AS INTEGER) = ? LIMIT 1"
            : "SELECT " + expCol + ", ItemId, " + cntCol
                + " FROM GradedRewardInfo WHERE CAST(Tier AS INTEGER) = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (hasStage) {
        ps.setString(1, stageId);
        ps.setInt(2, tier);
      } else {
        ps.setInt(1, tier);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        long exp = Math.max(0L, rs.getLong(1));
        String rawItem = rs.getString(2);
        String itemId = rawItem == null ? "" : rawItem.trim();
        int count = itemId.isEmpty() ? 0 : Math.max(0, rs.getInt(3));
        return new TierReward(exp, itemId, count);
      }
    }
  }

  private static List<FeatureDb.InventoryChange> invokeRewardInventoryGive(
      Connection conn, int characterId, String itemId, int itemCount) throws SQLException {
    try {
      return RewardInventory.give(conn, characterId, itemId, itemCount);
    } catch (RewardInventory.Full full) {
      log.warn("[graded-reward] inventory full, rolling back: char={} item={}", characterId, itemId);
      throw new BusinessRejectionException("Graded reward inventory full: " + itemId);
    } catch (IllegalArgumentException invalid) {
      log.warn(
          "[graded-reward] invalid item grant, rolling back: char={} item={} reason={}",
          characterId,
          itemId,
          invalid.getMessage());
      throw new BusinessRejectionException("Graded reward item invalid: " + itemId);
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new SQLException("Failed to grant graded reward item " + itemId, failure);
    }
  }

  private static boolean hasValidItemDefinition(Connection conn, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")
        || !TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.tableExists(conn, "inventory_tab_map")) {
      return false;
    }
    String checkSql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab "
            + "AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(checkSql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
