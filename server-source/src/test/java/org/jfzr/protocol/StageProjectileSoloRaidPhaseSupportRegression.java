// 【模块职责】验证单人团本 Boss 投射物命中增伤对负血量哨兵按满血处理，且真实残血阶段正常触发 phaseSupport。
// 【上游入口与下游输出】直接调用 StageProjectileContact.soloRaidBossHpRatio 与 applyValidatedProjectileContact，校验首击 1.00x 与残血 >1.00x。
// 【线程模型与不变量】单线程离线构造独立房间与临时资源目录，不触碰生产存档或外部资产。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后需通过 build.py 并运行本回归与 StageProjectileContactAuthorityRegression。
package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.session.Session;

public final class StageProjectileSoloRaidPhaseSupportRegression {
  private static final int PLAYER_SERIAL = 1001;
  private static final int BOSS_SERIAL = 2001;
  private static final long BOSS_MAX_HP = 100_000L;
  private static final double EPS = 1e-6;
  private static int passed;

  private StageProjectileSoloRaidPhaseSupportRegression() {}

  public static void main(String[] args) throws Exception {
    Path scratch = Files.createTempDirectory("solo-raid-hp-sentinel-");
    try {
      Path resourceRoot = createResourceRoot(scratch);
      FormulaTables tables = FormulaTables.load(resourceRoot);
      DamageFormulaEngine engine =
          new DamageFormulaEngine(tables, SingleplayerBalanceProfile.DEFAULT_PHASE4, true);

      testRatioHelperEdgeCases();
      testFullHpFirstHitWithNegativeSentinelGetsOneX(resourceRoot, engine);
      testLowHpBossTriggersPhaseSupportBonus(resourceRoot, engine);
      System.out.println(
          "PASS StageProjectileSoloRaidPhaseSupportRegression cases=" + passed);
    } finally {
      deleteRecursive(scratch);
    }
  }

  private static void testRatioHelperEdgeCases() {
    requireClose(
        StageProjectileContact.soloRaidBossHpRatio(-1.0, BOSS_MAX_HP),
        1.0,
        "uninitialized sentinel -1.0 must map to full HP ratio 1.0");
    requireClose(
        StageProjectileContact.soloRaidBossHpRatio(-50.0, BOSS_MAX_HP),
        1.0,
        "any negative HP sentinel must map to 1.0");
    requireClose(
        StageProjectileContact.soloRaidBossHpRatio(500.0, 0L),
        1.0,
        "non-positive maxHp=0 must map to 1.0 without NaN/Infinity");
    requireClose(
        StageProjectileContact.soloRaidBossHpRatio(500.0, -10L),
        1.0,
        "negative maxHp must map to 1.0");
    requireClose(
        StageProjectileContact.soloRaidBossHpRatio(0.0, BOSS_MAX_HP),
        0.0,
        "real zero HP must remain 0.0");
    requireClose(
        StageProjectileContact.soloRaidBossHpRatio(0.2 * BOSS_MAX_HP, BOSS_MAX_HP),
        0.2,
        "20% HP must map to 0.2");
    requireClose(
        StageProjectileContact.soloRaidBossHpRatio(1.5 * BOSS_MAX_HP, BOSS_MAX_HP),
        1.0,
        "HP above maxHp must clamp to 1.0");
    passed++;
  }

  private static void testFullHpFirstHitWithNegativeSentinelGetsOneX(
      Path root, DamageFormulaEngine engine) {
    long now = System.nanoTime();
    double baselineDamage = measureBossHitDamage(root, engine, null, -1.0, now);
    SoloRaidDirector.Rule standardRule = new SoloRaidDirector.Rule("RgRd00", 1, 4, 300);
    double standardRaidDamage = measureBossHitDamage(root, engine, standardRule, -1.0, now);
    SoloRaidDirector.Rule enrageRule = new SoloRaidDirector.Rule("RgRd07", 1, 4, 300);
    double enrageRaidDamage = measureBossHitDamage(root, engine, enrageRule, -1.0, now);

    require(baselineDamage > 0.0, "baseline damage must be positive, got " + baselineDamage);
    requireClose(
        standardRaidDamage / baselineDamage,
        1.0,
        "standard raid first hit with remaining=-1.0 must receive 1.00x");
    requireClose(
        enrageRaidDamage / baselineDamage,
        1.0,
        "ENRAGE raid first hit with remaining=-1.0 must receive 1.00x (not 1.32x)");
    passed++;
  }

