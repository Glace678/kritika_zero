// 【模块职责】验证 L084_SessionEntryLockGuardV2 回滚顺序修复与 c76e293b7 主干契约（PR #1740/#1849）的独占并发回归套件。
// 【上游入口与下游输出】独立 main 入口驱动 L084_SessionEntryLockGuardV2、StageEntryResourceTxn、StageLobbyStateStore 与 L084_RechallengeGateGuard。
// 【线程模型与不变量】所有并发测试采用 32 线程 CyclicBarrier 隔离临时目录与独立 SQLite，结束时清理目录与 NpcClassifier 静态绑定。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成资源与临时库；修改 L084_SessionEntryLockGuardV2 或进本/重挑战契约后须复跑本套件。

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.ref.WeakReference;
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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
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
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.game.GameContext;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.redteam.guards.L084_RechallengeGateGuard;
import org.jfzr.redteam.guards.L084_RechallengeGateGuard.RechallengeContext;
import org.jfzr.redteam.guards.L084_SessionEntryLockGuardV2;
import org.jfzr.redteam.guards.L084_SessionEntryLockGuardV2.EntryLease;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;
import org.jfzr.world.stage.StageReferences;

public final class L084_MainlineParityRaceTest {
  private static final int THREADS = 32;
  private static final int MUTEX_ROUNDS = 24;
  private static final String STAGE_VILLAGE = "ParityVillage";
  private static final String STAGE_NORMAL = "ParityStageNormal";
  private static final String STAGE_MAZE = "ParityStageMaze";
  private static final String TICKET_ID = "Item_Maze_Ticket_01";
  private static final VipEffectsDao.Active NO_VIP =
      new VipEffectsDao.Active(1, "BRONZE", false, Map.of());
  private static int checks;

  private L084_MainlineParityRaceTest() {}

  public static void main(String[] args) throws Exception {
    testGuardV2ReleaseAndTakeover();
    testGuardV2Concurrent32MutualExclusion();
    testGuardV2CharacterSwitchStressZeroLeak();
    testGuardV2RollbackRestoresLoadRoundAndAllFields();
    testGuardV2RollbackEdgeCases();
    testGuardV2ChannelInactiveAndWeakRefCleanup();
    runMainlineContractParitySuite();
    System.out.println("PASS L084_MainlineParityRaceTest checks=" + checks);
  }

  private static void testGuardV2ReleaseAndTakeover() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(channel, "l084-v2-switch", 1001);
      Optional<EntryLease> firstOpt = L084_SessionEntryLockGuardV2.tryAcquire(session);
      require(firstOpt.isPresent(), "first acquire for char 1001 must succeed");
      EntryLease first = firstOpt.get();
      require(L084_SessionEntryLockGuardV2.isLocked(session), "session must be locked");
      require(L084_SessionEntryLockGuardV2.tryAcquire(session).isEmpty(), "reentrant acquire must reject");

      SessionSelectionSync.reset(session);
      L084_SessionEntryLockGuardV2.releaseOnReset(session);
      require(!L084_SessionEntryLockGuardV2.isLocked(session), "reset must release lock");
      require(!first.isValid(), "old lease must be invalidated after reset");
      require(L084_SessionEntryLockGuardV2.trackedSessionCount() == 0, "zero tracked leases after reset");

      session.characterId(1002);
      EntryLease second = L084_SessionEntryLockGuardV2.tryAcquire(session).orElseThrow();
      require(second.generation() > first.generation(), "new lease must advance generation");
      first.close();
      require(second.isValid(), "stale close must not release active lease");
      require(L084_SessionEntryLockGuardV2.activeGeneration(session) == second.generation(),
          "active generation must stay on char 1002");

