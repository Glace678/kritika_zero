/* 【模块职责】730 协议对齐的 R2 剧情演出有界会话锁防线胶囊，按 session.id() 维护有界并发旁路表并在演出期默认拒绝非白名单业务协议。
 * 【上游入口与下游输出】供 QuestCinematicDispatcher 命中剧本时加锁、FeatureCommandRouter 确认/跳过解锁、GameHandler.dispatchTarget 入口拦截与 onDisconnect 断线清理调用。
 * 【线程模型与不变量】内部采用有界 ConcurrentHashMap 与原子计数/限流器，多线程并发安全；强制 90s 默认 TTL 与硬上限防死锁，支持确定性时钟与系统属性紧急回退开关。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整白名单或 TTL 策略后必须执行 python3 server-source/build.py 与 L056_R2_CinematicWiringTest 全量 730 协议回归。
 */

package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L056_R2_CinematicWiringGuard {
  private static final Logger log = LoggerFactory.getLogger(L056_R2_CinematicWiringGuard.class);

  public static final String ENABLED_PROPERTY = "jfzr.l056.r2.cinematicLock.enabled";
  public static final String TTL_MS_PROPERTY = "jfzr.l056.r2.cinematicLockTtlMs";
  public static final String HARD_MAX_MS_PROPERTY = "jfzr.l056.r2.cinematicLockHardMaxMs";
  public static final String MAX_TRACKED_PROPERTY = "jfzr.l056.r2.maxTrackedSessions";
  public static final String AUDIT_WINDOW_MS_PROPERTY = "jfzr.l056.r2.auditLogWindowMs";

  public static final long DEFAULT_MAX_DURATION_MS =
      Math.max(1_000L, Long.getLong(TTL_MS_PROPERTY, 90_000L));
  public static final long HARD_MAX_DURATION_MS =
      Math.max(DEFAULT_MAX_DURATION_MS, Long.getLong(HARD_MAX_MS_PROPERTY, 180_000L));
  public static final int DEFAULT_MAX_TRACKED_SESSIONS =
      Math.max(64, Integer.getInteger(MAX_TRACKED_PROPERTY, 16_384));
  public static final long DEFAULT_AUDIT_WINDOW_MS =
      Math.max(0L, Long.getLong(AUDIT_WINDOW_MS_PROPERTY, 5_000L));
  private static final int MAX_AUDIT_TRACKED_OPCODES = 256;

  // Minimal cinematic control-frame whitelist (all Preparation.SESSION):
  // Heartbeat / keepalive
  public static final int OP_REQUEST_SERVER_TIME = 0xAA5B;
  public static final int OP_SESSION_ALIVE = 0x0A45;
  // Clean logoff
  public static final int OP_LOGOFF = 0x7B9C;
  // Cinematic / tutorial progress & skip/completion acknowledgement frames
  public static final int OP_SYNC_PROGRESS = 0x0B0C;
  public static final int OP_GUIDE_REPORT = 0xD04F;
  public static final int OP_QUEST_UPDATE_NOTICE = 0xEFDE;
  // Stage loading synchronization frames
  public static final int OP_STAGE_LOAD_REQUEST = 0xFE97;
  public static final int OP_STAGE_LOAD_REPORT = 0x8D5C;
  public static final int OP_ACTORS_LOADED = 0x9033;

  public static final Set<Integer> DEFAULT_WHITELIST =
      Set.of(
          OP_REQUEST_SERVER_TIME,
          OP_SESSION_ALIVE,
          OP_LOGOFF,
          OP_SYNC_PROGRESS,
          OP_GUIDE_REPORT,
          OP_QUEST_UPDATE_NOTICE,
          OP_STAGE_LOAD_REQUEST,
          OP_STAGE_LOAD_REPORT,
          OP_ACTORS_LOADED);

  private static final L056_R2_CinematicWiringGuard SHARED = new L056_R2_CinematicWiringGuard();

  public enum Reason {
    GUARD_DISABLED,
    NO_SESSION_KEY,
    NO_ACTIVE_LOCK,
    TTL_EXPIRED_AUTO_RELEASED,
    WHITELIST_ALLOWED,
    BLOCKED_DURING_CINEMATIC
  }

  public record LockState(
      String sessionId,
      String cueId,
      long enteredAtMs,
      long expiresAtMs,
      long clampedDurationMs) {
    public boolean isExpired(long nowMs) {
      return nowMs >= expiresAtMs;
    }

    public long remainingMs(long nowMs) {
      long delta = expiresAtMs - nowMs;
      return delta > 0L ? delta : 0L;
    }
  }

  public record Decision(
      boolean allowed,
      Reason reason,
      String sessionId,
      String cueId,
      int opcode,
      long remainingMs) {
    public String opcodeHex() {
      return String.format("0x%04X", opcode & 0xFFFF);
    }
  }

  private final ConcurrentHashMap<String, LockState> locks = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, AtomicLong> auditLastLogByOpcode =
      new ConcurrentHashMap<>();
  private final AtomicLong overflowAuditLastLogMs = new AtomicLong();
  private final LongSupplier clockMs;
  private final BooleanSupplier enabledSupplier;
  private final long defaultDurationMs;
  private final long hardMaxDurationMs;
  private final int maxTrackedSessions;
  private final long auditWindowMs;
  private final Set<Integer> whitelist;

  private final AtomicLong blockedCount = new AtomicLong();
  private final AtomicLong auditLoggedCount = new AtomicLong();
  private final AtomicLong expiredReleaseCount = new AtomicLong();
  private final AtomicLong explicitReleaseCount = new AtomicLong();
  private final AtomicLong disconnectReleaseCount = new AtomicLong();
  private final AtomicLong capacityEvictionCount = new AtomicLong();

  public L056_R2_CinematicWiringGuard() {
    this(
        System::currentTimeMillis,
        L056_R2_CinematicWiringGuard::isEnabledByProperty,
        DEFAULT_MAX_DURATION_MS,
        HARD_MAX_DURATION_MS,
        DEFAULT_MAX_TRACKED_SESSIONS,
        DEFAULT_AUDIT_WINDOW_MS,
        DEFAULT_WHITELIST);
  }

  public L056_R2_CinematicWiringGuard(
      LongSupplier clockMs,
      long defaultDurationMs,
      long hardMaxDurationMs,
      int maxTrackedSessions,
      Set<Integer> whitelist) {
    this(
        clockMs,
        L056_R2_CinematicWiringGuard::isEnabledByProperty,
        defaultDurationMs,
        hardMaxDurationMs,
        maxTrackedSessions,
        DEFAULT_AUDIT_WINDOW_MS,
        whitelist);
  }

  public L056_R2_CinematicWiringGuard(
      LongSupplier clockMs,
      BooleanSupplier enabledSupplier,
      long defaultDurationMs,
      long hardMaxDurationMs,
      int maxTrackedSessions,
      long auditWindowMs,
      Set<Integer> whitelist) {
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    this.enabledSupplier = Objects.requireNonNull(enabledSupplier, "enabledSupplier");
    validateConfig(defaultDurationMs, hardMaxDurationMs, maxTrackedSessions, auditWindowMs);
    this.defaultDurationMs = defaultDurationMs;
    this.hardMaxDurationMs = hardMaxDurationMs;
    this.maxTrackedSessions = maxTrackedSessions;
    this.auditWindowMs = auditWindowMs;
    this.whitelist =
        Collections.unmodifiableSet(new HashSet<>(Objects.requireNonNull(whitelist, "whitelist")));
  }

  private static void validateConfig(
      long defaultDurationMs, long hardMaxDurationMs, int maxTrackedSessions, long auditWindowMs) {
    if (defaultDurationMs <= 0L) {
      throw new IllegalArgumentException("defaultDurationMs must be positive");
    }
    if (hardMaxDurationMs < defaultDurationMs) {
      throw new IllegalArgumentException("hardMaxDurationMs must be >= defaultDurationMs");
    }
    if (maxTrackedSessions <= 0) {
      throw new IllegalArgumentException("maxTrackedSessions must be positive");
    }
    if (auditWindowMs < 0L) {
      throw new IllegalArgumentException("auditWindowMs must be >= 0");
    }
  }

  public static L056_R2_CinematicWiringGuard shared() {
    return SHARED;
  }

  public static boolean isEnabledByProperty() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
  }

  public boolean isEnabled() {
    return enabledSupplier.getAsBoolean();
  }

  public LockState enterCinematic(Session session, String cueId) {
    return enterCinematic(session, cueId, defaultDurationMs);
  }

  public LockState enterCinematic(Session session, String cueId, long maxDurationMs) {
    if (!isEnabled()) {
      return null;
    }
    String sessionId = sessionKey(session);
    if (sessionId == null) {
      return null;
    }
    long nowMs = clockMs.getAsLong();
    long effectiveDurationMs = clampDuration(maxDurationMs);
    long expiresAtMs = safeAdd(nowMs, effectiveDurationMs);
    String normalizedCue = normalizeCueId(cueId);
    LockState state =
        new LockState(sessionId, normalizedCue, nowMs, expiresAtMs, effectiveDurationMs);
    ensureCapacityBeforeInsert(sessionId, nowMs);
    locks.put(sessionId, state);
    log.debug(
        "[L056-R2] cinematic lock entered session={} cue={} ttlMs={}",
        sessionId,
        normalizedCue,
        effectiveDurationMs);
    return state;
  }

  public boolean exitCinematic(Session session) {
    String sessionId = sessionKey(session);
    if (sessionId == null) {
      return false;
    }
    LockState removed = locks.remove(sessionId);
    if (removed == null) {
      return false;
    }
    explicitReleaseCount.incrementAndGet();
    log.debug("[L056-R2] cinematic lock exited session={} cue={}", sessionId, removed.cueId());
    return true;
  }

  public boolean onSessionClosed(Session session) {
    return onSessionClosed(sessionKey(session));
  }

  public boolean onSessionClosed(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return false;
    }
    LockState removed = locks.remove(sessionId);
    if (removed == null) {
      return false;
    }
    disconnectReleaseCount.incrementAndGet();
    log.debug(
        "[L056-R2] cinematic lock cleared on disconnect session={} cue={}",
        sessionId,
        removed.cueId());
    return true;
  }

  public Decision evaluate(Session session, int opcode) {
    if (!isEnabled()) {
      String sid = sessionKey(session);
      return new Decision(true, Reason.GUARD_DISABLED, sid == null ? "" : sid, "", opcode, 0L);
    }
    String sessionId = sessionKey(session);
    if (sessionId == null) {
      return new Decision(true, Reason.NO_SESSION_KEY, "", "", opcode, 0L);
    }
    LockState state = locks.get(sessionId);
    if (state == null) {
      return new Decision(true, Reason.NO_ACTIVE_LOCK, sessionId, "", opcode, 0L);
    }
    long nowMs = clockMs.getAsLong();
    if (state.isExpired(nowMs)) {
      releaseIfExpired(sessionId, state);
      return new Decision(
          true, Reason.TTL_EXPIRED_AUTO_RELEASED, sessionId, state.cueId(), opcode, 0L);
    }
    return evaluateActiveLock(sessionId, state, opcode, nowMs);
  }

  private Decision evaluateActiveLock(
      String sessionId, LockState state, int opcode, long nowMs) {
    long remainingMs = state.remainingMs(nowMs);
    if (whitelist.contains(opcode)) {
      return new Decision(
          true, Reason.WHITELIST_ALLOWED, sessionId, state.cueId(), opcode, remainingMs);
    }
    long hits = blockedCount.incrementAndGet();
    if (tryAcquireAuditLog(opcode, nowMs)) {
      auditLoggedCount.incrementAndGet();
      log.warn(
          "[L056-R2] blocked smuggled packet during cinematic session={} cue={} op=0x{} remainingMs={} hits={}",
          sessionId,
          state.cueId(),
          String.format("%04X", opcode & 0xFFFF),
          remainingMs,
          hits);
    }
    return new Decision(
        false, Reason.BLOCKED_DURING_CINEMATIC, sessionId, state.cueId(), opcode, remainingMs);
  }

  public boolean isLocked(Session session) {
    if (!isEnabled()) {
      return false;
    }
    String sessionId = sessionKey(session);
    if (sessionId == null) {
      return false;
    }
    LockState state = locks.get(sessionId);
    if (state == null) {
      return false;
    }
    if (state.isExpired(clockMs.getAsLong())) {
      releaseIfExpired(sessionId, state);
      return false;
    }
    return true;
  }

  public int purgeExpired() {
    return purgeExpiredAt(clockMs.getAsLong());
  }

  public int activeLockCount() {
    return locks.size();
  }

  public Set<Integer> whitelist() {
    return whitelist;
  }

  public long blockedCount() {
    return blockedCount.get();
  }

  public long auditLoggedCount() {
    return auditLoggedCount.get();
  }

  public long expiredReleaseCount() {
    return expiredReleaseCount.get();
  }

  public long explicitReleaseCount() {
    return explicitReleaseCount.get();
  }

  public long disconnectReleaseCount() {
    return disconnectReleaseCount.get();
  }

  public long capacityEvictionCount() {
    return capacityEvictionCount.get();
  }

  private void releaseIfExpired(String sessionId, LockState state) {
    if (locks.remove(sessionId, state)) {
      expiredReleaseCount.incrementAndGet();
      log.info(
          "[L056-R2] cinematic lock expired and auto-released session={} cue={}",
          sessionId,
          state.cueId());
    }
  }

  private boolean tryAcquireAuditLog(int opcode, long nowMs) {
    if (auditWindowMs <= 0L) {
      return true;
    }
    AtomicLong slot = auditLastLogByOpcode.get(opcode);
    if (slot == null && auditLastLogByOpcode.size() < MAX_AUDIT_TRACKED_OPCODES) {
      slot = auditLastLogByOpcode.computeIfAbsent(opcode, ignored -> new AtomicLong());
    }
    AtomicLong target = slot != null ? slot : overflowAuditLastLogMs;
    while (true) {
      long prev = target.get();
      if (prev > 0L && nowMs - prev < auditWindowMs) {
        return false;
      }
      if (target.compareAndSet(prev, nowMs)) {
        return true;
      }
    }
  }

  private void ensureCapacityBeforeInsert(String incomingSessionId, long nowMs) {
    if (locks.containsKey(incomingSessionId) || locks.size() < maxTrackedSessions) {
      return;
    }
    purgeExpiredAt(nowMs);
    if (locks.size() < maxTrackedSessions) {
      return;
    }
    evictEarliestExpiring();
  }

  private int purgeExpiredAt(long nowMs) {
    int removed = 0;
    for (Map.Entry<String, LockState> entry : locks.entrySet()) {
      LockState candidate = entry.getValue();
      if (candidate.isExpired(nowMs) && locks.remove(entry.getKey(), candidate)) {
        expiredReleaseCount.incrementAndGet();
        removed++;
      }
    }
    return removed;
  }

  private void evictEarliestExpiring() {
    String victimKey = null;
    LockState victimState = null;
    for (Map.Entry<String, LockState> entry : locks.entrySet()) {
      LockState candidate = entry.getValue();
      if (victimState == null || candidate.expiresAtMs() < victimState.expiresAtMs()) {
        victimKey = entry.getKey();
        victimState = candidate;
      }
    }
    if (victimKey != null && locks.remove(victimKey, victimState)) {
      capacityEvictionCount.incrementAndGet();
    }
  }

  private long clampDuration(long requestedDurationMs) {
    if (requestedDurationMs <= 0L) {
      return defaultDurationMs;
    }
    return Math.min(requestedDurationMs, hardMaxDurationMs);
  }

  private static long safeAdd(long base, long delta) {
    if (delta > Long.MAX_VALUE - base) {
      return Long.MAX_VALUE;
    }
    return base + delta;
  }

  private static String sessionKey(Session session) {
    if (session == null) {
      return null;
    }
    String id = session.id();
    if (id == null || id.isBlank()) {
      return null;
    }
    return id;
  }

  private static String normalizeCueId(String cueId) {
    if (cueId == null || cueId.isBlank()) {
      return "unknown";
    }
    return cueId.trim();
  }
}
