// 【模块职责】维护服务端权威华丽度状态，检测假连击/SSS 背离、时钟异常与高频作弊轰炸，并转换标准风控信号上报。
// 【上游入口与下游输出】接收命中与客户端上报事件，经 L023StyleHitGate 门禁过滤；输出权威结算与兼容 FairPlayReportBridge 的 Signal 审计记录。
// 【线程模型与不变量】按 (characterId, runId) 隔离并同步会话状态，跨图/退图强清零；风控回调异常时降级内存审计，不阻塞战斗。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁信任客户端宣称连击或段位，保留 1~3 连击网络抖动容忍带；修改后运行 L023StyleRedTeamDefenseTest。

package org.jfzr.expansion.l023;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Authoritative style tracker, fake-combo/SSS divergence detector, and FairPlay risk-signal bridge.
 */
public final class L023StyleAntiCheatGuard {
  private static final Logger log = LoggerFactory.getLogger(L023StyleAntiCheatGuard.class);

  public static final int DEFAULT_COMBO_DIVERGENCE_THRESHOLD = 25;
  public static final int DEFAULT_RANK_SPAN_THRESHOLD = 3;
  public static final int JITTER_TOLERANCE_COMBO = 3;
  public static final int CORPSE_OR_ZERO_BURST_THRESHOLD = 5;
  public static final int COOLDOWN_BURST_THRESHOLD = 3;
  private static final int SKILL_WINDOW_SIZE = 6;
  private static final int MAX_AUDIT_HISTORY = 512;
  private static final double BASE_HIT_SCORE = 25.0;
  private static final double VARIETY_BONUS_SCORE = 15.0;
  private static final double DECAY_PER_SECOND = 40.0;
  private static final double DAMAGE_PENALTY_SCORE = 120.0;

  public enum StyleRank {
    D(0.0),
    C(100.0),
    B(250.0),
    A(450.0),
    S(700.0),
    SS(1000.0),
    SSS(1400.0);

    private final double minScore;

    StyleRank(double minScore) {
      this.minScore = minScore;
    }

    public static StyleRank fromScore(double score) {
      StyleRank[] values = values();
      for (int i = values.length - 1; i >= 0; i--) {
        if (score >= values[i].minScore) {
          return values[i];
        }
      }
      return D;
    }
  }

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

  private static final class StyleSessionState {
    final L023StyleHitGate hitGate = new L023StyleHitGate();
    final Deque<Integer> recentSkills = new ArrayDeque<>();
    double currentScore;
    double peakScore;
    int authoritativeCombo;
    int maxCombo;
    long lastUpdateMs = -1L;
    long lastClientReportMs = -1L;
    boolean noDamageIntact = true;
    int corpseOrZeroRejectBurst;
    int cooldownRejectBurst;
    int clockAnomalyCount;
  }

  private final Map<SessionKey, StyleSessionState> sessions = new ConcurrentHashMap<>();
  private final Deque<RiskAuditRecord> memoryAuditLedger = new ArrayDeque<>();
  private final Consumer<RiskAuditRecord> riskCallback;
  private final int comboDivergenceThreshold;
  private final int rankSpanThreshold;

  public L023StyleAntiCheatGuard() {
    this(null, DEFAULT_COMBO_DIVERGENCE_THRESHOLD, DEFAULT_RANK_SPAN_THRESHOLD);
  }

  public L023StyleAntiCheatGuard(Consumer<RiskAuditRecord> riskCallback) {
    this(riskCallback, DEFAULT_COMBO_DIVERGENCE_THRESHOLD, DEFAULT_RANK_SPAN_THRESHOLD);
  }

  public L023StyleAntiCheatGuard(
      Consumer<RiskAuditRecord> riskCallback, int comboDivergenceThreshold, int rankSpanThreshold) {
    if (comboDivergenceThreshold <= JITTER_TOLERANCE_COMBO || rankSpanThreshold < 2) {
      throw new IllegalArgumentException("invalid divergence thresholds");
    }
    this.riskCallback = riskCallback;
    this.comboDivergenceThreshold = comboDivergenceThreshold;
    this.rankSpanThreshold = rankSpanThreshold;
  }

