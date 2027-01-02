// 【模块职责】提供零冲突活跃锁定保护淘汰、全锁满容拒写与独立于源 IP 的全局账号退避限流胶囊。
// 【上游入口与下游输出】供 GatewayHandler/LoginRateLimiter 与 LauncherApi 1 行接入，输入账号与源 IP，输出放行/退避判定与写入结果。
// 【线程模型与不变量】读路径 checkAllowed 无锁 O(1)；写路径按表分段锁保障三步淘汰与容量硬上限 <= maxEntries，绝不驱逐活跃锁定项。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 L053_LockoutEvictionBypassFuzzTest 全量验收。
package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

public final class L053_LockoutPreservingLimiterGuard {
  public static final int GATEWAY_ACCOUNT_MAX_FAILURES = 5;
  public static final int GATEWAY_IP_MAX_FAILURES = 30;
  public static final long GATEWAY_WINDOW_MS = 60_000L;
  public static final long GATEWAY_LOCKOUT_MS = 60_000L;
  public static final int GATEWAY_MAX_ENTRIES = 16_384;

  public static final int LAUNCHER_ACCOUNT_MAX_FAILURES = 5;
  public static final int LAUNCHER_IP_MAX_FAILURES = 15;
  public static final long LAUNCHER_IDLE_TTL_MS = 15 * 60_000L;
  public static final long LAUNCHER_BASE_LOCKOUT_MS = 2_000L;
  public static final long LAUNCHER_MAX_LOCKOUT_MS = 60_000L;
  public static final int LAUNCHER_MAX_ENTRIES = 4_096;

  public static final long DEFAULT_SATURATED_RETRY_AFTER_MS = 1_000L;

  private static final L053_LockoutPreservingLimiterGuard SHARED_GATEWAY =
      forGatewayDefaults(System::currentTimeMillis);
  private static final L053_LockoutPreservingLimiterGuard SHARED_LAUNCHER =
      forLauncherDefaults(System::currentTimeMillis);

  private final Config config;
  private final LongSupplier clockMillis;
  private final BoundedTable ipTable;
  private final BoundedTable ipAccountTable;
  private final BoundedTable globalAccountTable;

  public enum WriteOutcome {
    UPDATED_EXISTING,
    INSERTED,
    REJECTED_TABLE_SATURATED_WITH_LOCKS,
    SKIPPED_EMPTY_KEY
  }

  public record Config(
      int accountMaxFailures, int ipMaxFailures, long windowMs, long baseLockoutMs,
      long maxLockoutMs, int maxEntries, long saturatedRetryAfterMs) {
    public Config {
      requirePositive(accountMaxFailures, "accountMaxFailures");
      requirePositive(ipMaxFailures, "ipMaxFailures");
      requirePositive(windowMs, "windowMs");
      requirePositive(baseLockoutMs, "baseLockoutMs");
      if (maxLockoutMs < baseLockoutMs) {
        throw new IllegalArgumentException("maxLockoutMs must be >= baseLockoutMs");
      }
      requirePositive(maxEntries, "maxEntries");
      requirePositive(saturatedRetryAfterMs, "saturatedRetryAfterMs");
    }

    public static Config gatewayDefaults() {
      return new Config(
          GATEWAY_ACCOUNT_MAX_FAILURES, GATEWAY_IP_MAX_FAILURES, GATEWAY_WINDOW_MS,
          GATEWAY_LOCKOUT_MS, GATEWAY_LOCKOUT_MS, GATEWAY_MAX_ENTRIES,
          DEFAULT_SATURATED_RETRY_AFTER_MS);
    }

    public static Config launcherDefaults() {
      return new Config(
          LAUNCHER_ACCOUNT_MAX_FAILURES, LAUNCHER_IP_MAX_FAILURES, LAUNCHER_IDLE_TTL_MS,
          LAUNCHER_BASE_LOCKOUT_MS, LAUNCHER_MAX_LOCKOUT_MS, LAUNCHER_MAX_ENTRIES,
          DEFAULT_SATURATED_RETRY_AFTER_MS);
    }

    public Config withMaxEntries(int newMaxEntries) {
      return new Config(
          accountMaxFailures, ipMaxFailures, windowMs, baseLockoutMs,
          maxLockoutMs, newMaxEntries, saturatedRetryAfterMs);
    }
  }

