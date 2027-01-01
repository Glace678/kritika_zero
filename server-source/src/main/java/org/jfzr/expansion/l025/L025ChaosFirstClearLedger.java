// 【模块职责】管理混沌之塔分难度通关进度、首通宝箱/里程碑原子防双领账本与精确位图投影。
// 【上游入口与下游输出】供 TowerSettlement、StageVisitRequests、RoleSaveProjection 挂载；读写 l025_chaos_* 表及库存/经验表。
// 【线程模型与不变量】建表在业务事务外幂等提交；校验、抢占主键、入包与经验发放在单次 BEGIN IMMEDIATE 事务内原子提交或回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更难度校验、账本结构或位图投影后运行 L025ChaosFirstClearLedgerTest 与 StageGradedRewardAtomicityRegression。

package org.jfzr.expansion.l025;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;

public final class L025ChaosFirstClearLedger {
  public static final Set<Integer> VALID_DIFFICULTIES = Set.of(4, 109, 1009);
  public static final int MAX_FLOOR = L025ChaosHiddenFloorEngine.VANILLA_MAX_FLOOR;
  public static final String EXP_EVENT_PREFIX = "l025:chaos_first:";
  public static final String PROGRESS_TABLE = "l025_chaos_difficulty_progress";
  public static final String CLAIM_TABLE = "l025_chaos_first_clear_claim";
  public static final String EXP_EVENT_TABLE = L025RewardGrantHelper.MINIMAL_EXP_EVENT_TABLE;

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS " + PROGRESS_TABLE + " ("
        + "character_id INTEGER NOT NULL, difficulty INTEGER NOT NULL, "
        + "cleared_floor INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, difficulty))",
    "CREATE TABLE IF NOT EXISTS " + CLAIM_TABLE + " ("
        + "character_id INTEGER NOT NULL, difficulty INTEGER NOT NULL, "
        + "floor INTEGER NOT NULL, reward_id TEXT NOT NULL, claimed_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, difficulty, floor))",
    L025RewardGrantHelper.EXP_EVENT_TABLE_DDL
  };

  public record FirstClearReward(
      String rewardId, String itemId, int itemCount, long expGranted) {}

  public enum ClaimStatus {
    GRANTED,
    INVALID_ARGUMENT,
    INVALID_DIFFICULTY,
    FLOOR_NOT_CLEARED,
    ALREADY_CLAIMED,
    REWARD_MISSING,
    INVENTORY_FULL,
    EXP_GRANT_FAILED
  }

  public record ClaimResult(
      boolean granted,
      ClaimStatus status,
      int difficulty,
      int floor,
      String rewardId,
      String itemId,
      int itemCount,
      long expGranted,
      List<FeatureDb.InventoryChange> inventoryChanges,
      CharacterProgressionDao.Change progressionChange) {
    static ClaimResult rejected(ClaimStatus status, int difficulty, int floor) {
      return new ClaimResult(false, status, difficulty, floor, "", "", 0, 0L, List.of(), null);
    }
  }

  public record SectorProjection(
      int difficulty,
      int clearedFloor,
      int contiguousClaimedFloor,
      int maxClaimedFloor,
      long claimedBitmapLow64,
      NavigableSet<Integer> claimedFloors,
      long updatedAtMillis,
      Map<String, Object> loginSnapshotOverrides) {
    public Map<String, Object> toArenaStageSpecificInfoMap() {
      LinkedHashMap<String, Object> info = new LinkedHashMap<>();
      info.put("ClearFloorNumber", (long) clearedFloor);
      info.put("StartedFloorNumber", clearedFloor > 0 ? 1L : 0L);
      info.put("OneTimeRewardSectorWhenStarted", (long) contiguousClaimedFloor);
      info.put("OneTimeRewardSector", (long) contiguousClaimedFloor);
      info.put("NeedNewArenaInfo", clearedFloor == 0);
      return Collections.unmodifiableMap(info);
    }
  }

  private L025ChaosFirstClearLedger() {}

  public static boolean isValidDifficulty(int difficulty) {
    return VALID_DIFFICULTIES.contains(difficulty);
  }

