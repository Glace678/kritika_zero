// 【模块职责】独立回归与模糊测试套件，验证 L058_UnifiedWiringFacadeGuard 闭合全部 5 项战斗绕过（VULN-1/3/4/6/7）并放行 4 项合法战斗阴性对照。
// 【上游入口与下游输出】通过 main 入口独立运行，校验 5 项绕过阻断、4 项阴性对照及极端边界模糊输入；全绿退出码 0。
// 【线程模型与不变量】单线程确定性执行，所有临时房间、会话、遥测与 JVM 系统属性在 finally 块中无损清理，无全局副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L058 门面或底层 5 个胶囊后必须重新编译并执行本测试，不得放宽任何绕过阻断或阴性对照断言。

package org.jfzr.redteam.fuzz;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L058_CombatTelemetryAndSafeMathGuard.CorpseHitReport;
import org.jfzr.redteam.guards.L058_FairPlayPolicyGuard;
import org.jfzr.redteam.guards.L058_FairPlayPolicyGuard.EnergyDecision;
import org.jfzr.redteam.guards.L058_HitRateAndAuditGuard;
import org.jfzr.redteam.guards.L058_HitRateAndAuditGuard.AttackProfile;
import org.jfzr.redteam.guards.L058_HitRateAndAuditGuard.AuditEnforcementResult;
import org.jfzr.redteam.guards.L058_HitRateAndAuditGuard.HitFilterResult;
import org.jfzr.redteam.guards.L058_NpcPoseGuard;
import org.jfzr.redteam.guards.L058_UnifiedWiringFacadeGuard;
import org.jfzr.session.Session;

public final class L058_WiringReadinessAndRegressionTest {
  private static final int HEADER_BYTES = 8;
  private static final int ENTRY_BYTES = 109;
  private static final int TAIL_BYTES = 3;
  private static final int PLAYER_SERIAL = 7058;
  private static final int NPC_SERIAL = 9058;
  private static int assertions;
  private static int exploitBlocked;
  private static int negativeControlsPassed;

  private L058_WiringReadinessAndRegressionTest() {}

  public static void main(String[] args) {
    String prevEnforce = System.getProperty(L058_FairPlayPolicyGuard.FAIRPLAY_ENFORCE_PROP);
    String prevReports = System.getProperty(L058_FairPlayPolicyGuard.ENFORCE_REPORTS_PROP);
    try {
      testVuln1NpcTeleportPullBlocked();
      testVuln3SingleFrame32TargetBurstBlocked();
      testVuln4FairPlayFailClosedAndEnergyBlocked();
      testVuln6VerticalTeleportAndPoseCancelBlocked();
      testVuln7CorpseTelemetryAndHealOverflowBlocked();

      testNegativeControl1LegitimateNpcKnockbackAndJuggle();
      testNegativeControl2LegitimateGroupedAoeAndCadence();
      testNegativeControl3LegitimateSkillMpAndNaturalRegen();
      testNegativeControl4Legitimate3DCombatGraceTailAndHeal();

      testExtremeBoundaryAndFuzzStability();

      check(exploitBlocked == 5, "all 5 exploit vectors must be blocked");
      check(negativeControlsPassed == 4, "all 4 legitimate combat negative controls must pass");
      System.out.println(
          "PASS L058_WiringReadinessAndRegressionTest "
              + "(EXPLOIT_VECTORS_BLOCKED=" + exploitBlocked + "/5, "
              + "NEGATIVE_CONTROLS_PASSED=" + negativeControlsPassed + "/4, "
              + "assertions=" + assertions + ")");
    } finally {
      restoreProperty(L058_FairPlayPolicyGuard.FAIRPLAY_ENFORCE_PROP, prevEnforce);
      restoreProperty(L058_FairPlayPolicyGuard.ENFORCE_REPORTS_PROP, prevReports);
      L058_UnifiedWiringFacadeGuard.resetTelemetry();
    }
  }

