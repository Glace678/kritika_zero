// 【模块职责】统一封装 L058 五项战斗反作弊防御胶囊（VULN-1/3/4/6/7），提供线程安全单行接线静态门面。
// 【上游入口与下游输出】供 StageCombatCoordinator、CombatActionRouter、FairPlayReportBridge、EncounterGeometry 与 StageProjectileContact/StageTargetDamage 单行调用；委托既有 L058_*Guard 输出裁决与遥测。
// 【线程模型与不变量】无状态静态委托，线程安全性与状态生命周期完全继承底层 5 个既有胶囊；禁止复制规则，非有限与空输入一律 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅做参数校验与单行委托，不得偏离既有胶囊阈值；修改后运行 python3 server-source/build.py 与 L058_WiringReadinessAndRegressionTest。

package org.jfzr.redteam.guards;

import java.util.Map;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L058_CombatTelemetryAndSafeMathGuard.CorpseHitReport;
import org.jfzr.redteam.guards.L058_CombatTelemetryAndSafeMathGuard.CritWindowReport;
import org.jfzr.redteam.guards.L058_FairPlayPolicyGuard.EnergyDecision;
import org.jfzr.redteam.guards.L058_HitRateAndAuditGuard.AttackProfile;
import org.jfzr.redteam.guards.L058_HitRateAndAuditGuard.AuditEnforcementResult;
import org.jfzr.redteam.guards.L058_HitRateAndAuditGuard.HitFilterResult;
import org.jfzr.session.Session;

/**
 * Unified, zero-duplication static wiring facade over the 5 merged L058 combat defense capsules
 * (VULN-1, VULN-3, VULN-4, VULN-6, VULN-7) for single-line production integration.
 */
public final class L058_UnifiedWiringFacadeGuard {

  private L058_UnifiedWiringFacadeGuard() {}

  // ==================== VULN-1: NPC 姿态与吸怪防线（委托 L058_NpcPoseGuard） ====================

  public static L058_NpcPoseGuard.Decision guardNpcPose(
      StageCombatState room,
      int npcSerial,
      double prevX,
      double prevY,
      double prevZ,
      double candX,
      double candY,
      double candZ) {
    return L058_NpcPoseGuard.verify(room, npcSerial, prevX, prevY, prevZ, candX, candY, candZ);
  }

  public static L058_NpcPoseGuard.Decision guardNpcPose(
      StageCombatState room, Session session, LootPositionCodec.Position sample) {
    return L058_NpcPoseGuard.verify(room, session, sample);
  }

  public static boolean isNpcPoseAllowed(
      StageCombatState room,
      int npcSerial,
      double prevX,
      double prevY,
      double prevZ,
      double candX,
      double candY,
      double candZ) {
    return guardNpcPose(room, npcSerial, prevX, prevY, prevZ, candX, candY, candZ).accepted();
  }

  public static boolean isNpcPoseAllowed(
      StageCombatState room, Session session, LootPositionCodec.Position sample) {
    return guardNpcPose(room, session, sample).accepted();
  }

  public static void registerNpcAnchor(
      StageCombatState room, int npcSerial, double x, double y, double z) {
    L058_NpcPoseGuard.registerAnchor(room, npcSerial, x, y, z);
  }

  public static void resetNpcRoom(StageCombatState room) {
    L058_NpcPoseGuard.resetRoom(room);
  }

  // ==================== VULN-3: 命中并发配额与掉包审计（委托 L058_HitRateAndAuditGuard） ====================

  public static byte[] filterProjectileHits(
      Session session, byte[] body, long nowNanos, Map<Integer, Vec> targetPositions) {
    Map<Integer, Vec> safePositions = targetPositions == null ? Map.of() : targetPositions;
    return L058_HitRateAndAuditGuard.filterProjectileHitRate(session, body, nowNanos, safePositions);
  }

  public static HitFilterResult evaluateProjectileHits(
      Session session,
      byte[] body,
      AttackProfile profile,
      Map<Integer, Vec> targetPositions,
      long nowNanos) {
    Map<Integer, Vec> safePositions = targetPositions == null ? Map.of() : targetPositions;
    return L058_HitRateAndAuditGuard.evaluateProjectileHitPacket(
        session, body, profile, safePositions, nowNanos);
  }

  public static AuditEnforcementResult escalateHitDropAudit(
      Session session,
      CombatActionRouter.HitDropAuditSnapshot snapshot,
      FairPlayEnforcementEngine engine,
      long nowMs) {
    return L058_HitRateAndAuditGuard.escalateHitDropAudit(session, snapshot, engine, nowMs);
  }

  public static int recordInvincibleFrame(Session session, long nowMs) {
    return L058_HitRateAndAuditGuard.recordInvincibleFrame(session, nowMs);
  }

  public static void clearHitRateSession(Session session) {
    L058_HitRateAndAuditGuard.clearSession(session);
  }

  // ==================== VULN-4: FairPlay 默认执法与真实能量校验（委托 L058_FairPlayPolicyGuard） ====================

  public static boolean isReportEnforceEnabled() {
    return L058_FairPlayPolicyGuard.isReportEnforceEnabled();
  }

  public static boolean isReportEnforceEnabled(String propValue) {
    return L058_FairPlayPolicyGuard.isReportEnforceEnabled(propValue);
  }

  public static boolean isFairPlayEnforceEnabled(boolean tuningDefault) {
    return L058_FairPlayPolicyGuard.isEnforcementEnabled(tuningDefault);
  }

