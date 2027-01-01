/* 【模块职责】提供进程内并发安全的有界滑动窗口限流器，支持过期清理与按最旧访问时间局部淘汰，禁止全服 clear()。
 * 【上游入口与下游输出】供 L009FriendQuotaAndFrameGuard 与 L009PrivacyPresenceFilter 复用，纯内存无数据库 I/O。
 * 【线程模型与不变量】ConcurrentHashMap 分桶细粒度锁 + 独立淘汰锁；容器条目数严格 <= maxEntries（默认 16,384），活跃键访问时刷新 lastAccessMs 防止被误淘汰。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改淘汰策略或时间窗边界后运行 L009FriendQuotaAndFrameGuardTest 与 L009PrivacyPresenceFilterTest。
 */

package org.jfzr.expansion.l009;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;

public final class L009BoundedRateLimiter<K> {
  public static final int DEFAULT_MAX_ENTRIES = 16_384;
  public static final int DEFAULT_EVICT_BATCH_SIZE = 256;

  private final int maxEntries;
  private final int evictBatchSize;
  private final ConcurrentHashMap<K, WindowBucket> windows = new ConcurrentHashMap<>();
  private final Object evictionLock = new Object();

  private static final class WindowBucket {
    final Deque<Long> timestamps = new ArrayDeque<>();
    volatile long lastAccessMs;
    volatile long windowMillis;

    WindowBucket(long nowMillis, long windowMillis) {
      this.lastAccessMs = nowMillis;
      this.windowMillis = windowMillis;
    }
  }

  private record EvictionCandidate<K>(K key, WindowBucket bucket, long lastAccessMs) {}

  public L009BoundedRateLimiter() {
    this(DEFAULT_MAX_ENTRIES, DEFAULT_EVICT_BATCH_SIZE);
  }

  public L009BoundedRateLimiter(int maxEntries) {
    this(maxEntries, Math.min(DEFAULT_EVICT_BATCH_SIZE, Math.max(1, maxEntries / 16)));
  }

  public L009BoundedRateLimiter(int maxEntries, int evictBatchSize) {
    if (maxEntries <= 0) {
      throw new IllegalArgumentException("maxEntries must be positive: " + maxEntries);
    }
    if (evictBatchSize <= 0) {
      throw new IllegalArgumentException("evictBatchSize must be positive: " + evictBatchSize);
    }
    this.maxEntries = maxEntries;
    this.evictBatchSize = Math.min(maxEntries, evictBatchSize);
  }

  public boolean tryConsume(K key, long nowMillis, int maxInWindow, long windowMillis) {
    Objects.requireNonNull(key, "rate limiter key must not be null");
    if (maxInWindow <= 0 || windowMillis <= 0L) {
      throw new IllegalArgumentException("rate window parameters must be positive");
    }
    WindowBucket bucket = windows.get(key);
    if (bucket == null) {
      ensureCapacityForNewKey(nowMillis);
      bucket = windows.computeIfAbsent(key, ignored -> new WindowBucket(nowMillis, windowMillis));
    }
    long cutoff = nowMillis - windowMillis;
    synchronized (bucket) {
      bucket.lastAccessMs = nowMillis;
      bucket.windowMillis = windowMillis;
      while (!bucket.timestamps.isEmpty() && bucket.timestamps.peekFirst() <= cutoff) {
        bucket.timestamps.removeFirst();
      }
      if (bucket.timestamps.size() >= maxInWindow) {
        return false;
      }
      bucket.timestamps.addLast(nowMillis);
      return true;
    }
  }

  public int size() {
    return windows.size();
  }

  public int maxEntries() {
    return maxEntries;
  }

  public void clear() {
    windows.clear();
  }

  private void ensureCapacityForNewKey(long nowMillis) {
    if (windows.size() < maxEntries) {
      return;
    }
    synchronized (evictionLock) {
      if (windows.size() < maxEntries) {
        return;
      }
      sweepExpired(nowMillis);
      if (windows.size() < maxEntries) {
        return;
      }
      int overflow = windows.size() - maxEntries + 1;
      int toEvict = Math.max(overflow, evictBatchSize);
      evictOldest(toEvict);
    }
  }

  private void sweepExpired(long nowMillis) {
    for (Map.Entry<K, WindowBucket> entry : windows.entrySet()) {
      WindowBucket bucket = entry.getValue();
      boolean empty;
      synchronized (bucket) {
        long cutoff = nowMillis - bucket.windowMillis;
        while (!bucket.timestamps.isEmpty() && bucket.timestamps.peekFirst() <= cutoff) {
          bucket.timestamps.removeFirst();
        }
        empty = bucket.timestamps.isEmpty();
      }
      if (empty) {
        windows.remove(entry.getKey(), bucket);
      }
    }
  }

  private void evictOldest(int count) {
    if (count <= 0) {
      return;
    }
    PriorityQueue<EvictionCandidate<K>> oldestHeap =
        new PriorityQueue<>(
            count + 1, (a, b) -> Long.compare(b.lastAccessMs(), a.lastAccessMs()));
    for (Map.Entry<K, WindowBucket> entry : windows.entrySet()) {
      WindowBucket bucket = entry.getValue();
      long ts = bucket.lastAccessMs;
      if (oldestHeap.size() < count) {
        oldestHeap.offer(new EvictionCandidate<>(entry.getKey(), bucket, ts));
      } else if (ts < oldestHeap.peek().lastAccessMs()) {
        oldestHeap.poll();
        oldestHeap.offer(new EvictionCandidate<>(entry.getKey(), bucket, ts));
      }
    }
    for (EvictionCandidate<K> candidate : oldestHeap) {
      windows.remove(candidate.key(), candidate.bucket());
    }
  }
}
