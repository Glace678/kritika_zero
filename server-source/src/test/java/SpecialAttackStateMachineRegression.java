import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.feature.SpecialAttackStateService.SessionSnapshot;
import org.jfzr.feature.SpecialAttackStateService.State;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

/**
 * Regression suite for {@link SpecialAttackStateService} and Wave 4 SpecialAttackSystem
 * delegation in {@link P12ProgressionMiscService}.
 */
public final class SpecialAttackStateMachineRegression {
  private static final String SYSTEM = "SpecialAttackSystem";
  private static final int PLAYER_SERIAL = 7001;
  private static final int MONSTER_SERIAL = 41001;
  private static final int FORGED_MONSTER_SERIAL = 99999;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private SpecialAttackStateMachineRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-special-attack-reg-");
    Database db = new Database(tempDir.resolve("special_attack.db").toString());
    db.applySchema();
    P12WaveStateDao stateDao = new P12WaveStateDao(db);

    verifyPreCommittedDdlAcrossRejection(stateDao);
    verifyNormalLifecycleViaWave4(stateDao);
    verifyNegativeTransitionsAndExpiry(stateDao);
    verifyRoomTargetAndEmptyProbeGuards(stateDao);
    verifyDeltaChargeStartRefreshExpiredInactivateAndReset(stateDao);

