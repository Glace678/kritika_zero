// 【模块职责】验证初刷怪物目标坐标同步、空坐标 fail-closed 投射物校验、客户端 NPC 移速预算与防伪造背击/浮空拦截。
// 【上游入口与下游输出】直接覆盖 StageActorObservation、StageProjectileContact、StageCombatCoordinator 与 EncounterGeometry.enemyPose。
// 【线程模型与不变量】单线程隔离临时资源与房间状态，测试结束清理临时目录与系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整目标坐标解析、刷怪回填或 NPC 移速预算后编译并运行本回归确认全部用例通过。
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
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NativeShotProfile;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.SkillCast;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;

public final class StageNpcPositionAuthorityRegression {
  private static final int PLAYER_SERIAL = 1001;
  private static final int OPCODE_CHANGE_HP = 59254;
  private static int passed;

  private StageNpcPositionAuthorityRegression() {}

  public static void main(String[] args) throws Exception {
    Path scratch = Files.createTempDirectory("c15-npc-pos-authority-");
    try {
      Path resourceRoot = createResourceRoot(scratch);
      FormulaTables tables = FormulaTables.load(resourceRoot);
      DamageFormulaEngine engine = new DamageFormulaEngine(tables);

      testFreshSpawnNullLootPositionInterceptionAndLegitHit(resourceRoot, engine);
      testFailClosedWhenNoValidTargetPositionExists(resourceRoot, engine);
      testSpoofedNpcTeleportFacingAndAirborneRejected(resourceRoot, engine);
      testLegitimateNpcMotionAndKnockupAllowed(resourceRoot, engine);
      testBaseMonsterPoseBackfillAndPhysicsWallRejection(resourceRoot, engine);
      System.out.println("PASS StageNpcPositionAuthorityRegression cases=" + passed);
    } finally {
      deleteRecursive(scratch);
    }
  }

