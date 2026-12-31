/* 【模块职责】动态读取 GameHandler.buildRoutes() 全量 730 活动 C2S 协议的 R2 剧情演出锁验证套件。
 * 【上游入口与下游输出】反射调用 GameHandler.buildRoutes() 枚举全表活动协议，验证 L056_R2_CinematicWiringGuard 激活拦截、跳过解锁、TTL 兜底、断线清理、开关回退、限流审计、容量有界与并发安全。
 * 【线程模型与不变量】使用可注入确定性时钟与内存 Session，零修改存量文件、零触碰数据库；全量 730 协议 0 未捕获异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 main 方法执行全量 730 协议动态回归；若协议表扩容，白名单与高危走私断言会自动对齐全量活动协议集。
 */

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.redteam.guards.L056_R2_CinematicWiringGuard;
import org.jfzr.redteam.guards.L056_R2_CinematicWiringGuard.Decision;
import org.jfzr.redteam.guards.L056_R2_CinematicWiringGuard.LockState;
import org.jfzr.redteam.guards.L056_R2_CinematicWiringGuard.Reason;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L056_R2_CinematicWiringTest {
  private static final int EXPECTED_HEAD_ACTIVE_C2S_OPCODES = 730;

  // High-risk smuggle opcodes that must be 100% blocked during cinematic lock.
  private static final Set<Integer> MUST_BLOCK_SMUGGLE_OPCODES =
      Set.of(
          0x3BBF, // StageClear (settlement)
          0xD753, // ChangeSector (stage/sector transition)
          0xD20F, // StartStage (stage re-entry)
          0x943F, // ReturnVillage (stage exit)
          0x66DC, // ActionSync (movement)
          0xA8B2, // PositionSync (movement)
          0x1379, // DirectionSync (movement)
          0xA6B8, // RequestProjectileHit (combat)
          0xA99E, // UseSkill (combat)
          0x3EEC, // SkillActionSync (combat)
          0x0138, // QuestComplete
          0x04B2, // QuestAccept
          0xE61E, // Enhance (economy/equipment)
          0x2878, // Shop (economy)
          0xFE79  // UseMegaphone (inventory item consume)
          );

  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L056_R2_CinematicWiringTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static Session makeSession(String id, int charId) {
    Session session = new Session(id, null, Stage.GAME);
    session.characterId(charId);
    session.account("l056-r2-acc-" + charId);
    session.accountId(20_000L + charId);
    return session;
  }

  @SuppressWarnings("unchecked")
  private static List<Integer> loadActiveC2sOpcodes() throws Exception {
    Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
    buildRoutes.setAccessible(true);
    UnifiedOpcodeDispatcher<GameHandler> dispatcher =
        (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);
    List<Integer> active = new ArrayList<>();
    for (int op = 0; op < 65_536; op++) {
      var target = dispatcher.resolve(op, true, true);
      if (target == null) {
        continue;
      }
      var prep = target.preparation();
      if (prep != UnifiedOpcodeDispatcher.Preparation.ISOLATED
          && prep != UnifiedOpcodeDispatcher.Preparation.UNREGISTERED) {
        active.add(op);
      }
    }
    return active;
  }

  private static void testActiveLockFullTableMatrix(List<Integer> activeOpcodes) {
    AtomicLong clock = new AtomicLong(1_000_000L);
    L056_R2_CinematicWiringGuard guard =
        new L056_R2_CinematicWiringGuard(
            clock::get,
            () -> true,
            90_000L,
            180_000L,
            1024,
            5_000L,
            L056_R2_CinematicWiringGuard.DEFAULT_WHITELIST);
    Session locked = makeSession("l056-r2-locked-1", 101);
    Session bystander = makeSession("l056-r2-bystander-2", 102);

    LockState state = guard.enterCinematic(locked, "Q1001:Ep01Stage01_Intro", 90_000L);
    check(state != null, "enterCinematic must return active LockState");
    check(guard.isLocked(locked), "locked session must report active lock");
    check(!guard.isLocked(bystander), "bystander session must not be locked");

    int blocked = 0;
    int whitelisted = 0;
    for (int op : activeOpcodes) {
      Decision decision = guard.evaluate(locked, op);
      boolean expectAllowed = L056_R2_CinematicWiringGuard.DEFAULT_WHITELIST.contains(op);
      if (expectAllowed) {
        check(decision.allowed(), "whitelisted op 0x" + Integer.toHexString(op) + " must pass");
        check(decision.reason() == Reason.WHITELIST_ALLOWED, "expected WHITELIST_ALLOWED");
        whitelisted++;
      } else {
        check(!decision.allowed(), "non-whitelisted op 0x" + Integer.toHexString(op) + " blocked");
        check(
            decision.reason() == Reason.BLOCKED_DURING_CINEMATIC,
            "expected BLOCKED_DURING_CINEMATIC");
        blocked++;
      }
      Decision bystanderDecision = guard.evaluate(bystander, op);
      check(bystanderDecision.allowed(), "bystander must pass for 0x" + Integer.toHexString(op));
    }

    for (int criticalOp : MUST_BLOCK_SMUGGLE_OPCODES) {
      check(
          activeOpcodes.contains(criticalOp),
          "critical op 0x" + Integer.toHexString(criticalOp) + " must exist in active table");
      check(
          !guard.evaluate(locked, criticalOp).allowed(),
          "critical smuggle op 0x" + Integer.toHexString(criticalOp) + " must be blocked");
    }

    int expectedWhitelistCount = L056_R2_CinematicWiringGuard.DEFAULT_WHITELIST.size();
    check(whitelisted == expectedWhitelistCount, "all whitelist ops allowed: " + whitelisted);
    check(
        blocked == activeOpcodes.size() - expectedWhitelistCount,
        "all non-whitelist ops blocked: " + blocked);
    check(guard.activeLockCount() == 1, "active lock count must be 1");
  }

  private static void testLegitimateSkipAndCompletionUnlock(List<Integer> activeOpcodes) {
    AtomicLong clock = new AtomicLong(2_000_000L);
    L056_R2_CinematicWiringGuard guard =
        new L056_R2_CinematicWiringGuard(
            clock::get,
            () -> true,
            90_000L,
            180_000L,
            1024,
            5_000L,
            L056_R2_CinematicWiringGuard.DEFAULT_WHITELIST);
    Session session = makeSession("l056-r2-skip-1", 201);

    guard.enterCinematic(session, "Q2002:Ep02Stage03_Cutscene", 60_000L);
    check(
        guard.evaluate(session, L056_R2_CinematicWiringGuard.OP_GUIDE_REPORT).allowed(),
        "0xD04F GuideReport allowed");
    check(
        guard.evaluate(session, L056_R2_CinematicWiringGuard.OP_SYNC_PROGRESS).allowed(),
        "0x0B0C SyncProgress allowed");
    check(
        guard.evaluate(session, L056_R2_CinematicWiringGuard.OP_QUEST_UPDATE_NOTICE).allowed(),
        "0xEFDE QuestUpdateNotice allowed");
    check(
        guard.evaluate(session, L056_R2_CinematicWiringGuard.OP_STAGE_LOAD_REQUEST).allowed(),
        "0xFE97 StageLoadRequest allowed");
    check(
        guard.evaluate(session, L056_R2_CinematicWiringGuard.OP_STAGE_LOAD_REPORT).allowed(),
        "0x8D5C StageLoadReport allowed");
    check(
        guard.evaluate(session, L056_R2_CinematicWiringGuard.OP_ACTORS_LOADED).allowed(),
        "0x9033 ActorsLoaded allowed");
    check(!guard.evaluate(session, 0x3BBF).allowed(), "0x3BBF blocked before skip unlock");

    check(guard.exitCinematic(session), "exitCinematic must return true on active lock");
    check(!guard.exitCinematic(session), "second exitCinematic must be idempotent false");
    check(!guard.isLocked(session), "session must be unlocked after exitCinematic");
    check(guard.activeLockCount() == 0, "activeLockCount must return to 0");
    check(guard.explicitReleaseCount() == 1L, "explicitReleaseCount must increment");

    for (int op : activeOpcodes) {
      Decision decision = guard.evaluate(session, op);
      check(decision.allowed(), "post-exit op 0x" + Integer.toHexString(op) + " must pass");
      check(decision.reason() == Reason.NO_ACTIVE_LOCK, "post-exit reason must be NO_ACTIVE_LOCK");
    }
  }

  private static void testTtlAutoExpiryAndClamping(List<Integer> activeOpcodes) {
    AtomicLong clock = new AtomicLong(3_000_000L);
    L056_R2_CinematicWiringGuard guard =
        new L056_R2_CinematicWiringGuard(
            clock::get,
            () -> true,
            90_000L,
            180_000L,
            1024,
            5_000L,
            L056_R2_CinematicWiringGuard.DEFAULT_WHITELIST);
    Session defaultSession = makeSession("l056-r2-ttl-default", 301);
    Session clampedSession = makeSession("l056-r2-ttl-clamped", 302);

    LockState defaultState = guard.enterCinematic(defaultSession, "Cue_DefaultTtl", 0L);
    check(defaultState.clampedDurationMs() == 90_000L, "non-positive TTL defaults to 90s");
    LockState clampedState = guard.enterCinematic(clampedSession, "Cue_HugeTtl", Long.MAX_VALUE);
    check(clampedState.clampedDurationMs() == 180_000L, "excessive TTL clamps to hard max 180s");

    clock.addAndGet(89_999L);
    check(!guard.evaluate(defaultSession, 0x3BBF).allowed(), "still blocked at expiresAt - 1ms");

    clock.addAndGet(1L);
    Decision expiredDecision = guard.evaluate(defaultSession, 0x3BBF);
    check(expiredDecision.allowed(), "must auto-release at exact expiresAt");
    check(
        expiredDecision.reason() == Reason.TTL_EXPIRED_AUTO_RELEASED,
        "reason must be TTL_EXPIRED_AUTO_RELEASED");
    check(guard.expiredReleaseCount() == 1L, "expiredReleaseCount must be 1");
    check(!guard.isLocked(defaultSession), "defaultSession must be unlocked after expiry");

    for (int op : activeOpcodes) {
      check(
          guard.evaluate(defaultSession, op).allowed(),
          "post-expiry op 0x" + Integer.toHexString(op) + " allowed");
    }

    clock.addAndGet(90_000L);
    check(guard.evaluate(clampedSession, 0xD753).allowed(), "clamped session releases at 180s");
    check(guard.activeLockCount() == 0, "all expired locks must be cleaned from map");
  }

  private static void testDisconnectCleanupAndBoundedCapacity(List<Integer> activeOpcodes) {
    AtomicLong clock = new AtomicLong(4_000_000L);
    L056_R2_CinematicWiringGuard guard =
        new L056_R2_CinematicWiringGuard(
            clock::get,
            () -> true,
            90_000L,
            180_000L,
            16,
            5_000L,
            L056_R2_CinematicWiringGuard.DEFAULT_WHITELIST);
    Session disconnected = makeSession("l056-r2-disconnect-1", 401);

    guard.enterCinematic(disconnected, "Cue_Disconnect", 90_000L);
    check(!guard.evaluate(disconnected, 0x943F).allowed(), "0x943F blocked before disconnect");
    check(guard.onSessionClosed(disconnected), "onSessionClosed returns true for locked session");
    check(!guard.onSessionClosed(disconnected), "second onSessionClosed is idempotent false");
    check(guard.activeLockCount() == 0, "disconnect leaves zero residual entries");
    check(guard.disconnectReleaseCount() == 1L, "disconnectReleaseCount must be 1");

    for (int op : activeOpcodes) {
      check(
          guard.evaluate(disconnected, op).allowed(),
          "post-disconnect op 0x" + Integer.toHexString(op) + " allowed");
    }

    for (int i = 0; i < 64; i++) {
      clock.addAndGet(10L);
      guard.enterCinematic(makeSession("l056-r2-cap-" + i, 500 + i), "Cue_" + i, 90_000L);
      check(guard.activeLockCount() <= 16, "lock table size must never exceed maxTrackedSessions");
    }
    check(guard.capacityEvictionCount() >= 48L, "capacity evictions must occur when over limit");

    check(guard.enterCinematic(null, "Cue_Null", 1000L) == null, "null session ignored");
    check(guard.evaluate(null, 0x3BBF).allowed(), "null session fails open");
    check(!guard.exitCinematic(null), "null session exit returns false");
    check(!guard.onSessionClosed((Session) null), "null session close returns false");
  }

  private static void testEmergencyRollbackAndAuditRateLimit(List<Integer> activeOpcodes) {
    AtomicLong clock = new AtomicLong(5_000_000L);
    AtomicBoolean enabled = new AtomicBoolean(true);
    L056_R2_CinematicWiringGuard guard =
        new L056_R2_CinematicWiringGuard(
            clock::get,
            enabled::get,
            90_000L,
            180_000L,
            128,
            5_000L,
            L056_R2_CinematicWiringGuard.DEFAULT_WHITELIST);
    Session session = makeSession("l056-r2-switch-1", 601);

    guard.enterCinematic(session, "Cue_Switch", 90_000L);
    for (int i = 0; i < 10; i++) {
      check(!guard.evaluate(session, 0x3BBF).allowed(), "0x3BBF blocked on burst #" + i);
    }
    check(guard.blockedCount() == 10L, "all 10 burst packets counted as blocked");
    check(guard.auditLoggedCount() == 1L, "audit log rate-limited to 1 within 5s window");

    clock.addAndGet(5_000L);
    check(!guard.evaluate(session, 0x3BBF).allowed(), "0x3BBF still blocked after audit window");
    check(guard.auditLoggedCount() == 2L, "audit log emits again after 5s window");

    enabled.set(false);
    check(!guard.isLocked(session), "isLocked must report false when guard disabled");
    for (int op : activeOpcodes) {
      Decision d = guard.evaluate(session, op);
      check(d.allowed(), "disabled guard must allow 0x" + Integer.toHexString(op));
      check(d.reason() == Reason.GUARD_DISABLED, "reason must be GUARD_DISABLED");
    }
    check(guard.enterCinematic(makeSession("l056-r2-disabled-2", 602), "Cue_Off") == null,
        "enterCinematic returns null when guard disabled");

    enabled.set(true);
    check(guard.isLocked(session), "re-enabling guard restores active lock enforcement");
    check(!guard.evaluate(session, 0xD753).allowed(), "0xD753 blocked again when re-enabled");

    // Verify system property emergency switch on default-wired guard.
    String prior = System.getProperty(L056_R2_CinematicWiringGuard.ENABLED_PROPERTY);
    try {
      System.setProperty(L056_R2_CinematicWiringGuard.ENABLED_PROPERTY, "false");
      check(!L056_R2_CinematicWiringGuard.isEnabledByProperty(), "system property false disables");
      System.setProperty(L056_R2_CinematicWiringGuard.ENABLED_PROPERTY, "true");
      check(L056_R2_CinematicWiringGuard.isEnabledByProperty(), "system property true enables");
    } finally {
      if (prior == null) {
        System.clearProperty(L056_R2_CinematicWiringGuard.ENABLED_PROPERTY);
      } else {
        System.setProperty(L056_R2_CinematicWiringGuard.ENABLED_PROPERTY, prior);
      }
    }
  }

  private static void testConcurrentThreadSafety() throws Exception {
    AtomicLong clock = new AtomicLong(6_000_000L);
    L056_R2_CinematicWiringGuard guard =
        new L056_R2_CinematicWiringGuard(
            clock::get,
            () -> true,
            90_000L,
            180_000L,
            512,
            5_000L,
            L056_R2_CinematicWiringGuard.DEFAULT_WHITELIST);
    int threads = 8;
    int iterations = 250;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    AtomicReference<Throwable> failure = new AtomicReference<>();

    for (int t = 0; t < threads; t++) {
      final int workerId = t;
      pool.submit(
          () -> {
            try {
              start.await();
              for (int i = 0; i < iterations; i++) {
                Session s =
                    makeSession("l056-r2-conc-" + workerId + "-" + (i % 10), workerId * 1000 + i);
                guard.enterCinematic(s, "Cue_Conc_" + i, 30_000L);
                guard.evaluate(s, 0x3BBF);
                guard.evaluate(s, L056_R2_CinematicWiringGuard.OP_REQUEST_SERVER_TIME);
                if ((i & 1) == 0) {
                  guard.exitCinematic(s);
                } else {
                  guard.onSessionClosed(s);
                }
                if ((i % 25) == 0) {
                  guard.purgeExpired();
                }
              }
            } catch (Throwable ex) {
              failure.compareAndSet(null, ex);
            } finally {
              done.countDown();
            }
          });
    }
    start.countDown();
    check(done.await(15, TimeUnit.SECONDS), "concurrent stress test must finish in time");
    pool.shutdownNow();
    check(failure.get() == null, "no exceptions during concurrent stress: " + failure.get());
    check(guard.activeLockCount() == 0, "all concurrent sessions released cleanly");
  }

  public static void main(String[] args) throws Exception {
    List<Integer> activeOpcodes = loadActiveC2sOpcodes();
    check(
        activeOpcodes.size() == EXPECTED_HEAD_ACTIVE_C2S_OPCODES,
        "expected "
            + EXPECTED_HEAD_ACTIVE_C2S_OPCODES
            + " active C2S opcodes on HEAD, got "
            + activeOpcodes.size());

    testActiveLockFullTableMatrix(activeOpcodes);
    testLegitimateSkipAndCompletionUnlock(activeOpcodes);
    testTtlAutoExpiryAndClamping(activeOpcodes);
    testDisconnectCleanupAndBoundedCapacity(activeOpcodes);
    testEmergencyRollbackAndAuditRateLimit(activeOpcodes);
    testConcurrentThreadSafety();

    System.out.printf(
        "L056_R2_CinematicWiringTest PASS: activeOpcodes=%d whitelist=%d blocked=%d checks=%d%n",
        activeOpcodes.size(),
        L056_R2_CinematicWiringGuard.DEFAULT_WHITELIST.size(),
        activeOpcodes.size() - L056_R2_CinematicWiringGuard.DEFAULT_WHITELIST.size(),
        CHECKS.get());
  }
}