  /** Bridges emitted audit records directly into FairPlayEnforcementEngine risk progression. */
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
    String safeRunId = normalizeRunId(runId);
    StyleSessionState state = sessionFor(characterId, safeRunId);
    synchronized (state) {
      L023StyleHitGate.GateResult gate = state.hitGate.evaluate(attempt, serverNowMs);
      if (!gate.accepted()) {
        RiskAuditRecord audit =
            handleRejectedHit(characterId, safeRunId, state, gate.rejectReason(), serverNowMs);
        return new HitEvaluation(gate, snapshotOf(state), audit);
      }
      applyAcceptedHit(state, attempt);
      return new HitEvaluation(gate, snapshotOf(state), null);
    }
  }

  public StyleSnapshot recordPlayerDamaged(long characterId, String runId) {
    StyleSessionState state = sessionFor(characterId, normalizeRunId(runId));
    synchronized (state) {
      state.noDamageIntact = false;
      state.currentScore = Math.max(0.0, state.currentScore - DAMAGE_PENALTY_SCORE);
      return snapshotOf(state);
    }
  }

  public SettlementResult reconcileClientReport(
      long characterId, String runId, int claimedCombo, StyleRank claimedRank,
      long clientTimestampMs, long serverNowMs) {
    String safeRunId = normalizeRunId(runId);
    StyleSessionState state = sessionFor(characterId, safeRunId);
    List<RiskAuditRecord> emitted = new ArrayList<>();
    synchronized (state) {
      boolean clockAnomaly = recordClockIfAnomalous(
          characterId, safeRunId, state, claimedCombo, claimedRank, clientTimestampMs, serverNowMs, emitted);
      StyleSnapshot snapshot = snapshotOf(state);
      boolean divergence = recordDivergenceIfHighRisk(
          characterId, safeRunId, claimedCombo, claimedRank, snapshot, serverNowMs, emitted);
      return new SettlementResult(snapshot, divergence, clockAnomaly, List.copyOf(emitted));
    }
  }

  public void onStageLeaveOrTransfer(long characterId, String runId) {
    StyleSessionState removed = sessions.remove(new SessionKey(characterId, normalizeRunId(runId)));
    if (removed != null) {
      synchronized (removed) {
        resetSessionState(removed);
      }
    }
  }

  public void onStageLeaveOrTransfer(long characterId) {
    for (SessionKey key : sessions.keySet()) {
      if (key.characterId() == characterId) {
        StyleSessionState removed = sessions.remove(key);
        if (removed != null) {
          synchronized (removed) {
            resetSessionState(removed);
          }
        }
      }
    }
  }

  public StyleSnapshot snapshot(long characterId, String runId) {
    StyleSessionState state = sessions.get(new SessionKey(characterId, normalizeRunId(runId)));
    if (state == null) {
      return emptySnapshot();
    }
    synchronized (state) {
      return snapshotOf(state);
    }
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
      long characterId, String runId, StyleSessionState state, int claimedCombo,
      StyleRank claimedRank, long clientTimestampMs, long serverNowMs,
      List<RiskAuditRecord> emitted) {
    if (!detectClientClockAnomaly(state, clientTimestampMs, serverNowMs)) {
      state.lastClientReportMs = clientTimestampMs;
      return false;
    }
    Signal signal = new Signal(Signal.Kind.CLOCK, 80, clientTimestampMs, serverNowMs, true);
    emitted.add(emitAudit(
        characterId, runId, ViolationType.CLOCK_ANOMALY, signal,
        claimedCombo, state.maxCombo, claimedRank, StyleRank.fromScore(state.peakScore),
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

  private void applyAcceptedHit(StyleSessionState state, L023StyleHitGate.HitAttempt attempt) {
    long nowMs = attempt.eventTimeMs();
    applyDecayIfExpired(state, nowMs);
    boolean novelSkill = !state.recentSkills.contains(attempt.skillId());
    state.currentScore += novelSkill ? BASE_HIT_SCORE + VARIETY_BONUS_SCORE : BASE_HIT_SCORE;
    state.peakScore = Math.max(state.peakScore, state.currentScore);
    state.authoritativeCombo++;
    state.maxCombo = Math.max(state.maxCombo, state.authoritativeCombo);
    if (state.recentSkills.size() >= SKILL_WINDOW_SIZE) {
      state.recentSkills.removeFirst();
    }
    state.recentSkills.addLast(attempt.skillId());
    state.lastUpdateMs = nowMs;
    state.corpseOrZeroRejectBurst = 0;
    state.cooldownRejectBurst = 0;
  }

  private void applyDecayIfExpired(StyleSessionState state, long nowMs) {
    if (state.lastUpdateMs < 0L || state.currentScore <= 0.0) {
      return;
    }
    long previousDeadline = state.lastUpdateMs + L023StyleHitGate.DECAY_GRACE_MS;
    if (nowMs <= previousDeadline) {
      return;
    }
    double decay = ((nowMs - previousDeadline) / 1000.0) * DECAY_PER_SECOND;
    state.currentScore = Math.max(0.0, state.currentScore - decay);
    if (state.currentScore == 0.0) {
      state.authoritativeCombo = 0;
    }
  }

  private RiskAuditRecord handleRejectedHit(
      long characterId, String runId, StyleSessionState state,
      L023StyleHitGate.RejectReason reason, long serverNowMs) {
    if (reason == L023StyleHitGate.RejectReason.CLOCK_ROLLBACK
        || reason == L023StyleHitGate.RejectReason.CLOCK_FUTURE) {
      state.clockAnomalyCount++;
      Signal sig = new Signal(Signal.Kind.CLOCK, 80, state.clockAnomalyCount, 0.0, true);
      return emitStateAudit(
          characterId, runId, state, ViolationType.CLOCK_ANOMALY, sig, serverNowMs,
          "hit gate clock anomaly: " + reason);
    }
    if (reason == L023StyleHitGate.RejectReason.COOLDOWN_VIOLATION) {
      state.cooldownRejectBurst++;
      if (state.cooldownRejectBurst < COOLDOWN_BURST_THRESHOLD) {
        return null;
      }
      int burst = state.cooldownRejectBurst;
      state.cooldownRejectBurst = 0;
      Signal sig = new Signal(Signal.Kind.COOLDOWN, 75, burst, COOLDOWN_BURST_THRESHOLD - 1.0, false);
      return emitStateAudit(
          characterId, runId, state, ViolationType.COOLDOWN_MACRO_SPAM, sig, serverNowMs,
          "repeated out-of-cooldown skill macro spam");
    }
    if (isCorpseOrZeroReason(reason)) {
      state.corpseOrZeroRejectBurst++;
      if (state.corpseOrZeroRejectBurst < CORPSE_OR_ZERO_BURST_THRESHOLD) {
        return null;
      }
      int burst = state.corpseOrZeroRejectBurst;
      state.corpseOrZeroRejectBurst = 0;
      Signal sig = new Signal(Signal.Kind.RATE, 70, burst, CORPSE_OR_ZERO_BURST_THRESHOLD - 1.0, false);
      return emitStateAudit(
          characterId, runId, state, ViolationType.CORPSE_OR_DUMMY_BOMBING, sig, serverNowMs,
          "repeated corpse/dummy/zero-damage grace-refresh bombing");
    }
    return null;
  }

  private static boolean isCorpseOrZeroReason(L023StyleHitGate.RejectReason reason) {
    return reason == L023StyleHitGate.RejectReason.DEAD_CORPSE
        || reason == L023StyleHitGate.RejectReason.INVULNERABLE_OR_DUMMY
        || reason == L023StyleHitGate.RejectReason.ZERO_OR_INVALID_DAMAGE;
  }

  private RiskAuditRecord emitStateAudit(
      long characterId, String runId, StyleSessionState state,
      ViolationType type, Signal signal, long serverNowMs, String summary) {
    StyleRank rank = StyleRank.fromScore(state.peakScore);
    return emitAudit(
        characterId, runId, type, signal, state.maxCombo, state.maxCombo, rank, rank, serverNowMs, summary);
  }

  private boolean detectClientClockAnomaly(
      StyleSessionState state, long clientTimestampMs, long serverNowMs) {
    if (clientTimestampMs < 0L || serverNowMs < 0L) {
      return true;
    }
    if (state.lastClientReportMs >= 0L && clientTimestampMs < state.lastClientReportMs) {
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

  private StyleSessionState sessionFor(long characterId, String runId) {
    return sessions.computeIfAbsent(
        new SessionKey(characterId, runId), ignored -> new StyleSessionState());
  }

  private static String normalizeRunId(String runId) {
    return runId == null ? "" : runId;
  }

  private static void resetSessionState(StyleSessionState state) {
    state.hitGate.reset();
    state.recentSkills.clear();
    state.currentScore = 0.0;
    state.peakScore = 0.0;
    state.authoritativeCombo = 0;
    state.maxCombo = 0;
    state.lastUpdateMs = -1L;
    state.lastClientReportMs = -1L;
    state.noDamageIntact = true;
    state.corpseOrZeroRejectBurst = 0;
    state.cooldownRejectBurst = 0;
    state.clockAnomalyCount = 0;
  }

  private static StyleSnapshot snapshotOf(StyleSessionState state) {
    return new StyleSnapshot(
        state.currentScore, state.peakScore, state.authoritativeCombo, state.maxCombo,
        StyleRank.fromScore(state.currentScore), StyleRank.fromScore(state.peakScore),
        state.hitGate.graceDeadlineMs(), state.noDamageIntact, state.recentSkills.size());
  }

  private static StyleSnapshot emptySnapshot() {
    return new StyleSnapshot(0.0, 0.0, 0, 0, StyleRank.D, StyleRank.D, 0L, true, 0);
  }
}
