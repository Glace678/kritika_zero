// 【模块职责】提供启动器高权限控制密钥、管理令牌与纯源 IP 横向登录喷射的三桶隔离 429 指数退避限流守卫胶囊。
// 【上游入口与下游输出】LauncherApi 传入规范化来源 IP、请求头或登录失败事件，模块输出含维度的放行/429 判定与 Retry-After 秒数。
// 【线程模型与不变量】三类退避桶物理隔离且各自桶级同步线程安全；单调时钟驱动退避与过期，单桶容量严格不超过 maxEntries，绝不回显明文凭据。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或退避参数后运行 L075_LauncherControlTokenRateLimitGuardTest 验证全量契约。
package org.jfzr.redteam.guards;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

public final class L075_LauncherControlTokenRateLimitGuard {
  public static final String CONTROL_SECRET_HEADER = "X-JFZR-Control";
  public static final String ADMIN_TOKEN_HEADER = "X-JFZR-Admin-Token";
  public static final int DEFAULT_CONTROL_THRESHOLD = 5;
  public static final int DEFAULT_ADMIN_THRESHOLD = 5;
  public static final int DEFAULT_LOGIN_SPRAY_THRESHOLD = 15;
  public static final long DEFAULT_BASE_BACKOFF_MS = 2_000L;
  public static final long DEFAULT_MAX_BACKOFF_MS = 60_000L;
  public static final long DEFAULT_IDLE_TTL_MS = 15 * 60_000L;
  public static final int DEFAULT_MAX_ENTRIES = 4096;

  private static final String CSP_API = "default-src 'none'; frame-ancestors 'none'";

  public static final L075_LauncherControlTokenRateLimitGuard DEFAULT =
      new L075_LauncherControlTokenRateLimitGuard();

  public enum Dimension {
    CONTROL_SECRET,
    ADMIN_TOKEN,
    LOGIN_SPRAY_IP
  }

  public record Decision(
      boolean allowed, long retryAfterSeconds, int failureCount, Dimension dimension) {
    public static Decision allow(int failureCount, Dimension dimension) {
      return new Decision(true, 0L, failureCount, Objects.requireNonNull(dimension, "dimension"));
    }

    public static Decision reject(long retryAfterSeconds, int failureCount, Dimension dimension) {
      long boundedRetry = Math.max(1L, retryAfterSeconds);
      return new Decision(
          false, boundedRetry, failureCount, Objects.requireNonNull(dimension, "dimension"));
    }
  }

  private record BucketState(int failures, long lockedUntilMs, long lastUpdatedMs) {}

  private final LongSupplier clockMillis;
  private final long baseBackoffMs;
  private final long maxBackoffMs;
  private final long idleTtlMs;
  private final int maxEntries;

  private final BackoffBucket controlSecretBucket;
  private final BackoffBucket adminTokenBucket;
  private final BackoffBucket loginSprayIpBucket;

  public L075_LauncherControlTokenRateLimitGuard() {
    this(
        DEFAULT_CONTROL_THRESHOLD,
        DEFAULT_ADMIN_THRESHOLD,
        DEFAULT_LOGIN_SPRAY_THRESHOLD,
        DEFAULT_BASE_BACKOFF_MS,
        DEFAULT_MAX_BACKOFF_MS,
        DEFAULT_IDLE_TTL_MS,
        DEFAULT_MAX_ENTRIES,
        L075_LauncherControlTokenRateLimitGuard::monotonicMillis);
  }

  public L075_LauncherControlTokenRateLimitGuard(LongSupplier clockMillis) {
    this(
        DEFAULT_CONTROL_THRESHOLD,
        DEFAULT_ADMIN_THRESHOLD,
        DEFAULT_LOGIN_SPRAY_THRESHOLD,
        DEFAULT_BASE_BACKOFF_MS,
        DEFAULT_MAX_BACKOFF_MS,
        DEFAULT_IDLE_TTL_MS,
        DEFAULT_MAX_ENTRIES,
        clockMillis);
  }

  public L075_LauncherControlTokenRateLimitGuard(
      int controlThreshold,
      int adminThreshold,
      int loginSprayThreshold,
      long baseBackoffMs,
      long maxBackoffMs,
      long idleTtlMs,
      int maxEntries,
      LongSupplier clockMillis) {
    validateConfig(
        controlThreshold,
        adminThreshold,
        loginSprayThreshold,
        baseBackoffMs,
        maxBackoffMs,
        idleTtlMs,
        maxEntries);
    this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    this.baseBackoffMs = baseBackoffMs;
    this.maxBackoffMs = maxBackoffMs;
    this.idleTtlMs = idleTtlMs;
    this.maxEntries = maxEntries;
    this.controlSecretBucket = new BackoffBucket(Dimension.CONTROL_SECRET, controlThreshold);
    this.adminTokenBucket = new BackoffBucket(Dimension.ADMIN_TOKEN, adminThreshold);
    this.loginSprayIpBucket = new BackoffBucket(Dimension.LOGIN_SPRAY_IP, loginSprayThreshold);
  }

