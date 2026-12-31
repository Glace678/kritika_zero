// 【模块职责】单局结算首次发布与服务 NPC 注册单飞闸门，按 (characterId, runId) 防止并发穿透重复发布。
// 【上游入口与下游输出】供 StageSettlementSync.publishFirstClaim 与 StageServiceNpcSync.publish 接线，无外部 I/O 副作用。
// 【线程模型与不变量】基于有界 ConcurrentHashMap<String, AtomicBoolean> 保证同一 runId 首次发布与服务 NPC 注册严格 <= 1 次，支持异常回退与 LRU/TTL 淘汰。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 org.jfzr.redteam.race.StageEntryClearLootRaceTest 验证 32 线程并发、异常重试与有界淘汰。

package org.jfzr.redteam.guards;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * 单局结算首次发布与快速服务 NPC 注册单飞闸门胶囊（L084）。
 */
public final class L084_SettlementPublishGuard {
  public static final int DEFAULT_MAX_ENTRIES = 4096;
  public static final long DEFAULT_TTL_MILLIS = TimeUnit.MINUTES.toMillis(30);

  private static final L084_SettlementPublishGuard SHARED = new L084_SettlementPublishGuard();

  private final int maxEntries;
  private final long ttlNanos;
  private final LongSupplier clockNanos;
  private final ConcurrentHashMap<String, AtomicBoolean> publishFlags = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Long> publishAccessNanos = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, AtomicBoolean> serviceNpcFlags = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Long> serviceNpcAccessNanos = new ConcurrentHashMap<>();
  private final Object publishEvictLock = new Object();
  private final Object serviceNpcEvictLock = new Object();

  public L084_SettlementPublishGuard() {
    this(DEFAULT_MAX_ENTRIES, DEFAULT_TTL_MILLIS);
  }

  public L084_SettlementPublishGuard(int maxEntries, long ttlMillis) {
    this(maxEntries, TimeUnit.MILLISECONDS.toNanos(Math.max(1L, ttlMillis)), System::nanoTime);
  }

  public L084_SettlementPublishGuard(int maxEntries, long ttlNanos, LongSupplier clockNanos) {
    if (maxEntries <= 0) {
      throw new IllegalArgumentException("maxEntries must be positive");
    }
    if (ttlNanos <= 0L) {
      throw new IllegalArgumentException("ttlNanos must be positive");
    }
    this.maxEntries = maxEntries;
    this.ttlNanos = ttlNanos;
    this.clockNanos = Objects.requireNonNull(clockNanos, "clockNanos");
  }

  public static L084_SettlementPublishGuard shared() {
    return SHARED;
  }

  /**
   * 抢占 (characterId, runId) 首次结算发布单飞资格；仅首个胜出线程返回 true。
   */
  public boolean claimFirstPublish(long characterId, String runId) {
    if (characterId <= 0L || runId == null || runId.isBlank()) {
      return false;
    }
    String key = publishKey(characterId, runId);
    return claimGate(publishFlags, publishAccessNanos, publishEvictLock, key);
  }

  /**
   * 首个线程在保存回执前抛异常时回退单飞标志，允许后续重试。
   */
  public void releaseFirstPublish(long characterId, String runId) {
    if (characterId <= 0L || runId == null || runId.isBlank()) {
      return;
    }
    releaseGate(publishFlags, publishAccessNanos, publishKey(characterId, runId));
  }

  /**
   * 在单飞闸门保护下执行首次结算发布；若执行抛异常则自动回退闸门允许重试。
   */
  public boolean runFirstPublish(long characterId, String runId, Runnable action) {
    Objects.requireNonNull(action, "action");
    if (!claimFirstPublish(characterId, runId)) {
      return false;
    }
    try {
      action.run();
      return true;
    } catch (RuntimeException | Error failure) {
      releaseFirstPublish(characterId, runId);
      throw failure;
    }
  }

  /**
   * 抢占 (characterId, runId, sectorId) 服务 NPC 唯一注册资格；仅首个胜出线程返回 true。
   */
  public boolean claimServiceNpcOnce(long characterId, String runId, String sectorId) {
    if (characterId <= 0L || runId == null || runId.isBlank()
        || sectorId == null || sectorId.isBlank()) {
      return false;
    }
    String key = serviceNpcKey(characterId, runId, sectorId);
    return claimGate(serviceNpcFlags, serviceNpcAccessNanos, serviceNpcEvictLock, key);
  }

  /**
   * 在服务 NPC 注册前抛异常时回退单飞标志，允许后续重试。
   */
  public void releaseServiceNpc(long characterId, String runId, String sectorId) {
    if (characterId <= 0L || runId == null || runId.isBlank()
        || sectorId == null || sectorId.isBlank()) {
      return;
    }
    releaseGate(serviceNpcFlags, serviceNpcAccessNanos, serviceNpcKey(characterId, runId, sectorId));
  }

