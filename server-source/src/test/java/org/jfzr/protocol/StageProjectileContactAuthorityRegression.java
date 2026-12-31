// 【模块职责】验证边界内投射物发射台账、零施法近战门控、穿透预算与移动弹体最小飞行时间硬校验。
// 【上游入口与下游输出】直接调用 StageProjectileContact、RegisteredProjectileCatalog 与 NativeShotProfile，校验 0xA6B8 拦截与 0xE776 纠偏。
// 【线程模型与不变量】单线程离线构造独立房间与临时资源目录，不触碰生产存档或外部资产。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后需通过 build.py 并运行本回归与 FairPlay/P12/Zenith 既有回归。
package org.jfzr.protocol;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NativeShotProfile;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.RegisteredProjectileCatalog;
import org.jfzr.combat.SkillCast;
import org.jfzr.data.Database;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.physics.Vec;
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
      testCastAnchoredFirstHitFlightTime(resourceRoot, engine, scratch);
      testReverseOrderMultiTargetFlightTime(resourceRoot, engine);
      testNullLootPositionUsesRosterSnapshotForMeleeAndFlight(resourceRoot, engine, scratch);
      testNullLootPositionWithoutSnapshotFailsClosed(resourceRoot, engine, scratch);
      testLegitimateMeleeAndMonsterCounterAttack(resourceRoot, engine);
      testLegacy22bProjectileHitGateDefaultOffAndOptIn(resourceRoot, engine);

      testSectorGenerationResetsContactLedger(resourceRoot, engine);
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

  private static void testCastAnchoredFirstHitFlightTime(
      Path root, DamageFormulaEngine engine, Path scratch) throws Exception {
    try (Database db = new Database(scratch.resolve("cast-anchored-flight.sqlite").toString())) {
      StageCombatState room = createRoom(root, engine);
      room.combatDb = db;
      long t0 = System.nanoTime();
      float[] playerPos = new float[] {100.0f, 0.0f, 0.0f};
      Session session = createSession(room, playerPos, t0, 1101, "flight_anchor_tester");
      registerMonster(room, session, 4101, new float[] {3100.0f, 0.0f, 0.0f});
      installAnchoredCastWindow(
          room.casts, "MOVING_SHOT_LONG", 210L, 4, t0, new Vec(100.0, 0.0, 0.0));

      long minFlight3000 =
          NativeShotProfile.minFlightTimeNanos(
              3000.0, 1000.0, StageProjectileContact.FLIGHT_LATENCY_TOLERANCE_NANOS);
      require(minFlight3000 == 2_750_000_000L, "3000u @ 1000u/s - 150ms = 2750ms, got " + minFlight3000);

      List<Integer> opcodes = new ArrayList<>();
      boolean hit0ms = invokeValidatedHit(room, session, 4101, true, t0, opcodes);
      require(!hit0ms, "cast-anchored 3000u first hit at 0ms must be rejected");
      require(room.monsterHp(4101) == 1000.0, "0ms rejected target HP remains 1000.0");
      require(room.rejectedTamperCount(4101) == 1L, "0ms rejection increments rejectedTamperCount");
      require(opcodes.contains(OPCODE_CHANGE_HP), "0ms rejection emits corrective 0xE776");
      require(hasObservation(db, Signal.Kind.FLIGHT), "0ms rejection records FLIGHT observation");

      long t2500 = t0 + 2_500_000_000L;
      refreshPlayerPosition(room, session, playerPos, t2500, 3550);
      opcodes.clear();
      boolean hit2500ms = invokeValidatedHit(room, session, 4101, true, t2500, opcodes);
      require(!hit2500ms, "cast-anchored 3000u first hit at 2500ms must be rejected");
      require(room.monsterHp(4101) == 1000.0, "2500ms rejected target HP remains 1000.0");
      require(room.rejectedTamperCount(4101) == 2L, "2500ms rejection increments rejectedTamperCount");
      require(opcodes.contains(OPCODE_CHANGE_HP), "2500ms rejection emits corrective 0xE776");

      long t2750 = t0 + minFlight3000;
      refreshPlayerPosition(room, session, playerPos, t2750, 3800);
      opcodes.clear();
      boolean hit2750ms = invokeValidatedHit(room, session, 4101, true, t2750, opcodes);
      require(hit2750ms && room.monsterHp(4101) < 1000.0, "cast-anchored 3000u hit at 2750ms allowed");
      passed++;
    }
  }

  private static void testReverseOrderMultiTargetFlightTime(
      Path root, DamageFormulaEngine engine) throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    float[] playerPos = new float[] {100.0f, 0.0f, 0.0f};
    Session session = createSession(room, playerPos, t0);
    registerMonster(room, session, 4201, new float[] {3100.0f, 0.0f, 0.0f});
    registerMonster(room, session, 4202, new float[] {2100.0f, 0.0f, 0.0f});
    registerMonster(room, session, 4203, new float[] {600.0f, 0.0f, 0.0f});

    installAnchoredCastWindow(
        room.casts, "MOVING_SHOT_LONG", 220L, 6, t0, new Vec(100.0, 0.0, 0.0));
    List<Integer> opcodes = new ArrayList<>();
    require(!invokeValidatedHit(room, session, 4201, true, t0, opcodes), "anchored 3000u @0ms rejected");
    require(!invokeValidatedHit(room, session, 4202, true, t0, opcodes), "anchored 2000u @0ms rejected");
    require(!invokeValidatedHit(room, session, 4203, true, t0, opcodes), "anchored 500u @0ms rejected");
    require(
        room.monsterHp(4201) == 1000.0
            && room.monsterHp(4202) == 1000.0
            && room.monsterHp(4203) == 1000.0,
        "all reverse-order 0ms targets untouched");

    long tArrived = t0 + 2_750_000_000L;
    refreshPlayerPosition(room, session, playerPos, tArrived, 3800);
    opcodes.clear();
    require(invokeValidatedHit(room, session, 4201, true, tArrived, opcodes), "3000u after 2750ms allowed");
    require(invokeValidatedHit(room, session, 4202, true, tArrived, opcodes), "2000u after 2750ms allowed");
    require(invokeValidatedHit(room, session, 4203, true, tArrived, opcodes), "500u after 2750ms allowed");
    require(
        room.monsterHp(4201) < 1000.0
            && room.monsterHp(4202) < 1000.0
            && room.monsterHp(4203) < 1000.0,
        "all reverse-order targets damaged after flight time");

    // Also verify legacy 6-arg synthetic Contact blocks reverse-order 0ms follow-ups via abs delta
    StageCombatState legacyRoom = createRoom(root, engine);
    Session legacySession = createSession(legacyRoom, playerPos, t0);
    registerMonster(legacyRoom, legacySession, 4211, new float[] {3100.0f, 0.0f, 0.0f});
    registerMonster(legacyRoom, legacySession, 4212, new float[] {2100.0f, 0.0f, 0.0f});
    registerMonster(legacyRoom, legacySession, 4213, new float[] {600.0f, 0.0f, 0.0f});
    installCastWindow(legacyRoom.casts, "MOVING_SHOT_LONG", 221L, 4);
    opcodes.clear();
    require(
        invokeValidatedHit(legacyRoom, legacySession, 4211, true, t0, opcodes),
        "legacy 6-arg first hit initializes anchor");
    require(
        !invokeValidatedHit(legacyRoom, legacySession, 4212, true, t0, opcodes),
        "legacy 6-arg reverse-order 2000u @0ms rejected by abs delta");
    require(
        !invokeValidatedHit(legacyRoom, legacySession, 4213, true, t0, opcodes),
        "legacy 6-arg reverse-order 500u @0ms rejected by abs delta");
    passed++;
  }

  private static void testNullLootPositionUsesRosterSnapshotForMeleeAndFlight(
      Path root, DamageFormulaEngine engine, Path scratch) throws Exception {
    try (Database db = new Database(scratch.resolve("null-loot-roster.sqlite").toString())) {
      StageCombatState room = createRoom(root, engine);
      room.combatDb = db;
      long t0 = System.nanoTime();
      float[] playerPos = new float[] {100.0f, 0.0f, 0.0f};
      Session session = createSession(room, playerPos, t0, 1102, "null_loot_tester");

      // Unregistered melee at 1200 units with lootPosition == null and roster snapshot present
      registerMonsterWithoutLootPosition(room, 4301);
      room.roster.recordValidPosition(4301, new float[] {1300.0f, 0.0f, 0.0f});
      require(session.lootPosition(4301) == null, "4301 lootPosition is null");

      List<Integer> opcodes = new ArrayList<>();
      boolean meleeAllowed = invokeValidatedHit(room, session, 4301, true, t0, opcodes);
      require(!meleeAllowed, "unregistered melee at 1200u via roster snapshot must be rejected");
      require(room.monsterHp(4301) == 1000.0, "melee target HP untouched");
      require(room.rejectedTamperCount(4301) == 1L, "melee rejection increments rejectedTamperCount");
      require(opcodes.contains(OPCODE_CHANGE_HP), "melee rejection emits corrective 0xE776");
      require(hasObservation(db, Signal.Kind.RANGE), "melee rejection records RANGE observation");

      // Moving projectile at 1200 units with lootPosition == null and roster snapshot present
      registerMonsterWithoutLootPosition(room, 4302);
      room.roster.recordValidPosition(4302, new float[] {1300.0f, 0.0f, 0.0f});
      require(session.lootPosition(4302) == null, "4302 lootPosition is null");
      installAnchoredCastWindow(
          room.casts, "MOVING_SHOT_LONG", 230L, 4, t0, new Vec(100.0, 0.0, 0.0));

      opcodes.clear();
      boolean flight0ms = invokeValidatedHit(room, session, 4302, true, t0, opcodes);
      require(!flight0ms, "moving projectile at 1200u @0ms via roster snapshot must be rejected");
      require(room.monsterHp(4302) == 1000.0, "flight 0ms target HP untouched");
      require(hasObservation(db, Signal.Kind.FLIGHT), "flight 0ms rejection records FLIGHT observation");

      long minFlight1200 =
          NativeShotProfile.minFlightTimeNanos(
              1200.0, 1000.0, StageProjectileContact.FLIGHT_LATENCY_TOLERANCE_NANOS);
      opcodes.clear();
      boolean flightArrived =
          invokeValidatedHit(room, session, 4302, true, t0 + minFlight1200, opcodes);
      require(
          flightArrived && room.monsterHp(4302) < 1000.0,
          "moving projectile at 1200u via roster snapshot allowed after minFlightTimeNanos");
      passed++;
    }
  }

  private static void testNullLootPositionWithoutSnapshotFailsClosed(
      Path root, DamageFormulaEngine engine, Path scratch) throws Exception {
    try (Database db = new Database(scratch.resolve("null-loot-nosnap.sqlite").toString())) {
      StageCombatState room = createRoom(root, engine);
      room.combatDb = db;
      long t0 = System.nanoTime();
      Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0, 1103, "null_nosnap_tester");
      registerMonsterWithoutLootPosition(room, 4401);
      require(session.lootPosition(4401) == null, "4401 lootPosition is null");

      Method verifyAuth =
          StageProjectileContact.class.getDeclaredMethod(
              "verifyProjectileAuthority",
              StageCombatState.class,
              Session.class,
              boolean.class,
              int.class,
              int.class,
              SkillCast.Contact.class,
              long.class);
      verifyAuth.setAccessible(true);

      boolean meleeRes = (boolean) verifyAuth.invoke(null, room, session, true, 4401, 4401, null, t0);
      require(!meleeRes, "verifyProjectileAuthority must fail-closed when lootPosition and snapshot are null");
      require(room.rejectedTamperCount(4401) == 1L, "fail-closed null target increments tamper count");
      require(hasObservation(db, Signal.Kind.GEOMETRY), "fail-closed null target records GEOMETRY");

      SkillCast.Contact castContact =
          new SkillCast.Contact(1.5, "", "", "MOVING_SHOT_LONG", 240L, 0, t0, new Vec(100.0, 0.0, 0.0));
      boolean castRes =
          (boolean) verifyAuth.invoke(null, room, session, true, 4401, 4401, castContact, t0);
      require(!castRes, "verifyProjectileAuthority fails closed for moving cast when targetPos is null");
      require(room.rejectedTamperCount(4401) == 2L, "second fail-closed null target increments tamper count");
      passed++;
    }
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
              now + 1L,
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
              now + 2L,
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
    registerMonster(room, session, 6001, new float[] {200.0f, 0.0f, 0.0f});
    room.monsterHp(6001, 10_000.0);
    long t0 = System.nanoTime();
    List<Integer> opcodes = new ArrayList<>();

    for (int i = 0; i < StageProjectileContact.MAX_UNREGISTERED_MELEE_HITS_PER_WINDOW; i++) {
      require(invokeValidatedHit(room, session, 6001, true, t0, opcodes), "melee hit " + (i + 1) + " allowed");
    }
    require(!invokeValidatedHit(room, session, 6001, true, t0, opcodes), "4th melee hit in same window blocked");

    installCastWindow(room.casts, "PIERCE_TWO", 303L, 4);
    require(invokeValidatedHit(room, session, 6001, true, t0, opcodes), "pierce hit 1 allowed");
    require(invokeValidatedHit(room, session, 6001, true, t0, opcodes), "pierce hit 2 allowed");
    require(!invokeValidatedHit(room, session, 6001, true, t0, opcodes), "pierce hit 3 blocked before reset");

    room.sectors.entryGeneration++;
    room.casts.clearWindow();
    registerMonster(room, session, 6002, new float[] {200.0f, 0.0f, 0.0f});
    require(
        invokeValidatedHit(room, session, 6002, true, t0, opcodes),
        "melee window resets after sector entryGeneration increment");

    installCastWindow(room.casts, "PIERCE_TWO", 303L, 2);
    require(
        invokeValidatedHit(room, session, 6002, true, t0, opcodes),
        "cast ledger resets after sector entryGeneration increment");
    passed++;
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
    return createSession(room, pos, now, 0, null);
  }

  private static Session createSession(
      StageCombatState room, float[] pos, long now, int characterId, String account) {
    Session session = new Session("test-authority", null, null);
    if (characterId > 0) {
      session.characterId(characterId);
    }
    if (account != null) {
      session.account(account);
    }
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
    registerMonsterWithoutLootPosition(room, serial);
    session.lootPosition(serial, pos);
  }

  private static void registerMonsterWithoutLootPosition(StageCombatState room, int serial) {
    var actor =
        new DamageFormulaEngine.Actor(
            1, false, "NORMAL", Map.of("AttackPower", 80.0, "Armor", 10.0, "HitRating", 100.0));
    var stats = new NpcCombatStatsResolver.Stats(1000L, actor);
    room.roster.opponents.put(serial, new StageMonsterRoster.Opponent("TEST_MOB", stats));
    room.monsterHp(serial, 1000.0);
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

  private static void installAnchoredCastWindow(
      SkillCast casts,
      String skillId,
      long castId,
      int count,
      long castStartNanos,
      Vec castOrigin)
      throws Exception {
    List<SkillCast.Contact> contacts = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      contacts.add(new SkillCast.Contact(1.5, "", "", skillId, castId, i, castStartNanos, castOrigin));
    }
    setField(casts, "contacts", List.copyOf(contacts));
    setField(casts, "next", 0);
    setField(casts, "until", castStartNanos + 10_000_000_000L);
    setField(casts, "pulse", 0L);
    setField(casts, "nextEligible", 0L);
  }

  private static void refreshPlayerPosition(
      StageCombatState room, Session session, float[] pos, long now, int clientTs) {
    Packet p = new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, pos, clientTs));
    room.geometry.observe(session, p, now);
  }

  private static boolean hasObservation(Database db, Signal.Kind kind) {
    return SessionObservations.list(db).stream()
        .anyMatch(row -> kind.equals(row.get("category")));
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
            + "<item type='Test::Projectile'><Id value='P_MOVE_LONG'/><SkillIds value='MOVING_SHOT_LONG'/>"
            + "<AttackPowerRate value='150'/><Speed value='1000'/><LifeTime value='4.0'/>"
            + "<PierceCount value='4'/><MaxRange value='3500'/></item>"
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