  public static String expEventKey(int difficulty, int floor) {
    return EXP_EVENT_PREFIX + difficulty + ":" + floor;
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
  }

  public static void ensureSchemaCommitted(P12WaveStateDao dao) {
    if (dao == null) {
      return;
    }
    dao.runAtomic(
        true,
        conn -> {
          ensureSchema(conn);
          return null;
        });
  }

  public static boolean recordClearedFloor(
      P12WaveStateDao dao, int charId, int difficulty, int clearedFloor) {
    if (dao == null
        || charId <= 0
        || !isValidDifficulty(difficulty)
        || clearedFloor <= 0
        || clearedFloor > MAX_FLOOR) {
      return false;
    }
    long now = System.currentTimeMillis();
    ensureSchemaCommitted(dao);
    return dao.runAtomic(
        true,
        conn -> {
          recordClearedFloorInTx(conn, charId, difficulty, clearedFloor, now);
          return true;
        });
  }

  public static void recordClearedFloorInTx(
      Connection conn, int charId, int difficulty, int clearedFloor, long now)
      throws SQLException {
    if (conn == null
        || charId <= 0
        || !isValidDifficulty(difficulty)
        || clearedFloor <= 0
        || clearedFloor > MAX_FLOOR) {
      return;
    }
    String sql =
        "INSERT INTO "
            + PROGRESS_TABLE
            + " (character_id, difficulty, cleared_floor, updated_at) "
            + "VALUES (?, ?, ?, ?) "
            + "ON CONFLICT(character_id, difficulty) DO UPDATE SET "
            + "cleared_floor = MAX("
            + PROGRESS_TABLE
            + ".cleared_floor, excluded.cleared_floor), "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, difficulty);
      ps.setInt(3, clearedFloor);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  public static ClaimResult claimFirstClearAtomic(
      P12WaveStateDao dao,
      int charId,
      int difficulty,
      int floor,
      String rewardId,
      String itemId,
      int itemCount,
      long expGranted) {
    return claimFirstClearAtomic(
        dao,
        charId,
        difficulty,
        floor,
        new FirstClearReward(rewardId, itemId, itemCount, expGranted));
  }

  public static ClaimResult claimFirstClearAtomic(
      P12WaveStateDao dao, int charId, int difficulty, int floor, FirstClearReward reward) {
    ClaimStatus precheck = validateClaimArgs(dao, charId, difficulty, floor, reward);
    if (precheck != null) {
      return ClaimResult.rejected(precheck, difficulty, floor);
    }
    String safeItemId = reward.itemId() == null ? "" : reward.itemId().trim();
    int safeItemCount = safeItemId.isEmpty() ? 0 : reward.itemCount();
    FirstClearReward normalized =
        new FirstClearReward(
            normalizeRewardId(reward.rewardId(), difficulty, floor),
            safeItemId,
            safeItemCount,
            reward.expGranted());
    long now = System.currentTimeMillis();
    ensureSchemaCommitted(dao);
    try {
      return dao.runAtomic(
          true, conn -> executeClaimInTx(conn, charId, difficulty, floor, normalized, now));
    } catch (BusinessRejectionException rejected) {
      return ClaimResult.rejected(classifyRejection(rejected), difficulty, floor);
    }
  }

  public static SectorProjection projectArenaAndTowerSectorState(
      P12WaveStateDao dao, int charId, int difficulty) {
    if (dao == null || charId <= 0 || !isValidDifficulty(difficulty)) {
      return emptyProjection(difficulty);
    }
    return dao.runRead(conn -> projectArenaAndTowerSectorState(conn, charId, difficulty));
  }

