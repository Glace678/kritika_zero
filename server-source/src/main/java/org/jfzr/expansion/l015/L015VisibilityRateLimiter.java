// 【模块职责】提供线程安全的账号级显隐上行令牌桶限流器，支持回拨恢复、断线清理与有界容量驱逐。
// 【上游入口与下游输出】L015VisibilityCommitPipeline 调用 tryAcquire 拦截高频显隐请求；会话关闭时调用 evictSession。
// 【线程模型与不变量】ConcurrentHashMap 与单桶同步保障并发安全；桶键按账号稳态收敛，回拨重置基准时间，总数不超过 maxEntries。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认突发、补充速率或驱逐策略后运行 L015VisibilityGuardTest 核对边界。

package org.jfzr.expansion.l015;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.session.Session;

/** Per-session token-bucket rate limiter for equipment and avatar visibility uplinks. */
public final class L015VisibilityRateLimiter {
  public static final int DEFAULT_CAPACITY = 5;
  public static final double DEFAULT_REFILL_PER_SECOND = 2.0;
  public static final int DEFAULT_MAX_ENTRIES = 4096;
  private static final double NANOS_PER_SECOND = 1_000_000_000.0;

  private final int capacity;
  private final double refillPerNano;
  private final int maxEntries;
  private final LongSupplier nanoClock;
  private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();
  private final Object evictionLock = new Object();
  private final AtomicLong acquiredCounter = new AtomicLong();
  private final AtomicLong rejectedCounter = new AtomicLong();

  public L015VisibilityRateLimiter() {
    this(DEFAULT_CAPACITY, DEFAULT_REFILL_PER_SECOND, DEFAULT_MAX_ENTRIES, System::nanoTime);
  }

  public L015VisibilityRateLimiter(LongSupplier nanoClock) {
    this(DEFAULT_CAPACITY, DEFAULT_REFILL_PER_SECOND, DEFAULT_MAX_ENTRIES, nanoClock);
  }

  public L015VisibilityRateLimiter(
      int capacity, double refillPerSecond, int maxEntries, LongSupplier nanoClock) {
    if (capacity <= 0) {
      throw new IllegalArgumentException("capacity must be positive");
    }
    if (!Double.isFinite(refillPerSecond) || refillPerSecond <= 0.0) {
      throw new IllegalArgumentException("refillPerSecond must be finite and positive");
    }
    if (maxEntries <= 0) {
      throw new IllegalArgumentException("maxEntries must be positive");
    }
    this.capacity = capacity;
    this.refillPerNano = refillPerSecond / NANOS_PER_SECOND;
    this.maxEntries = maxEntries;
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
  }

  public static String sessionKey(Session session) {
    Objects.requireNonNull(session, "session");
    long accountId = session.accountId();
    if (accountId > 0L) {
      return "acctId:" + accountId;
    }
    String account = session.account();
    if (account != null) {
      String normalizedAccount = account.trim().toLowerCase(Locale.ROOT);
      if (!normalizedAccount.isEmpty()) {
        return "acct:" + normalizedAccount;
      }
    }
    int characterId = session.characterId();
    if (characterId > 0) {
      return "char:" + characterId;
    }
    String sid = session.id();
    if (sid == null || sid.isBlank()) {
      sid = "anon@" + System.identityHashCode(session);
    } else {
      sid = sid.trim();
    }
    return "sid:" + sid;
  }

  public boolean tryAcquire(String sessionKey) {
    return tryAcquire(sessionKey, nanoClock.getAsLong());
  }

  public boolean tryAcquire(String sessionKey, long nowNanos) {
    if (sessionKey == null || sessionKey.isBlank()) {
      throw new IllegalArgumentException("sessionKey must not be blank");
    }
    TokenBucket bucket = resolveBucket(sessionKey, nowNanos);
    boolean allowed = bucket.tryConsume(nowNanos, capacity, refillPerNano);
    if (allowed) {
      acquiredCounter.incrementAndGet();
    } else {
      rejectedCounter.incrementAndGet();
    }
    return allowed;
  }

  public void remove(String sessionKey) {
    if (sessionKey != null && !sessionKey.isBlank()) {
      buckets.remove(sessionKey);
    }
  }

  public int evictSession(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return 0;
    }
    String normalizedId = sessionId.trim();
    String prefix = normalizedId + "|";
    String sidKey = "sid:" + normalizedId;
    int removed = 0;
    for (String key : buckets.keySet()) {
      boolean matches =
          key.equals(normalizedId) || key.equals(sidKey) || key.startsWith(prefix);
      if (matches && buckets.remove(key) != null) {
        removed++;
      }
    }
    return removed;
  }

  public void clear() {
    buckets.clear();
  }

  public int activeBucketCount() {
    return buckets.size();
  }

  public long acquiredCount() {
    return acquiredCounter.get();
  }

  public long rejectedCount() {
    return rejectedCounter.get();
  }

  private TokenBucket resolveBucket(String sessionKey, long nowNanos) {
    TokenBucket existing = buckets.get(sessionKey);
    if (existing != null) {
      return existing;
    }
    synchronized (evictionLock) {
      existing = buckets.get(sessionKey);
      if (existing != null) {
        return existing;
      }
      while (buckets.size() >= maxEntries) {
        int before = buckets.size();
        evictOldestBucket(nowNanos);
        if (buckets.size() >= before) {
          break;
        }
      }
      TokenBucket created = new TokenBucket(capacity, nowNanos);
      TokenBucket race = buckets.putIfAbsent(sessionKey, created);
      return race != null ? race : created;
    }
  }

  private void evictOldestBucket(long nowNanos) {
    String oldestKey = null;
    long oldestAccess = nowNanos;
    for (Map.Entry<String, TokenBucket> entry : buckets.entrySet()) {
      long access = entry.getValue().lastAccessNanos();
      if (oldestKey == null || (access - oldestAccess) < 0L) {
        oldestAccess = access;
        oldestKey = entry.getKey();
      }
    }
    if (oldestKey != null) {
      buckets.remove(oldestKey);
    }
  }

  private static final class TokenBucket {
    private double tokens;
    private long lastRefillNanos;
    private volatile long lastAccessNanos;

    TokenBucket(int initialTokens, long nowNanos) {
      this.tokens = initialTokens;
      this.lastRefillNanos = nowNanos;
      this.lastAccessNanos = nowNanos;
    }

    long lastAccessNanos() {
      return lastAccessNanos;
    }

    synchronized boolean tryConsume(long nowNanos, int capacity, double refillPerNano) {
      long elapsed = nowNanos - lastRefillNanos;
      if (elapsed > 0L) {
        double replenished = tokens + elapsed * refillPerNano;
        tokens = Math.min(capacity, replenished);
        lastRefillNanos = nowNanos;
      } else if (elapsed < 0L) {
        lastRefillNanos = nowNanos;
      }
      lastAccessNanos = nowNanos;
      if (tokens >= 1.0) {
        tokens -= 1.0;
        return true;
      }
      return false;
    }
  }
}
