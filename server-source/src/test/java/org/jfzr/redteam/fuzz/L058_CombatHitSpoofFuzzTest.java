// 【模块职责】验证 L058_FairPlayPolicyGuard 的默认开启策略、显式关闭降级、连续超额耗能拦截与合法自然回复场景。
// 【上游入口与下游输出】独立红队模糊与回归测试入口，调用 L058_FairPlayPolicyGuard 输出断言计数并以退出码反馈结果。
// 【线程模型与不变量】单线程确定性执行，所有 JVM 系统属性在 finally 块中无损恢复，不污染外部环境。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L058_FairPlayPolicyGuard 后必须编译并执行本测试保持 0 退出码。

package org.jfzr.redteam.fuzz;

import java.util.Random;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L058_FairPlayPolicyGuard;
import org.jfzr.redteam.guards.L058_FairPlayPolicyGuard.EnergyDecision;

public final class L058_CombatHitSpoofFuzzTest {
  private static int assertions;

  public static void main(String[] args) {
    testFailClosedDefaultPolicy();
    testExplicitFalseDegradation();
    testConsecutiveExcessiveEnergyCastBlocked();
    testLegitimateMpConsumptionAndNaturalRegen();
    testBoundaryAndOverflowSafety();
    testDeterministicFuzzEnergyConservation();
    System.out.println("PASS L058_CombatHitSpoofFuzzTest (" + assertions + " assertions)");
  }

  private static void testFailClosedDefaultPolicy() {
    String prevEnforce = System.getProperty(L058_FairPlayPolicyGuard.FAIRPLAY_ENFORCE_PROP);
    String prevReports = System.getProperty(L058_FairPlayPolicyGuard.ENFORCE_REPORTS_PROP);
    try {
      System.clearProperty(L058_FairPlayPolicyGuard.FAIRPLAY_ENFORCE_PROP);
      System.clearProperty(L058_FairPlayPolicyGuard.ENFORCE_REPORTS_PROP);

      check(
          L058_FairPlayPolicyGuard.isEnforcementEnabled(null, true),
          "null fairplayEnforce with tuningDefault=true must default to true");
      check(
          L058_FairPlayPolicyGuard.isEnforcementEnabled("", true),
          "empty fairplayEnforce with tuningDefault=true must default to true");
      check(
          L058_FairPlayPolicyGuard.isEnforcementEnabled("   ", true),
          "blank fairplayEnforce with tuningDefault=true must default to true");
      check(
          L058_FairPlayPolicyGuard.isEnforcementEnabled("true", true),
          "explicit true fairplayEnforce with tuningDefault=true must be true");
      check(
          L058_FairPlayPolicyGuard.isEnforcementEnabled("unexpected", true),
          "unrecognized fairplayEnforce value must fail closed to true");
      check(
          L058_FairPlayPolicyGuard.isEnforcementEnabled(true),
          "default JVM env isEnforcementEnabled(true) must be true");

      check(
          L058_FairPlayPolicyGuard.isReportEnforceEnabled(null),
          "null enforceReports must default to true");
      check(
          L058_FairPlayPolicyGuard.isReportEnforceEnabled(""),
          "empty enforceReports must default to true");
      check(
          L058_FairPlayPolicyGuard.isReportEnforceEnabled("   "),
          "blank enforceReports must default to true");
      check(
          L058_FairPlayPolicyGuard.isReportEnforceEnabled("true"),
          "explicit true enforceReports must be true");
      check(
          L058_FairPlayPolicyGuard.isReportEnforceEnabled("invalid"),
          "unrecognized enforceReports value must fail closed to true");
      check(
          L058_FairPlayPolicyGuard.isReportEnforceEnabled(),
          "default JVM env isReportEnforceEnabled() must be true");
    } finally {
      restoreProperty(L058_FairPlayPolicyGuard.FAIRPLAY_ENFORCE_PROP, prevEnforce);
      restoreProperty(L058_FairPlayPolicyGuard.ENFORCE_REPORTS_PROP, prevReports);
    }
  }

