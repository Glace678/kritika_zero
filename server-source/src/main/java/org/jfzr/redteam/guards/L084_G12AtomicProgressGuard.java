// 【模块职责】提供 G12 通关游标与 arena_clear_count 单事务合写及 graded_reward_last_tier 单调递增推进胶囊。
// 【上游入口与下游输出】供 StageG12LifecycleBridge 与 StageGradedRewardStore 接线调用；操作 g12_clear_sync_cursor 与 p12_progression_state。
// 【线程模型与不变量】无状态静态工具；DDL 须经 ensureSchemaCommitted 在事务外提交，DML 在调用方单事务内原子提交或整单回滚，档位绝不倒退。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 SQL 或约束后先全量构建 server.jar，再运行 org.jfzr.redteam.race.StageEntryClearLootRaceTest 回归。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao;

public final class L084_G12AtomicProgressGuard {
  public static final String STATE_KEY_ARENA_CLEAR_COUNT = "arena_clear_count";
  public static final String STATE_KEY_GRADED_REWARD_LAST_TIER = "graded_reward_last_tier";

  private static final String CREATE_CURSOR_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS g12_clear_sync_cursor ("
          + "character_id INTEGER NOT NULL, "
          + "run_id TEXT NOT NULL, "
          + "synced_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, run_id))";

  private static final String CREATE_PROGRESSION_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS p12_progression_state ("
          + "character_id INTEGER NOT NULL, "
          + "state_key TEXT NOT NULL, "
          + "state_value TEXT NOT NULL DEFAULT '', "
          + "level_value INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, state_key))";

  private static final String CLAIM_CURSOR_SQL =
      "INSERT OR IGNORE INTO g12_clear_sync_cursor (character_id, run_id, synced_at) "
          + "VALUES (?, ?, ?)";

  private static final String INCREMENT_ARENA_CLEAR_SQL =
      "INSERT INTO p12_progression_state "
          + "(character_id, state_key, state_value, level_value, updated_at) "
          + "VALUES (?, ?, ?, 1, ?) "
          + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
          + "state_value = excluded.state_value, "
          + "level_value = level_value + excluded.level_value, "
          + "updated_at = excluded.updated_at";

  private static final String UPSERT_MONOTONIC_TIER_SQL =
      "INSERT INTO p12_progression_state "
          + "(character_id, state_key, state_value, level_value, updated_at) "
          + "VALUES (?, ?, ?, ?, ?) "
          + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
          + "state_value = CASE "
          + "WHEN excluded.level_value >= level_value THEN excluded.state_value "
          + "ELSE state_value END, "
          + "level_value = MAX(level_value, excluded.level_value), "
          + "updated_at = MAX(updated_at, excluded.updated_at) "
          + "RETURNING level_value";

  private L084_G12AtomicProgressGuard() {}

  public static void ensureSchema(Connection conn) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("conn must not be null");
    }
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(CREATE_CURSOR_TABLE_SQL);
      stmt.execute(CREATE_PROGRESSION_TABLE_SQL);
    }
  }

  public static void ensureSchemaCommitted(P12WaveStateDao dao) {
    if (dao == null) {
      throw new IllegalArgumentException("dao must not be null");
    }
    dao.runAtomic(
        true,
        conn -> {
          ensureSchema(conn);
          return null;
        });
  }

  public static boolean claimCursorAndIncrement(
      P12WaveStateDao dao, int charId, String runId, String stageId, long nowMs) {
    if (dao == null || charId <= 0 || runId == null || runId.isBlank()) {
      return false;
    }
    ensureSchemaCommitted(dao);
    return dao.runAtomic(
        true, conn -> claimCursorAndIncrementInTx(conn, charId, runId, stageId, nowMs));
  }

  public static boolean claimCursorAndIncrementInTx(
      Connection conn, int charId, String runId, String stageId, long nowMs) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("conn must not be null");
    }
    if (charId <= 0 || runId == null || runId.isBlank()) {
      return false;
    }
    long safeNow = nowMs > 0L ? nowMs : System.currentTimeMillis();
    if (!insertCursorRow(conn, charId, runId, safeNow)) {
      return false;
    }
    String safeStage = stageId == null ? "" : stageId.trim();
    incrementArenaClearRow(conn, charId, safeStage, safeNow);
    return true;
  }

  public static int upsertMonotonicTierInTx(
      Connection conn, int charId, String stageId, int tier) throws SQLException {
    return upsertMonotonicTierInTx(conn, charId, stageId, tier, System.currentTimeMillis());
  }

  public static int upsertMonotonicTierInTx(
      Connection conn, int charId, String stageId, int tier, long nowMs) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("conn must not be null");
    }
    if (charId <= 0 || tier <= 0) {
      return 0;
    }
    String safeStage = stageId == null ? "" : stageId.trim();
    long safeNow = nowMs > 0L ? nowMs : System.currentTimeMillis();
    try (PreparedStatement ps = conn.prepareStatement(UPSERT_MONOTONIC_TIER_SQL)) {
      ps.setInt(1, charId);
      ps.setString(2, STATE_KEY_GRADED_REWARD_LAST_TIER);
      ps.setString(3, safeStage);
      ps.setInt(4, tier);
      ps.setLong(5, safeNow);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("monotonic tier upsert did not return level_value");
        }
        return rs.getInt(1);
      }
    }
  }

  private static boolean insertCursorRow(
      Connection conn, int charId, String runId, long syncedAt) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(CLAIM_CURSOR_SQL)) {
      ps.setInt(1, charId);
      ps.setString(2, runId);
      ps.setLong(3, syncedAt);
      return ps.executeUpdate() == 1;
    }
  }

  private static void incrementArenaClearRow(
      Connection conn, int charId, String stageId, long updatedAt) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(INCREMENT_ARENA_CLEAR_SQL)) {
      ps.setInt(1, charId);
      ps.setString(2, STATE_KEY_ARENA_CLEAR_COUNT);
      ps.setString(3, stageId);
      ps.setLong(4, updatedAt);
      ps.executeUpdate();
    }
  }
}
