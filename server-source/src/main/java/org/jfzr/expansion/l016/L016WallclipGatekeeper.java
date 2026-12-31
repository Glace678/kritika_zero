// 【模块职责】执行 L016 密室前置状态机、单步瞬移拦截、SweptColliderCCD 连续穿墙扫描与违规冷却风控闭环。
// 【上游入口与下游输出】L016MovementAndLocationGate 提交移动与 0xD67A 请求；输出 GateResult 并向 FairPlayReportBridge 上报 GEOMETRY 违规。
// 【线程模型与不变量】按 (runKey, sessionId) 隔离会话状态，使用 ConcurrentHashMap 与单会话 synchronized 串行读写；默认强制生效，不依赖 P9 开关。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整四段校验顺序、冷却窗或节流间隔后必须运行 L016WallclipGatekeeperTest。

package org.jfzr.expansion.l016;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016SecretRoomBarrierRegistry.SecretRoomDefinition;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Core secret-room access-control state machine and wallclip gatekeeper for L016. Runs
 * unconditionally without checking {@code jfzr.p9.enforceReports} or {@code jfzr.p9.physics}.
 */
public final class L016WallclipGatekeeper {
  private static final Logger log = LoggerFactory.getLogger(L016WallclipGatekeeper.class);

  public static final double DEFAULT_MAX_SPEED_PER_SEC = 1200.0;
  public static final double DEFAULT_STEP_TOLERANCE = 60.0;
  public static final long DEFAULT_VIOLATION_COOLDOWN_MS = 3_000L;
  public static final long DEFAULT_REPORT_THROTTLE_MS = 1_000L;
  private static final double MAX_DT_SECONDS = 1.0;

  public enum GateDecision {
    ALLOW,
    DENY_INVALID_COORDS,
    DENY_COOLDOWN,
    DENY_WALLCLIP,
    DENY_LOCKED_ROOM;

    public boolean allowed() {
      return this == ALLOW;
    }
  }

  public record GateResult(GateDecision decision, String roomId, int hitBoxId, boolean reported) {
    private static final GateResult ALLOWED = new GateResult(GateDecision.ALLOW, "", -1, false);

    public static GateResult allow() {
      return ALLOWED;
    }

    public static GateResult deny(
        GateDecision decision, String roomId, int hitBoxId, boolean reported) {
      String safeRoom = roomId == null ? "" : roomId;
      return new GateResult(decision, safeRoom, hitBoxId, reported);
    }

    public boolean allowed() {
      return decision.allowed();
    }
  }

  private static final class SessionGateState {
    String stageId = "";
    String sectorId = "";
    Vec lastVerifiedAnchor;
    long lastSampleMs;
    final Set<String> unlockedPrerequisites = new HashSet<>();
    long cooldownUntilMs = Long.MIN_VALUE;
    boolean hasReported;
    long lastReportMs;
  }

  private final L016SecretRoomBarrierRegistry registry;
  private final double maxSpeedPerSec;
  private final double stepTolerance;
  private final long violationCooldownMs;
  private final long reportThrottleMs;
  private final ConcurrentHashMap<String, SessionGateState> sessionStates =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Set<String>> runUnlockedKeys = new ConcurrentHashMap<>();

  public L016WallclipGatekeeper(L016SecretRoomBarrierRegistry registry) {
    this(
        registry,
        DEFAULT_MAX_SPEED_PER_SEC,
        DEFAULT_STEP_TOLERANCE,
        DEFAULT_VIOLATION_COOLDOWN_MS,
        DEFAULT_REPORT_THROTTLE_MS);
  }

  public L016WallclipGatekeeper(
      L016SecretRoomBarrierRegistry registry,
      double maxSpeedPerSec,
      double stepTolerance,
      long violationCooldownMs,
      long reportThrottleMs) {
    this.registry = Objects.requireNonNull(registry, "registry");
    if (!Double.isFinite(maxSpeedPerSec) || maxSpeedPerSec <= 0.0) {
      throw new IllegalArgumentException("maxSpeedPerSec must be positive");
    }
    if (!Double.isFinite(stepTolerance) || stepTolerance < 0.0) {
      throw new IllegalArgumentException("stepTolerance must be non-negative");
    }
    if (violationCooldownMs < 0L || reportThrottleMs < 0L) {
      throw new IllegalArgumentException("cooldown and throttle must be non-negative");
    }
    this.maxSpeedPerSec = maxSpeedPerSec;
    this.stepTolerance = stepTolerance;
    this.violationCooldownMs = violationCooldownMs;
    this.reportThrottleMs = reportThrottleMs;
  }

