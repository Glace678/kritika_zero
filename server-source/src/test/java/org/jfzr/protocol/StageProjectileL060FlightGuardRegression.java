// 【模块职责】验证 L060_ProjectileFlightGuard 接入 StageProjectileContact 与 RegisteredProjectileCatalog 后的全链路拦截、抖动放行与纠偏契约。
// 【上游入口与下游输出】直接调用 StageProjectileContact、RegisteredProjectileCatalog 与 P12CombatReports，校验 0xA6B8 绑定、寿命、飞行时间与 0xE776 纠偏。
// 【线程模型与不变量】单线程离线构造隔离房间与临时资源目录，测试结束后清理状态与临时目录，不触碰生产存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L060 接线或容差参数后，先运行 build.py 再运行本回归与 BuffProjectileSpoofFuzzTest。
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
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.RegisteredProjectileCatalog;
import org.jfzr.combat.SkillCast;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.redteam.guards.L060_ProjectileFlightGuard;
import org.jfzr.session.Session;

public final class StageProjectileL060FlightGuardRegression {
  private static final int PLAYER_SERIAL = 1001;
  private static final int OPCODE_CHANGE_HP = 59254;
  private static final long ONE_MS_NANOS = 1_000_000L;
  private static final long ONE_SEC_NANOS = 1_000_000_000L;
  private static int passed;

  private StageProjectileL060FlightGuardRegression() {}

  public static void main(String[] args) throws Exception {
    Path scratch = Files.createTempDirectory("l060-flight-guard-wiring-");
    try {
      Path root = createResourceRoot(scratch);
      DamageFormulaEngine engine = new DamageFormulaEngine(FormulaTables.load(root));

      testUnregisteredMeleeTighteningAndJitteredCombo(root, engine);
      testActiveCastProjectileSerialBinding(root, engine);
      testCatalogLifetimeExpiryBlocksReplay(root, engine);
      testAbsoluteFlightTimeAndJitteredRangedPierce(root, engine);
      testConservativeSpecMergeInCatalog(root);
      testEmergencyAuthorityRollbackSwitch(root, engine);

      System.out.println("PASS StageProjectileL060FlightGuardRegression cases=" + passed);
    } finally {
      deleteRecursive(scratch);
    }
  }

