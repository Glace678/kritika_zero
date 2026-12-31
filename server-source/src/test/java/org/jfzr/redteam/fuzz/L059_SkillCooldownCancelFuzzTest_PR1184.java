package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.redteam.guards.L059_DeadlyGaugeAuthorityGuard;
import org.jfzr.redteam.guards.L059_DeadlyGaugeAuthorityGuard.ConsumeResult;
import org.jfzr.redteam.guards.L059_DeadlyGaugeAuthorityGuard.RejectReason;
import org.jfzr.redteam.guards.L059_DeadlyGaugeAuthorityGuard.ServerGaugeLedger;
import org.jfzr.redteam.guards.L059_DeadlyGaugeAuthorityGuard.ValidationResult;

/**
 * L059 EX deadly-gauge red-team fuzz & regression suite.
 *
 * <p>Verifies 100% rejection of 0ms burst fills, negative deltas / arbitrary resets, forged
 * reportedOld values, and out-of-range payloads, while confirming 100% acceptance for legitimate
 * server-hit charge + EX skill consumption loops.
 */
public final class L059_SkillCooldownCancelFuzzTest_PR1184 {
  private static final long BASE_NANOS = 1_000_000_000L;
  private static final long STEP_NANOS = 150_000_000L; // 150ms > 100ms min interval
  private static int assertions;

