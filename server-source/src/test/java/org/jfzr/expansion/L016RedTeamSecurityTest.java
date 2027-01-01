// 【模块职责】红队对抗与并发安全测试：验证盲发 0xD67A、100 次重放、小步穿墙拦截与 4 线程并发开箱。
// 【上游入口与下游输出】直接通过 java main 运行；验证 FairPlayReportBridge、SessionObservations、SweptColliderCCD 与 WriteTxn 并发原子性。
// 【线程模型与不变量】包含 4 线程 CountDownLatch 并发压测；全程不依赖开启全局物理或风控系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改门禁、物理阻挡或并发事务后必须运行本类并确认 PASS 退出码 0。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016LocationEventCodec;
import org.jfzr.expansion.l016.L016LocationEventSpec;
import org.jfzr.expansion.l016.L016LocationEventSpec.ZoneRule;
import org.jfzr.expansion.l016.L016LocationFairPlayGuard;
import org.jfzr.expansion.l016.L016SecretRoomEngine;
import org.jfzr.expansion.l016.L016SecretRoomEngine.EngineResult;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L016RedTeamSecurityTest {
  private static int assertions = 0;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l016-redteam-test-");
    try (Database db = new Database(tempDir.resolve("l016_redteam.db").toString())) {
      db.applySchema();
      testBlindCrossSectorLocationHintRejected(db);
      testSinglePlayerHundredReplayDedup(db);
      testSmallStepWallClipIntoClosedSecretDoor(db);
      testFourThreadConcurrentChestOpen(db);
      testReconnectIdempotencyAndTxnRollback(db);
      testMultiSessionLocationFloodDoesNotClearActiveClaim(db);
      System.out.println("PASS L016RedTeamSecurityTest assertions=" + assertions);
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void testBlindCrossSectorLocationHintRejected(Database db) {
    L016SecretRoomEngine engine = L016SecretRoomEngine.createOffline();
    Session session = newSession(2001, "run-blind-1");
    FairPlayReportBridge.clear(session);
    long beforeObs = SessionObservations.revision(db);

    EngineResult res =
        engine.onLocationConditionHint(
            db,
            session,
            "party-blind-1",
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECTOR_1,
            L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
            L016StageEasterEggCatalog.FIXTURE_PLATE_EVENT_ID);
    check(!res.accepted(), "Blind cross-sector 0xD67A must be rejected");
    check(res.outboundPackets().isEmpty(), "Blind 0xD67A must emit zero spawn/drop packets");
    check(
        FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.PHASE,
        "FairPlayReportBridge must record PHASE protocol violation");
    check(
        SessionObservations.revision(db) > beforeObs,
        "SessionObservations must record cross-sector protocol violation");
  }

  private static void testSinglePlayerHundredReplayDedup(Database db) throws Exception {
    L016SecretRoomEngine engine = L016SecretRoomEngine.createOffline();
    Session session = newSession(2002, "run-replay-100");
    FairPlayReportBridge.clear(session);
    String runKey = "party-replay-100";

    unlockSecretRoom(engine, db, session, runKey);
    long beforeObs = SessionObservations.revision(db);

    int successCount = 0;
    int dropPacketCount = 0;
    for (int i = 0; i < 100; i++) {
      EngineResult res =
          engine.onChestOpen(
              db,
              session,
              runKey,
              L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
              L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
              L016StageEasterEggCatalog.FIXTURE_CHEST_ID,
              320.0F,
              0.0F,
              150.0F);
      if (res.accepted()) {
        successCount++;
        dropPacketCount += res.outboundPackets().size();
      }
    }
    check(successCount == 1, "100 replays must yield strictly 1 accepted chest open");
    check(dropPacketCount == 1, "100 replays must emit strictly 1 0x75A0 packet");
    check(
        countRows(
                db,
                "SELECT COUNT(*) FROM l016_secret_egg_claims WHERE shared_run_id='party-replay-100'"
                    + " AND event_type='SECRET_CHEST'")
            == 1,
        "SQLite ledger must have strictly 1 claim row for 100 replays");
    check(
        SessionObservations.revision(db) > beforeObs,
        "Replay attempts must trigger FairPlay risk scoring in SessionObservations");
  }

  private static void testSmallStepWallClipIntoClosedSecretDoor(Database db) {
    L016SecretRoomEngine engine = L016SecretRoomEngine.createOffline();
    Session session = newSession(2003, "run-wallclip-1");
    FairPlayReportBridge.clear(session);
    String runKey = "party-wallclip-1";
    long beforeObs = SessionObservations.revision(db);

    boolean intercepted = false;
    float x = 180.0F;
    for (int step = 0; step < 20; step++) {
      float nextX = x + 3.0F;
      EngineResult res =
          engine.onVerifiedPosition(
              db,
              session,
              runKey,
              L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
              L016StageEasterEggCatalog.FIXTURE_SECTOR_1,
              x,
              0.0F,
              140.0F,
              nextX,
              0.0F,
              140.0F);
      if (!res.accepted()) {
        intercepted = true;
        check(
            "CLOSED_SECRET_DOOR_COLLISION".equals(res.reason()),
            "Must reject with CLOSED_SECRET_DOOR_COLLISION");
        break;
      }
      x = nextX;
    }
    check(intercepted, "Small-step wall clip across closed secret door must be intercepted");
    check(
        FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.GEOMETRY,
        "Closed secret door collision must record GEOMETRY violation");
    check(
        SessionObservations.revision(db) > beforeObs,
        "GEOMETRY violation must be recorded in SessionObservations");
  }

  private static void testFourThreadConcurrentChestOpen(Database db) throws Exception {
    L016SecretRoomEngine engine = L016SecretRoomEngine.createOffline();
    String sharedPartyRunId = "party-4thread-race";
    Session leader = newSession(2010, sharedPartyRunId);
    unlockSecretRoom(engine, db, leader, sharedPartyRunId);

    CountDownLatch ready = new CountDownLatch(4);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger wins = new AtomicInteger(0);
    ExecutorService pool = Executors.newFixedThreadPool(4);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < 4; i++) {
        final int charId = 2010 + i;
        futures.add(
            pool.submit(
                () -> {
                  Session member = newSession(charId, sharedPartyRunId);
                  ready.countDown();
                  try {
                    go.await();
                  } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ex);
                  }
                  EngineResult res =
                      engine.onChestOpen(
                          db,
                          member,
                          sharedPartyRunId,
                          L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
                          L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
                          L016StageEasterEggCatalog.FIXTURE_CHEST_ID,
                          320.0F,
                          0.0F,
                          150.0F);
                  if (res.accepted()) {
                    wins.incrementAndGet();
                  }
                }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }

    check(wins.get() == 1, "4 concurrent party members must yield strictly 1 chest open win");
    check(
        countRows(
                db,
                "SELECT COUNT(*) FROM l016_secret_egg_claims"
                    + " WHERE shared_run_id='party-4thread-race' AND event_type='SECRET_CHEST'")
            == 1,
        "Database must persist strictly 1 claim group for 4 concurrent threads");
    check(
        countRows(
                db,
                "SELECT COUNT(*) FROM l016_chest_drop_items"
                    + " WHERE shared_run_id='party-4thread-race'")
            == 2,
        "Database must persist strictly 1 drop group (2 items) without duplication");
  }

  private static void testReconnectIdempotencyAndTxnRollback(Database db) throws Exception {
    // 1. Reconnect with fresh in-memory state must still be blocked by SQLite UNIQUE constraint.
    L016SecretRoomEngine reconnected = L016SecretRoomEngine.createOffline();
    Session session = newSession(2020, "party-4thread-race");
    unlockSecretRoom(reconnected, db, session, "party-4thread-race");
    EngineResult afterReconnect =
        reconnected.onChestOpen(
            db,
            session,
            "party-4thread-race",
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
            L016StageEasterEggCatalog.FIXTURE_CHEST_ID,
            320.0F,
            0.0F,
            150.0F);
    check(
        !afterReconnect.accepted() && afterReconnect.outboundPackets().isEmpty(),
        "Reconnected session must not re-open an already claimed chest");

    // 2. Transaction failure must strictly roll back claim row and emit no 0x75A0.
    String rollbackRun = "party-txn-rollback";
    Session rbSession = newSession(2021, rollbackRun);
    unlockSecretRoom(reconnected, db, rbSession, rollbackRun);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TRIGGER l016_fail_drop_item BEFORE INSERT ON l016_chest_drop_items"
              + " WHEN NEW.shared_run_id='party-txn-rollback'"
              + " BEGIN SELECT RAISE(ABORT, 'injected_drop_failure'); END");
    }
    boolean threw = false;
    try {
      reconnected.onChestOpen(
          db,
          rbSession,
          rollbackRun,
          L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
          L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
          L016StageEasterEggCatalog.FIXTURE_CHEST_ID,
          320.0F,
          0.0F,
          150.0F);
    } catch (IllegalStateException expected) {
      threw = true;
    } finally {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS l016_fail_drop_item");
      }
    }
    check(threw, "Injected SQLite write failure must throw and abort");
    check(
        countRows(
                db,
                "SELECT COUNT(*) FROM l016_secret_egg_claims"
                    + " WHERE shared_run_id='party-txn-rollback' AND event_type='SECRET_CHEST'")
            == 0,
        "Aborted transaction must roll back l016_secret_egg_claims row");

    EngineResult retry =
        reconnected.onChestOpen(
            db,
            rbSession,
            rollbackRun,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
            L016StageEasterEggCatalog.FIXTURE_CHEST_ID,
            320.0F,
            0.0F,
            150.0F);
    check(retry.accepted() && retry.outboundPackets().size() == 1, "Retry after rollback succeeds");
  }

  private static void testMultiSessionLocationFloodDoesNotClearActiveClaim(Database db) {
    L016LocationFairPlayGuard guard = new L016LocationFairPlayGuard();
    Session legit = newSession(2050, "run-rt-legit");
    legit.villageEntry(false);
    legit.currentStage("StageRT");
    legit.combatSector("SecRT");
    legit.scenePosition(new float[] {10.0F, 0.0F, 10.0F});
    FairPlayReportBridge.clear(legit);

    L016LocationEventSpec legitSpec =
        new L016LocationEventSpec(
            "EvtRTClaimA",
            "ENTER_LOCATION",
            List.of(new ZoneRule(10.0, 10.0, 6.0, 6.0, 1)),
            -1,
            List.of(),
            List.of());
    var legitDecision = guard.evaluateAndClaim(null, legit, "EvtRTClaimA", legitSpec, null);
    check(legitDecision.claimed(), "Legitimate claimA must succeed before flood");

    int rateLimited = 0;
    for (int s = 0; s < 200; s++) {
      Session attacker = newSession(3000 + s, "run-rt-flood-" + s);
      attacker.villageEntry(false);
      attacker.currentStage("StageRT");
      attacker.combatSector("SecRT");
      attacker.scenePosition(new float[] {10.0F, 0.0F, 10.0F});
      for (int e = 0; e < 100; e++) {
        String evtId = "EvtFlood_" + s + "_" + e;
        L016LocationEventSpec fakeSpec =
            new L016LocationEventSpec(
                evtId,
                "ENTER_LOCATION",
                List.of(new ZoneRule(10.0, 10.0, 6.0, 6.0, 1)),
                -1,
                List.of(),
                List.of());
        var res = guard.evaluateAndClaim(null, attacker, evtId, fakeSpec, null);
        if (res.resultCode() == L016LocationEventCodec.RESULT_RATE_LIMITED) {
          rateLimited++;
        }
      }
      FairPlayReportBridge.clear(attacker);
    }
    check(
        guard.isClaimed("run-rt-legit", "StageRT", "SecRT", "EvtRTClaimA"),
        "20000 multi-session flood events must never evict active claimA");
    check(rateLimited > 0, "Flood sessions exceeding shard/session limits must be RATE_LIMITED");
    FairPlayReportBridge.clear(legit);
  }

  private static void unlockSecretRoom(
      L016SecretRoomEngine engine, Database db, Session session, String runKey) {
    engine.spawnSectorStatues(
        runKey,
        session,
        L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
        L016StageEasterEggCatalog.FIXTURE_SECTOR_2);
    EngineResult broke =
        engine.onStatueDestroyed(
            db,
            session,
            runKey,
            L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
            L016StageEasterEggCatalog.FIXTURE_SECTOR_2,
            L016StageEasterEggCatalog.FIXTURE_STATUE_SERIAL);
    check(broke.accepted(), "Helper statue break must unlock secret room");
  }

  private static Session newSession(int charId, String runId) {
    Session s = new Session("rt-" + charId, null, Stage.GAME);
    s.account("rt-acc-" + charId);
    s.characterId(charId);
    s.dungeonRunId(runId);
    s.playerSerial(charId);
    return s;
  }

  private static long countRows(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean cond, String msg) {
    assertions++;
    if (!cond) {
      throw new AssertionError("Assertion failed: " + msg);
    }
  }

  private static void deleteRecursive(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
