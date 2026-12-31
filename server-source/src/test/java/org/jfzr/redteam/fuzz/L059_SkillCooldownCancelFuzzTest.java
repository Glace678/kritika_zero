package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.redteam.guards.L059_MpAuthorityGuard;
import org.jfzr.redteam.guards.L059_MpAuthorityGuard.BatchValidationResult;
import org.jfzr.redteam.guards.L059_MpAuthorityGuard.MpDeltaEntry;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Red-team adversarial & fuzz suite for L059_MpAuthorityGuard.
 *
 * <p>Covers:
 * <ul>
 *   <li>Single-packet split positive MP recovery bypass ({@code 2 x +500} on {@code MaxMp = 1000}).</li>
 *   <li>Negative delta smuggling ({@code -99999}, {@code [+500, -500]}).</li>
 *   <li>Integer absolute-value and cumulative overflow ({@code Integer.MIN_VALUE},
 *       {@code [Integer.MAX_VALUE, Integer.MAX_VALUE]}).</li>
 *   <li>Percentage & malformed skill MP cost ({@code 0.06}, {@code -0.5}, {@code NaN},
 *       {@code +/-Infinity}, {@code Double.MAX_VALUE}) and parity with {@code SkillCast.openCastWindow}.</li>
 *   <li>Zero pollution of {@code Session.combatPlayerMp()} under all adversarial payloads.</li>
 * </ul>
 */
public final class L059_SkillCooldownCancelFuzzTest {
  private static final int PLAYER_SERIAL = 10001;
  private static final int MONSTER_SERIAL = 20002;

  public static void main(String[] args) {
    testPercentageAndFlatMpCostParity();
    testAdversarialMpCostRejections();
    testSplitRecoveryBypassBlocked();
    testNegativeDeltaAndOffsetSmugglingBlocked();
    testIntegerMinValueAndOverflowBlocked();
    testBatchBoundaryAndPreconditions();
    testSessionZeroPollutionInvariants();
    testRandomizedAdversarialFuzz();
    System.out.println("L059_SkillCooldownCancelFuzzTest PASS");
  }

  private static void testPercentageAndFlatMpCostParity() {
    // 0.06 * 1000 = 60 (previously truncated to 0L by RegisteredSkillCatalog.mpCost)
    assertEquals(60L, L059_MpAuthorityGuard.resolveAuthoritativeMpCost(0.06, 1000.0), "0.06 * 1000");
    assertEquals(7L, L059_MpAuthorityGuard.resolveAuthoritativeMpCost(0.06, 105.0), "0.06 * 105 ceil");
    assertEquals(1L, L059_MpAuthorityGuard.resolveAuthoritativeMpCost(0.001, 1000.0), "0.001 * 1000");
    assertEquals(1L, L059_MpAuthorityGuard.resolveAuthoritativeMpCost(0.0001, 100.0), "tiny pct ceil");
    assertEquals(1000L, L059_MpAuthorityGuard.resolveAuthoritativeMpCost(1.0, 1000.0), "100% maxMp");
    assertEquals(0L, L059_MpAuthorityGuard.resolveAuthoritativeMpCost(0.0, 1000.0), "0.0 free skill");
    assertEquals(0L, L059_MpAuthorityGuard.resolveAuthoritativeMpCost(-0.0, 1000.0), "-0.0 normalized");
    // Flat MP costs (> 1.0)
    assertEquals(2L, L059_MpAuthorityGuard.resolveAuthoritativeMpCost(1.5, 1000.0), "flat 1.5 ceil");
    assertEquals(120L, L059_MpAuthorityGuard.resolveAuthoritativeMpCost(120.0, 1000.0), "flat 120");
    assertEquals(51L, L059_MpAuthorityGuard.resolveAuthoritativeMpCost(50.25, 800.0), "flat 50.25 ceil");
  }

  private static void testAdversarialMpCostRejections() {
    double[] badConsumeMp = {
      -0.5,
      -0.0001,
      -100.0,
      -Double.MIN_VALUE,
      Double.NaN,
      Double.POSITIVE_INFINITY,
      Double.NEGATIVE_INFINITY,
      Double.MAX_VALUE,
      1e30,
      Math.scalb(1.0, 63)
    };
    for (double bad : badConsumeMp) {
      assertThrowsIllegalArg(
          () -> L059_MpAuthorityGuard.resolveAuthoritativeMpCost(bad, 1000.0),
          "bad catalogConsumeMp=" + bad);
    }

    double[] badMaxMp = {
      0.0, -1.0, -1000.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY
    };
    for (double badMax : badMaxMp) {
      assertThrowsIllegalArg(
          () -> L059_MpAuthorityGuard.resolveAuthoritativeMpCost(0.06, badMax),
          "bad maxMp=" + badMax);
    }
  }

