// 【模块职责】提供零冲突登录失败频控、指数退避锁定、注册限流及单账号会话池配额守卫胶囊。
// 【上游入口与下游输出】供 GatewayHandler 与 LauncherApi 1 行接入，输入账号/IP/会话池，输出放行判定与淘汰计数。
// 【线程模型与不变量】全并发线程安全；读路径 O(1) 无锁，内部映射表受 maxTrackedKeys 硬上限约束且按归一化键归并。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 L053_LoginBruteforceFuzzTest 全量验证。
package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

public final class L053_LoginThrottleAndPoolGuard {
  public static final int DEFAULT_ACCOUNT_FAILURE_THRESHOLD = 5;
  public static final int DEFAULT_IP_FAILURE_THRESHOLD = 15;
  public static final long DEFAULT_FAILURE_WINDOW_MS = 300_000L;
  public static final long DEFAULT_BASE_LOCKOUT_MS = 15_000L;
  public static final long DEFAULT_MAX_LOCKOUT_MS = 900_000L;
  public static final int DEFAULT_REGISTER_MAX_PER_WINDOW = 5;
  public static final long DEFAULT_REGISTER_WINDOW_MS = 600_000L;
  public static final int DEFAULT_MAX_PER_ACCOUNT_SESSIONS = 4;
  public static final int DEFAULT_MAX_TRACKED_KEYS = 8_192;

  private static final L053_LoginThrottleAndPoolGuard SHARED = new L053_LoginThrottleAndPoolGuard();

  private final Config config;
  private final LongSupplier nowMillis;
  private final ConcurrentHashMap<String, FailureState> accountFailures = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, FailureState> ipFailures = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, RegisterState> registerWindows =
      new ConcurrentHashMap<>();
  private final Object accountCapLock = new Object();
  private final Object ipCapLock = new Object();
  private final Object registerCapLock = new Object();

  public record Config(
      int accountFailureThreshold,
      int ipFailureThreshold,
      long failureWindowMs,
      long baseLockoutMs,
      long maxLockoutMs,
      int registerMaxPerWindow,
      long registerWindowMs,
      int maxPerAccountSessions,
      int maxTrackedKeys) {
    public Config {
      requirePositive(accountFailureThreshold, "accountFailureThreshold");
      requirePositive(ipFailureThreshold, "ipFailureThreshold");
      requirePositive(failureWindowMs, "failureWindowMs");
      requirePositive(baseLockoutMs, "baseLockoutMs");
      if (maxLockoutMs < baseLockoutMs) {
        throw new IllegalArgumentException("maxLockoutMs must be >= baseLockoutMs");
      }
      requirePositive(registerMaxPerWindow, "registerMaxPerWindow");
      requirePositive(registerWindowMs, "registerWindowMs");
      requirePositive(maxPerAccountSessions, "maxPerAccountSessions");
      requirePositive(maxTrackedKeys, "maxTrackedKeys");
    }

    public static Config defaults() {
      return new Config(
          DEFAULT_ACCOUNT_FAILURE_THRESHOLD,
          DEFAULT_IP_FAILURE_THRESHOLD,
          DEFAULT_FAILURE_WINDOW_MS,
          DEFAULT_BASE_LOCKOUT_MS,
          DEFAULT_MAX_LOCKOUT_MS,
          DEFAULT_REGISTER_MAX_PER_WINDOW,
          DEFAULT_REGISTER_WINDOW_MS,
          DEFAULT_MAX_PER_ACCOUNT_SESSIONS,
          DEFAULT_MAX_TRACKED_KEYS);
    }
  }

  public record Decision(boolean allowed, long retryAfterMs, String reason) {
    private static final Decision ALLOW = new Decision(true, 0L, "ok");

    public static Decision allow() {
      return ALLOW;
    }

    public static Decision deny(long retryAfterMs, String reason) {
      long boundedRetry = Math.max(1L, retryAfterMs);
      String normalizedReason = reason == null ? "denied" : reason;
      return new Decision(false, boundedRetry, normalizedReason);
    }
  }

  private record FailureState(
      int failures, long windowStartMs, long lockedUntilMs, long lastSeenMs) {
    boolean isStale(long now, long failureWindowMs) {
      return now >= lockedUntilMs && (now - lastSeenMs) > failureWindowMs;
    }
  }

  private record RegisterState(long[] timestamps, long lastSeenMs) {
    boolean isStale(long now, long registerWindowMs) {
      return (now - lastSeenMs) > registerWindowMs;
    }
  }

