// 【模块职责】维护网关登录按规范化账号与源 IP 维度的有界滑窗失败计数与临时冷却锁定。
// 【上游入口与下游输出】GatewayHandler.handleLogOn 在前置封禁检查后查询冷却并在认证成功/失败后更新状态。
// 【线程模型与不变量】基于 ConcurrentHashMap 原子 compute 保障多线程安全；条目受 maxEntries 上限约束防内存泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或滑窗逻辑后运行 P12SessionSecurityAndLogoffRegression。
package org.jfzr.session;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

public final class LoginRateLimiter {
  public static final int DEFAULT_ACCOUNT_MAX_FAILURES = 5;
  public static final int DEFAULT_IP_MAX_FAILURES = 30;
  public static final long DEFAULT_WINDOW_MILLIS = 60_000L;
  public static final long DEFAULT_LOCKOUT_MILLIS = 60_000L;
  public static final int DEFAULT_MAX_ENTRIES = 16_384;
  private static final int MAX_EVICTION_BATCH = 64;

  private final int accountMaxFailures;
  private final int ipMaxFailures;
  private final long windowMillis;
  private final long lockoutMillis;
  private final int maxEntries;
  private final LongSupplier clockMillis;
  private final ConcurrentHashMap<String, FailureWindow> accountWindows = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, FailureWindow> ipWindows = new ConcurrentHashMap<>();

  private record FailureWindow(long windowStartMs, int failures, long lockedUntilMs, long lastAccessMs) {
    boolean isLocked(long now) {
      return lockedUntilMs > now;
    }

    boolean isExpired(long now, long windowMs) {
      return !isLocked(now) && (now - windowStartMs >= windowMs);
    }
  }

  public LoginRateLimiter() {
    this(
        DEFAULT_ACCOUNT_MAX_FAILURES,
        DEFAULT_IP_MAX_FAILURES,
        DEFAULT_WINDOW_MILLIS,
        DEFAULT_LOCKOUT_MILLIS,
        DEFAULT_MAX_ENTRIES,
        System::currentTimeMillis);
  }

  public LoginRateLimiter(
      int accountMaxFailures,
      int ipMaxFailures,
      long windowMillis,
      long lockoutMillis,
      int maxEntries,
      LongSupplier clockMillis) {
    if (accountMaxFailures <= 0 || ipMaxFailures <= 0) {
      throw new IllegalArgumentException("maxFailures must be positive");
    }
    if (windowMillis <= 0L || lockoutMillis <= 0L || maxEntries <= 0) {
      throw new IllegalArgumentException("windowMillis, lockoutMillis and maxEntries must be positive");
    }
    this.accountMaxFailures = accountMaxFailures;
    this.ipMaxFailures = ipMaxFailures;
    this.windowMillis = windowMillis;
    this.lockoutMillis = lockoutMillis;
    this.maxEntries = maxEntries;
    this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
  }

  public static String normalizeAccount(String account) {
    if (account == null) {
      return "";
    }
    return account.trim().toLowerCase(Locale.ROOT);
  }

  public static String normalizeIp(String remoteIp) {
    if (remoteIp == null) {
      return "";
    }
    String text = remoteIp.trim().toLowerCase(Locale.ROOT);
    if (text.startsWith("[") && text.endsWith("]") && text.length() >= 2) {
      text = text.substring(1, text.length() - 1).trim();
    }
    int zoneIndex = text.indexOf('%');
    if (zoneIndex >= 0) {
      text = text.substring(0, zoneIndex).trim();
    }
    if (text.startsWith("::ffff:") && text.length() > 7) {
      return text.substring(7);
    }
    return text;
  }

  public String checkLockout(String account, String remoteIp) {
    long now = clockMillis.getAsLong();
    String canonicalAccount = normalizeAccount(account);
    if (!canonicalAccount.isEmpty() && isLocked(accountWindows, canonicalAccount, now)) {
      return "account temporarily locked";
    }
    String normalizedIp = normalizeIp(remoteIp);
    if (!normalizedIp.isEmpty() && isLocked(ipWindows, normalizedIp, now)) {
      return "ip temporarily locked";
    }
    return null;
  }

