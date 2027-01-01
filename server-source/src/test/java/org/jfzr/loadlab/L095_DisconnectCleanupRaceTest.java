// 【模块职责】复现 SessionManager 只读遍历提前驱逐缺陷并验证 L095 断连所有权隔离胶囊的 500 并发断连、顶号与宽限期回收契约。
// 【上游入口与下游输出】直接驱动 SessionManager 与 L095_DisconnectOwnershipGuard，断言清理命中、重复清理、顶号保护与 AOI 零残留。
// 【线程模型与不变量】多线程并发读写压测 + 虚拟单调时钟；全员断连排空瞬间 sessions=0、pendingDisconnects=0 且 AOI 残留节点=0。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更断连清理门控或宽限期阈值时须运行本并发回归套件确认 0 丢持久化。

package org.jfzr.loadlab;

import io.netty.channel.embedded.EmbeddedChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.redteam.guards.L095_DisconnectOwnershipGuard;
import org.jfzr.redteam.guards.L095_DisconnectOwnershipGuard.CleanupDecision;
import org.jfzr.redteam.guards.L095_DisconnectOwnershipGuard.DisconnectClaim;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L095_DisconnectCleanupRaceTest {
  private static final int SWARM_SIZE = 500;
  private static final int READER_THREADS = 6;
  private static final int DISCONNECT_WORKERS = 16;

  private record SwarmResult(
      int cleaned,
      int duplicateCleanups,
      int residualNodes,
      int readScans) {}

  private L095_DisconnectCleanupRaceTest() {}

  public static void main(String[] args) throws Exception {
    verifyBaselineSessionManagerPrematureEviction();
    SwarmResult swarm = verifyGuard500ConcurrentDisconnectRace();
    int takeoverOldSkipped = verifyAccountTakeoverPreservesNewSession();
    verifyOrphanGracePeriodReaper();

    System.out.printf(
        "PASS: L095_DisconnectCleanupRaceTest cleaned=%d/%d duplicateCleanups=%d "
            + "takeoverOldSkipped=%d residualNodes=%d readScans=%d%n",
        swarm.cleaned(),
        SWARM_SIZE,
        swarm.duplicateCleanups(),
        takeoverOldSkipped,
        swarm.residualNodes(),
        swarm.readScans());
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static Session createLiveGameSession(String id, String account, int charId) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session(id, channel, Stage.GAME);
    session.account(account);
    session.characterId(charId);
    return session;
  }

  /**
   * Reproduces HEAD c76e293b7 defect: SessionManager.all()/byStage() calls evictDeadSession()
   * as soon as !session.isLive(), stripping activeGameByAccount before onDisconnect() runs.
   */
  private static void verifyBaselineSessionManagerPrematureEviction() {
    SessionManager baseline = new SessionManager();
    Session s1 = createLiveGameSession("base-1", "bot_base_1", 101);
    Session s2 = createLiveGameSession("base-2", "bot_base_2", 102);
    baseline.add(s1);
    baseline.add(s2);
    baseline.claimAccountOwnership(s1);
    baseline.claimAccountOwnership(s2);

    s1.channel().close().syncUninterruptibly();
    s2.channel().close().syncUninterruptibly();
    check(!s1.isLive() && !s2.isLive(), "closed EmbeddedChannel sessions must be non-live");

    // Concurrent read-only queries in baseline SessionManager prematurely evict both sessions.
    check(baseline.all().isEmpty(), "baseline all() filters dead sessions");
    check(baseline.byStage(Stage.GAME).isEmpty(), "baseline byStage() filters dead sessions");
    check(baseline.size() == 0, "baseline prematurely dropped sessions.size() to 0");

    // When onDisconnect() later runs, releaseAccountOwnership() returns false -> silent persistence loss.
    boolean s1Owned = baseline.releaseAccountOwnership(s1);
    boolean s2Owned = baseline.releaseAccountOwnership(s2);
    check(!s1Owned && !s2Owned, "baseline bug reproduced: releaseAccountOwnership returned false");
  }

  private static SwarmResult verifyGuard500ConcurrentDisconnectRace() throws Exception {
    L095_DisconnectOwnershipGuard guard = new L095_DisconnectOwnershipGuard();
    List<Session> sessions = new ArrayList<>(SWARM_SIZE);
    Set<String> aoiNodes = ConcurrentHashMap.newKeySet();
    ConcurrentHashMap<String, AtomicInteger> cleanupPerSession = new ConcurrentHashMap<>();
    populateSwarmSessions(guard, sessions, aoiNodes, cleanupPerSession);

    AtomicBoolean stopReaders = new AtomicBoolean(false);
    AtomicInteger readScans = new AtomicInteger(0);
    AtomicBoolean nullSeenByReader = new AtomicBoolean(false);
    CountDownLatch readersReady = new CountDownLatch(READER_THREADS);
    ExecutorService readerPool = Executors.newFixedThreadPool(READER_THREADS);
    ExecutorService disconnectPool = Executors.newFixedThreadPool(DISCONNECT_WORKERS);

    try {
      startReadOnlyTraversalThreads(
          readerPool, guard, stopReaders, readersReady, readScans, nullSeenByReader);
      check(readersReady.await(5, TimeUnit.SECONDS), "reader threads must start promptly");

      closeAllSwarmChannels(guard, sessions);
      check(guard.liveSessions().isEmpty(), "filterLiveSessions must exclude all closed sessions");
      check(guard.sessionCount() == SWARM_SIZE, "read-only traversals must not evict sessions");
      check(guard.activeOwnerCount() == SWARM_SIZE, "read-only traversals must not evict owners");

      AtomicInteger cleanedCount = new AtomicInteger(0);
      AtomicInteger duplicateCount = new AtomicInteger(0);
      dispatchConcurrentDisconnects(
          disconnectPool, guard, sessions, aoiNodes, cleanupPerSession, cleanedCount, duplicateCount);

      stopReaders.set(true);
      readerPool.shutdown();
      check(readerPool.awaitTermination(5, TimeUnit.SECONDS), "reader pool must terminate");
      assertSwarmDrained(guard, aoiNodes, cleanedCount, duplicateCount, readScans, nullSeenByReader);
      return new SwarmResult(
          cleanedCount.get(), duplicateCount.get(), aoiNodes.size(), readScans.get());
    } finally {
      stopReaders.set(true);
      readerPool.shutdownNow();
      disconnectPool.shutdownNow();
    }
  }

  private static void populateSwarmSessions(
      L095_DisconnectOwnershipGuard guard,
      List<Session> sessions,
      Set<String> aoiNodes,
      ConcurrentHashMap<String, AtomicInteger> cleanupPerSession) {
    for (int i = 0; i < SWARM_SIZE; i++) {
      String id = "bot-" + i;
      Session session = createLiveGameSession(id, "bot_acc_" + i, 1000 + i);
      guard.registerSession(session);
      check(guard.claimAccountOwnership(session) == null, "initial ownership must have no prior owner");
      aoiNodes.add(id);
      cleanupPerSession.put(id, new AtomicInteger(0));
      sessions.add(session);
    }
  }

  private static void closeAllSwarmChannels(
      L095_DisconnectOwnershipGuard guard, List<Session> sessions) {
    for (Session session : sessions) {
      guard.markDisconnectPending(session);
      session.channel().close().syncUninterruptibly();
    }
  }

  private static void assertSwarmDrained(
      L095_DisconnectOwnershipGuard guard,
      Set<String> aoiNodes,
      AtomicInteger cleanedCount,
      AtomicInteger duplicateCount,
      AtomicInteger readScans,
      AtomicBoolean nullSeenByReader) {
    check(!nullSeenByReader.get(), "read-only filterLiveSessions must never return null");
    check(readScans.get() > 0, "reader threads must have executed concurrent scans");
    check(guard.sessionCount() == 0, "all 500 sessions must be removed after disconnect drain");
    check(guard.pendingDisconnects() == 0, "pendingDisconnects must be 0 after drain");
    check(guard.activeOwnerCount() == 0, "activeOwnerCount must be 0 after drain");
    check(cleanedCount.get() == SWARM_SIZE, "all 500 disconnects must persist shared state");
    check(duplicateCount.get() == 0, "duplicate shared-state cleanups must be 0");
    check(aoiNodes.isEmpty(), "AOI residualNodes must be 0 when sessions()==0");
  }

  private static void startReadOnlyTraversalThreads(
      ExecutorService readerPool,
      L095_DisconnectOwnershipGuard guard,
      AtomicBoolean stopReaders,
      CountDownLatch readersReady,
      AtomicInteger readScans,
      AtomicBoolean nullSeenByReader) {
    for (int r = 0; r < READER_THREADS; r++) {
      final int workerId = r;
      readerPool.submit(
          () -> {
            readersReady.countDown();
            while (!stopReaders.get()) {
              List<Session> view =
                  (workerId % 2 == 0)
                      ? guard.liveSessions()
                      : guard.liveSessionsByStage(Stage.GAME);
              for (Session s : view) {
                if (s == null) {
                  nullSeenByReader.set(true);
                }
              }
              readScans.incrementAndGet();
              Thread.onSpinWait();
            }
          });
    }
  }

  private static void dispatchConcurrentDisconnects(
      ExecutorService disconnectPool,
      L095_DisconnectOwnershipGuard guard,
      List<Session> sessions,
      Set<String> aoiNodes,
      ConcurrentHashMap<String, AtomicInteger> cleanupPerSession,
      AtomicInteger cleanedCount,
      AtomicInteger duplicateCount)
      throws InterruptedException {
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(SWARM_SIZE * 2);

    // Fire 2 concurrent disconnect claims per session to prove exactly-once shared-state cleanup.
    for (Session session : sessions) {
      for (int attempt = 0; attempt < 2; attempt++) {
        disconnectPool.submit(
            () -> {
              try {
                startGate.await();
                DisconnectClaim claim = guard.claimDisconnectCleanup(session);
                if (claim.shouldPersistSharedState()) {
                  int hits = cleanupPerSession.get(session.id()).incrementAndGet();
                  if (hits == 1) {
                    cleanedCount.incrementAndGet();
                  } else {
                    duplicateCount.incrementAndGet();
                  }
                }
                if (claim.shouldDetachLocalResources()) {
                  guard.completeDisconnect(session, () -> aoiNodes.remove(session.id()));
                }
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              } finally {
                done.countDown();
              }
            });
      }
    }

    startGate.countDown();
    check(done.await(15, TimeUnit.SECONDS), "500x2 concurrent disconnects must complete within 15s");
  }

  private static int verifyAccountTakeoverPreservesNewSession() {
    L095_DisconnectOwnershipGuard guard = new L095_DisconnectOwnershipGuard();
    Set<String> aoiNodes = ConcurrentHashMap.newKeySet();

    Session oldSession = createLiveGameSession("old-1", "Takeover_User", 2001);
    guard.registerSession(oldSession);
    guard.claimAccountOwnership(oldSession);
    aoiNodes.add(oldSession.id());

    // New login takes over the account BEFORE oldSession's channelInactive arrives.
    Session newSession = createLiveGameSession("new-2", "takeover_user", 2001);
    guard.registerSession(newSession);
    Session displaced = guard.claimAccountOwnership(newSession);
    aoiNodes.add(newSession.id());
    check(displaced == oldSession, "takeover must return displaced old session");
    check(guard.activeOwner("takeover_user") == newSession, "new session must own account");

    // Delayed oldSession disconnect arrives.
    oldSession.channel().close().syncUninterruptibly();
    guard.markDisconnectPending(oldSession);
    DisconnectClaim oldClaim = guard.claimDisconnectCleanup(oldSession);
    check(
        oldClaim.decision() == CleanupDecision.SKIP_SHARED_STATE_TAKEN_OVER,
        "taken-over old session must skip shared-state persistence");
    check(!oldClaim.shouldPersistSharedState(), "taken-over old session must not persist shared state");
    check(oldClaim.shouldDetachLocalResources(), "taken-over old session must still detach local AOI");
    check(oldClaim.replacedBy() == newSession, "claim must report replacement session");

    guard.completeDisconnect(oldSession, () -> aoiNodes.remove(oldSession.id()));
    check(guard.activeOwner("takeover_user") == newSession, "old disconnect must not drop new owner");
    check(aoiNodes.contains(newSession.id()), "old disconnect must not remove new session AOI node");
    check(!aoiNodes.contains(oldSession.id()), "old disconnect must remove old session AOI node");

    // Later, newSession disconnects normally and gets full shared-state cleanup.
    newSession.channel().close().syncUninterruptibly();
    guard.markDisconnectPending(newSession);
    DisconnectClaim newClaim = guard.claimDisconnectCleanup(newSession);
    check(
        newClaim.decision() == CleanupDecision.CLEAN_SHARED_STATE,
        "new session normal disconnect must clean shared state");
    guard.completeDisconnect(newSession, () -> aoiNodes.remove(newSession.id()));
    check(guard.sessionCount() == 0 && aoiNodes.isEmpty(), "post-takeover full drain must be clean");

    return 1;
  }

  private static void verifyOrphanGracePeriodReaper() {
    AtomicLong clockNanos = new AtomicLong(1_000_000_000L);
    L095_DisconnectOwnershipGuard guard = new L095_DisconnectOwnershipGuard(clockNanos::get);
    Duration grace = Duration.ofSeconds(15);

    Session orphan = createLiveGameSession("orphan-1", "orphan_acc", 3001);
    Session normalDisconnecting = createLiveGameSession("norm-2", "norm_acc", 3002);
    guard.registerSession(orphan);
    guard.registerSession(normalDisconnecting);
    guard.claimAccountOwnership(orphan);
    guard.claimAccountOwnership(normalDisconnecting);

    orphan.channel().close().syncUninterruptibly();
    normalDisconnecting.channel().close().syncUninterruptibly();

    // normalDisconnecting enters onDisconnect; orphan never enters onDisconnect.
    DisconnectClaim normalClaim = guard.claimDisconnectCleanup(normalDisconnecting);
    check(normalClaim.shouldPersistSharedState(), "normal session claims disconnect cleanup");

    // t = 0s: first observation of dead orphan -> must NOT reap.
    check(guard.reapOnlyAfterGracePeriod(grace).isEmpty(), "must not reap orphan at t=0s");

    // t = 14.999s: still within grace period -> must NOT reap.
    clockNanos.addAndGet(Duration.ofSeconds(15).toNanos() - 1_000_000L);
    check(guard.reapOnlyAfterGracePeriod(grace).isEmpty(), "must not reap orphan before grace period expires");
    check(guard.activeOwner("orphan_acc") == orphan, "orphan ownership preserved during grace period");

    // t = 15.000s: grace period elapsed -> orphan reaped, normalDisconnecting untouched by reaper.
    clockNanos.addAndGet(1_000_000L);
    List<Session> reaped = guard.reapOnlyAfterGracePeriod(grace);
    check(reaped.size() == 1 && reaped.get(0) == orphan, "orphan must be reaped after 15s grace period");
    check(guard.activeOwner("orphan_acc") == null, "reaped orphan ownership must be released");

    // Finish normalDisconnecting cleanly.
    guard.completeDisconnect(normalDisconnecting, () -> {});
    check(guard.sessionCount() == 0, "all sessions cleaned after orphan reap and normal disconnect");
  }
}
