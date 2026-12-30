// 【模块职责】32 线程 CyclicBarrier 压测验证选角 TOCTOU 竞态复现与 L090 互斥栅栏零泄漏防线。
// 【上游入口与下游输出】独立命令行回归入口，使用临时 SQLite 库验证未保护基线泄漏、200 轮防护零泄漏与降级开关。
// 【线程模型与不变量】32 线程同步发令（1 选角线程 vs 31 顶号线程），测试结束回收线程池、批写引擎与临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L090_RoleSelectionBarrierGuard 后运行本类 main 核对 200 轮零泄漏。
package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
import org.jfzr.redteam.guards.L090_RoleSelectionBarrierGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L090_RoleSelectionToctouRaceTest {
  private static final int TOTAL_THREADS = 32;
  private static final int SWITCH_THREADS = TOTAL_THREADS - 1;
  private static final int BASELINE_ROUNDS = 60;
  private static final int GUARDED_ROUNDS = 200;
  private static final String ACCOUNT = "L090_RaceHero";
  private static final long ACCOUNT_ID = 9001L;
  private static final CharacterDao.Character HERO =
      new CharacterDao.Character(
          101L, ACCOUNT_ID, 0, "BarrierKnight", 1, 60, 0L, 1000L, 0L, new int[7], new int[7]);
  private static final EquipmentSnapshot SNAPSHOT =
      new EquipmentSnapshot(HERO.id(), List.of(), "rev-l090-1");

  private L090_RoleSelectionToctouRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l090-role-barrier-test-");
    Path dbFile = tempDir.resolve("l090_race.db");
    Database db = new Database(dbFile.toString());
    ExecutorService pool = Executors.newFixedThreadPool(TOTAL_THREADS);
    try {
      int baselineLeaks = runBaselineUnprotectedProbe(pool);
      check(baselineLeaks > 0, "未接入胶囊基线应复现 toctouLeaks > 0，实际=" + baselineLeaks);

      GuardedMetrics guarded = runGuardedStressProbe(pool, db);
      check(guarded.toctouLeaks == 0, "接入栅栏后 200 轮 toctouLeaks 必须为 0，实际=" + guarded.toctouLeaks);
      check(
          guarded.ghostEquipmentWatches == 0,
          "接入栅栏后幽灵装备轮询必须为 0，实际=" + guarded.ghostEquipmentWatches);
      check(
          guarded.revokedBurstLeaks == 0,
          "撤销态会话不得发送选角突发帧，实际=" + guarded.revokedBurstLeaks);
      check(
          guarded.burstHeldLockViolations == 0,
          "选角突发帧必须在锁外发送，持锁发送次数=" + guarded.burstHeldLockViolations);

      verifyCharacterLifecycleGuard(db);
      verifyNormalizationAndFallbackToggle(db);

      System.out.printf(
          "[PASS] L090_RoleSelectionToctouRaceTest baselineLeaks=%d/%d guardedRounds=%d"
              + " toctouLeaks=%d ghostEquipmentWatches=%d revokedBurstLeaks=%d"
              + " burstLockFree=true%n",
          baselineLeaks,
          BASELINE_ROUNDS,
          GUARDED_ROUNDS,
          guarded.toctouLeaks,
          guarded.ghostEquipmentWatches,
          guarded.revokedBurstLeaks);
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteRecursively(tempDir);
    }
  }

  private static int runBaselineUnprotectedProbe(ExecutorService pool) throws Exception {
    int leaks = 0;
    for (int round = 0; round < BASELINE_ROUNDS; round++) {
      SessionManager sessions = new SessionManager();
      Session oldSession = createOwnedSession(sessions, "base-old-" + round);
      CyclicBarrier barrier = new CyclicBarrier(TOTAL_THREADS);

      Future<?> selectFuture =
          pool.submit(() -> runUnprotectedSelect(sessions, oldSession, barrier));
      Future<?>[] switchFutures = submitUnprotectedSwitches(pool, sessions, barrier, round);

      selectFuture.get(10, TimeUnit.SECONDS);
      for (Future<?> f : switchFutures) {
        f.get(10, TimeUnit.SECONDS);
      }
      boolean leaked =
          oldSession.isRevoked()
              && (oldSession.characterId() > 0
                  || oldSession.equipmentSnapshot() != null
                  || oldSession.equipmentWatchStarted());
      if (leaked) {
        leaks++;
      }
    }
    return leaks;
  }

  private static void runUnprotectedSelect(
      SessionManager sessions, Session oldSession, CyclicBarrier barrier) {
    awaitQuietly(barrier);
    if (oldSession.isRevoked() || !sessions.isActiveAccountOwner(oldSession)) {
      return;
    }
    // 复现 RoleSelection.onSelectPlayer L157 之后至 L173-183 之间无锁窗口
    LockSupport.parkNanos(50_000L);
    oldSession.selectCharacter(HERO);
    oldSession.equipmentSnapshot(SNAPSHOT);
    oldSession.equipmentWatchStarted(true);
  }

  private static Future<?>[] submitUnprotectedSwitches(
      ExecutorService pool, SessionManager sessions, CyclicBarrier barrier, int round) {
    Future<?>[] futures = new Future<?>[SWITCH_THREADS];
    for (int i = 0; i < SWITCH_THREADS; i++) {
      final int idx = i;
      futures[i] =
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                Session incoming =
                    new Session("base-sw-" + round + "-" + idx, new EmbeddedChannel(), Stage.GAME);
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

  private static GuardedMetrics runGuardedStressProbe(ExecutorService pool, Database db)
      throws Exception {
    AtomicInteger toctouLeaks = new AtomicInteger();
    AtomicInteger ghostWatches = new AtomicInteger();
    AtomicInteger revokedBursts = new AtomicInteger();
    AtomicInteger burstLockViolations = new AtomicInteger();

    for (int round = 0; round < GUARDED_ROUNDS; round++) {
      SessionManager sessions = new SessionManager();
      Session oldSession = createOwnedSession(sessions, "guard-old-" + round);
      CyclicBarrier barrier = new CyclicBarrier(TOTAL_THREADS);

      Future<?> selectFuture =
          pool.submit(
              () ->
                  runGuardedSelect(
                      sessions,
                      db,
                      oldSession,
                      barrier,
                      toctouLeaks,
                      ghostWatches,
                      revokedBursts,
                      burstLockViolations));
      Future<?>[] switchFutures = submitGuardedSwitches(pool, sessions, db, barrier, round);

      selectFuture.get(10, TimeUnit.SECONDS);
      for (Future<?> f : switchFutures) {
        f.get(10, TimeUnit.SECONDS);
      }
    }
    return new GuardedMetrics(
        toctouLeaks.get(),
        ghostWatches.get(),
        revokedBursts.get(),
        burstLockViolations.get());
  }

  private static void runGuardedSelect(
      SessionManager sessions,
      Database db,
      Session oldSession,
      CyclicBarrier barrier,
      AtomicInteger toctouLeaks,
      AtomicInteger ghostWatches,
      AtomicInteger revokedBursts,
      AtomicInteger burstLockViolations) {
    awaitQuietly(barrier);
    L090_RoleSelectionBarrierGuard.executeExclusiveRoleTransition(
        sessions,
        db,
        oldSession,
        () -> {
          if (oldSession.isRevoked() || !sessions.isActiveAccountOwner(oldSession)) {
            toctouLeaks.incrementAndGet();
          }
          oldSession.selectCharacter(HERO);
          oldSession.equipmentSnapshot(SNAPSHOT);
          oldSession.equipmentWatchStarted(true);
          if (oldSession.isRevoked() && oldSession.equipmentWatchStarted()) {
            ghostWatches.incrementAndGet();
          }
        },
        () -> {
          if (L090_RoleSelectionBarrierGuard.accountLock(ACCOUNT).isHeldByCurrentThread()) {
            burstLockViolations.incrementAndGet();
          }
          emitSelectedRoleBurstFrames(sessions, oldSession, revokedBursts);
        });
  }

  private static void emitSelectedRoleBurstFrames(
      SessionManager sessions, Session session, AtomicInteger revokedBursts) {
    for (int index = 59; index <= 147; index++) {
      if (index == 146) {
        continue;
      }
      if (!L090_RoleSelectionBarrierGuard.canEmitSelectedRoleBurst(sessions, session)) {
        return;
      }
      if (session.isRevoked()) {
        revokedBursts.incrementAndGet();
        return;
      }
    }
  }

  private static Future<?>[] submitGuardedSwitches(
      ExecutorService pool,
      SessionManager sessions,
      Database db,
      CyclicBarrier barrier,
      int round) {
    Future<?>[] futures = new Future<?>[SWITCH_THREADS];
    for (int i = 0; i < SWITCH_THREADS; i++) {
      final int idx = i;
      futures[i] =
          pool.submit(
              () -> {
                awaitQuietly(barrier);
                Session incoming =
                    new Session("guard-sw-" + round + "-" + idx, new EmbeddedChannel(), Stage.GAME);
                incoming.account(ACCOUNT);
                incoming.accountId(ACCOUNT_ID);
                L090_RoleSelectionBarrierGuard.executeExclusiveAccountHandoff(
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

  private static void verifyCharacterLifecycleGuard(Database db) {
    SessionManager sessions = new SessionManager();
    Session active = createOwnedSession(sessions, "lifecycle-active");
    AtomicBoolean ranActive = new AtomicBoolean(false);
    boolean allowed =
        L090_RoleSelectionBarrierGuard.guardCharacterLifecycleOp(
            sessions, db, active, () -> ranActive.set(true));
    check(allowed && ranActive.get(), "活跃所有者应允许执行角色创删恢复与列表操作");

    Session replacement = createOwnedSession(sessions, "lifecycle-new");
    active.revoke();
    AtomicBoolean ranStale = new AtomicBoolean(false);
    boolean blocked =
        L090_RoleSelectionBarrierGuard.guardCharacterLifecycleOp(
            sessions, db, active, () -> ranStale.set(true));
    check(!blocked && !ranStale.get(), "撤销/失权旧会话不得执行角色生命周期操作");
    check(sessions.isActiveAccountOwner(replacement), "新会话应保持账号活跃所有权");
  }

  private static void verifyNormalizationAndFallbackToggle(Database db) {
    String keyA = L090_RoleSelectionBarrierGuard.normalizeAccountKey("  L090_Hero ");
    String keyB = L090_RoleSelectionBarrierGuard.normalizeAccountKey("l090_hero");
    check(keyA.equals(keyB) && "l090_hero".equals(keyA), "归一化账号键必须一致");
    check(
        L090_RoleSelectionBarrierGuard.accountLock("  L090_Hero ")
            == L090_RoleSelectionBarrierGuard.accountLock("l090_hero"),
        "同一归一化账号键必须命中同一互斥锁");

    String previous = System.getProperty(L090_RoleSelectionBarrierGuard.ENABLED_PROPERTY);
    try {
      System.setProperty(L090_RoleSelectionBarrierGuard.ENABLED_PROPERTY, "false");
      check(!L090_RoleSelectionBarrierGuard.isEnabled(), "降级开关关闭时 isEnabled 应为 false");
      SessionManager sessions = new SessionManager();
      Session revoked = new Session("fallback-revoked", new EmbeddedChannel(), Stage.GAME);
      revoked.account(ACCOUNT);
      revoked.revoke();
      AtomicBoolean fallbackRan = new AtomicBoolean(false);
      boolean executed =
          L090_RoleSelectionBarrierGuard.executeExclusiveRoleTransition(
              sessions, db, revoked, () -> fallbackRan.set(true));
      check(executed && fallbackRan.get(), "降级开关关闭时应直通执行 transitionBody");
    } finally {
      if (previous == null) {
        System.clearProperty(L090_RoleSelectionBarrierGuard.ENABLED_PROPERTY);
      } else {
        System.setProperty(L090_RoleSelectionBarrierGuard.ENABLED_PROPERTY, previous);
      }
    }
  }

  private static Session createOwnedSession(SessionManager sessions, String id) {
    Session session = new Session(id, new EmbeddedChannel(), Stage.GAME);
    session.account(ACCOUNT);
    session.accountId(ACCOUNT_ID);
    sessions.add(session);
    sessions.claimAccountOwnership(session);
    return session;
  }

  private static void awaitQuietly(CyclicBarrier barrier) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
    } catch (Exception failure) {
      throw new IllegalStateException("barrier synchronization failed", failure);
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

  private record GuardedMetrics(
      int toctouLeaks,
      int ghostEquipmentWatches,
      int revokedBurstLeaks,
      int burstHeldLockViolations) {}
}
