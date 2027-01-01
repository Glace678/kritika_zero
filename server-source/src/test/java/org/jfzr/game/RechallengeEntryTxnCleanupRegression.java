// 【模块职责】专项回归验证 0xBDD4 再战的统一入场资源事务、在线门禁、缺表 Fail-Closed、并发锁与跨子系统清理。
// 【上游入口与下游输出】独立 main 入口通过 P12WaveRouter 驱动 StageLobbyStateStore，核对资源原子扣减与新 runId 隔离。
// 【线程模型与不变量】并发用例以 CountDownLatch 对齐同角色双线程争抢，结束后关闭上下文并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更再战准入或清理契约后必须复跑本回归、LoopG12StageRankingEventRegression 与 P12AllWavesRegression。

package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;

public final class RechallengeEntryTxnCleanupRegression {
  private static final String STAGE_DAILY = "TestStageDaily";
  private static final String STAGE_MAZE = "TestStageMaze";
  private static final String STAGE_ENDGAME = "WorldBoss_Rech_01";
  private static final String STAGE_EVENT_VAULT = "Event_GoldVault";
  private static final String TICKET_ID = "Item_Maze_Ticket_01";
  private static int assertions;

  private RechallengeEntryTxnCleanupRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("RechallengeEntryTxnCleanupRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    try {
      verifyDailyEndgameAndMazeTicketLimits();
      verifyOnlineGatesAndMissingTableFailClosed();
      verifyConcurrentRechallengeAntiReplay();
      verifyUniqueRunKeyAndCrossSubsystemCleanup();
      verifyEventLimitRechallengeLinkage();
      System.out.println("RECHALLENGE_ENTRY_TXN_CLEANUP_REGRESSION OK (" + assertions + " assertions)");
    } finally {
      P12WaveRouter.shutdownAllBatchEngines();
      StageLobbyStateStore.resetClock();
      StageEventLimitStore.resetClock();
    }
  }

  private static void verifyDailyEndgameAndMazeTicketLimits() throws Exception {
    Path tempRoot = Files.createTempDirectory("jfzr-rech-limits-");
    Path dbPath = tempRoot.resolve("limits.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    String prevWbLimit = System.getProperty("singleplayer.rebalance.phase4.worldboss.daily-limit");
    System.setProperty("singleplayer.rebalance.phase4.worldboss.daily-limit", "1");
    try {
      prepareMinimalResources(resRoot);
      prepareCatalogTables(dbPath);
      ServerConfig config = buildConfig(dbPath, resRoot);
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      prepareEntryRuntimeTables(db);
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      try (GameContext ctx = new GameContext(config, db, view)) {
        seedLimitFixture(db);
        assertDailyLimitEnforced(ctx, db);
        assertSoloEndgameLimitEnforced(ctx, db);
        assertMazeTicketAndGoldAtomicRollback(ctx, db);
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      if (prevWbLimit == null) {
        System.clearProperty("singleplayer.rebalance.phase4.worldboss.daily-limit");
      } else {
        System.setProperty("singleplayer.rebalance.phase4.worldboss.daily-limit", prevWbLimit);
      }
      org.jfzr.protocol.NpcClassifier.bindSources("", null);
      deleteRecursive(tempRoot);
    }
  }

  private static void assertDailyLimitEnforced(GameContext ctx, Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    EmbeddedChannel ch = new EmbeddedChannel();
    Session hero = newOnlineSession("rech-daily", ch, 101, 9101L, 5101, STAGE_DAILY);
    hero.dungeonRunId("daily-run-101");
    seedGroundLootRow(db, 101, "daily-run-101", "Sector01", "Item_Test_Drop");
    check(
        !new MonsterLootDao(db).ground(101L, "daily-run-101", "Sector01").isEmpty(),
        "ground loot exists for old runKey before 0xBDD4");
    hero.combatPlayerHp(0.0);
    dao.upsertProgressionState(101, "stage_restart_ready", "READY", 1);
    var room1 = hero.stageRoom();
    check(rechallengeResult(ctx, hero) == 0, "daily maxDaily=1 allows first 0xBDD4");
    check(hero.stageRoom() != room1, "first daily 0xBDD4 resets room");
    check(queryFatigueSpent(db, 101) == 2, "first daily 0xBDD4 deducts 2 fatigue");
    check(
        new MonsterLootDao(db).ground(101L, "daily-run-101", "Sector01").isEmpty(),
        "MonsterLootSync.purgeRunIfChanged purges old runKey ground loot on 0xBDD4");

    hero.combatPlayerHp(0.0);
    dao.upsertProgressionState(101, "stage_restart_ready", "READY", 1);
    var room2 = hero.stageRoom();
    check(rechallengeResult(ctx, hero) == 1, "second 0xBDD4 rejected when maxDaily=1 exhausted");
    check(hero.stageRoom() == room2, "rejected daily 0xBDD4 does not reset room");
    check(queryFatigueSpent(db, 101) == 2, "rejected daily 0xBDD4 rolls back fatigue");
    StageLobbyStateStore.forgetSession(101);
    ch.finishAndReleaseAll();
  }

  private static void assertSoloEndgameLimitEnforced(GameContext ctx, Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    EmbeddedChannel ch = new EmbeddedChannel();
    Session hero = newOnlineSession("rech-endgame", ch, 102, 9102L, 5102, STAGE_ENDGAME);
    hero.combatPlayerHp(0.0);
    dao.upsertProgressionState(102, "stage_restart_ready", "READY", 1);
    check(rechallengeResult(ctx, hero) == 0, "first SoloEndgame 0xBDD4 allowed within limit=1");
    check(queryFatigueSpent(db, 102) == 2, "first SoloEndgame 0xBDD4 deducts 2 fatigue");

    hero.combatPlayerHp(0.0);
    dao.upsertProgressionState(102, "stage_restart_ready", "READY", 1);
    var roomBefore = hero.stageRoom();
    check(rechallengeResult(ctx, hero) == 1, "second SoloEndgame 0xBDD4 rejected at limit=1");
    check(hero.stageRoom() == roomBefore, "rejected SoloEndgame 0xBDD4 preserves room");
    check(queryFatigueSpent(db, 102) == 2, "rejected SoloEndgame 0xBDD4 rolls back fatigue");
    StageLobbyStateStore.forgetSession(102);
    ch.finishAndReleaseAll();
  }

  private static void assertMazeTicketAndGoldAtomicRollback(GameContext ctx, Database db)
      throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    EmbeddedChannel ch = new EmbeddedChannel();
    Session hero = newOnlineSession("rech-maze", ch, 103, 9103L, 5103, STAGE_MAZE);
    hero.dungeonDifficulty(1);
    hero.combatPlayerHp(0.0);

    // Case 1: has gold (500) & fatigue, but 0 tickets -> rejected, gold & fatigue untouched
    dao.upsertProgressionState(103, "stage_restart_ready", "READY", 1);
    var roomNoTicket = hero.stageRoom();
    check(rechallengeResult(ctx, hero) == 1, "maze 0xBDD4 rejected without ticket");
    check(hero.stageRoom() == roomNoTicket, "missing ticket does not reset room");
    check(queryGold(db, 103) == 500L && queryFatigueSpent(db, 103) == 0,
        "missing ticket rolls back gold and fatigue");

    // Case 2: grant 1 ticket, set gold=50 (<100 fee) -> rejected, ticket & fatigue untouched
    execSql(db,
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped) "
            + "VALUES(103, 0, 1, '" + TICKET_ID + "', 1, 0)",
        "UPDATE game_character SET gold = 50 WHERE id = 103");
    var roomLowGold = hero.stageRoom();
    check(rechallengeResult(ctx, hero) == 1, "maze 0xBDD4 rejected with insufficient gold");
    check(hero.stageRoom() == roomLowGold, "insufficient gold does not reset room");
    check(queryGold(db, 103) == 50L
            && queryTicketCount(db, 103) == 1
            && queryFatigueSpent(db, 103) == 0,
        "insufficient gold preserves ticket, gold, and fatigue");

    // Case 3: sufficient gold (500), 1 ticket, fatigue -> succeeds atomically
    execSql(db, "UPDATE game_character SET gold = 500 WHERE id = 103");
    check(rechallengeResult(ctx, hero) == 0, "maze 0xBDD4 succeeds with gold, ticket, and fatigue");
    check(hero.stageRoom() != roomLowGold, "successful maze 0xBDD4 resets room");
    check(queryGold(db, 103) == 400L
            && queryTicketCount(db, 103) == 0
            && queryFatigueSpent(db, 103) == 2,
        "successful maze 0xBDD4 deducts 100 gold, 1 ticket, and 2 fatigue atomically");

    // Case 4: ticket now exhausted -> rejected again without touching gold or fatigue
    hero.combatPlayerHp(0.0);
    dao.upsertProgressionState(103, "stage_restart_ready", "READY", 1);
    var roomAfter = hero.stageRoom();
    check(rechallengeResult(ctx, hero) == 1, "maze 0xBDD4 rejected after ticket consumed");
    check(hero.stageRoom() == roomAfter
            && queryGold(db, 103) == 400L
            && queryFatigueSpent(db, 103) == 2,
        "exhausted ticket rejects without mutating room, gold, or fatigue");
    StageLobbyStateStore.forgetSession(103);
    ch.finishAndReleaseAll();
  }

  private static void verifyOnlineGatesAndMissingTableFailClosed() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-rech-gates-");
    Database db = new Database(dir.resolve("gates.db").toString());
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      seedBasicFatigueTables(db, 201, 20);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session hero = newOnlineSession("rech-gates", ch, 201, 9201L, 5201, "Ep01Village01");
      hero.combatPlayerHp(0.0);
      dao.upsertProgressionState(201, "stage_restart_ready", "READY", 1);

      // 1. Town rejected even with stage_restart_ready=1 and HP=0
      check(dispatchRechallengeResult(db, hero) == 1, "online 0xBDD4 rejected in town");
      check(queryFatigueSpent(db, 201) == 0, "town rejection deducts no fatigue");

      // 2. Combat dungeon NOT settled and alive: both 0x2A96(1) and 0xBDD4 rejected even if stage_restart_ready=1
      hero.currentStage("Ep05Stage01");
      hero.dungeonRunId("unsettled-run-201");
      hero.combatPlayerHp(100.0);
      dao.upsertProgressionState(201, "stage_restart_ready", "RESET", 0);
      var unsettledRoom = hero.stageRoom();
      Map<String, Object> badReady =
          dispatchAndDecode(
              db, hero, P12CombatStageService.OP_STAGE_RESTART_READY, new PacketWriter().u32(1).toByteArray());
      check(
          ((Number) badReady.get("Result")).intValue() == 1
              && ((Number) badReady.get("ReadyState")).intValue() == 0
              && dao.loadProgressionLevel(201, "stage_restart_ready", 0) == 0,
          "online 0x2A96(1) rejected when room unsettled and player alive");
      dao.upsertProgressionState(201, "stage_restart_ready", "READY", 1);
      check(dispatchRechallengeResult(db, hero) == 1,
          "online 0xBDD4 rejected when room unsettled and player alive even with stage_restart_ready=1");
      check(hero.stageRoom() == unsettledRoom
              && "unsettled-run-201".equals(hero.dungeonRunId())
              && queryFatigueSpent(db, 201) == 0,
          "unsettled rejection preserves room, dungeonRunId, and fatigue");

      // 3. Settled combat room allows 0xBDD4 even with stage_restart_ready=0
      dao.upsertProgressionState(201, "stage_restart_ready", "RESET", 0);
      bindBossSectorForSettlement(hero, dir);
      hero.stageRoom().combat().setBossSerial(9902);
      hero.stageRoom().combat().onMonsterDeath(hero, 9902);
      check(hero.stageRoom().combat().settlementDone(), "combat room marked settled");
      check(dispatchRechallengeResult(db, hero) == 0,
          "online 0xBDD4 allowed when combat room is settled");
      check(hero.stageRoom() != unsettledRoom && queryFatigueSpent(db, 201) == 2,
          "settled 0xBDD4 resets room and deducts fatigue");

      // 3b. Explicit death terminal state (combatPlayerHp == 0.0) allows 0x2A96(1) and 0xBDD4
      hero.combatPlayerHp(0.0);
      Map<String, Object> deadReady =
          dispatchAndDecode(
              db, hero, P12CombatStageService.OP_STAGE_RESTART_READY, new PacketWriter().u32(1).toByteArray());
      check(
          ((Number) deadReady.get("Result")).intValue() == 0
              && ((Number) deadReady.get("ReadyState")).intValue() == 1,
          "online 0x2A96(1) allowed when player is dead (combatPlayerHp == 0.0)");
      var roomBeforeDeathRech = hero.stageRoom();
      check(dispatchRechallengeResult(db, hero) == 0,
          "online 0xBDD4 allowed when player is dead (combatPlayerHp == 0.0)");
      check(hero.stageRoom() != roomBeforeDeathRech && queryFatigueSpent(db, 201) == 4,
          "death-state 0xBDD4 resets room and deducts fatigue");

      // 4. Missing character_fatigue table -> online Fail-Closed
      execSql(db, "DROP TABLE character_fatigue");
      hero.combatPlayerHp(0.0);
      dao.upsertProgressionState(201, "stage_restart_ready", "READY", 1);
      var roomBeforeDrop = hero.stageRoom();
      check(dispatchRechallengeResult(db, hero) == 1,
          "online 0xBDD4 fails closed when character_fatigue table is missing");
      check(hero.stageRoom() == roomBeforeDrop,
          "missing fatigue table rejection preserves room");
    } finally {
      StageLobbyStateStore.forgetSession(201);
      ch.finishAndReleaseAll();
      deleteRecursive(dir);
    }
  }

  private static void verifyConcurrentRechallengeAntiReplay() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-rech-conc-");
    Database db = new Database(dir.resolve("conc.db").toString());
    EmbeddedChannel ch = new EmbeddedChannel();
    var pool = Executors.newFixedThreadPool(2);
    try {
      seedBasicFatigueTables(db, 301, 2); // Only enough fatigue (2) for 1 rechallenge (cost=2)
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session hero = newOnlineSession("rech-conc", ch, 301, 9301L, 5301, "Ep05Stage01");
      hero.combatPlayerHp(0.0);
      dao.upsertProgressionState(301, "stage_restart_ready", "READY", 1);

      CountDownLatch ready = new CountDownLatch(2);
      CountDownLatch go = new CountDownLatch(1);
      AtomicInteger ok = new AtomicInteger();
      AtomicInteger fail = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            go.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
          }
          int res = dispatchRechallengeResult(db, hero);
          if (res == 0) {
            ok.incrementAndGet();
          } else {
            fail.incrementAndGet();
          }
        }));
      }
      check(ready.await(5, TimeUnit.SECONDS), "both concurrent threads ready");
      go.countDown();
      for (Future<?> f : futures) {
        f.get(10, TimeUnit.SECONDS);
      }
      check(ok.get() == 1 && fail.get() == 1,
          "concurrent 0xBDD4 yields exactly 1 success and 1 rejection");
      check(queryFatigueSpent(db, 301) == 2,
          "concurrent 0xBDD4 deducts fatigue exactly once (no double spend)");
      check(dao.loadProgressionLevel(301, "stage_rechallenges", 0) == 1,
          "concurrent 0xBDD4 increments stage_rechallenges exactly once");
    } finally {
      pool.shutdownNow();
      ch.finishAndReleaseAll();
      deleteRecursive(dir);
    }
  }

  private static void verifyUniqueRunKeyAndCrossSubsystemCleanup() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-rech-cleanup-");
    Database db = new Database(dir.resolve("cleanup.db").toString());
    EmbeddedChannel ch = new EmbeddedChannel();
    BuffTickScheduler testBuffs = new BuffTickScheduler(null, null);
    P12CombatReports.bindDefaultBuffScheduler(testBuffs);
    StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-30T10:00:00Z"), ZoneOffset.UTC));
    try {
      seedBasicFatigueTables(db, 401, 20);
      execSql(db,
          "CREATE TABLE IF NOT EXISTS StageInfo (Id TEXT PRIMARY KEY, StageType TEXT)",
          "INSERT OR REPLACE INTO StageInfo(Id, StageType) VALUES('Ep05Stage01', 'STAGE')",
          "CREATE TABLE IF NOT EXISTS NpcInfo (Id TEXT PRIMARY KEY, BaseNpcId TEXT, Rank TEXT, Level INTEGER)",
          "INSERT OR REPLACE INTO NpcInfo(Id, BaseNpcId, Rank, Level) VALUES('Boss_Goblin01', 'Goblin', 'BOSS', 60)",
          "CREATE TABLE IF NOT EXISTS IntrusionInfo (Id TEXT, StageId TEXT, NpcId TEXT, Probability REAL, DropId TEXT)",
          "INSERT INTO IntrusionInfo(Id, StageId, NpcId, Probability, DropId) VALUES('INT_1', 'Ep05Stage01', 'Npc_Intruder_01', 1.0, 'Drop_01')");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session hero = newOnlineSession("rech-clean", ch, 401, 9401L, 5401, "Ep05Stage01");
      hero.dungeonRunId("initial-run-401");
      String oldRunKey = StageLobbyStateStore.resolveStageRunKey(hero);
      check("initial-run-401".equals(oldRunKey), "initial runKey matches initial dungeonRunId");

      // Spawn alive monster so 0xD509 transform succeeds online
      hero.questNpc(9901, "Boss_Goblin01");
      StageCombatState combat = hero.stageRoom().combat();
      combat.noteFrame(hero, 1, 0xF704,
          StageCombatState.buildCreatePopInfoNpc(0, 9901, hero.playerSerial(), 1000L, 1000L));
      combat.monsterHp(9901, 1000.0);

      // 1. Trigger 0x2997 intrusion in run 1
      Map<String, Object> intr1 =
          dispatchAndDecode(db, hero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
      check(((Number) intr1.get("Result")).intValue() == 0, "run 1 0x2997 intrusion succeeds");

      // 2. Trigger 0xD509 transform in run 1
      byte[] tfBody = new PacketWriter().bytes(RoleListBuilder.wstr("Boss_Goblin01")).u8(1).toByteArray();
      Map<String, Object> tf1 =
          dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, tfBody);
      check(Boolean.TRUE.equals(tf1.get("IsValiationPass")), "run 1 0xD509 transform succeeds");
      check(StageLobbyStateStore.loadActiveTransform(dao, 401, hero) != null,
          "run 1 transform persisted in g12_stage_transform_state");

      // 3. Add BuffTickScheduler buff & floor effect for playerSerial=5401
      long nowMs = System.currentTimeMillis();
      testBuffs.applyBuff(5401, 5401, new BuffTickScheduler.BuffSpec(
          "Buff_Rech_Test", "COMBAT", 1, 1, 60_000L, 1000L, 0.0, 0.0, Map.of(), true, false), nowMs);
      testBuffs.addFloor(new BuffTickScheduler.FloorEffect(
          5401, 701, "Floor_Fire", 0f, 0f, 0f, 0f, 0f, 1f, nowMs + 60_000L, true));
      check(!testBuffs.activeBuffs(5401, nowMs).isEmpty() && !testBuffs.activeFloors(nowMs).isEmpty(),
          "buff and floor active before rechallenge");

      // 4. Open active hunting session via StageInfo fallback (non-event-rule stage)
      byte[] startEventBody =
          wrapNativeEnvelope(
              P12CombatStageService.OP_START_EVENT_STAGE,
              new PacketWriter().bytes(RoleListBuilder.wstr("Ep05Stage01")).toByteArray(),
              1);
      Map<String, Object> ev1 =
          dispatchAndDecode(db, hero, P12CombatStageService.OP_START_EVENT_STAGE, startEventBody);
      check(Boolean.TRUE.equals(ev1.get("IsValidationPass")), "hunting session opened before rechallenge");

      // 5. Execute legal 0xBDD4 rechallenge (death terminal state)
      hero.combatPlayerHp(0.0);
      dao.upsertProgressionState(401, "stage_restart_ready", "READY", 1);
      check(dispatchRechallengeResult(db, hero) == 0, "cleanup test 0xBDD4 succeeds");
      check(
          StageLobbyStateStore.isRechallengeLockTracked(401),
          "RECHALLENGE_LOCKS tracks characterId after 0xBDD4");

      // Verify new unique dungeonRunId & non-colliding runKey
      String newRunId = hero.dungeonRunId();
      String newRunKey = StageLobbyStateStore.resolveStageRunKey(hero);
      check(newRunId != null && !newRunId.isBlank() && !newRunId.equals(oldRunKey),
          "new dungeonRunId is non-empty and differs from old runId");
      check(!"Ep05Stage01#0".equals(newRunKey) && newRunKey.equals(newRunId),
          "resolveStageRunKey returns new unique runId rather than stageId#0");

      // Verify BuffTickScheduler buffs & floors cleared
      long afterMs = System.currentTimeMillis();
      check(testBuffs.activeBuffs(5401, afterMs).isEmpty(),
          "BuffTickScheduler activeBuffs cleared on rechallenge");
      check(testBuffs.activeFloors(afterMs).stream().noneMatch(f -> f.ownerSerial() == 5401),
          "BuffTickScheduler owner floors cleared on rechallenge");

      // Verify hunting session archived
      check("ENDED".equals(queryHuntingState(db, 401)),
          "g12_npc_hunting_session archived to ENDED on rechallenge");

      // Verify old transform state deleted and progression key reset
      check(countTransformRows(db, 401, oldRunKey) == 0,
          "old g12_stage_transform_state row deleted on rechallenge");
      check("".equals(dao.loadProgressionValue(401, "active_transform_monster", "STALE")),
          "active_transform_monster progression key cleared on rechallenge");

      // Verify run 2 0x2997 intrusion succeeds with no primary key collision
      Map<String, Object> intr2 =
          dispatchAndDecode(db, hero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
      check(((Number) intr2.get("Result")).intValue() == 0,
          "run 2 0x2997 intrusion succeeds without colliding with run 1");
      check(countIntrusionRows(db, 401) == 2,
          "g12_stage_intrusion_run holds 2 distinct run_key rows across rechallenge");

      // Verify forgetSession removes RECHALLENGE_LOCKS entry
      StageLobbyStateStore.forgetSession(401);
      check(
          !StageLobbyStateStore.isRechallengeLockTracked(401),
          "forgetSession removes characterId from RECHALLENGE_LOCKS");
    } finally {
      StageLobbyStateStore.forgetSession(401);
      P12CombatReports.bindDefaultBuffScheduler(new BuffTickScheduler(null, null));
      ch.finishAndReleaseAll();
      deleteRecursive(dir);
    }
  }

  private static void verifyEventLimitRechallengeLinkage() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-rech-event-");
    Database db = new Database(dir.resolve("event.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 1, 0));
    EmbeddedChannel ch = new EmbeddedChannel();
    Instant fixedNow = Instant.parse("2026-12-30T10:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(fixedNow, ZoneOffset.UTC));
    try {
      seedBasicFatigueTables(db, 501, 20);
      execSql(db,
          "CREATE TABLE IF NOT EXISTS StageInfo (Id TEXT PRIMARY KEY, StageType TEXT, MaxDailyPlayCount TEXT)",
          "INSERT OR REPLACE INTO StageInfo(Id, StageType, MaxDailyPlayCount) VALUES('"
              + STAGE_EVENT_VAULT
              + "', 'STAGE', '0')");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      StageEventLimitStore.configureStageLimitRule(dao, STAGE_EVENT_VAULT, 2, 10, true, 1);

      Session hero = newOnlineSession("rech-event", ch, 501, 9501L, 5501, STAGE_EVENT_VAULT);
      hero.dungeonRunId("event-run-501-1");

      // 1. First entry via 0x81A0 consumes 1/2 daily quota
      byte[] startBody =
          wrapNativeEnvelope(
              P12CombatStageService.OP_START_EVENT_STAGE,
              new PacketWriter().bytes(RoleListBuilder.wstr(STAGE_EVENT_VAULT)).toByteArray(),
              1);
      Map<String, Object> startReply =
          dispatchAndDecode(db, hero, P12CombatStageService.OP_START_EVENT_STAGE, startBody);
      check(Boolean.TRUE.equals(startReply.get("IsValidationPass")), "0x81A0 consumes first Event_GoldVault entry");
      var snap1 = StageEventLimitStore.listAccountLimits(dao, 9501L, fixedNow);
      check(
          snap1.dailyUsed().getOrDefault(STAGE_EVENT_VAULT, 0) == 1
              && "ACTIVE".equals(queryHuntingState(db, 501)),
          "after 0x81A0 daily usage=1 and hunting session ACTIVE");

      // 2. Second entry via 0xBDD4 (solo zero fatigue, MaxDailyPlayCount=0) consumes 2/2 daily quota
      hero.combatPlayerHp(0.0);
      var roomBeforeRech1 = hero.stageRoom();
      check(dispatchRechallengeResult(db, hero) == 0, "first Event_GoldVault 0xBDD4 succeeds");
      var snap2 = StageEventLimitStore.listAccountLimits(dao, 9501L, fixedNow);
      check(
          hero.stageRoom() != roomBeforeRech1
              && !"event-run-501-1".equals(hero.dungeonRunId())
              && snap2.dailyUsed().getOrDefault(STAGE_EVENT_VAULT, 0) == 2
              && snap2.weeklyUsed().getOrDefault(STAGE_EVENT_VAULT, 0) == 2
              && "ACTIVE".equals(queryHuntingState(db, 501)),
          "Event_GoldVault 0xBDD4 increments usage to 2 and keeps new hunting session ACTIVE");

      // 3. Third entry via 0xBDD4 rejected because daily limit=2 exhausted
      hero.combatPlayerHp(0.0);
      var roomBeforeRech2 = hero.stageRoom();
      String runBeforeRech2 = hero.dungeonRunId();
      check(dispatchRechallengeResult(db, hero) == 1, "third Event_GoldVault 0xBDD4 rejected at limit=2");
      var snap3 = StageEventLimitStore.listAccountLimits(dao, 9501L, fixedNow);
      check(
          hero.stageRoom() == roomBeforeRech2
              && runBeforeRech2.equals(hero.dungeonRunId())
              && snap3.dailyUsed().getOrDefault(STAGE_EVENT_VAULT, 0) == 2,
          "rejected Event_GoldVault 0xBDD4 preserves room, runId, and usage=2");

      StageLobbyStateStore.forgetSession(501);
      check(!StageLobbyStateStore.isRechallengeLockTracked(501), "forgetSession clears lock for event hero");
    } finally {
      StageLobbyStateStore.forgetSession(501);
      StageEventLimitStore.resetClock();
      P12WaveRouter.shutdownBatchEngine(db);
      ch.finishAndReleaseAll();
      deleteRecursive(dir);
    }
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static void seedGroundLootRow(
      Database db, int charId, String runId, String sector, String itemId) throws Exception {
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS monster_ground_loot("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, "
            + "ordinal INTEGER NOT NULL, run_serial INTEGER, item_id TEXT NOT NULL, "
            + "quantity INTEGER NOT NULL, gold INTEGER NOT NULL, grade TEXT NOT NULL, "
            + "status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL, "
            + "npc_rank INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0, "
            + "state TEXT NOT NULL DEFAULT 'GROUND', "
            + "inventory_id INTEGER, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS monster_ground_status("
            + "loot_id INTEGER NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, "
            + "source TEXT NOT NULL DEFAULT 'monster-loot', PRIMARY KEY(loot_id, status_key))",
        "CREATE TABLE IF NOT EXISTS monster_loot_death("
            + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, "
            + "npc_serial INTEGER NOT NULL, PRIMARY KEY(character_id, run_id, sector_id, npc_serial))",
        "INSERT INTO monster_ground_loot("
            + "character_id, run_id, sector_id, npc_serial, ordinal, item_id, quantity, gold, "
            + "grade, status_xml, x, y, z, npc_rank, state"
            + ") VALUES("
            + charId
            + ", '"
            + runId
            + "', '"
            + sector
            + "', 9901, 0, '"
            + itemId
            + "', 1, 0, 'NORMAL', '', 0.0, 0.0, 0.0, 0, 'GROUND')");
  }

  private static int rechallengeResult(GameContext ctx, Session session) {
    EmbeddedChannel ch = (EmbeddedChannel) session.channel();
    ctx.sessions().claimAccountOwnership(session);
    while (ch.readOutbound() != null) {
      // drain
    }
    boolean handled = P12WaveRouter.tryHandle(
        ctx, session, new Packet(P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]));
    check(handled, "P12WaveRouter.tryHandle handled 0xBDD4");
    ByteBuf out = ch.readOutbound();
    check(out != null, "0xBDD4 emitted reply packet on EmbeddedChannel");
    try {
      check(out.readableBytes() >= FrameCodec.HEADER_LEN, "reply frame has full header");
      byte[] body = new byte[out.readableBytes() - FrameCodec.HEADER_LEN];
      out.getBytes(FrameCodec.HEADER_LEN, body);
      Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(P12CombatStageService.OP_REQUEST_RECHALLENGE), body);
      return ((Number) decoded.get("Result")).intValue();
    } finally {
      out.release();
    }
  }

  private static int dispatchRechallengeResult(Database db, Session session) {
    Map<String, Object> decoded =
        dispatchAndDecode(db, session, P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]);
    return ((Number) decoded.get("Result")).intValue();
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "single reply for opcode 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static Session newOnlineSession(
      String id, EmbeddedChannel ch, int charId, long accountId, int serial, String stage) {
    Session s = new Session(id, ch, org.jfzr.session.Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(serial);
    s.account("Acc" + charId);
    s.currentStage(stage);
    s.combatSector("Sector01");
    s.dungeonDifficulty(1);
    return s;
  }

  private static void bindBossSectorForSettlement(Session hero, Path tempDir) throws Exception {
    hero.dungeonRunId("settle-run-" + hero.characterId());
    hero.combatSector("Sector01");
    hero.combatBossSector(true);
    Path resDir = Files.createDirectories(tempDir.resolve("settle-res"));
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.writeString(
        dbDir.resolve("Stage/Ep05Stage01.xml"),
        "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
            + "<Id value=\"Ep05Stage01\"/><StageType value=\"Normal\"/>"
            + "<StartingSectorId value=\"Sector01\"/><StartingPosition value=\"(0,0)\"/>"
            + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
            + "<Id value=\"Sector01\"/><SectorPath value=\"/Test/S1\"/>"
            + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
            + "</item></Sectors></item></Stage></allm>");
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/Ep05Stage01.xml\"/></StageList></allm>");
    var catalog = org.jfzr.world.stage.UniversalStageCatalog.load(resDir);
    hero.stageRoom().waves().bind(hero, catalog, System.nanoTime());
  }

  private static void seedBasicFatigueTables(Database db, int charId, int baseMax) throws Exception {
    execSql(db,
        "CREATE TABLE IF NOT EXISTS game_character ("
            + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, class_id INTEGER, level INTEGER)",
        "INSERT OR REPLACE INTO game_character VALUES(" + charId + ", " + (9000 + charId) + ", 'Hero', 1, 70)",
        "CREATE TABLE IF NOT EXISTS fatigue_rule (id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)",
        "INSERT OR REPLACE INTO fatigue_rule VALUES(1, " + baseMax + ")",
        "CREATE TABLE IF NOT EXISTS character_fatigue ("
            + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, "
            + "base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS gameplay_setting (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
        "INSERT OR REPLACE INTO gameplay_setting VALUES('stage.fatigue_cost.Ep05Stage01', '2')");
  }

  private static void seedLimitFixture(Database db) throws Exception {
    execSql(db,
        "INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 10, 'Warrior')",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)",
        "INSERT INTO StageInfo(row_id,Id,StageType,MinimumLevelToGetLicense,"
            + "OpenAllDifficultiesByLevelUp,Level,IsStageLevelByPlayer,EnterLevelRange,"
            + "MaxDailyPlayCount,RandomSector_Enable,src_file) VALUES"
            + "(1,'" + STAGE_DAILY + "','STAGE','1','true','1','false','1~99','1','false','daily.xml'),"
            + "(2,'" + STAGE_MAZE + "','STAGE','1','true','1','false','1~99','0','false','maze.xml'),"
            + "(3,'" + STAGE_ENDGAME + "','STAGE','1','true','1','false','1~99','0','false','wb.xml')",
        "INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,StartingPosition,SectorPath) VALUES"
            + "(1,'StageInfo','2','0','Sector01','0,0,0','m.sec'),"
            + "(2,'StageInfo','2','1','SectorBoss','0,0,0','mb.sec')",
        "INSERT INTO PopInfo(row_id,_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,"
            + "Position,Direction,LocationId,TeamId) VALUES"
            + "(1,'Sector','1','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + "(2,'Sector','2','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy')",
        "INSERT INTO gameplay_setting(key,value) VALUES"
            + "('dungeon_entry.enforce_fatigue_in_solo','true'),"
            + "('dungeon_entry.default_fatigue_cost','2')",
        "INSERT INTO account(id,login,password_hash) VALUES(9101,'u101','x'),(9102,'u102','x'),(9103,'u103','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
            + "(101,9101,0,'DailyHero',10,70,1000),"
            + "(102,9102,0,'EndgameHero',10,70,1000),"
            + "(103,9103,0,'MazeHero',10,70,500)");
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39038, 39036, 39035,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareMinimalResources(Path resRoot) throws Exception {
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
    Files.writeString(stageDir.resolve(STAGE_MAZE + ".xml"),
        "<allm><Stage><item type=\"Apple::Sdb::StageInfo\"><Id value=\"" + STAGE_MAZE + "\"/>"
            + "<StageType value=\"STAGE\"/><StartingSectorId value=\"Sector01\"/><Sectors>"
            + "<item type=\"Apple::Sdb::Sector\"><Id value=\"Sector01\"/><SectorPath value=\"m.sec\"/>"
            + "<StartingPosition value=\"(0, 0, 0)\"/><SectorCenterPosition value=\"(0, 0, 0)\"/>"
            + "<PopInfos><item type=\"Apple::Sdb::SectorInfo::PopInfo\"><NpcId value=\"Mob01\"/><Position value=\"(0, 0, 0)\"/><Direction value=\"(0, 0, 1)\"/><LocationId value=\"Loc1\"/><TeamId value=\"Enemy\"/></item></PopInfos></item>"
            + "<item type=\"Apple::Sdb::Sector\"><Id value=\"SectorBoss\"/><SectorPath value=\"mb.sec\"/>"
            + "<StartingPosition value=\"(0, 0, 0)\"/><SectorCenterPosition value=\"(0, 0, 0)\"/>"
            + "<PopInfos><item type=\"Apple::Sdb::SectorInfo::PopInfo\"><NpcId value=\"Mob01\"/><Position value=\"(0, 0, 0)\"/><Direction value=\"(0, 0, 1)\"/><LocationId value=\"Loc1\"/><TeamId value=\"Enemy\"/></item></PopInfos></item>"
            + "</Sectors></item></Stage></allm>");
    Files.writeString(dbDir.resolve("ParallelMazeInfo.xml"),
        "<allm><ParallelMazeInfo><StageId value=\"" + STAGE_MAZE + "\"/>"
            + "<StageClearLimitMinutes value=\"10\"/><BossSectorOpenPoint value=\"100\"/>"
            + "<NpcPopValueRange value=\"(1, 2)\"/><NpcPopCountPerSector value=\"(1, 2)\"/>"
            + "<NpcPopCombineRadius value=\"5.0\"/><TimeOverRewardRate value=\"0.5\"/>"
            + "<DefaultClearStep value=\"1\"/><BonusStepCount value=\"1\"/>"
            + "<AbilityInfo><WithinTimeLimitClearPoint value=\"1\"/><TimeoutClearPoint value=\"1\"/><MaxPointLimit value=\"10\"/></AbilityInfo>"
            + "<SpecialBuffIds/><StepInfos><item><key value=\"1\"/><value>"
            + "<NpcLevel value=\"10\"/><StageClearExp value=\"100\"/><BossItemBundleId value=\"\"/>"
            + "<RequiredDPS value=\"0\"/><EntranceFee value=\"100\"/>"
            + "<RequireItems><item><key value=\"" + TICKET_ID + "\"/><value value=\"1\"/></item></RequireItems>"
            + "</value></item></StepInfos>"
            + "<MazeTypeInfos><item><key value=\"1\"/><value><StepRange value=\"(1, 10)\"/><UpgradableAbilitySetIndex value=\"1\"/></value></item></MazeTypeInfos>"
            + "<NpcRankInfos><item><Rank value=\"NORMAL\"/><PopCost value=\"1\"/><PopProbability value=\"100\"/>"
            + "<SpecialBuffCount value=\"(0, 0)\"/><SpecialBuffProbability value=\"0.0\"/><ItemBundleId value=\"B1\"/></item></NpcRankInfos>"
            + "<CandidateStageInfos><item><StageId value=\"" + STAGE_MAZE + "\"/><BossSectorId value=\"SectorBoss\"/><ExceptedSectorIds/></item></CandidateStageInfos>"
            + "</ParallelMazeInfo></allm>");
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
    StringBuilder floors = new StringBuilder();
    for (int f = 1; f <= 20; f++) {
      floors.append("<item><key value=\"").append(f).append("\"/><value>")
          .append("<NpcStatusBonus><item><key value=\"AttackPower\"/><value value=\"1.0\"/></item>")
          .append("<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>")
          .append("<item><key value=\"DamageMinusRate\"/><value value=\"0.0\"/></item></NpcStatusBonus>")
          .append("<RewardId value=\"R1\"/></value></item>");
    }
    Files.writeString(dbDir.resolve("ChaosTowerInfo_CN.xml"),
        "<allm><ChaosTowerInfo><StageId value=\"ChaosTower_Rank\"/><Enable value=\"true\"/><NpcLevel value=\"10\"/>"
            + "<CandidateStageInfos><item><key value=\"" + STAGE_DAILY + "\"/><value value=\"Sector01\"/></item></CandidateStageInfos>"
            + "<FloorInfos><item><key value=\"1\"/><value>" + floors + "</value></item></FloorInfos>"
            + "<RewardTable><item><key value=\"R1\"/><value><item><key value=\"Gold\"/><value value=\"10\"/></item></value></item></RewardTable>"
            + "<SelectBuffListOnFloor/><BuffTable/></ChaosTowerInfo></allm>");
  }

  private static void prepareCatalogTables(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
          + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT,"
          + " Level TEXT, IsStageLevelByPlayer TEXT, EnterLevelRange TEXT,"
          + " MaxDailyPlayCount TEXT, RandomSector_Enable TEXT, src_file TEXT,"
          + " StartingSectorId TEXT DEFAULT 'Sector01', StartingPosition TEXT DEFAULT '(0,0)',"
          + " StartingRectangle TEXT DEFAULT '(0,0,4,4)')");
      st.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
          + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT, IsBossSector TEXT DEFAULT 'false')");
      st.execute("CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
          + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
          + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute("CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)");
      st.execute("CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
    }
  }

  private static void prepareEntryRuntimeTables(Database db) throws Exception {
    execSql(db,
        "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER UNIQUE)",
        "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))",
        "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)",
        "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT, event TEXT, stage_id TEXT, difficulty TEXT, source TEXT)",
        "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type TEXT, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))",
        "CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, return_x REAL, return_y REAL, return_z REAL, return_dir_x REAL, return_dir_z REAL, entered_at TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, slot INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)",
        "INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)",
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)",
        "INSERT OR IGNORE INTO vip_level_rule(level, min_point, tier, sub) VALUES(1, 0, 'BRONZE', 1)",
        "CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)",
        "CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)",
        "INSERT OR IGNORE INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)",
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)",
        "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS p4_solo_endgame_progress(character_id INTEGER NOT NULL, mode TEXT NOT NULL, content_id TEXT NOT NULL, period TEXT NOT NULL, clear_count INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, mode, content_id, period))");
  }

  private static void execSql(Database db, String... statements) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static int queryFatigueSpent(Database db, int charId) throws Exception {
    String today = DailyGrants.businessDay().toString();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT base_spent FROM character_fatigue WHERE character_id=? AND business_day=?")) {
      ps.setInt(1, charId);
      ps.setString(2, today);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryGold(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int queryTicketCount(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      ps.setInt(1, charId);
      ps.setString(2, TICKET_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryHuntingState(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM g12_npc_hunting_session WHERE character_id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int countTransformRows(Database db, int charId, String runKey) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM g12_stage_transform_state WHERE character_id=? AND run_key=?")) {
      ps.setInt(1, charId);
      ps.setString(2, runKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countIntrusionRows(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM g12_stage_intrusion_run WHERE character_id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // temp dir cleanup
        }
      });
    }
  }
}
