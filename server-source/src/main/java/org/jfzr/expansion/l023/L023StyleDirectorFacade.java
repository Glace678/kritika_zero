/* 【模块职责】L023 统一权威华丽度导演门面，收敛命中门禁、加固评分、受击扣分、空闲衰减对账与通关结算清零为单一入口。
 * 【上游入口与下游输出】供战斗路由、客户端上报对账与结算桥接一键调用；共享同一份 Tracker、AntiCheatGuard 与 SettlementBridge 运行态。
 * 【线程模型与不变量】线程安全；唯一采用 StyleDirectorEngine.StyleRank（D~SSS）与 [0.0, 100.0]、1500ms 宽限、12.0/s 衰减标尺。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止绕过门面或另建分制；变更后运行 L023UnifiedPipelineEndToEndRedTeamTest 与全部 L023*Test。
 */

package org.jfzr.expansion.l023;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import org.jfzr.balance.RunMetrics;
import org.jfzr.combat.SkillCast;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleEventType;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleSnapshot;
import org.jfzr.expansion.l023.L023HardenedStyleEvaluator.ActionCategory;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.HitEvaluation;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.RiskAuditRecord;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.SettlementResult;
import org.jfzr.expansion.l023.L023StyleHitGate.HitAttempt;
import org.jfzr.expansion.l023.L023StyleSettlementBridge.SettlementVerdict;
import org.jfzr.feature.zenith.StyleDirectorEngine;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleRank;
import org.jfzr.session.Session;

/**
 * Single authoritative facade unifying L023 hit gating, hardened style scoring, anti-cheat
 * reconciliation, settlement arbitration, and stage/run lifecycle cleanup.
 */
public final class L023StyleDirectorFacade {
  public static final double MIN_SCORE = StyleDirectorEngine.MIN_SCORE;
  public static final double MAX_SCORE = StyleDirectorEngine.MAX_SCORE;
  public static final long DECAY_GRACE_MS = StyleDirectorEngine.DECAY_GRACE_MS;
  public static final double DECAY_POINTS_PER_SEC = StyleDirectorEngine.DECAY_POINTS_PER_SEC;

  public record ReconciledSettlement(
      SettlementResult reconciliation, SettlementVerdict verdict) {}

  private static final L023StyleDirectorFacade SHARED =
      new L023StyleDirectorFacade(
          L023AuthoritativeStyleTracker.shared(),
          new L023StyleAntiCheatGuard(
              L023AuthoritativeStyleTracker.shared(),
              null,
              L023StyleAntiCheatGuard.DEFAULT_COMBO_DIVERGENCE_THRESHOLD,
              L023StyleAntiCheatGuard.DEFAULT_RANK_SPAN_THRESHOLD),
          L023StyleSettlementBridge.shared());

  private final L023AuthoritativeStyleTracker tracker;
  private final L023StyleAntiCheatGuard antiCheatGuard;
  private final L023StyleSettlementBridge settlementBridge;

  public L023StyleDirectorFacade() {
    this(null);
  }

  public L023StyleDirectorFacade(Consumer<RiskAuditRecord> riskCallback) {
    this.tracker = new L023AuthoritativeStyleTracker();
    this.antiCheatGuard =
        new L023StyleAntiCheatGuard(
            tracker,
            riskCallback,
            L023StyleAntiCheatGuard.DEFAULT_COMBO_DIVERGENCE_THRESHOLD,
            L023StyleAntiCheatGuard.DEFAULT_RANK_SPAN_THRESHOLD);
    this.settlementBridge = new L023StyleSettlementBridge(tracker);
  }

  public L023StyleDirectorFacade(
      L023AuthoritativeStyleTracker tracker,
      L023StyleAntiCheatGuard antiCheatGuard,
      L023StyleSettlementBridge settlementBridge) {
    this.tracker = Objects.requireNonNull(tracker, "tracker");
    this.antiCheatGuard = Objects.requireNonNull(antiCheatGuard, "antiCheatGuard");
    this.settlementBridge = Objects.requireNonNull(settlementBridge, "settlementBridge");
  }

  public static L023StyleDirectorFacade shared() {
    return SHARED;
  }

  // 1) 命中记录 (Hit recording through unified L023StyleHitGate -> L023HardenedStyleEvaluator)

  public HitEvaluation recordHit(
      long characterId, String runId, HitAttempt attempt, long serverNowMs) {
    return antiCheatGuard.recordAuthoritativeHit(
        characterId, runId, false, attempt, null, 0.0, serverNowMs);
  }

  public HitEvaluation recordHit(
      long characterId,
      String runId,
      HitAttempt attempt,
      ActionCategory category,
      long serverNowMs) {
    return antiCheatGuard.recordAuthoritativeHit(
        characterId, runId, false, attempt, category, 0.0, serverNowMs);
  }

  public HitEvaluation recordHit(
      long characterId,
      String runId,
      boolean villageEntry,
      HitAttempt attempt,
      ActionCategory category,
      double tacticalBonus,
      long serverNowMs) {
    return antiCheatGuard.recordAuthoritativeHit(
        characterId, runId, villageEntry, attempt, category, tacticalBonus, serverNowMs);
  }