  public static SectorProjection projectArenaAndTowerSectorState(
      Connection conn, int charId, int difficulty) throws SQLException {
    if (conn == null || charId <= 0 || !isValidDifficulty(difficulty)) {
      return emptyProjection(difficulty);
    }
    long[] progress = readProgressReadOnly(conn, charId, difficulty);
    int clearedFloor = (int) progress[0];
    long updatedAt = progress[1];
    NavigableSet<Integer> claimedFloors = readClaimedFloorsReadOnly(conn, charId, difficulty);
    int contiguous = computeContiguousFloor(claimedFloors);
    int maxClaimed = claimedFloors.isEmpty() ? 0 : claimedFloors.last();
    long bitmapLow64 = computeBitmapLow64(claimedFloors);
    Map<String, Object> overrides =
        buildLoginSnapshotOverrides(difficulty, clearedFloor, contiguous, bitmapLow64);
    return new SectorProjection(
        difficulty,
        clearedFloor,
        contiguous,
        maxClaimed,
        bitmapLow64,
        Collections.unmodifiableNavigableSet(claimedFloors),
        updatedAt,
        overrides);
  }

  private static ClaimStatus validateClaimArgs(
      P12WaveStateDao dao, int charId, int difficulty, int floor, FirstClearReward reward) {
    if (dao == null || charId <= 0 || floor <= 0 || floor > MAX_FLOOR) {
      return ClaimStatus.INVALID_ARGUMENT;
    }
    if (!isValidDifficulty(difficulty)) {
      return ClaimStatus.INVALID_DIFFICULTY;
    }
    if (reward == null || reward.itemCount() < 0 || reward.expGranted() < 0L) {
      return ClaimStatus.REWARD_MISSING;
    }
    boolean hasItem = reward.itemId() != null && !reward.itemId().isBlank();
    if (hasItem && reward.itemCount() <= 0) {
      return ClaimStatus.REWARD_MISSING;
    }
    if (!hasItem && reward.expGranted() <= 0L) {
      return ClaimStatus.REWARD_MISSING;
    }
    return null;
  }

  private static ClaimResult executeClaimInTx(
      Connection conn, int charId, int difficulty, int floor, FirstClearReward reward, long now)
      throws SQLException {
    int clearedFloor = readClearedFloorInTx(conn, charId, difficulty);
    if (clearedFloor <= 0 || floor > clearedFloor) {
      return ClaimResult.rejected(ClaimStatus.FLOOR_NOT_CLEARED, difficulty, floor);
    }
    if (!insertClaimRowInTx(conn, charId, difficulty, floor, reward.rewardId(), now)) {
      return ClaimResult.rejected(ClaimStatus.ALREADY_CLAIMED, difficulty, floor);
    }
    CharacterProgressionDao.Change expChange = null;
    long actualExp = 0L;
    if (reward.expGranted() > 0L) {
      expChange =
          L025RewardGrantHelper.applyExpInTx(
              conn, charId, expEventKey(difficulty, floor), reward.expGranted());
      if (expChange == null || !expChange.applied() || expChange.amount() <= 0L) {
        throw new BusinessRejectionException(
            L025RewardGrantHelper.REJECT_EXP_GRANT_FAILED
                + "Exp grant did not apply for char=" + charId + " floor=" + floor);
      }
      actualExp = expChange.amount();
    }
    List<FeatureDb.InventoryChange> changes =
        L025RewardGrantHelper.grantInventoryItemStrict(
            conn, charId, reward.itemId(), reward.itemCount());
    String actualItemId = changes.isEmpty() ? "" : reward.itemId();
    int actualItemCount = changes.isEmpty() ? 0 : reward.itemCount();
    return new ClaimResult(
        true,
        ClaimStatus.GRANTED,
        difficulty,
        floor,
        reward.rewardId(),
        actualItemId,
        actualItemCount,
        actualExp,
        changes,
        expChange);
  }

