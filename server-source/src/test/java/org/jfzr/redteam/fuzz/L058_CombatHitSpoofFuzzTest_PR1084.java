/* 【模块职责】验证 L058 鞭尸遥测、防溢出饱和治疗与暴击率滑窗告警的边界条件与随机模糊鲁棒性。
 * 【上游入口与下游输出】独立运行 main 入口，验证 L058_CombatTelemetryAndSafeMathGuard 与 CombatConsistencyValidator.health 协同契约。
 * 【线程模型与不变量】无数据库、无网络 IO；使用固定种子进行确定性 Fuzz 压测，断言所有极端值不产生负数溢出或误报。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅修改测试断言以匹配显式契约变更，不得弱化溢出与误报防护断言。
 */

package org.jfzr.redteam.fuzz;

import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L058_CombatTelemetryAndSafeMathGuard;
import org.jfzr.redteam.guards.L058_CombatTelemetryAndSafeMathGuard.CorpseHitReport;
import org.jfzr.redteam.guards.L058_CombatTelemetryAndSafeMathGuard.CritWindowReport;

public final class L058_CombatHitSpoofFuzzTest_PR1084 {
  private L058_CombatHitSpoofFuzzTest_PR1084() {}

  public static void main(String[] args) {
    testCorpseHitFiftyPostGraceTriggersTelemetry();
    testCorpseHitWithinGraceWindowNoFalsePositive();
    testSafeHealAfterExtremeValuesAndNoNegativeOverflow();
    testCritSlidingWindowFiftyConsecutiveAlerts();
    testCritSlidingWindowInsufficientSamplesAndRecovery();
    testDeterministicFuzzInvariants();
    System.out.println("L058_CombatHitSpoofFuzzTest: ALL PASSED");
  }

  private static void testCorpseHitFiftyPostGraceTriggersTelemetry() {
    var guard = new L058_CombatTelemetryAndSafeMathGuard();
    long deathNanos = 10_000_000_000L;
    long postGraceBase = deathNanos + TimeUnit.MILLISECONDS.toNanos(600L);

    long rejectedTamperCount = 0L;
    int telemetryCount = 0;
    for (int i = 0; i < 50; i++) {
      long hitNanos = postGraceBase + i * TimeUnit.MILLISECONDS.toNanos(25L);
      CorpseHitReport report = guard.recordCorpseHit(1001, 2002, deathNanos, hitNanos);
      assertTrue(!report.withinGraceWindow(), "600ms+ hit must be outside grace window");
      rejectedTamperCount += report.tamperIncrement();
      if (report.telemetryEmitted()) {
        telemetryCount++;
        assertTrue(!report.signal().allowedEvent(), "alert signal must not be OK");
        assertTrue(report.signal().kind() == Signal.Kind.RATE, "signal kind must be RATE");
      }
    }

    // Threshold is 5 -> hits 5..50 emit 46 tamper increments and telemetry events
    assertEquals(46L, rejectedTamperCount, "50 post-grace corpse hits must produce 46 tamper increments");
    assertEquals(46, telemetryCount, "50 post-grace corpse hits must emit 46 telemetry alerts");
  }

  private static void testCorpseHitWithinGraceWindowNoFalsePositive() {
    var guard = new L058_CombatTelemetryAndSafeMathGuard();
    long deathNanos = 50_000_000_000L;

    // 1) Hits within 0..500ms (including exact 500ms boundary) must be ignored as trailing hits
    long[] offsetsMs = {0L, 16L, 33L, 120L, 499L, 500L};
    for (long offsetMs : offsetsMs) {
      for (int repeat = 0; repeat < 10; repeat++) {
        long hitNanos = deathNanos + TimeUnit.MILLISECONDS.toNanos(offsetMs);
        CorpseHitReport report = guard.recordCorpseHit(1001, 3003, deathNanos, hitNanos);
        assertTrue(report.withinGraceWindow(), "hit within <= 500ms must be in grace window");
        assertEquals(0L, report.tamperIncrement(), "trailing hit must not increment tamper count");
        assertTrue(!report.telemetryEmitted(), "trailing hit must not emit telemetry");
        assertTrue(report.signal().allowedEvent(), "trailing hit signal must be Signal.OK");
      }
    }

    // 2) Out-of-order / pre-death timestamps must also never false-positive
    CorpseHitReport preDeath =
        guard.recordCorpseHit(1001, 3003, deathNanos, deathNanos - TimeUnit.MILLISECONDS.toNanos(50L));
    assertTrue(preDeath.withinGraceWindow(), "hitNanos < deathNanos must be ignored");
    assertEquals(0L, preDeath.tamperIncrement(), "pre-death hit must not increment tamper count");

    // 3) Extreme timestamp difference (negative deathNanos, positive hitNanos) must not overflow
    for (int i = 0; i < 5; i++) {
      CorpseHitReport extreme =
          guard.recordCorpseHit(1001, 3004, Long.MIN_VALUE + 10L, Long.MAX_VALUE - 10L);
      assertTrue(!extreme.withinGraceWindow(), "extreme elapsed time must exceed grace window");
      assertEquals(Long.MAX_VALUE, extreme.elapsedNanos(), "elapsed nanos must saturate");
    }
  }

