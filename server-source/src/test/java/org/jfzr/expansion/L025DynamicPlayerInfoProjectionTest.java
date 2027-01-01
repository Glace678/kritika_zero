// 【模块职责】验证 L025DynamicPlayerInfoProjection 空库只读安全、三组动态字段回填、线格式往返与 0x3D6C/0x282D 口径一致性。
// 【上游入口与下游输出】独立命令行 main 测试入口；使用隔离临时 SQLite 文件校验 L025DynamicPlayerInfoProjection 与 RoleDynamicNativeCodec。
// 【线程模型与不变量】单 JVM 临时库隔离执行，不触碰仓内数据库或核心类，结束后清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更动态投影结构、起始层/通关层校验或首通边界后运行本测试并确保全部断言通过。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.expansion.l025.L025ChaosFirstClearLedger;
import org.jfzr.expansion.l025.L025DynamicPlayerInfoProjection;
import org.jfzr.expansion.l025.L025DynamicPlayerInfoProjection.ArenaFloorProgress;
import org.jfzr.expansion.l025.L025ParallelMazeStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;

public final class L025DynamicPlayerInfoProjectionTest {
  private static int assertions = 0;

  private L025DynamicPlayerInfoProjectionTest() {}

  public static void main(String[] args) throws Exception {
    Class.forName("org.sqlite.JDBC");
    Path emptyDb = Files.createTempFile("l025-proj-empty-", ".db");
    Path fullDb = Files.createTempFile("l025-proj-full-", ".db");
    try {
      verifyEmptyDatabaseReadOnlySafety(emptyDb);
      verifyMazeAndNightmareCodecRoundTrip(fullDb);
      verifyRealFloorsAndDualChannelConsistency(fullDb);
      verifyInvalidArgsAndMonotonicIdempotency(fullDb);
      System.out.println(
          "L025DynamicPlayerInfoProjectionTest PASS: " + assertions + " assertions");
    } finally {
      Files.deleteIfExists(emptyDb);
      Files.deleteIfExists(fullDb);
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyEmptyDatabaseReadOnlySafety(Path emptyDb) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + emptyDb)) {
      Map<String, Object> base = RoleProtocolDefaults.dynamic();
      Map<String, Object> baseArena = (Map<String, Object>) base.get("ArenaStageSpecificInfo");
      long basePenalty = ((Number) baseArena.get("LastPenaltyTime")).longValue();
      long basePlay = ((Number) baseArena.get("LastPlayTime")).longValue();

      Map<String, Object> loginOverrides =
          L025DynamicPlayerInfoProjection.buildRoleDynamicOverrides(conn, 1001, 4, base);
      Map<String, Object> arenaQuery =
          L025DynamicPlayerInfoProjection.buildArenaInfoOverrides(conn, 1001, 4);

      check(countL025Tables(conn) == 0L, "空库只读投影不得自动建表");
      List<?> mazeInfos = (List<?>) loginOverrides.get("ParallelMazeInfos");
      check(mazeInfos != null && mazeInfos.isEmpty(), "空库 ParallelMazeInfos 应为空列表");

      Map<String, Object> nightmare =
          (Map<String, Object>) loginOverrides.get("NightmareStageSpecificInfo");
      check(Long.valueOf(-1L).equals(nightmare.get("ClearFloorNumber")), "空库噩梦层数=-1");
      check(Long.valueOf(-1L).equals(nightmare.get("RetryCount")), "空库噩梦重试=-1");

      Map<String, Object> loginArena =
          (Map<String, Object>) loginOverrides.get("ArenaStageSpecificInfo");
      check(Long.valueOf(1L).equals(loginArena.get("NeedNewArenaInfo")), "空库 0x3D6C NeedNewArenaInfo=1L");
      check(Long.valueOf(-1L).equals(loginArena.get("ClearFloorNumber")), "空库 0x3D6C ClearFloorNumber=-1L");
      check(Long.valueOf(0L).equals(loginArena.get("StartedFloorNumber")), "空库 0x3D6C StartedFloorNumber=0L");
      check(Long.valueOf(basePenalty).equals(loginArena.get("LastPenaltyTime")), "保留 LastPenaltyTime 基准");
      check(Long.valueOf(basePlay).equals(loginArena.get("LastPlayTime")), "保留 LastPlayTime 基准");

      check(Boolean.TRUE.equals(arenaQuery.get("NeedNewArenaInfo")), "空库 0x282D NeedNewArenaInfo=true");
      check(Long.valueOf(0L).equals(arenaQuery.get("ClearFloorNumber")), "空库 0x282D ClearFloorNumber=0L");
      check(Long.valueOf(0L).equals(arenaQuery.get("StartedFloorNumber")), "空库 0x282D StartedFloorNumber=0L");
      check(Long.valueOf(0L).equals(arenaQuery.get("LastSectorClearTime")), "空库 0x282D LastSectorClearTime=0L");

      Map<String, Object> decoded = roundTripDynamicPacket(base, loginOverrides);
      Map<String, Object> decodedArena =
          (Map<String, Object>) decoded.get("ArenaStageSpecificInfo");
      check(Long.valueOf(1L).equals(decodedArena.get("NeedNewArenaInfo")), "空库线格式 NeedNewArenaInfo=1L");
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyMazeAndNightmareCodecRoundTrip(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      L025ParallelMazeStore.ensureSchema(conn);
      L025ParallelMazeStore.upsertMazeProgress(conn, 2001, 3, 15, 320, 1000L);
      L025ParallelMazeStore.upsertMazeProgress(conn, 2001, 1, 5, 110, 1001L);
      L025ParallelMazeStore.upsertMazeProgress(conn, 2001, 2, 10, 240, 1002L);
      L025ParallelMazeStore.upsertNightmareProgress(conn, 2001, 9, 4, 1003L);

      Map<String, Object> base = RoleProtocolDefaults.dynamic();
      Map<String, Object> overrides =
          L025DynamicPlayerInfoProjection.buildRoleDynamicOverrides(conn, 2001, 4, base);
      Map<String, Object> decoded = roundTripDynamicPacket(base, overrides);

      List<Map<String, Object>> decodedMaze =
          (List<Map<String, Object>>) decoded.get("ParallelMazeInfos");
      check(decodedMaze.size() == 3, "平行迷宫应回填 3 条记录");
      check(Long.valueOf(1L).equals(decodedMaze.get(0).get("Key")), "Key 升序第 1 项=1");
      check(Long.valueOf(2L).equals(decodedMaze.get(1).get("Key")), "Key 升序第 2 项=2");
      check(Long.valueOf(3L).equals(decodedMaze.get(2).get("Key")), "Key 升序第 3 项=3");

      Map<String, Object> v1 = (Map<String, Object>) decodedMaze.get(0).get("Value");
      Map<String, Object> v3 = (Map<String, Object>) decodedMaze.get(2).get("Value");
      check(Long.valueOf(5L).equals(v1.get("MaxClearStep")), "Key=1 MaxClearStep=5");
      check(Long.valueOf(110L).equals(v1.get("AbilityPoint")), "Key=1 AbilityPoint=110");
      check(Long.valueOf(15L).equals(v3.get("MaxClearStep")), "Key=3 MaxClearStep=15");
      check(Long.valueOf(320L).equals(v3.get("AbilityPoint")), "Key=3 AbilityPoint=320");

      Map<String, Object> decodedNightmare =
          (Map<String, Object>) decoded.get("NightmareStageSpecificInfo");
      check(Long.valueOf(9L).equals(decodedNightmare.get("ClearFloorNumber")), "噩梦层数往返=9");
      check(Long.valueOf(4L).equals(decodedNightmare.get("RetryCount")), "噩梦重试次数往返=4");
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyRealFloorsAndDualChannelConsistency(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      L025ChaosFirstClearLedger.ensureSchema(conn);
      L025DynamicPlayerInfoProjection.ensureSchema(conn);

      // 场景 A: 仅有旧混沌进度无 started_floor 记录时安全回退 StartedFloorNumber=1
      L025ChaosFirstClearLedger.recordClearedFloorInTx(conn, 3001, 4, 7, 2000L);
      Map<String, Object> legacyLogin =
          L025DynamicPlayerInfoProjection.buildRoleDynamicOverrides(
              conn, 3001, 4, RoleProtocolDefaults.dynamic());
      Map<String, Object> legacyQuery =
          L025DynamicPlayerInfoProjection.buildArenaInfoOverrides(conn, 3001, 4);
      Map<String, Object> legacyArena =
          (Map<String, Object>) legacyLogin.get("ArenaStageSpecificInfo");
      check(Long.valueOf(7L).equals(legacyArena.get("ClearFloorNumber")), "兼容旧库 ClearFloorNumber=7");
      check(Long.valueOf(1L).equals(legacyArena.get("StartedFloorNumber")), "兼容旧库回退 StartedFloorNumber=1");
      check(Long.valueOf(1L).equals(legacyQuery.get("StartedFloorNumber")), "0x282D 旧库回退 StartedFloorNumber=1");

      // 场景 B: 第 5 层开打通关第 8 层，首通跳领 1/2/4 层（连续边界应为 2）
      int charId = 3002;
      int difficulty = 109;
      L025ChaosFirstClearLedger.recordClearedFloorInTx(conn, charId, difficulty, 8, 3000L);
      insertClaimRow(conn, charId, difficulty, 1, 3001L);
      insertClaimRow(conn, charId, difficulty, 2, 3002L);
      insertClaimRow(conn, charId, difficulty, 4, 3003L);
      L025DynamicPlayerInfoProjection.recordFloorProgressInTx(
          conn, charId, 5, 8, 137L, 900_000_000L, 800_000_000L, 2L, 3005L);

      Map<String, Object> base = RoleProtocolDefaults.dynamic();
      Map<String, Object> loginOverrides =
          L025DynamicPlayerInfoProjection.buildRoleDynamicOverrides(conn, charId, difficulty, base);
      Map<String, Object> queryOverrides =
          L025DynamicPlayerInfoProjection.buildArenaInfoOverrides(conn, charId, difficulty);
      Map<String, Object> loginArena =
          (Map<String, Object>) loginOverrides.get("ArenaStageSpecificInfo");

      assertArenaChannelsAligned(loginArena, queryOverrides, 137L, 8L, 5L, 2L);
      check(Long.valueOf(900_000_000L).equals(loginArena.get("LastPlayTime")), "保留真实 LastPlayTime");
      check(Long.valueOf(800_000_000L).equals(loginArena.get("LastPenaltyTime")), "保留真实 LastPenaltyTime");
      check(Long.valueOf(2L).equals(loginArena.get("SectorChangeType")), "保留真实 SectorChangeType");

      Map<String, Object> decoded = roundTripDynamicPacket(base, loginOverrides);
      Map<String, Object> decodedArena =
          (Map<String, Object>) decoded.get("ArenaStageSpecificInfo");
      check(Long.valueOf(137L).equals(decodedArena.get("LastSectorClearTime")), "线格式 LastSectorClearTime=137");
      check(Long.valueOf(8L).equals(decodedArena.get("ClearFloorNumber")), "线格式 ClearFloorNumber=8");
      check(Long.valueOf(5L).equals(decodedArena.get("StartedFloorNumber")), "线格式 StartedFloorNumber=5");
      check(Long.valueOf(2L).equals(decodedArena.get("OneTimeRewardSectorWhenStarted")), "线格式 OneTimeRewardSectorWhenStarted=2");
      check(Long.valueOf(2L).equals(decodedArena.get("OneTimeRewardSector")), "线格式 OneTimeRewardSector=2");
      check(Long.valueOf(0L).equals(decodedArena.get("NeedNewArenaInfo")), "线格式 NeedNewArenaInfo=0L");

      // 场景 C: 跳层续打第 12 层开打通关第 18 层
      L025DynamicPlayerInfoProjection.recordFloorProgressInTx(
          conn, charId, 12, 18, 215L, 950_000_000L, 800_000_000L, 3L, 4000L);
      Map<String, Object> login18 =
          L025DynamicPlayerInfoProjection.buildRoleDynamicOverrides(conn, charId, difficulty, base);
      Map<String, Object> query18 =
          L025DynamicPlayerInfoProjection.buildArenaInfoOverrides(conn, charId, difficulty);
      assertArenaChannelsAligned(
          (Map<String, Object>) login18.get("ArenaStageSpecificInfo"),
          query18,
          215L,
          18L,
          12L,
          2L);
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyInvalidArgsAndMonotonicIdempotency(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      L025DynamicPlayerInfoProjection.ensureSchema(conn);

      // 非法 characterId 与非法难度只读安全返回
      Map<String, Object> badCharLogin =
          L025DynamicPlayerInfoProjection.buildRoleDynamicOverrides(
              conn, 0, 4, RoleProtocolDefaults.dynamic());
      Map<String, Object> badCharQuery =
          L025DynamicPlayerInfoProjection.buildArenaInfoOverrides(conn, -5, 999);
      check(
          Long.valueOf(1L)
              .equals(((Map<String, Object>) badCharLogin.get("ArenaStageSpecificInfo")).get("NeedNewArenaInfo")),
          "非法 characterId 登录投影安全回退 NeedNewArenaInfo=1L");
      check(Boolean.TRUE.equals(badCharQuery.get("NeedNewArenaInfo")), "非法 characterId 主动查询安全回退");

      // 写入边界参数显式拒绝
      expectIllegalArg(() -> L025DynamicPlayerInfoProjection.recordFloorProgressInTx(
          conn, 0, 1, 5, 30L, 1L, 0L, 0L, 100L), "characterId <= 0 必须拒绝");
      expectIllegalArg(() -> L025DynamicPlayerInfoProjection.recordFloorProgressInTx(
          conn, 4001, -1, 5, 30L, 1L, 0L, 0L, 100L), "负 startedFloor 必须拒绝");
      expectIllegalArg(() -> L025DynamicPlayerInfoProjection.recordFloorProgressInTx(
          conn, 4001, 1, -2, 30L, 1L, 0L, 0L, 100L), "负 clearedFloor 必须拒绝");
      expectIllegalArg(() -> L025DynamicPlayerInfoProjection.recordFloorProgressInTx(
          conn, 4001, 1, StageRankingStore.MAX_CLEAR_SECTORS + 1, 30L, 1L, 0L, 0L, 100L),
          "超界 clearedFloor 必须拒绝");
      expectIllegalArg(() -> L025DynamicPlayerInfoProjection.recordFloorProgressInTx(
          conn, 4001, 9, 8, 30L, 1L, 0L, 0L, 100L), "startedFloor > clearedFloor 必须拒绝");
      expectIllegalArg(() -> L025DynamicPlayerInfoProjection.recordFloorProgressInTx(
          conn, 4001, 1, 5, -2L, 1L, 0L, 0L, 100L), "lastSectorClearTimeSec < -1 必须拒绝");

      // 重复写入幂等与低层写入单调不降
      L025DynamicPlayerInfoProjection.recordFloorProgressInTx(
          conn, 4001, 5, 8, 120L, 500L, 100L, 1L, 1000L);
      L025DynamicPlayerInfoProjection.recordFloorProgressInTx(
          conn, 4001, 5, 8, 120L, 500L, 100L, 1L, 1000L);
      L025DynamicPlayerInfoProjection.recordFloorProgressInTx(
          conn, 4001, 1, 6, 999L, 400L, 50L, 9L, 1100L);

      ArenaFloorProgress progress =
          L025DynamicPlayerInfoProjection.loadArenaFloorProgressReadOnly(conn, 4001);
      check(progress != null, "已写入记录应可只读加载");
      check(progress.clearedFloor() == 8, "低层写入不得回退 clearedFloor");
      check(progress.startedFloor() == 5, "低层写入不得覆盖真实 startedFloor");
      check(progress.lastSectorClearTimeSec() == 120L, "低层写入不得覆盖末层耗时");
      check(progress.lastPlayTimeMicros() == 500L, "lastPlayTimeMicros 单调不降");

      // 非法难度 999 不影响已落库的真实竞技场层数
      Map<String, Object> invalidDiffQuery =
          L025DynamicPlayerInfoProjection.buildArenaInfoOverrides(conn, 4001, 999);
      check(Long.valueOf(8L).equals(invalidDiffQuery.get("ClearFloorNumber")), "非法混沌难度下仍保留真实层数");
      check(Long.valueOf(5L).equals(invalidDiffQuery.get("StartedFloorNumber")), "非法混沌难度下仍保留真实起始层");
      check(Long.valueOf(0L).equals(invalidDiffQuery.get("OneTimeRewardSector")), "非法混沌难度首通边界安全为 0");
    }
  }

  private static void assertArenaChannelsAligned(
      Map<String, Object> loginArena,
      Map<String, Object> queryOverrides,
      long expectedClearTime,
      long expectedCleared,
      long expectedStarted,
      long expectedContiguous) {
    check(Long.valueOf(expectedClearTime).equals(loginArena.get("LastSectorClearTime")), "0x3D6C LastSectorClearTime 对齐");
    check(Long.valueOf(expectedClearTime).equals(queryOverrides.get("LastSectorClearTime")), "0x282D LastSectorClearTime 对齐");
    check(Long.valueOf(expectedCleared).equals(loginArena.get("ClearFloorNumber")), "0x3D6C ClearFloorNumber 对齐");
    check(Long.valueOf(expectedCleared).equals(queryOverrides.get("ClearFloorNumber")), "0x282D ClearFloorNumber 对齐");
    check(Long.valueOf(expectedStarted).equals(loginArena.get("StartedFloorNumber")), "0x3D6C StartedFloorNumber 对齐");
    check(Long.valueOf(expectedStarted).equals(queryOverrides.get("StartedFloorNumber")), "0x282D StartedFloorNumber 对齐");
    check(Long.valueOf(expectedContiguous).equals(loginArena.get("OneTimeRewardSectorWhenStarted")), "0x3D6C OneTimeRewardSectorWhenStarted 对齐");
    check(Long.valueOf(expectedContiguous).equals(queryOverrides.get("OneTimeRewardSectorWhenStarted")), "0x282D OneTimeRewardSectorWhenStarted 对齐");
    check(Long.valueOf(expectedContiguous).equals(loginArena.get("OneTimeRewardSector")), "0x3D6C OneTimeRewardSector 对齐");
    check(Long.valueOf(expectedContiguous).equals(queryOverrides.get("OneTimeRewardSector")), "0x282D OneTimeRewardSector 对齐");
    check(Long.valueOf(0L).equals(loginArena.get("NeedNewArenaInfo")), "0x3D6C NeedNewArenaInfo=0L");
    check(Boolean.FALSE.equals(queryOverrides.get("NeedNewArenaInfo")), "0x282D NeedNewArenaInfo=false");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> roundTripDynamicPacket(
      Map<String, Object> baseDynamic, Map<String, Object> overrides) {
    Map<String, Object> dynamic = new LinkedHashMap<>(baseDynamic);
    dynamic.putAll(overrides);
    Map<String, Object> packet = new LinkedHashMap<>();
    packet.put("AccountId", "acc-l025-proj");
    packet.put("PlayerId", "hero-l025-proj");
    packet.put("DynamicInfo", dynamic);
    byte[] encoded = RoleDynamicNativeCodec.encode(packet);
    NativeWireCodec.Decoded decoded = RoleDynamicNativeCodec.decode(encoded);
    return (Map<String, Object>) decoded.values().get("DynamicInfo");
  }

  private static void insertClaimRow(
      Connection conn, int charId, int difficulty, int floor, long claimedAt) throws Exception {
    String sql =
        "INSERT INTO "
            + L025ChaosFirstClearLedger.CLAIM_TABLE
            + " (character_id, difficulty, floor, reward_id, claimed_at) VALUES (?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, difficulty);
      ps.setInt(3, floor);
      ps.setString(4, "reward_d" + difficulty + "_f" + floor);
      ps.setLong(5, claimedAt);
      ps.executeUpdate();
    }
  }

  private static long countL025Tables(Connection conn) throws Exception {
    String sql =
        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name LIKE 'l025_%'";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }

  private static void expectIllegalArg(SqlAction action, String label) throws Exception {
    boolean thrown = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      thrown = true;
    }
    check(thrown, label);
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
    assertions++;
  }
}
