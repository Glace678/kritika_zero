// 【模块职责】验证副本投射物射程默认 fail-closed、零坐标/缺失坐标拦截、坐标快照回退与物理穿墙遮挡拦截。
// 【上游入口与下游输出】直接覆盖 StageProjectileContact、StageMonsterRoster 与 RegisteredProjectileCatalog 的边界内行为。
// 【线程模型与不变量】单线程隔离临时数据库与房间状态，恢复系统属性，不污染全局状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更射程、坐标回退或穿墙拦截后编译并运行本类确认全部用例通过。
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
import java.util.function.BiConsumer;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.SkillCast;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;

public final class StageProjectileRangeAndLosRegression {
  private static final int PLAYER_SERIAL = 7001;
  private static final int NPC_SERIAL = 9001;
  private static final int OP_CHANGE_HP = 59254;
  private static final String FAIL_CLOSED_PROP = "jfzr.l14.projectileRangeFailClosed";

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    System.out.println("PASS: " + label);
  }

  private static Session newSession(int charId, String account) {
    Session s = new Session("l14-test-" + charId, null, null);
    s.characterId(charId);
    s.account(account);
    s.playerSerial(PLAYER_SERIAL);
    s.villageEntry(false);
    s.identityFrameSent(true);
    s.combatPlayerHp(1000.0);
    return s;
  }

  private static byte[] positionSyncBody(int serial, float x, float y, float z, int ts) {
    ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(serial);
    buf.putFloat(x);
    buf.putFloat(y);
    buf.putFloat(z);
    buf.putInt(ts);
    return buf.array();
  }

  private static void anchorPlayer(StageCombatState room, Session session, float[] pos, long now) {
    session.scenePosition(pos);
    session.sceneDirection(new float[] {1f, 0f, 0f});
    Packet pkt1 =
        new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(session.playerSerial(), pos[0], pos[1], pos[2], 1000));
    Packet pkt2 =
        new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(session.playerSerial(), pos[0], pos[1], pos[2], 1050));
    room.geometry.observe(session, pkt1, now - 50_000_000L);
    room.geometry.observe(session, pkt2, now);
  }

  private static void anchorPlayer(StageCombatState room, Session session, float[] pos) {
    anchorPlayer(room, session, pos, System.nanoTime());
  }

  private static StageCombatState newRoom(Database db) throws Exception {
    StageCombatState room = new StageCombatState();
    room.combatDb = db;
    room.monsterHp(NPC_SERIAL, 10_000.0);
    return room;
  }

  private static void setPhysics(StageCombatState room, ServerPhysicsWorld world) throws Exception {
    Field physicsField = StageCombatState.class.getDeclaredField("physics");
    physicsField.setAccessible(true);
    physicsField.set(room, world);
  }

  private static boolean hasObservation(Database db, Signal.Kind kind) {
    return SessionObservations.list(db).stream()
        .anyMatch(row -> kind.equals(row.get("category")));
  }

  public static void main(String[] args) throws Exception {
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    String prevFailClosed = System.getProperty(FAIL_CLOSED_PROP);
    try {
      verifyCase1DefaultOutOfRangeAndCorrectiveHp();
      verifyCase2ZeroCoordBypassBlocked();
      verifyCase3MissingAndNanCoordsAndSnapshotFallback();
      verifyCase4PhysicsWallOcclusionAndClearLos();
      verifyCase5ValidInRangeRegression();
      verifyCase6CatalogDynamicRangeAndRollbackSwitch();
      verifyCase7AntiBypassPositionSyncAndProjectileAttack();
      verifyCase8Probe02MonsterLootPositionPollutionBlocked();
      verifyCase9ScenePositionSpoofAndStationaryOriginReuse();
      verifyCase10LegitimateNpcMovementDriftCapAndGenerationReset();
      System.out.println("ALL StageProjectileRangeAndLosRegression CHECKS PASSED");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      restoreProperty(FAIL_CLOSED_PROP, prevFailClosed);
    }
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  /** 用例 1：复现 L14-PROBE-04 默认配置超射程（6400 单位）拒绝并下发 0xE776 纠偏血量包。 */
  private static void verifyCase1DefaultOutOfRangeAndCorrectiveHp() throws Exception {
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.clearProperty(FAIL_CLOSED_PROP);
    check(!FairPlayReportBridge.enforceReportsEnabled(), "case1: enforceReports defaults to false");

    Path dir = Files.createTempDirectory("l14-case1-");
    try (Database db = new Database(dir.resolve("test.sqlite").toString())) {
      StageCombatState room = newRoom(db);
      Session session = newSession(1001, "l14_range_tester");
      anchorPlayer(room, session, new float[] {100f, 0f, 100f});
      session.lootPosition(NPC_SERIAL, new float[] {6500f, 0f, 100f});

      // Verify reflection signature preserved for 5-arg projectileContactAllowed
      Method fiveArg =
          StageProjectileContact.class.getDeclaredMethod(
              "projectileContactAllowed",
              StageCombatState.class,
              Session.class,
              boolean.class,
              int.class,
              double.class);
      boolean defaultOutOfRangeAllowed =
          (boolean) fiveArg.invoke(null, room, session, true, NPC_SERIAL, 500.0);
      check(!defaultOutOfRangeAllowed, "case1: 6400-unit out-of-range rejected by default (fail-closed)");
      check(hasObservation(db, Signal.Kind.RANGE), "case1: RANGE observation recorded");
      check(room.rejectedTamperCount(NPC_SERIAL) >= 1L, "case1: rejectedTamperCount incremented");

      // Also verify applyValidatedProjectileContact emits corrective 0xE776 HP without damaging monster
      Path resRoot = createSyntheticFormulaRoot(dir);
      room.damageEngine = new DamageFormulaEngine(org.jfzr.combat.FormulaTables.load(resRoot));
      var playerActor = new DamageFormulaEngine.Actor(1, true, "PLAYER", Map.of("AttackPower", 1000.0));
      var npcActor = new DamageFormulaEngine.Actor(1, false, "NORMAL", Map.of("Defense", 100.0));
      var npcStats = new NpcCombatStatsResolver.Stats(10_000L, npcActor);
      List<Integer> opcodes = new ArrayList<>();
      List<byte[]> bodies = new ArrayList<>();
      BiConsumer<Integer, byte[]> send = (op, body) -> {
        opcodes.add(op);
        bodies.add(body);
      };
      boolean applied =
          StageProjectileContact.applyValidatedProjectileContact(
              room, session, send, NPC_SERIAL, PLAYER_SERIAL, true, NPC_SERIAL,
              npcStats, playerActor, npcActor, ThreadLocalRandom.current(), System.nanoTime());
      check(!applied, "case1: applyValidatedProjectileContact returns false on out-of-range");
      check(opcodes.size() == 1 && opcodes.getFirst() == OP_CHANGE_HP, "case1: corrective 0xE776 emitted");
      ByteBuffer buf = ByteBuffer.wrap(bodies.getFirst()).order(ByteOrder.LITTLE_ENDIAN);
      check(buf.getInt() == NPC_SERIAL, "case1: corrective packet targets NPC serial");
      check(buf.getLong() == 10_000L, "case1: corrective packet restores authoritative HP 10000");
      check(room.monsterHp(NPC_SERIAL) == 10_000.0, "case1: monster HP untouched");
    } finally {
      deleteTree(dir);
    }
  }

  /** 用例 2：复现 L14-PROBE-04 零坐标绕过，无论 enforceReports 开启或关闭均 100% 拒绝。 */
  private static void verifyCase2ZeroCoordBypassBlocked() throws Exception {
    System.clearProperty(FAIL_CLOSED_PROP);
    Path dir = Files.createTempDirectory("l14-case2-");
    try (Database db = new Database(dir.resolve("test.sqlite").toString())) {
      StageCombatState room = newRoom(db);
      Session session = newSession(1002, "l14_zero_tester");
      anchorPlayer(room, session, new float[] {100f, 0f, 100f});
      // Even if a prior valid coordinate was cached, explicit (0,0,0) poisoning must fail-closed
      room.roster.recordValidPosition(NPC_SERIAL, new float[] {250f, 0f, 100f});
      session.lootPosition(NPC_SERIAL, new float[] {0f, 0f, 0f});

      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      boolean allowedDefault =
          StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0);
      check(!allowedDefault, "case2: (0,0,0) target rejected when enforceReports=false");

      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
      boolean allowedEnforced =
          StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0);
      check(!allowedEnforced, "case2: (0,0,0) target rejected when enforceReports=true");
      check(hasObservation(db, Signal.Kind.GEOMETRY), "case2: GEOMETRY observation recorded for (0,0,0)");
    } finally {
      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      deleteTree(dir);
    }
  }

  /** 用例 3：缺失/NaN 坐标 fail-closed 与 StageMonsterRoster 非零快照回退及退场清理。 */
  private static void verifyCase3MissingAndNanCoordsAndSnapshotFallback() throws Exception {
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.clearProperty(FAIL_CLOSED_PROP);
    Path dir = Files.createTempDirectory("l14-case3-");
    try (Database db = new Database(dir.resolve("test.sqlite").toString())) {
      StageCombatState room = newRoom(db);
      Session session = newSession(1003, "l14_missing_tester");

      // Null origin -> false
      session.lootPosition(NPC_SERIAL, new float[] {300f, 0f, 100f});
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0),
          "case3: null origin rejected fail-closed");

      // (0,0,0) origin -> false
      session.scenePosition(new float[] {0f, 0f, 0f});
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0),
          "case3: (0,0,0) origin rejected fail-closed");

      // Valid origin, NaN target -> false
      anchorPlayer(room, session, new float[] {100f, 0f, 100f});
      session.lootPosition(NPC_SERIAL, new float[] {Float.NaN, 0f, 100f});
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0),
          "case3: NaN target rejected fail-closed");

      // Valid origin, missing target (null) and no snapshot -> false
      int freshNpc = 9002;
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, freshNpc, 500.0),
          "case3: missing target without snapshot rejected fail-closed");

      // Record valid in-range snapshot -> missing lootPosition falls back to snapshot and passes
      room.roster.recordValidPosition(freshNpc, new float[] {500f, 0f, 100f});
      check(
          StageProjectileContact.projectileContactAllowed(room, session, true, freshNpc, 500.0),
          "case3: missing target with in-range snapshot allowed");

      // Out-of-range snapshot -> rejected
      int farNpc = 9003;
      room.roster.recordValidPosition(farNpc, new float[] {6500f, 0f, 100f});
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, farNpc, 500.0),
          "case3: missing target with out-of-range snapshot rejected");

      // markVisualCleanup removes snapshot -> subsequent missing target fails closed
      room.roster.markVisualCleanup(new int[] {freshNpc});
      check(room.roster.lastValidPosition(freshNpc) == null, "case3: markVisualCleanup clears snapshot");
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, freshNpc, 500.0),
          "case3: cleaned-up target without lootPosition rejected fail-closed");
    } finally {
      deleteTree(dir);
    }
  }

  /** 用例 4：物理世界穿墙遮挡拦截与无遮挡放行。 */
  private static void verifyCase4PhysicsWallOcclusionAndClearLos() throws Exception {
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.clearProperty(FAIL_CLOSED_PROP);
    Path dir = Files.createTempDirectory("l14-case4-");
    try (Database db = new Database(dir.resolve("test.sqlite").toString())) {
      StageCombatState room = newRoom(db);
      // Place a solid wall between (100,0,100) and (500,0,100) at x in [280, 320], z in [0, 200]
      var wall = new SweptColliderCCD.Box(1, new Vec(280, -10, 0), new Vec(320, 100, 200));
      setPhysics(room, new ServerPhysicsWorld(true, List.of(wall), List.of(), false, e -> {}));

      Session session = newSession(1004, "l14_los_tester");
      anchorPlayer(room, session, new float[] {100f, 0f, 100f});
      session.lootPosition(NPC_SERIAL, new float[] {500f, 0f, 100f});

      long tamperBefore = room.rejectedTamperCount(NPC_SERIAL);
      boolean throughWall =
          StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0);
      check(!throughWall, "case4: through-wall hit rejected by room.physics.blocked");
      check(
          room.rejectedTamperCount(NPC_SERIAL) == tamperBefore + 1L,
          "case4: rejectedTamperCount incremented on LOS block");
      check(hasObservation(db, Signal.Kind.GEOMETRY), "case4: GEOMETRY observation recorded on LOS block");

      // Unblocked target at (100,0,400) -> allowed (use distinct serial to avoid 500-unit NPC teleport)
      int unblockedNpc = 9004;
      room.monsterHp(unblockedNpc, 10_000.0);
      session.lootPosition(unblockedNpc, new float[] {100f, 0f, 400f});
      check(
          StageProjectileContact.projectileContactAllowed(room, session, true, unblockedNpc, 500.0),
          "case4: unblocked target (100,0,400) allowed");

      // Remove wall -> (500,0,100) now allowed
      setPhysics(room, new ServerPhysicsWorld(true, List.of(), List.of(), false, e -> {}));
      session.lootPosition(NPC_SERIAL, new float[] {500f, 0f, 100f});
      check(
          StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0),
          "case4: removing wall allows (500,0,100)");
    } finally {
      deleteTree(dir);
    }
  }

  /** 用例 5：合法射程无遮挡命中回归。 */
  private static void verifyCase5ValidInRangeRegression() throws Exception {
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.clearProperty(FAIL_CLOSED_PROP);
    Path dir = Files.createTempDirectory("l14-case5-");
    try (Database db = new Database(dir.resolve("test.sqlite").toString())) {
      StageCombatState room = newRoom(db);
      Session session = newSession(1005, "l14_valid_tester");
      anchorPlayer(room, session, new float[] {100f, 0f, 100f});
      session.lootPosition(NPC_SERIAL, new float[] {500f, 0f, 100f});
      check(
          StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0),
          "case5: valid 400-unit hit allowed");
      // Verify valid position was cached in room.roster
      float[] cached = room.roster.lastValidPosition(NPC_SERIAL);
      check(cached != null && cached[0] == 500f && cached[2] == 100f, "case5: valid position cached in roster");
    } finally {
      deleteTree(dir);
    }
  }

  /** 补充用例 6：RegisteredProjectileCatalog 动态射程上限（含 4000 钳位）与运维回滚开关。 */
  private static void verifyCase6CatalogDynamicRangeAndRollbackSwitch() throws Exception {
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.clearProperty(FAIL_CLOSED_PROP);
    Path dir = Files.createTempDirectory("l14-case6-");
    try (Database db = new Database(dir.resolve("test.sqlite").toString())) {
      Path projDir = Files.createDirectories(dir.resolve("Common/Database/Projectile"));
      Files.writeString(
          dir.resolve("Common/Database/ProjectileList.xml"),
          "<allm><ProjectileList type='array'>"
              + "<item type='resource' value='/Database/Projectile/TestRange.xml'/>"
              + "</ProjectileList></allm>");
      Files.writeString(
          projDir.resolve("TestRange.xml"),
          "<allm>"
              + "<item type='Test::Projectile'><Id value='LongShot'/><SkillIds value='SkillLong'/>"
              + "<AttackPowerRate value='150'/><MaxDistance value='3000'/></item>"
              + "<item type='Test::Projectile'><Id value='OverCap'/><SkillIds value='SkillOverCap'/>"
              + "<AttackPowerRate value='150'/><MaxDistance value='99999'/></item>"
              + "</allm>");

      StageCombatState room = newRoom(db);
      room.combatResources = dir;
      Session session = newSession(1006, "l14_catalog_tester");
      anchorPlayer(room, session, new float[] {100f, 0f, 100f});
      // Distance = 2500: exceeds conservative default (1500+360=1860), within SkillLong (3000+360=3360)
      session.lootPosition(NPC_SERIAL, new float[] {2600f, 0f, 100f});
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0, null),
          "case6: 2500-unit hit rejected under conservative default range");
      check(
          StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0, "SkillLong"),
          "case6: 2500-unit hit allowed under SkillLong catalog range 3000");

      // Distance = 5000: even SkillOverCap (99999) is clamped to MAX_PROJECTILE_RANGE (4000+360=4360)
      int overCapNpc = 9005;
      room.monsterHp(overCapNpc, 10_000.0);
      session.lootPosition(overCapNpc, new float[] {5100f, 0f, 100f});
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, overCapNpc, 500.0, "SkillOverCap"),
          "case6: SkillOverCap clamped to <= 4000 rejects 5000-unit hit");

      // Emergency ops rollback switch: -Djfzr.l14.projectileRangeFailClosed=false restores observe-only
      System.setProperty(FAIL_CLOSED_PROP, "false");
      check(
          StageProjectileContact.projectileContactAllowed(room, session, true, overCapNpc, 500.0, null),
          "case6: rollback switch jfzr.l14.projectileRangeFailClosed=false restores observe-only");
    } finally {
      System.clearProperty(FAIL_CLOSED_PROP);
      deleteTree(dir);
    }
  }

  /**
   * 用例 7：反旁路组合攻击回归。验证 enforceReports=false 下伪造/瞬移 0xA8B2 无法污染会话坐标，
   * 且紧随其后的 0xA6B8 命中被射程、近战距离、LOS 遮挡与飞行时间校验准确拒绝并下发 0xE776 纠偏。
   */
  private static void verifyCase7AntiBypassPositionSyncAndProjectileAttack() throws Exception {
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.clearProperty(FAIL_CLOSED_PROP);
    check(!FairPlayReportBridge.enforceReportsEnabled(), "case7: enforceReports defaults to false");

    Path dir = Files.createTempDirectory("l14-case7-");
    try (Database db = new Database(dir.resolve("test.sqlite").toString())) {
      Path projDir = Files.createDirectories(dir.resolve("Common/Database/Projectile"));
      Files.writeString(
          dir.resolve("Common/Database/ProjectileList.xml"),
          "<allm><ProjectileList type='array'>"
              + "<item type='resource' value='/Database/Projectile/Case7Flight.xml'/>"
              + "</ProjectileList></allm>");
      Files.writeString(
          projDir.resolve("Case7Flight.xml"),
          "<allm>"
              + "<item type='Test::Projectile'><Id value='Case7Move'/><SkillIds value='CASE7_FLIGHT'/>"
              + "<AttackPowerRate value='150'/><Speed value='1000'/><LifeTime value='3.5'/>"
              + "<PierceCount value='4'/><MaxRange value='2500'/></item>"
              + "</allm>");
      Path resRoot = createSyntheticFormulaRoot(dir);
      StageCombatState room = newRoom(db);
      room.combatResources = resRoot;
      room.damageEngine = new DamageFormulaEngine(org.jfzr.combat.FormulaTables.load(resRoot));

      Session session = newSession(1007, "l14_antibypass_tester");
      session.actorStatusValues(Map.of("AttackPower", 1000.0));
      FairPlayReportBridge.clear(session);
      long t0 = System.nanoTime();

      // 1. Legitimate baseline 0xA8B2 + geometry anchor at (100, 0, 100)
      Packet baselinePkt =
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, 100f, 0f, 100f, 1000));
      P12CombatReports.handle(db, session, baselinePkt, null, null);
      anchorPlayer(room, session, new float[] {100f, 0f, 100f}, t0);
      check(session.scenePosition()[0] == 100f, "case7: baseline scenePosition is 100");

      // 2. Spoofed wrong serial, NaN, Infinity, out-of-bounds, and teleport 0xA8B2 under enforceReports=false
      Packet wrongSerialPkt =
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL + 99, 6490f, 0f, 100f, 1050));
      P12CombatReports.handle(db, session, wrongSerialPkt, null, null);
      check(session.scenePosition()[0] == 100f, "case7: wrong-serial 0xA8B2 does not pollute scenePosition");

      Packet nanPkt =
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, Float.NaN, 0f, 100f, 1060));
      P12CombatReports.handle(db, session, nanPkt, null, null);
      check(session.scenePosition()[0] == 100f, "case7: NaN 0xA8B2 does not pollute scenePosition");
      check(hasObservation(db, Signal.Kind.GEOMETRY), "case7: NaN 0xA8B2 records GEOMETRY violation");

      Packet infPkt =
          new Packet(
              P12CombatReports.OP_POSITION_SYNC,
              positionSyncBody(PLAYER_SERIAL, Float.POSITIVE_INFINITY, 0f, 100f, 1070));
      P12CombatReports.handle(db, session, infPkt, null, null);
      check(session.scenePosition()[0] == 100f, "case7: Infinity 0xA8B2 does not pollute scenePosition");

      Packet oobPkt =
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, 200_000f, 0f, 100f, 1080));
      P12CombatReports.handle(db, session, oobPkt, null, null);
      check(session.scenePosition()[0] == 100f, "case7: out-of-bounds 0xA8B2 does not pollute scenePosition");

      // 3. Teleport 0xA8B2 next to far monster (6500, 0, 100), then send 0xA6B8 -> range check rejects
      Packet teleportFar =
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, 6480f, 0f, 100f, 1090));
      P12CombatReports.handle(db, session, teleportFar, null, null);
      room.geometry.observe(session, teleportFar, t0 + 50_000_000L);
      check(session.scenePosition()[0] == 100f, "case7: teleport 0xA8B2 does not overwrite scenePosition");

      var playerActor = new DamageFormulaEngine.Actor(1, true, "PLAYER", Map.of("AttackPower", 1000.0));
      var npcActor = new DamageFormulaEngine.Actor(1, false, "NORMAL", Map.of("Defense", 100.0));
      var npcStats = new NpcCombatStatsResolver.Stats(10_000L, npcActor);
      session.lootPosition(NPC_SERIAL, new float[] {6500f, 0f, 100f});
      List<Integer> opcodes = new ArrayList<>();
      boolean farApplied =
          StageProjectileContact.applyValidatedProjectileContact(
              room, session, (op, body) -> opcodes.add(op), NPC_SERIAL, PLAYER_SERIAL, true, NPC_SERIAL,
              npcStats, playerActor, npcActor, ThreadLocalRandom.current(), t0 + 60_000_000L);
      check(!farApplied, "case7: teleport + far 0xA6B8 rejected by authoritative range");
      check(opcodes.contains(OP_CHANGE_HP), "case7: corrective 0xE776 emitted on far rejection");
      check(room.monsterHp(NPC_SERIAL) == 10_000.0, "case7: far monster HP untouched");

      // 4. Teleport next to unregistered melee target at (1000, 0, 100) (within 1500 range, > 350 melee)
      int meleeNpc = 9101;
      room.monsterHp(meleeNpc, 10_000.0);
      session.lootPosition(meleeNpc, new float[] {1000f, 0f, 100f});
      Packet teleportMelee =
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, 980f, 0f, 100f, 1100));
      P12CombatReports.handle(db, session, teleportMelee, null, null);
      room.geometry.observe(session, teleportMelee, t0 + 70_000_000L);
      opcodes.clear();
      boolean meleeApplied =
          StageProjectileContact.applyValidatedProjectileContact(
              room, session, (op, body) -> opcodes.add(op), meleeNpc, PLAYER_SERIAL, true, meleeNpc,
              npcStats, playerActor, npcActor, ThreadLocalRandom.current(), t0 + 80_000_000L);
      check(!meleeApplied, "case7: teleport + unregistered melee 0xA6B8 rejected by verifyProjectileAuthority");
      check(opcodes.contains(OP_CHANGE_HP), "case7: corrective 0xE776 emitted on melee rejection");
      check(room.monsterHp(meleeNpc) == 10_000.0, "case7: melee monster HP untouched");

      // 5. Teleport past wall next to occluded target (500, 0, 100) -> LOS check rejects
      var wall = new SweptColliderCCD.Box(1, new Vec(280, -10, 0), new Vec(320, 100, 200));
      setPhysics(room, new ServerPhysicsWorld(true, List.of(wall), List.of(), false, e -> {}));
      int wallNpc = 9102;
      room.monsterHp(wallNpc, 10_000.0);
      session.lootPosition(wallNpc, new float[] {500f, 0f, 100f});
      Packet teleportWall =
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, 480f, 0f, 100f, 1110));
      P12CombatReports.handle(db, session, teleportWall, null, null);
      room.geometry.observe(session, teleportWall, t0 + 90_000_000L);
      opcodes.clear();
      boolean wallApplied =
          StageProjectileContact.applyValidatedProjectileContact(
              room, session, (op, body) -> opcodes.add(op), wallNpc, PLAYER_SERIAL, true, wallNpc,
              npcStats, playerActor, npcActor, ThreadLocalRandom.current(), t0 + 100_000_000L);
      check(!wallApplied, "case7: teleport + wall-occluded 0xA6B8 rejected by LOS");
      check(opcodes.contains(OP_CHANGE_HP), "case7: corrective 0xE776 emitted on LOS rejection");
      check(room.monsterHp(wallNpc) == 10_000.0, "case7: occluded monster HP untouched");

      // 6. Remove wall, test flight-time anti-bypass for moving projectile
      setPhysics(room, new ServerPhysicsWorld(true, List.of(), List.of(), false, e -> {}));
      int nearNpc = 9103;
      int farFlightNpc = 9104;
      room.monsterHp(nearNpc, 10_000.0);
      room.monsterHp(farFlightNpc, 10_000.0);
      session.lootPosition(nearNpc, new float[] {150f, 0f, 100f});
      session.lootPosition(farFlightNpc, new float[] {1650f, 0f, 100f});
      List<SkillCast.Contact> contacts =
          List.of(
              new SkillCast.Contact(1.5, "", "", "CASE7_FLIGHT", 701L, 0),
              new SkillCast.Contact(1.5, "", "", "CASE7_FLIGHT", 701L, 1));
      setField(room.casts, "contacts", contacts);
      setField(room.casts, "next", 0);
      setField(room.casts, "until", t0 + 10_000_000_000L);
      setField(room.casts, "pulse", 0L);
      setField(room.casts, "nextEligible", 0L);

      opcodes.clear();
      boolean firstFlightHit =
          StageProjectileContact.applyValidatedProjectileContact(
              room, session, (op, body) -> opcodes.add(op), nearNpc, PLAYER_SERIAL, true, nearNpc,
              npcStats, playerActor, npcActor, ThreadLocalRandom.current(), t0 + 110_000_000L);
      check(firstFlightHit && room.monsterHp(nearNpc) < 10_000.0, "case7: first near flight hit accepted");

      Packet teleportFlight =
          new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, 1600f, 0f, 100f, 1120));
      P12CombatReports.handle(db, session, teleportFlight, null, null);
      room.geometry.observe(session, teleportFlight, t0 + 120_000_000L);
      opcodes.clear();
      boolean earlyFlightHit =
          StageProjectileContact.applyValidatedProjectileContact(
              room, session, (op, body) -> opcodes.add(op), farFlightNpc, PLAYER_SERIAL, true, farFlightNpc,
              npcStats, playerActor, npcActor, ThreadLocalRandom.current(), t0 + 200_000_000L);
      check(!earlyFlightHit, "case7: teleport + early far flight hit rejected by authoritative flight time");
      check(opcodes.contains(OP_CHANGE_HP), "case7: corrective 0xE776 emitted on early flight rejection");
      check(room.monsterHp(farFlightNpc) == 10_000.0, "case7: far flight monster HP untouched");
    } finally {
      deleteTree(dir);
    }
  }

  /** 用例 8：复现 R2-PROBE-02，6500 单位外怪物被 lootPosition 拉至 (120,0,100) 后在 enforceReports=false/true 下均被 100% 拦截。 */
  private static void verifyCase8Probe02MonsterLootPositionPollutionBlocked() throws Exception {
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.clearProperty(FAIL_CLOSED_PROP);
    Path dir = Files.createTempDirectory("l14-case8-probe02-");
    try (Database db = new Database(dir.resolve("test.sqlite").toString())) {
      Path resRoot = createSyntheticFormulaRoot(dir);
      var playerActor = new DamageFormulaEngine.Actor(1, true, "PLAYER", Map.of("AttackPower", 1000.0));
      var npcActor = new DamageFormulaEngine.Actor(1, false, "NORMAL", Map.of("Defense", 100.0));
      var npcStats = new NpcCombatStatsResolver.Stats(10_000L, npcActor);

      for (boolean enforce : new boolean[] {false, true}) {
        if (enforce) {
          System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
        } else {
          System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
        }
        StageCombatState room = newRoom(db);
        room.damageEngine = new DamageFormulaEngine(org.jfzr.combat.FormulaTables.load(resRoot));
        Session session = newSession(1008 + (enforce ? 1 : 0), "l14_probe02_" + enforce);
        long t0 = System.nanoTime();
        anchorPlayer(room, session, new float[] {100f, 0f, 100f}, t0);

        // Monster spawned at (6500, 0, 100)
        room.roster.recordValidPosition(NPC_SERIAL, new float[] {6500f, 0f, 100f});
        session.lootPosition(NPC_SERIAL, new float[] {6500f, 0f, 100f});
        boolean beforePollution =
            StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0, null, t0);
        check(!beforePollution, "case8(enforce=" + enforce + "): beforePollutionAllowed=false");

        // Cheat overwrites lootPosition to (120, 0, 100) right next to player
        session.lootPosition(NPC_SERIAL, new float[] {120f, 0f, 100f});
        boolean afterPollution =
            StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0, null, t0);
        check(!afterPollution, "case8(enforce=" + enforce + "): afterPollutionAllowed=false");

        // Even rollback switch projectileRangeFailClosed=false must not bypass monster teleport pollution
        System.setProperty(FAIL_CLOSED_PROP, "false");
        boolean afterRollbackSwitch =
            StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0, null, t0);
        System.clearProperty(FAIL_CLOSED_PROP);
        check(!afterRollbackSwitch, "case8(enforce=" + enforce + "): teleport pollution blocked even with rollback switch");

        List<Integer> opcodes = new ArrayList<>();
        boolean applied =
            StageProjectileContact.applyValidatedProjectileContact(
                room, session, (op, body) -> opcodes.add(op), NPC_SERIAL, PLAYER_SERIAL, true, NPC_SERIAL,
                npcStats, playerActor, npcActor, ThreadLocalRandom.current(), t0 + 10_000_000L);
        check(!applied, "case8(enforce=" + enforce + "): applyValidatedProjectileContact blocks polluted melee/projectile");
        check(opcodes.contains(OP_CHANGE_HP), "case8(enforce=" + enforce + "): corrective 0xE776 emitted");
        check(room.monsterHp(NPC_SERIAL) == 10_000.0, "case8(enforce=" + enforce + "): monster HP untouched");

        float[] preserved = room.roster.lastValidPosition(NPC_SERIAL);
        check(
            preserved != null && preserved[0] == 6500f && preserved[1] == 0f && preserved[2] == 100f,
            "case8(enforce=" + enforce + "): lastValidPosition remains (6500,0,100)");
      }
      check(hasObservation(db, Signal.Kind.GEOMETRY), "case8: GEOMETRY observation recorded for monster teleport");
    } finally {
      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      System.clearProperty(FAIL_CLOSED_PROP);
      deleteTree(dir);
    }
  }

  /** 用例 9：scenePosition 伪造防御、站桩超过 2 秒复用同代次合法几何原点、以及冷启动违规 fail-closed。 */
  private static void verifyCase9ScenePositionSpoofAndStationaryOriginReuse() throws Exception {
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.clearProperty(FAIL_CLOSED_PROP);
    Path dir = Files.createTempDirectory("l14-case9-origin-");
    try (Database db = new Database(dir.resolve("test.sqlite").toString())) {
      StageCombatState room = newRoom(db);
      Session session = newSession(1010, "l14_origin_tester");
      FairPlayReportBridge.clear(session);
      long t0 = System.nanoTime();
      anchorPlayer(room, session, new float[] {100f, 0f, 100f}, t0);

      int farNpc = 9201;
      int nearNpc = 9202;
      room.monsterHp(farNpc, 10_000.0);
      room.monsterHp(nearNpc, 10_000.0);
      session.lootPosition(farNpc, new float[] {6500f, 0f, 100f});
      session.lootPosition(nearNpc, new float[] {350f, 0f, 100f});

      // Establish cached accepted origin in ledger at t0
      check(
          StageProjectileContact.projectileContactAllowed(room, session, true, nearNpc, 500.0, null, t0),
          "case9: initial hit at (100,0,100) to nearNpc (350,0,100) allowed");

      // Direct spoof of session.scenePosition to (6450,0,100) under enforceReports=false
      session.scenePosition(new float[] {6450f, 0f, 100f});
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, farNpc, 500.0, null, t0 + 100_000_000L),
          "case9: spoofed scenePosition (6450,0,100) ignored; farNpc rejected");

      // Stationary player after > 2 seconds (beyond POSITION_MAX_AGE_NANOS = 2s)
      long tAfter3s = t0 + 3_500_000_000L;
      check(
          room.geometry.latestAcceptedPosition(tAfter3s, 2_000_000_000L) == null,
          "case9: geometry.latestAcceptedPosition expired after 3.5s");
      check(
          StageProjectileContact.projectileContactAllowed(room, session, true, nearNpc, 500.0, null, tAfter3s),
          "case9: stationary player >2s reuses same-generation accepted origin for nearNpc");
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, farNpc, 500.0, null, tAfter3s),
          "case9: stationary player >2s still rejects farNpc despite spoofed scenePosition");

      // Cold start without geometry: valid scenePosition allowed when no movement violation, blocked after violation
      StageCombatState coldRoom = newRoom(db);
      Session coldSession = newSession(1011, "l14_cold_tester");
      FairPlayReportBridge.clear(coldSession);
      coldSession.scenePosition(new float[] {100f, 0f, 100f});
      coldSession.lootPosition(nearNpc, new float[] {300f, 0f, 100f});
      check(
          StageProjectileContact.projectileContactAllowed(coldRoom, coldSession, true, nearNpc, 500.0, null, t0),
          "case9: cold start with clean finite scenePosition allowed");
      FairPlayReportBridge.recordUnauthorizedRebirth(db, coldSession, new float[] {6450f, 0f, 100f});
      check(
          !StageProjectileContact.projectileContactAllowed(coldRoom, coldSession, true, nearNpc, 500.0, null, t0 + 1L),
          "case9: cold start with DISCONTINUITY signal fails closed");
    } finally {
      deleteTree(dir);
    }
  }

  /** 用例 10：合法 NPC 连续小步移动更新、总漂移超 1200 拦截、以及切场 entryGeneration 递增自动清空旧锚点。 */
  private static void verifyCase10LegitimateNpcMovementDriftCapAndGenerationReset() throws Exception {
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.clearProperty(FAIL_CLOSED_PROP);
    Path dir = Files.createTempDirectory("l14-case10-move-");
    try (Database db = new Database(dir.resolve("test.sqlite").toString())) {
      StageCombatState room = newRoom(db);
      Session session = newSession(1012, "l14_move_tester");
      long t0 = System.nanoTime();
      anchorPlayer(room, session, new float[] {100f, 0f, 100f}, t0);

      int mob = 9301;
      room.monsterHp(mob, 10_000.0);
      room.roster.recordValidPosition(mob, new float[] {200f, 0f, 100f});

      // 4 legitimate steps of 300 units each -> total drift = 1200 (exact upper bound, all allowed)
      for (int step = 1; step <= 4; step++) {
        float x = 200f + step * 300f;
        session.lootPosition(mob, new float[] {x, 0f, 100f});
        check(
            StageProjectileContact.projectileContactAllowed(room, session, true, mob, 500.0, null, t0),
            "case10: legitimate NPC step " + step + " to x=" + x + " allowed");
        float[] cached = room.roster.lastValidPosition(mob);
        check(cached != null && cached[0] == x, "case10: lastValidPosition updated to x=" + x);
      }

      // 5th step of 100 units -> total drift = 1300 > 1200 -> rejected without overwriting lastValidPosition
      session.lootPosition(mob, new float[] {1500f, 0f, 100f});
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, mob, 500.0, null, t0),
          "case10: drift 1300 > 1200 rejected");
      float[] afterDrift = room.roster.lastValidPosition(mob);
      check(afterDrift != null && afterDrift[0] == 1400f, "case10: lastValidPosition stays at 1400 after drift reject");

      // Increment sector entryGeneration -> old anchors and lastValidPositions auto-cleared
      room.sectors.entryGeneration++;
      check(room.roster.lastValidPosition(mob) == null, "case10: entryGeneration increment clears lastValidPosition");
      check(room.roster.spawnAnchor(mob) == null, "case10: entryGeneration increment clears spawnAnchor");

      // After sector transition, same serial can cleanly spawn at a new location
      session.lootPosition(mob, new float[] {500f, 0f, 100f});
      check(
          StageProjectileContact.projectileContactAllowed(room, session, true, mob, 500.0, null, t0),
          "case10: reused serial in new sector generation anchors cleanly");

      // SDB lazy anchor seeding for 0xF704 base monsters (no prior recordValidPosition call)
      try (var conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE IF NOT EXISTS StageInfo (row_id INTEGER PRIMARY KEY, Id TEXT)");
        stmt.execute(
            "CREATE TABLE IF NOT EXISTS Sector (row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)");
        stmt.execute(
            "CREATE TABLE IF NOT EXISTS PopInfo (_ordinal INTEGER, _parent_table TEXT, _parent_type TEXT, _parent_row_id TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
        stmt.execute("INSERT INTO StageInfo(row_id, Id) VALUES (1, 'TEST_STAGE')");
        stmt.execute(
            "INSERT INTO Sector(row_id, _parent_table, _parent_row_id, Id) VALUES (10, 'StageInfo', '1', 'SEC_01')");
        stmt.execute(
            "INSERT INTO PopInfo(_ordinal, _parent_table, _parent_type, _parent_row_id, NpcId, Position, Direction, LocationId, TeamId) "
                + "VALUES (0, 'Sector', 'Apple::Sdb::Sector', '10', 'BASE_MOB', '(6500, 100)', '(1, 0, 0)', '', '')");
      }
      int baseMob = 9302;
      session.currentStage("TEST_STAGE");
      session.combatSector("SEC_01");
      room.monsterHp(baseMob, 10_000.0);
      room.roster.registryIndex.put(baseMob, 0);
      // Cheat pollutes lootPosition BEFORE first hit (no recordValidPosition was ever called)
      session.lootPosition(baseMob, new float[] {120f, 0f, 100f});
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, baseMob, 500.0, null, t0),
          "case10: 0xF704 base monster lazily seeded from SDB blocks pre-first-hit pull to (120,0,100)");
      float[] seeded = room.roster.spawnAnchor(baseMob);
      check(
          seeded != null && seeded[0] == 6500f && seeded[2] == 100f,
          "case10: SDB lazy seed anchored base monster at (6500,0,100)");
    } finally {
      deleteTree(dir);
    }
  }

  private static void setField(Object target, String name, Object value) throws Exception {
    Field f = target.getClass().getDeclaredField(name);
    f.setAccessible(true);
    f.set(target, value);
  }

  private static Path createSyntheticFormulaRoot(Path base) throws Exception {
    Path formulaDir = Files.createDirectories(base.resolve("Common/Script/Formula"));
    Path stageDir = Files.createDirectories(base.resolve("Common/Database/Stage"));
    Path minimal = Files.isDirectory(Path.of("resource-minimal/Common/Script/Formula"))
        ? Path.of("resource-minimal/Common/Script/Formula")
        : Path.of("../resource-minimal/Common/Script/Formula");
    if (Files.isRegularFile(minimal.resolve("NpcStatus.lua"))
        && Files.isRegularFile(minimal.resolve("RequiredValueTable.lua"))) {
      Files.copy(minimal.resolve("NpcStatus.lua"), formulaDir.resolve("NpcStatus.lua"));
      Files.copy(minimal.resolve("RequiredValueTable.lua"), formulaDir.resolve("RequiredValueTable.lua"));
    } else {
      Files.writeString(
          formulaDir.resolve("NpcStatus.lua"),
          "NpcStatus[\"MaxHp\"][1].Basis = 1000;\n",
          java.nio.charset.StandardCharsets.ISO_8859_1);
      Files.writeString(
          formulaDir.resolve("RequiredValueTable.lua"),
          "RequiredArmorList[1] = 100;\nArmor_BaseProbability = 0.05;\nArmor_DeltaPerValueDiff = 0.05;\n"
              + "Armor_Min = 0.0;\nArmor_Max = 0.8;\n"
              + "RequiredCriticalRatingList[1] = 100;\nCriticalRating_BaseProbability = 0.05;\n"
              + "CriticalRating_DeltaPerValueDiff = 0.05;\nCriticalRating_Min = 0.0;\nCriticalRating_Max = 1.0;\n"
              + "RequiredEvadeCriticalRatingList[1] = 100;\nEvadeCriticalRating_BaseProbability = 0.05;\n"
              + "EvadeCriticalRating_DeltaPerValueDiff = 0.05;\nEvadeCriticalRating_Min = 0.0;\n"
              + "EvadeCriticalRating_Max = 1.0;\n",
          java.nio.charset.StandardCharsets.ISO_8859_1);
    }
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings>"
            + "<item><Id value=\"NORMAL\"/><StatusIncreaseRate/></item>"
            + "</StageDifficultySettings></Root>\n",
        java.nio.charset.StandardCharsets.UTF_8);
    return base;
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
