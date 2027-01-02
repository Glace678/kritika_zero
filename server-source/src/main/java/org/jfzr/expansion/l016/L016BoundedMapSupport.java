// 【模块职责】提供 L016 内存容器共用的 LRU 淘汰辅助方法，避免各容器重复实现容量驱逐循环。
// 【上游入口与下游输出】供 L016LootMotionTokenBucket、L016AuthoritativePositionGate、L016SharedRunState 与 L016SecretRoomCoordinator 复用。
// 【线程模型与不变量】无共享可变状态，基于 ConcurrentHashMap 原子操作，不引入阻塞锁或后台线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更淘汰策略后复跑 L016LootPickupGuardTest、L016SecretRoomEngineTest 与 L016PartyConcurrentLootTest。

package org.jfzr.expansion.l016;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongFunction;

final class L016BoundedMapSupport {
  private static final int MAX_EVICT_ATTEMPTS = 16;

  private L016BoundedMapSupport() {}

  static <K, V> void evictOldestUntilBelow(
      ConcurrentHashMap<K, V> map,
      int maxEntries,
      int targetExclusive,
      K protectedKey,
      ToLongFunction<V> lastTouchedExtractor) {
    int attempts = 0;
    while (map.size() >= targetExclusive && attempts < MAX_EVICT_ATTEMPTS) {
      attempts++;
      K oldestKey = findOldestKey(map, maxEntries, protectedKey, lastTouchedExtractor);
      if (oldestKey == null) {
        return;
      }
      map.computeIfPresent(oldestKey, (k, v) -> null);
    }
  }

  private static <K, V> K findOldestKey(
      ConcurrentHashMap<K, V> map,
      int maxEntries,
      K protectedKey,
      ToLongFunction<V> lastTouchedExtractor) {
    K oldestKey = null;
    long oldestTouch = Long.MAX_VALUE;
    for (Map.Entry<K, V> entry : map.entrySet()) {
      K key = entry.getKey();
      if (maxEntries > 1 && key.equals(protectedKey)) {
        continue;
      }
      long touched = lastTouchedExtractor.applyAsLong(entry.getValue());
      if (oldestKey == null || touched < oldestTouch) {
        oldestKey = key;
        oldestTouch = touched;
      }
    }
    return oldestKey;
  }
}
