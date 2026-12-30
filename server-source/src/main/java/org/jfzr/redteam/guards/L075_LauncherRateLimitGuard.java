// 【模块职责】为 LauncherApi 提供有界内存的指数退避 429 爆破锁死防线。
// 【上游入口与下游输出】供 LauncherApi 校验 X-JFZR-Control 与 /api/login 凭据前后调用，返回是否放行。
// 【线程模型与不变量】内部 LRU 映射受实例监视器同步保护，最多追踪 1024 个键，避免 OOM 与无限重试。
// 【修改后的验证入口】运行 org.jfzr.redteam.fuzz.AdminHttpControlFuzzTest 验证高频错误密钥与口令 429 锁死。
package org.jfzr.redteam.guards;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Defense capsule for L075-F06 (X-JFZR-Control brute-force missing 429 lockout) and L075-F07
 * (LauncherApi /api/login password brute-force missing 429 lockout).
 */
public final class L075_LauncherRateLimitGuard {
  public static final int MAX_TRACKED_KEYS = 1024;
  private static final long BASE_BACKOFF_NANOS = 250_000_000L;
  private static final int MAX_EXPONENT = 7;

  private record AttemptState(int failures, long blockedUntilNanos) {}

  private final int maxFreeFailures;
  private final LongSupplier nanoClock;
  private final Map<String, AttemptState> states = new LinkedHashMap<>();

  public L075_LauncherRateLimitGuard(int maxFreeFailures) {
    this(maxFreeFailures, System::nanoTime);
  }

  public L075_LauncherRateLimitGuard(int maxFreeFailures, LongSupplier nanoClock) {
    if (maxFreeFailures < 0) {
      throw new IllegalArgumentException("maxFreeFailures");
    }
    this.maxFreeFailures = maxFreeFailures;
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
  }

  /** Returns true if the caller key is currently permitted to attempt authentication. */
  public synchronized boolean allow(String key) {
    String normalized = normalizeKey(key);
    AttemptState state = states.get(normalized);
    if (state == null) {
      return true;
    }
    return nanoClock.getAsLong() >= state.blockedUntilNanos();
  }

  /** Records an authentication failure and applies exponential backoff once threshold is exceeded. */
  public synchronized void recordFailure(String key) {
    String normalized = normalizeKey(key);
    if (!states.containsKey(normalized) && states.size() >= MAX_TRACKED_KEYS) {
      states.remove(states.keySet().iterator().next());
    }
    AttemptState previous = states.getOrDefault(normalized, new AttemptState(0, 0L));
    int failures = Math.min(MAX_EXPONENT + maxFreeFailures, previous.failures() + 1);
    long blockedUntil = 0L;
    if (failures > maxFreeFailures) {
      int exponent = Math.min(MAX_EXPONENT, failures - maxFreeFailures);
      blockedUntil = nanoClock.getAsLong() + (BASE_BACKOFF_NANOS << exponent);
    }
    states.put(normalized, new AttemptState(failures, blockedUntil));
  }

  /** Clears tracked failure history after a legitimate authentication succeeds. */
  public synchronized void recordSuccess(String key) {
    states.remove(normalizeKey(key));
  }

  public synchronized int trackedKeys() {
    return states.size();
  }

  private static String normalizeKey(String key) {
    if (key == null || key.isBlank()) {
      return "unknown";
    }
    return key.length() > 96 ? key.substring(0, 96) : key;
  }
}
