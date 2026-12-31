// 【模块职责】在 L025 首通领奖事务内执行严格 ItemInfo 入包校验与幂等经验发放。
// 【上游入口与下游输出】L025ChaosFirstClearLedger 在 BEGIN IMMEDIATE 事务内调用；复用 RewardInventory 与 CharacterProgressionDao。
// 【线程模型与不变量】沿用外层 SQLite 写事务连接，不自行提交；配置缺失、满包或入包数不符时抛 BusinessRejectionException 触发整单回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更入包或经验曲线逻辑后运行 L025ChaosFirstClearLedgerTest 与 StageGradedRewardAtomicityRegression。

package org.jfzr.expansion.l025;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class L025RewardGrantHelper {
  static final String REJECT_INVENTORY_FULL = "INVENTORY_FULL:";
  static final String REJECT_REWARD_MISSING = "REWARD_MISSING:";
  private static final String EXP_SOURCE = "L025_CHAOS_FIRST_CLEAR";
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

  static CharacterProgressionDao.Change applyExpInTx(
      Connection conn, int characterId, String eventKey, long expDelta) throws SQLException {
    if (expDelta <= 0L || !TradeModels.columnExists(conn, "game_character", "exp")) {
      return null;
    }
    if (hasFullProgressionSchema(conn)) {
      try {
        return CharacterProgressionDao.grant(conn, characterId, eventKey, expDelta, EXP_SOURCE);
      } catch (SQLException sqlFailure) {
        throw sqlFailure;
      } catch (Exception failure) {
        throw new SQLException("Failed to grant L025 chaos first-clear exp", failure);
      }
    }
    return applyMinimalExpInTx(conn, characterId, expDelta);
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

  private static boolean hasFullProgressionSchema(Connection conn) throws SQLException {
    return TradeModels.columnExists(conn, "game_character", "level")
        && TradeModels.columnExists(conn, "game_character", "class_id")
        && TradeModels.columnExists(conn, "game_character", "updated_at")
        && TradeModels.tableExists(conn, "character_progression")
        && TradeModels.tableExists(conn, "character_exp_event")
        && TradeModels.tableExists(conn, "character_exp_curve")
        && TradeModels.tableExists(conn, "gameplay_setting")
        && TradeModels.tableExists(conn, "SkillPointPerLevelInfo")
        && TradeModels.tableExists(conn, "SkillPointInfo")
        && TradeModels.tableExists(conn, "ClassInfo");
  }

  private static CharacterProgressionDao.Change applyMinimalExpInTx(
      Connection conn, int characterId, long expDelta) throws SQLException {
    boolean hasLevel = TradeModels.columnExists(conn, "game_character", "level");
    String selectSql =
        hasLevel
            ? "SELECT level, exp FROM game_character WHERE id = ? LIMIT 1"
            : "SELECT 1, exp FROM game_character WHERE id = ? LIMIT 1";
    int beforeLevel;
    long beforeExp;
    try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        beforeLevel = Math.max(1, rs.getInt(1));
        beforeExp = Math.max(0L, rs.getLong(2));
      }
    }
    int afterLevel = beforeLevel;
    long afterExp = Math.addExact(beforeExp, expDelta);
    if (hasLevel && TradeModels.tableExists(conn, "character_exp_curve")) {
      long[] leveled = advanceMinimalCurve(conn, beforeLevel, afterExp);
      afterLevel = (int) leveled[0];
      afterExp = leveled[1];
    }
    persistMinimalCharacterExp(conn, characterId, hasLevel, afterLevel, afterExp);
    CharacterProgressionDao.State before =
        new CharacterProgressionDao.State(beforeLevel, beforeExp, 0);
    CharacterProgressionDao.State after =
        new CharacterProgressionDao.State(afterLevel, afterExp, 0);
    return new CharacterProgressionDao.Change(true, before, after, expDelta);
  }

  private static long[] advanceMinimalCurve(Connection conn, int startLevel, long totalExp)
      throws SQLException {
    int maxLevel = readMaxLevel(conn);
    int level = startLevel;
    long exp = totalExp;
    long cost = readRequiredExp(conn, level);
    while (level < maxLevel && cost > 0L && exp >= cost) {
      exp -= cost;
      level++;
      cost = readRequiredExp(conn, level);
    }
    if (level >= maxLevel && cost > 0L) {
      exp = Math.min(exp, cost);
    }
    return new long[] {level, exp};
  }

  private static void persistMinimalCharacterExp(
      Connection conn, int characterId, boolean hasLevel, int level, long exp)
      throws SQLException {
    String sql =
        hasLevel
            ? "UPDATE game_character SET level = ?, exp = ? WHERE id = ?"
            : "UPDATE game_character SET exp = ? WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (hasLevel) {
        ps.setInt(1, level);
        ps.setLong(2, exp);
        ps.setInt(3, characterId);
      } else {
        ps.setLong(1, exp);
        ps.setInt(2, characterId);
      }
      ps.executeUpdate();
    }
  }

  private static int readMaxLevel(Connection conn) throws SQLException {
    if (TradeModels.tableExists(conn, "gameplay_setting")) {
      String sql = "SELECT value FROM gameplay_setting WHERE key = 'progression.max_level' LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return Integer.parseInt(rs.getString(1).trim());
        }
      }
    }
    String maxSql = "SELECT COALESCE(MAX(level), 1) FROM character_exp_curve";
    try (PreparedStatement ps = conn.prepareStatement(maxSql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? Math.max(1, rs.getInt(1)) : 1;
    }
  }

  private static long readRequiredExp(Connection conn, int level) throws SQLException {
    String column =
        TradeModels.columnExists(conn, "character_exp_curve", "required_exp")
            ? "required_exp"
            : "exp_required";
    if (!TradeModels.columnExists(conn, "character_exp_curve", column)) {
      return 0L;
    }
    String sql = "SELECT " + column + " FROM character_exp_curve WHERE level = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, level);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
      }
    }
  }
}
