package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.expansion.l016.L016MovementAndLocationGate;
import org.jfzr.expansion.l016.L016SecretRoomBarrierRegistry;
import org.jfzr.expansion.l016.L016SecretRoomBarrierRegistry.SecretRoomDefinition;
import org.jfzr.expansion.l016.L016StageBarrierLoader;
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
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.WaveDependencies;

/**
 * Red-team unit test suite verifying L016 secret-room wallclip blocking, 6-sided enclosure caps,
 * data-driven stage barrier loading, zero-trust cold-start anchoring, full-entry 0x1E82 audit,
 * fail-closed error handling, monotonic clock throttling, bounded eviction, and concurrency safety
 * under default P9 flags ({@code jfzr.p9.enforceReports=false}, {@code jfzr.p9.physics=false}).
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

  private static Packet encode1E82(List<int[]> serials, List<float[]> positions) {
    PacketWriter w = new PacketWriter();
    w.u16(OpcodeHash.hash16("SyncList"));
    w.u16(52878);
    w.u32(positions.size());
    for (int i = 0; i < positions.size(); i++) {
      w.u32(serials.get(i)[0]);
      w.u16(OpcodeHash.hash16("item_second_" + i));
      w.u16(5073);
      float[] p = positions.get(i);
      w.u32(Float.floatToRawIntBits(p[0]));
      w.u32(Float.floatToRawIntBits(p[1]));
      w.u32(Float.floatToRawIntBits(p[2]));
      for (int c = 0; c < 5; c++) {
        w.u32(Float.floatToRawIntBits(0.0f));
      }
      w.u8(0);
      w.u8(0);
    }
    return new Packet(0x1E82, w.toByteArray());
  }

  /** Scenario A: Small-step (200 units/s) incremental wallclip across locked door. */
  private static void testScenarioA_SmallStepWallclip() {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    Session session = newDungeonSession("sess-a", 1001, "run-a", SECTOR_ID);
    long beforeObs = countGeometryObservationsFor(1001L);

    long t = 1_000L;
    keeper.syncAuthorizedAnchor(session, STAGE_ID, SECTOR_ID, new float[] {60f, 0f, 0f}, t);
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
    keeper.syncAuthorizedAnchor(session, STAGE_ID, SECTOR_ID, new float[] {10f, 0f, 0f}, t);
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

  /** Scenario C: Cold-start unanchored first-frame drop into locked room (zero-trust). */
  private static void testScenarioC_ColdStartUnanchoredFirstFrame() {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    Session session = newDungeonSession("sess-c", 1003, "run-c", SECTOR_ID);
    long beforeObs = countGeometryObservationsFor(1003L);

    GateResult drop =
        keeper.evaluateMovement(null, session, STAGE_ID, SECTOR_ID, new float[] {140f, 0f, 0f}, 3_000L);
    check(drop.decision() == GateDecision.DENY_UNANCHORED_COLD_START,
        "C: unanchored cold start returns DENY_UNANCHORED_COLD_START, got " + drop.decision());
    check(keeper.lastVerifiedAnchor(session, STAGE_ID).isEmpty(), "C: anchor not established");
    check(countGeometryObservationsFor(1003L) == beforeObs + 1L, "C: GEOMETRY observation recorded");

    // Even an outside coordinate without anchor/spawn resolver is rejected on cold start.
    Session sessionOutside = newDungeonSession("sess-c2", 1030, "run-c2", SECTOR_ID);
    GateResult outsideCold =
        keeper.evaluateMovement(
            null, sessionOutside, STAGE_ID, SECTOR_ID, new float[] {250f, 0f, 0f}, 3_000L);
    check(outsideCold.decision() == GateDecision.DENY_UNANCHORED_COLD_START,
        "C2: unanchored cold start behind wall rejected");
    check(keeper.lastVerifiedAnchor(sessionOutside, STAGE_ID).isEmpty(),
        "C2: lastVerifiedAnchor not written on cold-start denial");
    FairPlayReportBridge.clear(session);
    FairPlayReportBridge.clear(sessionOutside);
  }

  /** Scenario D: TOCTOU ordering defense when movement packet and 0xD67A arrive in same frame. */
  private static void testScenarioD_ToctouSameFrameDefense() {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    L016MovementAndLocationGate gate = new L016MovementAndLocationGate(keeper);
    Session session = newDungeonSession("sess-d", 1004, "run-d", SECTOR_ID);
    AtomicInteger locationEventsTriggered = new AtomicInteger();

    long t = 4_000L;
    gate.syncAuthorizedAnchor(session, STAGE_ID, SECTOR_ID, new float[] {90f, 0f, 0f}, t);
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
    keeper.syncAuthorizedAnchor(session, STAGE_ID, SECTOR_ID, new float[] {90f, 0f, 0f}, t);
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
    gate.syncAuthorizedAnchor(session, STAGE_ID, SECTOR_ID, new float[] {90f, 0f, 0f}, t);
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

    // Multi-threaded concurrent access across 32 sessions in separate runs.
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
                  gate.syncAuthorizedAnchor(s, STAGE_ID, SECTOR_ID, new float[] {80f, 0f, 0f}, now);
                  if (!gate.preCheckMovement(null, s, new float[] {80f, 0f, 0f}, now)) {
                    throw new AssertionError("MT: initial pos rejected for " + charId);
                  }
                  if (workerId % 2 == 0) {
                    if (gate.preCheckMovement(null, s, new float[] {120f, 0f, 0f}, now + 200L)) {
                      throw new AssertionError("MT: locked worker allowed wallclip " + charId);
                    }
                  } else {
                    gate.markPrerequisiteUnlocked(runId, PREREQ_KEY);
                    if (!gate.preCheckMovement(null, s, new float[] {120f, 0f, 0f}, now + 200L)) {
                      throw new AssertionError("MT: unlocked worker blocked " + charId);
                    }
                  }
                  gate.clearSession(s);
                  gate.clearRun(runId);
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

  /** Scenario H: Authorized warp/respawn anchor sync + invalid NaN/OOB rejection + packet API. */
  private static void testBonus_AuthorizedSyncAndInvalidCoordsAndPacketApi() {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    L016MovementAndLocationGate gate = new L016MovementAndLocationGate(keeper);
    Session session = newDungeonSession("sess-h", 1009, "run-h", SECTOR_ID);

    gate.syncAuthorizedAnchor(session, STAGE_ID, SECTOR_ID, new float[] {50f, 0f, 0f}, 50_000L);
    check(gate.preCheckMovement(null, session, new float[] {70f, 0f, 0f}, 50_100L),
        "H: movement after authorized anchor sync allowed");

    GateResult nanRes =
        keeper.evaluateMovement(
            null, session, STAGE_ID, SECTOR_ID, new float[] {Float.NaN, 0f, 0f}, 50_200L);
    check(nanRes.decision() == GateDecision.DENY_INVALID_COORDS, "H: NaN rejected");

    Session pktSession = new Session("sess-pkt", null, Stage.GAME);
    pktSession.account("acc_pkt");
    pktSession.characterId(1010);
    pktSession.playerSerial(1010);
    pktSession.villageEntry(false);
    pktSession.currentStage(L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID);
    pktSession.combatSector(L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID);
    pktSession.dungeonRunId("run-pkt");
    FairPlayReportBridge.clear(pktSession);

    L016MovementAndLocationGate.defaultGate()
        .syncAuthorizedAnchor(
            pktSession,
            L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID,
            L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID,
            new float[] {80f, 0f, 0f},
            System.currentTimeMillis());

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

  /** Scenario I: Six-sided ceiling/floor caps and HULL-inflated boundary grazing protection. */
  private static void testSixSidedCeilingFloorAndHullBoundary() {
    L016SecretRoomBarrierRegistry defReg = L016SecretRoomBarrierRegistry.defaultRegistry();
    List<SecretRoomDefinition> defs =
        defReg.barriersFor(
            L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID,
            L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID);
    check(!defs.isEmpty() && defs.get(0).hasTopAndBottomCaps(),
        "I: default vault automatically has top and bottom caps");

    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(defReg);

    // 1. Attempt flying over at y = 40.5 across ceiling cap [40.0, 42.0]
    Session flyAttacker = newDungeonSession("sess-fly", 1011, "run-fly",
        L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID);
    flyAttacker.currentStage(L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID);
    keeper.syncAuthorizedAnchor(
        flyAttacker,
        L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID,
        L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID,
        new float[] {90f, 40.5f, 0f},
        60_000L);
    GateResult flyHit =
        keeper.evaluateMovement(
            null,
            flyAttacker,
            L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID,
            L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID,
            new float[] {140f, 40.5f, 0f},
            60_100L);
    check(flyHit.decision() == GateDecision.DENY_WALLCLIP,
        "I: Y=40.5 fly-over blocked by ceiling cap, got " + flyHit.decision());

    // 2. Attempt burrowing under at y = -20.5 across floor cap [-22.0, -20.0]
    Session burrowAttacker = newDungeonSession("sess-burrow", 1012, "run-burrow",
        L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID);
    burrowAttacker.currentStage(L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID);
    keeper.syncAuthorizedAnchor(
        burrowAttacker,
        L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID,
        L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID,
        new float[] {90f, -20.5f, 0f},
        60_000L);
    GateResult burrowHit =
        keeper.evaluateMovement(
            null,
            burrowAttacker,
            L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID,
            L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID,
            new float[] {140f, -20.5f, 0f},
            60_100L);
    check(burrowHit.decision() == GateDecision.DENY_WALLCLIP,
        "I: Y=-20.5 burrow-under blocked by floor cap, got " + burrowHit.decision());

    // 3. Grazing point within HULL radius (x=99.85 is 0.15 < HULL.x=0.2 from room min.x=100.0)
    check(defs.get(0).containsPoint(new Vec(99.85, 0.0, 0.0)),
        "I: containsPoint includes HULL-inflated boundary (x=99.85)");
    check(defs.get(0).containsPoint(new Vec(150.0, 40.30, 0.0)),
        "I: containsPoint includes HULL-inflated top boundary (y=40.30)");
    check(!defs.get(0).containsPoint(new Vec(99.5, 0.0, 0.0)),
        "I: containsPoint excludes points outside HULL inflation");

    // Moving to graze wall within HULL radius is blocked
    Session grazeAttacker = newDungeonSession("sess-graze", 1013, "run-graze",
        L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID);
    grazeAttacker.currentStage(L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID);
    keeper.syncAuthorizedAnchor(
        grazeAttacker,
        L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID,
        L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID,
        new float[] {90f, 0f, 0f},
        60_000L);
    GateResult grazeHit =
        keeper.evaluateMovement(
            null,
            grazeAttacker,
            L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID,
            L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID,
            new float[] {99.85f, 0f, 0f},
            60_100L);
    check(grazeHit.decision() == GateDecision.DENY_WALLCLIP
            || grazeHit.decision() == GateDecision.DENY_LOCKED_ROOM,
        "I: grazing within HULL radius denied, got " + grazeHit.decision());

    FairPlayReportBridge.clear(flyAttacker);
    FairPlayReportBridge.clear(burrowAttacker);
    FairPlayReportBridge.clear(grazeAttacker);
  }

  /** Scenario J: Data-driven stage barrier loading (config file + StageGraph + StagePortals.spawn). */
  private static void testDataDrivenStageBarrierLoading() throws Exception {
    // 1. Load from read-only external config file
    Path tmpConfig = Files.createTempFile("l016-barriers-", ".cfg");
    try {
      Files.writeString(
          tmpConfig,
          "# Real-style dungeon secret vault\n"
              + "ruins_vault|Stg_Ruins_01|Sector_Crypt_02|l016:ruins_switch|300,-10,-40|420,30,40|\n"
              + "malformed_line_skipped\n",
          StandardCharsets.UTF_8);
      L016SecretRoomBarrierRegistry fileReg = L016StageBarrierLoader.loadFromFile(tmpConfig);
      check(fileReg.hasBarriers("Stg_Ruins_01", "Sector_Crypt_02"),
          "J: config file loaded real-style stage sector");
      check(fileReg.barriersFor("Stg_Ruins_01", "Sector_Crypt_02").get(0).hasTopAndBottomCaps(),
          "J: config-loaded barrier has 6-sided top/bottom caps");
    } finally {
      Files.deleteIfExists(tmpConfig);
    }

    // 2. Load from StageGraph metadata + StagePortals.spawn resolver
    StageGraph.Gate entryGate =
        new StageGraph.Gate(
            "Gate_In",
            new StageGraph.Point(50.0, 0.0),
            new StageGraph.Vector(1.0, 0.0, 0.0),
            3.0);
    StageGraph.LocationEffect secretLoc =
        new StageGraph.LocationEffect(
            "Loc_SecretAltar",
            new StageGraph.Point(200.0, 0.0),
            new StageGraph.Point(80.0, 60.0),
            1,
            0,
            List.of(
                new StageGraph.Population(
                    1,
                    "Npc_Chest",
                    "",
                    "",
                    "",
                    "",
                    "",
                    new StageGraph.Point(200.0, 0.0),
                    new StageGraph.Vector(0.0, 0.0, 1.0),
                    false)));
    StageGraph.Sector realSector =
        new StageGraph.Sector(
            "Sector_Altar_03",
            "Map_Altar",
            false,
            0.0,
            null,
            Map.of("Gate_In", entryGate),
            List.of(),
            Map.of(),
            List.of(secretLoc),
            new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of()));
    StageGraph realStage =
        new StageGraph(
            "Stg_Altar.xml",
            "Stg_Altar_09",
            "Dungeon",
            "Normal",
            40,
            "Sector_Altar_03",
            0,
            4,
            0,
            0.0,
            0,
            Set.of(),
            Map.of(),
            Map.of(),
            Set.of("Normal"),
            Map.of("Sector_Altar_03", realSector),
            List.of());

    L016SecretRoomBarrierRegistry graphReg =
        L016StageBarrierLoader.loadFromStageGraphs(List.of(realStage));
    check(graphReg.hasBarriers("Stg_Altar_09", "Sector_Altar_03"),
        "J: StageGraph loader registered real sector barriers");
    check(graphReg.barriersFor("Stg_Altar_09", "Sector_Altar_03").get(0).hasTopAndBottomCaps(),
        "J: StageGraph barrier has top and bottom caps");

    L016WallclipGatekeeper.SpawnAnchorResolver spawnResolver =
        L016StageBarrierLoader.spawnResolverFromStageGraphs(List.of(realStage));
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(graphReg, spawnResolver);

    // Cold-start first frame behind wall (x=200) is swept from StagePortals.spawn (x=52) and denied!
    Session attacker = newDungeonSession("sess-real-atk", 1014, "run-real-1", "Sector_Altar_03");
    attacker.currentStage("Stg_Altar_09");
    GateResult coldTeleport =
        keeper.evaluateMovement(
            null, attacker, "Stg_Altar_09", "Sector_Altar_03", new float[] {200f, 0f, 0f}, 70_000L);
    check(coldTeleport.decision() == GateDecision.DENY_WALLCLIP,
        "J: cold-start teleport from StagePortals.spawn denied via sweep, got " + coldTeleport.decision());
    check(keeper.lastVerifiedAnchor(attacker, "Stg_Altar_09").isEmpty(),
        "J: failed cold-start does not write lastVerifiedAnchor");

    // Cold-start legitimate first step near StagePortals.spawn (52, 0, 0) -> (60, 0, 0) succeeds!
    Session legit = newDungeonSession("sess-real-ok", 1015, "run-real-2", "Sector_Altar_03");
    legit.currentStage("Stg_Altar_09");
    GateResult legitFirst =
        keeper.evaluateMovement(
            null, legit, "Stg_Altar_09", "Sector_Altar_03", new float[] {60f, 0f, 0f}, 70_000L);
    check(legitFirst.allowed(), "J: legitimate first step near StagePortals.spawn allowed");
    check(keeper.lastVerifiedAnchor(legit, "Stg_Altar_09").isPresent(),
        "J: anchor established after verified first step");

    FairPlayReportBridge.clear(attacker);
    FairPlayReportBridge.clear(legit);
  }

  /** Scenario K: 0x1E82 multi-entry smuggling injection + empty/exception Fail-Closed isolation. */
  private static void testMultiEntry1E82AndFailClosed() {
    L016WallclipGatekeeper keeper = new L016WallclipGatekeeper(testRegistry());
    L016MovementAndLocationGate gate = new L016MovementAndLocationGate(keeper);
    Session session = newDungeonSession("sess-1e82", 1016, "run-1e82", SECTOR_ID);
    long t = 80_000L;
    gate.syncAuthorizedAnchor(session, STAGE_ID, SECTOR_ID, new float[] {80f, 0f, 0f}, t);

    // 1. Entry 0 is legal (85, 0, 0), entry 1 for same playerSerial is wall-clipped (150, 0, 0) -> MUST REJECT!
    Packet smuggled =
        encode1E82(
            List.of(new int[] {1016}, new int[] {1016}),
            List.of(new float[] {85f, 0f, 0f}, new float[] {150f, 0f, 0f}));
    check(!gate.preCheckPacket(null, session, smuggled, t + 100L),
        "K: 0x1E82 with legal entry #0 and wall-clipped entry #1 must be rejected");

    // 2. Empty 0x1E82 in barrier sector -> Fail-Closed (false)
    Session emptySession = newDungeonSession("sess-1e82-empty", 1017, "run-1e82-e", SECTOR_ID);
    gate.syncAuthorizedAnchor(emptySession, STAGE_ID, SECTOR_ID, new float[] {80f, 0f, 0f}, t);
    Packet empty1E82 = encode1E82(List.of(), List.of());
    check(!gate.preCheckPacket(null, emptySession, empty1E82, t + 100L),
        "K: empty 0x1E82 in barrier sector fails closed");

    // 3. Unmatched serial in 0x1E82 inside barrier sector -> Fail-Closed (false)
    Packet wrongSerial1E82 =
        encode1E82(List.of(new int[] {99999}), List.of(new float[] {85f, 0f, 0f}));
    check(!gate.preCheckPacket(null, emptySession, wrongSerial1E82, t + 100L),
        "K: unmatched serial 0x1E82 in barrier sector fails closed");

    // 4. Malformed 0x1E82 wire -> Fail-Closed (false), no exception thrown
    Packet corrupt1E82 = new Packet(0x1E82, new byte[] {1, 2, 3});
    check(!gate.preCheckPacket(null, emptySession, corrupt1E82, t + 200L),
        "K: malformed 0x1E82 fails closed without throwing");

    // 5. Legal multi-entry 0x1E82 (all entries valid outside) -> allowed
    Session okSession = newDungeonSession("sess-1e82-ok", 1018, "run-1e82-ok", SECTOR_ID);
    gate.syncAuthorizedAnchor(okSession, STAGE_ID, SECTOR_ID, new float[] {80f, 0f, 0f}, t);
    Packet legal1E82 =
        encode1E82(
            List.of(new int[] {1018}, new int[] {1018}),
            List.of(new float[] {82f, 0f, 0f}, new float[] {84f, 0f, 0f}));
    check(gate.preCheckPacket(null, okSession, legal1E82, t + 100L),
        "K: legal multi-entry 0x1E82 allowed");

    FairPlayReportBridge.clear(session);
    FairPlayReportBridge.clear(emptySession);
    FairPlayReportBridge.clear(okSession);
  }

  /** Scenario L: Monotonic clock resists NTP rollback and bounded eviction prevents unbounded growth. */
  private static void testMonotonicClockRollbackAndBoundedEviction() {
    AtomicLong monoNanos = new AtomicLong(10_000_000_000L);
    L016WallclipGatekeeper keeper =
        new L016WallclipGatekeeper(
            testRegistry(),
            1200.0,
            60.0,
            3_000L,
            1_000L,
            null,
            monoNanos::get,
            8,
            4,
            60_000L);

    Session s = newDungeonSession("sess-ntp", 1019, "run-ntp", SECTOR_ID);
    keeper.syncAuthorizedAnchor(s, STAGE_ID, SECTOR_ID, new float[] {90f, 0f, 0f}, 100_000L);

    // Violation #1 at wallClock=100_100
    GateResult v1 =
        keeper.evaluateMovement(null, s, STAGE_ID, SECTOR_ID, new float[] {120f, 0f, 0f}, 100_100L);
    check(v1.decision() == GateDecision.DENY_WALLCLIP && v1.reported(),
        "L: initial violation reported");

    // Simulate NTP wall-clock jumping BACKWARDS to 50_000ms while monotonic clock advances +1200ms
    monoNanos.addAndGet(1_200_000_000L);
    GateResult v2 =
        keeper.evaluateMovement(null, s, STAGE_ID, SECTOR_ID, new float[] {85f, 0f, 0f}, 50_000L);
    check(v2.decision() == GateDecision.DENY_COOLDOWN && v2.reported(),
        "L: NTP wall-clock rollback does not suppress throttled FairPlay report");

    // Bounded capacity eviction (maxSessionStates=8, maxRunUnlockedKeys=4) without .clear()
    for (int i = 0; i < 20; i++) {
      monoNanos.addAndGet(1_000_000L);
      Session temp = newDungeonSession("sess-cap-" + i, 3000 + i, "run-cap-" + i, SECTOR_ID);
      keeper.syncAuthorizedAnchor(temp, STAGE_ID, SECTOR_ID, new float[] {80f, 0f, 0f}, 100_000L + i);
      keeper.markPrerequisiteUnlocked("run-cap-" + i, PREREQ_KEY);
    }
    check(keeper.trackedSessionStateCount() <= 8 && keeper.trackedSessionStateCount() > 0,
        "L: sessionStates bounded to <= 8 without full clear, got " + keeper.trackedSessionStateCount());
    check(keeper.trackedRunCount() <= 4 && keeper.trackedRunCount() > 0,
        "L: runUnlockedKeys bounded to <= 4 without full clear, got " + keeper.trackedRunCount());

    FairPlayReportBridge.clear(s);
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.p9.enforceReports", "false");
    System.setProperty("jfzr.p9.physics", "false");
    check(!FairPlayReportBridge.enforceReportsEnabled(), "P9 enforceReports must be false");
    check(!ServerPhysicsWorld.configured().enabled(), "P9 physics must be false");

    testScenarioA_SmallStepWallclip();
    testScenarioB_SingleFrameTeleport();
    testScenarioC_ColdStartUnanchoredFirstFrame();
    testScenarioD_ToctouSameFrameDefense();
    testScenarioE_CooldownAndThrottling();
    testScenarioF_LegitimateUnlockPass();
    testScenarioG_PassThroughAndConcurrency();
    testBonus_AuthorizedSyncAndInvalidCoordsAndPacketApi();
    testSixSidedCeilingFloorAndHullBoundary();
    testDataDrivenStageBarrierLoading();
    testMultiEntry1E82AndFailClosed();
    testMonotonicClockRollbackAndBoundedEviction();

    System.out.println("L016WallclipGatekeeperTest PASS assertions=" + assertions);
  }
}
