// 【模块职责】为 expansion.l001 提供统一的线程安全有界 LRU+TTL 状态缓存，保证 O(1) 均摊读写与头部淘汰。
// 【上游入口与下游输出】供 DebuggerLatchAndReplayGuard、PacketDriftCrossValidator 与 TelemetryFloodGuard 复用。
// 【线程模型与不变量】以内部 accessOrder LinkedHashMap 作为短临界区监控锁；禁止在持锁期间调用数据库或外部阻塞 I/O。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅做纯内存有界淘汰，勿引入 O(N) 全表加锁扫描；修改后运行 L001StateBoundednessTest。

package org.jfzr.expansion.l001;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** Package-private bounded access-order LRU + idle TTL map for L001 in-memory state tables. */
final class BoundedLruTtlMap<K, V> {
  private static final class Entry<V> {
    final V value;
    long lastAccessMs;

    Entry(V value, long lastAccessMs) {
      this.value = value;
      this.lastAccessMs = lastAccessMs;
    }
  }

  private final int maxEntries;
  private final long idleTtlMs;
  private final LinkedHashMap<K, Entry<V>> entries;
  private long capacityEvictions;

  BoundedLruTtlMap(int maxEntries, long idleTtlMs) {
    if (maxEntries <= 0) {
      throw new IllegalArgumentException("maxEntries must be positive");
    }
    if (idleTtlMs <= 0L) {
      throw new IllegalArgumentException("idleTtlMs must be positive");
    }
    this.maxEntries = maxEntries;
    this.idleTtlMs = idleTtlMs;
    this.entries = new LinkedHashMap<>(Math.min(64, maxEntries), 0.75f, true);
  }

  int maxEntries() {
    return maxEntries;
  }

  long idleTtlMs() {
    return idleTtlMs;
  }

  V getOrCreate(K key, long nowMs, Supplier<V> factory) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(factory, "factory");
    synchronized (entries) {
      Entry<V> existing = entries.get(key);
      if (existing != null && !isExpired(existing.lastAccessMs, nowMs)) {
        existing.lastAccessMs = nowMs;
        return existing.value;
      }
      if (existing != null) {
        entries.remove(key);
      }
      evictHeadForInsertLocked(nowMs);
      V created = Objects.requireNonNull(factory.get(), "factory value");
      entries.put(key, new Entry<>(created, nowMs));
      return created;
    }
  }

  V getIfFresh(K key, long nowMs) {
    if (key == null) {
      return null;
    }
    synchronized (entries) {
      Entry<V> existing = entries.get(key);
      if (existing == null) {
        return null;
      }
      if (isExpired(existing.lastAccessMs, nowMs)) {
        entries.remove(key);
        return null;
      }
      existing.lastAccessMs = nowMs;
      return existing.value;
    }
  }

  V peek(K key) {
    if (key == null) {
      return null;
    }
    synchronized (entries) {
      Entry<V> existing = entries.get(key);
      return existing == null ? null : existing.value;
    }
  }

  void put(K key, V value, long nowMs) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(value, "value");
    synchronized (entries) {
      entries.remove(key);
      evictHeadForInsertLocked(nowMs);
      entries.put(key, new Entry<>(value, nowMs));
    }
  }

  V remove(K key) {
    if (key == null) {
      return null;
    }
    synchronized (entries) {
      Entry<V> removed = entries.remove(key);
      return removed == null ? null : removed.value;
    }
  }

  int evictExpired(long nowMs) {
    synchronized (entries) {
      int removed = 0;
      Iterator<Map.Entry<K, Entry<V>>> it = entries.entrySet().iterator();
      while (it.hasNext()) {
        Entry<V> eldest = it.next().getValue();
        if (!isExpired(eldest.lastAccessMs, nowMs)) {
          break;
        }
        it.remove();
        removed++;
      }
      return removed;
    }
  }

  boolean evictEldest() {
    synchronized (entries) {
      Iterator<Map.Entry<K, Entry<V>>> it = entries.entrySet().iterator();
      if (!it.hasNext()) {
        return false;
      }
      it.next();
      it.remove();
      capacityEvictions++;
      return true;
    }
  }

  int size() {
    synchronized (entries) {
      return entries.size();
    }
  }

  long capacityEvictionCount() {
    synchronized (entries) {
      return capacityEvictions;
    }
  }

  private void evictHeadForInsertLocked(long nowMs) {
    Iterator<Map.Entry<K, Entry<V>>> it = entries.entrySet().iterator();
    while (it.hasNext()) {
      Entry<V> eldest = it.next().getValue();
      if (isExpired(eldest.lastAccessMs, nowMs)) {
        it.remove();
      } else if (entries.size() >= maxEntries) {
        it.remove();
        capacityEvictions++;
      } else {
        break;
      }
    }
  }

  private boolean isExpired(long lastAccessMs, long nowMs) {
    return nowMs > lastAccessMs && (nowMs - lastAccessMs) > idleTtlMs;
  }
}
