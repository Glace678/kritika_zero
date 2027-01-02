package org.jfzr.fairplay;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.ref.WeakReference;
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
import java.util.concurrent.ConcurrentHashMap;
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
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.StageCombatState;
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
    verifyEvictionTelemetryArchivalAndAccountRetention();
    verifyConcurrentEvictionNoTimSortViolation();
    verifyPolicyFromSnapshotAndProjectileHotPath();
    verifyCombatRangeExtremeOverflow();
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

  private static void verifyEvictionTelemetryArchivalAndAccountRetention() throws Exception {
    Field statesField = FairPlayReportBridge.class.getDeclaredField("STATES");
    statesField.setAccessible(true);
    @SuppressWarnings("unchecked")
    ConcurrentHashMap<String, Object> states =
        (ConcurrentHashMap<String, Object>) statesField.get(null);
    Field archivedField = FairPlayReportBridge.class.getDeclaredField("ARCHIVED_REVIEW_MONITORS");
    archivedField.setAccessible(true);
    Map<?, ?> archivedMonitors = (Map<?, ?>) archivedField.get(null);
    Field retainedField = FairPlayReportBridge.class.getDeclaredField("ACCOUNT_TELEMETRY");
    retainedField.setAccessible(true);
    Map<?, ?> retainedTelemetry = (Map<?, ?>) retainedField.get(null);

    List<Session> created = new ArrayList<>();
    List<EmbeddedChannel> channels = new ArrayList<>();
    try {
      FairPlayReportBridge.clearArchivedTelemetry();
      synchronized (retainedTelemetry) {
        retainedTelemetry.clear();
      }
      long now = System.currentTimeMillis();

      // 场景 1：空闲 TTL 驱逐已标红会话，reviewStreams 保持归档不归零且未满周期流可重连衔接。
      EmbeddedChannel idleCh = new EmbeddedChannel();
      channels.add(idleCh);
      Session idleSession = newSession("evict-ttl-1", 701, "acc_ttl", 5001, idleCh);
      created.add(idleSession);
      int seededObs = seedReviewedTelemetry(idleSession, 1_000_000_000L);
      check(
          seededObs > 0 && seededObs < SequentialMonitor.HORIZON,
          "空闲驱逐前遥测流已标红且未满 HORIZON");
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "空闲驱逐前 reviewStreams >= 1");

      FairPlayReportBridge.touchStateForTest(
          idleSession, now - FairPlayReportBridge.STATE_IDLE_TTL_MS - 5_000L);
      FairPlayReportBridge.evictStaleStates(
          now, FairPlayReportBridge.STATE_IDLE_TTL_MS, FairPlayReportBridge.STATE_MAX_ENTRIES);
      check(!states.containsKey(idleSession.id()), "空闲超时会话已被驱逐");
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "空闲超时驱逐后 reviewStreams 保持归档不归零");

      EmbeddedChannel reconnectCh = new EmbeddedChannel();
      channels.add(reconnectCh);
      Session reconnectSession = newSession("evict-ttl-reconnect", 701, "acc_ttl", 5002, reconnectCh);
      created.add(reconnectSession);
      submitTelemetrySample(reconnectSession, 1L, 2_000_000_000L, new Vec(1.0, 0.0, 0.0), 0.1, 100.0, 50.0);
      int resumedObs = sessionTelemetryObservations(states.get(reconnectSession.id()));
      check(resumedObs == seededObs + 1, "同账号重连后衔接未满 HORIZON 的遥测流");
      FairPlayReportBridge.clear(reconnectSession);

      // 场景 2：关闭通道驱逐已标红会话，reviewStreams 保持归档。
      FairPlayReportBridge.clearArchivedTelemetry();
      synchronized (retainedTelemetry) {
        retainedTelemetry.clear();
      }
      EmbeddedChannel closedCh = new EmbeddedChannel();
      channels.add(closedCh);
      Session closedSession = newSession("evict-closed-1", 702, "acc_closed", 5003, closedCh);
      created.add(closedSession);
      seedReviewedTelemetry(closedSession, 3_000_000_000L);
      closedCh.close();
      FairPlayReportBridge.evictStaleStates(
          now, FairPlayReportBridge.STATE_IDLE_TTL_MS, FairPlayReportBridge.STATE_MAX_ENTRIES);
      check(!states.containsKey(closedSession.id()), "关闭通道会话已被驱逐");
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "关闭通道驱逐后 reviewStreams 保持归档");

      // 场景 3：超容驱逐已标红会话，reviewStreams 保持归档。
      FairPlayReportBridge.clearArchivedTelemetry();
      synchronized (retainedTelemetry) {
        retainedTelemetry.clear();
      }
      EmbeddedChannel capCh = new EmbeddedChannel();
      channels.add(capCh);
      Session capSession = newSession("evict-cap-1", 703, "acc_cap", 5004, capCh);
      created.add(capSession);
      seedReviewedTelemetry(capSession, 4_000_000_000L);
      FairPlayReportBridge.evictStaleStates(now, FairPlayReportBridge.STATE_IDLE_TTL_MS, 0);
      check(!states.containsKey(capSession.id()), "超容驱逐已移除目标会话");
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "超容驱逐后 reviewStreams 保持归档");

      // 场景 4：sessionRef 已被 GC 回收后触发驱逐，依赖缓存 telemetryAccountKey 完成归档与账号留存。
      FairPlayReportBridge.clearArchivedTelemetry();
      synchronized (retainedTelemetry) {
        retainedTelemetry.clear();
      }
      EmbeddedChannel gcCh = new EmbeddedChannel();
      channels.add(gcCh);
      Session gcSession = newSession("evict-gc-1", 704, "acc_gc", 5005, gcCh);
      created.add(gcSession);
      int gcObs = seedReviewedTelemetry(gcSession, 5_000_000_000L);
      Object gcState = states.get(gcSession.id());
      Field sessionRefField = gcState.getClass().getDeclaredField("sessionRef");
      sessionRefField.setAccessible(true);
      sessionRefField.set(gcState, new WeakReference<Session>(null));
      FairPlayReportBridge.evictStaleStates(
          now, FairPlayReportBridge.STATE_IDLE_TTL_MS, FairPlayReportBridge.STATE_MAX_ENTRIES);
      check(!states.containsKey(gcSession.id()), "sessionRef 回收后会话已被驱逐");
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "sessionRef 回收驱逐后 reviewStreams 保持归档");
      EmbeddedChannel gcReconnectCh = new EmbeddedChannel();
      channels.add(gcReconnectCh);
      Session gcReconnect = newSession("evict-gc-2", 704, "acc_gc", 5006, gcReconnectCh);
      created.add(gcReconnect);
      submitTelemetrySample(gcReconnect, 1L, 6_000_000_000L, new Vec(2.0, 0.0, 0.0), 0.1, 100.0, 50.0);
      check(
          sessionTelemetryObservations(states.get(gcReconnect.id())) == gcObs + 1,
          "sessionRef 回收后仍通过缓存 telemetryAccountKey 留存并衔接账号流");
      FairPlayReportBridge.clear(gcReconnect);

      // 场景 5：并发 clear(session) 与 evictStaleStates 互斥不重复归档、不抛异常。
      FairPlayReportBridge.clearArchivedTelemetry();
      synchronized (retainedTelemetry) {
        retainedTelemetry.clear();
      }
      int raceCount = 12;
      List<Session> raceSessions = new ArrayList<>(raceCount);
      for (int i = 0; i < raceCount; i++) {
        EmbeddedChannel rch = new EmbeddedChannel();
        channels.add(rch);
        Session rs = newSession("evict-race-" + i, 710 + i, "acc_race_" + i, 5100 + i, rch);
        created.add(rs);
        raceSessions.add(rs);
        seedReviewedTelemetry(rs, 7_000_000_000L + i * 100_000_000L);
        FairPlayReportBridge.touchStateForTest(
            rs, now - FairPlayReportBridge.STATE_IDLE_TTL_MS - 5_000L);
      }
      CountDownLatch start = new CountDownLatch(1);
      ConcurrentLinkedQueue<Throwable> raceErrors = new ConcurrentLinkedQueue<>();
      var pool = Executors.newFixedThreadPool(2);
      Future<?> fClear =
          pool.submit(
              () -> {
                try {
                  start.await(5, TimeUnit.SECONDS);
                  for (Session rs : raceSessions) {
                    FairPlayReportBridge.clear(rs);
                  }
                } catch (Throwable t) {
                  raceErrors.add(t);
                }
              });
      Future<?> fEvict =
          pool.submit(
              () -> {
                try {
                  start.await(5, TimeUnit.SECONDS);
                  for (int i = 0; i < 5; i++) {
                    FairPlayReportBridge.evictStaleStates(
                        now, FairPlayReportBridge.STATE_IDLE_TTL_MS, 0);
                  }
                } catch (Throwable t) {
                  raceErrors.add(t);
                }
              });
      start.countDown();
      fClear.get(15, TimeUnit.SECONDS);
      fEvict.get(15, TimeUnit.SECONDS);
      pool.shutdown();
      check(raceErrors.isEmpty(), "并发 clear 与 evictStaleStates 零异常: " + raceErrors);
      int archivedCount;
      synchronized (archivedMonitors) {
        archivedCount = archivedMonitors.size();
      }
      check(archivedCount == raceCount, "并发 clear 与 evictStaleStates 精确归档一次无重复: " + archivedCount);
    } finally {
      for (Session s : created) {
        FairPlayReportBridge.clear(s);
      }
      for (EmbeddedChannel ch : channels) {
        ch.close();
      }
      FairPlayReportBridge.clearArchivedTelemetry();
      synchronized (retainedTelemetry) {
        retainedTelemetry.clear();
      }
    }
  }

  private static void verifyConcurrentEvictionNoTimSortViolation() throws Exception {
    Field statesField = FairPlayReportBridge.class.getDeclaredField("STATES");
    statesField.setAccessible(true);
    @SuppressWarnings("unchecked")
    ConcurrentHashMap<String, Object> states =
        (ConcurrentHashMap<String, Object>) statesField.get(null);

    int totalSessions = 560;
    List<Session> created = new ArrayList<>(totalSessions);
    List<EmbeddedChannel> channels = new ArrayList<>(totalSessions);
    List<Object> stateObjects = new ArrayList<>(totalSessions);
    try {
      for (int i = 0; i < totalSessions; i++) {
        EmbeddedChannel ch = new EmbeddedChannel();
        channels.add(ch);
        Session s = newSession("timsort-" + i, 8000 + i, "ts_" + i, 9000 + i, ch);
        created.add(s);
        FairPlayReportBridge.checkSkillCast(null, s, 1, 100L, 1L);
        Object st = states.get(s.id());
        if (st != null) {
          stateObjects.add(st);
        }
      }
      check(stateObjects.size() >= 512, "并发 TimSort 压力测试已注册 512+ 会话");

      Field highRiskField = stateObjects.get(0).getClass().getDeclaredField("highRisk");
      highRiskField.setAccessible(true);
      Field lastTouchField = stateObjects.get(0).getClass().getDeclaredField("lastTouchMs");
      lastTouchField.setAccessible(true);

      AtomicBoolean running = new AtomicBoolean(true);
      ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
      CountDownLatch start = new CountDownLatch(1);
      var pool = Executors.newFixedThreadPool(4);
      List<Future<?>> futures = new ArrayList<>();

      for (int m = 0; m < 2; m++) {
        final int offset = m;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    start.await(5, TimeUnit.SECONDS);
                    long tick = 1L;
                    while (running.get()) {
                      for (int i = offset; i < stateObjects.size(); i += 2) {
                        Object st = stateObjects.get(i);
                        highRiskField.setBoolean(st, ((i + tick) & 1L) == 0L);
                        lastTouchField.setLong(st, System.currentTimeMillis() - ((i * tick) % 5000L));
                      }
                      tick++;
                    }
                  } catch (Throwable t) {
                    errors.add(t);
                  }
                }));
      }

      long now = System.currentTimeMillis();
      for (int e = 0; e < 2; e++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    start.await(5, TimeUnit.SECONDS);
                    for (int round = 0; round < 200; round++) {
                      FairPlayReportBridge.evictStaleStates(
                          now, FairPlayReportBridge.STATE_IDLE_TTL_MS, 128);
                    }
                  } catch (Throwable t) {
                    errors.add(t);
                  } finally {
                    running.set(false);
                  }
                }));
      }

      start.countDown();
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
      pool.shutdown();
      check(errors.isEmpty(), "并发驱逐零 TimSort IllegalArgumentException: " + errors);
      check(FairPlayReportBridge.stateCount() <= 128, "并发超容驱逐后 STATES.size() <= 128");
    } finally {
      for (Session s : created) {
        FairPlayReportBridge.clear(s);
      }
      for (EmbeddedChannel ch : channels) {
        ch.close();
      }
    }
  }

  private static void verifyPolicyFromSnapshotAndProjectileHotPath() throws Exception {
    FairPlayEnforcementEngine.Policy standard = FairPlayEnforcementEngine.Policy.standard();
    check(
        FairPlayReportBridge.policyFromSnapshot(null).equals(standard),
        "policyFromSnapshot(null) 回退 Policy.standard()");
    check(
        FairPlayReportBridge.policyFromSnapshot(
                Map.of("observe", 70.0, "correct", 60.0, "quarantine", 85.0, "suspend", 100.0))
            .equals(standard),
        "policyFromSnapshot 非单调阈值回退 Policy.standard()");
    check(
        FairPlayReportBridge.policyFromSnapshot(
                Map.of("observe", Double.NaN, "correct", 60.0, "quarantine", 85.0, "suspend", 100.0))
            .equals(standard),
        "policyFromSnapshot NaN 阈值回退 Policy.standard()");
    check(
        FairPlayReportBridge.policyFromSnapshot(
                Map.of("observe", 30.0, "correct", 60.0, "quarantine", 85.0, "suspend", 1001.0))
            .equals(standard),
        "policyFromSnapshot suspend=1001 超界回退 Policy.standard()");

    Map<String, Double> withNullValue = new HashMap<>();
    withNullValue.put("observe", null);
    withNullValue.put("correct", 60.0);
    withNullValue.put("quarantine", 85.0);
    withNullValue.put("suspend", 100.0);
    check(
        FairPlayReportBridge.policyFromSnapshot(withNullValue).equals(standard),
        "policyFromSnapshot 空值映射安全使用默认阈值");

    FairPlayEnforcementEngine.Policy custom =
        FairPlayReportBridge.policyFromSnapshot(
            Map.of("observe", 20.0, "correct", 40.0, "quarantine", 70.0, "suspend", 95.0));
    check(
        custom.watch() == 20.0
            && custom.correct() == 40.0
            && custom.quarantine() == 70.0
            && custom.suspend() == 95.0,
        "policyFromSnapshot 精确还原合法自定义阈值");

    // 弹道完整性热路径注入非单调策略快照，验证不向外抛未捕获异常。
    Path dir = Files.createTempDirectory("fp-projectile-policy-");
    Path dbPath = dir.resolve("proj.sqlite");
    Method bind = ServerTuning.class.getDeclaredMethod("bind", Database.class, ServerTuning.class);
    bind.setAccessible(true);
    Method remove = ServerTuning.class.getDeclaredMethod("remove", Database.class);
    remove.setAccessible(true);
    Constructor<ServerTuning> ctor = ServerTuning.class.getDeclaredConstructor();
    ctor.setAccessible(true);
    Field valuesField = ServerTuning.class.getDeclaredField("values");
    valuesField.setAccessible(true);
    Class<?> projectileContactClass =
        Class.forName("org.jfzr.protocol.StageProjectileContact");
    Method recordViolation =
        projectileContactClass.getDeclaredMethod(
            "recordIntegrityViolation", StageCombatState.class, Session.class, Signal.class);
    recordViolation.setAccessible(true);

    EmbeddedChannel projCh = new EmbeddedChannel();
    Session projSession = newSession("proj-hot-1", 901, "proj_acc", 6001, projCh);
    try (Database db = new Database(dbPath.toString())) {
      ServerTuning badTuning = ctor.newInstance();
      valuesField.set(
          badTuning,
          Map.of("observe", 90.0, "correct", 20.0, "quarantine", 80.0, "suspend", 50.0));
      bind.invoke(null, db, badTuning);

      StageCombatState room = new StageCombatState();
      Field combatDbField = StageCombatState.class.getDeclaredField("combatDb");
      combatDbField.setAccessible(true);
      combatDbField.set(room, db);

      recordViolation.invoke(
          null, room, projSession, new Signal(Signal.Kind.GEOMETRY, 35, 10.0, 5.0, false));
      check(true, "StageProjectileContact.recordIntegrityViolation 在异常策略快照下无未捕获异常");
      remove.invoke(null, db);
    } finally {
      FairPlayReportBridge.clear(projSession);
      projCh.close();
      deleteTree(dir);
    }
  }

  private static void verifyCombatRangeExtremeOverflow() {
    Signal overflowSignal =
        CombatConsistencyValidator.range(
            new Vec(-1e308, 0, 0), new Vec(1e308, 0, 0), 0, 0, 100.0, 10.0, 50L);
    check(
        overflowSignal.kind() == Signal.Kind.RANGE && !overflowSignal.allowedEvent(),
        "有限极值相减溢出稳定返回 Signal.Kind.RANGE");

    Signal normOverflowSignal =
        CombatConsistencyValidator.range(
            new Vec(0, 0, 0), new Vec(1.5e308, 1.5e308, 1.5e308), 0, 0, 100.0, 10.0, 50L);
    check(
        normOverflowSignal.kind() == Signal.Kind.RANGE && !normOverflowSignal.allowedEvent(),
        "欧氏范数极值溢出稳定返回 Signal.Kind.RANGE");

    Signal normalSignal =
        CombatConsistencyValidator.range(
            new Vec(0, 0, 0), new Vec(3, 4, 0), 0, 0, 10.0, 10.0, 50L);
    check(normalSignal == Signal.OK, "正常距离对照仍返回 Signal.OK");

    boolean threwRange = false;
    try {
      CombatConsistencyValidator.range(
          new Vec(0, 0, 0), new Vec(1, 0, 0), 0, 0, -1.0, 10.0, 50L);
    } catch (IllegalArgumentException ex) {
      threwRange = "range".equals(ex.getMessage());
    }
    check(threwRange, "负半径仍抛 IllegalArgumentException(\"range\")");
  }

  private static int seedReviewedTelemetry(Session session, long baseNanos) throws Exception {
    Field statesField = FairPlayReportBridge.class.getDeclaredField("STATES");
    statesField.setAccessible(true);
    @SuppressWarnings("unchecked")
    ConcurrentHashMap<String, Object> states =
        (ConcurrentHashMap<String, Object>) statesField.get(null);

    for (int i = 1; i < SequentialMonitor.HORIZON; i++) {
      long eventNanos = baseNanos + i * 20_000_000L;
      submitTelemetrySample(
          session,
          i,
          eventNanos,
          new Vec(i * 150.0, 0.0, 0.0),
          0.001,
          50_000.0,
          50_000.0);
      Object st = states.get(session.id());
      if (st != null && sessionTelemetryReviewed(st)) {
        return sessionTelemetryObservations(st);
      }
    }
    Object st = states.get(session.id());
    return st == null ? 0 : sessionTelemetryObservations(st);
  }

  private static void submitTelemetrySample(
      Session session,
      long seq,
      long eventNanos,
      Vec pos,
      double intervalSec,
      double damageRate,
      double goldRate) {
    MotionFilter.Frame frame =
        new MotionFilter.Frame(seq, eventNanos, eventNanos + 1_000_000L, 10.0, pos, Vec.ZERO);
    ObservationStream.Window window = new ObservationStream.Window(intervalSec, damageRate, goldRate);
    FairPlayReportBridge.recordTelemetrySample(session, frame, window);
  }

  private static int sessionTelemetryObservations(Object state) throws Exception {
    if (state == null) {
      return 0;
    }
    Field f = state.getClass().getDeclaredField("telemetry");
    f.setAccessible(true);
    ObservationStream stream = (ObservationStream) f.get(state);
    return stream == null ? 0 : stream.monitor().observations();
  }

  private static boolean sessionTelemetryReviewed(Object state) throws Exception {
    if (state == null) {
      return false;
    }
    Field f = state.getClass().getDeclaredField("telemetry");
    f.setAccessible(true);
    ObservationStream stream = (ObservationStream) f.get(state);
    return stream != null && stream.monitor().review();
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
