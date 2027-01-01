// 【模块职责】适配 R4 Session.selectCharacter 撤销抛错契约的 32 线程选角后窗与角色生命周期竞态回归单测。
// 【上游入口与下游输出】独立命令行回归入口，验证无保护选后窗与创删并发泄漏，以及 L090_RoleLifecycleFacadeGuard 200 轮零泄漏。
// 【线程模型与不变量】32 线程 CyclicBarrier 同步发令，测试结束清理线程池、P12 批写引擎与临时 SQLite 目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L090_RoleLifecycleFacadeGuard 或选角门面后运行本类 main 核对全项归零。
package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.concurrent.locks.LockSupport;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.redteam.guards.L090_RoleLifecycleFacadeGuard;
import org.jfzr.redteam.guards.L090_RoleSelectionBarrierGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L090_RoleSelectionPostBindRaceTest {
  private static final int TOTAL_THREADS = 32;
  private static final int SWITCH_THREADS = TOTAL_THREADS - 1;
  private static final int BASELINE_PRE_BIND_ROUNDS = 30;
  private static final int BASELINE_POST_BIND_ROUNDS = 30;
  private static final int BASELINE_LIFECYCLE_ROUNDS = 20;
  private static final int GUARDED_ROUNDS = 200;
  private static final int GUARDED_LIFECYCLE_ROUNDS = 60;
  private static final int EXPECTED_BURST_FRAMES = 88;
  private static final String ACCOUNT = "L090_PostBindHero";
  private static final long ACCOUNT_ID = 9090L;
  private static final CharacterDao.Character HERO =
      new CharacterDao.Character(
          202L, ACCOUNT_ID, 0, "PostBindKnight", 1, 60, 0L, 1000L, 0L, new int[7], new int[7]);
  private static final CharacterDao.Character FOREIGN_HERO =
      new CharacterDao.Character(
          203L, ACCOUNT_ID + 77L, 1, "ForeignKnight", 1, 60, 0L, 1000L, 0L, new int[7], new int[7]);
  private static final EquipmentSnapshot SNAPSHOT =
      new EquipmentSnapshot(HERO.id(), List.of(), "rev-l090-postbind-1");

  private L090_RoleSelectionPostBindRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l090-postbind-race-test-");
    Path dbFile = tempDir.resolve("l090_postbind.db");
    Database db = new Database(dbFile.toString());
    ExecutorService pool = Executors.newFixedThreadPool(TOTAL_THREADS);
    try {
      BaselineMetrics baseline = runBaselineUnprotectedProbes(pool);
      check(
          baseline.postBindLeaks > 0,
          "无保护对照组应稳定复现 L174-L196 选后窗泄漏 > 0，实际=" + baseline.postBindLeaks);
      check(
          baseline.ghostEquipmentWatches > 0,
          "无保护对照组应稳定复现幽灵装备监听 > 0，实际=" + baseline.ghostEquipmentWatches);
      check(
          baseline.revokedBurstLeaks > 0,
          "无保护对照组应稳定复现撤销态突发帧泄漏 > 0，实际=" + baseline.revokedBurstLeaks);
      check(
          baseline.lifecycleLeaks > 0,
          "无保护对照组应稳定复现创删恢复/列表并发泄漏 > 0，实际=" + baseline.lifecycleLeaks);

      GuardedMetrics guarded = runGuardedPostBindStressProbe(pool, db);
      check(guarded.postBindLeaks == 0, "受保护组 200 轮 postBindLeaks 必须为 0，实际=" + guarded.postBindLeaks);
      check(
          guarded.ghostEquipmentWatches == 0,
          "受保护组 200 轮 ghostEquipmentWatches 必须为 0，实际=" + guarded.ghostEquipmentWatches);
      check(
          guarded.revokedBurstLeaks == 0,
          "受保护组 200 轮 revokedBurstLeaks 必须为 0，实际=" + guarded.revokedBurstLeaks);
      check(
          guarded.burstHeldLockViolations == 0,
          "突发帧必须在锁外发送，持锁违规次数=" + guarded.burstHeldLockViolations);
      check(
          guarded.uncaughtExceptions == 0,
          "受保护组不得出现未捕获异常，实际=" + guarded.uncaughtExceptions);

      int guardedLifecycleLeaks = runGuardedLifecycleStressProbe(pool, db);
      check(guardedLifecycleLeaks == 0, "4 入口角色生命周期并发互斥泄漏必须为 0，实际=" + guardedLifecycleLeaks);

      verifyR4RevokedExceptionFastReject(db);
      verifyBurstFrameContractAndCircuitBreak();
      verifyNormalizationAndFallbackToggle(db);

      System.out.printf(
          "[PASS] L090_RoleSelectionPostBindRaceTest baselinePostBindLeaks=%d"
              + " baselineGhostWatches=%d baselineRevokedBursts=%d baselineLifecycleLeaks=%d"
              + " baselineR4SelectRejects=%d guardedRounds=%d postBindLeaks=%d"
              + " ghostEquipmentWatches=%d revokedBurstLeaks=%d guardedLifecycleLeaks=%d"
              + " uncaughtExceptions=%d%n",
          baseline.postBindLeaks,
          baseline.ghostEquipmentWatches,
          baseline.revokedBurstLeaks,
          baseline.lifecycleLeaks,
          baseline.r4SelectRejects,
          GUARDED_ROUNDS,
          guarded.postBindLeaks,
          guarded.ghostEquipmentWatches,
          guarded.revokedBurstLeaks,
          guardedLifecycleLeaks,
          guarded.uncaughtExceptions);
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteRecursively(tempDir);
    }
  }

  private static BaselineMetrics runBaselineUnprotectedProbes(ExecutorService pool)
      throws Exception {
    AtomicInteger r4SelectRejects = new AtomicInteger();
    AtomicInteger postBindLeaks = new AtomicInteger();
    AtomicInteger ghostWatches = new AtomicInteger();
    AtomicInteger revokedBursts = new AtomicInteger();
    AtomicInteger lifecycleLeaks = new AtomicInteger();

    runBaselinePreBindR4AdaptationProbe(pool, r4SelectRejects, postBindLeaks);
    runBaselinePostBindWindowProbe(pool, postBindLeaks, ghostWatches, revokedBursts);
    runBaselineLifecycleWindowProbe(pool, lifecycleLeaks);

    return new BaselineMetrics(
        postBindLeaks.get(),
        ghostWatches.get(),
        revokedBursts.get(),
        lifecycleLeaks.get(),
        r4SelectRejects.get());
  }

  /** 验证适配 R4 契约：selectCharacter 在撤销态抛出 IllegalStateException 时被受控捕获而非崩溃。 */
  private static void runBaselinePreBindR4AdaptationProbe(
      ExecutorService pool, AtomicInteger r4SelectRejects, AtomicInteger postBindLeaks)
      throws Exception {
    for (int round = 0; round < BASELINE_PRE_BIND_ROUNDS; round++) {
      SessionManager sessions = new SessionManager();
      Session oldSession = createOwnedSession(sessions, "base-pre-" + round);
      CyclicBarrier barrier = new CyclicBarrier(TOTAL_THREADS);

      Future<?> selectFuture =
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                if (oldSession.isRevoked() || !sessions.isActiveAccountOwner(oldSession)) {
                  return;
                }
                LockSupport.parkNanos(50_000L);
                try {
                  oldSession.selectCharacter(HERO);
                } catch (IllegalStateException ex) {
                  if (L090_RoleLifecycleFacadeGuard.isRevokedSelectException(oldSession, ex)) {
                    r4SelectRejects.incrementAndGet();
                    return;
                  }
                  throw ex;
                }
                if (oldSession.isRevoked() || !sessions.isActiveAccountOwner(oldSession)) {
                  postBindLeaks.incrementAndGet();
                }
              });
      Future<?>[] switchFutures =
          submitUnprotectedSwitches(pool, sessions, barrier, null, "base-pre-sw-" + round);
      awaitAll(selectFuture, switchFutures);
    }
  }

  /** 专门打靶 RoleSelection.onSelectPlayer L174 selectCharacter 之后至 L196 突发帧之间的无锁选后窗口。 */
  private static void runBaselinePostBindWindowProbe(
      ExecutorService pool,
      AtomicInteger postBindLeaks,
      AtomicInteger ghostWatches,
      AtomicInteger revokedBursts)
      throws Exception {
    for (int round = 0; round < BASELINE_POST_BIND_ROUNDS; round++) {
      SessionManager sessions = new SessionManager();
      Session oldSession = createOwnedSession(sessions, "base-post-" + round);
      CyclicBarrier barrier = new CyclicBarrier(TOTAL_THREADS);
      CountDownLatch postSelectGate = new CountDownLatch(1);

      Future<?> selectFuture =
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                if (oldSession.isRevoked() || !sessions.isActiveAccountOwner(oldSession)) {
                  postSelectGate.countDown();
                  return;
                }
                oldSession.selectCharacter(HERO);
                postSelectGate.countDown();
                // 模拟 L176-L180 ensureInitialSkills + equipment().snapshot() 耗时窗口
                LockSupport.parkNanos(80_000L);
                oldSession.equipmentSnapshot(SNAPSHOT);
                oldSession.equipmentWatchStarted(true);
                if (oldSession.isRevoked() || !sessions.isActiveAccountOwner(oldSession)) {
                  postBindLeaks.incrementAndGet();
                  if (oldSession.equipmentWatchStarted()) {
                    ghostWatches.incrementAndGet();
                  }
                }
                for (int index = L090_RoleLifecycleFacadeGuard.BURST_FRAME_START;
                    index <= L090_RoleLifecycleFacadeGuard.BURST_FRAME_END;
                    index++) {
                  if (index == L090_RoleLifecycleFacadeGuard.BURST_FRAME_SKIP) {
                    continue;
                  }
                  if (oldSession.isRevoked() || !sessions.isActiveAccountOwner(oldSession)) {
                    revokedBursts.incrementAndGet();
                    break;
                  }
                }
              });
      Future<?>[] switchFutures =
          submitUnprotectedSwitches(
              pool, sessions, barrier, postSelectGate, "base-post-sw-" + round);
      awaitAll(selectFuture, switchFutures);
    }
  }

  /** 复现 CharacterLifecycle 创删恢复与 onListPlayers 无账号锁时的并发越权窗口。 */
  private static void runBaselineLifecycleWindowProbe(
      ExecutorService pool, AtomicInteger lifecycleLeaks) throws Exception {
    for (int round = 0; round < BASELINE_LIFECYCLE_ROUNDS; round++) {
      SessionManager sessions = new SessionManager();
      Session oldSession = createOwnedSession(sessions, "base-life-" + round);
      CyclicBarrier barrier = new CyclicBarrier(TOTAL_THREADS);

      Future<?> lifecycleFuture =
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                if (oldSession.isRevoked() || !sessions.isActiveAccountOwner(oldSession)) {
                  return;
                }
                LockSupport.parkNanos(60_000L);
                if (oldSession.isRevoked() || !sessions.isActiveAccountOwner(oldSession)) {
                  lifecycleLeaks.incrementAndGet();
                }
              });
      Future<?>[] switchFutures =
          submitUnprotectedSwitches(pool, sessions, barrier, null, "base-life-sw-" + round);
      awaitAll(lifecycleFuture, switchFutures);
    }
  }

  private static GuardedMetrics runGuardedPostBindStressProbe(ExecutorService pool, Database db)
      throws Exception {
    AtomicInteger postBindLeaks = new AtomicInteger();
    AtomicInteger ghostWatches = new AtomicInteger();
    AtomicInteger revokedBursts = new AtomicInteger();
    AtomicInteger burstLockViolations = new AtomicInteger();
    AtomicInteger uncaughtExceptions = new AtomicInteger();

    for (int round = 0; round < GUARDED_ROUNDS; round++) {
      SessionManager sessions = new SessionManager();
      Session oldSession = createOwnedSession(sessions, "guard-post-" + round);
      CyclicBarrier barrier = new CyclicBarrier(TOTAL_THREADS);

      Future<?> selectFuture =
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                try {
                  L090_RoleLifecycleFacadeGuard.executeSelectPlayer(
                      sessions,
                      db,
                      oldSession,
                      () ->
                          runGuardedPostBindBody(
                              sessions, oldSession, postBindLeaks, ghostWatches),
                      () ->
                          runGuardedBurstBody(
                              sessions, oldSession, burstLockViolations, revokedBursts));
                } catch (Throwable failure) {
                  uncaughtExceptions.incrementAndGet();
                }
              });
      Future<?>[] switchFutures =
          submitGuardedSwitches(pool, sessions, db, barrier, "guard-sw-" + round);
      awaitAll(selectFuture, switchFutures);
    }

    return new GuardedMetrics(
        postBindLeaks.get(),
        ghostWatches.get(),
        revokedBursts.get(),
        burstLockViolations.get(),
        uncaughtExceptions.get());
  }

  private static void runGuardedPostBindBody(
      SessionManager sessions,
      Session oldSession,
      AtomicInteger postBindLeaks,
      AtomicInteger ghostWatches) {
    if (oldSession.isRevoked() || !sessions.isActiveAccountOwner(oldSession)) {
      postBindLeaks.incrementAndGet();
    }
    oldSession.selectCharacter(HERO);
    LockSupport.parkNanos(10_000L);
    oldSession.equipmentSnapshot(SNAPSHOT);
    oldSession.equipmentWatchStarted(true);
    if (oldSession.isRevoked() || !sessions.isActiveAccountOwner(oldSession)) {
      postBindLeaks.incrementAndGet();
      if (oldSession.equipmentWatchStarted()) {
        ghostWatches.incrementAndGet();
      }
    }
  }

  private static void runGuardedBurstBody(
      SessionManager sessions,
      Session oldSession,
      AtomicInteger burstLockViolations,
      AtomicInteger revokedBursts) {
    if (L090_RoleSelectionBarrierGuard.accountLock(ACCOUNT).isHeldByCurrentThread()) {
      burstLockViolations.incrementAndGet();
    }
    L090_RoleLifecycleFacadeGuard.emitSelectedRoleBurstGuarded(
        sessions,
        oldSession,
        frameIndex -> {
          if (oldSession.isRevoked()) {
            revokedBursts.incrementAndGet();
          }
        });
    L090_RoleLifecycleFacadeGuard.runBurstSegment(
        sessions,
        oldSession,
        () -> {
          if (oldSession.isRevoked()) {
            revokedBursts.incrementAndGet();
          }
        });
  }

  private static int runGuardedLifecycleStressProbe(ExecutorService pool, Database db)
      throws Exception {
    AtomicInteger leaks = new AtomicInteger();
    AtomicInteger uncaught = new AtomicInteger();

    for (int round = 0; round < GUARDED_LIFECYCLE_ROUNDS; round++) {
      SessionManager sessions = new SessionManager();
      Session oldSession = createOwnedSession(sessions, "guard-life-" + round);
      CyclicBarrier barrier = new CyclicBarrier(TOTAL_THREADS);
      int opKind = round % 4;

      Future<?> lifecycleFuture =
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                try {
                  invokeLifecycleFacade(opKind, sessions, db, oldSession, leaks);
                } catch (Throwable failure) {
                  uncaught.incrementAndGet();
                }
              });
      Future<?>[] switchFutures =
          submitGuardedSwitches(pool, sessions, db, barrier, "guard-life-sw-" + round);
      awaitAll(lifecycleFuture, switchFutures);
    }
    check(uncaught.get() == 0, "生命周期门面并发压测未捕获异常必须为 0，实际=" + uncaught.get());
    return leaks.get();
  }

  private static void invokeLifecycleFacade(
      int opKind, SessionManager sessions, Database db, Session session, AtomicInteger leaks) {
    Runnable body =
        () -> {
          LockSupport.parkNanos(10_000L);
          if (session.isRevoked() || !sessions.isActiveAccountOwner(session)) {
            leaks.incrementAndGet();
          }
        };
    switch (opKind) {
      case 0 -> L090_RoleLifecycleFacadeGuard.guardCreatePlayer(sessions, db, session, body);
      case 1 -> L090_RoleLifecycleFacadeGuard.guardDeletePlayer(sessions, db, session, body);
      case 2 -> L090_RoleLifecycleFacadeGuard.guardRestorePlayer(sessions, db, session, body);
      default -> L090_RoleLifecycleFacadeGuard.guardListPlayers(sessions, db, session, body);
    }
  }

  private static void verifyR4RevokedExceptionFastReject(Database db) {
    SessionManager sessions = new SessionManager();
    Session session = createOwnedSession(sessions, "r4-revoked-fast-reject");
    AtomicBoolean burstRan = new AtomicBoolean(false);

    boolean accepted =
        L090_RoleLifecycleFacadeGuard.executeSelectPlayer(
            sessions,
            db,
            session,
            () -> {
              // 模拟未接线外部路径在 selectCharacter 前异步撤销会话，触发 R4 抛错
              session.revoke();
              session.selectCharacter(HERO);
            },
            () -> burstRan.set(true));

    check(!accepted, "R4 selectCharacter 撤销抛错必须转为受控快拒返回 false");
    check(!burstRan.get(), "受控快拒后严禁执行 postLockBurst");
    check(!session.channel().isOpen(), "受控快拒后应关闭陈旧会话通道");

    Session mismatchSession = createOwnedSession(sessions, "r4-mismatch-rethrow");
    boolean rethrown = false;
    try {
      L090_RoleLifecycleFacadeGuard.executeSelectPlayer(
          sessions, db, mismatchSession, () -> mismatchSession.selectCharacter(FOREIGN_HERO), null);
    } catch (IllegalStateException ex) {
      rethrown = !L090_RoleLifecycleFacadeGuard.isRevokedSelectException(mismatchSession, ex);
    }
    check(rethrown, "非撤销态 IllegalStateException 不得被门面吞掉，必须原样上抛");
  }

  private static void verifyBurstFrameContractAndCircuitBreak() {
    SessionManager sessions = new SessionManager();
    Session active = createOwnedSession(sessions, "burst-contract-active");
    List<Integer> emitted = new ArrayList<>();
    int count =
        L090_RoleLifecycleFacadeGuard.emitSelectedRoleBurstGuarded(sessions, active, emitted::add);
    check(count == EXPECTED_BURST_FRAMES, "正常活跃会话突发帧数必须为 88，实际=" + count);
    check(emitted.get(0) == 59 && emitted.get(emitted.size() - 1) == 147, "突发帧起止序号必须为 59..147");
    check(!emitted.contains(146), "突发帧序号必须跳过 146");

    AtomicInteger postRevokeFrames = new AtomicInteger();
    int interrupted =
        L090_RoleLifecycleFacadeGuard.emitSelectedRoleBurstGuarded(
            sessions,
            active,
            idx -> {
              if (active.isRevoked()) {
                postRevokeFrames.incrementAndGet();
              }
              if (idx == 70) {
                active.revoke();
              }
            });
    check(interrupted < EXPECTED_BURST_FRAMES, "突发帧中途撤销必须立即熔断，实际发送=" + interrupted);
    check(postRevokeFrames.get() == 0, "撤销后不得继续下发任何突发帧，实际=" + postRevokeFrames.get());
    check(!active.channel().isOpen(), "突发帧熔断后应关闭陈旧通道");

    AtomicBoolean segmentRan = new AtomicBoolean(false);
    boolean segOk =
        L090_RoleLifecycleFacadeGuard.runBurstSegment(sessions, active, () -> segmentRan.set(true));
    check(!segOk && !segmentRan.get(), "撤销态会话不得执行后续突发分段");
  }

  private static void verifyNormalizationAndFallbackToggle(Database db) {
    String keyA = L090_RoleLifecycleFacadeGuard.normalizeAccountKey("  L090_PostBind ");
    String keyB = L090_RoleLifecycleFacadeGuard.normalizeAccountKey("l090_postbind");
    check(keyA.equals(keyB) && "l090_postbind".equals(keyA), "归一化账号键必须一致");

    String previous = System.getProperty(L090_RoleSelectionBarrierGuard.ENABLED_PROPERTY);
    try {
      System.setProperty(L090_RoleSelectionBarrierGuard.ENABLED_PROPERTY, "false");
      check(!L090_RoleLifecycleFacadeGuard.isEnabled(), "降级开关关闭时门面 isEnabled 应为 false");
      SessionManager sessions = new SessionManager();
      Session revoked = new Session("fallback-facade", new EmbeddedChannel(), Stage.GAME);
      revoked.account(ACCOUNT);
      revoked.revoke();
      AtomicBoolean ran = new AtomicBoolean(false);
      boolean executed =
          L090_RoleLifecycleFacadeGuard.executeSelectPlayer(
              sessions, db, revoked, () -> ran.set(true), null);
      check(executed && ran.get(), "降级开关关闭时门面应直通执行");
    } finally {
      if (previous == null) {
        System.clearProperty(L090_RoleSelectionBarrierGuard.ENABLED_PROPERTY);
      } else {
        System.setProperty(L090_RoleSelectionBarrierGuard.ENABLED_PROPERTY, previous);
      }
    }
  }

  private static Future<?>[] submitUnprotectedSwitches(
      ExecutorService pool,
      SessionManager sessions,
      CyclicBarrier barrier,
      CountDownLatch postSelectGate,
      String prefix) {
    Future<?>[] futures = new Future<?>[SWITCH_THREADS];
    for (int i = 0; i < SWITCH_THREADS; i++) {
      final int idx = i;
      futures[i] =
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                if (postSelectGate != null) {
                  awaitQuietly(postSelectGate);
                }
                Session incoming = new Session(prefix + "-" + idx, new EmbeddedChannel(), Stage.GAME);
                incoming.account(ACCOUNT);
                incoming.accountId(ACCOUNT_ID);
                sessions.add(incoming);
                Session displaced = sessions.claimAccountOwnership(incoming);
                if (displaced != null && displaced != incoming) {
                  displaced.revoke();
                }
              });
    }
    return futures;
  }

  private static Future<?>[] submitGuardedSwitches(
      ExecutorService pool,
      SessionManager sessions,
      Database db,
      CyclicBarrier barrier,
      String prefix) {
    Future<?>[] futures = new Future<?>[SWITCH_THREADS];
    for (int i = 0; i < SWITCH_THREADS; i++) {
      final int idx = i;
      futures[i] =
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                Session incoming = new Session(prefix + "-" + idx, new EmbeddedChannel(), Stage.GAME);
                incoming.account(ACCOUNT);
                incoming.accountId(ACCOUNT_ID);
                L090_RoleLifecycleFacadeGuard.executeAccountHandoff(
                    sessions,
                    db,
                    incoming,
                    () -> {
                      sessions.add(incoming);
                      Session displaced = sessions.claimAccountOwnership(incoming);
                      if (displaced != null && displaced != incoming) {
                        displaced.revoke();
                      }
                    });
              });
    }
    return futures;
  }

  private static Session createOwnedSession(SessionManager sessions, String id) {
    Session session = new Session(id, new EmbeddedChannel(), Stage.GAME);
    session.account(ACCOUNT);
    session.accountId(ACCOUNT_ID);
    sessions.add(session);
    sessions.claimAccountOwnership(session);
    return session;
  }

  private static void awaitAll(Future<?> primary, Future<?>[] others) throws Exception {
    primary.get(10, TimeUnit.SECONDS);
    for (Future<?> future : others) {
      future.get(10, TimeUnit.SECONDS);
    }
  }

  private static void awaitQuietly(CyclicBarrier barrier) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
    } catch (Exception failure) {
      throw new IllegalStateException("barrier synchronization failed", failure);
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("post-select gate timed out");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("post-select gate interrupted", interrupted);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }

  private record BaselineMetrics(
      int postBindLeaks,
      int ghostEquipmentWatches,
      int revokedBurstLeaks,
      int lifecycleLeaks,
      int r4SelectRejects) {}

  private record GuardedMetrics(
      int postBindLeaks,
      int ghostEquipmentWatches,
      int revokedBurstLeaks,
      int burstHeldLockViolations,
      int uncaughtExceptions) {}
}