  /** Case 1: 初刷空 lootPosition 拦截（超距近战 + 提前到达移动投射物拦截，合法近距命中通过）。 */
  private static void testFreshSpawnNullLootPositionInterceptionAndLegitHit(
      Path root, DamageFormulaEngine engine) throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);

    int farMeleeNpc = 2101;
    int nearNpc = 2102;
    int farFlightNpc = 2103;
    spawnNamedNpc(room, session, farMeleeNpc, 1200.0f, 0.0f, -1.0f, 0.0f);
    spawnNamedNpc(room, session, nearNpc, 180.0f, 0.0f, -1.0f, 0.0f);
    spawnNamedNpc(room, session, farFlightNpc, 1650.0f, 0.0f, -1.0f, 0.0f);

    require(session.lootPosition(farMeleeNpc) != null, "noteNamedNpcFrame must initialize lootPosition");
    require(room.roster.lastValidPosition(farMeleeNpc) != null, "noteNamedNpcFrame records roster position");

    // 1a. Out-of-range unregistered melee against fresh-spawn far NPC (no client NPC position packets) must be rejected with 0xE776.
    List<Integer> opcodes = new ArrayList<>();
    boolean farMelee = invokeValidatedHit(room, session, farMeleeNpc, true, t0, opcodes);
    require(!farMelee, "fresh-spawn out-of-range melee must be blocked");
    require(room.monsterHp(farMeleeNpc) == 1000.0, "far fresh-spawn monster HP must remain unchanged");
    require(opcodes.contains(OPCODE_CHANGE_HP), "corrective 0xE776 must be emitted on far melee rejection");
    require(room.rejectedTamperCount(farMeleeNpc) >= 1L, "rejectedTamperCount incremented for far melee");

    // 1a-ii. Even if lootPosition is null and only room.roster.lastValidPosition exists, verifyProjectileAuthority falls back and blocks.
    int rosterOnlyFarNpc = 2104;
    bindOpponentOnly(room, rosterOnlyFarNpc);
    room.roster.recordValidPosition(rosterOnlyFarNpc, new float[] {1200.0f, 0.0f, 0.0f});
    require(session.lootPosition(rosterOnlyFarNpc) == null, "roster-only NPC has null lootPosition");
    opcodes.clear();
    boolean rosterOnlyMelee = invokeValidatedHit(room, session, rosterOnlyFarNpc, true, t0, opcodes);
    require(!rosterOnlyMelee, "roster-only fallback must block out-of-range melee when lootPosition is null");
    require(room.monsterHp(rosterOnlyFarNpc) == 1000.0, "roster-only NPC HP unchanged");
    require(opcodes.contains(OPCODE_CHANGE_HP), "corrective 0xE776 emitted for roster-only melee rejection");

    // 1b. Early-arriving moving projectile against fresh-spawn far NPC (and roster-only NPC) must be rejected by verifyFlightTime.
    installCastWindow(room.casts, "MOVING_SHOT", 901L, 4);
    opcodes.clear();
    boolean firstNearHit = invokeValidatedHit(room, session, nearNpc, true, t0, opcodes);
    require(firstNearHit && room.monsterHp(nearNpc) < 1000.0, "legitimate near hit on fresh-spawn NPC succeeds");

    long minFlight =
        NativeShotProfile.minFlightTimeNanos(
            1470.0, 1000.0, StageProjectileContact.FLIGHT_LATENCY_TOLERANCE_NANOS);
    require(minFlight > 1_000_000_000L, "expected >1s min flight time");

    opcodes.clear();
    boolean earlyFarFlight =
        invokeValidatedHit(room, session, farFlightNpc, true, t0 + 100_000_000L, opcodes);
    require(!earlyFarFlight, "early moving projectile hit on fresh-spawn NPC must be blocked");
    require(room.monsterHp(farFlightNpc) == 1000.0, "far flight NPC HP must remain unchanged");
    require(opcodes.contains(OPCODE_CHANGE_HP), "corrective 0xE776 emitted on early flight rejection");
    require(room.rejectedTamperCount(farFlightNpc) >= 1L, "rejectedTamperCount incremented on flight rejection");

    int rosterOnlyFlightNpc = 2105;
    bindOpponentOnly(room, rosterOnlyFlightNpc);
    room.roster.recordValidPosition(rosterOnlyFlightNpc, new float[] {1650.0f, 0.0f, 0.0f});
    require(session.lootPosition(rosterOnlyFlightNpc) == null, "roster-only flight NPC has null lootPosition");
    opcodes.clear();
    boolean earlyRosterFlight =
        invokeValidatedHit(room, session, rosterOnlyFlightNpc, true, t0 + 100_000_000L, opcodes);
    require(!earlyRosterFlight, "roster-only fallback must block early moving projectile when lootPosition is null");
    require(room.monsterHp(rosterOnlyFlightNpc) == 1000.0, "roster-only flight NPC HP unchanged");
    require(opcodes.contains(OPCODE_CHANGE_HP), "corrective 0xE776 emitted on roster-only flight rejection");

    // 1c. Legitimate close-range unregistered melee against fresh-spawn near NPC succeeds.
    room.casts.clearWindow();
    int nearMeleeNpc = 2106;
    spawnNamedNpc(room, session, nearMeleeNpc, 180.0f, 0.0f, -1.0f, 0.0f);
    opcodes.clear();
    boolean closeMelee =
        invokeValidatedHit(room, session, nearMeleeNpc, true, t0 + 200_000_000L, opcodes);
    require(closeMelee && room.monsterHp(nearMeleeNpc) < 1000.0,
        "legitimate close melee on fresh-spawn NPC must succeed");
    passed++;
  }

  /** Case 2: 无任何有效坐标时 verifyProjectileAuthority 直接 fail-closed 并累计 rejectedTamperCount。 */
  private static void testFailClosedWhenNoValidTargetPositionExists(
      Path root, DamageFormulaEngine engine) throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);

    int ghostNpc = 2201;
    bindOpponentOnly(room, ghostNpc);
    require(session.lootPosition(ghostNpc) == null, "ghost NPC has null lootPosition");
    require(room.roster.lastValidPosition(ghostNpc) == null, "ghost NPC has null roster position");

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

    boolean meleeAllowed =
        (boolean) verifyAuth.invoke(null, room, session, true, ghostNpc, ghostNpc, null, t0);
    require(!meleeAllowed, "verifyProjectileAuthority must fail-closed for melee when targetPos is null");
    require(room.rejectedTamperCount(ghostNpc) == 1L, "rejectedTamperCount incremented for missing melee targetPos");

    SkillCast.Contact movingContact = new SkillCast.Contact(1.5, "", "", "MOVING_SHOT", 902L, 0);
    boolean castAllowed =
        (boolean) verifyAuth.invoke(null, room, session, true, ghostNpc, ghostNpc, movingContact, t0);
    require(!castAllowed, "verifyProjectileAuthority must fail-closed for registered cast when targetPos is null");
    require(room.rejectedTamperCount(ghostNpc) == 2L, "rejectedTamperCount incremented for missing cast targetPos");
    passed++;
  }

  /** Case 3: 伪造 NPC 瞬移拉怪、反转朝向与抬高 Y 轴 300 单位全部被拦截，不覆写状态。 */
  private static void testSpoofedNpcTeleportFacingAndAirborneRejected(
      Path root, DamageFormulaEngine engine) throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);

    int farNpc = 2301;
    // Far NPC at (1200, 0, 0) facing -X (toward player at x=100, so player is in front, NOT behind).
    spawnNamedNpc(room, session, farNpc, 1200.0f, 0.0f, -1.0f, 0.0f);
    require(!room.geometry.behind(farNpc, t0), "player starts in front of far NPC");

    // Exploit attempt 1: pull far NPC from (1200,0,0) to (120, 300, 0) and step to (130, 300, 0) to flip facing +X & airborne.
    room.observeMotion(session, positionPacket(farNpc, 120.0f, 300.0f, 0.0f, 1100));
    room.observeMotion(session, positionPacket(farNpc, 130.0f, 300.0f, 0.0f, 1120));

    float[] lootPos = session.lootPosition(farNpc);
    require(lootPos != null && Math.abs(lootPos[0] - 1200.0f) < 0.01f && Math.abs(lootPos[1]) < 0.01f,
        "spoofed teleport must not overwrite clientSession.lootPosition");
    require(!room.geometry.behind(farNpc, System.nanoTime()),
        "spoofed teleport must not flip NPC facing to grant behind=true");
    StageCombatCoordinator.NpcHeight height =
        StageCombatCoordinator.npcHeight(room, farNpc, System.nanoTime(), 2_000_000_000L);
    require(height == null || height.currentY() < 1.0,
        "spoofed Y=300 lift must not overwrite StageCombatCoordinator.npcHeight");
    require(room.rejectedTamperCount(farNpc) >= 2L, "rejectedTamperCount incremented for spoofed NPC samples");

    // Follow-up hit report must still be rejected as out-of-range.
    List<Integer> opcodes = new ArrayList<>();
    boolean hitAfterSpoof = invokeValidatedHit(room, session, farNpc, true, System.nanoTime(), opcodes);
    require(!hitAfterSpoof, "hit after rejected NPC teleport must still be blocked");
    require(room.monsterHp(farNpc) == 1000.0, "far NPC HP unchanged after spoofed pull + hit");

    // Exploit attempt 2: close NPC with spoofed +300 Y lift alone must be rejected.
    int nearNpc = 2302;
    spawnNamedNpc(room, session, nearNpc, 150.0f, 0.0f, -1.0f, 0.0f);
    room.observeMotion(session, positionPacket(nearNpc, 150.0f, 300.0f, 0.0f, 1150));
    float[] nearPos = session.lootPosition(nearNpc);
    require(nearPos != null && Math.abs(nearPos[1]) < 0.01f, "spoofed +300 Y lift must not overwrite lootPosition");
    StageCombatCoordinator.NpcHeight nearHeight =
        StageCombatCoordinator.npcHeight(room, nearNpc, System.nanoTime(), 2_000_000_000L);
    require(nearHeight == null || nearHeight.currentY() < 1.0, "spoofed +300 Y lift must not overwrite npcHeight");
    require(room.rejectedTamperCount(nearNpc) >= 1L, "rejectedTamperCount incremented for spoofed Y lift");

    // Exploit attempt 3: unanchored raw NPC sample without spawn record must be rejected.
    int unanchoredNpc = 2303;
    bindOpponentOnly(room, unanchoredNpc);
    room.observeMotion(session, positionPacket(unanchoredNpc, 110.0f, 0.0f, 0.0f, 1160));
    require(session.lootPosition(unanchoredNpc) == null, "unanchored raw NPC sample must not seed lootPosition");
    require(room.rejectedTamperCount(unanchoredNpc) >= 1L, "unanchored raw NPC sample increments tamper count");
    passed++;
  }

  /** Case 4: 预算内合法小步移动与合法浮空放行，坐标、朝向、高度正常更新且命中通过。 */
  private static void testLegitimateNpcMotionAndKnockupAllowed(
      Path root, DamageFormulaEngine engine) throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);

    int mobSerial = 2401;
    // Spawn at (180, 0, 0) facing -X (in front of player at x=100 facing +X).
    spawnNamedNpc(room, session, mobSerial, 180.0f, 0.0f, -1.0f, 0.0f);
    require(!room.geometry.behind(mobSerial, t0), "initially player is in front of NPC");

    // Legitimate small step +20 along +X -> facing turns +X -> player at x=100 facing +X is now behind!
    room.observeMotion(session, positionPacket(mobSerial, 200.0f, 0.0f, 0.0f, 1200));
    float[] moved = session.lootPosition(mobSerial);
    require(moved != null && Math.abs(moved[0] - 200.0f) < 0.01f, "legitimate step updates lootPosition");
    require(room.geometry.behind(mobSerial, System.nanoTime()), "legitimate turn updates facing for back-attack");

    // Legitimate knock-up within vertical lift & credit budget (+100 Y).
    room.observeMotion(session, positionPacket(mobSerial, 200.0f, 100.0f, 0.0f, 1250));
    StageCombatCoordinator.NpcHeight lifted =
        StageCombatCoordinator.npcHeight(room, mobSerial, System.nanoTime(), 2_000_000_000L);
    require(lifted != null && Math.abs(lifted.currentY() - 100.0) < 0.01 && Math.abs(lifted.groundY()) < 0.01,
        "legitimate knock-up updates npcHeight");

    List<Integer> opcodes = new ArrayList<>();
    boolean legitHit = invokeValidatedHit(room, session, mobSerial, true, System.nanoTime(), opcodes);
    require(legitHit && room.monsterHp(mobSerial) < 1000.0, "legitimate hit after valid NPC motion succeeds");
    require(room.rejectedTamperCount(mobSerial) == 0L, "no tamper recorded for legitimate NPC motion");
    passed++;
  }

  /** Case 5: 基础怪位姿回填（EncounterGeometry.enemyPose）与物理墙阻挡校验。 */
  private static void testBaseMonsterPoseBackfillAndPhysicsWallRejection(
      Path root, DamageFormulaEngine engine) throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);

    // 5a. Simulate EncounterGeometry.base having resolved an SDB pose, then invoke noteBaseMonsterFrame.
    int baseSerial = 2501;
    room.geometry.npc(baseSerial, new EncounterGeometry.Pose(220.0, 40.0, 1.0, 0.0));
    EncounterGeometry.Pose queried = room.geometry.enemyPose(baseSerial);
    require(queried != null && Math.abs(queried.x() - 220.0) < 0.01 && Math.abs(queried.z() - 40.0) < 0.01,
        "EncounterGeometry.enemyPose returns read-only pose");

    ByteBuffer baseFrame = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
    baseFrame.putInt(0, 0);          // regionIndex
    baseFrame.putInt(4, baseSerial); // spawnSerial
    baseFrame.putLong(20, 1000L);    // maxHp
    baseFrame.putLong(28, 1000L);    // currentHp
    room.noteFrame(session, 1, 63236, baseFrame.array());

    float[] backfilledLoot = session.lootPosition(baseSerial);
    float[] backfilledRoster = room.roster.lastValidPosition(baseSerial);
    require(backfilledLoot != null && Math.abs(backfilledLoot[0] - 220.0f) < 0.01f
            && Math.abs(backfilledLoot[2] - 40.0f) < 0.01f,
        "noteBaseMonsterFrame backfills clientSession.lootPosition from EncounterGeometry.enemyPose");
    require(backfilledRoster != null && Math.abs(backfilledRoster[0] - 220.0f) < 0.01f,
        "noteBaseMonsterFrame backfills room.roster.lastValidPosition");

    // 5b. Physics wall occlusion blocks NPC movement across a solid wall.
    SweptColliderCCD.Box wall =
        new SweptColliderCCD.Box(1, new Vec(195.0, -50.0, -50.0), new Vec(205.0, 200.0, 50.0));
    ServerPhysicsWorld physicsWorld =
        new ServerPhysicsWorld(true, List.of(wall), List.of(), false, e -> {});
    setPhysics(room, physicsWorld);

    int wallNpc = 2502;
    spawnNamedNpc(room, session, wallNpc, 180.0f, 0.0f, 1.0f, 0.0f);
    // Attempt to step from x=180 across wall [195..205] to x=220 (within speed budget 40 <= 200, but blocked by wall).
    room.observeMotion(session, positionPacket(wallNpc, 220.0f, 0.0f, 0.0f, 1300));
    float[] afterWall = session.lootPosition(wallNpc);
    require(afterWall != null && Math.abs(afterWall[0] - 180.0f) < 0.01f,
        "physics wall occlusion must block NPC position update across solid obstacle");
    require(room.rejectedTamperCount(wallNpc) >= 1L, "physics wall rejection increments tamper count");
    passed++;
  }

  private static void spawnNamedNpc(
      StageCombatState room,
      Session session,
      int serial,
      float posX,
      float posZ,
      float dirX,
      float dirZ) {
    byte[] spawnFrame =
        NpcSpawnCodec.encode(
            NpcSpawnCodec.wave(
                "GoblinGuard", "", serial, 0, posX, posZ, dirX, 0.0f, dirZ, 1000L, 1.0f, 1.0f, 1.0f));
    room.noteFrame(session, 1, NpcSpawnCodec.CREATE_NPC, spawnFrame);
    bindOpponentOnly(room, serial);
  }

  private static void bindOpponentOnly(StageCombatState room, int serial) {
    var actor =
        new DamageFormulaEngine.Actor(
            1, false, "NORMAL", Map.of("AttackPower", 80.0, "Armor", 10.0, "HitRating", 100.0));
    var stats = new NpcCombatStatsResolver.Stats(1000L, actor);
    room.roster.opponents.put(serial, new StageMonsterRoster.Opponent("TEST_MOB", stats));
    room.monsterHp(serial, 1000.0);
  }

  private static boolean invokeValidatedHit(
      StageCombatState room,
      Session session,
      int npcSerial,
      boolean fromPlayer,
      long now,
      List<Integer> opcodes) {
    var npc = room.roster.opponents.get(npcSerial).stats();
    var player =
        new DamageFormulaEngine.Actor(room.roleLevel, true, "PLAYER", session.actorStatusValues());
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

  private static Session createSession(StageCombatState room, float[] pos, long now) {
    Session session = new Session("c15-npc-authority", null, null);
    session.playerSerial(PLAYER_SERIAL);
    session.villageEntry(false);
    session.identityFrameSent(true);
    session.combatPlayerHp(1000.0);
    session.scenePosition(pos);
    session.sceneDirection(new float[] {1.0f, 0.0f, 0.0f});
    session.actorStatusValues(
        Map.of("MaxHp", 1000.0, "AttackPower", 250.0, "Armor", 10.0, "HitRating", 100.0));
    Packet p1 = positionPacket(PLAYER_SERIAL, pos[0], pos[1], pos[2], 1000);
    Packet p2 = positionPacket(PLAYER_SERIAL, pos[0], pos[1], pos[2], 1050);
    room.geometry.observe(session, p1, now - 50_000_000L);
    room.geometry.observe(session, p2, now);
    return session;
  }

  private static Packet positionPacket(int serial, float x, float y, float z, int ts) {
    ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(serial);
    buf.putFloat(x);
    buf.putFloat(y);
    buf.putFloat(z);
    buf.putInt(ts);
    return new Packet(P12CombatReports.OP_POSITION_SYNC, buf.array());
  }

  private static void setPhysics(StageCombatState room, ServerPhysicsWorld world) throws Exception {
    Field physicsField = StageCombatState.class.getDeclaredField("physics");
    physicsField.setAccessible(true);
    physicsField.set(room, world);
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
