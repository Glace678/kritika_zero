package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.redteam.guards.L059_UnifiedExGaugeGuard;
import org.jfzr.redteam.guards.L059_UnifiedExGaugeGuard.AuditResult;
import org.jfzr.redteam.guards.L059_UnifiedExGaugeGuard.ChargeResult;
import org.jfzr.redteam.guards.L059_UnifiedExGaugeGuard.ConsumeChannel;
import org.jfzr.redteam.guards.L059_UnifiedExGaugeGuard.ConsumeResult;
import org.jfzr.redteam.guards.L059_UnifiedExGaugeGuard.RejectReason;

/**
 * L059 EX gauge double-spend and client-zeroing adversarial fuzz & regression suite.
 *
 * <p>Verifies 100% interception of EX skill + special attack double-spend sequences, concurrent
 * atomic consumption without negative balances, negative/NaN/overflow injections, client
 * OP_DEADLY_GAUGE zeroing/inflation packets, awakening-period charge blocking, and 100% pass for
 * legitimate hit-charge + EX/special-attack consumption loops.
 */
public final class L059_ExGaugeDoubleSpendFuzzTest {
  private static final long BASE_MS = 1_700_000_000_000L;
  private static int assertions;

  private L059_ExGaugeDoubleSpendFuzzTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    testDoubleSpendExThenSpecialAttackBlocked();
    testDoubleSpendSpecialAttackThenExBlocked();
    testConcurrentAtomicDeductionNeverNegative();
    testNegativeNaNInfinityAndOverflowInjectionBlocked();
    testClientDeadlyGaugeZeroingAndInflationReadOnlyAudit();
    testAwakeningPeriodNoChargeRule();
    testStageTransitionSettlementAndCharacterIsolation();
    testLegitimateHitChargeAndSingleConsumeRegression();
    System.out.println(
        "L059_ExGaugeDoubleSpendFuzzTest PASS (" + assertions + " assertions verified)");
  }

  private static void testDoubleSpendExThenSpecialAttackBlocked() {
    L059_UnifiedExGaugeGuard guard = new L059_UnifiedExGaugeGuard();
    int charId = 5901;

    for (int hit = 0; hit < 10; hit++) {
      ChargeResult charged = guard.recordAuthoritativeHit(charId, 1L, 10L, BASE_MS + hit * 100L);
      check(charged.accepted(), "non-EX hit #" + hit + " must charge");
    }
    check(guard.currentGauge(charId) == 100L, "10 hits must yield exactly 100 EX gauge");

    ConsumeResult exCast = guard.consumeForExSkill(charId, 100.0);
    check(exCast.accepted(), "first consumption via EX skill must succeed");
    check(exCast.channel() == ConsumeChannel.EX_SKILL, "channel must be EX_SKILL");
    check(exCast.remainingGauge() == 0L, "remaining gauge after EX skill must be 0");

    ConsumeResult doubleSpend = guard.consumeForSpecialAttack(charId, 100L);
    check(!doubleSpend.accepted(), "second consumption via special attack must be rejected");
    check(
        doubleSpend.rejectReason() == RejectReason.INSUFFICIENT_EX_GAUGE,
        "expected INSUFFICIENT_EX_GAUGE, got " + doubleSpend.rejectReason());
    check(doubleSpend.remainingGauge() == 0L, "gauge must remain 0 after rejected double-spend");
    check(guard.currentGauge(charId) == 0L, "authoritative ledger must remain 0");
  }

  private static void testDoubleSpendSpecialAttackThenExBlocked() {
    L059_UnifiedExGaugeGuard guard = new L059_UnifiedExGaugeGuard();
    int charId = 5902;

    ChargeResult charged = guard.recordAuthoritativeHit(charId, 10L, 10L, BASE_MS);
    check(charged.accepted() && charged.currentGauge() == 100L, "charge to 100 EX gauge");

    ConsumeResult special = guard.consumeForSpecialAttack(charId);
    check(special.accepted(), "first consumption via special attack must succeed");
    check(special.channel() == ConsumeChannel.SPECIAL_ATTACK, "channel must be SPECIAL_ATTACK");
    check(special.remainingGauge() == 0L, "remaining gauge after special attack must be 0");

    ConsumeResult doubleSpend = guard.consumeForExSkill(charId, 100.0);
    check(!doubleSpend.accepted(), "second consumption via EX skill must be rejected");
    check(
        doubleSpend.rejectReason() == RejectReason.INSUFFICIENT_EX_GAUGE,
        "expected INSUFFICIENT_EX_GAUGE, got " + doubleSpend.rejectReason());
    check(guard.currentGauge(charId) == 0L, "authoritative ledger must remain 0");
  }

  private static void testConcurrentAtomicDeductionNeverNegative() throws Exception {
    L059_UnifiedExGaugeGuard guard = new L059_UnifiedExGaugeGuard();

    // Round 1: 16 threads race EX skill & special attack against a single 100-point balance.
    int charSingle = 5903;
    guard.recordAuthoritativeHit(charSingle, 10L, 10L, BASE_MS);
    runConcurrentConsumeRace(guard, charSingle, 16, 1);

    // Round 2: 32 threads race EX skill & special attack against a full 1000-point balance.
    int charFull = 5904;
    guard.recordAuthoritativeHit(charFull, 100L, 10L, BASE_MS);
    check(guard.currentGauge(charFull) == 1000L, "full gauge must be 1000");
    runConcurrentConsumeRace(guard, charFull, 32, 10);
  }

  private static void runConcurrentConsumeRace(
      L059_UnifiedExGaugeGuard guard, int charId, int threads, int expectedWinners)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger winners = new AtomicInteger();
    List<Future<ConsumeResult>> futures = new ArrayList<>();

    try {
      for (int i = 0; i < threads; i++) {
        final boolean useExSkill = (i % 2 == 0);
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  start.await();
                  ConsumeResult res =
                      useExSkill
                          ? guard.consumeForExSkill(charId, 100.0)
                          : guard.consumeForSpecialAttack(charId, 100L);
                  if (res.accepted()) {
                    winners.incrementAndGet();
                  }
                  return res;
                }));
      }
      ready.await();
      start.countDown();

      for (Future<ConsumeResult> f : futures) {
        ConsumeResult res = f.get();
        check(res.remainingGauge() >= 0L, "concurrent deduction must never produce negative gauge");
        if (!res.accepted()) {
          check(
              res.rejectReason() == RejectReason.INSUFFICIENT_EX_GAUGE,
              "losing racer must fail with INSUFFICIENT_EX_GAUGE, got " + res.rejectReason());
        }
      }
    } finally {
      pool.shutdownNow();
    }

    check(
        winners.get() == expectedWinners,
        "expected exactly " + expectedWinners + " winners, got " + winners.get());
    check(guard.currentGauge(charId) == 0L, "final gauge after race must be exactly 0");
  }

  private static void testNegativeNaNInfinityAndOverflowInjectionBlocked() {
    L059_UnifiedExGaugeGuard guard = new L059_UnifiedExGaugeGuard();
    int charId = 5905;
    guard.recordAuthoritativeHit(charId, 20L, 10L, BASE_MS);
    check(guard.currentGauge(charId) == 200L, "initial gauge should be 200");

    // Invalid double EX costs: NaN, +Inf, -Inf, negative, zero, above MAX_GAUGE.
    double[] badDoubleCosts = {
      Double.NaN,
      Double.POSITIVE_INFINITY,
      Double.NEGATIVE_INFINITY,
      -100.0,
      -0.01,
      0.0,
      1000.01,
      Double.MAX_VALUE
    };
    for (double badCost : badDoubleCosts) {
      ConsumeResult res = guard.consumeForExSkill(charId, badCost);
      check(!res.accepted(), "malicious double cost " + badCost + " must be rejected");
      check(
          res.rejectReason() == RejectReason.INVALID_COST,
          "expected INVALID_COST for " + badCost + ", got " + res.rejectReason());
    }

    // Invalid integer costs for EX skill and special attack.
    long[] badLongCosts = {Long.MIN_VALUE, -100L, -1L, 0L, 1001L, Long.MAX_VALUE};
    for (long badCost : badLongCosts) {
      ConsumeResult exRes = guard.consumeForExSkill(charId, badCost);
      check(
          !exRes.accepted() && exRes.rejectReason() == RejectReason.INVALID_COST,
          "malicious EX long cost " + badCost + " must fail INVALID_COST");
      ConsumeResult spRes = guard.consumeForSpecialAttack(charId, badCost);
      check(
          !spRes.accepted() && spRes.rejectReason() == RejectReason.INVALID_COST,
          "malicious special attack long cost " + badCost + " must fail INVALID_COST");
    }

    // Invalid hit counts & gains must not mutate gauge.
    check(
        !guard.recordAuthoritativeHit(charId, 0L, 10L, BASE_MS).accepted(),
        "0 hits must be rejected");
    check(
        !guard.recordAuthoritativeHit(charId, -5L, 10L, BASE_MS).accepted(),
        "negative hits must be rejected");
    check(
        !guard.recordAuthoritativeHit(charId, Long.MIN_VALUE, 10L, BASE_MS).accepted(),
        "Long.MIN_VALUE hits must be rejected");
    check(
        !guard.recordAuthoritativeHit(charId, 1L, -10L, BASE_MS).accepted(),
        "negative gainPerHit must be rejected");
    check(guard.currentGauge(charId) == 200L, "invalid inputs must leave gauge unpolluted at 200");

    // Overflowing positive hits must clamp cleanly to MAX_GAUGE (1000).
    ChargeResult clamped = guard.recordAuthoritativeHit(charId, Long.MAX_VALUE, 10L, BASE_MS);
    check(clamped.accepted(), "overflowing positive hit count should clamp safely");
    check(clamped.currentGauge() == 1000L, "clamped gauge must equal MAX_GAUGE (1000)");
    check(clamped.deltaApplied() == 800L, "delta applied from 200 to 1000 must be 800");

    // Invalid character IDs.
    check(
        guard.recordAuthoritativeHit(0, 1L, 10L, BASE_MS).rejectReason()
            == RejectReason.INVALID_CHARACTER_ID,
        "charId=0 charge must fail INVALID_CHARACTER_ID");
    check(
        guard.consumeForExSkill(-1, 100.0).rejectReason() == RejectReason.INVALID_CHARACTER_ID,
        "charId=-1 EX consume must fail INVALID_CHARACTER_ID");
    check(
        guard.consumeForSpecialAttack(0, 100L).rejectReason() == RejectReason.INVALID_CHARACTER_ID,
        "charId=0 special consume must fail INVALID_CHARACTER_ID");
    check(
        guard.auditClientDeadlyGaugeReport(0, 0L, 0L).rejectReason()
            == RejectReason.INVALID_CHARACTER_ID,
        "charId=0 audit must fail INVALID_CHARACTER_ID");
  }

  private static void testClientDeadlyGaugeZeroingAndInflationReadOnlyAudit() {
    L059_UnifiedExGaugeGuard guard = new L059_UnifiedExGaugeGuard();
    int charId = 5906;
    guard.recordAuthoritativeHit(charId, 30L, 10L, BASE_MS);
    check(guard.currentGauge(charId) == 300L, "server gauge initialized to 300");

    // Client arbitrary zeroing (300 -> 0) and partial rollback (300 -> 150, 0 -> 100).
    AuditResult zeroing = guard.auditClientDeadlyGaugeReport(charId, 300L, 0L);
    check(!zeroing.accepted() && !zeroing.mutated(), "client zeroing must be rejected without mutation");
    check(
        zeroing.rejectReason() == RejectReason.CLIENT_GAUGE_DECREASE_OR_RESET_FORBIDDEN,
        "expected CLIENT_GAUGE_DECREASE_OR_RESET_FORBIDDEN, got " + zeroing.rejectReason());
    check(zeroing.authoritativeGauge() == 300L, "authoritative gauge must remain 300");

    AuditResult rollback = guard.auditClientDeadlyGaugeReport(charId, 300L, 150L);
    check(
        !rollback.accepted()
            && !rollback.mutated()
            && rollback.rejectReason() == RejectReason.CLIENT_GAUGE_DECREASE_OR_RESET_FORBIDDEN,
        "client partial rollback must be rejected without mutation");

    // Client positive inflation (300 -> 400, 300 -> 1000).
    AuditResult inflate = guard.auditClientDeadlyGaugeReport(charId, 300L, 400L);
    check(
        !inflate.accepted()
            && !inflate.mutated()
            && inflate.rejectReason() == RejectReason.CLIENT_GAUGE_INCREASE_FORBIDDEN,
        "client gauge increase must be rejected without mutation");

    AuditResult maxBurst = guard.auditClientDeadlyGaugeReport(charId, 300L, 1000L);
    check(
        !maxBurst.accepted()
            && !maxBurst.mutated()
            && maxBurst.rejectReason() == RejectReason.CLIENT_GAUGE_INCREASE_FORBIDDEN,
        "client burst to 1000 must be rejected without mutation");

    // Out-of-range values.
    AuditResult negNew = guard.auditClientDeadlyGaugeReport(charId, 300L, -1L);
    check(
        !negNew.accepted() && negNew.rejectReason() == RejectReason.GAUGE_OUT_OF_RANGE,
        "negative reportedNew must fail GAUGE_OUT_OF_RANGE");

    AuditResult overNew = guard.auditClientDeadlyGaugeReport(charId, 300L, 1001L);
    check(
        !overNew.accepted() && overNew.rejectReason() == RejectReason.GAUGE_OUT_OF_RANGE,
        "reportedNew > 1000 must fail GAUGE_OUT_OF_RANGE");

    AuditResult badOld = guard.auditClientDeadlyGaugeReport(charId, -5L, 300L);
    check(
        !badOld.accepted() && badOld.rejectReason() == RejectReason.INVALID_REPORTED_OLD,
        "negative reportedOld must fail INVALID_REPORTED_OLD");

    // Read-only matching echo (reportedNew == serverGauge) accepted without mutation.
    AuditResult syncEcho = guard.auditClientDeadlyGaugeReport(charId, 290L, 300L);
    check(syncEcho.accepted() && !syncEcho.mutated(), "matching sync echo accepted read-only");
    check(syncEcho.authoritativeGauge() == 300L, "authoritative gauge stays 300");

    // Verify zero pollution after full attack sequence.
    check(guard.currentGauge(charId) == 300L, "server gauge must be completely unpolluted at 300");
  }

  private static void testAwakeningPeriodNoChargeRule() {
    L059_UnifiedExGaugeGuard guard = new L059_UnifiedExGaugeGuard();
    int charId = 5907;

    guard.recordAuthoritativeHit(charId, 10L, 10L, BASE_MS);
    check(guard.currentGauge(charId) == 100L, "initial charge to 100");

    // Enter awakening mode for 30 seconds.
    guard.setAwakeningActive(charId, true, BASE_MS, 30_000L);
    ChargeResult duringAwakening =
        guard.recordAuthoritativeHit(charId, 5L, 10L, BASE_MS + 10_000L);
    check(!duringAwakening.accepted(), "hits during active awakening must not charge gauge");
    check(
        duringAwakening.rejectReason() == RejectReason.AWAKENING_ACTIVE_CHARGE_BLOCKED,
        "expected AWAKENING_ACTIVE_CHARGE_BLOCKED, got " + duringAwakening.rejectReason());
    check(guard.currentGauge(charId) == 100L, "gauge must stay unchanged during awakening");

    // After expiry, hits resume charging normally.
    ChargeResult afterExpiry = guard.recordAuthoritativeHit(charId, 5L, 10L, BASE_MS + 30_001L);
    check(afterExpiry.accepted(), "hits after awakening expiry must resume charging");
    check(afterExpiry.currentGauge() == 150L, "gauge must advance to 150 after awakening expires");
  }

  private static void testStageTransitionSettlementAndCharacterIsolation() {
    L059_UnifiedExGaugeGuard guard = new L059_UnifiedExGaugeGuard();
    int charA = 5908;
    int charB = 5909;

    guard.recordAuthoritativeHit(charA, 25L, 10L, BASE_MS);
    guard.recordAuthoritativeHit(charB, 15L, 10L, BASE_MS);
    check(guard.currentGauge(charA) == 250L && guard.currentGauge(charB) == 150L,
        "characters must maintain isolated EX ledgers");

    // Stage transition with resetGauge=false clears awakening state while preserving gauge.
    guard.setAwakeningActive(charA, true, BASE_MS, 30_000L);
    guard.onStageTransition(charA, false);
    check(!guard.snapshot(charA).awakeningActive(), "stage transition must clear awakening mode");
    check(guard.currentGauge(charA) == 250L, "non-resetting transition preserves authoritative gauge");

    // Stage transition with resetGauge=true resets charA without affecting charB.
    guard.onStageTransition(charA, true);
    check(guard.currentGauge(charA) == 0L, "resetting transition clears charA gauge to 0");
    check(guard.currentGauge(charB) == 150L, "charA reset must not affect charB");
  }

  private static void testLegitimateHitChargeAndSingleConsumeRegression() {
    L059_UnifiedExGaugeGuard guard = new L059_UnifiedExGaugeGuard();
    int charId = 5910;

    // 100 non-EX hits (+10 each) reaches exact 1000 cap.
    for (int i = 1; i <= 100; i++) {
      ChargeResult c = guard.recordAuthoritativeHit(charId, 1L);
      check(c.accepted() && c.currentGauge() == i * 10L, "hit #" + i + " must reach " + (i * 10L));
    }
    // 101st hit clamps at 1000.
    ChargeResult capHit = guard.recordAuthoritativeHit(charId, 1L);
    check(capHit.accepted() && capHit.currentGauge() == 1000L && capHit.deltaApplied() == 0L,
        "hit at cap must clamp at 1000 with delta 0");

    // Alternate 5 EX skill casts and 5 special attack casts (total 10 * 100 = 1000).
    for (int i = 0; i < 5; i++) {
      ConsumeResult ex = guard.consumeForExSkill(charId, 100.0);
      check(ex.accepted(), "legitimate EX cast #" + i + " must succeed");
      ConsumeResult sp = guard.consumeForSpecialAttack(charId, 100L);
      check(sp.accepted(), "legitimate special attack #" + i + " must succeed");
    }
    check(guard.currentGauge(charId) == 0L, "10 legitimate 100-cost consumptions drain 1000 to 0");

    // 11th consumption must fail.
    ConsumeResult depleted = guard.consumeForExSkill(charId, 100.0);
    check(
        !depleted.accepted() && depleted.rejectReason() == RejectReason.INSUFFICIENT_EX_GAUGE,
        "11th consumption at 0 gauge must fail INSUFFICIENT_EX_GAUGE");
  }
}
