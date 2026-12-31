/* 【模块职责】管理独占表 l024_special_time_attack_state 的幂等建表、进度读写、条件 CAS 领奖与过期清算。
 * 【上游入口与下游输出】供 L024SpecialTimeAttackService 在单事务内调用；不触碰存量 P12PreventLeavingTimeAttackStore。
 * 【线程模型与不变量】ensureSchemaCommitted 在业务事务外按 Database 幂等建表；领奖更新严格执行 CAS 防并发双领。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改列定义或 CAS 条件后运行 L024SpecialTimeAttackTest 并发与过期用例。
 */

package org.jfzr.expansion.l024;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.social.community.SocialBody;

/** Exclusive SQLite persistence store for {@code l024_special_time_attack_state}. */
public final class L024SpecialTimeAttackStore {

  /** Persisted row snapshot from {@code l024_special_time_attack_state}. */
  public record TimeAttackRow(
      int characterId,
      String timeAttackId,
      int spentFatigue,
      boolean isComplete,
      boolean isReward,
      long startedTimeMs,
      long endTimeMs,
      long completedTimeMs,
      int tierIndex,
      long version,
      boolean isExpired) {}

  private static final String SCHEMA_DDL = """
      CREATE TABLE IF NOT EXISTS l024_special_time_attack_state (
        character_id INTEGER NOT NULL,
        time_attack_id TEXT NOT NULL,
        spent_fatigue INTEGER NOT NULL DEFAULT 0,
        is_complete INTEGER NOT NULL DEFAULT 0 CHECK(is_complete IN (0, 1)),
        is_reward INTEGER NOT NULL DEFAULT 0 CHECK(is_reward IN (0, 1)),
        started_time_ms INTEGER NOT NULL DEFAULT 0,
        end_time_ms INTEGER NOT NULL DEFAULT 0,
        completed_time_ms INTEGER NOT NULL DEFAULT 0,
        tier_index INTEGER NOT NULL DEFAULT 1,
        version INTEGER NOT NULL DEFAULT 0,
        is_expired INTEGER NOT NULL DEFAULT 0 CHECK(is_expired IN (0, 1)),
        PRIMARY KEY (character_id, time_attack_id))
      """;

  private static final String SELECT_ROW_SQL = """
      SELECT character_id, time_attack_id, spent_fatigue, is_complete, is_reward,
             started_time_ms, end_time_ms, completed_time_ms, tier_index, version, is_expired
      FROM l024_special_time_attack_state
      WHERE character_id = ? AND time_attack_id = ?
      """;

  private static final String SELECT_LATEST_SQL = """
      SELECT character_id, time_attack_id, spent_fatigue, is_complete, is_reward,
             started_time_ms, end_time_ms, completed_time_ms, tier_index, version, is_expired
      FROM l024_special_time_attack_state
      WHERE character_id = ?
      ORDER BY is_reward ASC, is_expired ASC, tier_index DESC, started_time_ms DESC
      LIMIT 1
      """;

  private static final String INSERT_ROW_SQL = """
      INSERT INTO l024_special_time_attack_state (
        character_id, time_attack_id, spent_fatigue, is_complete, is_reward,
        started_time_ms, end_time_ms, completed_time_ms, tier_index, version, is_expired)
      VALUES (?, ?, 0, 0, 0, ?, ?, 0, ?, 0, 0)
      """;

  private static final String UPDATE_PROGRESS_SQL = """
      UPDATE l024_special_time_attack_state
      SET spent_fatigue = ?, is_complete = ?, completed_time_ms = ?, version = version + 1
      WHERE character_id = ? AND time_attack_id = ?
        AND is_reward = 0 AND is_expired = 0 AND version = ?
      """;

  private static final String CLAIM_REWARD_CAS_SQL = """
      UPDATE l024_special_time_attack_state
      SET is_reward = 1, version = version + 1
      WHERE character_id = ? AND time_attack_id = ?
        AND is_complete = 1 AND is_reward = 0 AND is_expired = 0
        AND end_time_ms > ? AND version = ?
      """;