  public L016SecretRoomBarrierRegistry registry() {
    return registry;
  }

  public GateResult evaluateMovement(
      Database db, Session session, String stageId, String sectorId, float[] pos, long nowMs) {
    return evaluateInternal(db, session, stageId, sectorId, pos, nowMs, true);
  }

  public GateResult evaluateLocationEvent(
      Database db, Session session, String stageId, String sectorId, float[] pos, long nowMs) {
    return evaluateInternal(db, session, stageId, sectorId, pos, nowMs, false);
  }

  public void markPrerequisiteUnlocked(String runKey, String prerequisiteKey) {
    if (isBlank(runKey) || isBlank(prerequisiteKey)) {
      return;
    }
    runUnlockedKeys
        .computeIfAbsent(runKey, ignored -> ConcurrentHashMap.newKeySet())
        .add(prerequisiteKey);
  }

  public void syncAuthorizedAnchor(
      Session session, String stageId, String sectorId, float[] spawnPos, long nowMs) {
    if (session == null || !FairPlayReportBridge.isWithinBounds(spawnPos)) {
      return;
    }
    String runKey = resolveRunKey(session, stageId);
    SessionGateState state = stateFor(runKey, session);
    synchronized (state) {
      state.stageId = safeText(stageId);
      state.sectorId = safeText(sectorId);
      state.lastVerifiedAnchor = new Vec(spawnPos[0], spawnPos[1], spawnPos[2]);
      state.lastSampleMs = nowMs;
      syncUnlockedKeys(runKey, state);
    }
  }

  public void clearSession(Session session) {
    if (session == null) {
      return;
    }
    String suffix = "\0" + resolveSessionId(session);
    sessionStates.keySet().removeIf(key -> key.endsWith(suffix));
  }

  public void clearRun(String runKey) {
    if (isBlank(runKey)) {
      return;
    }
    runUnlockedKeys.remove(runKey);
    String prefix = runKey + "\0";
    sessionStates.keySet().removeIf(key -> key.startsWith(prefix));
  }

  public Optional<Vec> lastVerifiedAnchor(Session session, String stageId) {
    if (session == null) {
      return Optional.empty();
    }
    String key = stateKey(resolveRunKey(session, stageId), resolveSessionId(session));
    SessionGateState state = sessionStates.get(key);
    if (state == null) {
      return Optional.empty();
    }
    synchronized (state) {
      return Optional.ofNullable(state.lastVerifiedAnchor);
    }
  }

  private GateResult evaluateInternal(
      Database db,
      Session session,
      String stageId,
      String sectorId,
      float[] pos,
      long nowMs,
      boolean advanceAnchor) {
    if (session == null || session.villageEntry() || !registry.hasBarriers(stageId, sectorId)) {
      return GateResult.allow();
    }
    String runKey = resolveRunKey(session, stageId);
    SessionGateState state = stateFor(runKey, session);
    synchronized (state) {
      syncUnlockedKeys(runKey, state);
      return evaluateLocked(db, session, state, stageId, sectorId, pos, nowMs, advanceAnchor);
    }
  }

  private GateResult evaluateLocked(
      Database db,
      Session session,
      SessionGateState state,
      String stageId,
      String sectorId,
      float[] pos,
      long nowMs,
      boolean advanceAnchor) {
    if (!FairPlayReportBridge.isWithinBounds(pos)) {
      return rejectWithPenalty(db, session, state, GateDecision.DENY_INVALID_COORDS, "", -1, nowMs);
    }
    Vec target = new Vec(pos[0], pos[1], pos[2]);
    if (nowMs < state.cooldownUntilMs) {
      return rejectDuringCooldown(db, session, state, nowMs);
    }
    Optional<SecretRoomDefinition> lockedRoom =
        registry.findLockedRoomContaining(stageId, sectorId, target, state.unlockedPrerequisites);
    if (lockedRoom.isPresent() && FairPlayReportBridge.isHighRisk(session)) {
      return rejectWithPenalty(
          db, session, state, GateDecision.DENY_LOCKED_ROOM, lockedRoom.get().roomId(), -1, nowMs);
    }
    GateResult sweepFailure = checkDisplacementAndSweep(db, session, state, stageId, sectorId, target, nowMs);
    if (sweepFailure != null) {
      return sweepFailure;
    }
    if (lockedRoom.isPresent()) {
      return rejectWithPenalty(
          db, session, state, GateDecision.DENY_LOCKED_ROOM, lockedRoom.get().roomId(), -1, nowMs);
    }
    if (advanceAnchor) {
      state.stageId = stageId;
      state.sectorId = sectorId;
      state.lastVerifiedAnchor = target;
      state.lastSampleMs = Math.max(state.lastSampleMs, nowMs);
    }
    return GateResult.allow();
  }

