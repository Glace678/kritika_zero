/* 【模块职责】管理平行迷宫进度、幂等结算单与噩梦进度三张独立 SQLite 表及动态角色快照投影。
 * 【上游入口与下游输出】L025ParallelMazeRuntime_PR1403 读写结算与进度，RoleSaveProjection 接线调用 buildRoleDynamicOverrides。
 * 【线程模型与不变量】无状态持久化工具类，所有写操作复用调用方连接/事务；(character_id, run_id) 主键保证防重领。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或动态映射字段后运行 build.py 与 L025ParallelMazeRuntimeTest。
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

public final class L025ParallelMazeStore_PR1403 {
  public static final int DEFAULT_NIGHTMARE_VALUE = -1;

  private static final String DDL_PROGRESS =
      "CREATE TABLE IF NOT EXISTS l025_parallel_maze_progress ("
          + "character_id INTEGER NOT NULL,"
          + "maze_type_key INTEGER NOT NULL,"
          + "max_clear_step INTEGER NOT NULL DEFAULT 0,"
          + "ability_point INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, maze_type_key))";

  private static final String DDL_SETTLEMENT =
      "CREATE TABLE IF NOT EXISTS l025_maze_run_settlement ("
          + "character_id INTEGER NOT NULL,"
          + "run_id TEXT NOT NULL,"
          + "step INTEGER NOT NULL,"
          + "confirmed_points INTEGER NOT NULL,"
          + "timed_out INTEGER NOT NULL,"
          + "reward_rate REAL NOT NULL,"
          + "secret_boss_cleared INTEGER NOT NULL,"
          + "settled_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, run_id))";

  private static final String DDL_NIGHTMARE =
      "CREATE TABLE IF NOT EXISTS l025_nightmare_progress ("
          + "character_id INTEGER NOT NULL PRIMARY KEY,"
          + "clear_floor_number INTEGER NOT NULL DEFAULT -1,"
          + "retry_count INTEGER NOT NULL DEFAULT -1,"
          + "updated_at INTEGER NOT NULL)";

  public record MazeProgress(
      int mazeTypeKey, int maxClearStep, int abilityPoint, long updatedAt) {}

  public record NightmareProgress(int clearFloorNumber, int retryCount, long updatedAt) {}

  public record SettlementRecord(
      int characterId,
      String runId,
      int step,
      int confirmedPoints,
      boolean timedOut,
      double rewardRate,
      boolean secretBossCleared,
      long settledAt) {
    public SettlementRecord {
      if (characterId <= 0 || runId == null || runId.isBlank() || step <= 0) {
        throw new IllegalArgumentException("Invalid maze settlement identity");
      }
      if (confirmedPoints < 0 || !Double.isFinite(rewardRate) || rewardRate < 0.0) {
        throw new IllegalArgumentException("Invalid maze settlement metrics");
      }
    }
  }

  public void ensureSchema(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(DDL_PROGRESS);
      stmt.execute(DDL_SETTLEMENT);
      stmt.execute(DDL_NIGHTMARE);
    }
  }

  public Map<Integer, MazeProgress> loadMazeProgress(Connection conn, int characterId)
      throws SQLException {
    requireCharacter(conn, characterId);
    ensureSchema(conn);
    String sql =
        "SELECT maze_type_key, max_clear_step, ability_point, updated_at "
            + "FROM l025_parallel_maze_progress "
            + "WHERE character_id = ? ORDER BY maze_type_key ASC";
    Map<Integer, MazeProgress> result = new LinkedHashMap<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int typeKey = rs.getInt(1);
          result.put(typeKey, new MazeProgress(typeKey, rs.getInt(2), rs.getInt(3), rs.getLong(4)));
        }
      }
    }
    return result;
  }

  public MazeProgress loadMazeProgressForType(Connection conn, int characterId, int mazeTypeKey)
      throws SQLException {
    requireCharacter(conn, characterId);
    String sql =
        "SELECT max_clear_step, ability_point, updated_at "
            + "FROM l025_parallel_maze_progress "
            + "WHERE character_id = ? AND maze_type_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, mazeTypeKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new MazeProgress(mazeTypeKey, rs.getInt(1), rs.getInt(2), rs.getLong(3));
      }
    }
  }

  public MazeProgress upsertMazeProgress(
      Connection conn,
      int characterId,
      int mazeTypeKey,
      int clearedStep,
      int abilityPointDelta,
      int maxAbilityPointLimit,
      long updatedAt)
      throws SQLException {
    requireCharacter(conn, characterId);
    if (clearedStep < 0 || abilityPointDelta < 0 || maxAbilityPointLimit <= 0) {
      throw new IllegalArgumentException("Invalid maze progress update parameters");
    }
    MazeProgress existing = loadMazeProgressForType(conn, characterId, mazeTypeKey);
    int prevStep = existing == null ? 0 : existing.maxClearStep();
    int prevAbility = existing == null ? 0 : existing.abilityPoint();
    int nextStep = Math.max(prevStep, clearedStep);
    int nextAbility = safeAddCapped(prevAbility, abilityPointDelta, maxAbilityPointLimit);
    String sql =
        "INSERT INTO l025_parallel_maze_progress"
            + "(character_id, maze_type_key, max_clear_step, ability_point, updated_at) "
            + "VALUES(?,?,?,?,?) "
            + "ON CONFLICT(character_id, maze_type_key) DO UPDATE SET "
            + "max_clear_step = excluded.max_clear_step,"
            + "ability_point = excluded.ability_point,"
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, mazeTypeKey);
      ps.setInt(3, nextStep);
      ps.setInt(4, nextAbility);
      ps.setLong(5, updatedAt);
      ps.executeUpdate();
    }
    return new MazeProgress(mazeTypeKey, nextStep, nextAbility, updatedAt);
  }

  public SettlementRecord findSettlement(Connection conn, int characterId, String runId)
      throws SQLException {
    requireCharacter(conn, characterId);
    if (runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
    String sql =
        "SELECT step, confirmed_points, timed_out, reward_rate, secret_boss_cleared, settled_at "
            + "FROM l025_maze_run_settlement "
            + "WHERE character_id = ? AND run_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SettlementRecord(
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

  public boolean insertSettlementIdempotent(Connection conn, SettlementRecord record)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    Objects.requireNonNull(record, "record");
    String sql =
        "INSERT OR IGNORE INTO l025_maze_run_settlement("
            + "character_id, run_id, step, confirmed_points, timed_out, "
            + "reward_rate, secret_boss_cleared, settled_at) "
            + "VALUES(?,?,?,?,?,?,?,?)";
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

  public NightmareProgress loadNightmareProgress(Connection conn, int characterId)
      throws SQLException {
    requireCharacter(conn, characterId);
    ensureSchema(conn);
    String sql =
        "SELECT clear_floor_number, retry_count, updated_at "
            + "FROM l025_nightmare_progress WHERE character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new NightmareProgress(rs.getInt(1), rs.getInt(2), rs.getLong(3));
      }
    }
  }

  public NightmareProgress upsertNightmareProgress(
      Connection conn, int characterId, int clearFloorNumber, int retryCount, long updatedAt)
      throws SQLException {
    requireCharacter(conn, characterId);
    ensureSchema(conn);
    NightmareProgress existing = loadNightmareProgress(conn, characterId);
    int nextFloor =
        existing == null ? clearFloorNumber : Math.max(existing.clearFloorNumber(), clearFloorNumber);
    String sql =
        "INSERT INTO l025_nightmare_progress("
            + "character_id, clear_floor_number, retry_count, updated_at) "
            + "VALUES(?,?,?,?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "clear_floor_number = excluded.clear_floor_number,"
            + "retry_count = excluded.retry_count,"
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, nextFloor);
      ps.setInt(3, retryCount);
      ps.setLong(4, updatedAt);
      ps.executeUpdate();
    }
    return new NightmareProgress(nextFloor, retryCount, updatedAt);
  }

  /**
   * Outputs dynamic role overrides strictly matching RoleDynamicNativeCodec.java:L233-L237 and
   * L324-L334 for ParallelMazeInfos and NightmareStageSpecificInfo.
   */
  public Map<String, Object> buildRoleDynamicOverrides(Connection conn, int characterId)
      throws SQLException {
    requireCharacter(conn, characterId);
    ensureSchema(conn);
    List<Map<String, Object>> mazeEntries = new ArrayList<>();
    for (MazeProgress progress : loadMazeProgress(conn, characterId).values()) {
      Map<String, Object> valueObj = new LinkedHashMap<>();
      valueObj.put("MaxClearStep", (long) progress.maxClearStep());
      valueObj.put("AbilityPoint", (long) progress.abilityPoint());
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("Key", (long) progress.mazeTypeKey());
      entry.put("Value", valueObj);
      mazeEntries.add(entry);
    }
    NightmareProgress nightmare = loadNightmareProgress(conn, characterId);
    long clearFloor =
        nightmare == null ? (long) DEFAULT_NIGHTMARE_VALUE : (long) nightmare.clearFloorNumber();
    long retryCount =
        nightmare == null ? (long) DEFAULT_NIGHTMARE_VALUE : (long) nightmare.retryCount();
    Map<String, Object> nightmareObj = new LinkedHashMap<>();
    nightmareObj.put("ClearFloorNumber", clearFloor);
    nightmareObj.put("RetryCount", retryCount);
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("ParallelMazeInfos", mazeEntries);
    overrides.put("NightmareStageSpecificInfo", nightmareObj);
    return overrides;
  }

  static int safeAddCapped(int base, int delta, int cap) {
    long sum = (long) base + (long) delta;
    if (sum >= cap) {
      return cap;
    }
    return (int) Math.max(0L, sum);
  }

  private static void requireCharacter(Connection conn, int characterId) {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
  }
}