  /**
   * 在单飞闸门保护下执行服务 NPC 注册；若执行抛异常则自动回退闸门允许重试。
   */
  public boolean runServiceNpcOnce(long characterId, String runId, String sectorId, Runnable action) {
    Objects.requireNonNull(action, "action");
    if (!claimServiceNpcOnce(characterId, runId, sectorId)) {
      return false;
    }
    try {
      action.run();
      return true;
    } catch (RuntimeException | Error failure) {
      releaseServiceNpc(characterId, runId, sectorId);
      throw failure;
    }
  }

  public int maxEntries() {
    return maxEntries;
  }

  public int publishCacheSize() {
    return publishFlags.size();
  }

  public int serviceNpcCacheSize() {
    return serviceNpcFlags.size();
  }

  private boolean claimGate(
      ConcurrentHashMap<String, AtomicBoolean> flags,
      ConcurrentHashMap<String, Long> accessNanos,
      Object evictLock,
      String key) {
    long now = clockNanos.getAsLong();
    boolean[] won = new boolean[1];
    flags.compute(key, (k, existing) -> {
      AtomicBoolean active = resolveActiveGate(existing, accessNanos.get(k), now);
      won[0] = active.compareAndSet(false, true);
      accessNanos.put(k, now);
      return active;
    });
    if (flags.size() > maxEntries) {
      evictOverflow(flags, accessNanos, evictLock, now, key);
    }
    return won[0];
  }

  private AtomicBoolean resolveActiveGate(AtomicBoolean existing, Long touched, long now) {
    if (existing == null) {
      return new AtomicBoolean(false);
    }
    if (touched != null && now - touched >= ttlNanos) {
      return new AtomicBoolean(false);
    }
    return existing;
  }

  private void releaseGate(
      ConcurrentHashMap<String, AtomicBoolean> flags,
      ConcurrentHashMap<String, Long> accessNanos,
      String key) {
    flags.computeIfPresent(key, (k, existing) -> {
      existing.set(false);
      accessNanos.remove(k);
      return null;
    });
  }

  private void evictOverflow(
      ConcurrentHashMap<String, AtomicBoolean> flags,
      ConcurrentHashMap<String, Long> accessNanos,
      Object evictLock,
      long now,
      String protectedKey) {
    synchronized (evictLock) {
      evictExpired(flags, accessNanos, now, protectedKey);
      while (flags.size() > maxEntries) {
        String victim = findLruKey(accessNanos, protectedKey);
        if (victim == null) {
          return;
        }
        evictSingleKey(flags, accessNanos, victim);
      }
    }
  }

  private void evictExpired(
      ConcurrentHashMap<String, AtomicBoolean> flags,
      ConcurrentHashMap<String, Long> accessNanos,
      long now,
      String protectedKey) {
    for (Map.Entry<String, Long> entry : accessNanos.entrySet()) {
      String candidate = entry.getKey();
      Long touched = entry.getValue();
      if (!candidate.equals(protectedKey) && touched != null && now - touched >= ttlNanos) {
        evictSingleKeyIfUnchanged(flags, accessNanos, candidate, touched);
      }
    }
  }

  private String findLruKey(ConcurrentHashMap<String, Long> accessNanos, String protectedKey) {
    String oldestKey = null;
    long oldestTime = 0L;
    for (Map.Entry<String, Long> entry : accessNanos.entrySet()) {
      String candidate = entry.getKey();
      Long touched = entry.getValue();
      if (candidate.equals(protectedKey) || touched == null) {
        continue;
      }
      if (oldestKey == null || touched - oldestTime < 0L) {
        oldestKey = candidate;
        oldestTime = touched;
      }
    }
    return oldestKey;
  }

  private void evictSingleKey(
      ConcurrentHashMap<String, AtomicBoolean> flags,
      ConcurrentHashMap<String, Long> accessNanos,
      String victim) {
    flags.computeIfPresent(victim, (k, existing) -> {
      accessNanos.remove(k);
      return null;
    });
    accessNanos.remove(victim);
  }

  private void evictSingleKeyIfUnchanged(
      ConcurrentHashMap<String, AtomicBoolean> flags,
      ConcurrentHashMap<String, Long> accessNanos,
      String victim,
      Long expectedTouched) {
    flags.computeIfPresent(victim, (k, existing) -> {
      if (expectedTouched.equals(accessNanos.get(k))) {
        accessNanos.remove(k, expectedTouched);
        return null;
      }
      return existing;
    });
  }

  private static String publishKey(long characterId, String runId) {
    return characterId + "\u0000" + runId;
  }

  private static String serviceNpcKey(long characterId, String runId, String sectorId) {
    return characterId + "\u0000" + runId + "\u0000" + sectorId;
  }
}
