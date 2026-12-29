import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.combat.SkillCast;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.handler.GameHandler;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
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
    byte[] body = new byte[20];
    put32(body, 0, 1);
    putF32(body, 4, x);
    putF32(body, 8, y);
    putF32(body, 12, z);
    put32(body, 16, ts);
    return body;
  }

  static byte[] rebirthPoseBody(float x, float y, float z) {
    byte[] body = new byte[28];
    put32(body, 0, 1);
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

      // Forged OP_REBIRTH_POS while alive -> rejected, scenePosition unchanged, DISCONTINUITY recorded
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(500f, 0f, 500f)),
          null, null);
      check(session.scenePosition()[0] == 8000f, "alive forged rebirth must not update scenePosition");
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
          "alive forged rebirth records DISCONTINUITY");

      // Legitimate OP_LOCAL_DEAD -> OP_REBIRTH_POS warp resets baseline -> no false positive on subsequent valid sync
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[4]), null, null);
      check(P12CombatReports.stateOf(session).dead, "OP_LOCAL_DEAD sets dead flag");
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(500f, 0f, 500f)),
          null, null);
      check(!P12CombatReports.stateOf(session).dead, "valid rebirth clears dead flag");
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

  private static void verifyRebirthGateFlightPhysicsAndClockJitter() throws Exception {
    Path dir = Files.createTempDirectory("p12-fairplay-sec01-");
    Path dbPath = dir.resolve("sec01.sqlite");
    Session session = new Session("p12-sec01-session", null, Stage.GAME);
    session.characterId(303);
    session.account("sec01_tester");
    session.playerSerial(900);
    session.scenePosition(new float[] {10f, 0f, 10f});
    try (Database db = new Database(dbPath.toString())) {
      // INV-2: Alive actor sending forged OP_REBIRTH_POS is rejected even with enforceReports=false
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(9000f, 0f, 9000f)),
          null, null);
      check(session.scenePosition()[0] == 10f, "INV-2 alive forged rebirth leaves x unchanged");
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
          "INV-2 alive forged rebirth records DISCONTINUITY");

      // Server-authorized rebirth with out-of-bounds or NaN coords is rejected
      P12CombatReports.authorizeRebirth(session);
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(Float.NaN, 0f, 0f)),
          null, null);
      check(session.scenePosition()[0] == 10f, "NaN rebirth rejected");
      check(FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.GEOMETRY, "NaN rebirth records GEOMETRY");

      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(250_000f, 0f, 0f)),
          null, null);
      check(session.scenePosition()[0] == 10f, "out-of-bounds rebirth rejected");
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.GEOMETRY,
          "out-of-bounds rebirth records GEOMETRY");

      // Valid authorized rebirth succeeds and consumes token
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(20f, 0f, 20f)),
          null, null);
      check(session.scenePosition()[0] == 20f, "authorized rebirth updates position");
      check(!P12CombatReports.stateOf(session).rebirthAuthorized, "rebirth authorization consumed");

      // INV-3: Flight detection live via FairPlayReportBridge.checkPosition
      Signal base = FairPlayReportBridge.checkPosition(db, session, new float[] {20f, 0f, 20f}, 1000L);
      check(base == Signal.OK, "INV-3 grounded baseline OK");
      // Normal jump / stairs tolerance
      Signal smallJump = FairPlayReportBridge.checkPosition(db, session, new float[] {25f, 30f, 20f}, 1100L);
      check(smallJump == Signal.OK, "normal vertical jump tolerated");
      // Extreme flight height y=5000 triggers FLIGHT
      Signal flight = FairPlayReportBridge.checkPosition(db, session, new float[] {25f, 5000f, 20f}, 1200L);
      check(flight.kind() == Signal.Kind.FLIGHT, "INV-3 y=5000 triggers FLIGHT");
      // NaN / Infinity blocked with GEOMETRY
      Signal nanSig = FairPlayReportBridge.checkPosition(db, session, new float[] {Float.NaN, 0f, 0f}, 1300L);
      check(nanSig.kind() == Signal.Kind.GEOMETRY, "NaN position triggers GEOMETRY");
      Signal infSig =
          FairPlayReportBridge.checkPosition(db, session, new float[] {Float.POSITIVE_INFINITY, 0f, 0f}, 1350L);
      check(infSig.kind() == Signal.Kind.GEOMETRY, "Infinity position triggers GEOMETRY");

      // Stage physics world refresh: swap combat physics to a world with a wall at x=21
      ServerPhysicsWorld walledWorld =
          new ServerPhysicsWorld(
              true,
              List.of(new SweptColliderCCD.Box(1, new Vec(21.0, -5.0, 15.0), new Vec(22.0, 10.0, 25.0))),
              List.of(),
              false,
              ignored -> {});
      var physicsField = StageCombatState.class.getDeclaredField("physics");
      physicsField.setAccessible(true);
      session.scenePosition(new float[] {20f, 0f, 20f});
      physicsField.set(session.stageRoom().combat(), walledWorld);
      Signal wallHit = FairPlayReportBridge.checkPosition(db, session, new float[] {23f, 0f, 20f}, 1400L);
      check(wallHit.kind() == Signal.Kind.GEOMETRY, "refreshed ServerPhysicsWorld catches wall GEOMETRY");

      // INV-7: Clock jitter tolerance (10ms, 100ms, 150ms out-of-order) + 32-bit wrap + 3000ms rollback
      var validator =
          new MovementConsistencyValidator(
              new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {}),
              new MovementConsistencyValidator.Bounds(
                  new Vec(-1000, -100, -1000), new Vec(1000, 1000, 1000)));
      var auth = new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L);
      check(
          validator.observe(1000L, 5000L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
              == Signal.OK,
          "clock baseline");
      check(
          validator.observe(1050L, 4990L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
              == Signal.OK,
          "INV-7 10ms reorder tolerated");
      check(
          validator.observe(1100L, 4900L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
              == Signal.OK,
          "INV-7 100ms reorder tolerated");
      check(
          validator.observe(1150L, 4850L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
              == Signal.OK,
          "INV-7 150ms reorder tolerated");
      Signal rollback =
          validator.observe(1200L, 2000L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE);
      check(
          rollback.kind() == Signal.Kind.CLOCK && rollback.weight() == 65,
          "malicious 3000ms rollback triggers CLOCK(65)");

      // Unsigned 32-bit wrap-around tolerated
      var wrapValidator =
          new MovementConsistencyValidator(
              new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {}),
              new MovementConsistencyValidator.Bounds(
                  new Vec(-1000, -100, -1000), new Vec(1000, 1000, 1000)));
      check(
          wrapValidator.observe(
                  1000L, 0xFFFFFFF0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
              == Signal.OK,
          "u32 wrap baseline");
      check(
          wrapValidator.observe(
                  1060L, 44L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
              == Signal.OK,
          "u32 wrap-around tolerated");

      // Village movement pre-broadcast gate in GameHandler (0xA8B2, 0x66DC, 0x1379)
      String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      Session townSender = new Session("p12-town-sender", null, Stage.GAME);
      townSender.characterId(401);
      townSender.account("town_sender");
      townSender.playerSerial(910);
      townSender.villageEntry(true);
      townSender.currentStage("TOWN_01");
      townSender.scenePosition(new float[] {0f, 0f, 0f});
      List<Packet> pullbacks = new ArrayList<>();
      try {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
        Packet initPos =
            org.jfzr.net.aoi.VillagePositionStream.encodePositionSync(
                910, new float[] {0f, 0f, 0f}, 1000);
        check(
            GameHandler.checkAndDispatchAoiMovement(db, townSender, initPos, null, (s, pkt) -> pullbacks.add(pkt)),
            "valid 0xA8B2 passes pre-broadcast gate");
        check(pullbacks.isEmpty(), "valid 0xA8B2 emits no pullback");

        // Illegal 0x66DC teleport blocked before broadcast + pullback emitted
        var badAction =
            new org.jfzr.net.aoi.VillagePositionStream.ActionSync(
                910, 1, 0x1234, Map.of(), 9000f, 0f, 0f, (short) 0, (short) 0, (short) 0, (short) 0,
                1050, 0, 0, 0, false);
        Packet badActionPkt =
            org.jfzr.net.aoi.VillagePositionStream.encodeActionSync(910, badAction);
        check(
            !GameHandler.checkAndDispatchAoiMovement(
                db, townSender, badActionPkt, null, (s, pkt) -> pullbacks.add(pkt)),
            "illegal 0x66DC blocked before AOI broadcast");
        check(
            FairPlayReportBridge.lastSignal(townSender).kind() == Signal.Kind.DISCONTINUITY,
            "illegal 0x66DC records DISCONTINUITY");
        check(pullbacks.size() == 1, "illegal 0x66DC emits pullback");

        // Illegal 0x1379 flight blocked before broadcast + pullback emitted
        Packet badDirPkt =
            org.jfzr.net.aoi.VillagePositionStream.encodeDirectionSync(
                910, new float[] {0f, 5000f, 0f}, (short) 0, (short) 0, (short) 0, (short) 0);
        check(
            !GameHandler.checkAndDispatchAoiMovement(
                db, townSender, badDirPkt, null, (s, pkt) -> pullbacks.add(pkt)),
            "illegal 0x1379 flight blocked before AOI broadcast");
        check(
            FairPlayReportBridge.lastSignal(townSender).kind() == Signal.Kind.FLIGHT,
            "illegal 0x1379 flight records FLIGHT");
        check(pullbacks.size() == 2, "illegal 0x1379 emits pullback");
      } finally {
        P12CombatReports.clearState(townSender);
        if (prevEnforce == null) {
          System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
        } else {
          System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
        }
      }
    } finally {
      P12CombatReports.clearState(session);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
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
    verifyRebirthGateFlightPhysicsAndClockJitter();

    System.out.println("{\"assertions\":" + checks + "}");
  }
}