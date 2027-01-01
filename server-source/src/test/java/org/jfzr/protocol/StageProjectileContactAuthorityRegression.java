// 【模块职责】验证边界内投射物发射台账、零施法近战门控、穿透预算与移动弹体最小飞行时间硬校验。
// 【上游入口与下游输出】直接调用 StageProjectileContact、RegisteredProjectileCatalog 与 NativeShotProfile，校验 0xA6B8 拦截与 0xE776 纠偏。
// 【线程模型与不变量】单线程离线构造独立房间与临时资源目录，不触碰生产存档或外部资产。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后需通过 build.py 并运行本回归与 FairPlay/P12/Zenith 既有回归。
package org.jfzr.protocol;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NativeShotProfile;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.RegisteredProjectileCatalog;
import org.jfzr.combat.SkillCast;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.session.Session;

public final class StageProjectileContactAuthorityRegression {
  private static final int PLAYER_SERIAL = 1001;
  private static final int OPCODE_CHANGE_HP = 59254;
  private static final int OPCODE_PROJECTILE_HIT = P12ConditionalS2cCodec.OP_PROJECTILE_HIT;
  private static int passed;

  private StageProjectileContactAuthorityRegression() {}

  public static void main(String[] args) throws Exception {
    Path scratch = Files.createTempDirectory("l14-projectile-authority-");
    try {
      Path resourceRoot = createResourceRoot(scratch);
      FormulaTables tables = FormulaTables.load(resourceRoot);
      DamageFormulaEngine engine = new DamageFormulaEngine(tables);

      testProbe03UnregisteredMultiHit(resourceRoot, engine);
      testPierceBudgetEnforcement(resourceRoot, engine);
      testMovingProjectileMinFlightTime(resourceRoot, engine);
      testLegitimateMeleeAndMonsterCounterAttack(resourceRoot, engine);
      testLegacy22bProjectileHitGateDefaultOffAndOptIn(resourceRoot, engine);

      testSectorGenerationResetsContactLedger(resourceRoot, engine);
      testRejectedHitDoesNotMutateToughness(resourceRoot, engine);
      testOnHitReportUsesStageTargetDamageNanoClock(resourceRoot, engine);
      testCatalogAndNativeShotProfileContracts(resourceRoot);
      System.out.println("PASS StageProjectileContactAuthorityRegression cases=" + passed);
    } finally {
      deleteRecursive(scratch);
    }
  }

  private static void testProbe03UnregisteredMultiHit(Path root, DamageFormulaEngine engine) {
    StageCombatState room = createRoom(root, engine);
    Session session = createSession(room, new float[] {0.0f, 0.0f, 0.0f});
    int[] targets = {2001, 2002, 2003};
    registerMonster(room, session, 2001, new float[] {1500.0f, 0.0f, 0.0f});
    registerMonster(room, session, 2002, new float[] {1500.0f, 50.0f, 0.0f});
    registerMonster(room, session, 2003, new float[] {1500.0f, -50.0f, 0.0f});

    List<Integer> opcodes = new ArrayList<>();
    byte[] payload = buildHitReportPayload(PLAYER_SERIAL, targets);
    int applied = room.onHitReport(session, payload, (op, body) -> opcodes.add(op));

    require(applied == 0, "L14-PROBE-03 must block all unregistered remote hits, got " + applied);
    for (int serial : targets) {
      require(room.monsterHp(serial) == 1000.0, "monster " + serial + " HP must remain 1000.0");
      require(room.rejectedTamperCount(serial) == 1L, "rejectedTamperCount incremented for " + serial);
    }
    long correctiveCount = opcodes.stream().filter(op -> op == OPCODE_CHANGE_HP).count();
    require(correctiveCount == 3L, "expected 3 corrective 0xE776 frames, got " + correctiveCount);
    passed++;
  }

