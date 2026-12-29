import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.combat.SkillCast;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** P12 Wave 1 regression: wire-exact decode of the four combat report uplinks and FairPlay gate. */
public final class P12CombatReportRegression {
  private static int checks;

  static void check(boolean valid, String label) {
    checks++;
    if (!valid) {
      throw new AssertionError(label);
    }
  }

  static void put32(byte[] body, int offset, int value) {
    body[offset] = (byte) (value & 0xFF);
    body[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    body[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    body[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  static void putF32(byte[] body, int offset, float value) {
    put32(body, offset, Float.floatToRawIntBits(value));
  }

  static void put64(byte[] body, int offset, long value) {
    for (int index = 0; index < 8; index++) {
      body[offset + index] = (byte) ((value >>> (8 * index)) & 0xFF);
    }
  }

  static byte[] damageBody() {
    byte[] body = new byte[27];
    put32(body, 0, 0x11223344);
    put32(body, 4, 7);
    put32(body, 8, 0x55667788);
    body[12] = 3;
    put32(body, 13, 4242);
    body[17] = 1;
    body[18] = 9;
    return body;
  }

  static byte[] healBody() {
    return healBody(5, 1234L);
  }

  static byte[] healBody(int serial, long deltaHp) {
    byte[] body = new byte[21];
    put32(body, 0, serial);
    put64(body, 4, deltaHp);
    body[12] = 1;
    body[13] = 7;
    return body;
  }

  static byte[] positionSyncBody(float x, float y, float z, int ts) {
    return positionSyncBody(1, x, y, z, ts);
  }

  static byte[] positionSyncBody(int serial, float x, float y, float z, int ts) {
    byte[] body = new byte[20];
    put32(body, 0, serial);
    putF32(body, 4, x);
    putF32(body, 8, y);
    putF32(body, 12, z);
    put32(body, 16, ts);
    return body;
  }

  static byte[] rebirthPoseBody(float x, float y, float z) {
    return rebirthPoseBody(1, x, y, z);
  }

  static byte[] rebirthPoseBody(int serial, float x, float y, float z) {
    byte[] body = new byte[28];
    put32(body, 0, serial);
    putF32(body, 4, x);
    putF32(body, 8, y);
    putF32(body, 12, z);
    putF32(body, 16, 1.0f);
    putF32(body, 20, 0.0f);
    putF32(body, 24, 0.0f);
    return body;
  }

  static byte[] mpBatchBody(int serial, int deltaMp) {
    byte[] body = new byte[16];
    put32(body, 0, 1);
    put32(body, 4, 1);
    put32(body, 8, serial);
    put32(body, 12, deltaMp);
    return body;
  }

  private static boolean hasCategory(Database db, Signal.Kind kind) {
    List<Map<String, Object>> rows = SessionObservations.list(db);
    for (Map<String, Object> row : rows) {
      if (kind.equals(row.get("category"))) {
        return true;
      }
    }
    return false;
  }

  private static void verifyFairPlayPositionAndResourceGates() throws Exception {
    Path dir = Files.createTempDirectory("p12-fairplay-gate-");
    Path dbPath = dir.resolve("gate.sqlite");
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    Session session = new Session("p12-fp-session", null, null);
    session.characterId(101);
    session.account("fp_tester");
    session.playerSerial(700);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(300.0);
    session.combatPlayerMp(100.0);
    try (Database db = new Database(dbPath.toString())) {
      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      check(!FairPlayReportBridge.enforceReportsEnabled(), "enforceReports defaults to false");

      // Baseline position sync -> OK
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(100f, 0f, 100f, 1000)),
          null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "baseline position ok");
      check(session.scenePosition()[0] == 100f, "baseline position written");

      // Teleport under observe-only mode -> DISCONTINUITY recorded, write still allowed
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(8000f, 0f, 100f, 1050)),
          null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
          "teleport triggers DISCONTINUITY");
      check(hasCategory(db, Signal.Kind.DISCONTINUITY), "DISCONTINUITY recorded in SessionObservations");
      check(session.scenePosition()[0] == 8000f, "observe-only mode preserves scenePosition write");

      // Enable enforcement gate
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
      check(FairPlayReportBridge.enforceReportsEnabled(), "enforceReports enabled");

      // OP_REBIRTH_POS warp resets baseline -> no false positive on subsequent valid sync
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(500f, 0f, 500f)),
          null, null);
      check(session.scenePosition()[0] == 500f, "rebirth warp updated scenePosition");
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(550f, 0f, 500f, 1200)),
          null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "post-rebirth movement ok");
      check(session.scenePosition()[0] == 550f, "post-rebirth position written");

      // Teleport under enforceReports=true -> blocked, scenePosition unchanged
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(9500f, 0f, 500f, 1250)),
          null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
          "enforced teleport triggers DISCONTINUITY");
      check(session.scenePosition()[0] == 550f, "enforced teleport rejects scenePosition overwrite");

      // Normal heal and MP recovery -> OK
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_HEAL, healBody(700, 200L)), null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "normal heal ok");
      check(session.combatPlayerHp() == 500.0, "normal heal updated HP");

      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, mpBatchBody(700, 100)),
          null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "normal mp recovery ok");
      check(session.combatPlayerMp() == 200.0, "normal mp recovery updated MP");

      // Excessive heal -> HP signal & blocked under enforceReports=true
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_HEAL, healBody(700, 900L)), null, null);
      check(FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.HP, "excessive heal triggers HP");
      check(hasCategory(db, Signal.Kind.HP), "HP recorded in SessionObservations");
      check(session.combatPlayerHp() == 500.0, "enforced excessive heal blocked");

      // Excessive MP -> RESOURCE signal & blocked under enforceReports=true
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, mpBatchBody(700, 450)),
          null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.RESOURCE,
          "excessive mp triggers RESOURCE");
      check(hasCategory(db, Signal.Kind.RESOURCE), "RESOURCE recorded in SessionObservations");
      check(session.combatPlayerMp() == 200.0, "enforced excessive mp blocked");
    } finally {
      P12CombatReports.clearState(session);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "clearState cleared FairPlay state");
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyCombatActionRouterLocksAuthoritativeHpMp() throws Exception {
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    Session session = new Session("p12-router-session", null, Stage.GAME);
    session.characterId(202);
    session.account("router_tester");
    session.playerSerial(701);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(100.0);
    session.combatPlayerMp(10.0);
    List<Integer> forwardedOpcodes = new ArrayList<>();
    try {
      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      check(!FairPlayReportBridge.enforceReportsEnabled(), "router test runs with observe-only FairPlay");

      Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
      buildRoutes.setAccessible(true);
      UnifiedOpcodeDispatcher<GameHandler> routes =
          (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);
      var mpTarget = routes.resolve(P12CombatReports.OP_CHANGE_MP_RESULTS, false, false);
      var healTarget = routes.resolve(P12CombatReports.OP_HEAL, false, false);
      check(mpTarget != null && "combat.report".equals(mpTarget.name()), "0x04B1 routes to combat.report");
      check(healTarget != null && "combat.report".equals(healTarget.name()), "0x8FBC routes to combat.report");

      CombatActionRouter.setCombatReportListener((c, s, p) -> {
        if (s == session) {
          check(s.combatPlayerHp() == 100.0, "listener observes authoritative HP for " + p.opcodeHex());
          check(s.combatPlayerMp() == 10.0, "listener observes authoritative MP for " + p.opcodeHex());
          forwardedOpcodes.add(p.opcode());
        }
      });

      // Positive, negative, and huge 0x04B1 MP reports must not overwrite authoritative MP/HP.
      mpTarget.action().run(null, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, mpBatchBody(701, 490)));
      check(session.combatPlayerMp() == 10.0, "router blocks positive 0x04B1 MP overwrite");
      check(session.combatPlayerHp() == 100.0, "router preserves HP on positive 0x04B1");
      check(P12CombatReports.stateOf(session).mpBatchCount == 1, "0x04B1 observation count recorded");
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.RESOURCE,
          "0x04B1 FairPlay RESOURCE signal recorded");

      mpTarget.action().run(null, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, mpBatchBody(701, -50)));
      check(session.combatPlayerMp() == 10.0, "router blocks negative 0x04B1 MP overwrite");
      mpTarget.action().run(
          null, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, mpBatchBody(701, Integer.MAX_VALUE)));
      check(session.combatPlayerMp() == 10.0, "router blocks huge 0x04B1 MP overwrite");
      check(P12CombatReports.stateOf(session).mpBatchCount == 3, "all 0x04B1 reports counted");

      // Positive, negative, and huge 0x8FBC heal reports must not overwrite authoritative HP/MP.
      healTarget.action().run(null, session, new Packet(P12CombatReports.OP_HEAL, healBody(701, 900L)));
      check(session.combatPlayerHp() == 100.0, "router blocks positive 0x8FBC HP overwrite");
      check(session.combatPlayerMp() == 10.0, "router preserves MP on positive 0x8FBC");
      check(P12CombatReports.stateOf(session).healReportCount == 1, "0x8FBC observation count recorded");
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.HP,
          "0x8FBC FairPlay HP signal recorded");

      healTarget.action().run(null, session, new Packet(P12CombatReports.OP_HEAL, healBody(701, -100L)));
      check(session.combatPlayerHp() == 100.0, "router blocks negative 0x8FBC HP overwrite");
      healTarget.action().run(null, session, new Packet(P12CombatReports.OP_HEAL, healBody(701, Long.MAX_VALUE)));
      check(session.combatPlayerHp() == 100.0, "router blocks huge 0x8FBC HP overwrite");
      check(P12CombatReports.stateOf(session).healReportCount == 2, "positive 0x8FBC reports counted");

      check(
          forwardedOpcodes.equals(
              List.of(
                  P12CombatReports.OP_CHANGE_MP_RESULTS,
                  P12CombatReports.OP_CHANGE_MP_RESULTS,
                  P12CombatReports.OP_CHANGE_MP_RESULTS,
                  P12CombatReports.OP_HEAL,
                  P12CombatReports.OP_HEAL,
                  P12CombatReports.OP_HEAL)),
          "CombatReportListener forwarded all routed 0x04B1/0x8FBC reports");
    } finally {
      CombatActionRouter.clearCombatReportListener();
      P12CombatReports.clearState(session);
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
    }
  }

  private static byte[] projectileHitBody(int claimedHits, int payloadHits) {
    byte[] body = new byte[8 + payloadHits * 109 + 3];
    put32(body, 0, 960267203);
    put32(body, 4, claimedHits);
    return body;
  }

  private static void verifyProjectileHitCap() {
    int maxHits = CombatActionRouter.MAX_HITS_PER_PACKET;
    int maxBytes = 8 + maxHits * 109 + 3;

    byte[] burst601 = projectileHitBody(601, 601);
    byte[] capped = CombatActionRouter.capProjectileHitBody(burst601);
    check(capped != burst601, "601-hit packet returns trimmed copy");
    check(StageCombatState.readU32Static(burst601, 4) == 601, "original 601-hit buffer unchanged");
    check(StageCombatState.readU32Static(capped, 0) == 960267203, "magic preserved after trim");
    check(StageCombatState.readU32Static(capped, 4) == maxHits, "601-hit header clamped to cap");
    check(capped.length == maxBytes, "601-hit payload truncated to cap length");

    byte[] exactLimit = projectileHitBody(maxHits, maxHits);
    check(
        CombatActionRouter.capProjectileHitBody(exactLimit) == exactLimit,
        "exact cap-limit packet passes through unchanged");

    byte[] normal = projectileHitBody(3, 3);
    check(
        CombatActionRouter.capProjectileHitBody(normal) == normal,
        "normal 3-hit packet passes through unchanged");

    byte[] inflatedHeader = projectileHitBody(601, 5);
    byte[] cappedHeader = CombatActionRouter.capProjectileHitBody(inflatedHeader);
    check(StageCombatState.readU32Static(cappedHeader, 4) == maxHits, "inflated header clamped");
    check(cappedHeader.length == inflatedHeader.length, "short body length preserved");

    byte[] oversizedTail = projectileHitBody(2, 601);
    byte[] cappedTail = CombatActionRouter.capProjectileHitBody(oversizedTail);
    check(StageCombatState.readU32Static(cappedTail, 4) == 2, "small claimed count preserved");
    check(cappedTail.length == maxBytes, "oversized body truncated to cap length");

    byte[] unsignedMax = projectileHitBody(-1, 100);
    byte[] cappedUnsigned = CombatActionRouter.capProjectileHitBody(unsignedMax);
    check(
        StageCombatState.readU32Static(cappedUnsigned, 4) == maxHits,
        "unsigned 0xFFFFFFFF claimed count clamped");
    check(cappedUnsigned.length == maxBytes, "unsigned max body truncated");

    byte[] badMagic = new byte[64];
    put32(badMagic, 0, 0x12345678);
    put32(badMagic, 4, 601);
    check(CombatActionRouter.capProjectileHitBody(badMagic) == badMagic, "non-magic unchanged");
    byte[] shortBody = new byte[8];
    check(CombatActionRouter.capProjectileHitBody(shortBody) == shortBody, "short body unchanged");
    check(CombatActionRouter.capProjectileHitBody(null) == null, "null body unchanged");
  }

  private static void verifyBasicToughnessBurstDedup() {
    var policy = new ToughnessEngine.Policy(true, 1.15, .45, .3, .2, 1500, 1000);
    var engine = ToughnessEngine.fixture(policy, 101, 500, false, Map.of());
    long now = 1_000_000_000L;
    for (int i = 0; i < 10; i++) {
      engine.accepted(101, null, 100, false, now);
    }
    var afterBurst = engine.snapshot(101, now);
    check(!afterBurst.broken(), "10 same-ns basic attacks must not break target");
    check(
        afterBurst.current() == 400.0,
        "only 1 of 10 same-ns basic attacks reduces toughness");

    // Within window -> rejected; at exact window boundary -> accepted
    long beforeBoundary = now + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS - 1L;
    engine.accepted(101, null, 100, false, beforeBoundary);
    check(engine.snapshot(101, beforeBoundary).current() == 400.0, "within basic window rejected");

    long atBoundary = now + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS;
    engine.accepted(101, null, 100, false, atBoundary);
    check(engine.snapshot(101, atBoundary).current() == 300.0, "at basic window accepted");

    // Legitimate skill contact at same nanosecond still accepted
    var skill = new SkillCast.Contact(1.0, "Fire", "Smash", "P6_UNMAPPED_ID", 1L, 0);
    engine.accepted(101, skill, 50, false, atBoundary);
    check(engine.snapshot(101, atBoundary).current() == 250.0, "skill contact unaffected");

    // Per-target isolation and wrap-safe nanoTime check across Long.MAX_VALUE -> Long.MIN_VALUE
    var validator = new HitFeedbackValidator();
    long nearMax = Long.MAX_VALUE - 50_000_000L;
    check(validator.claimBasic(7, nearMax), "first basic claim near Long.MAX_VALUE");
    check(validator.claimBasic(8, nearMax), "distinct target basic claim at same ns accepted");
    long wrappedBefore = nearMax + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS - 1L;
    check(!validator.claimBasic(7, wrappedBefore), "wrap-around inside window rejected");
    long wrappedAt = nearMax + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS;
    check(validator.claimBasic(7, wrappedAt), "wrap-around at window boundary accepted");
    validator.reset();
    check(validator.claimBasic(7, wrappedAt), "reset clears basic dedup window");
  }

  private static void setRawScenePose(Session session, float[] pos, float[] dir) throws Exception {
    var villageField = Session.class.getDeclaredField("village");
    villageField.setAccessible(true);
    Object village = villageField.get(session);
    var posField = village.getClass().getDeclaredField("scenePosition");
    posField.setAccessible(true);
    posField.set(village, pos);
    var dirField = village.getClass().getDeclaredField("sceneDirection");
    dirField.setAccessible(true);
    dirField.set(village, dir);
  }

  private static void verifyEncounterGeometryRejectsInvalidAndRebirth() throws Exception {
    Session session = new Session("p12-geo-reject", null, Stage.GAME);
    session.villageEntry(false);
    session.identityFrameSent(true);
    session.playerSerial(702);

    var geometry = new EncounterGeometry();
    geometry.npc(9001, new EncounterGeometry.Pose(0, 0, 1, 0));
    long now = 10_000_000_000L;
    Packet syncAtBack = new Packet(
        P12CombatReports.OP_POSITION_SYNC, positionSyncBody(702, -100f, 0f, 0f, 1000));

    // Non-finite scenePosition / sceneDirection or zero facing must not initialize geometry.
    float[][] badPositions = {
        {Float.NaN, 0f, 0f},
        {Float.POSITIVE_INFINITY, 0f, 0f},
        {0f, Float.NEGATIVE_INFINITY, 0f},
        {1f, 2f}
    };
    float[] validDir = {1f, 0f, 0f};
    for (float[] badPos : badPositions) {
      setRawScenePose(session, badPos, validDir);
      geometry.observe(session, syncAtBack, now);
      check(geometry.acceptedPosition(now) == null, "invalid scenePosition rejected");
      check(geometry.latestAcceptedPosition(now, 2_000_000_000L) == null, "no latest pos on bad pos");
      check(!geometry.behind(9001, now), "behind false on bad scenePosition");
    }

    float[] validBackPos = {-100f, 0f, 0f};
    float[][] badDirections = {{0f, 0f, 0f}, {Float.NaN, 0f, 0f}, {Float.POSITIVE_INFINITY, 0f, 0f}, {1f, 0f}};
    for (float[] badDir : badDirections) {
      setRawScenePose(session, validBackPos, badDir);
      geometry.observe(session, syncAtBack, now);
      check(geometry.acceptedPosition(now) == null, "invalid sceneDirection rejected");
      check(!geometry.behind(9001, now), "behind false on bad sceneDirection");
    }

    // Zero direction via public setter and non-finite packet payloads must also be rejected.
    session.scenePosition(validBackPos);
    session.sceneDirection(new float[] {0f, 0f, 0f});
    geometry.observe(session, syncAtBack, now);
    check(!geometry.behind(9001, now), "zero direction via setter rejected");

    session.sceneDirection(validDir);
    geometry.observe(session, new Packet(
        P12CombatReports.OP_POSITION_SYNC, positionSyncBody(702, Float.NaN, 0f, 0f, 1000)), now);
    geometry.observe(session, new Packet(
        P12CombatReports.OP_POSITION_SYNC, positionSyncBody(702, Float.POSITIVE_INFINITY, 0f, 0f, 1000)), now);
    check(geometry.acceptedPosition(now) == null, "non-finite packet payload rejected");
    check(!geometry.behind(9001, now), "non-finite packet cannot grant behind");

    // OP_REBIRTH_POS (0x0968) must be ignored by EncounterGeometry.observe.
    Packet rebirth = new Packet(
        P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(702, -100f, 0f, 0f));
    geometry.observe(session, rebirth, now);
    geometry.observe(session, rebirth, now + 100_000_000L);
    check(geometry.acceptedPosition(now + 100_000_000L) == null, "0x0968 ignored");
    check(geometry.latestAcceptedPosition(now + 100_000_000L, 2_000_000_000L) == null, "0x0968 no latest");
    check(!geometry.behind(9001, now + 100_000_000L), "0x0968 cannot grant behind");

    // First OP_POSITION_SYNC only anchors origin and never grants instant behind on poisoned pose.
    geometry.observe(session, syncAtBack, now + 200_000_000L);
    check(geometry.acceptedPosition(now + 200_000_000L) == null, "first packet only anchors");
    check(!geometry.behind(9001, now + 200_000_000L), "single packet behind boss denied");
  }

  private static void verifyEncounterGeometryLegitMovementAndTeleport() {
    Session session = new Session("p12-geo-valid", null, Stage.GAME);
    session.villageEntry(false);
    session.identityFrameSent(true);
    session.playerSerial(703);
    session.scenePosition(new float[] {0f, 5f, 100f});
    session.sceneDirection(new float[] {0f, 0f, -1f});

    var geometry = new EncounterGeometry();
    geometry.npc(9001, new EncounterGeometry.Pose(0, 0, 1, 0));
    var origin = new org.jfzr.game.VerifiedPracticeEntry.Pose(0f, 5f, 100f, 0f, 0f, -1f);
    long t0 = 20_000_000_000L;

    // Anchor at valid sector entry.
    geometry.observe(session, new Packet(
        P12CombatReports.OP_POSITION_SYNC, positionSyncBody(703, 0f, 5f, 100f, 1000)), t0);
    check(geometry.stillAtPracticeOrigin(origin), "still at origin after anchor");
    check(!geometry.behind(9001, t0), "not behind after anchor");

    // Teleport over speed budget rejected.
    long t1 = t0 + 100_000_000L;
    geometry.observe(session, new Packet(
        P12CombatReports.OP_POSITION_SYNC, positionSyncBody(703, -5000f, 5f, 0f, 1100)), t1);
    check(geometry.acceptedPosition(t1) == null, "teleport rejected");
    check(geometry.latestAcceptedPosition(t1, 2_000_000_000L) == null, "teleport has no latest");
    check(!geometry.behind(9001, t1), "teleport cannot grant behind");

    // Move within speed budget behind enemy, then step toward enemy so facing aligns.
    long t2 = t1 + 100_000_000L;
    geometry.observe(session, new Packet(
        P12CombatReports.OP_POSITION_SYNC, positionSyncBody(703, -100f, 5f, 0f, 1200)), t2);
    check(geometry.acceptedPosition(t2) != null, "valid move accepted");
    check(!geometry.stillAtPracticeOrigin(origin), "left practice origin after move");

    long t3 = t2 + 100_000_000L;
    geometry.observe(session, new Packet(
        P12CombatReports.OP_POSITION_SYNC, positionSyncBody(703, -80f, 5f, 0f, 1300)), t3);
    check(geometry.behind(9001, t3), "legitimate flank behind enemy returns true");
    var latest = geometry.latestAcceptedPosition(t3 + 500_000_000L, 2_000_000_000L);
    check(latest != null && latest.x() == -80.0 && latest.y() == 5.0 && latest.z() == 0.0,
        "latestAcceptedPosition returns verified coordinates");
    check(geometry.latestAcceptedPosition(t3 + 2_000_000_000L, 2_000_000_000L) == null,
        "latestAcceptedPosition expires at maxAgeNanos");
    check(geometry.latestAcceptedPosition(t3 - 1L, 2_000_000_000L) == null,
        "latestAcceptedPosition rejects negative age");
  }

  public static void main(String[] arguments) throws Exception {
    check(P12CombatReports.supports(18750), "supports damage");
    check(P12CombatReports.supports(12148), "supports change hp results");
    check(P12CombatReports.supports(1201), "supports change mp results");
    check(!P12CombatReports.supports(37951), "rejects unrelated opcode");

    P12CombatReports.DamageReport damage = P12CombatReports.decodeDamage(damageBody());
    check(damage != null, "damage decode");
    check(damage.targetSerial() == 0x11223344, "damage target serial");
    check(damage.attackerSerial() == 7, "damage attacker serial");
    check(damage.changeHpInfoHash() == 0x55667788, "damage info hash");
    check(damage.callType() == 3, "damage call type");
    check(damage.callSerial() == 4242, "damage call serial");
    check(damage.showUi(), "damage show ui");
    check(damage.tailBytes() == 9, "damage tail length");

    check(P12CombatReports.decodeDamage(new byte[17]) == null, "damage truncated");
    check(P12CombatReports.decodeDamage(null) == null, "damage null body");

    P12CombatReports.HealReport heal = P12CombatReports.decodeHeal(healBody());
    check(heal != null, "heal decode");
    check(heal.serial() == 5L, "heal serial");
    check(heal.deltaHp() == 1234L, "heal delta");
    check(heal.showUi(), "heal show ui");
    check(heal.tailBytes() == 8, "heal tail length");

    check(P12CombatReports.decodeHeal(new byte[12]) == null, "heal truncated");

    verifyFairPlayPositionAndResourceGates();
    verifyCombatActionRouterLocksAuthoritativeHpMp();
    verifyProjectileHitCap();
    verifyBasicToughnessBurstDedup();
    verifyEncounterGeometryRejectsInvalidAndRebirth();
    verifyEncounterGeometryLegitMovementAndTeleport();

    System.out.println("{\"assertions\":" + checks + "}");
  }
}