  public record Decision(
      boolean allowed, long retryAfterMs, String reason, WriteOutcome writeOutcome) {
    private static final Decision ALLOW_OK =
        new Decision(true, 0L, "ok", WriteOutcome.SKIPPED_EMPTY_KEY);

    public static Decision allow() {
      return ALLOW_OK;
    }

    public static Decision allow(WriteOutcome outcome) {
      WriteOutcome safeOutcome = outcome == null ? WriteOutcome.SKIPPED_EMPTY_KEY : outcome;
      return new Decision(true, 0L, "ok", safeOutcome);
    }

    public static Decision deny(long retryAfterMs, String reason, WriteOutcome outcome) {
      long boundedRetry = Math.max(1L, retryAfterMs);
      String safeReason = reason == null ? "denied" : reason;
      WriteOutcome safeOutcome = outcome == null ? WriteOutcome.SKIPPED_EMPTY_KEY : outcome;
      return new Decision(false, boundedRetry, safeReason, safeOutcome);
    }

    public long retryAfterSeconds() {
      if (retryAfterMs <= 0L) {
        return 0L;
      }
      return (retryAfterMs + 999L) / 1000L;
    }
  }

  private record FailureWindow(
      long windowStartMs, int failures, long lockedUntilMs, long lastAccessMs, long sequence) {
    boolean isLocked(long now) {
      return lockedUntilMs > now;
    }

    boolean isExpired(long now, long windowMs) {
      return !isLocked(now) && (now - lastAccessMs >= windowMs);
    }
  }

  private record WriteResult(WriteOutcome outcome, FailureWindow window) {
    long remainingLockoutMs(long now) {
      if (window == null || !window.isLocked(now)) {
        return 0L;
      }
      return window.lockedUntilMs() - now;
    }
  }

  private static final class BoundedTable {
    private final ConcurrentHashMap<String, FailureWindow> entries = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();
    private final int maxEntries;
    private final int maxFailures;
    private final long windowMs;
    private final long baseLockoutMs;
    private final long maxLockoutMs;
    private long nextSequence = 0L;

    BoundedTable(
        int maxEntries, int maxFailures, long windowMs, long baseLockoutMs, long maxLockoutMs) {
      this.maxEntries = maxEntries;
      this.maxFailures = maxFailures;
      this.windowMs = windowMs;
      this.baseLockoutMs = baseLockoutMs;
      this.maxLockoutMs = maxLockoutMs;
    }

    long remainingLockoutMs(String key, long now) {
      FailureWindow current = entries.get(key);
      if (current == null) {
        return 0L;
      }
      if (current.isLocked(now)) {
        return current.lockedUntilMs() - now;
      }
      if (current.isExpired(now, windowMs)) {
        entries.remove(key, current);
      }
      return 0L;
    }

    WriteResult recordFailure(String key, long now) {
      synchronized (writeLock) {
        FailureWindow existing = entries.get(key);
        if (existing != null) {
          FailureWindow updated = nextWindow(existing, now);
          entries.put(key, updated);
          return new WriteResult(WriteOutcome.UPDATED_EXISTING, updated);
        }
        if (entries.size() >= maxEntries && !makeRoomForNewEntryLocked(now)) {
          return new WriteResult(WriteOutcome.REJECTED_TABLE_SATURATED_WITH_LOCKS, null);
        }
        FailureWindow created = nextWindow(null, now);
        entries.put(key, created);
        return new WriteResult(WriteOutcome.INSERTED, created);
      }
    }

    void clear(String key) {
      synchronized (writeLock) {
        entries.remove(key);
      }
    }

    int size() {
      return entries.size();
    }

    private boolean makeRoomForNewEntryLocked(long now) {
      // 第一步：清理全部已过期条目（!isLocked && isExpired）
      for (Map.Entry<String, FailureWindow> entry : entries.entrySet()) {
        FailureWindow value = entry.getValue();
        if (value.isExpired(now, windowMs)) {
          entries.remove(entry.getKey(), value);
        }
      }
      if (entries.size() < maxEntries) {
        return true;
      }
      // 第二步：仅淘汰 lastAccessMs 最早且未锁定的条目，严格跳过所有活跃锁定项
      String victimKey = findOldestUnlockedKeyLocked(now);
      if (victimKey != null) {
        entries.remove(victimKey);
        return entries.size() < maxEntries;
      }
      // 第三步：整表均处于活跃锁定状态，绝不驱逐活跃锁定项并拒绝新未锁写入
      return false;
    }

