/* 【模块职责】验证 L025 平行迷宫路线绑定、防溢出积分推进、超时倍率、秘境彩蛋、结算幂等与跨重启协议还原。
 * 【上游入口与下游输出】独立命令行执行 main；使用临时磁盘 SQLite 与内存规则样例，校验全部断言并输出通过标记。
 * 【线程模型与不变量】单线程确定性随机源复现全部状态转移；测试结束清理临时数据库文件，不污染仓内状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不可删去防溢出、重放幂等、跨重启和 RoleDynamicNativeCodec 编解码断言。
 */

package org.jfzr.expansion.l025;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import org.jfzr.economy.TradeModels;
import org.jfzr.progression.social.AbilityLedger;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;

public final class L025ParallelMazeRuntimeTest {
  private static final int CHAR_ID = 10042;

  private L025ParallelMazeRuntimeTest() {}

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l025-parallel-maze-", ".db");
    try {
      seedActiveCharacterDirectory(dbFile);
      verifyRouteBindingAndSectorProgression();
      verifyTimeoutRewardRateAndAbilityCap(dbFile);
      verifySecretBossTriggerDropsAndReplayIdempotency(dbFile);
      verifyTransactionRollbackSyncsAbilityLedger(dbFile);
      verifyRestartPersistenceAndWireCodecRoundTrip(dbFile);
      verifyReadOnlyOverridesOnEmptyDb();
      System.out.println("L025ParallelMazeRuntimeTest: ALL PASSED");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void seedActiveCharacterDirectory(Path dbFile) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile);
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS account ("
              + "id INTEGER PRIMARY KEY, login TEXT NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1, delete_at TEXT)");
      st.execute("INSERT INTO account(id, login, banned) VALUES(4294967401, 'MazeHero', 0)");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, level) VALUES("
              + CHAR_ID + ", 4294967401, 0, 'MazeRunner', 70)");
    }
  }

  private static void verifyRouteBindingAndSectorProgression() {
    StageReferences.Maze maze = buildSampleMaze();
    ParallelMazeRules.Route routeStep10 = buildRoute(maze, 10);
    L025ParallelMazeRuntime runtime = new L025ParallelMazeRuntime();
    SplittableRandom rng = new SplittableRandom(2026L);

    L025ParallelMazeRuntime.RunStateSnapshot bound =
        runtime.bindRoute("run-step10", routeStep10, 1_000L, 30002L, null);
    require(bound.step() == 10, "step should be 10");
    require(bound.mazeTypeKey() == 2, "discontinuous step 10 must map to mazeTypeKey 2");
    require(bound.stageHashByParallelMaze() == 30002L, "stageHash should match override");

    // Verified XML rank points (40 points)
    L025ParallelMazeRuntime.AdvanceResult adv1 =
        runtime.advanceSectorByRank("run-step10", "ELITE", rng);
    require(adv1.confirmedPoints() == 40, "ELITE verified rank points must be 40");
    require(adv1.routeKind() == L025ParallelMazeRuntime.SectorRouteKind.NORMAL, "still normal");
    require(!adv1.finalBossUnlocked(), "boss must remain locked below openingPoints=100");

    // Unverified rank (points == null) must throw rather than guess from item name
    boolean rejectedUnverified = false;
    try {
      runtime.advanceSectorByRank("run-step10", "UNVERIFIED", rng);
    } catch (IllegalStateException expected) {
      rejectedUnverified = true;
    }
    require(rejectedUnverified, "rank without verified XML points must be rejected");

    // Overflow-safe addition near Integer.MAX_VALUE
    require(
        L025ParallelMazeRuntime.safeAddPoints(Integer.MAX_VALUE - 5, 50) == Integer.MAX_VALUE,
        "safeAddPoints must saturate at Integer.MAX_VALUE without overflow");

    L025ParallelMazeRuntime.AdvanceResult adv2 =
        runtime.advanceSector("run-step10", Integer.MAX_VALUE, rng);
    require(adv2.confirmedPoints() == Integer.MAX_VALUE, "confirmedPoints must saturate safely");
    require(adv2.routeKind() == L025ParallelMazeRuntime.SectorRouteKind.FINAL_BOSS, "boss route");
    require("BossSector".equals(adv2.nextSectorId()), "must route to final boss sector");
  }

  private static void verifyTimeoutRewardRateAndAbilityCap(Path dbFile) throws Exception {
    StageReferences.Maze maze = buildSampleMaze();
    ParallelMazeRules.Route routeStep1 = buildRoute(maze, 1);
    L025ParallelMazeRuntime runtime = new L025ParallelMazeRuntime();
    long startNs = 10_000_000_000L;
    // Limit is 600s -> 600_000_000_000ns; pass 601s elapsed -> timedOut = true
    long timedOutNs = startNs + 601_000_000_000L;

    runtime.bindRoute("run-timeout", routeStep1, startNs);
    runtime.advanceSector("run-timeout", 100, new SplittableRandom(7L));

    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      L025ParallelMazeRuntime.SettlementResult res =
          runtime.settleRunAtomic(conn, CHAR_ID, "run-timeout", true, timedOutNs);
      require(!res.duplicateReplay(), "first settlement must not be duplicate");
      require(res.timedOut(), "elapsed 601s > 600s must be timedOut");
      require(Math.abs(res.rewardRate() - 0.5) < 1e-9, "timeout rewardRate must be 0.5");
      require(res.abilityPointGranted() == 20, "TimeoutClearPoint must grant 20");
      require(res.totalAbilityPoint() == 20, "total abilityPoint must be 20");
      require(res.maxClearStep() == 1, "maxClearStep must update to 1");
      require(res.mazeTypeKey() == 1, "step 1 maps to mazeTypeKey 1");
      require(res.drops().size() == 1, "boss drop must be awarded");
      require("Boss_1".equals(res.drops().getFirst().bundleId()), "boss bundle must match step 1");
      require(Math.abs(res.drops().getFirst().rewardRate() - 0.5) < 1e-9, "drop rate must be 0.5");
      require(
          AbilityLedger.loadPoolPoints(conn, CHAR_ID) == 20,
          "AbilityLedger pool must receive 20 points in same settlement transaction");
    }
  }

  private static void verifySecretBossTriggerDropsAndReplayIdempotency(Path dbFile)
      throws Exception {
    StageReferences.Maze maze = buildSampleMaze();
    ParallelMazeRules.Route routeStep10 = buildRoute(maze, 10);
    L025ParallelMazeRuntime runtime = new L025ParallelMazeRuntime();
    L025ParallelMazeRuntime.SecretBossConfig secretCfg =
        new L025ParallelMazeRuntime.SecretBossConfig("SecretBossSector", 100, 1.0, "Secret_Bundle_10");
    long startNs = 1_000_000_000L;
    long clearNs = startNs + 120_000_000_000L; // 120s <= 600s (within time limit)

    runtime.bindRoute("run-secret-10", routeStep10, startNs, 30005L, secretCfg);
    SplittableRandom rng = new SplittableRandom(99L);

    L025ParallelMazeRuntime.AdvanceResult toSecret = runtime.advanceSector("run-secret-10", 120, rng);
    require(
        toSecret.routeKind() == L025ParallelMazeRuntime.SectorRouteKind.SECRET_BOSS,
        "must route to SECRET_BOSS when threshold and chance met");
    require("SecretBossSector".equals(toSecret.nextSectorId()), "must enter SecretBossSector");
    require(toSecret.secretBossTriggered(), "secretBossTriggered must be true");

    runtime.markSecretBossCleared("run-secret-10");
    L025ParallelMazeRuntime.AdvanceResult toFinal = runtime.advanceSector("run-secret-10", 10, rng);
    require(
        toFinal.routeKind() == L025ParallelMazeRuntime.SectorRouteKind.FINAL_BOSS,
        "after secret boss, next advance must route to FINAL_BOSS");
    require("BossSector".equals(toFinal.nextSectorId()), "must enter BossSector");

    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      L025ParallelMazeRuntime.SettlementResult first =
          runtime.settleRunAtomic(conn, CHAR_ID, "run-secret-10", true, clearNs);
      require(!first.duplicateReplay(), "first settle must succeed");
      require(!first.timedOut(), "120s <= 600s must not be timed out");
      require(Math.abs(first.rewardRate() - 1.0) < 1e-9, "in-time rewardRate must be 1.0");
      require(first.abilityPointGranted() == 50, "WithinTimeLimitClearPoint must grant 50");
      require(first.maxClearStep() == 10, "maxClearStep for type 2 must be 10");
      require(first.secretBossCleared(), "secretBossCleared must be true");
      require(first.drops().size() == 2, "must grant both BOSS and SECRET_BOSS drops");
      require("Secret_Bundle_10".equals(first.drops().get(1).bundleId()), "secret bundle matches");
      require(
          AbilityLedger.loadPoolPoints(conn, CHAR_ID) == 70,
          "AbilityLedger pool must accumulate 20 + 50 = 70 points");

      // Replay with the exact same (characterId, runId) must be intercepted
      L025ParallelMazeRuntime.SettlementResult replay =
          runtime.settleRunAtomic(conn, CHAR_ID, "run-secret-10", true, clearNs);
      require(replay.duplicateReplay(), "replayed (character_id, run_id) must be intercepted");
      require(replay.abilityPointGranted() == 0, "replay must grant 0 ability points");
      require(replay.totalAbilityPoint() == 50, "total abilityPoint must remain 50");
      require(replay.drops().isEmpty(), "replay must grant zero drops");
      require(
          AbilityLedger.loadPoolPoints(conn, CHAR_ID) == 70,
          "replay must not increase AbilityLedger pool points");

      // Also persist nightmare progress for restart verification
      L025ParallelMazeStore.upsertNightmareProgress(conn, CHAR_ID, 7, 2, System.currentTimeMillis());
    }
  }

  private static void verifyTransactionRollbackSyncsAbilityLedger(Path dbFile) throws Exception {
    StageReferences.Maze maze = buildSampleMaze();
    ParallelMazeRules.Route routeStep1 = buildRoute(maze, 1);
    L025ParallelMazeRuntime runtime = new L025ParallelMazeRuntime();
    long startNs = 5_000_000_000L;
    long clearNs = startNs + 60_000_000_000L;
    runtime.bindRoute("run-rollback", routeStep1, startNs);
    runtime.advanceSector("run-rollback", 100, new SplittableRandom(11L));

    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      int poolBefore = AbilityLedger.loadPoolPoints(conn, CHAR_ID);
      int mazeBefore = L025ParallelMazeStore.loadMazeProgress(conn, CHAR_ID, 1).abilityPoint();
      conn.setAutoCommit(false);
      try {
        L025ParallelMazeRuntime.SettlementResult settled =
            runtime.settleRunAtomic(conn, CHAR_ID, "run-rollback", true, clearNs);
        require(settled.abilityPointGranted() == 50, "rollback test should grant 50 inside txn");
        require(
            AbilityLedger.loadPoolPoints(conn, CHAR_ID) == poolBefore + 50,
            "AbilityLedger pool must reflect uncommitted grant inside txn");
      } finally {
        conn.rollback();
        conn.setAutoCommit(true);
      }
      require(
          AbilityLedger.loadPoolPoints(conn, CHAR_ID) == poolBefore,
          "rolling back settlement transaction must roll back p12_progression_state pool");
      require(
          L025ParallelMazeStore.loadMazeProgress(conn, CHAR_ID, 1).abilityPoint() == mazeBefore,
          "rolling back settlement transaction must roll back l025_parallel_maze_progress");
      require(
          L025ParallelMazeStore.findRunSettlement(conn, CHAR_ID, "run-rollback") == null,
          "rolling back settlement transaction must roll back l025_maze_run_settlement");
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyReadOnlyOverridesOnEmptyDb() throws Exception {
    try (Connection emptyConn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      Map<String, Object> overrides =
          L025ParallelMazeStore.buildRoleDynamicOverrides(emptyConn, CHAR_ID);
      List<Map<String, Object>> mazeInfos =
          (List<Map<String, Object>>) overrides.get("ParallelMazeInfos");
      require(mazeInfos != null && mazeInfos.isEmpty(), "empty db ParallelMazeInfos must be empty");
      Map<String, Object> nightmare =
          (Map<String, Object>) overrides.get("NightmareStageSpecificInfo");
      require(
          Long.valueOf(-1L).equals(nightmare.get("ClearFloorNumber"))
              && Long.valueOf(-1L).equals(nightmare.get("RetryCount")),
          "empty db NightmareStageSpecificInfo must return defaults");
      require(
          !TradeModels.tableExists(emptyConn, "l025_parallel_maze_progress")
              && !TradeModels.tableExists(emptyConn, "l025_nightmare_progress"),
          "buildRoleDynamicOverrides must not execute schema DDL on read-only path");
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyRestartPersistenceAndWireCodecRoundTrip(Path dbFile) throws Exception {
    // Reopen a completely fresh SQLite connection simulating process restart
    Map<String, Object> overrides;
    try (Connection freshConn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      overrides = L025ParallelMazeRuntime.buildRoleDynamicOverrides(freshConn, CHAR_ID);
    }

    List<Map<String, Object>> mazeInfos =
        (List<Map<String, Object>>) overrides.get("ParallelMazeInfos");
    require(mazeInfos != null && mazeInfos.size() == 2, "must restore both maze types after restart");

    Map<String, Object> type1 = mazeInfos.get(0);
    Map<String, Object> type1Val = (Map<String, Object>) type1.get("Value");
    require(Long.valueOf(1L).equals(type1.get("Key")), "first maze type key must be 1");
    require(Long.valueOf(1L).equals(type1Val.get("MaxClearStep")), "type 1 MaxClearStep=1");
    require(Long.valueOf(20L).equals(type1Val.get("AbilityPoint")), "type 1 AbilityPoint=20");

    Map<String, Object> type2 = mazeInfos.get(1);
    Map<String, Object> type2Val = (Map<String, Object>) type2.get("Value");
    require(Long.valueOf(2L).equals(type2.get("Key")), "second maze type key must be 2");
    require(Long.valueOf(10L).equals(type2Val.get("MaxClearStep")), "type 2 MaxClearStep=10");
    require(Long.valueOf(50L).equals(type2Val.get("AbilityPoint")), "type 2 AbilityPoint=50");

    Map<String, Object> nightmare =
        (Map<String, Object>) overrides.get("NightmareStageSpecificInfo");
    require(Long.valueOf(7L).equals(nightmare.get("ClearFloorNumber")), "nightmare floor=7");
    require(Long.valueOf(2L).equals(nightmare.get("RetryCount")), "nightmare retry=2");

    // Full wire round-trip through RoleDynamicNativeCodec
    Map<String, Object> dynamic = new LinkedHashMap<>(RoleProtocolDefaults.dynamic());
    dynamic.putAll(overrides);
    Map<String, Object> packetMap = new LinkedHashMap<>();
    packetMap.put("AccountId", "acc-l025");
    packetMap.put("PlayerId", "hero-l025");
    packetMap.put("DynamicInfo", dynamic);

    byte[] encoded = RoleDynamicNativeCodec.encode(packetMap);
    NativeWireCodec.Decoded decoded = RoleDynamicNativeCodec.decode(encoded);
    Map<String, Object> decodedDynamic = (Map<String, Object>) decoded.values().get("DynamicInfo");
    List<Map<String, Object>> decodedMaze =
        (List<Map<String, Object>>) decodedDynamic.get("ParallelMazeInfos");
    require(decodedMaze.size() == 2, "wire-decoded ParallelMazeInfos must contain 2 entries");
    Map<String, Object> decodedType2Val = (Map<String, Object>) decodedMaze.get(1).get("Value");
    require(Long.valueOf(10L).equals(decodedType2Val.get("MaxClearStep")), "wire MaxClearStep=10");
    require(Long.valueOf(50L).equals(decodedType2Val.get("AbilityPoint")), "wire AbilityPoint=50");
  }

  private static StageReferences.Maze buildSampleMaze() {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    levels.put(1, new ParallelMazeRules.Step(70, 1000, "Boss_1", 1000L, 0L, Map.of(), Map.of()));
    levels.put(2, new ParallelMazeRules.Step(70, 2000, "Boss_2", 5000L, 0L, Map.of(), Map.of()));
    levels.put(10, new ParallelMazeRules.Step(70, 10000, "Boss_10", 50000L, 0L, Map.of(), Map.of()));

    Map<Integer, ParallelMazeRules.Kind> kinds = new LinkedHashMap<>();
    kinds.put(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 2), 101));
    kinds.put(2, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(10, 15), 102));

    ParallelMazeRules.Points elitePts = new ParallelMazeRules.Points("Bundle_E", "Item_Maze_Pt_40", 40);
    Map<String, ParallelMazeRules.Rank> ranks = new LinkedHashMap<>();
    ranks.put(
        "ELITE",
        new ParallelMazeRules.Rank(
            "ELITE", 20, 100, new ParallelMazeRules.Range(1, 1), 1.0, "Bundle_E", elitePts, Map.of()));
    ranks.put(
        "UNVERIFIED",
        new ParallelMazeRules.Rank(
            "UNVERIFIED", 10, 0, new ParallelMazeRules.Range(0, 0), 0.0, "Bundle_U", null, Map.of()));

    ParallelMazeRules rules =
        new ParallelMazeRules(
            levels,
            kinds,
            ranks,
            new ParallelMazeRules.Range(20, 20),
            new ParallelMazeRules.Range(1, 2),
            5.0,
            List.of("BUFF_ATK_UP", "BUFF_CRIT_UP"),
            0.5,
            1,
            1,
            50,
            20,
            500);
    StageReferences.Branch branch =
        new StageReferences.Branch(
            "MazeCandidate_A", "BossSector", List.of("Sector_A1", "Sector_A2"), Set.of());
    return new StageReferences.Maze(
        "ParallelMaze_Stage", 600, 100, List.of(branch), Set.of(1, 2, 10), rules);
  }

  private static ParallelMazeRules.Route buildRoute(StageReferences.Maze maze, int step) {
    StageGraph.Sector s1 =
        new StageGraph.Sector("Sector_A1", "MapA", false, 0.0, null, Map.of(), List.of(), Map.of(), null);
    StageGraph.Sector s2 =
        new StageGraph.Sector("Sector_A2", "MapA", false, 0.0, null, Map.of(), List.of(), Map.of(), null);
    StageGraph.Sector boss =
        new StageGraph.Sector("BossSector", "MapA", true, 0.0, null, Map.of(), List.of(), Map.of(), null);
    return new ParallelMazeRules.Route(maze, step, "MazeCandidate_A", List.of(s1, s2), boss);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
