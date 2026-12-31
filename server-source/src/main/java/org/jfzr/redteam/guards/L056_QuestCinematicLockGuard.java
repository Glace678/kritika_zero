/* 【模块职责】独立旁路任务剧情演出会话锁防线胶囊，按 session.id() 维护有界 TTL 锁并拦截演出期非白名单走私协议。
 * 【上游入口与下游输出】次日由 QuestCinematicDispatcher 加锁、剧情结束回调解锁、GameHandler.dispatchTarget 校验与断线清理调用；零侵入 Session 结构。
 * 【线程模型与不变量】内部采用有界 ConcurrentHashMap 与原子计数，多线程并发安全；访问/写入时自动清理过期锁并强制限制最大 TTL 防死锁。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改白名单或 TTL 策略后必须运行 L056_QuestCinematicSmuggleTest 全表 727 协议回归并核对编译门禁。
 */

package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L056_QuestCinematicLockGuard {
  private static final Logger log = LoggerFactory.getLogger(L056_QuestCinematicLockGuard.class);

  public static final long DEFAULT_MAX_DURATION_MS =
      Math.max(1_000L, Long.getLong("jfzr.l056.cinematicLockTtlMs", 90_000L));
  public static final long HARD_MAX_DURATION_MS =
      Math.max(DEFAULT_MAX_DURATION_MS, Long.getLong("jfzr.l056.cinematicLockHardMaxMs", 180_000L));
  public static final int DEFAULT_MAX_TRACKED_SESSIONS =
      Math.max(64, Integer.getInteger("jfzr.l056.maxTrackedSessions", 16_384));

  // Strict cinematic whitelist opcodes (heartbeat/clock, logoff, cinematic completion/skip, chat).
  public static final int OP_REQUEST_SERVER_TIME = 0xAA5B;
  public static final int OP_SESSION_ALIVE = 0x0A45;
  public static final int OP_LOGOFF = 0x7B9C;
  public static final int OP_SYNC_PROGRESS = 0x0B0C;
  public static final int OP_GUIDE_REPORT = 0xD04F;
  public static final int OP_QUEST_UPDATE_NOTICE = 0xEFDE;
  public static final int OP_USE_MEGAPHONE = 0xFE79;

  public static final Set<Integer> DEFAULT_WHITELIST =
      Set.of(
          OP_REQUEST_SERVER_TIME,
          OP_SESSION_ALIVE,
          OP_LOGOFF,
          OP_SYNC_PROGRESS,
          OP_GUIDE_REPORT,
          OP_QUEST_UPDATE_NOTICE,
          OP_USE_MEGAPHONE);

  private static final L056_QuestCinematicLockGuard SHARED = new L056_QuestCinematicLockGuard();

  public enum Reason {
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
      long remainingMs) {}

  private final ConcurrentHashMap<String, LockState> locks = new ConcurrentHashMap<>();
  private final LongSupplier clockMs;
  private final long defaultDurationMs;
  private final long hardMaxDurationMs;
  private final int maxTrackedSessions;
  private final Set<Integer> whitelist;

  private final AtomicLong blockedCount = new AtomicLong();
  private final AtomicLong whitelistAllowedCount = new AtomicLong();
  private final AtomicLong expiredReleaseCount = new AtomicLong();
  private final AtomicLong explicitReleaseCount = new AtomicLong();
  private final AtomicLong disconnectReleaseCount = new AtomicLong();
  private final AtomicLong capacityEvictionCount = new AtomicLong();

  public L056_QuestCinematicLockGuard() {
    this(
        System::currentTimeMillis,
        DEFAULT_MAX_DURATION_MS,
        HARD_MAX_DURATION_MS,
        DEFAULT_MAX_TRACKED_SESSIONS,
        DEFAULT_WHITELIST);
  }

  public L056_QuestCinematicLockGuard(
      LongSupplier clockMs,
      long defaultDurationMs,
      long hardMaxDurationMs,
      int maxTrackedSessions,
      Set<Integer> whitelist) {
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    if (defaultDurationMs <= 0L) {
      throw new IllegalArgumentException("defaultDurationMs must be positive");
    }
    if (hardMaxDurationMs < defaultDurationMs) {
      throw new IllegalArgumentException("hardMaxDurationMs must be >= defaultDurationMs");
    }
    if (maxTrackedSessions <= 0) {
      throw new IllegalArgumentException("maxTrackedSessions must be positive");
    }
    this.defaultDurationMs = defaultDurationMs;
    this.hardMaxDurationMs = hardMaxDurationMs;
    this.maxTrackedSessions = maxTrackedSessions;
    this.whitelist = Collections.unmodifiableSet(new HashSet<>(Objects.requireNonNull(whitelist, "whitelist")));
  }

  public static L056_QuestCinematicLockGuard shared() {
    return SHARED;
  }

  public LockState enterCinematic(Session session, String cueId) {
    return enterCinematic(session, cueId, defaultDurationMs);
  }

  public LockState enterCinematic(Session session, String cueId, long maxDurationMs) {
    String sessionId = sessionKey(session);
    if (sessionId == null) {
      return null;
    }
    long nowMs = clockMs.getAsLong();
    long effectiveDurationMs = clampDuration(maxDurationMs);
    long expiresAtMs = safeAdd(nowMs, effectiveDurationMs);
    String normalizedCue = normalizeCueId(cueId);
    LockState state = new LockState(sessionId, normalizedCue, nowMs, expiresAtMs, effectiveDurationMs);
    ensureCapacityBeforeInsert(sessionId, nowMs);
    locks.put(sessionId, state);
    log.debug(
        "[L056] cinematic lock entered session={} cue={} ttlMs={}",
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
    log.debug("[L056] cinematic lock exited session={} cue={}", sessionId, removed.cueId());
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
    log.debug("[L056] cinematic lock cleared on disconnect session={} cue={}", sessionId, removed.cueId());
    return true;
  }

  public Decision evaluate(Session session, int opcode) {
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
      if (locks.remove(sessionId, state)) {
        expiredReleaseCount.incrementAndGet();
        log.info(
            "[L056] cinematic lock expired and auto-released session={} cue={}",
            sessionId,
            state.cueId());
      }
      return new Decision(true, Reason.TTL_EXPIRED_AUTO_RELEASED, sessionId, state.cueId(), opcode, 0L);
    }
    long remainingMs = state.remainingMs(nowMs);
    if (whitelist.contains(opcode)) {
      whitelistAllowedCount.incrementAndGet();
      return new Decision(true, Reason.WHITELIST_ALLOWED, sessionId, state.cueId(), opcode, remainingMs);
    }
    long hits = blockedCount.incrementAndGet();
    log.warn(
        "[L056] blocked smuggled packet during cinematic session={} cue={} op=0x{} remainingMs={} hits={}",
        sessionId,
        state.cueId(),
        String.format("%04X", opcode & 0xFFFF),
        remainingMs,
        hits);
    return new Decision(
        false, Reason.BLOCKED_DURING_CINEMATIC, sessionId, state.cueId(), opcode, remainingMs);
  }

  public boolean isLocked(Session session) {
    String sessionId = sessionKey(session);
    if (sessionId == null) {
      return false;
    }
    LockState state = locks.get(sessionId);
    if (state == null) {
      return false;
    }
    long nowMs = clockMs.getAsLong();
    if (state.isExpired(nowMs)) {
      if (locks.remove(sessionId, state)) {
        expiredReleaseCount.incrementAndGet();
      }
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

  public long defaultDurationMs() {
    return defaultDurationMs;
  }

  public long hardMaxDurationMs() {
    return hardMaxDurationMs;
  }

  public int maxTrackedSessions() {
    return maxTrackedSessions;
  }

  public long blockedCount() {
    return blockedCount.get();
  }

  public long whitelistAllowedCount() {
    return whitelistAllowedCount.get();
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