  public StyleSnapshot recordSessionHit(
      Session session,
      SkillCast.Contact skill,
      double authoritativeDamage,
      boolean airborne,
      boolean toughnessBroken,
      boolean counter,
      boolean back,
      boolean exSkill,
      long nowNanos) {
    return tracker.recordSessionHit(
        session, skill, authoritativeDamage, airborne, toughnessBroken, counter, back, exSkill, nowNanos);
  }

  public StyleSnapshot recordEvent(
      long characterId,
      String runId,
      boolean villageEntry,
      StyleEventType type,
      int skillCode,
      long nowNanos) {
    return tracker.recordEvent(characterId, runId, villageEntry, type, skillCode, nowNanos);
  }

  // 2) 受击扣分 (Fail-closed damage penalty + permanent no-hit reset)

  public StyleSnapshot recordDamaged(
      long characterId, String runId, double damageTaken, long serverNowMs) {
    return recordDamaged(characterId, runId, false, damageTaken, serverNowMs);
  }

  public StyleSnapshot recordDamaged(
      long characterId, String runId, boolean villageEntry, double damageTaken, long serverNowMs) {
    return tracker.recordPlayerDamaged(
        characterId, runId, villageEntry, damageTaken, L023StyleRunState.msToNanos(serverNowMs));
  }

  public StyleSnapshot recordSessionDamaged(Session session, double damageTaken, long nowNanos) {
    return tracker.recordSessionDamaged(session, damageTaken, nowNanos);
  }

  // 3) 空闲/查询快照 (Read-before-decay monotonic snapshot)

  public StyleSnapshot snapshot(long characterId, String runId, long serverNowMs) {
    return snapshot(characterId, runId, false, serverNowMs);
  }

  public StyleSnapshot snapshot(
      long characterId, String runId, boolean villageEntry, long serverNowMs) {
    return tracker.snapshot(
        characterId, runId, villageEntry, L023StyleRunState.msToNanos(serverNowMs));
  }

  public StyleSnapshot snapshot(Session session, long nowNanos) {
    return tracker.snapshot(session, nowNanos);
  }

  // 4) 客户端结算对账与权威仲裁 (Client report reconciliation + settlement verdict arbitration)

  public SettlementResult reconcileClientReport(
      long characterId,
      String runId,
      int claimedCombo,
      StyleRank claimedRank,
      long clientTimestampMs,
      long serverNowMs) {
    return antiCheatGuard.reconcileClientReport(
        characterId, runId, claimedCombo, claimedRank, clientTimestampMs, serverNowMs);
  }

  public SettlementVerdict arbitrateSettlement(
      Session session, RunMetrics.Snapshot metrics, long nowNanos) {
    return settlementBridge.arbitrate(session, metrics, nowNanos);
  }

  public SettlementVerdict arbitrateSettlement(
      long characterId,
      String runId,
      boolean villageEntry,
      RunMetrics.Snapshot metrics,
      long nowNanos) {
    return settlementBridge.arbitrate(characterId, runId, villageEntry, metrics, nowNanos);
  }

  public ReconciledSettlement reconcileAndArbitrate(
      long characterId,
      String runId,
      int claimedCombo,
      StyleRank claimedRank,
      long clientTimestampMs,
      RunMetrics.Snapshot metrics,
      long serverNowMs) {
    SettlementResult reconciliation =
        antiCheatGuard.reconcileClientReport(
            characterId, runId, claimedCombo, claimedRank, clientTimestampMs, serverNowMs);
    SettlementVerdict verdict =
        settlementBridge.arbitrate(
            characterId, runId, false, metrics, L023StyleRunState.msToNanos(serverNowMs));
    return new ReconciledSettlement(reconciliation, verdict);
  }

  // 5) 副本退图/失败/跨图清零 (Unified cleanup across tracker, anti-cheat guard & settlement bridge)

  public void resetRun(long characterId, String runId) {
    antiCheatGuard.onStageLeaveOrTransfer(characterId, runId);
    tracker.resetRun(characterId, runId);
    settlementBridge.clearVerdict(characterId, runId);
  }

  public void clearCharacter(long characterId) {
    antiCheatGuard.onStageLeaveOrTransfer(characterId);
    tracker.clearCharacter(characterId);
    settlementBridge.clearCharacterVerdicts(characterId);
  }

  public void resetSession(Session session) {
    if (session == null) {
      return;
    }
    clearCharacter(session.characterId());
  }

  public L023AuthoritativeStyleTracker tracker() {
    return tracker;
  }

  public L023StyleAntiCheatGuard antiCheatGuard() {
    return antiCheatGuard;
  }

  public L023StyleSettlementBridge settlementBridge() {
    return settlementBridge;
  }

  public List<RiskAuditRecord> memoryAuditRecords() {
    return antiCheatGuard.memoryAuditRecords();
  }

  public int memoryAuditCount() {
    return antiCheatGuard.memoryAuditCount();
  }
}