  private static void testUnregisteredMeleeTighteningAndJitteredCombo(
      Path root, DamageFormulaEngine engine) {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);
    try {
      registerMonster(room, session, 2001, new float[] {220.0f, 0.0f, 0.0f});
      registerMonster(room, session, 2002, new float[] {230.0f, 0.0f, 0.0f});
      registerMonster(room, session, 2003, new float[] {240.0f, 0.0f, 0.0f});
      registerMonster(room, session, 2004, new float[] {250.0f, 0.0f, 0.0f});

      require(
          StageProjectileContact.MAX_UNREGISTERED_MELEE_HITS_PER_WINDOW == 1,
          "unregistered melee cap must be tightened to 1 per 100ms window");

      List<Integer> opcodes = new ArrayList<>();
      require(invokeHit(room, session, 2001, t0, 0, opcodes), "1st melee hit in window allowed");

      opcodes.clear();
      require(
          !invokeHit(room, session, 2002, t0 + 20 * ONE_MS_NANOS, 0, opcodes),
          "2nd melee hit in same 100ms window must be rejected");
      require(room.monsterHp(2002) == 10_000.0, "rejected 2nd melee target HP untouched");
      require(opcodes.contains(OPCODE_CHANGE_HP), "corrective 0xE776 emitted on 2nd melee reject");

      opcodes.clear();
      require(
          !invokeHit(room, session, 2003, t0 + 50 * ONE_MS_NANOS, 0, opcodes),
          "3rd melee hit in same 100ms window must be rejected");
      require(opcodes.contains(OPCODE_CHANGE_HP), "corrective 0xE776 emitted on 3rd melee reject");

      // 80ms~150ms jittered legitimate high-attack-speed basic attack combo across windows
      long t1 = t0 + 110 * ONE_MS_NANOS;
      long t2 = t1 + 125 * ONE_MS_NANOS;
      long t3 = t2 + 145 * ONE_MS_NANOS;
      require(invokeHit(room, session, 2002, t1, 0, opcodes), "jittered melee hit at +110ms allowed");
      require(invokeHit(room, session, 2003, t2, 0, opcodes), "jittered melee hit at +235ms allowed");
      require(invokeHit(room, session, 2004, t3, 0, opcodes), "jittered melee hit at +380ms allowed");
      passed++;
    } finally {
      P12CombatReports.clearState(session);
    }
  }

  private static void testActiveCastProjectileSerialBinding(
      Path root, DamageFormulaEngine engine) throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);
    try {
      registerMonster(room, session, 3001, new float[] {150.0f, 0.0f, 0.0f});
      registerMonster(room, session, 3002, new float[] {160.0f, 0.0f, 0.0f});
      registerMonster(room, session, 3003, new float[] {170.0f, 0.0f, 0.0f});
      installCastWindow(room.casts, "PIERCE_FOUR", 1001L, 6, t0);

      var activeProjectiles = P12CombatReports.stateOf(session).activeProjectiles;
      activeProjectiles.clear();
      activeProjectiles.add(7001);

      List<Integer> opcodes = new ArrayList<>();
      require(
          invokeHit(room, session, 3001, t0, 7001, opcodes),
          "bound active projectileSerial must pass");

      opcodes.clear();
      require(
          !invokeHit(room, session, 3002, t0 + 10 * ONE_MS_NANOS, 9999, opcodes),
          "unbound forged projectileSerial must be rejected");
      require(room.monsterHp(3002) == 10_000.0, "unbound serial target HP untouched");
      require(opcodes.contains(OPCODE_CHANGE_HP), "corrective 0xE776 emitted on unbound serial");

      require(
          invokeHit(room, session, 3003, t0 + 20 * ONE_MS_NANOS, 0, opcodes),
          "zero projectileSerial remains allowed for non-projectile active cast");

      for (int i = 1; i <= L060_ProjectileFlightGuard.MAX_TRACKED_PROJECTILE_SERIALS + 1; i++) {
        activeProjectiles.add(8000 + i);
      }
      opcodes.clear();
      require(
          !invokeHit(room, session, 3002, t0 + 30 * ONE_MS_NANOS, 7001, opcodes),
          "overflowed tracked projectile set (>256) must be rejected");
      require(opcodes.contains(OPCODE_CHANGE_HP), "corrective 0xE776 emitted on tracked set overflow");
      passed++;
    } finally {
      P12CombatReports.clearState(session);
    }
  }

  private static void testCatalogLifetimeExpiryBlocksReplay(
      Path root, DamageFormulaEngine engine) throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);
    try {
      registerMonster(room, session, 4001, new float[] {150.0f, 0.0f, 0.0f});
      registerMonster(room, session, 4002, new float[] {160.0f, 0.0f, 0.0f});
      registerMonster(room, session, 4003, new float[] {170.0f, 0.0f, 0.0f});
      installCastWindow(room.casts, "SHORT_LIFE_SHOT", 2001L, 4, t0);

      List<Integer> opcodes = new ArrayList<>();
      require(invokeHit(room, session, 4001, t0, 0, opcodes), "initial hit at t0 allowed");

      long tValid = t0 + 1_500 * ONE_MS_NANOS;
      anchorPosition(room, session, new float[] {100.0f, 0.0f, 0.0f}, tValid);
      require(
          invokeHit(room, session, 4002, tValid, 0, opcodes),
          "hit at +1.5s within 2.0s catalog lifeTime allowed");

      long tExpired = t0 + 2_500 * ONE_MS_NANOS;
      anchorPosition(room, session, new float[] {100.0f, 0.0f, 0.0f}, tExpired);
      opcodes.clear();
      require(
          !invokeHit(room, session, 4003, tExpired, 0, opcodes),
          "replay at +2.5s after 2.0s catalog lifeTime must be rejected");
      require(room.monsterHp(4003) == 10_000.0, "expired replay target HP untouched");
      require(opcodes.contains(OPCODE_CHANGE_HP), "corrective 0xE776 emitted on expired replay");
      passed++;
    } finally {
      P12CombatReports.clearState(session);
    }
  }

  private static void testAbsoluteFlightTimeAndJitteredRangedPierce(
      Path root, DamageFormulaEngine engine) throws Exception {
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);
    try {
      // Case A: First-hit 0ms ranged spoof + far-then-near reverse-order bypass must both fail
      registerMonster(room, session, 5001, new float[] {1300.0f, 0.0f, 0.0f});
      registerMonster(room, session, 5002, new float[] {500.0f, 0.0f, 0.0f});
      installCastWindow(room.casts, "MOVING_PIERCE", 3001L, 4, t0);

      List<Integer> opcodes = new ArrayList<>();
      require(
          !invokeHit(room, session, 5001, t0, 0, opcodes),
          "first-hit 0ms ranged contact at 1200 units must be rejected");
      require(room.monsterHp(5001) == 10_000.0, "spoofed far target HP untouched");
      require(opcodes.contains(OPCODE_CHANGE_HP), "corrective 0xE776 emitted on 0ms first hit");

      opcodes.clear();
      require(
          !invokeHit(room, session, 5002, t0 + 20 * ONE_MS_NANOS, 0, opcodes),
          "reverse-order hit at 400 units after 20ms must be rejected");
      require(room.monsterHp(5002) == 10_000.0, "reverse-order near target HP untouched");
      require(opcodes.contains(OPCODE_CHANGE_HP), "corrective 0xE776 emitted on reverse-order hit");

      // Case B: Legitimate ranged piercing skill under 80ms~150ms jitter passes without false positives
      registerMonster(room, session, 5003, new float[] {180.0f, 0.0f, 0.0f});
      registerMonster(room, session, 5004, new float[] {700.0f, 0.0f, 0.0f});
      registerMonster(room, session, 5005, new float[] {1300.0f, 0.0f, 0.0f});
      installCastWindow(room.casts, "MOVING_PIERCE", 3002L, 4, t0);

      require(
          invokeHit(room, session, 5003, t0, 0, opcodes),
          "legit near pierce hit (dist=80) allowed");
      // dist=600, speed=1000 -> ideal (600-100)/1000=500ms; with 120ms jitter arrives at +380ms
      require(
          invokeHit(room, session, 5004, t0 + 380 * ONE_MS_NANOS, 0, opcodes),
          "legit mid pierce hit (dist=600, +380ms with 120ms jitter) allowed");
      // dist=1200, speed=1000 -> ideal (1200-100)/1000=1100ms; with 140ms jitter arrives at +960ms
      require(
          invokeHit(room, session, 5005, t0 + 960 * ONE_MS_NANOS, 0, opcodes),
          "legit far pierce hit (dist=1200, +960ms with 140ms jitter) allowed");
      passed++;
    } finally {
      P12CombatReports.clearState(session);
    }
  }

  private static void testConservativeSpecMergeInCatalog(Path root) {
    RegisteredProjectileCatalog.ProjectileSpec merged =
        RegisteredProjectileCatalog.spec(root, "MIXED_SPEC_SKILL");
    require(
        merged.speed() == 1000.0,
        "conservative merge must keep smaller positive speed 1000.0, got " + merged.speed());
    require(
        merged.lifeTime() == 2.5,
        "conservative merge must not inflate lifeTime beyond 2.5, got " + merged.lifeTime());
    require(
        merged.maxPierce() == 4,
        "conservative merge must not inflate maxPierce beyond 4, got " + merged.maxPierce());
    require(
        merged.maxRange() == 1400.0,
        "conservative merge must not inflate maxRange beyond 1400.0, got " + merged.maxRange());
    passed++;
  }

  private static void testEmergencyAuthorityRollbackSwitch(
      Path root, DamageFormulaEngine engine) throws Exception {
    String prev = System.getProperty("jfzr.p14.projectileAuthority");
    StageCombatState room = createRoom(root, engine);
    long t0 = System.nanoTime();
    Session session = createSession(room, new float[] {100.0f, 0.0f, 0.0f}, t0);
    try {
      registerMonster(room, session, 6001, new float[] {220.0f, 0.0f, 0.0f});
      registerMonster(room, session, 6002, new float[] {230.0f, 0.0f, 0.0f});
      System.setProperty("jfzr.p14.projectileAuthority", "false");
      List<Integer> opcodes = new ArrayList<>();
      require(invokeHit(room, session, 6001, t0, 0, opcodes), "rollback mode hit 1 allowed");
      require(
          invokeHit(room, session, 6002, t0 + 10 * ONE_MS_NANOS, 0, opcodes),
          "rollback mode bypasses melee cap without code revert");
      passed++;
    } finally {
      if (prev == null) {
        System.clearProperty("jfzr.p14.projectileAuthority");
      } else {
        System.setProperty("jfzr.p14.projectileAuthority", prev);
      }
      P12CombatReports.clearState(session);
    }
  }

  private static boolean invokeHit(
      StageCombatState room,
      Session session,
      int npcSerial,
      long now,
      int projectileSerial,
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
        true,
        npcSerial,
        npc,
        player,
        false,
        ThreadLocalRandom.current(),
        now,
        projectileSerial);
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
    Session session = new Session("test-l060-wiring", null, null);
    session.playerSerial(PLAYER_SERIAL);
    session.villageEntry(false);
    session.identityFrameSent(true);
    session.combatPlayerHp(10_000.0);
    session.scenePosition(pos);
    session.sceneDirection(new float[] {1.0f, 0.0f, 0.0f});
    session.actorStatusValues(
        Map.of("MaxHp", 10_000.0, "AttackPower", 250.0, "Armor", 10.0, "HitRating", 100.0));
    anchorPosition(room, session, pos, now);
    return session;
  }

  private static void anchorPosition(
      StageCombatState room, Session session, float[] pos, long now) {
    Packet p1 = new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, pos, 1000));
    Packet p2 = new Packet(P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, pos, 1050));
    room.geometry.observe(session, p1, now - 50 * ONE_MS_NANOS);
    room.geometry.observe(session, p2, now);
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
    var stats = new NpcCombatStatsResolver.Stats(10_000L, actor);
    room.roster.opponents.put(serial, new StageMonsterRoster.Opponent("TEST_MOB", stats));
    room.monsterHp(serial, 10_000.0);
    session.lootPosition(serial, pos);
  }

  private static void installCastWindow(
      SkillCast casts, String skillId, long castId, int count, long now) throws Exception {
    List<SkillCast.Contact> contacts = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      contacts.add(new SkillCast.Contact(1.5, "", "", skillId, castId, i));
    }
    setField(casts, "contacts", List.copyOf(contacts));
    setField(casts, "next", 0);
    setField(casts, "until", now + 20 * ONE_SEC_NANOS);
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
        projDir.resolve("L060TestProjectiles.xml"),
        "<allm>"
            + "<item type='Test::Projectile'><Id value='P_FOUR'/><SkillIds value='PIERCE_FOUR'/>"
            + "<AttackPowerRate value='120'/><MaxHitCount value='4'/><Range value='1800'/></item>"
            + "<item type='Test::Projectile'><Id value='P_SHORT'/><SkillIds value='SHORT_LIFE_SHOT'/>"
            + "<AttackPowerRate value='120'/><LifeTime value='2.0'/><MaxHitCount value='4'/>"
            + "<Range value='1800'/></item>"
            + "<item type='Test::Projectile'><Id value='P_MOVE'/><SkillIds value='MOVING_PIERCE'/>"
            + "<AttackPowerRate value='150'/><Speed value='1000'/><LifeTime value='3.5'/>"
            + "<PierceCount value='4'/><MaxRange value='2500'/></item>"
            + "<item type='Test::Projectile'><Id value='P_MIX_A'/><SkillIds value='MIXED_SPEC_SKILL'/>"
            + "<AttackPowerRate value='100'/><Speed value='1000'/><LifeTime value='2.5'/>"
            + "<PierceCount value='4'/><MaxRange value='1400'/></item>"
            + "<item type='Test::Projectile'><Id value='P_MIX_B'/><SkillIds value='MIXED_SPEC_SKILL'/>"
            + "<AttackPowerRate value='100'/><Speed value='50000'/><LifeTime value='60.0'/>"
            + "<PierceCount value='64'/><MaxRange value='9999'/></item>"
            + "</allm>");
    Files.writeString(
        scratch.resolve("Common/Database/ProjectileList.xml"),
        "<allm><ProjectileList type='array'>"
            + "<item type='resource' value='/Database/Projectile/L060TestProjectiles.xml'/>"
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
