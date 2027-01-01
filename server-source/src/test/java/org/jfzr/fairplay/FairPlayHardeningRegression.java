package org.jfzr.fairplay;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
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
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.ServerTuning;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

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
    verifyLiveGmUnbanAtomicSameConnectionNoDeadlockAndRollback();
    verifyCharacterBanNormalizationAndValidation();
    verifyLiveBanRecheckZeroAndNegativeImmediateDbLookup();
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

  private static void verifyLiveGmUnbanAtomicSameConnectionNoDeadlockAndRollback()
      throws Exception {
    Path dir = Files.createTempDirectory("fp-unban-atomic-");
    Path dbPath = dir.resolve("unban-atomic.sqlite");
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    long nowMs = System.currentTimeMillis();
    try {
      long banId;
      try (Database db = new Database(dbPath.toString())) {
        db.applySchema();
        FairPlayEnforcementEngine engine =
            FairPlayRiskRegistry.engineFor(db, "poc2_cheater", 9001L, policy);
        FairPlayEnforcementEngine.Decision decision =
            engine.assessMonotonic(9001L, nowMs, Signal.issue(Signal.Kind.GEOMETRY, 90, 100.0, 1.0));
        check(
            decision.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE
                || decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
            "poc2_cheater reaches high-risk enforcement grade");
        FairPlayRiskRegistry.persist(db, "poc2_cheater", 9001L, engine);
        banId = FairPlayBanStore.enforceDecision(db, null, decision, "poc2_cheater", "", true);
        check(banId > 0L, "poc2_cheater ban persisted");

        try (Connection conn = db.open()) {
          check(
              AdminSupport.scalar(
                      conn,
                      "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key='poc2_cheater'")
                  == 1L,
              "persisted risk row exists before GM unban");
        }

        var secrets = Map.of("admin", "Adm1n-Strong#2026!FairPlay".toCharArray());
        var sessions = new SessionManager();
        try (var plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
          String base = "http://127.0.0.1:" + plane.port();
          HttpClient http = HttpClient.newHttpClient();
          HttpResponse<String> loginRes =
              postForm(
                  http,
                  base + "/api/login",
                  null,
                  null,
                  "user=admin&password="
                      + URLEncoder.encode("Adm1n-Strong#2026!FairPlay", StandardCharsets.UTF_8));
          check(loginRes.statusCode() == 200, "admin login succeeded");
          String cookie = extractCookie(loginRes);
          String csrf = extractJsonString(loginRes.body(), "csrf");
          check(cookie != null && csrf != null, "admin cookie and csrf issued");

          long startNs = System.nanoTime();
          HttpResponse<String> unbanRes =
              postForm(
                  http,
                  base + "/api/gm",
                  cookie,
                  csrf,
                  "action=unban&ban_id=" + banId);
          long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
          check(
              unbanRes.statusCode() == 200 && unbanRes.body().contains("\"ok\":true"),
              "GM unban succeeded: " + unbanRes.statusCode() + " " + unbanRes.body());
          check(
              elapsedMs < 1000L,
              "GM unban completes without 5050ms SQLITE_BUSY deadlock, elapsedMs=" + elapsedMs);
          System.out.println("PoC2_GM_UNBAN_ELAPSED_MS=" + elapsedMs);
        }

        try (Connection conn = db.open()) {
          long remaining =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key='poc2_cheater'");
          check(remaining == 0L, "persisted risk rows after GM unban must be 0, got=" + remaining);
        }
        check(
            FairPlayRiskRegistry.size(db) == 0,
            "in-memory FairPlayRiskRegistry cleared after GM unban");
      }

      // Restart with fresh Database: risk score must be 0.0 / PASS.
      try (Database restarted = new Database(dbPath.toString())) {
        FairPlayEnforcementEngine restored =
            FairPlayRiskRegistry.engineFor(restarted, "poc2_cheater", 9001L, policy);
        FairPlayEnforcementEngine.Decision clean =
            restored.assessMonotonic(9001L, nowMs + 60_000L, Signal.OK);
        check(
            clean.score() == 0.0 && clean.grade() == FairPlayEnforcementEngine.Grade.PASS,
            "restarted account recovers score=0.0 PASS, got=" + clean.score() + "/" + clean.grade());

        // Seed another high-risk ban, then simulate restart where memory bucket is empty before unban.
        FairPlayEnforcementEngine.Decision d2 =
            restored.assessMonotonic(9001L, nowMs + 61_000L, Signal.issue(Signal.Kind.GEOMETRY, 90, 100.0, 1.0));
        FairPlayRiskRegistry.persist(restarted, "poc2_cheater", 9001L, restored);
        banId = FairPlayBanStore.enforceDecision(restarted, null, d2, "poc2_cheater", "", true);
        check(banId > 0L, "second ban persisted before restart");
      }

      try (Database emptyBucketDb = new Database(dbPath.toString())) {
        try (Connection conn = emptyBucketDb.open();
            WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
          check(
              FairPlayBanStore.unban(emptyBucketDb, conn, banId, "gm"),
              "unban with explicit db and empty memory bucket succeeds");
          txn.commit();
        }
        try (Connection conn = emptyBucketDb.open()) {
          check(
              AdminSupport.scalar(
                      conn,
                      "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key='poc2_cheater'")
                  == 0L,
              "empty-bucket unban still deletes persisted risk row atomically");
        }

        // Failure propagation: SQL error deleting risk row must propagate and roll back outer txn.
        FairPlayEnforcementEngine eng3 =
            FairPlayRiskRegistry.engineFor(emptyBucketDb, "poc2_rollback", 9002L, policy);
        FairPlayEnforcementEngine.Decision d3 =
            eng3.assessMonotonic(9002L, nowMs + 70_000L, Signal.issue(Signal.Kind.GEOMETRY, 90, 100.0, 1.0));
        FairPlayRiskRegistry.persist(emptyBucketDb, "poc2_rollback", 9002L, eng3);
        long rbBanId =
            FairPlayBanStore.enforceDecision(emptyBucketDb, null, d3, "poc2_rollback", "", true);
        try (Connection conn = emptyBucketDb.open();
            var stmt = conn.createStatement()) {
          stmt.execute(
              "CREATE TRIGGER inject_risk_delete_fail BEFORE DELETE ON p9_fairplay_risk_state "
                  + "BEGIN SELECT RAISE(ABORT, 'injected_risk_delete_failure'); END");
        }
        boolean propagated = false;
        try (Connection conn = emptyBucketDb.open();
            WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
          FairPlayBanStore.unban(emptyBucketDb, conn, rbBanId, "gm");
          txn.commit();
        } catch (SQLException expected) {
          propagated = expected.getMessage().contains("injected_risk_delete_failure");
        }
        check(propagated, "SQLException during same-connection risk delete propagates to caller");
        check(
            FairPlayBanStore.activeBan(emptyBucketDb, "poc2_rollback", 9002L, "") != null,
            "outer transaction rollback keeps ban active when risk delete fails");
        check(
            FairPlayRiskRegistry.size(emptyBucketDb) >= 1,
            "memory bucket preserved when persisted risk delete fails");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyCharacterBanNormalizationAndValidation() throws Exception {
    Path dir = Files.createTempDirectory("fp-char-norm-");
    Path dbPath = dir.resolve("char-norm.sqlite");
    EmbeddedChannel ch101 = new EmbeddedChannel();
    EmbeddedChannel ch202 = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      long ban101;
      long ban202;
      try (Connection conn = db.open()) {
        ban101 = FairPlayBanStore.ban(conn, "CHARACTER", "0101", 3600L, "leading_zero", "gm");
        ban202 = FairPlayBanStore.ban(conn, "CHARACTER", "+202", 3600L, "plus_prefix", "gm");
        check(ban101 > 0L && ban202 > 0L, "normalized CHARACTER bans persisted");

        var rows101 =
            AdminSupport.rows(conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", ban101);
        var rows202 =
            AdminSupport.rows(conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", ban202);
        check("101".equals(rows101.getFirst().get("target_value")), "0101 persisted as 101");
        check("202".equals(rows202.getFirst().get("target_value")), "+202 persisted as 202");

        for (String invalid : new String[] {"0", "-1", "abc", "101abc", "", "9223372036854775808"}) {
          boolean rejected = false;
          try {
            FairPlayBanStore.ban(conn, "CHARACTER", invalid, 3600L, "bad_char", "gm");
          } catch (IllegalArgumentException expected) {
            rejected = true;
          }
          check(rejected, "invalid CHARACTER target rejected: " + invalid);
        }
        check(
            AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans") == 2L,
            "invalid CHARACTER targets wrote no DB rows");
      }

      check(
          FairPlayBanStore.activeBan(db, "", 101L, "") != null,
          "activeBan hits 101 for ban(CHARACTER, 0101)");
      check(
          FairPlayBanStore.activeBan(db, "", 202L, "") != null,
          "activeBan hits 202 for ban(CHARACTER, +202)");

      SessionManager sessions = new SessionManager();
      Session s101 = newSession("char-101", 101, "acct101", 5101, ch101);
      Session s202 = newSession("char-202", 202, "acct202", 5202, ch202);
      sessions.add(s101);
      sessions.add(s202);
      check(
          FairPlayBanStore.kickMatching(sessions, "CHARACTER", "0101") == 1
              && s101.isRevoked()
              && !ch101.isOpen(),
          "kickMatching(CHARACTER, 0101) kicks character 101");
      check(
          FairPlayBanStore.kickMatching(sessions, "CHARACTER", "+202") == 1
              && s202.isRevoked()
              && !ch202.isOpen(),
          "kickMatching(CHARACTER, +202) kicks character 202");
      check(
          FairPlayBanStore.kickMatching(sessions, "CHARACTER", "not_a_number") == 0,
          "kickMatching ignores invalid CHARACTER target safely");
    } finally {
      ch101.close();
      ch202.close();
      deleteTree(dir);
    }
  }

  private static void verifyLiveBanRecheckZeroAndNegativeImmediateDbLookup() throws Exception {
    Path dir = Files.createTempDirectory("fp-recheck-zero-");
    Path dbPath = dir.resolve("recheck-zero.sqlite");
    String prevRecheck = System.getProperty("jfzr.p9.liveBanRecheckMs");
    EmbeddedChannel ch0 = new EmbeddedChannel();
    EmbeddedChannel chNeg = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open()) {
        FairPlayBanStore.ensureSchema(conn);
      }
      for (String propVal : new String[] {"0", "-5"}) {
        System.setProperty("jfzr.p9.liveBanRecheckMs", propVal);
        String acct = "ext_recheck_" + propVal.replace('-', 'n');
        EmbeddedChannel ch = "0".equals(propVal) ? ch0 : chNeg;
        Session session = newSession("recheck-" + propVal, 701, acct, 7701, ch);
        try {
          check(
              FairPlayBanStore.checkLiveSessionBan(db, session) == null,
              "initial live ban check is clean for liveBanRecheckMs=" + propVal);
          long lookupsBefore = FairPlayBanStore.liveBanRecheckDbLookups();
          try (Connection conn = db.open()) {
            AdminSupport.update(
                conn,
                "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
                    + "VALUES(?,0,'ACCOUNT',?,'external_sql_ban','ext',1)",
                System.currentTimeMillis() / 1000L,
                acct);
          }
          Map<String, Object> hit = FairPlayBanStore.checkLiveSessionBan(db, session);
          long lookupsAfter = FairPlayBanStore.liveBanRecheckDbLookups();
          check(
              hit != null && acct.equals(hit.get("target_value")),
              "external SQL ban detected immediately on next packet when liveBanRecheckMs=" + propVal);
          check(
              lookupsAfter == lookupsBefore + 1L,
              "liveBanRecheckMs=" + propVal + " performs DB lookup on every check");
        } finally {
          FairPlayBanStore.clearSessionRecheck(session);
        }
      }
    } finally {
      if (prevRecheck == null) {
        System.clearProperty("jfzr.p9.liveBanRecheckMs");
      } else {
        System.setProperty("jfzr.p9.liveBanRecheckMs", prevRecheck);
      }
      ch0.close();
      chNeg.close();
      deleteTree(dir);
    }
  }

  private static HttpResponse<String> postForm(
      HttpClient httpClient, String url, String cookie, String csrf, String body) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (cookie != null && !cookie.isEmpty()) {
      builder.header("Cookie", cookie);
    }
    if (csrf != null) {
      builder.header("X-P9-CSRF", csrf);
    }
    return httpClient.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static String extractCookie(HttpResponse<String> response) {
    String sc = response.headers().firstValue("Set-Cookie").orElse("");
    int semi = sc.indexOf(';');
    return semi > 0 ? sc.substring(0, semi) : sc;
  }

  private static String extractJsonString(String json, String key) {
    String pat = "\"" + key + "\":\"";
    int idx = json.indexOf(pat);
    if (idx < 0) {
      return null;
    }
    int start = idx + pat.length();
    int end = json.indexOf('"', start);
    return end < 0 ? null : json.substring(start, end);
  }

  private static Session newSession(
      String id, int charId, String account, int serial, EmbeddedChannel channel) {
    Session session = new Session(id, channel, org.jfzr.session.Stage.GAME);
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
