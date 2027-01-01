// 【模块职责】提供 L025 统一只读动态投影适配器与竞技场/混沌之塔真实起始层、通关层持久化状态。
// 【上游入口与下游输出】供 RoleSaveProjection(0x3D6C) 与 StageRankingStore(0x282D) 接线调用；读写 l025_arena_floor_progress 并只读汇聚三组动态表。
// 【线程模型与不变量】建表在事务外幂等执行；登录与查询入口全程只读不触写锁；写入单调不降且显式校验起始层与通关层边界。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表字段或投影结构后同步校验 RoleDynamicNativeCodec 线格式并运行 L025DynamicPlayerInfoProjectionTest。

package org.jfzr.expansion.l025;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.StageRankingStore;

public final class L025DynamicPlayerInfoProjection {
  public static final String ARENA_FLOOR_TABLE = "l025_arena_floor_progress";
  public static final int MAX_FLOOR = StageRankingStore.MAX_CLEAR_SECTORS;
  public static final long DEFAULT_LAST_SECTOR_CLEAR_TIME = -1L;

  private static final String CREATE_ARENA_FLOOR_PROGRESS_SQL =
      """
      CREATE TABLE IF NOT EXISTS l025_arena_floor_progress (
        character_id INTEGER PRIMARY KEY,
        started_floor INTEGER NOT NULL DEFAULT 0,
        cleared_floor INTEGER NOT NULL DEFAULT 0,
        last_sector_clear_time_sec INTEGER NOT NULL DEFAULT -1,
        last_play_time_micros INTEGER NOT NULL DEFAULT 0,
        last_penalty_time_micros INTEGER NOT NULL DEFAULT 0,
        sector_change_type INTEGER NOT NULL DEFAULT 0,
        updated_at INTEGER NOT NULL
      )
      """;

  private static final String UPSERT_ARENA_FLOOR_PROGRESS_SQL =
      """
      INSERT INTO l025_arena_floor_progress (
        character_id,
        started_floor,
        cleared_floor,
        last_sector_clear_time_sec,
        last_play_time_micros,
        last_penalty_time_micros,
        sector_change_type,
        updated_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(character_id) DO UPDATE SET
        started_floor = CASE
          WHEN excluded.cleared_floor > l025_arena_floor_progress.cleared_floor
            THEN excluded.started_floor
          WHEN excluded.cleared_floor = l025_arena_floor_progress.cleared_floor
            AND l025_arena_floor_progress.started_floor = 0
            AND excluded.started_floor > 0
            THEN excluded.started_floor
          ELSE l025_arena_floor_progress.started_floor
        END,
        cleared_floor = MAX(l025_arena_floor_progress.cleared_floor, excluded.cleared_floor),
        last_sector_clear_time_sec = CASE
          WHEN excluded.cleared_floor > l025_arena_floor_progress.cleared_floor
            THEN excluded.last_sector_clear_time_sec
          WHEN excluded.cleared_floor = l025_arena_floor_progress.cleared_floor
            AND l025_arena_floor_progress.last_sector_clear_time_sec < 0
            AND excluded.last_sector_clear_time_sec >= 0
            THEN excluded.last_sector_clear_time_sec
          ELSE l025_arena_floor_progress.last_sector_clear_time_sec
        END,
        last_play_time_micros = MAX(
          l025_arena_floor_progress.last_play_time_micros,
          excluded.last_play_time_micros
        ),
        last_penalty_time_micros = MAX(
          l025_arena_floor_progress.last_penalty_time_micros,
          excluded.last_penalty_time_micros
        ),
        sector_change_type = CASE
          WHEN excluded.cleared_floor >= l025_arena_floor_progress.cleared_floor
            THEN excluded.sector_change_type
          ELSE l025_arena_floor_progress.sector_change_type
        END,
        updated_at = MAX(l025_arena_floor_progress.updated_at, excluded.updated_at)
      """;

  private L025DynamicPlayerInfoProjection() {}

