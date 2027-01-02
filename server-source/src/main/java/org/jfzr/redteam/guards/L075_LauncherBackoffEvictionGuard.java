// 【职责】提供启动器退避表抗噪声驱逐保护、127.0.0.0/8 回环地址归并与纯 login 维度退避桶防线胶囊。
// 【上下游】供 LauncherApi 认证限流入口单行接线调用；零外部 I/O 与数据库依赖，仅维护有界内存退避状态。
// 【线程/不变量】ProtectedBackoffTable 全公开方法同步线程安全，表容量严格 <= maxEntries，活跃锁定项不被噪声驱逐。
// 【验证入口】JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L075_LauncherBackoffEvictionTest。
package org.jfzr.redteam.guards;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

public final class L075_LauncherBackoffEvictionGuard {
  public static final int MAX_BACKOFF_ENTRIES = 4096;
  public static final int ACCOUNT_FAILURE_THRESHOLD = 5;
  public static final int IP_FAILURE_THRESHOLD = 15;
  public static final int PURE_LOGIN_FAILURE_THRESHOLD = 5;
  public static final long BASE_BACKOFF_MS = 2_000L;
  public static final long MAX_BACKOFF_MS = 60_000L;
  public static final long BACKOFF_IDLE_TTL_MS = 15 * 60_000L;
  public static final String LOOPBACK_KEY = "loopback";
  public static final String UNKNOWN_IP_KEY = "unknown";

  private final LongSupplier clockMillis;
  private final ProtectedBackoffTable ipBackoff;
  private final ProtectedBackoffTable accountBackoff;
  private final ProtectedBackoffTable pureLoginBackoff;

  public L075_LauncherBackoffEvictionGuard() {
    this(System::currentTimeMillis);
  }

  public L075_LauncherBackoffEvictionGuard(LongSupplier clockMillis) {
    this(
        clockMillis,
        MAX_BACKOFF_ENTRIES,
        IP_FAILURE_THRESHOLD,
        ACCOUNT_FAILURE_THRESHOLD,
        PURE_LOGIN_FAILURE_THRESHOLD);
  }

  public L075_LauncherBackoffEvictionGuard(
      LongSupplier clockMillis,
      int maxEntries,
      int ipThreshold,
      int accountThreshold,
      int pureLoginThreshold) {
    this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis 不能为空");
    this.ipBackoff = new ProtectedBackoffTable(maxEntries, ipThreshold);
    this.accountBackoff = new ProtectedBackoffTable(maxEntries, accountThreshold);
    this.pureLoginBackoff = new ProtectedBackoffTable(maxEntries, pureLoginThreshold);
  }

  public long checkRateLimitSeconds(String remoteIp, String login) {
    long nowMs = this.clockMillis.getAsLong();
    long ipRetry = this.ipBackoff.retryAfterSeconds(normalizeIp(remoteIp), nowMs);
    long accountRetry = this.accountBackoff.retryAfterSeconds(accountKey(remoteIp, login), nowMs);
    String loginKey = pureLoginKey(login);
    long pureLoginRetry =
        loginKey.isEmpty() ? 0L : this.pureLoginBackoff.retryAfterSeconds(loginKey, nowMs);
    return Math.max(ipRetry, Math.max(accountRetry, pureLoginRetry));
  }

  public void recordAuthFailure(String remoteIp, String login) {
    long nowMs = this.clockMillis.getAsLong();
    this.ipBackoff.recordFailure(normalizeIp(remoteIp), nowMs);
    this.accountBackoff.recordFailure(accountKey(remoteIp, login), nowMs);
    String loginKey = pureLoginKey(login);
    if (!loginKey.isEmpty()) {
      this.pureLoginBackoff.recordFailure(loginKey, nowMs);
    }
  }

  public void clearAccountFailure(String remoteIp, String login) {
    this.accountBackoff.clear(accountKey(remoteIp, login));
    String loginKey = pureLoginKey(login);
    if (!loginKey.isEmpty()) {
      this.pureLoginBackoff.clear(loginKey);
    }
  }

  public void clearAll() {
    this.ipBackoff.clearAll();
    this.accountBackoff.clearAll();
    this.pureLoginBackoff.clearAll();
  }

  public int ipBackoffSize() {
    return this.ipBackoff.size();
  }

