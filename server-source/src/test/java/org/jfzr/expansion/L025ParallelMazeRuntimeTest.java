/* 【模块职责】验证单一权威 L025 平行迷宫运行时的成员锁、RouteSession、Boss 前置锁、并发原子结算、能力点封顶、跨重启幂等重放与统一进度表闭环。
 * 【上游入口与下游输出】独立命令行执行 main；使用临时磁盘 SQLite 与内存规则样例，校验全部安全与业务断言。
 * 【线程模型与不变量】包含单线程确定性状态机验证与多线程并发结算压测（零 SQLITE_BUSY）；结束后彻底清理临时数据库文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不得删去跨角色越权拒绝、0 积分通关拒绝、重绑拒绝、并发结算、封顶回执、重启重放与入场守卫联动断言。
 */

package org.jfzr.expansion;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.expansion.l025.L025ParallelMazeEntryGuard;
import org.jfzr.expansion.l025.L025ParallelMazeRuntime;
import org.jfzr.expansion.l025.L025ParallelMazeStore;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;

public final class L025ParallelMazeRuntimeTest {
  private static final int CHAR_LEADER = 10042;
  private static final int CHAR_MATE = 10043;
  private static final int CHAR_INTRUDER = 9999;

  private L025ParallelMazeRuntimeTest() {}

  public static void main(String[] args) throws Exception {
    Class.forName("org.sqlite.JDBC");
    Path dbFile = Files.createTempFile("l025-unified-maze-", ".db");
    try {
      String jdbcUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();
      initWalAndSchema(jdbcUrl);
      verifyMemberLockAndRebindRejection(jdbcUrl);
      verifyZeroPointAndBossPreconditionLock(jdbcUrl);
      verifyRouteSessionSecretBossAndPartySettlement(jdbcUrl);
      verifyAbilityCapReceiptAndPostRestartReplay(jdbcUrl);
      verifyConcurrentSettlementZeroSqliteBusy(jdbcUrl);
      verifyEntryGuardUnifiedProgressAndWireCodec(jdbcUrl);
      System.out.println("L025ParallelMazeRuntimeTest: ALL PASSED");
    } finally {
      deleteTempDb(dbFile);
    }
  }

