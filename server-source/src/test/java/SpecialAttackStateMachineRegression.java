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
    verifyHardeningGuards(stateDao, tempDir);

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
        SpecialAttackStateService.loadSnapshot(stateDao, charId, tAfterCooldown).state()
            == State.ACTIVATED,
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

  private static void verifyHardeningGuards(P12WaveStateDao stateDao, Path tempDir)
      throws Exception {
    verifyInactivateAntiSpamCooldown(stateDao);
    verifyDeadVillageAndTargetConsistencyGuards(stateDao);
    verifySectorGenerationInvalidation(stateDao);
    verifyReadTimeExpiryConvergence(stateDao);
    verifyLegacySchemaUpgrade(tempDir);
  }

  private static void verifyInactivateAntiSpamCooldown(P12WaveStateDao stateDao) {
    int charId = 104;
    long t0 = 1_700_002_000_000L;
    Session session = boundSession(charId, PLAYER_SERIAL, MONSTER_SERIAL);
    session.combatPlayerHp(1000.0);
    SpecialAttackStateService.setAwakened(stateDao, charId, true);
    SpecialAttackStateService.chargeGauge(stateDao, charId, 200, t0);

    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        t0);
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        t0 + 500L);
    SessionSnapshot afterCancel = SpecialAttackStateService.loadSnapshot(stateDao, charId, t0 + 500L);
    check(afterCancel.state() == State.IDLE, "cancel reset state to IDLE");
    check(
        afterCancel.cooldownUntilMs() == t0 + 500L + SpecialAttackStateService.COOLDOWN_MS,
        "cancel enforced anti-spam cooldown");

    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        t0 + 1000L,
        "ACTIVATE -> INACTIVATE -> ACTIVATE immediately rejected by cooldown");

    long tReady = t0 + 500L + SpecialAttackStateService.COOLDOWN_MS;
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        tReady);
    check(
        SpecialAttackStateService.loadSnapshot(stateDao, charId, tReady).state() == State.ACTIVATED,
        "re-activate allowed after cancel cooldown expires");
  }

  private static void verifyDeadVillageAndTargetConsistencyGuards(P12WaveStateDao stateDao) {
    int charId = 105;
    int secondMonster = 41002;
    long t0 = 1_700_003_000_000L;
    Session session = boundSession(charId, PLAYER_SERIAL, MONSTER_SERIAL);
    spawnMonster(session, secondMonster, PLAYER_SERIAL);
    SpecialAttackStateService.setAwakened(stateDao, charId, true);
    SpecialAttackStateService.chargeGauge(stateDao, charId, 200, t0);

    // Dead player rejected
    session.combatPlayerHp(0.0);
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        t0,
        "dead player activate rejected");
    session.combatPlayerHp(1000.0);

    // Village scene rejected
    session.villageEntry(true);
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        t0,
        "village activate rejected");
    session.villageEntry(false);

    // Room with all monsters dead rejected
    session.stageRoom().combat().monsterHp(MONSTER_SERIAL, 0.0);
    session.stageRoom().combat().monsterHp(secondMonster, 0.0);
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(0)),
        t0,
        "activate without living monsters rejected");
    session.stageRoom().combat().monsterHp(MONSTER_SERIAL, 10_000.0);
    session.stageRoom().combat().monsterHp(secondMonster, 10_000.0);

    // Locked target mismatch on START rejected
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        t0);
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(secondMonster)),
        t0 + 500L,
        "START with mismatched locked target rejected");
    check(
        SpecialAttackStateService.loadSnapshot(stateDao, charId, t0 + 500L).state()
            == State.ACTIVATED,
        "mismatched START kept session ACTIVATED without consuming gauge");
  }

  private static void verifySectorGenerationInvalidation(P12WaveStateDao stateDao) {
    int charId = 106;
    int nextRoomMonster = 41003;
    long t0 = 1_700_004_000_000L;
    Session session = boundSession(charId, PLAYER_SERIAL, MONSTER_SERIAL);
    session.combatPlayerHp(1000.0);
    SpecialAttackStateService.setAwakened(stateDao, charId, true);
    SpecialAttackStateService.chargeGauge(stateDao, charId, 200, t0);

    long gen0 = session.stageRoom().combat().sectorEntryGeneration();
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        t0);
    check(
        SpecialAttackStateService.loadSnapshot(stateDao, charId, t0).sectorGeneration() == gen0,
        "ACTIVATE recorded current sectorEntryGeneration");

    // Transition to next sector and spawn a new monster
    session.stageRoom().combat().enterSectorAfterGate(session, "Sector02");
    spawnMonster(session, nextRoomMonster, PLAYER_SERIAL);
    long gen1 = session.stageRoom().combat().sectorEntryGeneration();
    check(gen1 != gen0, "sectorEntryGeneration advanced on sector transition");

    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(nextRoomMonster)),
        t0 + 1000L,
        "START rejected after sectorEntryGeneration changed");
    SessionSnapshot afterSectorStart =
        SpecialAttackStateService.loadSnapshot(stateDao, charId, t0 + 1000L);
    check(afterSectorStart.state() == State.IDLE, "stale ACTIVATED converged to IDLE on START");
    check(afterSectorStart.sectorGeneration() == 0L, "sector_generation cleared on convergence");

    // Re-activate in gen1, then transition to gen2 and verify INACTIVATE also invalidates
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(nextRoomMonster)),
        new LinkedHashMap<>(),
        t0 + 2000L);
    session.stageRoom().combat().enterSectorAfterGate(session, "Sector03");
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, u32(nextRoomMonster)),
        t0 + 2500L,
        "INACTIVATE rejected after sectorEntryGeneration changed");
    SessionSnapshot afterSectorInact =
        SpecialAttackStateService.loadSnapshot(stateDao, charId, t0 + 2500L);
    check(afterSectorInact.state() == State.IDLE, "stale ACTIVATED converged to IDLE on INACTIVATE");
  }

  private static void verifyReadTimeExpiryConvergence(P12WaveStateDao stateDao) {
    int charId = 107;
    long t0 = System.currentTimeMillis() - SpecialAttackStateService.ACTIVE_DURATION_MS - 5_000L;
    Session session = boundSession(charId, PLAYER_SERIAL, MONSTER_SERIAL);
    session.combatPlayerHp(1000.0);
    SpecialAttackStateService.setAwakened(stateDao, charId, true);
    SpecialAttackStateService.chargeGauge(stateDao, charId, 200, t0);

    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        t0);
    check(
        SpecialAttackStateService.loadSnapshot(stateDao, charId, t0 + 1000L).state()
            == State.ACTIVATED,
        "snapshot before expiry remains ACTIVATED");

    // Default 2-arg loadSnapshot uses wall clock (> t0 + ACTIVE_DURATION_MS) and converges to IDLE
    SessionSnapshot converged = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(converged.state() == State.IDLE, "expired loadSnapshot immediately returned IDLE");
    check(converged.targetSerial() == 0, "expired loadSnapshot cleared target_serial");
    check(
        SpecialAttackStateService.loadSnapshot(stateDao, charId, t0 + 1000L).state() == State.IDLE,
        "expired loadSnapshot persisted IDLE to database");
  }

  private static void verifyLegacySchemaUpgrade(Path tempDir) throws Exception {
    Database legacyDb = new Database(tempDir.resolve("legacy_special_attack.db").toString());
    legacyDb.applySchema();
    try (var conn = legacyDb.open();
        var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE p12_special_attack_session ("
              + "character_id INTEGER PRIMARY KEY,"
              + "state TEXT NOT NULL DEFAULT 'IDLE',"
              + "target_serial INTEGER NOT NULL DEFAULT 0,"
              + "gauge_value INTEGER NOT NULL DEFAULT 0,"
              + "activated_at_ms INTEGER NOT NULL DEFAULT 0,"
              + "expires_at_ms INTEGER NOT NULL DEFAULT 0,"
              + "cooldown_until_ms INTEGER NOT NULL DEFAULT 0,"
              + "trigger_count INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL DEFAULT 0)");
    }
    P12WaveStateDao legacyDao = new P12WaveStateDao(legacyDb);
    SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(legacyDao, 200);
    check(
        snap.state() == State.IDLE && snap.sectorGeneration() == 0L,
        "legacy table upgraded idempotently with sector_generation column");
  }

  private static void spawnMonster(Session session, int monsterSerial, int playerSerial) {
    WaveSpawner.WaveNpc npc =
        new WaveSpawner.WaveNpc(
            "GoblinFrontier_Soldier", 1, 0, 0, 0, 1, 1, "", 1, 1, 1, 10_000L);
    byte[] spawnFrame = WaveSpawner.buildCreateNpc(npc, monsterSerial, playerSerial);
    session.stageRoom().combat().noteFrame(session, 1, 0x6D54, spawnFrame);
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