  private static void testExplicitFalseDegradation() {
    String prevEnforce = System.getProperty(L058_FairPlayPolicyGuard.FAIRPLAY_ENFORCE_PROP);
    String prevReports = System.getProperty(L058_FairPlayPolicyGuard.ENFORCE_REPORTS_PROP);
    try {
      check(
          !L058_FairPlayPolicyGuard.isEnforcementEnabled("false", true),
          "explicit false must disable enforcement");
      check(
          !L058_FairPlayPolicyGuard.isEnforcementEnabled("FALSE", true),
          "case-insensitive FALSE must disable enforcement");
      check(
          !L058_FairPlayPolicyGuard.isEnforcementEnabled("  false  ", true),
          "trimmed false must disable enforcement");
      check(
          !L058_FairPlayPolicyGuard.isEnforcementEnabled(null, false),
          "tuningDefault=false must disable enforcement when prop is unset");
      check(
          !L058_FairPlayPolicyGuard.isEnforcementEnabled("true", false),
          "tuningDefault=false must disable enforcement even when prop is true");

      check(
          !L058_FairPlayPolicyGuard.isReportEnforceEnabled("false"),
          "explicit false must disable report enforcement");
      check(
          !L058_FairPlayPolicyGuard.isReportEnforceEnabled("FALSE"),
          "case-insensitive FALSE must disable report enforcement");
      check(
          !L058_FairPlayPolicyGuard.isReportEnforceEnabled(" false "),
          "trimmed false must disable report enforcement");

      System.setProperty(L058_FairPlayPolicyGuard.FAIRPLAY_ENFORCE_PROP, "false");
      System.setProperty(L058_FairPlayPolicyGuard.ENFORCE_REPORTS_PROP, "false");
      check(
          !L058_FairPlayPolicyGuard.isEnforcementEnabled(true),
          "JVM -Djfzr.p9.fairplayEnforce=false must degrade gracefully");
      check(
          !L058_FairPlayPolicyGuard.isReportEnforceEnabled(),
          "JVM -Djfzr.p9.enforceReports=false must degrade gracefully");
    } finally {
      restoreProperty(L058_FairPlayPolicyGuard.FAIRPLAY_ENFORCE_PROP, prevEnforce);
      restoreProperty(L058_FairPlayPolicyGuard.ENFORCE_REPORTS_PROP, prevReports);
    }
  }

  private static void testConsecutiveExcessiveEnergyCastBlocked() {
    // Repro VULN-4: two consecutive 900_000_000L casts from a 1_000_000_000L pool.
    // Previously FairPlayReportBridge.checkSkillCast auto-replenished 1_000_000_000L before cast #2.
    long poolMax = 1_000_000_000L;
    long hugeCost = 900_000_000L;
    EnergyDecision first =
        L058_FairPlayPolicyGuard.evaluateSkillEnergy(poolMax, poolMax, hugeCost, 0L, 50L);
    check(first.allowed(), "first 9e8 cast within 1e9 pool is allowed");
    check(first.signal() == Signal.OK, "first cast produces Signal.OK");
    check(first.remainingEnergy() == 100_000_000L, "remaining energy after first cast is 1e8");

    EnergyDecision second =
        L058_FairPlayPolicyGuard.evaluateSkillEnergy(
            first.remainingEnergy(), poolMax, hugeCost, 100L, 50L);
    check(!second.allowed(), "second consecutive 9e8 cast must be blocked without 1e9 refill");
    check(
        second.signal().kind() == Signal.Kind.RESOURCE,
        "blocked cast must emit Signal.Kind.RESOURCE");
    check(
        !second.signal().allowedEvent(),
        "RESOURCE signal must report allowedEvent() == false");
    check(
        second.remainingEnergy() == 100_000_005L,
        "blocked cast must preserve real post-regen energy without virtual replenishment");

    // Realistic character MP pool (e.g. 1000 MP): both 9e8 casts must be blocked 100%.
    long realMaxMp = 1_000L;
    EnergyDecision spoof1 =
        L058_FairPlayPolicyGuard.evaluateSkillEnergy(realMaxMp, realMaxMp, hugeCost, 0L, 25L);
    EnergyDecision spoof2 =
        L058_FairPlayPolicyGuard.evaluateSkillEnergy(
            spoof1.remainingEnergy(), realMaxMp, hugeCost, 500L, 25L);
    check(!spoof1.allowed() && spoof1.signal().kind() == Signal.Kind.RESOURCE, "spoof1 blocked");
    check(!spoof2.allowed() && spoof2.signal().kind() == Signal.Kind.RESOURCE, "spoof2 blocked");
  }

