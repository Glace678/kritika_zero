// 【模块职责】验证 L058 扇区代次隔离守卫胶囊的名册全量清理、同名换层会话隔离、跨扇区近战绕过拦截与合法近远战负向对照。
// 【上游入口与下游输出】独立红队实弹回归入口，直接校验 StageCombatState/Session/StageTargetDamage 与 L058_SectorStateIsolationGuard 交互。
// 【线程模型与不变量】单线程隔离房间与会话对象，固定随机种子保证 100% 确定性复现，不修改存量源码与全局配置。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server-source/build.py 后使用 javac/java -ea 执行；不可放宽任何拦截或负向对照断言。
package org.jfzr.redteam.fuzz;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.fairplay.Signal;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L058_SectorStateIsolationGuard;
import org.jfzr.redteam.guards.L058_SectorStateIsolationGuard.DecisionReason;
import org.jfzr.redteam.guards.L058_SectorStateIsolationGuard.TargetPosDecision;
import org.jfzr.redteam.guards.L058_SectorStateIsolationGuard.TransitionAudit;
import org.jfzr.session.Session;

/**
 * Deterministic red-team exploit and negative-control suite for L058 sector-state isolation.
 */
public final class L058_SectorStateLeakFuzzTest {
  private static final int PLAYER_SERIAL = 7058;
  private static final int MOB_SERIAL = 9058;
  private static final int SUMMON_SERIAL = 9059;
  private static int assertions;

  private L058_SectorStateLeakFuzzTest() {}

  public static void main(String[] args) throws Exception {
    verifyCase1DifferentSectorClearsAllSixRosterCaches();
    verifyCase2SameNameSectorFloorAdvanceResetsSessionAndAllowsDamage();
    verifyCase3CrossSectorStalePositionMeleeBypassBlocked();
    verifyCase4LegitimateMeleeAndRangedNegativeControls();
    System.out.println("PASS L058_SectorStateLeakFuzzTest (" + assertions + " assertions)");
  }

  private static void verifyCase1DifferentSectorClearsAllSixRosterCaches() throws Exception {
    Session session = newSession();
    StageCombatState room = new StageCombatState();
    room.setCurrentSector(session, "Sector01");

    Object roster = rosterOf(room);
    invokeRecordValidPosition(roster, MOB_SERIAL, new float[] {1200.0f, 0.0f, 0.0f});

    room.registerSummonedNpc(SUMMON_SERIAL, "Stage_A");
    room.monsterHp(SUMMON_SERIAL, 500.0);
    room.noteSummonedDeath(SUMMON_SERIAL);
    room.reviveDeadSummonedNpcs("Stage_A", 2);

    int intrusionSerial = room.registerIntrusionNpc(session, "Npc_Intrusion_L058");
    check(intrusionSerial > 0, "intrusion NPC registered in Sector01");
    room.monsterHp(MOB_SERIAL, 1000.0);
    boolean transformed = room.applyMonsterTransform(MOB_SERIAL, "Npc_BossForm_L058", 2000.0, 60);
    check(transformed, "monster transform registered in Sector01");

    // Baseline check: switching Sector01 -> Sector02 without guard leaves all 6 caches leaked.
    room.setCurrentSector(session, "Sector02");
    check(mapFieldSize(roster, "lastValidPositions") == 1, "baseline leaks lastValidPositions");
    check(mapFieldSize(roster, "summonedDeadStages") == 1, "baseline leaks summonedDeadStages");
    check(mapFieldSize(roster, "summonedReviveCounts") == 1, "baseline leaks summonedReviveCounts");
    check(listFieldSize(roster, "summonedDeaths") == 1, "baseline leaks summonedDeaths");
    check(mapFieldSize(roster, "intrusionNpcs") == 1, "baseline leaks intrusionNpcs");
    check(mapFieldSize(roster, "transformedForms") == 1, "baseline leaks transformedForms");

    // Same-sector non-newInstance call must be a no-op.
    TransitionAudit noop =
        L058_SectorStateIsolationGuard.sanitizeOnSectorTransition(
            room, session, "Sector02", "Sector02", false);
    check(noop.equals(TransitionAudit.EMPTY), "same sector with newInstance=false is no-op");
    check(mapFieldSize(roster, "lastValidPositions") == 1, "no-op preserves active sector state");

    // Guard sanitization on Sector01 -> Sector02 clears all 6 omitted caches.
    TransitionAudit audit =
        L058_SectorStateIsolationGuard.sanitizeOnSectorTransition(
            room, session, "Sector01", "Sector02", false);
    check(audit.clearedLastValidPos() == 1, "audit reports 1 cleared lastValidPosition");
    check(audit.clearedSummonedMeta() == 3, "audit reports 3 cleared summoned meta entries");
    check(audit.clearedDynamicForms() == 2, "audit reports 2 cleared dynamic form entries");
    check(audit.sessionActorsReset(), "audit reports session actors reset");
    check(audit.bossFlagReset(), "audit reports boss flag reset");

    check(mapFieldSize(roster, "lastValidPositions") == 0, "lastValidPositions cleared to 0");
    check(mapFieldSize(roster, "summonedDeadStages") == 0, "summonedDeadStages cleared to 0");
    check(mapFieldSize(roster, "summonedReviveCounts") == 0, "summonedReviveCounts cleared to 0");
    check(listFieldSize(roster, "summonedDeaths") == 0, "summonedDeaths cleared to 0");
    check(mapFieldSize(roster, "intrusionNpcs") == 0, "intrusionNpcs cleared to 0");
    check(mapFieldSize(roster, "transformedForms") == 0, "transformedForms cleared to 0");
    check(invokeLastValidPosition(roster, MOB_SERIAL) == null, "lastValidPosition(mobSerial) == null");
  }