  private record SessionEntry<V>(String token, V value, long expireMs) {}

  public L053_LoginThrottleAndPoolGuard() {
    this(Config.defaults(), System::currentTimeMillis);
  }

  public L053_LoginThrottleAndPoolGuard(LongSupplier nowMillis) {
    this(Config.defaults(), nowMillis);
  }

  public L053_LoginThrottleAndPoolGuard(Config config, LongSupplier nowMillis) {
    this.config = Objects.requireNonNull(config, "config");
    this.nowMillis = Objects.requireNonNull(nowMillis, "nowMillis");
  }

  public static L053_LoginThrottleAndPoolGuard shared() {
    return SHARED;
  }

  public Config config() {
    return config;
  }

  public Decision checkAllowed(String account, String remoteIp) {
    long now = nowMillis.getAsLong();
    String normAccount = normalizeAccount(account);
    if (!normAccount.isEmpty()) {
      FailureState accountState = accountFailures.get(normAccount);
      if (accountState != null && accountState.lockedUntilMs() > now) {
        return Decision.deny(accountState.lockedUntilMs() - now, "account_locked");
      }
    }
    String normIp = normalizeIp(remoteIp);
    if (!normIp.isEmpty()) {
      FailureState ipState = ipFailures.get(normIp);
      if (ipState != null && ipState.lockedUntilMs() > now) {
        return Decision.deny(ipState.lockedUntilMs() - now, "ip_locked");
      }
    }
    return Decision.allow();
  }

  public Decision recordFailure(String account, String remoteIp) {
    long now = nowMillis.getAsLong();
    FailureState accountState = null;
    FailureState ipState = null;
    String normAccount = normalizeAccount(account);
    if (!normAccount.isEmpty()) {
      accountState =
          updateFailure(
              accountFailures, accountCapLock, normAccount, config.accountFailureThreshold(), now);
    }
    String normIp = normalizeIp(remoteIp);
    if (!normIp.isEmpty()) {
      ipState = updateFailure(ipFailures, ipCapLock, normIp, config.ipFailureThreshold(), now);
    }
    if (accountState != null && accountState.lockedUntilMs() > now) {
      return Decision.deny(accountState.lockedUntilMs() - now, "account_locked");
    }
    if (ipState != null && ipState.lockedUntilMs() > now) {
      return Decision.deny(ipState.lockedUntilMs() - now, "ip_locked");
    }
    return Decision.allow();
  }

  public void recordSuccess(String account, String remoteIp) {
    String normAccount = normalizeAccount(account);
    if (!normAccount.isEmpty()) {
      accountFailures.remove(normAccount);
    }
    String normIp = normalizeIp(remoteIp);
    if (!normIp.isEmpty()) {
      ipFailures.remove(normIp);
    }
  }

  public Decision checkRegisterAllowed(String remoteIp) {
    return checkRegisterAllowed(remoteIp, nowMillis.getAsLong());
  }

  public Decision checkRegisterAllowed(String remoteIp, long nowMs) {
    RegisterState existing = registerWindows.get(normalizeRegisterKey(remoteIp));
    if (existing == null) {
      return Decision.allow();
    }
    long cutoff = nowMs - config.registerWindowMs();
    int activeCount = 0;
    long oldestActive = Long.MAX_VALUE;
    for (long ts : existing.timestamps()) {
      if (ts > cutoff) {
        activeCount++;
        if (ts < oldestActive) {
          oldestActive = ts;
        }
      }
    }
    if (activeCount >= config.registerMaxPerWindow()) {
      long retryAfter = Math.max(1L, (oldestActive + config.registerWindowMs()) - nowMs);
      return Decision.deny(retryAfter, "register_rate_limited");
    }
    return Decision.allow();
  }

  public Decision recordRegisterSuccess(String remoteIp) {
    return recordRegisterSuccess(remoteIp, nowMillis.getAsLong());
  }

  public Decision recordRegisterSuccess(String remoteIp, long nowMs) {
    String key = normalizeRegisterKey(remoteIp);
    Decision[] holder = new Decision[] {Decision.allow()};
    computeBounded(
        registerWindows,
        registerCapLock,
        key,
        RegisterState::lastSeenMs,
        state -> state.isStale(nowMs, config.registerWindowMs()),
        (k, existing) -> nextRegisterState(existing, nowMs, holder));
    return holder[0];
  }

