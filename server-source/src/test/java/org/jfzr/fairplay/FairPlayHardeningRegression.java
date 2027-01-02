package org.jfzr.fairplay;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.admin.ServerTuning;
import org.jfzr.data.Database;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;

/**
 * Targeted regression suite for FairPlay policy torn-read fallback, fail-closed disconnect on DB
 * write failures, bounded STATES cleanup, and risk-tiered FairPlayRiskRegistry eviction.
 */
public final class FairPlayHardeningRegression {
  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    verifyPolicyConcurrentTornReadsAndFallback();
    verifyFailClosedKickAndNonSwallowedSignalsOnDbWriteFailure();
    verifyStatesIdleTtlClosedChannelAndCapacityCap();
    verifyRiskRegistryAntiWashoutAndTieredEviction();
    verifyEvictedTelemetryRetentionAndConcurrentSortSafety();
    verifyPolicyFromSnapshotDefense();
    verifyBlinkSingleConsumptionAndMobilityCompatibility();
    verifyCharacterEconomyStateTtlAndHighRiskCap();
    System.out.println("FairPlayHardeningRegression PASS assertions=" + assertions);
  }

  private static void verifyPolicyConcurrentTornReadsAndFallback() throws Exception {
    Path dir = Files.createTempDirectory("fp-policy-torn-");
    Path dbPath = dir.resolve("policy.sqlite");
    Path freshDbPath = dir.resolve("fresh-policy.sqlite");
    Method bind = ServerTuning.class.getDeclaredMethod("bind", Database.class, ServerTuning.class);
    bind.setAccessible(true);
    Method remove = ServerTuning.class.getDeclaredMethod("remove", Database.class);
    remove.setAccessible(true);
    Method replaceSnapshot = ServerTuning.class.getDeclaredMethod("replaceSnapshot", Map.class);
    replaceSnapshot.setAccessible(true);
    Constructor<ServerTuning> ctor = ServerTuning.class.getDeclaredConstructor();
    ctor.setAccessible(true);
    Field valuesField = ServerTuning.class.getDeclaredField("values");
    valuesField.setAccessible(true);

    try (Database db = new Database(dbPath.toString());
        Database freshDb = new Database(freshDbPath.toString())) {
      ServerTuning tuning = ctor.newInstance();
      bind.invoke(null, db, tuning);

      Map<String, Double> lowPolicy =
          Map.of("observe", 10.0, "correct", 20.0, "quarantine", 30.0, "suspend", 40.0);
      Map<String, Double> highPolicy =
          Map.of("observe", 50.0, "correct", 60.0, "quarantine", 70.0, "suspend", 80.0);
      replaceSnapshot.invoke(tuning, lowPolicy);

      AtomicBoolean running = new AtomicBoolean(true);
      ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
      CountDownLatch start = new CountDownLatch(1);
      var pool = Executors.newFixedThreadPool(5);
      List<Future<?>> futures = new ArrayList<>();

      futures.add(
          pool.submit(
              () -> {
                try {
                  start.await(5, TimeUnit.SECONDS);
                  for (int i = 0; i < 4000; i++) {
                    replaceSnapshot.invoke(tuning, (i & 1) == 0 ? highPolicy : lowPolicy);
                  }
                } catch (Throwable t) {
                  errors.add(t);
                } finally {
                  running.set(false);
                }
              }));

      for (int r = 0; r < 4; r++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    start.await(5, TimeUnit.SECONDS);
                    while (running.get()) {
                      FairPlayEnforcementEngine.Policy p = FairPlayReportBridge.policyFor(db);
                      check(p != null, "policy non-null under concurrency");
                      check(
                          p.watch() > 0
                              && p.watch() < p.correct()
                              && p.correct() < p.quarantine()
                              && p.quarantine() < p.suspend()
                              && p.suspend() <= 1000,
                          "policy strictly monotonic under concurrency: " + p);
                    }
                  } catch (Throwable t) {
                    errors.add(t);
                  }
                }));
      }

      start.countDown();
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
      pool.shutdown();
      check(errors.isEmpty(), "concurrent policyFor errors: " + errors);

      // Seed a known custom valid policy, then inject a non-monotonic map -> must fall back to cached.
      Map<String, Double> customValid =
          Map.of("observe", 25.0, "correct", 55.0, "quarantine", 80.0, "suspend", 95.0);
      replaceSnapshot.invoke(tuning, customValid);
      FairPlayEnforcementEngine.Policy cached = FairPlayReportBridge.policyFor(db);
      check(
          cached.watch() == 25.0
              && cached.correct() == 55.0
              && cached.quarantine() == 80.0
              && cached.suspend() == 95.0,
          "custom valid policy cached");

      valuesField.set(
          tuning,
          Map.of("observe", 90.0, "correct", 20.0, "quarantine", 80.0, "suspend", 50.0));
      FairPlayEnforcementEngine.Policy recovered = FairPlayReportBridge.policyFor(db);
      check(recovered.equals(cached), "non-monotonic thresholds fall back to cached valid policy");

      // Fresh DB with no prior valid policy and corrupted thresholds -> falls back to Policy.standard().
      ServerTuning freshTuning = ctor.newInstance();
      valuesField.set(
          freshTuning,
          Map.of("observe", 90.0, "correct", 20.0, "quarantine", 80.0, "suspend", 50.0));
      bind.invoke(null, freshDb, freshTuning);
      FairPlayEnforcementEngine.Policy standardFallback = FairPlayReportBridge.policyFor(freshDb);
      check(
          standardFallback.equals(FairPlayEnforcementEngine.Policy.standard()),
          "uncached DB with invalid thresholds falls back to Policy.standard()");

      remove.invoke(null, db);
      remove.invoke(null, freshDb);
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyFailClosedKickAndNonSwallowedSignalsOnDbWriteFailure()
      throws Exception {
    Path dir = Files.createTempDirectory("fp-fail-closed-");
    Path dbPath = dir.resolve("fail-closed.sqlite");
    String prevEnforceBan = System.getProperty("jfzr.p9.fairplayEnforce");
    try (Database db = new Database(dbPath.toString())) {
      try (var conn = db.open();
          var stmt = conn.createStatement()) {
        FairPlayBanStore.ensureSchema(conn);
        stmt.execute(
            "CREATE TRIGGER inject_fp_write_fail BEFORE INSERT ON p9_fairplay_evidence "
                + "BEGIN SELECT RAISE(ABORT, 'injected_sqlite_lock_timeout'); END");
      }

      // Case 1: enforceBan=true, QUARANTINE grade (geometry violation weight 85) -> fail-closed kick.
      System.setProperty("jfzr.p9.fairplayEnforce", "true");
      EmbeddedChannel quarantineCh = new EmbeddedChannel();
      Session quarantineSession = newSession("fp-kick-q", 301, "cheater_q", 1001, quarantineCh);
      try {
        Signal geo = FairPlayReportBridge.recordGeometryViolation(db, quarantineSession);
        check(
            geo.kind() == Signal.Kind.GEOMETRY && !geo.allowedEvent(),
            "geometry signal preserved despite DB write failure");
        check(quarantineSession.isRevoked(), "QUARANTINE triggers fail-closed session.revoke()");
        check(!quarantineCh.isOpen(), "QUARANTINE triggers fail-closed channel.close()");
        check(
            SessionObservations.list(db).stream()
                .anyMatch(r -> Signal.Kind.GEOMETRY.equals(r.get("category"))),
            "QUARANTINE fallback still records SessionObservations");
      } finally {
        FairPlayReportBridge.clear(quarantineSession);
        quarantineCh.close();
      }

      // Case 2: enforceBan=true, AUTO_SUSPEND grade (score >= 100) -> fail-closed kick.
      EmbeddedChannel suspendCh = new EmbeddedChannel();
      Session suspendSession = newSession("fp-kick-s", 302, "cheater_s", 1002, suspendCh);
      try {
        Signal rebirth1 =
            FairPlayReportBridge.recordUnauthorizedRebirth(
                db, suspendSession, new float[] {500f, 0f, 500f});
        check(
            rebirth1.kind() == Signal.Kind.DISCONTINUITY && !rebirth1.allowedEvent(),
            "unauthorized rebirth signal preserved despite DB write failure");
        // Second violation pushes score past 100 -> AUTO_SUSPEND.
        EmbeddedChannel suspendCh2 = new EmbeddedChannel();
        Session suspendSession2 = newSession("fp-kick-s2", 302, "cheater_s", 1002, suspendCh2);
        try {
          Signal rebirth2 =
              FairPlayReportBridge.recordUnauthorizedRebirth(
                  db, suspendSession2, new float[] {900f, 0f, 900f});
          check(
              rebirth2.kind() == Signal.Kind.DISCONTINUITY && !rebirth2.allowedEvent(),
              "second rebirth signal preserved");
          check(suspendSession2.isRevoked(), "AUTO_SUSPEND triggers fail-closed session.revoke()");
          check(!suspendCh2.isOpen(), "AUTO_SUSPEND triggers fail-closed channel.close()");
        } finally {
          FairPlayReportBridge.clear(suspendSession2);
          suspendCh2.close();
        }
      } finally {
        FairPlayReportBridge.clear(suspendSession);
        suspendCh.close();
      }

      // Case 3: enforceBan=false -> all detection paths return non-OK signals without kicking.
      System.setProperty("jfzr.p9.fairplayEnforce", "false");
      EmbeddedChannel observeCh = new EmbeddedChannel();
      Session observeSession = newSession("fp-observe-fail", 303, "observer_u", 1003, observeCh);
      try {
        Signal posBase =
            FairPlayReportBridge.checkPosition(db, observeSession, new float[] {0f, 0f, 0f}, 1000L);
        check(posBase.allowedEvent(), "baseline position ok");
        Signal posCheat =
            FairPlayReportBridge.checkPosition(
                db, observeSession, new float[] {9999f, 0f, 0f}, 1050L);
        check(
            posCheat.kind() == Signal.Kind.DISCONTINUITY && !posCheat.allowedEvent(),
            "checkPosition returns non-OK signal on DB write failure");

        Signal healCheat = FairPlayReportBridge.checkHeal(db, observeSession, 1003L, 900L, false);
        check(!healCheat.allowedEvent(), "checkHeal returns non-OK signal on DB write failure");

        Signal mpCheat = FairPlayReportBridge.checkMpDelta(db, observeSession, 1003, 450);
        check(!mpCheat.allowedEvent(), "checkMpDelta returns non-OK signal on DB write failure");

        check(
            FairPlayReportBridge.checkSkillCast(db, observeSession, 0x77, 1000L, 10L)
                .allowedEvent(),
            "first skill cast ok");
        Signal cdCheat = FairPlayReportBridge.checkSkillCast(db, observeSession, 0x77, 1000L, 10L);
        check(
            cdCheat.kind() == Signal.Kind.COOLDOWN && !cdCheat.allowedEvent(),
            "checkSkillCast returns non-OK signal on DB write failure");

        Signal protoCheat =
            FairPlayReportBridge.checkProtocolMessage(
                db,
                observeSession,
                EconomyAndProtocolValidator.Scene.TOWN,
                EconomyAndProtocolValidator.Scene.STAGE,
                1L,
                10L);
        check(
            protoCheat.kind() == Signal.Kind.PHASE && !protoCheat.allowedEvent(),
            "checkProtocolMessage returns non-OK signal on DB write failure");

        Signal currencyCheat =
            FairPlayReportBridge.auditCurrencyDelta(
                db,
                observeSession,
                EconomyAndProtocolValidator.Source.UNSPECIFIED,
                100L,
                50L,
                150L);
        check(
            currencyCheat.kind() == Signal.Kind.CURRENCY && !currencyCheat.allowedEvent(),
            "auditCurrencyDelta returns non-OK signal on DB write failure");

        check(!observeSession.isRevoked(), "observe-only mode does not revoke session on DB failure");
        check(observeCh.isOpen(), "observe-only mode does not close channel on DB failure");
      } finally {
        FairPlayReportBridge.clear(observeSession);
        observeCh.close();
      }
    } finally {
      if (prevEnforceBan == null) {
        System.clearProperty("jfzr.p9.fairplayEnforce");
      } else {
        System.setProperty("jfzr.p9.fairplayEnforce", prevEnforceBan);
      }
      deleteTree(dir);
    }
  }

  private static void verifyStatesIdleTtlClosedChannelAndCapacityCap() {
    List<Session> created = new ArrayList<>();
    List<EmbeddedChannel> channels = new ArrayList<>();
    try {
      long now = System.currentTimeMillis();
      EmbeddedChannel activeCh = new EmbeddedChannel();
      EmbeddedChannel idleCh = new EmbeddedChannel();
      EmbeddedChannel closedCh = new EmbeddedChannel();
      channels.add(activeCh);
      channels.add(idleCh);
      channels.add(closedCh);

      Session active = newSession("st-active", 401, "u_active", 2001, activeCh);
      Session idle = newSession("st-idle", 402, "u_idle", 2002, idleCh);
      Session closed = newSession("st-closed", 403, "u_closed", 2003, closedCh);
      created.add(active);
      created.add(idle);
      created.add(closed);

      FairPlayReportBridge.checkSkillCast(null, active, 1, 100L, 1L);
      FairPlayReportBridge.checkSkillCast(null, idle, 1, 100L, 1L);
      FairPlayReportBridge.checkSkillCast(null, closed, 1, 100L, 1L);
      int before = FairPlayReportBridge.stateCount();
      check(before >= 3, "three session states registered");

      FairPlayReportBridge.touchStateForTest(
          idle, now - FairPlayReportBridge.STATE_IDLE_TTL_MS - 1_000L);
      closedCh.close();
      FairPlayReportBridge.evictStaleStates(
          now, FairPlayReportBridge.STATE_IDLE_TTL_MS, FairPlayReportBridge.STATE_MAX_ENTRIES);

      check(
          FairPlayReportBridge.stateCount() <= before - 2,
          "idle TTL and closed-channel sessions evicted");

      // Capacity cap test: add 6 clean sessions and 2 high-risk sessions, cap to 4.
      List<Session> highRiskSessions = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        EmbeddedChannel ch = new EmbeddedChannel();
        channels.add(ch);
        Session s = newSession("st-hr-" + i, 500 + i, "hr_" + i, 3000 + i, ch);
        created.add(s);
        highRiskSessions.add(s);
        FairPlayReportBridge.recordGeometryViolation(null, s);
      }
      for (int i = 0; i < 6; i++) {
        EmbeddedChannel ch = new EmbeddedChannel();
        channels.add(ch);
        Session s = newSession("st-clean-" + i, 600 + i, "clean_" + i, 4000 + i, ch);
        created.add(s);
        FairPlayReportBridge.checkSkillCast(null, s, 2, 100L, 1L);
      }
      FairPlayReportBridge.evictStaleStates(now, FairPlayReportBridge.STATE_IDLE_TTL_MS, 4);
      check(FairPlayReportBridge.stateCount() <= 4, "STATES strictly capped to maxEntries");
      for (Session hr : highRiskSessions) {
        check(
            FairPlayReportBridge.lastSignal(hr).kind() == Signal.Kind.GEOMETRY,
            "high-risk session retained over clean sessions during STATES cap eviction");
      }
    } finally {
      for (Session s : created) {
        FairPlayReportBridge.clear(s);
      }
      for (EmbeddedChannel ch : channels) {
        ch.close();
      }
    }
  }

  private static void verifyRiskRegistryAntiWashoutAndTieredEviction() throws Exception {
    Path dir = Files.createTempDirectory("fp-risk-registry-");
    Path dbPath = dir.resolve("registry.sqlite");
    Path fullDbPath = dir.resolve("registry-full.sqlite");
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();

    try (Database db = new Database(dbPath.toString());
        Database fullDb = new Database(fullDbPath.toString())) {
      long baseMs = 10_000L;
      FairPlayEnforcementEngine cheater =
          FairPlayRiskRegistry.engineFor(
              db, "cheater_main", 777L, policy, baseMs, 10_000, 3_600_000L);
      Signal cheatSignal = Signal.issue(Signal.Kind.SPEED, 70, 50.0, 6.0);
      FairPlayEnforcementEngine.Decision d1 = cheater.assessMonotonic(777L, baseMs, cheatSignal);
      check(d1.score() >= 70.0 && d1.grade() == FairPlayEnforcementEngine.Grade.CORRECT, "seed cheater");
      check(cheater.hasActiveViolations(baseMs + 1000L), "cheater has active violations");
      check(cheater.currentScoreSnapshot(baseMs + 1000L) > 60.0, "cheater score snapshot positive");

      // Innocent low-risk player with OK signals.
      FairPlayEnforcementEngine innocent =
          FairPlayRiskRegistry.engineFor(
              db, "innocent_player", 888L, policy, baseMs + 100L, 10_000, 3_600_000L);
      FairPlayEnforcementEngine.Decision okDecision =
          innocent.assessMonotonic(888L, baseMs + 100L, Signal.OK);
      check(
          okDecision.grade() == FairPlayEnforcementEngine.Grade.PASS && okDecision.score() == 0.0,
          "innocent player remains PASS with 0 score");

      // Flood 12,000 zero-score alt accounts into the 10,000-capacity registry.
      for (int i = 0; i < 12_000; i++) {
        FairPlayRiskRegistry.engineFor(
            db, "alt_flood_" + i, 10_000L + i, policy, baseMs + 200L + i, 10_000, 3_600_000L);
      }
      check(
          FairPlayRiskRegistry.size(db) == 10_000,
          "registry stays strictly bounded at 10,000 under alt flood");

      // Cheater must STILL be present with intact score, not washed out!
      long afterFloodMs = baseMs + 15_000L;
      FairPlayEnforcementEngine cheaterAfter =
          FairPlayRiskRegistry.engineFor(
              db, "cheater_main", 777L, policy, afterFloodMs, 10_000, 3_600_000L);
      check(cheaterAfter == cheater, "cheater engine instance preserved after 12,000 alt flood");
      check(
          cheaterAfter.hasActiveViolations(afterFloodMs),
          "cheater active violations preserved after alt flood");
      check(
          cheaterAfter.currentScoreSnapshot(afterFloodMs) > 40.0,
          "cheater risk score preserved after alt flood");

      FairPlayEnforcementEngine.Decision d2 =
          cheaterAfter.assessMonotonic(777L, afterFloodMs, cheatSignal);
      check(
          d2.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND && d2.score() >= 100.0,
          "cheater escalates to AUTO_SUSPEND on next violation without washout");

      // Innocent player still has zero false bans.
      FairPlayEnforcementEngine innocentAfter =
          FairPlayRiskRegistry.engineFor(
              db, "innocent_player", 888L, policy, afterFloodMs + 10L, 10_000, 3_600_000L);
      FairPlayEnforcementEngine.Decision okAfter =
          innocentAfter.assessMonotonic(888L, afterFloodMs + 10L, Signal.OK);
      check(
          okAfter.grade() == FairPlayEnforcementEngine.Grade.PASS && okAfter.score() == 0.0,
          "innocent player still zero false bans");

      // Extreme edge case: all maxEntries (4) are active high-risk -> must degrade to lowest-score
      // eviction and maintain strict memory bound.
      int smallCap = 4;
      long t = 50_000L;
      FairPlayEnforcementEngine c1 =
          FairPlayRiskRegistry.engineFor(fullDb, "c1", 1L, policy, t, smallCap, 3_600_000L);
      c1.assessMonotonic(1L, t, Signal.issue(Signal.Kind.SPEED, 80, 50, 6));
      FairPlayEnforcementEngine c2 =
          FairPlayRiskRegistry.engineFor(fullDb, "c2", 2L, policy, t + 1, smallCap, 3_600_000L);
      c2.assessMonotonic(2L, t + 1, Signal.issue(Signal.Kind.SPEED, 35, 50, 6));
      FairPlayEnforcementEngine c3 =
          FairPlayRiskRegistry.engineFor(fullDb, "c3", 3L, policy, t + 2, smallCap, 3_600_000L);
      c3.assessMonotonic(3L, t + 2, Signal.issue(Signal.Kind.SPEED, 65, 50, 6));
      FairPlayEnforcementEngine c4 =
          FairPlayRiskRegistry.engineFor(fullDb, "c4", 4L, policy, t + 3, smallCap, 3_600_000L);
      c4.assessMonotonic(4L, t + 3, Signal.issue(Signal.Kind.SPEED, 35, 50, 6));

      FairPlayRiskRegistry.engineFor(fullDb, "c5", 5L, policy, t + 4, smallCap, 3_600_000L);
      check(
          FairPlayRiskRegistry.size(fullDb) == smallCap,
          "all-high-risk registry still enforces strict maxEntries cap");
      FairPlayEnforcementEngine c1Check =
          FairPlayRiskRegistry.engineFor(fullDb, "c1", 1L, policy, t + 5, smallCap, 3_600_000L);
      check(c1Check == c1, "highest-score account retained when all entries are high-risk");
      FairPlayEnforcementEngine c2Check =
          FairPlayRiskRegistry.engineFor(fullDb, "c2", 2L, policy, t + 6, smallCap, 3_600_000L);
      check(c2Check != c2, "lowest-score eldest high-risk account was evicted on overflow");

      // Idle TTL expiration still evicts high-risk entries after idleTtlMs.
      long expiredTime = t + 3_600_000L + 5_000L;
      FairPlayRiskRegistry.engineFor(fullDb, "fresh_after_ttl", 99L, policy, expiredTime, smallCap, 3_600_000L);
      check(
          FairPlayRiskRegistry.size(fullDb) == 1,
          "all idle entries including high-risk are evicted after idleTtlMs");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyEvictedTelemetryRetentionAndConcurrentSortSafety() throws Exception {
    List<Session> created = new ArrayList<>();
    List<EmbeddedChannel> channels = new ArrayList<>();
    FairPlayReportBridge.clearArchivedTelemetry();
    try {
      // Part A: Reviewed telemetry must survive closed-channel eviction.
      EmbeddedChannel closedCh = new EmbeddedChannel();
      channels.add(closedCh);
      Session reviewedSession = newSession("st-tele-evict", 701, "tele_cheater", 5001, closedCh);
      created.add(reviewedSession);

      long baseNanos = 1_000_000_000L;
      for (int step = 1; step <= 12; step++) {
        long eventNanos = baseNanos + step * 16_666_667L;
        MotionFilter.Frame frame =
            new MotionFilter.Frame(
                step,
                eventNanos,
                eventNanos,
                20.0,
                new Vec(step * 5000.0, 0.0, 0.0),
                Vec.ZERO);
        ObservationStream.Window extremeWindow =
            new ObservationStream.Window(0.0001, 999_999.0, 999_999.0);
        FairPlayReportBridge.recordTelemetrySample(reviewedSession, frame, extremeWindow);
      }

      int beforeEvict =
          FairPlayReportBridge.reviewActiveTelemetryDetailed().report().reviewStreams();
      check(beforeEvict >= 1, "reviewed telemetry stream flagged before eviction");
      int countBeforeEvict = FairPlayReportBridge.stateCount();

      closedCh.close();
      long now = System.currentTimeMillis();
      FairPlayReportBridge.evictStaleStates(
          now, FairPlayReportBridge.STATE_IDLE_TTL_MS, FairPlayReportBridge.STATE_MAX_ENTRIES);

      check(
          FairPlayReportBridge.stateCount() < countBeforeEvict,
          "closed-channel reviewed session removed from STATES");
      int afterEvict =
          FairPlayReportBridge.reviewActiveTelemetryDetailed().report().reviewStreams();
      check(
          afterEvict >= 1,
          "reviewed telemetry stream preserved in reviewActiveTelemetryDetailed after eviction");

      // Part B: Concurrent highRisk/lastTouchMs mutation during >1000 evictStaleStates calls.
      int sessionPoolSize = 48;
      int maxCap = 16;
      List<Session> concurrentSessions = new ArrayList<>(sessionPoolSize);
      for (int i = 0; i < sessionPoolSize; i++) {
        EmbeddedChannel ch = new EmbeddedChannel();
        channels.add(ch);
        Session s = newSession("st-conc-" + i, 800 + i, "conc_" + i, 6000 + i, ch);
        created.add(s);
        concurrentSessions.add(s);
        FairPlayReportBridge.checkSkillCast(null, s, 3, 100L, 1L);
      }

      AtomicBoolean running = new AtomicBoolean(true);
      ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
      CountDownLatch start = new CountDownLatch(1);
      var pool = Executors.newFixedThreadPool(4);
      List<Future<?>> futures = new ArrayList<>();

      // Two mutator threads flipping highRisk and updating lastTouchMs while re-seeding sessions.
      for (int t = 0; t < 2; t++) {
        final int offset = t;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    start.await(5, TimeUnit.SECONDS);
                    long tick = System.currentTimeMillis();
                    int iter = 0;
                    while (running.get()) {
                      Session target =
                          concurrentSessions.get((iter + offset * 7) % sessionPoolSize);
                      if ((iter & 1) == 0) {
                        FairPlayReportBridge.recordGeometryViolation(null, target);
                      } else {
                        FairPlayReportBridge.checkSkillCast(null, target, 3, 100L, 1L);
                        FairPlayReportBridge.clearHighRisk(target);
                      }
                      FairPlayReportBridge.touchStateForTest(target, tick + (iter & 31));
                      iter++;
                    }
                  } catch (Throwable ex) {
                    errors.add(ex);
                  }
                }));
      }

      // Evictor thread running >1000 capacity-cap evictions.
      futures.add(
          pool.submit(
              () -> {
                try {
                  start.await(5, TimeUnit.SECONDS);
                  long evictNow = System.currentTimeMillis();
                  for (int i = 0; i < 1200; i++) {
                    FairPlayReportBridge.evictStaleStates(
                        evictNow + i, FairPlayReportBridge.STATE_IDLE_TTL_MS, maxCap);
                  }
                } catch (Throwable ex) {
                  errors.add(ex);
                } finally {
                  running.set(false);
                }
              }));

      start.countDown();
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
      pool.shutdown();

      check(errors.isEmpty(), "concurrent evictStaleStates produced zero errors: " + errors);
      FairPlayReportBridge.evictStaleStates(
          System.currentTimeMillis(), FairPlayReportBridge.STATE_IDLE_TTL_MS, maxCap);
      check(
          FairPlayReportBridge.stateCount() <= maxCap,
          "STATES strictly bounded to maxEntries after concurrent eviction");
    } finally {
      for (Session s : created) {
        FairPlayReportBridge.clear(s);
      }
      for (EmbeddedChannel ch : channels) {
        ch.close();
      }
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyPolicyFromSnapshotDefense() {
    FairPlayEnforcementEngine.Policy std = FairPlayEnforcementEngine.Policy.standard();

    check(
        FairPlayReportBridge.policyFromSnapshot(null).equals(std),
        "null snapshot falls back to Policy.standard()");

    Map<String, Double> withNullValues = new HashMap<>();
    withNullValues.put("observe", null);
    withNullValues.put("correct", null);
    withNullValues.put("quarantine", null);
    withNullValues.put("suspend", null);
    check(
        FairPlayReportBridge.policyFromSnapshot(withNullValues).equals(std),
        "snapshot with null values falls back to Policy.standard() without NPE");

    Map<String, Double> nonMonotonic =
        Map.of("observe", 80.0, "correct", 60.0, "quarantine", 85.0, "suspend", 100.0);
    check(
        FairPlayReportBridge.policyFromSnapshot(nonMonotonic).equals(std),
        "non-monotonic snapshot falls back to Policy.standard()");

    Map<String, Double> withNaN =
        Map.of("observe", Double.NaN, "correct", 60.0, "quarantine", 85.0, "suspend", 100.0);
    check(
        FairPlayReportBridge.policyFromSnapshot(withNaN).equals(std),
        "NaN threshold snapshot falls back to Policy.standard()");

    Map<String, Double> outOfRange =
        Map.of("observe", 30.0, "correct", 60.0, "quarantine", 85.0, "suspend", 2000.0);
    check(
        FairPlayReportBridge.policyFromSnapshot(outOfRange).equals(std),
        "out-of-range suspend threshold snapshot falls back to Policy.standard()");

    Map<String, Double> validCustom =
        Map.of("observe", 20.0, "correct", 50.0, "quarantine", 80.0, "suspend", 120.0);
    FairPlayEnforcementEngine.Policy custom = FairPlayReportBridge.policyFromSnapshot(validCustom);
    check(
        custom.watch() == 20.0
            && custom.correct() == 50.0
            && custom.quarantine() == 80.0
            && custom.suspend() == 120.0,
        "valid monotonic snapshot returns custom thresholds");
  }

  private static void verifyBlinkSingleConsumptionAndMobilityCompatibility() throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newSession("st-blink-compat", 901, "blink_tester", 7001, ch);
    try {
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "mobility baseline accepted");

      // BLINK grants single teleport only; second teleport in same 5000ms window must trigger DISCONTINUITY.
      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.BLINK, 5000L);
      Thread.sleep(20L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {8000f, 0f, 0f}, 1020L)
              .allowedEvent(),
          "first BLINK teleport allowed");
      Thread.sleep(20L);
      Signal secondBlink =
          FairPlayReportBridge.checkPosition(null, session, new float[] {16000f, 0f, 0f}, 1040L);
      check(
          !secondBlink.allowedEvent() && secondBlink.kind() == Signal.Kind.DISCONTINUITY,
          "second teleport inside same BLINK window triggers DISCONTINUITY");

      // Second BLINK test: high-altitude flight after first consumed BLINK must trigger non-OK violation.
      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.BLINK, 5000L);
      Thread.sleep(20L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {10000f, 0f, 0f}, 1060L)
              .allowedEvent(),
          "first BLINK before flight check allowed");
      Thread.sleep(20L);
      Signal flightAfterBlink =
          FairPlayReportBridge.checkPosition(null, session, new float[] {10000f, 5000f, 0f}, 1080L);
      check(
          !flightAfterBlink.allowedEvent()
              && (flightAfterBlink.kind() == Signal.Kind.FLIGHT
                  || flightAfterBlink.kind() == Signal.Kind.DISCONTINUITY),
          "high-altitude move after consumed BLINK triggers FLIGHT or DISCONTINUITY");

      // DASH window continues to allow multiple consecutive fast horizontal frames.
      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.DASH, 1000L);
      Thread.sleep(150L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {10300f, 0f, 0f}, 1230L)
              .allowedEvent(),
          "first DASH frame allowed");
      Thread.sleep(150L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {10600f, 0f, 0f}, 1380L)
              .allowedEvent(),
          "second DASH frame allowed inside same window");

      // KNOCKBACK window continues to allow multiple consecutive airborne frames.
      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.KNOCKBACK, 1000L);
      Thread.sleep(150L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {10900f, 200f, 0f}, 1530L)
              .allowedEvent(),
          "first KNOCKBACK frame allowed");
      Thread.sleep(150L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {11200f, 350f, 0f}, 1680L)
              .allowedEvent(),
          "second KNOCKBACK frame allowed inside same window");

      // clearMobilityWindow immediately restores strict detection.
      FairPlayReportBridge.clearMobilityWindow(session);
      Signal afterClear =
          FairPlayReportBridge.checkPosition(null, session, new float[] {22000f, 0f, 0f}, 1700L);
      check(
          afterClear.kind() == Signal.Kind.DISCONTINUITY,
          "teleport after clearMobilityWindow triggers DISCONTINUITY");

      // Window expiration restores strict detection.
      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.BLINK, 30L);
      Thread.sleep(60L);
      Signal afterExpiry =
          FairPlayReportBridge.checkPosition(null, session, new float[] {30000f, 0f, 0f}, 1760L);
      check(
          afterExpiry.kind() == Signal.Kind.DISCONTINUITY,
          "teleport after expired BLINK window triggers DISCONTINUITY");
    } finally {
      FairPlayReportBridge.clear(session);
      ch.close();
    }
  }

  private static void verifyCharacterEconomyStateTtlAndHighRiskCap() throws Exception {
    Path dir = Files.createTempDirectory("fp-char-econ-cap-");
    Path dbPath = dir.resolve("char-econ.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      long highRiskCharId = 90_001L;
      long expiredCharId = 90_002L;

      // Seed 1 high-risk offline character (UNSPECIFIED source triggers CURRENCY violation).
      Signal hrSignal =
          FairPlayReportBridge.auditCurrencyDelta(
              db,
              highRiskCharId,
              EconomyAndProtocolValidator.Source.UNSPECIFIED,
              100L,
              50L,
              150L);
      check(
          !hrSignal.allowedEvent() && hrSignal.kind() == Signal.Kind.CURRENCY,
          "offline high-risk currency audit returns CURRENCY signal");

      // Seed 1 clean character that will expire by idle TTL.
      Signal expiredSignal =
          FairPlayReportBridge.auditCurrencyDelta(
              db,
              expiredCharId,
              EconomyAndProtocolValidator.Source.QUEST,
              100L,
              50L,
              150L);
      check(expiredSignal.allowedEvent(), "clean offline currency audit allowed");

      long now = System.currentTimeMillis();
      FairPlayReportBridge.touchCharacterEconomyStateForTest(
          db, expiredCharId, now - FairPlayReportBridge.CHAR_ECONOMY_IDLE_TTL_MS - 1_000L);
      FairPlayReportBridge.evictStaleCharacterEconomyStates(
          db,
          now,
          FairPlayReportBridge.CHAR_ECONOMY_IDLE_TTL_MS,
          FairPlayReportBridge.CHAR_ECONOMY_MAX_ENTRIES);
      check(
          FairPlayReportBridge.characterEconomyStateCount(db) == 1,
          "expired idle offline character economy state evicted by TTL");

      // Flood clean offline characters past small maxEntries cap.
      int smallCap = 4;
      for (int i = 0; i < 12; i++) {
        FairPlayReportBridge.auditCurrencyDelta(
            db,
            91_000L + i,
            EconomyAndProtocolValidator.Source.QUEST,
            100L,
            10L,
            110L);
      }
      FairPlayReportBridge.evictStaleCharacterEconomyStates(
          db, System.currentTimeMillis(), FairPlayReportBridge.CHAR_ECONOMY_IDLE_TTL_MS, smallCap);

      check(
          FairPlayReportBridge.characterEconomyStateCount(db) <= smallCap,
          "CHARACTER_ECONOMY_STATES strictly capped to maxEntries");
      check(
          FairPlayReportBridge.lastCharacterCurrencySignal(db, highRiskCharId).kind()
              == Signal.Kind.CURRENCY,
          "high-risk offline character state and lastCharacterCurrencySignal retained over clean entries");
    } finally {
      deleteTree(dir);
    }
  }

  private static Session newSession(
      String id, int charId, String account, int serial, EmbeddedChannel channel) {
    Session session = new Session(id, channel, null);
    session.characterId(charId);
    session.account(account);
    session.playerSerial(serial);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(300.0);
    session.combatPlayerMp(100.0);
    return session;
  }

  private static void deleteTree(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }
}