  public void recordFailure(String account, String remoteIp) {
    long now = clockMillis.getAsLong();
    String canonicalAccount = normalizeAccount(account);
    if (!canonicalAccount.isEmpty()) {
      incrementWindow(accountWindows, canonicalAccount, accountMaxFailures, now);
    }
    String normalizedIp = normalizeIp(remoteIp);
    if (!normalizedIp.isEmpty()) {
      incrementWindow(ipWindows, normalizedIp, ipMaxFailures, now);
    }
  }

  public void recordSuccess(String account) {
    String canonicalAccount = normalizeAccount(account);
    if (!canonicalAccount.isEmpty()) {
      accountWindows.remove(canonicalAccount);
    }
  }

  public int trackedAccountCount() {
    return accountWindows.size();
  }

  public int trackedIpCount() {
    return ipWindows.size();
  }

  private boolean isLocked(ConcurrentHashMap<String, FailureWindow> store, String key, long now) {
    FailureWindow current = store.get(key);
    if (current == null) {
      return false;
    }
    if (current.isLocked(now)) {
      return true;
    }
    if (current.isExpired(now, windowMillis)) {
      store.remove(key, current);
    }
    return false;
  }

  private record EvictionCandidate(String key, FailureWindow value) {}

  private void incrementWindow(
      ConcurrentHashMap<String, FailureWindow> store, String key, int maxFailures, long now) {
    if (store.size() >= maxEntries && !store.containsKey(key) && !evictIfNeeded(store, now)) {
      return;
    }
    store.compute(
        key,
        (ignored, current) -> {
          if (current == null || current.isExpired(now, windowMillis)) {
            long lockedUntil = maxFailures <= 1 ? now + lockoutMillis : 0L;
            return new FailureWindow(now, 1, lockedUntil, now);
          }
          if (current.isLocked(now)) {
            return new FailureWindow(current.windowStartMs(), current.failures() + 1, current.lockedUntilMs(), now);
          }
          int nextFailures = current.failures() + 1;
          long lockedUntil = nextFailures >= maxFailures ? now + lockoutMillis : 0L;
          return new FailureWindow(current.windowStartMs(), nextFailures, lockedUntil, now);
        });
  }

  private boolean evictIfNeeded(ConcurrentHashMap<String, FailureWindow> store, long now) {
    for (Map.Entry<String, FailureWindow> entry : store.entrySet()) {
      FailureWindow value = entry.getValue();
      if (value.isExpired(now, windowMillis)) {
        store.remove(entry.getKey(), value);
      }
    }
    if (store.size() < maxEntries) {
      return true;
    }
    int overflow = Math.max(1, store.size() - maxEntries + 1);
    int batchSize = Math.max(1, Math.min(MAX_EVICTION_BATCH, maxEntries / 32));
    int targetEvictions = Math.min(MAX_EVICTION_BATCH, Math.max(overflow, batchSize));
    PriorityQueue<EvictionCandidate> candidates = collectOldestUnlocked(store, now, targetEvictions);
    for (EvictionCandidate candidate : candidates) {
      store.remove(candidate.key(), candidate.value());
    }
    return store.size() < maxEntries;
  }

  private PriorityQueue<EvictionCandidate> collectOldestUnlocked(
      ConcurrentHashMap<String, FailureWindow> store, long now, int limit) {
    PriorityQueue<EvictionCandidate> oldest =
        new PriorityQueue<>(
            limit + 1,
            (a, b) -> Long.compare(b.value().lastAccessMs(), a.value().lastAccessMs()));
    for (Map.Entry<String, FailureWindow> entry : store.entrySet()) {
      FailureWindow value = entry.getValue();
      if (value.isLocked(now)) {
        continue;
      }
      if (oldest.size() < limit) {
        oldest.offer(new EvictionCandidate(entry.getKey(), value));
      } else if (value.lastAccessMs() < oldest.peek().value().lastAccessMs()) {
        oldest.poll();
        oldest.offer(new EvictionCandidate(entry.getKey(), value));
      }
    }
    return oldest;
  }
}
