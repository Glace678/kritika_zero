import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.AdminSupport;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.combat.SkillCast;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.handler.GameHandler;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;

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
    return mpBatchBody(new int[] {serial}, new int[] {deltaMp});
  }

  static byte[] mpBatchBody(int[] serials, int[] deltas) {
    byte[] body = new byte[8 + serials.length * 8];
    put32(body, 0, 1);
    put32(body, 4, serials.length);
    for (int i = 0; i < serials.length; i++) {
      put32(body, 8 + i * 8, serials[i]);
      put32(body, 12 + i * 8, deltas[i]);
    }
    return body;
  }

  static byte[] nativeUseSkillBody(int opcode, int skillHash) {
    byte[] body = new byte[18 + 3];
    put32(body, 0, skillHash);
    int total = org.jfzr.protocol.FrameCodec.HEADER_LEN + body.length;
    int stream = org.jfzr.protocol.FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF,
      stream & 0xFF, (stream >>> 8) & 0xFF,
      opcode & 0xFF, (opcode >>> 8) & 0xFF
    };
    for (int b : header) {
      crc = crc16Step(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crc16Step(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crc16Step(int value, int input) {
    int tableVal = ((value >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      tableVal = ((tableVal << 1) ^ ((tableVal & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((value << 8) & 0xFFFF) ^ tableVal;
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
      P12CombatReports.authorizeRebirth(session);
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

  private static byte[] projectileHitBodyWithEntries(int attackerSerial, int[] targetSerials) {
    byte[] body = projectileHitBody(targetSerials.length, targetSerials.length);
    for (int i = 0; i < targetSerials.length; i++) {
      int hitOffset = 8 + i * 109;
      body[hitOffset] = (byte) (i + 1);
      put32(body, hitOffset + 8, targetSerials[i]);
      put32(body, hitOffset + 12, attackerSerial);
    }
    body[body.length - 3] = 0x11;
    body[body.length - 2] = 0x22;
    body[body.length - 1] = 0x33;
    return body;
  }

  private static void verifyProjectileHitDedupAndRateLimit() {
    int[] dupTargets = new int[CombatActionRouter.MAX_HITS_PER_PACKET];
    for (int i = 0; i < dupTargets.length; i++) {
      dupTargets[i] = 2001;
    }
    byte[] dup32 = projectileHitBodyWithEntries(1001, dupTargets);
    byte[] deduped = CombatActionRouter.capProjectileHitBody(dup32);
    check(deduped != dup32, "32 duplicate same-target hits repacked");
    check(StageCombatState.readU32Static(deduped, 0) == 960267203, "dedup preserves magic");
    check(StageCombatState.readU32Static(deduped, 4) == 1, "32 duplicate hits compressed to 1");
    check(deduped.length == 8 + 109 + 3, "deduped single-hit length is 120");
    check(StageCombatState.readU32Static(deduped, 8 + 8) == 2001, "dedup preserves targetSerial");
    check(StageCombatState.readU32Static(deduped, 8 + 12) == 1001, "dedup preserves attackerSerial");
    check(deduped[8] == 1, "dedup keeps first occurrence entry");
    check(
        deduped[117] == 0x11 && deduped[118] == 0x22 && deduped[119] == 0x33,
        "dedup preserves 3-byte tail");

    int[] aoeTargets = new int[16];
    for (int i = 0; i < aoeTargets.length; i++) {
      aoeTargets[i] = 2001 + i;
    }
    byte[] aoe16 = projectileHitBodyWithEntries(1001, aoeTargets);
    check(
        CombatActionRouter.capProjectileHitBody(aoe16) == aoe16,
        "16 distinct-target AOE hits pass through unchanged");

    Session sessionA = new Session("p12-rate-a", null, Stage.GAME);
    Session sessionB = new Session("p12-rate-b", null, Stage.GAME);
    byte[] hit2001 = projectileHitBodyWithEntries(1001, new int[] {2001});
    byte[] hit2002 = projectileHitBodyWithEntries(1001, new int[] {2002});
    byte[] mixed = projectileHitBodyWithEntries(1001, new int[] {2001, 2003});
    long t0 = 1_000_000_000L;
    long withinWindow = t0 + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS - 1L;
    long afterWindow = t0 + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS;

    check(
        CombatActionRouter.filterProjectileHitRate(sessionA, hit2001, t0) == hit2001,
        "first hit on target passes rate guard unchanged");
    byte[] throttled = CombatActionRouter.filterProjectileHitRate(sessionA, hit2001, withinWindow);
    check(StageCombatState.readU32Static(throttled, 4) == 0, "in-window replay filtered to 0 hits");
    check(throttled.length == 11, "all-filtered payload shrinks to header + tail");
    check(
        CombatActionRouter.filterProjectileHitRate(sessionA, hit2002, withinWindow) == hit2002,
        "distinct target in same window passes rate guard");

    byte[] partial = CombatActionRouter.filterProjectileHitRate(sessionA, mixed, withinWindow);
    check(StageCombatState.readU32Static(partial, 4) == 1, "mixed packet keeps unthrottled target");
    check(partial.length == 120, "mixed packet repacks to 120 bytes");
    check(StageCombatState.readU32Static(partial, 8 + 8) == 2003, "mixed packet retains target 2003");

    check(
        CombatActionRouter.filterProjectileHitRate(sessionA, hit2001, afterWindow) == hit2001,
        "after window expires same target passes rate guard");
    check(
        CombatActionRouter.filterProjectileHitRate(sessionB, hit2001, withinWindow) == hit2001,
        "independent session unaffected by sessionA rate window");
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

  private static EmbeddedChannel channelWithRemoteIp(String ip, int port) throws Exception {
    SocketAddress peer = new InetSocketAddress(InetAddress.getByName(ip), port);
    return new EmbeddedChannel() {
      @Override
      protected SocketAddress remoteAddress0() {
        return peer;
      }
    };
  }

  private static void verifyCrossSessionRiskPersistenceAndRemoteIp() throws Exception {
    Path dir = Files.createTempDirectory("p12-fairplay-cross-session-");
    Path dbPath = dir.resolve("cross-session.sqlite");
    String prevFairplayEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    String prevReportEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    EmbeddedChannel ch1 = channelWithRemoteIp("203.0.113.41", 41001);
    EmbeddedChannel ch2 = channelWithRemoteIp("203.0.113.42", 41002);
    EmbeddedChannel ch3 = channelWithRemoteIp("203.0.113.43", 41003);
    Session s1 = new Session("p12-cross-s1", ch1, Stage.GAME);
    Session s2 = new Session("p12-cross-s2", ch2, Stage.GAME);
    Session s3 = new Session("p12-cross-s3", ch3, Stage.GAME);
    Session noChannel = new Session("p12-no-ch", null, Stage.GAME);
    s1.account("cross_cheater");
    s1.characterId(301);
    s2.account("  CROSS_CHEATER ");
    s2.characterId(302);
    s3.account("cross_bridge_proj");
    s3.characterId(401);
    try (Database db = new Database(dbPath.toString())) {
      System.setProperty("jfzr.p9.fairplayEnforce", "true");
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");

      // 1. Remote IP extraction normalization & fallback
      check("".equals(FairPlayReportBridge.extractRemoteIp(null)), "null session yields empty IP");
      check("".equals(FairPlayReportBridge.extractRemoteIp(noChannel)), "null channel yields empty IP");
      check(
          "203.0.113.42".equals(FairPlayReportBridge.extractRemoteIp(s2)),
          "resolved InetSocketAddress yields normalized remote IP");

      // 2. Two COOLDOWN(60) alerts across clearState + reconnect/character switch -> AUTO_SUSPEND
      check(
          FairPlayReportBridge.checkSkillCast(db, s1, 0x2001, 5000L, 10L).allowedEvent(),
          "cross-session first cast baseline ok");
      Signal firstCd = FairPlayReportBridge.checkSkillCast(db, s1, 0x2001, 5000L, 10L);
      check(firstCd.kind() == Signal.Kind.COOLDOWN, "first rapid recast triggers COOLDOWN(60)");
      check(FairPlayRiskRegistry.size(db) >= 1, "FairPlayRiskRegistry records account after first alert");
      check(
          FairPlayBanStore.activeBan(db, "cross_cheater", 301, "") == null,
          "single COOLDOWN(60) does not ban yet");
      check(!s1.isRevoked(), "session1 not revoked after single COOLDOWN(60)");

      // Simulate character switch / disconnect clearing session transient state
      P12CombatReports.clearState(s1);
      check(FairPlayReportBridge.lastSignal(s1) == Signal.OK, "clearState clears transient session state");
      check(FairPlayRiskRegistry.size(db) >= 1, "clearState preserves FairPlayRiskRegistry entry");

      // Second session / character triggers second COOLDOWN(60) -> cumulative >= 100 -> AUTO_SUSPEND
      check(
          FairPlayReportBridge.checkSkillCast(db, s2, 0x2002, 5000L, 10L).allowedEvent(),
          "session2 first cast baseline ok");
      Signal secondCd = FairPlayReportBridge.checkSkillCast(db, s2, 0x2002, 5000L, 10L);
      check(secondCd.kind() == Signal.Kind.COOLDOWN, "session2 rapid recast triggers COOLDOWN(60)");
      Map<String, Object> ban = FairPlayBanStore.activeBan(db, "cross_cheater", 302, "");
      check(ban != null, "cross-session two COOLDOWN(60) alerts persist active ban");
      check(s2.isRevoked(), "banned session2 is revoked");
      check(!ch2.isOpen(), "banned session2 channel is closed");
      try (var conn = db.open()) {
        long evidenceRows = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_evidence");
        long banRows = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans WHERE active=1");
        check(evidenceRows >= 2, "p9_fairplay_evidence persisted both alerts");
        check(banRows >= 1, "p9_fairplay_bans persisted AUTO_SUSPEND row");
      }

      // 3. Cross-link accumulation: FairPlayReportBridge(60) + StageProjectileContact(50) -> AUTO_SUSPEND(110)
      check(
          FairPlayReportBridge.checkSkillCast(db, s3, 0x3001, 5000L, 10L).allowedEvent(),
          "cross-link bridge first cast ok");
      Signal bridgeAlert = FairPlayReportBridge.checkSkillCast(db, s3, 0x3001, 5000L, 10L);
      check(bridgeAlert.kind() == Signal.Kind.COOLDOWN, "cross-link bridge triggers COOLDOWN(60)");
      check(
          FairPlayBanStore.activeBan(db, "cross_bridge_proj", 401, "") == null,
          "cross-link not banned after bridge 60");

      StageCombatState room = new StageCombatState();
      Field combatDbField = StageCombatState.class.getDeclaredField("combatDb");
      combatDbField.setAccessible(true);
      combatDbField.set(room, db);
      Method recordViolation =
          Class.forName("org.jfzr.protocol.StageProjectileContact")
              .getDeclaredMethod(
                  "recordIntegrityViolation", StageCombatState.class, Session.class, Signal.class);
      recordViolation.setAccessible(true);
      recordViolation.invoke(null, room, s3, new Signal(Signal.Kind.RANGE, 50, 9000, 4000, false));

      Map<String, Object> crossBan = FairPlayBanStore.activeBan(db, "cross_bridge_proj", 401, "");
      check(crossBan != null, "FairPlayReportBridge(60) + StageProjectileContact(50) triggers AUTO_SUSPEND");
      check(
          String.valueOf(crossBan.get("reason")).contains("RANGE"),
          "cross-link ban reason reflects StageProjectileContact RANGE signal");
      check(
          ((Number) crossBan.get("expires_at")).longValue() == 0L,
          "cross-link score ~110 triggers permanent AUTO_SUSPEND (expires_at=0)");
      check(s3.isRevoked() && !ch3.isOpen(), "cross-link banned session3 revoked and closed");
    } finally {
      P12CombatReports.clearState(s1);
      P12CombatReports.clearState(s2);
      P12CombatReports.clearState(s3);
      ch1.close();
      ch2.close();
      ch3.close();
      if (prevFairplayEnforce == null) {
        System.clearProperty("jfzr.p9.fairplayEnforce");
      } else {
        System.setProperty("jfzr.p9.fairplayEnforce", prevFairplayEnforce);
      }
      if (prevReportEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevReportEnforce);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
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

  private static void verifyTelemetryBudgetAndEconomyProtocolHooks() throws Exception {
    // 1. ObservationStream duplicate/zero-delta/reversed frames must not consume HORIZON budget
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("warrior");
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
      trainer.add(new SplitCalibration.Reading(u * 10.0, 0.05 + u, u * 500.0, u * 100.0));
    }
    SplitCalibration calibration = trainer.freeze();
    MotionFilter.Dynamics dynamics = new MotionFilter.Dynamics(32.0, 0.002, 1.0);
    ObservationStream stream =
        new ObservationStream(calibration, dynamics, Vec.ZERO, Vec.ZERO, 0L);

    MotionFilter.Frame first =
        new MotionFilter.Frame(1L, 16_666_667L, 176_666_667L, 20.0, Vec.ZERO, Vec.ZERO);
    ObservationStream.Window window = new ObservationStream.Window(0.05, 100.0, 10.0);
    check(stream.add(first, window).isPresent(), "first valid telemetry frame accepted");
    check(stream.monitor().observations() == 1, "first frame sets observations=1");

    for (int i = 0; i < 100; i++) {
      check(stream.add(first, window).isEmpty(), "duplicate frame rejected by filter");
    }
    check(
        stream.monitor().observations() == 1,
        "100 duplicate sequence frames must not increment observations");
    check(stream.droppedFrames() == 100L, "100 duplicate frames counted in droppedFrames");

    // Zero interval & reversed timestamp frames must also not increment observations
    MotionFilter.Frame zeroDelta =
        new MotionFilter.Frame(2L, 16_666_667L, 180_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
    MotionFilter.Frame reversedTime =
        new MotionFilter.Frame(3L, 10_000_000L, 185_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
    check(stream.add(zeroDelta, window).isEmpty(), "zero-delta frame ignored");
    check(stream.add(reversedTime, window).isEmpty(), "reversed-time frame ignored");
    check(stream.monitor().observations() == 1, "observations stays 1 after invalid frames");
    check(stream.droppedFrames() == 102L, "droppedFrames tracks all ignored frames");

    // 2. MotionFilter constructor rejects null, NaN, Infinity, and extreme initial velocity
    boolean nullOriginRejected = false;
    try {
      new MotionFilter(dynamics, null, Vec.ZERO, 0L);
    } catch (IllegalArgumentException expected) {
      nullOriginRejected = true;
    }
    check(nullOriginRejected, "MotionFilter null origin throws IllegalArgumentException");

    boolean nullVelRejected = false;
    try {
      new MotionFilter(dynamics, Vec.ZERO, null, 0L);
    } catch (IllegalArgumentException expected) {
      nullVelRejected = true;
    }
    check(nullVelRejected, "MotionFilter null velocity throws IllegalArgumentException");

    boolean nanRejected = false;
    try {
      new MotionFilter(dynamics, new Vec(Double.NaN, 0, 0), Vec.ZERO, 0L);
    } catch (IllegalArgumentException expected) {
      nanRejected = true;
    }
    check(nanRejected, "MotionFilter NaN origin throws IllegalArgumentException");

    boolean overspeedRejected = false;
    try {
      new MotionFilter(dynamics, Vec.ZERO, new Vec(1e7, 0, 0), 0L);
    } catch (IllegalArgumentException expected) {
      overspeedRejected = true;
    }
    check(overspeedRejected, "MotionFilter extreme initial velocity throws IllegalArgumentException");

    // 3. FairPlayReportBridge economy/protocol/telemetry read-only hooks
    Path dir = Files.createTempDirectory("p12-fairplay-econ-");
    Path dbPath = dir.resolve("econ-hooks.sqlite");
    Session session = new Session("p12-econ-session", null, null);
    session.characterId(303);
    session.account("econ_tester");
    try (Database db = new Database(dbPath.toString())) {
      FairPlayReportBridge.clear(session);
      try (var conn = db.open();
          var st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "character_id INTEGER NOT NULL, "
                + "item_serial INTEGER NOT NULL, "
                + "item_serial_hi INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) "
                + "VALUES (303, 424242, 7), (303, 424242, 7)");
      }

      // Protocol spam -> RATE signal in FairPlayRiskRegistry + SessionObservations
      Signal spamSignal = Signal.OK;
      for (int i = 1; i <= 85; i++) {
        spamSignal =
            FairPlayReportBridge.checkProtocolMessage(
                db,
                session,
                1000L,
                i,
                EconomyAndProtocolValidator.Scene.TOWN,
                EconomyAndProtocolValidator.Scene.ANY,
                12L,
                480L);
      }
      check(spamSignal.kind() == Signal.Kind.RATE, "protocol flood triggers RATE signal");
      check(hasCategory(db, Signal.Kind.RATE), "RATE signal recorded in SessionObservations");
      check(FairPlayRiskRegistry.size(db) >= 1, "RATE signal routed into FairPlayRiskRegistry");

      // Inventory duplicate OID -> DUPLICATE_OID signal, read-only (2 rows preserved)
      var collisions = FairPlayReportBridge.auditInventorySnapshot(db, session);
      check(collisions.size() == 1, "auditInventorySnapshot detects 1 duplicate OID collision");
      check(
          collisions.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID,
          "duplicate OID produces DUPLICATE_OID signal");
      check(
          hasCategory(db, Signal.Kind.DUPLICATE_OID),
          "DUPLICATE_OID recorded in SessionObservations");
      try (var conn = db.open();
          var st = conn.createStatement();
          var rs = st.executeQuery("SELECT COUNT(*) FROM character_inventory")) {
        check(rs.next() && rs.getInt(1) == 2, "inventory audit is strictly read-only");
      }

      // Currency mismatch -> CURRENCY signal
      Signal badCurrency =
          FairPlayReportBridge.auditCurrencyDelta(
              db, session, 2000L, EconomyAndProtocolValidator.Source.SHOP, 100L, 50L, 999L);
      check(badCurrency.kind() == Signal.Kind.CURRENCY, "currency mismatch triggers CURRENCY");

      // Telemetry sampling + reviewActiveTelemetry bridge
      var sample = FairPlayReportBridge.recordTelemetrySample(session, first, window);
      check(sample.isPresent(), "bridge telemetry sample accepted");
      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(report.streams() >= 1, "reviewActiveTelemetry covers active sampled stream");
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static byte[] projectileHitEntriesBody(int[][] targetAttackerPairs) {
    byte[] body = projectileHitBody(targetAttackerPairs.length, targetAttackerPairs.length);
    for (int i = 0; i < targetAttackerPairs.length; i++) {
      int hitOffset = 8 + i * 109;
      put32(body, hitOffset + 8, targetAttackerPairs[i][0]);
      put32(body, hitOffset + 12, targetAttackerPairs[i][1]);
    }
    return body;
  }

  private static void verifyProjectileHitDropAudit() {
    int playerSerial = 702;
    int monsterSerial = 9101;
    Session session = new Session("p12-hit-drop-audit", null, Stage.GAME);
    session.characterId(303);
    session.playerSerial(playerSerial);

    byte[] badMagic = new byte[64];
    put32(badMagic, 0, 0x12345678);
    put32(badMagic, 4, 1);
    check(CombatActionRouter.parseProjectileHitCounts(null, playerSerial).fromPlayer() == 0,
        "null 0xA6B8 parses to zero");
    check(CombatActionRouter.parseProjectileHitCounts(new byte[8], playerSerial).toPlayer() == 0,
        "short 0xA6B8 parses to zero");
    check(CombatActionRouter.parseProjectileHitCounts(badMagic, playerSerial).fromPlayer() == 0,
        "bad magic 0xA6B8 parses to zero");

    byte[] fromPlayerOnly = projectileHitEntriesBody(new int[][] {{monsterSerial, playerSerial}});
    byte[] toPlayerOnly = projectileHitEntriesBody(new int[][] {{playerSerial, monsterSerial}});
    byte[] selfHit = projectileHitEntriesBody(new int[][] {{playerSerial, playerSerial}});
    var fromCounts = CombatActionRouter.parseProjectileHitCounts(fromPlayerOnly, playerSerial);
    var toCounts = CombatActionRouter.parseProjectileHitCounts(toPlayerOnly, playerSerial);
    var selfCounts = CombatActionRouter.parseProjectileHitCounts(selfHit, playerSerial);
    check(fromCounts.fromPlayer() == 1 && fromCounts.toPlayer() == 0, "parses outgoing player hit");
    check(toCounts.fromPlayer() == 0 && toCounts.toPlayer() == 1, "parses incoming monster hit");
    check(selfCounts.fromPlayer() == 0 && selfCounts.toPlayer() == 0, "ignores self-hit entry");

    try (MonsterAiScheduler scheduler = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(playerSerial, 80.0, 0.0, true), null, null)) {
      scheduler.register(new MonsterAiBrain(monsterSerial, MonsterAiBrain.Tier.ELITE, 0, 0, 5000, 0));

      long nowMs = 0L;
      while (scheduler.attackWindowSnapshot(playerSerial).hitWindowCount() < 3L && nowMs < 20_000L) {
        nowMs += 100L;
        scheduler.tickOnce(nowMs);
      }
      var belowThreshold = CombatActionRouter.auditProjectileHit(
          session, fromPlayerOnly, MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial));
      check(belowThreshold.alertCount() == 0L, "below window threshold does not alert");

      while (nowMs < 40_000L) {
        nowMs += 100L;
        scheduler.tickOnce(nowMs);
        var snap = scheduler.attackWindowSnapshot(playerSerial);
        if (snap.hitWindowCount() >= CombatActionRouter.HIT_DROP_MIN_ATTACK_WINDOWS
            && snap.lastWindowMs() - snap.firstWindowMs()
                >= CombatActionRouter.HIT_DROP_MIN_WINDOW_SPAN_MS) {
          break;
        }
      }
      var triggered = CombatActionRouter.auditProjectileHit(
          session, fromPlayerOnly, MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial));
      check(triggered.alertCount() == 1L
          && triggered.reportedToPlayer() == 0L
          && triggered.unreportedAttackWindows() >= CombatActionRouter.HIT_DROP_MIN_ATTACK_WINDOWS,
          "sustained zero-incoming-hit session triggers drop audit alert");

      // Immediate second outgoing report is throttled by alert cooldown
      var throttled = CombatActionRouter.auditProjectileHit(
          session, fromPlayerOnly, MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial));
      check(throttled.alertCount() == 1L, "alert cooldown throttles immediate duplicate warning");

      // Advance past alert cooldown with additional close-range attack windows -> second alert
      long alertAtMs = MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial).lastWindowMs();
      while (nowMs < 80_000L) {
        nowMs += 100L;
        scheduler.tickOnce(nowMs);
        var snap = scheduler.attackWindowSnapshot(playerSerial);
        if (snap.lastWindowMs() - alertAtMs >= CombatActionRouter.HIT_DROP_ALERT_COOLDOWN_MS) {
          break;
        }
      }
      var afterCooldown = CombatActionRouter.auditProjectileHit(
          session, fromPlayerOnly, MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial));
      check(afterCooldown.alertCount() == 2L, "alert fires again after cooldown elapses");

      // Legitimate incoming hit resets unreported baseline and suppresses false positives
      var afterIncoming = CombatActionRouter.auditProjectileHit(
          session, toPlayerOnly, MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial));
      check(afterIncoming.reportedToPlayer() == 1L
          && afterIncoming.unreportedAttackWindows() == 0L
          && afterIncoming.alertCount() == 2L,
          "incoming toPlayer hit resets unreported attack window baseline");

      var postResetOutgoing = CombatActionRouter.auditProjectileHit(
          session, fromPlayerOnly, MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial));
      check(postResetOutgoing.alertCount() == 2L
          && postResetOutgoing.unreportedAttackWindows() == 0L,
          "outgoing hit after incoming reset does not falsely alert");
    } finally {
      CombatActionRouter.clearHitDropAudit(session);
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
    verifyCrossSessionRiskPersistenceAndRemoteIp();
    verifyCombatActionRouterLocksAuthoritativeHpMp();
    verifySkillResetCooldownPreserved();
    verifyMpBatchMultiEntryAndMalformedBounds();
    verifyCombatActionRouterPreCastGate();
    verifyProjectileHitCap();
    verifyProjectileHitDedupAndRateLimit();
    verifyBasicToughnessBurstDedup();
    verifyEncounterGeometryRejectsInvalidAndRebirth();
    verifyEncounterGeometryLegitMovementAndTeleport();
    verifyRebirthGateFlightPhysicsAndClockJitter();
    verifyTelemetryBudgetAndEconomyProtocolHooks();
    verifyProjectileHitDropAudit();
    verifyLethalBreakEmitsToughnessBeforeRemove();
    verifyTransientBreakThenRecoveryPreservesOrder();
    verifyCombatFeedbackSyncScheduleIsolatesRuntimeException();
    verifyStageWaveRepliesResetAndDeterministicOrder();

    System.out.println("{\"assertions\":" + checks + "}");
  }

  private static void verifySkillResetCooldownPreserved() throws Exception {
    CombatConsistencyValidator validator = new CombatConsistencyValidator(100L);
    check(validator.cast(0x5001, 1_000L, 60_000L, 100L).allowedEvent(), "direct cast consumes energy");
    check(validator.energy() == 0L, "energy drained to zero");
    validator.replenishEnergy(1_000L);
    check(validator.energy() == 1_000L, "replenishEnergy restores energy");
    Signal directCd = validator.cast(0x5001, 2_000L, 60_000L, 10L);
    check(
        directCd.kind() == Signal.Kind.COOLDOWN && directCd.weight() == 60,
        "direct replenishEnergy preserves 60s skill cooldown");

    Path dir = Files.createTempDirectory("p12-inv4-cd-");
    Path dbPath = dir.resolve("cd.sqlite");
    Session session = new Session("p12-inv4-cd-session", null, Stage.GAME);
    session.characterId(303);
    session.account("inv4_cd_tester");
    session.playerSerial(702);
    try (Database db = new Database(dbPath.toString())) {
      Signal first = FairPlayReportBridge.checkSkillCast(db, session, 0x5001, 60_000L, 10L);
      check(first.allowedEvent(), "initial 60s CD skill cast allowed");
      Signal drain =
          FairPlayReportBridge.checkSkillCast(db, session, 0x5002, 0L, 1_000_000_000L);
      check(drain.allowedEvent(), "high-cost cast triggers replenish without error");
      Signal refill = FairPlayReportBridge.checkSkillCast(db, session, 0x5003, 0L, 10L);
      check(refill.allowedEvent(), "post-drain cast triggers replenishEnergy");
      Signal replay = FairPlayReportBridge.checkSkillCast(db, session, 0x5001, 60_000L, 10L);
      check(
          replay.kind() == Signal.Kind.COOLDOWN && replay.weight() == 60,
          "60s CD skill replay after energy replenish still returns COOLDOWN(60)");
      check(hasCategory(db, Signal.Kind.COOLDOWN), "COOLDOWN recorded after replenish");
    } finally {
      FairPlayReportBridge.clear(session);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyMpBatchMultiEntryAndMalformedBounds() throws Exception {
    Path dir = Files.createTempDirectory("p12-inv4-mp-");
    Path dbPath = dir.resolve("mp.sqlite");
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    Session session = new Session("p12-inv4-mp-session", null, Stage.GAME);
    session.characterId(304);
    session.account("inv4_mp_tester");
    session.playerSerial(703);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(500.0);
    session.combatPlayerMp(100.0);
    try (Database db = new Database(dbPath.toString())) {
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");

      // count=2 with valid entry #1 (+1) and spoofed entry #2 (+9999)
      byte[] batch2 = mpBatchBody(new int[] {703, 703}, new int[] {1, 9999});
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, batch2), null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.RESOURCE,
          "count=2 second entry +9999 triggers RESOURCE");
      check(session.combatPlayerMp() == 100.0, "count=2 spoofed batch leaves MP unchanged");
      check(hasCategory(db, Signal.Kind.RESOURCE), "count=2 RESOURCE recorded");

      // count=3 with anomalous middle entry (+1, +9999, +1)
      byte[] batch3Bad = mpBatchBody(new int[] {703, 703, 703}, new int[] {1, 9999, 1});
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, batch3Bad), null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.RESOURCE,
          "count=3 middle anomaly triggers RESOURCE");
      check(session.combatPlayerMp() == 100.0, "count=3 anomalous batch rejected atomically");

      // count=3 all valid entries (+20, +30, +50) -> +100 MP
      byte[] batch3Ok = mpBatchBody(new int[] {703, 703, 703}, new int[] {20, 30, 50});
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, batch3Ok), null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "count=3 valid batch ok");
      check(session.combatPlayerMp() == 200.0, "count=3 valid batch applies all entries");

      int countBeforeMalformed = P12CombatReports.stateOf(session).mpBatchCount;

      // Malformed count=100000 -> safely rejected without exception or state corruption
      byte[] hugeCount = new byte[16];
      put32(hugeCount, 0, 1);
      put32(hugeCount, 4, 100_000);
      put32(hugeCount, 8, 703);
      put32(hugeCount, 12, 9999);
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, hugeCount), null, null);
      check(session.combatPlayerMp() == 200.0, "count=100000 malformed batch rejected");
      check(
          P12CombatReports.stateOf(session).mpBatchCount == countBeforeMalformed,
          "count=100000 does not inflate mpBatchCount");

      // Malformed negative/unsigned-max count and truncated count > remaining bytes
      byte[] negCount = new byte[16];
      put32(negCount, 0, 1);
      put32(negCount, 4, -1);
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, negCount), null, null);
      byte[] truncated = new byte[16];
      put32(truncated, 0, 1);
      put32(truncated, 4, 3);
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, truncated), null, null);
      check(session.combatPlayerMp() == 200.0, "negative and truncated batches rejected safely");
    } finally {
      P12CombatReports.clearState(session);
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
  private static void verifyCombatActionRouterPreCastGate() throws Exception {
    Path dir = Files.createTempDirectory("p12-inv4-cast-gate-");
    Path dbPath = dir.resolve("cast.sqlite");
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    Session session = new Session("p12-inv4-cast-gate", null, Stage.GAME);
    session.characterId(305);
    session.account("inv4_cast_tester");
    session.playerSerial(704);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(500.0);
    session.combatPlayerMp(300.0);
    try (Database db = new Database(dbPath.toString())) {
      int skillHash = 0x6001;
      Signal prime = FairPlayReportBridge.checkSkillCast(db, session, skillHash, 60_000L, 20L);
      check(prime.allowedEvent(), "primed skill cast allowed");

      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
      Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
      buildRoutes.setAccessible(true);
      UnifiedOpcodeDispatcher<GameHandler> routes =
          (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);
      var castTarget = routes.resolve(43422, false, false);
      check(castTarget != null && "combat.cast".equals(castTarget.name()), "OP_USE_SKILL routes to combat.cast");

      Packet castPacket = new Packet(43422, nativeUseSkillBody(43422, skillHash));
      // Passing null GameHandler proves pre-gate returns BEFORE touching useSkill or 8730 mana sync.
      castTarget.action().run(null, session, castPacket);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.COOLDOWN,
          "enforced combat.cast pre-gate flags COOLDOWN");
      check(session.combatPlayerMp() == 300.0, "enforced combat.cast pre-gate does not debit MP");
    } finally {
      FairPlayReportBridge.clear(session);
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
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

  private static void configureFixtureToughnessTarget(
      ToughnessEngine engine, int serial, double maxGauge, Map<String, String> fields, long now)
      throws Exception {
    Field policyField = ToughnessEngine.class.getDeclaredField("policy");
    policyField.setAccessible(true);
    policyField.set(
        engine,
        new ToughnessEngine.Policy(true, 1.25, 0.25, 0.35, 0.5, 5_000_000_000L, 0L));
    Method addMethod =
        ToughnessEngine.class.getDeclaredMethod(
            "add", int.class, double.class, boolean.class, Map.class, long.class);
    addMethod.setAccessible(true);
    addMethod.invoke(engine, serial, maxGauge, false, fields, now);
  }

  private static void setFixtureMonsterHp(StageCombatState room, int serial, double hp)
      throws Exception {
    synchronized (room) {
      Field monsterHealthField = StageCombatState.class.getDeclaredField("monsterHealth");
      monsterHealthField.setAccessible(true);
      Object monsterHealth = monsterHealthField.get(room);
      Method setMax =
          monsterHealth.getClass().getDeclaredMethod("setMaximum", int.class, double.class);
      setMax.setAccessible(true);
      setMax.invoke(monsterHealth, serial, hp);
      Method setRem =
          monsterHealth.getClass().getDeclaredMethod("setRemaining", int.class, double.class);
      setRem.setAccessible(true);
      setRem.invoke(monsterHealth, serial, hp);
    }
  }

  private static boolean invokeFinishProjectileContact(
      StageCombatState room,
      Session session,
      java.util.function.BiConsumer<Integer, byte[]> sendPacket,
      int targetSerial,
      int attackerSerial,
      boolean fromPlayer,
      int npcSerial,
      SkillCast.Contact skill,
      boolean back,
      long now,
      double damage)
      throws Exception {
    Class<?> contactClass = Class.forName("org.jfzr.protocol.StageProjectileContact");
    Method finish =
        contactClass.getDeclaredMethod(
            "finishProjectileContact",
            StageCombatState.class,
            Session.class,
            java.util.function.BiConsumer.class,
            int.class,
            int.class,
            boolean.class,
            int.class,
            SkillCast.Contact.class,
            boolean.class,
            long.class,
            double.class);
    finish.setAccessible(true);
    synchronized (room) {
      return (boolean)
          finish.invoke(
              null,
              room,
              session,
              sendPacket,
              targetSerial,
              attackerSerial,
              fromPlayer,
              npcSerial,
              skill,
              back,
              now,
              damage);
    }
  }

  private static Object findStatusEntry(Map<String, Object> decoded, String keyName) {
    long targetKey = Integer.toUnsignedLong(org.jfzr.protocol.ItemHash.of(keyName));
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> bundle = (List<Map<String, Object>>) decoded.get("StatusBundle");
    for (Map<String, Object> entry : bundle) {
      if (Long.valueOf(targetKey).equals(entry.get("Key"))) {
        return entry.get("Value");
      }
    }
    return null;
  }

  private static void verifyLethalBreakEmitsToughnessBeforeRemove() throws Exception {
    StageCombatState room = new StageCombatState();
    Session session = new Session("p12-lethal-break", null, Stage.GAME);
    session.playerSerial(100);
    int npcSerial = 7001;
    long now = 1_000_000_000L;
    setFixtureMonsterHp(room, npcSerial, 500.0);
    configureFixtureToughnessTarget(
        room.toughness(), npcSerial, 100.0, Map.of("TG_Off_ResetTime", "5", "TG_UnhitableTime", "0"), now);
    room.toughness().drain(now);

    List<Packet> sent = new ArrayList<>();
    boolean applied =
        invokeFinishProjectileContact(
            room,
            session,
            (opcode, body) -> sent.add(new Packet(opcode, body)),
            npcSerial,
            100,
            true,
            npcSerial,
            null,
            false,
            now + 10_000_000L,
            500.0);
    check(applied, "lethal toughness break contact applied");
    check(sent.size() >= 3, "lethal break emits 0x221A, 0x6AAD, and 0xE776");
    check(sent.get(0).opcode() == 8730, "first packet is 0x221A gauge before HP/remove");
    check(sent.get(1).opcode() == 27309, "second packet is 0x6AAD status flags before HP/remove");
    check(sent.get(2).opcode() == 59254, "third packet is 0xE776 ChangeHpResult");

    var gaugeDecoded = org.jfzr.protocol.NativeStructuredCodec.decode(8730, sent.get(0).body()).values();
    check(Long.valueOf(npcSerial).equals(gaugeDecoded.get("ActorSerial")), "0x221A actor serial matches");
    check(
        Double.valueOf(0.0).equals(findStatusEntry(gaugeDecoded, "CurrentToughnessGauge")),
        "0x221A current toughness gauge is 0 on lethal break");

    var flagDecoded = org.jfzr.protocol.NativeStructuredCodec.decode(27309, sent.get(1).body()).values();
    check(Long.valueOf(npcSerial).equals(flagDecoded.get("ActorSerial")), "0x6AAD actor serial matches");
    check(
        "true".equals(findStatusEntry(flagDecoded, "AiAttackedBySuperArmorCrash")),
        "0x6AAD AiAttackedBySuperArmorCrash=true on lethal break");
    check(
        "false".equals(findStatusEntry(flagDecoded, "SuperArmor")),
        "0x6AAD SuperArmor=false on lethal break");
    check(
        room.toughness().snapshot(npcSerial, now + 10_000_000L) == null,
        "toughness target removed after emitting lethal break frames");
  }

  private static void verifyTransientBreakThenRecoveryPreservesOrder() throws Exception {
    StageCombatState room = new StageCombatState();
    Session session = new Session("p12-transient-break", null, Stage.GAME);
    session.playerSerial(101);
    int npcSerial = 7002;
    long now = 2_000_000_000L;
    setFixtureMonsterHp(room, npcSerial, 10_000.0);
    configureFixtureToughnessTarget(
        room.toughness(),
        npcSerial,
        100.0,
        Map.of("TG_Off_ResetTime", "0.01", "TG_UnhitableTime", "0"),
        now);
    room.toughness().drain(now);

    List<Packet> timeline = new ArrayList<>();
    boolean applied =
        invokeFinishProjectileContact(
            room,
            session,
            (opcode, body) -> timeline.add(new Packet(opcode, body)),
            npcSerial,
            101,
            true,
            npcSerial,
            null,
            false,
            now + 1_000_000L,
            500.0);
    check(applied, "non-lethal break hit applied");

    long afterRecovery = now + 30_000_000L;
    for (var snap : room.toughness().drain(afterRecovery)) {
      timeline.addAll(org.jfzr.combat.CombatFeedbackSync.frames(snap));
    }

    List<String> crashSequence = new ArrayList<>();
    for (Packet pkt : timeline) {
      if (pkt.opcode() == 27309) {
        var decoded = org.jfzr.protocol.NativeStructuredCodec.decode(27309, pkt.body()).values();
        crashSequence.add(String.valueOf(findStatusEntry(decoded, "AiAttackedBySuperArmorCrash")));
      }
    }
    check(crashSequence.size() == 2, "transient break + recovery emits two 0x6AAD frames");
    check("true".equals(crashSequence.get(0)), "break edge frame arrives first (crash=true)");
    check("false".equals(crashSequence.get(1)), "recovery frame arrives second (crash=false)");

    int ordinarySerial = 7003;
    setFixtureMonsterHp(room, ordinarySerial, 10_000.0);
    configureFixtureToughnessTarget(
        room.toughness(),
        ordinarySerial,
        10_000.0,
        Map.of("TG_Off_ResetTime", "5", "TG_UnhitableTime", "0"),
        now);
    room.toughness().drain(now);
    List<Packet> ordinarySent = new ArrayList<>();
    invokeFinishProjectileContact(
        room,
        session,
        (opcode, body) -> ordinarySent.add(new Packet(opcode, body)),
        ordinarySerial,
        101,
        true,
        ordinarySerial,
        null,
        false,
        now + 40_000_000L,
        10.0);
    boolean ordinaryEmittedToughness =
        ordinarySent.stream().anyMatch(p -> p.opcode() == 8730 || p.opcode() == 27309);
    check(
        !ordinaryEmittedToughness,
        "ordinary non-break surviving hit remains throttled for outer flush");
  }

  private static void verifyCombatFeedbackSyncScheduleIsolatesRuntimeException() throws Exception {
    Method scheduleMethod =
        org.jfzr.combat.CombatFeedbackSync.class.getDeclaredMethod(
            "schedule",
            io.netty.util.concurrent.EventExecutor.class,
            java.util.function.BooleanSupplier.class,
            Runnable.class,
            Runnable.class,
            int.class);
    scheduleMethod.setAccessible(true);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      channel.freezeTime();
      var active = new java.util.concurrent.atomic.AtomicBoolean(true);
      var attempts = new java.util.concurrent.atomic.AtomicInteger();
      var successes = new java.util.concurrent.atomic.AtomicInteger();
      var stopped = new java.util.concurrent.atomic.AtomicBoolean();

      Runnable flakyPublish =
          () -> {
            int n = attempts.incrementAndGet();
            if (n <= 2) {
              throw new IllegalStateException("synthetic transient flush error #" + n);
            }
            successes.incrementAndGet();
            if (n >= 4) {
              active.set(false);
            }
          };

      scheduleMethod.invoke(
          null,
          channel.eventLoop(),
          (java.util.function.BooleanSupplier) active::get,
          flakyPublish,
          (Runnable) () -> stopped.set(true),
          50);

      channel.runPendingTasks();
      channel.runScheduledPendingTasks();
      check(attempts.get() == 1 && !stopped.get(), "first RuntimeException does not stop schedule");

      channel.advanceTimeBy(50, java.util.concurrent.TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      check(attempts.get() == 2 && !stopped.get(), "second RuntimeException does not stop schedule");

      channel.advanceTimeBy(50, java.util.concurrent.TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      check(
          attempts.get() == 3 && successes.get() == 1 && !stopped.get(),
          "third tick succeeds after transient failures");

      channel.advanceTimeBy(50, java.util.concurrent.TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      check(attempts.get() == 4 && successes.get() == 2, "fourth tick runs and deactivates");

      channel.advanceTimeBy(50, java.util.concurrent.TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      check(stopped.get(), "schedule stops cleanly once active returns false");

      // Persistent failures cancel at MAX_CONSECUTIVE_FAILURES (5)
      var persistentAttempts = new java.util.concurrent.atomic.AtomicInteger();
      var persistentStopped = new java.util.concurrent.atomic.AtomicBoolean();
      scheduleMethod.invoke(
          null,
          channel.eventLoop(),
          (java.util.function.BooleanSupplier) () -> true,
          (Runnable)
              () -> {
                persistentAttempts.incrementAndGet();
                throw new IllegalStateException("persistent failure");
              },
          (Runnable) () -> persistentStopped.set(true),
          50);

      channel.runPendingTasks();
      channel.runScheduledPendingTasks();
      for (int i = 0; i < 6; i++) {
        channel.advanceTimeBy(50, java.util.concurrent.TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
      }
      check(
          persistentAttempts.get() == 5 && persistentStopped.get(),
          "schedule cancels after 5 consecutive RuntimeExceptions");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyStageWaveRepliesResetAndDeterministicOrder() throws Exception {
    StageCombatState room = new StageCombatState();
    room.setWavePlayer(4242);
    check(room.wavePlayerSerial() == 4242, "wave player serial recorded");

    Field repliesField = StageCombatState.class.getDeclaredField("detachedWaveReplies");
    repliesField.setAccessible(true);
    Object replies = repliesField.get(room);
    Field bodiesField = replies.getClass().getDeclaredField("bodies");
    bodiesField.setAccessible(true);
    @SuppressWarnings("unchecked")
    Map<Integer, byte[]> bodies = (Map<Integer, byte[]>) bodiesField.get(replies);
    Field ackField = replies.getClass().getDeclaredField("ack");
    ackField.setAccessible(true);

    int[] insertionOrder = {3003, 1001, 2002, 4004, 1500, 999};
    for (int serial : insertionOrder) {
      bodies.put(serial, new byte[] {(byte) (serial & 0xFF)});
    }
    ackField.set(replies, new byte[] {1, 2, 3});

    Map<Integer, byte[]> taken = room.takeWaveBodies();
    List<Integer> actualKeys = new ArrayList<>(taken.keySet());
    List<Integer> expectedKeys = new ArrayList<>();
    for (int serial : insertionOrder) {
      expectedKeys.add(serial);
    }
    check(expectedKeys.equals(actualKeys), "takeWaveBodies preserves deterministic insertion order");
    check(room.takeWaveBodies().isEmpty(), "takeWaveBodies clears bodies after take");

    bodies.put(5005, new byte[] {9});
    ackField.set(replies, new byte[] {4, 5});
    room.resetSectorClear();
    check(room.wavePlayerSerial() == 0, "resetSectorClear clears detachedWaveReplies.owner to 0");
    check(room.takeWaveBodies().isEmpty(), "resetSectorClear clears detachedWaveReplies.bodies");
    check(room.takeF8ec() == null, "resetSectorClear clears detachedWaveReplies.ack");
  }
}
