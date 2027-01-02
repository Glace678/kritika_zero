package org.jfzr.fairplay;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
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
    verifyCrossContainerOtherSeedLookupAndIsolation();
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

  private static void verifyCrossContainerOtherSeedLookupAndIsolation() throws Exception {
    Path dir = Files.createTempDirectory("fp-cross-container-seed-");
    Path dbPath = dir.resolve("cross-container.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement()) {
        FairPlayBanStore.ensureSchema(conn);
        stmt.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "character_id INTEGER NOT NULL, "
                + "item_serial INTEGER NOT NULL, "
                + "item_serial_hi INTEGER NOT NULL)");
        stmt.execute(
            "CREATE INDEX IF NOT EXISTS idx_inventory_item_serial "
                + "ON character_inventory(item_serial)");
        stmt.execute(
            "CREATE TABLE IF NOT EXISTS trade_escrow_items ("
                + "escrow_id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "owner_id INTEGER NOT NULL, "
                + "item_uid INTEGER NOT NULL, "
                + "state TEXT NOT NULL)");
        stmt.execute(
            "CREATE TABLE IF NOT EXISTS track2_mail ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "owner INTEGER NOT NULL)");
        stmt.execute(
            "CREATE TABLE IF NOT EXISTS mail_attachments ("
                + "attach_id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "mail_id INTEGER NOT NULL, "
                + "item_uid INTEGER NOT NULL, "
                + "state TEXT NOT NULL)");

        // Verify SQLite query plan uses idx_inventory_item_serial for IN (?, ?).
        boolean usesSerialIndex = false;
        try (var plan =
            stmt.executeQuery(
                "EXPLAIN QUERY PLAN "
                    + "SELECT id, character_id, item_serial, item_serial_hi "
                    + "FROM character_inventory WHERE item_serial IN (1, 2)")) {
          while (plan.next()) {
            String detail = plan.getString(4);
            if (detail != null && detail.contains("idx_inventory_item_serial")) {
              usesSerialIndex = true;
            }
          }
        }
        check(usesSerialIndex, "batched IN lookup hits idx_inventory_item_serial");

        // Scenario 1: Core repro (ESCROW / MAIL / STORAGE vs other character's BAG).
        stmt.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(200, 424242, 0)");
        for (EconomyAndProtocolValidator.Container container :
            List.of(
                EconomyAndProtocolValidator.Container.ESCROW,
                EconomyAndProtocolValidator.Container.MAIL,
                EconomyAndProtocolValidator.Container.STORAGE)) {
          List<EconomyAndProtocolValidator.Entry> other =
              List.of(
                  new EconomyAndProtocolValidator.Entry(
                      424242L, new EconomyAndProtocolValidator.Position(100L, container, 1L)));
          List<EconomyAndProtocolValidator.Collision> hits =
              EconomyAndProtocolValidator.inventoryForCharacter(conn, 100L, other);
          check(hits.size() == 1, "cross-container " + container + " vs BAG detects 1 collision");
          check(
              hits.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID,
              "cross-container " + container + " collision kind is DUPLICATE_OID");
        }

        // End-to-end via FairPlayReportBridge.auditInventorySnapshot with real ESCROW table.
        stmt.execute(
            "INSERT INTO trade_escrow_items(owner_id, item_uid, state) VALUES "
                + "(100, 424242, 'HELD')");
      }

      EmbeddedChannel ch100 = new EmbeddedChannel();
      Session session100 = newSession("fp-cc-100", 100, "acc_100", 5001, ch100);
      try {
        var escrowHits = FairPlayReportBridge.auditInventorySnapshot(db, session100);
        check(escrowHits.size() == 1, "auditInventorySnapshot detects ESCROW vs BAG collision");
        check(
            escrowHits.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID,
            "auditInventorySnapshot ESCROW collision kind is DUPLICATE_OID");
      } finally {
        FairPlayReportBridge.clear(session100);
        ch100.close();
      }

      // End-to-end via FairPlayReportBridge.auditInventorySnapshot with real MAIL tables.
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement()) {
        stmt.execute("DELETE FROM trade_escrow_items");
        stmt.execute("INSERT INTO track2_mail(id, owner) VALUES (1, 100)");
        stmt.execute(
            "INSERT INTO mail_attachments(mail_id, item_uid, state) VALUES "
                + "(1, 424242, 'HELD')");
      }
      EmbeddedChannel ch100Mail = new EmbeddedChannel();
      Session session100Mail = newSession("fp-cc-100-mail", 100, "acc_100", 5002, ch100Mail);
      try {
        var mailHits = FairPlayReportBridge.auditInventorySnapshot(db, session100Mail);
        check(mailHits.size() == 1, "auditInventorySnapshot detects MAIL vs BAG collision");
        check(
            mailHits.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID,
            "auditInventorySnapshot MAIL collision kind is DUPLICATE_OID");
      } finally {
        FairPlayReportBridge.clear(session100Mail);
        ch100Mail.close();
      }

      // Scenario 2: 64-bit OID & signed/unsigned 32-bit low boundary + high-bit-only OID.
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement()) {
        stmt.execute("DELETE FROM character_inventory");
        long hi = 1246124626L;
        long unsignedLo = 0x80000001L; // 2147483649L
        long signedLo = (int) unsignedLo; // -2147483647L
        long oid64 = (hi << 32) | unsignedLo;
        long oidDiffHi = ((hi + 1L) << 32) | unsignedLo;
        long oidZeroLo = 1L << 32;

        // 2a: unsigned low stored in DB (2147483649L)
        stmt.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(200, "
                + unsignedLo
                + ", "
                + hi
                + ")");
        var hitsUnsigned =
            EconomyAndProtocolValidator.inventoryForCharacter(
                conn,
                100L,
                List.of(
                    new EconomyAndProtocolValidator.Entry(
                        oid64,
                        new EconomyAndProtocolValidator.Position(
                            100L, EconomyAndProtocolValidator.Container.ESCROW, 10L))));
        check(hitsUnsigned.size() == 1, "unsigned 32-bit low > Integer.MAX_VALUE detected");

        // Same low 32 bits with different high 32 bits must NOT collide.
        var noFalseHit =
            EconomyAndProtocolValidator.inventoryForCharacter(
                conn,
                100L,
                List.of(
                    new EconomyAndProtocolValidator.Entry(
                        oidDiffHi,
                        new EconomyAndProtocolValidator.Position(
                            100L, EconomyAndProtocolValidator.Container.ESCROW, 11L))));
        check(noFalseHit.isEmpty(), "same low 32 bits with different high 32 bits is not a collision");

        // 2b: signed low stored in DB (-2147483647L)
        stmt.execute("DELETE FROM character_inventory");
        stmt.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(200, "
                + signedLo
                + ", "
                + hi
                + ")");
        var hitsSigned =
            EconomyAndProtocolValidator.inventoryForCharacter(
                conn,
                100L,
                List.of(
                    new EconomyAndProtocolValidator.Entry(
                        oid64,
                        new EconomyAndProtocolValidator.Position(
                            100L, EconomyAndProtocolValidator.Container.MAIL, 12L))));
        check(hitsSigned.size() == 1, "signed 32-bit low negative representation detected");

        // 2c: high 32-bit non-zero, low 32-bit zero (1L << 32)
        stmt.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(200, 0, 1)");
        var hitsZeroLo =
            EconomyAndProtocolValidator.inventoryForCharacter(
                conn,
                100L,
                List.of(
                    new EconomyAndProtocolValidator.Entry(
                        oidZeroLo,
                        new EconomyAndProtocolValidator.Position(
                            100L, EconomyAndProtocolValidator.Container.STORAGE, 13L))));
        check(hitsZeroLo.size() == 1, "high 32-bit non-zero with low 32-bit zero detected");

        // Scenario 3: Batching > 500 and > 999 (1200 other entries, #1150 collides with char 200).
        stmt.execute("DELETE FROM character_inventory");
        long collidingOid = 900_000L + 1150L;
        stmt.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(200, "
                + collidingOid
                + ", 0)");
        List<EconomyAndProtocolValidator.Entry> largeOther = new ArrayList<>(1200);
        for (int i = 1; i <= 1200; i++) {
          largeOther.add(
              new EconomyAndProtocolValidator.Entry(
                  900_000L + i,
                  new EconomyAndProtocolValidator.Position(
                      100L, EconomyAndProtocolValidator.Container.ESCROW, i)));
        }
        var batchedHits =
            EconomyAndProtocolValidator.inventoryForCharacter(conn, 100L, largeOther);
        check(batchedHits.size() == 1, "1200 batched other entries detect collision at #1150");
        check(
            batchedHits.getFirst().oid() == collidingOid,
            "1200 batched other entries report exact colliding OID");

        // Scenario 4: Innocent character isolation, dirty rows, and invalid other contract.
        stmt.execute("DELETE FROM character_inventory");
        stmt.execute("DELETE FROM mail_attachments");
        stmt.execute("DELETE FROM track2_mail");
        stmt.execute("DELETE FROM trade_escrow_items");
        stmt.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(100, 11111, 0), (200, 77777, 0), (0, 77777, 0), (-1, 11111, 0)");
        List<EconomyAndProtocolValidator.Entry> unrelatedOther =
            List.of(
                new EconomyAndProtocolValidator.Entry(
                    77777L,
                    new EconomyAndProtocolValidator.Position(
                        300L, EconomyAndProtocolValidator.Container.ESCROW, 1L)));
        var innocentHits =
            EconomyAndProtocolValidator.inventoryForCharacter(conn, 100L, unrelatedOther);
        check(
            innocentHits.isEmpty(),
            "innocent character 100 unaffected by char 200 vs 300 cross-container collision and dirty rows");

        stmt.execute(
            "INSERT INTO trade_escrow_items(owner_id, item_uid, state) VALUES "
                + "(300, 77777, 'HELD')");
        boolean threwMissingIdentity = false;
        try {
          EconomyAndProtocolValidator.inventoryForCharacter(
              conn,
              100L,
              List.of(
                  new EconomyAndProtocolValidator.Entry(
                      0L,
                      new EconomyAndProtocolValidator.Position(
                          100L, EconomyAndProtocolValidator.Container.ESCROW, 2L))));
        } catch (IllegalArgumentException expected) {
          threwMissingIdentity = "missing identity".equals(expected.getMessage());
        }
        check(threwMissingIdentity, "invalid other entry (oid==0) still throws missing identity");
      }

      EmbeddedChannel chInnocent = new EmbeddedChannel();
      Session sessionInnocent = newSession("fp-cc-innocent", 100, "acc_innocent", 5003, chInnocent);
      try {
        int evidenceBefore;
        try (Connection conn = db.open();
            Statement stmt = conn.createStatement();
            var rs =
                stmt.executeQuery("SELECT COUNT(*) FROM p9_fairplay_evidence WHERE owner = 100")) {
          evidenceBefore = rs.next() ? rs.getInt(1) : -1;
        }
        var innocentBridgeHits = FairPlayReportBridge.auditInventorySnapshot(db, sessionInnocent);
        check(
            innocentBridgeHits.isEmpty(),
            "auditInventorySnapshot returns empty for innocent character 100 under char 200 vs 300 collision");
        try (Connection conn = db.open();
            Statement stmt = conn.createStatement()) {
          try (var rs =
              stmt.executeQuery("SELECT COUNT(*) FROM p9_fairplay_evidence WHERE owner = 100")) {
            check(
                rs.next() && rs.getInt(1) == evidenceBefore,
                "innocent character 100 gets zero new misattributed evidence");
          }
          try (var rs = stmt.executeQuery("SELECT COUNT(*) FROM character_inventory")) {
            check(rs.next() && rs.getInt(1) == 4, "cross-container audit remains strictly read-only");
          }
        }
      } finally {
        FairPlayReportBridge.clear(sessionInnocent);
        chInnocent.close();
      }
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