  private static void testVuln1NpcTeleportPullBlocked() {
    StageCombatState room = new StageCombatState();
    Session session = newSession("l058-v1", PLAYER_SERIAL, 5801);
    try {
      session.lootPosition(NPC_SERIAL, new float[] {9000.0f, 0.0f, 9000.0f});
      L058_UnifiedWiringFacadeGuard.registerNpcAnchor(room, NPC_SERIAL, 9000.0, 0.0, 9000.0);

      L058_NpcPoseGuard.Decision pullDecision =
          L058_UnifiedWiringFacadeGuard.guardNpcPose(
              room, NPC_SERIAL, 9000.0, 0.0, 9000.0, 16.0, 500.0, 10.0);
      check(pullDecision.rejected(), "VULN-1 (9000,0,9000)->(16,500,10) pull must be rejected");
      check(!pullDecision.toSignal().allowedEvent(), "VULN-1 pull must emit non-OK FairPlay signal");

      LootPositionCodec.Position spoofSample =
          new LootPositionCodec.Position(NPC_SERIAL, 16.0f, 500.0f, 10.0f);
      check(
          !L058_UnifiedWiringFacadeGuard.isNpcPoseAllowed(room, session, spoofSample),
          "VULN-1 session sample overload must reject teleport pull");

      L058_NpcPoseGuard.Decision airborneSpoof =
          L058_UnifiedWiringFacadeGuard.guardNpcPose(
              room, NPC_SERIAL, 9000.0, 0.0, 9000.0, 9005.0, 500.0, 9005.0);
      check(airborneSpoof.rejected(), "VULN-1 y=500 vertical airborne spoof must be rejected");
      check(
          airborneSpoof.reason() == L058_NpcPoseGuard.Reason.VERTICAL_STEP_EXCEEDED,
          "VULN-1 y=500 spoof reason must be VERTICAL_STEP_EXCEEDED");
      exploitBlocked++;
    } finally {
      L058_UnifiedWiringFacadeGuard.resetNpcRoom(room);
    }
  }

  private static void testVuln3SingleFrame32TargetBurstBlocked() {
    Session session = newSession("l058-v3", PLAYER_SERIAL, 5803);
    try {
      int[] targets = new int[CombatActionRouter.MAX_HITS_PER_PACKET];
      Map<Integer, Vec> dispersed = new HashMap<>();
      for (int i = 0; i < targets.length; i++) {
        int serial = 2001 + i;
        targets[i] = serial;
        dispersed.put(serial, new Vec((i % 8) * 15.0, 0.0, (i / 8) * 15.0));
      }
      byte[] body = buildProjectileHitBody(PLAYER_SERIAL, targets);
      HitFilterResult result =
          L058_UnifiedWiringFacadeGuard.evaluateProjectileHits(
              session, body, AttackProfile.SKILL_AOE, dispersed, 1_000_000_000L);
      check(result.intercepted(), "VULN-3 32-target dispersed single-frame burst must be intercepted");
      check(result.keptHits() == 0, "VULN-3 full-map dispersed burst must fail closed with 0 kept hits");
      check(result.signal().kind() == Signal.Kind.RANGE && result.signal().hard(),
          "VULN-3 dispersed burst must emit hard RANGE signal");

      byte[] repacked =
          L058_UnifiedWiringFacadeGuard.filterProjectileHits(session, body, 1_000_000_000L, dispersed);
      check(StageCombatState.readU32Static(repacked, 4) == 0,
          "VULN-3 one-line filterProjectileHits must strip all 32 dispersed hits");

      CombatActionRouter.HitDropAuditSnapshot dropSnap =
          new CombatActionRouter.HitDropAuditSnapshot(3L, 20L, 0L, 18L);
      FairPlayEnforcementEngine engine =
          new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      AuditEnforcementResult audit =
          L058_UnifiedWiringFacadeGuard.escalateHitDropAudit(session, dropSnap, engine, 20_000L);
      check(audit.blockOutgoingDamage() && audit.signal().kind() == Signal.Kind.HP,
          "VULN-3 hit-drop audit escalation must block outgoing damage with HP signal");
      exploitBlocked++;
    } finally {
      L058_UnifiedWiringFacadeGuard.clearHitRateSession(session);
    }
  }