  private static void testPierceBudgetEnforcement(Path root, DamageFormulaEngine engine) throws Exception {
    StageCombatState room = createRoom(root, engine);
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f});
    int[] targets = {3001, 3002, 3003, 3004};
    for (int i = 0; i < targets.length; i++) {
      registerMonster(room, session, targets[i], new float[] {300.0f + i * 20.0f, 0.0f, 0.0f});
    }
    installCastWindow(room.casts, "PIERCE_TWO", 101L, 4);

    List<Integer> opcodes = new ArrayList<>();
    byte[] payload = buildHitReportPayload(PLAYER_SERIAL, targets);
    int applied = room.onHitReport(session, payload, (op, body) -> opcodes.add(op));

    require(applied == 2, "maxPierce=2 must allow exactly 2 hits, got " + applied);
    require(room.monsterHp(3001) < 1000.0 && room.monsterHp(3002) < 1000.0, "first 2 targets damaged");
    require(room.monsterHp(3003) == 1000.0 && room.monsterHp(3004) == 1000.0, "overflow targets untouched");
    require(room.rejectedTamperCount(3003) == 1L && room.rejectedTamperCount(3004) == 1L, "tamper counts");
    long hpFrames = opcodes.stream().filter(op -> op == OPCODE_CHANGE_HP).count();
    require(hpFrames == 4L, "2 hit HP frames + 2 corrective HP frames, got " + hpFrames);
    passed++;
  }

  private static void testMovingProjectileMinFlightTime(Path root, DamageFormulaEngine engine)
      throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);
    registerMonster(room, session, 4001, new float[] {150.0f, 0.0f, 0.0f});
    registerMonster(room, session, 4002, new float[] {1650.0f, 0.0f, 0.0f});
    installCastWindow(room.casts, "MOVING_SHOT", 202L, 4);

    long minFlight =
        NativeShotProfile.minFlightTimeNanos(
            1500.0, 1000.0, StageProjectileContact.FLIGHT_LATENCY_TOLERANCE_NANOS);
    require(minFlight > 1_000_000_000L, "expected >1s min flight time, got " + minFlight);

    List<Integer> opcodes = new ArrayList<>();
    boolean firstHit = invokeValidatedHit(room, session, 4001, true, t0, opcodes);
    require(firstHit && room.monsterHp(4001) < 1000.0, "first near hit accepted");

    opcodes.clear();
    boolean earlyFarHit = invokeValidatedHit(room, session, 4002, true, t0 + 200_000_000L, opcodes);
    require(!earlyFarHit, "early remote hit before minFlightTimeNanos must be rejected");
    require(room.monsterHp(4002) == 1000.0, "early remote target HP must remain 1000.0");
    require(room.rejectedTamperCount(4002) == 1L, "flight tamper recorded");
    require(opcodes.contains(OPCODE_CHANGE_HP), "corrective HP emitted on early flight rejection");

    opcodes.clear();
    boolean arrivedHit =
        invokeValidatedHit(room, session, 4002, true, t0 + minFlight + 50_000_000L, opcodes);
    require(arrivedHit && room.monsterHp(4002) < 1000.0, "remote hit after minFlightTimeNanos allowed");
    passed++;
  }

  private static void testLegitimateMeleeAndMonsterCounterAttack(
      Path root, DamageFormulaEngine engine) {
    StageCombatState room = createRoom(root, engine);
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f});
    registerMonster(room, session, 5001, new float[] {200.0f, 0.0f, 0.0f});

    List<Integer> opcodes = new ArrayList<>();
    byte[] meleePayload = buildHitReportPayload(PLAYER_SERIAL, new int[] {5001});
    int meleeApplied = room.onHitReport(session, meleePayload, (op, body) -> opcodes.add(op));
    require(meleeApplied == 1, "legitimate melee basic attack must succeed");
    require(room.monsterHp(5001) < 1000.0, "melee target must take damage");
    require(opcodes.contains(OPCODE_CHANGE_HP), "melee hit emits 0xE776 ChangeHpResult");
    require(!opcodes.contains(OPCODE_PROJECTILE_HIT), "default mode must not emit legacy 22B 0xCC65");

    double playerHpBefore = session.combatPlayerHp();
    byte[] monsterPayload = buildHitReportPayload(5001, new int[] {PLAYER_SERIAL});
    int monsterApplied = room.onHitReport(session, monsterPayload, (op, body) -> opcodes.add(op));
    require(monsterApplied == 1, "monster counter-attack must succeed");
    require(session.combatPlayerHp() < playerHpBefore, "player must take damage from monster");
    passed++;
  }

  private static void testLegacy22bProjectileHitGateDefaultOffAndOptIn(
      Path root, DamageFormulaEngine engine) {
    String prev = System.getProperty(StageProjectileContact.ALLOW_LEGACY_22B_PROJECTILE_HIT_PROP);
    try {
      StageCombatState room = createRoom(root, engine);
      Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f});
      int npcSerial = 6001;
      registerMonster(room, session, npcSerial, new float[] {200.0f, 0.0f, 0.0f});
      long now = System.nanoTime();

      // Default (unset): emits 0xE776 ChangeHpResult and blocks legacy 22B 0xCC65.
      System.clearProperty(StageProjectileContact.ALLOW_LEGACY_22B_PROJECTILE_HIT_PROP);
      List<Packet> defaultPackets = new ArrayList<>();
      boolean okDefault =
          StageProjectileContact.finishProjectileContact(
              room,
              session,
              (op, body) -> defaultPackets.add(new Packet(op, body)),
              npcSerial,
              PLAYER_SERIAL,
              true,
              npcSerial,
              null,
              true,
              true,
              true,
              true,
              now,
              150.0);
      require(okDefault, "default finishProjectileContact succeeds");
      require(
          defaultPackets.stream().anyMatch(p -> p.opcode() == OPCODE_CHANGE_HP),
          "default finishProjectileContact emits 0xE776 (59254)");
      require(
          defaultPackets.stream().noneMatch(p -> p.opcode() == OPCODE_PROJECTILE_HIT),
          "default finishProjectileContact must not emit 0xCC65 (52325)");

      // Explicit false: still blocks legacy 22B 0xCC65.
      System.setProperty(StageProjectileContact.ALLOW_LEGACY_22B_PROJECTILE_HIT_PROP, "false");
      List<Packet> falsePackets = new ArrayList<>();
      boolean okFalse =
          StageProjectileContact.finishProjectileContact(
              room,
              session,
              (op, body) -> falsePackets.add(new Packet(op, body)),
              npcSerial,
              PLAYER_SERIAL,
              true,
              npcSerial,
              null,
              false,
              false,
              false,
              false,
              now + StageTargetDamage.MIN_INTERVAL_NANOS,
              100.0);
      require(okFalse, "explicit false finishProjectileContact succeeds");
      require(
          falsePackets.stream().anyMatch(p -> p.opcode() == OPCODE_CHANGE_HP),
          "explicit false finishProjectileContact emits 0xE776");
      require(
          falsePackets.stream().noneMatch(p -> p.opcode() == OPCODE_PROJECTILE_HIT),
          "explicit false finishProjectileContact must not emit 0xCC65");

      // Explicit opt-in true: emits both 0xE776 and 22B 0xCC65 with intact hitFlags.
      System.setProperty(StageProjectileContact.ALLOW_LEGACY_22B_PROJECTILE_HIT_PROP, "true");
      List<Packet> optInPackets = new ArrayList<>();
      boolean okOptIn =
          StageProjectileContact.finishProjectileContact(
              room,
              session,
              (op, body) -> optInPackets.add(new Packet(op, body)),
              npcSerial,
              PLAYER_SERIAL,
              true,
              npcSerial,
              null,
              true,
              true,
              true,
              true,
              now + 2L * StageTargetDamage.MIN_INTERVAL_NANOS,
              800.0);
      require(okOptIn, "opt-in lethal finishProjectileContact succeeds");
      require(
          optInPackets.stream().anyMatch(p -> p.opcode() == OPCODE_CHANGE_HP),
          "opt-in finishProjectileContact emits 0xE776");
      Packet hitPkt =
          optInPackets.stream()
              .filter(p -> p.opcode() == OPCODE_PROJECTILE_HIT)
              .findFirst()
              .orElse(null);
      require(hitPkt != null, "opt-in finishProjectileContact emits 0xCC65 (52325)");
      var decoded = P12ConditionalS2cCodec.decodeProjectileHit(hitPkt.body());
      require(decoded.hits().size() == 1, "opt-in 0xCC65 contains single 22B HitInfoEntry");
      var entry = decoded.hits().get(0);
      int expectedFlags =
          StageProjectileContact.FLAG_KILL
              | StageProjectileContact.FLAG_COUNTER
              | StageProjectileContact.FLAG_AIRBORNE;
      require(
          entry.targetSerial() == npcSerial
              && entry.attackerSerial() == PLAYER_SERIAL
              && entry.damage() == 800L
              && entry.critical()
              && entry.backAttack()
              && (entry.hitFlags() & expectedFlags) == expectedFlags,
          "opt-in 0xCC65 entry fields and hitFlags match contract");
      passed++;
    } finally {
      if (prev == null) {
        System.clearProperty(StageProjectileContact.ALLOW_LEGACY_22B_PROJECTILE_HIT_PROP);
      } else {
        System.setProperty(StageProjectileContact.ALLOW_LEGACY_22B_PROJECTILE_HIT_PROP, prev);
      }
    }
  }

  private static void testSectorGenerationResetsContactLedger(Path root, DamageFormulaEngine engine)
      throws Exception {
    StageCombatState room = createRoom(root, engine);
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f});
    int[] meleeTargets = {6001, 6002, 6003, 6004};
    for (int serial : meleeTargets) {
      registerMonster(room, session, serial, new float[] {200.0f, 0.0f, 0.0f});
      room.monsterHp(serial, 10_000.0);
    }
    int[] pierceTargets = {6005, 6006, 6007};
    for (int serial : pierceTargets) {
      registerMonster(room, session, serial, new float[] {200.0f, 0.0f, 0.0f});
      room.monsterHp(serial, 10_000.0);
    }
    long t0 = System.nanoTime();
    List<Integer> opcodes = new ArrayList<>();

    for (int i = 0; i < StageProjectileContact.MAX_UNREGISTERED_MELEE_HITS_PER_WINDOW; i++) {
      require(
          invokeValidatedHit(room, session, meleeTargets[i], true, t0, opcodes),
          "melee hit " + (i + 1) + " allowed");
    }
    require(
        !invokeValidatedHit(room, session, meleeTargets[3], true, t0, opcodes),
        "4th melee hit in same window blocked");

    installCastWindow(room.casts, "PIERCE_TWO", 303L, 4);
    require(invokeValidatedHit(room, session, pierceTargets[0], true, t0, opcodes), "pierce hit 1 allowed");
    require(invokeValidatedHit(room, session, pierceTargets[1], true, t0, opcodes), "pierce hit 2 allowed");
    require(!invokeValidatedHit(room, session, pierceTargets[2], true, t0, opcodes), "pierce hit 3 blocked before reset");

    room.sectors.entryGeneration++;
    room.casts.clearWindow();
    registerMonster(room, session, 6008, new float[] {200.0f, 0.0f, 0.0f});
    require(
        invokeValidatedHit(room, session, 6008, true, t0, opcodes),
        "melee window resets after sector entryGeneration increment");

    installCastWindow(room.casts, "PIERCE_TWO", 303L, 2);
    registerMonster(room, session, 6009, new float[] {200.0f, 0.0f, 0.0f});
    require(
        invokeValidatedHit(room, session, 6009, true, t0, opcodes),
        "cast ledger resets after sector entryGeneration increment");
    passed++;
  }

  private static void testRejectedHitDoesNotMutateToughness(Path root, DamageFormulaEngine engine)
      throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);

    // Case A: < 100ms rate-limit rejection must not deduct or break toughness or mark dirty.
    int liveSerial = 7001;
    registerMonster(room, session, liveSerial, new float[] {200.0f, 0.0f, 0.0f});
    registerToughnessTarget(room.toughness, liveSerial, 100.0, t0);
    room.toughness.drain(t0);

    List<Packet> firstPackets = new ArrayList<>();
    SkillCast.Contact skill1 = new SkillCast.Contact(1.5, "", "", "TEST_SKILL", 901L, 0);
    boolean firstOk =
        StageProjectileContact.finishProjectileContact(
            room,
            session,
            (op, body) -> firstPackets.add(new Packet(op, body)),
            liveSerial,
            PLAYER_SERIAL,
            true,
            liveSerial,
            skill1,
            false,
            false,
            false,
            false,
            t0,
            20.0);
    require(firstOk, "initial hit at t0 must succeed");
    double hpAfterFirst = room.monsterHp(liveSerial);
    ToughnessEngine.Snapshot snapAfterFirst = room.toughness.snapshot(liveSerial, t0);
    require(snapAfterFirst != null && snapAfterFirst.current() < 100.0 && !snapAfterFirst.broken(),
        "initial hit must partially reduce toughness without breaking");
    room.toughness.drain(t0);

    long tRapid = t0 + 1_000_000L; // 1ms < 100ms MIN_INTERVAL_NANOS
    List<Packet> rejectedPackets = new ArrayList<>();
    SkillCast.Contact skill2 = new SkillCast.Contact(1.5, "", "", "TEST_SKILL", 902L, 0);
    boolean rapidOk =
        StageProjectileContact.finishProjectileContact(
            room,
            session,
            (op, body) -> rejectedPackets.add(new Packet(op, body)),
            liveSerial,
            PLAYER_SERIAL,
            true,
            liveSerial,
            skill2,
            false,
            false,
            false,
            false,
            tRapid,
            500.0);
    require(!rapidOk, "rapid repeat hit <100ms must be rejected");
    require(room.monsterHp(liveSerial) == hpAfterFirst, "rejected rapid hit must not change monster HP");
    ToughnessEngine.Snapshot snapAfterRapid = room.toughness.snapshot(liveSerial, tRapid);
    require(
        snapAfterRapid != null
            && snapAfterRapid.current() == snapAfterFirst.current()
            && !snapAfterRapid.broken(),
        "rejected rapid hit must not deduct or break toughness");
    require(room.toughness.drain(tRapid).isEmpty(), "rejected rapid hit must not mark toughness dirty");
    require(rejectedPackets.isEmpty(), "rejected rapid hit must not emit any packets");

    // Case B: Dead target rejection must not deduct or break toughness or mark dirty.
    int deadSerial = 7002;
    registerMonster(room, session, deadSerial, new float[] {200.0f, 0.0f, 0.0f});
    room.monsterHp(deadSerial, 0.0);
    registerToughnessTarget(room.toughness, deadSerial, 100.0, t0);
    room.toughness.drain(t0);

    List<Packet> deadPackets = new ArrayList<>();
    SkillCast.Contact skill3 = new SkillCast.Contact(1.5, "", "", "TEST_SKILL", 903L, 0);
    boolean deadOk =
        StageProjectileContact.finishProjectileContact(
            room,
            session,
            (op, body) -> deadPackets.add(new Packet(op, body)),
            deadSerial,
            PLAYER_SERIAL,
            true,
            deadSerial,
            skill3,
            false,
            false,
            false,
            false,
            t0,
            500.0);
    require(!deadOk, "hit against dead target must be rejected");
    require(room.monsterHp(deadSerial) == 0.0, "dead target HP must remain 0.0");
    ToughnessEngine.Snapshot snapAfterDead = room.toughness.snapshot(deadSerial, t0);
    require(
        snapAfterDead != null && snapAfterDead.current() == 100.0 && !snapAfterDead.broken(),
        "rejected dead-target hit must not deduct or break toughness");
    require(room.toughness.drain(t0).isEmpty(), "rejected dead-target hit must not mark toughness dirty");
    require(deadPackets.isEmpty(), "rejected dead-target hit must not emit any packets");
    passed++;
  }

  private static void testOnHitReportUsesStageTargetDamageNanoClock(
      Path root, DamageFormulaEngine engine) {
    AtomicLong clock = new AtomicLong(50_000_000_000L);
    StageTargetDamage.setNanoClockForTest(clock::get);
    try {
      StageCombatState room = createRoom(root, engine);
      Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, clock.get());
      int npcSerial = 7101;
      registerMonster(room, session, npcSerial, new float[] {200.0f, 0.0f, 0.0f});
      byte[] payload = buildHitReportPayload(PLAYER_SERIAL, new int[] {npcSerial});

      List<Integer> opcodes = new ArrayList<>();
      int first = room.onHitReport(session, payload, (op, body) -> opcodes.add(op));
      require(first == 1, "first onHitReport at injected clock t0 must apply");
      double hpAfterFirst = room.monsterHp(npcSerial);

      clock.addAndGet(1_000_000L); // +1ms < 100ms
      int rapid = room.onHitReport(session, payload, (op, body) -> opcodes.add(op));
      require(rapid == 0, "second onHitReport at +1ms on injected clock must be rate-limited");
      require(room.monsterHp(npcSerial) == hpAfterFirst, "rate-limited hit must not change HP");

      clock.addAndGet(StageTargetDamage.MIN_INTERVAL_NANOS); // +101ms >= 100ms
      int allowed = room.onHitReport(session, payload, (op, body) -> opcodes.add(op));
      require(allowed == 1, "third onHitReport after >=100ms on injected clock must apply");
      require(room.monsterHp(npcSerial) < hpAfterFirst, "allowed hit after 100ms must reduce HP");
      passed++;
    } finally {
      StageTargetDamage.resetNanoClockForTest();
    }
  }

  private static void registerToughnessTarget(
      ToughnessEngine toughness, int serial, double maxGauge, long now) throws Exception {
    var addMethod =
        ToughnessEngine.class.getDeclaredMethod(
            "add", int.class, double.class, boolean.class, Map.class, long.class);
    addMethod.setAccessible(true);
    addMethod.invoke(toughness, serial, maxGauge, false, Map.of(), now);
  }

  private static void testCatalogAndNativeShotProfileContracts(Path root) throws Exception {
    var fallback = RegisteredProjectileCatalog.spec(root, "UNKNOWN_SKILL");
    require(fallback.equals(RegisteredProjectileCatalog.ProjectileSpec.DEFAULT), "missing skill fallback");
    var missingAttrs = RegisteredProjectileCatalog.spec(root, "BARE_SKILL");
    require(missingAttrs.speed() == 0.0 && missingAttrs.maxPierce() == 8, "missing XML attrs fallback");
    var pierceSpec = RegisteredProjectileCatalog.spec(root, "PIERCE_TWO");
    require(pierceSpec.maxPierce() == 2 && pierceSpec.maxRange() == 1800.0, "parsed pierce & range");
    var movingSpec = RegisteredProjectileCatalog.spec(root, "MOVING_SHOT");
    require(movingSpec.speed() == 1000.0 && movingSpec.maxPierce() == 4 && movingSpec.lifeTime() == 3.5,
        "parsed moving shot spec");

    NativeShotProfile stationary =
        new NativeShotProfile(
            "stat", "ATTACK", 1f, 1f, 1f, "SPHERE", List.of(100.0), "NONE",
            0f, 1f, 0f, 2f, 0.5f, 3, 1000, "GRP", "ACT", 64);
    NativeShotProfile moving =
        new NativeShotProfile(
            "mov", "ATTACK", 1f, 1f, 1f, "SPHERE", List.of(100.0), "NONE",
            0f, 1f, 1000f, 2.5f, 0.2f, 5, 1000, "GRP", "ACT", 64);
    var simpleStationary = NativeShotProfile.class.getDeclaredMethod("simpleStationary");
    simpleStationary.setAccessible(true);
    require((Boolean) simpleStationary.invoke(stationary), "stationary profile passes simpleStationary");
    require(!(Boolean) simpleStationary.invoke(moving), "moving profile fails simpleStationary");
    require(!stationary.movingProjectile(), "stationary profile is not movingProjectile");
    require(moving.movingProjectile(), "moving profile is movingProjectile");
    require(moving.maxPierceContacts() == 5, "maxPierceContacts");
    require(moving.maxTravelDistance() == 2500.0, "maxTravelDistance");
    require(stationary.maxTravelDistance() == 0.0, "stationary maxTravelDistance is 0");

    require(NativeShotProfile.minFlightTimeNanos(0.0, 1000.0, 0L) == 0L, "zero distance -> 0");
    require(NativeShotProfile.minFlightTimeNanos(-500.0, 1000.0, 0L) == 0L, "negative distance -> 0");
    require(NativeShotProfile.minFlightTimeNanos(1500.0, 0.0, 0L) == 0L, "zero speed -> 0");
    require(NativeShotProfile.minFlightTimeNanos(1500.0, -50.0, 0L) == 0L, "negative speed -> 0");
    require(NativeShotProfile.minFlightTimeNanos(Double.NaN, 1000.0, 0L) == 0L, "NaN distance -> 0");
    require(NativeShotProfile.minFlightTimeNanos(1e20, 1.0, 0L) == Long.MAX_VALUE, "huge distance clamps");
    passed++;
  }

  private static boolean invokeValidatedHit(
      StageCombatState room,
      Session session,
      int npcSerial,
      boolean fromPlayer,
      long now,
      List<Integer> opcodes) {
    var npc = room.roster.opponents.get(npcSerial).stats();
    var player = new DamageFormulaEngine.Actor(room.roleLevel, true, "PLAYER", session.actorStatusValues());
    return StageProjectileContact.applyValidatedProjectileContact(
        room,
        session,
        (op, body) -> opcodes.add(op),
        npcSerial,
        PLAYER_SERIAL,
        fromPlayer,
        npcSerial,
        npc,
        player,
        npc.actor(),
        ThreadLocalRandom.current(),
        now);
  }

  private static StageCombatState createRoom(Path root, DamageFormulaEngine engine) {
    StageCombatState room = new StageCombatState();
    room.combatResources = root;
    room.damageEngine = engine;
    room.roleLevel = 1;
    room.playerSerial = PLAYER_SERIAL;
    return room;
  }

  private static Session createSession(StageCombatState room, float[] pos) {
    return createSession(room, pos, System.nanoTime());
  }

  private static Session createSession(StageCombatState room, float[] pos, long now) {
    Session session = new Session("test-authority", null, null);
    session.playerSerial(PLAYER_SERIAL);
    session.villageEntry(false);
    session.identityFrameSent(true);
    session.combatPlayerHp(1000.0);
    session.scenePosition(pos);
    session.sceneDirection(new float[] {1.0f, 0.0f, 0.0f});
    session.actorStatusValues(
        Map.of("MaxHp", 1000.0, "AttackPower", 250.0, "Armor", 10.0, "HitRating", 100.0));
    Packet p1 = new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, pos, 1000));
    Packet p2 = new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, pos, 1050));
    room.geometry.observe(session, p1, now - 50_000_000L);
    room.geometry.observe(session, p2, now);
    return session;
  }

  private static byte[] positionSyncBody(int serial, float[] pos, int ts) {
    ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(serial);
    buf.putFloat(pos[0]);
    buf.putFloat(pos[1]);
    buf.putFloat(pos[2]);
    buf.putInt(ts);
    return buf.array();
  }

  private static void registerMonster(
      StageCombatState room, Session session, int serial, float[] pos) {
    var actor =
        new DamageFormulaEngine.Actor(
            1, false, "NORMAL", Map.of("AttackPower", 80.0, "Armor", 10.0, "HitRating", 100.0));
    var stats = new NpcCombatStatsResolver.Stats(1000L, actor);
    room.roster.opponents.put(serial, new StageMonsterRoster.Opponent("TEST_MOB", stats));
    room.monsterHp(serial, 1000.0);
    session.lootPosition(serial, pos);
  }

  private static void installCastWindow(SkillCast casts, String skillId, long castId, int count)
      throws Exception {
    List<SkillCast.Contact> contacts = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      contacts.add(new SkillCast.Contact(1.5, "", "", skillId, castId, i));
    }
    setField(casts, "contacts", List.copyOf(contacts));
    setField(casts, "next", 0);
    setField(casts, "until", System.nanoTime() + 10_000_000_000L);
    setField(casts, "pulse", 0L);
    setField(casts, "nextEligible", 0L);
  }

  private static void setField(Object target, String name, Object value) throws Exception {
    Field f = target.getClass().getDeclaredField(name);
    f.setAccessible(true);
    f.set(target, value);
  }

  private static byte[] buildHitReportPayload(int attackerSerial, int[] targetSerials) {
    ByteBuffer buf =
        ByteBuffer.allocate(8 + targetSerials.length * 109 + 3).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(StageCombatState.HIT_MAGIC);
    buf.putInt(targetSerials.length);
    for (int i = 0; i < targetSerials.length; i++) {
      int base = 8 + i * 109;
      buf.putInt(base + 8, targetSerials[i]);
      buf.putInt(base + 12, attackerSerial);
    }
    return buf.array();
  }

  private static Path createResourceRoot(Path scratch) throws Exception {
    Path formulaDir = Files.createDirectories(scratch.resolve("Common/Script/Formula"));
    Files.writeString(
        formulaDir.resolve("NpcStatus.lua"),
        "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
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
    Path stageDir = Files.createDirectories(scratch.resolve("Common/Database/Stage"));
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value='NORMAL'/>"
            + "<StatusIncreaseRate><item><key value='MaxHp'/><value value='1.0'/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>");
    Path projDir = Files.createDirectories(scratch.resolve("Common/Database/Projectile"));
    Files.writeString(
        projDir.resolve("TestProjectiles.xml"),
        "<allm>"
            + "<item type='Test::Projectile'><Id value='P_BARE'/><SkillIds value='BARE_SKILL'/>"
            + "<AttackPowerRate value='100'/></item>"
            + "<item type='Test::Projectile'><Id value='P_PIERCE'/><SkillIds value='PIERCE_TWO'/>"
            + "<AttackPowerRate value='120'/><MaxHitCount value='2'/><Range value='1800'/></item>"
            + "<item type='Test::Projectile'><Id value='P_MOVE'/><SkillIds value='MOVING_SHOT'/>"
            + "<AttackPowerRate value='150'/><Speed value='1000'/><LifeTime value='3.5'/>"
            + "<PierceCount value='4'/><MaxRange value='2500'/></item>"
            + "</allm>");
    Files.writeString(
        scratch.resolve("Common/Database/ProjectileList.xml"),
        "<allm><ProjectileList type='array'>"
            + "<item type='resource' value='/Database/Projectile/TestProjectiles.xml'/>"
            + "</ProjectileList></allm>");
    return scratch;
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
