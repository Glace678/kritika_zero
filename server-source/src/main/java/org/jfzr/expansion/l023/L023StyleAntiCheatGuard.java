/* 【模块职责】基于 L023 统一权威评分管道，检测假连击/SSS 背离、时钟异常与高频作弊轰炸，并输出标准风控信号。
 * 【上游入口与下游输出】委托 L023AuthoritativeStyleTracker 执行门禁、评分与衰减；输出权威结算与 FairPlay Signal 审计记录。
 * 【线程模型与不变量】按 (characterId, runId) 隔离并同步风控元数据，唯一使用 StyleDirectorEngine.StyleRank 与 [0,100] 标尺。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁另建独立分制或跳过读取前衰减；修改后运行全部 L023*Test。
 */

package org.jfzr.expansion.l023;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.GatedHitResult;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.GuardSnapshotView;
import org.jfzr.expansion.l023.L023HardenedStyleEvaluator.ActionCategory;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleRank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L023StyleAntiCheatGuard {
  private static final Logger log = LoggerFactory.getLogger(L023StyleAntiCheatGuard.class);

  public static final int DEFAULT_COMBO_DIVERGENCE_THRESHOLD = 25;
  public static final int DEFAULT_RANK_SPAN_THRESHOLD = 3;
  public static final int JITTER_TOLERANCE_COMBO = 3;
  public static final int CORPSE_OR_ZERO_BURST_THRESHOLD = 5;
  public static final int COOLDOWN_BURST_THRESHOLD = 3;
  private static final int MAX_AUDIT_HISTORY = 512;

  public enum ViolationType {
    FAKE_COMBO_OR_RANK_DIVERGENCE,
    CLOCK_ANOMALY,
    CORPSE_OR_DUMMY_BOMBING,
    COOLDOWN_MACRO_SPAM
  }

  public record RiskAuditRecord(
      long characterId,
      String runId,
      ViolationType violationType,
      Signal signal,
      int claimedCombo,
      int authoritativeCombo,
      StyleRank claimedRank,
      StyleRank authoritativeRank,
      long serverTimeMs,
      String summary) {}

  public record StyleSnapshot(
      double currentScore,
      double peakScore,
      int authoritativeCombo,
      int maxCombo,
      StyleRank currentRank,
      StyleRank peakRank,
      long graceDeadlineMs,
      boolean noDamageIntact,
      int recentSkillWindowSize) {}

  public record HitEvaluation(
      L023StyleHitGate.GateResult gateResult,
      StyleSnapshot snapshot,
      RiskAuditRecord auditRecord) {}

  public record SettlementResult(
      StyleSnapshot authoritative,
      boolean divergenceDetected,
      boolean clockAnomalyDetected,
      List<RiskAuditRecord> emittedAudits) {}

  private record SessionKey(long characterId, String runId) {}

  private static final class AntiCheatSessionMeta {
    long lastObservedServerMs = -1L;
    long lastClientReportMs = -1L;
    int corpseOrZeroRejectBurst;
    int cooldownRejectBurst;
    int clockAnomalyCount;
  }

  private final L023AuthoritativeStyleTracker tracker;
  private final Map<SessionKey, AntiCheatSessionMeta> sessions = new ConcurrentHashMap<>();
  private final Deque<RiskAuditRecord> memoryAuditLedger = new ArrayDeque<>();
  private final Consumer<RiskAuditRecord> riskCallback;
  private final int comboDivergenceThreshold;
  private final int rankSpanThreshold;

  public L023StyleAntiCheatGuard() {
    this(new L023AuthoritativeStyleTracker(), null,
        DEFAULT_COMBO_DIVERGENCE_THRESHOLD, DEFAULT_RANK_SPAN_THRESHOLD);
  }

  public L023StyleAntiCheatGuard(Consumer<RiskAuditRecord> riskCallback) {
    this(new L023AuthoritativeStyleTracker(), riskCallback,
        DEFAULT_COMBO_DIVERGENCE_THRESHOLD, DEFAULT_RANK_SPAN_THRESHOLD);
  }

  public L023StyleAntiCheatGuard(
      Consumer<RiskAuditRecord> riskCallback, int comboDivergenceThreshold, int rankSpanThreshold) {
    this(new L023AuthoritativeStyleTracker(), riskCallback,
        comboDivergenceThreshold, rankSpanThreshold);
  }

  public L023StyleAntiCheatGuard(
      L023AuthoritativeStyleTracker tracker,
      Consumer<RiskAuditRecord> riskCallback,
      int comboDivergenceThreshold,
      int rankSpanThreshold) {
    if (comboDivergenceThreshold <= JITTER_TOLERANCE_COMBO || rankSpanThreshold < 2) {
      throw new IllegalArgumentException("invalid divergence thresholds");
    }
    this.tracker = Objects.requireNonNull(tracker, "tracker");
    this.riskCallback = riskCallback;
    this.comboDivergenceThreshold = comboDivergenceThreshold;
    this.rankSpanThreshold = rankSpanThreshold;
  }

  public static Consumer<RiskAuditRecord> fairPlayEngineSink(
      FairPlayEnforcementEngine engine, Consumer<FairPlayEnforcementEngine.Decision> decisionSink) {
    Objects.requireNonNull(engine, "engine");
    return record -> {
      var decision =
          engine.assessMonotonic(record.characterId(), record.serverTimeMs(), record.signal());
      if (decisionSink != null) {
        decisionSink.accept(decision);
      }
    };
  }

  public HitEvaluation recordAuthoritativeHit(
      long characterId, String runId, L023StyleHitGate.HitAttempt attempt, long serverNowMs) {
    return recordAuthoritativeHit(characterId, runId, false, attempt, null, 0.0, serverNowMs);
  }

  public HitEvaluation recordAuthoritativeHit(
      long characterId,
      String runId,
      boolean villageEntry,
      L023StyleHitGate.HitAttempt attempt,
      ActionCategory category,
      double tacticalBonus,
      long serverNowMs) {
    String safeRunId = normalizeRunId(runId);
    AntiCheatSessionMeta meta = sessionFor(characterId, safeRunId);
    synchronized (meta) {
      advanceObservedServerMs(meta, serverNowMs);
      GatedHitResult result = tracker.recordGatedHit(
          characterId, safeRunId, villageEntry, attempt, category, tacticalBonus, serverNowMs);
      StyleSnapshot snapshot = toGuardSnapshot(result.view());
      if (!result.gateResult().accepted()) {
        RiskAuditRecord audit = handleRejectedHit(
            characterId, safeRunId, meta, snapshot, result.gateResult().rejectReason(), serverNowMs);
        return new HitEvaluation(result.gateResult(), snapshot, audit);
      }
      meta.corpseOrZeroRejectBurst = 0;
      meta.cooldownRejectBurst = 0;
      return new HitEvaluation(result.gateResult(), snapshot, null);
    }
  }

  public StyleSnapshot recordPlayerDamaged(long characterId, String runId) {
    String safeRunId = normalizeRunId(runId);
    AntiCheatSessionMeta meta = sessionFor(characterId, safeRunId);
    long nowMs;
    synchronized (meta) {
      nowMs = Math.max(0L, meta.lastObservedServerMs);
    }
    return recordPlayerDamaged(
        characterId, safeRunId, L023AuthoritativeStyleTracker.DEFAULT_DAMAGE_PENALTY, nowMs);
  }

  public StyleSnapshot recordPlayerDamaged(
      long characterId, String runId, double damageTaken, long serverNowMs) {
    String safeRunId = normalizeRunId(runId);
    AntiCheatSessionMeta meta = sessionFor(characterId, safeRunId);
    synchronized (meta) {
      advanceObservedServerMs(meta, serverNowMs);
      long nowNanos = L023StyleRunState.msToNanos(serverNowMs);
      tracker.recordPlayerDamaged(characterId, safeRunId, false, damageTaken, nowNanos);
      return toGuardSnapshot(tracker.snapshotView(characterId, safeRunId, false, nowNanos));
    }
  }

  public SettlementResult reconcileClientReport(
      long characterId,
      String runId,
      int claimedCombo,
      StyleRank claimedRank,
      long clientTimestampMs,
      long serverNowMs) {
    String safeRunId = normalizeRunId(runId);
    AntiCheatSessionMeta meta = sessionFor(characterId, safeRunId);
    List<RiskAuditRecord> emitted = new ArrayList<>();
    synchronized (meta) {
      advanceObservedServerMs(meta, serverNowMs);
      long nowNanos = L023StyleRunState.msToNanos(serverNowMs);
      StyleSnapshot snapshot =
          toGuardSnapshot(tracker.snapshotView(characterId, safeRunId, false, nowNanos));
      boolean clockAnomaly = recordClockIfAnomalous(
          characterId, safeRunId, meta, claimedCombo, claimedRank, snapshot,
          clientTimestampMs, serverNowMs, emitted);
      boolean divergence = recordDivergenceIfHighRisk(
          characterId, safeRunId, claimedCombo, claimedRank, snapshot, serverNowMs, emitted);
      return new SettlementResult(snapshot, divergence, clockAnomaly, List.copyOf(emitted));
    }
  }

  public void onStageLeaveOrTransfer(long characterId, String runId) {
    String safeRunId = normalizeRunId(runId);
    sessions.remove(new SessionKey(characterId, safeRunId));
    tracker.resetRun(characterId, safeRunId);
  }

  public void onStageLeaveOrTransfer(long characterId) {
    for (SessionKey key : sessions.keySet()) {
      if (key.characterId() == characterId) {
        sessions.remove(key);
      }
    }
    tracker.clearCharacter(characterId);
  }

  public StyleSnapshot snapshot(long characterId, String runId) {
    String safeRunId = normalizeRunId(runId);
    AntiCheatSessionMeta meta = sessions.get(new SessionKey(characterId, safeRunId));
    long nowMs = 0L;
    if (meta != null) {
      synchronized (meta) {
        nowMs = Math.max(0L, meta.lastObservedServerMs);
      }
    }
    return snapshot(characterId, safeRunId, nowMs);
  }

  public StyleSnapshot snapshot(long characterId, String runId, long serverNowMs) {
    String safeRunId = normalizeRunId(runId);
    long nowNanos = L023StyleRunState.msToNanos(serverNowMs);
    return toGuardSnapshot(tracker.snapshotView(characterId, safeRunId, false, nowNanos));
  }

  public List<RiskAuditRecord> memoryAuditRecords() {
    synchronized (memoryAuditLedger) {
      return List.copyOf(memoryAuditLedger);
    }
  }

  public int memoryAuditCount() {
    synchronized (memoryAuditLedger) {
      return memoryAuditLedger.size();
    }
  }

  private boolean recordClockIfAnomalous(
      long characterId, String runId, AntiCheatSessionMeta meta, int claimedCombo,
      StyleRank claimedRank, StyleSnapshot snapshot, long clientTimestampMs,
      long serverNowMs, List<RiskAuditRecord> emitted) {
    if (!detectClientClockAnomaly(meta, clientTimestampMs, serverNowMs)) {
      meta.lastClientReportMs = clientTimestampMs;
      return false;
    }
    Signal signal = new Signal(Signal.Kind.CLOCK, 80, clientTimestampMs, serverNowMs, true);
    emitted.add(emitAudit(
        characterId, runId, ViolationType.CLOCK_ANOMALY, signal,
        claimedCombo, snapshot.maxCombo(), claimedRank, snapshot.peakRank(),
        serverNowMs, "client report clock rollback or future timestamp"));
    return true;
  }

  private boolean recordDivergenceIfHighRisk(
      long characterId, String runId, int claimedCombo, StyleRank claimedRank,
      StyleSnapshot snapshot, long serverNowMs, List<RiskAuditRecord> emitted) {
    if (!isHighRiskDivergence(claimedCombo, claimedRank, snapshot)) {
      return false;
    }
    int comboGap = Math.max(0, claimedCombo - snapshot.maxCombo());
    int rankGap =
        claimedRank == null ? 0 : Math.max(0, claimedRank.ordinal() - snapshot.peakRank().ordinal());
    double observed = Math.max(comboGap, rankGap * 10.0);
    double allowed = Math.max(comboDivergenceThreshold, rankSpanThreshold);
    Signal signal = new Signal(Signal.Kind.SEQUENCE, 100, observed, allowed, true);
    emitted.add(emitAudit(
        characterId, runId, ViolationType.FAKE_COMBO_OR_RANK_DIVERGENCE, signal,
        claimedCombo, snapshot.maxCombo(), claimedRank, snapshot.peakRank(),
        serverNowMs, "claimed combo/rank diverges from authoritative state"));
    return true;
  }

  private RiskAuditRecord handleRejectedHit(
      long characterId, String runId, AntiCheatSessionMeta meta, StyleSnapshot snapshot,
      L023StyleHitGate.RejectReason reason, long serverNowMs) {
    if (reason == L023StyleHitGate.RejectReason.CLOCK_ROLLBACK
        || reason == L023StyleHitGate.RejectReason.CLOCK_FUTURE) {
      meta.clockAnomalyCount++;
      Signal sig = new Signal(Signal.Kind.CLOCK, 80, meta.clockAnomalyCount, 0.0, true);
      return emitStateAudit(
          characterId, runId, snapshot, ViolationType.CLOCK_ANOMALY, sig, serverNowMs,
          "hit gate clock anomaly: " + reason);
    }
    if (reason == L023StyleHitGate.RejectReason.COOLDOWN_VIOLATION) {
      return handleCooldownReject(characterId, runId, meta, snapshot, serverNowMs);
    }
    if (isCorpseOrZeroReason(reason)) {
      return handleCorpseOrZeroReject(characterId, runId, meta, snapshot, serverNowMs);
    }
    return null;
  }

  private RiskAuditRecord handleCooldownReject(
      long characterId, String runId, AntiCheatSessionMeta meta,
      StyleSnapshot snapshot, long serverNowMs) {
    meta.cooldownRejectBurst++;
    if (meta.cooldownRejectBurst < COOLDOWN_BURST_THRESHOLD) {
      return null;
    }
    int burst = meta.cooldownRejectBurst;
    meta.cooldownRejectBurst = 0;
    Signal sig = new Signal(Signal.Kind.COOLDOWN, 75, burst, COOLDOWN_BURST_THRESHOLD - 1.0, false);
    return emitStateAudit(
        characterId, runId, snapshot, ViolationType.COOLDOWN_MACRO_SPAM, sig, serverNowMs,
        "repeated out-of-cooldown skill macro spam");
  }

  private RiskAuditRecord handleCorpseOrZeroReject(
      long characterId, String runId, AntiCheatSessionMeta meta,
      StyleSnapshot snapshot, long serverNowMs) {
    meta.corpseOrZeroRejectBurst++;
    if (meta.corpseOrZeroRejectBurst < CORPSE_OR_ZERO_BURST_THRESHOLD) {
      return null;
    }
    int burst = meta.corpseOrZeroRejectBurst;
    meta.corpseOrZeroRejectBurst = 0;
    Signal sig = new Signal(Signal.Kind.RATE, 70, burst, CORPSE_OR_ZERO_BURST_THRESHOLD - 1.0, false);
    return emitStateAudit(
        characterId, runId, snapshot, ViolationType.CORPSE_OR_DUMMY_BOMBING, sig, serverNowMs,
        "repeated corpse/dummy/zero-damage grace-refresh bombing");
  }

  private static boolean isCorpseOrZeroReason(L023StyleHitGate.RejectReason reason) {
    return reason == L023StyleHitGate.RejectReason.DEAD_CORPSE
        || reason == L023StyleHitGate.RejectReason.INVULNERABLE_OR_DUMMY
        || reason == L023StyleHitGate.RejectReason.ZERO_OR_INVALID_DAMAGE;
  }

  private RiskAuditRecord emitStateAudit(
      long characterId, String runId, StyleSnapshot snapshot,
      ViolationType type, Signal signal, long serverNowMs, String summary) {
    return emitAudit(
        characterId, runId, type, signal, snapshot.maxCombo(), snapshot.maxCombo(),
        snapshot.peakRank(), snapshot.peakRank(), serverNowMs, summary);
  }

  private static boolean detectClientClockAnomaly(
      AntiCheatSessionMeta meta, long clientTimestampMs, long serverNowMs) {
    if (clientTimestampMs < 0L || serverNowMs < 0L) {
      return true;
    }
    if (meta.lastClientReportMs >= 0L && clientTimestampMs < meta.lastClientReportMs) {
      return true;
    }
    return serverNowMs <= Long.MAX_VALUE - L023StyleHitGate.MAX_CLOCK_AHEAD_MS
        && clientTimestampMs > serverNowMs + L023StyleHitGate.MAX_CLOCK_AHEAD_MS;
  }

  private boolean isHighRiskDivergence(
      int claimedCombo, StyleRank claimedRank, StyleSnapshot authoritative) {
    int comboGap = claimedCombo - authoritative.maxCombo();
    int rankGap =
        claimedRank == null ? 0 : claimedRank.ordinal() - authoritative.peakRank().ordinal();
    if (comboGap <= JITTER_TOLERANCE_COMBO && rankGap <= 1) {
      return false;
    }
    return comboGap >= comboDivergenceThreshold || rankGap >= rankSpanThreshold;
  }

  private RiskAuditRecord emitAudit(
      long characterId, String runId, ViolationType type, Signal signal,
      int claimedCombo, int authoritativeCombo, StyleRank claimedRank,
      StyleRank authoritativeRank, long serverNowMs, String summary) {
    RiskAuditRecord record = new RiskAuditRecord(
        characterId, runId, type, signal, claimedCombo, authoritativeCombo,
        claimedRank, authoritativeRank, serverNowMs, summary);
    synchronized (memoryAuditLedger) {
      if (memoryAuditLedger.size() >= MAX_AUDIT_HISTORY) {
        memoryAuditLedger.removeFirst();
      }
      memoryAuditLedger.addLast(record);
    }
    if (riskCallback != null) {
      try {
        riskCallback.accept(record);
      } catch (RuntimeException failure) {
        log.warn(
            "[l023-anticheat] risk callback failed, degraded to memory audit ledger: {}",
            failure.getMessage());
      }
    }
    return record;
  }

  private AntiCheatSessionMeta sessionFor(long characterId, String runId) {
    return sessions.computeIfAbsent(
        new SessionKey(characterId, runId), ignored -> new AntiCheatSessionMeta());
  }

  private static void advanceObservedServerMs(AntiCheatSessionMeta meta, long serverNowMs) {
    if (serverNowMs >= 0L && serverNowMs > meta.lastObservedServerMs) {
      meta.lastObservedServerMs = serverNowMs;
    }
  }

  private static String normalizeRunId(String runId) {
    return runId == null ? "" : runId.trim();
  }

  private static StyleSnapshot toGuardSnapshot(GuardSnapshotView view) {
    if (view == null || view.snapshot() == null || !view.snapshot().validRun()) {
      return emptySnapshot();
    }
    var s = view.snapshot();
    return new StyleSnapshot(
        s.currentScore(), s.peakScore(), s.comboCount(), s.peakCombo(),
        s.currentRank(), s.peakRank(), view.graceDeadlineMs(),
        s.noHitIntact(), view.recentSkillWindowSize());
  }

  private static StyleSnapshot emptySnapshot() {
    return new StyleSnapshot(0.0, 0.0, 0, 0, StyleRank.D, StyleRank.D, 0L, true, 0);
  }
}
