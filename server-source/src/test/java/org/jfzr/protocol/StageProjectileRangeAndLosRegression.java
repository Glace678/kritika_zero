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
import org.jfzr.physics.StaticObstacleCatalog;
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
    String prevPhysics = System.getProperty("jfzr.p9.physics");
    String prevCatalog = System.getProperty(StaticObstacleCatalog.CATALOG_PROP);
    String prevWaterNav = System.getProperty("jfzr.p9.waterNav");
    try {
      verifyCase1DefaultOutOfRangeAndCorrectiveHp();
      verifyCase2ZeroCoordBypassBlocked();
      verifyCase3MissingAndNanCoordsAndSnapshotFallback();
      verifyCase4PhysicsWallOcclusionAndClearLos();
      verifyCase5ValidInRangeRegression();
      verifyCase6CatalogDynamicRangeAndRollbackSwitch();
      verifyCase7AntiBypassPositionSyncAndProjectileAttack();
      verifyCase8StaticObstacleCatalogAndSectorRefresh();
      System.out.println("ALL StageProjectileRangeAndLosRegression CHECKS PASSED");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      restoreProperty(FAIL_CLOSED_PROP, prevFailClosed);
      restoreProperty("jfzr.p9.physics", prevPhysics);
      restoreProperty(StaticObstacleCatalog.CATALOG_PROP, prevCatalog);
      restoreProperty("jfzr.p9.waterNav", prevWaterNav);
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

      // Unblocked target at (100,0,400) -> allowed
      session.lootPosition(NPC_SERIAL, new float[] {100f, 0f, 400f});
      check(
          StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0),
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
      session.lootPosition(NPC_SERIAL, new float[] {5100f, 0f, 100f});
      check(
          !StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0, "SkillOverCap"),
          "case6: SkillOverCap clamped to <= 4000 rejects 5000-unit hit");

      // Emergency ops rollback switch: -Djfzr.l14.projectileRangeFailClosed=false restores observe-only
      System.setProperty(FAIL_CLOSED_PROP, "false");
      check(
          StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0, null),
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

  /**
   * 用例 8：无反射生产链路验证。覆盖 -Djfzr.p9.obstacleCatalog 自动激活物理世界、
   * bindCombat / setCurrentSector 按 StagePreloadCache 地图名刷新静态墙体（含 BVH >= 16）、
   * -Djfzr.p9.physics=false 紧急回滚、损坏/缺失目录快速失败及跨房间状态隔离。
   */
  private static void verifyCase8StaticObstacleCatalogAndSectorRefresh() throws Exception {
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.clearProperty(FAIL_CLOSED_PROP);
    System.clearProperty("jfzr.p9.physics");
    System.clearProperty("jfzr.p9.waterNav");

    Path dir = Files.createTempDirectory("l14-case8-");
    try {
      Path catalogFile = writeTestObstacleCatalog(dir);
      Path resRoot = createSyntheticFormulaRoot(dir);
      System.setProperty(StaticObstacleCatalog.CATALOG_PROP, catalogFile.toString());

      try (Database db = new Database(dir.resolve("sector-los.sqlite").toString())) {
        seedStageSectors(db);
        // (a) Auto-enable with only -Djfzr.p9.obstacleCatalog set (no reflection, no jfzr.p9.physics)
        StageCombatState room = new StageCombatState();
        check(room.physics().enabled(), "case8: obstacleCatalog auto-enables room.physics");

        Session session = newSession(1008, "l14_prod_los_tester");
        session.currentStage("StageLosTest");
        session.combatSector("Sector01");
        session.dungeonRunId("run-los-01");
        room.bindCombat(db, resRoot, session, 1, 1, "NORMAL");
        room.monsterHp(NPC_SERIAL, 10_000.0);

        // (b) Sector01 -> WallMap blocks (100,0,100) -> (500,0,100)
        anchorPlayer(room, session, new float[] {100f, 0f, 100f});
        session.lootPosition(NPC_SERIAL, new float[] {500f, 0f, 100f});
        long tamperBefore = room.rejectedTamperCount(NPC_SERIAL);
        boolean wallBlocked =
            StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0);
        check(!wallBlocked, "case8: Sector01 WallMap blocks through-wall hit without reflection");
        check(
            room.rejectedTamperCount(NPC_SERIAL) == tamperBefore + 1L,
            "case8: rejectedTamperCount incremented on production LOS block");
        check(hasObservation(db, Signal.Kind.GEOMETRY), "case8: GEOMETRY observation recorded");

        // Unblocked angle in WallMap is allowed
        session.lootPosition(NPC_SERIAL, new float[] {100f, 0f, 400f});
        check(
            StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0),
            "case8: WallMap allows unblocked angle");

        // (c) Switch to Sector02 (OpenMap) -> wall cleared, (500,0,100) allowed
        room.setCurrentSector(session, "Sector02");
        anchorPlayer(room, session, new float[] {100f, 0f, 100f});
        session.lootPosition(NPC_SERIAL, new float[] {500f, 0f, 100f});
        check(
            StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0),
            "case8: Sector02 OpenMap refreshes to empty obstacles and allows hit");

        // Switch to Sector03 (BvhWallMap with 16 boxes -> BVH path) -> blocked again
        room.setCurrentSector(session, "Sector03");
        anchorPlayer(room, session, new float[] {100f, 0f, 100f});
        session.lootPosition(NPC_SERIAL, new float[] {500f, 0f, 100f});
        check(
            !StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0),
            "case8: Sector03 BvhWallMap (16 boxes) blocks through-wall hit");

        // Switch to Sector04 (UnlistedMap) & unknown Sector99 -> safe empty refresh
        room.setCurrentSector(session, "Sector04");
        anchorPlayer(room, session, new float[] {100f, 0f, 100f});
        session.lootPosition(NPC_SERIAL, new float[] {500f, 0f, 100f});
        check(
            StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0),
            "case8: Sector04 unlisted map refreshes to empty obstacles");

        room.setCurrentSector(session, "Sector99");
        anchorPlayer(room, session, new float[] {100f, 0f, 100f});
        session.lootPosition(NPC_SERIAL, new float[] {500f, 0f, 100f});
        check(
            StageProjectileContact.projectileContactAllowed(room, session, true, NPC_SERIAL, 500.0),
            "case8: unknown sector safely refreshes to empty obstacles");

        // (d) Emergency rollback: -Djfzr.p9.physics=false disables physics even with catalog set
        System.setProperty("jfzr.p9.physics", "false");
        StageCombatState disabledRoom = new StageCombatState();
        check(!disabledRoom.physics().enabled(), "case8: jfzr.p9.physics=false overrides catalog");
        Session disabledSession = newSession(1009, "l14_rollback_tester");
        disabledSession.currentStage("StageLosTest");
        disabledSession.combatSector("Sector01");
        disabledSession.dungeonRunId("run-los-rollback");
        disabledRoom.bindCombat(db, resRoot, disabledSession, 1, 1, "NORMAL");
        anchorPlayer(disabledRoom, disabledSession, new float[] {100f, 0f, 100f});
        disabledSession.lootPosition(NPC_SERIAL, new float[] {500f, 0f, 100f});
        check(
            !disabledRoom.physics().enabled()
                && StageProjectileContact.projectileContactAllowed(
                    disabledRoom, disabledSession, true, NPC_SERIAL, 500.0),
            "case8: rollback keeps physics disabled after bindCombat");
      }

      // (e) Cross-room isolation on shared catalog + fail-fast on invalid/missing catalog
      verifyCase8CatalogValidationAndIsolation(dir, catalogFile);
    } finally {
      System.clearProperty("jfzr.p9.physics");
      System.clearProperty(StaticObstacleCatalog.CATALOG_PROP);
      System.clearProperty("jfzr.p9.waterNav");
      deleteTree(dir);
    }
  }

  private static void verifyCase8CatalogValidationAndIsolation(Path dir, Path validCatalog)
      throws Exception {
    System.clearProperty("jfzr.p9.physics");
    System.setProperty(StaticObstacleCatalog.CATALOG_PROP, validCatalog.toString());
    ServerPhysicsWorld worldA = ServerPhysicsWorld.configuredForMap("BvhWallMap");
    ServerPhysicsWorld worldB = ServerPhysicsWorld.configuredForMap("BvhWallMap");
    worldA.observe(PLAYER_SERIAL, "BvhWallMap", new Vec(10, 0, 10), 1_000_000_000L);
    // worldB must have independent actor position history (first observe at (500,0,100) has no prior sweep across wall)
    var respB = worldB.observe(PLAYER_SERIAL, "BvhWallMap", new Vec(500, 0, 100), 1_000_000_000L);
    check(respB.hit() == -1 && respB.position().equals(new Vec(500, 0, 100)),
        "case8: rooms sharing BVH catalog keep independent actor positions");

    // Missing file -> fail-fast IllegalArgumentException
    System.setProperty(StaticObstacleCatalog.CATALOG_PROP, dir.resolve("missing.json").toString());
    checkThrowsIllegalArgument(
        ServerPhysicsWorld::configured, "case8: missing catalog fails fast");

    // Directory path -> fail-fast IllegalArgumentException
    System.setProperty(StaticObstacleCatalog.CATALOG_PROP, dir.toString());
    checkThrowsIllegalArgument(
        ServerPhysicsWorld::configured, "case8: directory catalog fails fast");

    // Inverted bounds (min > max) -> fail-fast IllegalArgumentException
    Path badBounds = dir.resolve("bad-bounds.json");
    Files.writeString(
        badBounds,
        "{\"maps\":{\"BadMap\":[{\"id\":1,\"min\":[320,0,0],\"max\":[280,10,10]}]}}");
    System.setProperty(StaticObstacleCatalog.CATALOG_PROP, badBounds.toString());
    checkThrowsIllegalArgument(
        ServerPhysicsWorld::configured, "case8: inverted bounds catalog fails fast");

    // Explicit jfzr.p9.physics=true without catalog -> graceful degradation to empty obstacles
    System.clearProperty(StaticObstacleCatalog.CATALOG_PROP);
    System.setProperty("jfzr.p9.physics", "true");
    ServerPhysicsWorld fallbackWorld = ServerPhysicsWorld.configuredForMap("WallMap");
    check(
        fallbackWorld.enabled() && !fallbackWorld.blocked(new Vec(100, 0, 100), new Vec(500, 0, 100)),
        "case8: physics=true without catalog degrades safely to empty obstacles");
  }

  private static void checkThrowsIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      System.out.println("PASS: " + label);
      return;
    }
    throw new AssertionError("FAILED (expected IllegalArgumentException): " + label);
  }

  private static Path writeTestObstacleCatalog(Path dir) throws Exception {
    StringBuilder bvhBoxes = new StringBuilder();
    bvhBoxes.append("{\"id\":201,\"min\":[280,-10,0],\"max\":[320,100,200]}");
    for (int i = 1; i < 16; i++) {
      int offset = 2000 + i * 50;
      bvhBoxes.append(",{\"id\":").append(201 + i)
          .append(",\"min\":[").append(offset).append(",0,").append(offset).append("]")
          .append(",\"max\":[").append(offset + 10).append(",10,").append(offset + 10).append("]}");
    }
    String json =
        "{\"version\":1,\"maps\":{"
            + "\"WallMap\":[{\"id\":101,\"min\":[280,-10,0],\"max\":[320,100,200]}],"
            + "\"OpenMap\":[],"
            + "\"BvhWallMap\":[" + bvhBoxes + "]"
            + "}}";
    Path file = dir.resolve("stage_obstacles.json");
    Files.writeString(file, json);
    return file;
  }

  private static void seedStageSectors(Database db) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      stmt.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,Id TEXT,SectorPath TEXT,"
              + "IsBossSector INTEGER,_parent_table TEXT,_parent_row_id INTEGER)");
      stmt.execute("INSERT INTO StageInfo VALUES(1,'StageLosTest')");
      stmt.execute("INSERT INTO Sector VALUES(1,'Sector01','Maps/WallMap.exportedmap',0,'StageInfo',1)");
      stmt.execute("INSERT INTO Sector VALUES(2,'Sector02','Maps/OpenMap.exportedmap',0,'StageInfo',1)");
      stmt.execute("INSERT INTO Sector VALUES(3,'Sector03','Maps/BvhWallMap.exportedmap',0,'StageInfo',1)");
      stmt.execute("INSERT INTO Sector VALUES(4,'Sector04','Maps/UnlistedMap.exportedmap',0,'StageInfo',1)");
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