  private static final String MARK_EXPIRED_SQL = """
      UPDATE l024_special_time_attack_state
      SET is_expired = 1, version = version + 1
      WHERE character_id = ? AND time_attack_id = ?
        AND is_reward = 0 AND is_expired = 0 AND version = ?
      """;

  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  private static final class SchemaGate {
    private volatile boolean committed;

    void ensure(P12WaveStateDao stateDao) {
      if (committed) {
        return;
      }
      synchronized (this) {
        if (committed) {
          return;
        }
        stateDao.runAtomic(
            true,
            connection -> {
              ensureSchema(connection);
              L024ExplorationBuffGate.ensureSchema(connection);
              return null;
            });
        committed = true;
      }
    }
  }

  private L024SpecialTimeAttackStore() {}

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(SCHEMA_DDL);
    }
  }

  public static void ensureSchemaCommitted(P12WaveStateDao stateDao) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing state dao");
    SchemaGate gate;
    synchronized (SCHEMA_GATES) {
      gate = SCHEMA_GATES.computeIfAbsent(stateDao.database(), ignored -> new SchemaGate());
    }
    gate.ensure(stateDao);
  }

  public static TimeAttackRow selectRow(
      Connection connection, int characterId, String timeAttackId) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_ROW_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, timeAttackId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? mapRow(rows) : null;
      }
    }
  }

  public static TimeAttackRow selectLatestForCharacter(Connection connection, int characterId)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_LATEST_SQL)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? mapRow(rows) : null;
      }
    }
  }

  public static TimeAttackRow insertMission(
      Connection connection,
      int characterId,
      String timeAttackId,
      long startedTimeMs,
      long endTimeMs,
      int tierIndex)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(INSERT_ROW_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, timeAttackId);
      statement.setLong(3, startedTimeMs);
      statement.setLong(4, endTimeMs);
      statement.setInt(5, tierIndex);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Failed to insert l024_special_time_attack_state row");
      }
    }
    return new TimeAttackRow(
        characterId, timeAttackId, 0, false, false, startedTimeMs, endTimeMs, 0L, tierIndex, 0L, false);
  }

  public static boolean updateProgressCas(
      Connection connection,
      int characterId,
      String timeAttackId,
      int spentFatigue,
      boolean isComplete,
      long completedTimeMs,
      long expectedVersion)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(UPDATE_PROGRESS_SQL)) {
      statement.setInt(1, spentFatigue);
      statement.setInt(2, isComplete ? 1 : 0);
      statement.setLong(3, completedTimeMs);
      statement.setInt(4, characterId);
      statement.setString(5, timeAttackId);
      statement.setLong(6, expectedVersion);
      return statement.executeUpdate() == 1;
    }
  }

  /** Atomic CAS transition from completed+unrewarded+unexpired to rewarded. */
  public static boolean markRewardClaimedCas(
      Connection connection,
      int characterId,
      String timeAttackId,
      long nowMs,
      long expectedVersion)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(CLAIM_REWARD_CAS_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, timeAttackId);
      statement.setLong(3, nowMs);
      statement.setLong(4, expectedVersion);
      return statement.executeUpdate() == 1;
    }
  }

  /** Liquidates an unrewarded mission row into expired state. */
  public static boolean markExpiredCas(
      Connection connection, int characterId, String timeAttackId, long expectedVersion)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(MARK_EXPIRED_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, timeAttackId);
      statement.setLong(3, expectedVersion);
      return statement.executeUpdate() == 1;
    }
  }

  static boolean canGrantStockItem(Connection connection, String itemId) throws SQLException {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    if (!TradeModels.tableExists(connection, "character_inventory")
        || !TradeModels.tableExists(connection, "character_inventory_expansion")
        || !TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        || !TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.tableExists(connection, "inventory_tab_map")) {
      return false;
    }
    String sql = """
        SELECT 1 FROM ItemInfo i
        JOIN inventory_tab_map m ON m.code = i.InventoryTab AND m.code <> 'PENDING'
        WHERE i.Id = ? LIMIT 1
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static TimeAttackRow mapRow(ResultSet rows) throws SQLException {
    return new TimeAttackRow(
        rows.getInt(1),
        rows.getString(2),
        rows.getInt(3),
        rows.getInt(4) == 1,
        rows.getInt(5) == 1,
        rows.getLong(6),
        rows.getLong(7),
        rows.getLong(8),
        rows.getInt(9),
        rows.getLong(10),
        rows.getInt(11) == 1);
  }
}
