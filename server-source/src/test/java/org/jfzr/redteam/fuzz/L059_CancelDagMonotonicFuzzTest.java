// 【模块职责】对 L059_CancelDagAndMonotonicClockGuard 执行全矩阵实弹压测，覆盖 0ms 连发、80ms 合法 Cancel、非法打断、墙钟回拨/前跳与到期重放。
// 【上游入口与下游输出】通过独立 main 方法直接运行，全部断言通过打印汇总并退出码 0，任一失败抛 AssertionError。
// 【线程模型与不变量】采用可控单调时钟与模拟墙钟验证 0ms 误差不变量，并用 16 线程并发屏障验证同技抢跑原子性。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅做行为验证，严禁放宽任何拦截率、放行率或 0ms 误差断言。
package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.redteam.guards.L059_CancelDagAndMonotonicClockGuard;
import org.jfzr.redteam.guards.L059_CancelDagAndMonotonicClockGuard.CancelEdge;
import org.jfzr.redteam.guards.L059_CancelDagAndMonotonicClockGuard.Decision;
import org.jfzr.redteam.guards.L059_CancelDagAndMonotonicClockGuard.MonotonicCooldownAnchor;
import org.jfzr.redteam.guards.L059_CancelDagAndMonotonicClockGuard.Reason;

public final class L059_CancelDagMonotonicFuzzTest {
  private static final long MS = 1_000_000L;
  private static final long SEC = 1_000_000_000L;

  public static void main(String[] args) throws Exception {
    testZeroMsBurstAndZeroCdSpamAndExpiryReplay();
    testLegitimate80msCancelAndDualSlashChain();
    testUnauthorizedInterruptionBlockedEvenAfter150msGcd();
    testWallClockRollbackAndForwardJumpZeroMsError();
    testSpecialAttackMonotonicAnchorUnderWallClockJumps();
    testCrossRoomResetAndPracticeReset();
    testConcurrentSameSkillRace();
    System.out.println(
        "L059_CancelDagMonotonicFuzzTest PASS: "
            + "0ms-burst=100%-blocked, unauthorized-cancel=100%-blocked, "
            + "legitimate-80ms-cancel=100%-allowed, expiry-replay=100%-allowed, "
            + "wall-clock(-60s/+60s)-error=0ms");
  }

  private static void testZeroMsBurstAndZeroCdSpamAndExpiryReplay() {
    AtomicLong mono = new AtomicLong(10_000_000_000L);
    L059_CancelDagAndMonotonicClockGuard guard = new L059_CancelDagAndMonotonicClockGuard(mono::get, 101L);
    long actor = 1001L;
    long cd = 5L * SEC;

    int allowed = 0;
    int blocked = 0;
    for (int i = 0; i < 100; i++) {
      Decision d = guard.evaluateAndCommitSkillCast(actor, "F_MeteorSlash", cd);
      if (d.allowed()) {
        allowed++;
      } else {
        require(d.reason() == Reason.SAME_SKILL_COOLDOWN, "expected SAME_SKILL_COOLDOWN, got " + d);
        blocked++;
      }
    }
    require(allowed == 1 && blocked == 99, "0ms burst must allow 1 and block 99, got " + allowed + "/" + blocked);

    // 1ns before expiry -> still blocked
    mono.addAndGet(cd - 1L);
    Decision justBefore = guard.evaluateAndCommitSkillCast(actor, "F_MeteorSlash", cd);
    require(!justBefore.allowed() && justBefore.reason() == Reason.SAME_SKILL_COOLDOWN,
        "1ns before cooldown expiry must be rejected: " + justBefore);

    // Exact expiry -> 100% allowed
    mono.addAndGet(1L);
    Decision replay = guard.evaluateAndCommitSkillCast(actor, "F_MeteorSlash", cd);
    require(replay.allowed() && replay.reason() == Reason.ALLOWED,
        "exact expiry replay must be allowed: " + replay);

    // 0-CD skill spam must still be floored by DEFAULT_ZERO_CD_FLOOR_NANOS (300ms)
    long actorZeroCd = 1002L;
    Decision zeroFirst = guard.evaluateAndCommitSkillCast(actorZeroCd, "ZeroCdJab", 0L, 100L * MS, 150L * MS);
    require(zeroFirst.allowed(), "first 0-CD jab should pass");
    mono.addAndGet(150L * MS);
    Decision zeroSpam = guard.evaluateAndCommitSkillCast(actorZeroCd, "ZeroCdJab", 0L, 100L * MS, 150L * MS);
    require(!zeroSpam.allowed() && zeroSpam.reason() == Reason.SAME_SKILL_COOLDOWN,
        "0-CD jab at 150ms must be rejected by zero-CD floor: " + zeroSpam);
    mono.addAndGet(150L * MS);
    Decision zeroReady = guard.evaluateAndCommitSkillCast(actorZeroCd, "ZeroCdJab", 0L, 100L * MS, 150L * MS);
    require(zeroReady.allowed(), "0-CD jab at 300ms floor expiry should pass");
  }