    private String findOldestUnlockedKeyLocked(long now) {
      String oldestKey = null;
      long oldestAccess = Long.MAX_VALUE;
      long oldestSeq = Long.MAX_VALUE;
      for (Map.Entry<String, FailureWindow> entry : entries.entrySet()) {
        FailureWindow value = entry.getValue();
        if (value.isLocked(now)) {
          continue;
        }
        boolean earlierAccess = value.lastAccessMs() < oldestAccess;
        boolean sameAccessEarlierSeq =
            value.lastAccessMs() == oldestAccess && value.sequence() < oldestSeq;
        if (earlierAccess || sameAccessEarlierSeq) {
          oldestAccess = value.lastAccessMs();
          oldestSeq = value.sequence();
          oldestKey = entry.getKey();
        }
      }
      return oldestKey;
    }

    private FailureWindow nextWindow(FailureWindow existing, long now) {
      long seq = ++nextSequence;
      if (existing == null || existing.isExpired(now, windowMs)) {
        long lockedUntil = maxFailures <= 1 ? now + baseLockoutMs : 0L;
        return new FailureWindow(now, 1, lockedUntil, now, seq);
      }
      if (existing.isLocked(now)) {
        return new FailureWindow(
            existing.windowStartMs(), existing.failures() + 1, existing.lockedUntilMs(), now, seq);
      }
      int nextFailures = existing.failures() + 1;
      long lockedUntil = 0L;
      if (nextFailures >= maxFailures) {
        lockedUntil = now + computeBackoffMs(nextFailures - maxFailures);
      }
      return new FailureWindow(existing.windowStartMs(), nextFailures, lockedUntil, now, seq);
    }

    private long computeBackoffMs(int excessFailures) {
      long backoff = baseLockoutMs;
      int steps = Math.min(excessFailures, 20);
      for (int i = 0; i < steps; i++) {
        if (backoff >= maxLockoutMs / 2L) {
          return maxLockoutMs;
        }
        backoff *= 2L;
      }
      return Math.min(backoff, maxLockoutMs);
    }
  }

  public L053_LockoutPreservingLimiterGuard() {
    this(Config.gatewayDefaults(), System::currentTimeMillis);
  }

  public L053_LockoutPreservingLimiterGuard(Config config, LongSupplier clockMillis) {
    this.config = Objects.requireNonNull(config, "config");
    this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    this.ipTable =
        new BoundedTable(
            config.maxEntries(), config.ipMaxFailures(), config.windowMs(),
            config.baseLockoutMs(), config.maxLockoutMs());
    this.ipAccountTable =
        new BoundedTable(
            config.maxEntries(), config.accountMaxFailures(), config.windowMs(),
            config.baseLockoutMs(), config.maxLockoutMs());
    this.globalAccountTable =
        new BoundedTable(
            config.maxEntries(), config.accountMaxFailures(), config.windowMs(),
            config.baseLockoutMs(), config.maxLockoutMs());
  }

  public static L053_LockoutPreservingLimiterGuard shared() {
    return SHARED_GATEWAY;
  }

  public static L053_LockoutPreservingLimiterGuard sharedGateway() {
    return SHARED_GATEWAY;
  }

  public static L053_LockoutPreservingLimiterGuard sharedLauncher() {
    return SHARED_LAUNCHER;
  }

  public static L053_LockoutPreservingLimiterGuard forGatewayDefaults() {
    return forGatewayDefaults(System::currentTimeMillis);
  }

  public static L053_LockoutPreservingLimiterGuard forGatewayDefaults(LongSupplier clock) {
    return new L053_LockoutPreservingLimiterGuard(Config.gatewayDefaults(), clock);
  }

  public static L053_LockoutPreservingLimiterGuard forLauncherDefaults() {
    return forLauncherDefaults(System::currentTimeMillis);
  }

  public static L053_LockoutPreservingLimiterGuard forLauncherDefaults(LongSupplier clock) {
    return new L053_LockoutPreservingLimiterGuard(Config.launcherDefaults(), clock);
  }

  public Config config() {
    return config;
  }

  public Decision checkAllowed(String account, String remoteIp) {
    long now = clockMillis.getAsLong();
    String canonicalAccount = normalizeAccount(account);
    String normalizedIp = normalizeIp(remoteIp);

    long globalRemaining =
        canonicalAccount.isEmpty() ? 0L : globalAccountTable.remainingLockoutMs(canonicalAccount, now);
    long ipAccountRemaining = 0L;
    if (!canonicalAccount.isEmpty() && !normalizedIp.isEmpty()) {
      ipAccountRemaining =
          ipAccountTable.remainingLockoutMs(ipAccountKey(normalizedIp, canonicalAccount), now);
    }
    long ipRemaining = normalizedIp.isEmpty() ? 0L : ipTable.remainingLockoutMs(normalizedIp, now);

    return resolveLockoutDecision(
        ipAccountRemaining, globalRemaining, ipRemaining, WriteOutcome.SKIPPED_EMPTY_KEY);
  }

