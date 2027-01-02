// 【模块职责】封装移动上行接收门控与权威坐标提交逻辑，阻断被拒超速坐标覆写 session.scenePosition。
// 【上游入口与下游输出】供 GameHandler 在调用 VillagePositionStream.onMovementUplink 后门控 P12CombatReports.recordVerifiedPositionSync，并输出拒收计数与风控摘要。
// 【线程模型与不变量】全内存按会话隔离，仅当移动流接收且令牌桶放行时才允许写入权威坐标；拒绝路径零坐标覆写副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动门控判定或风控摘要字段后复跑 L016LootPickupGuardTest 与 MovementValidationIsolationTest。

package org.jfzr.expansion.l016;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.expansion.l016.L016LootMotionTokenBucket.StepVerdict;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L016AuthoritativePositionGate {
  private static final Logger log = LoggerFactory.getLogger(L016AuthoritativePositionGate.class);
  public static final double DEFAULT_PICKUP_RADIUS = 450.0;
  public static final double DEFAULT_PICKUP_VERTICAL = 300.0;
  public static final int DEFAULT_MAX_TRACKED_RISK_STATES = 8192;
  public static final long DEFAULT_RISK_STATE_TTL_MS = 30L * 60_000L;
  private static final long MAX_SWEEP_INTERVAL_MS = 60_000L;

  private static final L016AuthoritativePositionGate SHARED =
      new L016AuthoritativePositionGate(L016LootMotionTokenBucket.shared());

  private final L016LootMotionTokenBucket tokenBucket;
  private final int maxTrackedRiskStates;
  private final long riskStateTtlMs;
  private final long sweepIntervalMs;
  private final ConcurrentHashMap<Long, RiskState> riskStates = new ConcurrentHashMap<>();
  private final AtomicLong lastSweepMs = new AtomicLong(Long.MIN_VALUE);

  public record CommitVerdict(
      boolean committed,
      String reason,
      float[] authoritativePos,
      long rejectionCount,
      StepVerdict stepVerdict) {}

  public record RiskSummary(
      long sessionKey,
      long rejectedCount,
      long lastRejectedMs,
      String lastReason,
      float[] lastAcceptedPos,
      float[] lastRejectedPos) {}

  private static final class RiskState {
    long rejectedCount;
    long lastRejectedMs;
    long lastTouchedMs;
    String lastReason = "NONE";
    float[] lastRejectedPos;

    RiskState(long nowMs) {
      this.lastTouchedMs = nowMs;
    }
  }

  public L016AuthoritativePositionGate(L016LootMotionTokenBucket tokenBucket) {
    this(tokenBucket, DEFAULT_MAX_TRACKED_RISK_STATES, DEFAULT_RISK_STATE_TTL_MS);
  }

  public L016AuthoritativePositionGate(
      L016LootMotionTokenBucket tokenBucket, int maxTrackedRiskStates, long riskStateTtlMs) {
    if (tokenBucket == null) {
      throw new IllegalArgumentException("tokenBucket must not be null");
    }
    if (maxTrackedRiskStates <= 0) {
      throw new IllegalArgumentException("maxTrackedRiskStates must be positive");
    }
    if (riskStateTtlMs <= 0L) {
      throw new IllegalArgumentException("riskStateTtlMs must be positive");
    }
    this.tokenBucket = tokenBucket;
    this.maxTrackedRiskStates = maxTrackedRiskStates;
    this.riskStateTtlMs = riskStateTtlMs;
    this.sweepIntervalMs = Math.min(MAX_SWEEP_INTERVAL_MS, Math.max(1L, riskStateTtlMs / 2L));
  }

  public static L016AuthoritativePositionGate shared() {
    return SHARED;
  }

  public L016LootMotionTokenBucket tokenBucket() {
    return tokenBucket;
  }

  public CommitVerdict dispatchAndCommit(
      Session session,
      VillagePositionStream stream,
      Packet packet,
      float[] candidatePos,
      long clientTs,
      long nowMs) {
    long sessionKey = L016LootMotionTokenBucket.sessionKeyOf(session);
    boolean movementAccepted = true;
    if (stream != null && session != null && packet != null) {
      stream.onMovementUplink(session, packet);
      movementAccepted = samePoint(session.scenePosition(), candidatePos);
    }
    return commitIfAccepted(sessionKey, session, candidatePos, clientTs, nowMs, movementAccepted);
  }

  public CommitVerdict commitIfAccepted(
      long sessionKey,
      Session session,
      float[] candidatePos,
      long clientTs,
      long nowMs,
      boolean movementAccepted) {
    if (!movementAccepted) {
      return recordRejection(
          sessionKey, session, candidatePos, nowMs, "MOVEMENT_STREAM_REJECTED", null);
    }
    StepVerdict step = tokenBucket.verifyAndConsumeStep(sessionKey, candidatePos, nowMs);
    if (!step.accepted()) {
      restoreAuthoritativePosition(sessionKey, session);
      return recordRejection(sessionKey, session, candidatePos, nowMs, step.reason(), step);
    }
    float[] committedPos = copyPoint(candidatePos);
    if (session != null) {
      P12CombatReports.recordVerifiedPositionSync(session, committedPos, clientTs);
    }
    return new CommitVerdict(true, "COMMITTED", committedPos, rejectionCount(sessionKey), step);
  }

  public boolean isPickupAuthorized(
      long sessionKey,
      float[] reportedPos,
      float[] lootPos,
      long nowMs,
      double maxPickupRadius,
      double maxPickupVertical) {
    if (!isValidPoint(reportedPos) || !isValidPoint(lootPos)) {
      return false;
    }
    StepVerdict preview = tokenBucket.previewStep(sessionKey, reportedPos, nowMs);
    if (!preview.accepted()) {
      recordRejection(sessionKey, null, reportedPos, nowMs, "PICKUP_" + preview.reason(), preview);
      return false;
    }
    float[] reference = tokenBucket.lastAcceptedPosition(sessionKey);
    float[] checkPos = reference != null ? reference : reportedPos;
    double horiz = Math.hypot((double) checkPos[0] - lootPos[0], (double) checkPos[2] - lootPos[2]);
    double vert = Math.abs((double) checkPos[1] - lootPos[1]);
    boolean withinRange =
        Double.isFinite(horiz)
            && Double.isFinite(vert)
            && horiz <= maxPickupRadius
            && vert <= maxPickupVertical;
    if (!withinRange) {
      recordRejection(sessionKey, null, reportedPos, nowMs, "PICKUP_OUT_OF_RANGE", preview);
    }
    return withinRange;
  }

  public void resetAuthoritativePosition(long sessionKey, float[] pos, long nowMs) {
    tokenBucket.resetAuthoritativePosition(sessionKey, pos, nowMs);
  }

  public void resetAuthoritativePosition(Session session, float[] pos, long nowMs) {
    if (session == null || !isValidPoint(pos)) {
      return;
    }
    float[] copied = copyPoint(pos);
    tokenBucket.resetAuthoritativePosition(
        L016LootMotionTokenBucket.sessionKeyOf(session), copied, nowMs);
    session.scenePosition(copied);
  }

  public void clearSession(long sessionKey) {
    tokenBucket.clearSession(sessionKey);
    riskStates.computeIfPresent(sessionKey, (key, state) -> null);
  }

  public int trackedRiskStateCount() {
    return riskStates.size();
  }

  public long rejectionCount(long sessionKey) {
    AtomicLong countRef = new AtomicLong(0L);
    riskStates.computeIfPresent(
        sessionKey,
        (key, state) -> {
          countRef.set(state.rejectedCount);
          return state;
        });
    return countRef.get();
  }

  public RiskSummary riskSummary(long sessionKey) {
    float[] lastAccepted = tokenBucket.lastAcceptedPosition(sessionKey);
    AtomicReference<RiskSummary> summaryRef = new AtomicReference<>();
    riskStates.computeIfPresent(
        sessionKey,
        (key, state) -> {
          float[] rejectedCopy =
              state.lastRejectedPos == null ? null : copyPoint(state.lastRejectedPos);
          summaryRef.set(
              new RiskSummary(
                  sessionKey,
                  state.rejectedCount,
                  state.lastRejectedMs,
                  state.lastReason,
                  lastAccepted,
                  rejectedCopy));
          return state;
        });
    RiskSummary summary = summaryRef.get();
    return summary != null
        ? summary
        : new RiskSummary(sessionKey, 0L, 0L, "NONE", lastAccepted, null);
  }

  private CommitVerdict recordRejection(
      long sessionKey,
      Session session,
      float[] candidatePos,
      long nowMs,
      String reason,
      StepVerdict step) {
    prepareRiskInsert(sessionKey, nowMs);
    AtomicLong countRef = new AtomicLong(0L);
    riskStates.compute(
        sessionKey,
        (key, existing) -> {
          RiskState state = existing == null ? new RiskState(nowMs) : existing;
          state.rejectedCount++;
          state.lastRejectedMs = nowMs;
          state.lastTouchedMs = Math.max(state.lastTouchedMs, nowMs);
          state.lastReason = reason;
          state.lastRejectedPos = isValidPoint(candidatePos) ? copyPoint(candidatePos) : null;
          countRef.set(state.rejectedCount);
          return state;
        });
    evictRiskOverflow(sessionKey);
    long count = countRef.get();
    float[] authoritative = authoritativePositionOf(sessionKey, session);
    log.warn(
        "[L016-fairplay] rejected position/pickup sessionKey={} reason={} count={}",
        sessionKey,
        reason,
        count);
    return new CommitVerdict(false, reason, authoritative, count, step);
  }

  private void prepareRiskInsert(long sessionKey, long nowMs) {
    maybeSweepRiskStates(nowMs);
    if (!riskStates.containsKey(sessionKey) && riskStates.size() >= maxTrackedRiskStates) {
      sweepExpiredRiskStates(nowMs);
      evictRiskUntilBelow(maxTrackedRiskStates, sessionKey);
    }
  }

  private void maybeSweepRiskStates(long nowMs) {
    long previous = lastSweepMs.get();
    if (previous == Long.MIN_VALUE) {
      lastSweepMs.compareAndSet(Long.MIN_VALUE, nowMs);
      return;
    }
    if (nowMs - previous < sweepIntervalMs) {
      return;
    }
    if (lastSweepMs.compareAndSet(previous, nowMs)) {
      sweepExpiredRiskStates(nowMs);
    }
  }

  private void sweepExpiredRiskStates(long nowMs) {
    for (Map.Entry<Long, RiskState> entry : riskStates.entrySet()) {
      Long key = entry.getKey();
      riskStates.computeIfPresent(
          key, (k, state) -> nowMs - state.lastTouchedMs >= riskStateTtlMs ? null : state);
    }
  }

  private void evictRiskOverflow(long protectedKey) {
    if (riskStates.size() > maxTrackedRiskStates) {
      evictRiskUntilBelow(maxTrackedRiskStates + 1, protectedKey);
    }
  }

  private void evictRiskUntilBelow(int targetExclusive, long protectedKey) {
    L016BoundedMapSupport.evictOldestUntilBelow(
        riskStates, maxTrackedRiskStates, targetExclusive, protectedKey, s -> s.lastTouchedMs);
  }

  private void restoreAuthoritativePosition(long sessionKey, Session session) {
    if (session == null) {
      return;
    }
    float[] lastAccepted = tokenBucket.lastAcceptedPosition(sessionKey);
    if (lastAccepted != null) {
      session.scenePosition(lastAccepted);
    }
  }

  private float[] authoritativePositionOf(long sessionKey, Session session) {
    float[] lastAccepted = tokenBucket.lastAcceptedPosition(sessionKey);
    if (lastAccepted != null) {
      return lastAccepted;
    }
    if (session == null) {
      return null;
    }
    float[] scenePos = session.scenePosition();
    return isValidPoint(scenePos) ? copyPoint(scenePos) : null;
  }

  private static boolean samePoint(float[] a, float[] b) {
    if (a == null || b == null || a.length < 3 || b.length < 3) {
      return false;
    }
    return Float.compare(a[0], b[0]) == 0
        && Float.compare(a[1], b[1]) == 0
        && Float.compare(a[2], b[2]) == 0;
  }

  private static boolean isValidPoint(float[] pos) {
    return pos != null && pos.length >= 3 && FairPlayReportBridge.isWithinBounds(pos);
  }

  private static float[] copyPoint(float[] pos) {
    return new float[] {pos[0], pos[1], pos[2]};
  }
}