  public static boolean isFairPlayEnforceEnabled(String propValue, boolean tuningDefault) {
    return L058_FairPlayPolicyGuard.isEnforcementEnabled(propValue, tuningDefault);
  }

  public static EnergyDecision evaluateSkillEnergy(
      long currentEnergy, long maxEnergy, long cost, long elapsedMs, long regenPerSec) {
    return L058_FairPlayPolicyGuard.evaluateSkillEnergy(
        currentEnergy, maxEnergy, cost, elapsedMs, regenPerSec);
  }

  /**
   * Single-line helper for {@code FairPlayReportBridge.checkSkillCast} using the session's real
   * current MP and {@code MaxMp} stat without ever replenishing {@code 1e9} virtual energy.
   */
  public static EnergyDecision evaluateSkillEnergyForSession(
      Session session, long cost, long elapsedMs, long regenPerSec) {
    if (session == null) {
      return L058_FairPlayPolicyGuard.evaluateSkillEnergy(-1L, 0L, cost, 0L, 0L);
    }
    Map<String, Double> stats = session.actorStatusValues();
    double rawCurrent = session.combatPlayerMp();
    double rawMax = stats == null ? Double.NaN : stats.getOrDefault("MaxMp", 0.0);
    if (!Double.isFinite(rawCurrent) || !Double.isFinite(rawMax) || rawCurrent < 0.0 || rawMax < 0.0) {
      return L058_FairPlayPolicyGuard.evaluateSkillEnergy(-1L, 0L, cost, 0L, 0L);
    }
    long currentMp = Math.round(rawCurrent);
    long maxMp = Math.round(rawMax);
    return L058_FairPlayPolicyGuard.evaluateSkillEnergy(
        currentMp, maxMp, cost, elapsedMs, regenPerSec);
  }

  // ==================== VULN-6: 3D 几何与防相消校验（委托 L058_EncounterGeometry3DGuard） ====================

  public static boolean isValidPose(double x, double z, double dx, double dz) {
    return L058_EncounterGeometry3DGuard.isValidPose(x, z, dx, dz);
  }

  public static boolean isValidPose(double x, double y, double z, double dx, double dz) {
    return L058_EncounterGeometry3DGuard.isValidPose(x, y, z, dx, dz);
  }

  public static double compute3DTravel(double dx, double dy, double dz) {
    return L058_EncounterGeometry3DGuard.compute3DTravel(dx, dy, dz);
  }

  public static boolean canAfford3DTravel(
      double availableCredit, double dx, double dy, double dz) {
    return L058_EncounterGeometry3DGuard.canAfford3DTravel(availableCredit, dx, dy, dz);
  }

  public static boolean isWithinVerticalBackWindow(double attackerY, double defenderY) {
    return L058_EncounterGeometry3DGuard.isWithinVerticalBackWindow(attackerY, defenderY);
  }

  public static boolean isWithinVerticalBackWindow(
      double attackerY, double defenderY, double maxDeltaY) {
    return L058_EncounterGeometry3DGuard.isWithinVerticalBackWindow(
        attackerY, defenderY, maxDeltaY);
  }

  public static boolean isBehind3D(
      EncounterGeometry.Pose attacker,
      double attackerY,
      EncounterGeometry.Pose defender,
      double defenderY) {
    return L058_EncounterGeometry3DGuard.isBehind3D(attacker, attackerY, defender, defenderY);
  }

  public static boolean isBehind3D(
      EncounterGeometry.Pose attacker,
      double attackerY,
      EncounterGeometry.Pose defender,
      double defenderY,
      double maxDeltaY) {
    return L058_EncounterGeometry3DGuard.isBehind3D(
        attacker, attackerY, defender, defenderY, maxDeltaY);
  }

  // ==================== VULN-7: 鞭尸遥测与防溢出安全数学（委托 L058_CombatTelemetryAndSafeMathGuard） ====================

  public static CorpseHitReport recordCorpseHit(
      int attackerSerial, int targetSerial, long deathNanos, long hitNanos) {
    return L058_CombatTelemetryAndSafeMathGuard.shared()
        .recordCorpseHit(attackerSerial, targetSerial, deathNanos, hitNanos);
  }

  public static CorpseHitReport recordCorpseHit(
      L058_CombatTelemetryAndSafeMathGuard guard,
      int attackerSerial,
      int targetSerial,
      long deathNanos,
      long hitNanos) {
    L058_CombatTelemetryAndSafeMathGuard target =
        guard == null ? L058_CombatTelemetryAndSafeMathGuard.shared() : guard;
    return target.recordCorpseHit(attackerSerial, targetSerial, deathNanos, hitNanos);
  }

  public static long safeHealAfter(long expected, long deltaHp, long maxAllowed) {
    return L058_CombatTelemetryAndSafeMathGuard.safeHealAfter(expected, deltaHp, maxAllowed);
  }

  public static CritWindowReport recordCritOutcome(int charId, boolean crit, double expectedRate) {
    return L058_CombatTelemetryAndSafeMathGuard.shared()
        .recordCritOutcome(charId, crit, expectedRate);
  }

  public static void clearCorpseTarget(int attackerSerial, int targetSerial) {
    L058_CombatTelemetryAndSafeMathGuard.shared().clearTarget(attackerSerial, targetSerial);
  }

  public static void resetTelemetry() {
    L058_CombatTelemetryAndSafeMathGuard.shared().reset();
  }
}
