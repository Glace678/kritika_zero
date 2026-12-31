package org.jfzr.hardening;

import java.util.Map;
import org.jfzr.combat.CombatModifiers;

/**
 * Verifies CombatModifiers prunes expired timed entries before enforcing the 128-effect cap,
 * while strictly rejecting overflow when all 128 entries are active or permanent.
 */
public final class L129CombatModifiersExpiryCapTest {
  private static final int CAP = 128;

  public static void main(String[] args) {
    testExpiredEntriesPrunedViaExplicitClockPut();
    testExpiredEntriesPrunedViaSystemNanoTimePut();
    testExpiredEntriesPrunedViaObservedApplyClock();
    testActiveTimedEntriesStillEnforceCap();
    testPermanentEntriesStillEnforceCap();
    testMixedActiveAndPermanentEnforceCap();
    testClearResetsObservedClockState();
    System.out.println("L129_COMBAT_MODIFIERS_EXPIRY_CAP_TEST OK");
  }

  private static void testExpiredEntriesPrunedViaExplicitClockPut() {
    var mods = new CombatModifiers();
    for (int i = 0; i < CAP; i++) {
      mods.put("expired_" + i, Map.of("AttackPower", 1.0), 1_000L);
    }

    mods.put("fresh_129", Map.of("AttackPower", 42.0), 2_000L, 1_000L);

    var applied = mods.apply(Map.of("AttackPower", 10.0), 1_500L);
    check(
        applied.get("AttackPower") == 52.0,
        "129th put with explicit now must prune 128 expired entries and retain only fresh entry");
  }

  private static void testExpiredEntriesPrunedViaSystemNanoTimePut() {
    var mods = new CombatModifiers();
    long past = System.nanoTime() - 10_000_000L;
    for (int i = 0; i < CAP; i++) {
      mods.put("nano_expired_" + i, Map.of("AttackPower", 2.0), past);
    }

    long future = System.nanoTime() + 60_000_000_000L;
    mods.put("nano_fresh_129", Map.of("AttackPower", 33.0), future);

    var applied = mods.apply(Map.of("AttackPower", 100.0), System.nanoTime());
    check(
        applied.get("AttackPower") == 133.0,
        "129th 3-arg put at System.nanoTime() scale must prune expired entries without prior apply");

    // Verify putPermanent also reclaims expired nanoTime entries when at cap.
    mods.clear();
    long past2 = System.nanoTime() - 10_000_000L;
    for (int i = 0; i < CAP; i++) {
      mods.put("nano_expired_perm_" + i, Map.of("AttackPower", 1.0), past2);
    }
    mods.putPermanent("perm_after_expiry", Map.of("AttackPower", 77.0));
    var afterPerm = mods.apply(Map.of("AttackPower", 0.0), System.nanoTime());
    check(
        afterPerm.get("AttackPower") == 77.0,
        "putPermanent must reclaim expired System.nanoTime() entries before rejecting at cap");
  }

  private static void testExpiredEntriesPrunedViaObservedApplyClock() {
    var mods = new CombatModifiers();
    // Establish synthetic clock at 5_000L via apply.
    mods.apply(Map.of("AttackPower", 0.0), 5_000L);

    for (int i = 0; i < CAP; i++) {
      mods.put("obs_expired_" + i, Map.of("AttackPower", 1.0), 4_000L);
    }

    mods.put("obs_fresh_129", Map.of("AttackPower", 19.0), 9_000L);
    var applied = mods.apply(Map.of("AttackPower", 1.0), 5_000L);
    check(
        applied.get("AttackPower") == 20.0,
        "store must prune entries already expired relative to lastObservedNow");
  }