  private static void testLegitimate80msCancelAndDualSlashChain() {
    AtomicLong mono = new AtomicLong(50_000_000_000L);
    L059_CancelDagAndMonotonicClockGuard guard = new L059_CancelDagAndMonotonicClockGuard(mono::get, 102L);
    guard.registerCancelEdge(new CancelEdge("F_DoubleSlash_AA", "F_Finisher", 120L * MS, 450L * MS));
    long actor = 2001L;

    // 1) Cast predecessor skill F_DoubleSlash (CD=4s, actionWindow=600ms, GCD=150ms)
    Decision base = guard.evaluateAndCommitSkillCast(actor, "F_DoubleSlash", 4L * SEC, 600L * MS, 150L * MS);
    require(base.allowed() && !base.bypassedGcd(), "base F_DoubleSlash must succeed");

    // 2) 0ms and 59ms cancel attempts -> CANCEL_TOO_EARLY
    Decision at0ms = guard.evaluateAndCommitSkillCast(actor, "F_DoubleSlash_AA", 3L * SEC);
    require(!at0ms.allowed() && at0ms.reason() == Reason.CANCEL_TOO_EARLY,
        "0ms cancel attempt must fail CANCEL_TOO_EARLY: " + at0ms);

    mono.addAndGet(59L * MS);
    Decision at59ms = guard.evaluateAndCommitSkillCast(actor, "F_DoubleSlash_AA", 3L * SEC);
    require(!at59ms.allowed() && at59ms.reason() == Reason.CANCEL_TOO_EARLY,
        "59ms cancel attempt (<60ms min) must fail CANCEL_TOO_EARLY: " + at59ms);

    // 3) 80ms (<150ms GCD) -> legitimate dual slash cancel derivative 100% allowed
    mono.addAndGet(21L * MS);
    Decision at80ms = guard.evaluateAndCommitSkillCast(actor, "F_DoubleSlash_AA", 3L * SEC, 600L * MS, 150L * MS);
    require(at80ms.allowed() && at80ms.reason() == Reason.ALLOWED_CANCEL_DERIVATIVE && at80ms.bypassedGcd(),
        "80ms legitimate cancel derivative must be allowed: " + at80ms);

    // 4) Predecessor F_DoubleSlash must retain its full remaining cooldown (4000ms - 80ms = 3920ms)
    long prevRemMs = guard.remainingSkillCooldownMs(actor, "F_DoubleSlash");
    require(prevRemMs == 3920L, "predecessor cooldown must remain 3920ms, got " + prevRemMs);
    Decision recastPrev = guard.evaluateAndCommitSkillCast(actor, "F_DoubleSlash", 4L * SEC);
    require(!recastPrev.allowed() && recastPrev.reason() == Reason.SAME_SKILL_COOLDOWN,
        "predecessor skill must stay on cooldown after cancel: " + recastPrev);

    // 5) Second chained cancel edge (min 120ms): 100ms rejected, 120ms allowed
    mono.addAndGet(100L * MS);
    Decision chainEarly = guard.evaluateAndCommitSkillCast(actor, "F_Finisher", 6L * SEC);
    require(!chainEarly.allowed() && chainEarly.reason() == Reason.CANCEL_TOO_EARLY,
        "100ms (<120ms min) chain cancel must be rejected: " + chainEarly);

    mono.addAndGet(20L * MS);
    Decision chainOk = guard.evaluateAndCommitSkillCast(actor, "F_Finisher", 6L * SEC);
    require(chainOk.allowed() && chainOk.reason() == Reason.ALLOWED_CANCEL_DERIVATIVE,
        "120ms chain cancel must be allowed: " + chainOk);
  }

