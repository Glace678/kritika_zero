import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.ContractAndLuckyService;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.feature.SpecialAttackStateService.SessionSnapshot;
import org.jfzr.feature.SpecialAttackStateService.State;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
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

    try {
      boolean atomicAwakeningOnly =
          args != null && args.length > 0 && "--atomic-awakening".equals(args[0]);
      if (!atomicAwakeningOnly) {
        verifyPreCommittedDdlAcrossRejection(stateDao);
        verifyNormalLifecycleViaWave4(stateDao);
        verifyNegativeTransitionsAndExpiry(stateDao);
        verifyRoomTargetAndEmptyProbeGuards(stateDao);
        verifyHardeningGuards(stateDao, tempDir);
        verifyDeltaChargeStartRefreshExpiredInactivateAndReset(stateDao);
        verifyLiveRouterRejections(db, stateDao);
        verifyLiveRouterLifecycleAndCooldown(db, stateDao);
        verifyOfflineEmptyProbeViaRouter(db);
        verifyLegacyContractDirectCallCompat(db);
        verifyEndToEndViaWaveRouter(db, stateDao);
        verifyCrossRunAndVillageSessionIsolation(stateDao, tempDir);
        verifyPhase8AwakeningGaugeBridge(stateDao);
        verifyAwakeningDoubleSpendAndRollbackGuards(stateDao);
        verifyCombatHitReportEndToEndBridge(db, stateDao);
      }
      verifySingleSourceDualGaugeDeduction(stateDao);
      verifyConcurrentAwakeningAndSpecialAttackMutex(stateDao);
      verifyRuntimeGaugePreConsumeRefundAndBoundaryChecks(stateDao, tempDir);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
    }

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
    int charId = 401;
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
    int charId = 402;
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
    int charId = 403;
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
    int charId = 404;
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

  private static void verifyEndToEndViaWaveRouter(Database db, P12WaveStateDao stateDao)
      throws Exception {
    for (int op :
        new int[] {
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_START,
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE
        }) {
      check(
          !ContractAndLuckyService.supports(op),
          "ContractAndLuckyService.supports(0x" + Integer.toHexString(op) + ") is false");
      check(
          !ContractAndLuckyService.handlePacket(
                  db, 104L, new Packet(op, u32(MONSTER_SERIAL)), System.currentTimeMillis() / 1000L)
              .accepted(),
          "ContractAndLuckyService.handlePacket rejects 0x" + Integer.toHexString(op));
    }

    verifyOnlineRouterHappyPath(db, stateDao);
    verifyOnlineRouterRejectionPaths(db, stateDao);
    verifyOfflineRouterEmptyProbe(db);
  }

  private static void verifyOnlineRouterHappyPath(Database db, P12WaveStateDao stateDao) {
    int charId = 104;
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session online = boundOnlineSession(channel, charId, PLAYER_SERIAL, MONSTER_SERIAL);
      SpecialAttackStateService.setAwakened(stateDao, charId, true);
      SpecialAttackStateService.chargeGauge(stateDao, charId, 200, System.currentTimeMillis());

      List<Packet> actReplies = new ArrayList<>();
      check(
          P12WaveRouter.dispatch(
              db,
              online,
              nativeEnvelope(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
              actReplies::add),
          "router handled online 0x6AB1");
      check(actReplies.size() == 1, "online 0x6AB1 emits 0xDF38");
      Map<String, Object> actDecoded =
          decodeCheckedReply(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, actReplies.get(0));
      check(
          ((Number) actDecoded.get("Serial")).intValue() == PLAYER_SERIAL
              && ((Number) actDecoded.get("TargetSerial")).intValue() == MONSTER_SERIAL,
          "online 0xDF38 Serial and TargetSerial match");

      List<Packet> startReplies = new ArrayList<>();
      check(
          P12WaveRouter.dispatch(
              db,
              online,
              nativeEnvelope(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
              startReplies::add),
          "router handled online 0x1B23");
      check(startReplies.isEmpty(), "online 0x1B23 emits no reply");
      SessionSnapshot afterStart = SpecialAttackStateService.loadSnapshot(stateDao, charId);
      check(
          afterStart.state() == State.STARTED
              && afterStart.triggerCount() == 1
              && afterStart.gaugeValue() == 100,
          "online 0x1B23 transitioned to STARTED and consumed gauge");

      List<Packet> inactReplies = new ArrayList<>();
      check(
          P12WaveRouter.dispatch(
              db,
              online,
              nativeEnvelope(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, u32(MONSTER_SERIAL)),
              inactReplies::add),
          "router handled online 0x421F");
      check(inactReplies.size() == 1, "online 0x421F emits 0xACEE");
      Map<String, Object> inactDecoded =
          decodeCheckedReply(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, inactReplies.get(0));
      check(
          ((Number) inactDecoded.get("Serial")).intValue() == PLAYER_SERIAL
              && ((Number) inactDecoded.get("TargetSerial")).intValue() == MONSTER_SERIAL,
          "online 0xACEE Serial and TargetSerial match");
      SessionSnapshot afterInact = SpecialAttackStateService.loadSnapshot(stateDao, charId);
      check(
          afterInact.state() == State.IDLE
              && afterInact.targetSerial() == 0
              && afterInact.triggerCount() == 1,
          "online 0x421F returned state to IDLE");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOnlineRouterRejectionPaths(Database db, P12WaveStateDao stateDao) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      int unawakenedId = 105;
      Session unawakened = boundOnlineSession(channel, unawakenedId, PLAYER_SERIAL, MONSTER_SERIAL);
      List<Packet> suppressed = new ArrayList<>();
      check(
          P12WaveRouter.dispatch(
              db,
              unawakened,
              nativeEnvelope(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
              suppressed::add),
          "router handled unawakened online 0x6AB1");
      check(suppressed.isEmpty(), "unawakened online 0x6AB1 suppresses reply");

      int forgedId = 106;
      Session forgedSession = boundOnlineSession(channel, forgedId, PLAYER_SERIAL, MONSTER_SERIAL);
      SpecialAttackStateService.setAwakened(stateDao, forgedId, true);
      SpecialAttackStateService.chargeGauge(stateDao, forgedId, 200, System.currentTimeMillis());
      List<Packet> forgedReplies = new ArrayList<>();
      P12WaveRouter.dispatch(
          db,
          forgedSession,
          nativeEnvelope(
              P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(FORGED_MONSTER_SERIAL)),
          forgedReplies::add);
      check(forgedReplies.isEmpty(), "forged target online 0x6AB1 suppresses reply");
      P12WaveRouter.dispatch(
          db,
          forgedSession,
          nativeEnvelope(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
          forgedReplies::add);
      check(forgedReplies.isEmpty(), "start without activate online 0x1B23 emits no reply");
      SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(stateDao, forgedId);
      check(
          snap.state() == State.IDLE && snap.triggerCount() == 0 && snap.gaugeValue() == 200,
          "rejected online requests leave state and gauge untouched");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOfflineRouterEmptyProbe(Database db) {
    Session offline = new Session("offline-special-attack-probe", null, null);
    offline.characterId(107);
    offline.account("OfflineProbe");
    offline.playerSerial(PLAYER_SERIAL);
    for (int op :
        new int[] {
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE,
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_START
        }) {
      List<Packet> emitted = new ArrayList<>();
      check(
          P12WaveRouter.dispatch(db, offline, new Packet(op, new byte[0]), emitted::add),
          "offline empty probe handled for 0x" + Integer.toHexString(op));
      P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(op);
      if (schema.emitsReply()) {
        check(emitted.size() == 1, "offline empty probe emits reply for 0x" + Integer.toHexString(op));
        decodeCheckedReply(op, emitted.get(0));
      } else {
        check(emitted.isEmpty(), "offline empty probe emits no reply for 0x" + Integer.toHexString(op));
      }
    }
  }

  private static Map<String, Object> decodeCheckedReply(int c2sOpcode, Packet reply) {
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(c2sOpcode);
    check(schema != null && reply.opcode() == schema.s2cOpcode(), "reply opcode matches schema");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, reply.body());
    check(decoded != null, "reply decoded with 0 unread bytes");
    return decoded;
  }

  private static Session boundOnlineSession(
      EmbeddedChannel channel, int characterId, int playerSerial, int monsterSerial) {
    Session session = new Session("special-attack-online-" + characterId, channel, Stage.GAME);
    session.characterId(characterId);
    session.account("TestPlayer" + characterId);
    session.playerSerial(playerSerial);
    bindCombatRoom(session, playerSerial, monsterSerial);
    return session;
  }

  private static Packet nativeEnvelope(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return new Packet(opcode, body);
  }

  private static void verifyDeltaChargeStartRefreshExpiredInactivateAndReset(
      P12WaveStateDao stateDao) {
    int charId = 108;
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
    SessionSnapshot afterStart = SpecialAttackStateService.loadSnapshot(stateDao, charId, tStart);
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

  private static void verifyCrossRunAndVillageSessionIsolation(
      P12WaveStateDao stateDao, Path tempDir) throws Exception {
    int charId = 109;
    long t0 = 1_700_005_000_000L;
    Session session = boundSession(charId, PLAYER_SERIAL, MONSTER_SERIAL);
    session.dungeonRunId("run-sa-1");
    SpecialAttackStateService.setAwakened(stateDao, charId, true);
    SpecialAttackStateService.chargeGauge(stateDao, charId, 400, t0);

    // 1) Activate in run-sa-1 binds bound_run_id
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        t0);
    SessionSnapshot snapRun1 = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(
        snapRun1.state() == State.ACTIVATED && "run-sa-1".equals(snapRun1.boundRunId()),
        "activate binds dungeonRunId to p12_special_attack_session");

    // 2) Switching to run-sa-2 invalidates stale ACTIVATED session on START
    session.dungeonRunId("run-sa-2");
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
        t0 + 1_000L,
        "stale ACTIVATED session from run-sa-1 rejected in run-sa-2");
    SessionSnapshot afterSwitchStart = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(
        afterSwitchStart.state() == State.IDLE
            && afterSwitchStart.targetSerial() == 0
            && afterSwitchStart.boundRunId().isEmpty(),
        "dungeonRunId mismatch resets stale ACTIVATED session to IDLE");

    // 3) Fresh activate + start in run-sa-2, then switch to run-sa-3 resets STARTED & preserves cooldown
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        t0 + 2_000L);
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        t0 + 2_500L);
    long expectedCooldown = t0 + 2_500L + SpecialAttackStateService.COOLDOWN_MS;
    session.dungeonRunId("run-sa-3");
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, u32(MONSTER_SERIAL)),
        t0 + 3_000L,
        "stale STARTED session from run-sa-2 rejected in run-sa-3");
    SessionSnapshot afterRun3 = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(
        afterRun3.state() == State.IDLE
            && afterRun3.targetSerial() == 0
            && afterRun3.boundRunId().isEmpty()
            && afterRun3.cooldownUntilMs() == expectedCooldown
            && afterRun3.triggerCount() == 1,
        "cross-run reset clears active session while preserving cooldown_until_ms");

    // 4) Returning to village resets active session and rejects village special attack
    long tAfterCd = expectedCooldown + 1_000L;
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        tAfterCd);
    check(
        SpecialAttackStateService.loadSnapshot(stateDao, charId).state() == State.ACTIVATED,
        "activated in run-sa-3 before returning to village");
    session.villageEntry(true);
    expectRejected(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
        tAfterCd + 500L,
        "special attack rejected in village");
    SessionSnapshot afterVillage = SpecialAttackStateService.loadSnapshot(stateDao, charId);
    check(
        afterVillage.state() == State.IDLE
            && afterVillage.targetSerial() == 0
            && afterVillage.boundRunId().isEmpty(),
        "returning to village resets stale active special attack session to IDLE");

    // 5) Idempotent migration adds bound_run_id column to legacy p12_special_attack_session table
    Database legacyDb = new Database(tempDir.resolve("legacy_special_attack.db").toString());
    legacyDb.applySchema();
    try (Connection conn = legacyDb.open();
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
    SessionSnapshot migrated = SpecialAttackStateService.loadSnapshot(legacyDao, 501);
    check(
        migrated.state() == State.IDLE && migrated.boundRunId().isEmpty(),
        "legacy table migrated with bound_run_id column idempotently");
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

  private static void verifyLiveRouterRejections(Database db, P12WaveStateDao stateDao)
      throws Exception {
    int charId = 201;
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session live = boundOnlineSession(channel, charId, PLAYER_SERIAL, MONSTER_SERIAL);
      // 1) 未觉醒在线会话经真实路由发送三条协议均被抑制且不写新旧表
      assertLiveRouterSuppressed(
          db, stateDao, live, P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          u32(MONSTER_SERIAL), "unawakened 0x6AB1");
      assertLiveRouterSuppressed(
          db, stateDao, live, P12ProgressionMiscService.OP_SPECIAL_ATTACK_START,
          u32(MONSTER_SERIAL), "unawakened 0x1B23");
      assertLiveRouterSuppressed(
          db, stateDao, live, P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE,
          u32(MONSTER_SERIAL), "unawakened 0x421F");

      // 2) 觉醒但能量不足
      SpecialAttackStateService.setAwakened(stateDao, charId, true);
      SpecialAttackStateService.chargeGauge(stateDao, charId, 50, System.currentTimeMillis());
      assertLiveRouterSuppressed(
          db, stateDao, live, P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          u32(MONSTER_SERIAL), "low-gauge 0x6AB1");

      // 3) 充能充足但目标怪物伪造，以及空包体探测
      SpecialAttackStateService.chargeGauge(stateDao, charId, 200, System.currentTimeMillis());
      assertLiveRouterSuppressed(
          db, stateDao, live, P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          u32(FORGED_MONSTER_SERIAL), "forged-target 0x6AB1");
      assertLiveRouterSuppressed(
          db, stateDao, live, P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          new byte[0], "empty-body 0x6AB1");

      SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(stateDao, charId);
      check(
          snap.state() == State.IDLE && snap.triggerCount() == 0,
          "live rejections keep p12_special_attack_session IDLE with 0 triggers");
      check(
          countLegacySpecialAttackRows(db, charId) == 0,
          "live rejections do not write e2_special_attack_state");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLiveRouterLifecycleAndCooldown(Database db, P12WaveStateDao stateDao)
      throws Exception {
    int charId = 202;
    SpecialAttackStateService.setAwakened(stateDao, charId, true);
    SpecialAttackStateService.chargeGauge(stateDao, charId, 250, System.currentTimeMillis());

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session live = boundOnlineSession(channel, charId, PLAYER_SERIAL, MONSTER_SERIAL);
      // 1) 0x6AB1 -> 0xDF38
      assertLiveWireReply(
          db, live, P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, 1, "live 0xDF38");

      // 2) 0x1B23 -> stateful_ack (0 replies), deducts 100 gauge & sets 30s cooldown
      Packet startPacket =
          livePacket(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL), 2);
      check(dispatchViaRouter(db, live, startPacket).isEmpty(), "live 0x1B23 emits 0 replies");
      SessionSnapshot afterStart = SpecialAttackStateService.loadSnapshot(stateDao, charId);
      check(
          afterStart.state() == State.STARTED
              && afterStart.gaugeValue() == 150
              && afterStart.triggerCount() == 1
              && afterStart.cooldownUntilMs() > System.currentTimeMillis(),
          "live 0x1B23 deducted gauge and armed 30s cooldown");

      // 3) 0x421F -> 0xACEE
      assertLiveWireReply(
          db, live, P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, 3, "live 0xACEE");
      SessionSnapshot afterInact = SpecialAttackStateService.loadSnapshot(stateDao, charId);
      check(
          afterInact.state() == State.IDLE && afterInact.targetSerial() == 0,
          "live 0x421F returned state to IDLE");

      // 4) 冷却期内再次经真实路由发送 0x6AB1 被拒绝并抑制回包
      assertLiveRouterSuppressed(
          db, stateDao, live, P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          u32(MONSTER_SERIAL), "cooldown 0x6AB1");
      check(
          countLegacySpecialAttackRows(db, charId) == 0,
          "live lifecycle never touched e2_special_attack_state");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertLiveWireReply(
      Database db, Session live, int c2sOpcode, int sequence, String label) {
    Packet req = livePacket(c2sOpcode, u32(MONSTER_SERIAL), sequence);
    List<Packet> replies = dispatchViaRouter(db, live, req);
    check(replies.size() == 1, label + " emits 1 reply frame");
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(c2sOpcode);
    check(replies.get(0).opcode() == schema.s2cOpcode(), label + " reply opcode matches schema");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, replies.get(0).body());
    check(
        decoded != null
            && ((Number) decoded.get("Serial")).intValue() == PLAYER_SERIAL
            && ((Number) decoded.get("TargetSerial")).intValue() == MONSTER_SERIAL,
        label + " decoded Serial == PLAYER_SERIAL and TargetSerial == MONSTER_SERIAL");
  }

  private static void verifyOfflineEmptyProbeViaRouter(Database db) {
    Session offline = boundSession(203, PLAYER_SERIAL, MONSTER_SERIAL);
    for (int opcode :
        new int[] {
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE,
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_START
        }) {
      P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
      List<Packet> emitted = dispatchViaRouter(db, offline, new Packet(opcode, new byte[0]));
      if (schema.emitsReply()) {
        check(emitted.size() == 1, "offline empty probe emits 1 frame for 0x" + Integer.toHexString(opcode));
        check(emitted.get(0).opcode() == schema.s2cOpcode(), "offline empty probe reply opcode matches");
        Map<String, Object> decoded =
            P12BinaryWireCodec.decodeReply(schema, emitted.get(0).body());
        check(decoded != null, "offline empty probe decoded with 0 unread bytes");
      } else {
        check(emitted.isEmpty(), "offline empty probe emits 0 frames for stateful_ack 0x" + Integer.toHexString(opcode));
      }
    }
  }

  private static void verifyLegacyContractDirectCallCompat(Database db) throws Exception {
    long now = 1_700_000_200L;
    var start =
        ContractAndLuckyService.handlePacket(
            db, 302L, new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(781)), now);
    var activate =
        ContractAndLuckyService.handlePacket(
            db, 302L, new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(0)), now + 1);
    var stop =
        ContractAndLuckyService.handlePacket(
            db, 302L, new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, u32(781)), now + 2);
    check(
        !start.accepted() && !activate.accepted() && !stop.accepted(),
        "ContractAndLuckyService rejects legacy special-attack bypass opcodes");
  }

  private static void assertLiveRouterSuppressed(
      Database db,
      P12WaveStateDao stateDao,
      Session liveSession,
      int opcode,
      byte[] rawPayload,
      String label) {
    Packet packet = livePacket(opcode, rawPayload, 1);
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    Map<String, Object> overrides =
        P12WaveHandlers.applyBusinessLogic(stateDao, liveSession, schema, packet);
    if (schema.emitsReply()) {
      check(
          Boolean.TRUE.equals(overrides.get("zenith.suppressUnresolvedReply")),
          "applyBusinessLogic sets suppressUnresolvedReply for " + label);
    } else {
      check(
          Integer.valueOf(1).equals(overrides.get("Result")),
          "applyBusinessLogic sets Result=1 for " + label);
    }
    List<Packet> replies = dispatchViaRouter(db, liveSession, packet);
    check(replies.isEmpty(), "P12WaveRouter.dispatch suppressed reply for " + label);
  }

  private static List<Packet> dispatchViaRouter(Database db, Session session, Packet packet) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, packet, emitted::add);
    check(handled, "P12WaveRouter.dispatch handled 0x" + Integer.toHexString(packet.opcode()));
    return emitted;
  }

  private static int countLegacySpecialAttackRows(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement tableCheck =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='e2_special_attack_state'");
        ResultSet trs = tableCheck.executeQuery()) {
      if (!trs.next()) {
        return 0;
      }
      try (PreparedStatement countPs =
          conn.prepareStatement(
              "SELECT count(*) FROM e2_special_attack_state WHERE character_id=?")) {
        countPs.setInt(1, characterId);
        try (ResultSet crs = countPs.executeQuery()) {
          return crs.next() ? crs.getInt(1) : 0;
        }
      }
    }
  }

  private static Packet livePacket(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return new Packet(opcode, body);
  }

  private static Session boundSession(int characterId, int playerSerial, int monsterSerial) {
    Session session = new Session("special-attack-" + characterId, null, null);
    session.characterId(characterId);
    session.account("TestPlayer" + characterId);
    session.playerSerial(playerSerial);
    bindCombatRoom(session, playerSerial, monsterSerial);
    return session;
  }

  private static void bindCombatRoom(Session session, int playerSerial, int monsterSerial) {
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
  }

  private static void verifyPhase8AwakeningGaugeBridge(P12WaveStateDao stateDao) {
    int charId = 301;
    long t0 = 1_700_003_000_000L;
    Phase8GameplayRouter.clearAwakeningState(charId);
    try {
      Session session = boundSession(charId, PLAYER_SERIAL, MONSTER_SERIAL);
      SpecialAttackStateService.setAwakened(stateDao, charId, true);

      // 9 non-EX hits (90L) without calling chargeGauge -> rejected
      Phase8GameplayRouter.chargeServerAwakeningGauge(charId, 90L);
      expectRejectedWithReason(
          stateDao,
          charId,
          session,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
          t0,
          "insufficient special attack gauge",
          "90L runtime gauge rejected on 0x6AB1");

      // 10th non-EX hit (+10L -> 100L) -> 0x6AB1 -> 0x1B23 -> 0x421F all succeed
      Phase8GameplayRouter.chargeServerAwakeningGauge(charId, 10L);
      check(Phase8GameplayRouter.serverAwakeningGauge(charId) == 100L, "runtime gauge reached 100L");

      Map<String, Object> actOverrides = new LinkedHashMap<>();
      SpecialAttackStateService.handle(
          stateDao,
          charId,
          session,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
          actOverrides,
          t0);
      SessionSnapshot afterAct = SpecialAttackStateService.loadSnapshot(stateDao, charId);
      check(
          afterAct.state() == State.ACTIVATED && afterAct.gaugeValue() == 0,
          "0x6AB1 activated via runtime gauge without inflating persisted gauge_value");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charId) == 100L,
          "0x6AB1 does not prematurely consume runtime gauge");

      SpecialAttackStateService.handle(
          stateDao,
          charId,
          session,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          t0 + 500L);
      SessionSnapshot afterStart = SpecialAttackStateService.loadSnapshot(stateDao, charId);
      check(
          afterStart.state() == State.STARTED && afterStart.triggerCount() == 1,
          "0x1B23 transitioned to STARTED and incremented trigger_count");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charId) == 0L,
          "0x1B23 atomically consumed 100L from Phase8 runtime awakening gauge");

      SpecialAttackStateService.handle(
          stateDao,
          charId,
          session,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          t0 + 1_000L);
      check(
          SpecialAttackStateService.loadSnapshot(stateDao, charId).state() == State.IDLE,
          "0x421F transitioned back to IDLE");

      // consumeServerAwakeningGauge boundary checks
      check(
          Phase8GameplayRouter.consumeServerAwakeningGauge(0, 100L) == 0L,
          "consumeServerAwakeningGauge ignores invalid characterId");
      Phase8GameplayRouter.chargeServerAwakeningGauge(charId, 40L);
      check(
          Phase8GameplayRouter.consumeServerAwakeningGauge(charId, 0L) == 40L,
          "consumeServerAwakeningGauge with non-positive cost keeps current gauge");
      check(
          Phase8GameplayRouter.consumeServerAwakeningGauge(charId, 100L) == 0L,
          "consumeServerAwakeningGauge clamps to 0 when cost exceeds current gauge");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(charId);
    }
  }

  private static void verifyAwakeningDoubleSpendAndRollbackGuards(P12WaveStateDao stateDao) {
    int doubleSpendChar = 302;
    int rollbackChar = 303;
    long t0 = 1_700_004_000_000L;
    Phase8GameplayRouter.clearAwakeningState(doubleSpendChar);
    Phase8GameplayRouter.clearAwakeningState(rollbackChar);
    try {
      // 1) Anti-double-spend: 1000L consumed by 0x4DF6 -> 0x6AB1 rejected
      Session dsSession = boundSession(doubleSpendChar, PLAYER_SERIAL, MONSTER_SERIAL);
      SpecialAttackStateService.setAwakened(stateDao, doubleSpendChar, true);
      Phase8GameplayRouter.chargeServerAwakeningGauge(doubleSpendChar, 1000L);
      long afterDeadly =
          Phase8GameplayRouter.validateAndConsumeAwakeningGauge(
              doubleSpendChar, true, 1000L, 0L, 1000L, 1000L);
      check(afterDeadly == 0L, "0x4DF6 validateAndConsumeAwakeningGauge zeroed runtime gauge");
      expectRejectedWithReason(
          stateDao,
          doubleSpendChar,
          dsSession,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
          t0,
          "insufficient special attack gauge",
          "0x6AB1 rejected after 0x4DF6 consumed runtime gauge");

      // Also verify no stale persisted mirror after a 1000L -> 900L special attack + 0x4DF6 drain
      Phase8GameplayRouter.chargeServerAwakeningGauge(doubleSpendChar, 1000L);
      SpecialAttackStateService.handle(
          stateDao,
          doubleSpendChar,
          dsSession,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          t0);
      SpecialAttackStateService.handle(
          stateDao,
          doubleSpendChar,
          dsSession,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          t0 + 200L);
      SpecialAttackStateService.handle(
          stateDao,
          doubleSpendChar,
          dsSession,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          t0 + 400L);
      check(
          Phase8GameplayRouter.serverAwakeningGauge(doubleSpendChar) == 900L,
          "runtime gauge dropped from 1000L to 900L after 0x1B23");
      Phase8GameplayRouter.chargeServerAwakeningGauge(doubleSpendChar, 100L);
      Phase8GameplayRouter.validateAndConsumeAwakeningGauge(
          doubleSpendChar, true, 1000L, 0L, 1000L, 1000L);
      expectRejectedWithReason(
          stateDao,
          doubleSpendChar,
          dsSession,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
          t0 + SpecialAttackStateService.COOLDOWN_MS + 1_000L,
          "insufficient special attack gauge",
          "no stale persisted mirror allows double-spend after 0x4DF6");

      // 2) Rejection/failure does not deduct runtime gauge
      Session rbSession = boundSession(rollbackChar, PLAYER_SERIAL, MONSTER_SERIAL);
      SpecialAttackStateService.setAwakened(stateDao, rollbackChar, true);
      Phase8GameplayRouter.chargeServerAwakeningGauge(rollbackChar, 100L);

      expectRejected(
          stateDao,
          rollbackChar,
          rbSession,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
          t0,
          "0x1B23 without 0x6AB1 rejected");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(rollbackChar) == 100L,
          "rejected 0x1B23 without 0x6AB1 preserves 100L runtime gauge");

      SpecialAttackStateService.handle(
          stateDao,
          rollbackChar,
          rbSession,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(0)),
          new LinkedHashMap<>(),
          t0);
      expectRejected(
          stateDao,
          rollbackChar,
          rbSession,
          new Packet(
              P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(FORGED_MONSTER_SERIAL)),
          t0 + 200L,
          "0x1B23 with forged target rejected");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(rollbackChar) == 100L,
          "rejected 0x1B23 with forged target preserves 100L runtime gauge");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(doubleSpendChar);
      Phase8GameplayRouter.clearAwakeningState(rollbackChar);
    }
  }

  private static void verifyCombatHitReportEndToEndBridge(Database db, P12WaveStateDao stateDao)
      throws Exception {
    int charId = 304;
    Phase8GameplayRouter.clearAwakeningState(charId);
    EmbeddedChannel channel = new EmbeddedChannel();
    Path combatResources = createMinimalCombatResourceRoot();
    try {
      Session live = new Session("special-attack-online-" + charId, channel, Stage.GAME);
      live.characterId(charId);
      live.account("TestPlayer" + charId);
      live.playerSerial(PLAYER_SERIAL);
      live.villageEntry(false);
      live.combatPlayerHp(1000.0);
      live.scenePosition(new float[] {100.0f, 0.0f, 0.0f});
      live.actorStatusValues(
          Map.of("MaxHp", 1000.0, "AttackPower", 10.0, "Armor", 10.0, "HitRating", 100.0));
      live.stageRoom().combat().bindCombat(db, combatResources, live, 1, 1, "NORMAL");
      bindCombatRoom(live, PLAYER_SERIAL, MONSTER_SERIAL);
      registerTestOpponent(live.stageRoom().combat(), MONSTER_SERIAL, 10_000L);
      live.lootPosition(MONSTER_SERIAL, new float[] {150.0f, 0.0f, 0.0f});
      SpecialAttackStateService.setAwakened(stateDao, charId, true);

      byte[] hitPayload = buildSingleHitReportPayload(PLAYER_SERIAL, MONSTER_SERIAL);
      int totalHits = 0;
      for (int i = 0; i < 10; i++) {
        if (i > 0 && i % 3 == 0) {
          Thread.sleep(115L);
        }
        totalHits += CombatHandler.onHitReport(live, hitPayload, (op, body) -> {});
      }
      check(totalHits == 10, "CombatHandler.onHitReport applied 10 non-EX hits");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charId) == 100L,
          "10 non-EX hits via CombatHandler.onHitReport charged runtime gauge to 100L");

      assertLiveWireReply(
          db, live, P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, 1, "hit-bridge 0xDF38");
      Packet startPacket =
          livePacket(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL), 2);
      check(
          dispatchViaRouter(db, live, startPacket).isEmpty(),
          "hit-bridge 0x1B23 emits 0 replies");
      SessionSnapshot afterStart = SpecialAttackStateService.loadSnapshot(stateDao, charId);
      check(
          afterStart.state() == State.STARTED && afterStart.triggerCount() == 1,
          "hit-bridge 0x1B23 transitioned to STARTED and incremented trigger_count");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charId) == 0L,
          "hit-bridge 0x1B23 deducted runtime gauge back to 0L");

      assertLiveWireReply(
          db, live, P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE, 3, "hit-bridge 0xACEE");
      check(
          SpecialAttackStateService.loadSnapshot(stateDao, charId).state() == State.IDLE,
          "hit-bridge 0x421F returned state to IDLE");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(charId);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifySingleSourceDualGaugeDeduction(P12WaveStateDao stateDao) {
    int bothFullChar = 305;
    int dbPartialChar = 306;
    int runtimeDrainedChar = 307;
    long t0 = 1_700_006_000_000L;
    Phase8GameplayRouter.clearAwakeningState(bothFullChar);
    Phase8GameplayRouter.clearAwakeningState(dbPartialChar);
    Phase8GameplayRouter.clearAwakeningState(runtimeDrainedChar);
    try {
      // Case 1: dbGauge=100 & runtimeGauge=100 -> single 0x1B23 deducts ONLY dbGauge to 0
      Session s1 = boundSession(bothFullChar, PLAYER_SERIAL, MONSTER_SERIAL);
      SpecialAttackStateService.setAwakened(stateDao, bothFullChar, true);
      SpecialAttackStateService.chargeGauge(stateDao, bothFullChar, 100, t0);
      Phase8GameplayRouter.chargeServerAwakeningGauge(bothFullChar, 100L);
      SpecialAttackStateService.handle(
          stateDao,
          bothFullChar,
          s1,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          t0);
      SessionSnapshot act1 = SpecialAttackStateService.loadSnapshot(stateDao, bothFullChar, t0);
      check(
          act1.state() == State.ACTIVATED && act1.gaugeValue() == 100,
          "dual-gauge activate preserves dbGauge=100");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(bothFullChar) == 100L,
          "dual-gauge activate preserves runtimeGauge=100");

      SpecialAttackStateService.handle(
          stateDao,
          bothFullChar,
          s1,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          t0 + 200L);
      SessionSnapshot start1 =
          SpecialAttackStateService.loadSnapshot(stateDao, bothFullChar, t0 + 200L);
      check(
          start1.state() == State.STARTED && start1.triggerCount() == 1 && start1.gaugeValue() == 0,
          "dbGauge=100 + runtimeGauge=100 deducts dbGauge to 0");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(bothFullChar) == 100L,
          "dbGauge=100 + runtimeGauge=100 leaves runtimeGauge untouched at 100");

      // Case 2: dbGauge=50 & runtimeGauge=100 -> single 0x1B23 keeps dbGauge=50 & deducts runtimeGauge to 0
      Session s2 = boundSession(dbPartialChar, PLAYER_SERIAL, MONSTER_SERIAL);
      SpecialAttackStateService.setAwakened(stateDao, dbPartialChar, true);
      SpecialAttackStateService.chargeGauge(stateDao, dbPartialChar, 50, t0);
      Phase8GameplayRouter.chargeServerAwakeningGauge(dbPartialChar, 100L);
      SpecialAttackStateService.handle(
          stateDao,
          dbPartialChar,
          s2,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          t0);
      SpecialAttackStateService.handle(
          stateDao,
          dbPartialChar,
          s2,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          t0 + 200L);
      SessionSnapshot start2 =
          SpecialAttackStateService.loadSnapshot(stateDao, dbPartialChar, t0 + 200L);
      check(
          start2.state() == State.STARTED
              && start2.triggerCount() == 1
              && start2.gaugeValue() == 50,
          "dbGauge=50 + runtimeGauge=100 preserves dbGauge at 50");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(dbPartialChar) == 0L,
          "dbGauge=50 + runtimeGauge=100 deducts runtimeGauge to 0");

      // Case 3: dbGauge=50 & runtimeGauge drops to 90 before 0x1B23 -> rejected without mutating either gauge
      Session s3 = boundSession(runtimeDrainedChar, PLAYER_SERIAL, MONSTER_SERIAL);
      SpecialAttackStateService.setAwakened(stateDao, runtimeDrainedChar, true);
      SpecialAttackStateService.chargeGauge(stateDao, runtimeDrainedChar, 50, t0);
      Phase8GameplayRouter.chargeServerAwakeningGauge(runtimeDrainedChar, 100L);
      SpecialAttackStateService.handle(
          stateDao,
          runtimeDrainedChar,
          s3,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          t0);
      Phase8GameplayRouter.consumeServerAwakeningGauge(runtimeDrainedChar, 10L);
      expectRejectedWithReason(
          stateDao,
          runtimeDrainedChar,
          s3,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
          t0 + 200L,
          "insufficient special attack gauge",
          "dbGauge=50 + runtimeGauge=90 rejected on 0x1B23");
      SessionSnapshot rejected3 =
          SpecialAttackStateService.loadSnapshot(stateDao, runtimeDrainedChar, t0 + 200L);
      check(rejected3.gaugeValue() == 50, "rejected 0x1B23 preserves dbGauge=50");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(runtimeDrainedChar) == 90L,
          "rejected 0x1B23 preserves runtimeGauge=90");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(bothFullChar);
      Phase8GameplayRouter.clearAwakeningState(dbPartialChar);
      Phase8GameplayRouter.clearAwakeningState(runtimeDrainedChar);
    }
  }

  private static void verifyConcurrentAwakeningAndSpecialAttackMutex(P12WaveStateDao stateDao)
      throws Exception {
    long t0 = 1_700_007_000_000L;
    int rounds = 20;
    for (int round = 0; round < rounds; round++) {
      int charId = 310 + round;
      Phase8GameplayRouter.clearAwakeningState(charId);
      try {
        Session session = boundSession(charId, PLAYER_SERIAL, MONSTER_SERIAL);
        SpecialAttackStateService.setAwakened(stateDao, charId, true);
        SpecialAttackStateService.chargeGauge(stateDao, charId, 0, t0);
        Phase8GameplayRouter.chargeServerAwakeningGauge(charId, 1000L);
        SpecialAttackStateService.handle(
            stateDao,
            charId,
            session,
            new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
            new LinkedHashMap<>(),
            t0);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicBoolean deadlyWon = new AtomicBoolean(false);
        AtomicBoolean specialWon = new AtomicBoolean(false);
        AtomicReference<Throwable> deadlyError = new AtomicReference<>();
        AtomicReference<Throwable> specialError = new AtomicReference<>();

        Thread deadlyThread =
            new Thread(
                () -> {
                  ready.countDown();
                  try {
                    startGate.await();
                    Phase8GameplayRouter.validateAndConsumeAwakeningGauge(
                        charId, true, 1000L, 0L, 0L, 1000L);
                    deadlyWon.set(true);
                  } catch (Throwable error) {
                    deadlyError.set(error);
                  }
                },
                "race-0x4DF6-" + round);

        Thread specialThread =
            new Thread(
                () -> {
                  ready.countDown();
                  try {
                    startGate.await();
                    SpecialAttackStateService.handle(
                        stateDao,
                        charId,
                        session,
                        new Packet(
                            P12ProgressionMiscService.OP_SPECIAL_ATTACK_START,
                            u32(MONSTER_SERIAL)),
                        new LinkedHashMap<>(),
                        t0 + 100L);
                    specialWon.set(true);
                  } catch (Throwable error) {
                    specialError.set(error);
                  }
                },
                "race-0x1B23-" + round);

        deadlyThread.start();
        specialThread.start();
        ready.await();
        startGate.countDown();
        deadlyThread.join(5_000L);
        specialThread.join(5_000L);

        check(
            !(deadlyWon.get() && specialWon.get()),
            "round " + round + ": concurrent 0x4DF6 and 0x1B23 cannot both succeed");
        check(
            deadlyWon.get() || specialWon.get(),
            "round " + round + ": exactly one of 0x4DF6 / 0x1B23 must succeed");

        long remaining = Phase8GameplayRouter.serverAwakeningGauge(charId);
        SessionSnapshot snap =
            SpecialAttackStateService.loadSnapshot(stateDao, charId, t0 + 100L);
        if (deadlyWon.get()) {
          check(
              specialError.get() instanceof BusinessRejectionException
                  && "insufficient special attack gauge".equals(specialError.get().getMessage()),
              "round " + round + ": 0x1B23 rejected with insufficient special attack gauge");
          check(remaining == 0L, "round " + round + ": 0x4DF6 winner leaves runtimeGauge=0");
          check(
              snap.state() == State.ACTIVATED && snap.triggerCount() == 0,
              "round " + round + ": losing 0x1B23 does not mutate DB state");
        } else {
          check(
              deadlyError.get() instanceof IllegalArgumentException
                  && "Awakening gauge below server threshold"
                      .equals(deadlyError.get().getMessage()),
              "round " + round + ": 0x4DF6 rejected with Awakening gauge below server threshold");
          check(remaining == 900L, "round " + round + ": 0x1B23 winner leaves runtimeGauge=900");
          check(
              snap.state() == State.STARTED && snap.triggerCount() == 1,
              "round " + round + ": winning 0x1B23 persisted STARTED");
        }
      } finally {
        Phase8GameplayRouter.clearAwakeningState(charId);
      }
    }
  }

  private static void verifyRuntimeGaugePreConsumeRefundAndBoundaryChecks(
      P12WaveStateDao stateDao, Path tempDir) throws Exception {
    int boundaryChar = 340;
    int rollbackChar = 341;
    long t0 = 1_700_008_000_000L;
    Phase8GameplayRouter.clearAwakeningState(boundaryChar);
    Phase8GameplayRouter.clearAwakeningState(rollbackChar);
    try {
      // 1) tryConsumeServerAwakeningGauge & refundServerAwakeningGauge boundary checks
      check(
          !Phase8GameplayRouter.tryConsumeServerAwakeningGauge(0, 100L),
          "tryConsumeServerAwakeningGauge rejects characterId <= 0");
      check(
          !Phase8GameplayRouter.tryConsumeServerAwakeningGauge(-5, 100L),
          "tryConsumeServerAwakeningGauge rejects negative characterId");
      check(
          !Phase8GameplayRouter.tryConsumeServerAwakeningGauge(boundaryChar, 0L),
          "tryConsumeServerAwakeningGauge rejects cost == 0");
      check(
          !Phase8GameplayRouter.tryConsumeServerAwakeningGauge(boundaryChar, -10L),
          "tryConsumeServerAwakeningGauge rejects negative cost");
      check(
          !Phase8GameplayRouter.tryConsumeServerAwakeningGauge(boundaryChar, 100L),
          "tryConsumeServerAwakeningGauge rejects absent awakening state");

      Phase8GameplayRouter.chargeServerAwakeningGauge(boundaryChar, 90L);
      check(
          !Phase8GameplayRouter.tryConsumeServerAwakeningGauge(boundaryChar, 100L),
          "tryConsumeServerAwakeningGauge rejects insufficient balance");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(boundaryChar) == 90L,
          "failed tryConsumeServerAwakeningGauge preserves balance");

      Phase8GameplayRouter.chargeServerAwakeningGauge(boundaryChar, 10L);
      check(
          Phase8GameplayRouter.tryConsumeServerAwakeningGauge(boundaryChar, 100L),
          "tryConsumeServerAwakeningGauge succeeds at exact threshold");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(boundaryChar) == 0L,
          "successful tryConsumeServerAwakeningGauge deducts exact cost");

      // Active awakening mode rejects tryConsumeServerAwakeningGauge
      Phase8GameplayRouter.chargeServerAwakeningGauge(boundaryChar, 1000L);
      Phase8GameplayRouter.validateAndConsumeAwakeningGauge(
          boundaryChar, true, 1000L, 0L, 1000L, 1000L);
      check(
          Phase8GameplayRouter.refundServerAwakeningGauge(boundaryChar, 200L) == 200L,
          "refundServerAwakeningGauge refunds gauge even if modeActive is set");
      check(
          !Phase8GameplayRouter.tryConsumeServerAwakeningGauge(boundaryChar, 100L),
          "tryConsumeServerAwakeningGauge rejects while awakening mode is active");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(boundaryChar) == 200L,
          "active-mode rejection preserves refunded gauge");

      // refundServerAwakeningGauge boundary & max cap checks
      check(
          Phase8GameplayRouter.refundServerAwakeningGauge(0, 100L) == 0L,
          "refundServerAwakeningGauge ignores invalid characterId");
      check(
          Phase8GameplayRouter.refundServerAwakeningGauge(boundaryChar, 0L) == 200L,
          "refundServerAwakeningGauge with 0 amount keeps current gauge");
      check(
          Phase8GameplayRouter.refundServerAwakeningGauge(boundaryChar, -25L) == 200L,
          "refundServerAwakeningGauge with negative amount keeps current gauge");
      check(
          Phase8GameplayRouter.refundServerAwakeningGauge(boundaryChar, 950L)
              == Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE,
          "refundServerAwakeningGauge clamps to SERVER_MAX_AWAKENING_GAUGE");
      check(
          Phase8GameplayRouter.refundServerAwakeningGauge(boundaryChar, Long.MAX_VALUE)
              == Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE,
          "refundServerAwakeningGauge avoids overflow on Long.MAX_VALUE");

      // 2) Transaction failure triggers refundServerAwakeningGauge
      Database rollbackDb =
          new Database(tempDir.resolve("special_attack_rollback.db").toString());
      rollbackDb.applySchema();
      P12WaveStateDao rollbackDao = new P12WaveStateDao(rollbackDb);
      Session rbSession = boundSession(rollbackChar, PLAYER_SERIAL, MONSTER_SERIAL);
      SpecialAttackStateService.setAwakened(rollbackDao, rollbackChar, true);
      SpecialAttackStateService.chargeGauge(rollbackDao, rollbackChar, 0, t0);
      Phase8GameplayRouter.chargeServerAwakeningGauge(rollbackChar, 100L);
      SpecialAttackStateService.handle(
          rollbackDao,
          rollbackChar,
          rbSession,
          new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          t0);

      try (Connection conn = rollbackDb.open();
          var st = conn.createStatement()) {
        st.execute(
            "CREATE TRIGGER fail_special_attack_start "
                + "BEFORE UPDATE ON p12_special_attack_session "
                + "WHEN NEW.state = 'STARTED' "
                + "BEGIN "
                + "  SELECT RAISE(ABORT, 'simulated sqlite start failure'); "
                + "END");
      }

      boolean threw = false;
      try {
        SpecialAttackStateService.handle(
            rollbackDao,
            rollbackChar,
            rbSession,
            new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
            new LinkedHashMap<>(),
            t0 + 200L);
      } catch (IllegalStateException expected) {
        threw = true;
      }
      check(threw, "simulated SQLite failure during 0x1B23 throws IllegalStateException");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(rollbackChar) == 100L,
          "failed 0x1B23 transaction refunds pre-consumed 100L runtime awakening gauge");
      SessionSnapshot afterRollback =
          SpecialAttackStateService.loadSnapshot(rollbackDao, rollbackChar, t0 + 200L);
      check(
          afterRollback.state() == State.ACTIVATED && afterRollback.triggerCount() == 0,
          "failed 0x1B23 transaction leaves DB state rolled back to ACTIVATED");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(boundaryChar);
      Phase8GameplayRouter.clearAwakeningState(rollbackChar);
    }
  }

  @SuppressWarnings("unchecked")
  private static void registerTestOpponent(
      StageCombatState room, int monsterSerial, long maxHp) throws Exception {
    var rosterField = StageCombatState.class.getDeclaredField("roster");
    rosterField.setAccessible(true);
    Object roster = rosterField.get(room);
    var opponentsField = roster.getClass().getDeclaredField("opponents");
    opponentsField.setAccessible(true);
    Map<Integer, Object> opponents = (Map<Integer, Object>) opponentsField.get(roster);
    Class<?> opponentClass = Class.forName("org.jfzr.protocol.StageMonsterRoster$Opponent");
    var opponentCtor =
        opponentClass.getDeclaredConstructor(
            String.class, org.jfzr.combat.NpcCombatStatsResolver.Stats.class);
    opponentCtor.setAccessible(true);
    var npcActor =
        new org.jfzr.combat.DamageFormulaEngine.Actor(
            1, false, "NORMAL", Map.of("AttackPower", 10.0, "Armor", 10.0, "HitRating", 100.0));
    var npcStats = new org.jfzr.combat.NpcCombatStatsResolver.Stats(maxHp, npcActor);
    opponents.put(monsterSerial, opponentCtor.newInstance("GoblinFrontier_Soldier", npcStats));
    room.monsterHp(monsterSerial, (double) maxHp);
  }

  private static Path createMinimalCombatResourceRoot() throws Exception {
    Path root = Files.createTempDirectory("jfzr-sa-combat-res-");
    Path formulaDir = Files.createDirectories(root.resolve("Common/Script/Formula"));
    Files.writeString(
        formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(
        formulaDir.resolve("RequiredValueTable.lua"),
        String.join(
            "\n",
            "RequiredArmorList[1] = 100;",
            "Armor_BaseProbability = 0.2;",
            "Armor_DeltaPerValueDiff = 0.1;",
            "Armor_Min = 0.0;",
            "Armor_Max = 0.8;",
            "RequiredHitRatingList[1] = 100;",
            "HitRating_BaseProbability = 1.0;",
            "HitRating_DeltaPerValueDiff = 0.0;",
            "HitRating_Min = 1.0;",
            "HitRating_Max = 1.0;",
            "RequiredEvadeRatingList[1] = 100;",
            "EvadeRating_BaseProbability = 0.0;",
            "EvadeRating_DeltaPerValueDiff = 0.0;",
            "EvadeRating_Min = 0.0;",
            "EvadeRating_Max = 0.0;",
            "RequiredCriticalRatingList[1] = 100;",
            "CriticalRating_BaseProbability = 0.0;",
            "CriticalRating_DeltaPerValueDiff = 0.0;",
            "CriticalRating_Min = 0.0;",
            "CriticalRating_Max = 0.0;",
            "RequiredEvadeCriticalRatingList[1] = 100;",
            "EvadeCriticalRating_BaseProbability = 0.0;",
            "EvadeCriticalRating_DeltaPerValueDiff = 0.0;",
            "EvadeCriticalRating_Min = 0.0;",
            "EvadeCriticalRating_Max = 0.0;\n"));
    Path stageDir = Files.createDirectories(root.resolve("Common/Database/Stage"));
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value='NORMAL'/>"
            + "<StatusIncreaseRate><item><key value='MaxHp'/><value value='1.0'/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>");
    return root;
  }

  private static byte[] buildSingleHitReportPayload(int attackerSerial, int targetSerial) {
    ByteBuffer buf = ByteBuffer.allocate(8 + 109 + 3).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(StageCombatState.HIT_MAGIC);
    buf.putInt(1);
    buf.putInt(8 + 8, targetSerial);
    buf.putInt(8 + 12, attackerSerial);
    return buf.array();
  }

  private static void expectRejectedWithReason(
      P12WaveStateDao stateDao,
      int charId,
      Session session,
      Packet packet,
      long nowMs,
      String expectedReason,
      String context) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    try {
      SpecialAttackStateService.handle(stateDao, charId, session, packet, overrides, nowMs);
      throw new AssertionError("Expected BusinessRejectionException: " + context);
    } catch (BusinessRejectionException expected) {
      check(
          expectedReason.equals(expected.getMessage()),
          context + " (reason=" + expected.getMessage() + ")");
      SocialBody.reject(packet, overrides);
    }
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
