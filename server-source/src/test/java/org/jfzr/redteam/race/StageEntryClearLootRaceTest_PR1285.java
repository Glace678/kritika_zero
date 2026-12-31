// 【模块职责】验证 L084_SessionEntryLockGuard 的切角即时释放、32 线程进本/跨区互斥、commit 异常快照回滚与弱引用防泄漏。
// 【上游入口与下游输出】直接驱动真实 Session、EmbeddedChannel、SessionSelectionSync.reset 与 L084_SessionEntryLockGuard。
// 【线程模型与不变量】32 线程栅栏并发压测验证零死锁、零锁泄漏与零状态撕裂；不依赖外部数据库或私有资产。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整代次锁语义或会话回滚字段后须复跑本用例。

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.ref.WeakReference;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.redteam.guards.L084_SessionEntryLockGuard;
import org.jfzr.redteam.guards.L084_SessionEntryLockGuard.EntryLease;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageEntryClearLootRaceTest_PR1285 {
  private static final int CONCURRENT_THREADS = 32;
  private static final int MUTEX_ROUNDS = 24;
  private static int checks;

  private StageEntryClearLootRaceTest_PR1285() {}

  public static void main(String[] args) throws Exception {
    testReleaseOnCharacterSwitchAndReset();
    test32ThreadNormalAndCrossStageMutualExclusion();
    test32ThreadCharacterSwitchStressZeroLeak();
    testCommitSqlExceptionRollbackSnapshot();
    testChannelInactiveAndWeakRefCleanup();
    System.out.println("PASS StageEntryClearLootRaceTest checks=" + checks);
  }

  private static void testReleaseOnCharacterSwitchAndReset() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(channel, "l084-switch", 1001);

      Optional<EntryLease> firstOpt = L084_SessionEntryLockGuard.tryAcquire(session);
      require(firstOpt.isPresent(), "first acquire for char 1001 must succeed");
      EntryLease first = firstOpt.get();
      require(L084_SessionEntryLockGuard.isLocked(session), "session must be locked after acquire");

      // Reentrant acquire on the same thread must fail fast rather than deadlock.
      Optional<EntryLease> reentrant = L084_SessionEntryLockGuard.tryAcquire(session);
      require(reentrant.isEmpty(), "reentrant acquire on same (session, characterId) must reject");

      // Character switch reset must release lock immediately.
      SessionSelectionSync.reset(session);
      L084_SessionEntryLockGuard.releaseOnReset(session);
      require(!L084_SessionEntryLockGuard.isLocked(session), "reset must release entry lock immediately");
      require(!first.isValid(), "old lease must be invalidated after reset");
      require(L084_SessionEntryLockGuard.trackedSessionCount() == 0, "reset must leave zero tracked leases");

      // Bind new character 1002 and acquire a new generation token.
      session.characterId(1002);
      Optional<EntryLease> secondOpt = L084_SessionEntryLockGuard.tryAcquire(session);
      require(secondOpt.isPresent(), "new character 1002 must acquire immediately after reset");
      EntryLease second = secondOpt.get();
      require(second.generation() > first.generation(), "new lease must carry higher generation token");

      // Stale close on old lease must never release the newer character's lock.
      first.close();
      require(second.isValid(), "stale close must not release active lease of char 1002");
      require(
          L084_SessionEntryLockGuard.activeGeneration(session) == second.generation(),
          "active generation must remain char 1002 lease");

      // Implicit character takeover without explicit reset must auto-invalidate old lock.
      session.characterId(1003);
      Optional<EntryLease> thirdOpt = L084_SessionEntryLockGuard.tryAcquire(session);
      require(thirdOpt.isPresent(), "implicit character takeover must invalidate stale lock");
      EntryLease third = thirdOpt.get();
      require(!second.isValid(), "superseded lease must become invalid on takeover");
      require(third.generation() > second.generation(), "takeover lease must advance generation");

      second.close();
      require(third.isValid(), "closing superseded lease must not affect takeover lease");
      third.close();
      require(!L084_SessionEntryLockGuard.isLocked(session), "closing takeover lease must unlock");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void test32ThreadNormalAndCrossStageMutualExclusion() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    try {
      Session session = newSession(channel, "l084-32way", 2001);
      session.currentStage("Ep01Village01");
      session.villageEntry(true);

      for (int round = 0; round < MUTEX_ROUNDS; round++) {
        runSingle32ThreadMutexRound(pool, session, round);
      }
      require(!L084_SessionEntryLockGuard.isLocked(session), "all 32-way rounds must leave lock free");
      require(L084_SessionEntryLockGuard.trackedSessionCount() == 0, "zero leaked leases after 32-way rounds");
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
      channel.finishAndReleaseAll();
    }
  }

  private static void runSingle32ThreadMutexRound(
      ExecutorService pool, Session session, int round) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(CONCURRENT_THREADS);
    CountDownLatch allRejected = new CountDownLatch(CONCURRENT_THREADS - 1);
    AtomicInteger acquired = new AtomicInteger(0);
    AtomicInteger rejected = new AtomicInteger(0);
    AtomicInteger inCritical = new AtomicInteger(0);
    AtomicInteger maxConcurrent = new AtomicInteger(0);

    List<Future<?>> futures = new ArrayList<>(CONCURRENT_THREADS);
    for (int i = 0; i < CONCURRENT_THREADS; i++) {
      boolean crossStage = (i % 2 == 1);
      int workerId = i;
      futures.add(
          pool.submit(
              () -> {
                barrier.await(5, TimeUnit.SECONDS);
                Optional<EntryLease> opt = L084_SessionEntryLockGuard.tryAcquire(session);
                if (opt.isEmpty()) {
                  rejected.incrementAndGet();
                  allRejected.countDown();
                  return null;
                }
                try (EntryLease lease = opt.get()) {
                  acquired.incrementAndGet();
                  int active = inCritical.incrementAndGet();
                  maxConcurrent.accumulateAndGet(active, Math::max);
                  String targetStage = crossStage ? "CrossStage_" + round : "DungeonStage_" + round;
                  String runId = "run-" + round + "-" + workerId;
                  session.currentStage(targetStage);
                  session.dungeonRunId(runId);
                  require(allRejected.await(5, TimeUnit.SECONDS), "all 31 peers must contend while lock is held");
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
    require(acquired.get() == 1, "exactly 1 of 32 threads must acquire in round " + round);
    require(rejected.get() == CONCURRENT_THREADS - 1, "remaining 31 threads must reject in round " + round);
    require(maxConcurrent.get() == 1, "max concurrent holders must stay 1 in round " + round);
  }

  private static void test32ThreadCharacterSwitchStressZeroLeak() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    try {
      Session session = newSession(channel, "l084-switch-stress", 3001);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> futures = new ArrayList<>(CONCURRENT_THREADS);

      for (int i = 0; i < CONCURRENT_THREADS; i++) {
        int workerId = i;
        futures.add(
            pool.submit(
                () -> {
                  start.await(5, TimeUnit.SECONDS);
                  runStressWorker(session, workerId);
                  return null;
                }));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get(10, TimeUnit.SECONDS);
      }
      L084_SessionEntryLockGuard.releaseOnReset(session);
      require(!L084_SessionEntryLockGuard.isLocked(session), "stress test must leave lock released");
      require(L084_SessionEntryLockGuard.trackedSessionCount() == 0, "stress test must leave zero leaks");
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
      channel.finishAndReleaseAll();
    }
  }

  private static void runStressWorker(Session session, int workerId) {
    for (int step = 0; step < 40; step++) {
      if (workerId == 0 && step % 2 == 0) {
        L084_SessionEntryLockGuard.releaseOnReset(session);
        session.characterId(3001 + (step % 3));
        continue;
      }
      Optional<EntryLease> opt = L084_SessionEntryLockGuard.tryAcquire(session);
      if (opt.isPresent()) {
        try (EntryLease ignored = opt.get()) {
          Thread.yield();
        }
      }
    }
  }

  private static void testCommitSqlExceptionRollbackSnapshot() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(channel, "l084-rollback", 4001);
      seedRollbackBaseline(session);

      SQLException caught = null;
      try {
        L084_SessionEntryLockGuard.<String, SQLException>withSessionRollbackSnapshot(
            session,
            () -> {
              mutateSessionBeforeCommit(session);
              throw new SQLException("simulated sqlite commit failure");
            });
      } catch (SQLException expected) {
        caught = expected;
      }
      require(caught != null, "commit SQLException must be propagated, not swallowed");
      assertRollbackBaselineRestored(session);

      String committed =
          L084_SessionEntryLockGuard.<String, SQLException>withSessionRollbackSnapshot(
              session,
              () -> {
                session.currentStage("CommittedStage02");
                session.dungeonRunId("run-committed-02");
                session.villageEntry(false);
                return "COMMITTED";
              });
      require("COMMITTED".equals(committed), "happy path must return action result");
      require("CommittedStage02".equals(session.currentStage()), "happy path must retain stage");
      require("run-committed-02".equals(session.dungeonRunId()), "happy path must retain runId");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void seedRollbackBaseline(Session session) {
    session.pendingVillageReturn(
        new StageLicenseDao.ReturnPoint(4001L, "Ep01Village01", "VillageSector01", 1f, 2f, 3f));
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
    session.dungeonRunId("run-before-commit");
    session.dungeonRunStartedAtMillis(123456789L);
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

  private static void mutateSessionBeforeCommit(Session session) {
    session.pendingVillageReturn(null);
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
    session.dungeonRunId("run-uncommitted-dirty");
    session.dungeonRunStartedAtMillis(999999999L);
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

  private static void assertRollbackBaselineRestored(Session session) {
    StageLicenseDao.ReturnPoint expectedReturn =
        new StageLicenseDao.ReturnPoint(4001L, "Ep01Village01", "VillageSector01", 1f, 2f, 3f);
    require(expectedReturn.equals(session.pendingVillageReturn()), "pendingVillageReturn must be restored");
    require("Ep01Village01".equals(session.currentStage()), "currentStage must be restored");
    require("run-before-commit".equals(session.dungeonRunId()), "dungeonRunId must be restored");
    require(session.dungeonRunStartedAtMillis() == 123456789L, "dungeonRunStartedAtMillis must be restored");
    require(session.villageEntry(), "villageEntry must be restored");
    require(session.loadRound() == 3, "loadRound must be restored");
    require(session.dungeonDifficulty() == 2, "dungeonDifficulty must be restored");
    require("VillageSector01".equals(session.combatSector()), "combatSector must be restored");
    require(!session.combatBossSector(), "combatBossSector must be restored");
    require(Set.of("SecA", "SecB").equals(session.clearedSectors()), "clearedSectors must be restored");
    require("Pending01".equals(session.pendingSectorName()), "pendingSectorName must be restored");
    require(Arrays.equals(new int[] {7, 8}, session.pendingSectorTail()), "pendingSectorTail must be restored");
    require(Arrays.equals(new byte[] {1, 2, 3}, session.pendingLoadEndBody()), "pendingLoadEndBody must be restored");
    require(Arrays.equals(new float[] {10f, 20f, 30f}, session.scenePosition()), "scenePosition must be restored");
  }

  private static void testChannelInactiveAndWeakRefCleanup() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = newSession(channel, "l084-inactive", 5001);
    Optional<EntryLease> leaseOpt = L084_SessionEntryLockGuard.tryAcquire(session);
    require(leaseOpt.isPresent(), "acquire on active channel must succeed");

    channel.finishAndReleaseAll();
    require(L084_SessionEntryLockGuard.tryAcquire(session).isEmpty(), "inactive channel must reject acquire");
    require(!L084_SessionEntryLockGuard.isLocked(session), "inactive channel must clear lock");
    L084_SessionEntryLockGuard.onChannelInactive(session);
    require(L084_SessionEntryLockGuard.trackedSessionCount() == 0, "channelInactive must leave zero tracked leases");

    // Verify WeakHashMap + WeakReference does not retain abandoned Session instances.
    EmbeddedChannel tempChannel = new EmbeddedChannel();
    WeakReference<Session> weakSession = acquireAndDropSession(tempChannel);
    for (int i = 0; i < 12 && weakSession.get() != null; i++) {
      System.gc();
      Thread.sleep(25);
    }
    tempChannel.finishAndReleaseAll();
    require(weakSession.get() == null, "guard must not strongly retain dropped Session instances");
  }

  private static WeakReference<Session> acquireAndDropSession(EmbeddedChannel channel) {
    Session ephemeral = newSession(channel, "l084-gc", 5002);
    Optional<EntryLease> acquired = L084_SessionEntryLockGuard.tryAcquire(ephemeral);
    require(acquired.isPresent(), "ephemeral session acquire must succeed");
    return new WeakReference<>(ephemeral);
  }

  private static Session newSession(EmbeddedChannel channel, String id, int characterId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.characterId(characterId);
    return session;
  }

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("StageEntryClearLootRaceTest failed: " + message);
    }
  }
}