  private L059_SkillCooldownCancelFuzzTest_PR1184() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    testZeroMsBurstWithoutHitsRejected();
    testZeroMsBurstWithPreEarnedBudgetRateLimited();
    testNegativeDeltaAndArbitraryResetRejected();
    testForgedReportedOldAndOutOfRangeRejected();
    testStepCapAndOverflowClamping();
    testMonotonicClockRegressionRejected();
    testLegitimateHitChargeAndExConsumeLoop();
    testCharacterIsolationAndConcurrency();
    System.out.println(
        "L059_SkillCooldownCancelFuzzTest PASS (" + assertions + " assertions verified)");
  }

  private static void testZeroMsBurstWithoutHitsRejected() {
    L059_DeadlyGaugeAuthorityGuard guard = new L059_DeadlyGaugeAuthorityGuard();
    int charId = 1001;

    for (int i = 0; i < 10; i++) {
      long reportedOld = i * 100L;
      long reportedNew = (i + 1) * 100L;
      ValidationResult res =
          guard.validateClientDeadlyGaugeReport(charId, reportedOld, reportedNew, BASE_NANOS);
      check(!res.accepted(), "0ms burst packet #" + i + " without hits must be rejected");
      if (i == 0) {
        check(
            res.rejectReason() == RejectReason.INSUFFICIENT_HIT_BUDGET,
            "first packet without hits must fail INSUFFICIENT_HIT_BUDGET, got "
                + res.rejectReason());
      } else {
        check(
            res.rejectReason() == RejectReason.STALE_OR_FORGED_OLD_GAUGE,
            "subsequent forged-old burst packet must fail STALE_OR_FORGED_OLD_GAUGE, got "
                + res.rejectReason());
      }
      check(res.authoritativeGauge() == 0L, "authoritative gauge must remain unpolluted (0)");
    }

    ServerGaugeLedger snap = guard.snapshot(charId);
    check(snap.authoritativeGauge() == 0L, "final gauge after 0ms burst must be 0");
    check(snap.earnedHitBudget() == 0L, "final budget after 0ms burst must be 0");
  }

  private static void testZeroMsBurstWithPreEarnedBudgetRateLimited() {
    L059_DeadlyGaugeAuthorityGuard guard = new L059_DeadlyGaugeAuthorityGuard();
    int charId = 1002;
    long effective = guard.recordAuthoritativeHit(charId, 100L, 10L);
    check(effective == 1000L, "100 hits * 10 gain should clamp effective gauge to 1000");

    ValidationResult first = guard.validateClientDeadlyGaugeReport(charId, 0L, 100L, BASE_NANOS);
    check(first.accepted(), "first valid report within earned budget must be accepted");
    check(first.authoritativeGauge() == 100L, "gauge should advance to 100");
    check(first.remainingHitBudget() == 900L, "remaining budget should be 900");

    for (int i = 1; i < 10; i++) {
      ValidationResult burst =
          guard.validateClientDeadlyGaugeReport(charId, 100L, 200L, BASE_NANOS);
      check(!burst.accepted(), "0ms follow-up burst #" + i + " must be rate-limited");
      check(
          burst.rejectReason() == RejectReason.REPORT_RATE_LIMITED,
          "expected REPORT_RATE_LIMITED, got " + burst.rejectReason());
    }

    ServerGaugeLedger snap = guard.snapshot(charId);
    check(snap.authoritativeGauge() == 100L, "gauge must stay at 100 after 0ms burst");
    check(snap.earnedHitBudget() == 900L, "budget must remain untouched at 900");
  }

  private static void testNegativeDeltaAndArbitraryResetRejected() {
    L059_DeadlyGaugeAuthorityGuard guard = new L059_DeadlyGaugeAuthorityGuard();
    int charId = 1003;
    guard.recordAuthoritativeHit(charId, 20L, 10L);

    check(
        guard.validateClientDeadlyGaugeReport(charId, 0L, 100L, BASE_NANOS).accepted(),
        "legitimate charge to 100");
    check(
        guard
            .validateClientDeadlyGaugeReport(charId, 100L, 200L, BASE_NANOS + STEP_NANOS)
            .accepted(),
        "legitimate charge to 200");

    long t = BASE_NANOS + 2 * STEP_NANOS;
    ValidationResult zeroReset = guard.validateClientDeadlyGaugeReport(charId, 200L, 0L, t);
    check(!zeroReset.accepted(), "client arbitrary zeroing must be rejected");
    check(
        zeroReset.rejectReason() == RejectReason.NEGATIVE_DELTA_OR_RESET_FORBIDDEN,
        "expected NEGATIVE_DELTA_OR_RESET_FORBIDDEN for zero reset");

    ValidationResult partialRollback =
        guard.validateClientDeadlyGaugeReport(charId, 200L, 150L, t + STEP_NANOS);
    check(!partialRollback.accepted(), "client partial rollback must be rejected");
    check(
        partialRollback.rejectReason() == RejectReason.NEGATIVE_DELTA_OR_RESET_FORBIDDEN,
        "expected NEGATIVE_DELTA_OR_RESET_FORBIDDEN for partial rollback");

    ValidationResult forgedLowerNew =
        guard.validateClientDeadlyGaugeReport(charId, 0L, 50L, t + 2 * STEP_NANOS);
    check(!forgedLowerNew.accepted(), "reportedNew below authoritativeGauge must be rejected");
    check(
        forgedLowerNew.rejectReason() == RejectReason.NEGATIVE_DELTA_OR_RESET_FORBIDDEN,
        "expected NEGATIVE_DELTA_OR_RESET_FORBIDDEN when reportedNew < authoritativeGauge");

    check(guard.snapshot(charId).authoritativeGauge() == 200L, "gauge must remain 200");
  }

  private static void testForgedReportedOldAndOutOfRangeRejected() {
    L059_DeadlyGaugeAuthorityGuard guard = new L059_DeadlyGaugeAuthorityGuard();
    int charId = 1004;
    guard.recordAuthoritativeHit(charId, 15L, 10L);
    check(
        guard.validateClientDeadlyGaugeReport(charId, 0L, 100L, BASE_NANOS).accepted(),
        "initial valid report to 100");

    long t = BASE_NANOS + STEP_NANOS;
    ValidationResult forgedLowOld = guard.validateClientDeadlyGaugeReport(charId, 50L, 150L, t);
    check(!forgedLowOld.accepted(), "forged lower reportedOld must be rejected");
    check(
        forgedLowOld.rejectReason() == RejectReason.STALE_OR_FORGED_OLD_GAUGE,
        "expected STALE_OR_FORGED_OLD_GAUGE");

    ValidationResult forgedHighOld = guard.validateClientDeadlyGaugeReport(charId, 120L, 150L, t);
    check(!forgedHighOld.accepted(), "forged higher reportedOld must be rejected");
    check(
        forgedHighOld.rejectReason() == RejectReason.STALE_OR_FORGED_OLD_GAUGE,
        "expected STALE_OR_FORGED_OLD_GAUGE");

    ValidationResult negGauge = guard.validateClientDeadlyGaugeReport(charId, 100L, -1L, t);
    check(!negGauge.accepted() && negGauge.rejectReason() == RejectReason.GAUGE_OUT_OF_RANGE,
        "negative reportedNew must be rejected as GAUGE_OUT_OF_RANGE");

    ValidationResult overMax = guard.validateClientDeadlyGaugeReport(charId, 100L, 1001L, t);
    check(!overMax.accepted() && overMax.rejectReason() == RejectReason.GAUGE_OUT_OF_RANGE,
        "reportedNew > 1000 must be rejected as GAUGE_OUT_OF_RANGE");

    ValidationResult badChar = guard.validateClientDeadlyGaugeReport(0, 0L, 10L, t);
    check(!badChar.accepted() && badChar.rejectReason() == RejectReason.INVALID_CHARACTER_ID,
        "characterId <= 0 must be rejected");

    ServerGaugeLedger snap = guard.snapshot(charId);
    check(snap.authoritativeGauge() == 100L && snap.earnedHitBudget() == 50L,
        "rejected reports must not pollute gauge or hit budget");
  }

  private static void testStepCapAndOverflowClamping() {
    L059_DeadlyGaugeAuthorityGuard guard = new L059_DeadlyGaugeAuthorityGuard();
    int charId = 1005;
    long clamped = guard.recordAuthoritativeHit(charId, Long.MAX_VALUE, 10L);
    check(clamped == 1000L, "overflowing hitCount must clamp safely to 1000");

    ValidationResult hugeStep = guard.validateClientDeadlyGaugeReport(charId, 0L, 150L, BASE_NANOS);
    check(!hugeStep.accepted(), "delta > MAX_REPORT_STEP (100) must be rejected");
    check(
        hugeStep.rejectReason() == RejectReason.STEP_EXCEEDS_MAX,
        "expected STEP_EXCEEDS_MAX, got " + hugeStep.rejectReason());
  }

  private static void testMonotonicClockRegressionRejected() {
    L059_DeadlyGaugeAuthorityGuard guard = new L059_DeadlyGaugeAuthorityGuard();
    int charId = 1006;
    guard.recordAuthoritativeHit(charId, 20L, 10L);

    check(
        guard.validateClientDeadlyGaugeReport(charId, 0L, 50L, BASE_NANOS).accepted(),
        "first report at BASE_NANOS");
    ValidationResult backwards =
        guard.validateClientDeadlyGaugeReport(charId, 50L, 100L, BASE_NANOS - 1L);
    check(!backwards.accepted(), "backwards timestamp must be rejected");
    check(
        backwards.rejectReason() == RejectReason.NON_MONOTONIC_TIMESTAMP,
        "expected NON_MONOTONIC_TIMESTAMP, got " + backwards.rejectReason());
  }

  private static void testLegitimateHitChargeAndExConsumeLoop() {
    L059_DeadlyGaugeAuthorityGuard guard = new L059_DeadlyGaugeAuthorityGuard();
    int charId = 2001;
    long now = BASE_NANOS;

    // 10 legitimate waves: 10 non-EX hits (+100 budget) -> spaced client report -> reaches 1000.
    for (int wave = 0; wave < 10; wave++) {
      long expectedEffective = (wave + 1) * 100L;
      long eff = guard.recordAuthoritativeHit(charId, 10L, 10L);
      check(eff == expectedEffective, "effective gauge after wave " + wave + " must be " + expectedEffective);

      ValidationResult res =
          guard.validateClientDeadlyGaugeReport(charId, wave * 100L, expectedEffective, now);
      check(res.accepted(), "legitimate wave " + wave + " report must be accepted");
      check(res.authoritativeGauge() == expectedEffective, "gauge must advance to " + expectedEffective);
      check(res.remainingHitBudget() == 0L, "budget must be fully reconciled to 0");
      now += STEP_NANOS;
    }

    // Consume 10 EX skills (cost 100 each) down to 0.
    for (int cast = 1; cast <= 10; cast++) {
      ConsumeResult consumed = guard.consumeAuthoritativeGauge(charId, 100L);
      check(consumed.accepted(), "EX cast #" + cast + " must be accepted");
      check(consumed.remainingGauge() == 1000L - cast * 100L, "remaining gauge must match after cast #" + cast);
    }

    // 11th EX cast at 0 gauge must fail.
    ConsumeResult emptyCast = guard.consumeAuthoritativeGauge(charId, 100L);
    check(!emptyCast.accepted(), "EX cast at 0 gauge must be rejected");
    check(emptyCast.rejectReason() == RejectReason.INSUFFICIENT_GAUGE, "expected INSUFFICIENT_GAUGE");

    // Re-charge via server hits and consume directly without waiting for client report.
    guard.recordAuthoritativeHit(charId, 10L, 10L);
    ConsumeResult directConsume = guard.consumeAuthoritativeGauge(charId, 100L);
    check(directConsume.accepted() && directConsume.remainingGauge() == 0L,
        "server-side EX consumption must reconcile pending hit-earned budget");

    // Clear on stage exit.
    guard.recordAuthoritativeHit(charId, 5L, 10L);
    guard.clearCharacter(charId);
    check(guard.snapshot(charId).effectiveGauge() == 0L, "clearCharacter must reset ledger");
  }

  private static void testCharacterIsolationAndConcurrency() throws Exception {
    L059_DeadlyGaugeAuthorityGuard guard = new L059_DeadlyGaugeAuthorityGuard();
    int charA = 3001;
    int charB = 3002;

    guard.recordAuthoritativeHit(charA, 5L, 10L);
    check(
        guard.validateClientDeadlyGaugeReport(charA, 0L, 50L, BASE_NANOS).accepted(),
        "charA valid report");
    check(
        !guard.validateClientDeadlyGaugeReport(charB, 0L, 50L, BASE_NANOS).accepted(),
        "charB must not inherit charA hit budget");

    int threads = 8;
    int charConcurrent = 3003;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      final int workerId = t;
      futures.add(
          pool.submit(
              () -> {
                try {
                  start.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                for (int i = 0; i < 100; i++) {
                  guard.recordAuthoritativeHit(charConcurrent, 1L, 10L);
                  ServerGaugeLedger snap = guard.snapshot(charConcurrent);
                  long oldVal = snap.authoritativeGauge();
                  long target = Math.min(1000L, oldVal + 10L);
                  guard.validateClientDeadlyGaugeReport(
                      charConcurrent, oldVal, target, BASE_NANOS + (workerId * 1000L + i) * STEP_NANOS);
                }
              }));
    }
    start.countDown();
    for (Future<?> f : futures) {
      f.get();
    }
    pool.shutdown();

    ServerGaugeLedger finalSnap = guard.snapshot(charConcurrent);
    check(
        finalSnap.authoritativeGauge() >= 0L && finalSnap.authoritativeGauge() <= 1000L,
        "concurrent authoritativeGauge must stay within [0, 1000]");
    check(
        finalSnap.earnedHitBudget() >= 0L
            && finalSnap.authoritativeGauge() + finalSnap.earnedHitBudget() <= 1000L,
        "concurrent gauge + budget must stay within [0, 1000]");
  }
}
