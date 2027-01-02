import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.admin.AdminSupport;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.SkillCast;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.config.ServerConfig;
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
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.feature.CombatReportValues;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.game.GameContext;
import org.jfzr.game.ReviveSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.handler.GameHandler;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.EquipmentCodec;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageSettlementCodec;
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
    int paramTag = org.jfzr.protocol.OpcodeHash.hash16("Param");
    int mapTag = org.jfzr.protocol.OpcodeHash.hash16("associative_array");
    body[4] = (byte) (paramTag & 0xFF);
    body[5] = (byte) ((paramTag >>> 8) & 0xFF);
    body[6] = (byte) (mapTag & 0xFF);
    body[7] = (byte) ((mapTag >>> 8) & 0xFF);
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
          db, session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(700, 100f, 0f, 100f, 1000)),
          null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "baseline position ok");
      check(session.scenePosition()[0] == 100f, "baseline position written");

      // Wrong serial / non-finite / out-of-bounds under observe-only mode -> rejected without polluting state
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(999, 250f, 0f, 100f, 1010)),
          null, null);
      check(session.scenePosition()[0] == 100f, "wrong-serial position sync does not overwrite scenePosition");
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(700, Float.NaN, 0f, 100f, 1020)),
          null, null);
      check(session.scenePosition()[0] == 100f, "NaN position sync does not overwrite scenePosition");
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(700, 200_000f, 0f, 100f, 1030)),
          null, null);
      check(session.scenePosition()[0] == 100f, "out-of-bounds position sync does not overwrite scenePosition");

      // Teleport under observe-only mode -> DISCONTINUITY recorded, scenePosition overwrite blocked
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(700, 8000f, 0f, 100f, 1050)),
          null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
          "teleport triggers DISCONTINUITY");
      check(hasCategory(db, Signal.Kind.DISCONTINUITY), "DISCONTINUITY recorded in SessionObservations");
      check(session.scenePosition()[0] == 100f, "observe-only mode blocks teleport scenePosition overwrite");

      // Enable enforcement gate
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
      check(FairPlayReportBridge.enforceReportsEnabled(), "enforceReports enabled");

      // OP_REBIRTH_POS warp resets baseline -> no false positive on subsequent valid sync
      session.scenePosition(new float[] {400f, 0f, 400f});
      P12CombatReports.authorizeRebirth(session);
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(700, 500f, 0f, 500f)),
          null, null);
      check(session.scenePosition()[0] == 500f, "rebirth warp updated scenePosition");
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(700, 550f, 0f, 500f, 1200)),
          null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "post-rebirth movement ok");
      check(session.scenePosition()[0] == 550f, "post-rebirth position written");

      // Teleport under enforceReports=true -> blocked, scenePosition unchanged
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(700, 9500f, 0f, 500f, 1250)),
          null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
          "enforced teleport triggers DISCONTINUITY");
      check(session.scenePosition()[0] == 550f, "enforced teleport rejects scenePosition overwrite");

      // Normal heal and MP recovery -> OK (read-only audit contract: authoritative HP/MP unchanged)
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_HEAL, healBody(700, 200L)), null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "normal heal ok");
      check(session.combatPlayerHp() == 300.0, "normal heal preserves authoritative HP");

      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, mpBatchBody(700, 100)),
          null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "normal mp recovery ok");
      check(session.combatPlayerMp() == 100.0, "normal mp recovery preserves authoritative MP");

      // Excessive heal -> HP signal & authoritative HP unchanged
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_HEAL, healBody(700, 900L)), null, null);
      check(FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.HP, "excessive heal triggers HP");
      check(hasCategory(db, Signal.Kind.HP), "HP recorded in SessionObservations");
      check(session.combatPlayerHp() == 300.0, "enforced excessive heal preserves authoritative HP");

      // Excessive MP -> RESOURCE signal & authoritative MP unchanged
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, mpBatchBody(700, 450)),
          null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.RESOURCE,
          "excessive mp triggers RESOURCE");
      check(hasCategory(db, Signal.Kind.RESOURCE), "RESOURCE recorded in SessionObservations");
      check(session.combatPlayerMp() == 100.0, "enforced excessive mp preserves authoritative MP");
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

    testInventoryAuditScopingAndDirtyRows();
  }

  private static void testInventoryAuditScopingAndDirtyRows() throws Exception {
    Path dir = Files.createTempDirectory("p12-fairplay-inv-scope-");
    Path dbPath = dir.resolve("inv-scope.sqlite");
    Session guiltySession = new Session("p12-inv-guilty", null, Stage.GAME);
    guiltySession.characterId(101);
    guiltySession.account("guilty_acc");
    Session innocentSession = new Session("p12-inv-innocent", null, Stage.GAME);
    innocentSession.characterId(202);
    innocentSession.account("innocent_acc");
    Session unboundSession = new Session("p12-inv-unbound", null, Stage.GAME);
    unboundSession.characterId(0);
    unboundSession.account("unbound_acc");
    String prevFairplayEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    try (Database db = new Database(dbPath.toString())) {
      FairPlayReportBridge.clear(guiltySession);
      FairPlayReportBridge.clear(innocentSession);
      FairPlayReportBridge.clear(unboundSession);
      try (var conn = db.open();
          var st = conn.createStatement()) {
        FairPlayBanStore.ensureSchema(conn);
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "character_id INTEGER NOT NULL, "
                + "item_serial INTEGER NOT NULL, "
                + "item_serial_hi INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(101, 99999, 0), (101, 99999, 0), (202, 11111, 0)");
      }

      // 场景 A：跨账号隔离与防误封
      var innocentCollisions = FairPlayReportBridge.auditInventorySnapshot(db, innocentSession);
      check(innocentCollisions.isEmpty(), "无辜角色 202 选角审计应返回 0 碰撞");
      check(
          FairPlayReportBridge.lastSignal(innocentSession) == Signal.OK,
          "无辜角色 202 的 lastSignal 保持 Signal.OK");
      check(
          evidenceCount(db, "WHERE owner = 202") == 0,
          "无辜角色 202 在 p9_fairplay_evidence 中应无记录");

      System.setProperty("jfzr.p9.fairplayEnforce", "true");
      Signal baseline =
          FairPlayReportBridge.checkPosition(db, innocentSession, new float[] {0f, 0f, 0f}, 1000L);
      check(baseline == Signal.OK, "无辜角色 202 移动基线应为 OK");
      Signal speedSig =
          FairPlayReportBridge.checkPosition(
              db, innocentSession, new float[] {1200f, 0f, 0f}, 1050L);
      check(speedSig.kind() == Signal.Kind.SPEED, "无辜角色 202 单次轻度超速应触发 SPEED");
      check(
          FairPlayBanStore.activeBan(db, "innocent_acc", 202L, "") == null,
          "开启 fairplayEnforce 时单次 SPEED 不应误封无辜账号");
      check(!innocentSession.isRevoked(), "无辜角色 202 会话未被吊销");

      // 场景 B：角色内重复与跨角色复制均检出
      var guiltyCollisions = FairPlayReportBridge.auditInventorySnapshot(db, guiltySession);
      check(guiltyCollisions.size() == 1, "涉事角色 101 选角应检出 1 条角色内 DUPLICATE_OID");
      check(
          guiltyCollisions.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID,
          "涉事角色 101 碰撞信号类型应为 DUPLICATE_OID");
      check(
          evidenceCount(db, "WHERE owner = 101 AND category = 'DUPLICATE_OID'") >= 1,
          "涉事角色 101 应写入 DUPLICATE_OID 证据");
      check(
          evidenceCount(db, "WHERE owner = 202 AND category = 'DUPLICATE_OID'") == 0,
          "无辜角色 202 不应被归因 DUPLICATE_OID");

      try (var conn = db.open();
          var st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(101, 88888, 0), (202, 88888, 0)");
      }
      var crossCollisions = FairPlayReportBridge.auditInventorySnapshot(db, innocentSession);
      check(crossCollisions.size() == 1, "跨角色共享非零 OID 88888 时角色 202 应检出 1 条碰撞");
      check(
          crossCollisions.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID,
          "跨角色共享 OID 碰撞信号应为 DUPLICATE_OID");
      check(inventoryRowCount(db) == 5, "跨角色库存审计保持严格只读且行数不变");

      // 场景 C：脏行隔离不失明
      try (var conn = db.open();
          var st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(0, 77777, 0), (-1, 88888, 0)");
      }
      var scopedWithDirty = FairPlayReportBridge.auditInventorySnapshot(db, guiltySession);
      check(scopedWithDirty.size() >= 1, "存在 character_id<=0 脏行时角色 101 定点审计仍检出合法重复 OID");
      var globalWithDirty = FairPlayReportBridge.auditInventorySnapshot(db);
      check(globalWithDirty.size() >= 1, "存在 character_id<=0 脏行时全局审计仍检出合法重复 OID");

      // 场景 D：session.characterId() <= 0 守卫
      long evidenceBeforeUnbound = evidenceCount(db, "");
      var unboundCollisions = FairPlayReportBridge.auditInventorySnapshot(db, unboundSession);
      check(unboundCollisions.isEmpty(), "未选角会话 characterId=0 审计应直接返回空列表");
      check(
          FairPlayReportBridge.lastSignal(unboundSession) == Signal.OK,
          "未选角会话 lastSignal 保持 Signal.OK");
      check(
          evidenceCount(db, "") == evidenceBeforeUnbound,
          "未选角会话审计不应写入任何误归因证据");
    } finally {
      if (prevFairplayEnforce == null) {
        System.clearProperty("jfzr.p9.fairplayEnforce");
      } else {
        System.setProperty("jfzr.p9.fairplayEnforce", prevFairplayEnforce);
      }
      FairPlayReportBridge.clear(guiltySession);
      FairPlayReportBridge.clear(innocentSession);
      FairPlayReportBridge.clear(unboundSession);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static long evidenceCount(Database db, String whereClause) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery("SELECT COUNT(*) FROM p9_fairplay_evidence " + whereClause)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static long inventoryRowCount(Database db) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery("SELECT COUNT(*) FROM character_inventory")) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void verifyMotionOnlyTelemetryLifecycleAndArchive() throws Exception {
    // 1. ObservationStream.addMotion & resyncFilter preserve monitor and leave DPS/YIELD untouched
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("default");
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
      double motion = i < SplitCalibration.TAIL_RANK ? 0.0 : u * 10.0;
      double interval = i < SplitCalibration.TAIL_RANK ? 0.004 : 0.016 + u * 2.0;
      trainer.add(new SplitCalibration.Reading(motion, interval, u * 5000.0, u * 1000.0));
    }
    ObservationStream motionStream =
        new ObservationStream(
            trainer.freeze(), new MotionFilter.Dynamics(32.0, 0.002, 1.0), Vec.ZERO, Vec.ZERO, 0L);
    for (int i = 1; i <= 25; i++) {
      MotionFilter.Frame f =
          new MotionFilter.Frame(i, i * 16_666_667L, i * 16_666_667L, 20.0, Vec.ZERO, Vec.ZERO);
      check(motionStream.addMotion(f, 0.016667).isPresent(), "motion-only normal frame accepted");
    }
    check(!motionStream.monitor().review(), "motion-only normal stream has review=false");
    int obsBeforeResync = motionStream.monitor().observations();
    motionStream.resyncFilter(new Vec(50, 0, 0), Vec.ZERO, 10_000_000_000L);
    check(
        motionStream.monitor().observations() == obsBeforeResync,
        "resyncFilter preserves monitor observation count");

    // 2. FairPlayReportBridge: normal players 0% false positive; reviewed stream survives clear/reconnect/rollover
    String prevSampling = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    Session normal = new Session("p12-motion-normal", null, null);
    normal.account("p12_motion_normal_acct");
    normal.characterId(9101);
    Session cheater1 = new Session("p12-motion-cheater-1", null, null);
    cheater1.account("p12_motion_cheater_acct");
    cheater1.characterId(9102);
    Session cheater2 = new Session("p12-motion-cheater-2", null, null);
    cheater2.account("P12_MOTION_CHEATER_ACCT");
    cheater2.characterId(9103);
    try {
      System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
      for (int i = 0; i < 30; i++) {
        FairPlayReportBridge.checkPosition(
            null, normal, new float[] {i * 0.01f, 0f, 0f}, 1000L + i * 50L);
      }
      ReviewFamily.Report normalReport = FairPlayReportBridge.reviewActiveTelemetry();
      check(normalReport.reviewStreams() == 0, "normal movement produces 0 reviewStreams");

      for (int i = 0; i < 15; i++) {
        float x = (i % 2 == 0) ? 0f : 500f;
        FairPlayReportBridge.checkPosition(
            null, cheater1, new float[] {x, 0f, 0f}, 1000L + i * 50L);
      }
      FairPlayReportBridge.recordWarp(cheater1, new float[] {10f, 0f, 0f});
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "reviewed stream preserved across recordWarp");

      FairPlayReportBridge.clear(cheater1);
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "reviewed stream preserved after clear(session)");

      FairPlayReportBridge.checkPosition(null, cheater2, new float[] {10f, 0f, 0f}, 5000L);
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "reviewed stream preserved after same-account reconnect");

      for (int i = 0; i < SequentialMonitor.HORIZON + 2; i++) {
        FairPlayReportBridge.checkPosition(null, cheater2, new float[] {10f, 0f, 0f}, 6000L + i * 20L);
      }
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "reviewed stream preserved in archive across HORIZON rollover");
    } finally {
      FairPlayReportBridge.clear(normal);
      FairPlayReportBridge.clear(cheater1);
      FairPlayReportBridge.clear(cheater2);
      if (prevSampling == null) {
        System.clearProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevSampling);
      }
    }
  }

  private static void verifyTelemetryMotionChannelPauseAndConcurrency() throws Exception {
    // 1. 纯运动通道只更新 MOTION 与 INTERVAL，不污染 DPS 与 YIELD
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("motion-only");
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
      trainer.add(new SplitCalibration.Reading(u * 10.0, 0.016 + u * 2.0, 50.0 + u * 500.0, 10.0 + u * 100.0));
    }
    SplitCalibration cal = trainer.freeze();
    ObservationStream motionStream =
        new ObservationStream(cal, new MotionFilter.Dynamics(32.0, 0.002, 1.0), Vec.ZERO, Vec.ZERO, 0L);
    for (int step = 1; step <= 15; step++) {
      long ts = step * 50_000_000L;
      var update =
          motionStream.addMotion(new MotionFilter.Frame(step, ts, ts, 20.0, Vec.ZERO, Vec.ZERO));
      check(update.isPresent(), "纯运动样本应被 ObservationStream.addMotion 接受");
    }
    check(motionStream.monitor().observations() == 15, "纯运动样本应累计 15 次观测");
    for (var trace : motionStream.monitor().traces()) {
      if (trace.metric() == SplitCalibration.Metric.DPS
          || trace.metric() == SplitCalibration.Metric.YIELD) {
        check(
            trace.wald() == 0 && trace.page() == 0 && !trace.review(),
            "纯运动样本不得修改 DPS/YIELD 通道状态: " + trace);
      }
    }

    // 2. CASE 2：开启遥测采样后合法玩家慢走 12~100 帧，reviewStreams 必须为 0
    String prevSampling = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    Session walkSession = new Session("p12-telemetry-walk", null, Stage.GAME);
    Session cheatSession = new Session("p12-telemetry-pause-cheat", null, Stage.GAME);
    Session raceSession = new Session("p12-telemetry-concurrent", null, Stage.GAME);
    try {
      System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
      FairPlayReportBridge.clear(walkSession);
      for (int frame = 0; frame < 100; frame++) {
        float x = frame * 0.1f;
        Signal sig =
            FairPlayReportBridge.checkPosition(
                null, walkSession, new float[] {x, 0f, 0f}, 1000L + frame * 50L);
        check(sig.allowedEvent(), "合法慢走位置包应放行: frame=" + frame);
        if (frame == 11 || frame == 99) {
          ReviewFamily.Report rep = FairPlayReportBridge.reviewActiveTelemetry();
          check(rep.streams() >= 1, "遥测复核应覆盖活跃走路会话");
          check(
              rep.reviewStreams() == 0 && rep.observed() == 0,
              "合法慢走 " + (frame + 1) + " 帧不得产生遥测误报: " + rep);
        }
      }
      FairPlayReportBridge.clear(walkSession);

      // 3. 异常移动触发遥测复核后停顿 2.1s 再发正常包，历史观测与 review 状态必须保留不归零
      FairPlayReportBridge.clear(cheatSession);
      for (int step = 0; step < 20; step++) {
        float jumpX = (step % 2 == 0) ? 0f : 5000f;
        FairPlayReportBridge.checkPosition(
            null, cheatSession, new float[] {jumpX, 0f, 0f}, 5000L + step * 50L);
      }
      ReviewFamily.Report beforePause = FairPlayReportBridge.reviewActiveTelemetry();
      check(beforePause.reviewStreams() >= 1, "异常移动后应触发遥测复核: " + beforePause);
      ObservationStream cheatTelemetry = extractTelemetryStream(cheatSession);
      int obsBeforePause = cheatTelemetry.monitor().observations();
      check(obsBeforePause >= 10 && cheatTelemetry.monitor().review(), "停顿前监视器应已进入 review=true");

      Thread.sleep(2100L);
      FairPlayReportBridge.checkPosition(
          null, cheatSession, new float[] {5000.1f, 0f, 0f}, 9000L);
      ObservationStream afterPauseStream = extractTelemetryStream(cheatSession);
      check(afterPauseStream == cheatTelemetry, "停顿超过 1.9s 后应复用既有 ObservationStream 实例");
      check(
          afterPauseStream.monitor().observations() == obsBeforePause + 1,
          "停顿 2.1s 后应保留并递增既有观测计数: before="
              + obsBeforePause
              + " after="
              + afterPauseStream.monitor().observations());
      check(afterPauseStream.monitor().review(), "停顿 2.1s 后 review 状态不得被清零");
      ReviewFamily.Report afterPause = FairPlayReportBridge.reviewActiveTelemetry();
      check(afterPause.reviewStreams() >= 1, "停顿 2.1s 后 reviewActiveTelemetry 仍应保留 reviewStreams>=1");

      // 4. MotionFilter 抛出超速/数值异常时递增 telemetryAnomalyCount 且不阻断后续正常采样
      long anomalyBefore = FairPlayReportBridge.telemetryAnomalyCount(cheatSession);
      FairPlayReportBridge.checkPosition(
          null, cheatSession, new float[] {1.0e12f, 0f, 0f}, 9050L);
      check(
          FairPlayReportBridge.telemetryAnomalyCount(cheatSession) == anomalyBefore + 1,
          "极端超速坐标应递增 telemetryAnomalyCount");
      int obsAfterAnomaly = afterPauseStream.monitor().observations();
      FairPlayReportBridge.checkPosition(
          null, cheatSession, new float[] {5000.2f, 0f, 0f}, 9100L);
      check(
          afterPauseStream.monitor().observations() == obsAfterAnomaly + 1,
          "数值异常后后续正常位置采样应继续生效");
      FairPlayReportBridge.clear(cheatSession);

      // 5. 多线程并发压测：同时执行 checkPosition 与 reviewActiveTelemetry() 各 1000 次无异常与撕裂
      FairPlayReportBridge.clear(raceSession);
      var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
      Thread writer =
          new Thread(
              () -> {
                try {
                  for (int i = 0; i < 1000; i++) {
                    FairPlayReportBridge.checkPosition(
                        null, raceSession, new float[] {i * 0.1f, 0f, 0f}, 10000L + i * 20L);
                  }
                } catch (Throwable t) {
                  failure.compareAndSet(null, t);
                }
              },
              "telemetry-writer");
      Thread reader =
          new Thread(
              () -> {
                try {
                  for (int i = 0; i < 1000; i++) {
                    ReviewFamily.Report rep = FairPlayReportBridge.reviewActiveTelemetry();
                    if (rep.tested() != rep.streams() * 8
                        || rep.reviewStreams() < 0
                        || rep.reviewStreams() > rep.streams()) {
                      throw new AssertionError("检测到并发遥测报告撕裂: " + rep);
                    }
                  }
                } catch (Throwable t) {
                  failure.compareAndSet(null, t);
                }
              },
              "telemetry-reader");
      writer.start();
      reader.start();
      writer.join(10_000L);
      reader.join(10_000L);
      check(!writer.isAlive() && !reader.isAlive(), "并发压测线程应在超时前完成");
      check(failure.get() == null, "并发采样与 reviewActiveTelemetry 不得抛异常或撕裂: " + failure.get());
    } finally {
      FairPlayReportBridge.clear(walkSession);
      FairPlayReportBridge.clear(cheatSession);
      FairPlayReportBridge.clear(raceSession);
      if (prevSampling == null) {
        System.clearProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevSampling);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static ObservationStream extractTelemetryStream(Session session) throws Exception {
    Field statesField = FairPlayReportBridge.class.getDeclaredField("STATES");
    statesField.setAccessible(true);
    Map<String, Object> states = (Map<String, Object>) statesField.get(null);
    Object state = states.get(session.id());
    check(state != null, "SessionState 应存在");
    Field telemetryField = state.getClass().getDeclaredField("telemetry");
    telemetryField.setAccessible(true);
    return (ObservationStream) telemetryField.get(state);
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
      FairPlayReportBridge.clear(session);
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyVerifiedHitDropAuditAndFairPlayEnforcement() throws Exception {
    Path dir = Files.createTempDirectory("p12-verified-hit-drop-");
    Path dbPath = dir.resolve("verified-hit-drop.sqlite");
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    int playerSerial = 708;
    int monsterSerial = 9201;
    int fakeAttackerSerial = 999999;
    Session session = new Session("p12-verified-hit-drop", null, Stage.GAME);
    session.characterId(308);
    session.account("hit_drop_tester");
    session.playerSerial(playerSerial);
    session.villageEntry(false);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "AttackPower", 100.0));
    session.combatPlayerHp(1000.0);

    byte[] fakeMixedPacket = projectileHitEntriesBody(new int[][] {
        {monsterSerial, playerSerial},
        {playerSerial, fakeAttackerSerial}
    });
    byte[] pureOutgoingPacket = projectileHitEntriesBody(new int[][] {{monsterSerial, playerSerial}});
    byte[] incomingPacket = projectileHitEntriesBody(new int[][] {{playerSerial, monsterSerial}});

    try (Database db = new Database(dbPath.toString());
        MonsterAiScheduler scheduler = new MonsterAiScheduler(
            () -> new MonsterAiScheduler.TargetSnapshot(playerSerial, 80.0, 0.0, true), null, null)) {
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
      scheduler.register(new MonsterAiBrain(monsterSerial, MonsterAiBrain.Tier.ELITE, 0, 0, 5000, 0));

      long nowMs = 0L;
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

      // 1. 夹带无效攻击者 999999 的假 toPlayer 经 CombatHandler.onHitReport 结算后 hits 增量为 0，无法重置审计基线
      var rawCounts = CombatActionRouter.parseProjectileHitCounts(fakeMixedPacket, playerSerial);
      check(rawCounts.fromPlayer() == 1 && rawCounts.toPlayer() == 1,
          "fake mixed 0xA6B8 raw counts contain 1 outgoing and 1 fake toPlayer");
      long hitsBeforeFake = session.stageRoom().metrics().questEvidence().hits();
      org.jfzr.protocol.CombatHandler.onHitReport(session, fakeMixedPacket, (op, out) -> {});
      long hitsAfterFake = session.stageRoom().metrics().questEvidence().hits();
      int verifiedFake = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, hitsAfterFake - hitsBeforeFake));
      check(hitsAfterFake - hitsBeforeFake == 0L && verifiedFake == 0,
          "invalid attackerSerial 999999 yields 0 questEvidence hits delta");

      var alerted = CombatActionRouter.auditProjectileHit(
          db, session, rawCounts.fromPlayer(), verifiedFake,
          MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial));
      check(alerted.alertCount() == 1L
          && alerted.reportedToPlayer() == 0L
          && alerted.unreportedAttackWindows() >= CombatActionRouter.HIT_DROP_MIN_ATTACK_WINDOWS,
          "fake toPlayer does not reset baselineAttackCount and triggers drop alert");
      check(FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.PHASE,
          "hit drop alert records Signal.Kind.PHASE via FairPlayReportBridge");
      check(hasCategory(db, Signal.Kind.PHASE),
          "hit drop PHASE signal persisted in SessionObservations");
      check(FairPlayRiskRegistry.size(db) >= 1,
          "hit drop PHASE signal routed to FairPlayRiskRegistry");
      check(CombatActionRouter.isHitDropBlocked(session),
          "enforceReports=true marks session as hit-drop blocked");

      // 2. 冻结态下开启 enforceReports=true：纯打怪包(toPlayer==0)被前置拦截，含 toPlayer>0 的包放行以便真实受击解冻
      Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
      buildRoutes.setAccessible(true);
      UnifiedOpcodeDispatcher<GameHandler> routes =
          (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);
      var contactTarget = routes.resolve(42680, false, false);
      check(contactTarget != null && "combat.contact".equals(contactTarget.name()),
          "0xA6B8 routes to combat.contact");

      // 传 null GameHandler：若被前置拦截则直接返回不抛 NPE
      contactTarget.action().run(null, session, new Packet(42680, pureOutgoingPacket));

      // 含 toPlayer>0 的包必须放行进入结算路径（传 null GameHandler 会触及 game.ctx 抛出 NPE）
      boolean passedGateForToPlayer = false;
      try {
        contactTarget.action().run(null, session, new Packet(42680, incomingPacket));
      } catch (NullPointerException expectedPastPreGate) {
        passedGateForToPlayer = true;
      }
      check(passedGateForToPlayer,
          "enforced hit-drop freeze allows packets with toPlayer > 0 to enter settlement");

      // 3. 真实扣血使 questEvidence().hits() 递增后，verifiedToPlayer > 0 立即重置基线并解除冻结态
      long hitsBeforeReal = session.stageRoom().metrics().questEvidence().hits();
      session.stageRoom().metrics().hitTaken(false);
      long hitsAfterReal = session.stageRoom().metrics().questEvidence().hits();
      int verifiedReal = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, hitsAfterReal - hitsBeforeReal));
      check(verifiedReal == 1, "real hitTaken increments questEvidence hits by 1");

      var unfrozen = CombatActionRouter.auditProjectileHit(
          db, session, 0, verifiedReal,
          MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial));
      check(unfrozen.reportedToPlayer() == 1L
          && unfrozen.unreportedAttackWindows() == 0L
          && !CombatActionRouter.isHitDropBlocked(session),
          "verifiedToPlayer > 0 resets baseline and clears hit-drop block");

      // 解冻后纯打怪包不再被前置拦截（使用不同目标序列号避免命中同目标高频节流窗）
      byte[] postUnfreezeOutgoing =
          projectileHitEntriesBody(new int[][] {{monsterSerial + 1, playerSerial}});
      boolean unblockedPureOutgoing = false;
      try {
        contactTarget.action().run(null, session, new Packet(42680, postUnfreezeOutgoing));
      } catch (NullPointerException expectedPastPreGate) {
        unblockedPureOutgoing = true;
      }
      check(unblockedPureOutgoing,
          "pure outgoing packet passes gate again after verified hit unfreezes session");
    } finally {
      CombatActionRouter.clearHitDropAudit(session);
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
    verifyReviveAuthRadiusAndTerminalGuards();
    verifySec01ClockSlopeAndResourceWindowHardening();
    verifyTelemetryBudgetAndEconomyProtocolHooks();
    verifyMotionOnlyTelemetryLifecycleAndArchive();
    verifyTelemetryMotionChannelPauseAndConcurrency();
    verifyProjectileHitDropAudit();
    verifyVerifiedHitDropAuditAndFairPlayEnforcement();
    verifyBuffFloorLifecycleCleanup();
    verifyBuffUplinkOwnershipAndFloorOverflowGuards();
    verifyDeathAndActiveDungeonGuards();

    verifyHitRateLimitEvictionAndRangeFailClosed();
    verifyProjectileHitEntityWhitelistPreFilter();
    verifyDeathRebirthOwnershipAndRadiusHardening();
    verifyReviveSyncAuthorizesRebirthPoseEndToEnd();
    verifySectorRenewAndCrossPlayerBuffFloorIsolation();
    verifyDeadlyGaugeAndCombatReportValuesHardening();
    verifyNativeFloorWireDecodingAndValidation();
    verifyLethalBreakEmitsToughnessBeforeRemove();
    verifyTransientBreakThenRecoveryPreservesOrder();
    verifyCombatFeedbackSyncScheduleIsolatesRuntimeException();
    verifyStageWaveRepliesResetAndDeterministicOrder();
    verifyAll29UplinkOpcodesCoverage();
    verifyCatalogWireFormatContracts();
    verifyS2cPresentationEncoders();
    verifyCombatReportValuesBoundaries();
    verifyAuthoritativeCriticalAndLiveNpcBackAttack();
    verifyCombatFeedbackCritPoseAirborneCombo();
    verifyNpcFacingStabilityAndFeedbackContracts();
    verifyReadOnlyAuditContractAndFloorLifecycleHardening();
    verifyDeathPositionSyncBlockAndReviveFallbackCleanup();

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
      check(P12CombatReports.stateOf(session).mpBatchCount == 0, "enforced rejected batch2 does not increment mpBatchCount");
      check(hasCategory(db, Signal.Kind.RESOURCE), "count=2 RESOURCE recorded");

      // count=3 with anomalous middle entry (+1, +9999, +1)
      byte[] batch3Bad = mpBatchBody(new int[] {703, 703, 703}, new int[] {1, 9999, 1});
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, batch3Bad), null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.RESOURCE,
          "count=3 middle anomaly triggers RESOURCE");
      check(session.combatPlayerMp() == 100.0, "count=3 anomalous batch rejected atomically");
      check(P12CombatReports.stateOf(session).mpBatchCount == 0, "enforced rejected batch3Bad does not increment mpBatchCount");

      // count=3 all valid entries (+20, +30, +50) -> audited OK, read-only MP unchanged
      byte[] batch3Ok = mpBatchBody(new int[] {703, 703, 703}, new int[] {20, 30, 50});
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, batch3Ok), null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "count=3 valid batch ok");
      check(session.combatPlayerMp() == 100.0, "count=3 valid batch preserves authoritative MP");
      check(P12CombatReports.stateOf(session).mpBatchCount == 3, "count=3 valid batch increments mpBatchCount");

      int countBeforeMalformed = P12CombatReports.stateOf(session).mpBatchCount;

      // Malformed count=100000 -> safely rejected without exception or state corruption
      byte[] hugeCount = new byte[16];
      put32(hugeCount, 0, 1);
      put32(hugeCount, 4, 100_000);
      put32(hugeCount, 8, 703);
      put32(hugeCount, 12, 9999);
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, hugeCount), null, null);
      check(session.combatPlayerMp() == 100.0, "count=100000 malformed batch rejected");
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
      check(session.combatPlayerMp() == 100.0, "negative and truncated batches rejected safely");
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
    Path resRoot = dir.resolve("res");
    Path skillDir = Files.createDirectories(resRoot.resolve("Common/Database/Skill"));
    Files.writeString(
        skillDir.resolveSibling("SkillList.xml"),
        "<allm><SkillList type='array'><item type='resource' value='/Database/Skill/Use.xml'/>"
            + "</SkillList></allm>");
    Files.writeString(
        skillDir.resolve("Use.xml"),
        "<allm><Skills><item><Id value='PostFairPlayRatioSkill'/><SkillType value='ACTIVE'/>"
            + "<SkillDetailInfo><AttackNum value='1'/><MaxLevel value='3'/>"
            + "<AttackPowerRate value='100'/><AttackPowerRatePerLevel value='10'/>"
            + "<ConsumeMp value='0.06'/><Cooldown value='10.0'/></SkillDetailInfo></item>"
            + "</Skills></allm>");
    Path projDir = Files.createDirectories(resRoot.resolve("Common/Database/Projectile"));
    Files.writeString(
        projDir.resolveSibling("ProjectileList.xml"),
        "<allm><ProjectileList type='array'><item type='resource' value='/Database/Projectile/Use.xml'/>"
            + "</ProjectileList></allm>");
    Files.writeString(
        projDir.resolve("Use.xml"),
        "<allm><item type='Example::Projectile'><Id value='PostFairPlayRatioHit'/>"
            + "<SkillIds value='PostFairPlayRatioSkill'/><AttackPowerRate value='100'/></item></allm>");
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.copy(
        Path.of("resource-minimal/Common/Script/Formula/ScoreFomula.lua"),
        formulaDir.resolve("ScoreFomula.lua"));

    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    String prevConfig = System.getProperty("jfzr.config");
    io.netty.channel.embedded.EmbeddedChannel channel = new io.netty.channel.embedded.EmbeddedChannel();
    Session session = new Session("p12-inv4-cast-gate", channel, Stage.GAME);
    session.accountId(1L);
    session.characterId(305);
    session.account("inv4_cast_tester");
    session.playerSerial(704);
    session.currentStage("Ep01Stage01");
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(500.0);
    session.combatPlayerMp(10.0);
    try {
      Path cfgFile = dir.resolve("test-config.properties");
      Files.writeString(
          cfgFile,
          "db.path=" + dbPath.toString().replace("\\", "/") + "\n"
              + "resource.root=" + resRoot.toString().replace("\\", "/") + "\n");
      System.setProperty("jfzr.config", cfgFile.toString());
      org.jfzr.config.ServerConfig testConfig = org.jfzr.config.ServerConfig.load();
      Database db = new Database(dbPath.toString(), testConfig.soloBalance());
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db, resRoot.toString());
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS ClassInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseStatusId TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT, value REAL)");
        st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
            + "level INTEGER, required_rating REAL)");
        st.execute("INSERT OR IGNORE INTO StageInfo(row_id, Id) VALUES(1, 'S1')");
        st.execute("INSERT OR IGNORE INTO Sector(row_id, Id, _parent_table, _parent_row_id, _ordinal)"
            + " VALUES(1, 'Sec1', 'StageInfo', '1', 0)");
        st.execute("INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, BaseStatusId)"
            + " VALUES(1, 'F_WARRIOR', '1', 'WARRIOR')");
        st.execute("INSERT INTO stage_combat_power_setting(key, value) VALUES"
            + "('attack_factor', 1.0), ('critical_BaseProbability', 0.05),"
            + "('critical_DeltaPerValueDiff', 0.05), ('critical_Max', 1.0), ('critical_Min', 0.0),"
            + "('percent', 100.0), ('primary_linear', 1.0), ('primary_step', 10.0), ('primary_step_bonus', 1.0)");
        st.execute("INSERT INTO stage_combat_power_critical_requirement(level, required_rating) VALUES(20, 100.0)");
        st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
        st.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
        st.execute("INSERT OR IGNORE INTO account(id, login, password_hash) VALUES (1, 'inv4_cast_tester', 'x')");
        st.execute("INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
            + " VALUES (305, 1, 0, 'tester', 1, 20, 0)");
        st.execute("INSERT INTO character_skill(character_id, skill_id, level)"
            + " VALUES (305, 'PostFairPlayRatioSkill', 1)");
      }
      var ctxCtor = org.jfzr.game.GameContext.class.getDeclaredConstructor(
          org.jfzr.config.ServerConfig.class, Database.class);
      ctxCtor.setAccessible(true);
      try (org.jfzr.game.GameContext ctx = ctxCtor.newInstance(testConfig, db)) {
        GameHandler handler = new GameHandler(ctx);
        org.jfzr.protocol.StageCombatState combat = session.stageRoom().combat();
        java.lang.reflect.Field combatDbField =
            org.jfzr.protocol.StageCombatState.class.getDeclaredField("combatDb");
        combatDbField.setAccessible(true);
        combatDbField.set(combat, db);
        java.lang.reflect.Field combatResourcesField =
            org.jfzr.protocol.StageCombatState.class.getDeclaredField("combatResources");
        combatResourcesField.setAccessible(true);
        combatResourcesField.set(combat, resRoot);

        int skillHash = org.jfzr.protocol.ItemHash.of("PostFairPlayRatioSkill");
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
        Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
        buildRoutes.setAccessible(true);
        UnifiedOpcodeDispatcher<GameHandler> routes =
            (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);
        var castTarget = routes.resolve(43422, false, false);
        check(castTarget != null && "combat.cast".equals(castTarget.name()), "OP_USE_SKILL routes to combat.cast");

        Packet castPacket = new Packet(43422, nativeUseSkillBody(43422, skillHash));
        // 1) 蓝量不足 (10 < 0.06 * 500 = 30) 被 SkillCast 拒绝时，不得写入 FairPlay 冷却窗口
        castTarget.action().run(handler, session, castPacket);
        check(session.combatPlayerMp() == 10.0, "蓝量不足被拒施法不得扣蓝");
        check(
            FairPlayReportBridge.lastSignal(session) == Signal.OK,
            "被 SkillCast 拒绝的施法不得触发 FairPlay 告警");

        // 2) 补满蓝量后立即合法施法，应正常扣蓝 30 (500 -> 470) 且 FairPlay 首次放行无误报
        session.combatPlayerMp(500.0);
        castTarget.action().run(handler, session, castPacket);
        check(session.combatPlayerMp() == 470.0, "比例蓝耗 0.06 * 500 应准确扣除 30 MP");
        check(
            FairPlayReportBridge.lastSignal(session).allowedEvent(),
            "前一次被拒施法未污染冷却窗口，本次合法施法应被 FairPlay 放行");

        // 3) 冷却期间重复按键被 SkillCast 拒绝时，不得再次上报 FairPlay 制造冷却误报
        castTarget.action().run(handler, session, castPacket);
        check(session.combatPlayerMp() == 470.0, "冷却期内被拒施法不得扣蓝");
        check(
            FairPlayReportBridge.lastSignal(session).allowedEvent(),
            "冷却期内被 SkillCast 拦截的误触不得触发 FairPlay 误报");

        // 4) 验证合法施法已向 FairPlay 写入真实冷却窗口（直接二次上报应命中 COOLDOWN）
        Signal directReplay = FairPlayReportBridge.checkSkillCast(db, session, skillHash, 10_000L, 30L);
        check(
            directReplay.kind() == Signal.Kind.COOLDOWN,
            "权威施法放行后已记录真实 FairPlay 冷却窗口");
      }
    } finally {
      org.jfzr.protocol.NpcClassifier.bindDatabase(null);
      channel.finishAndReleaseAll();
      FairPlayReportBridge.clear(session);
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
      if (prevConfig == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", prevConfig);
      }
      try (var walk = Files.walk(dir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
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
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(900, 9000f, 0f, 9000f)),
          null, null);
      check(session.scenePosition()[0] == 10f, "INV-2 alive forged rebirth leaves x unchanged");
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
          "INV-2 alive forged rebirth records DISCONTINUITY");

      // Server-authorized rebirth with out-of-bounds or NaN coords is rejected
      P12CombatReports.authorizeRebirth(session);
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(900, Float.NaN, 0f, 0f)),
          null, null);
      check(session.scenePosition()[0] == 10f, "NaN rebirth rejected");
      check(FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.GEOMETRY, "NaN rebirth records GEOMETRY");

      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(900, 250_000f, 0f, 0f)),
          null, null);
      check(session.scenePosition()[0] == 10f, "out-of-bounds rebirth rejected");
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.GEOMETRY,
          "out-of-bounds rebirth records GEOMETRY");

      // Valid authorized rebirth succeeds and consumes token
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(900, 20f, 0f, 20f)),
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

  private static byte[] reviveRequestBody(String targetName) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(targetName))
        .u8(1)
        .u8(0)
        .u8(0)
        .toByteArray();
  }

  private static int queryReviveHistoryCount(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT count(*) FROM solo_revive_history WHERE character_id=" + characterId)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static int[] queryReviveStoneBalances(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT revive_stone_daily, revive_stone FROM game_character WHERE id="
                    + characterId)) {
      return rs.next() ? new int[] {rs.getInt(1), rs.getInt(2)} : new int[] {-1, -1};
    }
  }

  private static void verifyReviveAuthRadiusAndTerminalGuards() throws Exception {
    Path dir = Files.createTempDirectory("p12-revive-sec-");
    Path dbPath = dir.resolve("revive-sec.sqlite");
    Path resourceRoot = Path.of("resource-minimal").toAbsolutePath();
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session aliveCheater = new Session("p12-alive-cheater", ch, Stage.GAME);
    Session legitPlayer = new Session("p12-legit-revive", ch, Stage.GAME);
    Session failedStagePlayer = new Session("p12-failed-stage", ch, Stage.GAME);
    Session settledStagePlayer = new Session("p12-settled-stage", ch, Stage.GAME);
    try {
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      try (Database db = new Database(dbPath.toString())) {
        db.applySchema();
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.executeUpdate(
              "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER, Key TEXT, StatusType TEXT, Range TEXT)");
          st.executeUpdate(
              "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER, ClassType INTEGER, Id TEXT, BaseStatusId TEXT)");
          st.executeUpdate(
              "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
          st.executeUpdate(
              "CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
          st.executeUpdate(
              "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
          st.executeUpdate(
              "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL DEFAULT 0)");
          st.executeUpdate(
              "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
          st.executeUpdate(
              "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
          st.executeUpdate(
              "INSERT OR REPLACE INTO stage_combat_power_setting(key, value) VALUES"
                  + " ('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
                  + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
                  + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
          st.executeUpdate(
              "INSERT OR REPLACE INTO stage_combat_power_critical_requirement(level, required_rating) VALUES(20, 500.0)");
          st.executeUpdate(
              "INSERT INTO ClassInfo(row_id, ClassType, Id, BaseStatusId) VALUES(1, 1, 'WARRIOR', 'Strength')");
          st.executeUpdate(
              "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0");
          st.executeUpdate(
              "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0");
          st.executeUpdate(
              "INSERT INTO account(id,login,password_hash,publisher) VALUES(1,'revive_acc','h','t')");
          st.executeUpdate(
              "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,revive_stone_daily,revive_stone)"
                  + " VALUES(1,1,0,'ReviveHero',1,20,3,2)");
        }
        Constructor<GameContext> ctor =
            GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (GameContext ctx = ctor.newInstance(ServerConfig.load(), db)) {
          // 1. 存活满血态发送 OP_LOCAL_DEAD + OP_REBIRTH_POS(5000, 0, 5000) 100% 拒绝
          aliveCheater.characterId(1);
          aliveCheater.account("revive_acc");
          aliveCheater.villageEntry(false);
          aliveCheater.playerSerial(710);
          aliveCheater.combatPlayerHp(1000.0);
          aliveCheater.scenePosition(new float[] {100f, 0f, 100f});
          P12CombatReports.handle(
              db, aliveCheater, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), null, null);
          check(!P12CombatReports.stateOf(aliveCheater).dead, "存活满血态 OP_LOCAL_DEAD 不得置位 dead");
          check(
              P12CombatReports.stateOf(aliveCheater).deathPosition == null,
              "存活满血态 OP_LOCAL_DEAD 不得记录 deathPosition");
          P12CombatReports.handle(
              db,
              aliveCheater,
              new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(710, 5000f, 0f, 5000f)),
              null,
              null);
          check(aliveCheater.scenePosition()[0] == 100f, "存活假死瞬移不得修改 scenePosition.x");
          check(aliveCheater.scenePosition()[2] == 100f, "存活假死瞬移不得修改 scenePosition.z");
          check(
              FairPlayReportBridge.lastSignal(aliveCheater).kind() == Signal.Kind.DISCONTINUITY,
              "存活假死瞬移触发 DISCONTINUITY");

          // 城镇态 OP_LOCAL_DEAD 同样忽略
          aliveCheater.villageEntry(true);
          aliveCheater.combatPlayerHp(0.0);
          P12CombatReports.handle(
              db, aliveCheater, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), null, null);
          check(!P12CombatReports.stateOf(aliveCheater).dead, "城镇态 OP_LOCAL_DEAD 不得置位 dead");

          var emptyEquip = new org.jfzr.data.dao.EquipmentSnapshot(1L, List.of(), "revive-test");
          // 2. 合法死亡经 ReviveSync.handle 复活 -> 错误 serial 拒绝、超距拒绝、合理半径放行且 0 误报
          legitPlayer.characterId(1);
          legitPlayer.account("revive_acc");
          legitPlayer.villageEntry(false);
          legitPlayer.dungeonRunId("run-revive-legit");
          legitPlayer.playerSerial(711);
          legitPlayer.equipmentSnapshot(emptyEquip);
          legitPlayer.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
          legitPlayer.scenePosition(new float[] {100f, 0f, 100f});
          legitPlayer.combatPlayerHp(0.0);
          legitPlayer.stageRoom().metrics().hitTaken(true);
          P12CombatReports.handle(
              db, legitPlayer, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), null, null);
          check(P12CombatReports.stateOf(legitPlayer).dead, "权威血量归零后 OP_LOCAL_DEAD 置位 dead");

          ReviveSync.handle(ctx, legitPlayer, reviveRequestBody("ReviveHero"));
          check(P12CombatReports.stateOf(legitPlayer).rebirthAuthorized, "ReviveSync 签发 rebirthAuthorized");
          check(!P12CombatReports.stateOf(legitPlayer).dead, "ReviveSync 清理 state.dead 防止 OP_HEAL 误报");
          check(legitPlayer.combatPlayerHp() > 0.0, "ReviveSync 恢复权威血量");

          // 合理半径内且 serial 匹配 -> 放行且 FairPlay lastSignal 保持 OK
          P12CombatReports.handle(
              db,
              legitPlayer,
              new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(711, 250f, 20f, 200f)),
              null,
              null);
          check(legitPlayer.scenePosition()[0] == 250f, "合法复活合理半径内更新 scenePosition.x");
          check(legitPlayer.scenePosition()[1] == 20f, "合法复活合理半径内更新 scenePosition.y");
          check(legitPlayer.scenePosition()[2] == 200f, "合法复活合理半径内更新 scenePosition.z");
          check(!P12CombatReports.stateOf(legitPlayer).rebirthAuthorized, "合法复活消费一次性凭证");
          check(
              FairPlayReportBridge.lastSignal(legitPlayer) == Signal.OK,
              "合法复活合理半径内上报 OP_REBIRTH_POS 无 FairPlay 误报");

          // 再次授权后测试错误 serial 与超距坐标均被拒绝且不调用 recordWarp
          P12CombatReports.authorizeRebirth(legitPlayer);
          P12CombatReports.handle(
              db,
              legitPlayer,
              new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(999, 260f, 20f, 200f)),
              null,
              null);
          check(legitPlayer.scenePosition()[0] == 250f, "错误 serial 拒绝覆写 scenePosition");
          check(
              FairPlayReportBridge.lastSignal(legitPlayer).kind() == Signal.Kind.DISCONTINUITY,
              "错误 serial 触发 DISCONTINUITY");
          check(P12CombatReports.stateOf(legitPlayer).rebirthAuthorized, "错误 serial 拒绝不提前消耗凭证");

          // 水平超距 (> 500) 拒绝
          P12CombatReports.handle(
              db,
              legitPlayer,
              new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(711, 5000f, 20f, 200f)),
              null,
              null);
          check(legitPlayer.scenePosition()[0] == 250f, "水平超距复活拒绝覆写 scenePosition");
          check(
              FairPlayReportBridge.lastSignal(legitPlayer).kind() == Signal.Kind.DISCONTINUITY,
              "水平超距复活触发 DISCONTINUITY");

          // 垂直超距 (> 300) 拒绝
          P12CombatReports.handle(
              db,
              legitPlayer,
              new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(711, 260f, 400f, 200f)),
              null,
              null);
          check(legitPlayer.scenePosition()[1] == 20f, "垂直超距复活拒绝覆写 scenePosition");
          check(
              FairPlayReportBridge.lastSignal(legitPlayer).kind() == Signal.Kind.DISCONTINUITY,
              "垂直超距复活触发 DISCONTINUITY");

          // 确认拒绝未调用 recordWarp：随后发远距 OP_POSITION_SYNC 仍因旧基线 (250,20,200) 触发 DISCONTINUITY
          P12CombatReports.handle(
              db,
              legitPlayer,
              new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(711, 5005f, 20f, 200f, 50)),
              null,
              null);
          check(legitPlayer.scenePosition()[0] == 250f, "未调用 recordWarp 时远距同步仍被拦截");
          check(
              FairPlayReportBridge.lastSignal(legitPlayer).kind() == Signal.Kind.DISCONTINUITY,
              "未调用 recordWarp 时远距同步仍触发 DISCONTINUITY");

          // 3. 副本已失败 (stageFailed == true) 拒绝复活且不扣减次数/复活石
          int historyBefore = queryReviveHistoryCount(db, 1);
          int[] stonesBefore = queryReviveStoneBalances(db, 1);
          failedStagePlayer.characterId(1);
          failedStagePlayer.account("revive_acc");
          failedStagePlayer.villageEntry(false);
          failedStagePlayer.dungeonRunId("run-revive-failed");
          failedStagePlayer.playerSerial(712);
          failedStagePlayer.combatPlayerHp(0.0);
          failedStagePlayer.stageRoom().metrics().hitTaken(true);
          P12CombatReports.handle(
              db, failedStagePlayer, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
          check(P12CombatReports.stateOf(failedStagePlayer).stageFailed, "OP_STAGE_FAIL 置位 stageFailed");
          ReviveSync.handle(ctx, failedStagePlayer, reviveRequestBody("ReviveHero"));
          check(failedStagePlayer.combatPlayerHp() == 0.0, "副本失败态拒绝复活恢复血量");
          check(!P12CombatReports.stateOf(failedStagePlayer).rebirthAuthorized, "副本失败态不签发复活凭证");
          check(queryReviveHistoryCount(db, 1) == historyBefore, "副本失败态不扣减复活次数");
          int[] stonesAfterFail = queryReviveStoneBalances(db, 1);
          check(
              stonesAfterFail[0] == stonesBefore[0] && stonesAfterFail[1] == stonesBefore[1],
              "副本失败态不扣减复活石");

          // 4. 副本已结算 (settlementDone == true) 拒绝复活且不扣减次数/复活石
          settledStagePlayer.characterId(1);
          settledStagePlayer.account("revive_acc");
          settledStagePlayer.villageEntry(false);
          settledStagePlayer.dungeonRunId("run-revive-settled");
          settledStagePlayer.playerSerial(713);
          settledStagePlayer.combatPlayerHp(0.0);
          settledStagePlayer.stageRoom().metrics().hitTaken(true);
          Field settlementField = StageCombatState.class.getDeclaredField("settlement");
          settlementField.setAccessible(true);
          Object settlementState = settlementField.get(settledStagePlayer.stageRoom().combat());
          Method publishMethod = settlementState.getClass().getDeclaredMethod("publish");
          publishMethod.setAccessible(true);
          publishMethod.invoke(settlementState);
          check(settledStagePlayer.stageRoom().combat().settlementDone(), "settlementDone 已置位");
          ReviveSync.handle(ctx, settledStagePlayer, reviveRequestBody("ReviveHero"));
          check(settledStagePlayer.combatPlayerHp() == 0.0, "副本已结算态拒绝复活恢复血量");
          check(!P12CombatReports.stateOf(settledStagePlayer).rebirthAuthorized, "副本已结算态不签发复活凭证");
          check(queryReviveHistoryCount(db, 1) == historyBefore, "副本已结算态不扣减复活次数");
          int[] stonesAfterSettle = queryReviveStoneBalances(db, 1);
          check(
              stonesAfterSettle[0] == stonesBefore[0] && stonesAfterSettle[1] == stonesBefore[1],
              "副本已结算态不扣减复活石");
        }
      }
    } finally {
      ch.finishAndReleaseAll();
      P12CombatReports.clearState(aliveCheater);
      P12CombatReports.clearState(legitPlayer);
      P12CombatReports.clearState(failedStagePlayer);
      P12CombatReports.clearState(settledStagePlayer);
      org.jfzr.protocol.NpcClassifier.bindDatabase(null);
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static BuffTickScheduler.FloorEffect testFloor(int ownerSerial, int floorSerial, long endTimeMs) {
    return new BuffTickScheduler.FloorEffect(
        ownerSerial, floorSerial, "FLOOR_" + ownerSerial + "_" + floorSerial,
        10.0F, 0.0F, 10.0F, 1.0F, 0.0F, 0.0F, endTimeMs, true);
  }

  private static void verifyBuffFloorLifecycleCleanup() {
    BuffTickScheduler.BuffSpec localSpec =
        new BuffTickScheduler.BuffSpec(
            "BUFF_LOCAL", "Combat", 1, 1, 60_000L, 0L, 0.0, 0.0, Map.of("Atk", 10.0), true, false);
    BuffTickScheduler.BuffSpec globalSpec =
        new BuffTickScheduler.BuffSpec(
            "BUFF_GLOBAL", "Aura", 1, 1, 60_000L, 0L, 0.0, 0.0, Map.of("Def", 5.0), true, true);

    Session playerA = new Session("p12-lifecycle-a", null, Stage.GAME);
    playerA.playerSerial(801);
    Session playerB = new Session("p12-lifecycle-b", null, Stage.GAME);
    playerB.playerSerial(802);
    Session unselected = new Session("p12-lifecycle-zero", null, Stage.GAME);
    unselected.playerSerial(0);

    BuffTickScheduler buffs = new BuffTickScheduler(null, null);
    long now = System.currentTimeMillis();
    long floorEnd = now + 60_000L;

    // 1. Direct removeFloorsByOwner + activeFloors(Long.MAX_VALUE) compatibility
    buffs.addFloor(testFloor(801, 1, floorEnd));
    buffs.addFloor(testFloor(801, 2, floorEnd));
    buffs.addFloor(testFloor(802, 1, floorEnd));
    buffs.addFloor(testFloor(0, 1, floorEnd));
    check(buffs.removeFloorsByOwner(801) == 2, "removeFloorsByOwner removes exact count for owner A");
    check(buffs.removeFloorsByOwner(801) == 0, "removeFloorsByOwner returns 0 when none left");
    check(buffs.activeFloors(now).size() == 2, "removeFloorsByOwner preserves owner B and serial=0 floors");
    check(buffs.activeFloors(Long.MAX_VALUE).size() == 2, "activeFloors(Long.MAX_VALUE) keeps active floors");

    // 2. OP_RENEW_SECTOR clears only player A's floors, preserving player B and serial=0
    buffs.applyBuff(801, 801, localSpec, now);
    buffs.applyBuff(801, 801, globalSpec, now);
    buffs.applyBuff(802, 802, localSpec, now);
    buffs.applyBuff(802, 802, globalSpec, now);
    buffs.addFloor(testFloor(801, 10, floorEnd));
    buffs.addFloor(testFloor(801, 11, floorEnd));
    P12CombatReports.handle(unselected, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), buffs, null);
    P12CombatReports.handle(null, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), buffs, null);
    check(
        buffs.activeFloors(now).stream().anyMatch(f -> f.ownerSerial() == 0),
        "OP_RENEW_SECTOR with null/serial<=0 preserves serial=0 floor");
    P12CombatReports.handle(playerA, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), buffs, null);
    check(
        buffs.activeFloors(now).stream().noneMatch(f -> f.ownerSerial() == 801),
        "OP_RENEW_SECTOR clears player A floors immediately");
    check(buffs.activeBuffs(801, now).size() == 2, "OP_RENEW_SECTOR keeps player A buffs");
    check(
        buffs.activeFloors(now).stream().anyMatch(f -> f.ownerSerial() == 802),
        "OP_RENEW_SECTOR preserves player B floor");
    check(buffs.activeBuffs(802, now).size() == 2, "OP_RENEW_SECTOR preserves player B buffs");

    // 3. OP_LOCAL_DEAD clears player A non-global buffs & floors, preserves global buff & player B
    playerA.combatPlayerHp(0.0);
    buffs.addFloor(testFloor(801, 20, floorEnd));
    P12CombatReports.handle(playerA, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
    check(
        buffs.activeFloors(now).stream().noneMatch(f -> f.ownerSerial() == 801),
        "OP_LOCAL_DEAD clears player A floors immediately");
    check(
        buffs.activeBuffs(801, now).size() == 1
            && "BUFF_GLOBAL".equals(buffs.activeBuffs(801, now).get(0).buffId()),
        "OP_LOCAL_DEAD clears non-global buff and keeps global buff");
    check(
        buffs.activeFloors(now).stream().anyMatch(f -> f.ownerSerial() == 802),
        "OP_LOCAL_DEAD preserves player B floor");
    check(buffs.activeBuffs(802, now).size() == 2, "OP_LOCAL_DEAD preserves player B buffs");

    // 4. OP_STAGE_FAIL clears player A non-global buffs & floors, preserves global buff & player B
    buffs.applyBuff(801, 801, localSpec, now);
    buffs.addFloor(testFloor(801, 30, floorEnd));
    P12CombatReports.handle(playerA, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), buffs, null);
    check(
        buffs.activeFloors(now).stream().noneMatch(f -> f.ownerSerial() == 801),
        "OP_STAGE_FAIL clears player A floors immediately");
    check(
        buffs.activeBuffs(801, now).size() == 1
            && "BUFF_GLOBAL".equals(buffs.activeBuffs(801, now).get(0).buffId()),
        "OP_STAGE_FAIL clears non-global buff and keeps global buff");
    check(
        buffs.activeFloors(now).stream().anyMatch(f -> f.ownerSerial() == 802),
        "OP_STAGE_FAIL preserves player B floor");
    check(buffs.activeBuffs(802, now).size() == 2, "OP_STAGE_FAIL preserves player B buffs");

    // 5. clearState removes player A buffs (including global), HP, and floors from defaultBuffScheduler
    BuffTickScheduler defaultSched = new BuffTickScheduler(null, null);
    P12CombatReports.bindDefaultBuffScheduler(defaultSched);
    try {
      defaultSched.setActorHp(801, 500.0, 1000.0);
      defaultSched.setActorHp(802, 600.0, 1000.0);
      defaultSched.setActorHp(0, 100.0, 100.0);
      defaultSched.applyBuff(801, 801, localSpec, now);
      defaultSched.applyBuff(801, 801, globalSpec, now);
      defaultSched.applyBuff(802, 802, localSpec, now);
      defaultSched.applyBuff(802, 802, globalSpec, now);
      defaultSched.applyBuff(0, 0, localSpec, now);
      defaultSched.addFloor(testFloor(801, 40, floorEnd));
      defaultSched.addFloor(testFloor(802, 41, floorEnd));
      defaultSched.addFloor(testFloor(0, 42, floorEnd));

      P12CombatReports.clearState(null);
      P12CombatReports.clearState(unselected);
      check(defaultSched.actorHp(0) == 100.0, "clearState(null/serial<=0) preserves serial=0 HP");
      check(defaultSched.activeBuffs(0, now).size() == 1, "clearState(null/serial<=0) preserves serial=0 buff");
      check(
          defaultSched.activeFloors(now).stream().anyMatch(f -> f.ownerSerial() == 0),
          "clearState(null/serial<=0) preserves serial=0 floor");

      P12CombatReports.clearState(playerA);
      check(defaultSched.actorHp(801) == -1.0, "clearState removes player A HP");
      check(defaultSched.activeBuffs(801, now).isEmpty(), "clearState removes all player A buffs");
      check(
          defaultSched.activeFloors(now).stream().noneMatch(f -> f.ownerSerial() == 801),
          "clearState removes all player A floors");
      check(defaultSched.actorHp(802) == 600.0, "clearState preserves player B HP");
      check(defaultSched.activeBuffs(802, now).size() == 2, "clearState preserves player B buffs");
      check(
          defaultSched.activeFloors(now).stream().anyMatch(f -> f.ownerSerial() == 802),
          "clearState preserves player B floor");
    } finally {
      P12CombatReports.clearState(playerB);
      P12CombatReports.bindDefaultBuffScheduler(null);
    }
  }

  private static void verifyBuffUplinkOwnershipAndFloorOverflowGuards() {
    Session attacker = new Session("p12-buff-attacker", null, Stage.GAME);
    attacker.playerSerial(1001);
    Session victim = new Session("p12-buff-victim", null, Stage.GAME);
    victim.playerSerial(2001);
    Session unbound = new Session("p12-buff-unbound", null, Stage.GAME);
    List<Packet> emitted = new ArrayList<>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, emitted::add, null)) {
      long nowMs = System.currentTimeMillis();
      BuffTickScheduler.BuffSpec normalBuff =
          new BuffTickScheduler.BuffSpec(
              "V_Shield", "DEF", 1, 2, 60_000L, 0L, 0.0, 0.0, Map.of(), true, false);
      BuffTickScheduler.BuffSpec globalBuff =
          new BuffTickScheduler.BuffSpec(
              "V_Aura", "GLOBAL", 1, 1, 60_000L, 0L, 0.0, 0.0, Map.of(), true, true);
      BuffTickScheduler.BuffSnapshot victimShield = buffs.applyBuff(2001, 2001, normalBuff, nowMs);
      buffs.applyBuff(2001, 2001, globalBuff, nowMs);
      check(
          buffs.tryAddFloor(
              new BuffTickScheduler.FloorEffect(
                  2001, 10, "V_Floor", 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, nowMs + 60_000L, true)),
          "victim baseline floor added");
      int baselineEmitted = emitted.size();

      // 1. Null / unbound sessions (playerSerial <= 0) must be rejected with zero mutation
      byte[] detachVictimAll = new PacketWriter().u32(2001).u8(1).toByteArray();
      byte[] addVictimInfFloor =
          addFloorNativeBody(
              2001, 10, "HACK", 0, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, Float.POSITIVE_INFINITY);
      P12CombatReports.handle(null, new Packet(P12CombatReports.OP_DETACH_ALL, detachVictimAll), buffs, null);
      P12CombatReports.handle(unbound, new Packet(P12CombatReports.OP_DETACH_ALL, detachVictimAll), buffs, null);
      P12CombatReports.handle(null, new Packet(P12CombatReports.OP_ADD_FLOOR, addVictimInfFloor), buffs, null);
      P12CombatReports.handle(unbound, new Packet(P12CombatReports.OP_ADD_FLOOR, addVictimInfFloor), buffs, null);
      check(buffs.activeBuffs(2001, nowMs).size() == 2, "null/unbound sessions cannot detach victim buffs");
      check(buffs.activeFloors(nowMs).size() == 1, "null/unbound sessions cannot mutate floors");
      check(emitted.size() == baselineEmitted, "null/unbound rejection emits zero 0x7E42 broadcasts");
      check(P12CombatReports.stateOf(unbound).buffDetachCount == 0
          && P12CombatReports.stateOf(unbound).floorOpCount == 0,
          "null/unbound rejection does not increment counters");

      // 2. Cross-actor IDOR across all 7 buff/floor opcodes (attacker 1001 targeting victim 2001)
      P12CombatReports.handle(attacker, new Packet(P12CombatReports.OP_DETACH_ALL, detachVictimAll), buffs, null);
      P12CombatReports.handle(
          attacker,
          new Packet(
              P12CombatReports.OP_DETACH_BY_ID,
              new PacketWriter().u32(2001).bytes(RoleListBuilder.wstr("V_Shield")).u16(1).toByteArray()),
          buffs,
          null);
      P12CombatReports.handle(
          attacker,
          new Packet(
              P12CombatReports.OP_DETACH,
              new PacketWriter().u32(2001).u32(victimShield.buffSerial()).toByteArray()),
          buffs,
          null);
      P12CombatReports.handle(
          attacker,
          new Packet(
              P12CombatReports.OP_DETACH_BY_CAT,
              new PacketWriter().u32(2001).bytes(RoleListBuilder.wstr("DEF")).toByteArray()),
          buffs,
          null);
      P12CombatReports.handle(attacker, new Packet(P12CombatReports.OP_ADD_FLOOR, addVictimInfFloor), buffs, null);
      P12CombatReports.handle(
          attacker,
          new Packet(
              P12CombatReports.OP_CHANGE_FLOOR,
              changeFloorNativeBody(2001, 10, 99.0F, 99.0F, 99.0F, 1.0F, 0.0F, 0.0F)),
          buffs,
          null);
      P12CombatReports.handle(
          attacker,
          new Packet(P12CombatReports.OP_REMOVE_FLOOR, removeFloorNativeBody(2001, 10)),
          buffs,
          null);
      check(buffs.activeBuffs(2001, nowMs).size() == 2, "cross-actor buff detach opcodes rejected");
      List<BuffTickScheduler.FloorEffect> victimFloors = buffs.activeFloors(nowMs);
      check(
          victimFloors.size() == 1
              && victimFloors.get(0).ownerSerial() == 2001
              && victimFloors.get(0).posX() == 0.0F,
          "cross-actor floor add/change/remove opcodes rejected without modifying victim floor");
      check(emitted.size() == baselineEmitted, "cross-actor IDOR emits zero 0x7E42 broadcasts");
      check(P12CombatReports.stateOf(attacker).buffDetachCount == 0
          && P12CombatReports.stateOf(attacker).floorOpCount == 0,
          "cross-actor IDOR does not increment attacker counters");

      // 3. Self OP_DETACH_ALL with includeGlobal=1 detaches only non-global buff
      P12CombatReports.handle(victim, new Packet(P12CombatReports.OP_DETACH_ALL, detachVictimAll), buffs, null);
      List<BuffTickScheduler.BuffSnapshot> victimRemaining = buffs.activeBuffs(2001, nowMs);
      check(
          victimRemaining.size() == 1 && "V_Aura".equals(victimRemaining.get(0).buffId()),
          "self OP_DETACH_ALL(includeGlobal=1) preserves global buff");
      check(P12CombatReports.stateOf(victim).buffDetachCount == 1, "self OP_DETACH_ALL counted non-global detach");

      // 4. Rotating 4096 spoofed owners cannot fill global floor pool; victim still writes normally
      for (int i = 0; i < 4096; i++) {
        byte[] spoofFloor =
            addFloorNativeBody(
                3000 + i, 1, "SPOOF_" + i, 0, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, 30.0F);
        P12CombatReports.handle(attacker, new Packet(P12CombatReports.OP_ADD_FLOOR, spoofFloor), buffs, null);
      }
      check(buffs.activeFloors(nowMs).size() == 1, "4096 spoofed-owner floors add zero entries to pool");
      check(P12CombatReports.stateOf(attacker).floorOpCount == 0, "spoofed-owner floors do not increment floorOpCount");

      byte[] victimLegitFloor =
          addFloorNativeBody(2001, 11, "V_Floor_2", 0, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, 30.0F);
      P12CombatReports.handle(victim, new Packet(P12CombatReports.OP_ADD_FLOOR, victimLegitFloor), buffs, null);
      check(buffs.activeFloors(nowMs).size() == 2, "victim legitimate floor succeeds after spoof storm");
      check(P12CombatReports.stateOf(victim).floorOpCount == 1, "victim legitimate floor increments floorOpCount");

      // 5. Attacker own-serial 64 floor cap: 64 succeed, 65th rejected without incrementing floorOpCount
      for (int i = 0; i < 64; i++) {
        byte[] ownFloor =
            addFloorNativeBody(
                1001, i, "A_Floor_" + i, 0, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, 30.0F);
        P12CombatReports.handle(attacker, new Packet(P12CombatReports.OP_ADD_FLOOR, ownFloor), buffs, null);
      }
      long attackerFloors = buffs.activeFloors(nowMs).stream().filter(f -> f.ownerSerial() == 1001).count();
      check(attackerFloors == 64L, "attacker accepted up to 64 own floors");
      check(P12CombatReports.stateOf(attacker).floorOpCount == 64, "floorOpCount tracks 64 accepted floors");

      byte[] floor65 =
          addFloorNativeBody(1001, 999, "A_Floor_65", 0, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, 30.0F);
      P12CombatReports.handle(attacker, new Packet(P12CombatReports.OP_ADD_FLOOR, floor65), buffs, null);
      long attackerFloorsAfter65 =
          buffs.activeFloors(nowMs).stream().filter(f -> f.ownerSerial() == 1001).count();
      check(attackerFloorsAfter65 == 64L, "65th own floor rejected at quota");
      check(P12CombatReports.stateOf(attacker).floorOpCount == 64, "rejected 65th floor does not increment floorOpCount");

      // 6. Invalid durations (+Inf, -Inf, NaN, -1, 0, 601) and bad floorId rejected without deleting existing floor
      float[] badDurations = {
          Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN, -1.0F, 0.0F, 601.0F
      };
      for (float badDur : badDurations) {
        byte[] badDurPkt =
            addFloorNativeBody(
                1001, 0, "A_Floor_BadDur", 0, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, badDur);
        P12CombatReports.handle(attacker, new Packet(P12CombatReports.OP_ADD_FLOOR, badDurPkt), buffs, null);
      }
      byte[] emptyIdPkt =
          addFloorNativeBody(1001, 0, "", 0, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, 10.0F);
      byte[] oversizedIdPkt =
          addFloorNativeBody(1001, 0, "X".repeat(129), 0, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, 10.0F);
      P12CombatReports.handle(attacker, new Packet(P12CombatReports.OP_ADD_FLOOR, emptyIdPkt), buffs, null);
      P12CombatReports.handle(attacker, new Packet(P12CombatReports.OP_ADD_FLOOR, oversizedIdPkt), buffs, null);

      boolean floorZeroPreserved = buffs.activeFloors(nowMs).stream()
          .anyMatch(f -> f.ownerSerial() == 1001 && f.floorSerial() == 0 && "A_Floor_0".equals(f.floorId()));
      check(floorZeroPreserved, "invalid dur/floorId never deletes or overwrites existing floor");
      check(P12CombatReports.stateOf(attacker).floorOpCount == 64, "invalid dur/floorId never increments floorOpCount");

      // 7. Direct tryAddFloor with endTimeMs <= 0 returns false without deleting existing floor
      check(
          !buffs.tryAddFloor(
              new BuffTickScheduler.FloorEffect(
                  1001, 0, "A_Floor_Neg", 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, -1L, true)),
          "tryAddFloor rejects endTimeMs <= 0");
      check(
          buffs.activeFloors(nowMs).stream()
              .anyMatch(f -> f.ownerSerial() == 1001 && f.floorSerial() == 0 && "A_Floor_0".equals(f.floorId())),
          "tryAddFloor with endTimeMs <= 0 preserves existing floor");
    } finally {
      P12CombatReports.clearState(attacker);
      P12CombatReports.clearState(victim);
      P12CombatReports.clearState(unbound);
    }
  }

  private static String watchableRoomState(Database db, long roomNumber) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement();
        var exists = st.executeQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='g12_watchable_stage_room'")) {
      if (!exists.next()) {
        return null;
      }
      try (var ps = conn.prepareStatement(
          "SELECT state FROM g12_watchable_stage_room WHERE room_number = ?")) {
        ps.setLong(1, roomNumber);
        try (var rs = ps.executeQuery()) {
          return rs.next() ? rs.getString(1) : null;
        }
      }
    }
  }

  private static boolean throwsNpeOnNullHandler(
      UnifiedOpcodeDispatcher.Target<GameHandler> target, Session session, int opcode)
      throws Exception {
    try {
      target.action().run(null, session, new Packet(opcode, new byte[0]));
      return false;
    } catch (NullPointerException expected) {
      return true;
    }
  }

  private static void verifySec01ClockSlopeAndResourceWindowHardening() throws Exception {
    // 1. CASE 3A: 20x clock acceleration + 1ms rollback triggers CLOCK in first 6s window
    var world = new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {});
    var bounds =
        new MovementConsistencyValidator.Bounds(
            new Vec(-10_000, -1_000, -10_000), new Vec(10_000, 1_000, 10_000));
    var auth = new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 120.0, 1000L);
    var clockValidator = new MovementConsistencyValidator(world, bounds);
    check(
        clockValidator.observe(
                0L, 0L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.STAGE_ENTRY)
            == Signal.OK,
        "SEC-01 3A anchor");
    check(
        clockValidator.observe(
                5000L, 100_000L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE)
            == Signal.OK,
        "SEC-01 3A 20x advance inside window");
    Signal clockSig =
        clockValidator.observe(
            6000L, 99_999L, Vec.ZERO, 0.0, auth, MovementConsistencyValidator.Transition.NONE);
    check(clockSig.kind() == Signal.Kind.CLOCK, "SEC-01 3A 1ms rollback cannot bypass 6s drift");

    // 2. CASE 3B & 3C via FairPlayReportBridge and P12CombatReports under enforceReports=true
    Path dir = Files.createTempDirectory("p12-sec01-3bc-");
    Path dbPath = dir.resolve("sec01_3bc.sqlite");
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    Session session = new Session("p12-sec01-3bc", null, Stage.GAME);
    session.characterId(601);
    session.account("sec01_3bc_tester");
    session.playerSerial(1601);
    session.actorStatusValues(Map.of("MaxHp", 10_000.0, "MaxMp", 10_000.0));
    session.combatPlayerHp(1_000.0);
    session.combatPlayerMp(0.0);
    try (Database db = new Database(dbPath.toString())) {
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");

      check(
          FairPlayReportBridge.checkPosition(db, session, new float[] {0f, 0f, 0f}, 1000L)
              == Signal.OK,
          "SEC-01 3B ground anchor");
      int flightCount = 0;
      for (int step = 1; step <= 50; step++) {
        Signal s =
            FairPlayReportBridge.checkPosition(
                db, session, new float[] {step * 4.5f, step * 2.0f, 0f}, 1000L + step * 50L);
        if (s.kind() == Signal.Kind.FLIGHT) {
          flightCount++;
        }
      }
      check(flightCount > 0, "SEC-01 3B air-slope 50 steps triggers FLIGHT");

      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_HEAL, healBody(1601, 5_000L)), null, null);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "SEC-01 3C first 50% heal ok");
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_HEAL, healBody(1601, 5_000L)), null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.HP,
          "SEC-01 3C second 50% heal within 2s triggers HP");
      check(session.combatPlayerHp() == 6_000.0, "SEC-01 3C second 50% heal blocked");

      int[] serials = new int[20];
      int[] deltas = new int[20];
      for (int i = 0; i < 20; i++) {
        serials[i] = 1601;
        deltas[i] = 500;
      }
      P12CombatReports.handle(
          db,
          session,
          new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, mpBatchBody(serials, deltas)),
          null,
          null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.RESOURCE,
          "SEC-01 3C single packet 20x +500 MP triggers RESOURCE");
      check(session.combatPlayerMp() == 0.0, "SEC-01 3C spoofed MP batch rejected atomically");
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

  private static void verifyHitRateLimitEvictionAndRangeFailClosed() throws Exception {
    // 1. HitFeedbackValidator.claimPair rejects non-positive & self-attack serials
    var validator = new HitFeedbackValidator();
    long t0 = 10_000_000_000L;
    check(!validator.claimPair(0, 2001, t0), "claimPair rejects attacker == 0");
    check(!validator.claimPair(-1, 2001, t0), "claimPair rejects attacker < 0");
    check(!validator.claimPair(1001, 0, t0), "claimPair rejects target == 0");
    check(!validator.claimPair(1001, -5, t0), "claimPair rejects target < 0");
    check(!validator.claimPair(1001, 1001, t0), "claimPair rejects self-attack attacker == target");
    check(!validator.claimPair(1001, 2001, t0, 0L), "claimPair rejects non-positive window");

    // 2. Active-window full-capacity protection for claimPair (8192 limit)
    check(validator.claimPair(1001, 2001, t0), "real pair (1001, 2001) claimed");
    long withinWindow = t0 + 50_000_000L;
    for (int i = 0; i < 8191; i++) {
      check(
          validator.claimPair(5000 + i, 90000 + i, withinWindow),
          "fill pair capacity slot " + i);
    }
    check(
        !validator.claimPair(99999, 88888, withinWindow),
        "8193rd pair within active window rejected fail-closed");
    check(
        !validator.claimPair(1001, 2001, withinWindow),
        "real pair (1001, 2001) not evicted and still rate-limited within 100ms");
    long afterRealWindow = t0 + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS;
    check(
        validator.claimPair(99999, 88888, afterRealWindow),
        "after oldest entry expires, new pair can evict oldest and succeed");
    check(
        validator.claimPair(1001, 2001, afterRealWindow + 50_000_000L),
        "real pair can be claimed again after window expires");

    // 2b. Same active-window full-capacity protection for claimBasic
    var basicValidator = new HitFeedbackValidator();
    check(basicValidator.claimBasic(2001, t0), "real basic target 2001 claimed");
    for (int i = 0; i < 8191; i++) {
      check(
          basicValidator.claimBasic(10000 + i, withinWindow),
          "fill basic capacity slot " + i);
    }
    check(
        !basicValidator.claimBasic(99999, withinWindow),
        "8193rd basic target within active window rejected fail-closed");
    check(
        !basicValidator.claimBasic(2001, withinWindow),
        "real basic target 2001 not evicted within 100ms");
    check(
        basicValidator.claimBasic(99999, afterRealWindow),
        "after oldest basic entry expires, new target can evict and succeed");

    // 3. StageProjectileContact.projectileContactAllowed & verifyHitRange fail-closed checks
    StageCombatState room = new StageCombatState();
    check(!room.verifyHitRange(null, new Vec(0, 0, 0), 250.0, 100L), "verifyHitRange null origin fails closed");
    check(!room.verifyHitRange(new Vec(0, 0, 0), null, 250.0, 100L), "verifyHitRange null target fails closed");

    Field geometryField = StageCombatState.class.getDeclaredField("geometry");
    geometryField.setAccessible(true);
    EncounterGeometry geometry = (EncounterGeometry) geometryField.get(room);
    Method contactAllowed =
        Class.forName("org.jfzr.protocol.StageProjectileContact")
            .getDeclaredMethod(
                "projectileContactAllowed",
                StageCombatState.class,
                Session.class,
                boolean.class,
                int.class,
                double.class,
                long.class);
    contactAllowed.setAccessible(true);

    String prevReportEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    try {
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "false");
      check(!FairPlayReportBridge.enforceReportsEnabled(), "enforceReports is false for range fail-closed check");

      Session session = new Session("p12-range-fc", null, Stage.GAME);
      session.villageEntry(false);
      session.identityFrameSent(true);
      session.playerSerial(707);
      // Even if client scenePosition is set, unanchored EncounterGeometry must fail closed
      session.scenePosition(new float[] {0f, 0f, 0f});
      session.sceneDirection(new float[] {1f, 0f, 0f});
      session.lootPosition(9001, new float[] {50f, 0f, 0f});
      check(
          !(boolean) contactAllowed.invoke(null, room, session, true, 9001, 100.0, t0),
          "unanchored player position fails closed");

      // Anchor and move to exact world origin (0, 0, 0)
      geometry.observe(
          session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(707, 0f, 0f, 0f, 1000)), t0);
      long t1 = t0 + 100_000_000L;
      geometry.observe(
          session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(707, 0f, 0f, 0f, 1100)), t1);
      check(
          geometry.latestAcceptedPosition(t1, 2_000_000_000L) != null,
          "player anchored at world origin (0, 0, 0)");

      // Target at (0, 0, 0) fails closed via unified resolveTargetPosition; non-zero in-range target allowed
      session.lootPosition(9001, new float[] {0f, 0f, 0f});
      check(
          !(boolean) contactAllowed.invoke(null, room, session, true, 9001, 100.0, t1),
          "zero (0, 0, 0) target fails closed in unified projectileContactAllowed");
      session.lootPosition(9001, new float[] {50f, 0f, 0f});
      check(
          (boolean) contactAllowed.invoke(null, room, session, true, 9001, 100.0, t1),
          "in-range target from world origin (0, 0, 0) allowed");

      // Out-of-range target from world origin (0, 0, 0) blocked even when enforceReports=false
      session.lootPosition(9002, new float[] {5000f, 0f, 0f});
      check(
          !(boolean) contactAllowed.invoke(null, room, session, true, 9002, 100.0, t1),
          "out-of-range from origin rejected even when enforceReports=false");

      // Missing / non-finite target coordinates fail closed
      check(
          !(boolean) contactAllowed.invoke(null, room, session, true, 9999, 100.0, t1),
          "missing npc lootPosition fails closed");
      session.lootPosition(9003, new float[] {Float.NaN, 0f, 0f});
      check(
          !(boolean) contactAllowed.invoke(null, room, session, true, 9003, 100.0, t1),
          "NaN npc lootPosition fails closed");
    } finally {
      if (prevReportEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevReportEnforce);
      }
    }

    // 4. recordIntegrityViolation isolates fallback DB write failure without throwing
    Path dir = Files.createTempDirectory("p12-faulty-db-");
    Path dbPath = dir.resolve("faulty.sqlite");
    Session faultySession = new Session("p12-faulty-db-session", null, Stage.GAME);
    faultySession.account("faulty_db_acct");
    faultySession.characterId(777);
    try {
      Database db = new Database(dbPath.toString());
      // Pre-warm scorer cache so decision != null before closing DB
      var warmupPolicy = new org.jfzr.fairplay.FairPlayEnforcementEngine.Policy(10, 30, 60, 100, 30000);
      FairPlayRiskRegistry.engineFor(db, faultySession.account(), faultySession.characterId(), warmupPolicy);
      // Drop both ban and observation tables so both enforceDecision and fallback SessionObservations.add fail
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute("DROP TABLE IF EXISTS p9_fairplay_bans");
        st.execute("DROP TABLE IF EXISTS p9_fairplay_evidence");
        st.execute("DROP TABLE IF EXISTS p9_fairplay_observations");
      }
      db.close();

      Field combatDbField = StageCombatState.class.getDeclaredField("combatDb");
      combatDbField.setAccessible(true);
      combatDbField.set(room, db);
      Method recordViolation =
          Class.forName("org.jfzr.protocol.StageProjectileContact")
              .getDeclaredMethod(
                  "recordIntegrityViolation", StageCombatState.class, Session.class, Signal.class);
      recordViolation.setAccessible(true);
      recordViolation.invoke(null, room, faultySession, new Signal(Signal.Kind.RANGE, 50, 9000, 4000, false));
      check(
          !SessionObservations.list(db).isEmpty(),
          "recordIntegrityViolation fell back to SessionObservations without throwing on faulty combatDb");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static byte[] addFloorNativeBody(
      int creator, int serial, String infoId, int floorPointCount,
      float px, float py, float pz, float dx, float dy, float dz, float duration) {
    PacketWriter w =
        new PacketWriter()
            .u16(12769).u16(54659) // Key struct_hdr
            .u32(creator).u32(serial)
            .u16(54126).u16(28574) // Floor struct_hdr
            .bytes(RoleListBuilder.wstr(infoId))
            .u32(0x1234) // InfoHash
            .u16(29266).u16(14652).u32(floorPointCount); // FloorPoints array
    for (int i = 0; i < floorPointCount; i++) {
      w.f32(1.0F).f32(2.0F);
    }
    return w.f32(0.0F).f32(10.0F) // HeightRange
        .f32(px).f32(pz) // Center
        .f32(5.0F) // Radius
        .u16(17938).u16(7199) // Effect struct_hdr
        .f32(px).f32(py).f32(pz) // Position
        .f32(dx).f32(dy).f32(dz) // Direction
        .f32(1.0F).f32(1.0F).f32(1.0F) // Scale
        .u8(0) // Following
        .f32(duration) // Duration
        .toByteArray();
  }

  private static byte[] changeFloorNativeBody(
      int creator, int serial, float px, float py, float pz, float dx, float dy, float dz) {
    return new PacketWriter()
        .u16(12769).u16(54659)
        .u32(creator).u32(serial)
        .f32(px).f32(py).f32(pz)
        .f32(dx).f32(dy).f32(dz)
        .toByteArray();
  }

  private static byte[] removeFloorNativeBody(int creator, int serial) {
    return new PacketWriter().u16(12769).u16(54659).u32(creator).u32(serial).toByteArray();
  }

  private static void verifyDeathRebirthOwnershipAndRadiusHardening() throws Exception {
    Path dir = Files.createTempDirectory("p12-death-rebirth-hardening-");
    Path dbPath = dir.resolve("death.sqlite");
    String prevRequireToken = System.getProperty(P12CombatReports.REBIRTH_REQUIRE_TOKEN_PROP);
    Session session = new Session("p12-death-hardening", null, Stage.GAME);
    session.characterId(501);
    session.account("death_tester");
    session.playerSerial(1100);
    session.combatPlayerHp(500.0);
    session.scenePosition(new float[] {100.0F, 0.0F, 100.0F});
    try (Database db = new Database(dbPath.toString());
        BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      BuffTickScheduler.BuffSpec nonGlobal =
          new BuffTickScheduler.BuffSpec("B_Atk", "ATK", 1, 1, 60_000L, 0L, 0, 0, Map.of(), true, false);
      buffs.applyBuff(1100, 1100, nonGlobal, System.currentTimeMillis());

      // Alive player forging OP_LOCAL_DEAD is rejected and buffs remain intact
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
      check(!P12CombatReports.stateOf(session).dead, "alive OP_LOCAL_DEAD keeps dead=false");
      check(P12CombatReports.stateOf(session).deathPosition == null, "alive OP_LOCAL_DEAD leaves deathPosition null");
      check(buffs.activeBuffs(1100, System.currentTimeMillis()).size() == 1, "alive OP_LOCAL_DEAD keeps non-global buff");

      // Subsequent OP_REBIRTH_POS while alive is rejected with DISCONTINUITY
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1100, 5000f, 0f, 5000f)),
          buffs, null);
      check(session.scenePosition()[0] == 100.0F, "alive OP_REBIRTH_POS after forged death rejected");
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
          "alive OP_REBIRTH_POS after forged death records DISCONTINUITY");

      // Zero HP allows OP_LOCAL_DEAD
      session.combatPlayerHp(0.0);
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
      check(P12CombatReports.stateOf(session).dead, "zero-HP OP_LOCAL_DEAD sets dead=true");
      check(buffs.activeBuffs(1100, System.currentTimeMillis()).isEmpty(), "zero-HP OP_LOCAL_DEAD detaches non-global buff");

      // Mismatched serial in OP_REBIRTH_POS rejected
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(2200, 110f, 0f, 100f)),
          buffs, null);
      check(P12CombatReports.stateOf(session).dead, "foreign serial OP_REBIRTH_POS rejected");
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
          "foreign serial OP_REBIRTH_POS records DISCONTINUITY");

      // Dead without token cannot teleport far from deathPosition
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1100, 5000f, 0f, 100f)),
          buffs, null);
      check(P12CombatReports.stateOf(session).dead, "far unauthorized OP_REBIRTH_POS rejected");
      check(session.scenePosition()[0] == 100.0F, "far unauthorized OP_REBIRTH_POS keeps position");

      // Strict token mode blocks even in-place rebirth without token
      System.setProperty(P12CombatReports.REBIRTH_REQUIRE_TOKEN_PROP, "true");
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1100, 110f, 0f, 100f)),
          buffs, null);
      check(P12CombatReports.stateOf(session).dead, "token-required mode blocks local radius rebirth");
      System.clearProperty(P12CombatReports.REBIRTH_REQUIRE_TOKEN_PROP);

      // Unauthorized OP_REBIRTH_POS while dead is always rejected even without REBIRTH_REQUIRE_TOKEN_PROP
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1100, 150f, 0f, 100f)),
          buffs, null);
      check(P12CombatReports.stateOf(session).dead, "unauthorized local rebirth stays dead");
      check(session.scenePosition()[0] == 100.0F, "unauthorized local rebirth keeps position");

      // Server-authorized rebirth rejects out-of-radius teleport and allows within-radius coordinates
      P12CombatReports.authorizeRebirth(session);
      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1100, 3000f, 0f, 2000f)),
          buffs, null);
      check(session.scenePosition()[0] == 100.0F, "authorized rebirth rejects distant coord beyond radius");
      check(P12CombatReports.stateOf(session).rebirthAuthorized, "rejected distant rebirth preserves token");

      P12CombatReports.handle(
          db, session, new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1100, 350f, 0f, 300f)),
          buffs, null);
      check(session.scenePosition()[0] == 350.0F, "authorized rebirth allows legal coord within radius");
      check(!P12CombatReports.stateOf(session).rebirthAuthorized, "authorized rebirth consumes token");
    } finally {
      if (prevRequireToken == null) {
        System.clearProperty(P12CombatReports.REBIRTH_REQUIRE_TOKEN_PROP);
      } else {
        System.setProperty(P12CombatReports.REBIRTH_REQUIRE_TOKEN_PROP, prevRequireToken);
      }
      P12CombatReports.clearState(session);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static byte[] reviveRequestBody(
      String target, boolean instant, boolean event, boolean worldBoss) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(target))
        .u8(instant ? 1 : 0)
        .u8(event ? 1 : 0)
        .u8(worldBoss ? 1 : 0)
        .toByteArray();
  }

  private static void verifyReviveSyncAuthorizesRebirthPoseEndToEnd() throws Exception {
    Path dir = Files.createTempDirectory("p12-revive-sync-e2e-");
    Path dbPath = dir.resolve("revive-e2e.sqlite");
    String prevRequireToken = System.getProperty(P12CombatReports.REBIRTH_REQUIRE_TOKEN_PROP);
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("p12-revive-sync-e2e", channel, Stage.GAME);
    org.jfzr.config.ServerConfig base = org.jfzr.config.ServerConfig.load();
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    org.jfzr.config.ServerConfig cfg =
        new org.jfzr.config.ServerConfig(
            base.bindAddress(),
            base.worldStatusPort(),
            base.gatewayPort(),
            base.gamePort(),
            dbPath.toString(),
            resDir.toAbsolutePath().toString(),
            base.frameMode(),
            base.frameDumpLimit(),
            base.worldName(),
            base.worldStatusText(),
            base.advertiseHost(),
            base.logLevel(),
            base.worldStatusReplyEnabled(),
            base.worldStatusReplyOp(),
            base.handshakeReplyEnabled(),
            base.loginBatchReplayEnabled(),
            base.loginBatchReplyIndices(),
            base.autoAdvanceEnabled(),
            base.autoAdvanceSec(),
            base.roleListFrom(),
            base.roleListTo(),
            base.keepAliveSec(),
            base.keepAliveEnabled(),
            base.worldStatusPushHex(),
            org.jfzr.balance.SoloBalance.VANILLA);
    try (Database db = new Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
        BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      db.applySchema();
      var ctor =
          org.jfzr.game.GameContext.class.getDeclaredConstructor(
              org.jfzr.config.ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (org.jfzr.game.GameContext ctx = ctor.newInstance(cfg, db)) {
        String roleName = "ReviveHero";
        try (var conn = db.open();
            var st = conn.createStatement()) {
          st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0");
          st.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0");
          st.execute(
              "CREATE TABLE IF NOT EXISTS ClassInfo("
                  + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER, ActionListId TEXT)");
          st.execute(
              "INSERT INTO ClassInfo(row_id, Id, ClassType, ActionListId) VALUES"
                  + " (1, 'WARRIOR', 0, 'WARRIOR')");
          st.execute(
              "CREATE TABLE IF NOT EXISTS DefaultStatusData("
                  + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
          st.execute(
              "INSERT INTO DefaultStatusData(row_id, Key, StatusType, Range) VALUES"
                  + " (1, 'MaxHp', 'Int64', NULL), (2, 'MaxMp', 'Int', NULL)");
          st.execute(
              "CREATE TABLE IF NOT EXISTS vip_effect_status("
                  + "vip_step TEXT NOT NULL, step_level INTEGER NOT NULL,"
                  + " source_min_point INTEGER NOT NULL, status_key TEXT NOT NULL,"
                  + " status_value REAL NOT NULL, source TEXT NOT NULL,"
                  + " PRIMARY KEY(vip_step, step_level, status_key))");
          st.execute(
              "CREATE TABLE IF NOT EXISTS vip_level_rule("
                  + "level INTEGER PRIMARY KEY, tier TEXT NOT NULL, sub INTEGER NOT NULL,"
                  + " min_point INTEGER NOT NULL DEFAULT 0)");
          st.execute(
              "CREATE TABLE IF NOT EXISTS account_vip("
                  + "account_id INTEGER PRIMARY KEY, vip_point INTEGER, vip_step INTEGER,"
                  + " last_daily_grant TEXT, noble_ticket_expire TEXT, membership_expire TEXT,"
                  + " updated_at TEXT)");
          st.execute(
              "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
                  + "character_id INTEGER NOT NULL, status_key TEXT NOT NULL,"
                  + " value INTEGER NOT NULL)");
          st.execute("INSERT INTO account(id, login, password_hash) VALUES(901, 'revive_e2e', 'h')");
          st.execute(
              "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level,"
                  + " revive_stone_daily, revive_stone) VALUES(902, 901, 0, 'ReviveHero', 0, 10, 1, 0)");
        }
        session.account("revive_e2e");
        session.characterId(902);
        session.playerSerial(1201);
        session.dungeonRunId("run-revive-e2e-1");
        session.equipmentSnapshot(new org.jfzr.data.dao.EquipmentSnapshot(902L, List.of(), "rev-1"));
        session.scenePosition(new float[] {100.0F, 0.0F, 100.0F});

        // 1. 副本内血量归零并经 OP_LOCAL_DEAD 标记死亡，随后通过 ReviveSync.handle 消耗有效复活石恢复满血
        session.combatPlayerHp(0.0);
        session.stageRoom().metrics().hitTaken(true);
        P12CombatReports.handle(
            db, session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
        check(P12CombatReports.stateOf(session).dead, "死亡上报后 state.dead 应为 true");

        org.jfzr.game.ReviveSync.handle(
            ctx, session, reviveRequestBody(roleName, false, false, false));
        check(session.combatPlayerHp() > 0.0, "ReviveSync 成功后应恢复满血");
        check(
            P12CombatReports.stateOf(session).rebirthAuthorized,
            "ReviveSync 成功后应签发一次性 rebirthAuthorized 令牌");

        // 2. 立即投递 OP_REBIRTH_POS (0x0968)，应正常应用重生坐标、清零 dead、消费令牌且无风控
        P12CombatReports.handle(
            db,
            session,
            new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1201, 1200f, 0f, 800f)),
            buffs,
            null);
        check(session.scenePosition()[0] == 1200.0F, "合法复活后的 0x0968 应应用重生 X 坐标");
        check(session.scenePosition()[2] == 800.0F, "合法复活后的 0x0968 应应用重生 Z 坐标");
        check(!P12CombatReports.stateOf(session).dead, "合法复活后的 0x0968 应清零 state.dead");
        check(
            !P12CombatReports.stateOf(session).rebirthAuthorized,
            "合法复活后的 0x0968 应一次性消费 rebirthAuthorized 令牌");
        check(
            FairPlayReportBridge.lastSignal(session) == Signal.OK,
            "合法复活后的 0x0968 不应触发 FairPlay 异常信号");
        check(
            !hasCategory(db, Signal.Kind.DISCONTINUITY),
            "合法复活后的 0x0968 不应记录 DISCONTINUITY 风控");

        // 3. 二次重放 0x0968 应被拦截并记录 DISCONTINUITY 风控
        P12CombatReports.handle(
            db,
            session,
            new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1201, 2400f, 0f, 900f)),
            buffs,
            null);
        check(session.scenePosition()[0] == 1200.0F, "二次重放 0x0968 不应覆盖坐标");
        check(
            FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
            "二次重放 0x0968 应记录 DISCONTINUITY 风控");
        check(hasCategory(db, Signal.Kind.DISCONTINUITY), "二次重放 0x0968 应持久化 DISCONTINUITY");

        // 4. 严格令牌模式下，合法 ReviveSync 签发的令牌同样放行 0x0968
        try (var conn = db.open();
            var st = conn.createStatement()) {
          st.execute("UPDATE game_character SET revive_stone=1 WHERE id=902");
        }
        System.setProperty(P12CombatReports.REBIRTH_REQUIRE_TOKEN_PROP, "true");
        session.combatPlayerHp(0.0);
        session.stageRoom().metrics().hitTaken(true);
        P12CombatReports.handle(
            db, session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
        org.jfzr.game.ReviveSync.handle(
            ctx, session, reviveRequestBody(roleName, false, false, false));
        check(
            P12CombatReports.stateOf(session).rebirthAuthorized,
            "严格令牌模式下 ReviveSync 成功也应签发令牌");
        P12CombatReports.handle(
            db,
            session,
            new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1201, 1800f, 0f, 600f)),
            buffs,
            null);
        check(session.scenePosition()[0] == 1800.0F, "严格令牌模式下合法 0x0968 应生效");
        check(!P12CombatReports.stateOf(session).dead, "严格令牌模式下合法 0x0968 应清零 state.dead");
        check(
            !P12CombatReports.stateOf(session).rebirthAuthorized,
            "严格令牌模式下合法 0x0968 应消费令牌");

        // 5. ReviveDao.claim 拒绝（无复活次数与复活石）后，不签发令牌且 0x0968 被拦截记风控
        session.combatPlayerHp(0.0);
        session.stageRoom().metrics().hitTaken(true);
        P12CombatReports.handle(
            db, session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
        FairPlayReportBridge.clear(session);
        org.jfzr.game.ReviveSync.handle(
            ctx, session, reviveRequestBody(roleName, false, false, false));
        check(session.combatPlayerHp() == 0.0, "ReviveDao.claim 拒绝时血量应保持 0");
        check(
            !P12CombatReports.stateOf(session).rebirthAuthorized,
            "ReviveDao.claim 拒绝时绝不能签发 rebirthAuthorized 令牌");
        P12CombatReports.handle(
            db,
            session,
            new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(1201, 5000f, 0f, 5000f)),
            buffs,
            null);
        check(P12CombatReports.stateOf(session).dead, "ReviveDao.claim 拒绝后的 0x0968 不应清零 dead");
        check(session.scenePosition()[0] == 1800.0F, "ReviveDao.claim 拒绝后的 0x0968 不应更新坐标");
        check(
            FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
            "ReviveDao.claim 拒绝后的 0x0968 应触发 DISCONTINUITY 风控");
      }
    } finally {
      if (prevRequireToken == null) {
        System.clearProperty(P12CombatReports.REBIRTH_REQUIRE_TOKEN_PROP);
      } else {
        System.setProperty(P12CombatReports.REBIRTH_REQUIRE_TOKEN_PROP, prevRequireToken);
      }
      P12CombatReports.clearState(session);
      org.jfzr.protocol.NpcClassifier.bindDatabase(null);
      channel.finishAndReleaseAll();
      deleteTree(dir);
    }
  }

  private static void verifySectorRenewAndCrossPlayerBuffFloorIsolation() {
    Session playerA = new Session("p12-iso-a", null, Stage.GAME);
    playerA.villageEntry(false);
    playerA.dungeonRunId("p12-iso-run");
    playerA.playerSerial(2001);
    Session playerB = new Session("p12-iso-b", null, Stage.GAME);
    playerB.villageEntry(false);
    playerB.dungeonRunId("p12-iso-run");
    playerB.playerSerial(2002);
    try (BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      long now = System.currentTimeMillis();
      BuffTickScheduler.BuffSpec spec =
          new BuffTickScheduler.BuffSpec("B_Fire", "ELEMENT", 1, 2, 60_000L, 0L, 0, 0, Map.of(), true, false);
      int bBuffSerial = buffs.applyBuff(2002, 2002, spec, now).buffSerial();

      // Both players add floors on shared scheduler
      P12CombatReports.handle(
          playerA,
          new Packet(P12CombatReports.OP_ADD_FLOOR, addFloorNativeBody(2001, 10, "Floor_A", 0, 10f, 0f, 20f, 0f, 0f, 1f, 30f)),
          buffs, null);
      P12CombatReports.handle(
          playerB,
          new Packet(P12CombatReports.OP_ADD_FLOOR, addFloorNativeBody(2002, 20, "Floor_B", 0, 30f, 0f, 40f, 0f, 0f, 1f, 30f)),
          buffs, null);
      check(buffs.activeFloors(now).size() == 2, "both players added floors");

      // Player A renews sector -> only player A's floor is removed, player B's floor remains intact
      P12CombatReports.handle(playerA, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), buffs, null);
      List<BuffTickScheduler.FloorEffect> afterRenew = buffs.activeFloors(now);
      check(afterRenew.size() == 1, "OP_RENEW_SECTOR removes only renewing player's floors");
      check(afterRenew.get(0).ownerSerial() == 2002 && afterRenew.get(0).floorSerial() == 20,
          "player B floor preserved after player A OP_RENEW_SECTOR");

      // Player A attempts all 7 Buff/Floor opcodes targeting player B -> all rejected
      P12CombatReports.handle(
          playerA,
          new Packet(P12CombatReports.OP_DETACH_ALL, new PacketWriter().u32(2002).u8(1).toByteArray()),
          buffs, null);
      P12CombatReports.handle(
          playerA,
          new Packet(P12CombatReports.OP_DETACH_BY_ID,
              new PacketWriter().u32(2002).bytes(RoleListBuilder.wstr("B_Fire")).u16(1).toByteArray()),
          buffs, null);
      P12CombatReports.handle(
          playerA,
          new Packet(P12CombatReports.OP_DETACH, new PacketWriter().u32(2002).u32(bBuffSerial).toByteArray()),
          buffs, null);
      P12CombatReports.handle(
          playerA,
          new Packet(P12CombatReports.OP_DETACH_BY_CAT,
              new PacketWriter().u32(2002).bytes(RoleListBuilder.wstr("ELEMENT")).toByteArray()),
          buffs, null);
      P12CombatReports.handle(
          playerA,
          new Packet(P12CombatReports.OP_ADD_FLOOR, addFloorNativeBody(2002, 99, "Spoof", 0, 1f, 2f, 3f, 0f, 0f, 1f, 30f)),
          buffs, null);
      P12CombatReports.handle(
          playerA,
          new Packet(P12CombatReports.OP_CHANGE_FLOOR, changeFloorNativeBody(2002, 20, 999f, 999f, 999f, 0f, 0f, 1f)),
          buffs, null);
      P12CombatReports.handle(
          playerA,
          new Packet(P12CombatReports.OP_REMOVE_FLOOR, removeFloorNativeBody(2002, 20)),
          buffs, null);

      check(buffs.activeBuffs(2002, now).size() == 1, "cross-player buff detach attempts rejected");
      List<BuffTickScheduler.FloorEffect> bFloors = buffs.activeFloors(now);
      check(bFloors.size() == 1 && bFloors.get(0).floorSerial() == 20, "cross-player floor add/remove rejected");
      check(bFloors.get(0).posX() == 30.0F, "cross-player floor update rejected");
    } finally {
      P12CombatReports.clearState(playerA);
      P12CombatReports.clearState(playerB);
    }
  }

  private static void verifyDeadlyGaugeAndCombatReportValuesHardening() {
    Session session = new Session("p12-gauge-values", null, Stage.GAME);
    session.playerSerial(3001);
    try {
      // Foreign serial deadly gauge rejected without changing state or spikes
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_DEADLY_GAUGE, new PacketWriter().u32(9999).u32(0).u32(50).toByteArray()),
          null, null);
      check(P12CombatReports.stateOf(session).deadlyGauge == 0, "foreign serial deadly gauge ignored");
      check(P12CombatReports.stateOf(session).rejectedGaugeSpikes == 0, "foreign serial does not count as self spike");

      // High client-reported oldGauge ignored (server prev=0, new=500 -> rejected)
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_DEADLY_GAUGE, new PacketWriter().u32(3001).u32(450).u32(500).toByteArray()),
          null, null);
      check(P12CombatReports.stateOf(session).deadlyGauge == 0, "forged oldGauge spike rejected");
      check(P12CombatReports.stateOf(session).rejectedGaugeSpikes == 1, "forged oldGauge increments rejectedGaugeSpikes");

      // Integer.MIN_VALUE (0x80000000) subtraction overflow rejected
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_DEADLY_GAUGE,
              new PacketWriter().u32(3001).u32(0).u32(0x80000000).toByteArray()),
          null, null);
      check(P12CombatReports.stateOf(session).deadlyGauge == 0, "0x80000000 deadly gauge rejected");
      check(P12CombatReports.stateOf(session).rejectedGaugeSpikes == 2, "0x80000000 increments rejectedGaugeSpikes");

      // Step up to MAX_GAUGE (1000), then > 1000 rejected
      for (int target = 100; target <= 1000; target += 100) {
        P12CombatReports.handle(
            session,
            new Packet(P12CombatReports.OP_DEADLY_GAUGE, new PacketWriter().u32(3001).u32(0).u32(target).toByteArray()),
            null, null);
      }
      check(P12CombatReports.stateOf(session).deadlyGauge == 1000, "valid stepped deadly gauge reaches 1000");
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_DEADLY_GAUGE, new PacketWriter().u32(3001).u32(1000).u32(1001).toByteArray()),
          null, null);
      check(P12CombatReports.stateOf(session).deadlyGauge == 1000, "deadly gauge above MAX_GAUGE rejected");
      check(P12CombatReports.stateOf(session).rejectedGaugeSpikes == 3, "MAX_GAUGE overflow increments rejectedGaugeSpikes");

      // CombatReportValues.readTrailingCount null and 0x80000000 protection
      check(CombatReportValues.readTrailingCount(null) == 0, "readTrailingCount(null) returns 0");
      byte[] hugeTrailing = new PacketWriter().u32(1).u32(0x80000000).toByteArray();
      check(CombatReportValues.readTrailingCount(hugeTrailing) == Integer.MAX_VALUE,
          "readTrailingCount(0x80000000) clamps to Integer.MAX_VALUE");
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_CHANGE_HP_RESULTS, hugeTrailing), null, null);
      check(P12CombatReports.stateOf(session).hpBatchCount == 256,
          "OP_CHANGE_HP_RESULTS with 0x80000000 adds positive capped batch count");

      // CombatReportValues.readWstrStrict returns null on truncated/overlong UTF-16LE length
      byte[] overlongWstr = new PacketWriter().u16(20).u16('A').toByteArray();
      check(CombatReportValues.readWstrStrict(new PacketReader(overlongWstr)) == null,
          "readWstrStrict returns null on overlong string");
      check("".equals(CombatReportValues.readWstrStrict(new PacketReader(new PacketWriter().u16(0).toByteArray()))),
          "readWstrStrict returns empty string when units==0");
    } finally {
      P12CombatReports.clearState(session);
    }
  }

  private static byte[] projectileSerialListBody(int... serials) {
    PacketWriter w = new PacketWriter().u32(0x12340001L).u32(serials.length);
    for (int serial : serials) {
      w.u32(Integer.toUnsignedLong(serial));
    }
    return w.toByteArray();
  }

  private static void verifyAll29UplinkOpcodesCoverage() throws Exception {
    check(P12CombatReports.ALL_STATUS_BUFF_ACTION_OPCODES.size() == 29, "all 29 opcodes declared");
    for (int op : P12CombatReports.ALL_STATUS_BUFF_ACTION_OPCODES) {
      check(P12CombatReports.supports(op), "supports declared opcode " + op);
    }
    Session session = new Session("p12-all29-session", null, Stage.GAME);
    session.villageEntry(false);
    session.dungeonRunId("p12-all29-run");
    session.playerSerial(777);
    session.scenePosition(new float[] {12.5F, 1.0F, -8.5F});
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(500.0);
    session.combatPlayerMp(250.0);
    try (BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      check(!P12CombatReports.handle(session, null, buffs, null), "null packet returns false");
      check(
          !P12CombatReports.handle(session, new Packet(0xDEAD, new byte[0]), buffs, null),
          "unsupported opcode returns false");

      P12CombatReports.ActorReportState state = P12CombatReports.stateOf(session);

      // 1. Air sync: OP_START_AIR, OP_RESERVE_AIR, OP_CANCEL_AIR
      check(
          P12CombatReports.handle(session, new Packet(P12CombatReports.OP_START_AIR, new byte[0]), buffs, null),
          "OP_START_AIR handled");
      check(state.airActive, "OP_START_AIR sets airActive");
      check(
          P12CombatReports.handle(session, new Packet(P12CombatReports.OP_RESERVE_AIR, new byte[0]), buffs, null),
          "OP_RESERVE_AIR handled");
      check(state.airReserved, "OP_RESERVE_AIR sets airReserved");
      check(
          P12CombatReports.handle(session, new Packet(P12CombatReports.OP_CANCEL_AIR, new byte[0]), buffs, null),
          "OP_CANCEL_AIR handled");
      check(!state.airActive && !state.airReserved, "OP_CANCEL_AIR clears air flags");

      // 2. Village / Event / Falling: OP_VILLAGE_ACTION, OP_HIT_EVENT_OPT, OP_EVENT_OPT, OP_FALLING_ACTORS
      check(
          P12CombatReports.handle(session, new Packet(P12CombatReports.OP_VILLAGE_ACTION, new byte[4]), buffs, null),
          "OP_VILLAGE_ACTION handled");
      check(state.villageActionCount == 1, "OP_VILLAGE_ACTION increments counter");
      check(
          P12CombatReports.handle(session, new Packet(P12CombatReports.OP_HIT_EVENT_OPT, new byte[4]), buffs, null),
          "OP_HIT_EVENT_OPT handled");
      check(state.hitEventOptionCount == 1, "OP_HIT_EVENT_OPT increments counter");
      check(
          P12CombatReports.handle(session, new Packet(P12CombatReports.OP_EVENT_OPT, new byte[4]), buffs, null),
          "OP_EVENT_OPT handled");
      check(state.eventOptionCount == 1, "OP_EVENT_OPT increments counter");
      check(
          P12CombatReports.handle(session, new Packet(P12CombatReports.OP_FALLING_ACTORS, new byte[4]), buffs, null),
          "OP_FALLING_ACTORS handled");
      check(state.fallingActorCount == 1, "OP_FALLING_ACTORS increments counter");

      // 3. Projectile bound & destroy: OP_PROJ_BOUND, OP_DESTROY_PROJ (valid + truncated + cap)
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_PROJ_BOUND, new byte[7]), buffs, null);
      check(state.activeProjectiles.isEmpty(), "OP_PROJ_BOUND < 8B ignored");
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_PROJ_BOUND, projectileSerialListBody(5001, 5002, 5003)),
          buffs,
          null);
      check(
          state.activeProjectiles.size() == 3 && state.activeProjectiles.contains(5002),
          "OP_PROJ_BOUND tracks serials");
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_DESTROY_PROJ, new byte[7]), buffs, null);
      check(state.activeProjectiles.size() == 3, "OP_DESTROY_PROJ < 8B ignored");
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_DESTROY_PROJ, projectileSerialListBody(5002, 9999)),
          buffs,
          null);
      check(
          state.activeProjectiles.size() == 2 && !state.activeProjectiles.contains(5002),
          "OP_DESTROY_PROJ removes matching serial and ignores missing");

      // 4. Buff & Floor uplinks (all 7): DETACH_ALL, DETACH_BY_ID, DETACH, DETACH_BY_CAT, ADD/CHANGE/REMOVE_FLOOR
      long nowMs = System.currentTimeMillis();
      var localSpec =
          new BuffTickScheduler.BuffSpec(
              "BUFF_FIRE", "BURN", 1, 3, 60_000L, 1000L, 0.0, 0.0, Map.of(), true, false);
      var catSpec =
          new BuffTickScheduler.BuffSpec(
              "BUFF_POISON", "DEBUFF", 1, 1, 60_000L, 1000L, 0.0, 0.0, Map.of(), true, false);
      var serialSpec =
          new BuffTickScheduler.BuffSpec(
              "BUFF_SHIELD", "DEF", 1, 1, 60_000L, 1000L, 0.0, 0.0, Map.of(), true, false);
      var globalSpec =
          new BuffTickScheduler.BuffSpec(
              "BUFF_GLOBAL", "AURA", 1, 1, 60_000L, 1000L, 0.0, 0.0, Map.of(), true, true);
      buffs.applyBuff(777, 777, localSpec, nowMs);
      buffs.applyBuff(777, 777, catSpec, nowMs);
      int shieldSerial = buffs.applyBuff(777, 777, serialSpec, nowMs).buffSerial();
      buffs.applyBuff(777, 777, globalSpec, nowMs);

      // OP_DETACH_BY_ID: truncated < 6B ignored, valid detaches BUFF_FIRE
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_DETACH_BY_ID, new byte[5]), buffs, null);
      check(state.buffDetachCount == 0, "OP_DETACH_BY_ID < 6B ignored");
      byte[] detachByIdBody =
          new PacketWriter().u32(777).bytes(RoleListBuilder.wstr("BUFF_FIRE")).u16(1).toByteArray();
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_DETACH_BY_ID, detachByIdBody), buffs, null);
      check(state.buffDetachCount == 1, "OP_DETACH_BY_ID detached matching buff");

      // OP_DETACH_BY_CAT: truncated < 6B ignored, valid detaches DEBUFF category
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_DETACH_BY_CAT, new byte[5]), buffs, null);
      check(state.buffDetachCount == 1, "OP_DETACH_BY_CAT < 6B ignored");
      byte[] detachByCatBody =
          new PacketWriter().u32(777).bytes(RoleListBuilder.wstr("DEBUFF")).toByteArray();
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_DETACH_BY_CAT, detachByCatBody), buffs, null);
      check(state.buffDetachCount == 2, "OP_DETACH_BY_CAT detached matching category");

      // OP_DETACH: truncated < 8B & unknown serial ignored, valid serial detaches shield
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_DETACH, new byte[7]), buffs, null);
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_DETACH, new PacketWriter().u32(777).u32(999999).toByteArray()),
          buffs,
          null);
      check(state.buffDetachCount == 2, "OP_DETACH short/unknown ignored");
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_DETACH, new PacketWriter().u32(777).u32(shieldSerial).toByteArray()),
          buffs,
          null);
      check(state.buffDetachCount == 3, "OP_DETACH detached specific buffSerial");

      // OP_DETACH_ALL: truncated < 5B ignored, client flag=0/1 both keep global buff; server detachAll(true) clears it
      buffs.applyBuff(777, 777, localSpec, nowMs);
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_DETACH_ALL, new byte[4]), buffs, null);
      check(state.buffDetachCount == 3, "OP_DETACH_ALL < 5B ignored");
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_DETACH_ALL, new PacketWriter().u32(777).u8(0).toByteArray()),
          buffs,
          null);
      check(
          state.buffDetachCount == 4 && buffs.activeBuffs(777, nowMs).size() == 1,
          "OP_DETACH_ALL non-global preserves global buff");
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_DETACH_ALL, new PacketWriter().u32(777).u8(1).toByteArray()),
          buffs,
          null);
      check(
          state.buffDetachCount == 4 && buffs.activeBuffs(777, nowMs).size() == 1,
          "client OP_DETACH_ALL(includeGlobal=1) still preserves global buff");
      check(
          buffs.detachAll(777, true, nowMs) == 1 && buffs.activeBuffs(777, nowMs).isEmpty(),
          "server-side detachAll(includeGlobal=true) clears remaining global buff");

      // OP_ADD_FLOOR, OP_CHANGE_FLOOR, OP_REMOVE_FLOOR
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_ADD_FLOOR, new byte[11]), buffs, null);
      check(state.floorOpCount == 0, "OP_ADD_FLOOR < 12B ignored");
      byte[] addFloorBody =
          new PacketWriter()
              .u32(0)
              .u32(777)
              .u32(88)
              .u32(0)
              .bytes(RoleListBuilder.wstr("FLOOR_LAVA"))
              .u32(0)
              .u32(0)
              .u32(0)
              .bytes(new byte[24])
              .f32(1.0F).f32(0.0F).f32(2.0F)
              .f32(0.0F).f32(0.0F).f32(1.0F)
              .bytes(new byte[13])
              .f32(30.0F)
              .toByteArray();
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_ADD_FLOOR, addFloorBody), buffs, null);
      check(
          state.floorOpCount == 1 && buffs.activeFloors(nowMs).size() == 1,
          "OP_ADD_FLOOR registers active floor");

      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_CHANGE_FLOOR, new byte[31]), buffs, null);
      check(state.floorOpCount == 1, "OP_CHANGE_FLOOR < 32B ignored");
      byte[] changeFloorBody =
          new PacketWriter()
              .u32(0)
              .u32(777)
              .u32(88)
              .f32(15.5F)
              .f32(0.0F)
              .f32(-22.25F)
              .f32(1.0F)
              .f32(0.0F)
              .f32(0.0F)
              .toByteArray();
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_CHANGE_FLOOR, changeFloorBody), buffs, null);
      var updatedFloor = buffs.activeFloors(nowMs).getFirst();
      check(
          state.floorOpCount == 2
              && updatedFloor.posX() == 15.5F
              && updatedFloor.posZ() == -22.25F
              && updatedFloor.dirX() == 1.0F,
          "OP_CHANGE_FLOOR updates floor coordinates and direction");

      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_REMOVE_FLOOR, new byte[7]), buffs, null);
      P12CombatReports.handle(
          session,
          new Packet(
              P12CombatReports.OP_REMOVE_FLOOR,
              new PacketWriter().u32(0).u32(777).u32(999).toByteArray()),
          buffs,
          null);
      check(state.floorOpCount == 2, "OP_REMOVE_FLOOR short/unknown ignored");
      P12CombatReports.handle(
          session,
          new Packet(
              P12CombatReports.OP_REMOVE_FLOOR,
              new PacketWriter().u32(0).u32(777).u32(88).toByteArray()),
          buffs,
          null);
      check(
          state.floorOpCount == 3 && buffs.activeFloors(nowMs).isEmpty(),
          "OP_REMOVE_FLOOR removes active floor");

      // 5. Stage & UI: OP_LOCAL_DEAD, OP_RENEW_SECTOR, OP_STAGE_FAIL, OP_UPDATE_DPS, OP_STOP_POPUP_SCORE, OP_SWITCH_POPUP
      buffs.applyBuff(777, 777, localSpec, nowMs);
      buffs.applyBuff(777, 777, globalSpec, nowMs);
      session.combatPlayerHp(500.0);
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
      check(!state.dead, "OP_LOCAL_DEAD ignored while authoritative player HP > 0");
      session.combatPlayerHp(0.0);
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
      check(state.dead, "OP_LOCAL_DEAD marks dead");
      check(
          state.deathPosition != null
              && state.deathPosition[0] == 12.5F
              && state.deathPosition[2] == -8.5F,
          "OP_LOCAL_DEAD captures deathPosition");
      check(buffs.activeBuffs(777, nowMs).size() == 1, "OP_LOCAL_DEAD detaches non-global buffs");

      // Heal while dead is rejected
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_HEAL, healBody(777, 50L)), buffs, null);
      check(session.combatPlayerHp() == 0.0 && state.healReportCount == 0, "dead actor heal ignored");

      // OP_RENEW_SECTOR clears activeProjectiles, increments sectorRenewals, and prunes expired floors
      session.combatPlayerHp(500.0);
      check(!state.activeProjectiles.isEmpty(), "projectiles present before OP_RENEW_SECTOR");
      buffs.addFloor(
          new BuffTickScheduler.FloorEffect(
              777, 99, "FLOOR_EXPIRED", 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, 1L, true));
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), buffs, null);
      check(
          state.sectorRenewals == 1
              && state.activeProjectiles.isEmpty()
              && buffs.activeFloors(nowMs).isEmpty(),
          "OP_RENEW_SECTOR increments renewals, clears projectiles, and prunes expired floors");

      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), buffs, null);
      check(state.stageFailed, "OP_STAGE_FAIL sets stageFailed");
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_UPDATE_DPS, new byte[0]), buffs, null);
      check(state.dpsUpdates == 1, "OP_UPDATE_DPS increments dpsUpdates");
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_STOP_POPUP_SCORE, new byte[0]), buffs, null);
      check(!state.popupScoreActive, "OP_STOP_POPUP_SCORE disables popupScoreActive");
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_SWITCH_POPUP, new byte[0]), buffs, null);
      check(state.popupSwitchOn, "OP_SWITCH_POPUP enables popupSwitchOn");

      // 6. Deadly gauge: OP_DEADLY_GAUGE (valid, spike > 100, negative, truncated < 12B)
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_DEADLY_GAUGE, new byte[11]), buffs, null);
      check(state.deadlyGauge == 0 && state.rejectedGaugeSpikes == 0, "OP_DEADLY_GAUGE < 12B ignored");
      P12CombatReports.handle(
          session,
          new Packet(
              P12CombatReports.OP_DEADLY_GAUGE,
              new PacketWriter().u32(777).u32(0).u32(80).toByteArray()),
          buffs,
          null);
      check(state.deadlyGauge == 80, "OP_DEADLY_GAUGE accepts valid step <= 100");
      P12CombatReports.handle(
          session,
          new Packet(
              P12CombatReports.OP_DEADLY_GAUGE,
              new PacketWriter().u32(777).u32(80).u32(250).toByteArray()),
          buffs,
          null);
      check(
          state.deadlyGauge == 80 && state.rejectedGaugeSpikes == 1,
          "OP_DEADLY_GAUGE rejects spike > 100");
      P12CombatReports.handle(
          session,
          new Packet(
              P12CombatReports.OP_DEADLY_GAUGE,
              new PacketWriter().u32(777).u32(0).u32(0xFFFFFFFFL).toByteArray()),
          buffs,
          null);
      check(
          state.deadlyGauge == 80 && state.rejectedGaugeSpikes == 2,
          "OP_DEADLY_GAUGE rejects negative gauge");

      // 7. HP batch & Damage self-hit vs distinct hit
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_CHANGE_HP_RESULTS, new byte[7]), buffs, null);
      check(state.hpBatchCount == 0, "OP_CHANGE_HP_RESULTS < 8B adds 0");
      P12CombatReports.handle(
          session,
          new Packet(
              P12CombatReports.OP_CHANGE_HP_RESULTS,
              new PacketWriter().u32(0x1111).u32(5).toByteArray()),
          buffs,
          null);
      check(state.hpBatchCount == 5, "OP_CHANGE_HP_RESULTS accumulates count");
      P12CombatReports.handle(
          session,
          new Packet(
              P12CombatReports.OP_CHANGE_HP_RESULTS,
              new PacketWriter().u32(0x1111).u32(1000).toByteArray()),
          buffs,
          null);
      check(state.hpBatchCount == 261, "OP_CHANGE_HP_RESULTS caps single batch at 256");

      byte[] selfDamage = damageBody();
      put32(selfDamage, 0, 777);
      put32(selfDamage, 4, 777);
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_DAMAGE, selfDamage), buffs, null);
      check(state.damageReportCount == 0, "OP_DAMAGE self-hit not counted");
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_DAMAGE, damageBody()), buffs, null);
      check(state.damageReportCount == 1, "OP_DAMAGE distinct attacker/target counted");
    } finally {
      P12CombatReports.clearState(session);
    }
  }

  private static void verifyNativeFloorWireDecodingAndValidation() {
    Session session = new Session("p12-floor-wire", null, Stage.GAME);
    session.playerSerial(4001);
    try (BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      long now = System.currentTimeMillis();

      // Valid native OP_ADD_FLOOR writes real non-origin coordinates
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_ADD_FLOOR,
              addFloorNativeBody(4001, 77, "Floor_Ice", 0, 123.5F, 4.5F, -67.25F, 0.0F, 1.0F, 0.0F, 15.0F)),
          buffs, null);
      List<BuffTickScheduler.FloorEffect> floors = buffs.activeFloors(now);
      check(floors.size() == 1, "native OP_ADD_FLOOR added floor");
      BuffTickScheduler.FloorEffect added = floors.get(0);
      check("Floor_Ice".equals(added.floorId()), "native OP_ADD_FLOOR decoded InfoId");
      check(added.posX() == 123.5F && added.posY() == 4.5F && added.posZ() == -67.25F,
          "native OP_ADD_FLOOR wrote real non-origin position");
      check(added.dirY() == 1.0F, "native OP_ADD_FLOOR wrote real direction");

      // Invalid durations (NaN, +Infinity, negative) and non-empty FloorPoints rejected
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_ADD_FLOOR,
              addFloorNativeBody(4001, 78, "Floor_NaN", 0, 1f, 2f, 3f, 0f, 0f, 1f, Float.NaN)),
          buffs, null);
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_ADD_FLOOR,
              addFloorNativeBody(4001, 79, "Floor_Inf", 0, 1f, 2f, 3f, 0f, 0f, 1f, Float.POSITIVE_INFINITY)),
          buffs, null);
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_ADD_FLOOR,
              addFloorNativeBody(4001, 80, "Floor_Neg", 0, 1f, 2f, 3f, 0f, 0f, 1f, -5.0F)),
          buffs, null);
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_ADD_FLOOR,
              addFloorNativeBody(4001, 81, "Floor_Pts", 2, 1f, 2f, 3f, 0f, 0f, 1f, 10.0F)),
          buffs, null);
      check(buffs.activeFloors(now).size() == 1, "NaN/Infinity/negative duration and non-empty FloorPoints rejected");

      // Valid native OP_CHANGE_FLOOR updates coordinates; NaN rejected
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_CHANGE_FLOOR,
              changeFloorNativeBody(4001, 77, Float.NaN, 0f, 0f, 0f, 0f, 1f)),
          buffs, null);
      check(buffs.activeFloors(now).get(0).posX() == 123.5F, "NaN OP_CHANGE_FLOOR rejected");

      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_CHANGE_FLOOR,
              changeFloorNativeBody(4001, 77, 250.0F, 9.0F, -10.0F, 1.0F, 0.0F, 0.0F)),
          buffs, null);
      BuffTickScheduler.FloorEffect updated = buffs.activeFloors(now).get(0);
      check(updated.posX() == 250.0F && updated.posY() == 9.0F && updated.posZ() == -10.0F,
          "native OP_CHANGE_FLOOR updated coordinates");

      // Valid native OP_REMOVE_FLOOR removes floor
      P12CombatReports.handle(
          session,
          new Packet(P12CombatReports.OP_REMOVE_FLOOR, removeFloorNativeBody(4001, 77)),
          buffs, null);
      check(buffs.activeFloors(now).isEmpty(), "native OP_REMOVE_FLOOR removed floor");
    } finally {
      P12CombatReports.clearState(session);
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
            boolean.class,
            boolean.class,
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
              false,
              back,
              false,
              false,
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
    check(
        room.toughness().drain(now + 10_000_000L).isEmpty(),
        "lethal break leaves no pending dirty toughness snapshot for outer flush");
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
    long breakTime = now + 1_000_000L;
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
            breakTime,
            500.0);
    check(applied, "non-lethal break hit applied");
    long immediateToughnessFrames =
        timeline.stream().filter(p -> p.opcode() == 8730 || p.opcode() == 27309).count();
    check(
        immediateToughnessFrames == 0,
        "non-lethal break defers 0x221A/0x6AAD emission to outer CombatFeedbackSync.flush");

    for (var snap : room.toughness().drain(breakTime)) {
      timeline.addAll(org.jfzr.combat.CombatFeedbackSync.frames(snap));
    }
    long flushedGauge = timeline.stream().filter(p -> p.opcode() == 8730).count();
    long flushedFlags = timeline.stream().filter(p -> p.opcode() == 27309).count();
    check(flushedGauge == 1 && flushedFlags == 1, "outer flush emits exactly one 0x221A + 0x6AAD pair");
    check(room.toughness().drain(breakTime).isEmpty(), "second immediate flush emits no duplicate frames");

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

  private static void verifyCatalogWireFormatContracts() throws Exception {
    // 1. Verify p12_s2c_catalog.tsv schema presence and real wire round-trip for catalog-backed combat opcodes
    int[] catalogOpcodes = {
      P12CombatReports.OP_DAMAGE,
      P12CombatReports.OP_HEAL,
      P12CombatReports.OP_CHANGE_HP_RESULTS,
      P12CombatReports.OP_CHANGE_MP_RESULTS,
      P12CombatReports.OP_REBIRTH_POS,
      P12CombatReports.OP_START_AIR,
      P12CombatReports.OP_RESERVE_AIR,
      P12CombatReports.OP_CANCEL_AIR,
      P12CombatReports.OP_POSITION_SYNC,
      P12CombatReports.OP_HIT_EVENT_OPT,
      P12CombatReports.OP_EVENT_OPT,
      P12CombatReports.OP_FALLING_ACTORS,
      P12CombatReports.OP_PROJ_BOUND,
      P12CombatReports.OP_DESTROY_PROJ,
      P12CombatReports.OP_DETACH_ALL,
      P12CombatReports.OP_DETACH_BY_ID,
      P12CombatReports.OP_DETACH,
      P12CombatReports.OP_DETACH_BY_CAT,
      P12CombatReports.OP_REMOVE_FLOOR,
      P12CombatReports.OP_ADD_FLOOR,
      P12CombatReports.OP_CHANGE_FLOOR,
      P12CombatReports.OP_DEADLY_GAUGE
    };
    for (int op : catalogOpcodes) {
      check(P12BinaryWireCodec.s2cSchema(op) != null, "catalog contains schema for op=" + op);
    }

    // 2. Real catalog-encoded Damage & Heal packets decode through P12CombatReports decoders
    Packet wireDamage =
        P12BinaryWireCodec.encodeS2c(
            P12CombatReports.OP_DAMAGE,
            Map.of(
                "TargetSerial", 9001,
                "AttackerSerial", 700,
                "ChangeHpInfoHash", 0x10203040,
                "CallType", 2,
                "CallSerial", 55,
                "ShowUi", true));
    P12CombatReports.DamageReport dmgDec = P12CombatReports.decodeDamage(wireDamage.body());
    check(
        dmgDec != null
            && dmgDec.targetSerial() == 9001
            && dmgDec.attackerSerial() == 700
            && dmgDec.changeHpInfoHash() == 0x10203040
            && dmgDec.callType() == 2
            && dmgDec.callSerial() == 55
            && dmgDec.showUi()
            && dmgDec.tailBytes() == 8,
        "catalog-encoded OP_DAMAGE decodes cleanly with 8B empty array tail");

    Packet wireHeal =
        P12BinaryWireCodec.encodeS2c(
            P12CombatReports.OP_HEAL, Map.of("Serial", 700, "DeltaHp", 450L, "ShowUi", true));
    P12CombatReports.HealReport healDec = P12CombatReports.decodeHeal(wireHeal.body());
    check(
        healDec != null
            && healDec.serial() == 700L
            && healDec.deltaHp() == 450L
            && healDec.showUi()
            && healDec.tailBytes() == 0,
        "catalog-encoded OP_HEAL decodes cleanly with 0B tail");

    // 3. Real catalog-encoded RebirthPositionSync, PositionSync, DeadlyGauge, DetachAll/ById/ByCat
    Session wireSession = new Session("p12-wire-catalog", null, Stage.GAME);
    wireSession.playerSerial(808);
    try (BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      Packet wirePos =
          P12BinaryWireCodec.encodeS2c(
              P12CombatReports.OP_POSITION_SYNC,
              Map.of("Serial", 808, "Position", new float[] {30.5F, 1.5F, -12.0F}, "TimeStamp", 2000));
      check(wirePos.body().length == 20, "catalog PositionSyncPacket is 20 bytes");
      check(P12CombatReports.handle(wireSession, wirePos, buffs, null), "catalog PositionSync handled");
      check(
          P12CombatReports.stateOf(wireSession).lastPosition[0] == 30.5F
              && P12CombatReports.stateOf(wireSession).lastPositionTimestamp == 2000,
          "catalog PositionSync updates lastPosition and timestamp");

      P12CombatReports.authorizeRebirth(wireSession);
      Packet wireRebirth =
          P12BinaryWireCodec.encodeS2c(
              P12CombatReports.OP_REBIRTH_POS,
              Map.of(
                  "Serial", 808,
                  "Position", new float[] {40.0F, 0.0F, 50.0F},
                  "Direction", new float[] {0.0F, 0.0F, 1.0F}));
      check(wireRebirth.body().length == 28, "catalog RebirthPositionSyncPacket is 28 bytes");
      check(P12CombatReports.handle(wireSession, wireRebirth, buffs, null), "catalog RebirthPos handled");
      check(
          P12CombatReports.stateOf(wireSession).lastPosition[0] == 40.0F
              && P12CombatReports.stateOf(wireSession).lastDirection[2] == 1.0F,
          "catalog RebirthPos updates pose");

      Packet wireGauge =
          P12BinaryWireCodec.encodeS2c(
              P12CombatReports.OP_DEADLY_GAUGE,
              Map.of("Serial", 808, "OldFullGauge", 10, "NewFullGauge", 65));
      check(wireGauge.body().length == 12, "catalog DeadlySkillFullGaugeChanged is 12 bytes");
      check(P12CombatReports.handle(wireSession, wireGauge, buffs, null), "catalog DeadlyGauge handled");
      check(P12CombatReports.stateOf(wireSession).deadlyGauge == 65, "catalog DeadlyGauge updates value");

      // 4. Floor opcodes with 4-byte Key struct_hdr (tag16=12769, type16=54659) from p12_s2c_catalog.tsv
      int[] floorOps = {
        P12CombatReports.OP_REMOVE_FLOOR,
        P12CombatReports.OP_ADD_FLOOR,
        P12CombatReports.OP_CHANGE_FLOOR
      };
      for (int floorOp : floorOps) {
        var schema = P12BinaryWireCodec.s2cSchema(floorOp);
        var keyField = schema.fields().getFirst();
        check(
            "Key".equals(keyField.name())
                && "struct_hdr".equals(keyField.type())
                && keyField.tag16() == 12769
                && keyField.type16() == 54659,
            "catalog floor op " + floorOp + " begins with 4-byte Key struct_hdr(12769, 54659)");
      }

      Packet wireRemoveFloor =
          P12BinaryWireCodec.encodeS2c(
              P12CombatReports.OP_REMOVE_FLOOR, Map.of("Creator", 808, "Serial", 44));
      check(wireRemoveFloor.body().length == 12, "catalog RemoveBuffFloor is 4B Key + 8B Creator/Serial");
      PacketReader rmReader = new PacketReader(wireRemoveFloor.body());
      check(
          rmReader.u16() == 12769 && rmReader.u16() == 54659 && rmReader.u32() == 808L && rmReader.u32() == 44L,
          "catalog RemoveBuffFloor wire bytes match Key struct_hdr + Creator + Serial");
      Map<String, Object> rmDecoded =
          P12BinaryWireCodec.decodeS2c(P12CombatReports.OP_REMOVE_FLOOR, wireRemoveFloor.body());
      check(
          ((Number) rmDecoded.get("Creator")).intValue() == 808
              && ((Number) rmDecoded.get("Serial")).intValue() == 44,
          "catalog RemoveBuffFloor decodeS2c round-trip");
      check(P12CombatReports.handle(wireSession, wireRemoveFloor, buffs, null), "catalog RemoveBuffFloor handled");

      Packet wireChangeFloor =
          P12BinaryWireCodec.encodeS2c(
              P12CombatReports.OP_CHANGE_FLOOR,
              Map.of(
                  "Creator", 808,
                  "Serial", 44,
                  "Position", new float[] {10.0F, 2.0F, -5.0F},
                  "Direction", new float[] {0.0F, 0.0F, 1.0F}));
      check(wireChangeFloor.body().length == 36, "catalog ChangeBuffFloorEffect is 4B Key + 32B payload");
      Map<String, Object> chDecoded =
          P12BinaryWireCodec.decodeS2c(P12CombatReports.OP_CHANGE_FLOOR, wireChangeFloor.body());
      check(
          ((Number) chDecoded.get("Creator")).intValue() == 808
              && ((Number) chDecoded.get("Serial")).intValue() == 44,
          "catalog ChangeBuffFloorEffect decodeS2c round-trip");
      check(P12CombatReports.handle(wireSession, wireChangeFloor, buffs, null), "catalog ChangeBuffFloor handled");

      Packet wireAddFloor =
          P12BinaryWireCodec.encodeS2c(
              P12CombatReports.OP_ADD_FLOOR,
              Map.of("Creator", 808, "Serial", 44, "InfoId", "FL_ICE", "Duration", 15.0F));
      PacketReader addReader = new PacketReader(wireAddFloor.body());
      check(
          addReader.u16() == 12769 && addReader.u16() == 54659,
          "catalog _AddBuffFloor begins with 4B Key struct_hdr");
      Map<String, Object> addDecoded =
          P12BinaryWireCodec.decodeS2c(P12CombatReports.OP_ADD_FLOOR, wireAddFloor.body());
      check(
          "FL_ICE".equals(addDecoded.get("InfoId"))
              && ((Number) addDecoded.get("Duration")).floatValue() == 15.0F,
          "catalog _AddBuffFloor decodeS2c round-trip");
      check(P12CombatReports.handle(wireSession, wireAddFloor, buffs, null), "catalog _AddBuffFloor handled");
    } finally {
      P12CombatReports.clearState(wireSession);
    }
  }

  @SuppressWarnings("deprecation")
  private static void verifyS2cPresentationEncoders() {
    // 1. encodeDropItemPacket (10-arg real coordinates) aligned with GroundLootCodec contract
    P12ItemWireHelper.ItemData item = P12ItemWireHelper.ItemData.empty();
    Packet dropPkt =
        P12CombatReports.encodeDropItemPacket(
            444, 700, item, 3, 215.25F, 4.5F, -88.75F, 0.6F, 0.0F, 0.8F);
    check(dropPkt.opcode() == P12ConditionalS2cCodec.OP_DROP_ITEM, "0x927A opcode");
    P12ConditionalS2cCodec.DropItemData dropDec =
        P12ConditionalS2cCodec.decodeDropItem(dropPkt.body());
    check(dropDec.itemExists(), "non-null item sets itemExists=true");
    check(dropDec.ownerSerial() == 700 && dropDec.dropNpcRankType() == 3, "owner & rank preserved");
    P12ConditionalS2cCodec.ActorData actor = dropDec.actor();
    check(actor.serial() == 444, "drop actor serial preserved");
    check(actor.actorId().isEmpty(), "drop actorId empty matching GroundLootCodec");
    check(actor.actionListId().isEmpty(), "drop actionListId empty matching GroundLootCodec");
    check(
        actor.posX() == 215.25F && actor.posY() == 4.5F && actor.posZ() == -88.75F,
        "drop real world position preserved");
    check(
        actor.dirX() == 0.6F && actor.dirY() == 0.0F && actor.dirZ() == 0.8F,
        "drop real direction preserved");
    check(
        actor.scaleX() == 1.0F && actor.scaleY() == 1.0F && actor.scaleZ() == 1.0F,
        "drop scale (1,1,1) matching GroundLootCodec");
    check(
        actor.objectType() == 4
            && "UNKNOWN".equals(actor.team())
            && actor.collisionGroup() == 214780095
            && actor.level() == 1
            && !actor.controllable(),
        "drop actor metadata matches GroundLootCodec.drops contract");

    // Cross-check parity against GroundLootCodec.drops / GroundLootCodec.readDrops
    var weapon =
        new EquipmentCodec.Weapon(
            ItemHash.of("Ore"), 444, 1, "Common", 0.0F, 0.0F, 0, new TreeMap<>(), Map.of());
    byte[] groundBytes =
        GroundLootCodec.drops(
            List.of(
                new GroundLootCodec.Drop(
                    444, 215.25F, 4.5F, -88.75F, 0.6F, 0.0F, 0.8F, 700, 3,
                    StageSettlementCodec.item(weapon, 0L))));
    GroundLootCodec.Drop groundDec = GroundLootCodec.readDrops(groundBytes).getFirst();
    check(
        groundDec.serial() == actor.serial()
            && groundDec.x() == actor.posX()
            && groundDec.y() == actor.posY()
            && groundDec.z() == actor.posZ()
            && groundDec.dx() == actor.dirX()
            && groundDec.dy() == actor.dirY()
            && groundDec.dz() == actor.dirZ()
            && groundDec.owner() == dropDec.ownerSerial()
            && groundDec.rank() == dropDec.dropNpcRankType(),
        "0x927A real-coordinate drop aligns with GroundLootCodec 0x75A0 contract");

    // 2. encodeDropItemPacket with item == null preserves legal empty drop branch (itemExists=false)
    Packet emptyDropPkt =
        P12CombatReports.encodeDropItemPacket(
            445, 700, null, 1, 10.0F, 0.0F, 20.0F, 0.0F, 0.0F, 1.0F);
    P12ConditionalS2cCodec.DropItemData emptyDropDec =
        P12ConditionalS2cCodec.decodeDropItem(emptyDropPkt.body());
    check(
        !emptyDropDec.itemExists()
            && emptyDropDec.itemInstance() == null
            && emptyDropDec.actor().actorId().isEmpty()
            && emptyDropDec.actor().posX() == 10.0F
            && emptyDropDec.actor().posZ() == 20.0F,
        "null item preserves itemExists=false with real coordinates");

    // 3. Non-finite coordinates/direction throw IllegalArgumentException for all 6 components
    float[][] nonFiniteCases = {
      {Float.NaN, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F},
      {0.0F, Float.POSITIVE_INFINITY, 0.0F, 0.0F, 0.0F, 1.0F},
      {0.0F, 0.0F, Float.NEGATIVE_INFINITY, 0.0F, 0.0F, 1.0F},
      {0.0F, 0.0F, 0.0F, Float.NaN, 0.0F, 1.0F},
      {0.0F, 0.0F, 0.0F, 0.0F, Float.POSITIVE_INFINITY, 1.0F},
      {0.0F, 0.0F, 0.0F, 0.0F, 0.0F, Float.NEGATIVE_INFINITY}
    };
    for (int i = 0; i < nonFiniteCases.length; i++) {
      float[] c = nonFiniteCases[i];
      boolean rejected = false;
      try {
        P12CombatReports.encodeDropItemPacket(446, 700, item, 1, c[0], c[1], c[2], c[3], c[4], c[5]);
      } catch (IllegalArgumentException expected) {
        rejected = true;
      }
      check(rejected, "encodeDropItemPacket rejects non-finite component index=" + i);
    }

    // 4. Legacy 4-arg @Deprecated overload forwards to origin with empty actorId (no "DropActor")
    Packet legacyDrop = P12CombatReports.encodeDropItemPacket(447, 700, item, 1);
    P12ConditionalS2cCodec.DropItemData legacyDec =
        P12ConditionalS2cCodec.decodeDropItem(legacyDrop.body());
    check(
        legacyDec.actor().actorId().isEmpty()
            && legacyDec.actor().posX() == 0.0F
            && legacyDec.actor().posY() == 0.0F
            && legacyDec.actor().posZ() == 0.0F
            && legacyDec.actor().dirZ() == 1.0F,
        "legacy 4-arg encodeDropItemPacket forwards with empty actorId and origin fallback");

    // 5. encodeActionSyncPacket round-trip
    var syncInput =
        P12ConditionalS2cCodec.ActionSyncData.passive(700, 12, 0xABCD, Map.of("Mode", "Dash"));
    Packet actionPkt = P12CombatReports.encodeActionSyncPacket(syncInput);
    check(actionPkt.opcode() == P12ConditionalS2cCodec.OP_ACTION_SYNC, "0x66DC opcode");
    P12ConditionalS2cCodec.ActionSyncData syncDec =
        P12ConditionalS2cCodec.decodeActionSync(P12ConditionalS2cCodec.OP_ACTION_SYNC, actionPkt.body());
    check(
        syncDec.serial() == 700
            && syncDec.actionSerial() == 12
            && syncDec.actionHash() == 0xABCD
            && "Dash".equals(syncDec.params().get("Mode")),
        "encodeActionSyncPacket round-trip");

    // 6. encodeProjectileHitPacket (@Deprecated 22-byte private-server test boundary)
    Packet hitPkt =
        P12CombatReports.encodeProjectileHitPacket(
            new P12ConditionalS2cCodec.ProjectileHitData(
                List.of(new P12ConditionalS2cCodec.HitInfoEntry(9001, 700, 4321L, true, true, 3))));
    check(hitPkt.opcode() == P12ConditionalS2cCodec.OP_PROJECTILE_HIT, "0xCC65 opcode");
    P12ConditionalS2cCodec.ProjectileHitData hitDec =
        P12ConditionalS2cCodec.decodeProjectileHit(hitPkt.body());
    check(
        hitDec.hits().size() == 1
            && hitDec.hits().getFirst().targetSerial() == 9001
            && hitDec.hits().getFirst().damage() == 4321L
            && hitDec.hits().getFirst().critical()
            && hitDec.hits().getFirst().backAttack(),
        "encodeProjectileHitPacket 22B private-server round-trip");
    Packet emptyHitPkt =
        P12CombatReports.encodeProjectileHitPacket(
            new P12ConditionalS2cCodec.ProjectileHitData(List.of()));
    check(
        P12ConditionalS2cCodec.decodeProjectileHit(emptyHitPkt.body()).hits().isEmpty(),
        "encodeProjectileHitPacket empty hits round-trip");
  }

  private static void verifyCombatReportValuesBoundaries() throws Exception {
    Class<?> valuesClass = Class.forName("org.jfzr.feature.CombatReportValues");
    Method readTrailingCount = valuesClass.getDeclaredMethod("readTrailingCount", byte[].class);
    Method readWstr = valuesClass.getDeclaredMethod("readWstr", PacketReader.class);
    Method readF32 = valuesClass.getDeclaredMethod("readF32", PacketReader.class);
    readTrailingCount.setAccessible(true);
    readWstr.setAccessible(true);
    readF32.setAccessible(true);

    // 1. readTrailingCount boundaries
    check(((int) readTrailingCount.invoke(null, (Object) new byte[0])) == 0, "readTrailingCount 0B -> 0");
    check(((int) readTrailingCount.invoke(null, (Object) new byte[7])) == 0, "readTrailingCount 7B -> 0");
    byte[] countBody = new PacketWriter().u32(0x1234).u32(19).toByteArray();
    check(((int) readTrailingCount.invoke(null, (Object) countBody)) == 19, "readTrailingCount normal");
    byte[] zeroCount = new PacketWriter().u32(0x1234).u32(0).toByteArray();
    check(((int) readTrailingCount.invoke(null, (Object) zeroCount)) == 0, "readTrailingCount zero");

    // 2. readWstr boundaries: < 2B, 0 units, overflow units, ASCII with/without NUL, Chinese UTF-16LE
    check("".equals(readWstr.invoke(null, new PacketReader(new byte[1]))), "readWstr < 2B -> empty");
    check(
        "".equals(readWstr.invoke(null, new PacketReader(new PacketWriter().u16(0).toByteArray()))),
        "readWstr 0 units -> empty");
    check(
        "".equals(
            readWstr.invoke(null, new PacketReader(new PacketWriter().u16(10).u16(0x41).toByteArray()))),
        "readWstr truncated units -> empty");
    check(
        "BUFF_OK".equals(readWstr.invoke(null, new PacketReader(RoleListBuilder.wstr("BUFF_OK")))),
        "readWstr strips trailing UTF-16LE NUL");
    byte[] rawNoNull = "RAW".getBytes(StandardCharsets.UTF_16LE);
    byte[] noNullWstr = new PacketWriter().u16(3).bytes(rawNoNull).toByteArray();
    check("RAW".equals(readWstr.invoke(null, new PacketReader(noNullWstr))), "readWstr without NUL");
    check(
        "火焰地面".equals(readWstr.invoke(null, new PacketReader(RoleListBuilder.wstr("火焰地面")))),
        "readWstr decodes Chinese UTF-16LE");

    // 3. readF32 boundaries: zero, negative, positive, NaN, +Infinity
    byte[] floats =
        new PacketWriter()
            .f32(0.0F)
            .f32(-45.25F)
            .f32(120.5F)
            .f32(Float.NaN)
            .f32(Float.POSITIVE_INFINITY)
            .toByteArray();
    PacketReader fr = new PacketReader(floats);
    check(((float) readF32.invoke(null, fr)) == 0.0F, "readF32 0.0F");
    check(((float) readF32.invoke(null, fr)) == -45.25F, "readF32 -45.25F");
    check(((float) readF32.invoke(null, fr)) == 120.5F, "readF32 120.5F");
    check(Float.isNaN((float) readF32.invoke(null, fr)), "readF32 NaN");
    check(Float.isInfinite((float) readF32.invoke(null, fr)), "readF32 +Infinity");
  }
  private static Path createMinimalFormulaResourceRoot() throws Exception {
    Path root = Files.createTempDirectory("p12-crit-back-res-");
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.writeString(
        formulaDir.resolve("NpcStatus.lua"),
        "NpcStatus[\"MaxHp\"][1].Basis = 1000;\n");
    Files.writeString(
        formulaDir.resolve("RequiredValueTable.lua"),
        """
        RequiredArmorList[1] = 100;
        Armor_BaseProbability = 0.0;
        Armor_DeltaPerValueDiff = 0.0;
        Armor_Min = 0.0;
        Armor_Max = 0.0;
        RequiredCriticalRatingList[1] = 100;
        CriticalRating_BaseProbability = 0.0;
        CriticalRating_DeltaPerValueDiff = 0.0;
        CriticalRating_Min = 0.0;
        CriticalRating_Max = 0.0;
        RequiredEvadeCriticalRatingList[1] = 100;
        EvadeCriticalRating_BaseProbability = 0.0;
        EvadeCriticalRating_DeltaPerValueDiff = 0.0;
        EvadeCriticalRating_Min = 0.0;
        EvadeCriticalRating_Max = 0.0;
        """);
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></Root>");
    return root;
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyDeathAndActiveDungeonGuards() throws Exception {
    // 1. CombatActionRouter: stage.reward (0x1B1D) & stage.wave (0x59CB) death-state guard
    Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
    buildRoutes.setAccessible(true);
    UnifiedOpcodeDispatcher<GameHandler> routes =
        (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);
    var rewardTarget = routes.resolve(0x1B1D, false, false);
    var waveTarget = routes.resolve(0x59CB, false, false);
    check(rewardTarget != null && "stage.reward".equals(rewardTarget.name()), "0x1B1D routes to stage.reward");
    check(waveTarget != null && "stage.wave".equals(waveTarget.name()), "0x59CB routes to stage.wave");

    // Null session and non-town dead session (HP == 0.0) are blocked before touching GameHandler
    rewardTarget.action().run(null, null, new Packet(0x1B1D, new byte[0]));
    waveTarget.action().run(null, null, new Packet(0x59CB, new byte[0]));

    Session deadDungeon = new Session("p12-dead-router", null, Stage.GAME);
    deadDungeon.villageEntry(false);
    deadDungeon.dungeonRunId("guard-router-run");
    deadDungeon.combatPlayerHp(0.0);
    rewardTarget.action().run(null, deadDungeon, new Packet(0x1B1D, new byte[0]));
    waveTarget.action().run(null, deadDungeon, new Packet(0x59CB, new byte[0]));

    // Uninitialized sentinel HP (-1.0) and alive HP (> 0.0) are NOT blocked by death guard
    Session uninitDungeon = new Session("p12-uninit-router", null, Stage.GAME);
    uninitDungeon.villageEntry(false);
    uninitDungeon.dungeonRunId("guard-router-run");
    check(uninitDungeon.combatPlayerHp() == -1.0, "fresh session defaults combatPlayerHp to -1.0");
    check(
        throwsNpeOnNullHandler(rewardTarget, uninitDungeon, 0x1B1D),
        "stage.reward allows uninitialized HP (-1.0) past death guard");
    check(
        throwsNpeOnNullHandler(waveTarget, uninitDungeon, 0x59CB),
        "stage.wave allows uninitialized HP (-1.0) past death guard");

    uninitDungeon.combatPlayerHp(250.0);
    check(
        throwsNpeOnNullHandler(rewardTarget, uninitDungeon, 0x1B1D),
        "stage.reward allows alive HP (> 0.0) past death guard");
    check(
        throwsNpeOnNullHandler(waveTarget, uninitDungeon, 0x59CB),
        "stage.wave allows alive HP (> 0.0) past death guard");

    // 2. P12CombatReports: OP_RENEW_SECTOR & OP_STAGE_FAIL active-dungeon, death, and idempotency guards
    Path dir = Files.createTempDirectory("p12-stage-guards-");
    Path dbPath = dir.resolve("stage-guards.sqlite");
    Session session = new Session("p12-stage-guard-session", null, Stage.GAME);
    session.characterId(808);
    session.playerSerial(8080);
    session.currentStage("Ep03Stage02");
    session.combatSector("Sector02");
    session.dungeonDifficulty(3);
    long roomNumber = 8080L;
    Database db = new Database(dbPath.toString());
    try {
      P12CombatReports.clearState(session);
      var state = P12CombatReports.stateOf(session);
      state.activeProjectiles.add(777);

      // Town session: OP_RENEW_SECTOR and OP_STAGE_FAIL ignored with no DB write
      session.villageEntry(true);
      session.dungeonRunId("guard-run-town");
      session.combatPlayerHp(500.0);
      check(
          P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null),
          "town OP_RENEW_SECTOR consumed");
      check(state.sectorRenewals == 0, "town OP_RENEW_SECTOR does not increment sectorRenewals");
      check(state.activeProjectiles.contains(777), "town OP_RENEW_SECTOR does not clear activeProjectiles");
      check(watchableRoomState(db, roomNumber) == null, "town OP_RENEW_SECTOR does not write watchable room");
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
      check(!state.stageFailed, "town OP_STAGE_FAIL does not set stageFailed");

      // Non-town without dungeonRunId: OP_RENEW_SECTOR and OP_STAGE_FAIL ignored
      session.villageEntry(false);
      session.dungeonRunId(null);
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null);
      check(state.sectorRenewals == 0, "null dungeonRunId OP_RENEW_SECTOR ignored");
      check(watchableRoomState(db, roomNumber) == null, "null dungeonRunId OP_RENEW_SECTOR does not write DB");
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
      check(!state.stageFailed, "null dungeonRunId OP_STAGE_FAIL ignored");

      // Active dungeon while dead (combatPlayerHp == 0.0): OP_RENEW_SECTOR ignored
      session.dungeonRunId("guard-run-1");
      session.combatPlayerHp(0.0);
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null);
      check(state.sectorRenewals == 0, "dead OP_RENEW_SECTOR does not increment sectorRenewals");
      check(state.activeProjectiles.contains(777), "dead OP_RENEW_SECTOR preserves activeProjectiles");
      check(watchableRoomState(db, roomNumber) == null, "dead OP_RENEW_SECTOR does not write DB");

      // Active dungeon with uninitialized HP (-1.0): OP_RENEW_SECTOR accepted
      session.combatPlayerHp(-1.0);
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null);
      check(state.sectorRenewals == 1, "uninitialized HP (-1.0) OP_RENEW_SECTOR accepted");
      check(state.activeProjectiles.isEmpty(), "accepted OP_RENEW_SECTOR clears activeProjectiles");
      check("ACTIVE".equals(watchableRoomState(db, roomNumber)), "accepted OP_RENEW_SECTOR registers watchable room");

      // Town / null-run OP_STAGE_FAIL must not close an existing active watchable room
      session.villageEntry(true);
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
      check(!state.stageFailed && "ACTIVE".equals(watchableRoomState(db, roomNumber)),
          "town OP_STAGE_FAIL does not close active watchable room");
      session.villageEntry(false);

      // First OP_STAGE_FAIL in active dungeon (even while dead) succeeds once and closes room
      session.combatPlayerHp(0.0);
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
      check(state.stageFailed, "first OP_STAGE_FAIL marks stageFailed");
      check("CLOSED".equals(watchableRoomState(db, roomNumber)), "first OP_STAGE_FAIL closes watchable room");

      // Duplicate OP_STAGE_FAIL in same run is idempotent and does not trigger another DB write
      try (var conn = db.open();
          var ps = conn.prepareStatement("UPDATE g12_watchable_stage_room SET state = 'ACTIVE' WHERE room_number = ?")) {
        ps.setLong(1, roomNumber);
        ps.executeUpdate();
      }
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
      check("ACTIVE".equals(watchableRoomState(db, roomNumber)),
          "duplicate OP_STAGE_FAIL in same run does not re-trigger onStageEnded DB write");

      // OP_RENEW_SECTOR after stageFailed in same run (even after revive) is rejected
      session.combatPlayerHp(500.0);
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null);
      check(state.sectorRenewals == 1, "OP_RENEW_SECTOR after stageFailed in same run is ignored");

      // New dungeon run resets stageFailed and allows OP_RENEW_SECTOR + OP_STAGE_FAIL again
      session.dungeonRunId("guard-run-2");
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null);
      check(!state.stageFailed && state.sectorRenewals == 2,
          "new dungeonRunId resets stageFailed and accepts OP_RENEW_SECTOR");
      P12CombatReports.handle(db, session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null);
      check(state.stageFailed && "CLOSED".equals(watchableRoomState(db, roomNumber)),
          "new dungeonRunId accepts OP_STAGE_FAIL and closes watchable room");
    } finally {
      P12CombatReports.clearState(session);
      org.jfzr.feature.P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyAuthoritativeCriticalAndLiveNpcBackAttack() throws Exception {
    String prevAllowLegacy = System.getProperty("jfzr.combat.allowLegacy22bProjectileHit");
    System.setProperty("jfzr.combat.allowLegacy22bProjectileHit", "true");
    Path resourceRoot = createMinimalFormulaResourceRoot();
    try {
      FormulaTables tables = FormulaTables.load(resourceRoot);
      DamageFormulaEngine damageEngine = new DamageFormulaEngine(tables);

      int playerSerial = 777;
      int npcSerial = 9777;
      int unknownSerial = 9888;
      int deadSerial = 9999;

      Session session = new Session("p12-crit-back-session", null, Stage.GAME);
      session.villageEntry(false);
      session.identityFrameSent(true);
      session.playerSerial(playerSerial);
      session.combatPlayerHp(500.0);
      session.scenePosition(new float[] {50f, 0f, 0f});
      session.sceneDirection(new float[] {1f, 0f, 0f});

      StageCombatState room = new StageCombatState();
      Field engineField = StageCombatState.class.getDeclaredField("damageEngine");
      engineField.setAccessible(true);
      engineField.set(room, damageEngine);
      Field levelField = StageCombatState.class.getDeclaredField("roleLevel");
      levelField.setAccessible(true);
      levelField.setInt(room, 1);

      Field rosterField = StageCombatState.class.getDeclaredField("roster");
      rosterField.setAccessible(true);
      Object roster = rosterField.get(room);
      Field opponentsField = roster.getClass().getDeclaredField("opponents");
      opponentsField.setAccessible(true);
      Map<Integer, Object> opponents = (Map<Integer, Object>) opponentsField.get(roster);
      Class<?> opponentClass = Class.forName("org.jfzr.protocol.StageMonsterRoster$Opponent");
      var opponentCtor =
          opponentClass.getDeclaredConstructor(String.class, NpcCombatStatsResolver.Stats.class);
      opponentCtor.setAccessible(true);

      var npcActor = new DamageFormulaEngine.Actor(1, false, "NORMAL", Map.of("Armor", 0.0));
      var npcStats = new NpcCombatStatsResolver.Stats(1000L, npcActor);
      opponents.put(npcSerial, opponentCtor.newInstance("GoblinWarrior", npcStats));
      opponents.put(deadSerial, opponentCtor.newInstance("GoblinDead", npcStats));
      room.monsterHp(npcSerial, 1000.0);
      room.monsterHp(deadSerial, 0.0);
      room.markDestroyed(new int[] {deadSerial});

      Field geometryField = StageCombatState.class.getDeclaredField("geometry");
      geometryField.setAccessible(true);
      EncounterGeometry geometry = (EncounterGeometry) geometryField.get(room);
      // NPC spawns at (100, 0) facing +X; dead NPC spawns at (110, 0) facing +X (non-zero coords).
      geometry.npc(npcSerial, new EncounterGeometry.Pose(100, 0, 1, 0));
      geometry.npc(deadSerial, new EncounterGeometry.Pose(110, 0, 1, 0));
      session.lootPosition(npcSerial, new float[] {100f, 0f, 0f});
      session.lootPosition(deadSerial, new float[] {110f, 0f, 0f});

      // Anchor player at (50, 0) and step to (60, 0) facing +X -> behind spawn pose of npcSerial.
      room.observeMotion(
          session,
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, 50f, 0f, 0f, 1000)));
      room.observeMotion(
          session,
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, 60f, 0f, 0f, 1050)));
      check(geometry.behind(npcSerial, System.nanoTime()), "player starts behind spawned NPC facing +X");

      // 1. 100% critical hit from behind (non-lethal) -> 0xCC65 critical=true, backAttack=true, hitFlags=0.
      session.actorStatusValues(Map.of("AttackPower", 100.0, "CriticalBonusRate", 1.0));
      List<Packet> critBackPackets = new ArrayList<>();
      byte[] hitPayload = projectileHitEntriesBody(new int[][] {{npcSerial, playerSerial}});
      int applied =
          room.onHitReport(
              session, hitPayload, (op, body) -> critBackPackets.add(new Packet(op, body)));
      check(applied == 1, "guaranteed crit hit applied");
      Packet critHitPkt =
          critBackPackets.stream()
              .filter(p -> p.opcode() == P12ConditionalS2cCodec.OP_PROJECTILE_HIT)
              .findFirst()
              .orElse(null);
      check(critHitPkt != null, "0xCC65 emitted for critical hit");
      var critHit = P12ConditionalS2cCodec.decodeProjectileHit(critHitPkt.body()).hits().getFirst();
      check(critHit.critical(), "0xCC65 HitInfoEntry.critical reflects authoritative critical=true");
      check(critHit.backAttack(), "0xCC65 HitInfoEntry.backAttack reflects initial behind=true");
      check(critHit.hitFlags() == 0, "non-lethal hit preserves hitFlags=0");

      // 2. NPC moves toward -X (from x=100 to x=80): facing flips to -X, so player at x=60 is now in front.
      room.observeMotion(
          session,
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(npcSerial, 80f, 0f, 0f, 1100)));
      check(
          !geometry.behind(npcSerial, System.nanoTime()),
          "NPC turning toward -X invalidates stale spawn-based behind check");

      // Vertical-only movement (dx=0, dz=0) must preserve NPC's updated -X facing.
      room.observeMotion(
          session,
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(npcSerial, 80f, 120f, 0f, 1120)));
      check(
          !geometry.behind(npcSerial, System.nanoTime()),
          "vertical-only NPC sample preserves updated facing");

      // Unknown, destroyed, and OP_REBIRTH_POS samples must not mutate NPC geometry.
      room.observeMotion(
          session,
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(unknownSerial, 50f, 0f, 0f, 1130)));
      room.observeMotion(
          session,
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(deadSerial, 80f, 0f, 0f, 1140)));
      room.observeMotion(
          session,
          new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(npcSerial, 300f, 0f, 0f)));
      check(
          geometry.behind(deadSerial, System.nanoTime()),
          "destroyed NPC motion sample does not overwrite geometry");
      check(
          !geometry.behind(npcSerial, System.nanoTime()),
          "OP_REBIRTH_POS does not overwrite NPC geometry");

      // 3. 0% critical hit from in front of turned NPC -> critical=false, backAttack=false.
      session.actorStatusValues(Map.of("AttackPower", 100.0, "CriticalBonusRate", 0.0));
      List<Packet> nonCritFrontPackets = new ArrayList<>();
      int appliedNonCrit =
          room.onHitReport(
              session, hitPayload, (op, body) -> nonCritFrontPackets.add(new Packet(op, body)));
      check(appliedNonCrit == 1, "non-crit front hit applied");
      Packet nonCritPkt =
          nonCritFrontPackets.stream()
              .filter(p -> p.opcode() == P12ConditionalS2cCodec.OP_PROJECTILE_HIT)
              .findFirst()
              .orElse(null);
      check(nonCritPkt != null, "0xCC65 emitted for non-crit front hit");
      var nonCritHit = P12ConditionalS2cCodec.decodeProjectileHit(nonCritPkt.body()).hits().getFirst();
      check(!nonCritHit.critical(), "0xCC65 HitInfoEntry.critical reflects authoritative critical=false");
      check(!nonCritHit.backAttack(), "0xCC65 HitInfoEntry.backAttack reflects front hit after NPC turn");
      check((nonCritHit.hitFlags() & 1) == 0, "non-lethal front hit preserves bit0=0");

      // 4. Player flanks behind turned NPC (NPC at x=80 facing -X -> behind is +X side facing -X).
      room.observeMotion(
          session,
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, 100f, 0f, 0f, 1200)));
      room.observeMotion(
          session,
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, 95f, 0f, 0f, 1250)));
      check(
          geometry.behind(npcSerial, System.nanoTime()),
          "flanking behind moved NPC facing -X restores behind=true");

      // Lethal guaranteed critical back-attack -> critical=true, backAttack=true, hitFlags=1.
      session.actorStatusValues(Map.of("AttackPower", 5000.0, "CriticalBonusRate", 1.0));
      List<Packet> lethalPackets = new ArrayList<>();
      int appliedLethal =
          room.onHitReport(
              session, hitPayload, (op, body) -> lethalPackets.add(new Packet(op, body)));
      check(appliedLethal == 1, "lethal crit back-attack applied");
      Packet lethalPkt =
          lethalPackets.stream()
              .filter(p -> p.opcode() == P12ConditionalS2cCodec.OP_PROJECTILE_HIT)
              .findFirst()
              .orElse(null);
      check(lethalPkt != null, "0xCC65 emitted for lethal crit back-attack");
      var lethalHit = P12ConditionalS2cCodec.decodeProjectileHit(lethalPkt.body()).hits().getFirst();
      check(lethalHit.critical(), "lethal 0xCC65 HitInfoEntry.critical is true");
      check(lethalHit.backAttack(), "lethal 0xCC65 HitInfoEntry.backAttack is true");
      check((lethalHit.hitFlags() & 1) == 1, "lethal hit preserves bit0=1");
    } finally {
      if (prevAllowLegacy == null) {
        System.clearProperty("jfzr.combat.allowLegacy22bProjectileHit");
      } else {
        System.setProperty("jfzr.combat.allowLegacy22bProjectileHit", prevAllowLegacy);
      }
      deleteTree(resourceRoot);
    }
  }

  private static byte[] buildSingleHitReport(int targetSerial, int attackerSerial) {
    byte[] payload = new byte[8 + 109 + 3];
    put32(payload, 0, StageCombatState.HIT_MAGIC);
    put32(payload, 4, 1);
    put32(payload, 8 + 8, targetSerial);
    put32(payload, 8 + 12, attackerSerial);
    return payload;
  }

  private static Path writeMinimalFormulaFixture() throws Exception {
    Path root = Files.createTempDirectory("p12-combat-feedback-formula-");
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 1000;\n");
    Files.writeString(
        formulaDir.resolve("RequiredValueTable.lua"),
        String.join(
            "\n",
            "RequiredArmorList[1] = 100;",
            "Armor_BaseProbability = 0.0;",
            "Armor_DeltaPerValueDiff = 0.0;",
            "Armor_Min = 0.0;",
            "Armor_Max = 0.75;",
            "RequiredCriticalRatingList[1] = 100;",
            "CriticalRating_BaseProbability = 0.0;",
            "CriticalRating_DeltaPerValueDiff = 0.5;",
            "CriticalRating_Min = 0.0;",
            "CriticalRating_Max = 1.0;",
            "RequiredHitRatingList[1] = 100;",
            "HitRating_BaseProbability = 1.0;",
            "HitRating_DeltaPerValueDiff = 0.0;",
            "HitRating_Min = 0.0;",
            "HitRating_Max = 1.0;",
            "RequiredEvadeRatingList[1] = 100;",
            "EvadeRating_BaseProbability = 0.0;",
            "EvadeRating_DeltaPerValueDiff = 0.0;",
            "EvadeRating_Min = 0.0;",
            "EvadeRating_Max = 1.0;",
            "RequiredEvadeCriticalRatingList[1] = 100;",
            "EvadeCriticalRating_BaseProbability = 0.0;",
            "EvadeCriticalRating_DeltaPerValueDiff = 0.0;",
            "EvadeCriticalRating_Min = 0.0;",
            "EvadeCriticalRating_Max = 1.0;\n"));
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate/></item></StageDifficultySettings></Root>");
    return root;
  }

  @SuppressWarnings("unchecked")
  private static void bindTestOpponent(
      StageCombatState room, int npcSerial, String npcId, long maxHp, Map<String, Double> stats)
      throws Exception {
    Field rosterField = StageCombatState.class.getDeclaredField("roster");
    rosterField.setAccessible(true);
    Object roster = rosterField.get(room);
    Field opponentsField = roster.getClass().getDeclaredField("opponents");
    opponentsField.setAccessible(true);
    Map<Integer, Object> opponents = (Map<Integer, Object>) opponentsField.get(roster);
    Class<?> opponentClass = Class.forName("org.jfzr.protocol.StageMonsterRoster$Opponent");
    var opponentCtor =
        opponentClass.getDeclaredConstructor(
            String.class, org.jfzr.combat.NpcCombatStatsResolver.Stats.class);
    opponentCtor.setAccessible(true);
    var actor = new org.jfzr.combat.DamageFormulaEngine.Actor(1, false, "NORMAL", stats);
    var npcStats = new org.jfzr.combat.NpcCombatStatsResolver.Stats(maxHp, actor);
    opponents.put(npcSerial, opponentCtor.newInstance(npcId, npcStats));
    room.monsterHp(npcSerial, (double) maxHp);
  }

  private static org.jfzr.protocol.P12ConditionalS2cCodec.HitInfoEntry dispatchAndDecodeHit(
      StageCombatState room, Session session, int targetSerial, int attackerSerial) {
    List<Packet> sent = new ArrayList<>();
    int applied =
        room.onHitReport(
            session,
            buildSingleHitReport(targetSerial, attackerSerial),
            (op, body) -> sent.add(new Packet(op, body)));
    check(applied == 1, "hit report applies single contact");
    Packet hitPacket = null;
    for (Packet pkt : sent) {
      if (pkt.opcode() == org.jfzr.protocol.P12ConditionalS2cCodec.OP_PROJECTILE_HIT) {
        hitPacket = pkt;
      }
    }
    check(hitPacket != null, "0xCC65 ProjectileHit emitted");
    var decoded = org.jfzr.protocol.P12ConditionalS2cCodec.decodeProjectileHit(hitPacket.body());
    check(decoded.hits().size() == 1, "0xCC65 contains single HitInfoEntry");
    return decoded.hits().get(0);
  }

  private static void verifyCombatFeedbackCritPoseAirborneCombo() throws Exception {
    check(HitFeedbackValidator.airborne(1, 1.5, 1), "legacy airborne preserved for valid reach");
    check(!HitFeedbackValidator.airborne(Double.NaN, 1, 2), "legacy airborne rejects NaN");
    check(!HitFeedbackValidator.airborneAboveGround(0, 0, 0, 20, 400), "target at groundY not airborne");
    check(!HitFeedbackValidator.airborneAboveGround(0, 19.9, 0, 20, 400), "target below minLift not airborne");
    check(!HitFeedbackValidator.airborneAboveGround(0, 100, 0, 20, 50), "target beyond reach not airborne");
    check(!HitFeedbackValidator.airborneAboveGround(Double.NaN, 100, 0, 20, 400), "NaN playerY rejected");
    check(!HitFeedbackValidator.airborneAboveGround(0, Double.NaN, 0, 20, 400), "NaN targetY rejected");
    check(!HitFeedbackValidator.airborneAboveGround(0, 100, Double.NaN, 20, 400), "NaN groundY rejected");
    check(!HitFeedbackValidator.airborneAboveGround(0, 100, 0, 0, 400), "non-positive minLift rejected");
    check(!HitFeedbackValidator.airborneAboveGround(0, 100, 0, 20, -1), "negative reach rejected");
    check(HitFeedbackValidator.airborneAboveGround(0, 120, 0, 20, 400), "lifted target is airborne");

    String prevAllowLegacy = System.getProperty("jfzr.combat.allowLegacy22bProjectileHit");
    System.setProperty("jfzr.combat.allowLegacy22bProjectileHit", "true");
    Path formulaRoot = writeMinimalFormulaFixture();
    try {
      var tables = org.jfzr.combat.FormulaTables.load(formulaRoot);
      var engine = new org.jfzr.combat.DamageFormulaEngine(tables);
      StageCombatState room = new StageCombatState();
      Field engineField = StageCombatState.class.getDeclaredField("damageEngine");
      engineField.setAccessible(true);
      engineField.set(room, engine);
      Field levelField = StageCombatState.class.getDeclaredField("roleLevel");
      levelField.setAccessible(true);
      levelField.setInt(room, 1);
      int playerSerial = 700;
      int npcSerial = 800;
      Session session = new Session("p12-feedback-session", null, Stage.GAME);
      session.playerSerial(playerSerial);
      session.identityFrameSent(true);
      session.villageEntry(false);
      session.scenePosition(new float[] {10f, 0f, 30f});
      session.sceneDirection(new float[] {0f, 0f, -1f});
      session.actorStatusValues(
          Map.of(
              "MaxHp", 10000.0,
              "AttackPower", 1000.0,
              "CriticalBonusRate", 2.0,
              "CriticalDamageRate", 2.0));
      session.combatPlayerHp(10000.0);

      // Register named NPC facing +Z at non-zero (10, 0, 0)
      byte[] spawnFrame =
          org.jfzr.protocol.NpcSpawnCodec.encode(
              org.jfzr.protocol.NpcSpawnCodec.wave(
                  "TestGoblin", "", npcSerial, 0, 10f, 0f, 0f, 0f, 1f, 10000L, 1f, 1f, 1f));
      room.noteFrame(session, 1, org.jfzr.protocol.NpcSpawnCodec.CREATE_NPC, spawnFrame);
      bindTestOpponent(room, npcSerial, "TestGoblin", 10000L, Map.of("AttackPower", 100.0, "Armor", 0.0));

      // Anchor and accept player pose at (10, 0, 30) -> (10, 0, 25) facing -Z (in front of NPC facing +Z)
      room.observeMotion(
          session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, 10f, 0f, 30f, 100)));
      room.observeMotion(
          session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, 10f, 0f, 25f, 150)));

      // 2. Authoritative critical passthrough (guaranteed crit) + front hit (not backAttack)
      var critHit = dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      check(critHit.critical(), "authoritative critical=true propagated to 0xCC65");
      check(!critHit.backAttack(), "front attack against +Z NPC is not backAttack");
      check((critHit.hitFlags() & 1) == 0, "non-kill hit has bit0=0");
      check((critHit.hitFlags() & (1 << 2)) == 0, "grounded NPC has FLAG_AIRBORNE=0");

      // Non-crit scenario
      session.actorStatusValues(
          Map.of(
              "MaxHp", 10000.0,
              "AttackPower", 1000.0,
              "CriticalBonusRate", -10.0,
              "CriticalDamageRate", 2.0));
      var nonCritHit = dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      check(!nonCritHit.critical(), "authoritative critical=false propagated to 0xCC65");

      // 3. Real-time NPC motion turns NPC from +Z to -Z -> player at z=25 becomes backAttack
      room.observeMotion(
          session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(npcSerial, 10f, 0f, -20f, 200)));
      var turnedBackHit = dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      check(turnedBackHit.backAttack(), "NPC turning to -Z makes z=25 player hit a backAttack");

      // Advance past 100ms unregistered melee rate window (3 hits/window) before next 3 hits.
      Thread.sleep(110L);

      // Move player within credit budget to front of -Z NPC (z=-45 -> z=-40 facing +Z) -> no longer backAttack
      room.observeMotion(
          session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, 10f, 0f, -45f, 250)));
      room.observeMotion(
          session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, 10f, 0f, -40f, 300)));
      var turnedFrontHit = dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      check(!turnedFrontHit.backAttack(), "former rear side is no longer backAttack after NPC turns");

      // 4. Real-time airborne detection through StageProjectileContact
      room.observeMotion(
          session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(npcSerial, 10f, 120f, -20f, 350)));
      var airHit = dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      check((airHit.hitFlags() & (1 << 2)) != 0, "lifted NPC sets FLAG_AIRBORNE in 0xCC65");

      room.observeMotion(
          session, new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(npcSerial, 10f, 0f, -20f, 400)));
      var landedHit = dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      check((landedHit.hitFlags() & (1 << 2)) == 0, "landed NPC clears FLAG_AIRBORNE in 0xCC65");

      // Advance past 100ms unregistered melee rate window before next 3 hits.
      Thread.sleep(110L);

      // 5. Dynamic counter window active -> FLAG_COUNTER set, then expired -> cleared
      long now = System.nanoTime();
      org.jfzr.protocol.StageCombatCoordinator.updateNpcCounterWindow(
          room, npcSerial, true, now + 5_000_000_000L);
      check(
          org.jfzr.protocol.StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, now),
          "active counter window queries true");
      var counterHit = dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      check((counterHit.hitFlags() & (1 << 1)) != 0, "active counter window sets FLAG_COUNTER");

      org.jfzr.protocol.StageCombatCoordinator.updateNpcCounterWindow(room, npcSerial, true, now - 1L);
      check(
          !org.jfzr.protocol.StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, System.nanoTime()),
          "expired counter window queries false");
      var nonCounterHit = dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      check((nonCounterHit.hitFlags() & (1 << 1)) == 0, "expired counter window clears FLAG_COUNTER");

      // 6. Server-authoritative combo count, timeout decay, player-damaged reset, and kill bit0
      var snapAfterHits =
          org.jfzr.protocol.StageCombatCoordinator.comboSnapshot(room, System.nanoTime());
      check(snapAfterHits.comboCount() == 8, "8 consecutive player hits yield comboCount=8");
      check(snapAfterHits.maxCombo() == 8, "maxCombo tracks peak 8");

      // Timeout decay
      var decayedSnap =
          org.jfzr.protocol.StageCombatCoordinator.comboSnapshot(
              room, snapAfterHits.lastHitNanos() + org.jfzr.protocol.StageCombatCoordinator.COMBO_DECAY_NANOS);
      check(decayedSnap.comboCount() == 0, "comboCount decays to 0 after COMBO_DECAY_NANOS");
      check(decayedSnap.maxCombo() == 8, "maxCombo preserved after decay");

      // Rebuild combo then player takes hit -> combo resets to 0
      Thread.sleep(110L);
      room.monsterHp(npcSerial, 10000.0);
      dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      check(
          org.jfzr.protocol.StageCombatCoordinator.comboSnapshot(room, System.nanoTime()).comboCount() == 1,
          "combo rebuilds to 1 after decay");
      dispatchAndDecodeHit(room, session, playerSerial, npcSerial);
      check(
          org.jfzr.protocol.StageCombatCoordinator.comboSnapshot(room, System.nanoTime()).comboCount() == 0,
          "player taking hit resets comboCount to 0");

      // Kill blow sets FLAG_KILL (bit 0) and clears active counter window
      org.jfzr.protocol.StageCombatCoordinator.updateNpcCounterWindow(
          room, npcSerial, true, System.nanoTime() + 5_000_000_000L);
      room.monsterHp(npcSerial, 1.0);
      var killHit = dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      check((killHit.hitFlags() & 1) != 0, "killing blow preserves bit0 FLAG_KILL");
      check((killHit.hitFlags() & (1 << 1)) != 0, "killing blow during counter window preserves FLAG_COUNTER");
      check(
          !org.jfzr.protocol.StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, System.nanoTime()),
          "dead NPC counter window auto-clears");

      // Sector reset clears comboCount and maxCombo
      room.resetSectorClear();
      var resetSnap =
          org.jfzr.protocol.StageCombatCoordinator.comboSnapshot(room, System.nanoTime());
      check(resetSnap.comboCount() == 0, "sector reset clears comboCount");
      check(resetSnap.maxCombo() == 0, "sector reset clears maxCombo");
    } finally {
      deleteTree(formulaRoot);
    }
  }

  private static void verifyNpcFacingStabilityAndFeedbackContracts() throws Exception {
    Path formulaRoot = writeMinimalFormulaFixture();
    String prevAllowLegacy = System.getProperty("jfzr.combat.allowLegacy22bProjectileHit");
    try {
      var tables = org.jfzr.combat.FormulaTables.load(formulaRoot);
      var engine = new org.jfzr.combat.DamageFormulaEngine(tables);
      StageCombatState room = new StageCombatState();
      Field engineField = StageCombatState.class.getDeclaredField("damageEngine");
      engineField.setAccessible(true);
      engineField.set(room, engine);
      Field levelField = StageCombatState.class.getDeclaredField("roleLevel");
      levelField.setAccessible(true);
      levelField.setInt(room, 1);
      Field geometryField = StageCombatState.class.getDeclaredField("geometry");
      geometryField.setAccessible(true);
      var geometry = (org.jfzr.combat.EncounterGeometry) geometryField.get(room);

      int playerSerial = 701;
      int npcSerial = 801;
      Session session = new Session("p12-facing-contract-session", null, Stage.GAME);
      session.playerSerial(playerSerial);
      session.identityFrameSent(true);
      session.villageEntry(false);
      session.scenePosition(new float[] {-15f, 0f, 0f});
      session.sceneDirection(new float[] {1f, 0f, 0f});
      session.actorStatusValues(
          Map.of("MaxHp", 10000.0, "AttackPower", 1000.0, "CriticalBonusRate", -10.0));
      session.combatPlayerHp(10000.0);

      // 注册初始朝向 (+1, 0) 的怪物位于非零坐标 (10, 0, 0)，玩家绕背至 (-10, 0, 0) 面向 +X
      byte[] spawnFrame =
          org.jfzr.protocol.NpcSpawnCodec.encode(
              org.jfzr.protocol.NpcSpawnCodec.wave(
                  "JitterGoblin", "", npcSerial, 0, 10f, 0f, 1f, 0f, 0f, 10000L, 1f, 1f, 1f));
      room.noteFrame(session, 1, org.jfzr.protocol.NpcSpawnCodec.CREATE_NPC, spawnFrame);
      bindTestOpponent(
          room, npcSerial, "JitterGoblin", 10000L, Map.of("AttackPower", 100.0, "Armor", 0.0));
      room.observeMotion(
          session,
          new Packet(
              P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, -15f, 0f, 0f, 100)));
      room.observeMotion(
          session,
          new Packet(
              P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, -10f, 0f, 0f, 150)));
      check(geometry.behind(npcSerial, System.nanoTime()), "玩家在初始 (+1,0) 怪物身后应判定为背击");

      // 连续发送反方向 0.05 微小抖动（<= 0.5）：不翻转朝向，但同步刷新 lootPosition
      room.observeMotion(
          session,
          new Packet(
              P12CombatReports.OP_POSITION_SYNC, positionSyncBody(npcSerial, 9.95f, 0f, 0f, 200)));
      room.observeMotion(
          session,
          new Packet(
              P12CombatReports.OP_POSITION_SYNC, positionSyncBody(npcSerial, 9.90f, 0f, 0f, 250)));
      check(geometry.behind(npcSerial, System.nanoTime()), "位移 <= 0.5 的微小抖动不应翻转怪物朝向");
      float[] jitterPos = session.lootPosition(npcSerial);
      check(
          jitterPos != null && Math.abs(jitterPos[0] - 9.90f) < 1e-4f,
          "微小抖动仍应同步刷新 clientSession.lootPosition");

      // 发送反方向 1.0 有效位移（> 0.5）：朝向翻转为 (-1, 0)，原背后玩家变为正面
      room.observeMotion(
          session,
          new Packet(
              P12CombatReports.OP_POSITION_SYNC, positionSyncBody(npcSerial, 8.90f, 0f, 0f, 300)));
      check(!geometry.behind(npcSerial, System.nanoTime()), "位移 > 0.5 后怪物朝向应正确翻转为 (-1,0)");
      float[] movedPos = session.lootPosition(npcSerial);
      check(
          movedPos != null && Math.abs(movedPos[0] - 8.90f) < 1e-4f,
          "有效位移后应同步刷新 clientSession.lootPosition");

      // 验证 openNpcCounterWindow 持续时长生命周期与非正时长关闭
      long baseNow = 10_000_000_000L;
      org.jfzr.protocol.StageCombatCoordinator.openNpcCounterWindow(
          room, npcSerial, baseNow, 500_000_000L);
      check(
          org.jfzr.protocol.StageCombatCoordinator.isNpcCounterWindowActive(
              room, npcSerial, baseNow + 499_999_999L),
          "openNpcCounterWindow 在持续时长内应保持激活");
      check(
          !org.jfzr.protocol.StageCombatCoordinator.isNpcCounterWindowActive(
              room, npcSerial, baseNow + 500_000_000L),
          "openNpcCounterWindow 到期后应自动失效");
      org.jfzr.protocol.StageCombatCoordinator.openNpcCounterWindow(
          room, npcSerial, baseNow, 500_000_000L);
      org.jfzr.protocol.StageCombatCoordinator.openNpcCounterWindow(room, npcSerial, baseNow, 0L);
      check(
          !org.jfzr.protocol.StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, baseNow),
          "openNpcCounterWindow 传入非正时长应立即关闭窗口");

      // 验证 drainComboUpdate 单次消费语义与跨扇区重置
      check(
          org.jfzr.protocol.StageCombatCoordinator.drainComboUpdate(room, System.nanoTime()) == null,
          "初始无连击变化时 drainComboUpdate 应返回 null");
      dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      var drainedHit =
          org.jfzr.protocol.StageCombatCoordinator.drainComboUpdate(room, System.nanoTime());
      check(
          drainedHit != null && drainedHit.comboCount() == 1 && drainedHit.maxCombo() == 1,
          "命中后 drainComboUpdate 应返回最新连击快照");
      check(
          org.jfzr.protocol.StageCombatCoordinator.drainComboUpdate(room, System.nanoTime()) == null,
          "无新增变化时重复调用 drainComboUpdate 应返回 null");

      dispatchAndDecodeHit(room, session, playerSerial, npcSerial);
      var drainedDamaged =
          org.jfzr.protocol.StageCombatCoordinator.drainComboUpdate(room, System.nanoTime());
      check(
          drainedDamaged != null
              && drainedDamaged.comboCount() == 0
              && drainedDamaged.maxCombo() == 1,
          "玩家受击归零后 drainComboUpdate 应返回归零快照");
      check(
          org.jfzr.protocol.StageCombatCoordinator.drainComboUpdate(room, System.nanoTime()) == null,
          "受击归零消费后重复调用 drainComboUpdate 应返回 null");

      dispatchAndDecodeHit(room, session, npcSerial, playerSerial);
      var preDecay =
          org.jfzr.protocol.StageCombatCoordinator.drainComboUpdate(room, System.nanoTime());
      check(preDecay != null && preDecay.comboCount() == 1, "再次命中应恢复连击数 1");
      var drainedDecay =
          org.jfzr.protocol.StageCombatCoordinator.drainComboUpdate(
              room,
              preDecay.lastHitNanos()
                  + org.jfzr.protocol.StageCombatCoordinator.COMBO_DECAY_NANOS);
      check(
          drainedDecay != null && drainedDecay.comboCount() == 0 && drainedDecay.maxCombo() == 1,
          "连击超时衰减后 drainComboUpdate 应返回归零快照");

      room.resetSectorClear();
      var sectorResetSnap =
          org.jfzr.protocol.StageCombatCoordinator.comboSnapshot(room, System.nanoTime());
      check(
          sectorResetSnap.comboCount() == 0
              && sectorResetSnap.maxCombo() == 0
              && sectorResetSnap.lastHitNanos() == 0L,
          "切换扇区后 comboCount、maxCombo 与 lastHitNanos 均应归零");
      check(
          org.jfzr.protocol.StageCombatCoordinator.drainComboUpdate(room, System.nanoTime()) == null,
          "切换扇区后不应残留旧扇区连击脏状态");
    } finally {
      deleteTree(formulaRoot);
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyProjectileHitEntityWhitelistPreFilter() throws Exception {
    // 1. Direct HitFeedbackValidator.claimPair 8192-noise flood check
    var validator = new HitFeedbackValidator();
    long t0 = 30_000_000_000L;
    long withinWindow = t0 + 10_000_000L;
    int playerSerial = 1001;
    int bossSerial = 2001;
    check(validator.claimPair(playerSerial, bossSerial, t0), "initial (player, boss) claim succeeds");
    int acceptedNoise = 0;
    for (int i = 0; i < 8192; i++) {
      if (validator.claimPair(6000 + i, 70000 + i, withinWindow)) {
        acceptedNoise++;
      }
    }
    check(acceptedNoise == 8191, "exactly 8191 noise pairs fill remaining capacity; 8192nd rejected fail-closed");
    check(
        !validator.claimPair(playerSerial, bossSerial, withinWindow),
        "(player, boss) remains rate-limited within 100ms after 8192-noise flood");
    check(
        !validator.claimPair(99991, 99992, withinWindow),
        "over-capacity noise continues to be rejected fail-closed");

    // 2. Offline fallback (no room entities registered, playerSerial > 0):
    //    only non-zero pairs involving playerSerial pass; fabricated pairs consume 0 validator slots.
    Session offlineSession = new Session("p12-whitelist-offline", null, Stage.GAME);
    offlineSession.playerSerial(playerSerial);
    byte[] playerToBoss = projectileHitBodyWithEntries(playerSerial, new int[] {bossSerial});
    byte[] bossToPlayer = projectileHitBodyWithEntries(bossSerial, new int[] {playerSerial});
    byte[] playerToMob2 = projectileHitBodyWithEntries(playerSerial, new int[] {2002});
    byte[] zeroPair = projectileHitBodyWithEntries(0, new int[] {0});
    byte[] selfHit = projectileHitBodyWithEntries(playerSerial, new int[] {playerSerial});
    byte[] fakePair = projectileHitBodyWithEntries(5001, new int[] {6001});

    check(
        CombatActionRouter.filterProjectileHitRate(offlineSession, playerToBoss, t0) == playerToBoss,
        "offline fallback allows (player, boss)");
    check(
        CombatActionRouter.filterProjectileHitRate(offlineSession, bossToPlayer, t0) == bossToPlayer,
        "offline fallback allows (boss, player)");
    check(
        StageCombatState.readU32Static(
            CombatActionRouter.filterProjectileHitRate(offlineSession, zeroPair, withinWindow), 4) == 0,
        "offline fallback drops (0, 0)");
    check(
        StageCombatState.readU32Static(
            CombatActionRouter.filterProjectileHitRate(offlineSession, selfHit, withinWindow), 4) == 0,
        "offline fallback drops self-hit");
    check(
        StageCombatState.readU32Static(
            CombatActionRouter.filterProjectileHitRate(offlineSession, fakePair, withinWindow), 4) == 0,
        "offline fallback drops fabricated pair unrelated to playerSerial");
    for (int i = 0; i < 8200; i++) {
      byte[] noise = projectileHitBodyWithEntries(5000 + i, new int[] {80000 + i});
      byte[] filtered = CombatActionRouter.filterProjectileHitRate(offlineSession, noise, withinWindow);
      check(StageCombatState.readU32Static(filtered, 4) == 0, "fabricated noise packet dropped at " + i);
    }
    check(
        StageCombatState.readU32Static(
            CombatActionRouter.filterProjectileHitRate(offlineSession, playerToBoss, withinWindow), 4) == 0,
        "(player, boss) stays blocked within 100ms after 8200 fabricated noise packets");
    check(
        CombatActionRouter.filterProjectileHitRate(offlineSession, playerToMob2, withinWindow) == playerToMob2,
        "legitimate new target still passes because fabricated noise consumed 0 validator slots");

    // 3. Populated room (known entities registered in StageCombatState, playerSerial > 0):
    //    unknown peer serials are dropped before HitFeedbackValidator.claimPair.
    Session roomSession = new Session("p12-whitelist-room", null, Stage.GAME);
    roomSession.playerSerial(playerSerial);
    StageCombatState combat = roomSession.stageRoom().combat();
    Field rosterField = StageCombatState.class.getDeclaredField("roster");
    rosterField.setAccessible(true);
    Object roster = rosterField.get(combat);
    Field namesField = roster.getClass().getDeclaredField("namesBySerial");
    namesField.setAccessible(true);
    Map<Integer, String> namesBySerial = (Map<Integer, String>) namesField.get(roster);
    int knownBoss = 3001;
    int knownMob2 = 3002;
    namesBySerial.put(knownBoss, "KnownBoss");
    namesBySerial.put(knownMob2, "KnownMob2");
    check(combat.hasAnyKnownCombatEntity(), "room reports known combat entities present");
    check(combat.hasKnownCombatEntity(knownBoss), "room recognizes knownBoss");
    check(!combat.hasKnownCombatEntity(9999), "room rejects unknown serial 9999");

    byte[] hitKnownBoss = projectileHitBodyWithEntries(playerSerial, new int[] {knownBoss});
    byte[] knownBossHitsPlayer = projectileHitBodyWithEntries(knownBoss, new int[] {playerSerial});
    byte[] hitKnownMob2 = projectileHitBodyWithEntries(playerSerial, new int[] {knownMob2});
    byte[] hitUnknown = projectileHitBodyWithEntries(playerSerial, new int[] {9999});
    byte[] unknownHitsPlayer = projectileHitBodyWithEntries(9999, new int[] {playerSerial});

    check(
        CombatActionRouter.filterProjectileHitRate(roomSession, hitKnownBoss, t0) == hitKnownBoss,
        "populated room allows (player, knownBoss)");
    check(
        CombatActionRouter.filterProjectileHitRate(roomSession, knownBossHitsPlayer, t0) == knownBossHitsPlayer,
        "populated room allows (knownBoss, player)");
    check(
        StageCombatState.readU32Static(
            CombatActionRouter.filterProjectileHitRate(roomSession, hitUnknown, withinWindow), 4) == 0,
        "populated room drops (player, unknown)");
    check(
        StageCombatState.readU32Static(
            CombatActionRouter.filterProjectileHitRate(roomSession, unknownHitsPlayer, withinWindow), 4) == 0,
        "populated room drops (unknown, player)");
    for (int i = 0; i < 8200; i++) {
      byte[] unknownNoise = projectileHitBodyWithEntries(playerSerial, new int[] {90000 + i});
      byte[] filtered = CombatActionRouter.filterProjectileHitRate(roomSession, unknownNoise, withinWindow);
      check(StageCombatState.readU32Static(filtered, 4) == 0, "unknown-peer noise dropped at " + i);
    }
    check(
        StageCombatState.readU32Static(
            CombatActionRouter.filterProjectileHitRate(roomSession, hitKnownBoss, withinWindow), 4) == 0,
        "(player, knownBoss) stays blocked within 100ms after 8200 unknown-peer packets");
    check(
        CombatActionRouter.filterProjectileHitRate(roomSession, hitKnownMob2, withinWindow) == hitKnownMob2,
        "knownMob2 still passes because unknown-peer noise consumed 0 validator slots");
  }

  private static void verifyReadOnlyAuditContractAndFloorLifecycleHardening() throws Exception {
    Path dir = Files.createTempDirectory("p12-c15-hardening-");
    Path dbPath = dir.resolve("c15.sqlite");
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    Session playerA = new Session("p12-c15-playerA", null, Stage.GAME);
    playerA.characterId(8101);
    playerA.account("c15_tester_a");
    playerA.playerSerial(8101);
    playerA.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    playerA.combatPlayerHp(300.0);
    playerA.combatPlayerMp(100.0);

    Session playerB = new Session("p12-c15-playerB", null, Stage.GAME);
    playerB.characterId(8102);
    playerB.account("c15_tester_b");
    playerB.playerSerial(8102);

    try (Database db = new Database(dbPath.toString());
        BuffTickScheduler scheduler = new BuffTickScheduler(null, null)) {
      // 1. Split MP batch (3 x 49% MaxMp = 3 x 245 = 735 > 250 threshold) caught by aggregate audit
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
      byte[] splitMpBatch = mpBatchBody(new int[] {8101, 8101, 8101}, new int[] {245, 245, 245});
      P12CombatReports.handle(
          db, playerA, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, splitMpBatch), scheduler, null);
      check(
          FairPlayReportBridge.lastSignal(playerA).kind() == Signal.Kind.RESOURCE,
          "split 3x49% MP batch triggers RESOURCE aggregate audit");
      check(hasCategory(db, Signal.Kind.RESOURCE), "split MP batch RESOURCE recorded in SessionObservations");
      check(playerA.combatPlayerMp() == 100.0, "split MP batch does not mutate authoritative MP");
      check(
          P12CombatReports.stateOf(playerA).mpBatchCount == 0,
          "enforced rejected split MP batch does not increment mpBatchCount");

      // Saturating overflow test (2 x Integer.MAX_VALUE) under observe-only mode
      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      byte[] overflowMpBatch =
          mpBatchBody(new int[] {8101, 8101}, new int[] {Integer.MAX_VALUE, Integer.MAX_VALUE});
      P12CombatReports.handle(
          db, playerA, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, overflowMpBatch), scheduler, null);
      check(
          FairPlayReportBridge.lastSignal(playerA).kind() == Signal.Kind.RESOURCE,
          "saturating MP batch overflow triggers RESOURCE");
      check(playerA.combatPlayerMp() == 100.0, "observe-only MP batch still does not mutate authoritative MP");

      // 2. OP_HEAL with u64 >= 2^63 (Long.MIN_VALUE) audited while alive and while dead, never mutates HP
      P12CombatReports.handle(
          db, playerA, new Packet(P12CombatReports.OP_HEAL, healBody(8101, 0L)), scheduler, null);
      check(P12CombatReports.stateOf(playerA).healReportCount == 0, "zero deltaHp heal ignored");

      P12CombatReports.handle(
          db, playerA, new Packet(P12CombatReports.OP_HEAL, healBody(8101, Long.MIN_VALUE)), scheduler, null);
      check(
          FairPlayReportBridge.lastSignal(playerA).kind() == Signal.Kind.HP,
          "alive u64 overflow heal (Long.MIN_VALUE) triggers HP audit");
      check(hasCategory(db, Signal.Kind.HP), "u64 overflow heal HP recorded in SessionObservations");
      check(playerA.combatPlayerHp() == 300.0, "alive u64 overflow heal preserves authoritative HP");
      check(P12CombatReports.stateOf(playerA).healReportCount == 0, "u64 overflow heal rejected before count");

      // Mark playerA dead and send u64 overflow heal
      playerA.combatPlayerHp(0.0);
      P12CombatReports.handle(
          db, playerA, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), scheduler, null);
      check(P12CombatReports.stateOf(playerA).dead, "playerA marked dead");
      FairPlayReportBridge.clear(playerA);
      P12CombatReports.handle(
          db, playerA, new Packet(P12CombatReports.OP_HEAL, healBody(8101, Long.MIN_VALUE)), scheduler, null);
      check(
          FairPlayReportBridge.lastSignal(playerA).kind() == Signal.Kind.HP,
          "dead u64 overflow heal triggers HP audit");
      check(playerA.combatPlayerHp() == 0.0, "dead u64 overflow heal preserves authoritative HP");

      // 3. OP_STAGE_FAIL clears owner floors and activeProjectiles without affecting other players
      P12CombatReports.stateOf(playerA).activeProjectiles.add(9001);
      P12CombatReports.handle(
          playerA,
          new Packet(
              P12CombatReports.OP_ADD_FLOOR,
              addFloorNativeBody(8101, 1, "Floor_StageFail_A", 0, 10f, 0f, 20f, 0f, 0f, 1f, 600f)),
          scheduler,
          null);
      P12CombatReports.handle(
          playerB,
          new Packet(
              P12CombatReports.OP_ADD_FLOOR,
              addFloorNativeBody(8102, 1, "Floor_StageFail_B", 0, 30f, 0f, 40f, 0f, 0f, 1f, 600f)),
          scheduler,
          null);
      long nowMs = System.currentTimeMillis();
      check(
          scheduler.activeFloors(nowMs).stream().filter(f -> f.ownerSerial() == 8101).count() == 1,
          "playerA floor active before OP_STAGE_FAIL");
      P12CombatReports.handle(
          db, playerA, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), scheduler, null);
      check(
          scheduler.activeFloors(nowMs).stream().filter(f -> f.ownerSerial() == 8101).count() == 0,
          "OP_STAGE_FAIL clears playerA floors");
      check(
          scheduler.activeFloors(nowMs).stream().filter(f -> f.ownerSerial() == 8102).count() == 1,
          "OP_STAGE_FAIL preserves playerB floors");
      check(
          P12CombatReports.stateOf(playerA).activeProjectiles.isEmpty(),
          "OP_STAGE_FAIL clears playerA activeProjectiles");

      // 4. Per-player active floor cap (MAX_ACTIVE_FLOORS_PER_PLAYER = 8) & same-serial overwrite
      int cap = P12CombatReports.MAX_ACTIVE_FLOORS_PER_PLAYER;
      int opsBeforeCap = P12CombatReports.stateOf(playerA).floorOpCount;
      for (int i = 1; i <= cap; i++) {
        P12CombatReports.handle(
            playerA,
            new Packet(
                P12CombatReports.OP_ADD_FLOOR,
                addFloorNativeBody(8101, 100 + i, "Floor_Cap_" + i, 0, i, 0f, 0f, 0f, 0f, 1f, 600f)),
            scheduler,
            null);
      }
      nowMs = System.currentTimeMillis();
      check(
          scheduler.activeFloors(nowMs).stream().filter(f -> f.ownerSerial() == 8101).count() == cap,
          "playerA accepts up to MAX_ACTIVE_FLOORS_PER_PLAYER floors");
      check(
          P12CombatReports.stateOf(playerA).floorOpCount == opsBeforeCap + cap,
          "floorOpCount tracks accepted floors up to cap");

      // Attempt (cap + 1)-th distinct serial -> rejected
      P12CombatReports.handle(
          playerA,
          new Packet(
              P12CombatReports.OP_ADD_FLOOR,
              addFloorNativeBody(8101, 100 + cap + 1, "Floor_Overflow", 0, 99f, 0f, 0f, 0f, 0f, 1f, 600f)),
          scheduler,
          null);
      check(
          scheduler.activeFloors(nowMs).stream().filter(f -> f.ownerSerial() == 8101).count() == cap,
          "distinct serial beyond MAX_ACTIVE_FLOORS_PER_PLAYER rejected");
      check(
          P12CombatReports.stateOf(playerA).floorOpCount == opsBeforeCap + cap,
          "rejected floor does not increment floorOpCount");

      // Same-serial overwrite at cap -> allowed
      P12CombatReports.handle(
          playerA,
          new Packet(
              P12CombatReports.OP_ADD_FLOOR,
              addFloorNativeBody(8101, 101, "Floor_Cap_1_Updated", 0, 777f, 0f, 0f, 0f, 0f, 1f, 600f)),
          scheduler,
          null);
      check(
          scheduler.activeFloors(nowMs).stream().filter(f -> f.ownerSerial() == 8101).count() == cap,
          "same-serial overwrite preserves cap count");
      check(
          scheduler.activeFloors(nowMs).stream()
              .anyMatch(f -> f.ownerSerial() == 8101 && f.floorSerial() == 101 && f.posX() == 777f),
          "same-serial overwrite updates floor position at cap");
      check(
          P12CombatReports.stateOf(playerA).floorOpCount == opsBeforeCap + cap + 1,
          "same-serial overwrite increments floorOpCount");

      // 5. clearState clears defaultBuffScheduler floors and non-global buffs for disconnecting player
      P12CombatReports.bindDefaultBuffScheduler(scheduler);
      BuffTickScheduler.BuffSpec localBuff =
          new BuffTickScheduler.BuffSpec("B_Local", "ATK", 1, 1, 60_000L, 0L, 0, 0, Map.of(), true, false);
      scheduler.applyBuff(8101, 8101, localBuff, System.currentTimeMillis());
      check(
          scheduler.activeBuffs(8101, System.currentTimeMillis()).size() == 1,
          "playerA non-global buff active before clearState");

      P12CombatReports.clearState(playerA);
      nowMs = System.currentTimeMillis();
      check(
          scheduler.activeFloors(nowMs).stream().filter(f -> f.ownerSerial() == 8101).count() == 0,
          "clearState clears all playerA floors from defaultBuffScheduler");
      check(
          scheduler.activeBuffs(8101, nowMs).isEmpty(),
          "clearState detaches playerA non-global buffs from defaultBuffScheduler");
      check(
          scheduler.activeFloors(nowMs).stream().filter(f -> f.ownerSerial() == 8102).count() == 1,
          "clearState preserves playerB floors in defaultBuffScheduler");
    } finally {
      P12CombatReports.bindDefaultBuffScheduler(null);
      P12CombatReports.clearState(playerA);
      P12CombatReports.clearState(playerB);
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyDeathPositionSyncBlockAndReviveFallbackCleanup() throws Exception {
    Path dir = Files.createTempDirectory("p12-death-pos-revive-cleanup-");
    Path dbPath = dir.resolve("death-pos-revive.sqlite");
    Path resourceRoot =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal").toAbsolutePath()
            : Path.of("../resource-minimal").toAbsolutePath().normalize();
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session corpseWalker = new Session("p12-corpse-walker", ch, Stage.GAME);
    Session dropLocalDeadPlayer = new Session("p12-drop-local-dead", ch, Stage.GAME);
    Session otherPlayer = new Session("p12-other-floor-owner", ch, Stage.GAME);
    Session noSyncBeforeDeath = new Session("p12-no-sync-before-death", ch, Stage.GAME);
    try (Database db = new Database(dbPath.toString());
        BuffTickScheduler scheduler = new BuffTickScheduler(null, null)) {
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      P12CombatReports.bindDefaultBuffScheduler(scheduler);
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER, Key TEXT, StatusType TEXT, Range TEXT)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER, ClassType INTEGER, Id TEXT, BaseStatusId TEXT)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL DEFAULT 0)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
        st.executeUpdate(
            "INSERT OR REPLACE INTO stage_combat_power_setting(key, value) VALUES"
                + " ('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
                + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
                + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
        st.executeUpdate(
            "INSERT OR REPLACE INTO stage_combat_power_critical_requirement(level, required_rating) VALUES(20, 500.0)");
        st.executeUpdate(
            "INSERT INTO ClassInfo(row_id, ClassType, Id, BaseStatusId) VALUES(1, 1, 'WARRIOR', 'Strength')");
        st.executeUpdate(
            "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0");
        st.executeUpdate(
            "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0");
        st.executeUpdate(
            "INSERT INTO account(id,login,password_hash,publisher) VALUES(1,'revive_guard_acc','h','t')");
        st.executeUpdate(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,revive_stone_daily,revive_stone)"
                + " VALUES(1,1,0,'ReviveGuardHero',1,20,3,2)");
      }
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(ServerConfig.load(), db)) {
        var emptyEquip = new org.jfzr.data.dao.EquipmentSnapshot(1L, List.of(), "revive-guard");

        // 1. 死亡态发送 OP_POSITION_SYNC 与 recordVerifiedPositionSync 均被拒，且不覆写死亡锚点
        corpseWalker.characterId(1);
        corpseWalker.account("revive_guard_acc");
        corpseWalker.villageEntry(false);
        corpseWalker.dungeonRunId("run-corpse-walk");
        corpseWalker.playerSerial(9101);
        corpseWalker.combatPlayerHp(1000.0);
        corpseWalker.scenePosition(new float[] {100f, 0f, 100f});
        P12CombatReports.handle(
            db,
            corpseWalker,
            new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(9101, 100f, 0f, 100f, 1000)),
            scheduler,
            null);
        check(
            P12CombatReports.stateOf(corpseWalker).lastPositionTimestamp == 1000,
            "alive baseline position sync records timestamp");

        // 权威血量归零（即使尚未发 OP_LOCAL_DEAD），两种位置同步均应被拒绝
        corpseWalker.combatPlayerHp(0.0);
        P12CombatReports.handle(
            db,
            corpseWalker,
            new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(9101, 5100f, 0f, 5100f, 2000)),
            scheduler,
            null);
        check(
            corpseWalker.scenePosition()[0] == 100f && corpseWalker.scenePosition()[2] == 100f,
            "authoritatively dead OP_POSITION_SYNC rejected without mutating scenePosition");
        check(
            P12CombatReports.stateOf(corpseWalker).lastPositionTimestamp == 1000,
            "authoritatively dead OP_POSITION_SYNC preserves lastPositionTimestamp");

        P12CombatReports.recordVerifiedPositionSync(
            corpseWalker, new float[] {5100f, 0f, 5100f}, 2500L);
        check(
            corpseWalker.scenePosition()[0] == 100f && corpseWalker.scenePosition()[2] == 100f,
            "authoritatively dead recordVerifiedPositionSync rejected without mutating scenePosition");
        check(
            P12CombatReports.stateOf(corpseWalker).lastPositionTimestamp == 1000,
            "authoritatively dead recordVerifiedPositionSync preserves lastPositionTimestamp");

        // 上报 OP_LOCAL_DEAD 锁定真实死亡锚点 (100, 0, 100)
        P12CombatReports.handle(
            db, corpseWalker, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), scheduler, null);
        check(P12CombatReports.stateOf(corpseWalker).dead, "OP_LOCAL_DEAD marks corpseWalker dead");
        check(
            P12CombatReports.stateOf(corpseWalker).deathPosition != null
                && P12CombatReports.stateOf(corpseWalker).deathPosition[0] == 100f
                && P12CombatReports.stateOf(corpseWalker).deathPosition[2] == 100f,
            "OP_LOCAL_DEAD locks true deathPosition");

        // state.dead == true 时（即便血量非零）位置同步同样被拒
        corpseWalker.combatPlayerHp(50.0);
        P12CombatReports.handle(
            db,
            corpseWalker,
            new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(9101, 5100f, 0f, 5100f, 3000)),
            scheduler,
            null);
        P12CombatReports.recordVerifiedPositionSync(
            corpseWalker, new float[] {5100f, 0f, 5100f}, 3500L);
        check(
            corpseWalker.scenePosition()[0] == 100f
                && P12CombatReports.stateOf(corpseWalker).lastPositionTimestamp == 1000,
            "state.dead blocks both OP_POSITION_SYNC and recordVerifiedPositionSync");

        // 即使外部篡改 scenePosition，authorizeRebirth 也绝不覆盖既有 deathPosition
        corpseWalker.scenePosition(new float[] {5100f, 0f, 5100f});
        P12CombatReports.authorizeRebirth(db, corpseWalker);
        check(
            P12CombatReports.stateOf(corpseWalker).deathPosition[0] == 100f
                && P12CombatReports.stateOf(corpseWalker).deathPosition[2] == 100f,
            "authorizeRebirth preserves existing locked deathPosition");

        // 超 500 半径的 OP_REBIRTH_POS 100% 拒绝
        P12CombatReports.handle(
            db,
            corpseWalker,
            new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(9101, 5100f, 0f, 5100f)),
            scheduler,
            null);
        check(
            P12CombatReports.stateOf(corpseWalker).rebirthAuthorized,
            "over-500-radius OP_REBIRTH_POS rejected and token preserved");
        check(
            FairPlayReportBridge.lastSignal(corpseWalker).kind() == Signal.Kind.DISCONTINUITY,
            "over-500-radius OP_REBIRTH_POS triggers DISCONTINUITY");

        // 500 水平 / 300 垂直半径内的合法 OP_REBIRTH_POS 正常放行
        P12CombatReports.handle(
            db,
            corpseWalker,
            new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(9101, 250f, 50f, 200f)),
            scheduler,
            null);
        check(
            corpseWalker.scenePosition()[0] == 250f && corpseWalker.scenePosition()[2] == 200f,
            "within-500-radius OP_REBIRTH_POS accepted");
        check(
            !P12CombatReports.stateOf(corpseWalker).rebirthAuthorized,
            "within-500-radius OP_REBIRTH_POS consumes token");

        // 2. 丢弃 OP_LOCAL_DEAD 直接经 ReviveSync.handle 复活：兜底清理非全局 Buff、地板与觉醒，并同步调度器血量
        dropLocalDeadPlayer.characterId(1);
        dropLocalDeadPlayer.account("revive_guard_acc");
        dropLocalDeadPlayer.villageEntry(false);
        dropLocalDeadPlayer.dungeonRunId("run-drop-local-dead");
        dropLocalDeadPlayer.playerSerial(9102);
        dropLocalDeadPlayer.equipmentSnapshot(emptyEquip);
        dropLocalDeadPlayer.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
        dropLocalDeadPlayer.scenePosition(new float[] {300f, 0f, 300f});
        dropLocalDeadPlayer.combatPlayerHp(0.0);
        dropLocalDeadPlayer.stageRoom().metrics().hitTaken(true);

        otherPlayer.characterId(2);
        otherPlayer.playerSerial(9103);

        long nowMs = System.currentTimeMillis();
        BuffTickScheduler.BuffSpec nonGlobalBuff =
            new BuffTickScheduler.BuffSpec(
                "B_PreDeathLocal", "ATK", 1, 1, 60_000L, 0L, 0, 0, Map.of(), true, false);
        BuffTickScheduler.BuffSpec globalBuff =
            new BuffTickScheduler.BuffSpec(
                "B_PreDeathGlobal", "VIP", 1, 1, 60_000L, 0L, 0, 0, Map.of(), true, true);
        scheduler.applyBuff(9102, 9102, nonGlobalBuff, nowMs);
        scheduler.applyBuff(9102, 9102, globalBuff, nowMs);
        scheduler.setActorHp(9102, 0.0, 1000.0);
        org.jfzr.feature.Phase8GameplayRouter.setServerAwakeningGauge(1, 80L);
        check(
            org.jfzr.feature.Phase8GameplayRouter.serverAwakeningGauge(1) == 80L,
            "awakening gauge primed before death");
        P12CombatReports.handle(
            dropLocalDeadPlayer,
            new Packet(
                P12CombatReports.OP_ADD_FLOOR,
                addFloorNativeBody(9102, 1, "Floor_PreDeath", 0, 300f, 0f, 300f, 0f, 0f, 1f, 300f)),
            scheduler,
            null);
        P12CombatReports.handle(
            otherPlayer,
            new Packet(
                P12CombatReports.OP_ADD_FLOOR,
                addFloorNativeBody(9103, 1, "Floor_Other", 0, 320f, 0f, 320f, 0f, 0f, 1f, 300f)),
            scheduler,
            null);

        // 直接复活（未发 OP_LOCAL_DEAD）
        ReviveSync.handle(ctx, dropLocalDeadPlayer, reviveRequestBody("ReviveGuardHero"));
        long afterReviveMs = System.currentTimeMillis();
        List<BuffTickScheduler.BuffSnapshot> remainingBuffs =
            scheduler.activeBuffs(9102, afterReviveMs);
        check(
            remainingBuffs.size() == 1 && "B_PreDeathGlobal".equals(remainingBuffs.get(0).buffId()),
            "revive without OP_LOCAL_DEAD detaches non-global buffs and preserves global buffs");
        check(
            scheduler.activeFloors(afterReviveMs).stream().noneMatch(f -> f.ownerSerial() == 9102),
            "revive without OP_LOCAL_DEAD clears all owner floors");
        check(
            scheduler.activeFloors(afterReviveMs).stream().filter(f -> f.ownerSerial() == 9103).count() == 1,
            "revive fallback cleanup preserves other players' floors");
        check(
            org.jfzr.feature.Phase8GameplayRouter.serverAwakeningGauge(1) == 0L,
            "revive without OP_LOCAL_DEAD resets awakening gauge state");
        check(
            scheduler.actorHp(9102) > 0.0
                && Math.abs(scheduler.actorHp(9102) - dropLocalDeadPlayer.combatPlayerHp()) < 1e-6,
            "ReviveSync synchronizes BuffTickScheduler actorHp to restored maxHp");
        check(
            P12CombatReports.stateOf(dropLocalDeadPlayer).deathPosition != null
                && P12CombatReports.stateOf(dropLocalDeadPlayer).deathPosition[0] == 300f,
            "revive without OP_LOCAL_DEAD initializes deathPosition from scenePosition");

        // 迟到的 OP_LOCAL_DEAD 在满血后被安全忽略
        P12CombatReports.handle(
            db,
            dropLocalDeadPlayer,
            new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]),
            scheduler,
            null);
        check(
            !P12CombatReports.stateOf(dropLocalDeadPlayer).dead,
            "late OP_LOCAL_DEAD after ReviveSync is safely ignored");

        // 3. 死亡前从未同步位置（scenePosition == null）时保持 deathPosition == null 且拒绝 OP_REBIRTH_POS
        noSyncBeforeDeath.characterId(3);
        noSyncBeforeDeath.playerSerial(9104);
        P12CombatReports.authorizeRebirth(db, noSyncBeforeDeath);
        check(
            P12CombatReports.stateOf(noSyncBeforeDeath).deathPosition == null,
            "authorizeRebirth keeps deathPosition null when scenePosition was never synced");
        P12CombatReports.handle(
            db,
            noSyncBeforeDeath,
            new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(9104, 100f, 0f, 100f)),
            scheduler,
            null);
        check(
            noSyncBeforeDeath.scenePosition() == null,
            "OP_REBIRTH_POS rejected when deathPosition and scenePosition are both null");
      }
    } finally {
      P12CombatReports.bindDefaultBuffScheduler(null);
      P12CombatReports.clearState(corpseWalker);
      P12CombatReports.clearState(dropLocalDeadPlayer);
      P12CombatReports.clearState(otherPlayer);
      P12CombatReports.clearState(noSyncBeforeDeath);
      ch.finishAndReleaseAll();
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }
}