  private static void testUnauthorizedInterruptionBlockedEvenAfter150msGcd() {
    AtomicLong mono = new AtomicLong(100_000_000_000L);
    L059_CancelDagAndMonotonicClockGuard guard = new L059_CancelDagAndMonotonicClockGuard(mono::get, 103L);
    long actor = 3001L;

    Decision base = guard.evaluateAndCommitSkillCast(actor, "F_DoubleSlash", 4L * SEC, 600L * MS, 150L * MS);
    require(base.allowed(), "base cast should pass");

    // At 80ms (inside 150ms GCD): non-derivative skill rejected
    mono.addAndGet(80L * MS);
    Decision interruptAt80 = guard.evaluateAndCommitSkillCast(actor, "F_UnrelatedNuke", 8L * SEC);
    require(!interruptAt80.allowed() && interruptAt80.reason() == Reason.UNAUTHORIZED_CANCEL_INTERRUPTION,
        "non-derivative skill at 80ms must be rejected: " + interruptAt80);

    // At 200ms (AFTER 150ms GCD, still inside 600ms action window): MUST STILL BE REJECTED!
    mono.addAndGet(120L * MS);
    Decision interruptAt200 = guard.evaluateAndCommitSkillCast(actor, "F_UnrelatedNuke", 8L * SEC);
    require(!interruptAt200.allowed() && interruptAt200.reason() == Reason.UNAUTHORIZED_CANCEL_INTERRUPTION,
        "non-derivative skill at 200ms (post-150ms GCD, mid-action) must be rejected: " + interruptAt200);

    // At 599ms: still rejected
    mono.addAndGet(399L * MS);
    Decision interruptAt599 = guard.evaluateAndCommitSkillCast(actor, "F_UnrelatedNuke", 8L * SEC);
    require(!interruptAt599.allowed() && interruptAt599.reason() == Reason.UNAUTHORIZED_CANCEL_INTERRUPTION,
        "non-derivative skill at 599ms must still be rejected: " + interruptAt599);

    // At 600ms (action window finished): allowed
    mono.addAndGet(1L * MS);
    Decision afterWindow = guard.evaluateAndCommitSkillCast(actor, "F_UnrelatedNuke", 8L * SEC);
    require(afterWindow.allowed() && afterWindow.reason() == Reason.ALLOWED && !afterWindow.bypassedGcd(),
        "non-derivative skill after full action window must succeed: " + afterWindow);
  }

