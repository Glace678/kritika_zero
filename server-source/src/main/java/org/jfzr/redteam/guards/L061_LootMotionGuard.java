// 【模块职责】提供掉落拾取链路单包同角色去重、单调时钟位移令牌桶与独立移动违规冷却窗口。
// 【上游入口与下游输出】MonsterLootSync 与 FairPlayReportBridge 通过单行接线调用；输出去重位置列表、位移放行判定与移动违规态。
// 【线程模型与不变量】按 Session 弱引用映射并按状态实例加锁；单调纳秒时钟防回拨，非移动信号不可覆写移动违规冷却。
// 【安全修改指南（供人类与轻量 AI 阅读）】令牌桶速率须与原版移动及冲刺上限对齐；修改后复跑 L061_StageClearLootFuzzTest。

package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.session.Session;

/**
 * Isolated defense capsule against 0ms multi-step 0x1E82 loot-vacuum teleports and single-slot
 * FairPlay movement violation washout.
 */
public final class L061_LootMotionGuard {
  public static final double MAX_PLAYER_BURST_HORIZONTAL = 450.0;
  public static final double MAX_PLAYER_SPEED_HORIZONTAL = 1280.0;
  public static final double MAX_PLAYER_BURST_VERTICAL = 300.0;
  public static final double MAX_PLAYER_SPEED_VERTICAL = 600.0;
  public static final double MAX_REFILL_DT_SECONDS = 2.0;
  public static final long DEFAULT_VIOLATION_COOLDOWN_NANOS = 5_000_000_000L;

  private static final double EPSILON = 1e-6;
  private static final double NANOS_PER_SECOND = 1_000_000_000.0;

  private static final Map<Session, MotionState> STATES =
      Collections.synchronizedMap(new WeakHashMap<>());

  private static final class MotionState {
    int characterId;
    String runId;
    String sectorId;
    float[] lastPos;
    long lastNanos;
    double horizontalTokens = MAX_PLAYER_BURST_HORIZONTAL;
    double verticalTokens = MAX_PLAYER_BURST_VERTICAL;
    Signal.Kind violationKind;
    long violationUntilNanos;
    boolean violationActive;
  }

  private L061_LootMotionGuard() {}

  /**
   * Accepts at most one position sample per actorSerial within a single decoded packet, preserving
   * first-seen order so 0x1E82 cannot stack multiple displacement steps for the same actor.
   */
  public static List<LootPositionCodec.Position> filterSingleSamplePerActor(
      List<LootPositionCodec.Position> samples) {
    if (samples == null || samples.isEmpty()) {
      return List.of();
    }
    Set<Integer> seenSerials = new HashSet<>(samples.size());
    List<LootPositionCodec.Position> filtered = new ArrayList<>(samples.size());
    for (LootPositionCodec.Position sample : samples) {
      if (sample != null && seenSerials.add(sample.serial())) {
        filtered.add(sample);
      }
    }
    return List.copyOf(filtered);
  }

  /**
   * Refills horizontal/vertical displacement budgets using a monotonic nanosecond clock and
   * deducts the actual step distance. Rejects steps exceeding available tokens or during an active
   * movement violation window.
   */
  public static boolean tryAdvancePlayerTokenBucket(
      Session session, float[] candidate, long nowNanos) {
    if (session == null || !FairPlayReportBridge.isWithinBounds(candidate)) {
      return false;
    }
    MotionState state = stateFor(session);
    synchronized (state) {
      syncContext(state, session);
      if (isViolationActiveLocked(state, nowNanos)) {
        return false;
      }
      if (state.lastPos == null && seedInitialPositionLocked(state, session, candidate, nowNanos)) {
        return true;
      }
      return consumeStepLocked(state, candidate, nowNanos);
    }
  }

  /**
   * Records a movement-domain violation with the default cooldown window. Non-movement signal kinds
   * are ignored so skill/protocol checks can never overwrite or clear movement violation state.
   */
  public static void recordMovementViolation(Session session, Signal.Kind kind, long nowNanos) {
    recordMovementViolation(session, kind, nowNanos, DEFAULT_VIOLATION_COOLDOWN_NANOS);
  }

  /** Records a movement-domain violation with an explicit monotonic cooldown duration. */
  public static void recordMovementViolation(
      Session session, Signal.Kind kind, long nowNanos, long cooldownNanos) {
    if (session == null || !isMovementViolationKind(kind)) {
      return;
    }
    MotionState state = stateFor(session);
    synchronized (state) {
      syncContext(state, session);
      markViolationLocked(state, kind, nowNanos, cooldownNanos);
    }
  }

  /** Returns true while the session is inside an active movement violation cooldown window. */
  public static boolean hasActiveMovementViolation(Session session, long nowNanos) {
    if (session == null) {
      return false;
    }
    MotionState state = STATES.get(session);
    if (state == null) {
      return false;
    }
    synchronized (state) {
      syncContext(state, session);
      return isViolationActiveLocked(state, nowNanos);
    }
  }

