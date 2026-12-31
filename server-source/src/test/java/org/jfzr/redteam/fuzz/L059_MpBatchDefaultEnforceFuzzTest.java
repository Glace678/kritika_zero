package org.jfzr.redteam.fuzz;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.redteam.guards.L059_MpAuthorityGuard.MpDeltaEntry;
import org.jfzr.redteam.guards.L059_MpBatchZeroMutationGuard;
import org.jfzr.redteam.guards.L059_MpBatchZeroMutationGuard.ZeroMutationAuditResult;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Red-team adversarial & fuzz suite for {@link L059_MpBatchZeroMutationGuard}.
 *
 * <p>Verifies under BOTH {@code jfzr.p9.enforceReports=false} (default) and {@code
 * jfzr.p9.enforceReports=true} that:
 * <ul>
 *   <li>Single {@code +900}, split {@code 2x(+300)}, negative {@code -80}, offset smuggling {@code
 *       [+500, -500]}, {@code Integer.MIN_VALUE}, and integer-overflow batches are 100% blocked.</li>
 *   <li>{@code shouldMutateSessionMp()} is always {@code false} and {@code session.combatPlayerMp()}
 *       suffers zero pollution.</li>
 *   <li>Mixed monster/player batches audit only {@code serial == playerSerial}, and invalid {@code
 *       maxMp <= 0} / {@code NaN} fail closed.</li>
 * </ul>
 */
public final class L059_MpBatchDefaultEnforceFuzzTest {
  private static final int PLAYER_SERIAL = 10001;
  private static final int MONSTER_SERIAL = 20002;
  private static final double INITIAL_MP = 100.0;
  private static final double MAX_MP = 1000.0;

