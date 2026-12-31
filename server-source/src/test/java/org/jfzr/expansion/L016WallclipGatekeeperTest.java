package org.jfzr.expansion;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.expansion.l016.L016MovementAndLocationGate;
import org.jfzr.expansion.l016.L016SecretRoomBarrierRegistry;
import org.jfzr.expansion.l016.L016SecretRoomBarrierRegistry.SecretRoomDefinition;
import org.jfzr.expansion.l016.L016WallclipGatekeeper;
import org.jfzr.expansion.l016.L016WallclipGatekeeper.GateDecision;
import org.jfzr.expansion.l016.L016WallclipGatekeeper.GateResult;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Red-team unit test suite verifying L016 secret-room wallclip blocking, prerequisite state
 * machine, TOCTOU protection, cooldown throttling, and concurrency safety under default P9 flags
 * ({@code jfzr.p9.enforceReports=false}, {@code jfzr.p9.physics=false}).
 */
public final class L016WallclipGatekeeperTest {
  private static final String STAGE_ID = "L016_TestStage";
  private static final String SECTOR_ID = "Sector_Vault";
  private static final String ORDINARY_SECTOR_ID = "Sector_Normal";
  private static final String PREREQ_KEY = "l016:statue_broken";

  private static int assertions;

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }

  private static L016SecretRoomBarrierRegistry testRegistry() {
    SweptColliderCCD.Box roomVolume =
        new SweptColliderCCD.Box(100, new Vec(100.0, -10.0, -30.0), new Vec(200.0, 20.0, 30.0));
    SweptColliderCCD.Box sealedDoor =
        new SweptColliderCCD.Box(101, new Vec(99.5, -10.0, -10.0), new Vec(100.5, 20.0, 10.0));
    List<SweptColliderCCD.Box> staticWalls =
        List.of(
            new SweptColliderCCD.Box(102, new Vec(99.5, -10.0, -32.0), new Vec(100.5, 20.0, -10.0)),
            new SweptColliderCCD.Box(103, new Vec(99.5, -10.0, 10.0), new Vec(100.5, 20.0, 32.0)),
            new SweptColliderCCD.Box(104, new Vec(199.5, -10.0, -32.0), new Vec(200.5, 20.0, 32.0)),
            new SweptColliderCCD.Box(105, new Vec(99.5, -10.0, -32.0), new Vec(200.5, 20.0, -30.0)),
            new SweptColliderCCD.Box(106, new Vec(99.5, -10.0, 30.0), new Vec(200.5, 20.0, 32.0)));
    SecretRoomDefinition room =
        new SecretRoomDefinition(
            "secret_vault", STAGE_ID, SECTOR_ID, PREREQ_KEY, roomVolume, List.of(sealedDoor), staticWalls);
    return L016SecretRoomBarrierRegistry.of(List.of(room));
  }

  private static Session newDungeonSession(String id, int charId, String runId, String sectorId) {
    Session session = new Session(id, null, Stage.GAME);
    session.account("acc_" + id);
    session.characterId(charId);
    session.playerSerial(charId);
    session.villageEntry(false);
    session.currentStage(STAGE_ID);
    session.combatSector(sectorId);
    session.dungeonRunId(runId);
    FairPlayReportBridge.clear(session);
    return session;
  }

  private static long countGeometryObservationsFor(long ownerId) {
    long count = 0L;
    for (Map<String, Object> row : SessionObservations.list(null)) {
      if (Long.valueOf(ownerId).equals(row.get("owner"))
          && Signal.Kind.GEOMETRY.equals(row.get("category"))) {
        count++;
      }
    }
    return count;
  }

  /** Scenario A: Small-step (200 units/s) incremental wallclip across locked door. */
  private static void testScenarioA_SmallStepWallclip() {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    Session session = newDungeonSession("sess-a", 1001, "run-a", SECTOR_ID);
    long beforeObs = countGeometryObservationsFor(1001L);

    long t = 1_000L;
    // Start outside at x = 60, move at 200 units/s (20 units per 100ms) toward door at x = 100.
    check(keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {60f, 0f, 0f}, t).allowed(),
        "A: spawn outside allowed");
    t += 100L;
    check(keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {80f, 0f, 0f}, t).allowed(),
        "A: step to x=80 allowed");
    t += 100L;
    check(keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {95f, 0f, 0f}, t).allowed(),
        "A: step to x=95 allowed");
    t += 100L;

    // Crossing frame: x=95 -> x=115 crosses sealedDoor [99.5, 100.5] at 200 units/s.
    GateResult hit =
        keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {115f, 0f, 0f}, t);
    check(hit.decision() == GateDecision.DENY_WALLCLIP, "A: crossing frame returns DENY_WALLCLIP");
    check(hit.hitBoxId() == 101, "A: hit sealedDoor box id=101");
    check(hit.reported(), "A: violation reported");

    Vec anchor = keeper.lastVerifiedAnchor(session, STAGE_ID).orElseThrow();
    check(Math.abs(anchor.x() - 95.0) < 1e-6, "A: anchor remains at x=95");
    check(FairPlayReportBridge.isHighRisk(session), "A: FairPlay highRisk became true");
    check(FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.GEOMETRY,
        "A: lastSignal is GEOMETRY");
    check(countGeometryObservationsFor(1001L) == beforeObs + 1L,
        "A: SessionObservations recorded GEOMETRY");
    FairPlayReportBridge.clear(session);
  }

  /** Scenario B: Single-frame teleport from spawn into locked secret room + 0xD67A block. */
  private static void testScenarioB_SingleFrameTeleport() {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    L016MovementAndLocationGate gate = new L016MovementAndLocationGate(keeper);
    Session session = newDungeonSession("sess-b", 1002, "run-b", SECTOR_ID);

    long t = 2_000L;
    check(keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {10f, 0f, 0f}, t).allowed(),
        "B: spawn allowed");
    t += 50L;
    GateResult tp =
        keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {150f, 0f, 0f}, t);
    check(tp.decision() == GateDecision.DENY_WALLCLIP, "B: teleport returns DENY_WALLCLIP");
    check(!gate.allowLocationEvent(null, session, STAGE_ID, SECTOR_ID, new float[] {150f, 0f, 0f}, t),
        "B: 0xD67A blocked after teleport");
    FairPlayReportBridge.clear(session);
  }

  /** Scenario C: First-frame drop directly into locked secret room without prior anchor. */
  private static void testScenarioC_FirstFrameDropInLockedRoom() {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    Session session = newDungeonSession("sess-c", 1003, "run-c", SECTOR_ID);
    long beforeObs = countGeometryObservationsFor(1003L);

    GateResult drop =
        keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {140f, 0f, 0f}, 3_000L);
    check(drop.decision() == GateDecision.DENY_LOCKED_ROOM, "C: returns DENY_LOCKED_ROOM");
    check("secret_vault".equals(drop.roomId()), "C: identifies secret_vault");
    check(keeper.lastVerifiedAnchor(session, STAGE_ID).isEmpty(), "C: anchor not established");
    check(countGeometryObservationsFor(1003L) == beforeObs + 1L, "C: GEOMETRY observation recorded");
    FairPlayReportBridge.clear(session);
  }

  /** Scenario D: TOCTOU ordering defense when movement packet and 0xD67A arrive in same frame. */
  private static void testScenarioD_ToctouSameFrameDefense() {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    L016MovementAndLocationGate gate = new L016MovementAndLocationGate(keeper);
    Session session = newDungeonSession("sess-d", 1004, "run-d", SECTOR_ID);
    AtomicInteger locationEventsTriggered = new AtomicInteger();

    long t = 4_000L;
    check(gate.preCheckMovement(null, session, new float[] {90f, 0f, 0f}, t), "D: initial pos ok");

    t += 50L;
    float[] spoofedInside = new float[] {120f, 0f, 0f};
    boolean moveAllowed = gate.preCheckMovement(null, session, spoofedInside, t);
    boolean triggerAllowed = gate.allowLocationEvent(null, session, STAGE_ID, SECTOR_ID, spoofedInside, t);
    if (moveAllowed && triggerAllowed) {
      locationEventsTriggered.incrementAndGet();
    }
    check(!moveAllowed, "D: preCheckMovement rejects wallclip");
    check(!triggerAllowed, "D: allowLocationEvent rejects 0xD67A");
    check(locationEventsTriggered.get() == 0, "D: zero location events triggered");
    FairPlayReportBridge.clear(session);
  }

  /** Scenario E: Cooldown window enforcement, report throttling, and recovery after expiry. */
  private static void testScenarioE_CooldownAndThrottling() {
    L016WallclipGatekeeper keeper =
        new L016WallclipGatekeeper(testRegistry(), 1200.0, 60.0, 3_000L, 1_000L);
    Session session = newDungeonSession("sess-e", 1005, "run-e", SECTOR_ID);
    long beforeObs = countGeometryObservationsFor(1005L);

    long t = 10_000L;
    check(keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {90f, 0f, 0f}, t).allowed(),
        "E: initial outside pos allowed");

    // Trigger wallclip at t = 10_100 -> cooldown until 13_100, report #1 at 10_100.
    t = 10_100L;
    GateResult first =
        keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {110f, 0f, 0f}, t);
    check(first.decision() == GateDecision.DENY_WALLCLIP, "E: initial wallclip denied");
    check(first.reported(), "E: initial violation reported");

    // Burst 5 packets within 500ms (10_200..10_600): all DENY_COOLDOWN, zero extra reports.
    for (int i = 1; i <= 5; i++) {
      long sampleMs = 10_100L + i * 100L;
      GateResult moveRes =
          keeper.evaluateMovement(
              null, session, STAGE_ID, SECTOR_ID, new float[] {85f, 0f, 0f}, sampleMs);
      GateResult locRes =
          keeper.evaluateLocationEvent(
              null, session, STAGE_ID, SECTOR_ID, new float[] {85f, 0f, 0f}, sampleMs);
      check(moveRes.decision() == GateDecision.DENY_COOLDOWN, "E: movement denied in cooldown");
      check(!moveRes.reported(), "E: movement report throttled inside 1000ms");
      check(locRes.decision() == GateDecision.DENY_COOLDOWN, "E: 0xD67A denied in cooldown");
      check(!locRes.reported(), "E: 0xD67A report throttled inside 1000ms");
    }
    check(countGeometryObservationsFor(1005L) == beforeObs + 1L,
        "E: total observations converged to 1 within throttle window");

    // At t = 11_200 (still in cooldown, >= 1000ms since last report), throttled report allows 1 more.
    GateResult midCooldown =
        keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {85f, 0f, 0f}, 11_200L);
    check(midCooldown.decision() == GateDecision.DENY_COOLDOWN, "E: still in cooldown at 11_200");
    check(midCooldown.reported(), "E: one throttled report after 1000ms interval");
    check(countGeometryObservationsFor(1005L) == beforeObs + 2L,
        "E: total observations converged to 2");

    // After cooldown expires at t = 13_100, legal movement outside door resumes.
    GateResult recovered =
        keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {88f, 0f, 0f}, 13_100L);
    check(recovered.allowed(), "E: legal movement allowed after cooldown expiry");
    FairPlayReportBridge.clear(session);
  }

  /** Scenario F: Legitimate prerequisite unlock allows walking through open doorway and 0xD67A. */
  private static void testScenarioF_LegitimateUnlockPass() {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    L016MovementAndLocationGate gate = new L016MovementAndLocationGate(keeper);
    Session session = newDungeonSession("sess-f", 1006, "run-f", SECTOR_ID);
    long beforeObs = countGeometryObservationsFor(1006L);

    long t = 20_000L;
    check(gate.preCheckMovement(null, session, new float[] {90f, 0f, 0f}, t), "F: outside door ok");

    gate.markPrerequisiteUnlocked("run-f", PREREQ_KEY);
    t += 200L;
    check(gate.preCheckMovement(null, session, new float[] {115f, 0f, 0f}, t),
        "F: walking through unlocked doorway allowed");
    check(gate.allowLocationEvent(null, session, STAGE_ID, SECTOR_ID, new float[] {115f, 0f, 0f}, t),
        "F: 0xD67A inside unlocked secret room allowed");
    check(!FairPlayReportBridge.isHighRisk(session), "F: no false-positive highRisk");
    check(countGeometryObservationsFor(1006L) == beforeObs, "F: zero false-positive observations");

    // Walk back out through open doorway (z=0), then try clipping through static side wall 103 (z=20).
    t += 200L;
    check(gate.preCheckMovement(null, session, new float[] {90f, 0f, 0f}, t), "F: walk back out doorway");
    t += 200L;
    check(gate.preCheckMovement(null, session, new float[] {90f, 0f, 20f}, t), "F: move outside wall");
    t += 200L;
    GateResult wallHit =
        keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {115f, 0f, 20f}, t);
    check(wallHit.decision() == GateDecision.DENY_WALLCLIP && wallHit.hitBoxId() == 103,
        "F: static side wall remains solid after door unlock");
    FairPlayReportBridge.clear(session);
  }

  /** Scenario G: Ordinary sector / village pass-through and multi-threaded concurrency safety. */
  private static void testScenarioG_PassThroughAndConcurrency() throws Exception {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    L016MovementAndLocationGate gate = new L016MovementAndLocationGate(keeper);

    // Ordinary sector without registered secret rooms fast-passes.
    Session normal = newDungeonSession("sess-normal", 1007, "run-normal", ORDINARY_SECTOR_ID);
    check(gate.preCheckMovement(null, normal, new float[] {9999f, 0f, 9999f}, 30_000L),
        "G: ordinary sector fast-passes");

    // Village sessions fast-pass.
    Session village = newDungeonSession("sess-village", 1008, "run-village", SECTOR_ID);
    village.villageEntry(true);
    check(gate.preCheckMovement(null, village, new float[] {140f, 0f, 0f}, 30_000L),
        "G: village session fast-passes");

    // Multi-threaded concurrent access across 16 sessions in separate runs.
    int threads = 8;
    int sessionsPerThread = 4;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch startLatch = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    for (int tIdx = 0; tIdx < threads; tIdx++) {
      final int workerId = tIdx;
      futures.add(
          pool.submit(
              () -> {
                startLatch.await();
                for (int sIdx = 0; sIdx < sessionsPerThread; sIdx++) {
                  int charId = 2000 + workerId * 10 + sIdx;
                  String runId = "run-mt-" + workerId + "-" + sIdx;
                  Session s = newDungeonSession("mt-" + charId, charId, runId, SECTOR_ID);
                  long now = 40_000L;
                  if (!gate.preCheckMovement(null, s, new float[] {80f, 0f, 0f}, now)) {
                    throw new AssertionError("MT: initial pos rejected for " + charId);
                  }
                  if (workerId % 2 == 0) {
                    // Even workers stay locked -> crossing must fail.
                    if (gate.preCheckMovement(null, s, new float[] {120f, 0f, 0f}, now + 200L)) {
                      throw new AssertionError("MT: locked worker allowed wallclip " + charId);
                    }
                  } else {
                    // Odd workers unlock their own run -> crossing must succeed.
                    gate.markPrerequisiteUnlocked(runId, PREREQ_KEY);
                    if (!gate.preCheckMovement(null, s, new float[] {120f, 0f, 0f}, now + 200L)) {
                      throw new AssertionError("MT: unlocked worker blocked " + charId);
                    }
                  }
                  gate.clearSession(s);
                  FairPlayReportBridge.clear(s);
                }
                return null;
              }));
    }
    startLatch.countDown();
    for (Future<?> f : futures) {
      f.get();
    }
    pool.shutdownNow();
    check(true, "G: multi-threaded concurrent sessions isolated without errors");
  }

  /** Bonus Scenario H: Authorized warp/respawn anchor sync + invalid NaN/OOB rejection + packet API. */
  private static void testBonus_AuthorizedSyncAndInvalidCoordsAndPacketApi() {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    L016MovementAndLocationGate gate = new L016MovementAndLocationGate(keeper);
    Session session = newDungeonSession("sess-h", 1009, "run-h", SECTOR_ID);

    // Sync authorized anchor to new respawn point at x=50; moving to x=70 succeeds without teleport false positive.
    gate.syncAuthorizedAnchor(session, STAGE_ID, SECTOR_ID, new float[] {50f, 0f, 0f}, 50_000L);
    check(gate.preCheckMovement(null, session, new float[] {70f, 0f, 0f}, 50_100L),
        "H: movement after authorized anchor sync allowed");

    // NaN / out-of-bounds rejected with DENY_INVALID_COORDS.
    GateResult nanRes =
        keeper.evaluateMovement(
            null, session, STAGE_ID, SECTOR_ID, new float[] {Float.NaN, 0f, 0f}, 50_200L);
    check(nanRes.decision() == GateDecision.DENY_INVALID_COORDS, "H: NaN rejected");

    // Packet-level default gate wiring API check against DEFAULT_STAGE_ID / DEFAULT_SECTOR_ID.
    Session pktSession = new Session("sess-pkt", null, Stage.GAME);
    pktSession.account("acc_pkt");
    pktSession.characterId(1010);
    pktSession.playerSerial(1010);
    pktSession.villageEntry(false);
    pktSession.currentStage(L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID);
    pktSession.combatSector(L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID);
    pktSession.dungeonRunId("run-pkt");
    FairPlayReportBridge.clear(pktSession);

    Packet validOutside =
        VillagePositionStream.encodePositionSync(1010, new float[] {80f, 0f, 0f}, 1000);
    Packet spoofInside =
        VillagePositionStream.encodePositionSync(1010, new float[] {150f, 0f, 0f}, 1050);
    check(L016MovementAndLocationGate.preCheckPacket(null, pktSession, validOutside),
        "H: preCheckPacket allows valid movement outside default vault");
    check(!L016MovementAndLocationGate.preCheckPacket(null, pktSession, spoofInside),
        "H: preCheckPacket blocks teleport into locked default vault");
    pktSession.scenePosition(new float[] {150f, 0f, 0f});
    check(!L016MovementAndLocationGate.allowLocationTrigger(null, pktSession, new Packet(0xD67A, new byte[0])),
        "H: allowLocationTrigger blocks 0xD67A after violation");

    L016MovementAndLocationGate.defaultGate().clearSession(pktSession);
    FairPlayReportBridge.clear(pktSession);
    FairPlayReportBridge.clear(session);
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.p9.enforceReports", "false");
    System.setProperty("jfzr.p9.physics", "false");
    check(!FairPlayReportBridge.enforceReportsEnabled(), "P9 enforceReports must be false");
    check(!ServerPhysicsWorld.configured().enabled(), "P9 physics must be false");

    testScenarioA_SmallStepWallclip();
    testScenarioB_SingleFrameTeleport();
    testScenarioC_FirstFrameDropInLockedRoom();
    testScenarioD_ToctouSameFrameDefense();
    testScenarioE_CooldownAndThrottling();
    testScenarioF_LegitimateUnlockPass();
    testScenarioG_PassThroughAndConcurrency();
    testBonus_AuthorizedSyncAndInvalidCoordsAndPacketApi();

    System.out.println("L016WallclipGatekeeperTest PASS assertions=" + assertions);
  }
}