  private static void testLegitimateMpConsumptionAndNaturalRegen() {
    long maxMp = 1_000L;
    long regenPerSec = 50L;

    EnergyDecision cast1 =
        L058_FairPlayPolicyGuard.evaluateSkillEnergy(1_000L, maxMp, 300L, 0L, regenPerSec);
    check(cast1.allowed() && cast1.signal() == Signal.OK, "valid cast1 allowed");
    check(cast1.remainingEnergy() == 700L, "cast1 leaves 700 MP");

    // 2.5 seconds elapsed -> +125 MP -> 825 MP available -> cast 225 MP -> 600 MP left.
    EnergyDecision cast2 =
        L058_FairPlayPolicyGuard.evaluateSkillEnergy(
            cast1.remainingEnergy(), maxMp, 225L, 2_500L, regenPerSec);
    check(cast2.allowed() && cast2.signal() == Signal.OK, "valid cast2 after regen allowed");
    check(cast2.availableEnergy() == 825L, "2.5s at 50 MP/s regenerates 125 MP");
    check(cast2.remainingEnergy() == 600L, "cast2 leaves 600 MP");

    // 30 seconds elapsed -> capped at maxMp (1000), never exceeds maxMp.
    EnergyDecision cast3 =
        L058_FairPlayPolicyGuard.evaluateSkillEnergy(
            cast2.remainingEnergy(), maxMp, 1_000L, 30_000L, regenPerSec);
    check(cast3.allowed() && cast3.signal() == Signal.OK, "exact full-MP cast allowed");
    check(cast3.availableEnergy() == maxMp, "regen must clamp at maxEnergy");
    check(cast3.remainingEnergy() == 0L, "exact full-MP cast leaves 0 MP");

    // Zero-cost basic attack at 0 MP is allowed.
    EnergyDecision zeroCost =
        L058_FairPlayPolicyGuard.evaluateSkillEnergy(0L, maxMp, 0L, 0L, regenPerSec);
    check(zeroCost.allowed() && zeroCost.signal() == Signal.OK, "zero-cost skill at 0 MP allowed");
    check(zeroCost.remainingEnergy() == 0L, "zero-cost skill leaves 0 MP");

    // Casting a 10 MP skill at 0 MP with 0 elapsed must be blocked.
    EnergyDecision zeroMpSpam =
        L058_FairPlayPolicyGuard.evaluateSkillEnergy(0L, maxMp, 10L, 0L, regenPerSec);
    check(!zeroMpSpam.allowed(), "zero-MP cast must be blocked");
    check(zeroMpSpam.signal().kind() == Signal.Kind.RESOURCE, "zero-MP cast emits RESOURCE");
  }

  private static void testBoundaryAndOverflowSafety() {
    // Negative inputs fail closed with RESOURCE.
    checkNegativeRejected(-1L, 100L, 10L, 0L, 5L, "negative currentEnergy");
    checkNegativeRejected(50L, -1L, 10L, 0L, 5L, "negative maxEnergy");
    checkNegativeRejected(50L, 100L, -1L, 0L, 5L, "negative cost");
    checkNegativeRejected(50L, 100L, 10L, -1L, 5L, "negative elapsedMs");
    checkNegativeRejected(50L, 100L, 10L, 0L, -1L, "negative regenPerSec");

    // Inflated currentEnergy above maxEnergy is clamped to maxEnergy.
    EnergyDecision clamped =
        L058_FairPlayPolicyGuard.evaluateSkillEnergy(5_000L, 1_000L, 1_001L, 0L, 0L);
    check(!clamped.allowed(), "inflated currentEnergy above maxEnergy must be clamped");
    check(clamped.availableEnergy() == 1_000L, "availableEnergy clamped to maxEnergy");

    // Extreme elapsedMs and regenPerSec must saturate cleanly to maxEnergy without overflow.
    EnergyDecision overflowSafe =
        L058_FairPlayPolicyGuard.evaluateSkillEnergy(
            100L, 1_000L, 500L, Long.MAX_VALUE, Long.MAX_VALUE);
    check(overflowSafe.allowed(), "saturated regen allows cost within maxEnergy");
    check(overflowSafe.availableEnergy() == 1_000L, "saturated regen equals maxEnergy");
    check(overflowSafe.remainingEnergy() == 500L, "remaining energy after saturated cast is 500");
  }

  private static void testDeterministicFuzzEnergyConservation() {
    Random rng = new Random(0x058_2026L ^ 58L);
    for (int trial = 0; trial < 200; trial++) {
      long maxEnergy = 100L + rng.nextInt(5_000);
      long energy = rng.nextInt((int) maxEnergy + 1);
      long regenPerSec = rng.nextInt(200);
      for (int step = 0; step < 50; step++) {
        long elapsedMs = rng.nextInt(4_000);
        long cost = rng.nextInt((int) (maxEnergy * 2L));
        EnergyDecision d =
            L058_FairPlayPolicyGuard.evaluateSkillEnergy(
                energy, maxEnergy, cost, elapsedMs, regenPerSec);
        check(
            d.availableEnergy() >= energy && d.availableEnergy() <= maxEnergy,
            "fuzz availableEnergy invariant");
        check(
            d.remainingEnergy() >= 0L && d.remainingEnergy() <= maxEnergy,
            "fuzz remainingEnergy invariant");
        if (cost <= d.availableEnergy()) {
          check(d.allowed() && d.signal() == Signal.OK, "fuzz sufficient energy must pass");
          check(
              d.remainingEnergy() == d.availableEnergy() - cost,
              "fuzz deduction must be exact");
        } else {
          check(
              !d.allowed() && d.signal().kind() == Signal.Kind.RESOURCE,
              "fuzz insufficient energy must emit RESOURCE");
          check(
              d.remainingEnergy() == d.availableEnergy(),
              "fuzz rejected cast must not deduct or refill energy");
        }
        energy = d.remainingEnergy();
      }
    }
  }

  private static void checkNegativeRejected(
      long cur, long max, long cost, long elapsed, long regen, String label) {
    EnergyDecision d = L058_FairPlayPolicyGuard.evaluateSkillEnergy(cur, max, cost, elapsed, regen);
    check(!d.allowed() && d.signal().kind() == Signal.Kind.RESOURCE, label + " must fail closed");
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
