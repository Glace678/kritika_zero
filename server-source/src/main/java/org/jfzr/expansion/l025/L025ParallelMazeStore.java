/* 【模块职责】维护平行迷宫统一进度表、幂等结算流水与噩梦进度的 SQLite 持久化及只读动态快照投影。
 * 【上游入口与下游输出】供 L025ParallelMazeRuntime、L025ParallelMazeEntryGuard 与 RoleSaveProjection 调用；读写三张 l025 表。
 * 【线程模型与不变量】无共享可变实例状态；ensureSchema 必须在写事务外调用；只读查询严格零写锁，进度更新单调不回退。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或动态投影字段后运行 build.py 与 L025ParallelMazeRuntimeTest。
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
import org.jfzr.data.Database;

public final class L025ParallelMazeStore {
  public static final int DEFAULT_NIGHTMARE_FLOOR = -1;
  public static final int DEFAULT_NIGHTMARE_RETRY = -1;

  static final String TABLE_PROGRESS = "l025_parallel_maze_progress";
  static final String TABLE_SETTLEMENT = "l025_maze_run_settlement";
  static final String TABLE_NIGHTMARE = "l025_nightmare_progress";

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
        maze_type_key INTEGER NOT NULL DEFAULT 0,
        step INTEGER NOT NULL,
        cleared INTEGER NOT NULL DEFAULT 1,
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
      int mazeTypeKey,
      int step,
      boolean cleared,
      int confirmedPoints,
      boolean timedOut,
      double rewardRate,
      boolean secretBossCleared,
      long settledAt) {
    public RunSettlementRecord {
      if (characterId <= 0 || runId == null || runId.isBlank() || step <= 0) {
        throw new IllegalArgumentException("Invalid maze settlement identity");
      }
      if (confirmedPoints < 0 || !Double.isFinite(rewardRate) || rewardRate < 0.0) {
        throw new IllegalArgumentException("Invalid maze settlement metrics");
      }
    }
  }

  public record NightmareProgress(
      int characterId, int clearFloorNumber, int retryCount, long updatedAt) {}

  /** 幂等建表与补列，必须在写事务外部调用。 */
  public static void ensureSchema(Database db) throws SQLException {
    Objects.requireNonNull(db, "db");
    try (Connection conn = db.open()) {
      ensureSchema(conn);
    }
  }

  /** 幂等建表与补列，必须在写事务外部调用。 */
  public static void ensureSchema(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (isSchemaReady(conn)) {
      return;
    }
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA busy_timeout=5000");
      st.execute(CREATE_MAZE_PROGRESS_SQL);
      st.execute(CREATE_RUN_SETTLEMENT_SQL);
      st.execute(CREATE_NIGHTMARE_PROGRESS_SQL);
    }
    ensureSettlementColumns(conn);
  }

  public static MazeProgress loadMazeProgress(Connection conn, int characterId, int mazeTypeKey)
      throws SQLException {
    requireConnAndChar(conn, characterId);
    if (!tableExists(conn, TABLE_PROGRESS)) {
      return new MazeProgress(characterId, mazeTypeKey, 0, 0, 0L);
    }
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
    requireConnAndChar(conn, characterId);
    if (!tableExists(conn, TABLE_PROGRESS)) {
      return List.of();
    }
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

  /** 聚合角色在统一进度表中的最高已通关阶梯，供入场守卫实时读取（严格只读无写锁）。 */
  public static int loadMaxClearStep(Connection conn, int characterId) throws SQLException {
    requireConnAndChar(conn, characterId);
    if (!tableExists(conn, TABLE_PROGRESS)) {
      return 0;
    }
    String sql =
        "SELECT COALESCE(MAX(max_clear_step), 0) "
            + "FROM l025_parallel_maze_progress WHERE character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
        return Math.max(0, rs.getInt(1));
      }
    }
  }

  public static void upsertMazeProgress(
      Connection conn,
      int characterId,
      int mazeTypeKey,
      int maxClearStep,
      int abilityPoint,
      long updatedAt)
      throws SQLException {
    requireConnAndChar(conn, characterId);
    if (maxClearStep < 0 || abilityPoint < 0) {
      throw new IllegalArgumentException("Maze progress values must be non-negative");
    }
    String sql =
        """
        INSERT INTO l025_parallel_maze_progress(
          character_id, maze_type_key, max_clear_step, ability_point, updated_at
        ) VALUES(?, ?, ?, ?, ?)
        ON CONFLICT(character_id, maze_type_key) DO UPDATE SET
          max_clear_step = MAX(l025_parallel_maze_progress.max_clear_step, excluded.max_clear_step),
          ability_point = MAX(l025_parallel_maze_progress.ability_point, excluded.ability_point),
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
    Objects.requireNonNull(conn, "conn");
    Objects.requireNonNull(record, "record");
    String sql =
        """
        INSERT OR IGNORE INTO l025_maze_run_settlement(
          character_id, run_id, maze_type_key, step, cleared, confirmed_points,
          timed_out, reward_rate, secret_boss_cleared, settled_at
        ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, record.characterId());
      ps.setString(2, record.runId());
      ps.setInt(3, record.mazeTypeKey());
      ps.setInt(4, record.step());
      ps.setInt(5, record.cleared() ? 1 : 0);
      ps.setInt(6, record.confirmedPoints());
      ps.setInt(7, record.timedOut() ? 1 : 0);
      ps.setDouble(8, record.rewardRate());
      ps.setInt(9, record.secretBossCleared() ? 1 : 0);
      ps.setLong(10, record.settledAt());
      return ps.executeUpdate() == 1;
    }
  }

  public static RunSettlementRecord findRunSettlement(
      Connection conn, int characterId, String runId) throws SQLException {
    requireConnAndChar(conn, characterId);
    if (runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
    if (!tableExists(conn, TABLE_SETTLEMENT)) {
      return null;
    }
    String sql =
        "SELECT maze_type_key, step, cleared, confirmed_points, timed_out, "
            + "reward_rate, secret_boss_cleared, settled_at "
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
            rs.getInt(4),
            rs.getInt(5) != 0,
            rs.getDouble(6),
            rs.getInt(7) != 0,
            rs.getLong(8));
      }
    }
  }

  public static NightmareProgress loadNightmareProgress(Connection conn, int characterId)
      throws SQLException {
    requireConnAndChar(conn, characterId);
    if (!tableExists(conn, TABLE_NIGHTMARE)) {
      return new NightmareProgress(
          characterId, DEFAULT_NIGHTMARE_FLOOR, DEFAULT_NIGHTMARE_RETRY, 0L);
    }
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
    requireConnAndChar(conn, characterId);
    String sql =
        """
        INSERT INTO l025_nightmare_progress(
          character_id, clear_floor_number, retry_count, updated_at
        ) VALUES(?, ?, ?, ?)
        ON CONFLICT(character_id) DO UPDATE SET
          clear_floor_number = MAX(
            l025_nightmare_progress.clear_floor_number, excluded.clear_floor_number),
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
   * 严格只读构建登录态动态覆盖映射，完全对齐 RoleDynamicNativeCodec.java:L233-L237
   * (NightmareStageSpecificInfo) 与 L324-L334 (ParallelMazeInfos)。
   */
  public static Map<String, Object> buildRoleDynamicOverrides(Connection conn, int characterId)
      throws SQLException {
    requireConnAndChar(conn, characterId);
    List<MazeProgress> mazeRows = loadAllMazeProgress(conn, characterId);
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

    NightmareProgress nightmare = loadNightmareProgress(conn, characterId);
    Map<String, Object> nightmareInfo = new LinkedHashMap<>();
    nightmareInfo.put("ClearFloorNumber", (long) nightmare.clearFloorNumber());
    nightmareInfo.put("RetryCount", (long) nightmare.retryCount());

    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("ParallelMazeInfos", parallelMazeInfos);
    overrides.put("NightmareStageSpecificInfo", nightmareInfo);
    return overrides;
  }

  public static int safeAddCapped(int base, int delta, int cap) {
    if (base < 0 || delta < 0 || cap < 0) {
      throw new IllegalArgumentException("Points and cap must be non-negative");
    }
    long sum = (long) base + (long) delta;
    return sum >= cap ? cap : (int) sum;
  }

  private static boolean isSchemaReady(Connection conn) throws SQLException {
    return tableExists(conn, TABLE_PROGRESS)
        && tableExists(conn, TABLE_SETTLEMENT)
        && tableExists(conn, TABLE_NIGHTMARE)
        && columnExists(conn, TABLE_SETTLEMENT, "maze_type_key")
        && columnExists(conn, TABLE_SETTLEMENT, "cleared");
  }

  private static void ensureSettlementColumns(Connection conn) throws SQLException {
    if (!columnExists(conn, TABLE_SETTLEMENT, "maze_type_key")) {
      try (Statement st = conn.createStatement()) {
        st.execute(
            "ALTER TABLE l025_maze_run_settlement ADD COLUMN maze_type_key INTEGER NOT NULL DEFAULT 0");
      }
    }
    if (!columnExists(conn, TABLE_SETTLEMENT, "cleared")) {
      try (Statement st = conn.createStatement()) {
        st.execute(
            "ALTER TABLE l025_maze_run_settlement ADD COLUMN cleared INTEGER NOT NULL DEFAULT 1");
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean columnExists(Connection conn, String tableName, String columnName)
      throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static void requireConnAndChar(Connection conn, int characterId) {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
  }
}
