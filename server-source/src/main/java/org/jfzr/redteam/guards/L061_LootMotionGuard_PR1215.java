// 【模块职责】隔离 0x1E82 瞬移位置污染并维护独立移动违例冷却窗，阻断默认 FairPlay 灰度下的瞬移吸物。
// 【上游入口与下游输出】P12CombatReports.applyPositionSync 与 MonsterLootSync.pickup 调用；独立于 enforceReports 开关输出放行结论。
// 【线程模型与不变量】按 WeakHashMap<Session, MotionState> 同步隔离；违例冷却期内不受后续技能/回血等 OK 信号覆盖，仅权威传送重置。
// 【安全修改指南（供人类与轻量 AI 阅读）】切图/复活须调用 recordAuthoritativeAnchor 重置基线；修改后运行 L061_StageClearLootFuzzTest_PR1215。

package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;

public final class L061_LootMotionGuard_PR1215 {
  public static final double MAX_PLAYER_BURST_HORIZONTAL = 450.0;
  public static final double MAX_PLAYER_SPEED_HORIZONTAL = 1280.0;
  public static final double MAX_PLAYER_BURST_VERTICAL = 300.0;
  public static final double MAX_PLAYER_SPEED_VERTICAL = 600.0;
  public static final double MAX_MOTION_DT_SECONDS = 2.0;
  public static final long VIOLATION_COOLDOWN_MS = 10_000L;

  private static final Map<Session, MotionState> STATES =
      Collections.synchronizedMap(new WeakHashMap<>());

  public record Decision(boolean accepted, String reason, double horizontalDist, double verticalDist) {}

  private static final class MotionState {
    int characterId;
    String runId;
    String sectorId;
    float[] lastTrustedPos;
    long lastTrustedMs;
    long taintedUntilMs;
    String lastViolationReason = "";
  }

  private L061_LootMotionGuard_PR1215() {}

  public static void recordAuthoritativeAnchor(Session session, float[] pos, long nowMs) {
    if (session == null || !FairPlayReportBridge.isWithinBounds(pos)) {
      return;
    }
    MotionState state = stateFor(session);
    synchronized (state) {
      state.lastTrustedPos = pos.clone();
      state.lastTrustedMs = nowMs;
      state.taintedUntilMs = 0L;
      state.lastViolationReason = "";
    }
  }

  public static boolean acceptPositionSync(
      Session session, float[] candidatePos, Signal fairPlaySignal) {
    return observePositionSync(session, candidatePos, fairPlaySignal, System.currentTimeMillis())
        .accepted();
  }

  public static Decision observePositionSync(
      Session session, float[] candidatePos, Signal fairPlaySignal, long nowMs) {
    if (session == null || !FairPlayReportBridge.isWithinBounds(candidatePos)) {
      return new Decision(false, "OUT_OF_BOUNDS", Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);
    }
    MotionState state = stateFor(session);
    synchronized (state) {
      if (isMovementViolationSignal(fairPlaySignal)) {
        markTainted(state, "FAIRPLAY_" + fairPlaySignal.kind().name(), nowMs);
        return new Decision(false, state.lastViolationReason, 0.0, 0.0);
      }
      if (state.lastTrustedPos != null) {
        double hDist = planarDistance(state.lastTrustedPos, candidatePos);
        double vDist = Math.abs((double) candidatePos[1] - state.lastTrustedPos[1]);
        if (!isStepPlausible(state.lastTrustedMs, nowMs, hDist, vDist)) {
          markTainted(state, "TELEPORT_DISPLACEMENT", nowMs);
          return new Decision(false, "TELEPORT_DISPLACEMENT", hDist, vDist);
        }
      }
      state.lastTrustedPos = candidatePos.clone();
      state.lastTrustedMs = nowMs;
      return new Decision(true, "OK", 0.0, 0.0);
    }
  }

  public static boolean canPickupAt(Session session, float[] claimPos) {
    return authorizePickup(session, claimPos, System.currentTimeMillis()).accepted();
  }

  public static Decision authorizePickup(Session session, float[] claimPos, long nowMs) {
    if (session == null || !FairPlayReportBridge.isWithinBounds(claimPos)) {
      return new Decision(false, "OUT_OF_BOUNDS", Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);
    }
    MotionState state = stateFor(session);
    synchronized (state) {
      if (nowMs < state.taintedUntilMs) {
        return new Decision(false, "TAINTED:" + state.lastViolationReason, 0.0, 0.0);
      }
      if (state.lastTrustedPos != null) {
        double hDist = planarDistance(state.lastTrustedPos, claimPos);
        double vDist = Math.abs((double) claimPos[1] - state.lastTrustedPos[1]);
        if (!isStepPlausible(state.lastTrustedMs, nowMs, hDist, vDist)) {
          markTainted(state, "PICKUP_TELEPORT", nowMs);
          return new Decision(false, "PICKUP_TELEPORT", hDist, vDist);
        }
      }
      return new Decision(true, "OK", 0.0, 0.0);
    }
  }

  public static void clear(Session session) {
    if (session != null) {
      STATES.remove(session);
    }
  }

  private static boolean isMovementViolationSignal(Signal signal) {
    if (signal == null || signal.allowedEvent()) {
      return false;
    }
    Signal.Kind kind = signal.kind();
    return kind == Signal.Kind.DISCONTINUITY
        || kind == Signal.Kind.SPEED
        || kind == Signal.Kind.GEOMETRY
        || kind == Signal.Kind.FLIGHT;
  }

  private static void markTainted(MotionState state, String reason, long nowMs) {
    state.taintedUntilMs = Math.max(state.taintedUntilMs, nowMs + VIOLATION_COOLDOWN_MS);
    state.lastViolationReason = reason;
  }

  private static boolean isStepPlausible(long prevMs, long nowMs, double hDist, double vDist) {
    double dtSec = Math.min(MAX_MOTION_DT_SECONDS, Math.max(0.0, (nowMs - prevMs) / 1000.0));
    double maxH = MAX_PLAYER_BURST_HORIZONTAL + MAX_PLAYER_SPEED_HORIZONTAL * dtSec;
    double maxV = MAX_PLAYER_BURST_VERTICAL + MAX_PLAYER_SPEED_VERTICAL * dtSec;
    return Double.isFinite(hDist) && Double.isFinite(vDist) && hDist <= maxH && vDist <= maxV;
  }

  private static MotionState stateFor(Session session) {
    MotionState state = STATES.computeIfAbsent(session, ignored -> new MotionState());
    int charId = session.characterId();
    String runId = session.dungeonRunId();
    String sectorId = session.combatSector();
    synchronized (state) {
      if (state.characterId != charId
          || !Objects.equals(state.runId, runId)
          || !Objects.equals(state.sectorId, sectorId)) {
        state.characterId = charId;
        state.runId = runId;
        state.sectorId = sectorId;
        state.lastTrustedPos = null;
        state.lastTrustedMs = 0L;
        state.taintedUntilMs = 0L;
        state.lastViolationReason = "";
      }
    }
    return state;
  }

  private static double planarDistance(float[] a, float[] b) {
    return Math.hypot((double) b[0] - a[0], (double) b[2] - a[2]);
  }
}
