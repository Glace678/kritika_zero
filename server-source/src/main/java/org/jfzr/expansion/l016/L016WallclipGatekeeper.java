// 【模块职责】执行 L016 密室前置状态机、冷启动零信任锚定、单步瞬移拦截、SweptColliderCCD 连续穿墙扫描与单调时钟违规冷却风控闭环。
// 【上游入口与下游输出】L016MovementAndLocationGate 提交移动与 0xD67A 请求；输出 GateResult 并向 FairPlayReportBridge 上报 GEOMETRY 违规。
// 【线程模型与不变量】按 (runKey, sessionId) 隔离会话状态，使用有界 ConcurrentHashMap + 单调时钟 TTL 惰性淘汰与单会话 synchronized 串行读写；默认强制生效，不依赖 P9 开关。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整冷启动锚定、单调时钟节流或容量上限后必须运行 L016WallclipGatekeeperTest。

package org.jfzr.expansion.l016;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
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
  public static final int DEFAULT_MAX_SESSION_STATES = 8_192;
  public static final int DEFAULT_MAX_RUN_UNLOCKED_KEYS = 4_096;
  public static final long DEFAULT_ENTRY_TTL_MS = 30L * 60_000L;
  private static final double MAX_DT_SECONDS = 1.0;

  /**
   * Read-only callback for resolving an authoritative sector spawn anchor (e.g. via {@code
   * StagePortals.spawn}) when a session has no previously verified anchor in the sector.
   */
  @FunctionalInterface
  public interface SpawnAnchorResolver {
    float[] resolveSpawn(Session session, String stageId, String sectorId);
  }

  public enum GateDecision {
    ALLOW,
    DENY_INVALID_COORDS,
    DENY_COOLDOWN,
    DENY_UNANCHORED_COLD_START,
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
    long lastSampleEffectiveMs;
    final Set<String> unlockedPrerequisites = new HashSet<>();
    long cooldownUntilEffectiveMs = Long.MIN_VALUE;
    boolean hasReported;
    long lastReportEffectiveMs;
    boolean clockInitialized;
    long effectiveMs;
    long lastParamMs;
    long lastMonoMs;
    volatile long lastAccessMonoNanos;

    SessionGateState(long nowMonoNanos) {
      this.lastAccessMonoNanos = nowMonoNanos;
    }
  }

  private static final class RunUnlockEntry {
    final Set<String> keys = ConcurrentHashMap.newKeySet();
    volatile long lastAccessMonoNanos;

    RunUnlockEntry(long nowMonoNanos) {
      this.lastAccessMonoNanos = nowMonoNanos;
    }
  }

  private final L016SecretRoomBarrierRegistry registry;
  private final double maxSpeedPerSec;
  private final double stepTolerance;
  private final long violationCooldownMs;
  private final long reportThrottleMs;
  private final SpawnAnchorResolver spawnAnchorResolver;
  private final LongSupplier monotonicNanosSource;
  private final int maxSessionStates;
  private final int maxRunUnlockedKeys;
  private final long entryTtlNanos;
  private final ConcurrentHashMap<String, SessionGateState> sessionStates =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, RunUnlockEntry> runUnlockedKeys =
      new ConcurrentHashMap<>();

  public L016WallclipGatekeeper(L016SecretRoomBarrierRegistry registry) {
    this(
        registry,
        DEFAULT_MAX_SPEED_PER_SEC,
        DEFAULT_STEP_TOLERANCE,
        DEFAULT_VIOLATION_COOLDOWN_MS,
        DEFAULT_REPORT_THROTTLE_MS,
        null,
        System::nanoTime,
        DEFAULT_MAX_SESSION_STATES,
        DEFAULT_MAX_RUN_UNLOCKED_KEYS,
        DEFAULT_ENTRY_TTL_MS);
  }

  public L016WallclipGatekeeper(
      L016SecretRoomBarrierRegistry registry, SpawnAnchorResolver spawnAnchorResolver) {
    this(
        registry,
        DEFAULT_MAX_SPEED_PER_SEC,
        DEFAULT_STEP_TOLERANCE,
        DEFAULT_VIOLATION_COOLDOWN_MS,
        DEFAULT_REPORT_THROTTLE_MS,
        spawnAnchorResolver,
        System::nanoTime,
        DEFAULT_MAX_SESSION_STATES,
        DEFAULT_MAX_RUN_UNLOCKED_KEYS,
        DEFAULT_ENTRY_TTL_MS);
  }

  public L016WallclipGatekeeper(
      L016SecretRoomBarrierRegistry registry,
      double maxSpeedPerSec,
      double stepTolerance,
      long violationCooldownMs,
      long reportThrottleMs) {
    this(
        registry,
        maxSpeedPerSec,
        stepTolerance,
        violationCooldownMs,
        reportThrottleMs,
        null,
        System::nanoTime,
        DEFAULT_MAX_SESSION_STATES,
        DEFAULT_MAX_RUN_UNLOCKED_KEYS,
        DEFAULT_ENTRY_TTL_MS);
  }

  public L016WallclipGatekeeper(
      L016SecretRoomBarrierRegistry registry,
      double maxSpeedPerSec,
      double stepTolerance,
      long violationCooldownMs,
      long reportThrottleMs,
      SpawnAnchorResolver spawnAnchorResolver,
      LongSupplier monotonicNanosSource,
      int maxSessionStates,
      int maxRunUnlockedKeys,
      long entryTtlMs) {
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
    if (maxSessionStates <= 0 || maxRunUnlockedKeys <= 0) {
      throw new IllegalArgumentException("capacity limits must be positive");
    }
    if (entryTtlMs <= 0L) {
      throw new IllegalArgumentException("entryTtlMs must be positive");
    }
    this.maxSpeedPerSec = maxSpeedPerSec;
    this.stepTolerance = stepTolerance;
    this.violationCooldownMs = violationCooldownMs;
    this.reportThrottleMs = reportThrottleMs;
    this.spawnAnchorResolver = spawnAnchorResolver;
    this.monotonicNanosSource =
        monotonicNanosSource == null ? System::nanoTime : monotonicNanosSource;
    this.maxSessionStates = maxSessionStates;
    this.maxRunUnlockedKeys = maxRunUnlockedKeys;
    this.entryTtlNanos = Math.multiplyExact(entryTtlMs, 1_000_000L);
  }

  public L016SecretRoomBarrierRegistry registry() {
    return registry;
  }

  public int trackedSessionStateCount() {
    return sessionStates.size();
  }

  public int trackedRunCount() {
    return runUnlockedKeys.size();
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
    long nowMono = monotonicNanosSource.getAsLong();
    RunUnlockEntry existing = runUnlockedKeys.get(runKey);
    if (existing == null && runUnlockedKeys.size() >= maxRunUnlockedKeys) {
      evictRunUnlockedKeys(nowMono);
    }
    RunUnlockEntry entry =
        runUnlockedKeys.computeIfAbsent(runKey, ignored -> new RunUnlockEntry(nowMono));
    entry.lastAccessMonoNanos = nowMono;
    entry.keys.add(prerequisiteKey);
  }

  public void syncAuthorizedAnchor(
      Session session, String stageId, String sectorId, float[] spawnPos, long nowMs) {
    if (session == null || !FairPlayReportBridge.isWithinBounds(spawnPos)) {
      return;
    }
    long nowMono = monotonicNanosSource.getAsLong();
    String runKey = resolveRunKey(session, stageId);
    SessionGateState state = stateFor(runKey, session, nowMono);
    synchronized (state) {
      long effectiveNowMs = advanceEffectiveClock(state, nowMs, nowMono);
      state.stageId = safeText(stageId);
      state.sectorId = safeText(sectorId);
      state.lastVerifiedAnchor = new Vec(spawnPos[0], spawnPos[1], spawnPos[2]);
      state.lastSampleEffectiveMs = effectiveNowMs;
      state.lastAccessMonoNanos = nowMono;
      syncUnlockedKeys(runKey, state, nowMono);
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
    long nowMono = monotonicNanosSource.getAsLong();
    String runKey = resolveRunKey(session, stageId);
    SessionGateState state = stateFor(runKey, session, nowMono);
    synchronized (state) {
      state.lastAccessMonoNanos = nowMono;
      long effectiveNowMs = advanceEffectiveClock(state, nowMs, nowMono);
      syncUnlockedKeys(runKey, state, nowMono);
      return evaluateLocked(
          db, session, state, stageId, sectorId, pos, effectiveNowMs, advanceAnchor);
    }
  }

  private GateResult evaluateLocked(
      Database db,
      Session session,
      SessionGateState state,
      String stageId,
      String sectorId,
      float[] pos,
      long effectiveNowMs,
      boolean advanceAnchor) {
    if (!FairPlayReportBridge.isWithinBounds(pos)) {
      return rejectWithPenalty(
          db, session, state, GateDecision.DENY_INVALID_COORDS, "", -1, effectiveNowMs);
    }
    Vec target = new Vec(pos[0], pos[1], pos[2]);
    if (effectiveNowMs < state.cooldownUntilEffectiveMs) {
      return rejectDuringCooldown(db, session, state, effectiveNowMs);
    }
    GateResult sweepFailure =
        checkDisplacementAndSweep(db, session, state, stageId, sectorId, target, effectiveNowMs);
    if (sweepFailure != null) {
      return sweepFailure;
    }
    Optional<SecretRoomDefinition> lockedRoom =
        registry.findLockedRoomContaining(stageId, sectorId, target, state.unlockedPrerequisites);
    if (lockedRoom.isPresent()) {
      return rejectWithPenalty(
          db,
          session,
          state,
          GateDecision.DENY_LOCKED_ROOM,
          lockedRoom.get().roomId(),
          -1,
          effectiveNowMs);
    }
    if (advanceAnchor) {
      state.stageId = stageId;
      state.sectorId = sectorId;
      state.lastVerifiedAnchor = target;
      state.lastSampleEffectiveMs = Math.max(state.lastSampleEffectiveMs, effectiveNowMs);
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
      long effectiveNowMs) {
    boolean sameSector = stageId.equals(state.stageId) && sectorId.equals(state.sectorId);
    Vec origin;
    double maxAllowedStep;
    if (sameSector && state.lastVerifiedAnchor != null) {
      origin = state.lastVerifiedAnchor;
      long dtMs = Math.max(0L, effectiveNowMs - state.lastSampleEffectiveMs);
      double dtSec = Math.min(dtMs / 1000.0, MAX_DT_SECONDS);
      maxAllowedStep = dtSec * maxSpeedPerSec + stepTolerance;
    } else {
      origin = resolveColdStartSpawn(session, stageId, sectorId);
      if (origin == null) {
        return rejectWithPenalty(
            db, session, state, GateDecision.DENY_UNANCHORED_COLD_START, "", -1, effectiveNowMs);
      }
      maxAllowedStep = stepTolerance;
    }
    Vec delta = target.minus(origin);
    if (delta.length() > maxAllowedStep) {
      return rejectWithPenalty(
          db, session, state, GateDecision.DENY_WALLCLIP, "", -1, effectiveNowMs);
    }
    List<SweptColliderCCD.Box> barriers =
        registry.activeClosedBarriers(stageId, sectorId, state.unlockedPrerequisites);
    SweptColliderCCD.Hit hit =
        SweptColliderCCD.first(origin, delta, L016SecretRoomBarrierRegistry.HULL, barriers);
    if (hit != null) {
      return rejectWithPenalty(
          db, session, state, GateDecision.DENY_WALLCLIP, "", hit.id(), effectiveNowMs);
    }
    return null;
  }

  private Vec resolveColdStartSpawn(Session session, String stageId, String sectorId) {
    if (spawnAnchorResolver == null) {
      return null;
    }
    try {
      float[] spawn = spawnAnchorResolver.resolveSpawn(session, stageId, sectorId);
      if (!FairPlayReportBridge.isWithinBounds(spawn)) {
        return null;
      }
      return new Vec(spawn[0], spawn[1], spawn[2]);
    } catch (RuntimeException failure) {
      log.warn("[l016] spawn anchor resolver error: {}", failure.getMessage());
      return null;
    }
  }

  private long advanceEffectiveClock(SessionGateState state, long paramNowMs, long nowMonoNanos) {
    long monoMs = nowMonoNanos / 1_000_000L;
    if (!state.clockInitialized) {
      state.clockInitialized = true;
      state.effectiveMs = Math.max(0L, paramNowMs);
      state.lastParamMs = paramNowMs;
      state.lastMonoMs = monoMs;
      return state.effectiveMs;
    }
    long monoDeltaMs = Math.max(0L, monoMs - state.lastMonoMs);
    long paramDeltaMs = Math.max(0L, paramNowMs - state.lastParamMs);
    state.effectiveMs += Math.max(monoDeltaMs, paramDeltaMs);
    state.lastParamMs = paramNowMs;
    state.lastMonoMs = monoMs;
    return state.effectiveMs;
  }

  private GateResult rejectDuringCooldown(
      Database db, Session session, SessionGateState state, long effectiveNowMs) {
    boolean reported = reportIfAllowed(db, session, state, effectiveNowMs);
    return GateResult.deny(GateDecision.DENY_COOLDOWN, "", -1, reported);
  }

  private GateResult rejectWithPenalty(
      Database db,
      Session session,
      SessionGateState state,
      GateDecision decision,
      String roomId,
      int hitBoxId,
      long effectiveNowMs) {
    long nextCooldown = effectiveNowMs + violationCooldownMs;
    if (nextCooldown > state.cooldownUntilEffectiveMs) {
      state.cooldownUntilEffectiveMs = nextCooldown;
    }
    boolean reported = reportIfAllowed(db, session, state, effectiveNowMs);
    return GateResult.deny(decision, roomId, hitBoxId, reported);
  }

  private boolean reportIfAllowed(
      Database db, Session session, SessionGateState state, long effectiveNowMs) {
    if (state.hasReported && (effectiveNowMs - state.lastReportEffectiveMs) < reportThrottleMs) {
      return false;
    }
    state.hasReported = true;
    state.lastReportEffectiveMs = effectiveNowMs;
    try {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return true;
    } catch (RuntimeException failure) {
      log.warn("[l016] geometry violation report failed: {}", failure.getMessage());
      return false;
    }
  }

  private void syncUnlockedKeys(String runKey, SessionGateState state, long nowMonoNanos) {
    RunUnlockEntry entry = runUnlockedKeys.get(runKey);
    if (entry != null && !entry.keys.isEmpty()) {
      entry.lastAccessMonoNanos = nowMonoNanos;
      state.unlockedPrerequisites.addAll(entry.keys);
    }
  }

  private SessionGateState stateFor(String runKey, Session session, long nowMonoNanos) {
    String key = stateKey(runKey, resolveSessionId(session));
    SessionGateState existing = sessionStates.get(key);
    if (existing != null) {
      existing.lastAccessMonoNanos = nowMonoNanos;
      return existing;
    }
    if (sessionStates.size() >= maxSessionStates) {
      evictSessionStates(nowMonoNanos);
    }
    return sessionStates.computeIfAbsent(key, ignored -> new SessionGateState(nowMonoNanos));
  }

  private void evictSessionStates(long nowMonoNanos) {
    sessionStates
        .entrySet()
        .removeIf(e -> (nowMonoNanos - e.getValue().lastAccessMonoNanos) >= entryTtlNanos);
    int excess = sessionStates.size() - maxSessionStates + 1;
    if (excess <= 0) {
      return;
    }
    List<Map.Entry<String, Long>> snapshot = new ArrayList<>(sessionStates.size());
    for (Map.Entry<String, SessionGateState> entry : sessionStates.entrySet()) {
      snapshot.add(Map.entry(entry.getKey(), entry.getValue().lastAccessMonoNanos));
    }
    snapshot.sort(Comparator.comparingLong(Map.Entry::getValue));
    int toRemove = Math.min(excess, snapshot.size());
    for (int i = 0; i < toRemove; i++) {
      sessionStates.remove(snapshot.get(i).getKey());
    }
  }

  private void evictRunUnlockedKeys(long nowMonoNanos) {
    runUnlockedKeys
        .entrySet()
        .removeIf(e -> (nowMonoNanos - e.getValue().lastAccessMonoNanos) >= entryTtlNanos);
    int excess = runUnlockedKeys.size() - maxRunUnlockedKeys + 1;
    if (excess <= 0) {
      return;
    }
    List<Map.Entry<String, Long>> snapshot = new ArrayList<>(runUnlockedKeys.size());
    for (Map.Entry<String, RunUnlockEntry> entry : runUnlockedKeys.entrySet()) {
      snapshot.add(Map.entry(entry.getKey(), entry.getValue().lastAccessMonoNanos));
    }
    snapshot.sort(Comparator.comparingLong(Map.Entry::getValue));
    int toRemove = Math.min(excess, snapshot.size());
    for (int i = 0; i < toRemove; i++) {
      runUnlockedKeys.remove(snapshot.get(i).getKey());
    }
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