  public record ArenaFloorProgress(
      int characterId,
      int startedFloor,
      int clearedFloor,
      long lastSectorClearTimeSec,
      long lastPlayTimeMicros,
      long lastPenaltyTimeMicros,
      long sectorChangeType,
      long updatedAt) {}

  private record UnifiedArenaState(
      boolean hasProgress,
      int clearedFloor,
      int startedFloor,
      int contiguousClaimedFloor,
      long lastSectorClearTimeSec,
      long lastPlayTimeMicros,
      long lastPenaltyTimeMicros,
      long sectorChangeType) {}

  /** 事务外幂等建表，严禁在登录只读热路径调用。 */
  public static void ensureSchema(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_ARENA_FLOOR_PROGRESS_SQL);
    }
  }

  /** 在调用方写事务内单调不降地记录真实起始层与通关层，拒绝非法入参。 */
  public static void recordFloorProgressInTx(
      Connection conn,
      int characterId,
      int startedFloor,
      int clearedFloor,
      long lastSectorClearTimeSec,
      long lastPlayTimeMicros,
      long lastPenaltyTimeMicros,
      long sectorChangeType,
      long updatedAt)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    validateFloorWriteArgs(
        characterId,
        startedFloor,
        clearedFloor,
        lastSectorClearTimeSec,
        lastPlayTimeMicros,
        lastPenaltyTimeMicros,
        sectorChangeType);
    try (PreparedStatement ps = conn.prepareStatement(UPSERT_ARENA_FLOOR_PROGRESS_SQL)) {
      ps.setInt(1, characterId);
      ps.setInt(2, startedFloor);
      ps.setInt(3, clearedFloor);
      ps.setLong(4, lastSectorClearTimeSec);
      ps.setLong(5, lastPlayTimeMicros);
      ps.setLong(6, lastPenaltyTimeMicros);
      ps.setLong(7, sectorChangeType);
      ps.setLong(8, Math.max(0L, updatedAt));
      ps.executeUpdate();
    }
  }

  /** 只读查询角色真实层数记录；缺表、非法角色号或无记录时返回 null。 */
  public static ArenaFloorProgress loadArenaFloorProgressReadOnly(Connection conn, int characterId)
      throws SQLException {
    if (conn == null || characterId <= 0 || !TradeModels.tableExists(conn, ARENA_FLOOR_TABLE)) {
      return null;
    }
    String sql =
        "SELECT started_floor, cleared_floor, last_sector_clear_time_sec, "
            + "last_play_time_micros, last_penalty_time_micros, sector_change_type, updated_at "
            + "FROM "
            + ARENA_FLOOR_TABLE
            + " WHERE character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ArenaFloorProgress(
            characterId,
            Math.max(0, rs.getInt(1)),
            Math.max(0, rs.getInt(2)),
            rs.getLong(3),
            Math.max(0L, rs.getLong(4)),
            Math.max(0L, rs.getLong(5)),
            Math.max(0L, rs.getLong(6)),
            Math.max(0L, rs.getLong(7)));
      }
    }
  }

  /**
   * 登录 0x3D6C 只读叠加入口，严格匹配 RoleDynamicNativeCodec.java:L233-L237、L268-L284、L324-L334。
   */
  public static Map<String, Object> buildRoleDynamicOverrides(
      Connection conn,
      int characterId,
      int activeChaosDifficulty,
      Map<String, Object> baseDynamicValues)
      throws SQLException {
    Map<String, Object> overrides =
        new LinkedHashMap<>(L025ParallelMazeStore.buildRoleDynamicOverrides(conn, characterId));
    UnifiedArenaState state = resolveUnifiedArenaState(conn, characterId, activeChaosDifficulty);
    overrides.put("ArenaStageSpecificInfo", buildLoginArenaMap(state, baseDynamicValues));
    return overrides;
  }

  /**
   * 主动查询 0x282D 投影入口，与登录投影共用同一真实层数与连续首通领奖计算逻辑，
   * 对齐 StageRankingStore.java:L398-L403 消费契约（NeedNewArenaInfo 为 Boolean）。
   */
  public static Map<String, Object> buildArenaInfoOverrides(
      Connection conn, int characterId, int activeChaosDifficulty) throws SQLException {
    UnifiedArenaState state = resolveUnifiedArenaState(conn, characterId, activeChaosDifficulty);
    return toArenaInfoMap(state);
  }

  /** 供持有 P12WaveStateDao 的调用方在只读上下文中直接委派 0x282D 投影。 */
  public static Map<String, Object> buildArenaInfoOverrides(
      P12WaveStateDao dao, int characterId, int activeChaosDifficulty) {
    if (dao == null || characterId <= 0) {
      return toArenaInfoMap(emptyArenaState());
    }
    return dao.runRead(conn -> buildArenaInfoOverrides(conn, characterId, activeChaosDifficulty));
  }

  private static UnifiedArenaState resolveUnifiedArenaState(
      Connection conn, int characterId, int activeChaosDifficulty) throws SQLException {
    if (conn == null || characterId <= 0) {
      return emptyArenaState();
    }
    L025ChaosFirstClearLedger.SectorProjection chaosProjection =
        L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(
            conn, characterId, activeChaosDifficulty);
    ArenaFloorProgress floorProgress = loadArenaFloorProgressReadOnly(conn, characterId);
    int floorCleared = floorProgress != null ? floorProgress.clearedFloor() : 0;
    int clearedFloor = Math.max(floorCleared, chaosProjection.clearedFloor());
    int startedFloor = resolveStartedFloor(floorProgress, clearedFloor);
    int contiguousClaimed = chaosProjection.contiguousClaimedFloor();
    boolean hasProgress = clearedFloor > 0 || contiguousClaimed > 0;
    long clearTimeSec = resolveClearTimeSec(floorProgress, clearedFloor);
    long playMicros = floorProgress != null ? floorProgress.lastPlayTimeMicros() : 0L;
    long penaltyMicros = floorProgress != null ? floorProgress.lastPenaltyTimeMicros() : 0L;
    long changeType = floorProgress != null ? floorProgress.sectorChangeType() : 0L;
    return new UnifiedArenaState(
        hasProgress,
        clearedFloor,
        startedFloor,
        contiguousClaimed,
        clearTimeSec,
        playMicros,
        penaltyMicros,
        changeType);
  }

  private static int resolveStartedFloor(ArenaFloorProgress floorProgress, int clearedFloor) {
    if (clearedFloor <= 0) {
      return 0;
    }
    if (floorProgress != null && floorProgress.startedFloor() > 0) {
      return Math.min(floorProgress.startedFloor(), clearedFloor);
    }
    return 1;
  }

  private static long resolveClearTimeSec(ArenaFloorProgress floorProgress, int clearedFloor) {
    if (floorProgress != null && floorProgress.lastSectorClearTimeSec() >= 0L) {
      return floorProgress.lastSectorClearTimeSec();
    }
    return clearedFloor > 0 ? 0L : DEFAULT_LAST_SECTOR_CLEAR_TIME;
  }

  private static Map<String, Object> buildLoginArenaMap(
      UnifiedArenaState state, Map<String, Object> baseDynamicValues) {
    Map<?, ?> baseArena = extractBaseArenaMap(baseDynamicValues);
    long basePenalty = readLong(baseArena, "LastPenaltyTime", 0L);
    long basePlay = readLong(baseArena, "LastPlayTime", 0L);
    long baseChangeType = readLong(baseArena, "SectorChangeType", 0L);
    long penaltyTime =
        state.lastPenaltyTimeMicros() > 0L ? state.lastPenaltyTimeMicros() : basePenalty;
    long playTime = state.lastPlayTimeMicros() > 0L ? state.lastPlayTimeMicros() : basePlay;
    long changeType = state.hasProgress() ? state.sectorChangeType() : baseChangeType;

    LinkedHashMap<String, Object> info = new LinkedHashMap<>();
    if (!state.hasProgress()) {
      info.put("LastSectorClearTime", readLong(baseArena, "LastSectorClearTime", -1L));
      info.put("ClearFloorNumber", readLong(baseArena, "ClearFloorNumber", -1L));
      info.put("StartedFloorNumber", readLong(baseArena, "StartedFloorNumber", 0L));
      info.put(
          "OneTimeRewardSectorWhenStarted",
          readLong(baseArena, "OneTimeRewardSectorWhenStarted", 0L));
      info.put("OneTimeRewardSector", readLong(baseArena, "OneTimeRewardSector", -1L));
      info.put("NeedNewArenaInfo", 1L);
    } else {
      info.put("LastSectorClearTime", Math.max(0L, state.lastSectorClearTimeSec()));
      info.put("ClearFloorNumber", (long) state.clearedFloor());
      info.put("StartedFloorNumber", (long) state.startedFloor());
      info.put("OneTimeRewardSectorWhenStarted", (long) state.contiguousClaimedFloor());
      info.put("OneTimeRewardSector", (long) state.contiguousClaimedFloor());
      info.put("NeedNewArenaInfo", state.clearedFloor() == 0 ? 1L : 0L);
    }
    info.put("LastPenaltyTime", penaltyTime);
    info.put("LastPlayTime", playTime);
    info.put("SectorChangeType", changeType);
    return info;
  }

  private static Map<String, Object> toArenaInfoMap(UnifiedArenaState state) {
    LinkedHashMap<String, Object> overrides = new LinkedHashMap<>();
    long clearTimeSec =
        state.lastSectorClearTimeSec() >= 0L ? state.lastSectorClearTimeSec() : 0L;
    overrides.put("LastSectorClearTime", clearTimeSec);
    overrides.put("ClearFloorNumber", (long) state.clearedFloor());
    overrides.put("StartedFloorNumber", (long) state.startedFloor());
    overrides.put("OneTimeRewardSectorWhenStarted", (long) state.contiguousClaimedFloor());
    overrides.put("OneTimeRewardSector", (long) state.contiguousClaimedFloor());
    overrides.put("NeedNewArenaInfo", state.clearedFloor() == 0);
    return overrides;
  }

  private static UnifiedArenaState emptyArenaState() {
    return new UnifiedArenaState(false, 0, 0, 0, DEFAULT_LAST_SECTOR_CLEAR_TIME, 0L, 0L, 0L);
  }

  private static Map<?, ?> extractBaseArenaMap(Map<String, Object> baseDynamicValues) {
    if (baseDynamicValues == null) {
      return null;
    }
    Object raw = baseDynamicValues.get("ArenaStageSpecificInfo");
    return raw instanceof Map<?, ?> map ? map : null;
  }

  private static long readLong(Map<?, ?> map, String key, long fallback) {
    if (map == null) {
      return fallback;
    }
    Object value = map.get(key);
    return value instanceof Number number ? number.longValue() : fallback;
  }

  private static void validateFloorWriteArgs(
      int characterId,
      int startedFloor,
      int clearedFloor,
      long lastSectorClearTimeSec,
      long lastPlayTimeMicros,
      long lastPenaltyTimeMicros,
      long sectorChangeType) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
    if (startedFloor < 0 || startedFloor > MAX_FLOOR) {
      throw new IllegalArgumentException("startedFloor out of bounds: " + startedFloor);
    }
    if (clearedFloor < 0 || clearedFloor > MAX_FLOOR) {
      throw new IllegalArgumentException("clearedFloor out of bounds: " + clearedFloor);
    }
    if (startedFloor > clearedFloor) {
      throw new IllegalArgumentException(
          "startedFloor (" + startedFloor + ") must not exceed clearedFloor (" + clearedFloor + ")");
    }
    if (lastSectorClearTimeSec < DEFAULT_LAST_SECTOR_CLEAR_TIME) {
      throw new IllegalArgumentException(
          "lastSectorClearTimeSec must be >= -1: " + lastSectorClearTimeSec);
    }
    if (lastPlayTimeMicros < 0L || lastPenaltyTimeMicros < 0L || sectorChangeType < 0L) {
      throw new IllegalArgumentException("timestamps and sectorChangeType must be non-negative");
    }
  }
}