  public static void main(String[] args) {
    String previousEnforceProp = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    try {
      // 1) Default configuration: jfzr.p9.enforceReports unset/false
      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      assertFalse(
          FairPlayReportBridge.enforceReportsEnabled(),
          "default jfzr.p9.enforceReports must be false");
      runMatrixForCurrentEnforceMode(false);

      // 2) Explicit enforceReports=true configuration
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
      assertTrue(
          FairPlayReportBridge.enforceReportsEnabled(),
          "explicit jfzr.p9.enforceReports=true must be true");
      runMatrixForCurrentEnforceMode(true);
    } finally {
      if (previousEnforceProp == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, previousEnforceProp);
      }
    }
    System.out.println("L059_MpBatchDefaultEnforceFuzzTest PASS");
  }

  private static void runMatrixForCurrentEnforceMode(boolean expectedEnforceFlag) {
    testAdversarialVectorsOnSessionAndWire(expectedEnforceFlag);
    testMixedMonsterAndPlayerEntries(expectedEnforceFlag);
    testFailClosedInvalidMpAndMalformedWire(expectedEnforceFlag);
    testRandomizedAdversarialFuzz(expectedEnforceFlag);
  }

  private static void testAdversarialVectorsOnSessionAndWire(boolean expectedEnforceFlag) {
    Session session = newTestSession(INITIAL_MP, MAX_MP);

    // 1. Single +900
    assertBlockedBothPaths(
        session,
        List.of(new MpDeltaEntry(PLAYER_SERIAL, 900)),
        "SINGLE_ENTRY_MP_RATIO_EXCEEDED",
        expectedEnforceFlag,
        "single +900");

    // 2. Split 2x(+300)
    assertBlockedBothPaths(
        session,
        List.of(new MpDeltaEntry(PLAYER_SERIAL, 300), new MpDeltaEntry(PLAYER_SERIAL, 300)),
        "CLIENT_MP_RECOVERY_EXCEEDS_BUDGET",
        expectedEnforceFlag,
        "split 2x(+300)");

    // 3. Negative -80
    assertBlockedBothPaths(
        session,
        List.of(new MpDeltaEntry(PLAYER_SERIAL, -80)),
        L059_MpBatchZeroMutationGuard.NEGATIVE_CLIENT_MP_DELTA,
        expectedEnforceFlag,
        "negative -80");

    // 4. Offset smuggling [+500, -500]
    assertBlockedBothPaths(
        session,
        List.of(new MpDeltaEntry(PLAYER_SERIAL, 500), new MpDeltaEntry(PLAYER_SERIAL, -500)),
        L059_MpBatchZeroMutationGuard.NEGATIVE_CLIENT_MP_DELTA,
        expectedEnforceFlag,
        "offset smuggling [+500, -500]");

    // 5. Integer.MIN_VALUE
    assertBlockedBothPaths(
        session,
        List.of(new MpDeltaEntry(PLAYER_SERIAL, Integer.MIN_VALUE)),
        L059_MpBatchZeroMutationGuard.NEGATIVE_CLIENT_MP_DELTA,
        expectedEnforceFlag,
        "Integer.MIN_VALUE");

    // 6. Integer overflow [Integer.MAX_VALUE, Integer.MAX_VALUE]
    assertBlockedBothPaths(
        session,
        List.of(
            new MpDeltaEntry(PLAYER_SERIAL, Integer.MAX_VALUE),
            new MpDeltaEntry(PLAYER_SERIAL, Integer.MAX_VALUE)),
        "SINGLE_ENTRY_MP_RATIO_EXCEEDED",
        expectedEnforceFlag,
        "Integer.MAX_VALUE overflow");
  }

  private static void testMixedMonsterAndPlayerEntries(boolean expectedEnforceFlag) {
    Session session = newTestSession(INITIAL_MP, MAX_MP);

    // Monster-only batch (including negative & Integer.MIN_VALUE on non-player serials) passes
    // audit-only with zero mutation
    List<MpDeltaEntry> monsterOnly =
        List.of(
            new MpDeltaEntry(MONSTER_SERIAL, 300),
            new MpDeltaEntry(MONSTER_SERIAL, -80),
            new MpDeltaEntry(MONSTER_SERIAL, Integer.MIN_VALUE));
    ZeroMutationAuditResult monsterRes =
        L059_MpBatchZeroMutationGuard.auditSessionBatch(session, monsterOnly);
    assertTrue(monsterRes.allowed(), "monster-only batch allowed for audit");
    assertFalse(monsterRes.shouldMutateSessionMp(), "monster-only must never mutate MP");
    assertEquals("AUDIT_ONLY_NON_PLAYER_BATCH", monsterRes.reason(), "monster-only reason");
    assertEquals(0, monsterRes.playerEntryCount(), "monster-only playerEntryCount");
    assertEquals(INITIAL_MP, session.combatPlayerMp(), "session MP unchanged on monster-only");
    assertEquals(
        expectedEnforceFlag,
        monsterRes.enforceReportsEnabledSnapshot(),
        "enforce snapshot recorded");

    // Mixed monster + player zero delta -> audit-only pass, zero mutation
    List<MpDeltaEntry> mixedZero =
        List.of(
            new MpDeltaEntry(MONSTER_SERIAL, -500),
            new MpDeltaEntry(PLAYER_SERIAL, 0),
            new MpDeltaEntry(MONSTER_SERIAL, 9999));
    ZeroMutationAuditResult mixedZeroRes =
        L059_MpBatchZeroMutationGuard.auditRawMpBatch(session, encodeWireBatch(mixedZero));
    assertTrue(mixedZeroRes.allowed(), "mixed monster + player 0 delta allowed for audit");
    assertFalse(mixedZeroRes.shouldMutateSessionMp(), "mixed zero must never mutate MP");
    assertEquals(1, mixedZeroRes.playerEntryCount(), "mixed zero playerEntryCount");
    assertEquals(INITIAL_MP, session.combatPlayerMp(), "session MP unchanged on mixed zero");

    // Mixed monster + player negative delta -> rejected as NEGATIVE_CLIENT_MP_DELTA
    List<MpDeltaEntry> mixedPlayerNeg =
        List.of(
            new MpDeltaEntry(MONSTER_SERIAL, 100), new MpDeltaEntry(PLAYER_SERIAL, -80));
    assertBlockedBothPaths(
        session,
        mixedPlayerNeg,
        L059_MpBatchZeroMutationGuard.NEGATIVE_CLIENT_MP_DELTA,
        expectedEnforceFlag,
        "mixed monster + player -80");
  }

  private static void testFailClosedInvalidMpAndMalformedWire(boolean expectedEnforceFlag) {
    double[] badMaxMps = {0.0, -1.0, -1000.0, Double.NaN, Double.POSITIVE_INFINITY};
    List<MpDeltaEntry> benign = List.of(new MpDeltaEntry(MONSTER_SERIAL, 10));
    for (double badMax : badMaxMps) {
      Session badSession = newTestSession(INITIAL_MP, badMax);
      ZeroMutationAuditResult res =
          L059_MpBatchZeroMutationGuard.auditSessionBatch(badSession, benign);
      assertFalse(res.allowed(), "invalid maxMp=" + badMax + " must fail closed");
      assertFalse(res.shouldMutateSessionMp(), "invalid maxMp must never mutate MP");
      assertEquals("INVALID_MAX_MP", res.reason(), "invalid maxMp reason");
      assertEquals(INITIAL_MP, badSession.combatPlayerMp(), "badMax session MP untouched");
      assertEquals(
          expectedEnforceFlag, res.enforceReportsEnabledSnapshot(), "enforce snapshot badMax");
    }

    double[] badCurMps = {-1.0, Double.NaN, Double.POSITIVE_INFINITY, MAX_MP + 1.0};
    for (double badCur : badCurMps) {
      ZeroMutationAuditResult res =
          L059_MpBatchZeroMutationGuard.auditBatch(PLAYER_SERIAL, benign, badCur, MAX_MP);
      assertFalse(res.allowed(), "invalid currentMp=" + badCur + " must fail closed");
      assertFalse(res.shouldMutateSessionMp(), "invalid currentMp must never mutate MP");
      assertEquals("INVALID_CURRENT_MP", res.reason(), "invalid currentMp reason");
    }

    Session session = newTestSession(INITIAL_MP, MAX_MP);
    byte[][] malformedBodies = {
      null,
      new byte[0],
      new byte[7],
      encodeRawHeaderAndCount(0),
      encodeRawHeaderAndCount(L059_MpBatchZeroMutationGuard.MAX_BATCH_ENTRIES + 1),
      encodeRawHeaderAndCount(2) // claims 2 entries but 0 trailing bytes
    };
    for (int i = 0; i < malformedBodies.length; i++) {
      ZeroMutationAuditResult res =
          L059_MpBatchZeroMutationGuard.auditRawMpBatch(session, malformedBodies[i]);
      assertFalse(res.allowed(), "malformed wire body #" + i + " must fail closed");
      assertFalse(res.shouldMutateSessionMp(), "malformed wire must never mutate MP");
      assertEquals("MALFORMED_WIRE_BODY", res.reason(), "malformed wire reason #" + i);
      assertEquals(INITIAL_MP, session.combatPlayerMp(), "session MP unchanged on malformed wire");
    }

    ZeroMutationAuditResult nullSession =
        L059_MpBatchZeroMutationGuard.auditSessionBatch(null, benign);
    assertFalse(nullSession.allowed(), "null session rejected");
    assertFalse(nullSession.shouldMutateSessionMp(), "null session no mutation");
    assertEquals("NULL_SESSION", nullSession.reason(), "null session reason");
  }

  private static void testRandomizedAdversarialFuzz(boolean expectedEnforceFlag) {
    Random rng = new Random(0x59_DEAD_BEEFL ^ (expectedEnforceFlag ? 1L : 0L));
    Session session = newTestSession(INITIAL_MP, MAX_MP);
    for (int iter = 0; iter < 500; iter++) {
      int count = 1 + rng.nextInt(12);
      List<MpDeltaEntry> batch = new ArrayList<>(count);
      boolean hasPlayerNegative = false;
      boolean hasPlayerPositive = false;
      for (int i = 0; i < count; i++) {
        boolean isPlayer = (i == 0) || rng.nextBoolean();
        int serial = isPlayer ? PLAYER_SERIAL : (MONSTER_SERIAL + rng.nextInt(50));
        int delta = nextFuzzDelta(rng);
        if (isPlayer && delta < 0) {
          hasPlayerNegative = true;
        } else if (isPlayer && delta > 0) {
          hasPlayerPositive = true;
        }
        batch.add(new MpDeltaEntry(serial, delta));
      }
      ZeroMutationAuditResult res =
          L059_MpBatchZeroMutationGuard.auditRawMpBatch(session, encodeWireBatch(batch));
      assertFalse(res.shouldMutateSessionMp(), "fuzz never mutates MP iter=" + iter);
      assertEquals(INITIAL_MP, session.combatPlayerMp(), "fuzz zero pollution iter=" + iter);
      if (hasPlayerNegative) {
        assertFalse(res.allowed(), "fuzz negative player delta rejected iter=" + iter);
        assertEquals(
            L059_MpBatchZeroMutationGuard.NEGATIVE_CLIENT_MP_DELTA,
            res.reason(),
            "fuzz negative reason iter=" + iter);
      } else if (hasPlayerPositive) {
        assertFalse(res.allowed(), "fuzz positive player delta rejected iter=" + iter);
      }
    }
  }

  private static int nextFuzzDelta(Random rng) {
    int mode = rng.nextInt(6);
    if (mode == 0) {
      return Integer.MIN_VALUE;
    }
    if (mode == 1) {
      return Integer.MAX_VALUE;
    }
    if (mode == 2) {
      return -(1 + rng.nextInt(1000));
    }
    if (mode == 3) {
      return 1 + rng.nextInt(1000);
    }
    if (mode == 4) {
      return 0;
    }
    return rng.nextInt();
  }

  private static void assertBlockedBothPaths(
      Session session,
      List<MpDeltaEntry> entries,
      String expectedReason,
      boolean expectedEnforceFlag,
      String label) {
    ZeroMutationAuditResult listRes =
        L059_MpBatchZeroMutationGuard.auditSessionBatch(session, entries);
    assertBlockedResult(session, listRes, expectedReason, expectedEnforceFlag, label + " [list]");

    byte[] wire = encodeWireBatch(entries);
    ZeroMutationAuditResult wireRes = L059_MpBatchZeroMutationGuard.auditRawMpBatch(session, wire);
    assertBlockedResult(session, wireRes, expectedReason, expectedEnforceFlag, label + " [wire]");
  }

  private static void assertBlockedResult(
      Session session,
      ZeroMutationAuditResult result,
      String expectedReason,
      boolean expectedEnforceFlag,
      String label) {
    assertFalse(result.allowed(), label + " must be rejected");
    assertFalse(result.shouldMutateSessionMp(), label + " must never mutate MP");
    assertEquals(expectedReason, result.reason(), label + " reason");
    assertEquals(INITIAL_MP, result.authoritativeMp(), label + " authoritativeMp");
    assertEquals(INITIAL_MP, session.combatPlayerMp(), label + " session.combatPlayerMp zero pollution");
    assertEquals(
        expectedEnforceFlag, result.enforceReportsEnabledSnapshot(), label + " enforce snapshot");
  }

  private static Session newTestSession(double currentMp, double maxMp) {
    Session session = new Session("l059-mp-zero-mutation-session", null, Stage.GAME);
    session.playerSerial(PLAYER_SERIAL);
    session.actorStatusValues(Map.of("MaxMp", maxMp, "Mp", currentMp));
    session.combatPlayerMp(currentMp);
    return session;
  }

  private static byte[] encodeWireBatch(List<MpDeltaEntry> entries) {
    ByteBuffer buf = ByteBuffer.allocate(8 + entries.size() * 8).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(1); // tag+type header
    buf.putInt(entries.size());
    for (MpDeltaEntry entry : entries) {
      buf.putInt(entry.serial());
      buf.putInt(entry.deltaMp());
    }
    return buf.array();
  }

  private static byte[] encodeRawHeaderAndCount(int count) {
    ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(1);
    buf.putInt(count);
    return buf.array();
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

  private static void assertEquals(boolean expected, boolean actual, String msg) {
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
}