  private static void validateConfig(
      int controlThreshold,
      int adminThreshold,
      int loginSprayThreshold,
      long baseBackoffMs,
      long maxBackoffMs,
      long idleTtlMs,
      int maxEntries) {
    if (controlThreshold <= 0 || adminThreshold <= 0 || loginSprayThreshold <= 0) {
      throw new IllegalArgumentException("thresholds must be positive");
    }
    if (baseBackoffMs <= 0L || maxBackoffMs < baseBackoffMs) {
      throw new IllegalArgumentException("invalid backoff bounds");
    }
    if (idleTtlMs <= 0L) {
      throw new IllegalArgumentException("idleTtlMs must be positive");
    }
    if (maxEntries <= 0) {
      throw new IllegalArgumentException("maxEntries must be positive");
    }
  }

  private static long monotonicMillis() {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
  }

  public static boolean constantTimeEquals(String expected, String provided) {
    if (expected == null || expected.isBlank()) {
      return false;
    }
    if (provided == null || provided.isBlank()) {
      return false;
    }
    byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
    byte[] providedBytes = provided.getBytes(StandardCharsets.UTF_8);
    return MessageDigest.isEqual(expectedBytes, providedBytes);
  }

  public static String normalizeIp(String remoteIp) {
    if (remoteIp == null || remoteIp.isBlank()) {
      return "unknown";
    }
    return remoteIp.trim().toLowerCase(Locale.ROOT);
  }

  public static String extractRemoteIp(HttpExchange exchange) {
    if (exchange == null) {
      return "unknown";
    }
    InetSocketAddress remote = exchange.getRemoteAddress();
    if (remote == null) {
      return "unknown";
    }
    if (remote.getAddress() != null) {
      return normalizeIp(remote.getAddress().getHostAddress());
    }
    return normalizeIp(remote.getHostString());
  }

  public Decision checkControlSecret(String remoteIp) {
    return controlSecretBucket.check(normalizeIp(remoteIp), clockMillis.getAsLong());
  }

  public Decision recordControlSecretFailure(String remoteIp) {
    return controlSecretBucket.recordFailure(normalizeIp(remoteIp), clockMillis.getAsLong());
  }

  public void recordControlSecretSuccess(String remoteIp) {
    controlSecretBucket.clear(normalizeIp(remoteIp));
  }

  public Decision checkAdminToken(String remoteIp) {
    return adminTokenBucket.check(normalizeIp(remoteIp), clockMillis.getAsLong());
  }

  public Decision recordAdminTokenFailure(String remoteIp) {
    return adminTokenBucket.recordFailure(normalizeIp(remoteIp), clockMillis.getAsLong());
  }

  public void recordAdminTokenSuccess(String remoteIp) {
    adminTokenBucket.clear(normalizeIp(remoteIp));
  }

  public Decision checkLoginSpray(String remoteIp) {
    return loginSprayIpBucket.check(normalizeIp(remoteIp), clockMillis.getAsLong());
  }

  public Decision recordLoginSprayFailure(String remoteIp, String account) {
    return loginSprayIpBucket.recordFailure(normalizeIp(remoteIp), clockMillis.getAsLong());
  }

  public void clearLoginSpray(String remoteIp) {
    loginSprayIpBucket.clear(normalizeIp(remoteIp));
  }

  public boolean verifyControlSecretOrReply(HttpExchange exchange, String expectedSecret)
      throws IOException {
    String remoteIp = extractRemoteIp(exchange);
    Decision preCheck = checkControlSecret(remoteIp);
    if (!preCheck.allowed()) {
      replyRateLimited(exchange, preCheck.retryAfterSeconds());
      return false;
    }
    String provided = exchange.getRequestHeaders().getFirst(CONTROL_SECRET_HEADER);
    if (constantTimeEquals(expectedSecret, provided)) {
      recordControlSecretSuccess(remoteIp);
      return true;
    }
    recordControlSecretFailure(remoteIp);
    replyJson(exchange, 403, "{\"error\":\"启动器凭据无效\"}");
    return false;
  }