  private static void verifyCase2SameNameSectorFloorAdvanceResetsSessionAndAllowsDamage()
      throws Exception {
    Session session = newSession();
    StageCombatState room = new StageCombatState();
    room.setCurrentSector(session, "Sector01");

    // Populate Floor 1 session state on Sector01.
    session.combatBossSector(true);
    session.questNpc(MOB_SERIAL, "Npc_TowerFloor1_Mentor");
    session.lootPosition(MOB_SERIAL, new float[] {1200.0f, 0.0f, 0.0f});
    session.trialMentor(MOB_SERIAL);

    // Baseline bug: enterSectorAfterGate("Sector01" -> "Sector01") skips Session reset.
    room.enterSectorAfterGate(session, "Sector01");
    check(session.combatBossSector(), "baseline leaks combatBossSector on same-name floor advance");
    check(session.isTrialMentor(MOB_SERIAL), "baseline leaks trialMentor on same-name floor advance");
    check(session.questNpcId(MOB_SERIAL) != null, "baseline leaks questNpc on same-name floor advance");
    check(session.lootPosition(MOB_SERIAL) != null, "baseline leaks lootPosition on same-name floor advance");

    room.monsterHp(MOB_SERIAL, 1000.0);
    double leakedDamageResult = invokeDamageTarget(room, session, MOB_SERIAL, PLAYER_SERIAL, 200.0);
    check(leakedDamageResult == -1.0, "baseline trialMentor leak causes damageTarget to return -1.0");

    // Apply guard with newInstance=true for Sector01 -> Sector01 floor advance.
    TransitionAudit audit =
        L058_SectorStateIsolationGuard.sanitizeOnSectorTransition(
            room, session, "Sector01", "Sector01", true);
    check(audit.sessionActorsReset(), "same-name newInstance resets session quest actors");
    check(audit.bossFlagReset(), "same-name newInstance resets boss sector flag");
    check(!session.combatBossSector(), "combatBossSector cleared to false");
    check(session.questNpcId(MOB_SERIAL) == null, "questNpc cleared to null");
    check(session.lootPosition(MOB_SERIAL) == null, "lootPosition cleared to null");
    check(!session.isTrialMentor(MOB_SERIAL), "trialMentor cleared to false");

    // New floor reuses the same monster serial and must take normal damage.
    room.monsterHp(MOB_SERIAL, 1000.0);
    double remainingHp = invokeDamageTarget(room, session, MOB_SERIAL, PLAYER_SERIAL, 200.0);
    check(remainingHp == 800.0, "new floor reused serial deducts HP normally (1000 -> 800)");
  }