  private static void testVuln4FairPlayFailClosedAndEnergyBlocked() {
    System.clearProperty(L058_FairPlayPolicyGuard.ENFORCE_REPORTS_PROP);
    System.clearProperty(L058_FairPlayPolicyGuard.FAIRPLAY_ENFORCE_PROP);
    check(L058_UnifiedWiringFacadeGuard.isReportEnforceEnabled(),
        "VULN-4 unset enforceReports must fail closed to true");
    check(L058_UnifiedWiringFacadeGuard.isFairPlayEnforceEnabled(true),
        "VULN-4 unset fairplayEnforce with tuningDefault=true must fail closed to true");
    check(!L058_UnifiedWiringFacadeGuard.isReportEnforceEnabled("false"),
        "VULN-4 explicit false enforceReports must degrade cleanly");
    check(!L058_UnifiedWiringFacadeGuard.isFairPlayEnforceEnabled("FALSE", true),
        "VULN-4 explicit FALSE fairplayEnforce must degrade cleanly");

    EnergyDecision first =
        L058_UnifiedWiringFacadeGuard.evaluateSkillEnergy(
            1_000_000_000L, 1_000_000_000L, 900_000_000L, 0L, 50L);
    EnergyDecision second =
        L058_UnifiedWiringFacadeGuard.evaluateSkillEnergy(
            first.remainingEnergy(), 1_000_000_000L, 900_000_000L, 100L, 50L);
    check(first.allowed() && !second.allowed(),
        "VULN-4 second consecutive 9e8 cast must be rejected without 1e9 virtual refill");
    check(second.signal().kind() == Signal.Kind.RESOURCE && !second.signal().allowedEvent(),
        "VULN-4 energy exhaustion must emit Signal.Kind.RESOURCE");

    Session session = newSession("l058-v4", PLAYER_SERIAL, 5804);
    session.actorStatusValues(Map.of("MaxMp", 1000.0));
    session.combatPlayerMp(100.0);
    EnergyDecision sessionDeny =
        L058_UnifiedWiringFacadeGuard.evaluateSkillEnergyForSession(session, 500L, 0L, 20L);
    check(!sessionDeny.allowed() && sessionDeny.signal().kind() == Signal.Kind.RESOURCE,
        "VULN-4 evaluateSkillEnergyForSession must reject cost > real MP");
    exploitBlocked++;
  }

  private static void testVuln6VerticalTeleportAndPoseCancelBlocked() {
    double travelY = L058_UnifiedWiringFacadeGuard.compute3DTravel(0.0, 50_000.0, 0.0);
    check(travelY >= 50_000.0, "VULN-6 3D travel must account for vertical Y displacement");
    check(!L058_UnifiedWiringFacadeGuard.canAfford3DTravel(600.0, 0.0, 50_000.0, 0.0),
        "VULN-6 y=50000 vertical teleport must exceed 600 movement credit");

    EncounterGeometry.Pose attacker = new EncounterGeometry.Pose(0.0, 0.0, 1.0, 0.0);
    EncounterGeometry.Pose defender = new EncounterGeometry.Pose(100.0, 0.0, 1.0, 0.0);
    check(!L058_UnifiedWiringFacadeGuard.isWithinVerticalBackWindow(50_000.0, 0.0),
        "VULN-6 y=50000 vertical back-attack window must be rejected");
    check(!L058_UnifiedWiringFacadeGuard.isBehind3D(attacker, 50_000.0, defender, 0.0),
        "VULN-6 y=50000 3D back-attack must be rejected");

    check(!L058_UnifiedWiringFacadeGuard.isValidPose(1.0e308, -1.0e308, 1.0, 0.0),
        "VULN-6 Pose(1e308, -1e308, 1, 0) cancellation spoof must be rejected");
    exploitBlocked++;
  }

  private static void testVuln7CorpseTelemetryAndHealOverflowBlocked() {
    L058_UnifiedWiringFacadeGuard.resetTelemetry();
    long deathNanos = 10_000_000_000L;
    long postGraceStart = deathNanos + TimeUnit.MILLISECONDS.toNanos(1_000L);
    CorpseHitReport fifth = null;
    for (int i = 0; i < 5; i++) {
      fifth =
          L058_UnifiedWiringFacadeGuard.recordCorpseHit(
              PLAYER_SERIAL, NPC_SERIAL, deathNanos, postGraceStart + i * 1_000_000L);
    }
    check(fifth != null && !fifth.withinGraceWindow() && fifth.tamperIncrement() == 1L,
        "VULN-7 repeated corpse hits beyond 500ms grace must emit tamperIncrement=1");
    check(fifth.telemetryEmitted() && fifth.signal().kind() == Signal.Kind.RATE,
        "VULN-7 repeated corpse hits must emit telemetry and RATE signal");

    long safeAfter =
        L058_UnifiedWiringFacadeGuard.safeHealAfter(1_000L, Long.MAX_VALUE, 500L);
    check(safeAfter == Long.MAX_VALUE && safeAfter > 0L,
        "VULN-7 safeHealAfter must saturate to Long.MAX_VALUE without negative overflow");
    L058_UnifiedWiringFacadeGuard.clearCorpseTarget(PLAYER_SERIAL, NPC_SERIAL);
    exploitBlocked++;
  }