  private static void testSafeHealAfterExtremeValuesAndNoNegativeOverflow() {
    // Reproduces VULN-4: expected=1000, deltaHp=Long.MAX_VALUE, maxAllowed=500
    long expected = 1000L;
    long maxAllowed = 500L;
    long after = L058_CombatTelemetryAndSafeMathGuard.safeHealAfter(expected, Long.MAX_VALUE, maxAllowed);
    assertEquals(Long.MAX_VALUE, after, "Long.MAX_VALUE heal must saturate at Long.MAX_VALUE");

    Signal healthSignal = CombatConsistencyValidator.health(expected, after, 0L, 0L, 0L, 0L, 0L);
    assertTrue(!healthSignal.allowedEvent(), "overflow-clamped heal must still trigger HP anomaly");
    assertTrue(healthSignal.observed() > 0.0, "observed health value must NOT distort to -1.0");
    assertEquals((double) Long.MAX_VALUE, healthSignal.observed(), "observed must reflect saturated value");

    // Normal heal within maxAllowed
    assertEquals(
        1000L,
        L058_CombatTelemetryAndSafeMathGuard.safeHealAfter(1000L, 400L, 500L),
        "normal heal within maxAllowed should return expected");

    // Moderate excess heal without overflow
    assertEquals(
        1100L,
        L058_CombatTelemetryAndSafeMathGuard.safeHealAfter(1000L, 600L, 500L),
        "moderate excess heal should match exact sum");

    // Negative deltaHp and Long.MIN_VALUE edge cases
    assertEquals(
        1000L,
        L058_CombatTelemetryAndSafeMathGuard.safeHealAfter(1000L, -100L, 500L),
        "negative deltaHp should return expected");
    assertEquals(
        1000L,
        L058_CombatTelemetryAndSafeMathGuard.safeHealAfter(1000L, Long.MIN_VALUE, 500L),
        "Long.MIN_VALUE deltaHp should return expected");
    assertEquals(
        0L,
        L058_CombatTelemetryAndSafeMathGuard.safeHealAfter(Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE),
        "all Long.MIN_VALUE must clamp to 0");
    assertEquals(
        Long.MAX_VALUE,
        L058_CombatTelemetryAndSafeMathGuard.safeHealAfter(Long.MIN_VALUE, Long.MAX_VALUE, Long.MIN_VALUE),
        "Long.MAX_VALUE deltaHp with negative bounds must saturate cleanly");
  }

  private static void testCritSlidingWindowFiftyConsecutiveAlerts() {
    var guard = new L058_CombatTelemetryAndSafeMathGuard();
    int charId = 9001;
    double expectedRate = 0.20;

    int alerts = 0;
    CritWindowReport last = null;
    for (int i = 1; i <= 50; i++) {
      last = guard.recordCritOutcome(charId, true, expectedRate);
      if (i < 30) {
        assertTrue(!last.alertTriggered(), "sampleCount < 30 must never trigger alert");
        assertTrue(last.signal().allowedEvent(), "sampleCount < 30 signal must be Signal.OK");
      } else {
        assertTrue(last.alertTriggered(), "100% crit at sampleCount >= 30 must trigger alert");
        assertTrue(!last.signal().allowedEvent(), "alert signal must not be Signal.OK");
        alerts++;
      }
    }
    assertTrue(last != null, "last report must not be null");
    assertEquals(50, last.sampleCount(), "window should hold 50 samples");
    assertEquals(50, last.critCount(), "all 50 samples should be crits");
    assertEquals(1.0, last.observedRate(), "observed crit rate should be 1.0");
    assertEquals(21, alerts, "samples 30..50 should each raise an alert (21 total)");
  }