  private static void testActiveTimedEntriesStillEnforceCap() {
    var mods = new CombatModifiers();
    long future = System.nanoTime() + 60_000_000_000L;
    for (int i = 0; i < CAP; i++) {
      mods.put("active_" + i, Map.of("AttackPower", 1.0), future);
    }
    checkTooManyEffects(
        () -> mods.put("active_129", Map.of("AttackPower", 1.0), future),
        "129th put with 128 unexpired nanoTime entries must throw too many status effects");
    checkTooManyEffects(
        () -> mods.put("active_129_explicit", Map.of("AttackPower", 1.0), future, System.nanoTime()),
        "129th 4-arg put with 128 unexpired entries must throw too many status effects");

    // Synthetic clock active entries without apply() must also enforce cap.
    var synthetic = new CombatModifiers();
    for (int i = 0; i < CAP; i++) {
      synthetic.put("syn_" + i, Map.of("AttackPower", 1.0), 5_000L);
    }
    checkTooManyEffects(
        () -> synthetic.put("syn_129", Map.of("AttackPower", 1.0), 5_000L),
        "129th 3-arg put on synthetic timestamps must still enforce cap");
    checkTooManyEffects(
        () -> synthetic.put("syn_129_explicit", Map.of("AttackPower", 1.0), 5_000L, 4_999L),
        "129th 4-arg put before expiry must still enforce cap");
  }

  private static void testPermanentEntriesStillEnforceCap() {
    var mods = new CombatModifiers();
    for (int i = 0; i < CAP; i++) {
      mods.putPermanent("perm_" + i, Map.of("AttackPower", 1.0));
    }
    checkTooManyEffects(
        () -> mods.putPermanent("perm_129", Map.of("AttackPower", 1.0)),
        "129th putPermanent must throw too many status effects");
    checkTooManyEffects(
        () -> mods.put("timed_129", Map.of("AttackPower", 1.0), System.nanoTime() + 1_000_000L),
        "129th timed put over 128 permanent entries must throw too many status effects");
    checkTooManyEffects(
        () -> mods.put("timed_129_now", Map.of("AttackPower", 1.0), 9_999L, 9_000L),
        "129th 4-arg put over 128 permanent entries must throw too many status effects");
  }

  private static void testMixedActiveAndPermanentEnforceCap() {
    var mods = new CombatModifiers();
    for (int i = 0; i < 64; i++) {
      mods.putPermanent("mix_perm_" + i, Map.of("AttackPower", 1.0));
    }
    for (int i = 0; i < 64; i++) {
      mods.put("mix_timed_" + i, Map.of("AttackPower", 1.0), 10_000L);
    }
    checkTooManyEffects(
        () -> mods.put("mix_129", Map.of("AttackPower", 1.0), 10_000L, 9_999L),
        "128 mixed permanent + unexpired timed entries must reject 129th source");

    // Once the 64 timed entries expire, writing a 129th source must succeed while keeping all 64 permanent.
    mods.put("mix_129_after", Map.of("AttackPower", 10.0), 20_000L, 10_000L);
    var applied = mods.apply(Map.of("AttackPower", 0.0), 10_000L);
    check(
        applied.get("AttackPower") == 74.0,
        "expired timed entries pruned while 64 permanent + new entry remain (expected 74.0, got "
            + applied.get("AttackPower")
            + ")");
  }

  private static void testClearResetsObservedClockState() {
    var mods = new CombatModifiers();
    mods.apply(Map.of("AttackPower", 0.0), 10_000L);
    mods.clear();
    for (int i = 0; i < CAP; i++) {
      mods.put("after_clear_" + i, Map.of("AttackPower", 1.0), 500L);
    }
    checkTooManyEffects(
        () -> mods.put("after_clear_129", Map.of("AttackPower", 1.0), 500L),
        "clear() must reset lastObservedNow so fresh synthetic entries are not prematurely pruned");
  }

  private static void checkTooManyEffects(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      if ("too many status effects".equals(expected.getMessage())) {
        return;
      }
      throw new AssertionError(
          message + " (unexpected IAE message: " + expected.getMessage() + ")", expected);
    }
    throw new AssertionError(message + " (expected IllegalArgumentException)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
