// 【模块职责】提供按角色与全服双层原子令牌桶节流，并限制角色桶内存上界。
// 【上游入口与下游输出】EnhanceRareDropBroadcastGate 在门控通过后调用 tryAcquire，返回放行或具体限流原因。
// 【线程模型与不变量】所有令牌读写在同一实例锁内完成；全局限流绝不扣减角色令牌，角色桶严格受 LRU 上界约束。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L019EnhanceRareDropBroadcastGateTest 校验时钟推进、全局隔离与 LRU 驱逐。

package org.jfzr.expansion.l019;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.jfzr.expansion.l019.EnhanceRareDropBroadcastGate.Decision;

final class BroadcastRateLimiter {
  private static final class TokenBucket {
    private double tokens;
    private long lastRefillNanos;

    TokenBucket(double initialTokens, long nowNanos) {
      this.tokens = initialTokens;
      this.lastRefillNanos = nowNanos;
    }

    void refill(long nowNanos, double capacity, long refillNanos) {
      long elapsed = nowNanos - lastRefillNanos;
      if (elapsed <= 0L) {
        return;
      }
      double added = (double) elapsed / (double) refillNanos;
      tokens = Math.min(capacity, tokens + added);
      lastRefillNanos = nowNanos;
    }

    boolean isFullAt(long nowNanos, double capacity, long refillNanos) {
      refill(nowNanos, capacity, refillNanos);
      return tokens >= capacity;
    }
  }

  private final int charCapacity;
  private final long charRefillNanos;
  private final int globalCapacity;
  private final long globalRefillNanos;
  private final int maxCharacterBuckets;
  private final LongSupplier nanoClock;
  private final TokenBucket globalBucket;
  private final LinkedHashMap<Integer, TokenBucket> characterBuckets;

  BroadcastRateLimiter(
      int charCapacity,
      long charRefillNanos,
      int globalCapacity,
      long globalRefillNanos,
      int maxCharacterBuckets,
      LongSupplier nanoClock) {
    if (charCapacity < 1 || charRefillNanos <= 0L) {
      throw new IllegalArgumentException("Invalid character token bucket config");
    }
    if (globalCapacity < 1 || globalRefillNanos <= 0L) {
      throw new IllegalArgumentException("Invalid global token bucket config");
    }
    if (maxCharacterBuckets < 1) {
      throw new IllegalArgumentException("Invalid maxCharacterBuckets: " + maxCharacterBuckets);
    }
    this.charCapacity = charCapacity;
    this.charRefillNanos = charRefillNanos;
    this.globalCapacity = globalCapacity;
    this.globalRefillNanos = globalRefillNanos;
    this.maxCharacterBuckets = maxCharacterBuckets;
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    long initialNow = this.nanoClock.getAsLong();
    this.globalBucket = new TokenBucket(globalCapacity, initialNow);
    this.characterBuckets = new LinkedHashMap<>(64, 0.75f, true);
  }

  synchronized Decision tryAcquire(int characterId) {
    long now = nanoClock.getAsLong();
    globalBucket.refill(now, globalCapacity, globalRefillNanos);

    TokenBucket existing = characterBuckets.get(characterId);
    double charAvailable = charCapacity;
    if (existing != null) {
      existing.refill(now, charCapacity, charRefillNanos);
      charAvailable = existing.tokens;
    }
    if (charAvailable < 1.0) {
      return Decision.THROTTLED_CHARACTER;
    }
    if (globalBucket.tokens < 1.0) {
      return Decision.THROTTLED_GLOBAL;
    }

    TokenBucket charBucket = existing != null ? existing : createCharacterBucket(characterId, now);
    charBucket.tokens -= 1.0;
    globalBucket.tokens -= 1.0;
    return Decision.ALLOWED;
  }

  synchronized int characterBucketCount() {
    return characterBuckets.size();
  }

  private TokenBucket createCharacterBucket(int characterId, long now) {
    evictIfFull(now);
    TokenBucket created = new TokenBucket(charCapacity, now);
    characterBuckets.put(characterId, created);
    return created;
  }

  private void evictIfFull(long now) {
    if (characterBuckets.size() < maxCharacterBuckets) {
      return;
    }
    characterBuckets.entrySet().removeIf(
        entry -> entry.getValue().isFullAt(now, charCapacity, charRefillNanos));
    if (characterBuckets.size() < maxCharacterBuckets) {
      return;
    }
    Iterator<Map.Entry<Integer, TokenBucket>> oldest = characterBuckets.entrySet().iterator();
    if (oldest.hasNext()) {
      oldest.next();
      oldest.remove();
    }
  }
}
