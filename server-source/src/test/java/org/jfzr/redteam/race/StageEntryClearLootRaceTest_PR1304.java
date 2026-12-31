// 【模块职责】32 线程 CyclicBarrier 并发红队验证套件，对照标准进本事务与重挑战原子闸门防绕过行为。
// 【上游入口与下游输出】独立 main 入口调用 DungeonEntry、StageLobbyStateStore 与 L084_RechallengeGateGuard；输出实弹断言日志。
// 【线程模型与不变量】所有并发用例采用 32 线程 CyclicBarrier 同步放行，隔离临时 SQLite 与合成迷宫资源，结束后清理目录与静态绑定。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时库与合成目录，保持 32 路仅 1 路成功、0 门票/满日限拦截及回滚恢复断言。

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.redteam.guards.L084_RechallengeGateGuard;
import org.jfzr.redteam.guards.L084_RechallengeGateGuard.RechallengeContext;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageEntryClearLootRaceTest_PR1304 {
  private static final int THREADS = 32;
  private static final String STAGE_VILLAGE = "TestVillage";
  private static final String STAGE_NORMAL = "TestStageNormal";
  private static final String STAGE_DAILY_1 = "TestStageDaily1";
  private static final String STAGE_MAZE = "TestStageMaze";
  private static final String STAGE_EVENT = "TestStageEvent";
  private static final String TICKET_ID = "Item_Maze_Ticket_01";

  private StageEntryClearLootRaceTest_PR1304() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l084-rechallenge-race-");
    Path dbPath = tempRoot.resolve("fixture.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    try {
      prepareResources(resRoot);
      prepareCatalogSchema(dbPath);
      ServerConfig config = buildConfig(dbPath, resRoot);
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      prepareRuntimeTables(db);
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      try (GameContext ctx = openGameContext(config, db, view)) {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        seedFixtureData(ctx);
        testControl1StandardEntry32Threads(ctx);
        testVuln1UnpatchedRechallengeBypass(ctx, dao);
        testGuard1ZeroTicketDailyAndEventBlocked(ctx, dao);
        testGuard2Concurrent32RechallengeFatigueAndMaze(ctx, dao);
        testGuard3NormalSoloAndPartyRechallenge(ctx, dao);
        testGuard4SqliteRollbackRestoresRunIdAndMutex(ctx, dao);
      }
      System.out.println("STAGE_ENTRY_CLEAR_LOOT_RACE_TEST OK");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursive(tempRoot);
    }
  }

  private static void testControl1StandardEntry32Threads(GameContext ctx) throws Exception {
    int baseMax = queryInt(ctx, "SELECT base_max FROM fatigue_rule WHERE id=1");
    String today = DailyGrants.businessDay().toString();
    execSql(ctx,
        "UPDATE character_fatigue SET business_day='" + today + "', base_spent=" + (baseMax - 1)
            + ", membership_spent=0 WHERE character_id=1");
    StartStagePacket.Result fatigueReq = stageReq(STAGE_NORMAL, 0);
    int[] fatigueCounts = runConcurrentStandardEntries(ctx, 1, fatigueReq);
    check(fatigueCounts[0] == 1 && fatigueCounts[1] == THREADS - 1,
        "[CONTROL-1] fatigue expected 1/31, got " + fatigueCounts[0] + "/" + fatigueCounts[1]);
    check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1") == baseMax,
        "[CONTROL-1] base_spent must equal base_max");

    execSql(ctx,
        "UPDATE game_character SET gold=100 WHERE id=2",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(2, 0, 0, '" + TICKET_ID + "', 1, 0)");
    StartStagePacket.Result mazeReq = stageReq(STAGE_MAZE, 1);
    int[] mazeCounts = runConcurrentStandardEntries(ctx, 2, mazeReq);
    check(mazeCounts[0] == 1 && mazeCounts[1] == THREADS - 1,
        "[CONTROL-1] maze expected 1/31, got " + mazeCounts[0] + "/" + mazeCounts[1]);
    check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=2") == 0,
        "[CONTROL-1] gold must be 0 after 1 maze entry");
    check(queryInt(ctx, "SELECT COUNT(*) FROM character_inventory WHERE character_id=2") == 0,
        "[CONTROL-1] ticket slot must be consumed");
    System.out.println("[CONTROL-1] standard entry 32-thread barrier: fatigue=1/31, maze_ticket=1/31");
  }

  private static void testVuln1UnpatchedRechallengeBypass(GameContext ctx, P12WaveStateDao dao)
      throws Exception {
    String today = DailyGrants.businessDay().toString();
    execSql(ctx,
        "INSERT INTO character_dungeon_entry(character_id, stage_id, difficulty, entered_at)"
            + " VALUES(3, '" + STAGE_MAZE + "', 'NORMAL', '" + today + " 08:00:00')",
        "UPDATE game_character SET gold=0 WHERE id=3");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeSession(3, 3, STAGE_MAZE, false, channel);
      session.dungeonRunId("run-vuln1-before");
      Map<String, Object> overrides = new LinkedHashMap<>();
      invokeUnpatchedRechallenge(dao, 3, session, overrides);
      check(Integer.valueOf(0).equals(overrides.get("Result")),
          "[VULN-1] unpatched rechallenge expected bypass Result=0, got " + overrides);
      check(session.dungeonRunId() == null,
          "[VULN-1] unpatched rechallenge cleared dungeonRunId without lock or ticket");
      System.out.println("[VULN-1] unpatched rechallenge confirmed bypass: tickets=0, daily=1/1 -> Result=0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testGuard1ZeroTicketDailyAndEventBlocked(GameContext ctx, P12WaveStateDao dao)
      throws Exception {
    String today = DailyGrants.businessDay().toString();
    execSql(ctx,
        "UPDATE game_character SET gold=500 WHERE id=4",
        "INSERT INTO character_dungeon_entry(character_id, stage_id, difficulty, entered_at)"
            + " VALUES(4, '" + STAGE_DAILY_1 + "', 'NORMAL', '" + today + " 08:00:00')");
    StageEventLimitStore.configureStageLimitRule(dao, STAGE_EVENT, 1, 5, true, 1);
    String week = DailyGrants.businessWeek(Instant.now()).toString();
    execSql(ctx,
        "INSERT INTO g12_account_stage_limit_usage"
            + "(account_id, stage_key, period_type, period_key, used_count, updated_at)"
            + " VALUES(4, '" + STAGE_EVENT + "', 'DAILY', '" + today + "', 1, 1000)");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      int fatigueBefore = queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=4");
      assertGuardRejects(ctx, dao, channel, 4, STAGE_MAZE, 1, "run-zero-ticket");
      assertGuardRejects(ctx, dao, channel, 4, STAGE_DAILY_1, 0, "run-daily-full");
      assertGuardRejects(ctx, dao, channel, 4, STAGE_EVENT, 0, "run-event-full");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=4") == fatigueBefore,
          "[GUARD-1] rejected rechallenge must not deduct fatigue");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=4") == 500,
          "[GUARD-1] rejected rechallenge must not deduct gold");
      check(queryInt(ctx, "SELECT COUNT(*) FROM g12_account_stage_limit_usage WHERE account_id=4 AND period_key='"
          + week + "'") == 0, "[GUARD-1] rejected event limit must roll back usage");
      System.out.println("[GUARD-1] blocked 0-ticket, 1/1 daily limit, and 1/1 event limit with 0 debit");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertGuardRejects(
      GameContext ctx, P12WaveStateDao dao, EmbeddedChannel channel,
      int charId, String stageId, int mazeStep, String runId) {
    Session session = makeSession(charId, charId, stageId, false, channel);
    session.dungeonRunId(runId);
    Map<String, Object> overrides = new LinkedHashMap<>();
    RechallengeContext rctx = new RechallengeContext(
        ctx.stageInfos(), mazeStep, 0L, ctx.config().effectiveResourceRoot(), null);
    boolean ok = L084_RechallengeGateGuard.tryAcquireAndValidate(dao, charId, session, overrides, rctx);
    check(!ok && Integer.valueOf(1).equals(overrides.get("Result")),
        "[GUARD-1] expected reject for " + stageId + ", got ok=" + ok + " overrides=" + overrides);
    check(runId.equals(session.dungeonRunId()),
        "[GUARD-1] dungeonRunId must remain intact on reject for " + stageId);
    check(!L084_RechallengeGateGuard.isInProgress(session)
        && !L084_RechallengeGateGuard.isCharacterInProgress(charId),
        "[GUARD-1] mutex must be released after reject");
  }

  private static void testGuard2Concurrent32RechallengeFatigueAndMaze(
      GameContext ctx, P12WaveStateDao dao) throws Exception {
    int baseMax = queryInt(ctx, "SELECT base_max FROM fatigue_rule WHERE id=1");
    String today = DailyGrants.businessDay().toString();
    execSql(ctx,
        "UPDATE character_fatigue SET business_day='" + today + "', base_spent=" + (baseMax - 1)
            + ", membership_spent=0 WHERE character_id=5");
    int[] fatigueCounts = runConcurrentRechallenge(ctx, dao, 5, STAGE_NORMAL, 0, true);
    check(fatigueCounts[0] == 1 && fatigueCounts[1] == THREADS - 1,
        "[GUARD-2] 32-thread fatigue rechallenge expected 1/31, got "
            + fatigueCounts[0] + "/" + fatigueCounts[1]);
    check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=5") == baseMax,
        "[GUARD-2] fatigue base_spent must equal base_max");

    execSql(ctx,
        "UPDATE game_character SET gold=100 WHERE id=6",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(6, 0, 0, '" + TICKET_ID + "', 1, 0)");
    int[] mazeCounts = runConcurrentRechallenge(ctx, dao, 6, STAGE_MAZE, 1, false);
    check(mazeCounts[0] == 1 && mazeCounts[1] == THREADS - 1,
        "[GUARD-2] 32-thread maze rechallenge expected 1/31, got "
            + mazeCounts[0] + "/" + mazeCounts[1]);
    check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=6") == 0,
        "[GUARD-2] gold must be 0 after 1 maze rechallenge");
    check(queryInt(ctx, "SELECT COUNT(*) FROM character_inventory WHERE character_id=6") == 0,
        "[GUARD-2] ticket must be deleted after 1 maze rechallenge");
    check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=6 AND stage_id='"
        + STAGE_MAZE + "'") == 1, "[GUARD-2] maze daily entry count must be exactly 1");
    check(!L084_RechallengeGateGuard.isCharacterInProgress(5)
        && !L084_RechallengeGateGuard.isCharacterInProgress(6),
        "[GUARD-2] character mutex must be released after 32-thread race");
    System.out.println("[GUARD-2] 32-thread rechallenge barrier: fatigue=1/31, maze_ticket+daily=1/31");
  }

  private static void testGuard3NormalSoloAndPartyRechallenge(GameContext ctx, P12WaveStateDao dao)
      throws Exception {
    execSql(ctx,
        "UPDATE game_character SET gold=300 WHERE id IN (7, 8)",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(7, 0, 0, '" + TICKET_ID + "', 2, 0),(8, 0, 0, '" + TICKET_ID + "', 2, 0)");
    EmbeddedChannel ch7 = new EmbeddedChannel();
    EmbeddedChannel ch8 = new EmbeddedChannel();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Session s7 = makeSession(7, 7, STAGE_MAZE, false, ch7);
      Session s8 = makeSession(8, 8, STAGE_MAZE, false, ch8);
      s7.dungeonRunId("run-party-7");
      s8.dungeonRunId("run-party-8");
      CyclicBarrier barrier = new CyclicBarrier(2);
      RechallengeContext rctx = new RechallengeContext(
          ctx.stageInfos(), 1, 0L, ctx.config().effectiveResourceRoot(), null);
      Future<Boolean> f7 = pool.submit(() -> runPartyMember(barrier, dao, 7, s7, rctx));
      Future<Boolean> f8 = pool.submit(() -> runPartyMember(barrier, dao, 8, s8, rctx));
      check(f7.get(15, TimeUnit.SECONDS) && f8.get(15, TimeUnit.SECONDS),
          "[GUARD-3] both party members with valid tickets must succeed");
      check(s7.dungeonRunId() == null && s8.dungeonRunId() == null,
          "[GUARD-3] dungeonRunId must reset to null after committed rechallenge");
      check("RESET".equals(dao.loadProgressionValue(7, "stage_restart_ready", "")),
          "[GUARD-3] stage_restart_ready must be RESET");
      check(dao.loadProgressionLevel(7, "stage_rechallenges", 0) == 1,
          "[GUARD-3] stage_rechallenges must increment to 1");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=7") == 200
          && queryInt(ctx, "SELECT stack_count FROM character_inventory WHERE character_id=7") == 1,
          "[GUARD-3] normal rechallenge must deduct exact 100 gold and 1 ticket");
      System.out.println("[GUARD-3] normal solo/party rechallenge passed with stock parity");
    } finally {
      pool.shutdownNow();
      ch7.finishAndReleaseAll();
      ch8.finishAndReleaseAll();
    }
  }

  private static boolean runPartyMember(
      CyclicBarrier barrier, P12WaveStateDao dao, int charId, Session session, RechallengeContext rctx)
      throws Exception {
    barrier.await(10, TimeUnit.SECONDS);
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean ok = L084_RechallengeGateGuard.tryAcquireAndValidate(dao, charId, session, overrides, rctx);
    return ok && Integer.valueOf(0).equals(overrides.get("Result"));
  }

  private static void testGuard4SqliteRollbackRestoresRunIdAndMutex(
      GameContext ctx, P12WaveStateDao dao) throws Exception {
    execSql(ctx,
        "UPDATE game_character SET gold=100 WHERE id=9",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(9, 0, 0, '" + TICKET_ID + "', 1, 0)");
    int fatigueBefore = queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=9");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeSession(9, 9, STAGE_MAZE, false, channel);
      session.dungeonRunId("run-rollback-preserve");
      Map<String, Object> overrides = new LinkedHashMap<>();
      RechallengeContext failingCtx = new RechallengeContext(
          ctx.stageInfos(), 1, 0L, ctx.config().effectiveResourceRoot(),
          (conn, recorded) -> {
            throw new SQLException("simulated sqlite rollback before commit");
          });
      boolean failed = L084_RechallengeGateGuard.tryAcquireAndValidate(dao, 9, session, overrides, failingCtx);
      check(!failed && Integer.valueOf(1).equals(overrides.get("Result")),
          "[GUARD-4] rollback must return false and Result=1");
      check("run-rollback-preserve".equals(session.dungeonRunId()),
          "[GUARD-4] rollback must preserve dungeonRunId");
      check(!L084_RechallengeGateGuard.isInProgress(session)
          && !L084_RechallengeGateGuard.isCharacterInProgress(9),
          "[GUARD-4] rollback must release mutex tokens");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=9") == fatigueBefore,
          "[GUARD-4] rollback must restore fatigue");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=9") == 100,
          "[GUARD-4] rollback must restore gold");
      check(queryInt(ctx, "SELECT stack_count FROM character_inventory WHERE character_id=9") == 1,
          "[GUARD-4] rollback must restore ticket");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=9") == 0,
          "[GUARD-4] rollback must restore daily count");

      Map<String, Object> retryOverrides = new LinkedHashMap<>();
      RechallengeContext okCtx = new RechallengeContext(
          ctx.stageInfos(), 1, 0L, ctx.config().effectiveResourceRoot(), null);
      boolean retried = L084_RechallengeGateGuard.tryAcquireAndValidate(dao, 9, session, retryOverrides, okCtx);
      check(retried && Integer.valueOf(0).equals(retryOverrides.get("Result")),
          "[GUARD-4] subsequent rechallenge after rollback must succeed without deadlock");
      check(session.dungeonRunId() == null, "[GUARD-4] committed retry must reset dungeonRunId");
      System.out.println("[GUARD-4] sqlite rollback preserved dungeonRunId, resources, and unlocked retry");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static int[] runConcurrentStandardEntries(
      GameContext ctx, int charId, StartStagePacket.Result req) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < THREADS; i++) {
        futures.add(pool.submit(() -> {
          EmbeddedChannel ch = new EmbeddedChannel();
          try {
            Session s = makeSession(charId, charId, STAGE_VILLAGE, true, ch);
            barrier.await(15, TimeUnit.SECONDS);
            if (DungeonEntry.authorize(ctx, s, req) != null) {
              ok.incrementAndGet();
            } else {
              rejected.incrementAndGet();
            }
          } catch (Exception failure) {
            throw new RuntimeException(failure);
          } finally {
            ch.finishAndReleaseAll();
          }
        }));
      }
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
      return new int[] {ok.get(), rejected.get()};
    } finally {
      pool.shutdownNow();
    }
  }

  private static int[] runConcurrentRechallenge(
      GameContext ctx, P12WaveStateDao dao, int charId, String stageId,
      int mazeStep, boolean sharedSession) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    EmbeddedChannel sharedCh = sharedSession ? new EmbeddedChannel() : null;
    Session shared = sharedSession ? makeSession(charId, charId, stageId, false, sharedCh) : null;
    if (shared != null) {
      shared.dungeonRunId("run-shared-" + charId);
    }
    RechallengeContext rctx = new RechallengeContext(
        ctx.stageInfos(), mazeStep, 0L, ctx.config().effectiveResourceRoot(), null);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < THREADS; i++) {
        futures.add(pool.submit(() -> {
          EmbeddedChannel localCh = sharedSession ? null : new EmbeddedChannel();
          try {
            Session s = sharedSession ? shared : makeSession(charId, charId, stageId, false, localCh);
            if (!sharedSession) {
              s.dungeonRunId("run-local-" + charId);
            }
            Map<String, Object> overrides = new LinkedHashMap<>();
            barrier.await(15, TimeUnit.SECONDS);
            boolean passed = L084_RechallengeGateGuard.tryAcquireAndValidate(dao, charId, s, overrides, rctx);
            if (passed && Integer.valueOf(0).equals(overrides.get("Result"))) {
              ok.incrementAndGet();
            } else {
              rejected.incrementAndGet();
            }
          } catch (Exception failure) {
            throw new RuntimeException(failure);
          } finally {
            if (localCh != null) {
              localCh.finishAndReleaseAll();
            }
          }
        }));
      }
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
      return new int[] {ok.get(), rejected.get()};
    } finally {
      pool.shutdownNow();
      if (sharedCh != null) {
        sharedCh.finishAndReleaseAll();
      }
    }
  }

  private static void invokeUnpatchedRechallenge(
      P12WaveStateDao dao, int charId, Session session, Map<String, Object> overrides)
      throws Exception {
    Method m = StageLobbyStateStore.class.getDeclaredMethod(
        "handleRequestRechallenge", P12WaveStateDao.class, int.class, Session.class, Map.class);
    m.setAccessible(true);
    m.invoke(null, dao, charId, session, overrides);
  }

  private static GameContext openGameContext(
      ServerConfig config, Database db, WaveSpawner.View view) throws Exception {
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(
        ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, view);
  }

  private static Session makeSession(
      long accountId, int charId, String stageId, boolean village, EmbeddedChannel ch) {
    Session s = new Session("l084-test-" + charId, ch, Stage.GAME);
    s.accountId(accountId);
    s.characterId(charId);
    s.currentStage(stageId);
    s.combatSector("Sector01");
    s.villageEntry(village);
    s.dungeonDifficulty(1);
    return s;
  }

  private static StartStagePacket.Result stageReq(String stageId, int mazeStep) {
    return new StartStagePacket.Result(
        ItemHash.of(stageId), true, "", 1, false, false, true, false, mazeStep, 0);
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(formulaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(a, b) return a + b; end\n");
    Files.writeString(stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(dbDir.resolve("GeneralInfo.xml"), "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Files.writeString(stageDir.resolve(STAGE_MAZE + ".xml"), minimalStageXml(STAGE_MAZE));
    Files.writeString(dbDir.resolve("ParallelMazeInfo.xml"), minimalMazeXml());
    Files.writeString(Files.createDirectories(dbDir.resolve("Buff")).resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
  }

  private static String minimalStageXml(String stageId) {
    return "<allm><Stage><item type=\"Apple::Sdb::StageInfo\"><Id value=\"" + stageId + "\"/>"
        + "<StageType value=\"STAGE\"/><StartingSectorId value=\"Sector01\"/><Sectors>"
        + "<item type=\"Apple::Sdb::Sector\"><Id value=\"Sector01\"/><SectorPath value=\"m.sec\"/>"
        + "<StartingPosition value=\"(0, 0, 0)\"/><SectorCenterPosition value=\"(0, 0, 0)\"/><PopInfos>"
        + "<item type=\"Apple::Sdb::SectorInfo::PopInfo\"><NpcId value=\"Mob01\"/>"
        + "<Position value=\"(0, 0, 0)\"/><Direction value=\"(0, 0, 1)\"/>"
        + "<LocationId value=\"Loc1\"/><TeamId value=\"Enemy\"/></item></PopInfos></item>"
        + "<item type=\"Apple::Sdb::Sector\"><Id value=\"SectorBoss\"/><SectorPath value=\"mb.sec\"/>"
        + "<StartingPosition value=\"(0, 0, 0)\"/><SectorCenterPosition value=\"(0, 0, 0)\"/><PopInfos>"
        + "<item type=\"Apple::Sdb::SectorInfo::PopInfo\"><NpcId value=\"Mob01\"/>"
        + "<Position value=\"(0, 0, 0)\"/><Direction value=\"(0, 0, 1)\"/>"
        + "<LocationId value=\"Loc1\"/><TeamId value=\"Enemy\"/></item></PopInfos></item>"
        + "</Sectors></item></Stage></allm>";
  }

  private static String minimalMazeXml() {
    return "<allm><ParallelMazeInfo><StageId value=\"" + STAGE_MAZE + "\"/>"
        + "<StageClearLimitMinutes value=\"10\"/><BossSectorOpenPoint value=\"100\"/>"
        + "<NpcPopValueRange value=\"(1, 2)\"/><NpcPopCountPerSector value=\"(1, 2)\"/>"
        + "<NpcPopCombineRadius value=\"5.0\"/><TimeOverRewardRate value=\"0.5\"/>"
        + "<DefaultClearStep value=\"1\"/><BonusStepCount value=\"1\"/>"
        + "<AbilityInfo><WithinTimeLimitClearPoint value=\"1\"/><TimeoutClearPoint value=\"1\"/>"
        + "<MaxPointLimit value=\"10\"/></AbilityInfo><SpecialBuffIds/><StepInfos>"
        + "<item><key value=\"1\"/><value><NpcLevel value=\"10\"/><StageClearExp value=\"100\"/>"
        + "<BossItemBundleId value=\"\"/><RequiredDPS value=\"0\"/><EntranceFee value=\"100\"/>"
        + "<RequireItems><item><key value=\"" + TICKET_ID + "\"/><value value=\"1\"/></item></RequireItems>"
        + "</value></item></StepInfos><MazeTypeInfos><item><key value=\"1\"/>"
        + "<value><StepRange value=\"(1, 10)\"/><UpgradableAbilitySetIndex value=\"1\"/></value></item>"
        + "</MazeTypeInfos><NpcRankInfos><item><Rank value=\"NORMAL\"/><PopCost value=\"1\"/>"
        + "<PopProbability value=\"100\"/><SpecialBuffCount value=\"(0, 0)\"/>"
        + "<SpecialBuffProbability value=\"0.0\"/><ItemBundleId value=\"B1\"/></item></NpcRankInfos>"
        + "<CandidateStageInfos><item><StageId value=\"" + STAGE_MAZE + "\"/>"
        + "<BossSectorId value=\"SectorBoss\"/><ExceptedSectorIds/></item></CandidateStageInfos>"
        + "</ParallelMazeInfo></allm>";
  }

  private static void prepareCatalogSchema(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
          + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT,"
          + " Level TEXT, IsStageLevelByPlayer TEXT, EnterLevelRange TEXT,"
          + " MaxDailyPlayCount TEXT, Fatigue TEXT, RandomSector_Enable TEXT, src_file TEXT,"
          + " StartingSectorId TEXT DEFAULT 'Sector01', StartingPosition TEXT DEFAULT '(0,0)',"
          + " StartingRectangle TEXT DEFAULT '(0,0,4,4)')");
      st.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
          + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT, IsBossSector TEXT DEFAULT 'false')");
      st.execute("CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
          + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
          + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute("CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)");
      st.execute("CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
          + " StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
          + " AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
    }
  }

  private static void prepareRuntimeTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER UNIQUE)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT, event TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type TEXT, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, entered_at TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, slot INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT OR IGNORE INTO vip_level_rule(level, min_point, tier, sub) VALUES(1, 0, 'BRONZE', 1)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(stage_level INTEGER PRIMARY KEY, required_critical REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS p4_solo_endgame_progress(character_id INTEGER NOT NULL, mode TEXT NOT NULL, content_id TEXT NOT NULL, period TEXT NOT NULL, clear_count INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, mode, content_id, period))");
    }
  }

  private static void seedFixtureData(GameContext ctx) throws Exception {
    execSql(ctx,
        "INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 10, 'Warrior')",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)",
        "INSERT INTO StageInfo(row_id,Id,StageType,MinimumLevelToGetLicense,OpenAllDifficultiesByLevelUp,"
            + "Level,IsStageLevelByPlayer,EnterLevelRange,MaxDailyPlayCount,Fatigue,RandomSector_Enable,src_file) VALUES"
            + " (1,'" + STAGE_VILLAGE + "','VILLAGE','1','true','1','false','(1,99)','0','0','false','v.xml'),"
            + " (2,'" + STAGE_NORMAL + "','STAGE','1','true','10','false','(1,99)','0','1','false','n.xml'),"
            + " (3,'" + STAGE_DAILY_1 + "','STAGE','1','true','10','false','(1,99)','1','1','false','d.xml'),"
            + " (4,'" + STAGE_MAZE + "','STAGE','1','true','10','false','(1,99)','1','1','false','m.xml'),"
            + " (5,'" + STAGE_EVENT + "','STAGE','1','true','10','false','(1,99)','0','1','false','e.xml')",
        "INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,StartingPosition,SectorPath) VALUES"
            + " (1,'StageInfo','1','0','Sector01','0,0,0','v.sec'),(2,'StageInfo','2','0','Sector01','0,0,0','n.sec'),"
            + " (3,'StageInfo','3','0','Sector01','0,0,0','d.sec'),(4,'StageInfo','4','0','Sector01','0,0,0','m.sec'),"
            + " (5,'StageInfo','4','1','SectorBoss','0,0,0','mb.sec'),(6,'StageInfo','5','0','Sector01','0,0,0','e.sec')",
        "INSERT INTO PopInfo(row_id,_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,Position,Direction,LocationId,TeamId) VALUES"
            + " (1,'Sector','2','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (2,'Sector','3','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (3,'Sector','4','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (4,'Sector','5','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (5,'Sector','6','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy')",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) SELECT Id, 'NORMAL' FROM StageInfo",
        "INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES"
            + " ('stage_license.level_unlock','true'),"
            + " ('dungeon_entry.enforce_fatigue_in_solo','true'),"
            + " ('dungeon_entry.default_fatigue_cost','1')");
    String today = DailyGrants.businessDay().toString();
    for (int id = 1; id <= 9; id++) {
      execSql(ctx,
          "INSERT INTO account(id, login, password_hash) VALUES(" + id + ", 'u" + id + "', 'h')",
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES(" + id + "," + id + ",0,'Hero" + id + "',10,60,0)",
          "INSERT INTO character_fatigue(character_id, business_day, base_spent, membership_spent)"
              + " VALUES(" + id + ",'" + today + "',0,0)");
      ctx.stageLicenses().refresh(id);
    }
  }

  private static void execSql(GameContext ctx, String... statements) throws Exception {
    try (Connection conn = ctx.database().open(); Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static int queryInt(GameContext ctx, String sql) throws Exception {
    try (Connection conn = ctx.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
