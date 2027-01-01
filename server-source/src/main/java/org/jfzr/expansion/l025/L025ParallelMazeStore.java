/* 【模块职责】维护平行迷宫进度、幂等结算流水与噩梦关卡进度的独立 SQLite 持久化表及登录动态投影。
 * 【上游入口与下游输出】L025ParallelMazeRuntime 与 RoleSaveProjection 传入连接和角色号；读写三张 l025 表并输出原生协议映射。
 * 【线程模型与不变量】无共享可变实例状态，事务与连接由调用方隔离；(character_id, run_id) 主键保证结算严格幂等。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或字段名后同步更新 RoleDynamicNativeCodec 校验并运行 L025ParallelMazeRuntimeTest。
 */

package org.jfzr.expansion.l025;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

public final class L025ParallelMazeStore {
  public static final int DEFAULT_NIGHTMARE_FLOOR = -1;
  public static final int DEFAULT_NIGHTMARE_RETRY = -1;

  // l025_parallel_maze_progress.ability_point 记录迷宫累计产出能力点进度（升级不扣减）；
  // 可消费余额由 AbilityLedger(p12_progression_state.ability_points) 独立记账。
  private static final String CREATE_MAZE_PROGRESS_SQL =
      """
      CREATE TABLE IF NOT EXISTS l025_parallel_maze_progress (
        character_id INTEGER NOT NULL,
        maze_type_key INTEGER NOT NULL,
        max_clear_step INTEGER NOT NULL DEFAULT 0,
        ability_point INTEGER NOT NULL DEFAULT 0,
        updated_at INTEGER NOT NULL,
        PRIMARY KEY (character_id, maze_type_key)
      )
      """;

  private static final String CREATE_RUN_SETTLEMENT_SQL =
      """
      CREATE TABLE IF NOT EXISTS l025_maze_run_settlement (
        character_id INTEGER NOT NULL,
        run_id TEXT NOT NULL,
        step INTEGER NOT NULL,
        confirmed_points INTEGER NOT NULL,
        timed_out INTEGER NOT NULL,
        reward_rate REAL NOT NULL,
        secret_boss_cleared INTEGER NOT NULL,
        settled_at INTEGER NOT NULL,
        PRIMARY KEY (character_id, run_id)
      )
      """;

  private static final String CREATE_NIGHTMARE_PROGRESS_SQL =
      """
      CREATE TABLE IF NOT EXISTS l025_nightmare_progress (
        character_id INTEGER PRIMARY KEY,
        clear_floor_number INTEGER NOT NULL DEFAULT -1,
        retry_count INTEGER NOT NULL DEFAULT -1,
        updated_at INTEGER NOT NULL
      )
      """;

  private L025ParallelMazeStore() {}

  public record MazeProgress(
      int characterId, int mazeTypeKey, int maxClearStep, int abilityPoint, long updatedAt) {}

  public record RunSettlementRecord(
      int characterId,
      String runId,
      int step,
      int confirmedPoints,
      boolean timedOut,
      double rewardRate,
      boolean secretBossCleared,
      long settledAt) {}

  public record NightmareProgress(
      int characterId, int clearFloorNumber, int retryCount, long updatedAt) {}

