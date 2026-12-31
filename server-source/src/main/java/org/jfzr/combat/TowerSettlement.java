// 【模块职责】把已通关塔层的配置奖励登记为可翻牌结算。
// 【上游入口与下游输出】ChaosTower 进入结算；校验当前关卡与 run_id 后写 stage_settlement_run、stage_settlement_reward。
// 【线程模型与不变量】结算事务按角色与 run_id 去重，奖励物品必须能在 ItemInfo 找到。
// 【安全修改指南（供人类与轻量 AI 阅读）】只沿原塔层 RewardId 下发，保持事务回滚与重入不增发的回归。

package org.jfzr.combat;

import java.sql.*;
import java.time.LocalDateTime;
import java.nio.file.Path;
import java.util.*;
import org.jfzr.balance.RunMetrics;
import org.jfzr.balance.SoloQuality;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * StageInfo describes the tower as NO_REWARD. Its terminal award is instead named in the CN floor's
 * RewardId -> RewardTable; never roll an unrelated chapter reward rule.
 */
final class TowerSettlement {
  private static final Logger log = LoggerFactory.getLogger(TowerSettlement.class);

  record Reward(String item, int count) {}

  private TowerSettlement() {}

  static void prepare(
      GameContext ctx, Session clientSession, String id, List<Reward> items, int level) {
    prepare(ctx, clientSession, id, items, level, clientSession.dungeonDifficulty());
  }

  static void prepare(
      GameContext ctx,
      Session clientSession,
      String id,
      List<Reward> items,
      int level,
      int difficultyTier) {
    if (items == null
        || items.isEmpty()
        || items.size() > 16
        || clientSession.dungeonRunId() == null
        || !ChaosTower.ID.equals(clientSession.currentStage())
        || !clientSession.stageRoom().combat().settlementDone()) {
      throw new IllegalStateException(
          "Tower settlement requires earned floor and configured rewards");
    }

    var db = ctx.database();
    Path resourceRoot = Path.of(ctx.config().effectiveResourceRoot());
    int clearedTier = difficultyTier > 0 ? difficultyTier : Math.max(1, clientSession.dungeonDifficulty());
    NavigableSet<Integer> configured = ChaosTowerPlanFiles.validDifficulties(resourceRoot);
    int minDifficulty = configured.isEmpty() ? 1 : configured.first();
    int nextUnlockedDifficulty = nextUnlockedDifficulty(configured, clearedTier);
    String mappedDifficulty = ctx.stageLicenses().difficulty(clearedTier);
    String difficulty =
        mappedDifficulty != null
            ? mappedDifficulty
            : ctx.stageLicenses().difficulty(clientSession.dungeonDifficulty());
    long elapsed =
        clientSession.dungeonRunStartedAtMillis() > 0
            ? Math.max(0L, System.currentTimeMillis() - clientSession.dungeonRunStartedAtMillis())
            : 0L;
    RunMetrics.Snapshot metrics =
        db.solo().enabled()
            ? clientSession
                .stageRoom()
                .metrics()
                .snapshot(
                    RunMetrics.Weights.load(resourceRoot),
                    elapsed,
                    org.jfzr.balance.SoloLootPolicy.difficulty(difficulty))
            : null;
    String rank = metrics == null ? new StageSettlementDao(db).defaultRank() : metrics.nativeRank();
    int owner = clientSession.characterId();
    String run = clientSession.dungeonRunId();
    final int cards = 4;
    prepareTransaction(
        db,
        owner,
        run,
        difficulty,
        rank,
        id,
        level,
        items,
        cards,
        metrics,
        clearedTier,
        minDifficulty,
        nextUnlockedDifficulty);
  }

  private static int nextUnlockedDifficulty(NavigableSet<Integer> configured, int clearedTier) {
    if (!configured.isEmpty()) {
      Integer next = configured.higher(clearedTier);
      return next != null ? next : configured.last();
    }
    int maxCap = org.jfzr.feature.StageLobbyStateStore.MAX_CHAOS_DIFFICULTY;
    return Math.clamp(Math.max(1, clearedTier) + 1, 1, maxCap);
  }

  private static void prepareTransaction(
      Database db,
      int owner,
      String run,
      String difficulty,
      String rank,
      String id,
      int level,
      List<Reward> items,
      int cards,
      RunMetrics.Snapshot metrics,
      int clearedTier,
      int minDifficulty,
      int nextUnlockedDifficulty) {
    try (Connection connection = db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("PRAGMA busy_timeout=5000");
      tx.execute("BEGIN IMMEDIATE");
      persistEarnedRun(
          db,
          connection,
          tx,
          owner,
          run,
          difficulty,
          rank,
          id,
          level,
          items,
          cards,
          metrics,
          clearedTier,
          minDifficulty,
          nextUnlockedDifficulty);
    } catch (SQLException ex) {
      throw new IllegalStateException("Cannot prepare tower settlement", ex);
    }
  }

