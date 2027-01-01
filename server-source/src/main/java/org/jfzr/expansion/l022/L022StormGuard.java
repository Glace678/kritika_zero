/* 【模块职责】防护切城与切线高频风暴，提供会话级天象快照推送冷却去重与 10 秒滑动窗口限流。
 * 【上游入口与下游输出】由 L022TownWeatherSyncHub 调用；输出放行/抑制判决与可观测抑制计数。
 * 【线程模型与不变量】有界 ConcurrentHashMap 按会话键原子更新，带过期与最旧驱逐防内存泄漏。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整冷却或滑动窗口阈值后须同步运行 L022TownWeatherSyncTest。
 */

package org.jfzr.expansion.l022;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class L022StormGuard {
  public static final long DEFAULT_COOLDOWN_MS = 3_000L;
  public static final long DEFAULT_SLIDING_WINDOW_MS = 10_000L;
  public static final int DEFAULT_MAX_PUSHES_PER_WINDOW = 3;
  public static final int DEFAULT_MAX_TRACKED_SESSIONS = 16_384;
  public static final long DEFAULT_STALE_TTL_MS = 600_000L;
  public static final long NO_VERSION = 0L;

  public enum Decision {
    ALLOW,
    SUPPRESSED_COOLDOWN,
    SUPPRESSED_RATE_LIMIT
  }

  public record SessionSyncState(
      long lastSnapshotVersion, long lastPushMs, long[] recentPushTimes) {
    public SessionSyncState {
      recentPushTimes = recentPushTimes == null ? new long[0] : recentPushTimes.clone();
    }
  }

  private final long cooldownMs;
  private final long slidingWindowMs;
  private final int maxPushesPerWindow;
  private final int maxTrackedSessions;
  private final long staleTtlMs;
  private final ConcurrentHashMap<Long, SessionSyncState> states = new ConcurrentHashMap<>();
  private final AtomicLong allowedPushCount = new AtomicLong();
  private final AtomicLong suppressedStormCount = new AtomicLong();
  private final AtomicLong suppressedCooldownCount = new AtomicLong();
  private final AtomicLong suppressedRateLimitCount = new AtomicLong();

  public L022StormGuard() {
    this(
        DEFAULT_COOLDOWN_MS,
        DEFAULT_SLIDING_WINDOW_MS,
        DEFAULT_MAX_PUSHES_PER_WINDOW,
        DEFAULT_MAX_TRACKED_SESSIONS,
        DEFAULT_STALE_TTL_MS);
  }

  public L022StormGuard(
      long cooldownMs,
      long slidingWindowMs,
      int maxPushesPerWindow,
      int maxTrackedSessions,
      long staleTtlMs) {
    if (cooldownMs < 0L || slidingWindowMs <= 0L || maxPushesPerWindow <= 0) {
      throw new IllegalArgumentException("Invalid cooldown or sliding window parameters");
    }
    if (maxTrackedSessions <= 0 || staleTtlMs <= 0L) {
      throw new IllegalArgumentException("Invalid session capacity or TTL parameters");
    }
    this.cooldownMs = cooldownMs;
    this.slidingWindowMs = slidingWindowMs;
    this.maxPushesPerWindow = maxPushesPerWindow;
    this.maxTrackedSessions = maxTrackedSessions;
    this.staleTtlMs = staleTtlMs;
  }

  public Decision tryAcquirePush(
      long sessionKey, long snapshotVersion, long nowEpochMs, boolean forceReconnect) {
    return evaluatePush(sessionKey, snapshotVersion, nowEpochMs, forceReconnect, true);
  }

  public Decision checkEntryPush(
      long sessionKey, long snapshotVersion, long nowEpochMs, boolean forceReconnect) {
    return evaluatePush(sessionKey, snapshotVersion, nowEpochMs, forceReconnect, false);
  }

  public void commitDeliveredVersion(long sessionKey, long snapshotVersion, long nowEpochMs) {
    ensureCapacity(sessionKey, nowEpochMs);
    states.compute(
        sessionKey,
        (key, existing) -> {
          if (existing != null
              && existing.lastSnapshotVersion() != NO_VERSION
              && nowEpochMs < existing.lastPushMs()) {
            return existing;
          }
          long[] recent = existing == null ? new long[0] : existing.recentPushTimes();
          return new SessionSyncState(snapshotVersion, nowEpochMs, recent);
        });
  }

  public void recordServerBroadcastDelivery(
      long sessionKey, long snapshotVersion, long nowEpochMs) {
    commitDeliveredVersion(sessionKey, snapshotVersion, nowEpochMs);
  }

  public long lastDeliveredVersion(long sessionKey) {
    SessionSyncState state = states.get(sessionKey);
    return state == null ? NO_VERSION : state.lastSnapshotVersion();
  }

  public void clearSession(long sessionKey) {
    states.remove(sessionKey);
  }

  public int evictStale(long nowEpochMs) {
    int removed = 0;
    for (Map.Entry<Long, SessionSyncState> entry : states.entrySet()) {
      SessionSyncState state = entry.getValue();
      if (nowEpochMs - state.lastPushMs() >= staleTtlMs && states.remove(entry.getKey(), state)) {
        removed++;
      }
    }
    return removed;
  }

  public int trackedSessionCount() {
    return states.size();
  }

  public long allowedPushCount() {
    return allowedPushCount.get();
  }

  public long suppressedStormCount() {
    return suppressedStormCount.get();
  }

  public long suppressedCooldownCount() {
    return suppressedCooldownCount.get();
  }

  public long suppressedRateLimitCount() {
    return suppressedRateLimitCount.get();
  }

  private Decision evaluatePush(
      long sessionKey,
      long snapshotVersion,
      long nowEpochMs,
      boolean forceReconnect,
      boolean commitVersion) {
    ensureCapacity(sessionKey, nowEpochMs);
    Decision[] outcome = new Decision[1];
    states.compute(
        sessionKey,
        (key, existing) ->
            evaluateAndUpdate(
                existing, snapshotVersion, nowEpochMs, forceReconnect, commitVersion, outcome));
    return outcome[0];
  }

  private void ensureCapacity(long sessionKey, long nowEpochMs) {
    if (!states.containsKey(sessionKey) && states.size() >= maxTrackedSessions) {
      evictForCapacity(nowEpochMs);
    }
  }

  private SessionSyncState evaluateAndUpdate(
      SessionSyncState existing,
      long snapshotVersion,
      long nowEpochMs,
      boolean forceReconnect,
      boolean commitVersion,
      Decision[] outcome) {
    long[] validWindow = pruneExpired(existing, nowEpochMs);
    if (validWindow.length >= maxPushesPerWindow) {
      outcome[0] = Decision.SUPPRESSED_RATE_LIMIT;
      suppressedRateLimitCount.incrementAndGet();
      suppressedStormCount.incrementAndGet();
      return existing;
    }
    if (isCooldownSuppressed(existing, snapshotVersion, nowEpochMs, forceReconnect)) {
      outcome[0] = Decision.SUPPRESSED_COOLDOWN;
      suppressedCooldownCount.incrementAndGet();
      suppressedStormCount.incrementAndGet();
      return existing;
    }
    long[] updatedWindow = appendTimestamp(validWindow, nowEpochMs);
    outcome[0] = Decision.ALLOW;
    allowedPushCount.incrementAndGet();
    if (commitVersion) {
      return new SessionSyncState(snapshotVersion, nowEpochMs, updatedWindow);
    }
    long preservedVersion = existing == null ? NO_VERSION : existing.lastSnapshotVersion();
    long preservedLastPushMs = existing == null ? nowEpochMs : existing.lastPushMs();
    return new SessionSyncState(preservedVersion, preservedLastPushMs, updatedWindow);
  }

  private boolean isCooldownSuppressed(
      SessionSyncState existing, long snapshotVersion, long nowEpochMs, boolean forceReconnect) {
    if (forceReconnect || existing == null) {
      return false;
    }
    if (existing.lastSnapshotVersion() != snapshotVersion) {
      return false;
    }
    long elapsed = nowEpochMs - existing.lastPushMs();
    return elapsed >= 0L && elapsed < cooldownMs;
  }

  private long[] pruneExpired(SessionSyncState existing, long nowEpochMs) {
    if (existing == null || existing.recentPushTimes().length == 0) {
      return new long[0];
    }
    long[] prev = existing.recentPushTimes();
    long cutoff = nowEpochMs - slidingWindowMs;
    int kept = 0;
    for (long ts : prev) {
      if (ts > cutoff && ts <= nowEpochMs) {
        kept++;
      }
    }
    long[] next = new long[kept];
    int idx = 0;
    for (long ts : prev) {
      if (ts > cutoff && ts <= nowEpochMs) {
        next[idx++] = ts;
      }
    }
    return next;
  }

  private static long[] appendTimestamp(long[] validWindow, long nowEpochMs) {
    long[] next = new long[validWindow.length + 1];
    System.arraycopy(validWindow, 0, next, 0, validWindow.length);
    next[validWindow.length] = nowEpochMs;
    return next;
  }

  private void evictForCapacity(long nowEpochMs) {
    evictStale(nowEpochMs);
    int excess = states.size() - maxTrackedSessions + 1;
    if (excess <= 0) {
      return;
    }
    List<Map.Entry<Long, SessionSyncState>> snapshot = new ArrayList<>(states.entrySet());
    snapshot.sort(Comparator.comparingLong(e -> e.getValue().lastPushMs()));
    int limit = Math.min(excess, snapshot.size());
    for (int i = 0; i < limit; i++) {
      Map.Entry<Long, SessionSyncState> victim = snapshot.get(i);
      states.remove(victim.getKey(), victim.getValue());
    }
  }
}