  private static void verifyCase3CrossSectorStalePositionMeleeBypassBlocked() {
    Vec playerOrigin = new Vec(10.0, 0.0, 0.0);
    float[] staleFarPos = new float[] {1200.0f, 0.0f, 0.0f}; // distance = 1190u > 350u

    // 1. Stale generation fallback (gen 1 != current gen 2) must be rejected fail-closed.
    TargetPosDecision staleDecision =
        L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(
            2L, null, staleFarPos, 1L, true);
    check(staleDecision.rejected(), "stale-generation fallback must be rejected");
    check(
        staleDecision.reason() == DecisionReason.STALE_OR_MISSING_TARGET_POS,
        "stale fallback reason is STALE_OR_MISSING_TARGET_POS");
    check(staleDecision.targetPos() == null, "rejected decision carries null targetPos");
    check(
        staleDecision.toSignal().kind() == Signal.Kind.GEOMETRY,
        "rejected decision maps to GEOMETRY FairPlay signal");
    check(
        !L058_SectorStateIsolationGuard.isWithinAuthoritativeRange(
            playerOrigin, staleDecision, L058_SectorStateIsolationGuard.DEFAULT_PROJECTILE_RANGE),
        "rejected stale target fails range check");

    // 2. Same-generation 1200u target under unregistered melee must be unified and blocked by 350u.
    TargetPosDecision sameGenFarMelee =
        L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(
            2L, null, staleFarPos, 2L, true);
    check(sameGenFarMelee.allowed(), "same-generation finite fallback resolves unified target");
    check(
        sameGenFarMelee.reason() == DecisionReason.ACCEPTED_ROSTER_FALLBACK_POS,
        "same-generation fallback records ACCEPTED_ROSTER_FALLBACK_POS");
    check(
        sameGenFarMelee.enforcedMaxRange() == L058_SectorStateIsolationGuard.MAX_UNREGISTERED_MELEE_RANGE,
        "unregistered melee enforces 350.0 range limit");
    check(
        !L058_SectorStateIsolationGuard.isWithinAuthoritativeRange(
            playerOrigin, sameGenFarMelee, L058_SectorStateIsolationGuard.DEFAULT_PROJECTILE_RANGE),
        "same-generation 1190u target blocked by 350.0 unregistered melee ceiling");

    // 3. Invalid/zero/non-finite coordinates fail closed without falling back.
    float[] zeroPos = new float[] {0.0f, 0.0f, 0.0f};
    float[] nanPos = new float[] {Float.NaN, 0.0f, 0.0f};
    float[] infPos = new float[] {Float.POSITIVE_INFINITY, 0.0f, 0.0f};
    float[] validNear = new float[] {100.0f, 0.0f, 0.0f};

    check(
        L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(2L, zeroPos, validNear, 2L, true)
            .rejected(),
        "zero sessionLootPos fails closed without fallback");
    check(
        L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(2L, nanPos, validNear, 2L, true)
            .rejected(),
        "NaN sessionLootPos fails closed without fallback");
    check(
        L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(2L, infPos, validNear, 2L, true)
            .rejected(),
        "Infinity sessionLootPos fails closed without fallback");
    check(
        L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(2L, null, null, 2L, true)
            .rejected(),
        "both-null coordinates fail closed");
    check(
        L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(2L, null, zeroPos, 2L, false)
            .rejected(),
        "zero rosterFallbackPos fails closed");
  }