  private static void persistEarnedRun(
      Database db,
      Connection connection,
      Statement tx,
      int owner,
      String run,
      String difficulty,
      String rank,
      String id,
      int level,
      List<Reward> items,
      int cards,
      RunMetrics.Snapshot metrics,
      int clearedTier,
      int minDifficulty,
      int nextUnlockedDifficulty)
      throws SQLException {
    try {
      if (commitExistingRun(connection, tx, owner, run, difficulty, id)) {
        return;
      }
      boolean vip = currentMembership(connection, db, owner);
      insertSettlement(
          connection, owner, run, difficulty, rank, id, level, vip, items.size(), cards);
      recordPerformance(connection, owner, run, metrics);
      insertRewards(connection, owner, run, items, cards);
      requirePreparedRows(connection, owner, run, items.size() * cards, metrics != null);
      advanceDifficultyUnlock(connection, owner, clearedTier, minDifficulty, nextUnlockedDifficulty);
      tx.execute("COMMIT");
    } catch (SQLException | RuntimeException | Error ex) {
      rollback(tx, ex);
      throw ex;
    }
  }

  private static void advanceDifficultyUnlock(
      Connection connection,
      int owner,
      int clearedTier,
      int minDifficulty,
      int nextUnlockedDifficulty)
      throws SQLException {
    if (owner <= 0 || nextUnlockedDifficulty <= 0) {
      return;
    }
    try (Statement ddl = connection.createStatement()) {
      ddl.execute(
          "CREATE TABLE IF NOT EXISTS p12_progression_state ("
              + "character_id INTEGER NOT NULL,"
              + "state_key TEXT NOT NULL,"
              + "state_value TEXT NOT NULL DEFAULT '',"
              + "level_value INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY (character_id, state_key))");
    }
    int currentMaxUnlocked = readCurrentMaxUnlocked(connection, owner, minDifficulty);
    if (clearedTier > currentMaxUnlocked) {
      log.warn(
          "[chaos-tower] Skip unlock advancement on over-tier clear: char={} clearedTier={} currentMaxUnlocked={}",
          owner,
          clearedTier,
          currentMaxUnlocked);
      return;
    }
    String sql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, 'chaos_tower_max_difficulty', ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "level_value = MAX(level_value, excluded.level_value), "
            + "state_value = CAST(MAX(level_value, excluded.level_value) AS TEXT), "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, owner);
      ps.setString(2, Integer.toString(nextUnlockedDifficulty));
      ps.setInt(3, nextUnlockedDifficulty);
      ps.setLong(4, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static int readCurrentMaxUnlocked(
      Connection connection, int owner, int minDifficulty) throws SQLException {
    int floor = Math.max(1, minDifficulty);
    String sql =
        "SELECT level_value FROM p12_progression_state "
            + "WHERE character_id = ? AND state_key = 'chaos_tower_max_difficulty' LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        int raw = rs.next() ? rs.getInt(1) : 0;
        return raw > 0 ? raw : floor;
      }
    }
  }

  private static void rollback(Statement tx, Throwable failure) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException suppressed) {
      failure.addSuppressed(suppressed);
    }
  }

  private static boolean commitExistingRun(
      Connection connection, Statement tx, int owner, String run, String difficulty, String id)
      throws SQLException {
    try (PreparedStatement findStageSettlementRun =
        connection.prepareStatement(
            "SELECT stage_id,difficulty,rule_id FROM stage_settlement_run WHERE character_id=? AND run_id=?")) {
      findStageSettlementRun.setInt(1, owner);
      findStageSettlementRun.setString(2, run);
      try (var rs = findStageSettlementRun.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        if (!ChaosTower.ID.equals(rs.getString(1))
            || !difficulty.equals(rs.getString(2))
            || !id.equals(rs.getString(3))) {
          throw new IllegalStateException("Tower settlement identity conflict");
        }
        tx.execute("COMMIT");
        return true;
      }
    }
  }

  private static boolean currentMembership(Connection connection, Database db, int owner)
      throws SQLException {
    try (var findGameCharacter =
        connection.prepareStatement(
            "SELECT ch.account_id,v.membership_expire FROM game_character ch LEFT JOIN account_vip v ON v.account_id=ch.account_id WHERE ch.id=?")) {
      findGameCharacter.setInt(1, owner);
      try (var rs = findGameCharacter.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalStateException("Unknown tower owner");
        }

        var end =
            FeaturePackets.parseExpire(
                SoloQuality.effectiveMembership(
                    connection, db.solo(), rs.getLong(1), rs.getString(2)));
        return end != null && end.isAfter(LocalDateTime.now());
      }
    }
  }

  private static void insertSettlement(
      Connection connection,
      int owner,
      String run,
      String difficulty,
      String rank,
      String id,
      int level,
      boolean vip,
      int itemCount,
      int cards)
      throws SQLException {
    try (var insertStageSettlementRun =
        connection.prepareStatement(
            "INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,rule_id,stage_level,vip_active,reward_count,card_count) VALUES(?,?,?,?,?,?,?,?,?,?)")) {
      insertStageSettlementRun.setInt(1, owner);
      insertStageSettlementRun.setString(2, run);
      insertStageSettlementRun.setString(3, ChaosTower.ID);
      insertStageSettlementRun.setString(4, difficulty);
      insertStageSettlementRun.setString(5, rank);
      insertStageSettlementRun.setString(6, id);
      insertStageSettlementRun.setInt(7, level);
      insertStageSettlementRun.setInt(8, vip ? 1 : 0);
      insertStageSettlementRun.setInt(9, itemCount);
      insertStageSettlementRun.setInt(10, cards);
      if (insertStageSettlementRun.executeUpdate() != 1) {
        throw new SQLException("Tower settlement was not stored");
      }
    }
  }

  private static void recordPerformance(
      Connection connection, int owner, String run, RunMetrics.Snapshot metrics)
      throws SQLException {
    if (metrics == null) {
      return;
    }
    try (var insertSoloRunPerformance = connection.prepareStatement(
        "INSERT INTO solo_run_performance(character_id,run_id,kills,hits,deaths,score,tier) VALUES(?,?,?,?,?,?,?)")) {
      insertSoloRunPerformance.setInt(1, owner);
      insertSoloRunPerformance.setString(2, run);
      insertSoloRunPerformance.setLong(3, metrics.kills());
      insertSoloRunPerformance.setLong(4, metrics.hitsTaken());
      insertSoloRunPerformance.setLong(5, metrics.deaths());
      insertSoloRunPerformance.setLong(6, metrics.score());
      insertSoloRunPerformance.setString(7, metrics.tier());
      if (insertSoloRunPerformance.executeUpdate() != 1) {
        throw new SQLException("Tower performance was not stored");
      }
    }
  }

  private static void insertRewards(
      Connection connection, int owner, String run, List<Reward> items, int cards)
      throws SQLException {
    // The normal native UI offers four choices. Each represents the SAME configured tower
    // award. Its existing claim transaction permits exactly one selection and one receipt.
    try (var insertStageSettlementReward =
        connection.prepareStatement(
            "INSERT INTO stage_settlement_reward(character_id,run_id,card_index,reward_index,reward_type,kind,item_id,item_row_id,quantity,gold,grade,item_level) SELECT ?,?,?,?,0,'ITEM',Id,row_id,?,0,COALESCE(Grade,''),COALESCE(CAST(ItemLevel AS INTEGER),1) FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      for (int card = 0; card < cards; card++) {
        for (int reward = 0; reward < items.size(); reward++) {
          insertReward(insertStageSettlementReward, owner, run, card, reward, items.get(reward));
        }
      }
    }
  }

  private static void requirePreparedRows(Connection connection, int owner, String run,
      int rewards, boolean performance) throws SQLException {
    requireCount(connection, "stage_settlement_run", owner, run, 1);
    requireCount(connection, "stage_settlement_reward", owner, run, rewards);
    if (performance) {
      requireCount(connection, "solo_run_performance", owner, run, 1);
    }
  }

  private static void requireCount(Connection connection, String table, int owner, String run, int expected)
      throws SQLException {
    String query = "SELECT count(*) FROM " + table + " WHERE character_id=? AND run_id=?";
    try (var select = connection.prepareStatement(query)) {
      select.setInt(1, owner);
      select.setString(2, run);
      try (var row = select.executeQuery()) {
        if (!row.next() || row.getInt(1) != expected) {
          throw new SQLException("Incomplete tower settlement rows: " + table);
        }
      }
    }
  }

  private static void insertReward(
      PreparedStatement statement, int owner, String run, int card, int reward, Reward currentReward)
      throws SQLException {
    statement.setInt(1, owner);
    statement.setString(2, run);
    statement.setInt(3, card);
    statement.setInt(4, reward);
    statement.setInt(5, currentReward.count);
    statement.setString(6, currentReward.item);
    if (statement.executeUpdate() != 1) {
      throw new IllegalStateException("Unknown configured tower reward: " + currentReward.item);
    }
  }
}