  public static void ensureSchema(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_MAZE_PROGRESS_SQL);
      st.execute(CREATE_RUN_SETTLEMENT_SQL);
      st.execute(CREATE_NIGHTMARE_PROGRESS_SQL);
    }
  }

  public static MazeProgress loadMazeProgress(Connection conn, int characterId, int mazeTypeKey)
      throws SQLException {
    validateCharacterId(characterId);
    String sql =
        "SELECT max_clear_step, ability_point, updated_at "
            + "FROM l025_parallel_maze_progress WHERE character_id = ? AND maze_type_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, mazeTypeKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new MazeProgress(characterId, mazeTypeKey, 0, 0, 0L);
        }
        return new MazeProgress(
            characterId, mazeTypeKey, rs.getInt(1), rs.getInt(2), rs.getLong(3));
      }
    }
  }

  public static List<MazeProgress> loadAllMazeProgress(Connection conn, int characterId)
      throws SQLException {
    validateCharacterId(characterId);
    String sql =
        "SELECT maze_type_key, max_clear_step, ability_point, updated_at "
            + "FROM l025_parallel_maze_progress WHERE character_id = ? ORDER BY maze_type_key ASC";
    List<MazeProgress> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(
              new MazeProgress(
                  characterId, rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getLong(4)));
        }
      }
    }
    return List.copyOf(rows);
  }

  public static void upsertMazeProgress(
      Connection conn,
      int characterId,
      int mazeTypeKey,
      int maxClearStep,
      int abilityPoint,
      long updatedAt)
      throws SQLException {
    validateCharacterId(characterId);
    if (maxClearStep < 0 || abilityPoint < 0) {
      throw new IllegalArgumentException("Maze progress values must be non-negative");
    }
    String sql =
        """
        INSERT INTO l025_parallel_maze_progress(
          character_id, maze_type_key, max_clear_step, ability_point, updated_at
        ) VALUES(?, ?, ?, ?, ?)
        ON CONFLICT(character_id, maze_type_key) DO UPDATE SET
          max_clear_step = excluded.max_clear_step,
          ability_point = excluded.ability_point,
          updated_at = excluded.updated_at
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, mazeTypeKey);
      ps.setInt(3, maxClearStep);
      ps.setInt(4, abilityPoint);
      ps.setLong(5, updatedAt);
      ps.executeUpdate();
    }
  }

  public static boolean tryInsertRunSettlement(Connection conn, RunSettlementRecord record)
      throws SQLException {
    Objects.requireNonNull(record, "record");
    validateCharacterId(record.characterId());
    if (record.runId() == null || record.runId().isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
    String sql =
        """
        INSERT OR IGNORE INTO l025_maze_run_settlement(
          character_id, run_id, step, confirmed_points,
          timed_out, reward_rate, secret_boss_cleared, settled_at
        ) VALUES(?, ?, ?, ?, ?, ?, ?, ?)
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, record.characterId());
      ps.setString(2, record.runId());
      ps.setInt(3, record.step());
      ps.setInt(4, record.confirmedPoints());
      ps.setInt(5, record.timedOut() ? 1 : 0);
      ps.setDouble(6, record.rewardRate());
      ps.setInt(7, record.secretBossCleared() ? 1 : 0);
      ps.setLong(8, record.settledAt());
      return ps.executeUpdate() == 1;
    }
  }

  public static RunSettlementRecord findRunSettlement(
      Connection conn, int characterId, String runId) throws SQLException {
    validateCharacterId(characterId);
    if (runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
    String sql =
        "SELECT step, confirmed_points, timed_out, reward_rate, secret_boss_cleared, settled_at "
            + "FROM l025_maze_run_settlement WHERE character_id = ? AND run_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RunSettlementRecord(
            characterId,
            runId,
            rs.getInt(1),
            rs.getInt(2),
            rs.getInt(3) != 0,
            rs.getDouble(4),
            rs.getInt(5) != 0,
            rs.getLong(6));
      }
    }
  }

  public static NightmareProgress loadNightmareProgress(Connection conn, int characterId)
      throws SQLException {
    validateCharacterId(characterId);
    String sql =
        "SELECT clear_floor_number, retry_count, updated_at "
            + "FROM l025_nightmare_progress WHERE character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new NightmareProgress(
              characterId, DEFAULT_NIGHTMARE_FLOOR, DEFAULT_NIGHTMARE_RETRY, 0L);
        }
        return new NightmareProgress(characterId, rs.getInt(1), rs.getInt(2), rs.getLong(3));
      }
    }
  }

  public static void upsertNightmareProgress(
      Connection conn, int characterId, int clearFloorNumber, int retryCount, long updatedAt)
      throws SQLException {
    validateCharacterId(characterId);
    String sql =
        """
        INSERT INTO l025_nightmare_progress(
          character_id, clear_floor_number, retry_count, updated_at
        ) VALUES(?, ?, ?, ?)
        ON CONFLICT(character_id) DO UPDATE SET
          clear_floor_number = excluded.clear_floor_number,
          retry_count = excluded.retry_count,
          updated_at = excluded.updated_at
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, clearFloorNumber);
      ps.setInt(3, retryCount);
      ps.setLong(4, updatedAt);
      ps.executeUpdate();
    }
  }

  /**
   * Outputs dynamic role overrides strictly matching RoleDynamicNativeCodec.java:L233-L237
   * (NightmareStageSpecificInfo) and L324-L334 (ParallelMazeInfos).
   *
   * <p>Strictly read-only: checks table existence before querying and never executes schema DDL.
   */
  public static Map<String, Object> buildRoleDynamicOverrides(Connection conn, int characterId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    validateCharacterId(characterId);
    List<MazeProgress> mazeRows =
        TradeModels.tableExists(conn, "l025_parallel_maze_progress")
            ? loadAllMazeProgress(conn, characterId)
            : List.of();
    List<Map<String, Object>> parallelMazeInfos = new ArrayList<>(mazeRows.size());
    for (MazeProgress row : mazeRows) {
      Map<String, Object> valueObj = new LinkedHashMap<>();
      valueObj.put("MaxClearStep", (long) row.maxClearStep());
      valueObj.put("AbilityPoint", (long) row.abilityPoint());

      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("Key", (long) row.mazeTypeKey());
      entry.put("Value", valueObj);
      parallelMazeInfos.add(entry);
    }

    NightmareProgress nightmare =
        TradeModels.tableExists(conn, "l025_nightmare_progress")
            ? loadNightmareProgress(conn, characterId)
            : new NightmareProgress(
                characterId, DEFAULT_NIGHTMARE_FLOOR, DEFAULT_NIGHTMARE_RETRY, 0L);
    Map<String, Object> nightmareInfo = new LinkedHashMap<>();
    nightmareInfo.put("ClearFloorNumber", (long) nightmare.clearFloorNumber());
    nightmareInfo.put("RetryCount", (long) nightmare.retryCount());

    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("ParallelMazeInfos", parallelMazeInfos);
    overrides.put("NightmareStageSpecificInfo", nightmareInfo);
    return overrides;
  }

  private static void validateCharacterId(int characterId) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
  }
}