  private static void testSplitRecoveryBypassBlocked() {
    // Classic L059 exploit: 2 x +500 on MaxMp=1000 bypasses per-entry 50% cap (500 <= 500)
    List<MpDeltaEntry> splitHeal =
        List.of(new MpDeltaEntry(PLAYER_SERIAL, 500), new MpDeltaEntry(PLAYER_SERIAL, 500));

    // Default fail-closed (budget = 0)
    BatchValidationResult defaultResult =
        L059_MpAuthorityGuard.validateMpBatchPacket(PLAYER_SERIAL, splitHeal, 100.0, 1000.0);
    assertFalse(defaultResult.allowed(), "2x+500 must be rejected under default budget");
    assertFalse(defaultResult.shouldMutateAuthoritativeMp(), "must never mutate authoritative MP");
    assertEquals(100.0, defaultResult.authoritativeMp(), "authoritative MP must remain 100.0");
    assertEquals("CLIENT_MP_RECOVERY_EXCEEDS_BUDGET", defaultResult.reason(), "reject reason");

    // Even with an explicit 500 server-authorized budget, 2 x +500 = 1000 > 500 must be rejected
    BatchValidationResult budgetedResult =
        L059_MpAuthorityGuard.validateMpBatchPacket(PLAYER_SERIAL, splitHeal, 100.0, 1000.0, 500L);
    assertFalse(budgetedResult.allowed(), "2x+500 must exceed 500 budget");
    assertFalse(budgetedResult.shouldMutateAuthoritativeMp(), "never mutate authoritative MP");
    assertEquals(100.0, budgetedResult.authoritativeMp(), "authoritative MP unchanged");
    assertEquals("CLIENT_MP_RECOVERY_EXCEEDS_BUDGET", budgetedResult.reason(), "budget reject");

    // Single +500 under explicit 500 budget passes audit ONLY, still does not mutate MP
    List<MpDeltaEntry> singleAuthorized = List.of(new MpDeltaEntry(PLAYER_SERIAL, 500));
    BatchValidationResult auditPass =
        L059_MpAuthorityGuard.validateMpBatchPacket(
            PLAYER_SERIAL, singleAuthorized, 100.0, 1000.0, 500L);
    assertTrue(auditPass.allowed(), "single +500 within 500 budget passes audit");
    assertFalse(auditPass.shouldMutateAuthoritativeMp(), "client packet still cannot overwrite MP");
    assertEquals(100.0, auditPass.authoritativeMp(), "authoritative MP stays 100.0");
  }

  private static void testNegativeDeltaAndOffsetSmugglingBlocked() {
    List<MpDeltaEntry> negativeDrain = List.of(new MpDeltaEntry(PLAYER_SERIAL, -99999));
    BatchValidationResult drainRes =
        L059_MpAuthorityGuard.validateMpBatchPacket(PLAYER_SERIAL, negativeDrain, 800.0, 1000.0);
    assertFalse(drainRes.allowed(), "-99999 must be rejected");
    assertEquals("NEGATIVE_CLIENT_MP_DELTA", drainRes.reason(), "negative delta reason");
    assertEquals(800.0, drainRes.authoritativeMp(), "MP unchanged on negative drain");

    // Smuggling attempt: [+500, -500] trying to cancel net delta to 0
    List<MpDeltaEntry> cancelSmuggle =
        List.of(new MpDeltaEntry(PLAYER_SERIAL, 500), new MpDeltaEntry(PLAYER_SERIAL, -500));
    BatchValidationResult smuggleRes =
        L059_MpAuthorityGuard.validateMpBatchPacket(
            PLAYER_SERIAL, cancelSmuggle, 500.0, 1000.0, 500L);
    assertFalse(smuggleRes.allowed(), "[+500, -500] must be rejected");
    assertEquals("NEGATIVE_CLIENT_MP_DELTA", smuggleRes.reason(), "smuggle negative rejected");
    assertEquals(500.0, smuggleRes.authoritativeMp(), "MP unchanged");
  }