  private static void testCritSlidingWindowInsufficientSamplesAndRecovery() {
    var guard = new L058_CombatTelemetryAndSafeMathGuard();

    // 1) 29 consecutive crits (< 30) -> zero false positives
    for (int i = 0; i < 29; i++) {
      CritWindowReport report = guard.recordCritOutcome(7001, true, 0.10);
      assertTrue(!report.alertTriggered(), "29 samples must not alert");
    }

    // 2) Legitimate 100% crit build (expectedRate = 1.0) -> zero false positives
    for (int i = 0; i < 50; i++) {
      CritWindowReport report = guard.recordCritOutcome(7002, true, 1.0);
      assertTrue(!report.alertTriggered(), "100% expected crit rate must not alert");
    }

    // 3) Normal 20% crit stream -> zero false positives
    for (int i = 0; i < 50; i++) {
      boolean isCrit = (i % 5) == 0;
      CritWindowReport report = guard.recordCritOutcome(7003, isCrit, 0.20);
      assertTrue(!report.alertTriggered(), "normal 20% crit stream must not alert");
    }

    // 4) Sliding window recovery: 35 crits (alerts) followed by 40 non-crits (recovers)
    CritWindowReport peak = null;
    for (int i = 0; i < 35; i++) {
      peak = guard.recordCritOutcome(7004, true, 0.20);
    }
    assertTrue(peak != null && peak.alertTriggered(), "35 consecutive crits must alert");

    CritWindowReport recovered = null;
    for (int i = 0; i < 40; i++) {
      recovered = guard.recordCritOutcome(7004, false, 0.20);
    }
    assertTrue(recovered != null && !recovered.alertTriggered(), "window must recover after 40 non-crits");
    assertEquals(10, recovered.critCount(), "last 50 samples should contain 10 crits");
  }

  private static void testDeterministicFuzzInvariants() {
    var guard = new L058_CombatTelemetryAndSafeMathGuard();
    Random rng = new Random(0x0058_2026L ^ 0x5EEDL);
    long[] extremeLongs = {
      Long.MIN_VALUE, Long.MIN_VALUE + 1L, -1000L, -1L, 0L, 1L, 500L, Long.MAX_VALUE - 1L, Long.MAX_VALUE
    };

    for (long expected : extremeLongs) {
      for (long deltaHp : extremeLongs) {
        for (long maxAllowed : extremeLongs) {
          long after = L058_CombatTelemetryAndSafeMathGuard.safeHealAfter(expected, deltaHp, maxAllowed);
          assertTrue(after >= 0L, "safeHealAfter must never return negative");
        }
      }
    }

    for (int i = 0; i < 2000; i++) {
      long expected = rng.nextLong();
      long deltaHp = rng.nextLong();
      long maxAllowed = rng.nextLong();
      long after = L058_CombatTelemetryAndSafeMathGuard.safeHealAfter(expected, deltaHp, maxAllowed);
      assertTrue(after >= 0L, "fuzzed safeHealAfter must never be negative");

      double expectedRate = switch (i % 6) {
        case 0 -> Double.NaN;
        case 1 -> Double.POSITIVE_INFINITY;
        case 2 -> Double.NEGATIVE_INFINITY;
        case 3 -> -0.5;
        case 4 -> 1.5;
        default -> rng.nextDouble();
      };
      CritWindowReport crit = guard.recordCritOutcome(8000 + (i % 16), rng.nextBoolean(), expectedRate);
      assertTrue(Double.isFinite(crit.observedRate()), "observedRate must be finite");
      assertTrue(Double.isFinite(crit.expectedRate()), "expectedRate must be finite");
      assertTrue(Double.isFinite(crit.zScore()), "zScore must be finite");

      long deathNanos = rng.nextLong();
      long hitNanos = rng.nextLong();
      CorpseHitReport corpse = guard.recordCorpseHit(100 + (i % 8), 200 + (i % 8), deathNanos, hitNanos);
      assertTrue(corpse.elapsedNanos() >= 0L, "elapsedNanos must never be negative");
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void assertEquals(double expected, double actual, String message) {
    if (Double.compare(expected, actual) != 0) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