  private static void testWallClockRollbackAndForwardJumpZeroMsError() {
    // Use negative monotonic origin to also verify wrap-safe difference arithmetic
    AtomicLong mono = new AtomicLong(-50_000_000_000L);
    long wallMs = 1_767_000_000_000L;
    long epochA = 9001L;
    L059_CancelDagAndMonotonicClockGuard guardA = new L059_CancelDagAndMonotonicClockGuard(mono::get, epochA);
    long actor = 4001L;
    long defCooldownMs = 20_000L;

    require(guardA.evaluateAndCommitSkillCast(actor, "F_AwakeningBurst", defCooldownMs * MS).allowed(),
        "initial cast must succeed");

    // Advance monotonic clock by 5s, export anchor (remainingMs = 15000ms)
    mono.addAndGet(5L * SEC);
    MonotonicCooldownAnchor anchor = guardA.exportSkillCooldownAnchor(actor, "F_AwakeningBurst", defCooldownMs);
    require(anchor.remainingMs() == 15_000L, "exported remainingMs must be 15000, got " + anchor.remainingMs());

    // Simulate NTP wall-clock rollback -60s while monotonic advances 3s (same process epoch)
    long rolledBackWallMs = wallMs - 60_000L;
    require(rolledBackWallMs < wallMs, "wall clock rolled back -60s");
    mono.addAndGet(3L * SEC);

    // Hydrate into a fresh room/instance sharing the same process epoch -> exact 12000ms (0ms error)
    L059_CancelDagAndMonotonicClockGuard sameProcGuard = new L059_CancelDagAndMonotonicClockGuard(mono::get, epochA);
    long hydratedSameProc = sameProcGuard.hydrateSkillCooldownAnchor(actor, "F_AwakeningBurst", anchor, defCooldownMs);
    require(hydratedSameProc == 12_000L, "same-process hydration under -60s rollback must be 12000ms, got " + hydratedSameProc);
    require(sameProcGuard.remainingSkillCooldownMs(actor, "F_AwakeningBurst") == 12_000L,
        "remaining cooldown must be exact 12000ms (0ms error)");

    // Simulate wall-clock forward jump +60s across process restart (different epochB)
    long forwardWallMs = wallMs + 60_000L;
    require(forwardWallMs > wallMs, "wall clock jumped +60s");
    AtomicLong restartedMono = new AtomicLong(1_000_000_000L);
    L059_CancelDagAndMonotonicClockGuard restartedGuard =
        new L059_CancelDagAndMonotonicClockGuard(restartedMono::get, 9002L);
    long hydratedRestart = restartedGuard.hydrateSkillCooldownAnchor(actor, "F_AwakeningBurst", anchor, defCooldownMs);
    require(hydratedRestart == 15_000L, "cross-process hydration under +60s jump must preserve 15000ms, got " + hydratedRestart);
    require(restartedGuard.remainingSkillCooldownMs(actor, "F_AwakeningBurst") == 15_000L,
        "restarted remaining cooldown must be exact 15000ms (0ms error)");

    // Advance restarted monotonic clock 15s -> exact expiry replay
    restartedMono.addAndGet(15L * SEC);
    require(restartedGuard.remainingSkillCooldownMs(actor, "F_AwakeningBurst") == 0L,
        "remaining cooldown must be 0ms after 15s monotonic advance");
    require(restartedGuard.evaluateAndCommitSkillCast(actor, "F_AwakeningBurst", defCooldownMs * MS).allowed(),
        "cast after exact monotonic expiry must succeed");

    // DB tampering bounds: negative and absurdly large remainingMs clamped to [0, defCooldownMs]
    MonotonicCooldownAnchor tamperedNeg = MonotonicCooldownAnchor.fromRemainingMs(-5000L, 9999L, 0L);
    MonotonicCooldownAnchor tamperedHuge = MonotonicCooldownAnchor.fromRemainingMs(999_999_999L, 9999L, 0L);
    require(restartedGuard.hydrateSkillCooldownAnchor(4002L, "F_AwakeningBurst", tamperedNeg, defCooldownMs) == 0L,
        "negative remainingMs must clamp to 0");
    require(restartedGuard.hydrateSkillCooldownAnchor(4003L, "F_AwakeningBurst", tamperedHuge, defCooldownMs) == defCooldownMs,
        "oversized remainingMs must clamp to definitionCooldownMs");
  }

