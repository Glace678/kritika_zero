// 【模块职责】复现顶号场景下的无锁 TOCTOU 竞态，并通过确定性屏障与 1000 轮并发压测验证 L053_SessionEvictionGuard。
// 【上游入口与下游输出】独立 main 入口测试；仅引用 Session、SessionManager 与 L053_SessionEvictionGuard，不修改存量代码与数据库。
// 【线程模型与不变量】无锁对照组须稳定复现旧会话踢后写入(>0)；防线组须保证同账号写互斥(<=1)、踢后旧会话放行严格为 0 且 5 秒内无死锁完成。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L053_SessionEvictionGuard 后必须重编译并运行本类验证零退化。
package org.jfzr.redteam.fuzz;

import io.netty.channel.EventLoop;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.redteam.guards.L053_SessionEvictionGuard;
import org.jfzr.redteam.guards.L053_SessionEvictionGuard.ClaimResult;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L053_SessionEvictionToctouRaceTest {
  private static final long TIMEOUT_MS = 5_000L;
  private static final int STRESS_ROUNDS = 1_000;

  private L053_SessionEvictionToctouRaceTest() {}

  public static void main(String[] args) throws Exception {
    int unlockedStaleWrites = runUnlockedToctouControl();
    check(unlockedStaleWrites > 0, "unlocked TOCTOU control must reproduce stale writes > 0");

    int guardedBarrierStaleWrites = runGuardedDeterministicBarrier();
    check(guardedBarrierStaleWrites == 0, "guarded deterministic barrier must allow 0 stale writes");

    int guardedRoleSelectStaleWrites = runGuardedRoleSelectionBarrier();
    check(guardedRoleSelectStaleWrites == 0, "guarded RoleSelection barrier must allow 0 stale writes");

    runCrossEventLoopEvictionCheck();

    StressMetrics metrics = runConcurrentStressTest(STRESS_ROUNDS);
    check(metrics.maxConcurrentWriters <= 1, "max concurrent writers must be <= 1");
    check(metrics.staleWritesAfterEviction == 0, "stale writes after eviction must be 0");
    check(metrics.elapsedMs <= TIMEOUT_MS, "stress test must finish within 5000ms");

    System.out.println(
        "PASS L053_SessionEvictionToctouRaceTest"
            + " unlockedStaleWrites=" + unlockedStaleWrites
            + " guardedBarrierStaleWrites=" + guardedBarrierStaleWrites
            + " guardedRoleSelectStaleWrites=" + guardedRoleSelectStaleWrites
            + " stressRounds=" + STRESS_ROUNDS
            + " stressMaxConcurrentWriters=" + metrics.maxConcurrentWriters
            + " stressStaleWritesAfterEviction=" + metrics.staleWritesAfterEviction
            + " stressFinalEpoch=" + metrics.finalEpoch
            + " stressElapsedMs=" + metrics.elapsedMs);
  }

  private static int runUnlockedToctouControl() throws Exception {
    String account = "l053_toctou_unlocked";
    SessionManager sessions = new SessionManager();
    Session oldSession = newGameSession("old-unlocked", account, new EmbeddedChannel());
    Session newSession = newGameSession("new-unlocked", account, new EmbeddedChannel());
    sessions.claimAccountOwnership(oldSession);

    AtomicReference<String> sharedCharacterState = new AtomicReference<>("init");
    AtomicInteger staleWritesAfterEviction = new AtomicInteger(0);
    CountDownLatch oldPassedCheck = new CountDownLatch(1);
    CountDownLatch newEvictedAndWrote = new CountDownLatch(1);

    ExecutorService workers = Executors.newFixedThreadPool(2);
    try {
      Future<?> workerA =
          workers.submit(
              () -> {
                if (!oldSession.isRevoked() && sessions.isActiveAccountOwner(oldSession)) {
                  oldPassedCheck.countDown();
                  awaitLatch(newEvictedAndWrote);
                  sharedCharacterState.set("stale-old-write");
                  staleWritesAfterEviction.incrementAndGet();
                }
              });

      Future<?> workerB =
          workers.submit(
              () -> {
                awaitLatch(oldPassedCheck);
                Session displaced = sessions.claimAccountOwnership(newSession);
                if (displaced != null) {
                  displaced.revoke();
                }
                sharedCharacterState.set("new-owner-write");
                newEvictedAndWrote.countDown();
              });

      workerA.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
      workerB.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
    } finally {
      workers.shutdownNow();
    }

    check("stale-old-write".equals(sharedCharacterState.get()),
        "unlocked TOCTOU control should observe dirty overwrite by evicted old session");
    System.out.println(
        "[CONTROL-UNLOCKED] reproduced TOCTOU dirty write: staleWritesAfterEviction="
            + staleWritesAfterEviction.get()
            + " finalState=" + sharedCharacterState.get());
    return staleWritesAfterEviction.get();
  }

  private static int runGuardedDeterministicBarrier() throws Exception {
    String account = "l053_toctou_guarded";
    L053_SessionEvictionGuard guard = new L053_SessionEvictionGuard();
    Session oldSession = newGameSession("old-guarded", account, new EmbeddedChannel());
    Session newSession = newGameSession("new-guarded", account, new EmbeddedChannel());
    ClaimResult initial = guard.claimAndEvict(oldSession);
    check(initial.accepted() && initial.epoch() == 1L, "initial claim must succeed with epoch 1");

    AtomicInteger activeWriters = new AtomicInteger(0);
    AtomicInteger maxOverlap = new AtomicInteger(0);
    AtomicInteger staleWritesAfterEviction = new AtomicInteger(0);
    AtomicLong committedEpoch = new AtomicLong(initial.epoch());
    CountDownLatch oldInsideCritical = new CountDownLatch(1);
    CountDownLatch allowOldFinish = new CountDownLatch(1);

    ExecutorService workers = Executors.newFixedThreadPool(2);
    try {
      Future<Boolean> workerA =
          workers.submit(
              () ->
                  guard.runIfActiveOwner(
                      account,
                      oldSession,
                      () -> {
                        int concurrent = activeWriters.incrementAndGet();
                        maxOverlap.accumulateAndGet(concurrent, Math::max);
                        oldInsideCritical.countDown();
                        awaitLatch(allowOldFinish);
                        if (committedEpoch.get() > initial.epoch()) {
                          staleWritesAfterEviction.incrementAndGet();
                        }
                        activeWriters.decrementAndGet();
                      }));

      Future<ClaimResult> workerB =
          workers.submit(
              () -> {
                awaitLatch(oldInsideCritical);
                allowOldFinish.countDown();
                ClaimResult takeover = guard.claimAndEvict(newSession);
                committedEpoch.set(takeover.epoch());
                return takeover;
              });

      check(workerA.get(TIMEOUT_MS, TimeUnit.MILLISECONDS), "in-flight old write before takeover finishes cleanly");
      ClaimResult takeover = workerB.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
      check(takeover.accepted() && takeover.epoch() == 2L, "new session takeover must advance epoch to 2");
      check(oldSession.isRevoked(), "old session must be revoked after takeover");

      boolean postTakeoverOldAllowed =
          guard.runIfActiveOwner(
              account,
              oldSession,
              staleWritesAfterEviction::incrementAndGet);
      check(!postTakeoverOldAllowed, "old session must be rejected after takeover");
      check(maxOverlap.get() <= 1, "deterministic barrier must preserve mutual exclusion");
    } finally {
      workers.shutdownNow();
    }

    System.out.println(
        "[GUARDED-BARRIER] serialized takeover: maxOverlap="
            + maxOverlap.get()
            + " staleWritesAfterEviction=" + staleWritesAfterEviction.get());
    return staleWritesAfterEviction.get();
  }

  private static int runGuardedRoleSelectionBarrier() throws Exception {
    String account = "l053_role_select";
    L053_SessionEvictionGuard guard = new L053_SessionEvictionGuard();
    Session oldSession = newGameSession("old-role", account, new EmbeddedChannel());
    Session newSession = newGameSession("new-role", account, new EmbeddedChannel());
    guard.claimAndEvict(oldSession);

    AtomicInteger staleSelectCount = new AtomicInteger(0);
    CountDownLatch takeoverDone = new CountDownLatch(1);
    ExecutorService workers = Executors.newFixedThreadPool(2);
    try {
      Future<Boolean> staleSelect =
          workers.submit(
              () -> {
                awaitLatch(takeoverDone);
                return guard.runCharacterSelectIfOwner(
                    oldSession, staleSelectCount::incrementAndGet);
              });

      Future<ClaimResult> takeover =
          workers.submit(
              () -> {
                ClaimResult result = guard.claimAndEvict(newSession);
                takeoverDone.countDown();
                return result;
              });

      check(takeover.get(TIMEOUT_MS, TimeUnit.MILLISECONDS).accepted(), "role-select takeover accepted");
      check(!staleSelect.get(TIMEOUT_MS, TimeUnit.MILLISECONDS), "stale session character select must be blocked");
    } finally {
      workers.shutdownNow();
    }
    return staleSelectCount.get();
  }

  private static void runCrossEventLoopEvictionCheck() throws Exception {
    MultiThreadIoEventLoopGroup group =
        new MultiThreadIoEventLoopGroup(2, LocalIoHandler.newFactory());
    try {
      EventLoop oldLoop = group.next();
      EventLoop newLoop = group.next();
      LocalChannel oldChannel = new LocalChannel();
      LocalChannel newChannel = new LocalChannel();
      oldLoop.register(oldChannel).syncUninterruptibly();
      newLoop.register(newChannel).syncUninterruptibly();

      String account = "  L053_EventLoop_User  ";
      Session oldSession = newGameSession("old-el", account, oldChannel);
      Session newSession = newGameSession("new-el", "l053_eventloop_user", newChannel);

      L053_SessionEvictionGuard guard = new L053_SessionEvictionGuard();
      guard.claimAndEvict(oldSession);

      CountDownLatch cleanupRan = new CountDownLatch(1);
      AtomicReference<Boolean> ranOnOldLoop = new AtomicReference<>(false);
      AtomicInteger newSessionCleaned = new AtomicInteger(0);

      Future<ClaimResult> claimFuture =
          newLoop.submit(
              () ->
                  guard.claimAndEvict(
                      newSession,
                      evicted -> {
                        if (evicted == newSession) {
                          newSessionCleaned.incrementAndGet();
                        }
                        ranOnOldLoop.set(oldLoop.inEventLoop());
                        cleanupRan.countDown();
                      }));

      ClaimResult result = claimFuture.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
      check(result.accepted(), "cross-EventLoop claim must succeed");
      check(cleanupRan.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "old session cleanup must execute");
      check(Boolean.TRUE.equals(ranOnOldLoop.get()), "eviction cleanup must run on old session EventLoop");
      check(newSessionCleaned.get() == 0, "eviction cleanup must never touch new session");
      check(guard.isCurrentOwner(account, newSession), "normalized account must point to new session");
      check(!newSession.isRevoked(), "new session must remain unrevoked");
      newChannel.close().syncUninterruptibly();
      System.out.println("[GUARDED-EVENTLOOP] old cleanup dispatched to old EventLoop without deadlock");
    } finally {
      group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private record StressMetrics(
      int maxConcurrentWriters, int staleWritesAfterEviction, long finalEpoch, long elapsedMs) {}

  private static StressMetrics runConcurrentStressTest(int rounds) throws Exception {
    String account = "l053_stress_account";
    L053_SessionEvictionGuard guard = new L053_SessionEvictionGuard();
    AtomicInteger activeWriters = new AtomicInteger(0);
    AtomicInteger maxConcurrentWriters = new AtomicInteger(0);
    AtomicInteger staleWritesAfterEviction = new AtomicInteger(0);
    AtomicLong latestConfirmedEpoch = new AtomicLong(0L);

    Session current = newGameSession("stress-0", account, new EmbeddedChannel());
    ClaimResult seed = guard.claimAndEvict(current);
    latestConfirmedEpoch.set(seed.epoch());

    ExecutorService workers = Executors.newFixedThreadPool(2);
    long startedNanos = System.nanoTime();
    try {
      for (int round = 1; round <= rounds; round++) {
        current =
            runSingleStressRound(
                account,
                guard,
                workers,
                round,
                current,
                activeWriters,
                maxConcurrentWriters,
                staleWritesAfterEviction,
                latestConfirmedEpoch);
      }
    } finally {
      workers.shutdownNow();
    }

    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    return new StressMetrics(
        maxConcurrentWriters.get(),
        staleWritesAfterEviction.get(),
        latestConfirmedEpoch.get(),
        elapsedMs);
  }

  private static Session runSingleStressRound(
      String account,
      L053_SessionEvictionGuard guard,
      ExecutorService workers,
      int round,
      Session previous,
      AtomicInteger activeWriters,
      AtomicInteger maxConcurrentWriters,
      AtomicInteger staleWritesAfterEviction,
      AtomicLong latestConfirmedEpoch)
      throws Exception {
    long previousEpoch = latestConfirmedEpoch.get();
    Session incoming = newGameSession("stress-" + round, account, new EmbeddedChannel());
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch takeoverConfirmed = new CountDownLatch(1);
    boolean burstAfterTakeover = (round & 1) == 0;

    Future<?> oldWriter =
        workers.submit(
            () -> {
              awaitLatch(startGate);
              if (burstAfterTakeover) {
                awaitLatch(takeoverConfirmed);
              } else if (ThreadLocalRandom.current().nextBoolean()) {
                Thread.yield();
              }
              guard.runIfActiveOwner(
                  account,
                  previous,
                  () -> {
                    int writers = activeWriters.incrementAndGet();
                    maxConcurrentWriters.accumulateAndGet(writers, Math::max);
                    if (latestConfirmedEpoch.get() > previousEpoch) {
                      staleWritesAfterEviction.incrementAndGet();
                    }
                    activeWriters.decrementAndGet();
                  });
            });

    Future<ClaimResult> newClaimer =
        workers.submit(
            () -> {
              awaitLatch(startGate);
              ClaimResult res = guard.claimAndEvict(incoming);
              latestConfirmedEpoch.set(res.epoch());
              takeoverConfirmed.countDown();
              return res;
            });

    startGate.countDown();
    ClaimResult claimed = newClaimer.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
    oldWriter.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);

    check(claimed.accepted(), "round " + round + " takeover must succeed");
    check(claimed.epoch() == previousEpoch + 1L, "epoch must increase monotonically");
    check(previous.isRevoked(), "previous session must be revoked at round " + round);
    boolean lateAttempt =
        guard.runIfActiveOwner(account, previous, staleWritesAfterEviction::incrementAndGet);
    check(!lateAttempt, "post-takeover packet from previous session must be rejected");
    return incoming;
  }

  private static Session newGameSession(String id, String account, io.netty.channel.Channel channel) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(account);
    return session;
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      if (!latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
        throw new IllegalStateException("timed out waiting for concurrency barrier");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted waiting for concurrency barrier", interrupted);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L053 assertion failed: " + message);
    }
  }
}