  public int accountBackoffSize() {
    return this.accountBackoff.size();
  }

  public int pureLoginBackoffSize() {
    return this.pureLoginBackoff.size();
  }

  public ProtectedBackoffTable ipBackoffTable() {
    return this.ipBackoff;
  }

  public ProtectedBackoffTable accountBackoffTable() {
    return this.accountBackoff;
  }

  public ProtectedBackoffTable pureLoginBackoffTable() {
    return this.pureLoginBackoff;
  }

  public static String normalizeRemoteAddress(InetSocketAddress remote) {
    if (remote == null) {
      return UNKNOWN_IP_KEY;
    }
    if (remote.getAddress() != null) {
      return normalizeIp(remote.getAddress());
    }
    return normalizeIp(remote.getHostString());
  }

  public static String normalizeIp(InetAddress address) {
    if (address == null) {
      return UNKNOWN_IP_KEY;
    }
    if (address.isLoopbackAddress()) {
      return LOOPBACK_KEY;
    }
    return address.getHostAddress();
  }

  public static String normalizeIp(String remoteIp) {
    if (remoteIp == null || remoteIp.isBlank()) {
      return UNKNOWN_IP_KEY;
    }
    String cleaned = stripIpWrappers(remoteIp.trim());
    if (cleaned.isEmpty()) {
      return UNKNOWN_IP_KEY;
    }
    if ("localhost".equalsIgnoreCase(cleaned)) {
      return LOOPBACK_KEY;
    }
    if (isNumericIpLiteral(cleaned)) {
      return resolveLiteralIp(cleaned);
    }
    return cleaned.toLowerCase(Locale.ROOT);
  }

  public static String normalizeLogin(String login) {
    return Objects.toString(login, "").trim().toLowerCase(Locale.ROOT);
  }

  public static String accountKey(String remoteIp, String login) {
    return normalizeIp(remoteIp) + "|" + normalizeLogin(login);
  }

  public static String pureLoginKey(String login) {
    return normalizeLogin(login);
  }

  private static String stripIpWrappers(String raw) {
    String candidate = raw;
    if (candidate.startsWith("[") && candidate.endsWith("]") && candidate.length() > 2) {
      candidate = candidate.substring(1, candidate.length() - 1).trim();
    }
    int zoneIndex = candidate.indexOf('%');
    if (zoneIndex >= 0) {
      candidate = candidate.substring(0, zoneIndex).trim();
    }
    return candidate;
  }

  private static String resolveLiteralIp(String literal) {
    try {
      InetAddress parsed = InetAddress.getByName(literal);
      if (parsed.isLoopbackAddress()) {
        return LOOPBACK_KEY;
      }
      return parsed.getHostAddress();
    } catch (UnknownHostException invalidLiteral) {
      return literal.toLowerCase(Locale.ROOT);
    }
  }

