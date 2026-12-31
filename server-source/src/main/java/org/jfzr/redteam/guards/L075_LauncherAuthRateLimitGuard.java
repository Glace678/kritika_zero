// 【模块职责】提供启动器控制密钥与账号登录的双维度指数退避 429 防爆破限流胶囊。
// 【上游入口与下游输出】LauncherApi 传入来源 IP、目标账号与密钥，模块输出结构化放行/429 判定与 Retry-After 秒数。
// 【线程模型与不变量】线程安全适配多线程执行器，读路径无全局锁，各维度桶数严格不超过 maxBuckets 上限。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 L075_LauncherAuthRateLimitGuardTest 验证退避、恢复、清零与容量边界。
package org.jfzr.redteam.guards;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

public final class L075_LauncherAuthRateLimitGuard {
  public static final int DEFAULT_FAILURE_THRESHOLD = 5;
  public static final long DEFAULT_WINDOW_SECONDS = 60L;
  public static final long DEFAULT_INITIAL_BACKOFF_SECONDS = 5L;
  public static final long DEFAULT_MAX_BACKOFF_SECONDS = 300L;
  public static final int DEFAULT_MAX_BUCKETS = 4096;

  public static final L075_LauncherAuthRateLimitGuard DEFAULT =
      new L075_LauncherAuthRateLimitGuard();

