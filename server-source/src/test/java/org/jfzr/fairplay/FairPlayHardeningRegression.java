package org.jfzr.fairplay;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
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
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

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
    verifyRecoveryWindowAntiEvictionAndExpiry();
    verifyEconomyAndProtocolEnforcementClosureAndIpEvidence();
    verifyScopedInventoryCompositeSerialSql();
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

  private static void verifyRecoveryWindowAntiEvictionAndExpiry() throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newSession("fp-rec-bucket", 701, "rec_tester", 7001, ch);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 1000.0));
    session.combatPlayerHp(100.0);
    session.combatPlayerMp(100.0);
    try {
      Signal firstHeal = FairPlayReportBridge.checkHeal(null, session, 7001L, 490L, false);
      check(firstHeal == Signal.OK, "first 49% heal allowed");
      for (int i = 0; i < 64; i++) {
        Signal tiny = FairPlayReportBridge.checkHeal(null, session, 7001L, 1L, false);
        check(tiny == Signal.OK, "tiny +1 heal #" + i + " allowed");
      }
      Signal secondHeal = FairPlayReportBridge.checkHeal(null, session, 7001L, 490L, false);
      check(
          secondHeal.kind() == Signal.Kind.HP && !secondHeal.allowedEvent(),
          "second 49% heal after 64x+1 flood must be blocked (HP)");

      Signal firstMp = FairPlayReportBridge.checkMpDelta(null, session, 7001, 490);
      check(firstMp == Signal.OK, "first 49% mp allowed");
      for (int i = 0; i < 64; i++) {
        Signal tiny = FairPlayReportBridge.checkMpDelta(null, session, 7001, 1);
        check(tiny == Signal.OK, "tiny +1 mp #" + i + " allowed");
      }
      Signal secondMp = FairPlayReportBridge.checkMpDelta(null, session, 7001, 490);
      check(
          secondMp.kind() == Signal.Kind.RESOURCE && !secondMp.allowedEvent(),
          "second 49% mp after 64x+1 flood must be blocked (RESOURCE)");

      // Wait > 5,000ms (plus 50ms bucket granularity) so old buckets expire.
      Thread.sleep(5_150L);
      Signal postExpiryHeal = FairPlayReportBridge.checkHeal(null, session, 7001L, 490L, false);
      Signal postExpiryMp = FairPlayReportBridge.checkMpDelta(null, session, 7001, 490);
      check(postExpiryHeal == Signal.OK, "heal resumes OK after >5000ms bucket expiry");
      check(postExpiryMp == Signal.OK, "mp resumes OK after >5000ms bucket expiry");
    } finally {
      FairPlayReportBridge.clear(session);
      ch.close();
    }
  }

  private static void verifyEconomyAndProtocolEnforcementClosureAndIpEvidence() throws Exception {
    Path dir = Files.createTempDirectory("fp-econ-proto-ban-");
    Path enforceDbPath = dir.resolve("enforce.sqlite");
    Path observeDbPath = dir.resolve("observe.sqlite");
    String prevEnforceBan = System.getProperty("jfzr.p9.fairplayEnforce");
    final String testIp = "203.0.113.9";

    try (Database enforceDb = new Database(enforceDbPath.toString());
        Database observeDb = new Database(observeDbPath.toString())) {
      initInventoryTable(enforceDb);
      initInventoryTable(observeDb);

      // Part 1: jfzr.p9.fairplayEnforce=true -> ban persisted, session revoked, IP + ban_id > 0 in evidence.
      System.setProperty("jfzr.p9.fairplayEnforce", "true");
      EmbeddedChannel invCh = channelWithRemoteIp(testIp);
      EmbeddedChannel curCh = channelWithRemoteIp(testIp);
      EmbeddedChannel protoCh = channelWithRemoteIp(testIp);
      EmbeddedChannel globalCh = channelWithRemoteIp(testIp);
      Session invSession = newSession("fp-ep-inv", 801, "econ_inv_u", 8001, invCh);
      Session curSession = newSession("fp-ep-cur", 802, "econ_cur_u", 8002, curCh);
      Session protoSession = newSession("fp-ep-proto", 803, "econ_proto_u", 8003, protoCh);
      Session globalSession = newSession("fp-ep-global", 804, "econ_global_u", 8004, globalCh);
      SessionManager sm = new SessionManager();
      sm.add(globalSession);
      FairPlayBanStore.bindSessions(enforceDb, sm);
      try {
        try (Connection conn = enforceDb.open();
            Statement st = conn.createStatement()) {
          st.execute("INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) VALUES (1, 801, 1001, 0)");
          st.execute("INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) VALUES (2, 899, 1001, 0)");
          st.execute("INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) VALUES (3, 804, 2002, 0)");
          st.execute("INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) VALUES (4, 898, 2002, 0)");
        }

        // 1a. Scoped inventory DUPLICATE_OID
        var invCollisions = FairPlayReportBridge.auditInventorySnapshot(enforceDb, invSession);
        check(invCollisions.size() == 1, "enforce: scoped auditInventorySnapshot finds 1 DUPLICATE_OID");
        check(invSession.isRevoked(), "enforce: DUPLICATE_OID revokes session");
        check(!invCh.isOpen(), "enforce: DUPLICATE_OID closes channel");
        check(
            countActiveBans(enforceDb, "econ_inv_u") >= 1,
            "enforce: DUPLICATE_OID inserts active ban row");
        checkEvidenceIpAndBan(enforceDb, "DUPLICATE_OID", 801L, testIp, true);

        // 1b. Currency illegal formula
        Signal curSig =
            FairPlayReportBridge.auditCurrencyDelta(
                enforceDb, curSession, EconomyAndProtocolValidator.Source.SHOP, 100L, 50L, 999L);
        check(curSig.kind() == Signal.Kind.CURRENCY && !curSig.allowedEvent(), "enforce: CURRENCY signal");
        check(curSession.isRevoked(), "enforce: CURRENCY revokes session");
        check(
            countActiveBans(enforceDb, "econ_cur_u") >= 1,
            "enforce: CURRENCY inserts active ban row");
        checkEvidenceIpAndBan(enforceDb, "CURRENCY", 802L, testIp, true);

        // 1c. Protocol consecutive PHASE violations reaching threshold
        Signal p1 =
            FairPlayReportBridge.checkProtocolMessage(
                enforceDb,
                protoSession,
                EconomyAndProtocolValidator.Scene.TOWN,
                EconomyAndProtocolValidator.Scene.STAGE,
                1L,
                10L);
        Signal p2 =
            FairPlayReportBridge.checkProtocolMessage(
                enforceDb,
                protoSession,
                EconomyAndProtocolValidator.Scene.TOWN,
                EconomyAndProtocolValidator.Scene.STAGE,
                1L,
                10L);
        check(p1.kind() == Signal.Kind.PHASE && p2.kind() == Signal.Kind.PHASE, "enforce: PHASE signals");
        check(protoSession.isRevoked(), "enforce: consecutive PHASE revokes session");
        check(
            countActiveBans(enforceDb, "econ_proto_u") >= 1,
            "enforce: consecutive PHASE inserts active ban row");
        checkEvidenceIpAndBan(enforceDb, "PHASE", 803L, testIp, true);

        // 1d. Global audit (session == null) resolves online session via FairPlayBanStore
        FairPlayReportBridge.auditInventorySnapshot(enforceDb);
        check(globalSession.isRevoked(), "enforce: global audit resolves & revokes online session");
        check(
            countActiveBans(enforceDb, "econ_global_u") >= 1,
            "enforce: global audit bans resolved online account");
        checkEvidenceIpAndBan(enforceDb, "DUPLICATE_OID", 804L, testIp, true);

        // 1e. Fail-closed disconnect on DB write failure for economy path under enforceBan=true
        try (Connection conn = enforceDb.open();
            Statement st = conn.createStatement()) {
          st.execute(
              "CREATE TRIGGER inject_ep_write_fail BEFORE INSERT ON p9_fairplay_evidence "
                  + "BEGIN SELECT RAISE(ABORT, 'injected_ep_lock'); END");
        }
        EmbeddedChannel failCh = channelWithRemoteIp(testIp);
        Session failSession = newSession("fp-ep-fail", 805, "econ_fail_u", 8005, failCh);
        try {
          Signal failCur =
              FairPlayReportBridge.auditCurrencyDelta(
                  enforceDb, failSession, EconomyAndProtocolValidator.Source.SHOP, 100L, 50L, 999L);
          check(
              failCur.kind() == Signal.Kind.CURRENCY && !failCur.allowedEvent(),
              "enforce fail-closed: CURRENCY signal preserved on DB failure");
          check(
              failSession.isRevoked(),
              "enforce fail-closed: CURRENCY QUARANTINE revokes session on DB failure");
          check(
              !failCh.isOpen(),
              "enforce fail-closed: CURRENCY QUARANTINE closes channel on DB failure");
        } finally {
          FairPlayReportBridge.clear(failSession);
          failCh.close();
        }
      } finally {
        FairPlayBanStore.unbindSessions(enforceDb, sm);
        FairPlayReportBridge.clear(invSession);
        FairPlayReportBridge.clear(curSession);
        FairPlayReportBridge.clear(protoSession);
        FairPlayReportBridge.clear(globalSession);
        invCh.close();
        curCh.close();
        protoCh.close();
        globalCh.close();
      }

      // Part 2: jfzr.p9.fairplayEnforce=false -> no bans, no revokes, IP still logged in evidence.
      System.setProperty("jfzr.p9.fairplayEnforce", "false");
      EmbeddedChannel obsInvCh = channelWithRemoteIp(testIp);
      EmbeddedChannel obsCurCh = channelWithRemoteIp(testIp);
      EmbeddedChannel obsProtoCh = channelWithRemoteIp(testIp);
      Session obsInv = newSession("fp-obs-inv", 901, "obs_inv_u", 9001, obsInvCh);
      Session obsCur = newSession("fp-obs-cur", 902, "obs_cur_u", 9002, obsCurCh);
      Session obsProto = newSession("fp-obs-proto", 903, "obs_proto_u", 9003, obsProtoCh);
      try {
        try (Connection conn = observeDb.open();
            Statement st = conn.createStatement()) {
          st.execute("INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) VALUES (1, 901, 3003, 0)");
          st.execute("INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) VALUES (2, 999, 3003, 0)");
        }
        FairPlayReportBridge.auditInventorySnapshot(observeDb, obsInv);
        FairPlayReportBridge.auditCurrencyDelta(
            observeDb, obsCur, EconomyAndProtocolValidator.Source.SHOP, 100L, 50L, 999L);
        FairPlayReportBridge.checkProtocolMessage(
            observeDb,
            obsProto,
            EconomyAndProtocolValidator.Scene.TOWN,
            EconomyAndProtocolValidator.Scene.STAGE,
            1L,
            10L);
        FairPlayReportBridge.checkProtocolMessage(
            observeDb,
            obsProto,
            EconomyAndProtocolValidator.Scene.TOWN,
            EconomyAndProtocolValidator.Scene.STAGE,
            1L,
            10L);

        check(!obsInv.isRevoked(), "observe: DUPLICATE_OID does not revoke session");
        check(!obsCur.isRevoked(), "observe: CURRENCY does not revoke session");
        check(!obsProto.isRevoked(), "observe: PHASE does not revoke session");
        check(countAllBans(observeDb) == 0, "observe: p9_fairplay_bans has 0 rows");
        checkEvidenceIpAndBan(observeDb, "DUPLICATE_OID", 901L, testIp, false);
        checkEvidenceIpAndBan(observeDb, "CURRENCY", 902L, testIp, false);
        checkEvidenceIpAndBan(observeDb, "PHASE", 903L, testIp, false);
      } finally {
        FairPlayReportBridge.clear(obsInv);
        FairPlayReportBridge.clear(obsCur);
        FairPlayReportBridge.clear(obsProto);
        obsInvCh.close();
        obsCurCh.close();
        obsProtoCh.close();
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

  private static void verifyScopedInventoryCompositeSerialSql() throws Exception {
    Path dir = Files.createTempDirectory("fp-inv-composite-");
    Path dbPath = dir.resolve("inv.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      initInventoryTable(db);
      try (Connection conn = db.open()) {
        try (PreparedStatement ins =
            conn.prepareStatement(
                "INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi) VALUES (?, ?, ?, ?)")) {
          // Char A (1001) and Char B (1002) share composite serial (0, 7)
          ins.setLong(1, 1L);
          ins.setLong(2, 1001L);
          ins.setInt(3, 0);
          ins.setInt(4, 7);
          ins.executeUpdate();

          ins.setLong(1, 2L);
          ins.setLong(2, 1002L);
          ins.setInt(3, 0);
          ins.setInt(4, 7);
          ins.executeUpdate();

          // 100 stackable (0, 0) rows for other characters
          for (int i = 0; i < 100; i++) {
            ins.setLong(1, 100L + i);
            ins.setLong(2, 2000L + i);
            ins.setInt(3, 0);
            ins.setInt(4, 0);
            ins.executeUpdate();
          }
        }

        // Verify raw SQL result set returns ONLY the 2 rows with (0, 7), zero (0, 0) rows.
        int sqlRowCount = 0;
        try (PreparedStatement ps =
            conn.prepareStatement(EconomyAndProtocolValidator.CHARACTER_INVENTORY_SCOPED_SQL)) {
          ps.setLong(1, 1001L);
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              sqlRowCount++;
              int serial = rs.getInt(3);
              int serialHi = rs.getInt(4);
              check(
                  serial == 0 && serialHi == 7,
                  "scoped SQL row must match (0, 7), got (" + serial + ", " + serialHi + ")");
            }
          }
        }
        check(sqlRowCount == 2, "scoped SQL returns exactly 2 rows for (0, 7), got " + sqlRowCount);

        var collisions = EconomyAndProtocolValidator.inventoryForCharacter(conn, 1001L, List.of());
        check(collisions.size() == 1, "inventoryForCharacter detects exactly 1 DUPLICATE_OID");
        check(
            collisions.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID,
            "collision kind is DUPLICATE_OID");
        check(
            collisions.getFirst().oid() == (7L << 32),
            "collision oid matches composite (0, 7)");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void initInventoryTable(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      FairPlayBanStore.ensureSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY, "
              + "character_id INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, "
              + "item_serial_hi INTEGER DEFAULT 0)");
    }
  }

  private static EmbeddedChannel channelWithRemoteIp(String ip) {
    return new EmbeddedChannel() {
      @Override
      protected SocketAddress remoteAddress0() {
        return new InetSocketAddress(ip, 55000);
      }
    };
  }

  private static int countActiveBans(Database db, String targetVal) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM p9_fairplay_bans WHERE target_value = ? AND active = 1")) {
      ps.setString(1, targetVal);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countAllBans(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM p9_fairplay_bans")) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void checkEvidenceIpAndBan(
      Database db, String kind, long owner, String expectedIp, boolean expectBanIdPositive)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT detail FROM p9_fairplay_evidence WHERE category = ? AND owner = ? ORDER BY id DESC LIMIT 1")) {
      ps.setString(1, kind);
      ps.setLong(2, owner);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "evidence row exists for kind=" + kind + " owner=" + owner);
        String detail = rs.getString(1);
        check(
            detail != null && detail.contains("\"ip\":\"" + expectedIp + "\""),
            "evidence detail contains ip=" + expectedIp + " actual=" + detail);
        if (expectBanIdPositive) {
          check(
              detail.contains("\"ban_id\":") && !detail.contains("\"ban_id\":0"),
              "evidence detail has ban_id > 0 actual=" + detail);
        } else {
          check(
              detail.contains("\"ban_id\":0"),
              "observe-only evidence detail has ban_id == 0 actual=" + detail);
        }
      }
    }
  }

  private static Session newSession(
      String id, int charId, String account, int serial, EmbeddedChannel channel) {
    Session session = new Session(id, channel, Stage.GAME);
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
