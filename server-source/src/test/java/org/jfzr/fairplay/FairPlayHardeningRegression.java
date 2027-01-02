package org.jfzr.fairplay;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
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
import org.jfzr.feature.P12CombatReports;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.Packet;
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
    verifyMovementLagRecoveryWindowBoundsAndPhysics();
    verifyLagRecoveryEndToEndAndCheaterPullback();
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

  private static void verifyMovementLagRecoveryWindowBoundsAndPhysics() {
    var bounds =
        new MovementConsistencyValidator.Bounds(
            new Vec(-100_000, -10_000, -100_000), new Vec(100_000, 10_000, 100_000));
    var auth =
        new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, 981.0);
    var openWorld = new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {});

    // 1) 3.1s lag stall at <= 1200 cm/s -> accepted, anchor advances, budget zeroed.
    var v = new MovementConsistencyValidator(openWorld, bounds);
    check(
        v.observe(0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
            == Signal.OK,
        "lag recovery anchor init");
    check(
        v.observe(
                3100L,
                3100L,
                new Vec(3600.0, 0.0, 0.0),
                0.0,
                auth,
                MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        "3.1s lag stall within legal average speed accepted");
    check(
        Math.abs(v.lastAccepted().x() - 3600.0) < 1e-6,
        "anchor advanced to (3600, 0, 0) on lag recovery");
    // Budget must be zeroed so a 200cm step in 100ms (> 128cm = 1280*0.1) is rejected as SPEED.
    Signal burstAfterLag =
        v.observe(
            3200L,
            3200L,
            new Vec(3800.0, 0.0, 0.0),
            0.0,
            auth,
            MovementConsistencyValidator.Transition.NONE);
    check(
        burstAfterLag.kind() == Signal.Kind.SPEED && !burstAfterLag.allowedEvent(),
        "lag recovery zeros sprint budget to prevent post-lag burst hoarding");
    // Normal 10cm / 100ms steps continue smoothly.
    for (int i = 1; i <= 6; i++) {
      Signal step =
          v.observe(
              3100L + i * 100L,
              3100L + i * 100L,
              new Vec(3600.0 + i * 10.0, 0.0, 0.0),
              0.0,
              auth,
              MovementConsistencyValidator.Transition.NONE);
      check(step == Signal.OK, "normal post-lag step " + i + " returns OK");
    }

    // 2) > 8.0s lag window still rejected even if average speed <= limit.
    var overWindow = new MovementConsistencyValidator(openWorld, bounds);
    overWindow.observe(
        0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY);
    Signal tooLate =
        overWindow.observe(
            8500L,
            8500L,
            new Vec(8000.0, 0.0, 0.0),
            0.0,
            auth,
            MovementConsistencyValidator.Transition.NONE);
    check(!tooLate.allowedEvent(), "realDt > 8.0s is not eligible for lag recovery");
    check(
        overWindow.lastAccepted().equals(Vec.ZERO),
        "anchor stays at origin when realDt > 8.0s rejected");

    // 3) Average speed over limit (6000cm in 3.1s -> 1935 cm/s > 1280 cm/s) still rejected.
    var speedCheat = new MovementConsistencyValidator(openWorld, bounds);
    speedCheat.observe(
        0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY);
    Signal cheatSig =
        speedCheat.observe(
            3100L,
            3100L,
            new Vec(6000.0, 0.0, 0.0),
            0.0,
            auth,
            MovementConsistencyValidator.Transition.NONE);
    check(
        !cheatSig.allowedEvent()
            && (cheatSig.kind() == Signal.Kind.DISCONTINUITY
                || cheatSig.kind() == Signal.Kind.SPEED),
        "6000cm in 3.1s rejected as SPEED or DISCONTINUITY");
    check(
        speedCheat.lastAccepted().equals(Vec.ZERO),
        "anchor stays at origin on 3.1s speed cheat");

    // 4) Wall collision and flight checks still enforced during lag recovery.
    var walledWorld =
        new ServerPhysicsWorld(
            true,
            List.of(new SweptColliderCCD.Box(1, new Vec(1000, -10, -100), new Vec(1010, 500, 100))),
            List.of(),
            false,
            ignored -> {});
    var wallCheck = new MovementConsistencyValidator(walledWorld, bounds);
    wallCheck.observe(
        0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY);
    Signal wallSig =
        wallCheck.observe(
            3100L,
            3100L,
            new Vec(3600.0, 0.0, 0.0),
            0.0,
            auth,
            MovementConsistencyValidator.Transition.NONE);
    check(wallSig.kind() == Signal.Kind.GEOMETRY, "wall clip during lag recovery rejected");
    check(wallCheck.lastAccepted().equals(Vec.ZERO), "anchor unchanged on lag wall clip");

    var flightCheck = new MovementConsistencyValidator(openWorld, bounds);
    flightCheck.observe(
        0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY);
    Signal flightSig =
        flightCheck.observe(
            3100L,
            3100L,
            new Vec(3600.0, 900.0, 0.0),
            0.0,
            auth,
            MovementConsistencyValidator.Transition.NONE);
    check(flightSig.kind() == Signal.Kind.FLIGHT, "illegal altitude during lag recovery rejected");
    check(flightCheck.lastAccepted().equals(Vec.ZERO), "anchor unchanged on lag flight");
  }

  private static void verifyLagRecoveryEndToEndAndCheaterPullback() throws Exception {
    Path dir = Files.createTempDirectory("fp-lag-pullback-");
    Path dbPath = dir.resolve("lag-pullback.sqlite");
    String prevEnforceBan = System.getProperty(FairPlayReportBridge.FAIRPLAY_ENFORCE_PROP);
    String prevEnforceReports = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    EmbeddedChannel legitCh = new EmbeddedChannel();
    EmbeddedChannel cheatCh = new EmbeddedChannel();
    EmbeddedChannel townCh = new EmbeddedChannel();
    EmbeddedChannel graceCh = new EmbeddedChannel();
    Session legitSession = newSession("fp-legit-lag", 701, "legit_lag_user", 5001, legitCh);
    Session cheatSession = newSession("fp-cheat-lag", 702, "cheat_lag_user", 5002, cheatCh);
    Session townSession = newSession("fp-town-pullback", 703, "town_pullback_user", 5003, townCh);
    Session graceSession = newSession("fp-grace-pullback", 704, "grace_pullback_user", 5004, graceCh);
    try (Database db = new Database(dbPath.toString())) {
      System.setProperty(FairPlayReportBridge.FAIRPLAY_ENFORCE_PROP, "true");
      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);

      // Seed baseline anchors for legit and 3.1s cheater simultaneously to share one 3.1s sleep.
      legitSession.scenePosition(new float[] {0f, 0f, 0f});
      cheatSession.scenePosition(new float[] {0f, 0f, 0f});
      check(
          FairPlayReportBridge.checkPosition(db, legitSession, new float[] {0f, 0f, 0f}, 1000L)
              == Signal.OK,
          "legit baseline anchor OK");
      Packet cheatInit = VillagePositionStream.encodePositionSync(5002, new float[] {0f, 0f, 0f}, 1000);
      List<Packet> cheatPullbacks = new ArrayList<>();
      P12CombatReports.handle(
          db,
          cheatSession,
          cheatInit,
          null,
          (op, body) -> cheatPullbacks.add(new Packet(op, body)));
      check(cheatPullbacks.isEmpty(), "cheater baseline emits no pullback");

      Thread.sleep(3100L);

      // Path A: legitimate player syncs to (3600, 0, 0) after 3.1s lag, then 6 steps of 10cm/100ms.
      Signal legitAfterLag =
          FairPlayReportBridge.checkPosition(db, legitSession, new float[] {3600f, 0f, 0f}, 4100L);
      check(legitAfterLag == Signal.OK, "legit 3.1s lag sync returns Signal.OK");
      for (int i = 1; i <= 6; i++) {
        Thread.sleep(100L);
        Signal step =
            FairPlayReportBridge.checkPosition(
                db, legitSession, new float[] {3600f + i * 10f, 0f, 0f}, 4100L + i * 100L);
        check(step == Signal.OK, "legit post-lag normal step " + i + " returns Signal.OK");
      }
      var legitEngine =
          FairPlayRiskRegistry.engineFor(
              db, legitSession.account(), legitSession.characterId(), FairPlayReportBridge.policyFor(db));
      check(
          legitEngine.currentScoreSnapshot(System.currentTimeMillis()) == 0.0,
          "legit lag recovery has zero risk score");
      check(!legitSession.isRevoked() && legitCh.isOpen(), "legit player not revoked and channel open");
      check(
          !FairPlayBanStore.isBanned(db, legitSession.account(), legitSession.characterId(), ""),
          "legit player has no ban record");

      // Path B1: attacker moves 6000cm in 3.1s via P12CombatReports -> rejected + pullback emitted.
      Packet cheatJump =
          VillagePositionStream.encodePositionSync(5002, new float[] {6000f, 0f, 0f}, 4100);
      P12CombatReports.handle(
          db,
          cheatSession,
          cheatJump,
          null,
          (op, body) -> cheatPullbacks.add(new Packet(op, body)));
      Signal cheatSig = FairPlayReportBridge.lastMovementSignal(cheatSession);
      check(
          !cheatSig.allowedEvent()
              && (cheatSig.kind() == Signal.Kind.DISCONTINUITY
                  || cheatSig.kind() == Signal.Kind.SPEED),
          "3.1s 6000cm cheater rejected as SPEED/DISCONTINUITY");
      float[] cheatAnchor = FairPlayReportBridge.lastAcceptedPosition(cheatSession);
      check(
          cheatAnchor != null
              && Math.abs(cheatAnchor[0]) < 1e-3f
              && Math.abs(cheatAnchor[2]) < 1e-3f,
          "cheater anchor stays at (0,0,0)");
      check(cheatPullbacks.size() == 1, "P12CombatReports emits pullback packet under fairplayEnforce");
      var decodedCheatPb = VillagePositionStream.decodePositionSync(cheatPullbacks.get(0).body());
      check(
          decodedCheatPb.serial() == 5002 && Math.abs(decodedCheatPb.x()) < 1e-3f,
          "P12CombatReports pullback encodes lastAccepted (0,0,0)");

      // Path B2: GameHandler village movement pullback enabled by fairplayEnforceEnabled() + cooldown.
      townSession.scenePosition(new float[] {0f, 0f, 0f});
      List<Packet> townPullbacks = new ArrayList<>();
      Packet townInit = VillagePositionStream.encodePositionSync(5003, new float[] {0f, 0f, 0f}, 1000);
      check(
          GameHandler.checkAndDispatchAoiMovement(
              db, townSession, townInit, null, (s, pkt) -> townPullbacks.add(pkt)),
          "town baseline accepted");
      Thread.sleep(500L);
      Packet townSpeed1 =
          VillagePositionStream.encodePositionSync(5003, new float[] {2000f, 0f, 0f}, 1500);
      check(
          !GameHandler.checkAndDispatchAoiMovement(
              db, townSession, townSpeed1, null, (s, pkt) -> townPullbacks.add(pkt)),
          "town speed cheat rejected under fairplayEnforce=true");
      check(townPullbacks.size() == 1, "GameHandler emits pullback under fairplayEnforce=true");
      Packet townSpeed2 =
          VillagePositionStream.encodePositionSync(5003, new float[] {2010f, 0f, 0f}, 1550);
      check(
          !GameHandler.checkAndDispatchAoiMovement(
              db, townSession, townSpeed2, null, (s, pkt) -> townPullbacks.add(pkt)),
          "second town speed frame rejected");
      check(
          townPullbacks.size() == 1,
          "GameHandler rate-limits repeated SPEED pullback within 200ms cooldown");

      // Path C: Pullback via channel + in-flight RTT grace suppression + escalation after grace expires.
      graceSession.scenePosition(new float[] {0f, 0f, 0f});
      Packet graceInit = VillagePositionStream.encodePositionSync(5004, new float[] {0f, 0f, 0f}, 1000);
      P12CombatReports.handle(db, graceSession, graceInit, null, null);
      Thread.sleep(500L);
      Packet graceCheat1 =
          VillagePositionStream.encodePositionSync(5004, new float[] {2000f, 0f, 0f}, 1500);
      P12CombatReports.handle(db, graceSession, graceCheat1, null, null);
      check(
          FairPlayReportBridge.lastMovementSignal(graceSession).kind() == Signal.Kind.SPEED,
          "first speed violation triggers SPEED(34)");
      Object outbound = graceCh.readOutbound();
      check(outbound instanceof Packet, "P12CombatReports writes pullback packet directly to channel");
      Packet pbPkt = (Packet) outbound;
      check(
          pbPkt.opcode() == VillagePositionStream.OP_POSITION_SYNC,
          "channel pullback opcode is OP_POSITION_SYNC");
      var pbDecoded = VillagePositionStream.decodePositionSync(pbPkt.body());
      check(
          pbDecoded.serial() == 5004 && Math.abs(pbDecoded.x()) < 1e-3f,
          "channel pullback encodes authoritative anchor (0,0,0)");
      var graceEngine =
          FairPlayRiskRegistry.engineFor(
              db, graceSession.account(), graceSession.characterId(), FairPlayReportBridge.policyFor(db));
      double scoreAfterFirst = graceEngine.currentScoreSnapshot(System.currentTimeMillis());
      check(scoreAfterFirst >= 30.0 && scoreAfterFirst < 60.0, "initial SPEED score recorded once");

      // Send 3 in-flight packets with legal 10cm steps within 400ms RTT grace window -> no duplicate score.
      for (int i = 1; i <= 3; i++) {
        Thread.sleep(50L);
        Packet inFlight =
            VillagePositionStream.encodePositionSync(
                5004, new float[] {2000f + i * 10f, 0f, 0f}, 1500 + i * 50);
        P12CombatReports.handle(db, graceSession, inFlight, null, null);
      }
      double scoreDuringGrace = graceEngine.currentScoreSnapshot(System.currentTimeMillis());
      check(
          scoreDuringGrace < 60.0 && !graceSession.isRevoked() && graceCh.isOpen(),
          "in-flight packets during RTT grace window do not stack duplicate SPEED penalties");

      // Sleep past RTT grace window -> attacker ignores pullback -> resumes scoring to AUTO_SUSPEND & kick.
      Thread.sleep(350L);
      for (int i = 4; i <= 6 && !graceSession.isRevoked(); i++) {
        Thread.sleep(50L);
        Packet persistentCheat =
            VillagePositionStream.encodePositionSync(
                5004, new float[] {2000f + i * 10f, 0f, 0f}, 2000 + i * 50);
        P12CombatReports.handle(db, graceSession, persistentCheat, null, null);
      }
      check(
          graceSession.isRevoked() && !graceCh.isOpen(),
          "ignoring pullback past RTT grace window triggers AUTO_SUSPEND and kick");
      check(
          FairPlayBanStore.isBanned(db, graceSession.account(), graceSession.characterId(), ""),
          "persistent speed cheater receives active ban record");

      // Path D: Safe skip contract on null session / invalid serial / NaN geometry rejection.
      check(
          FairPlayReportBridge.tryClaimPullbackAnchor(
                  null, Signal.issue(Signal.Kind.SPEED, 34, 100, 10), new float[] {1f, 0f, 0f})
              == null,
          "null session safely skips pullback");
      Session noSerial = newSession("fp-no-serial", 705, "no_serial", 0, new EmbeddedChannel());
      try {
        check(
            FairPlayReportBridge.tryClaimPullbackAnchor(
                    noSerial, Signal.issue(Signal.Kind.SPEED, 34, 100, 10), new float[] {1f, 0f, 0f})
                == null,
            "playerSerial <= 0 safely skips pullback");
        Signal nanSig =
            FairPlayReportBridge.checkPosition(
                db, noSerial, new float[] {Float.NaN, 0f, 0f}, 100L);
        check(nanSig.kind() == Signal.Kind.GEOMETRY, "non-finite coordinates still reject as GEOMETRY");
      } finally {
        FairPlayReportBridge.clear(noSerial);
      }
    } finally {
      FairPlayReportBridge.clear(legitSession);
      FairPlayReportBridge.clear(cheatSession);
      FairPlayReportBridge.clear(townSession);
      FairPlayReportBridge.clear(graceSession);
      P12CombatReports.clearState(cheatSession);
      P12CombatReports.clearState(graceSession);
      legitCh.close();
      cheatCh.close();
      townCh.close();
      graceCh.close();
      if (prevEnforceBan == null) {
        System.clearProperty(FairPlayReportBridge.FAIRPLAY_ENFORCE_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.FAIRPLAY_ENFORCE_PROP, prevEnforceBan);
      }
      if (prevEnforceReports == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforceReports);
      }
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