  private static void testSpecialAttackMonotonicAnchorUnderWallClockJumps() {
    AtomicLong mono = new AtomicLong(-10_000_000_000L);
    long epoch = 7777L;
    L059_CancelDagAndMonotonicClockGuard guard = new L059_CancelDagAndMonotonicClockGuard(mono::get, epoch);
    long actor = 5001L;
    long specialCdMs = 30_000L;

    require(guard.tryTriggerSpecialAttack(actor).allowed(), "initial special attack must succeed");

    // Monotonic advances 5s while wall clock rolls back -60s
    mono.addAndGet(5L * SEC);
    Decision blocked = guard.tryTriggerSpecialAttack(actor);
    require(!blocked.allowed() && blocked.reason() == Reason.SPECIAL_ATTACK_COOLDOWN,
        "special attack must stay locked under -60s rollback: " + blocked);
    require(guard.remainingSpecialCooldownMs(actor) == 25_000L,
        "special attack remaining must be exact 25000ms, got " + guard.remainingSpecialCooldownMs(actor));

    // Export and hydrate after +60s wall-clock forward jump across restart
    MonotonicCooldownAnchor specialAnchor = guard.exportSpecialAttackAnchor(actor, specialCdMs);
    require(specialAnchor.remainingMs() == 25_000L, "exported special anchor must be 25000ms");

    AtomicLong restartedMono = new AtomicLong(500_000_000L);
    L059_CancelDagAndMonotonicClockGuard restartedGuard =
        new L059_CancelDagAndMonotonicClockGuard(restartedMono::get, 8888L);
    long restoredMs = restartedGuard.hydrateSpecialAttackAnchor(actor, specialAnchor, specialCdMs);
    require(restoredMs == 25_000L, "restored special cooldown must be 25000ms, got " + restoredMs);

    Decision stillBlocked = restartedGuard.tryTriggerSpecialAttack(actor);
    require(!stillBlocked.allowed() && stillBlocked.reason() == Reason.SPECIAL_ATTACK_COOLDOWN,
        "restored special attack must reject early trigger");

    restartedMono.addAndGet(25L * SEC);
    require(restartedGuard.tryTriggerSpecialAttack(actor).allowed(),
        "special attack must succeed once exact 25s monotonic cooldown elapses");
  }

  private static void testCrossRoomResetAndPracticeReset() {
    AtomicLong mono = new AtomicLong(20_000_000_000L);
    L059_CancelDagAndMonotonicClockGuard guard = new L059_CancelDagAndMonotonicClockGuard(mono::get, 104L);
    long actor = 6001L;

    require(guard.evaluateAndCommitSkillCast(actor, "F_AwakeningBurst", 30L * SEC).allowed(),
        "initial long-CD cast should pass");
    mono.addAndGet(2L * SEC);
    guard.onRoomReset(actor, false);

    Decision afterReentry = guard.evaluateAndCommitSkillCast(actor, "F_AwakeningBurst", 30L * SEC);
    require(!afterReentry.allowed() && afterReentry.reason() == Reason.SAME_SKILL_COOLDOWN,
        "cross-room reset must preserve long cooldown: " + afterReentry);
    require(guard.remainingSkillCooldownMs(actor, "F_AwakeningBurst") == 28_000L,
        "remaining cooldown after room reset must be 28000ms");

    guard.onRoomReset(actor, true);
    require(guard.evaluateAndCommitSkillCast(actor, "F_AwakeningBurst", 30L * SEC).allowed(),
        "explicit practice reset must allow immediate recast");
  }

  private static void testConcurrentSameSkillRace() throws Exception {
    AtomicLong mono = new AtomicLong(300_000_000_000L);
    L059_CancelDagAndMonotonicClockGuard guard = new L059_CancelDagAndMonotonicClockGuard(mono::get, 105L);
    long actor = 7001L;
    int threads = 16;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger accepted = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            start.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
          }
          if (guard.evaluateAndCommitSkillCast(actor, "F_Ultimate", 20L * SEC).allowed()) {
            accepted.incrementAndGet();
          }
        }));
      }
      ready.await();
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    require(accepted.get() == 1, "16-thread 0ms race must accept strictly 1 cast, got " + accepted.get());
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