  private static void verifyCase4LegitimateMeleeAndRangedNegativeControls() {
    Vec playerOrigin = new Vec(10.0, 0.0, 0.0);
    float[] meleeTargetPos = new float[] {160.0f, 0.0f, 0.0f};  // distance = 150u <= 350u
    float[] rangedTargetPos = new float[] {810.0f, 0.0f, 0.0f}; // distance = 800u <= 1500u

    // Direct sessionLootPos legitimate melee (150u <= 350u).
    TargetPosDecision meleeSession =
        L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(
            5L, meleeTargetPos, null, 4L, true);
    check(meleeSession.allowed(), "legitimate 150u melee via sessionLootPos allowed");
    check(
        meleeSession.reason() == DecisionReason.ACCEPTED_SESSION_LOOT_POS,
        "sessionLootPos source recorded");
    check(meleeSession.toSignal() == Signal.OK, "allowed decision emits Signal.OK");
    check(
        L058_SectorStateIsolationGuard.isWithinAuthoritativeRange(
            playerOrigin, meleeSession, L058_SectorStateIsolationGuard.MAX_UNREGISTERED_MELEE_RANGE),
        "150u melee within 350u ceiling passes");

    // Same-generation rosterFallbackPos legitimate melee (150u <= 350u).
    TargetPosDecision meleeFallback =
        L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(
            5L, null, meleeTargetPos, 5L, true);
    check(meleeFallback.allowed(), "same-gen 150u melee via rosterFallbackPos allowed");
    check(
        L058_SectorStateIsolationGuard.isWithinAuthoritativeRange(
            playerOrigin, meleeFallback, L058_SectorStateIsolationGuard.DEFAULT_PROJECTILE_RANGE),
        "same-gen 150u fallback melee passes");

    // Legitimate ranged skill (800u <= 1500u) via both sessionLootPos and same-gen fallback.
    TargetPosDecision rangedSession =
        L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(
            5L, rangedTargetPos, null, 4L, false);
    check(rangedSession.allowed(), "legitimate 800u ranged skill via sessionLootPos allowed");
    check(
        L058_SectorStateIsolationGuard.isWithinAuthoritativeRange(
            playerOrigin, rangedSession, L058_SectorStateIsolationGuard.DEFAULT_PROJECTILE_RANGE),
        "800u ranged skill within 1500u ceiling passes");

    TargetPosDecision rangedFallback =
        L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(
            5L, null, rangedTargetPos, 5L, false);
    check(rangedFallback.allowed(), "same-gen 800u ranged skill via rosterFallbackPos allowed");
    check(
        L058_SectorStateIsolationGuard.isWithinAuthoritativeRange(
            playerOrigin, rangedFallback, L058_SectorStateIsolationGuard.DEFAULT_PROJECTILE_RANGE),
        "same-gen 800u fallback ranged skill passes");

    // Deterministic fuzz sweep across melee/ranged ranges and stale generations.
    Random rng = new Random(202604058L);
    for (int i = 0; i < 100; i++) {
      long gen = 10L + i;
      float meleeDist = 10.0f + rng.nextFloat() * 330.0f;
      TargetPosDecision okMelee =
          L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(
              gen, new float[] {10.0f + meleeDist, 0.0f, 0.0f}, null, gen, true);
      check(
          L058_SectorStateIsolationGuard.isWithinAuthoritativeRange(playerOrigin, okMelee, 1500.0),
          "fuzz melee <= 340u allowed #" + i);

      float rangedDist = 360.0f + rng.nextFloat() * 1100.0f;
      TargetPosDecision okRanged =
          L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(
              gen, null, new float[] {10.0f + rangedDist, 0.0f, 0.0f}, gen, false);
      check(
          L058_SectorStateIsolationGuard.isWithinAuthoritativeRange(playerOrigin, okRanged, 1500.0),
          "fuzz ranged <= 1460u allowed #" + i);

      TargetPosDecision blockedStale =
          L058_SectorStateIsolationGuard.resolveAuthoritativeTarget(
              gen, null, new float[] {10.0f + meleeDist, 0.0f, 0.0f}, gen - 1L, true);
      check(blockedStale.rejected(), "fuzz stale generation blocked #" + i);
    }
  }

  private static Session newSession() {
    Session session = new Session("l058-sector-fuzz", null, null);
    session.characterId(5808);
    session.account("l058_sector_redteam");
    session.playerSerial(PLAYER_SERIAL);
    session.identityFrameSent(true);
    session.villageEntry(false);
    session.scenePosition(new float[] {10.0f, 0.0f, 0.0f});
    return session;
  }

  private static Object rosterOf(StageCombatState room) throws Exception {
    Field f = StageCombatState.class.getDeclaredField("roster");
    f.setAccessible(true);
    return f.get(room);
  }

  private static int mapFieldSize(Object roster, String fieldName) throws Exception {
    Field f = roster.getClass().getDeclaredField(fieldName);
    f.setAccessible(true);
    return ((Map<?, ?>) f.get(roster)).size();
  }

  private static int listFieldSize(Object roster, String fieldName) throws Exception {
    Field f = roster.getClass().getDeclaredField(fieldName);
    f.setAccessible(true);
    return ((List<?>) f.get(roster)).size();
  }

  private static void invokeRecordValidPosition(Object roster, int serial, float[] pos)
      throws Exception {
    Method m = roster.getClass().getDeclaredMethod("recordValidPosition", int.class, float[].class);
    m.setAccessible(true);
    m.invoke(roster, serial, pos);
  }

  private static float[] invokeLastValidPosition(Object roster, int serial) throws Exception {
    Method m = roster.getClass().getDeclaredMethod("lastValidPosition", int.class);
    m.setAccessible(true);
    return (float[]) m.invoke(roster, serial);
  }

  private static double invokeDamageTarget(
      StageCombatState room, Session session, int targetSerial, int attackerSerial, double damage)
      throws Exception {
    Class<?> damageClass = Class.forName("org.jfzr.protocol.StageTargetDamage");
    Method m =
        damageClass.getDeclaredMethod(
            "damageTarget",
            StageCombatState.class,
            Session.class,
            int.class,
            int.class,
            double.class);
    m.setAccessible(true);
    return (double) m.invoke(null, room, session, targetSerial, attackerSerial, damage);
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }
}