      session.characterId(1003);
      EntryLease third = L084_SessionEntryLockGuardV2.tryAcquire(session).orElseThrow();
      require(!second.isValid(), "superseded lease must be invalid on takeover");
      second.close();
      require(third.isValid(), "closing superseded lease must not release takeover lease");
      third.close();
      require(!L084_SessionEntryLockGuardV2.isLocked(session), "closing takeover lease must unlock");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testGuardV2Concurrent32MutualExclusion() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      Session session = newSession(channel, "l084-v2-32way", 2001);
      session.currentStage("Ep01Village01");
      session.villageEntry(true);
      for (int round = 0; round < MUTEX_ROUNDS; round++) {
        runSingleMutexRound(pool, session, round);
      }
      require(!L084_SessionEntryLockGuardV2.isLocked(session), "lock must be free after 32-way rounds");
      require(L084_SessionEntryLockGuardV2.trackedSessionCount() == 0, "zero leaked leases");
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
      channel.finishAndReleaseAll();
    }
  }

  private static void runSingleMutexRound(ExecutorService pool, Session session, int round)
      throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    CountDownLatch allRejected = new CountDownLatch(THREADS - 1);
    AtomicInteger acquired = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    AtomicInteger inCritical = new AtomicInteger();
    AtomicInteger maxConcurrent = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(THREADS);
    for (int i = 0; i < THREADS; i++) {
      int workerId = i;
      boolean crossStage = (i % 2 == 1);
      futures.add(pool.submit(() -> {
        barrier.await(5, TimeUnit.SECONDS);
        Optional<EntryLease> opt = L084_SessionEntryLockGuardV2.tryAcquire(session);
        if (opt.isEmpty()) {
          rejected.incrementAndGet();
          allRejected.countDown();
          return null;
        }
        try (EntryLease ignored = opt.get()) {
          acquired.incrementAndGet();
          maxConcurrent.accumulateAndGet(inCritical.incrementAndGet(), Math::max);
          String targetStage = crossStage ? "CrossStage_" + round : "DungeonStage_" + round;
          String runId = "run-" + round + "-" + workerId;
          session.currentStage(targetStage);
          session.dungeonRunId(runId);
          require(allRejected.await(5, TimeUnit.SECONDS), "all 31 peers must contend while held");
          require(targetStage.equals(session.currentStage()), "stage must not tear inside lock");
          require(runId.equals(session.dungeonRunId()), "dungeonRunId must not tear inside lock");
          inCritical.decrementAndGet();
        }
        return null;
      }));
    }
    for (Future<?> future : futures) {
      future.get(10, TimeUnit.SECONDS);
    }
    require(acquired.get() == 1, "exactly 1 winner expected in round " + round);
    require(rejected.get() == THREADS - 1, "remaining 31 must reject in round " + round);
    require(maxConcurrent.get() == 1, "max concurrent holders must stay 1 in round " + round);
  }

  private static void testGuardV2CharacterSwitchStressZeroLeak() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      Session session = newSession(channel, "l084-v2-stress", 3001);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> futures = new ArrayList<>(THREADS);
      for (int i = 0; i < THREADS; i++) {
        int workerId = i;
        futures.add(pool.submit(() -> {
          start.await(5, TimeUnit.SECONDS);
          for (int step = 0; step < 40; step++) {
            if (workerId == 0 && step % 2 == 0) {
              L084_SessionEntryLockGuardV2.releaseOnReset(session);
              session.characterId(3001 + (step % 3));
              continue;
            }
            Optional<EntryLease> opt = L084_SessionEntryLockGuardV2.tryAcquire(session);
            if (opt.isPresent()) {
              try (EntryLease ignored = opt.get()) {
                Thread.yield();
              }
            }
          }
          return null;
        }));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get(10, TimeUnit.SECONDS);
      }
      L084_SessionEntryLockGuardV2.releaseOnReset(session);
      require(!L084_SessionEntryLockGuardV2.isLocked(session), "stress test must leave lock free");
      require(L084_SessionEntryLockGuardV2.trackedSessionCount() == 0, "stress test zero leaks");
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
      channel.finishAndReleaseAll();
    }
  }

  private static void testGuardV2RollbackRestoresLoadRoundAndAllFields() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(channel, "l084-v2-rollback", 4001);
      seedRollbackBaseline(session, "run-before-commit");

      SQLException caught = null;
      try {
        L084_SessionEntryLockGuardV2.<String, SQLException>withSessionRollbackSnapshot(
            session,
            () -> {
              mutateSessionBeforeCommit(session, "run-uncommitted-dirty");
              throw new SQLException("simulated sqlite commit failure");
            });
      } catch (SQLException expected) {
        caught = expected;
      }
      require(caught != null, "commit SQLException must be propagated");
      assertRollbackBaselineRestored(session, "run-before-commit");

      String committed =
          L084_SessionEntryLockGuardV2.<String, SQLException>withSessionRollbackSnapshot(
              session,
              () -> {
                session.currentStage("CommittedStage02");
                session.dungeonRunId("run-committed-02");
                session.loadRound(5);
                session.villageEntry(false);
                return "COMMITTED";
              });
      require("COMMITTED".equals(committed), "happy path must return action result");
      require("CommittedStage02".equals(session.currentStage()), "happy path must retain stage");
      require("run-committed-02".equals(session.dungeonRunId()), "happy path must retain runId");
      require(session.loadRound() == 5, "happy path must retain loadRound");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testGuardV2RollbackEdgeCases() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      // Edge 1: target dungeonRunId equals current dungeonRunId (non-null) -> loadRound still restored to 3.
      Session sameRunSession = newSession(channel, "l084-v2-same-run", 4101);
      seedRollbackBaseline(sameRunSession, "run-unchanged");
      assertRollbackRestoresLoadRound(sameRunSession, "run-unchanged", "run-unchanged");

      // Edge 2: target dungeonRunId and current dungeonRunId are both null -> loadRound still restored to 3.
      Session nullRunSession = newSession(channel, "l084-v2-null-run", 4102);
      seedRollbackBaseline(nullRunSession, null);
      assertRollbackRestoresLoadRound(nullRunSession, null, null);

      // Edge 3: target dungeonRunId is null while mutated dungeonRunId is non-null -> null & loadRound=3 restored.
      Session nullToDirtySession = newSession(channel, "l084-v2-null-dirty", 4103);
      seedRollbackBaseline(nullToDirtySession, null);
      assertRollbackRestoresLoadRound(nullToDirtySession, "run-dirty-from-null", null);

      // Edge 4: cross-character switch inside action must NOT allow stale character snapshot to restore.
      Session switchSession = newSession(channel, "l084-v2-char-switch", 4104);
      seedRollbackBaseline(switchSession, "run-char-4104");
      try {
        L084_SessionEntryLockGuardV2.<Void, IllegalStateException>withSessionRollbackSnapshot(
            switchSession,
            () -> {
              switchSession.characterId(4105);
              switchSession.currentStage("NewCharStage");
              switchSession.dungeonRunId("run-char-4105");
              switchSession.loadRound(7);
              throw new IllegalStateException("commit failed after character switch");
            });
      } catch (IllegalStateException expected) {
        // Expected rethrow.
      }
      require(switchSession.characterId() == 4105, "characterId must remain switched character 4105");
      require("NewCharStage".equals(switchSession.currentStage()), "switched character stage must not be clobbered");
      require("run-char-4105".equals(switchSession.dungeonRunId()), "switched character runId must not be clobbered");
      require(switchSession.loadRound() == 7, "switched character loadRound must remain 7");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertRollbackRestoresLoadRound(
      Session session, String mutatedRunId, String expectedRunId) {
    try {
      L084_SessionEntryLockGuardV2.<Void, IllegalStateException>withSessionRollbackSnapshot(
          session,
          () -> {
            mutateSessionBeforeCommit(session, mutatedRunId);
            throw new IllegalStateException("simulated edge rollback");
          });
    } catch (IllegalStateException expected) {
      // Expected rethrow.
    }
    assertRollbackBaselineRestored(session, expectedRunId);
  }

  private static void testGuardV2ChannelInactiveAndWeakRefCleanup() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = newSession(channel, "l084-v2-inactive", 5001);
    require(L084_SessionEntryLockGuardV2.tryAcquire(session).isPresent(), "active acquire must succeed");

    channel.finishAndReleaseAll();
    require(L084_SessionEntryLockGuardV2.tryAcquire(session).isEmpty(), "inactive channel must reject");
    require(!L084_SessionEntryLockGuardV2.isLocked(session), "inactive channel must clear lock");
    L084_SessionEntryLockGuardV2.onChannelInactive(session);
    require(L084_SessionEntryLockGuardV2.trackedSessionCount() == 0, "zero tracked leases on disconnect");

    EmbeddedChannel tempChannel = new EmbeddedChannel();
    WeakReference<Session> weakSession = acquireAndDropSession(tempChannel);
    for (int i = 0; i < 12 && weakSession.get() != null; i++) {
      System.gc();
      Thread.sleep(25);
    }
    tempChannel.finishAndReleaseAll();
    require(weakSession.get() == null, "guard V2 must not strongly retain dropped Session");
  }

  private static WeakReference<Session> acquireAndDropSession(EmbeddedChannel channel) {
    Session ephemeral = newSession(channel, "l084-v2-gc", 5002);
    require(L084_SessionEntryLockGuardV2.tryAcquire(ephemeral).isPresent(), "ephemeral acquire must succeed");
    return new WeakReference<>(ephemeral);
  }

  private static void runMainlineContractParitySuite() throws Exception {
    Path tempRoot = Files.createTempDirectory("l084-mainline-parity-");
    Path dbPath = tempRoot.resolve("parity.sqlite");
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
        verifyPr1740MazeContractAnd32ThreadEntrySalvo(ctx);
        verifyPr1849RechallengeDefendedContract(ctx, dao);
      }
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursive(tempRoot);
    }
  }

  private static void verifyPr1740MazeContractAnd32ThreadEntrySalvo(GameContext ctx) throws Exception {
    StageReferences.Maze maze = ctx.stageInfos().catalog().references().maze();
    require(maze != null && !maze.branches().isEmpty(), "PR #1740 requires non-null StageReferences.Maze");

    // PR #1740 explicit rejection checks: affixLevel != 0 or null maze must be rejected.
    ParallelMazeRules.EntryCheck badAffix =
        ParallelMazeRules.verifyEntry(maze, STAGE_MAZE, true, 1, 1, 1, false, 10_000L);
    require(!badAffix.allowed(), "PR #1740 must reject affixLevel=1");
    ParallelMazeRules.EntryCheck validCheck =
        ParallelMazeRules.verifyEntry(maze, STAGE_MAZE, true, 1, 1, 0, false, 10_000L);
    require(validCheck.allowed() && validCheck.verifiedAffixLevel() == 0,
        "PR #1740 must allow affixLevel=0 on unlocked step 1");

    LocalDate today = DailyGrants.businessDay();
    int baseMax = queryInt(ctx, "SELECT base_max FROM fatigue_rule WHERE id=1");
    execSql(ctx,
        "UPDATE character_fatigue SET business_day='" + today + "', base_spent=" + (baseMax - 1)
            + ", membership_spent=0 WHERE character_id=1",
        "UPDATE game_character SET gold=1000 WHERE id=1",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(1, 0, 0, '" + TICKET_ID + "', 1, 0)");

    StageEntryResourceTxn.Request nullMazeReq = new StageEntryResourceTxn.Request(
        1L, STAGE_MAZE, "NORMAL", STAGE_VILLAGE, null, today, 1, NO_VIP, 1, null,
        ctx.config().effectiveResourceRoot(), null, validCheck, 0);
    require(StageEntryResourceTxn.execute(ctx.database(), ctx.stageInfos(), nullMazeReq) == null,
        "PR #1740 must reject null StageReferences.Maze in StageEntryResourceTxn");

    StageEntryResourceTxn.Request validReq = new StageEntryResourceTxn.Request(
        1L, STAGE_MAZE, "NORMAL", STAGE_VILLAGE, null, today, 1, NO_VIP, 1, null,
        ctx.config().effectiveResourceRoot(), maze, validCheck, 0);

    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<StageEntryResourceTxn.Outcome>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        futures.add(pool.submit(() -> {
          barrier.await(15, TimeUnit.SECONDS);
          return StageEntryResourceTxn.execute(ctx.database(), ctx.stageInfos(), validReq);
        }));
      }
      int ok = 0;
      StageEntryResourceTxn.Outcome winner = null;
      for (Future<StageEntryResourceTxn.Outcome> future : futures) {
        StageEntryResourceTxn.Outcome out = future.get(30, TimeUnit.SECONDS);
        if (out != null) {
          ok++;
          winner = out;
        }
      }
      require(ok == 1, "PR #1740 32-thread maze entry expected ok==1, got " + ok);
      require(winner != null && winner.mazeRoute() != null, "winner must carry verified mazeRoute");
      require(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1") == baseMax,
          "fatigue must be spent exactly once");
      require(queryInt(ctx, "SELECT gold FROM game_character WHERE id=1") == 900,
          "gold must be 900 after 100 entrance fee");
      require(queryInt(ctx, "SELECT COUNT(*) FROM character_inventory WHERE character_id=1") == 0,
          "single maze ticket must be consumed");
      require(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1") == 1,
          "daily entry count must be 1");
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void verifyPr1849RechallengeDefendedContract(GameContext ctx, P12WaveStateDao dao)
      throws Exception {
    String today = DailyGrants.businessDay().toString();
    execSql(ctx,
        "INSERT INTO character_dungeon_entry(character_id, stage_id, difficulty, entered_at)"
            + " VALUES(2, '" + STAGE_MAZE + "', 'NORMAL', '" + today + " 08:00:00')",
        "UPDATE game_character SET gold=0 WHERE id=2");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(channel, "l084-pr1849-rechallenge", 2);
      session.accountId(2L);
      session.currentStage(STAGE_MAZE);
      session.combatSector("Sector01");
      session.villageEntry(false);
      session.dungeonRunId("run-pr1849-preserved");

      Map<String, Object> overrides = new LinkedHashMap<>();
      invokeMainlineRechallenge(dao, 2, session, overrides);
      require(Integer.valueOf(1).equals(overrides.get("Result")),
          "PR #1849 mainline rechallenge must defend with Result=1, got " + overrides);
      require("run-pr1849-preserved".equals(session.dungeonRunId()),
          "PR #1849 defended rechallenge must preserve dungeonRunId");

      // Also verify L084_RechallengeGateGuard matches mainline Result=1 defense.
      Map<String, Object> guardOverrides = new LinkedHashMap<>();
      RechallengeContext rctx = new RechallengeContext(
          ctx.stageInfos(), 1, 0L, ctx.config().effectiveResourceRoot(), null);
      boolean guardAllowed =
          L084_RechallengeGateGuard.tryAcquireAndValidate(dao, 2, session, guardOverrides, rctx);
      require(!guardAllowed && Integer.valueOf(1).equals(guardOverrides.get("Result")),
          "L084_RechallengeGateGuard must reject 0-ticket/full-daily with Result=1");
      require("run-pr1849-preserved".equals(session.dungeonRunId()),
          "L084_RechallengeGateGuard must preserve dungeonRunId on reject");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void invokeMainlineRechallenge(
      P12WaveStateDao dao, int charId, Session session, Map<String, Object> overrides)
      throws Exception {
    Method m = StageLobbyStateStore.class.getDeclaredMethod(
        "handleRequestRechallenge", P12WaveStateDao.class, int.class, Session.class, Map.class);
    m.setAccessible(true);
    m.invoke(null, dao, charId, session, overrides);
  }

  private static void seedRollbackBaseline(Session session, String dungeonRunId) {
    session.dungeonRunId(dungeonRunId);
    session.dungeonRunStartedAtMillis(123456789L);
    session.pendingVillageReturn(
        new StageLicenseDao.ReturnPoint(session.characterId(), "Ep01Village01", "VillageSector01", 1f, 2f, 3f));
    session.loadRound(3);
    session.identityFrameSent(true);
    session.tutorialASent(true);
    session.round1TailSent(true);
    session.postEnterSent(true);
    session.currentStage("Ep01Village01");
    session.villageEntry(true);
    session.villageASent(true);
    session.villageCSent(true);
    session.dungeonDifficulty(2);
    session.nextStageEntry(false);
    session.sectorResetStage("Ep01Village01");
    session.combatSector("VillageSector01");
    session.combatBossSector(false);
    session.clearedSectors().clear();
    session.clearedSectors().addAll(List.of("SecA", "SecB"));
    session.pendingSectorName("Pending01");
    session.pendingSectorTail(new int[] {7, 8});
    session.pendingLoadEndBody(new byte[] {1, 2, 3});
    session.scenePosition(new float[] {10f, 20f, 30f});
    session.sceneDirection(new float[] {0f, 0f, 1f});
  }

  private static void mutateSessionBeforeCommit(Session session, String dirtyRunId) {
    session.pendingVillageReturn(null);
    session.dungeonRunId(dirtyRunId);
    session.dungeonRunStartedAtMillis(999999999L);
    session.loadRound(99);
    session.identityFrameSent(false);
    session.tutorialASent(false);
    session.round1TailSent(false);
    session.postEnterSent(false);
    session.currentStage("UncommittedDungeon99");
    session.villageEntry(false);
    session.villageASent(false);
    session.villageCSent(false);
    session.dungeonDifficulty(4);
    session.nextStageEntry(true);
    session.sectorResetStage("UncommittedDungeon99");
    session.combatSector("BossSector99");
    session.combatBossSector(true);
    session.clearedSectors().clear();
    session.clearedSectors().add("DirtySector");
    session.pendingSectorName("DirtyPending");
    session.pendingSectorTail(new int[] {99});
    session.pendingLoadEndBody(new byte[] {9, 9});
    session.scenePosition(new float[] {99f, 99f, 99f});
    session.sceneDirection(new float[] {1f, 0f, 0f});
  }

  private static void assertRollbackBaselineRestored(Session session, String expectedRunId) {
    StageLicenseDao.ReturnPoint expectedReturn =
        new StageLicenseDao.ReturnPoint(session.characterId(), "Ep01Village01", "VillageSector01", 1f, 2f, 3f);
    require(expectedReturn.equals(session.pendingVillageReturn()), "pendingVillageReturn must be restored");
    require("Ep01Village01".equals(session.currentStage()), "currentStage must be restored");
    require(java.util.Objects.equals(expectedRunId, session.dungeonRunId()),
        "dungeonRunId must be restored to " + expectedRunId + ", got " + session.dungeonRunId());
    require(session.dungeonRunStartedAtMillis() == 123456789L, "dungeonRunStartedAtMillis must be restored");
    require(session.villageEntry(), "villageEntry must be restored");
    require(session.loadRound() == 3, "loadRound must be restored to 3, got " + session.loadRound());
    require(session.identityFrameSent() && session.tutorialASent() && session.round1TailSent()
        && session.postEnterSent(), "loading flags must be restored");
    require(session.dungeonDifficulty() == 2, "dungeonDifficulty must be restored");
    require("VillageSector01".equals(session.combatSector()), "combatSector must be restored");
    require(!session.combatBossSector(), "combatBossSector must be restored");
    require(Set.of("SecA", "SecB").equals(session.clearedSectors()), "clearedSectors must be restored");
    require("Pending01".equals(session.pendingSectorName()), "pendingSectorName must be restored");
    require(Arrays.equals(new int[] {7, 8}, session.pendingSectorTail()), "pendingSectorTail must be restored");
    require(Arrays.equals(new byte[] {1, 2, 3}, session.pendingLoadEndBody()), "pendingLoadEndBody must be restored");
    require(Arrays.equals(new float[] {10f, 20f, 30f}, session.scenePosition()), "scenePosition must be restored");
  }

  private static Session newSession(EmbeddedChannel channel, String id, int characterId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.characterId(characterId);
    return session;
  }

  private static GameContext openGameContext(
      ServerConfig config, Database db, WaveSpawner.View view) throws Exception {
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(
        ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, view);
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "ParityWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(formulaDir.resolve("ScoreFomula.lua"), "function CalculateScore(a, b) return a + b; end\n");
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
            + " (3,'" + STAGE_MAZE + "','STAGE','1','true','10','false','(1,99)','1','1','false','m.xml')",
        "INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,StartingPosition,SectorPath) VALUES"
            + " (1,'StageInfo','1','0','Sector01','0,0,0','v.sec'),"
            + " (2,'StageInfo','2','0','Sector01','0,0,0','n.sec'),"
            + " (3,'StageInfo','3','0','Sector01','0,0,0','m.sec'),"
            + " (4,'StageInfo','3','1','SectorBoss','0,0,0','mb.sec')",
        "INSERT INTO PopInfo(row_id,_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,Position,Direction,LocationId,TeamId) VALUES"
            + " (1,'Sector','2','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (2,'Sector','3','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (3,'Sector','4','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy')",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) SELECT Id, 'NORMAL' FROM StageInfo",
        "INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES"
            + " ('stage_license.level_unlock','true'),"
            + " ('dungeon_entry.enforce_fatigue_in_solo','true'),"
            + " ('dungeon_entry.default_fatigue_cost','1')");
    String today = DailyGrants.businessDay().toString();
    for (int id = 1; id <= 2; id++) {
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

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("L084_MainlineParityRaceTest failed: " + message);
    }
  }
}