  private static void testIntegerMinValueAndOverflowBlocked() {
    // Integer.MIN_VALUE on player serial
    List<MpDeltaEntry> minValPlayer = List.of(new MpDeltaEntry(PLAYER_SERIAL, Integer.MIN_VALUE));
    BatchValidationResult minRes =
        L059_MpAuthorityGuard.validateMpBatchPacket(PLAYER_SERIAL, minValPlayer, 500.0, 1000.0);
    assertFalse(minRes.allowed(), "Integer.MIN_VALUE on player must be rejected");
    assertEquals("DELTA_ABS_OVERFLOW", minRes.reason(), "min value overflow reason");
    assertEquals(500.0, minRes.authoritativeMp(), "MP unchanged");

    // Integer.MIN_VALUE on non-player serial must also be rejected
    List<MpDeltaEntry> minValOther = List.of(new MpDeltaEntry(MONSTER_SERIAL, Integer.MIN_VALUE));
    BatchValidationResult minOtherRes =
        L059_MpAuthorityGuard.validateMpBatchPacket(PLAYER_SERIAL, minValOther, 500.0, 1000.0);
    assertFalse(minOtherRes.allowed(), "Integer.MIN_VALUE on any serial must be rejected");
    assertEquals("DELTA_ABS_OVERFLOW", minOtherRes.reason(), "non-player min value overflow");

    // Huge single positive delta exceeding 50% ratio cap
    List<MpDeltaEntry> maxIntEntries =
        List.of(
            new MpDeltaEntry(PLAYER_SERIAL, Integer.MAX_VALUE),
            new MpDeltaEntry(PLAYER_SERIAL, Integer.MAX_VALUE));
    BatchValidationResult maxIntRes =
        L059_MpAuthorityGuard.validateMpBatchPacket(
            PLAYER_SERIAL, maxIntEntries, 500.0, 1000.0, Long.MAX_VALUE);
    assertFalse(maxIntRes.allowed(), "Integer.MAX_VALUE entry must be rejected");
    assertEquals("SINGLE_ENTRY_MP_RATIO_EXCEEDED", maxIntRes.reason(), "ratio exceeded");
  }

  private static void testBatchBoundaryAndPreconditions() {
    BatchValidationResult nullBatch =
        L059_MpAuthorityGuard.validateMpBatchPacket(PLAYER_SERIAL, null, 500.0, 1000.0);
    assertFalse(nullBatch.allowed(), "null batch rejected");
    assertEquals("EMPTY_OR_NULL_BATCH", nullBatch.reason(), "null batch reason");

    BatchValidationResult emptyBatch =
        L059_MpAuthorityGuard.validateMpBatchPacket(PLAYER_SERIAL, List.of(), 500.0, 1000.0);
    assertFalse(emptyBatch.allowed(), "empty batch rejected");

    List<MpDeltaEntry> oversized = new ArrayList<>();
    for (int i = 0; i <= L059_MpAuthorityGuard.MAX_BATCH_ENTRIES; i++) {
      oversized.add(new MpDeltaEntry(MONSTER_SERIAL, 1));
    }
    BatchValidationResult oversizedRes =
        L059_MpAuthorityGuard.validateMpBatchPacket(PLAYER_SERIAL, oversized, 500.0, 1000.0);
    assertFalse(oversizedRes.allowed(), "oversized batch > 256 rejected");
    assertEquals("BATCH_SIZE_EXCEEDED", oversizedRes.reason(), "batch size reason");

    List<MpDeltaEntry> withNullEntry = new ArrayList<>();
    withNullEntry.add(null);
    BatchValidationResult nullEntryRes =
        L059_MpAuthorityGuard.validateMpBatchPacket(PLAYER_SERIAL, withNullEntry, 500.0, 1000.0);
    assertFalse(nullEntryRes.allowed(), "null entry rejected");
    assertEquals("NULL_BATCH_ENTRY", nullEntryRes.reason(), "null entry reason");

    // Non-player batch is audit-only pass and never mutates MP
    List<MpDeltaEntry> monsterOnly = List.of(new MpDeltaEntry(MONSTER_SERIAL, 250));
    BatchValidationResult monsterRes =
        L059_MpAuthorityGuard.validateMpBatchPacket(PLAYER_SERIAL, monsterOnly, 420.0, 1000.0);
    assertTrue(monsterRes.allowed(), "monster-only batch allowed for audit");
    assertFalse(monsterRes.shouldMutateAuthoritativeMp(), "no mutation");
    assertEquals(420.0, monsterRes.authoritativeMp(), "MP unchanged");
  }