    System.out.println("SpecialAttackStateMachineRegression PASS (" + CHECKS.get() + " checks)");
  }

  private static void verifyPreCommittedDdlAcrossRejection(P12WaveStateDao stateDao) {
    Session unawakened = boundSession(100, PLAYER_SERIAL, MONSTER_SERIAL);
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(
        stateDao,
        100,
        unawakened,
        SYSTEM,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        overrides);
    check(
        Boolean.TRUE.equals(overrides.get("zenith.suppressUnresolvedReply")),
        "unawakened activate rejected via SocialBody.reject");
    SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(stateDao, 100);
    check(snap.state() == State.IDLE && snap.triggerCount() == 0, "table persisted after rejection");
  }

  private static void verifyNormalLifecycleViaWave4(P12WaveStateDao stateDao) {
    int charId = 101;
    Session session = boundSession(charId, PLAYER_SERIAL, MONSTER_SERIAL);
    SpecialAttackStateService.setAwakened(stateDao, charId, true);
    SpecialAttackStateService.chargeGauge(stateDao, charId, 200, System.currentTimeMillis());

    // 1) 0x6AB1 Activate -> 0xDF38
    Map<String, Object> actOverrides = new LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(
        stateDao,
        charId,
        session,
        SYSTEM,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        actOverrides);
    check(
        !Boolean.TRUE.equals(actOverrides.get("zenith.suppressUnresolvedReply")),
        "0x6AB1 accepted");
    check(Integer.valueOf(PLAYER_SERIAL).equals(actOverrides.get("Serial")), "0x6AB1 Serial");
    check(
        Integer.valueOf(MONSTER_SERIAL).equals(actOverrides.get("TargetSerial")),
        "0x6AB1 TargetSerial");
    Map<String, Object> decodedActivate =
        roundTripReply(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, actOverrides);
    check(
        ((Number) decodedActivate.get("Serial")).intValue() == PLAYER_SERIAL
            && ((Number) decodedActivate.get("TargetSerial")).intValue() == MONSTER_SERIAL,
        "0xDF38 wire round-trip matches Serial and TargetSerial");

    SessionSnapshot afterActivate = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(afterActivate.state() == State.ACTIVATED, "state transitioned IDLE -> ACTIVATED");
    check(afterActivate.triggerCount() == 0, "trigger_count not incremented on activate");

    // 2) 0x1B23 Start (stateful_ack, no reply)
    P12BinaryWireCodec.RouteSchema startSchema =
        P12BinaryWireCodec.route(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START);
    check(startSchema != null && !startSchema.emitsReply(), "0x1B23 emitsReply=false");
    Map<String, Object> startOverrides = new LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(
        stateDao,
        charId,
        session,
        SYSTEM,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
        startOverrides);
    check(
        !Integer.valueOf(1).equals(startOverrides.get("Result")),
        "0x1B23 accepted without error result");
    SessionSnapshot afterStart = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(afterStart.state() == State.STARTED, "state transitioned ACTIVATED -> STARTED");
    check(afterStart.triggerCount() == 1, "trigger_count incremented on 0x1B23");
    check(afterStart.gaugeValue() == 100, "gauge consumed on 0x1B23");
    check(
        stateDao.loadProgressionLevel(charId, SpecialAttackStateService.SPECIAL_ATTACKS_STATE_KEY, 0)
            == 1,
        "p12_progression_state mirrors special_attacks count");

    // 3) 0x421F Inactivate -> 0xACEE
    Map<String, Object> inactOverrides = new LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(
        stateDao,
        charId,
        session,
        SYSTEM,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, u32(MONSTER_SERIAL)),
        inactOverrides);
    check(
        !Boolean.TRUE.equals(inactOverrides.get("zenith.suppressUnresolvedReply")),
        "0x421F accepted");
    Map<String, Object> decodedInact =
        roundTripReply(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, inactOverrides);
    check(
        ((Number) decodedInact.get("Serial")).intValue() == PLAYER_SERIAL
            && ((Number) decodedInact.get("TargetSerial")).intValue() == MONSTER_SERIAL,
        "0xACEE wire round-trip matches Serial and TargetSerial");

    SessionSnapshot afterInactivate = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(afterInactivate.state() == State.IDLE, "state transitioned STARTED -> IDLE");
    check(afterInactivate.targetSerial() == 0, "target_serial cleared on inactivate");
    check(afterInactivate.triggerCount() == 1, "trigger_count unchanged on inactivate");
  }

  private static void verifyNegativeTransitionsAndExpiry(P12WaveStateDao stateDao) {
    int charId = 102;
    long t0 = 1_700_000_000_000L;
    Session session = boundSession(charId, PLAYER_SERIAL, MONSTER_SERIAL);
    SpecialAttackStateService.setAwakened(stateDao, charId, true);
    SpecialAttackStateService.chargeGauge(stateDao, charId, 50, t0);

    // Insufficient gauge rejected
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        t0,
        "insufficient gauge rejected");

    // Charge enough gauge for two cycles
    SpecialAttackStateService.chargeGauge(stateDao, charId, 300, t0);

    // Direct 0x1B23 without activation rejected
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
        t0,
        "start without activate rejected");
    check(
        SpecialAttackStateService.loadSnapshot(stateDao, charId).triggerCount() == 0,
        "rejected start did not increment trigger_count");

    // Activate -> Start -> Inactivate, then cooldown blocks re-activate
    Map<String, Object> overrides = new LinkedHashMap<>();
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        overrides,
        t0);
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        t0 + 1000L);
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        t0 + 2000L);

    // Re-activate before cooldown expires -> rejected
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        t0 + 5000L,
        "activate during cooldown rejected");

    // Re-activate after cooldown expires -> accepted
    long tAfterCooldown = t0 + 1000L + SpecialAttackStateService.COOLDOWN_MS;
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        tAfterCooldown);
    check(
        SpecialAttackStateService.loadSnapshot(stateDao, charId).state() == State.ACTIVATED,
        "activate succeeded after cooldown");

    // Duration expiry: 0x1B23 after ACTIVE_DURATION_MS is rejected AND falls back to IDLE
    long tExpired = tAfterCooldown + SpecialAttackStateService.ACTIVE_DURATION_MS + 1L;
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
        tExpired,
        "start after duration expiry rejected");
    SessionSnapshot afterExpiry = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(afterExpiry.state() == State.IDLE, "expired session automatically fell back to IDLE");
    check(afterExpiry.targetSerial() == 0, "expired session cleared target_serial");
    check(afterExpiry.triggerCount() == 1, "expired start did not increment trigger_count");
  }

  private static void verifyRoomTargetAndEmptyProbeGuards(P12WaveStateDao stateDao) {
    int charId = 103;
    long t0 = 1_700_001_000_000L;
    Session bound = boundSession(charId, PLAYER_SERIAL, MONSTER_SERIAL);
    SpecialAttackStateService.setAwakened(stateDao, charId, true);
    SpecialAttackStateService.chargeGauge(stateDao, charId, 200, t0);

    // Forged target serial on 0x6AB1 rejected
    expectRejected(
        stateDao,
        charId,
        bound,
        new Packet(
            P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(FORGED_MONSTER_SERIAL)),
        t0,
        "forged target on activate rejected");

    // Activate without target (0), then forged target on 0x1B23 rejected
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        bound,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(0)),
        new LinkedHashMap<>(),
        t0);
    expectRejected(
        stateDao,
        charId,
        bound,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(FORGED_MONSTER_SERIAL)),
        t0 + 500L,
        "forged target on start rejected");
    check(
        SpecialAttackStateService.loadSnapshot(stateDao, charId).triggerCount() == 0,
        "forged target start did not increment trigger_count");

    // Unbound room session rejected
    Session unbound = new Session("unbound-" + charId, null, null);
    unbound.characterId(charId);
    unbound.playerSerial(PLAYER_SERIAL);
    expectRejected(
        stateDao,
        charId,
        unbound,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, u32(MONSTER_SERIAL)),
        t0 + 600L,
        "unbound room session rejected");

    // Empty body new byte[0] probe via handleWave4 -> SocialBody.reject & 0-byte unread wire decode
    for (int opcode :
        new int[] {
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE,
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_START
        }) {
      Map<String, Object> overrides = new LinkedHashMap<>();
      P12ProgressionMiscService.handleWave4(
          stateDao, charId, bound, SYSTEM, new Packet(opcode, new byte[0]), overrides);
      P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
      check(schema != null, "schema exists for 0x" + Integer.toHexString(opcode));
      if (schema.emitsReply()) {
        check(
            Boolean.TRUE.equals(overrides.get("zenith.suppressUnresolvedReply")),
            "empty probe sets zenith.suppressUnresolvedReply for 0x" + Integer.toHexString(opcode));
        Map<String, Object> decoded = roundTripReply(opcode, overrides);
        check(decoded != null, "empty probe reply round-trip decoded with 0 unread bytes");
      } else {
        check(
            Integer.valueOf(1).equals(overrides.get("Result")),
            "empty probe sets Result=1 for stateful_ack 0x" + Integer.toHexString(opcode));
      }
    }
  }

  private static void verifyDeltaChargeStartRefreshExpiredInactivateAndReset(
      P12WaveStateDao stateDao) {
    int charId = 104;
    long t0 = 1_700_002_000_000L;
    Session session = boundSession(charId, PLAYER_SERIAL, MONSTER_SERIAL);

    // 1) syncAwakeningUnlock + chargeGaugeDelta with 1000 cap
    SpecialAttackStateService.syncAwakeningUnlock(stateDao, charId, true);
    check(
        SpecialAttackStateService.chargeGaugeDelta(stateDao, charId, 0, t0) == 0,
        "zero delta keeps gauge at 0");
    check(
        SpecialAttackStateService.chargeGaugeDelta(stateDao, charId, 350, t0) == 350,
        "chargeGaugeDelta adds 350");
    check(
        SpecialAttackStateService.chargeGaugeDelta(stateDao, charId, 800, t0)
            == SpecialAttackStateService.MAX_GAUGE,
        "chargeGaugeDelta caps at MAX_GAUGE (1000)");

    // 2) 0x1B23 Start refreshes expiresAtMs = nowMs + ACTIVE_DURATION_MS
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        t0);
    long tStart = t0 + SpecialAttackStateService.ACTIVE_DURATION_MS - 1_000L;
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        tStart);
    SessionSnapshot afterStart = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(
        afterStart.state() == State.STARTED
            && afterStart.expiresAtMs() == tStart + SpecialAttackStateService.ACTIVE_DURATION_MS,
        "0x1B23 Start refreshed expiresAtMs to nowMs + ACTIVE_DURATION_MS");

    // 3) Expired 0x421F Inactivate idempotently emits 0xACEE confirmation (no suppression)
    long tExpired = tStart + SpecialAttackStateService.ACTIVE_DURATION_MS + 500L;
    Map<String, Object> inactOverrides = new LinkedHashMap<>();
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, u32(MONSTER_SERIAL)),
        inactOverrides,
        tExpired);
    check(
        !Boolean.TRUE.equals(inactOverrides.get("zenith.suppressUnresolvedReply")),
        "expired 0x421F does not suppress 0xACEE reply");
    check(
        Integer.valueOf(PLAYER_SERIAL).equals(inactOverrides.get("Serial"))
            && Integer.valueOf(MONSTER_SERIAL).equals(inactOverrides.get("TargetSerial")),
        "expired 0x421F populates Serial and TargetSerial");
    Map<String, Object> decodedExpired =
        roundTripReply(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, inactOverrides);
    check(
        ((Number) decodedExpired.get("Serial")).intValue() == PLAYER_SERIAL
            && ((Number) decodedExpired.get("TargetSerial")).intValue() == MONSTER_SERIAL,
        "expired 0xACEE wire round-trip matches Serial and TargetSerial");
    check(
        SpecialAttackStateService.loadSnapshot(stateDao, charId).state() == State.IDLE,
        "expired 0x421F leaves state IDLE");

    // 4) resetActiveSession resets ACTIVATED and STARTED to IDLE while preserving cooldown_until_ms
    long tCycle2 = tStart + SpecialAttackStateService.COOLDOWN_MS + 1_000L;
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        tCycle2);
    check(
        SpecialAttackStateService.resetActiveSession(stateDao, charId, tCycle2 + 100L),
        "resetActiveSession resets ACTIVATED session");
    SessionSnapshot afterResetAct = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(
        afterResetAct.state() == State.IDLE
            && afterResetAct.targetSerial() == 0
            && afterResetAct.activatedAtMs() == 0L
            && afterResetAct.expiresAtMs() == 0L,
        "ACTIVATED session reset to IDLE with cleared timestamps");

    // Activate -> Start -> resetActiveSession must preserve cooldown_until_ms
    long tCycle3 = tCycle2 + 2_000L;
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        tCycle3);
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        tCycle3 + 500L);
    long expectedCooldown = tCycle3 + 500L + SpecialAttackStateService.COOLDOWN_MS;
    check(
        P12ProgressionMiscService.clearSpecialAttackSession(stateDao, charId),
        "clearSpecialAttackSession resets STARTED session");
    SessionSnapshot afterResetStart = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(
        afterResetStart.state() == State.IDLE
            && afterResetStart.targetSerial() == 0
            && afterResetStart.cooldownUntilMs() == expectedCooldown
            && afterResetStart.triggerCount() == 2,
        "resetActiveSession preserves cooldown_until_ms and trigger_count");
    check(
        !SpecialAttackStateService.resetActiveSession(stateDao, charId, tCycle3 + 1_000L),
        "resetActiveSession is idempotent on IDLE session");
  }

  private static void expectRejected(
      P12WaveStateDao stateDao,
      int charId,
      Session session,
      Packet packet,
      long nowMs,
      String context) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    try {
      SpecialAttackStateService.handle(stateDao, charId, session, packet, overrides, nowMs);
      throw new AssertionError("Expected BusinessRejectionException: " + context);
    } catch (BusinessRejectionException expected) {
      SocialBody.reject(packet, overrides);
      CHECKS.incrementAndGet();
    }
  }

  private static Map<String, Object> roundTripReply(int c2sOpcode, Map<String, Object> overrides) {
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(c2sOpcode);
    Packet encoded = P12BinaryWireCodec.encodeReply(schema, overrides);
    check(encoded.opcode() == schema.s2cOpcode(), "reply opcode matches schema");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, encoded.body());
    check(decoded != null, "decodeReply succeeded with 0 unread bytes");
    return decoded;
  }

  private static Session boundSession(int characterId, int playerSerial, int monsterSerial) {
    Session session = new Session("special-attack-" + characterId, null, null);
    session.characterId(characterId);
    session.account("TestPlayer" + characterId);
    session.playerSerial(playerSerial);

    byte[] identityFrame =
        ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putInt(playerSerial)
            .array();
    session.stageRoom().combat().noteFrame(session, 0, 0x1DD9, identityFrame);

    WaveSpawner.WaveNpc npc =
        new WaveSpawner.WaveNpc(
            "GoblinFrontier_Soldier", 1, 0, 0, 0, 1, 1, "", 1, 1, 1, 10_000L);
    byte[] spawnFrame = WaveSpawner.buildCreateNpc(npc, monsterSerial, playerSerial);
    session.stageRoom().combat().noteFrame(session, 1, 0x6D54, spawnFrame);
    check(
        session.stageRoom().combat().playerSerial() == playerSerial
            && session.stageRoom().combat().monsterSerials().containsKey(monsterSerial),
        "combat room bound with player and monster serial");
    return session;
  }

  private static byte[] u32(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }
}