  private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1L);

  public record Decision(boolean allowed, long retryAfterSeconds, int failureCount) {
    public static Decision allow(int failureCount) {
      return new Decision(true, 0L, failureCount);
    }

    public static Decision reject(long retryAfterSeconds, int failureCount) {
      long boundedRetry = Math.max(1L, retryAfterSeconds);
      return new Decision(false, boundedRetry, failureCount);
    }
  }

  private record Bucket(int failureCount, long lastFailureNanos, long lockedUntilNanos) {}

  private final int failureThreshold;
  private final long windowNanos;
  private final long initialBackoffSeconds;
  private final long maxBackoffSeconds;
  private final int maxBuckets;
  private final LongSupplier nanoClock;

  private final BucketStore controlKeyStore;
  private final BucketStore loginIpStore;
  private final BucketStore loginAccountStore;

  public L075_LauncherAuthRateLimitGuard() {
    this(
        DEFAULT_FAILURE_THRESHOLD,
        DEFAULT_WINDOW_SECONDS,
        DEFAULT_INITIAL_BACKOFF_SECONDS,
        DEFAULT_MAX_BACKOFF_SECONDS,
        DEFAULT_MAX_BUCKETS,
        System::nanoTime);
  }

  public L075_LauncherAuthRateLimitGuard(LongSupplier nanoClock) {
    this(
        DEFAULT_FAILURE_THRESHOLD,
        DEFAULT_WINDOW_SECONDS,
        DEFAULT_INITIAL_BACKOFF_SECONDS,
        DEFAULT_MAX_BACKOFF_SECONDS,
        DEFAULT_MAX_BUCKETS,
        nanoClock);
  }

  public L075_LauncherAuthRateLimitGuard(
      int failureThreshold,
      long windowSeconds,
      long initialBackoffSeconds,
      long maxBackoffSeconds,
      int maxBuckets,
      LongSupplier nanoClock) {
    if (failureThreshold <= 0) {
      throw new IllegalArgumentException("failureThreshold must be positive");
    }
    if (windowSeconds <= 0L) {
      throw new IllegalArgumentException("windowSeconds must be positive");
    }
    if (initialBackoffSeconds <= 0L || maxBackoffSeconds < initialBackoffSeconds) {
      throw new IllegalArgumentException("invalid backoff bounds");
    }
    if (maxBuckets <= 0) {
      throw new IllegalArgumentException("maxBuckets must be positive");
    }
    this.failureThreshold = failureThreshold;
    this.windowNanos = TimeUnit.SECONDS.toNanos(windowSeconds);
    this.initialBackoffSeconds = initialBackoffSeconds;
    this.maxBackoffSeconds = maxBackoffSeconds;
    this.maxBuckets = maxBuckets;
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    this.controlKeyStore = new BucketStore();
    this.loginIpStore = new BucketStore();
    this.loginAccountStore = new BucketStore();
  }

  public static boolean verifyControlKeyConstantTime(String expectedSecret, String providedSecret) {
    if (expectedSecret == null || expectedSecret.isBlank()) {
      return false;
    }
    if (providedSecret == null || providedSecret.isBlank()) {
      return false;
    }
    byte[] expectedBytes = expectedSecret.getBytes(StandardCharsets.UTF_8);
    byte[] providedBytes = providedSecret.getBytes(StandardCharsets.UTF_8);
    return MessageDigest.isEqual(expectedBytes, providedBytes);
  }

  public Decision checkControlKey(String remoteIp) {
    return controlKeyStore.check(normalizeIp(remoteIp), nanoClock.getAsLong());
  }

  public Decision recordControlKeyFailure(String remoteIp) {
    return controlKeyStore.recordFailure(normalizeIp(remoteIp), nanoClock.getAsLong());
  }

  public void recordControlKeySuccess(String remoteIp) {
    controlKeyStore.clear(normalizeIp(remoteIp));
  }

  public Decision checkLogin(String remoteIp, String account) {
    long now = nanoClock.getAsLong();
    Decision ipDecision = loginIpStore.check(normalizeIp(remoteIp), now);
    String normalizedAccount = normalizeAccount(account);
    if (normalizedAccount.isEmpty()) {
      return ipDecision;
    }
    Decision accountDecision = loginAccountStore.check(normalizedAccount, now);
    return mergeDecisions(ipDecision, accountDecision);
  }

  public Decision recordLoginFailure(String remoteIp, String account) {
    long now = nanoClock.getAsLong();
    Decision ipDecision = loginIpStore.recordFailure(normalizeIp(remoteIp), now);
    String normalizedAccount = normalizeAccount(account);
    if (normalizedAccount.isEmpty()) {
      return ipDecision;
    }
    Decision accountDecision = loginAccountStore.recordFailure(normalizedAccount, now);
    return mergeDecisions(ipDecision, accountDecision);
  }

  public void recordLoginSuccess(String remoteIp, String account) {
    loginIpStore.clear(normalizeIp(remoteIp));
    String normalizedAccount = normalizeAccount(account);
    if (!normalizedAccount.isEmpty()) {
      loginAccountStore.clear(normalizedAccount);
    }
  }

  public static String extractRemoteIp(HttpExchange exchange) {
    if (exchange == null) {
      return "unknown";
    }
    InetSocketAddress remote = exchange.getRemoteAddress();
    if (remote == null || remote.getAddress() == null) {
      return "unknown";
    }
    return remote.getAddress().getHostAddress();
  }

  public boolean verifyControlKeyOrReply(HttpExchange exchange, String expectedSecret)
      throws IOException {
    String remoteIp = extractRemoteIp(exchange);
    Decision preCheck = checkControlKey(remoteIp);
    if (!preCheck.allowed()) {
      replyRateLimited(exchange, preCheck.retryAfterSeconds());
      return false;
    }
    String provided = exchange.getRequestHeaders().getFirst("X-JFZR-Control");
    if (verifyControlKeyConstantTime(expectedSecret, provided)) {
      recordControlKeySuccess(remoteIp);
      return true;
    }
    Decision failure = recordControlKeyFailure(remoteIp);
    if (!failure.allowed()) {
      replyRateLimited(exchange, failure.retryAfterSeconds());
      return false;
    }
    replyJson(exchange, 403, "{\"error\":\"启动器凭据无效\"}");
    return false;
  }

  public boolean allowLoginOrReply(HttpExchange exchange, String account) throws IOException {
    Decision preCheck = checkLogin(extractRemoteIp(exchange), account);
    if (!preCheck.allowed()) {
      replyRateLimited(exchange, preCheck.retryAfterSeconds());
      return false;
    }
    return true;
  }

  public int controlKeyBucketCount() {
    return controlKeyStore.size();
  }

  public int loginIpBucketCount() {
    return loginIpStore.size();
  }

  public int loginAccountBucketCount() {
    return loginAccountStore.size();
  }

  private static void replyRateLimited(HttpExchange exchange, long retryAfterSeconds)
      throws IOException {
    long safeRetry = Math.max(1L, retryAfterSeconds);
    exchange.getResponseHeaders().set("Retry-After", Long.toString(safeRetry));
    String body =
        "{\"error\":\"请求过于频繁，请稍后重试\",\"retryAfterSeconds\":" + safeRetry + "}";
    replyJson(exchange, 429, body);
  }

  private static void replyJson(HttpExchange exchange, int status, String json) throws IOException {
    byte[] payload = json.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    exchange.sendResponseHeaders(status, payload.length);
    exchange.getResponseBody().write(payload);
  }

  private static Decision mergeDecisions(Decision first, Decision second) {
    int maxFailures = Math.max(first.failureCount(), second.failureCount());
    if (!first.allowed() || !second.allowed()) {
      long maxRetry = Math.max(first.retryAfterSeconds(), second.retryAfterSeconds());
      return Decision.reject(maxRetry, maxFailures);
    }
    return Decision.allow(maxFailures);
  }

  private static String normalizeIp(String remoteIp) {
    if (remoteIp == null || remoteIp.isBlank()) {
      return "unknown";
    }
    return remoteIp.trim().toLowerCase(Locale.ROOT);
  }

  private static String normalizeAccount(String account) {
    if (account == null || account.isBlank()) {
      return "";
    }
    return account.trim().toLowerCase(Locale.ROOT);
  }

  private long computeBackoffSeconds(int failureCount) {
    int excess = failureCount - failureThreshold;
    int shift = Math.min(Math.max(excess, 0), 30);
    long multiplier = 1L << shift;
    if (initialBackoffSeconds > maxBackoffSeconds / multiplier) {
      return maxBackoffSeconds;
    }
    return Math.min(maxBackoffSeconds, initialBackoffSeconds * multiplier);
  }

  private static long ceilSeconds(long remainingNanos) {
    if (remainingNanos <= 0L) {
      return 0L;
    }
    return Math.max(1L, (remainingNanos + NANOS_PER_SECOND - 1L) / NANOS_PER_SECOND);
  }

  private boolean isLocked(Bucket bucket, long now) {
    return bucket.lockedUntilNanos() != 0L && (bucket.lockedUntilNanos() - now) > 0L;
  }

  private boolean isExpired(Bucket bucket, long now) {
    return !isLocked(bucket, now) && (now - bucket.lastFailureNanos()) >= windowNanos;
  }

  private final class BucketStore {
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final Object evictionLock = new Object();

    Decision check(String key, long now) {
      Bucket bucket = buckets.get(key);
      if (bucket == null) {
        return Decision.allow(0);
      }
      if (isLocked(bucket, now)) {
        long retryAfter = ceilSeconds(bucket.lockedUntilNanos() - now);
        return Decision.reject(retryAfter, bucket.failureCount());
      }
      if (isExpired(bucket, now)) {
        buckets.remove(key, bucket);
        return Decision.allow(0);
      }
      return Decision.allow(bucket.failureCount());
    }

    Decision recordFailure(String key, long now) {
      if (!buckets.containsKey(key) && buckets.size() >= maxBuckets) {
        synchronized (evictionLock) {
          evictToCapacity(now);
          return toDecision(applyFailure(key, now), now);
        }
      }
      Bucket updated = applyFailure(key, now);
      if (buckets.size() > maxBuckets) {
        synchronized (evictionLock) {
          evictToCapacity(now);
        }
      }
      return toDecision(updated, now);
    }

    void clear(String key) {
      buckets.remove(key);
    }

    int size() {
      return buckets.size();
    }

    private Bucket applyFailure(String key, long now) {
      return buckets.compute(key, (ignored, existing) -> nextBucket(existing, now));
    }

    private Bucket nextBucket(Bucket existing, long now) {
      int nextCount = 1;
      if (existing != null && !isExpired(existing, now)) {
        nextCount = existing.failureCount() + 1;
      }
      long lockedUntil = 0L;
      if (nextCount >= failureThreshold) {
        long backoffSeconds = computeBackoffSeconds(nextCount);
        lockedUntil = now + TimeUnit.SECONDS.toNanos(backoffSeconds);
      }
      return new Bucket(nextCount, now, lockedUntil);
    }

    private Decision toDecision(Bucket bucket, long now) {
      if (isLocked(bucket, now)) {
        long retryAfter = ceilSeconds(bucket.lockedUntilNanos() - now);
        return Decision.reject(retryAfter, bucket.failureCount());
      }
      return Decision.allow(bucket.failureCount());
    }

    private void evictToCapacity(long now) {
      buckets.entrySet().removeIf(entry -> isExpired(entry.getValue(), now));
      int overflow = buckets.size() - maxBuckets + 1;
      if (overflow <= 0) {
        return;
      }
      List<Map.Entry<String, Bucket>> snapshot = new ArrayList<>(buckets.entrySet());
      snapshot.sort(Comparator.comparingLong(entry -> entry.getValue().lastFailureNanos() - now));
      int toRemove = Math.min(overflow, snapshot.size());
      for (int i = 0; i < toRemove; i++) {
        Map.Entry<String, Bucket> victim = snapshot.get(i);
        buckets.remove(victim.getKey(), victim.getValue());
      }
    }
  }
}