  private static int readClearedFloorInTx(Connection conn, int charId, int difficulty)
      throws SQLException {
    String sql =
        "SELECT cleared_floor FROM "
            + PROGRESS_TABLE
            + " WHERE character_id = ? AND difficulty = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, difficulty);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.min(MAX_FLOOR, Math.max(0, rs.getInt(1))) : 0;
      }
    }
  }

  private static boolean insertClaimRowInTx(
      Connection conn, int charId, int difficulty, int floor, String rewardId, long now)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO "
            + CLAIM_TABLE
            + " (character_id, difficulty, floor, reward_id, claimed_at) VALUES (?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, difficulty);
      ps.setInt(3, floor);
      ps.setString(4, rewardId);
      ps.setLong(5, now);
      return ps.executeUpdate() == 1;
    }
  }

  private static long[] readProgressReadOnly(Connection conn, int charId, int difficulty)
      throws SQLException {
    if (!TradeModels.tableExists(conn, PROGRESS_TABLE)) {
      return new long[] {0L, 0L};
    }
    String sql =
        "SELECT cleared_floor, updated_at FROM "
            + PROGRESS_TABLE
            + " WHERE character_id = ? AND difficulty = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, difficulty);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new long[] {0L, 0L};
        }
        int clampedFloor = Math.min(MAX_FLOOR, Math.max(0, rs.getInt(1)));
        return new long[] {clampedFloor, Math.max(0L, rs.getLong(2))};
      }
    }
  }

  private static NavigableSet<Integer> readClaimedFloorsReadOnly(
      Connection conn, int charId, int difficulty) throws SQLException {
    NavigableSet<Integer> floors = new TreeSet<>();
    if (!TradeModels.tableExists(conn, CLAIM_TABLE)) {
      return floors;
    }
    String sql =
        "SELECT floor FROM "
            + CLAIM_TABLE
            + " WHERE character_id = ? AND difficulty = ? ORDER BY floor ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, difficulty);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int floor = rs.getInt(1);
          if (floor >= 1 && floor <= MAX_FLOOR) {
            floors.add(floor);
          }
        }
      }
    }
    return floors;
  }

  private static int computeContiguousFloor(NavigableSet<Integer> claimedFloors) {
    int contiguous = 0;
    while (claimedFloors.contains(contiguous + 1)) {
      contiguous++;
    }
    return contiguous;
  }

  private static long computeBitmapLow64(NavigableSet<Integer> claimedFloors) {
    long bitmap = 0L;
    for (int floor : claimedFloors) {
      if (floor >= 1 && floor <= MAX_FLOOR) {
        bitmap |= 1L << (floor - 1);
      }
    }
    return bitmap;
  }

  private static Map<String, Object> buildLoginSnapshotOverrides(
      int difficulty, int clearedFloor, int contiguousClaimedFloor, long bitmapLow64) {
    LinkedHashMap<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("ChaosDifficulty", (long) difficulty);
    overrides.put("ClearFloorNumber", (long) clearedFloor);
    overrides.put("StartedFloorNumber", clearedFloor > 0 ? 1L : 0L);
    overrides.put("OneTimeRewardSectorWhenStarted", (long) contiguousClaimedFloor);
    overrides.put("OneTimeRewardSector", (long) contiguousClaimedFloor);
    overrides.put("NeedNewArenaInfo", clearedFloor == 0);
    overrides.put("ClaimedFloorBitmap", bitmapLow64);
    return Collections.unmodifiableMap(overrides);
  }

  private static SectorProjection emptyProjection(int difficulty) {
    return new SectorProjection(
        difficulty,
        0,
        0,
        0,
        0L,
        Collections.emptyNavigableSet(),
        0L,
        buildLoginSnapshotOverrides(difficulty, 0, 0, 0L));
  }

  private static String normalizeRewardId(String rawRewardId, int difficulty, int floor) {
    if (rawRewardId == null || rawRewardId.isBlank()) {
      return "l025_chaos_d" + difficulty + "_f" + floor;
    }
    return rawRewardId.trim();
  }

  private static ClaimStatus classifyRejection(BusinessRejectionException rejected) {
    String message = rejected.getMessage();
    if (message != null && message.startsWith(L025RewardGrantHelper.REJECT_INVENTORY_FULL)) {
      return ClaimStatus.INVENTORY_FULL;
    }
    if (message != null && message.startsWith(L025RewardGrantHelper.REJECT_EXP_GRANT_FAILED)) {
      return ClaimStatus.EXP_GRANT_FAILED;
    }
    return ClaimStatus.REWARD_MISSING;
  }
}
