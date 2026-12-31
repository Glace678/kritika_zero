package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L060_ProjectileBoundGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Standalone live fuzz & concurrency regression suite for L060_ProjectileBoundGuard.
 *
 * <p>Covers:
 * 1. Baseline C1 reproduction vs guarded capacity cap (1,000 frames x 256 unique serials).
 * 2. Non-combat session rejection (villageEntry, unbound playerSerial, null session).
 * 3. TTL expiration eviction and OP_DESTROY_PROJ reclamation.
 * 4. 8-thread concurrent write/destroy stress and session bucket cleanup.
 */
public final class L060_ProjectileBoundFuzzTest {
  private static final int C1_FRAMES = 1_000;
  private static final int C1_ENTRIES_PER_FRAME = 256;
  private static final int CONCURRENT_THREADS = 8;
  private static final int CONCURRENT_ITERS_PER_THREAD = 200;

  private L060_ProjectileBoundFuzzTest() {}

  public static void main(String[] args) throws Exception {
    testBaselineVsGuardedC1();
    testP12HandleLifecycleAndIdempotency();
    testNonCombatRejection();
    testTtlExpirationAndDestroyReclamation();
    testConcurrentStressAndClearSession();
    System.out.println("L060_ProjectileBoundFuzzTest: ALL 5 CHECKS PASS");
  }

  private static void testBaselineVsGuardedC1() {
    Session wiredSession = newCombatSession("l060-c1-wired", 1001);
    Session guardedSession = newCombatSession("l060-c1-guarded", 1002);
    Session rollbackSession = newCombatSession("l060-c1-rollback", 1003);
    P12CombatReports.ActorReportState guardedState = new P12CombatReports.ActorReportState();
    String prevProp = System.getProperty(L060_ProjectileBoundGuard.GUARD_ENABLED_PROP);
    try {
      // 1. Real P12CombatReports.handle entry under C1 flood (1,000 frames x 256 serials)
      long wiredStartNs = System.nanoTime();
      for (int frame = 0; frame < C1_FRAMES; frame++) {
        byte[] payload = buildSerialBatch(frame * C1_ENTRIES_PER_FRAME + 1, C1_ENTRIES_PER_FRAME);
        P12CombatReports.handle(
            wiredSession, new Packet(P12CombatReports.OP_PROJ_BOUND, payload), null, null);
        int activeAtFrame = P12CombatReports.stateOf(wiredSession).activeProjectiles.size();
        check(
            activeAtFrame <= L060_ProjectileBoundGuard.MAX_ACTIVE_PROJECTILES_PER_ACTOR,
            "P12CombatReports.handle C1 exceeded cap at frame " + frame + ": " + activeAtFrame);
      }
      long wiredMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wiredStartNs);
      int wiredCount = P12CombatReports.stateOf(wiredSession).activeProjectiles.size();
      int wiredTracked = L060_ProjectileBoundGuard.trackedCount(wiredSession);
      check(
          wiredCount <= L060_ProjectileBoundGuard.MAX_ACTIVE_PROJECTILES_PER_ACTOR,
          "P12CombatReports.handle final activeProjectiles <= 256, got " + wiredCount);
      check(
          wiredTracked == wiredCount,
          "P12CombatReports.handle trackedCount (" + wiredTracked + ") == activeProjectiles (" + wiredCount + ")");

      // 2. Rollback switch (-Djfzr.l060.projGuard=false) reproduces legacy unbounded baseline
      System.setProperty(L060_ProjectileBoundGuard.GUARD_ENABLED_PROP, "false");
      long baseStartNs = System.nanoTime();
      for (int frame = 0; frame < C1_FRAMES; frame++) {
        byte[] payload = buildSerialBatch(frame * C1_ENTRIES_PER_FRAME + 1, C1_ENTRIES_PER_FRAME);
        P12CombatReports.handle(
            rollbackSession, new Packet(P12CombatReports.OP_PROJ_BOUND, payload), null, null);
      }
      long baseMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - baseStartNs);
      int baselineCount = P12CombatReports.stateOf(rollbackSession).activeProjectiles.size();
      check(
          baselineCount == C1_FRAMES * C1_ENTRIES_PER_FRAME,
          "rollback baseline C1 expected 256000 activeProjectiles, got " + baselineCount);
      if (prevProp == null) {
        System.clearProperty(L060_ProjectileBoundGuard.GUARD_ENABLED_PROP);
      } else {
        System.setProperty(L060_ProjectileBoundGuard.GUARD_ENABLED_PROP, prevProp);
      }

