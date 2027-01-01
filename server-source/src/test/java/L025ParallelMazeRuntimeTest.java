/* 【模块职责】验证 L025 平行迷宫路线绑定、防溢出积分推进、超时惩罚、秘境彩蛋掉落、幂等结算与跨重启还原。
 * 【上游入口与下游输出】在独立临时 SQLite 文件上驱动 L025ParallelMazeRuntime_PR1403/Store 与 RoleDynamicNativeCodec。
 * 【线程模型与不变量】单 JVM 隔离临时库，关闭重开连接实证落盘与原生二进制编码一致，结束后清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L025 运行时、存储表或动态快照结构后运行本测试与 build.py。
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.expansion.l025.L025ParallelMazeRuntime_PR1403;
import org.jfzr.expansion.l025.L025ParallelMazeStore;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;
import org.jfzr.world.stage.WaveDependencies;

public final class L025ParallelMazeRuntimeTest {
  private static int assertions;

  private L025ParallelMazeRuntimeTest() {}

  public static void main(String[] args) throws Exception {
    Class.forName("org.sqlite.JDBC");
    Path dbPath = Files.createTempFile("l025-maze-test-", ".db");
    try {
      String jdbcUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath();
      StageReferences.Maze maze = buildFixtureMaze();
      testRouteAdvanceSecretBossAndInTimeClear(jdbcUrl, maze);
      testTimeoutPenaltyAndReplayIdempotency(jdbcUrl, maze);
      testOverflowSafetyAndDiscontinuousTypeTwo(jdbcUrl, maze);
      testReopenPersistenceAndNativeCodecRoundTrip(jdbcUrl);
      testCallerTransaction(jdbcUrl, maze);
      testUnfinishedProgressWrite(jdbcUrl, maze);
      System.out.println("L025ParallelMazeRuntimeTest PASS: " + assertions + " assertions");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testRouteAdvanceSecretBossAndInTimeClear(
      String jdbcUrl, StageReferences.Maze maze) throws Exception {
    var policy = new L025ParallelMazeRuntime_PR1403.SecretBossPolicy(40, 1.0, "_SECRET", "BUNDLE_SECRET_01");
    L025ParallelMazeRuntime_PR1403 runtime = new L025ParallelMazeRuntime_PR1403(policy);
    ParallelMazeRules.Route route = buildRoute(maze, 5);
    Random rng = new Random(42L);
    long startNs = 1_000_000_000L;

    var snap = runtime.bindRun("run-solo-1", 1001, route, startNs);
    check(snap.mazeTypeKey() == 0, "step 5 resolves to discontinuous mazeTypeKey 0");
    check(snap.stageHashByParallelMaze() != 0L, "non-zero stageHashByParallelMaze");
    check(runtime.stageHashByParallelMaze("run-solo-1") == snap.stageHashByParallelMaze(), "hash lookup");

    ParallelMazeRules.Rank normalRank = maze.rules().ranks().get("NORMAL");
    ParallelMazeRules.Rank eliteRank = maze.rules().ranks().get("ELITE");
    var adv1 = runtime.advanceSectorByRank("run-solo-1", normalRank, rng);
    check(adv1.sectorType() == L025ParallelMazeRuntime_PR1403.SectorType.NORMAL, "sector 1 is NORMAL");
    check(adv1.confirmedPoints() == 20, "sector 1 points from XML Rank.points() = 20");
    check(!adv1.bossUnlocked(), "boss not unlocked at 20/100");

    var adv2 = runtime.advanceSectorByRank("run-solo-1", eliteRank, rng);
    check(adv2.sectorType() == L025ParallelMazeRuntime_PR1403.SectorType.SECRET_BOSS, "sector 2 triggers SECRET_BOSS");
    check(adv2.sectorId().endsWith("_SECRET"), "secret boss sector id");
    check(adv2.confirmedPoints() == 60, "sector 2 points = 60");
    runtime.markSecretBossCleared("run-solo-1");

    var adv3 = runtime.advanceSectorByRank("run-solo-1", eliteRank, rng);
    check(adv3.sectorType() == L025ParallelMazeRuntime_PR1403.SectorType.FINAL_BOSS, "sector 3 unlocks FINAL_BOSS");
    check(adv3.sectorId().equals("S_BOSS"), "final boss sector id");
    check(adv3.bossUnlocked(), "boss unlocked at 100/100");

    try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
      long clearNs = startNs + 60_000_000_000L; // 60s <= 300s limit
      var settled = runtime.settleRunAtomic(conn, 1001, "run-solo-1", true, clearNs);
      check(settled.newlySettled(), "first settle is newlySettled");
      check(!settled.timedOut(), "60s clear is not timed out");
      check(Math.abs(settled.rewardRate() - 1.0) < 1e-9, "in-time rewardRate = 1.0");
      check(settled.abilityPointGranted() == 10, "WithinTimeLimitClearPoint = 10");
      check(settled.totalAbilityPoint() == 10, "total abilityPoint = 10");
      check(settled.maxClearStep() == 5, "maxClearStep updated to 5");
      check(settled.secretBossCleared(), "secretBossCleared recorded");
      check(settled.drops().size() == 2, "final boss + secret boss drops granted");
      check(
          settled.drops().stream()
              .anyMatch(d -> d.source() == L025ParallelMazeRuntime_PR1403.DropSource.SECRET_BOSS
                  && "BUNDLE_SECRET_01".equals(d.bundleId())),
          "secret boss drop bundle present");

      // Party co-op member settling same run_id independently succeeds
      var mate = runtime.settleRunAtomic(conn, 1002, "run-solo-1", true, clearNs);
      check(mate.newlySettled() && mate.abilityPointGranted() == 10, "party member settles independently");
    }
  }

  private static void testTimeoutPenaltyAndReplayIdempotency(
      String jdbcUrl, StageReferences.Maze maze) throws Exception {
    var policy = new L025ParallelMazeRuntime_PR1403.SecretBossPolicy(50, 0.0, "_SECRET", "");
    L025ParallelMazeRuntime_PR1403 runtime = new L025ParallelMazeRuntime_PR1403(policy);
    ParallelMazeRules.Route route = buildRoute(maze, 10);
    Random rng = new Random(7L);
    long startNs = 5_000_000_000L;

    runtime.bindRun("run-timeout-1", 1001, route, startNs);
    runtime.advanceSector("run-timeout-1", 100, rng);

    try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
      long lateNs = startNs + 305_000_000_000L; // 305s > 300s limit
      var first = runtime.settleRunAtomic(conn, 1001, "run-timeout-1", true, lateNs);
      check(first.newlySettled(), "timeout run first settle succeeds");
      check(first.timedOut(), "305s > 300s triggers timedOut=true");
      check(Math.abs(first.rewardRate() - 0.5) < 1e-9, "timeout rewardRate = 0.5");
      check(first.abilityPointGranted() == 3, "TimeoutClearPoint = 3");
      check(first.totalAbilityPoint() == 13, "abilityPoint accumulated 10 + 3 = 13");
      check(first.maxClearStep() == 10, "maxClearStep advanced to 10");
      check(first.drops().size() == 1 && Math.abs(first.drops().getFirst().rewardRate() - 0.5) < 1e-9,
          "final boss drop reflects timeout rewardRate");

      // In-memory replay for same (character_id, run_id)
      var replayInMem = runtime.settleRunAtomic(conn, 1001, "run-timeout-1", true, lateNs);
      check(!replayInMem.newlySettled(), "in-memory replay rejected as idempotent");
      check(replayInMem.abilityPointGranted() == 0, "replay grants 0 ability points");
      check(replayInMem.drops().isEmpty(), "replay grants 0 drops");
      check(replayInMem.totalAbilityPoint() == 13, "abilityPoint unchanged after in-memory replay");

      // Simulated restart replay with fresh runtime instance (run not in memory)
      L025ParallelMazeRuntime_PR1403 restarted = new L025ParallelMazeRuntime_PR1403(policy);
      var replayRestart = restarted.settleRunAtomic(conn, 1001, "run-timeout-1", true, lateNs);
      check(!replayRestart.newlySettled(), "post-restart replay blocked by SQLite PK");
      check(replayRestart.abilityPointGranted() == 0, "post-restart replay grants 0 ability points");
      check(replayRestart.drops().isEmpty(), "post-restart replay grants 0 drops");
      check(replayRestart.timedOut(), "post-restart replay preserves timedOut flag");
    }
  }

  private static void testOverflowSafetyAndDiscontinuousTypeTwo(
      String jdbcUrl, StageReferences.Maze maze) throws Exception {
    L025ParallelMazeRuntime_PR1403 runtime = new L025ParallelMazeRuntime_PR1403();
    ParallelMazeRules.Route route = buildRoute(maze, 105);
    Random rng = new Random(99L);
    long startNs = 10_000_000_000L;

    var snap = runtime.bindRun("run-type1-overflow", 1001, route, startNs);
    check(snap.mazeTypeKey() == 1, "discontinuous step 105 resolves to mazeTypeKey 1");
    var adv1 = runtime.advanceSector("run-type1-overflow", Integer.MAX_VALUE - 5, rng);
    var adv2 = runtime.advanceSector("run-type1-overflow", 500, rng);
    check(adv1.confirmedPoints() == Integer.MAX_VALUE - 5, "large points recorded");
    check(adv2.confirmedPoints() == Integer.MAX_VALUE, "overflow clamped safely at Integer.MAX_VALUE");

    try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
      var settled = runtime.settleRunAtomic(conn, 1001, "run-type1-overflow", true, startNs + 10_000_000_000L);
      check(settled.newlySettled() && settled.mazeTypeKey() == 1, "type 1 settled");
      check(settled.maxClearStep() == 105 && settled.totalAbilityPoint() == 10, "type 1 progress saved");
      L025ParallelMazeStore.advanceNightmareProgress(conn, 1001, 12, 2, System.currentTimeMillis());
    }
  }

  @SuppressWarnings("unchecked")
  private static void testReopenPersistenceAndNativeCodecRoundTrip(String jdbcUrl) throws Exception {
    // Open brand-new connection (simulating full server restart)
    try (Connection reopened = DriverManager.getConnection(jdbcUrl)) {
      Map<String, Object> overrides = L025ParallelMazeStore.buildRoleDynamicOverrides(reopened, 1001);
      List<Map<String, Object>> mazeInfos = (List<Map<String, Object>>) overrides.get("ParallelMazeInfos");
      check(mazeInfos.size() == 2, "both discontinuous mazeTypeKeys restored after SQLite reopen");
      check(((Long) mazeInfos.get(0).get("Key")) == 0L, "first entry Key=0");
      Map<String, Object> val0 = (Map<String, Object>) mazeInfos.get(0).get("Value");
      check(((Long) val0.get("MaxClearStep")) == 10L && ((Long) val0.get("AbilityPoint")) == 13L,
          "type 0 MaxClearStep=10 AbilityPoint=13 restored");
      check(((Long) mazeInfos.get(1).get("Key")) == 1L, "second entry Key=1");
      Map<String, Object> val1 = (Map<String, Object>) mazeInfos.get(1).get("Value");
      check(((Long) val1.get("MaxClearStep")) == 105L && ((Long) val1.get("AbilityPoint")) == 10L,
          "type 1 MaxClearStep=105 AbilityPoint=10 restored");

      // Round-trip through RoleDynamicNativeCodec.encode + decode
      Map<String, Object> dynamic = new LinkedHashMap<>(RoleProtocolDefaults.dynamic());
      dynamic.putAll(overrides);
      Map<String, Object> packet = new LinkedHashMap<>();
      packet.put("AccountId", "acc_l025");
      packet.put("PlayerId", "hero_l025");
      packet.put("DynamicInfo", dynamic);
      byte[] encoded = RoleDynamicNativeCodec.encode(packet);
      NativeWireCodec.Decoded decoded = RoleDynamicNativeCodec.decode(encoded);
      Map<String, Object> decodedDyn = (Map<String, Object>) decoded.values().get("DynamicInfo");
      List<Map<String, Object>> decodedMaze =
          (List<Map<String, Object>>) decodedDyn.get("ParallelMazeInfos");
      check(decodedMaze.size() == 2, "RoleDynamicNativeCodec round-trip preserves 2 ParallelMazeInfos");
      Map<String, Object> decodedVal0 = (Map<String, Object>) decodedMaze.get(0).get("Value");
      check(((Long) decodedVal0.get("MaxClearStep")) == 10L
          && ((Long) decodedVal0.get("AbilityPoint")) == 13L,
          "RoleDynamicNativeCodec decoded type 0 matches");
      Map<String, Object> decodedNightmare =
          (Map<String, Object>) decodedDyn.get("NightmareStageSpecificInfo");
      check(((Long) decodedNightmare.get("ClearFloorNumber")) == 12L
          && ((Long) decodedNightmare.get("RetryCount")) == 2L,
          "RoleDynamicNativeCodec decoded NightmareStageSpecificInfo matches");

      // Verify default Nightmare fallback (-1, -1) for character with no rows
      Map<String, Object> emptyOverrides = L025ParallelMazeStore.buildRoleDynamicOverrides(reopened, 9999);
      Map<String, Object> emptyNightmare =
          (Map<String, Object>) emptyOverrides.get("NightmareStageSpecificInfo");
      check(((Long) emptyNightmare.get("ClearFloorNumber")) == -1L
          && ((Long) emptyNightmare.get("RetryCount")) == -1L,
          "default NightmareStageSpecificInfo is -1/-1");
    }
  }

  private static void testCallerTransaction(String jdbcUrl, StageReferences.Maze maze) throws Exception {
    var runtime = new L025ParallelMazeRuntime_PR1403();
    var route = buildRoute(maze, 5);
    String runId = "caller-owned-maze";
    int owner = 1011;
    long start = 1_000_000_000L;
    runtime.bindRun(runId, owner, route, start);
    runtime.advanceSector(runId, 100, new Random(93L));
    try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
      conn.setAutoCommit(false);
      var provisional = runtime.settleRunAtomic(conn, owner, runId, true, start + 60_000_000_000L);
      check(provisional.newlySettled(), "valid settlement joins the caller transaction");
      conn.rollback();
      check(L025ParallelMazeStore.findRunSettlement(conn, owner, runId) == null,
          "cancelling the caller transaction leaves no durable receipt");
      var retry = runtime.settleRunAtomic(conn, owner, runId, true, start + 60_000_000_000L);
      check(retry.newlySettled() && retry.totalAbilityPoint() == 10, "cancelled clear can be completed again");
      conn.commit();
    }
    try (Connection reopened = DriverManager.getConnection(jdbcUrl)) {
      var replay = runtime.settleRunAtomic(reopened, owner, runId, true, start + 60_000_000_000L);
      check(!replay.newlySettled() && replay.totalAbilityPoint() == 10, "committed clear only pays once");
    }
  }

  private static void testUnfinishedProgressWrite(String jdbcUrl, StageReferences.Maze maze) throws Exception {
    var runtime = new L025ParallelMazeRuntime_PR1403();
    var route = buildRoute(maze, 5);
    String runId = "maze-storage-retry";
    int owner = 1012;
    runtime.bindRun(runId, owner, route, 0L);
    runtime.advanceSector(runId, 100, new Random(94L));
    try (Connection conn = DriverManager.getConnection(jdbcUrl); var sql = conn.createStatement()) {
      conn.setAutoCommit(false);
      L025ParallelMazeStore.upsertNightmareProgress(conn, owner, 8, 2, 4200L);
      sql.execute("""
          CREATE TEMP TRIGGER unavailable_maze_progress BEFORE INSERT ON l025_parallel_maze_progress
          BEGIN SELECT RAISE(ABORT, 'maze progress temporarily unavailable'); END
          """);
      try {
        runtime.settleRunAtomic(conn, owner, runId, true, 60_000_000_000L);
        throw new AssertionError("a failed progress write cannot yield a completed settlement");
      } catch (java.sql.SQLException failure) {
        check(failure.getMessage().contains("maze progress temporarily unavailable"), "original storage error reported");
      }
      check(L025ParallelMazeStore.findRunSettlement(conn, owner, runId) == null, "unfinished settlement has no receipt");
      check(L025ParallelMazeStore.loadNightmareProgress(conn, owner).updatedAt() == 4200L,
          "unrelated caller write survives a failed settlement");
      sql.execute("DROP TRIGGER unavailable_maze_progress");
      var complete = runtime.settleRunAtomic(conn, owner, runId, true, 60_000_000_000L);
      check(complete.newlySettled() && complete.totalAbilityPoint() == 10, "restored storage completes original clear");
      conn.commit();
    }
  }

  private static StageReferences.Maze buildFixtureMaze() {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    levels.put(5, new ParallelMazeRules.Step(70, 1000, "BUNDLE_BOSS_5", 10_000L, 0L, Map.of(), Map.of()));
    levels.put(10, new ParallelMazeRules.Step(70, 2000, "BUNDLE_BOSS_10", 20_000L, 0L, Map.of(), Map.of()));
    levels.put(105, new ParallelMazeRules.Step(70, 5000, "BUNDLE_BOSS_105", 50_000L, 0L, Map.of(), Map.of()));

    Map<Integer, ParallelMazeRules.Kind> kinds = new LinkedHashMap<>();
    kinds.put(0, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 15), 1));
    kinds.put(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(101, 120), 2));

    Map<String, ParallelMazeRules.Rank> ranks = new LinkedHashMap<>();
    ranks.put(
        "NORMAL",
        new ParallelMazeRules.Rank(
            "NORMAL",
            10,
            70,
            new ParallelMazeRules.Range(1, 1),
            0.5,
            "DROP_POINT_20",
            new ParallelMazeRules.Points("DROP_POINT_20", "ITEM_POINT_20", 20),
            Map.of()));
    ranks.put(
        "ELITE",
        new ParallelMazeRules.Rank(
            "ELITE",
            20,
            30,
            new ParallelMazeRules.Range(1, 2),
            0.5,
            "DROP_POINT_40",
            new ParallelMazeRules.Points("DROP_POINT_40", "ITEM_POINT_40", 40),
            Map.of()));

    ParallelMazeRules rules =
        new ParallelMazeRules(
            levels,
            kinds,
            ranks,
            new ParallelMazeRules.Range(20, 30),
            new ParallelMazeRules.Range(1, 2),
            5.0,
            List.of("BUFF_HASTE", "BUFF_CRIT"),
            0.5,
            1,
            1,
            10,
            3,
            100);
    var branch = new StageReferences.Branch("ST_MAZE_SRC", "S_BOSS", List.of("S_01", "S_02"), Set.of());
    return new StageReferences.Maze("ST_PARALLEL_MAZE", 300, 100, List.of(branch), Set.of(5, 10, 105), rules);
  }

  private static ParallelMazeRules.Route buildRoute(StageReferences.Maze maze, int step) {
    WaveDependencies emptyDeps = new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of());
    var s1 = new StageGraph.Sector("S_01", "M_01", false, 0.0, null, Map.of(), List.of(), Map.of(), emptyDeps);
    var s2 = new StageGraph.Sector("S_02", "M_02", false, 0.0, null, Map.of(), List.of(), Map.of(), emptyDeps);
    var boss = new StageGraph.Sector("S_BOSS", "M_BOSS", true, 0.0, null, Map.of(), List.of(), Map.of(), emptyDeps);
    return new ParallelMazeRules.Route(maze, step, "ST_MAZE_SRC", List.of(s1, s2), boss);
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L025ParallelMazeRuntimeTest failed: " + label);
    }
  }
}