  private static void testSessionZeroPollutionInvariants() {
    Session session = new Session("l059-fuzz-session", null, Stage.GAME);
    session.playerSerial(PLAYER_SERIAL);
    session.actorStatusValues(Map.of("MaxMp", 1000.0, "Mp", 250.0));
    session.combatPlayerMp(250.0);

    List<List<MpDeltaEntry>> adversarialBatches =
        List.of(
            List.of(new MpDeltaEntry(PLAYER_SERIAL, 500), new MpDeltaEntry(PLAYER_SERIAL, 500)),
            List.of(new MpDeltaEntry(PLAYER_SERIAL, -99999)),
            List.of(new MpDeltaEntry(PLAYER_SERIAL, Integer.MIN_VALUE)),
            List.of(new MpDeltaEntry(PLAYER_SERIAL, 1)),
            List.of(new MpDeltaEntry(PLAYER_SERIAL, 499), new MpDeltaEntry(PLAYER_SERIAL, 499)));

    for (List<MpDeltaEntry> batch : adversarialBatches) {
      BatchValidationResult result = L059_MpAuthorityGuard.auditSessionMpBatch(session, batch);
      assertFalse(result.allowed(), "adversarial batch must be rejected on Session");
      assertFalse(result.shouldMutateAuthoritativeMp(), "must not mutate Session MP");
      assertEquals(250.0, session.combatPlayerMp(), "Session.combatPlayerMp must have zero pollution");
    }

    BatchValidationResult nullSessionRes =
        L059_MpAuthorityGuard.auditSessionMpBatch(
            null, List.of(new MpDeltaEntry(PLAYER_SERIAL, 100)));
    assertFalse(nullSessionRes.allowed(), "null session rejected");
  }

  private static void testRandomizedAdversarialFuzz() {
    Random rng = new Random(0x5900_2026L ^ 59L);
    // 1) Fuzz resolveAuthoritativeMpCost against exact SkillCast.openCastWindow formula
    for (int i = 0; i < 1000; i++) {
      double maxMp = 100.0 + rng.nextDouble() * 50_000.0;
      double consumeMp =
          rng.nextBoolean() ? rng.nextDouble() : (1.0 + rng.nextDouble() * 5000.0);
      long actual = L059_MpAuthorityGuard.resolveAuthoritativeMpCost(consumeMp, maxMp);
      long expected =
          (long) Math.ceil(consumeMp <= 1.0 ? consumeMp * maxMp : consumeMp);
      assertEquals(expected, actual, "SkillCast parity fuzz iter=" + i);
    }

    // 2) Fuzz multi-entry split positive batches: 100% rejected under default fail-closed policy
    for (int i = 0; i < 500; i++) {
      double maxMp = 500.0 + rng.nextInt(9500);
      double curMp = rng.nextDouble() * maxMp;
      int entryCount = 1 + rng.nextInt(16);
      List<MpDeltaEntry> batch = new ArrayList<>(entryCount);
      for (int j = 0; j < entryCount; j++) {
        int delta = 1 + rng.nextInt((int) Math.max(2, maxMp / 2));
        batch.add(new MpDeltaEntry(PLAYER_SERIAL, delta));
      }
      BatchValidationResult res =
          L059_MpAuthorityGuard.validateMpBatchPacket(PLAYER_SERIAL, batch, curMp, maxMp);
      assertFalse(res.allowed(), "positive client MP batch must be rejected iter=" + i);
      assertFalse(res.shouldMutateAuthoritativeMp(), "never mutate MP iter=" + i);
      assertEquals(curMp, res.authoritativeMp(), "authoritative MP preserved iter=" + i);
    }
  }

  private static void assertTrue(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("Expected true: " + msg);
    }
  }

  private static void assertFalse(boolean cond, String msg) {
    if (cond) {
      throw new AssertionError("Expected false: " + msg);
    }
  }

  private static void assertEquals(long expected, long actual, String msg) {
    if (expected != actual) {
      throw new AssertionError(msg + " expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertEquals(double expected, double actual, String msg) {
    if (Double.compare(expected, actual) != 0) {
      throw new AssertionError(msg + " expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertEquals(String expected, String actual, String msg) {
    if (!expected.equals(actual)) {
      throw new AssertionError(msg + " expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertThrowsIllegalArg(Runnable action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for " + msg);
  }
}