  private GateResult checkDisplacementAndSweep(
      Database db,
      Session session,
      SessionGateState state,
      String stageId,
      String sectorId,
      Vec target,
      long nowMs) {
    boolean sameSector = stageId.equals(state.stageId) && sectorId.equals(state.sectorId);
    if (!sameSector || state.lastVerifiedAnchor == null) {
      return null;
    }
    Vec delta = target.minus(state.lastVerifiedAnchor);
    long dtMs = Math.max(0L, nowMs - state.lastSampleMs);
    double dtSec = Math.min(dtMs / 1000.0, MAX_DT_SECONDS);
    double maxAllowedStep = dtSec * maxSpeedPerSec + stepTolerance;
    if (delta.length() > maxAllowedStep) {
      return rejectWithPenalty(db, session, state, GateDecision.DENY_WALLCLIP, "", -1, nowMs);
    }
    List<SweptColliderCCD.Box> barriers =
        registry.activeClosedBarriers(stageId, sectorId, state.unlockedPrerequisites);
    SweptColliderCCD.Hit hit =
        SweptColliderCCD.first(
            state.lastVerifiedAnchor, delta, L016SecretRoomBarrierRegistry.HULL, barriers);
    if (hit != null) {
      return rejectWithPenalty(db, session, state, GateDecision.DENY_WALLCLIP, "", hit.id(), nowMs);
    }
    return null;
  }

  private GateResult rejectDuringCooldown(
      Database db, Session session, SessionGateState state, long nowMs) {
    boolean reported = reportIfAllowed(db, session, state, nowMs);
    return GateResult.deny(GateDecision.DENY_COOLDOWN, "", -1, reported);
  }

  private GateResult rejectWithPenalty(
      Database db,
      Session session,
      SessionGateState state,
      GateDecision decision,
      String roomId,
      int hitBoxId,
      long nowMs) {
    long nextCooldown = nowMs + violationCooldownMs;
    if (nextCooldown > state.cooldownUntilMs) {
      state.cooldownUntilMs = nextCooldown;
    }
    boolean reported = reportIfAllowed(db, session, state, nowMs);
    return GateResult.deny(decision, roomId, hitBoxId, reported);
  }

  private boolean reportIfAllowed(
      Database db, Session session, SessionGateState state, long nowMs) {
    if (state.hasReported && (nowMs - state.lastReportMs) < reportThrottleMs) {
      return false;
    }
    state.hasReported = true;
    state.lastReportMs = nowMs;
    try {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return true;
    } catch (RuntimeException failure) {
      log.warn("[l016] geometry violation report failed: {}", failure.getMessage());
      return false;
    }
  }

  private void syncUnlockedKeys(String runKey, SessionGateState state) {
    Set<String> unlocked = runUnlockedKeys.get(runKey);
    if (unlocked != null && !unlocked.isEmpty()) {
      state.unlockedPrerequisites.addAll(unlocked);
    }
  }

  private SessionGateState stateFor(String runKey, Session session) {
    String key = stateKey(runKey, resolveSessionId(session));
    return sessionStates.computeIfAbsent(key, ignored -> new SessionGateState());
  }

  private static String stateKey(String runKey, String sessionId) {
    return runKey + "\0" + sessionId;
  }

  private static String resolveRunKey(Session session, String stageId) {
    if (session != null && !isBlank(session.dungeonRunId())) {
      return session.dungeonRunId();
    }
    if (!isBlank(stageId)) {
      return stageId;
    }
    return "default-run";
  }

  private static String resolveSessionId(Session session) {
    if (session != null && !isBlank(session.id())) {
      return session.id();
    }
    return String.valueOf(System.identityHashCode(session));
  }

  private static String safeText(String value) {
    return value == null ? "" : value;
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