  private static void testNegativeControl1LegitimateNpcKnockbackAndJuggle() {
    StageCombatState room = new StageCombatState();
    try {
      L058_UnifiedWiringFacadeGuard.registerNpcAnchor(room, NPC_SERIAL, 100.0, 0.0, 100.0);
      check(
          L058_UnifiedWiringFacadeGuard.isNpcPoseAllowed(
              room, NPC_SERIAL, 100.0, 0.0, 100.0, 320.0, 140.0, 180.0),
          "NC-1 legitimate knockback and air-juggle launch within envelope must pass");
      check(
          L058_UnifiedWiringFacadeGuard.isNpcPoseAllowed(
              room, NPC_SERIAL, 320.0, 140.0, 180.0, 480.0, 220.0, 240.0),
          "NC-1 second follow-up air-juggle step within anchor drift must pass");
      negativeControlsPassed++;
    } finally {
      L058_UnifiedWiringFacadeGuard.resetNpcRoom(room);
    }
  }

  private static void testNegativeControl2LegitimateGroupedAoeAndCadence() {
    Session session = newSession("l058-nc2", PLAYER_SERIAL, 5812);
    try {
      int[] targets = new int[12];
      Map<Integer, Vec> clustered = new HashMap<>();
      for (int i = 0; i < targets.length; i++) {
        int serial = 4001 + i;
        targets[i] = serial;
        clustered.put(serial, new Vec((i % 4) * 1.5, 0.0, (i / 4) * 1.5));
      }
      byte[] body = buildProjectileHitBody(PLAYER_SERIAL, targets);
      HitFilterResult aoeResult =
          L058_UnifiedWiringFacadeGuard.evaluateProjectileHits(
              session, body, AttackProfile.SKILL_AOE, clustered, 5_000_000_000L);
      check(!aoeResult.intercepted() && aoeResult.keptHits() == 12 && aoeResult.signal() == Signal.OK,
          "NC-2 legitimate 12-target grouped skill AoE must pass with 0% false positive");

      byte[] single = buildProjectileHitBody(PLAYER_SERIAL, new int[] {4001});
      HitFilterResult nextCadence =
          L058_UnifiedWiringFacadeGuard.evaluateProjectileHits(
              session,
              single,
              AttackProfile.BASIC_MELEE,
              Map.of(4001, new Vec(0.0, 0.0, 0.0)),
              5_000_000_000L + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS);
      check(!nextCadence.intercepted() && nextCadence.keptHits() == 1,
          "NC-2 single-target hit after 100ms cadence window must pass");
      negativeControlsPassed++;
    } finally {
      L058_UnifiedWiringFacadeGuard.clearHitRateSession(session);
    }
  }

  private static void testNegativeControl3LegitimateSkillMpAndNaturalRegen() {
    Session session = newSession("l058-nc3", PLAYER_SERIAL, 5813);
    session.actorStatusValues(Map.of("MaxMp", 1000.0));
    session.combatPlayerMp(400.0);

    EnergyDecision cast1 =
        L058_UnifiedWiringFacadeGuard.evaluateSkillEnergyForSession(session, 250L, 2_000L, 50L);
    check(cast1.allowed() && cast1.availableEnergy() == 500L && cast1.remainingEnergy() == 250L,
        "NC-3 legitimate MP cast after 2s natural regen must pass");

    EnergyDecision zeroCost =
        L058_UnifiedWiringFacadeGuard.evaluateSkillEnergy(0L, 1_000L, 0L, 0L, 50L);
    check(zeroCost.allowed() && zeroCost.signal() == Signal.OK,
        "NC-3 zero-cost basic attack at 0 MP must pass");
    negativeControlsPassed++;
  }

  private static void testNegativeControl4Legitimate3DCombatGraceTailAndHeal() {
    check(L058_UnifiedWiringFacadeGuard.canAfford3DTravel(600.0, 120.0, 80.0, 90.0),
        "NC-4 legitimate 3D jump-dash within credit must pass");
    EncounterGeometry.Pose attacker = new EncounterGeometry.Pose(0.0, 0.0, 1.0, 0.0);
    EncounterGeometry.Pose defender = new EncounterGeometry.Pose(100.0, 0.0, 1.0, 0.0);
    check(L058_UnifiedWiringFacadeGuard.isBehind3D(attacker, 120.0, defender, 0.0),
        "NC-4 legitimate back-attack within 250 vertical window must pass");

    long deathNanos = 20_000_000_000L;
    CorpseHitReport tailHit =
        L058_UnifiedWiringFacadeGuard.recordCorpseHit(
            PLAYER_SERIAL, NPC_SERIAL + 1, deathNanos, deathNanos + TimeUnit.MILLISECONDS.toNanos(250L));
    check(tailHit.withinGraceWindow() && tailHit.tamperIncrement() == 0L && !tailHit.telemetryEmitted(),
        "NC-4 trailing hit within 500ms grace window must be ignored");

    long normalHeal = L058_UnifiedWiringFacadeGuard.safeHealAfter(800L, 200L, 500L);
    check(normalHeal == 800L, "NC-4 normal heal within maxAllowed must preserve expected value");
    negativeControlsPassed++;
  }