  private static boolean isNumericIpLiteral(String text) {
    boolean hasDot = false;
    boolean hasColon = false;
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (ch == '.') {
        hasDot = true;
      } else if (ch == ':') {
        hasColon = true;
      } else if (!isHexDigit(ch)) {
        return false;
      }
    }
    return hasDot || hasColon;
  }

  private static boolean isHexDigit(char ch) {
    return (ch >= '0' && ch <= '9')
        || (ch >= 'a' && ch <= 'f')
        || (ch >= 'A' && ch <= 'F');
  }

  public record BackoffState(int failures, long lockedUntilMs, long lastUpdatedMs) {
    public boolean isExpired(long nowMs, long idleTtlMs) {
      return nowMs >= lockedUntilMs && (nowMs - lastUpdatedMs) >= idleTtlMs;
    }

    public boolean isActivelyLocked(long nowMs) {
      return lockedUntilMs > nowMs;
    }
  }

  public static final class ProtectedBackoffTable {
    private final int maxEntries;
    private final int threshold;
    private final long baseBackoffMs;
    private final long maxBackoffMs;
    private final long idleTtlMs;
    private final LinkedHashMap<String, BackoffState> entries = new LinkedHashMap<>();

    public ProtectedBackoffTable(int maxEntries, int threshold) {
      this(maxEntries, threshold, BASE_BACKOFF_MS, MAX_BACKOFF_MS, BACKOFF_IDLE_TTL_MS);
    }

    public ProtectedBackoffTable(
        int maxEntries,
        int threshold,
        long baseBackoffMs,
        long maxBackoffMs,
        long idleTtlMs) {
      if (maxEntries <= 0) {
        throw new IllegalArgumentException("maxEntries 必须大于 0");
      }
      if (threshold <= 0) {
        throw new IllegalArgumentException("threshold 必须大于 0");
      }
      if (baseBackoffMs <= 0L || maxBackoffMs < baseBackoffMs) {
        throw new IllegalArgumentException("退避时间上下界非法");
      }
      if (idleTtlMs <= 0L) {
        throw new IllegalArgumentException("idleTtlMs 必须大于 0");
      }
      this.maxEntries = maxEntries;
      this.threshold = threshold;
      this.baseBackoffMs = baseBackoffMs;
      this.maxBackoffMs = maxBackoffMs;
      this.idleTtlMs = idleTtlMs;
    }

    public synchronized long retryAfterSeconds(String key, long nowMs) {
      BackoffState state = this.entries.get(key);
      if (state == null) {
        return 0L;
      }
      if (state.isExpired(nowMs, this.idleTtlMs)) {
        this.entries.remove(key);
        return 0L;
      }
      long remainingMs = state.lockedUntilMs() - nowMs;
      return remainingMs > 0L ? (remainingMs + 999L) / 1000L : 0L;
    }

    public synchronized boolean recordFailure(String key, long nowMs) {
      Objects.requireNonNull(key, "key 不能为空");
      BackoffState previous = this.entries.get(key);
      if (previous != null) {
        BackoffState next = computeNextState(previous, nowMs);
        this.entries.remove(key);
        this.entries.put(key, next);
        return true;
      }
      if (this.entries.size() >= this.maxEntries && !evictForInsertion(nowMs)) {
        return false;
      }
      BackoffState initial = computeNextState(null, nowMs);
      this.entries.put(key, initial);
      return true;
    }

    public synchronized void clear(String key) {
      this.entries.remove(key);
    }

    public synchronized void clearAll() {
      this.entries.clear();
    }

    public synchronized int size() {
      return this.entries.size();
    }

    public synchronized int activeLockCount(long nowMs) {
      int count = 0;
      for (BackoffState state : this.entries.values()) {
        if (state.isActivelyLocked(nowMs)) {
          count++;
        }
      }
      return count;
    }

    private BackoffState computeNextState(BackoffState previous, long nowMs) {
      boolean expired = previous == null || previous.isExpired(nowMs, this.idleTtlMs);
      int nextFailures = expired ? 1 : previous.failures() + 1;
      long lockedUntilMs = 0L;
      if (nextFailures >= this.threshold) {
        int shift = Math.min(nextFailures - this.threshold, 10);
        long backoffMs = Math.min(this.maxBackoffMs, this.baseBackoffMs << shift);
        lockedUntilMs = nowMs + backoffMs;
      }
      if (!expired && previous.lockedUntilMs() > lockedUntilMs) {
        lockedUntilMs = previous.lockedUntilMs();
      }
      return new BackoffState(nextFailures, lockedUntilMs, nowMs);
    }

    private boolean evictForInsertion(long nowMs) {
      this.entries.values().removeIf(state -> state.isExpired(nowMs, this.idleTtlMs));
      if (this.entries.size() < this.maxEntries) {
        return true;
      }
      String victimKey = findLowestFailureUnlockedKey(nowMs);
      if (victimKey == null) {
        return false;
      }
      this.entries.remove(victimKey);
      return true;
    }

    private String findLowestFailureUnlockedKey(long nowMs) {
      String victimKey = null;
      int minFailures = Integer.MAX_VALUE;
      long oldestUpdatedMs = Long.MAX_VALUE;
      for (Map.Entry<String, BackoffState> entry : this.entries.entrySet()) {
        BackoffState state = entry.getValue();
        if (state.isActivelyLocked(nowMs)) {
          continue;
        }
        boolean fewerFailures = state.failures() < minFailures;
        boolean sameFailuresOlder =
            state.failures() == minFailures && state.lastUpdatedMs() < oldestUpdatedMs;
        if (fewerFailures || sameFailuresOlder) {
          victimKey = entry.getKey();
          minFailures = state.failures();
          oldestUpdatedMs = state.lastUpdatedMs();
        }
      }
      return victimKey;
    }
  }
}