  public Decision recordFailure(String account, String remoteIp) {
    long now = clockMillis.getAsLong();
    String canonicalAccount = normalizeAccount(account);
    String normalizedIp = normalizeIp(remoteIp);

    WriteResult globalResult = null;
    if (!canonicalAccount.isEmpty()) {
      globalResult = globalAccountTable.recordFailure(canonicalAccount, now);
    }
    WriteResult ipAccountResult = null;
    if (!canonicalAccount.isEmpty() && !normalizedIp.isEmpty()) {
      ipAccountResult =
          ipAccountTable.recordFailure(ipAccountKey(normalizedIp, canonicalAccount), now);
    }
    WriteResult ipResult = null;
    if (!normalizedIp.isEmpty()) {
      ipResult = ipTable.recordFailure(normalizedIp, now);
    }

    WriteOutcome mergedOutcome = mergeOutcomes(globalResult, ipAccountResult, ipResult);
    long globalRemaining = globalResult == null ? 0L : globalResult.remainingLockoutMs(now);
    long ipAccountRemaining = ipAccountResult == null ? 0L : ipAccountResult.remainingLockoutMs(now);
    long ipRemaining = ipResult == null ? 0L : ipResult.remainingLockoutMs(now);

    Decision lockDecision =
        resolveLockoutDecision(ipAccountRemaining, globalRemaining, ipRemaining, mergedOutcome);
    if (!lockDecision.allowed()) {
      return lockDecision;
    }
    if (mergedOutcome == WriteOutcome.REJECTED_TABLE_SATURATED_WITH_LOCKS) {
      return Decision.deny(
          config.saturatedRetryAfterMs(), "table_saturated_with_locks", mergedOutcome);
    }
    return Decision.allow(mergedOutcome);
  }

  public void recordSuccess(String account) {
    recordSuccess(account, null);
  }

  public void recordSuccess(String account, String remoteIp) {
    String canonicalAccount = normalizeAccount(account);
    if (canonicalAccount.isEmpty()) {
      return;
    }
    globalAccountTable.clear(canonicalAccount);
    String normalizedIp = normalizeIp(remoteIp);
    if (!normalizedIp.isEmpty()) {
      ipAccountTable.clear(ipAccountKey(normalizedIp, canonicalAccount));
    }
  }

  public int trackedIpCount() {
    return ipTable.size();
  }

  public int trackedIpAccountCount() {
    return ipAccountTable.size();
  }

  public int trackedGlobalAccountCount() {
    return globalAccountTable.size();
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

  private static String ipAccountKey(String normalizedIp, String canonicalAccount) {
    return normalizedIp + "|" + canonicalAccount;
  }

  private static Decision resolveLockoutDecision(
      long ipAccountRemaining, long globalRemaining, long ipRemaining, WriteOutcome outcome) {
    if (ipAccountRemaining <= 0L && globalRemaining <= 0L && ipRemaining <= 0L) {
      return Decision.allow(outcome);
    }
    if (ipAccountRemaining >= globalRemaining && ipAccountRemaining >= ipRemaining) {
      return Decision.deny(ipAccountRemaining, "account_locked", outcome);
    }
    if (globalRemaining >= ipRemaining) {
      return Decision.deny(globalRemaining, "global_account_locked", outcome);
    }
    return Decision.deny(ipRemaining, "ip_locked", outcome);
  }

  private static WriteOutcome mergeOutcomes(
      WriteResult globalResult, WriteResult ipAccountResult, WriteResult ipResult) {
    WriteOutcome outcome = WriteOutcome.SKIPPED_EMPTY_KEY;
    WriteResult[] results = {globalResult, ipAccountResult, ipResult};
    for (WriteResult result : results) {
      if (result == null) {
        continue;
      }
      if (result.outcome() == WriteOutcome.REJECTED_TABLE_SATURATED_WITH_LOCKS) {
        return WriteOutcome.REJECTED_TABLE_SATURATED_WITH_LOCKS;
      }
      if (result.outcome() == WriteOutcome.INSERTED) {
        outcome = WriteOutcome.INSERTED;
      } else if (outcome == WriteOutcome.SKIPPED_EMPTY_KEY) {
        outcome = result.outcome();
      }
    }
    return outcome;
  }

  private static void requirePositive(long value, String name) {
    if (value <= 0L) {
      throw new IllegalArgumentException(name + " must be > 0");
    }
  }
}
