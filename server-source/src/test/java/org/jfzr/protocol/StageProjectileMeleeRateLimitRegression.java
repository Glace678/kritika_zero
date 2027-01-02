// 【模块职责】验证 ContactLedger 按玩家序号隔离的未注册近战有界频控窗口及既有投射物权威不变量。
// 【上游入口与下游输出】直接调用 StageProjectileContact 与 StageCombatState，校验单人、双人交替、四人组队、切区清零与 LRU 边界。
// 【线程模型与不变量】单线程离线构造独立房间与临时资源目录，不触碰生产存档或外部资产。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后需通过 server-source/build.py 并运行本回归测试。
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
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NativeShotProfile;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.SkillCast;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.session.Session;

public final class StageProjectileMeleeRateLimitRegression {
  private static final int PLAYER_A = 1001;
  private static final int PLAYER_B = 1002;
  private static final int OPCODE_CHANGE_HP = 59254;
  private static int passed;

  private StageProjectileMeleeRateLimitRegression() {}

  public static void main(String[] args) throws Exception {
    Path scratch = Files.createTempDirectory("l14-melee-rate-limit-");
    try {
      Path root = createResourceRoot(scratch);
      DamageFormulaEngine engine = new DamageFormulaEngine(FormulaTables.load(root));

      testSinglePlayerUnregisteredMeleeAndWindowReset(root, engine);
      testTwoPlayersAlternatingMeleeBypassBlocked(root, engine);
      testFourPlayerPartyConcurrentMeleeIsolated(root, engine);
      testSectorResetClearsAllMeleeWindows(root, engine);
      testBoundedMeleeWindowLruEviction(root, engine);
      testAuthorityBaselineInvariants(root, engine);

      System.out.println("PASS StageProjectileMeleeRateLimitRegression cases=" + passed);
    } finally {
      deleteRecursive(scratch);
    }
  }

  private static void testSinglePlayerUnregisteredMeleeAndWindowReset(
      Path root, DamageFormulaEngine engine) {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session playerA = createSession(room, PLAYER_A, new float[] {100.0f, 0.0f, 0.0f}, t0);
    int[] targets = {2001, 2002, 2003, 2004, 2005, 2006};
    for (int npc : targets) {
      registerMonster(room, playerA, npc, new float[] {200.0f, 0.0f, 0.0f});
    }

    List<Integer> opcodes = new ArrayList<>();
    int allowed = 0;
    for (int i = 0; i < 4; i++) {
      if (invokeValidatedHit(room, playerA, targets[i], t0, opcodes)) {
        allowed++;
      }
    }
    require(allowed == 3, "single player 4 hits at 0ns must allow 3/4, got " + allowed);
    require(room.monsterHp(2004) == 1000.0, "4th target untouched on RATE rejection");
    require(room.rejectedTamperCount(2004) == 1L, "4th hit records tamper count");
    require(opcodes.size() == 4, "3 damage frames + 1 corrective HP frame, got " + opcodes.size());

    long tNext = t0 + StageProjectileContact.UNREGISTERED_MELEE_WINDOW_NANOS;
    require(
        invokeValidatedHit(room, playerA, targets[4], tNext, opcodes),
        "hit after window expiration must reset player window");
    require(
        invokeValidatedHit(room, playerA, targets[5], tNext - 1L, opcodes),
        "backwards clock must safely reset player window");
    passed++;
  }

  private static void testTwoPlayersAlternatingMeleeBypassBlocked(
      Path root, DamageFormulaEngine engine) {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session sessionA = createSession(room, PLAYER_A, new float[] {100.0f, 0.0f, 0.0f}, t0);
    Session sessionB = createSession(room, PLAYER_B, new float[] {100.0f, 0.0f, 0.0f}, t0);

    int allowedA = 0;
    int allowedB = 0;
    List<Integer> opcodes = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      int npcSerial = 3001 + i;
      Session attacker = (i % 2 == 0) ? sessionA : sessionB;
      registerMonster(room, attacker, npcSerial, new float[] {200.0f, 0.0f, 0.0f});
      boolean ok = invokeValidatedHit(room, attacker, npcSerial, t0, opcodes);
      if (ok && attacker == sessionA) {
        allowedA++;
      } else if (ok) {
        allowedB++;
      }
    }

