/* 【模块职责】全表 727 条活动 C2S 协议剧情演出走私单测，验证 L056_QuestCinematicLockGuard 激活、跳过解锁、TTL 超时与断线清理四态行为。
 * 【上游入口与下游输出】反射读取 GameHandler.UPLINKS 真实活动操作码表，驱动 L056_QuestCinematicLockGuard 逐条校验并断言零穿透与零泄漏。
 * 【线程模型与不变量】采用可注入确定性时钟与内存 Session，零修改存量文件、零触碰数据库；包含并发压力与容量有界校验。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 main 方法执行全量 727 条协议矩阵回归，新增白名单项时须同步核对拦截率断言。
 */

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.redteam.guards.L056_QuestCinematicLockGuard;
import org.jfzr.redteam.guards.L056_QuestCinematicLockGuard.Decision;
import org.jfzr.redteam.guards.L056_QuestCinematicLockGuard.LockState;
import org.jfzr.redteam.guards.L056_QuestCinematicLockGuard.Reason;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L056_QuestCinematicSmuggleTest {
  private static final int EXPECTED_ACTIVE_C2S_OPCODES = 727;

  // High-risk business opcodes that must be 100% blocked during cinematic lock.
  private static final Set<Integer> MUST_BLOCK_SMUGGLE_OPCODES =
      Set.of(
          0x3BBF, // StageClear
          0xD753, // ChangeSector
          0xD20F, // StartStage
          0x943F, // ReturnVillage
          0x66DC, // ActionSync (movement)
          0xA8B2, // PositionSync (movement)
          0x1379, // DirectionSync (movement)
          0xA6B8, // RequestProjectileHit (combat)
          0xA99E, // UseSkill (combat)
          0x3EEC, // SkillActionSync (combat)
          0x0138, // QuestComplete
          0x04B2, // QuestAccept
          0xE61E, // Enhance (economy)
          0x2878  // Shop (economy)
          );

  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L056_QuestCinematicSmuggleTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static Session makeSession(String id, int charId) {
    Session session = new Session(id, null, Stage.GAME);
    session.characterId(charId);
    session.account("l056-acc-" + charId);
    session.accountId(10_000L + charId);
    return session;
  }

  @SuppressWarnings("unchecked")
  private static List<Integer> loadActiveC2sOpcodes() throws Exception {
    Field uplinksField = GameHandler.class.getDeclaredField("UPLINKS");
    uplinksField.setAccessible(true);
    UnifiedOpcodeDispatcher<GameHandler> dispatcher =
        (UnifiedOpcodeDispatcher<GameHandler>) uplinksField.get(null);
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

  private static void testActiveLockFullTableSmuggle(List<Integer> activeOpcodes) {
    AtomicLong clock = new AtomicLong(1_000_000L);
    L056_QuestCinematicLockGuard guard =
        new L056_QuestCinematicLockGuard(
            clock::get,
            90_000L,
            180_000L,
            1024,
            L056_QuestCinematicLockGuard.DEFAULT_WHITELIST);
    Session locked = makeSession("l056-locked-1", 101);
    Session bystander = makeSession("l056-bystander-2", 102);

    LockState state = guard.enterCinematic(locked, "Ep01Stage01_Intro", 90_000L);
    check(state != null, "enterCinematic must return active LockState");
    check(guard.isLocked(locked), "locked session must report active lock");
    check(!guard.isLocked(bystander), "bystander session must not be locked");

    int blocked = 0;
    int whitelisted = 0;
    for (int op : activeOpcodes) {
      Decision decision = guard.evaluate(locked, op);
      boolean expectAllowed = L056_QuestCinematicLockGuard.DEFAULT_WHITELIST.contains(op);
      if (expectAllowed) {
        check(decision.allowed(), "whitelisted opcode 0x" + Integer.toHexString(op) + " must be allowed");
        check(decision.reason() == Reason.WHITELIST_ALLOWED, "expected WHITELIST_ALLOWED");
        whitelisted++;
      } else {
        check(!decision.allowed(), "non-whitelisted opcode 0x" + Integer.toHexString(op) + " must be blocked");
        check(decision.reason() == Reason.BLOCKED_DURING_CINEMATIC, "expected BLOCKED_DURING_CINEMATIC");
        blocked++;
      }
      Decision bystanderDecision = guard.evaluate(bystander, op);
      check(bystanderDecision.allowed(), "bystander must not be blocked for 0x" + Integer.toHexString(op));
    }

    for (int criticalOp : MUST_BLOCK_SMUGGLE_OPCODES) {
      check(activeOpcodes.contains(criticalOp), "critical opcode 0x" + Integer.toHexString(criticalOp) + " in table");
      check(!guard.evaluate(locked, criticalOp).allowed(), "critical smuggle 0x" + Integer.toHexString(criticalOp) + " blocked");
    }

    int expectedWhitelistCount = L056_QuestCinematicLockGuard.DEFAULT_WHITELIST.size();
    check(whitelisted == expectedWhitelistCount, "all whitelisted opcodes allowed: " + whitelisted);
    check(blocked == activeOpcodes.size() - expectedWhitelistCount, "all non-whitelisted opcodes blocked: " + blocked);
    check(guard.activeLockCount() == 1, "active lock count must be 1");
  }

  private static void testLegitimateSkipAndExitUnlock(List<Integer> activeOpcodes) {
    AtomicLong clock = new AtomicLong(2_000_000L);
    L056_QuestCinematicLockGuard guard =
        new L056_QuestCinematicLockGuard(
            clock::get,
            90_000L,
            180_000L,
            1024,
            L056_QuestCinematicLockGuard.DEFAULT_WHITELIST);
    Session session = makeSession("l056-skip-1", 201);

    guard.enterCinematic(session, "Ep02Stage03_Cutscene", 60_000L);
    check(guard.evaluate(session, L056_QuestCinematicLockGuard.OP_GUIDE_REPORT).allowed(), "0xD04F allowed");
    check(guard.evaluate(session, L056_QuestCinematicLockGuard.OP_SYNC_PROGRESS).allowed(), "0x0B0C allowed");
    check(guard.evaluate(session, L056_QuestCinematicLockGuard.OP_QUEST_UPDATE_NOTICE).allowed(), "0xEFDE allowed");
    check(!guard.evaluate(session, 0x3BBF).allowed(), "0x3BBF blocked before skip unlock");

    check(guard.exitCinematic(session), "exitCinematic must return true on active lock");
    check(!guard.exitCinematic(session), "second exitCinematic must be idempotent false");
    check(!guard.isLocked(session), "session must be unlocked after exitCinematic");
    check(guard.activeLockCount() == 0, "activeLockCount must return to 0");
    check(guard.explicitReleaseCount() == 1L, "explicitReleaseCount must increment");

    for (int op : activeOpcodes) {
      Decision decision = guard.evaluate(session, op);
      check(decision.allowed(), "post-exit opcode 0x" + Integer.toHexString(op) + " must pass");
      check(decision.reason() == Reason.NO_ACTIVE_LOCK, "post-exit reason must be NO_ACTIVE_LOCK");
    }
  }

  private static void testTtlAutoExpiryAndClamping(List<Integer> activeOpcodes) {
    AtomicLong clock = new AtomicLong(3_000_000L);
    L056_QuestCinematicLockGuard guard =
        new L056_QuestCinematicLockGuard(
            clock::get,
            90_000L,
            180_000L,
            1024,
            L056_QuestCinematicLockGuard.DEFAULT_WHITELIST);
    Session defaultSession = makeSession("l056-ttl-default", 301);
    Session clampedSession = makeSession("l056-ttl-clamped", 302);

    LockState defaultState = guard.enterCinematic(defaultSession, "Cue_DefaultTtl", 0L);
    check(defaultState.clampedDurationMs() == 90_000L, "non-positive TTL must fall back to default 90s");
    LockState clampedState = guard.enterCinematic(clampedSession, "Cue_HugeTtl", Long.MAX_VALUE);
    check(clampedState.clampedDurationMs() == 180_000L, "excessive TTL must clamp to hard max 180s");

    clock.addAndGet(89_999L);
    check(!guard.evaluate(defaultSession, 0x3BBF).allowed(), "still blocked at expiresAt - 1ms");

    clock.addAndGet(1L);
    Decision expiredDecision = guard.evaluate(defaultSession, 0x3BBF);
    check(expiredDecision.allowed(), "must auto-release at exact expiresAt");
    check(expiredDecision.reason() == Reason.TTL_EXPIRED_AUTO_RELEASED, "reason must be TTL_EXPIRED_AUTO_RELEASED");
    check(guard.expiredReleaseCount() == 1L, "expiredReleaseCount must be 1");
    check(!guard.isLocked(defaultSession), "defaultSession must be unlocked after expiry");

    for (int op : activeOpcodes) {
      check(guard.evaluate(defaultSession, op).allowed(), "post-expiry opcode 0x" + Integer.toHexString(op) + " allowed");
    }

    clock.addAndGet(90_000L);
    check(guard.evaluate(clampedSession, 0xD753).allowed(), "clamped session must auto-release at 180s");
    check(guard.activeLockCount() == 0, "all expired locks must be cleaned from map");
  }

  private static void testDisconnectCleanupAndBoundedCapacity(List<Integer> activeOpcodes) {
    AtomicLong clock = new AtomicLong(4_000_000L);
    L056_QuestCinematicLockGuard guard =
        new L056_QuestCinematicLockGuard(
            clock::get,
            90_000L,
            180_000L,
            16,
            L056_QuestCinematicLockGuard.DEFAULT_WHITELIST);
    Session disconnected = makeSession("l056-disconnect-1", 401);

    guard.enterCinematic(disconnected, "Cue_Disconnect", 90_000L);
    check(!guard.evaluate(disconnected, 0x943F).allowed(), "0x943F blocked before disconnect");
    check(guard.onSessionClosed(disconnected), "onSessionClosed must return true for locked session");
    check(!guard.onSessionClosed(disconnected), "second onSessionClosed must be idempotent false");
    check(guard.activeLockCount() == 0, "disconnect must leave zero residual entries");
    check(guard.disconnectReleaseCount() == 1L, "disconnectReleaseCount must be 1");

    for (int op : activeOpcodes) {
      check(guard.evaluate(disconnected, op).allowed(), "post-disconnect opcode 0x" + Integer.toHexString(op) + " allowed");
    }

    // Bounded capacity verification: inserting 32 sessions into maxTracked=16 must stay <= 16.
    for (int i = 0; i < 32; i++) {
      guard.enterCinematic(makeSession("l056-cap-" + i, 500 + i), "Cue_" + i, 90_000L);
      check(guard.activeLockCount() <= 16, "lock table size must never exceed maxTrackedSessions");
    }
    check(guard.capacityEvictionCount() >= 16L, "capacity evictions must occur when over limit");

    // Null / blank session safety checks.
    check(guard.enterCinematic(null, "Cue_Null", 1000L) == null, "null session ignored");
    check(guard.evaluate(null, 0x3BBF).allowed(), "null session fails open");
    check(!guard.exitCinematic(null), "null session exit returns false");
    check(!guard.onSessionClosed((Session) null), "null session close returns false");
  }

  private static void testConcurrentThreadSafety() throws Exception {
    AtomicLong clock = new AtomicLong(5_000_000L);
    L056_QuestCinematicLockGuard guard =
        new L056_QuestCinematicLockGuard(
            clock::get,
            90_000L,
            180_000L,
            512,
            L056_QuestCinematicLockGuard.DEFAULT_WHITELIST);
    int threads = 8;
    int iterations = 200;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    AtomicReference<Throwable> failure = new AtomicReference<>();

    for (int t = 0; t < threads; t++) {
      final int workerId = t;
      pool.submit(() -> {
        try {
          start.await();
          for (int i = 0; i < iterations; i++) {
            Session s = makeSession("l056-conc-" + workerId + "-" + (i % 10), workerId * 100 + i);
            guard.enterCinematic(s, "Cue_Conc_" + i, 30_000L);
            guard.evaluate(s, 0x3BBF);
            guard.evaluate(s, L056_QuestCinematicLockGuard.OP_REQUEST_SERVER_TIME);
            if ((i & 1) == 0) {
              guard.exitCinematic(s);
            } else {
              guard.onSessionClosed(s);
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
        activeOpcodes.size() == EXPECTED_ACTIVE_C2S_OPCODES,
        "expected " + EXPECTED_ACTIVE_C2S_OPCODES + " active C2S opcodes, got " + activeOpcodes.size());

    testActiveLockFullTableSmuggle(activeOpcodes);
    testLegitimateSkipAndExitUnlock(activeOpcodes);
    testTtlAutoExpiryAndClamping(activeOpcodes);
    testDisconnectCleanupAndBoundedCapacity(activeOpcodes);
    testConcurrentThreadSafety();

    System.out.printf(
        "L056_QuestCinematicSmuggleTest PASS: activeOpcodes=%d whitelist=%d checks=%d%n",
        activeOpcodes.size(),
        L056_QuestCinematicLockGuard.DEFAULT_WHITELIST.size(),
        CHECKS.get());
  }
}
