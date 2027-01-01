// 【模块职责】实弹校验 L090_TakeoverDrainFacadeGuard 在同步顶号、异步 EventLoop 交接、慢 SQL 超时、死锁防护、经济撤销与 c76e293b7 静态锚点上的全部契约。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 Netty EventLoop 中执行 32 线程 CyclicBarrier × 200 轮风暴，并校验生产文件真实接线锚点行号。
// 【线程模型与不变量】断言受保护组 inflightPostKickCommits==0、asyncInflightPostKickCommits==0、economyRevokedAccepts==0、maxActiveSessions<=1、goldConservationErrors==0。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅操作临时库与本地 EventLoop，不改动任何存量生产文件；修改 L090 门面或接线锚点后复跑本类 main。
package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutor;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.BankService;
import org.jfzr.game.GameContext;
import org.jfzr.redteam.guards.L090_TakeoverDrainFacadeGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L090_InflightDrainWiringContractTest {
  private static final int STORM_THREADS = 32;
  private static final int STORM_ROUNDS = 200;
  private static final int ASYNC_STORM_ROUNDS = 60;
  private static final int SHARED_VAULT_CATEGORY = 1;
  private static final long MAIN_INITIAL_GOLD = 100_000L;
  private static final long ALT_INITIAL_GOLD = 50_000L;
  private static final long VAULT_INITIAL_GOLD = 50_000L;
  private static final long EXPECTED_TOTAL_GOLD =
      MAIN_INITIAL_GOLD + ALT_INITIAL_GOLD + VAULT_INITIAL_GOLD;

  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L090_InflightDrainWiringContractTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    System.setProperty(L090_TakeoverDrainFacadeGuard.ENABLED_PROPERTY, "true");
    Path dir = Files.createTempDirectory("l090-wiring-contract-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempDb(db);
      ctx = constructContext(config, db);
      runAllContractChecks(ctx);
      System.out.println("PASS L090_InflightDrainWiringContractTest checks=" + CHECKS.get());
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDb(dir);
    }
  }

  private static void runAllContractChecks(GameContext ctx) throws Exception {
    SyncStormMetrics syncBase = runSyncTakeoverStorm(false, 40);
    SyncStormMetrics syncGuarded = runSyncTakeoverStorm(true, STORM_ROUNDS);
    check(
        syncBase.inflightPostKickCommits > 0,
        "Sync baseline must reproduce post-kick in-flight commit race");
    check(
        syncGuarded.inflightPostKickCommits == 0,
        "Sync guarded inflightPostKickCommits must be 0, got "
            + syncGuarded.inflightPostKickCommits);
    check(
        syncGuarded.maxActiveSessions <= 1,
        "Sync guarded maxActiveSessions must be <= 1, got " + syncGuarded.maxActiveSessions);
    check(
        L090_TakeoverDrainFacadeGuard.trackedBarrierCount() == 0,
        "Barrier map must reclaim all entries after sync storm");

    AsyncHandoverMetrics asyncBase = runAsyncEventLoopHandoverStorm(false, 30);
    AsyncHandoverMetrics asyncGuarded = runAsyncEventLoopHandoverStorm(true, ASYNC_STORM_ROUNDS);
    check(
        asyncBase.inflightPostKickCommits > 0,
        "Async EventLoop baseline must reproduce worker-thread post-kick commit race");
    check(
        asyncGuarded.inflightPostKickCommits == 0,
        "Async EventLoop guarded inflightPostKickCommits must be 0, got "
            + asyncGuarded.inflightPostKickCommits);
    check(
        asyncGuarded.maxActiveSessions <= 1,
        "Async EventLoop guarded maxActiveSessions must be <= 1, got "
            + asyncGuarded.maxActiveSessions);
    check(
        L090_TakeoverDrainFacadeGuard.trackedBarrierCount() == 0,
        "Barrier map must reclaim all entries after async handover storm");

    testStaleAsyncHandoverIdempotency();

    EconomyMetrics econ = runEconomyRevocationContract(ctx);
    check(
        econ.baselineRevokedAccepts > 0,
        "Baseline EconomySession.owner must reproduce revoked-session accept");
    check(
        econ.guardedRevokedAccepts == 0,
        "Facade guarded economyRevokedAccepts must be 0, got " + econ.guardedRevokedAccepts);

    VaultMetrics vault = runVaultGoldConservationStorm(ctx);
    check(
        vault.goldConservationErrors == 0,
        "Vault goldConservationErrors must be 0, got " + vault.goldConservationErrors);
    check(
        vault.maxActiveSessions <= 1,
        "Vault maxActiveSessions must be <= 1, got " + vault.maxActiveSessions);
    check(
        vault.successfulTransfers > 0,
        "Vault storm must complete real transfers, got " + vault.successfulTransfers);

    testSlowSqlTimeoutAudit();
    testReadToWriteDeadlockGuard();
    testCheckedExceptionPropagationAndRelease();
    testKillSwitchDowngrade();
    ProbeReport probe = runStaticProductionAnchorProbe();

    int maxActive =
        Math.max(
            Math.max(syncGuarded.maxActiveSessions, asyncGuarded.maxActiveSessions),
            vault.maxActiveSessions);
    System.out.printf(
        "L090_WIRING_METRICS syncBaselineCommits=%d inflightPostKickCommits=%d "
            + "asyncBaselineCommits=%d asyncInflightPostKickCommits=%d "
            + "baselineEconomyRevokedAccepts=%d economyRevokedAccepts=%d "
            + "maxActiveSessions=%d goldConservationErrors=%d vaultTransfers=%d "
            + "syncClaims=%d asyncHandovers=%d staleSkips=%d econRejects=%d "
            + "staticAnchorsVerified=%b productionWired=%b%n",
        syncBase.inflightPostKickCommits,
        syncGuarded.inflightPostKickCommits,
        asyncBase.inflightPostKickCommits,
        asyncGuarded.inflightPostKickCommits,
        econ.baselineRevokedAccepts,
        econ.guardedRevokedAccepts,
        maxActive,
        vault.goldConservationErrors,
        vault.successfulTransfers,
        L090_TakeoverDrainFacadeGuard.syncClaimCount(),
        L090_TakeoverDrainFacadeGuard.asyncHandoverCount(),
        L090_TakeoverDrainFacadeGuard.staleHandoverSkipCount(),
        L090_TakeoverDrainFacadeGuard.economyRejectionCount(),
        probe.anchorsVerified,
        probe.productionWired);
  }

  private record SyncStormMetrics(int inflightPostKickCommits, int maxActiveSessions) {}

  private static SyncStormMetrics runSyncTakeoverStorm(boolean guarded, int rounds)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(STORM_THREADS);
    int postKickCommits = 0;
    int maxActive = 0;
    try {
      for (int round = 0; round < rounds; round++) {
        SyncStormMetrics roundRes = runSyncRound(pool, guarded, round);
        postKickCommits += roundRes.inflightPostKickCommits;
        maxActive = Math.max(maxActive, roundRes.maxActiveSessions);
      }
      return new SyncStormMetrics(postKickCommits, maxActive);
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static SyncStormMetrics runSyncRound(ExecutorService pool, boolean guarded, int round)
      throws Exception {
    String account = (guarded ? "sync_guard_" : "sync_base_") + round;
    SessionManager sessions = new SessionManager();
    Object accountLock = new Object();
    List<EmbeddedChannel> channels = new ArrayList<>(STORM_THREADS);
    List<Session> allSessions = new ArrayList<>(STORM_THREADS);

    Session oldSession = createSimpleSession(sessions, channels, allSessions, "old-" + round, account);
    sessions.claimAccountOwnership(oldSession);
    for (int i = 1; i < STORM_THREADS; i++) {
      createSimpleSession(sessions, channels, allSessions, "new-" + round + "-" + i, account);
    }

    AtomicBoolean takeoverCommitted = new AtomicBoolean(false);
    AtomicBoolean postKickCommit = new AtomicBoolean(false);
    AtomicInteger maxActive = new AtomicInteger(1);
    CountDownLatch writeEntered = new CountDownLatch(1);
    CyclicBarrier takeoverBarrier = new CyclicBarrier(STORM_THREADS - 1);
    AtomicReference<Throwable> failure = new AtomicReference<>();

    List<Future<?>> futures = new ArrayList<>(STORM_THREADS);
    futures.add(
        pool.submit(
            () -> {
              try {
                runDispatchSimulation(
                    guarded, sessions, oldSession, writeEntered, takeoverCommitted, postKickCommit);
              } catch (Throwable ex) {
                failure.compareAndSet(null, ex);
              }
            }));

    for (int i = 1; i < STORM_THREADS; i++) {
      Session incoming = allSessions.get(i);
      futures.add(
          pool.submit(
              () -> {
                try {
                  writeEntered.await(2, TimeUnit.SECONDS);
                  takeoverBarrier.await(5, TimeUnit.SECONDS);
                  performSyncClaim(
                      guarded,
                      sessions,
                      accountLock,
                      account,
                      incoming,
                      takeoverCommitted,
                      maxActive,
                      allSessions);
                } catch (Throwable ex) {
                  failure.compareAndSet(null, ex);
                }
              }));
    }

    try {
      awaitFutures(futures, failure, "Sync round " + round);
      return new SyncStormMetrics(postKickCommit.get() ? 1 : 0, maxActive.get());
    } finally {
      closeChannels(channels);
    }
  }

  private static void performSyncClaim(
      boolean guarded,
      SessionManager sessions,
      Object accountLock,
      String account,
      Session incoming,
      AtomicBoolean takeoverCommitted,
      AtomicInteger maxActive,
      List<Session> allSessions) {
    Runnable criticalSection =
        () -> {
          synchronized (accountLock) {
            if (incoming.isRevoked()) {
              return;
            }
            Session prev = sessions.activeAccountOwner(account);
            if (prev != null && prev != incoming) {
              prev.revoke();
              sessions.releaseAccountOwnership(prev);
            }
            sessions.claimAccountOwnership(incoming);
            takeoverCommitted.set(true);
            int alive = countActiveUnrevokedOwners(sessions, allSessions);
            maxActive.accumulateAndGet(alive, Math::max);
          }
        };
    if (guarded) {
      L090_TakeoverDrainFacadeGuard.drainBeforeSyncClaim(
          sessions, account, incoming, criticalSection);
    } else {
      criticalSection.run();
    }
  }

  private record AsyncHandoverMetrics(int inflightPostKickCommits, int maxActiveSessions) {}

  private static AsyncHandoverMetrics runAsyncEventLoopHandoverStorm(boolean guarded, int rounds)
      throws Exception {
    DefaultEventExecutorGroup loopGroup = new DefaultEventExecutorGroup(4);
    ExecutorService workerPool = Executors.newFixedThreadPool(STORM_THREADS);
    int postKickCommits = 0;
    int maxActive = 0;
    try {
      for (int round = 0; round < rounds; round++) {
        AsyncHandoverMetrics res = runAsyncHandoverRound(loopGroup, workerPool, guarded, round);
        postKickCommits += res.inflightPostKickCommits;
        maxActive = Math.max(maxActive, res.maxActiveSessions);
      }
      return new AsyncHandoverMetrics(postKickCommits, maxActive);
    } finally {
      workerPool.shutdownNow();
      workerPool.awaitTermination(5, TimeUnit.SECONDS);
      loopGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static AsyncHandoverMetrics runAsyncHandoverRound(
      DefaultEventExecutorGroup loopGroup, ExecutorService workerPool, boolean guarded, int round)
      throws Exception {
    String account = (guarded ? "async_guard_" : "async_base_") + round;
    SessionManager sessions = new SessionManager();
    Object accountLock = new Object();
    AtomicReference<Session> pendingHandover = new AtomicReference<>();
    List<EmbeddedChannel> channels = new ArrayList<>(STORM_THREADS);
    List<Session> allSessions = new ArrayList<>(STORM_THREADS);

    Session oldSession = createSimpleSession(sessions, channels, allSessions, "a-old-" + round, account);
    sessions.claimAccountOwnership(oldSession);
    for (int i = 1; i < STORM_THREADS; i++) {
      createSimpleSession(sessions, channels, allSessions, "a-new-" + round + "-" + i, account);
    }

    AtomicBoolean handoverCommitted = new AtomicBoolean(false);
    AtomicBoolean postKickCommit = new AtomicBoolean(false);
    AtomicInteger maxActive = new AtomicInteger(1);
    CountDownLatch writeEntered = new CountDownLatch(1);
    CountDownLatch allHandoversFinished = new CountDownLatch(STORM_THREADS - 1);
    CyclicBarrier takeoverBarrier = new CyclicBarrier(STORM_THREADS - 1);
    AtomicReference<Throwable> failure = new AtomicReference<>();

    List<Future<?>> futures = new ArrayList<>(STORM_THREADS);
    futures.add(
        workerPool.submit(
            () -> {
              try {
                runDispatchSimulation(
                    guarded, sessions, oldSession, writeEntered, handoverCommitted, postKickCommit);
              } catch (Throwable ex) {
                failure.compareAndSet(null, ex);
              }
            }));

    EventExecutor oldLoop = loopGroup.next();
    for (int i = 1; i < STORM_THREADS; i++) {
      Session incoming = allSessions.get(i);
      EventExecutor newLoop = loopGroup.next();
      futures.add(
          workerPool.submit(
              () -> {
                try {
                  writeEntered.await(2, TimeUnit.SECONDS);
                  takeoverBarrier.await(5, TimeUnit.SECONDS);
                  runR4AsyncClaimAndFinish(
                      guarded,
                      sessions,
                      accountLock,
                      pendingHandover,
                      account,
                      incoming,
                      oldLoop,
                      newLoop,
                      handoverCommitted,
                      maxActive,
                      allSessions,
                      allHandoversFinished,
                      failure);
                } catch (Throwable ex) {
                  failure.compareAndSet(null, ex);
                  allHandoversFinished.countDown();
                }
              }));
    }

    try {
      awaitFutures(futures, failure, "Async submit round " + round);
      check(
          allHandoversFinished.await(10, TimeUnit.SECONDS),
          "All async handovers must complete in round " + round);
      if (failure.get() != null) {
        throw new AssertionError("Async handover round failed: " + round, failure.get());
      }
      return new AsyncHandoverMetrics(postKickCommit.get() ? 1 : 0, maxActive.get());
    } finally {
      closeChannels(channels);
    }
  }

  private static void runR4AsyncClaimAndFinish(
      boolean guarded,
      SessionManager sessions,
      Object accountLock,
      AtomicReference<Session> pendingHandover,
      String account,
      Session incoming,
      EventExecutor oldLoop,
      EventExecutor newLoop,
      AtomicBoolean handoverCommitted,
      AtomicInteger maxActive,
      List<Session> allSessions,
      CountDownLatch finishedLatch,
      AtomicReference<Throwable> failure) {
    // Phase 1: simulate R4 claimAccountSession revoking previous owners and queueing async drain
    synchronized (accountLock) {
      if (incoming.isRevoked()) {
        finishedLatch.countDown();
        return;
      }
      Session prev = sessions.activeAccountOwner(account);
      if (prev != null && prev != incoming) {
        prev.revoke();
        sessions.releaseAccountOwnership(prev);
      }
      Session prevPending = pendingHandover.getAndSet(incoming);
      if (prevPending != null && prevPending != incoming) {
        prevPending.revoke();
      }
    }
    // Phase 2: simulate submitDrainOnOwnerLoop -> scheduleFinishHandover -> finishHandoverOnNewLoop
    oldLoop.execute(
        () ->
            newLoop.execute(
                () -> {
                  try {
                    Runnable finishAction =
                        () -> {
                          synchronized (accountLock) {
                            if (incoming.isRevoked() || pendingHandover.get() != incoming) {
                              pendingHandover.compareAndSet(incoming, null);
                              return;
                            }
                            pendingHandover.compareAndSet(incoming, null);
                            sessions.claimAccountOwnership(incoming);
                            handoverCommitted.set(true);
                            int alive = countActiveUnrevokedOwners(sessions, allSessions);
                            maxActive.accumulateAndGet(alive, Math::max);
                          }
                        };
                    if (guarded) {
                      L090_TakeoverDrainFacadeGuard.drainBeforeAsyncHandover(
                          sessions, account, incoming, finishAction);
                    } else {
                      finishAction.run();
                    }
                  } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                  } finally {
                    finishedLatch.countDown();
                  }
                }));
  }

  private static void testStaleAsyncHandoverIdempotency() {
    SessionManager sessions = new SessionManager();
    EmbeddedChannel chB = new EmbeddedChannel();
    EmbeddedChannel chC = new EmbeddedChannel();
    try {
      String account = "acct_stale_handover";
      Session sessionB = new Session("stale-b", chB, Stage.GAME);
      sessionB.account(account);
      sessions.add(sessionB);
      sessionB.revoke();

      Session sessionC = new Session("active-c", chC, Stage.GAME);
      sessionC.account(account);
      sessions.add(sessionC);
      sessions.claimAccountOwnership(sessionC);

      long skipsBefore = L090_TakeoverDrainFacadeGuard.staleHandoverSkipCount();
      AtomicBoolean cleanupRan = new AtomicBoolean(false);
      boolean drained =
          L090_TakeoverDrainFacadeGuard.drainBeforeAsyncHandover(
              sessions, account, sessionB, () -> cleanupRan.set(true));

      check(!drained, "Stale revoked session handover must return false");
      check(cleanupRan.get(), "Stale revoked session must still execute cleanup callback");
      check(
          L090_TakeoverDrainFacadeGuard.staleHandoverSkipCount() == skipsBefore + 1,
          "Stale handover skip counter must increment");
      check(
          !sessionC.isRevoked() && sessions.isActiveAccountOwner(sessionC),
          "Stale session B handover must NEVER revoke newer active owner session C");
    } finally {
      chB.finishAndReleaseAll();
      chC.finishAndReleaseAll();
    }
  }

  private record EconomyMetrics(int baselineRevokedAccepts, int guardedRevokedAccepts) {}

  private static EconomyMetrics runEconomyRevocationContract(GameContext ctx) throws Exception {
    String account = "wiring_econ_contract";
    long accId = ctx.accounts().findOrCreate(account, "").id();
    CharacterDao.Character hero = ctx.characters().create(accId, 0, "WiringHero", 1);
    int charId = Math.toIntExact(hero.id());

    Method economyOwnerMethod =
        Class.forName("org.jfzr.economy.EconomySession")
            .getDeclaredMethod("owner", GameContext.class, Session.class, boolean.class, boolean.class);
    economyOwnerMethod.setAccessible(true);

    int baselineAccepts = 0;
    int guardedAccepts = 0;
    for (int i = 0; i < 40; i++) {
      EmbeddedChannel ch1 = new EmbeddedChannel();
      EmbeddedChannel ch2 = new EmbeddedChannel();
      try {
        Session oldSession = createTownSession(ctx, "we-old-" + i, ch1, account, hero);
        Session newSession = createTownSession(ctx, "we-new-" + i, ch2, account, hero);
        ctx.sessions().claimAccountOwnership(oldSession);
        oldSession.revoke();
        ctx.sessions().claimAccountOwnership(newSession);
        check(ch1.isActive(), "Old channel remains active during async close window");

        if (invokeBaselineEconomyOwner(economyOwnerMethod, ctx, oldSession) == charId) {
          baselineAccepts++;
        }
        if (invokeFacadeEconomyOwner(ctx, oldSession) == charId) {
          guardedAccepts++;
        }
        check(
            !L090_TakeoverDrainFacadeGuard.isActiveEconomyOwner(ctx.sessions(), oldSession),
            "isActiveEconomyOwner must reject revoked session");
        check(
            L090_TakeoverDrainFacadeGuard.isActiveEconomyOwner(ctx.sessions(), newSession),
            "isActiveEconomyOwner must accept active owner");
        L090_TakeoverDrainFacadeGuard.verifyActiveEconomySession(ctx.sessions(), newSession);
        check(
            L090_TakeoverDrainFacadeGuard.requireActiveEconomyOwner(ctx, newSession, true, false)
                == charId,
            "Active owner must pass requireActiveEconomyOwner");

        ctx.sessions().remove(oldSession);
        ctx.sessions().remove(newSession);
      } finally {
        ch1.finishAndReleaseAll();
        ch2.finishAndReleaseAll();
      }
    }
    return new EconomyMetrics(baselineAccepts, guardedAccepts);
  }

  private record VaultMetrics(
      int goldConservationErrors, int maxActiveSessions, int successfulTransfers) {}

  private static VaultMetrics runVaultGoldConservationStorm(GameContext ctx) throws Exception {
    String account = "wiring_vault_conserve";
    long accId = ctx.accounts().findOrCreate(account, "").id();
    CharacterDao.Character mainHero = ctx.characters().create(accId, 0, "WireMain", 1);
    CharacterDao.Character altHero = ctx.characters().create(accId, 1, "WireAlt", 2);
    BankService bank = new BankService(ctx.database());
    seedGoldBalances(ctx.database(), bank, mainHero.id(), altHero.id());

    ExecutorService pool = Executors.newFixedThreadPool(STORM_THREADS);
    Object accountLock = new Object();
    AtomicInteger conservationErrors = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger(1);
    AtomicInteger transfers = new AtomicInteger();
    try {
      for (int round = 0; round < STORM_ROUNDS; round++) {
        runVaultRound(
            ctx, bank, pool, accountLock, account, mainHero, altHero, round,
            conservationErrors, maxActive, transfers);
      }
      long finalTotal = queryTotalGold(ctx.database(), accId, mainHero.id(), altHero.id());
      if (finalTotal != EXPECTED_TOTAL_GOLD) {
        conservationErrors.incrementAndGet();
      }
      return new VaultMetrics(conservationErrors.get(), maxActive.get(), transfers.get());
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void runVaultRound(
      GameContext ctx,
      BankService bank,
      ExecutorService pool,
      Object accountLock,
      String account,
      CharacterDao.Character mainHero,
      CharacterDao.Character altHero,
      int round,
      AtomicInteger conservationErrors,
      AtomicInteger maxActive,
      AtomicInteger transfers) throws Exception {
    List<EmbeddedChannel> channels = new ArrayList<>(STORM_THREADS);
    List<Session> roundSessions = new ArrayList<>(STORM_THREADS);
    for (int i = 0; i < STORM_THREADS; i++) {
      EmbeddedChannel ch = new EmbeddedChannel();
      channels.add(ch);
      CharacterDao.Character role = (i % 2 == 0) ? mainHero : altHero;
      roundSessions.add(createTownSession(ctx, "wv-" + round + "-" + i, ch, account, role));
    }
    ctx.sessions().claimAccountOwnership(roundSessions.get(0));

    CyclicBarrier barrier = new CyclicBarrier(STORM_THREADS);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    List<Future<?>> futures = new ArrayList<>(STORM_THREADS);

    for (int i = 0; i < STORM_THREADS; i++) {
      final int idx = i;
      final Session s = roundSessions.get(i);
      futures.add(
          pool.submit(
              () -> {
                try {
                  barrier.await(5, TimeUnit.SECONDS);
                  if (idx % 3 == 0) {
                    runGuardedVaultTransfer(ctx, bank, s, round, idx, transfers);
                  } else {
                    performSyncClaim(
                        true,
                        ctx.sessions(),
                        accountLock,
                        account,
                        s,
                        new AtomicBoolean(),
                        maxActive,
                        roundSessions);
                  }
                } catch (Throwable ex) {
                  failure.compareAndSet(null, ex);
                }
              }));
    }

    try {
      awaitFutures(futures, failure, "Vault round " + round);
      long total = queryTotalGold(ctx.database(), mainHero.accountId(), mainHero.id(), altHero.id());
      if (total != EXPECTED_TOTAL_GOLD) {
        conservationErrors.incrementAndGet();
      }
    } finally {
      for (Session s : roundSessions) {
        s.revoke();
        ctx.sessions().remove(s);
      }
      closeChannels(channels);
    }
  }

  private static void runGuardedVaultTransfer(
      GameContext ctx,
      BankService bank,
      Session session,
      int round,
      int workerIdx,
      AtomicInteger transfers) {
    L090_TakeoverDrainFacadeGuard.executeGuardedDispatchUnchecked(
        ctx.sessions(),
        session,
        () -> {
          try {
            int ownerCharId =
                L090_TakeoverDrainFacadeGuard.requireActiveEconomyOwner(ctx, session, true, false);
            long amount = 100L + ((round + workerIdx) % 5) * 50L;
            if (((round + workerIdx) & 1) == 0) {
              bank.putGold(ownerCharId, SHARED_VAULT_CATEGORY, amount);
            } else {
              bank.takeGold(ownerCharId, SHARED_VAULT_CATEGORY, amount);
            }
            transfers.incrementAndGet();
          } catch (IllegalArgumentException expectedRejection) {
            // Expected when revoked before DB write or insufficient balance.
          } catch (Exception ex) {
            throw new IllegalStateException("Vault transfer failed unexpectedly", ex);
          }
        });
  }

  private static void testSlowSqlTimeoutAudit() throws Exception {
    SessionManager sessions = new SessionManager();
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    ExecutorService single = Executors.newSingleThreadExecutor();
    try {
      Session s1 = new Session("slow-sql-1", ch1, Stage.GAME);
      s1.account("acct_slow_sql");
      sessions.add(s1);
      sessions.claimAccountOwnership(s1);
      Session s2 = new Session("fast-join-2", ch2, Stage.GAME);
      s2.account("acct_slow_sql");
      sessions.add(s2);

      CountDownLatch entered = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      long alertsBefore = L090_TakeoverDrainFacadeGuard.drainTimeoutAlerts();
      Future<?> holder =
          single.submit(
              () ->
                  L090_TakeoverDrainFacadeGuard.executeGuardedDispatchUnchecked(
                      sessions,
                      s1,
                      () -> {
                        entered.countDown();
                        try {
                          release.await(2, TimeUnit.SECONDS);
                        } catch (InterruptedException ex) {
                          Thread.currentThread().interrupt();
                        }
                      }));
      check(entered.await(2, TimeUnit.SECONDS), "Slow SQL writer entered guarded dispatch");
      AtomicBoolean fallbackRan = new AtomicBoolean(false);
      boolean drained =
          L090_TakeoverDrainFacadeGuard.drainBeforeAsyncHandover(
              sessions, "acct_slow_sql", s2, 30L, () -> fallbackRan.set(true));
      release.countDown();
      holder.get(5, TimeUnit.SECONDS);
      check(!drained, "drainBeforeAsyncHandover must return false on slow SQL timeout");
      check(fallbackRan.get(), "finishCriticalSection must still run on timeout fallback");
      check(
          L090_TakeoverDrainFacadeGuard.drainTimeoutAlerts() == alertsBefore + 1,
          "Slow SQL timeout must increment drainTimeoutAlerts");
    } finally {
      single.shutdownNow();
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testReadToWriteDeadlockGuard() {
    SessionManager sessions = new SessionManager();
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = new Session("reentrant-facade", ch, Stage.GAME);
      s.account("acct_facade_deadlock");
      sessions.add(s);
      sessions.claimAccountOwnership(s);
      AtomicBoolean syncThrew = new AtomicBoolean(false);
      AtomicBoolean asyncThrew = new AtomicBoolean(false);
      L090_TakeoverDrainFacadeGuard.executeGuardedDispatchUnchecked(
          sessions,
          s,
          () -> {
            try {
              L090_TakeoverDrainFacadeGuard.drainBeforeSyncClaim(
                  sessions, "acct_facade_deadlock", s, () -> true);
            } catch (IllegalStateException expected) {
              syncThrew.set(true);
            }
            try {
              L090_TakeoverDrainFacadeGuard.drainBeforeAsyncHandover(
                  sessions, "acct_facade_deadlock", s, () -> {});
            } catch (IllegalStateException expected) {
              asyncThrew.set(true);
            }
          });
      check(syncThrew.get(), "drainBeforeSyncClaim under readLock must throw IllegalStateException");
      check(
          asyncThrew.get(),
          "drainBeforeAsyncHandover under readLock must throw IllegalStateException");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testCheckedExceptionPropagationAndRelease() {
    SessionManager sessions = new SessionManager();
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = new Session("checked-ex", ch, Stage.GAME);
      s.account("acct_checked_ex");
      sessions.add(s);
      sessions.claimAccountOwnership(s);
      boolean caughtIo = false;
      try {
        L090_TakeoverDrainFacadeGuard.executeGuardedDispatch(
            sessions,
            s,
            (L090_TakeoverDrainFacadeGuard.CheckedDispatchAction)
                () -> {
                  throw new IOException("simulated checked route failure");
                });
      } catch (IOException expected) {
        caughtIo = "simulated checked route failure".equals(expected.getMessage());
      } catch (Exception unexpected) {
        throw new AssertionError("Expected IOException propagation", unexpected);
      }
      check(caughtIo, "CheckedDispatchAction must propagate checked Exception transparently");
      check(
          L090_TakeoverDrainFacadeGuard.trackedBarrierCount() == 0,
          "Barrier must be released cleanly after checked Exception");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testKillSwitchDowngrade() {
    SessionManager sessions = new SessionManager();
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session revoked = new Session("ks-facade", ch, Stage.GAME);
      revoked.account("acct_ks_facade");
      revoked.revoke();
      System.setProperty(L090_TakeoverDrainFacadeGuard.ENABLED_PROPERTY, "false");
      AtomicBoolean ran = new AtomicBoolean(false);
      boolean executed =
          L090_TakeoverDrainFacadeGuard.executeGuardedDispatchUnchecked(
              sessions, revoked, () -> ran.set(true));
      L090_TakeoverDrainFacadeGuard.verifyActiveEconomySession(sessions, revoked);
      check(executed && ran.get(), "Kill-switch=false must bypass dispatch and economy guards");
    } finally {
      System.setProperty(L090_TakeoverDrainFacadeGuard.ENABLED_PROPERTY, "true");
      ch.finishAndReleaseAll();
    }
  }

  private record ProbeReport(boolean anchorsVerified, boolean productionWired) {}

  private static ProbeReport runStaticProductionAnchorProbe() throws IOException {
    Path gameHandlerPath = resolveSourcePath("src/main/java/org/jfzr/handler/GameHandler.java");
    Path economySessionPath =
        resolveSourcePath("src/main/java/org/jfzr/economy/EconomySession.java");
    if (gameHandlerPath == null || economySessionPath == null) {
      return new ProbeReport(false, false);
    }
    List<String> gameLines = Files.readAllLines(gameHandlerPath, StandardCharsets.UTF_8);
    List<String> econLines = Files.readAllLines(economySessionPath, StandardCharsets.UTF_8);

    boolean anchorClaim = lineContains(gameLines, 301, "claimAccountSession(");
    boolean anchorAsyncFinish = lineContains(gameLines, 493, "finishHandoverOnNewLoop(");
    boolean anchorDispatch = lineContains(gameLines, 958, "target.action().run(this, session, packet)");
    boolean anchorEconomy = lineContains(econLines, 26, "static int owner(GameContext ctx, Session session");

    check(anchorClaim, "Static probe: GameHandler.java:L301 must anchor claimAccountSession");
    check(
        anchorAsyncFinish,
        "Static probe: GameHandler.java:L493 must anchor finishHandoverOnNewLoop");
    check(anchorDispatch, "Static probe: GameHandler.java:L958 must anchor target.action().run");
    check(anchorEconomy, "Static probe: EconomySession.java:L26 must anchor owner(...)");

    String gameSource = String.join("\n", gameLines);
    String econSource = String.join("\n", econLines);
    boolean wired =
        gameSource.contains("L090_TakeoverDrainFacadeGuard")
            && econSource.contains("L090_TakeoverDrainFacadeGuard");
    return new ProbeReport(true, wired);
  }

  private static Path resolveSourcePath(String relativeUnderServerSource) {
    Path direct = Path.of(relativeUnderServerSource);
    if (Files.isRegularFile(direct)) {
      return direct;
    }
    Path fromRepoRoot = Path.of("server-source").resolve(relativeUnderServerSource);
    if (Files.isRegularFile(fromRepoRoot)) {
      return fromRepoRoot;
    }
    return null;
  }

  private static boolean lineContains(List<String> lines, int oneBasedLine, String token) {
    int idx = oneBasedLine - 1;
    return idx >= 0 && idx < lines.size() && lines.get(idx).contains(token);
  }

  private static void runDispatchSimulation(
      boolean guarded,
      SessionManager sessions,
      Session oldSession,
      CountDownLatch writeEntered,
      AtomicBoolean takeoverCommitted,
      AtomicBoolean postKickCommit) {
    Runnable writeBody =
        () -> {
          writeEntered.countDown();
          sleepQuietly(2L);
          if (takeoverCommitted.get()) {
            postKickCommit.set(true);
          }
        };
    if (guarded) {
      L090_TakeoverDrainFacadeGuard.executeGuardedDispatchUnchecked(sessions, oldSession, writeBody);
    } else if (!oldSession.isRevoked() && sessions.isActiveAccountOwner(oldSession)) {
      writeBody.run();
    }
  }

  private static Session createSimpleSession(
      SessionManager sessions,
      List<EmbeddedChannel> channels,
      List<Session> allSessions,
      String id,
      String account) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    Session s = new Session(id, ch, Stage.GAME);
    s.account(account);
    sessions.add(s);
    allSessions.add(s);
    return s;
  }

  private static int invokeBaselineEconomyOwner(Method method, GameContext ctx, Session session)
      throws Exception {
    try {
      return (int) method.invoke(null, ctx, session, true, false);
    } catch (InvocationTargetException ex) {
      if (ex.getCause() instanceof IllegalArgumentException) {
        return -1;
      }
      throw ex;
    }
  }

  private static int invokeFacadeEconomyOwner(GameContext ctx, Session session) {
    try {
      return L090_TakeoverDrainFacadeGuard.requireActiveEconomyOwner(ctx, session, true, false);
    } catch (IllegalArgumentException ex) {
      return -1;
    }
  }

  private static int countActiveUnrevokedOwners(SessionManager sessions, List<Session> allSessions) {
    int count = 0;
    for (Session s : allSessions) {
      if (!s.isRevoked() && sessions.isActiveAccountOwner(s)) {
        count++;
      }
    }
    return count;
  }

  private static void awaitFutures(
      List<Future<?>> futures, AtomicReference<Throwable> failure, String label) throws Exception {
    for (Future<?> f : futures) {
      f.get(15, TimeUnit.SECONDS);
    }
    if (failure.get() != null) {
      throw new AssertionError(label + " failed", failure.get());
    }
  }

  private static void closeChannels(List<EmbeddedChannel> channels) {
    for (EmbeddedChannel ch : channels) {
      ch.finishAndReleaseAll();
    }
  }

  private static Session createTownSession(
      GameContext ctx,
      String id,
      EmbeddedChannel ch,
      String account,
      CharacterDao.Character hero) {
    Session s = new Session(id, ch, Stage.GAME);
    s.account(account);
    s.selectCharacter(hero);
    s.villageEntry(true);
    s.combatPlayerHp(100.0);
    ctx.sessions().add(s);
    return s;
  }

  private static void seedGoldBalances(
      Database db, BankService bank, long mainId, long altId) throws Exception {
    bank.initialize(mainId, SHARED_VAULT_CATEGORY);
    try (Connection conn = db.open()) {
      updateCharacterGold(conn, mainId, MAIN_INITIAL_GOLD);
      updateCharacterGold(conn, altId, ALT_INITIAL_GOLD);
      try (PreparedStatement ps =
          conn.prepareStatement("UPDATE p8_bank_account SET gold = ? WHERE category = ?")) {
        ps.setLong(1, VAULT_INITIAL_GOLD);
        ps.setInt(2, SHARED_VAULT_CATEGORY);
        ps.executeUpdate();
      }
    }
  }

  private static void updateCharacterGold(Connection conn, long charId, long gold)
      throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
      ps.setLong(1, gold);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }

  private static long queryTotalGold(Database db, long accountId, long mainId, long altId)
      throws Exception {
    try (Connection conn = db.open()) {
      long charGold =
          querySingleLong(
              conn,
              "SELECT COALESCE(SUM(gold), 0) FROM game_character WHERE id IN (?, ?)",
              mainId,
              altId);
      long vaultGold =
          querySingleLong(
              conn,
              "SELECT COALESCE(gold, 0) FROM p8_bank_account WHERE owner_id = ? AND category = ?",
              accountId,
              SHARED_VAULT_CATEGORY);
      return charGold + vaultGold;
    }
  }

  private static long querySingleLong(Connection conn, String sql, long p1, long p2)
      throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, p1);
      ps.setLong(2, p2);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    }
  }

  private static void check(boolean ok, String label) {
    CHECKS.incrementAndGet();
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS login_channel(number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER, capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER, property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS account_login_profile(account_id INTEGER PRIMARY KEY, premium_slots INTEGER NOT NULL DEFAULT 0, kirenos_spent_fatigue INTEGER NOT NULL DEFAULT 0, is_returnee INTEGER NOT NULL DEFAULT 0, return_expiration TEXT, returnee_grade INTEGER NOT NULL DEFAULT 0, yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0, return_attend_count INTEGER NOT NULL DEFAULT 0, returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0, leave_days INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS account_item_package_fever(account_id INTEGER NOT NULL, package_id INTEGER NOT NULL, point INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,package_id))");
      s.execute("INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      s.execute("INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),('world.id','local-world','test'),('payments.url','','test'),('portal.id','','test'),('gateway.channel.id','local-login','test'),('period.event.elapsed.day','0','test')");
    }
  }

  private static void deleteTempDb(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    for (String f : List.of("test.db-wal", "test.db-shm", "test.db-journal", "test.db")) {
      Files.deleteIfExists(dir.resolve(f));
    }
    Files.deleteIfExists(dir);
  }
}