    require(allowedA == 3, "player A must be capped at 3/6, got " + allowedA);
    require(allowedB == 3, "player B must be capped at 3/6, got " + allowedB);
    require(allowedA + allowedB == 6, "total alternating hits must be 6/12");
    for (int i = 6; i < 12; i++) {
      int npcSerial = 3001 + i;
      require(room.monsterHp(npcSerial) == 1000.0, "rejected target " + npcSerial + " untouched");
      require(room.rejectedTamperCount(npcSerial) == 1L, "rejected target " + npcSerial + " logged");
    }
    long hpFrames = opcodes.stream().filter(op -> op == OPCODE_CHANGE_HP).count();
    require(hpFrames == 12L, "6 hit HP frames + 6 corrective HP frames, got " + hpFrames);
    passed++;
  }

  private static void testFourPlayerPartyConcurrentMeleeIsolated(
      Path root, DamageFormulaEngine engine) {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session[] party = new Session[4];
    for (int p = 0; p < 4; p++) {
      party[p] = createSession(room, 1101 + p, new float[] {100.0f, 0.0f, 0.0f}, t0);
    }

    List<Integer> opcodes = new ArrayList<>();
    int npc = 4001;
    for (int round = 0; round < StageProjectileContact.MAX_UNREGISTERED_MELEE_HITS_PER_WINDOW; round++) {
      for (Session member : party) {
        registerMonster(room, member, npc, new float[] {200.0f, 0.0f, 0.0f});
        require(
            invokeValidatedHit(room, member, npc, t0, opcodes),
            "party member " + member.playerSerial() + " round " + round + " must succeed");
        npc++;
      }
    }
    for (Session member : party) {
      registerMonster(room, member, npc, new float[] {200.0f, 0.0f, 0.0f});
      require(
          !invokeValidatedHit(room, member, npc, t0, opcodes),
          "party member " + member.playerSerial() + " 4th hit in window must be rejected");
      npc++;
    }
    passed++;
  }

  private static void testSectorResetClearsAllMeleeWindows(Path root, DamageFormulaEngine engine) {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session sessionA = createSession(room, PLAYER_A, new float[] {100.0f, 0.0f, 0.0f}, t0);
    Session sessionB = createSession(room, PLAYER_B, new float[] {100.0f, 0.0f, 0.0f}, t0);
    List<Integer> opcodes = new ArrayList<>();

    int npc = 5001;
    for (int i = 0; i < StageProjectileContact.MAX_UNREGISTERED_MELEE_HITS_PER_WINDOW; i++) {
      registerMonster(room, sessionA, npc, new float[] {200.0f, 0.0f, 0.0f});
      require(invokeValidatedHit(room, sessionA, npc++, t0, opcodes), "A pre-reset hit " + i);
      registerMonster(room, sessionB, npc, new float[] {200.0f, 0.0f, 0.0f});
      require(invokeValidatedHit(room, sessionB, npc++, t0, opcodes), "B pre-reset hit " + i);
    }
    registerMonster(room, sessionA, npc, new float[] {200.0f, 0.0f, 0.0f});
    require(!invokeValidatedHit(room, sessionA, npc++, t0, opcodes), "A blocked before sector reset");
    registerMonster(room, sessionB, npc, new float[] {200.0f, 0.0f, 0.0f});
    require(!invokeValidatedHit(room, sessionB, npc++, t0, opcodes), "B blocked before sector reset");

    room.sectors.entryGeneration++;
    registerMonster(room, sessionA, npc, new float[] {200.0f, 0.0f, 0.0f});
    require(invokeValidatedHit(room, sessionA, npc++, t0, opcodes), "A restored after sector reset");
    registerMonster(room, sessionB, npc, new float[] {200.0f, 0.0f, 0.0f});
    require(invokeValidatedHit(room, sessionB, npc, t0, opcodes), "B restored after sector reset");
    passed++;
  }

  private static void testBoundedMeleeWindowLruEviction(Path root, DamageFormulaEngine engine)
      throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    List<Integer> opcodes = new ArrayList<>();
    int totalPlayers = StageProjectileContact.MAX_TRACKED_MELEE_PLAYERS + 8;

    for (int i = 0; i < totalPlayers; i++) {
      Session session = createSession(room, 7000 + i, new float[] {100.0f, 0.0f, 0.0f}, t0);
      int npc = 8000 + i;
      registerMonster(room, session, npc, new float[] {200.0f, 0.0f, 0.0f});
      require(invokeValidatedHit(room, session, npc, t0, opcodes), "player " + i + " hit allowed");
    }

    Field ledgersField = StageProjectileContact.class.getDeclaredField("LEDGERS");
    ledgersField.setAccessible(true);
    Map<?, ?> ledgers = (Map<?, ?>) ledgersField.get(null);
    Object ledger = ledgers.get(room);
    require(ledger != null, "contact ledger must exist for room");
    Field windowsField = ledger.getClass().getDeclaredField("meleeWindows");
    windowsField.setAccessible(true);
    Map<?, ?> windows = (Map<?, ?>) windowsField.get(ledger);
    require(
        windows.size() == StageProjectileContact.MAX_TRACKED_MELEE_PLAYERS,
        "meleeWindows must be bounded to "
            + StageProjectileContact.MAX_TRACKED_MELEE_PLAYERS
            + ", got "
            + windows.size());
    passed++;
  }

  private static void testAuthorityBaselineInvariants(Path root, DamageFormulaEngine engine)
      throws Exception {
    // 1. Unregistered remote melee hits blocked by range.
    StageCombatState rangeRoom = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session rangeSession = createSession(rangeRoom, PLAYER_A, new float[] {0.0f, 0.0f, 0.0f}, t0);
    int[] remoteTargets = {9001, 9002, 9003};
    for (int npc : remoteTargets) {
      registerMonster(rangeRoom, rangeSession, npc, new float[] {1500.0f, 0.0f, 0.0f});
    }
    List<Integer> opcodes = new ArrayList<>();
    int remoteApplied =
        rangeRoom.onHitReport(
            rangeSession, buildHitReportPayload(PLAYER_A, remoteTargets), (op, body) -> opcodes.add(op));
    require(remoteApplied == 0, "baseline: unregistered remote hits must be blocked");

    // 2. Pierce budget enforcement.
    StageCombatState pierceRoom = createRoom(root, engine);
    Session pierceSession = createSession(pierceRoom, PLAYER_A, new float[] {100.0f, 0.0f, 0.0f}, t0);
    int[] pierceTargets = {9101, 9102, 9103, 9104};
    for (int i = 0; i < pierceTargets.length; i++) {
      registerMonster(pierceRoom, pierceSession, pierceTargets[i], new float[] {300.0f + i * 20.0f, 0.0f, 0.0f});
    }
    installCastWindow(pierceRoom.casts, "PIERCE_TWO", 101L, 4);
    int pierceApplied =
        pierceRoom.onHitReport(
            pierceSession, buildHitReportPayload(PLAYER_A, pierceTargets), (op, body) -> {});
    require(pierceApplied == 2, "baseline: maxPierce=2 must allow 2 hits, got " + pierceApplied);

    // 3. Moving projectile min flight time.
    StageCombatState flightRoom = createRoom(root, engine);
    Session flightSession = createSession(flightRoom, PLAYER_A, new float[] {100.0f, 0.0f, 0.0f}, t0);
    registerMonster(flightRoom, flightSession, 9201, new float[] {150.0f, 0.0f, 0.0f});
    registerMonster(flightRoom, flightSession, 9202, new float[] {1650.0f, 0.0f, 0.0f});
    installCastWindow(flightRoom.casts, "MOVING_SHOT", 202L, 4);
    long minFlight =
        NativeShotProfile.minFlightTimeNanos(
            1500.0, 1000.0, StageProjectileContact.FLIGHT_LATENCY_TOLERANCE_NANOS);
    require(invokeValidatedHit(flightRoom, flightSession, 9201, t0, opcodes), "baseline: first flight hit");
    require(
        !invokeValidatedHit(flightRoom, flightSession, 9202, t0 + 200_000_000L, opcodes),
        "baseline: early far hit rejected");
    require(
        invokeValidatedHit(flightRoom, flightSession, 9202, t0 + minFlight + 50_000_000L, opcodes),
        "baseline: arrived far hit allowed");

    // 4. Legitimate melee and monster counter-attack.
    StageCombatState meleeRoom = createRoom(root, engine);
    Session meleeSession = createSession(meleeRoom, PLAYER_A, new float[] {100.0f, 0.0f, 0.0f}, t0);
    registerMonster(meleeRoom, meleeSession, 9301, new float[] {200.0f, 0.0f, 0.0f});
    require(
        meleeRoom.onHitReport(meleeSession, buildHitReportPayload(PLAYER_A, new int[] {9301}), (o, b) -> {}) == 1,
        "baseline: legitimate melee allowed");
    require(
        meleeRoom.onHitReport(meleeSession, buildHitReportPayload(9301, new int[] {PLAYER_A}), (o, b) -> {}) == 1,
        "baseline: monster counter-attack allowed");
    passed++;
  }

  private static boolean invokeValidatedHit(
      StageCombatState room, Session session, int npcSerial, long now, List<Integer> opcodes) {
    var npc = room.roster.opponents.get(npcSerial).stats();
    var player = new DamageFormulaEngine.Actor(room.roleLevel, true, "PLAYER", session.actorStatusValues());
    return StageProjectileContact.applyValidatedProjectileContact(
        room,
        session,
        (op, body) -> opcodes.add(op),
        npcSerial,
        session.playerSerial(),
        true,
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
    room.playerSerial = PLAYER_A;
    return room;
  }

  private static Session createSession(StageCombatState room, int serial, float[] pos, long now) {
    Session session = new Session("test-melee-" + serial, null, null);
    session.playerSerial(serial);
    session.villageEntry(false);
    session.identityFrameSent(true);
    session.combatPlayerHp(1000.0);
    session.scenePosition(pos);
    session.sceneDirection(new float[] {1.0f, 0.0f, 0.0f});
    session.actorStatusValues(
        Map.of("MaxHp", 1000.0, "AttackPower", 250.0, "Armor", 10.0, "HitRating", 100.0));
    Packet p1 = new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(serial, pos, 1000));
    Packet p2 = new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(serial, pos, 1050));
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
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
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