  public static boolean isMovementViolationKind(Signal.Kind kind) {
    return kind == Signal.Kind.DISCONTINUITY
        || kind == Signal.Kind.SPEED
        || kind == Signal.Kind.GEOMETRY
        || kind == Signal.Kind.FLIGHT
        || kind == Signal.Kind.CLOCK;
  }

  public static float[] lastAcceptedPosition(Session session) {
    if (session == null) {
      return null;
    }
    MotionState state = STATES.get(session);
    if (state == null) {
      return null;
    }
    synchronized (state) {
      return state.lastPos == null ? null : state.lastPos.clone();
    }
  }

  public static void clear(Session session) {
    if (session != null) {
      STATES.remove(session);
    }
  }

  private static MotionState stateFor(Session session) {
    synchronized (STATES) {
      return STATES.computeIfAbsent(session, ignored -> new MotionState());
    }
  }

  private static void syncContext(MotionState state, Session session) {
    int characterId = session.characterId();
    String runId = session.dungeonRunId();
    String sectorId = session.combatSector();
    if (state.characterId != characterId) {
      state.characterId = characterId;
      state.runId = runId;
      state.sectorId = sectorId;
      resetMotionLocked(state);
      clearViolationLocked(state);
      return;
    }
    if (!Objects.equals(state.runId, runId) || !Objects.equals(state.sectorId, sectorId)) {
      state.runId = runId;
      state.sectorId = sectorId;
      resetMotionLocked(state);
    }
  }

  private static void resetMotionLocked(MotionState state) {
    state.lastPos = null;
    state.lastNanos = 0L;
    state.horizontalTokens = MAX_PLAYER_BURST_HORIZONTAL;
    state.verticalTokens = MAX_PLAYER_BURST_VERTICAL;
  }

  private static boolean seedInitialPositionLocked(
      MotionState state, Session session, float[] candidate, long nowNanos) {
    float[] scenePos = session.scenePosition();
    state.lastNanos = nowNanos;
    state.horizontalTokens = MAX_PLAYER_BURST_HORIZONTAL;
    state.verticalTokens = MAX_PLAYER_BURST_VERTICAL;
    if (FairPlayReportBridge.isWithinBounds(scenePos)) {
      state.lastPos = scenePos.clone();
      return false;
    }
    state.lastPos = candidate.clone();
    return true;
  }

  private static boolean consumeStepLocked(MotionState state, float[] candidate, long nowNanos) {
    long elapsedNanos = Math.max(0L, nowNanos - state.lastNanos);
    double dtSec = Math.min(MAX_REFILL_DT_SECONDS, elapsedNanos / NANOS_PER_SECOND);
    double availableH =
        Math.min(MAX_PLAYER_BURST_HORIZONTAL, state.horizontalTokens + MAX_PLAYER_SPEED_HORIZONTAL * dtSec);
    double availableV =
        Math.min(MAX_PLAYER_BURST_VERTICAL, state.verticalTokens + MAX_PLAYER_SPEED_VERTICAL * dtSec);
    double stepH = Math.hypot((double) candidate[0] - state.lastPos[0], (double) candidate[2] - state.lastPos[2]);
    double stepV = Math.abs((double) candidate[1] - state.lastPos[1]);

    if (!Double.isFinite(stepH)
        || !Double.isFinite(stepV)
        || stepH > availableH + EPSILON
        || stepV > availableV + EPSILON) {
      Signal.Kind kind = classifyExcess(stepH, stepV);
      markViolationLocked(state, kind, nowNanos, DEFAULT_VIOLATION_COOLDOWN_NANOS);
      return false;
    }

    state.horizontalTokens = Math.max(0.0, availableH - stepH);
    state.verticalTokens = Math.max(0.0, availableV - stepV);
    state.lastPos = candidate.clone();
    state.lastNanos = Math.max(state.lastNanos, nowNanos);
    return true;
  }

  private static Signal.Kind classifyExcess(double stepH, double stepV) {
    if (stepH > MAX_PLAYER_BURST_HORIZONTAL * 1.5 || stepV > MAX_PLAYER_BURST_VERTICAL * 1.5) {
      return Signal.Kind.DISCONTINUITY;
    }
    return Signal.Kind.SPEED;
  }

  private static void markViolationLocked(
      MotionState state, Signal.Kind kind, long nowNanos, long cooldownNanos) {
    long effectiveCooldown = Math.max(1L, cooldownNanos);
    long candidateUntil = nowNanos + effectiveCooldown;
    state.violationKind = kind;
    if (!state.violationActive || candidateUntil - state.violationUntilNanos > 0L) {
      state.violationUntilNanos = candidateUntil;
    }
    state.violationActive = true;
  }

  private static boolean isViolationActiveLocked(MotionState state, long nowNanos) {
    if (!state.violationActive) {
      return false;
    }
    if (nowNanos - state.violationUntilNanos < 0L) {
      return true;
    }
    clearViolationLocked(state);
    return false;
  }

  private static void clearViolationLocked(MotionState state) {
    state.violationActive = false;
    state.violationKind = null;
    state.violationUntilNanos = 0L;
  }
}
