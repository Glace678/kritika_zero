// 【模块职责】封装全部三类移动上行（0xA8B2/0x66DC/0x1379）前置令牌桶门控、主干 VillagePositionStream 同步回滚、拾取零信任核验与 FairPlay 节流上报。
// 【上游入口与下游输出】供 GameHandler 门控三类移动上行与 P12CombatReports.recordVerifiedPositionSync，拒收时调用 VillagePositionStream.syncAuthoritativePosition 同步回滚并上报 FairPlayReportBridge。
// 【线程模型与不变量】纯内存有界 ConcurrentHashMap + 单调时钟 TTL 惰性淘汰，按会话隔离；拒绝路径同步回滚主干流与 scenePosition，零状态撕裂。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动门控顺序、回滚同步或拾取零信任逻辑后复跑 L016LootPickupGuardTest 与 MovementValidationIsolationTest。

package org.jfzr.expansion.l016;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016LootMotionTokenBucket.StepVerdict;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L016AuthoritativePositionGate {
  private static final Logger log = LoggerFactory.getLogger(L016AuthoritativePositionGate.class);
  public static final double DEFAULT_PICKUP_RADIUS = 450.0;
  public static final double DEFAULT_PICKUP_VERTICAL = 300.0;
  public static final long DEFAULT_REPORT_THROTTLE_MS = 1_000L;
  public static final int DEFAULT_MAX_RISK_STATES = 8_192;
  public static final long DEFAULT_ENTRY_TTL_MS = 30L * 60_000L;
  private static final int MAX_ACTION_PARAM_COUNT = 32;
  private static final int MAX_ACTION_WSTRING_CHARS = 128;

  private static final L016AuthoritativePositionGate SHARED =
      new L016AuthoritativePositionGate(L016LootMotionTokenBucket.shared());

  private final L016LootMotionTokenBucket tokenBucket;
  private final LongSupplier monotonicNanosSource;
  private final long reportThrottleNanos;
  private final int maxRiskStates;
  private final long entryTtlNanos;
  private final ConcurrentHashMap<Long, RiskState> riskStates = new ConcurrentHashMap<>();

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

  private enum StampKind {
    NONE,
    POSITION,
    ACTION
  }

  private record DecodedMovement(
      int opcode, float[] pos, long clientTs, StampKind stampKind, int stamp) {}

  private static final class RiskState {
    long rejectedCount;
    long lastRejectedMs;
    String lastReason = "NONE";
    float[] lastRejectedPos;
    boolean hasReported;
    long lastReportMonoNanos;
    boolean hasPositionStamp;
    int lastPositionStamp;
    boolean hasActionStamp;
    int lastActionStamp;
    volatile long lastAccessMonoNanos;

    RiskState(long nowMonoNanos) {
      this.lastAccessMonoNanos = nowMonoNanos;
    }
  }

  public L016AuthoritativePositionGate(L016LootMotionTokenBucket tokenBucket) {
    this(
        tokenBucket,
        System::nanoTime,
        DEFAULT_REPORT_THROTTLE_MS,
        DEFAULT_MAX_RISK_STATES,
        DEFAULT_ENTRY_TTL_MS);
  }

  public L016AuthoritativePositionGate(
      L016LootMotionTokenBucket tokenBucket,
      LongSupplier monotonicNanosSource,
      long reportThrottleMs,
      int maxRiskStates,
      long entryTtlMs) {
    if (tokenBucket == null) {
      throw new IllegalArgumentException("tokenBucket must not be null");
    }
    if (reportThrottleMs < 0L) {
      throw new IllegalArgumentException("reportThrottleMs must be non-negative");
    }
    if (maxRiskStates <= 0) {
      throw new IllegalArgumentException("maxRiskStates must be positive");
    }
    if (entryTtlMs <= 0L) {
      throw new IllegalArgumentException("entryTtlMs must be positive");
    }
    this.tokenBucket = tokenBucket;
    this.monotonicNanosSource =
        monotonicNanosSource == null ? System::nanoTime : monotonicNanosSource;
    this.reportThrottleNanos = Math.multiplyExact(reportThrottleMs, 1_000_000L);
    this.maxRiskStates = maxRiskStates;
    this.entryTtlNanos = Math.multiplyExact(entryTtlMs, 1_000_000L);
  }

  public static L016AuthoritativePositionGate shared() {
    return SHARED;
  }

  public L016LootMotionTokenBucket tokenBucket() {
    return tokenBucket;
  }

  public int trackedRiskStateCount() {
    return riskStates.size();
  }

  public CommitVerdict dispatchAndCommit(
      Session session,
      VillagePositionStream stream,
      Packet packet,
      float[] candidatePos,
      long clientTs,
      long nowMs) {
    return dispatchAndCommit(null, session, stream, packet, candidatePos, clientTs, nowMs);
  }

  public CommitVerdict dispatchAndCommit(
      Database db,
      Session session,
      VillagePositionStream stream,
      Packet packet,
      long nowMs) {
    return dispatchAndCommit(db, session, stream, packet, null, -1L, nowMs);
  }

  /**
   * Gates all three movement uplink opcodes ({@code 0xA8B2}, {@code 0x66DC}, {@code 0x1379}) by
   * pre-checking packet integrity, monotonic timestamps, and token-bucket budget before dispatching
   * to {@link VillagePositionStream#onMovementUplink}. On any rejection, explicitly rolls back both
   * {@code VillagePositionStream} and {@code session.scenePosition} via {@link
   * VillagePositionStream#syncAuthoritativePosition}.
   */
  public CommitVerdict dispatchAndCommit(
      Database db,
      Session session,
      VillagePositionStream stream,
      Packet packet,
      float[] candidatePos,
      long clientTs,
      long nowMs) {
    long sessionKey = L016LootMotionTokenBucket.sessionKeyOf(session);
    float[] effectivePos = candidatePos;
    long effectiveClientTs = clientTs;
    StampKind stampKind = StampKind.NONE;
    int stamp = 0;

    if (packet != null) {
      if (!VillagePositionStream.isMovementUplink(packet.opcode())) {
        syncAuthoritativeRollback(stream, sessionKey, session);
        return recordRejection(
            db, sessionKey, session, candidatePos, nowMs, "UNSUPPORTED_MOVEMENT_OPCODE", null);
      }
      DecodedMovement decoded = decodeAndValidateMovement(session, packet);
      if (decoded == null) {
        syncAuthoritativeRollback(stream, sessionKey, session);
        return recordRejection(
            db, sessionKey, session, candidatePos, nowMs, "MOVEMENT_STREAM_REJECTED", null);
      }
      effectivePos = decoded.pos();
      if (effectiveClientTs < 0L) {
        effectiveClientTs = decoded.clientTs();
      }
      stampKind = decoded.stampKind();
      stamp = decoded.stamp();
    }

    if (!isValidPoint(effectivePos)) {
      syncAuthoritativeRollback(stream, sessionKey, session);
      return recordRejection(
          db, sessionKey, session, effectivePos, nowMs, "INVALID_POSITION", null);
    }

    if (stream != null && session != null && packet != null) {
      if (!canStreamBroadcast(session) || !isTimestampMonotonic(sessionKey, stampKind, stamp)) {
        syncAuthoritativeRollback(stream, sessionKey, session);
        return recordRejection(
            db, sessionKey, session, effectivePos, nowMs, "MOVEMENT_STREAM_REJECTED", null);
      }
    }

    // 1. Pre-check token bucket before forwarding to VillagePositionStream.
    StepVerdict preview = tokenBucket.previewStep(sessionKey, effectivePos, nowMs);
    if (!preview.accepted()) {
      syncAuthoritativeRollback(stream, sessionKey, session);
      return recordRejection(
          db, sessionKey, session, effectivePos, nowMs, preview.reason(), preview);
    }

    // 2. Forward to VillagePositionStream and verify acceptance without samePoint false positives.
    if (stream != null && session != null && packet != null) {
      float[] beforePos = copyIfValid(session.scenePosition());
      int fanout = stream.onMovementUplink(session, packet);
      boolean streamAccepted = fanout > 0 || verifyStreamAccepted(beforePos, session.scenePosition(), effectivePos);
      if (!streamAccepted) {
        syncAuthoritativeRollback(stream, sessionKey, session);
        return recordRejection(
            db, sessionKey, session, effectivePos, nowMs, "MOVEMENT_STREAM_REJECTED", null);
      }
    }

    // 3. Consume token bucket step and commit authoritative position.
    StepVerdict step = tokenBucket.verifyAndConsumeStep(sessionKey, effectivePos, nowMs);
    if (!step.accepted()) {
      syncAuthoritativeRollback(stream, sessionKey, session);
      return recordRejection(db, sessionKey, session, effectivePos, nowMs, step.reason(), step);
    }

    recordAcceptedStamp(sessionKey, stampKind, stamp);
    float[] committedPos = copyPoint(effectivePos);
    if (session != null) {
      P12CombatReports.recordVerifiedPositionSync(session, committedPos, effectiveClientTs);
    }
    return new CommitVerdict(true, "COMMITTED", committedPos, rejectionCount(sessionKey), step);
  }

  public CommitVerdict commitIfAccepted(
      long sessionKey,
      Session session,
      float[] candidatePos,
      long clientTs,
      long nowMs,
      boolean movementAccepted) {
    return commitIfAccepted(
        null, sessionKey, session, null, candidatePos, clientTs, nowMs, movementAccepted);
  }

  public CommitVerdict commitIfAccepted(
      Database db,
      long sessionKey,
      Session session,
      VillagePositionStream stream,
      float[] candidatePos,
      long clientTs,
      long nowMs,
      boolean movementAccepted) {
    if (!movementAccepted) {
      syncAuthoritativeRollback(stream, sessionKey, session);
      return recordRejection(
          db, sessionKey, session, candidatePos, nowMs, "MOVEMENT_STREAM_REJECTED", null);
    }
    StepVerdict step = tokenBucket.verifyAndConsumeStep(sessionKey, candidatePos, nowMs);
    if (!step.accepted()) {
      syncAuthoritativeRollback(stream, sessionKey, session);
      return recordRejection(db, sessionKey, session, candidatePos, nowMs, step.reason(), step);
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
    return isPickupAuthorized(
        null, sessionKey, null, reportedPos, lootPos, nowMs, maxPickupRadius, maxPickupVertical);
  }

  public boolean isPickupAuthorized(
      Database db,
      Session session,
      float[] reportedPos,
      float[] lootPos,
      long nowMs,
      double maxPickupRadius,
      double maxPickupVertical) {
    long sessionKey = L016LootMotionTokenBucket.sessionKeyOf(session);
    return isPickupAuthorized(
        db, sessionKey, session, reportedPos, lootPos, nowMs, maxPickupRadius, maxPickupVertical);
  }

  private boolean isPickupAuthorized(
      Database db,
      long sessionKey,
      Session session,
      float[] reportedPos,
      float[] lootPos,
      long nowMs,
      double maxPickupRadius,
      double maxPickupVertical) {
    if (!isValidPoint(reportedPos) || !isValidPoint(lootPos)) {
      return false;
    }
    float[] reference = tokenBucket.lastAcceptedPosition(sessionKey);
    if (reference == null) {
      recordRejection(
          db, sessionKey, session, reportedPos, nowMs, "PICKUP_NO_AUTHORITATIVE_BASELINE", null);
      return false;
    }
    StepVerdict preview = tokenBucket.previewStep(sessionKey, reportedPos, nowMs);
    if (!preview.accepted()) {
      recordRejection(
          db, sessionKey, session, reportedPos, nowMs, "PICKUP_" + preview.reason(), preview);
      return false;
    }
    double horiz =
        Math.hypot((double) reference[0] - lootPos[0], (double) reference[2] - lootPos[2]);
    double vert = Math.abs((double) reference[1] - lootPos[1]);
    boolean withinRange =
        Double.isFinite(horiz)
            && Double.isFinite(vert)
            && horiz <= maxPickupRadius
            && vert <= maxPickupVertical;
    if (!withinRange) {
      recordRejection(db, sessionKey, session, reportedPos, nowMs, "PICKUP_OUT_OF_RANGE", preview);
    }
    return withinRange;
  }

  public void resetAuthoritativePosition(long sessionKey, float[] pos, long nowMs) {
    tokenBucket.resetAuthoritativePosition(sessionKey, pos, nowMs);
    resetStamps(sessionKey);
  }

  public void resetAuthoritativePosition(Session session, float[] pos, long nowMs) {
    resetAuthoritativePosition(session, null, pos, nowMs);
  }

  public void resetAuthoritativePosition(
      Session session, VillagePositionStream stream, float[] pos, long nowMs) {
    if (session == null || !isValidPoint(pos)) {
      return;
    }
    float[] copied = copyPoint(pos);
    long sessionKey = L016LootMotionTokenBucket.sessionKeyOf(session);
    tokenBucket.resetAuthoritativePosition(sessionKey, copied, nowMs);
    resetStamps(sessionKey);
    if (stream != null) {
      stream.syncAuthoritativePosition(session, copied);
    } else {
      session.scenePosition(copied);
    }
  }

  public void clearSession(long sessionKey) {
    tokenBucket.clearSession(sessionKey);
    riskStates.remove(sessionKey);
  }

  public void clearSession(Session session) {
    if (session != null) {
      clearSession(L016LootMotionTokenBucket.sessionKeyOf(session));
    }
  }

  public long rejectionCount(long sessionKey) {
    RiskState state = riskStates.get(sessionKey);
    if (state == null) {
      return 0L;
    }
    synchronized (state) {
      return state.rejectedCount;
    }
  }

  public RiskSummary riskSummary(long sessionKey) {
    RiskState state = riskStates.get(sessionKey);
    float[] lastAccepted = tokenBucket.lastAcceptedPosition(sessionKey);
    if (state == null) {
      return new RiskSummary(sessionKey, 0L, 0L, "NONE", lastAccepted, null);
    }
    synchronized (state) {
      float[] rejectedCopy =
          state.lastRejectedPos == null ? null : copyPoint(state.lastRejectedPos);
      return new RiskSummary(
          sessionKey,
          state.rejectedCount,
          state.lastRejectedMs,
          state.lastReason,
          lastAccepted,
          rejectedCopy);
    }
  }

  private CommitVerdict recordRejection(
      Database db,
      long sessionKey,
      Session session,
      float[] candidatePos,
      long nowMs,
      String reason,
      StepVerdict step) {
    long nowMono = monotonicNanosSource.getAsLong();
    RiskState state = riskStateFor(sessionKey, nowMono);
    long count;
    boolean shouldReport = false;
    synchronized (state) {
      state.lastAccessMonoNanos = nowMono;
      state.rejectedCount++;
      state.lastRejectedMs = nowMs;
      state.lastReason = reason;
      state.lastRejectedPos = isValidPoint(candidatePos) ? copyPoint(candidatePos) : null;
      count = state.rejectedCount;
      if (session != null
          && (!state.hasReported || (nowMono - state.lastReportMonoNanos) >= reportThrottleNanos)) {
        state.hasReported = true;
        state.lastReportMonoNanos = nowMono;
        shouldReport = true;
      }
    }
    if (shouldReport) {
      try {
        FairPlayReportBridge.recordGeometryViolation(db, session);
      } catch (RuntimeException failure) {
        log.warn("[L016-fairplay] recordGeometryViolation failed: {}", failure.getMessage());
      }
    }
    float[] authoritative = authoritativePositionOf(sessionKey, session);
    log.warn(
        "[L016-fairplay] rejected position/pickup sessionKey={} reason={} count={}",
        sessionKey,
        reason,
        count);
    return new CommitVerdict(false, reason, authoritative, count, step);
  }

  private void syncAuthoritativeRollback(
      VillagePositionStream stream, long sessionKey, Session session) {
    if (session == null) {
      return;
    }
    float[] lastAccepted = tokenBucket.lastAcceptedPosition(sessionKey);
    if (lastAccepted == null) {
      return;
    }
    if (stream != null) {
      stream.syncAuthoritativePosition(session, lastAccepted);
    } else {
      session.scenePosition(lastAccepted);
    }
  }

  private DecodedMovement decodeAndValidateMovement(Session session, Packet packet) {
    int opcode = packet.opcode();
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    int expectedSerial = session == null ? 0 : session.playerSerial();
    try {
      if (opcode == VillagePositionStream.OP_POSITION_SYNC) {
        var decoded = VillagePositionStream.decodePositionSync(body);
        if (expectedSerial > 0 && decoded.serial() != expectedSerial) {
          return null;
        }
        return new DecodedMovement(
            opcode,
            new float[] {decoded.x(), decoded.y(), decoded.z()},
            Integer.toUnsignedLong(decoded.timeStamp()),
            StampKind.POSITION,
            decoded.timeStamp());
      }
      if (opcode == VillagePositionStream.OP_ACTION_SYNC) {
        var decoded = VillagePositionStream.decodeActionSync(body);
        if (expectedSerial > 0 && decoded.serial() != expectedSerial) {
          return null;
        }
        if (!validActionParams(decoded.params())
            || !Float.isFinite(Float.intBitsToFloat(decoded.clientTime()))
            || !Float.isFinite(Float.intBitsToFloat(decoded.prevActionPlayTime()))) {
          return null;
        }
        return new DecodedMovement(
            opcode,
            new float[] {decoded.x(), decoded.y(), decoded.z()},
            Integer.toUnsignedLong(decoded.clientTime()),
            StampKind.ACTION,
            decoded.clientTime());
      }
      if (opcode == VillagePositionStream.OP_DIRECTION_SYNC) {
        var decoded = VillagePositionStream.decodeDirectionSync(body);
        if (expectedSerial > 0 && decoded.serial() != expectedSerial) {
          return null;
        }
        return new DecodedMovement(
            opcode,
            new float[] {decoded.x(), decoded.y(), decoded.z()},
            -1L,
            StampKind.NONE,
            0);
      }
      return null;
    } catch (IllegalArgumentException badWire) {
      return null;
    }
  }

  private static boolean validActionParams(Map<String, String> params) {
    if (params == null || params.isEmpty()) {
      return true;
    }
    if (params.size() > MAX_ACTION_PARAM_COUNT) {
      return false;
    }
    for (Map.Entry<String, String> entry : params.entrySet()) {
      String key = entry.getKey() == null ? "" : entry.getKey();
      String value = entry.getValue() == null ? "" : entry.getValue();
      if (key.length() > MAX_ACTION_WSTRING_CHARS || value.length() > MAX_ACTION_WSTRING_CHARS) {
        return false;
      }
    }
    return true;
  }

  private static boolean canStreamBroadcast(Session session) {
    return session != null
        && session.stage() == Stage.GAME
        && session.identityFrameSent()
        && session.characterId() > 0
        && session.playerSerial() != 0
        && !session.isRevoked();
  }

  private boolean isTimestampMonotonic(long sessionKey, StampKind kind, int stamp) {
    if (kind == StampKind.NONE) {
      return true;
    }
    RiskState state = riskStates.get(sessionKey);
    if (state == null) {
      return true;
    }
    synchronized (state) {
      if (kind == StampKind.POSITION && state.hasPositionStamp) {
        return (stamp - state.lastPositionStamp) >= 0;
      }
      if (kind == StampKind.ACTION && state.hasActionStamp) {
        return (stamp - state.lastActionStamp) >= 0;
      }
      return true;
    }
  }

  private void recordAcceptedStamp(long sessionKey, StampKind kind, int stamp) {
    if (kind == StampKind.NONE) {
      return;
    }
    long nowMono = monotonicNanosSource.getAsLong();
    RiskState state = riskStateFor(sessionKey, nowMono);
    synchronized (state) {
      state.lastAccessMonoNanos = nowMono;
      if (kind == StampKind.POSITION) {
        state.lastPositionStamp = stamp;
        state.hasPositionStamp = true;
      } else if (kind == StampKind.ACTION) {
        state.lastActionStamp = stamp;
        state.hasActionStamp = true;
      }
    }
  }

  private void resetStamps(long sessionKey) {
    RiskState state = riskStates.get(sessionKey);
    if (state == null) {
      return;
    }
    synchronized (state) {
      state.hasPositionStamp = false;
      state.hasActionStamp = false;
    }
  }

  private static boolean verifyStreamAccepted(
      float[] beforePos, float[] afterPos, float[] targetPos) {
    if (!coordsEqual(afterPos, targetPos)) {
      return false;
    }
    // If position moved to targetPos, stream definitely accepted. If beforePos == targetPos,
    // pre-checks above already verified broadcast eligibility, serial, action fields, and
    // monotonic timestamp, while distance is 0 (cannot trigger overspeed).
    return true;
  }

  private RiskState riskStateFor(long sessionKey, long nowMonoNanos) {
    RiskState existing = riskStates.get(sessionKey);
    if (existing != null) {
      existing.lastAccessMonoNanos = nowMonoNanos;
      return existing;
    }
    if (riskStates.size() >= maxRiskStates) {
      evictRiskStates(nowMonoNanos);
    }
    return riskStates.computeIfAbsent(sessionKey, ignored -> new RiskState(nowMonoNanos));
  }

  private void evictRiskStates(long nowMonoNanos) {
    riskStates
        .entrySet()
        .removeIf(e -> (nowMonoNanos - e.getValue().lastAccessMonoNanos) >= entryTtlNanos);
    int excess = riskStates.size() - maxRiskStates + 1;
    if (excess <= 0) {
      return;
    }
    List<Map.Entry<Long, Long>> snapshot = new ArrayList<>(riskStates.size());
    for (Map.Entry<Long, RiskState> entry : riskStates.entrySet()) {
      snapshot.add(Map.entry(entry.getKey(), entry.getValue().lastAccessMonoNanos));
    }
    snapshot.sort(Comparator.comparingLong(Map.Entry::getValue));
    int toRemove = Math.min(excess, snapshot.size());
    for (int i = 0; i < toRemove; i++) {
      riskStates.remove(snapshot.get(i).getKey());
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

  private static boolean coordsEqual(float[] a, float[] b) {
    if (a == null || b == null || a.length < 3 || b.length < 3) {
      return false;
    }
    return Float.compare(a[0], b[0]) == 0
        && Float.compare(a[1], b[1]) == 0
        && Float.compare(a[2], b[2]) == 0;
  }

  private static float[] copyIfValid(float[] pos) {
    return isValidPoint(pos) ? copyPoint(pos) : null;
  }

  private static boolean isValidPoint(float[] pos) {
    return pos != null && pos.length >= 3 && FairPlayReportBridge.isWithinBounds(pos);
  }

  private static float[] copyPoint(float[] pos) {
    return new float[] {pos[0], pos[1], pos[2]};
  }
}
