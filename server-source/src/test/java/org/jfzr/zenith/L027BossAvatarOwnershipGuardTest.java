/* 【模块职责】验证 BossAvatarEncounterService 退场与受击入口的非空校验与会话归属/模板隔离防线（L027 对抗回归）。
 * 【上游入口与下游输出】独立 main 入口基于干净内存 RoleCombatDefinition 夹具执行越权退场、越权扣血、模板篡改与正常结算断言。
 * 【线程模型与不变量】纯内存隔离测试，验证越权调用被拒后受害者会话血量、霸体、活跃态与充能均不受损。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 endEncounter 或 applyDamage 归属校验后须重跑本测试与 L027BossAvatarRewardGuardTest。
 */

package org.jfzr.zenith;

import java.util.Map;
import org.jfzr.feature.zenith.BossAvatarEncounterService;
import org.jfzr.feature.zenith.BossAvatarEncounterService.AvatarSession;
import org.jfzr.feature.zenith.BossAvatarEncounterService.BossPhase;
import org.jfzr.feature.zenith.BossAvatarEncounterService.PhaseMechanic;
import org.jfzr.feature.zenith.BossAvatarEncounterService.RoleCombatDefinition;

public final class L027BossAvatarOwnershipGuardTest {
  private static final String BOSS_A = "Boss_Ownership_A";
  private static final String BOSS_B = "Boss_Ownership_B";

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrows(
      Class<? extends Throwable> expected, String expectedMsgFragment, Runnable action, String msg) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        if (expectedMsgFragment == null
            || (thrown.getMessage() != null && thrown.getMessage().contains(expectedMsgFragment))) {
          return;
        }
      }
      throw new AssertionError(
          "FAIL: " + msg + " (expected " + expected.getSimpleName()
              + ", got " + thrown.getClass().getSimpleName() + ": " + thrown.getMessage() + ")",
          thrown);
    }
    throw new AssertionError("FAIL: " + msg + " (no exception thrown)");
  }

  private static BossAvatarEncounterService newService() {
    var defA = new RoleCombatDefinition(BOSS_A, Map.of("ROLE_ATTACKER_NEAR", "BossSlashA"));
    var defB = new RoleCombatDefinition(BOSS_B, Map.of("ROLE_ATTACKER_NEAR", "BossSlashB"));
    return BossAvatarEncounterService.fromDefinitions(Map.of(BOSS_A, defA, BOSS_B, defB));
  }

  public static void main(String[] args) {
    testNullAndBlankSessionInputs();
    testCrossPlayerEndEncounterBlockedWithoutSideEffects();
    testCrossPlayerApplyDamageBlockedWithoutSideEffects();
    testTamperedEncounterIdBlockedOnEndAndDamage();
    testLegitimateSoloAndPartyLifecyclePreserved();
    System.out.println("PASS L027BossAvatarOwnershipGuardTest (5/5)");
  }

  private static void testNullAndBlankSessionInputs() {
    var svc = newService();
    checkThrows(
        IllegalArgumentException.class, null,
        () -> svc.endEncounter(null),
        "endEncounter(null) must throw IllegalArgumentException instead of NPE");

    AvatarSession nullSid = new AvatarSession(
        null, BOSS_A, 101L, 1, 1000.0, 1000.0, 250.0,
        false, true, Map.of(), BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);
    AvatarSession blankSid = new AvatarSession(
        "   ", BOSS_A, 101L, 1, 1000.0, 1000.0, 250.0,
        false, true, Map.of(), BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);

    checkThrows(
        IllegalArgumentException.class, null,
        () -> svc.endEncounter(nullSid),
        "endEncounter with null sessionId must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class, null,
        () -> svc.endEncounter(blankSid),
        "endEncounter with blank sessionId must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class, null,
        () -> svc.applyDamage(nullSid, 50.0, 10.0),
        "applyDamage with null sessionId must throw IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class, null,
        () -> svc.applyDamage(blankSid, 50.0, 10.0),
        "applyDamage with blank sessionId must throw IllegalArgumentException");
  }

  private static void testCrossPlayerEndEncounterBlockedWithoutSideEffects() {
    var svc = newService();
    AvatarSession victim = svc.startEncounter("sess-own-101", BOSS_A, 101L, 1, 1000.0);
    svc.recordAvatarCharge(101L, BOSS_A, 25.0, "COMBAT_HIT");

    AvatarSession attackerForged = new AvatarSession(
        victim.sessionId(), victim.encounterId(), 999L, victim.challengerCount(),
        victim.maxHp(), victim.currentHp(), victim.superArmor(),
        false, true, Map.of(), BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);

    checkThrows(
        IllegalStateException.class, "Boss avatar session identity mismatch",
        () -> svc.endEncounter(attackerForged),
        "Non-owner 999L must be rejected when calling endEncounter on 101L session");

    check(svc.isSessionActive(victim.sessionId()),
        "Victim 101L session must remain active after rejected cross-player endEncounter");
    check(Math.abs(svc.currentAvatarCharge(101L, BOSS_A) - 25.0) < 1e-9,
        "Victim 101L avatar charge must remain untouched after rejected cross-player endEncounter");

    // Victim can still fight normally and end cleanly
    AvatarSession afterHit = svc.applyDamage(victim, 100.0, 50.0);
    check(afterHit.active() && Math.abs(afterHit.currentHp() - 900.0) < 1e-9
        && Math.abs(afterHit.superArmor() - 200.0) < 1e-9,
        "Victim 101L HP/superArmor must be intact after rejected endEncounter");
  }

  private static void testCrossPlayerApplyDamageBlockedWithoutSideEffects() {
    var svc = newService();
    AvatarSession victim = svc.startEncounter("sess-own-102", BOSS_A, 102L, 1, 1000.0);

    AvatarSession attackerForged = new AvatarSession(
        victim.sessionId(), victim.encounterId(), 999L, victim.challengerCount(),
        victim.maxHp(), victim.currentHp(), victim.superArmor(),
        false, true, Map.of(), BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);

    checkThrows(
        IllegalStateException.class, "Boss avatar session identity mismatch",
        () -> svc.applyDamage(attackerForged, 9999.0, 9999.0),
        "Non-owner 999L must be rejected when calling applyDamage on 102L session");

    check(svc.isSessionActive(victim.sessionId()),
        "Victim 102L session must remain active after rejected cross-player applyDamage");

    // Legitimate owner hit verifies authoritative HP was not deducted by 999L
    AvatarSession ownerHit = svc.applyDamage(victim, 100.0, 0.0);
    check(ownerHit.active() && Math.abs(ownerHit.currentHp() - 900.0) < 1e-9
        && ownerHit.phase() == BossPhase.PHASE_1_NORMAL,
        "Victim 102L authoritative HP must remain 900.0 (not deducted by 999L)");
  }

  private static void testTamperedEncounterIdBlockedOnEndAndDamage() {
    var svc = newService();
    AvatarSession victim = svc.startEncounter("sess-enc-101", BOSS_A, 101L, 1, 1000.0);

    AvatarSession wrongEncounter = new AvatarSession(
        victim.sessionId(), BOSS_B, 101L, victim.challengerCount(),
        victim.maxHp(), victim.currentHp(), victim.superArmor(),
        false, true, Map.of(), BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);
    AvatarSession nullEncounter = new AvatarSession(
        victim.sessionId(), null, 101L, victim.challengerCount(),
        victim.maxHp(), victim.currentHp(), victim.superArmor(),
        false, true, Map.of(), BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);

    checkThrows(
        IllegalStateException.class, "Boss avatar session identity mismatch",
        () -> svc.applyDamage(wrongEncounter, 200.0, 50.0),
        "applyDamage with tampered encounterId must be rejected");
    checkThrows(
        IllegalStateException.class, "Boss avatar session identity mismatch",
        () -> svc.applyDamage(nullEncounter, 200.0, 50.0),
        "applyDamage with null encounterId must be rejected");
    checkThrows(
        IllegalStateException.class, "Boss avatar session identity mismatch",
        () -> svc.endEncounter(wrongEncounter),
        "endEncounter with tampered encounterId must be rejected");
    checkThrows(
        IllegalStateException.class, "Boss avatar session identity mismatch",
        () -> svc.endEncounter(nullEncounter),
        "endEncounter with null encounterId must be rejected");

    AvatarSession legitHit = svc.applyDamage(victim, 100.0, 0.0);
    check(legitHit.active() && Math.abs(legitHit.currentHp() - 900.0) < 1e-9,
        "Victim state must remain intact after tampered encounterId rejections");
  }

  private static void testLegitimateSoloAndPartyLifecyclePreserved() {
    var svc = newService();

    // 1. Legitimate owner ends active encounter -> ABANDONED
    AvatarSession abandonedStart = svc.startEncounter("sess-abandon", BOSS_A, 201L, 1, 1000.0);
    svc.recordAvatarCharge(201L, BOSS_A, 25.0, "COMBAT_HIT");
    AvatarSession abandoned = svc.endEncounter(abandonedStart);
    check(!abandoned.active() && abandoned.phase() == BossPhase.ABANDONED
        && abandoned.mechanic() == PhaseMechanic.TERMINATED,
        "Legitimate owner endEncounter on active session must transition to ABANDONED");
    check(!svc.isSessionActive("sess-abandon"),
        "Legitimate owner endEncounter must clear activeSessions entry");
    check(svc.currentAvatarCharge(201L, BOSS_A) == 0.0,
        "Legitimate owner endEncounter must reset owner avatar charge");

    // 2. Legitimate party encounter: tampered low HP ignored, normal defeat -> DEFEATED preserved
    AvatarSession party = svc.startEncounter("sess-party-ok", BOSS_A, 301L, 2, 1000.0);
    check(svc.registerChallenger("sess-party-ok", 302L), "Registering party member 302L succeeds");

    AvatarSession lowHpTamper = new AvatarSession(
        party.sessionId(), party.encounterId(), 301L, 2,
        party.maxHp(), 1.0, 0.0, false, true, Map.of(),
        BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);
    AvatarSession afterTiny = svc.applyDamage(lowHpTamper, 2.0, 0.0);
    check(afterTiny.active() && afterTiny.currentHp() > 1600.0,
        "Owner low-HP snapshot tampering must still use authoritative HP");

    AvatarSession defeated = svc.applyDamage(party, 3000.0, 1000.0);
    check(!defeated.active() && defeated.phase() == BossPhase.DEFEATED,
        "Legitimate lethal damage must transition to DEFEATED");

    AvatarSession endedDefeated = svc.endEncounter(defeated);
    check(!endedDefeated.active() && endedDefeated.phase() == BossPhase.DEFEATED
        && endedDefeated.mechanic() == PhaseMechanic.TERMINATED,
        "Legitimate owner endEncounter on DEFEATED session must preserve DEFEATED phase");

    check(svc.claimEncounterReward(endedDefeated, 301L).claimed(),
        "Party owner 301L must claim reward normally");
    check(svc.claimEncounterReward(endedDefeated, 302L).claimed(),
        "Registered party member 302L must claim reward normally");
  }
}