  public Decision checkAndRecordRegister(String remoteIp) {
    return recordRegisterSuccess(remoteIp, nowMillis.getAsLong());
  }

  public <V> int enforcePerAccountQuota(
      ConcurrentMap<String, V> sessions,
      String account,
      int maxPerAccount,
      Function<? super V, String> accountExtractor,
      ToLongFunction<? super V> expireExtractor) {
    Objects.requireNonNull(sessions, "sessions");
    Objects.requireNonNull(accountExtractor, "accountExtractor");
    Objects.requireNonNull(expireExtractor, "expireExtractor");
    if (maxPerAccount < 0) {
      throw new IllegalArgumentException("maxPerAccount must be >= 0");
    }
    long now = nowMillis.getAsLong();
    sessions.entrySet().removeIf(entry -> isExpiredEntry(entry.getValue(), expireExtractor, now));
    String normAccount = normalizeAccount(account);
    if (normAccount.isEmpty()) {
      return 0;
    }
    List<SessionEntry<V>> owned = collectOwnedSessions(sessions, normAccount, accountExtractor, expireExtractor);
    if (owned.size() <= maxPerAccount) {
      return 0;
    }
    owned.sort(Comparator.comparingLong(SessionEntry<V>::expireMs).thenComparing(SessionEntry::token));
    int toEvict = owned.size() - maxPerAccount;
    int evicted = 0;
    for (int i = 0; i < toEvict; i++) {
      SessionEntry<V> target = owned.get(i);
      if (sessions.remove(target.token(), target.value())) {
        evicted++;
      }
    }
    return evicted;
  }

  public <V> int reserveAccountSessionSlot(
      ConcurrentMap<String, V> sessions,
      String account,
      int maxPerAccount,
      Function<? super V, String> accountExtractor,
      ToLongFunction<? super V> expireExtractor) {
    requirePositive(maxPerAccount, "maxPerAccount");
    return enforcePerAccountQuota(
        sessions, account, maxPerAccount - 1, accountExtractor, expireExtractor);
  }

  public <V> int reserveAccountSessionSlot(
      ConcurrentMap<String, V> sessions,
      String account,
      Function<? super V, String> accountExtractor,
      ToLongFunction<? super V> expireExtractor) {
    return reserveAccountSessionSlot(
        sessions, account, config.maxPerAccountSessions(), accountExtractor, expireExtractor);
  }

  public <V> int revokeAccountSessions(
      ConcurrentMap<String, V> sessions,
      String account,
      Function<? super V, String> accountExtractor) {
    Objects.requireNonNull(sessions, "sessions");
    Objects.requireNonNull(accountExtractor, "accountExtractor");
    String normAccount = normalizeAccount(account);
    if (normAccount.isEmpty()) {
      return 0;
    }
    int removed = 0;
    for (Map.Entry<String, V> entry : sessions.entrySet()) {
      V value = entry.getValue();
      if (value != null && normAccount.equals(normalizeAccount(accountExtractor.apply(value)))) {
        if (sessions.remove(entry.getKey(), value)) {
          removed++;
        }
      }
    }
    return removed;
  }

  public int trackedAccountCount() {
    return accountFailures.size();
  }

  public int trackedIpCount() {
    return ipFailures.size();
  }

  public int trackedRegisterIpCount() {
    return registerWindows.size();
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
    return remoteIp.trim().toLowerCase(Locale.ROOT);
  }

  private static String normalizeRegisterKey(String remoteIp) {
    String normIp = normalizeIp(remoteIp);
    return normIp.isEmpty() ? "local" : normIp;
  }

  private FailureState updateFailure(
      ConcurrentHashMap<String, FailureState> map,
      Object capLock,
      String key,
      int threshold,
      long now) {
    return computeBounded(
        map,
        capLock,
        key,
        FailureState::lastSeenMs,
        state -> state.isStale(now, config.failureWindowMs()),
        (k, existing) -> nextFailureState(existing, threshold, now));
  }

  private <T> T computeBounded(
      ConcurrentHashMap<String, T> map,
      Object capLock,
      String key,
      ToLongFunction<T> lastSeenExtractor,
      Predicate<T> isExpired,
      BiFunction<String, T, T> remapping) {
    if (!map.containsKey(key) && map.size() >= config.maxTrackedKeys()) {
      synchronized (capLock) {
        evictIfFull(map, lastSeenExtractor, isExpired);
        return map.compute(key, remapping);
      }
    }
    T updated = map.compute(key, remapping);
    if (map.size() > config.maxTrackedKeys()) {
      synchronized (capLock) {
        evictIfFull(map, lastSeenExtractor, isExpired);
      }
    }
    return updated;
  }