      // 3. Direct L060_ProjectileBoundGuard.trackBounded counters check
      long nowMs = 1_000_000L;
      long totalAccepted = 0L;
      long totalRejectedCap = 0L;
      long guardStartNs = System.nanoTime();
      for (int frame = 0; frame < C1_FRAMES; frame++) {
        byte[] payload = buildSerialBatch(frame * C1_ENTRIES_PER_FRAME + 1, C1_ENTRIES_PER_FRAME);
        L060_ProjectileBoundGuard.GuardResult res =
            L060_ProjectileBoundGuard.trackBounded(
                guardedSession, guardedState, payload, true, nowMs + frame);
        totalAccepted += res.accepted();
        totalRejectedCap += res.rejectedCapacity();
        check(
            guardedState.activeProjectiles.size()
                <= L060_ProjectileBoundGuard.MAX_ACTIVE_PROJECTILES_PER_ACTOR,
            "guarded activeProjectiles exceeded cap at frame " + frame);
      }
      long guardMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - guardStartNs);
      int guardedCount = guardedState.activeProjectiles.size();
      int trackedCount = L060_ProjectileBoundGuard.trackedCount(guardedSession);
      check(
          guardedCount <= L060_ProjectileBoundGuard.MAX_ACTIVE_PROJECTILES_PER_ACTOR,
          "final guarded activeProjectiles <= 256, got " + guardedCount);
      check(trackedCount == guardedCount, "trackedCount matches activeProjectiles size");
      check(totalRejectedCap > 0L, "expected rejectedCapacity > 0, got " + totalRejectedCap);
      System.out.printf(
          "[PASS] C1 wired vs rollback: wired=%d/%d (%dms) rollback=%d (%dms) direct=%d/%d (%dms) accepted=%d rejectedCap=%d%n",
          wiredCount,
          L060_ProjectileBoundGuard.MAX_ACTIVE_PROJECTILES_PER_ACTOR,
          wiredMs,
          baselineCount,
          baseMs,
          guardedCount,
          L060_ProjectileBoundGuard.MAX_ACTIVE_PROJECTILES_PER_ACTOR,
          guardMs,
          totalAccepted,
          totalRejectedCap);
    } finally {
      if (prevProp == null) {
        System.clearProperty(L060_ProjectileBoundGuard.GUARD_ENABLED_PROP);
      } else {
        System.setProperty(L060_ProjectileBoundGuard.GUARD_ENABLED_PROP, prevProp);
      }
      P12CombatReports.clearState(wiredSession);
      P12CombatReports.clearState(rollbackSession);
      L060_ProjectileBoundGuard.clearSession(guardedSession);
    }
  }

  private static void testP12HandleLifecycleAndIdempotency() {
    Session townSession = newCombatSession("l060-p12-town", 1501);
    townSession.villageEntry(true);
    Session combatSession = newCombatSession("l060-p12-combat", 1502);
    try {
      // Non-combat OP_PROJ_BOUND via P12CombatReports.handle must be rejected
      byte[] townPayload = buildSerialBatch(50_001, 16);
      P12CombatReports.handle(
          townSession, new Packet(P12CombatReports.OP_PROJ_BOUND, townPayload), null, null);
      check(
          P12CombatReports.stateOf(townSession).activeProjectiles.isEmpty(),
          "town P12CombatReports.handle must not retain projectiles");
      check(
          L060_ProjectileBoundGuard.trackedCount(townSession) == 0,
          "town P12CombatReports.handle must not create guard bucket");

      // Combat OP_PROJ_BOUND + idempotent OP_DESTROY_PROJ (existing + missing serials)
      byte[] addPayload = buildSerialBatch(60_001, 4);
      P12CombatReports.handle(
          combatSession, new Packet(P12CombatReports.OP_PROJ_BOUND, addPayload), null, null);
      check(
          P12CombatReports.stateOf(combatSession).activeProjectiles.size() == 4
              && L060_ProjectileBoundGuard.trackedCount(combatSession) == 4,
          "combat P12CombatReports.handle tracks 4 projectiles");

      byte[] destroyPayload = buildSerialBatch(60_003, 4); // 60003, 60004 exist; 60005, 60006 missing
      P12CombatReports.handle(
          combatSession, new Packet(P12CombatReports.OP_DESTROY_PROJ, destroyPayload), null, null);
      P12CombatReports.handle(
          combatSession, new Packet(P12CombatReports.OP_DESTROY_PROJ, destroyPayload), null, null);
      check(
          P12CombatReports.stateOf(combatSession).activeProjectiles.size() == 2
              && L060_ProjectileBoundGuard.trackedCount(combatSession) == 2,
          "idempotent OP_DESTROY_PROJ removes matching and ignores missing serials");

      // OP_RENEW_SECTOR clears both activeProjectiles and guard bucket
      P12CombatReports.handle(
          combatSession, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null);
      check(
          P12CombatReports.stateOf(combatSession).activeProjectiles.isEmpty()
              && L060_ProjectileBoundGuard.trackedCount(combatSession) == 0,
          "OP_RENEW_SECTOR clears activeProjectiles and guard bucket");

      // Re-add then verify clearState reclaims guard bucket
      P12CombatReports.handle(
          combatSession, new Packet(P12CombatReports.OP_PROJ_BOUND, addPayload), null, null);
      check(L060_ProjectileBoundGuard.trackedCount(combatSession) == 4, "re-added 4 projectiles");
      P12CombatReports.clearState(combatSession);
      check(
          L060_ProjectileBoundGuard.trackedCount(combatSession) == 0
              && L060_ProjectileBoundGuard.activeSessionBuckets() == 0,
          "clearState reclaims guard bucket");

      System.out.println(
          "[PASS] P12CombatReports.handle lifecycle: townRejected=true idempotentDestroy=true renewAndClearReclaimed=true");
    } finally {
      P12CombatReports.clearState(townSession);
      P12CombatReports.clearState(combatSession);
    }
  }

  private static void testNonCombatRejection() {
    byte[] payload = buildSerialBatch(10_001, 16);

    // 1. Village session (villageEntry == true)
    Session villageSession = newCombatSession("l060-village", 2001);
    villageSession.villageEntry(true);
    P12CombatReports.ActorReportState villageState = new P12CombatReports.ActorReportState();
    L060_ProjectileBoundGuard.GuardResult villageRes =
        L060_ProjectileBoundGuard.trackBounded(villageSession, villageState, payload, true, 2_000_000L);
    check(villageRes.accepted() == 0, "village session accepted must be 0");
    check(villageRes.rejectedNonCombat() == 16, "village session rejectedNonCombat must be 16");
    check(villageState.activeProjectiles.isEmpty(), "village state activeProjectiles must be empty");

    // 2. Unbound actor (playerSerial == 0)
    Session unboundSession = new Session("l060-unbound", null, Stage.GAME);
    unboundSession.villageEntry(false);
    P12CombatReports.ActorReportState unboundState = new P12CombatReports.ActorReportState();
    L060_ProjectileBoundGuard.GuardResult unboundRes =
        L060_ProjectileBoundGuard.trackBounded(unboundSession, unboundState, payload, true, 2_000_000L);
    check(unboundRes.accepted() == 0, "unbound session accepted must be 0");
    check(unboundRes.rejectedNonCombat() == 16, "unbound session rejectedNonCombat must be 16");

    // 3. Null session (no stageRoom)
    P12CombatReports.ActorReportState nullState = new P12CombatReports.ActorReportState();
    L060_ProjectileBoundGuard.GuardResult nullRes =
        L060_ProjectileBoundGuard.trackBounded(null, nullState, payload, true, 2_000_000L);
    check(nullRes.accepted() == 0, "null session accepted must be 0");
    check(nullRes.rejectedNonCombat() == 16, "null session rejectedNonCombat must be 16");
    check(L060_ProjectileBoundGuard.activeSessionBuckets() == 0, "no buckets created for rejected calls");

    System.out.printf(
        "[PASS] Non-combat rejection: villageRejected=%d unboundRejected=%d nullSessionRejected=%d%n",
        villageRes.rejectedNonCombat(),
        unboundRes.rejectedNonCombat(),
        nullRes.rejectedNonCombat());
  }

  private static void testTtlExpirationAndDestroyReclamation() {
    Session session = newCombatSession("l060-ttl", 3001);
    P12CombatReports.ActorReportState state = new P12CombatReports.ActorReportState();
    long t0 = 5_000_000L;
    try {
      // Fill up to 256 using 4 frames of 64 entries each.
      for (int batch = 0; batch < 4; batch++) {
        byte[] payload = buildSerialBatch(batch * 64 + 1, 64);
        L060_ProjectileBoundGuard.GuardResult fillRes =
            L060_ProjectileBoundGuard.trackBounded(session, state, payload, true, t0);
        check(fillRes.accepted() == 64, "fill batch should accept 64");
      }
      check(state.activeProjectiles.size() == 256, "state should be full at 256");

      // Before TTL expires, new serials are rejected due to capacity.
      byte[] blockedPayload = buildSerialBatch(90_001, 4);
      L060_ProjectileBoundGuard.GuardResult blockedRes =
          L060_ProjectileBoundGuard.trackBounded(session, state, blockedPayload, true, t0 + 1_000L);
      check(blockedRes.accepted() == 0 && blockedRes.rejectedCapacity() == 4, "full cap rejects new");

      // Advance clock past PROJECTILE_TTL_MS (30_000L -> +31_000L).
      byte[] freshPayload = buildSerialBatch(91_001, 5);
      L060_ProjectileBoundGuard.GuardResult ttlRes =
          L060_ProjectileBoundGuard.trackBounded(session, state, freshPayload, true, t0 + 31_000L);
      check(ttlRes.evictedExpired() == 256, "expected 256 expired evicted, got " + ttlRes.evictedExpired());
      check(ttlRes.accepted() == 5, "expected 5 fresh serials accepted, got " + ttlRes.accepted());
      check(state.activeProjectiles.size() == 5, "activeProjectiles size should be 5");
      check(L060_ProjectileBoundGuard.trackedCount(session) == 5, "trackedCount should be 5");

      // Destroy all 5 via OP_DESTROY_PROJ (add == false).
      L060_ProjectileBoundGuard.GuardResult destroyRes =
          L060_ProjectileBoundGuard.trackBounded(session, state, freshPayload, false, t0 + 31_500L);
      check(destroyRes.accepted() == 5, "destroy should process 5 entries");
      check(state.activeProjectiles.isEmpty(), "activeProjectiles must be empty after destroy");
      check(L060_ProjectileBoundGuard.trackedCount(session) == 0, "trackedCount must be 0 after destroy");
      check(L060_ProjectileBoundGuard.activeSessionBuckets() == 0, "empty bucket must be reclaimed");

      System.out.printf(
          "[PASS] TTL expiration & OP_DESTROY_PROJ: evictedExpired=%d freshAccepted=%d afterDestroy=%d buckets=%d%n",
          ttlRes.evictedExpired(),
          ttlRes.accepted(),
          state.activeProjectiles.size(),
          L060_ProjectileBoundGuard.activeSessionBuckets());
    } finally {
      L060_ProjectileBoundGuard.clearSession(session);
    }
  }

  private static void testConcurrentStressAndClearSession() throws Exception {
    Session session = newCombatSession("l060-concurrent", 4001);
    P12CombatReports.ActorReportState state = new P12CombatReports.ActorReportState();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    CountDownLatch startGate = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int tid = 0; tid < CONCURRENT_THREADS; tid++) {
        final int workerId = tid;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    startGate.await();
                  } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ie);
                  }
                  long baseClock = 9_000_000L;
                  for (int iter = 0; iter < CONCURRENT_ITERS_PER_THREAD; iter++) {
                    int baseSerial = (workerId * 100_000) + (iter * 64) + 1;
                    byte[] addBody = buildSerialBatch(baseSerial, 64);
                    L060_ProjectileBoundGuard.trackBounded(
                        session, state, addBody, true, baseClock + iter * 10L);
                    if ((iter & 1) == 1) {
                      byte[] delBody = buildSerialBatch(baseSerial, 32);
                      L060_ProjectileBoundGuard.trackBounded(
                          session, state, delBody, false, baseClock + iter * 10L + 1L);
                    }
                  }
                }));
      }
      startGate.countDown();
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }

      int finalActive = state.activeProjectiles.size();
      int finalTracked = L060_ProjectileBoundGuard.trackedCount(session);
      check(
          finalActive <= L060_ProjectileBoundGuard.MAX_ACTIVE_PROJECTILES_PER_ACTOR,
          "concurrent final size <= 256, got " + finalActive);
      check(
          finalTracked == finalActive,
          "concurrent trackedCount (" + finalTracked + ") == activeProjectiles (" + finalActive + ")");

      L060_ProjectileBoundGuard.clearSession(session);
      int bucketsAfterClear = L060_ProjectileBoundGuard.activeSessionBuckets();
      check(bucketsAfterClear == 0, "activeSessionBuckets after clearSession must be 0, got " + bucketsAfterClear);

      System.out.printf(
          "[PASS] 8-thread concurrent stress: finalActive=%d finalTracked=%d bucketsAfterClear=%d%n",
          finalActive, finalTracked, bucketsAfterClear);
    } finally {
      pool.shutdownNow();
      L060_ProjectileBoundGuard.clearSession(session);
    }
  }

  private static Session newCombatSession(String id, int playerSerial) {
    Session session = new Session(id, null, Stage.GAME);
    session.playerSerial(playerSerial);
    session.villageEntry(false);
    return session;
  }

  private static byte[] buildSerialBatch(int startSerial, int count) {
    byte[] body = new byte[8 + count * 4];
    putU32(body, 0, 1); // tag+type header
    putU32(body, 4, count);
    for (int i = 0; i < count; i++) {
      putU32(body, 8 + i * 4, startSerial + i);
    }
    return body;
  }

  private static void putU32(byte[] buf, int offset, int value) {
    buf[offset] = (byte) (value & 0xFF);
    buf[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    buf[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    buf[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L060_ProjectileBoundFuzzTest FAILED: " + message);
    }
  }
}
