// 【模块职责】按 (instanceId, characterId) 维护基于显式时钟的 5 秒滑动窗口世界 Boss 累计伤害与 DPS 封顶校验。
// 【上游入口与下游输出】供 L017WorldBossDamageGuard 调用；输出不可变 WindowCheckResult，不操作数据库。
// 【线程模型与不变量】按场次与角色复合键分片同步并有界淘汰；禁止隐式墙钟，采用回绕安全差值检测时钟回拨并一律 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿放宽窗口溢出与时钟回拨校验；修改后运行 L017AntiOneShotTest。

package org.jfzr.expansion.l017;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class L017DpsWindowTracker {
  public static final long DEFAULT_WINDOW_NANOS = 5_000_000_000L;
  public static final long DEFAULT_IDLE_TTL_NANOS = 600_000_000_000L;
  public static final int DEFAULT_MAX_TRACKED_WINDOWS = 16_384;
  private static final double NANOS_PER_SECOND = 1_000_000_000.0;
  private static final int MAX_ENTRIES_PER_WINDOW = 4096;
  private static final long LEGACY_INSTANCE_ID = 0L;
  private static final long PRUNE_INSERT_INTERVAL = 256L;

  public record WindowCheckResult(
      boolean allowed,
      boolean invalidInput,
      long currentWindowDamage,
      long projectedWindowDamage,
      long windowBudget) {}

  record ConsumeReservation(
      WindowCheckResult result,
      WindowKey key,
      long sampleId,
      long previousLastTimestampNanos,
      boolean previousInitialized,
      long previousLastSampleId) {}

  record WindowKey(long instanceId, long characterId) {}

  private record Sample(long id, long timestampNanos, long damage) {}

  private static final class CharacterWindow {
    private final Deque<Sample> samples = new ArrayDeque<>();
    private long cumulativeDamage;
    private long lastTimestampNanos;
    private long lastSampleId;
    private boolean initialized;
    private volatile long lastSeenNanos;
    private volatile long lastAccessSeq;
  }

  private final long windowNanos;
  private final long idleTtlNanos;
  private final int maxTrackedWindows;
  private final ConcurrentHashMap<WindowKey, CharacterWindow> windows = new ConcurrentHashMap<>();
  private final AtomicLong nextSampleId = new AtomicLong();
  private final AtomicLong accessSeq = new AtomicLong();
  private final AtomicLong insertCount = new AtomicLong();

  public L017DpsWindowTracker() {
    this(DEFAULT_WINDOW_NANOS, DEFAULT_IDLE_TTL_NANOS, DEFAULT_MAX_TRACKED_WINDOWS);
  }

  public L017DpsWindowTracker(long windowNanos) {
    this(windowNanos, DEFAULT_IDLE_TTL_NANOS, DEFAULT_MAX_TRACKED_WINDOWS);
  }

  public L017DpsWindowTracker(long windowNanos, long idleTtlNanos, int maxTrackedWindows) {
    if (windowNanos <= 0L) {
      throw new IllegalArgumentException("windowNanos must be positive");
    }
    if (idleTtlNanos <= 0L) {
      throw new IllegalArgumentException("idleTtlNanos must be positive");
    }
    if (maxTrackedWindows <= 0) {
      throw new IllegalArgumentException("maxTrackedWindows must be positive");
    }
    this.windowNanos = windowNanos;
    this.idleTtlNanos = idleTtlNanos;
    this.maxTrackedWindows = maxTrackedWindows;
  }

  public long windowNanos() {
    return windowNanos;
  }

  public WindowCheckResult tryConsume(
      long characterId, long candidateDamage, double authoritativeMaxDps, long nowNanos) {
    return tryConsumeInternal(
            LEGACY_INSTANCE_ID, characterId, candidateDamage, authoritativeMaxDps, nowNanos)
        .result();
  }

  public WindowCheckResult tryConsume(
      long instanceId,
      long characterId,
      long candidateDamage,
      double authoritativeMaxDps,
      long nowNanos) {
    if (instanceId <= 0L) {
      return invalidResult();
    }
    return tryConsumeInternal(
            instanceId, characterId, candidateDamage, authoritativeMaxDps, nowNanos)
        .result();
  }

  ConsumeReservation tryConsumeWithReservation(
      long instanceId,
      long characterId,
      long candidateDamage,
      double authoritativeMaxDps,
      long nowNanos) {
    if (instanceId <= 0L) {
      return rejectedReservation(invalidResult());
    }
    return tryConsumeInternal(
        instanceId, characterId, candidateDamage, authoritativeMaxDps, nowNanos);
  }

  long rollback(ConsumeReservation reservation) {
    if (reservation == null || reservation.key() == null || reservation.sampleId() <= 0L) {
      return 0L;
    }
    CharacterWindow state = windows.get(reservation.key());
    if (state == null) {
      return 0L;
    }
    synchronized (state) {
      rollbackLocked(state, reservation);
      if (!state.initialized && state.samples.isEmpty()) {
        windows.remove(reservation.key(), state);
      }
      return state.cumulativeDamage;
    }
  }

  public long currentWindowDamage(long characterId, long nowNanos) {
    return currentWindowDamageInternal(LEGACY_INSTANCE_ID, characterId, nowNanos);
  }

  public long currentWindowDamage(long instanceId, long characterId, long nowNanos) {
    if (instanceId <= 0L) {
      return 0L;
    }
    return currentWindowDamageInternal(instanceId, characterId, nowNanos);
  }

  public void resetCharacter(long characterId) {
    windows.keySet().removeIf(key -> key.characterId() == characterId);
  }

  public void resetCharacter(long instanceId, long characterId) {
    windows.remove(new WindowKey(instanceId, characterId));
  }

  public void evictInstance(long instanceId) {
    windows.keySet().removeIf(key -> key.instanceId() == instanceId);
  }

  public int trackedWindowCount() {
    return windows.size();
  }

  public void resetAll() {
    windows.clear();
  }

  private long currentWindowDamageInternal(long instanceId, long characterId, long nowNanos) {
    if (characterId <= 0L) {
      return 0L;
    }
    CharacterWindow state = windows.get(new WindowKey(instanceId, characterId));
    if (state == null) {
      return 0L;
    }
    synchronized (state) {
      evictExpiredLocked(state, nowNanos);
      return state.cumulativeDamage;
    }
  }

  private ConsumeReservation tryConsumeInternal(
      long instanceId,
      long characterId,
      long candidateDamage,
      double authoritativeMaxDps,
      long nowNanos) {
    if (characterId <= 0L || candidateDamage <= 0L) {
      return rejectedReservation(invalidResult());
    }
    long budget = computeWindowBudget(authoritativeMaxDps);
    if (budget <= 0L) {
      return rejectedReservation(invalidResult());
    }
    WindowKey key = new WindowKey(instanceId, characterId);
    CharacterWindow state = windows.get(key);
    if (state == null) {
      if (candidateDamage > budget) {
        return rejectedReservation(
            new WindowCheckResult(false, false, 0L, candidateDamage, budget));
      }
      maybePruneBeforeInsert(nowNanos);
      state = windows.computeIfAbsent(key, ignored -> new CharacterWindow());
    }
    synchronized (state) {
      return consumeLocked(key, state, candidateDamage, budget, nowNanos);
    }
  }

  private ConsumeReservation consumeLocked(
      WindowKey key, CharacterWindow state, long candidateDamage, long budget, long nowNanos) {
    if (state.initialized && nowNanos - state.lastTimestampNanos < 0L) {
      WindowCheckResult rejected =
          new WindowCheckResult(false, true, state.cumulativeDamage, state.cumulativeDamage, budget);
      return rejectedReservation(rejected);
    }
    evictExpiredLocked(state, nowNanos);
    long before = state.cumulativeDamage;
    long remaining = budget - before;
    if (state.samples.size() >= MAX_ENTRIES_PER_WINDOW || candidateDamage > remaining) {
      long projected = saturateAdd(before, candidateDamage);
      return rejectedReservation(new WindowCheckResult(false, false, before, projected, budget));
    }
    long prevTimestamp = state.lastTimestampNanos;
    boolean prevInitialized = state.initialized;
    long prevSampleId = state.lastSampleId;
    long sampleId = nextSampleId.incrementAndGet();
    state.samples.addLast(new Sample(sampleId, nowNanos, candidateDamage));
    state.cumulativeDamage = before + candidateDamage;
    state.lastTimestampNanos = nowNanos;
    state.lastSampleId = sampleId;
    state.initialized = true;
    state.lastSeenNanos = nowNanos;
    state.lastAccessSeq = accessSeq.incrementAndGet();
    WindowCheckResult ok =
        new WindowCheckResult(true, false, before, state.cumulativeDamage, budget);
    return new ConsumeReservation(
        ok, key, sampleId, prevTimestamp, prevInitialized, prevSampleId);
  }

  private void rollbackLocked(CharacterWindow state, ConsumeReservation reservation) {
    Iterator<Sample> it = state.samples.descendingIterator();
    while (it.hasNext()) {
      Sample sample = it.next();
      if (sample.id() != reservation.sampleId()) {
        continue;
      }
      it.remove();
      state.cumulativeDamage = Math.max(0L, state.cumulativeDamage - sample.damage());
      if (state.lastSampleId == reservation.sampleId()) {
        state.lastTimestampNanos = reservation.previousLastTimestampNanos();
        state.initialized = reservation.previousInitialized();
        state.lastSampleId = reservation.previousLastSampleId();
        state.lastSeenNanos = reservation.previousLastTimestampNanos();
      }
      return;
    }
  }

  private void evictExpiredLocked(CharacterWindow state, long nowNanos) {
    while (!state.samples.isEmpty()) {
      Sample oldest = state.samples.peekFirst();
      long elapsed = nowNanos - oldest.timestampNanos();
      if (elapsed < windowNanos) {
        break;
      }
      state.samples.removeFirst();
      state.cumulativeDamage = Math.max(0L, state.cumulativeDamage - oldest.damage());
    }
  }

  private void maybePruneBeforeInsert(long nowNanos) {
    long seq = insertCount.incrementAndGet();
    if (windows.size() < maxTrackedWindows && seq % PRUNE_INSERT_INTERVAL != 0L) {
      return;
    }
    long ttl = Math.max(windowNanos, idleTtlNanos);
    windows.entrySet().removeIf(entry -> isIdleExpired(entry.getValue(), nowNanos, ttl));
    if (windows.size() >= maxTrackedWindows) {
      evictOldestWindow();
    }
  }

  private static boolean isIdleExpired(CharacterWindow state, long nowNanos, long ttlNanos) {
    return state.initialized && nowNanos - state.lastSeenNanos >= ttlNanos;
  }

  private void evictOldestWindow() {
    WindowKey oldestKey = null;
    long oldestSeq = Long.MAX_VALUE;
    for (Map.Entry<WindowKey, CharacterWindow> entry : windows.entrySet()) {
      long seq = entry.getValue().lastAccessSeq;
      if (seq < oldestSeq) {
        oldestSeq = seq;
        oldestKey = entry.getKey();
      }
    }
    if (oldestKey != null) {
      windows.remove(oldestKey);
    }
  }

  private long computeWindowBudget(double authoritativeMaxDps) {
    if (!Double.isFinite(authoritativeMaxDps) || authoritativeMaxDps <= 0.0) {
      return 0L;
    }
    double windowSeconds = windowNanos / NANOS_PER_SECOND;
    double rawBudget = authoritativeMaxDps * windowSeconds;
    if (!Double.isFinite(rawBudget) || rawBudget < 1.0 || rawBudget >= 0x1p63) {
      return 0L;
    }
    return (long) Math.floor(rawBudget);
  }

  private static WindowCheckResult invalidResult() {
    return new WindowCheckResult(false, true, 0L, 0L, 0L);
  }

  private static ConsumeReservation rejectedReservation(WindowCheckResult result) {
    return new ConsumeReservation(result, null, 0L, 0L, false, 0L);
  }

  private static long saturateAdd(long a, long b) {
    if (a > Long.MAX_VALUE - b) {
      return Long.MAX_VALUE;
    }
    return a + b;
  }
}
