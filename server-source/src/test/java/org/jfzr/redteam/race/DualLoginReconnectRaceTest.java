// 【模块职责】32 线程实弹回归验证 L090 顶号在途写竞态、EconomySession 撤销放行及跨主号/小号/共享金库金币守恒。
// 【上游入口与下游输出】在隔离临时 SQLite 库中同时复现基线漏洞与 L090_InflightWriteDrainGuard 接入后的 0 违例通过。
// 【线程模型与不变量】32 线程 CyclicBarrier × 200 轮压测，校验 inflightPostKickCommits==0、economyRevokedAccepts==0、maxActiveSessions<=1、goldConservationErrors==0。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅操作临时库与 EmbeddedChannel，不触碰真实存档；修改 L090 守卫或会话所有权逻辑后复跑本类 main。
package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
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
import org.jfzr.redteam.guards.L090_InflightWriteDrainGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class DualLoginReconnectRaceTest {
  private static final int STORM_THREADS = 32;
  private static final int STORM_ROUNDS = 200;
  private static final int SHARED_VAULT_CATEGORY = 1;
  private static final long MAIN_INITIAL_GOLD = 100_000L;
  private static final long ALT_INITIAL_GOLD = 50_000L;
  private static final long VAULT_INITIAL_GOLD = 50_000L;
  private static final long EXPECTED_TOTAL_GOLD =
      MAIN_INITIAL_GOLD + ALT_INITIAL_GOLD + VAULT_INITIAL_GOLD;

  private static final AtomicInteger CHECKS = new AtomicInteger();

  private DualLoginReconnectRaceTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    System.setProperty(L090_InflightWriteDrainGuard.ENABLED_PROPERTY, "true");
    Path dir = Files.createTempDirectory("l090-dual-login-race-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempDb(db);
      ctx = constructContext(config, db);
      runAllScenarios(ctx);
      System.out.println("PASS DualLoginReconnectRaceTest checks=" + CHECKS.get());
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDb(dir);
    }
  }

  private static void runAllScenarios(GameContext ctx) throws Exception {
    Scenario1Metrics s1Baseline = runScenario1(false, 40);
    Scenario1Metrics s1Guarded = runScenario1(true, STORM_ROUNDS);
    check(
        s1Baseline.inflightPostKickCommits > 0,
        "Scenario 1 baseline must reproduce post-kick in-flight commit race");
    check(
        s1Guarded.inflightPostKickCommits == 0,
        "Scenario 1 guarded inflightPostKickCommits must be 0, got "
            + s1Guarded.inflightPostKickCommits);
    check(
        s1Guarded.maxActiveSessions <= 1,
        "Scenario 1 guarded maxActiveSessions must be <= 1, got " + s1Guarded.maxActiveSessions);
    check(
        L090_InflightWriteDrainGuard.trackedBarrierCount() == 0,
        "Scenario 1 barrier map must reclaim all entries after completion");

    Scenario1bMetrics s1b = runScenario1b(ctx);
    check(
        s1b.baselineRevokedAccepts > 0,
        "Scenario 1b baseline EconomySession.owner must reproduce revoked-session accept");
    check(
        s1b.guardedRevokedAccepts == 0,
        "Scenario 1b guarded economyRevokedAccepts must be 0, got " + s1b.guardedRevokedAccepts);

    Scenario5Metrics s5 = runScenario5GoldConservation(ctx);
    check(
        s5.goldConservationErrors == 0,
        "Scenario 5 goldConservationErrors must be 0, got " + s5.goldConservationErrors);
    check(
        s5.maxActiveSessions <= 1,
        "Scenario 5 maxActiveSessions must be <= 1, got " + s5.maxActiveSessions);
    check(
        s5.successfulTransfers > 0,
        "Scenario 5 must execute real vault transfers, got " + s5.successfulTransfers);

    testDeadlockReentrancyGuard();
    testTimeoutAuditFallback();
    testKillSwitchDowngrade();

    System.out.printf(
        "L090_METRICS baselineInflightPostKickCommits=%d inflightPostKickCommits=%d "
            + "baselineEconomyRevokedAccepts=%d economyRevokedAccepts=%d "
            + "maxActiveSessions=%d goldConservationErrors=%d vaultTransfers=%d%n",
        s1Baseline.inflightPostKickCommits,
        s1Guarded.inflightPostKickCommits,
        s1b.baselineRevokedAccepts,
        s1b.guardedRevokedAccepts,
        Math.max(s1Guarded.maxActiveSessions, s5.maxActiveSessions),
        s5.goldConservationErrors,
        s5.successfulTransfers);
  }

  private record Scenario1Metrics(int inflightPostKickCommits, int maxActiveSessions) {}

  private static Scenario1Metrics runScenario1(boolean guarded, int rounds) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(STORM_THREADS);
    int postKickCommits = 0;
    int maxActive = 0;
    try {
      for (int round = 0; round < rounds; round++) {
        Scenario1RoundResult res = runScenario1Round(pool, guarded, round);
        postKickCommits += res.postKickCommit ? 1 : 0;
        maxActive = Math.max(maxActive, res.maxActiveSessions);
      }
      return new Scenario1Metrics(postKickCommits, maxActive);
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private record Scenario1RoundResult(boolean postKickCommit, int maxActiveSessions) {}

  private static Scenario1RoundResult runScenario1Round(
      ExecutorService pool, boolean guarded, int round) throws Exception {
    String account = (guarded ? "s1_guard_" : "s1_base_") + round;
    SessionManager sessions = new SessionManager();
    Object accountLock = new Object();
    List<EmbeddedChannel> channels = new ArrayList<>(STORM_THREADS);
    List<Session> allSessions = new ArrayList<>(STORM_THREADS);

    EmbeddedChannel chOld = new EmbeddedChannel();
    channels.add(chOld);
    Session oldSession = new Session("old-" + round, chOld, Stage.GAME);
    oldSession.account(account);
    sessions.add(oldSession);
    sessions.claimAccountOwnership(oldSession);
    allSessions.add(oldSession);

    for (int i = 1; i < STORM_THREADS; i++) {
      EmbeddedChannel ch = new EmbeddedChannel();
      channels.add(ch);
      Session candidate = new Session("new-" + round + "-" + i, ch, Stage.GAME);
      candidate.account(account);
      sessions.add(candidate);
      allSessions.add(candidate);
    }

    AtomicBoolean takeoverCommitted = new AtomicBoolean(false);
    AtomicBoolean postKickCommit = new AtomicBoolean(false);
    AtomicInteger maxActive = new AtomicInteger(1);
    CountDownLatch writeEntered = new CountDownLatch(1);
    CyclicBarrier takeoverBarrier = new CyclicBarrier(STORM_THREADS - 1);
    AtomicReference<Throwable> failure = new AtomicReference<>();

    Runnable writeTask =
        () -> {
          if (guarded) {
            L090_InflightWriteDrainGuard.withInflightReadLock(
                sessions,
                oldSession,
                () -> executeSimulatedInflightWrite(writeEntered, takeoverCommitted, postKickCommit));
            return;
          }
          if (!oldSession.isRevoked() && sessions.isActiveAccountOwner(oldSession)) {
            executeSimulatedInflightWrite(writeEntered, takeoverCommitted, postKickCommit);
          }
        };

    List<Future<?>> futures = new ArrayList<>(STORM_THREADS);
    futures.add(
        pool.submit(
            () -> {
              try {
                writeTask.run();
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
                  performTakeover(
                      guarded, sessions, accountLock, account, incoming, takeoverCommitted, maxActive, allSessions);
                } catch (Throwable ex) {
                  failure.compareAndSet(null, ex);
                }
              }));
    }

    try {
      for (Future<?> f : futures) {
        f.get(10, TimeUnit.SECONDS);
      }
      if (failure.get() != null) {
        throw new AssertionError("Scenario 1 round failed: " + round, failure.get());
      }
      return new Scenario1RoundResult(postKickCommit.get(), maxActive.get());
    } finally {
      for (EmbeddedChannel ch : channels) {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void executeSimulatedInflightWrite(
      CountDownLatch writeEntered,
      AtomicBoolean takeoverCommitted,
      AtomicBoolean postKickCommit) {
    writeEntered.countDown();
    sleepQuietly(guardedDelayMs());
    if (takeoverCommitted.get()) {
      postKickCommit.set(true);
    }
  }

  private static long guardedDelayMs() {
    return 2L;
  }

  private static void performTakeover(
      boolean guarded,
      SessionManager sessions,
      Object accountLock,
      String account,
      Session incoming,
      AtomicBoolean takeoverCommitted,
      AtomicInteger maxActive,
      List<Session> allSessions) {
    Runnable handoff =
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
            int aliveOwners = countActiveUnrevokedOwners(sessions, allSessions);
            maxActive.accumulateAndGet(aliveOwners, Math::max);
          }
        };
    if (guarded) {
      Session prev = sessions.activeAccountOwner(account);
      L090_InflightWriteDrainGuard.drainAndTakeover(sessions, account, prev, incoming, handoff);
    } else {
      handoff.run();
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

  private record Scenario1bMetrics(int baselineRevokedAccepts, int guardedRevokedAccepts) {}

  private static Scenario1bMetrics runScenario1b(GameContext ctx) throws Exception {
    String account = "s1b_econ_race";
    long accId = ctx.accounts().findOrCreate(account, "").id();
    CharacterDao.Character hero = ctx.characters().create(accId, 0, "EconHero", 1);
    int charId = Math.toIntExact(hero.id());

    Method economyOwnerMethod =
        Class.forName("org.jfzr.economy.EconomySession")
            .getDeclaredMethod("owner", GameContext.class, Session.class, boolean.class, boolean.class);
    economyOwnerMethod.setAccessible(true);

    int baselineAccepts = 0;
    int guardedAccepts = 0;
    for (int i = 0; i < 50; i++) {
      EmbeddedChannel ch1 = new EmbeddedChannel();
      EmbeddedChannel ch2 = new EmbeddedChannel();
      try {
        Session s1 = createTownSession(ctx, "econ-old-" + i, ch1, account, hero);
        Session s2 = createTownSession(ctx, "econ-new-" + i, ch2, account, hero);
        ctx.sessions().claimAccountOwnership(s1);
        // Simulate takeover: revoke s1 and hand ownership to s2 while s1 Netty channel stays active.
        s1.revoke();
        ctx.sessions().claimAccountOwnership(s2);
        check(ch1.isActive(), "s1 channel remains active during async close window");

        if (invokeBaselineEconomyOwner(economyOwnerMethod, ctx, s1) == charId) {
          baselineAccepts++;
        }
        if (invokeGuardedEconomyOwner(ctx, s1) == charId) {
          guardedAccepts++;
        }
        check(
            L090_InflightWriteDrainGuard.requireActiveEconomyOwner(ctx, s2, true, false) == charId,
            "active owner s2 must still pass requireActiveEconomyOwner");

        ctx.sessions().remove(s1);
        ctx.sessions().remove(s2);
      } finally {
        ch1.finishAndReleaseAll();
        ch2.finishAndReleaseAll();
      }
    }
    return new Scenario1bMetrics(baselineAccepts, guardedAccepts);
  }

  private static int invokeBaselineEconomyOwner(
      Method method, GameContext ctx, Session session) throws Exception {
    try {
      return (int) method.invoke(null, ctx, session, true, false);
    } catch (InvocationTargetException ex) {
      if (ex.getCause() instanceof IllegalArgumentException) {
        return -1;
      }
      throw ex;
    }
  }

  private static int invokeGuardedEconomyOwner(GameContext ctx, Session session) {
    try {
      return L090_InflightWriteDrainGuard.requireActiveEconomyOwner(ctx, session, true, false);
    } catch (IllegalArgumentException ex) {
      return -1;
    }
  }

  private record Scenario5Metrics(
      int goldConservationErrors, int maxActiveSessions, int successfulTransfers) {}

  private static Scenario5Metrics runScenario5GoldConservation(GameContext ctx) throws Exception {
    String account = "s5_vault_conserve";
    long accId = ctx.accounts().findOrCreate(account, "").id();
    CharacterDao.Character mainHero = ctx.characters().create(accId, 0, "MainVaultHero", 1);
    CharacterDao.Character altHero = ctx.characters().create(accId, 1, "AltVaultHero", 2);
    BankService bank = new BankService(ctx.database());
    seedGoldBalances(ctx.database(), bank, mainHero.id(), altHero.id());

    ExecutorService pool = Executors.newFixedThreadPool(STORM_THREADS);
    Object accountLock = new Object();
    AtomicInteger conservationErrors = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger(1);
    AtomicInteger transfers = new AtomicInteger();

    try {
      for (int round = 0; round < STORM_ROUNDS; round++) {
        runScenario5Round(
            ctx, bank, pool, accountLock, account, mainHero, altHero, round,
            conservationErrors, maxActive, transfers);
      }
      long finalTotal = queryTotalGold(ctx.database(), accId, mainHero.id(), altHero.id());
      if (finalTotal != EXPECTED_TOTAL_GOLD) {
        conservationErrors.incrementAndGet();
      }
      return new Scenario5Metrics(conservationErrors.get(), maxActive.get(), transfers.get());
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void runScenario5Round(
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
      Session s = createTownSession(ctx, "s5-" + round + "-" + i, ch, account, role);
      roundSessions.add(s);
    }
    Session initial = roundSessions.get(0);
    ctx.sessions().claimAccountOwnership(initial);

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
                    runGuardedSessionTakeover(ctx, accountLock, account, s, maxActive, roundSessions);
                  }
                } catch (Throwable ex) {
                  failure.compareAndSet(null, ex);
                }
              }));
    }

    try {
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
      if (failure.get() != null) {
        throw new AssertionError("Scenario 5 round failed: " + round, failure.get());
      }
      long total = queryTotalGold(ctx.database(), mainHero.accountId(), mainHero.id(), altHero.id());
      if (total != EXPECTED_TOTAL_GOLD) {
        conservationErrors.incrementAndGet();
      }
    } finally {
      for (Session s : roundSessions) {
        s.revoke();
        ctx.sessions().remove(s);
      }
      for (EmbeddedChannel ch : channels) {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void runGuardedVaultTransfer(
      GameContext ctx,
      BankService bank,
      Session session,
      int round,
      int workerIdx,
      AtomicInteger transfers) {
    L090_InflightWriteDrainGuard.withInflightReadLock(
        ctx.sessions(),
        session,
        () -> {
          try {
            int ownerCharId =
                L090_InflightWriteDrainGuard.requireActiveEconomyOwner(ctx, session, true, false);
            long amount = 100L + ((round + workerIdx) % 5) * 50L;
            boolean deposit = ((round + workerIdx) & 1) == 0;
            if (deposit) {
              bank.putGold(ownerCharId, SHARED_VAULT_CATEGORY, amount);
            } else {
              bank.takeGold(ownerCharId, SHARED_VAULT_CATEGORY, amount);
            }
            transfers.incrementAndGet();
          } catch (IllegalArgumentException expectedRejection) {
            // Expected when session is revoked before DB write or wallet/vault balance is insufficient.
          } catch (Exception ex) {
            throw new IllegalStateException("Vault transfer failed unexpectedly", ex);
          }
        });
  }

  private static void runGuardedSessionTakeover(
      GameContext ctx,
      Object accountLock,
      String account,
      Session incoming,
      AtomicInteger maxActive,
      List<Session> roundSessions) {
    Session prev = ctx.sessions().activeAccountOwner(account);
    L090_InflightWriteDrainGuard.drainAndTakeover(
        ctx.sessions(),
        account,
        prev,
        incoming,
        () -> {
          synchronized (accountLock) {
            if (incoming.isRevoked()) {
              return;
            }
            Session current = ctx.sessions().activeAccountOwner(account);
            if (current != null && current != incoming) {
              current.revoke();
              ctx.sessions().releaseAccountOwnership(current);
            }
            ctx.sessions().claimAccountOwnership(incoming);
            int alive = countActiveUnrevokedOwners(ctx.sessions(), roundSessions);
            maxActive.accumulateAndGet(alive, Math::max);
          }
        });
  }

  private static void testDeadlockReentrancyGuard() {
    SessionManager sessions = new SessionManager();
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session s = new Session("reentrant-1", ch, Stage.GAME);
      s.account("acct_deadlock_check");
      sessions.add(s);
      sessions.claimAccountOwnership(s);
      AtomicBoolean threw = new AtomicBoolean(false);
      L090_InflightWriteDrainGuard.withInflightReadLock(
          sessions,
          s,
          () -> {
            try {
              L090_InflightWriteDrainGuard.drainAndTakeover(
                  sessions, "acct_deadlock_check", s, s, () -> {});
            } catch (IllegalStateException expected) {
              threw.set(true);
            }
          });
      check(threw.get(), "Re-entering drainAndTakeover under readLock must throw IllegalStateException");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testTimeoutAuditFallback() throws Exception {
    SessionManager sessions = new SessionManager();
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    ExecutorService single = Executors.newSingleThreadExecutor();
    try {
      Session s1 = new Session("slow-1", ch1, Stage.GAME);
      s1.account("acct_timeout_check");
      sessions.add(s1);
      sessions.claimAccountOwnership(s1);
      Session s2 = new Session("fast-2", ch2, Stage.GAME);
      s2.account("acct_timeout_check");
      sessions.add(s2);

      CountDownLatch entered = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      long alertsBefore = L090_InflightWriteDrainGuard.drainTimeoutAlerts();
      Future<?> holder =
          single.submit(
              () ->
                  L090_InflightWriteDrainGuard.withInflightReadLock(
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
      check(entered.await(2, TimeUnit.SECONDS), "slow reader entered readLock");
      AtomicBoolean handoffRan = new AtomicBoolean(false);
      boolean drained =
          L090_InflightWriteDrainGuard.drainAndTakeover(
              sessions, "acct_timeout_check", s1, s2, 30L, () -> handoffRan.set(true));
      release.countDown();
      holder.get(5, TimeUnit.SECONDS);
      check(!drained, "drainAndTakeover must return false on timeout");
      check(handoffRan.get(), "handoffAction must still run on timeout fallback");
      check(
          L090_InflightWriteDrainGuard.drainTimeoutAlerts() == alertsBefore + 1,
          "timeout must increment drainTimeoutAlerts");
    } finally {
      single.shutdownNow();
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testKillSwitchDowngrade() {
    SessionManager sessions = new SessionManager();
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session revoked = new Session("ks-1", ch, Stage.GAME);
      revoked.account("acct_kill_switch");
      revoked.revoke();
      System.setProperty(L090_InflightWriteDrainGuard.ENABLED_PROPERTY, "false");
      AtomicBoolean ran = new AtomicBoolean(false);
      boolean executed =
          L090_InflightWriteDrainGuard.withInflightReadLock(sessions, revoked, () -> ran.set(true));
      L090_InflightWriteDrainGuard.assertNotRevokedOwner(sessions, revoked);
      check(executed && ran.get(), "kill-switch=false must bypass drain guard cleanly");
    } finally {
      System.setProperty(L090_InflightWriteDrainGuard.ENABLED_PROPERTY, "true");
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
          conn.prepareStatement(
              "UPDATE p8_bank_account SET gold = ? WHERE category = ?")) {
        ps.setLong(1, VAULT_INITIAL_GOLD);
        ps.setInt(2, SHARED_VAULT_CATEGORY);
        ps.executeUpdate();
      }
    }
  }

  private static void updateCharacterGold(Connection conn, long charId, long gold) throws Exception {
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
      long charGold = querySingleLong(
          conn,
          "SELECT COALESCE(SUM(gold), 0) FROM game_character WHERE id IN (?, ?)",
          mainId,
          altId);
      long vaultGold = querySingleLong(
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