  private static void initWalAndSchema(String jdbcUrl) throws Exception {
    try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
      try (Statement st = conn.createStatement()) {
        st.execute("PRAGMA journal_mode=WAL");
      }
      L025ParallelMazeStore.ensureSchema(conn);
    }
  }

  private static void verifyMemberLockAndRebindRejection(String jdbcUrl) throws Exception {
    StageReferences.Maze maze = buildSampleMaze(500);
    ParallelMazeRules.Route route = buildRoute(maze, 1);
    L025ParallelMazeRuntime runtime = new L025ParallelMazeRuntime();
    SplittableRandom rng = new SplittableRandom(101L);

    var bound = runtime.bindRoute("run-lock-1", Set.of(CHAR_LEADER), route, 1_000L, 30001L,
        new L025ParallelMazeRuntime.SecretBossConfig("SecretBossSector", 100, 1.0, "Secret_1"));
    require(bound.allowedCharacterIds().equals(Set.of(CHAR_LEADER)), "应绑定不可变合法成员集合");
    require(runtime.stageHashByParallelMaze("run-lock-1") == 30001L, "stageHash 应与覆盖值一致");

    // 同名 runId 重绑必须被 putIfAbsent 拒绝
    assertThrows(
        IllegalStateException.class,
        () -> runtime.bindRoute("run-lock-1", Set.of(CHAR_INTRUDER), route, 9_999L),
        "同名 runId 重绑必须拒绝");

    // 未参战角色调用 advanceSector / markSecretBossCleared / settleRunAtomic 均须抛出越权拒绝
    assertThrows(
        SecurityException.class,
        () -> runtime.advanceSector("run-lock-1", CHAR_INTRUDER, 100, rng),
        "未参战角色 advanceSector 必须越权拒绝");

    // 合法角色触发秘境 Boss 后，未参战角色尝试标记秘境通关仍须拒绝
    var toSecret = runtime.advanceSector("run-lock-1", CHAR_LEADER, 100, rng);
    require(toSecret.routeKind() == L025ParallelMazeRuntime.SectorRouteKind.SECRET_BOSS,
        "达到 openingPoints 且命中概率应进入秘境 Boss");
    assertThrows(
        SecurityException.class,
        () -> runtime.markSecretBossCleared("run-lock-1", CHAR_INTRUDER),
        "未参战角色 markSecretBossCleared 必须越权拒绝");

    runtime.markSecretBossCleared("run-lock-1", CHAR_LEADER);
    var toFinal = runtime.advanceSector("run-lock-1", CHAR_LEADER, 10, rng);
    require(toFinal.routeKind() == L025ParallelMazeRuntime.SectorRouteKind.FINAL_BOSS,
        "秘境后应进入最终 Boss");

    try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
      assertThrows(
          SecurityException.class,
          () -> runtime.settleRunAtomic(conn, CHAR_INTRUDER, "run-lock-1", true, 5_000L),
          "未参战角色 settleRunAtomic 必须越权拒绝");
      require(L025ParallelMazeStore.findRunSettlement(conn, CHAR_INTRUDER, "run-lock-1") == null,
          "越权结算拒绝后不得写入任何流水");
      require(L025ParallelMazeEntryGuard.readMaxClearStep(conn, CHAR_INTRUDER) == 0,
          "越权结算拒绝后不得写入任何进度");
    }
  }

  private static void verifyZeroPointAndBossPreconditionLock(String jdbcUrl) throws Exception {
    StageReferences.Maze maze = buildSampleMaze(500);
    ParallelMazeRules.Route route = buildRoute(maze, 1);
    L025ParallelMazeRuntime runtime = new L025ParallelMazeRuntime();
    SplittableRandom rng = new SplittableRandom(202L);
    var secretCfg = new L025ParallelMazeRuntime.SecretBossConfig(
        "SecretBossSector", 100, 1.0, "Secret_1");

    runtime.bindRoute("run-zero-1", Set.of(CHAR_LEADER), route, 10_000L, 0L, secretCfg);
    try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
      // 0 积分直接发 cleared=true 必须拒绝
      assertThrows(
          IllegalStateException.class,
          () -> runtime.settleRunAtomic(conn, CHAR_LEADER, "run-zero-1", true, 20_000L),
          "0 积分 cleared=true 必须拒绝");

      // 未达到 openingPoints=100（仅 40 分）发 cleared=true 必须拒绝
      var advNormal = runtime.advanceSectorByRank("run-zero-1", CHAR_LEADER, "ELITE", rng);
      require(advNormal.confirmedPoints() == 40 && !advNormal.finalBossUnlocked(), "40 分未解锁最终 Boss");
      assertThrows(
          IllegalStateException.class,
          () -> runtime.settleRunAtomic(conn, CHAR_LEADER, "run-zero-1", true, 25_000L),
          "积分不足 openingPoints 时 cleared=true 必须拒绝");

      // 达到 100 分但当前在秘境 Boss 房（尚未进入最终 Boss）发 cleared=true 仍须拒绝
      var advSecret = runtime.advanceSector("run-zero-1", CHAR_LEADER, 60, rng);
      require(advSecret.routeKind() == L025ParallelMazeRuntime.SectorRouteKind.SECRET_BOSS,
          "应先进入秘境 Boss");
      require(!advSecret.finalBossUnlocked(), "秘境阶段最终 Boss 尚未进入");
      assertThrows(
          IllegalStateException.class,
          () -> runtime.settleRunAtomic(conn, CHAR_LEADER, "run-zero-1", true, 30_000L),
          "仅处于秘境房未进入最终 Boss 时 cleared=true 必须拒绝");

      require(L025ParallelMazeStore.findRunSettlement(conn, CHAR_LEADER, "run-zero-1") == null,
          "前置校验拒绝不得落库");

      // 未验证积分来源的 Rank 必须拒绝
      assertThrows(
          IllegalStateException.class,
          () -> runtime.advanceSectorByRank("run-zero-1", CHAR_LEADER, "UNVERIFIED", rng),
          "无 XML 积分定义的 Rank 必须拒绝");
    }
  }

  private static void verifyRouteSessionSecretBossAndPartySettlement(String jdbcUrl)
      throws Exception {
    StageReferences.Maze maze = buildSampleMaze(500);
    ParallelMazeRules.Route routeStep10 = buildRoute(maze, 10);
    L025ParallelMazeRuntime runtime = new L025ParallelMazeRuntime();
    SplittableRandom rng = new SplittableRandom(303L);
    var secretCfg = new L025ParallelMazeRuntime.SecretBossConfig(
        "SecretBossSector", 100, 1.0, "Secret_Bundle_10");
    long startNs = 1_000_000_000L;
    long clearNs = startNs + 120_000_000_000L;

    runtime.bindRoute(
        "run-party-10", Set.of(CHAR_LEADER, CHAR_MATE), routeStep10, startNs, 30010L, secretCfg);

    // RouteSession 不重复抽样同一未访问普通扇区
    var s1 = runtime.advanceSector("run-party-10", CHAR_LEADER, 40, rng);
    var s2 = runtime.advanceSector("run-party-10", CHAR_MATE, 40, rng);
    require(!s1.nextSectorId().equals(s2.nextSectorId()),
        "RouteSession 应优先路由未访问普通扇区，避免连续重复");

    // 饱和防溢出加法验证
    require(L025ParallelMazeRuntime.safeAddPoints(Integer.MAX_VALUE - 5, 50) == Integer.MAX_VALUE,
        "safeAddPoints 必须饱和截断至 Integer.MAX_VALUE");

    // 触发秘境 Boss -> 击败 -> 进入最终 Boss
    var toSecret = runtime.advanceSector("run-party-10", CHAR_LEADER, 30, rng);
    require(toSecret.routeKind() == L025ParallelMazeRuntime.SectorRouteKind.SECRET_BOSS,
        "达到 110 分应触发秘境 Boss");
    runtime.markSecretBossCleared("run-party-10", CHAR_LEADER);

    var toFinal = runtime.advanceSector("run-party-10", CHAR_LEADER, 10, rng);
    require(toFinal.routeKind() == L025ParallelMazeRuntime.SectorRouteKind.FINAL_BOSS,
        "秘境后必须进入最终 Boss");
    require("BossSector".equals(toFinal.nextSectorId()) && toFinal.finalBossUnlocked(),
        "最终 Boss 扇区与解锁标志必须一致");

    // RouteSession Boss 单次锁：进入最终 Boss 后禁止再次推进扇区
    assertThrows(
        IllegalStateException.class,
        () -> runtime.advanceSector("run-party-10", CHAR_LEADER, 10, rng),
        "进入最终 Boss 后 RouteSession 必须拒绝再次推进");

    try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
      var leaderRes = runtime.settleRunAtomic(conn, CHAR_LEADER, "run-party-10", true, clearNs);
      require(!leaderRes.duplicateReplay() && !leaderRes.timedOut(), "队长首次限时内通关成功");
      require(leaderRes.abilityPointGranted() == 50 && leaderRes.totalAbilityPoint() == 50,
          "队长应获得 50 能力点");
      require(leaderRes.maxClearStep() == 10 && leaderRes.mazeTypeKey() == 2,
          "不连续阶梯 10 应映射至 mazeTypeKey=2");
      require(leaderRes.secretBossCleared() && leaderRes.drops().size() == 2,
          "应发放 Boss 与秘境 Boss 双掉落");

      // 结算后 settled=true 禁止篡改扇区状态，但允许同局合法队友继续独立结算
      require(runtime.getRunSnapshot("run-party-10").settled(), "结算后应标记 settled=true");
      assertThrows(
          IllegalStateException.class,
          () -> runtime.markSecretBossCleared("run-party-10", CHAR_MATE),
          "settled=true 后禁止篡改秘境状态");

      var mateRes = runtime.settleRunAtomic(conn, CHAR_MATE, "run-party-10", true, clearNs);
      require(!mateRes.duplicateReplay() && mateRes.abilityPointGranted() == 50,
          "同队合法成员应可独立完成结算");
    }
  }

  private static void verifyAbilityCapReceiptAndPostRestartReplay(String jdbcUrl) throws Exception {
    // 构造 maximumPoints=60 的规则，验证满上限能力点真实增量回执与重启后真实持久化重放
    StageReferences.Maze cappedMaze = buildSampleMaze(60);
    L025ParallelMazeRuntime runtime = new L025ParallelMazeRuntime();
    SplittableRandom rng = new SplittableRandom(404L);
    long startNs = 10_000_000_000L;

    // 第一局：限时内通关 step=1（clearPoints=50 -> 累计 50，增量 50）
    runtime.bindRoute("run-cap-1", Set.of(CHAR_LEADER), buildRoute(cappedMaze, 1), startNs);
    runtime.advanceSector("run-cap-1", CHAR_LEADER, 100, rng);

    // 第二局：超时通关 step=2（latePoints=20，上限 60 -> 累计 60，真实增量仅 10！）
    runtime.bindRoute("run-cap-2", Set.of(CHAR_LEADER), buildRoute(cappedMaze, 2), startNs);
    runtime.advanceSector("run-cap-2", CHAR_LEADER, 100, rng);

    // 第三局：已满上限 60 再通关 step=2（真实增量必须为 0！）
    runtime.bindRoute("run-cap-3", Set.of(CHAR_LEADER), buildRoute(cappedMaze, 2), startNs);
    runtime.advanceSector("run-cap-3", CHAR_LEADER, 100, rng);

    long inTimeNs = startNs + 60_000_000_000L;
    long timedOutNs = startNs + 601_000_000_000L;

    try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
      var r1 = runtime.settleRunAtomic(conn, CHAR_LEADER, "run-cap-1", true, inTimeNs);
      require(r1.abilityPointGranted() == 50 && r1.totalAbilityPoint() == 50, "首局增量 50");

      var r2 = runtime.settleRunAtomic(conn, CHAR_LEADER, "run-cap-2", true, timedOutNs);
      require(r2.timedOut() && Math.abs(r2.rewardRate() - 0.5) < 1e-9, "601s 应触发超时倍率 0.5");
      require(r2.abilityPointGranted() == 10, "接近上限时 abilityPointGranted 必须为真实增量 10");
      require(r2.totalAbilityPoint() == 60, "总能力点应封顶在 60");

      var r3 = runtime.settleRunAtomic(conn, CHAR_LEADER, "run-cap-3", true, inTimeNs);
      require(r3.abilityPointGranted() == 0 && r3.totalAbilityPoint() == 60,
          "满上限时 abilityPointGranted 必须为 0");
    }

    // 模拟进程重启：全新 Runtime（activeRuns 为空）+ 全新 SQLite 连接重放 run-cap-2
    L025ParallelMazeRuntime restartedRuntime = new L025ParallelMazeRuntime();
    try (Connection freshConn = DriverManager.getConnection(jdbcUrl)) {
      var replay = restartedRuntime.settleRunAtomic(
          freshConn, CHAR_LEADER, "run-cap-2", true, inTimeNs);
      require(replay.duplicateReplay(), "重启后重放必须命中持久化幂等记录");
      require(replay.mazeTypeKey() == 1 && replay.step() == 2, "重启重放必须还原真实 mazeTypeKey 与 step");
      require(replay.cleared() && replay.timedOut(), "重启重放必须还原真实持久化 cleared 与 timedOut");
      require(Math.abs(replay.rewardRate() - 0.5) < 1e-9, "重启重放必须还原真实持久化 rewardRate=0.5");
      require(replay.abilityPointGranted() == 0, "重放不得再发能力点");
      require(replay.totalAbilityPoint() == 60 && replay.maxClearStep() == 2,
          "重启重放必须读取真实持久化总能力点与最高阶梯");
      require(replay.drops().isEmpty(), "重放不得重复发掉落");

      // 重启后未参战角色尝试重放未知记录仍须拒绝
      assertThrows(
          IllegalStateException.class,
          () -> restartedRuntime.settleRunAtomic(
              freshConn, CHAR_INTRUDER, "run-cap-2", true, inTimeNs),
          "重启后未落库角色重放必须拒绝");
    }
  }

  private static void verifyConcurrentSettlementZeroSqliteBusy(String jdbcUrl) throws Exception {
    StageReferences.Maze maze = buildSampleMaze(500);
    L025ParallelMazeRuntime runtime = new L025ParallelMazeRuntime();
    SplittableRandom rng = new SplittableRandom(505L);
    long startNs = 1_000_000_000L;
    long clearNs = startNs + 50_000_000_000L;
    int stressChar = 20088;

    runtime.bindRoute("run-concurrent-1", Set.of(stressChar), buildRoute(maze, 1), startNs);
    runtime.advanceSector("run-concurrent-1", stressChar, 100, rng);

    int threads = 8;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Callable<L025ParallelMazeRuntime.SettlementResult>> tasks = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        tasks.add(() -> {
          ready.countDown();
          start.await();
          try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
            return runtime.settleRunAtomic(conn, stressChar, "run-concurrent-1", true, clearNs);
          }
        });
      }
      List<Future<L025ParallelMazeRuntime.SettlementResult>> futures = new ArrayList<>();
      for (var task : tasks) {
        futures.add(pool.submit(task));
      }
      ready.await();
      start.countDown();

      int firstWins = 0;
      int replays = 0;
      int totalGranted = 0;
      for (var future : futures) {
        var res = future.get();
        if (res.duplicateReplay()) {
          replays++;
        } else {
          firstWins++;
        }
        totalGranted += res.abilityPointGranted();
      }
      require(firstWins == 1 && replays == threads - 1,
          "并发结算必须严格 1 次首次成功、" + (threads - 1) + " 次幂等重放，实际 first=" + firstWins);
      require(totalGranted == 50, "并发结算总能力点增量必须严格为 50，实际=" + totalGranted);
    } finally {
      pool.shutdownNow();
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyEntryGuardUnifiedProgressAndWireCodec(String jdbcUrl) throws Exception {
    StageReferences.Maze maze = buildSampleMaze(500);
    try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
      // 通关 step=10 后，L025ParallelMazeEntryGuard 必须立即读取到统一进度表的 max_clear_step=10
      int guardStep = L025ParallelMazeEntryGuard.readMaxClearStep(conn, CHAR_LEADER);
      require(guardStep == 10, "入场守卫必须立即读取到通关后的 max_clear_step=10，实际=" + guardStep);

      var decision = L025ParallelMazeEntryGuard.verifyEntryStrict(
          maze, maze.id(), 10, 100_000L, guardStep);
      require(decision.allowed() && decision.verifiedStep() == 10,
          "统一进度生效后入场守卫应放行已解锁阶梯 10");

      L025ParallelMazeStore.upsertNightmareProgress(conn, CHAR_LEADER, 7, 2, System.currentTimeMillis());
      // 单调保护验证：较小层数写入不得回退噩梦层数
      L025ParallelMazeStore.upsertNightmareProgress(conn, CHAR_LEADER, 3, 1, System.currentTimeMillis());
    }

    // 重开连接校验登录动态快照与 RoleDynamicNativeCodec 二进制往返编码
    try (Connection freshConn = DriverManager.getConnection(jdbcUrl)) {
      Map<String, Object> overrides =
          L025ParallelMazeRuntime.buildRoleDynamicOverrides(freshConn, CHAR_LEADER);
      List<Map<String, Object>> mazeInfos =
          (List<Map<String, Object>>) overrides.get("ParallelMazeInfos");
      require(mazeInfos != null && mazeInfos.size() == 2, "重启后应还原 2 组不连续迷宫类型");

      Map<String, Object> nightmare =
          (Map<String, Object>) overrides.get("NightmareStageSpecificInfo");
      require(Long.valueOf(7L).equals(nightmare.get("ClearFloorNumber")),
          "噩梦进度单调保护应保留最大层数 7");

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
      require(decodedMaze.size() == 2, "RoleDynamicNativeCodec 往返应保留 2 组迷宫进度");
      Map<String, Object> decodedType2Val = (Map<String, Object>) decodedMaze.get(1).get("Value");
      require(Long.valueOf(10L).equals(decodedType2Val.get("MaxClearStep")), "wire MaxClearStep=10");
      require(Long.valueOf(50L).equals(decodedType2Val.get("AbilityPoint")), "wire AbilityPoint=50");
    }
  }

  private static StageReferences.Maze buildSampleMaze(int maximumPoints) {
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
            levels, kinds, ranks,
            new ParallelMazeRules.Range(20, 20),
            new ParallelMazeRules.Range(1, 2),
            5.0, List.of("BUFF_ATK_UP", "BUFF_CRIT_UP"),
            0.5, 1, 1, 50, 20, maximumPoints);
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

  private static void assertThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        return;
      }
      throw new AssertionError(message + "（期望 " + expected.getSimpleName() + "，实际 " + ex + "）", ex);
    }
    throw new AssertionError(message + "（未抛出预期异常 " + expected.getSimpleName() + "）");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static void deleteTempDb(Path dbPath) {
    for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
      try {
        Files.deleteIfExists(Path.of(dbPath.toString() + suffix));
      } catch (IOException ignored) {
        // 清理临时测试文件失败不影响测试结论
      }
    }
  }
}