  public boolean verifyAdminTokenOrReply(
      HttpExchange exchange, String expectedToken, String sourceIp) throws IOException {
    String normalizedIp =
        (sourceIp == null || sourceIp.isBlank()) ? extractRemoteIp(exchange) : normalizeIp(sourceIp);
    Decision preCheck = checkAdminToken(normalizedIp);
    if (!preCheck.allowed()) {
      replyRateLimited(exchange, preCheck.retryAfterSeconds());
      return false;
    }
    String provided = exchange.getRequestHeaders().getFirst(ADMIN_TOKEN_HEADER);
    if (constantTimeEquals(expectedToken, provided)) {
      recordAdminTokenSuccess(normalizedIp);
      return true;
    }
    recordAdminTokenFailure(normalizedIp);
    replyJson(exchange, 403, "{\"error\":\"缺少或无效的管理控制令牌\"}");
    return false;
  }

  public int controlSecretBucketSize() {
    return controlSecretBucket.size();
  }

  public int adminTokenBucketSize() {
    return adminTokenBucket.size();
  }

  public int loginSprayIpBucketSize() {
    return loginSprayIpBucket.size();
  }

  public void clearAll() {
    controlSecretBucket.clearAll();
    adminTokenBucket.clearAll();
    loginSprayIpBucket.clearAll();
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
    Headers responseHeaders = exchange.getResponseHeaders();
    responseHeaders.set("Cache-Control", "no-store");
    responseHeaders.set("X-Content-Type-Options", "nosniff");
    responseHeaders.set("X-Frame-Options", "DENY");
    responseHeaders.set("Referrer-Policy", "no-referrer");
    responseHeaders.set("Content-Security-Policy", CSP_API);
    responseHeaders.set("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(status, payload.length);
    exchange.getResponseBody().write(payload);
  }

  private long computeBackoffMs(int failureCount, int threshold) {
    int excess = failureCount - threshold;
    int shift = Math.min(Math.max(excess, 0), 30);
    long multiplier = 1L << shift;
    if (baseBackoffMs > maxBackoffMs / multiplier) {
      return maxBackoffMs;
    }
    return Math.min(maxBackoffMs, baseBackoffMs * multiplier);
  }

  private static long ceilSeconds(long remainingMs) {
    if (remainingMs <= 0L) {
      return 0L;
    }
    return Math.max(1L, (remainingMs + 999L) / 1000L);
  }

  private boolean isLocked(BucketState state, long nowMs) {
    return state.lockedUntilMs() != 0L && (state.lockedUntilMs() - nowMs) > 0L;
  }

  private boolean isExpired(BucketState state, long nowMs) {
    return !isLocked(state, nowMs) && (nowMs - state.lastUpdatedMs()) >= idleTtlMs;
  }

  private final class BackoffBucket {
    private final Dimension dimension;
    private final int threshold;
    private final LinkedHashMap<String, BucketState> entries = new LinkedHashMap<>();

    private BackoffBucket(Dimension dimension, int threshold) {
      this.dimension = dimension;
      this.threshold = threshold;
    }

    synchronized Decision check(String key, long nowMs) {
      BucketState state = entries.get(key);
      if (state == null) {
        return Decision.allow(0, dimension);
      }
      if (isLocked(state, nowMs)) {
        long retryAfter = ceilSeconds(state.lockedUntilMs() - nowMs);
        return Decision.reject(retryAfter, state.failures(), dimension);
      }
      if (isExpired(state, nowMs)) {
        entries.remove(key);
        return Decision.allow(0, dimension);
      }
      return Decision.allow(state.failures(), dimension);
    }

    synchronized Decision recordFailure(String key, long nowMs) {
      BucketState previous = entries.remove(key);
      int nextFailures = 1;
      if (previous != null && !isExpired(previous, nowMs)) {
        nextFailures = previous.failures() + 1;
      }
      long lockedUntilMs = 0L;
      if (nextFailures >= threshold) {
        lockedUntilMs = nowMs + computeBackoffMs(nextFailures, threshold);
      }
      evictIfNeeded(nowMs);
      BucketState nextState = new BucketState(nextFailures, lockedUntilMs, nowMs);
      entries.put(key, nextState);
      if (isLocked(nextState, nowMs)) {
        long retryAfter = ceilSeconds(nextState.lockedUntilMs() - nowMs);
        return Decision.reject(retryAfter, nextFailures, dimension);
      }
      return Decision.allow(nextFailures, dimension);
    }

    synchronized void clear(String key) {
      entries.remove(key);
    }

    synchronized void clearAll() {
      entries.clear();
    }

    synchronized int size() {
      return entries.size();
    }

    private void evictIfNeeded(long nowMs) {
      if (entries.size() < maxEntries) {
        return;
      }
      entries.values().removeIf(state -> isExpired(state, nowMs));
      Iterator<Map.Entry<String, BucketState>> it = entries.entrySet().iterator();
      while (entries.size() >= maxEntries && it.hasNext()) {
        it.next();
        it.remove();
      }
    }
  }
}
