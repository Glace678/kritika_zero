// 【模块职责】维护组队平行迷宫角色已解锁最高阶层的 SQLite 持久化与轻量内存缓存。
// 【上游入口与下游输出】PartyRuntimeService 校验入场资格与迷宫通关结算时调用；读写独立表 party_maze_progress。
// 【线程模型与不变量】读缓存使用 ConcurrentHashMap 线程安全；建表与 SQL 读写严禁在 synchronized(PartyState) 内执行，异常时降级返回初始解锁阶层。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 org.jfzr.party.PartyLifecycleObserverAndMazeRegression 校验阶层拦截与落库推进。

package org.jfzr.party;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Lightweight SQLite-backed and cached store for party parallel-maze unlocked steps. */
public final class PartyMazeProgressStore {
  private static final Logger log = LoggerFactory.getLogger(PartyMazeProgressStore.class);
  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS party_maze_progress("
          + "character_id INTEGER PRIMARY KEY, "
          + "max_unlocked_step INTEGER NOT NULL, "
          + "updated_at INTEGER NOT NULL)";
  private static final String SELECT_STEP_SQL =
      "SELECT max_unlocked_step FROM party_maze_progress WHERE character_id = ?";
  private static final String SELECT_LEGACY_STEP_SQL =
      "SELECT state_key, level_value FROM p12_progression_state WHERE character_id = ? "
          + "AND state_key IN ('parallel_maze_unlocked_step', 'parallel_maze_max_step', "
          + "'parallel_maze_max_clear_step')";
  private static final String UPSERT_STEP_SQL =
      "INSERT INTO party_maze_progress(character_id, max_unlocked_step, updated_at) "
          + "VALUES (?, ?, ?) "
          + "ON CONFLICT(character_id) DO UPDATE SET "
          + "max_unlocked_step = MAX(party_maze_progress.max_unlocked_step, excluded.max_unlocked_step), "
          + "updated_at = excluded.updated_at";

  private final Database database;
  private final ConcurrentHashMap<Integer, Integer> cache = new ConcurrentHashMap<>();
  private volatile boolean schemaReady;

  public PartyMazeProgressStore(Database database) {
    this.database = database;
  }

  public void ensureSchema() {
    if (schemaReady || database == null || database.isReadOnlySnapshot()) {
      return;
    }
    synchronized (this) {
      if (schemaReady) {
        return;
      }
      try (Connection conn = database.open();
          Statement stmt = conn.createStatement()) {
        stmt.execute(CREATE_TABLE_SQL);
        schemaReady = true;
      } catch (SQLException | RuntimeException ex) {
        log.warn("[party-maze] ensureSchema failed: {}", ex.getMessage());
      }
    }
  }

  public int maxUnlockedStep(int characterId, StageReferences.Maze maze) {
    int baseline = ParallelMazeRules.initialUnlockedStep(maze);
    if (characterId <= 0) {
      return baseline;
    }
    Integer cached = cache.get(characterId);
    if (cached != null) {
      return Math.max(baseline, cached);
    }
    int persisted = loadFromDatabase(characterId, baseline);
    int resolved = Math.max(baseline, persisted);
    cache.put(characterId, resolved);
    return resolved;
  }

  public int recordClear(
      int characterId,
      StageReferences.Maze maze,
      int clearedStep,
      boolean withinTimeLimit,
      long nowMs) {
    int current = maxUnlockedStep(characterId, maze);
    if (characterId <= 0 || maze == null || clearedStep <= 0) {
      return current;
    }
    int nextStep = ParallelMazeRules.nextUnlockedStep(maze, clearedStep, withinTimeLimit);
    int updated = Math.max(current, nextStep);
    cache.merge(characterId, updated, Math::max);
    persistStep(characterId, updated, nowMs);
    return cache.getOrDefault(characterId, updated);
  }

  private int loadFromDatabase(int characterId, int baseline) {
    if (database == null) {
      return baseline;
    }
    if (!database.isReadOnlySnapshot()) {
      ensureSchema();
    }
    int newTableStep = baseline;
    try (Connection conn = database.open()) {
      newTableStep = readCurrentProgressStep(conn, characterId, baseline);
      int legacyStep = readLegacyProgressionStep(conn, characterId);
      return Math.max(newTableStep, legacyStep);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[party-maze] progress lookup failed char={}: {}", characterId, ex.getMessage());
      return newTableStep;
    }
  }

  private int readCurrentProgressStep(Connection conn, int characterId, int baseline) {
    try (PreparedStatement ps = conn.prepareStatement(SELECT_STEP_SQL)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return Math.max(baseline, rs.getInt(1));
        }
      }
    } catch (SQLException | RuntimeException ex) {
      log.warn("[party-maze] progress lookup failed char={}: {}", characterId, ex.getMessage());
    }
    return baseline;
  }

  private static int readLegacyProgressionStep(Connection conn, int characterId) {
    try {
      if (!TradeModels.tableExists(conn, "p12_progression_state")) {
        return 0;
      }
      return queryLegacyProgressionStep(conn, characterId);
    } catch (SQLException | RuntimeException ex) {
      log.debug("[party-maze] legacy progress lookup skipped char={}: {}", characterId, ex.getMessage());
      return 0;
    }
  }

  private static int queryLegacyProgressionStep(Connection conn, int characterId) throws SQLException {
    int best = 0;
    try (PreparedStatement ps = conn.prepareStatement(SELECT_LEGACY_STEP_SQL)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String key = rs.getString(1);
          int val = Math.max(0, rs.getInt(2));
          int unlocked = "parallel_maze_max_clear_step".equals(key) ? val + 1 : val;
          best = Math.max(best, unlocked);
        }
      }
    }
    return best;
  }

  private void persistStep(int characterId, int maxUnlockedStep, long nowMs) {
    if (database == null || database.isReadOnlySnapshot()) {
      return;
    }
    ensureSchema();
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement(UPSERT_STEP_SQL)) {
      ps.setInt(1, characterId);
      ps.setInt(2, maxUnlockedStep);
      ps.setLong(3, Math.max(0L, nowMs));
      ps.executeUpdate();
    } catch (SQLException | RuntimeException ex) {
      log.warn(
          "[party-maze] progress persist failed char={} step={}: {}",
          characterId,
          maxUnlockedStep,
          ex.getMessage());
    }
  }
}