  private static void testLowHpBossTriggersPhaseSupportBonus(
      Path root, DamageFormulaEngine engine) {
    long now = System.nanoTime();
    double lowHp = 0.2 * BOSS_MAX_HP;
    double baselineDamage = measureBossHitDamage(root, engine, null, lowHp, now);
    SoloRaidDirector.Rule standardRule = new SoloRaidDirector.Rule("RgRd00", 1, 4, 300);
    double standardLowHpDamage = measureBossHitDamage(root, engine, standardRule, lowHp, now);
    SoloRaidDirector.Rule enrageRule = new SoloRaidDirector.Rule("RgRd07", 1, 4, 300);
    double enrageLowHpDamage = measureBossHitDamage(root, engine, enrageRule, lowHp, now);

    double standardExpected = standardRule.phaseSupport(0.2, 0L);
    double enrageExpected = enrageRule.phaseSupport(0.2, 0L);
    require(standardExpected > 1.0 && enrageExpected > standardExpected,
        "expected phaseSupport > 1.00x at 20% HP");
    requireClose(
        standardLowHpDamage / baselineDamage,
        standardExpected,
        "standard low HP boss hit must receive phaseSupport=" + standardExpected + "x");
    requireClose(
        enrageLowHpDamage / baselineDamage,
        enrageExpected,
        "ENRAGE low HP boss hit must receive phaseSupport=" + enrageExpected + "x");
    passed++;
  }

  private static double measureBossHitDamage(
      Path root,
      DamageFormulaEngine engine,
      SoloRaidDirector.Rule soloRaid,
      double initialHp,
      long now) {
    StageCombatState room = createRoom(root, engine, soloRaid, now);
    Session session = createSession(room, new float[] {0.0f, 0.0f, 0.0f}, now);
    NpcCombatStatsResolver.Stats boss = registerBoss(room, session, initialHp);
    DamageFormulaEngine.Actor player =
        new DamageFormulaEngine.Actor(
            1, true, "PLAYER", Map.of("AttackPower", 500.0, "Armor", 10.0, "HitRating", 100.0));
    List<Integer> opcodes = new ArrayList<>();

    double hpBefore = initialHp < 0.0 ? BOSS_MAX_HP : initialHp;
    boolean applied =
        StageProjectileContact.applyValidatedProjectileContact(
            room,
            session,
            (op, body) -> opcodes.add(op),
            BOSS_SERIAL,
            PLAYER_SERIAL,
            true,
            BOSS_SERIAL,
            boss,
            player,
            false,
            ThreadLocalRandom.current(),
            now);
    require(applied, "boss projectile contact must be applied");
    double hpAfter = room.monsterHp(BOSS_SERIAL);
    require(hpAfter >= 0.0 && hpAfter < hpBefore, "boss HP must decrease, after=" + hpAfter);
    return hpBefore - hpAfter;
  }

  private static StageCombatState createRoom(
      Path root, DamageFormulaEngine engine, SoloRaidDirector.Rule soloRaid, long now) {
    StageCombatState room = new StageCombatState();
    room.combatResources = root;
    room.damageEngine = engine;
    room.roleLevel = 1;
    room.playerSerial = PLAYER_SERIAL;
    room.soloRaid = soloRaid;
    room.raidStarted = now;
    return room;
  }

  private static Session createSession(StageCombatState room, float[] pos, long now) {
    Session session = new Session("test-solo-raid", null, null);
    session.playerSerial(PLAYER_SERIAL);
    session.villageEntry(false);
    session.identityFrameSent(true);
    session.combatPlayerHp(1000.0);
    session.scenePosition(pos);
    session.sceneDirection(new float[] {1.0f, 0.0f, 0.0f});
    session.actorStatusValues(
        Map.of("MaxHp", 1000.0, "AttackPower", 500.0, "Armor", 10.0, "HitRating", 100.0));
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

  private static NpcCombatStatsResolver.Stats registerBoss(
      StageCombatState room, Session session, double initialHp) {
    var actor =
        new DamageFormulaEngine.Actor(
            1, false, "BOSS", Map.of("AttackPower", 120.0, "Armor", 10.0, "HitRating", 100.0));
    var stats = new NpcCombatStatsResolver.Stats(BOSS_MAX_HP, actor);
    room.roster.opponents.put(BOSS_SERIAL, new StageMonsterRoster.Opponent("TEST_BOSS", stats));
    synchronized (room) {
      room.monsterHealth.setMaximum(BOSS_SERIAL, (double) BOSS_MAX_HP);
    }
    if (initialHp >= 0.0) {
      room.monsterHp(BOSS_SERIAL, initialHp);
    } else {
      require(
          room.monsterHp(BOSS_SERIAL) == -1.0,
          "expected uninitialized boss HP sentinel -1.0, got " + room.monsterHp(BOSS_SERIAL));
    }
    session.lootPosition(BOSS_SERIAL, new float[] {100.0f, 0.0f, 0.0f});
    return stats;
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

  private static void requireClose(double actual, double expected, String message) {
    if (!Double.isFinite(actual) || Math.abs(actual - expected) > EPS) {
      throw new AssertionError(
          "FAILED: " + message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