  private FailureState nextFailureState(FailureState existing, int threshold, long now) {
    int failures;
    long windowStart;
    long existingLock = 0L;
    if (existing == null || existing.isStale(now, config.failureWindowMs())) {
      failures = 1;
      windowStart = now;
    } else {
      failures = existing.failures() + 1;
      windowStart = existing.windowStartMs();
      existingLock = existing.lockedUntilMs();
    }
    long lockedUntil = existingLock;
    if (failures >= threshold) {
      long backoff = computeBackoffMs(failures - threshold);
      lockedUntil = Math.max(existingLock, now + backoff);
    }
    return new FailureState(failures, windowStart, lockedUntil, now);
  }

  private long computeBackoffMs(int excessFailures) {
    long backoff = config.baseLockoutMs();
    int steps = Math.min(excessFailures, 20);
    for (int i = 0; i < steps; i++) {
      if (backoff >= config.maxLockoutMs() / 2L) {
        return config.maxLockoutMs();
      }
      backoff *= 2L;
    }
    return Math.min(backoff, config.maxLockoutMs());
  }

  private RegisterState nextRegisterState(RegisterState existing, long now, Decision[] holder) {
    long cutoff = now - config.registerWindowMs();
    long[] prev = existing == null ? new long[0] : existing.timestamps();
    long[] active = new long[prev.length + 1];
    int count = 0;
    long oldestActive = Long.MAX_VALUE;
    for (long ts : prev) {
      if (ts > cutoff) {
        active[count++] = ts;
        if (ts < oldestActive) {
          oldestActive = ts;
        }
      }
    }
    if (count >= config.registerMaxPerWindow()) {
      long retryAfter = Math.max(1L, (oldestActive + config.registerWindowMs()) - now);
      holder[0] = Decision.deny(retryAfter, "register_rate_limited");
      long[] kept = new long[count];
      System.arraycopy(active, 0, kept, 0, count);
      return new RegisterState(kept, now);
    }
    active[count++] = now;
    long[] updated = new long[count];
    System.arraycopy(active, 0, updated, 0, count);
    holder[0] = Decision.allow();
    return new RegisterState(updated, now);
  }

  private <T> void evictIfFull(
      ConcurrentHashMap<String, T> map,
      ToLongFunction<T> lastSeenExtractor,
      Predicate<T> isExpired) {
    if (map.size() < config.maxTrackedKeys()) {
      return;
    }
    map.entrySet().removeIf(entry -> isExpired.test(entry.getValue()));
    if (map.size() < config.maxTrackedKeys()) {
      return;
    }
    int evictCount = Math.max(1, config.maxTrackedKeys() / 8);
    int targetSize = Math.max(0, config.maxTrackedKeys() - evictCount);
    List<Map.Entry<String, T>> snapshot = new ArrayList<>(map.entrySet());
    snapshot.sort(Comparator.comparingLong(entry -> lastSeenExtractor.applyAsLong(entry.getValue())));
    int idx = 0;
    while (map.size() > targetSize && idx < snapshot.size()) {
      Map.Entry<String, T> victim = snapshot.get(idx++);
      map.remove(victim.getKey(), victim.getValue());
    }
  }

  private static <V> boolean isExpiredEntry(
      V value, ToLongFunction<? super V> expireExtractor, long now) {
    return value == null || expireExtractor.applyAsLong(value) < now;
  }

  private static <V> List<SessionEntry<V>> collectOwnedSessions(
      ConcurrentMap<String, V> sessions,
      String normAccount,
      Function<? super V, String> accountExtractor,
      ToLongFunction<? super V> expireExtractor) {
    List<SessionEntry<V>> owned = new ArrayList<>();
    for (Map.Entry<String, V> entry : sessions.entrySet()) {
      V value = entry.getValue();
      if (value != null && normAccount.equals(normalizeAccount(accountExtractor.apply(value)))) {
        owned.add(new SessionEntry<>(entry.getKey(), value, expireExtractor.applyAsLong(value)));
      }
    }
    return owned;
  }

  private static void requirePositive(long value, String name) {
    if (value <= 0L) {
      throw new IllegalArgumentException(name + " must be > 0");
    }
  }
}