  private static void testExtremeBoundaryAndFuzzStability() {
    check(!L058_UnifiedWiringFacadeGuard.isNpcPoseAllowed(null, null, null),
        "fuzz null NPC pose inputs must fail closed");
    check(!L058_UnifiedWiringFacadeGuard.isNpcPoseAllowed(
        new StageCombatState(), NPC_SERIAL, 0, 0, 0, Double.NaN, 0, Double.POSITIVE_INFINITY),
        "fuzz NaN/Infinity NPC pose must fail closed");

    check(L058_UnifiedWiringFacadeGuard.filterProjectileHits(null, null, 0L, null) == null,
        "fuzz null projectile hit packet must not throw");
    check(!L058_UnifiedWiringFacadeGuard.evaluateSkillEnergyForSession(null, 10L, 0L, 0L).allowed(),
        "fuzz null session energy check must fail closed");

    Session corruptSession = newSession("l058-nan", PLAYER_SERIAL, 5899);
    corruptSession.actorStatusValues(Map.of("MaxMp", Double.NaN));
    corruptSession.combatPlayerMp(Double.POSITIVE_INFINITY);
    check(!L058_UnifiedWiringFacadeGuard.evaluateSkillEnergyForSession(corruptSession, 10L, 0L, 0L).allowed(),
        "fuzz NaN/Infinity session MP must fail closed");

    check(!L058_UnifiedWiringFacadeGuard.isValidPose(Double.NaN, 0.0, 1.0, 0.0),
        "fuzz NaN pose must be invalid");
    check(!L058_UnifiedWiringFacadeGuard.isValidPose(Double.NEGATIVE_INFINITY, 0.0, 1.0, 0.0),
        "fuzz -Infinity pose must be invalid");
    check(!L058_UnifiedWiringFacadeGuard.isBehind3D(null, 0.0, null, 0.0),
        "fuzz null poses in isBehind3D must fail closed");
    check(!L058_UnifiedWiringFacadeGuard.canAfford3DTravel(Double.POSITIVE_INFINITY, 1.0, 1.0, 1.0),
        "fuzz Infinity credit must fail closed");

    check(L058_UnifiedWiringFacadeGuard.safeHealAfter(Long.MAX_VALUE, Long.MAX_VALUE, 0L) == Long.MAX_VALUE,
        "fuzz Long.MAX_VALUE + Long.MAX_VALUE heal must saturate");
    check(L058_UnifiedWiringFacadeGuard.safeHealAfter(-100L, Long.MIN_VALUE, -50L) == 0L,
        "fuzz negative/Long.MIN_VALUE heal must clamp to 0");

    Random rng = new Random(0x58CAFEC0L);
    for (int i = 0; i < 64; i++) {
      long expected = rng.nextLong();
      long delta = rng.nextLong();
      long maxAllowed = rng.nextLong();
      long result = L058_UnifiedWiringFacadeGuard.safeHealAfter(expected, delta, maxAllowed);
      check(result >= 0L, "fuzz safeHealAfter must never return negative value");
    }
  }

  private static Session newSession(String id, int playerSerial, int charId) {
    Session session = new Session(id, null, null);
    session.playerSerial(playerSerial);
    session.characterId(charId);
    session.account("l058_test_" + charId);
    session.identityFrameSent(true);
    session.villageEntry(false);
    return session;
  }

  private static byte[] buildProjectileHitBody(int attackerSerial, int[] targetSerials) {
    int count = targetSerials.length;
    byte[] body = new byte[HEADER_BYTES + count * ENTRY_BYTES + TAIL_BYTES];
    writeU32(body, 0, L058_HitRateAndAuditGuard.PROJECTILE_HIT_MAGIC);
    writeU32(body, 4, count);
    for (int i = 0; i < count; i++) {
      int offset = HEADER_BYTES + i * ENTRY_BYTES;
      writeU32(body, offset + 8, targetSerials[i]);
      writeU32(body, offset + 12, attackerSerial);
    }
    return body;
  }

  private static void writeU32(byte[] buf, int offset, int value) {
    buf[offset] = (byte) (value & 0xFF);
    buf[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    buf[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    buf[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    assertions++;
  }
}
