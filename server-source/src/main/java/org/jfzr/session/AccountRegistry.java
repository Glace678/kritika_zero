// 【模块职责】管理自有登录阶段的账户授权与归属交接。
// 【上游入口与下游输出】启动及网关阶段使用注册表发出并领取会话授权。
// 【线程模型与不变量】同步操作维护期限和唯一归属；清理不能残留已结束会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】只用隔离账户的正常交接和退出夹具回归。
package org.jfzr.session;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Owned by one server context. Normal gateway disconnect does not revoke a ticket in transit. */
public final class AccountRegistry {
  private record Grant(String channel, String account, long issued) {}

  private final Map<String, Grant> awaiting = new LinkedHashMap<>();
  private final long ttlNanos;
  private final int maxPending;
  private final int perAccount;
  private final Map<String, Integer> outstanding = new java.util.HashMap<>();
  private final LongSupplier clock;

  public AccountRegistry() {
    this(Duration.ofMinutes(2), 4096, System::nanoTime);
  }

  public AccountRegistry(Duration ttl, int bound, LongSupplier clock) {
    if (ttl.isNegative() || ttl.isZero() || bound < 1) {
      throw new IllegalArgumentException("invalid ticket policy");
    }

    ttlNanos = ttl.toNanos();
    maxPending = bound;
    this.clock = java.util.Objects.requireNonNull(clock);
    perAccount =
        Math.max(
            1,
            Math.min(
                Math.max(1, bound - 1), Integer.getInteger("jfzr.gateway.pendingPerAccount", 1)));
  }

  static String normalizeAccount(String account) {
    return account == null ? "" : account.trim().toLowerCase(Locale.ROOT);
  }

  private void expire(long now) {
    var it = awaiting.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      if (now - entry.getValue().issued() < ttlNanos) {
        break;
      }

      release(entry.getValue().account());
      it.remove();
    }
  }

  private void release(String normalizedAccount) {
    outstanding.computeIfPresent(normalizedAccount, (key, n) -> n <= 1 ? null : n - 1);
  }

  private boolean evictOldest(String normalizedAccount) {
    var it = awaiting.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      if (entry.getValue().account().equals(normalizedAccount)) {
        it.remove();
        release(normalizedAccount);
        return true;
      }
    }
    return false;
  }

  public synchronized String issue(String channel, String account) {
    String normalizedAccount = normalizeAccount(account);
    if (channel == null || channel.isBlank() || normalizedAccount.isEmpty()) {
      throw new IllegalStateException("Cannot transfer an unauthenticated session");
    }

    long now = clock.getAsLong();
    expire(now);
    while (outstanding.getOrDefault(normalizedAccount, 0) >= perAccount) {
      if (!evictOldest(normalizedAccount)) {
        break;
      }
    }

    if (awaiting.size() >= maxPending) {
      throw new IllegalStateException("Too many pending channel transfers");
    }

    String token = UUID.randomUUID().toString();
    awaiting.put(token, new Grant(channel, normalizedAccount, now));
    outstanding.merge(normalizedAccount, 1, Integer::sum);
    return token;
  }

  public synchronized boolean claim(String channel, String account, String token) {
    String accountKey = SessionManager.accountKey(account);
    if (token == null || token.length() != 36 || accountKey.isEmpty()) {
      return false;
    }

    String normalizedAccount = normalizeAccount(account);
    if (normalizedAccount.isEmpty()) {
      return false;
    }

    expire(clock.getAsLong());
    Grant grant = awaiting.get(token);
    if (grant == null
        || !grant.channel().equals(channel)
        || !grant.account().equals(normalizedAccount)) {
      return false;
    }

    awaiting.remove(token);
    release(grant.account());
    return true;
  }

  private static String normalizeAccount(String account) {
    return account == null ? "" : account.trim().toLowerCase(Locale.ROOT);
  }

  public synchronized int revokeByAccount(String account) {
    String normalized = normalizeAccount(account);
    if (normalized.isEmpty()) {
      return 0;
    }

    expire(clock.getAsLong());
    int revoked = 0;
    var it = awaiting.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      if (normalizeAccount(entry.getValue().account()).equals(normalized)) {
        release(entry.getValue().account());
        it.remove();
        revoked++;
      }
    }
    outstanding.keySet().removeIf(key -> normalizeAccount(key).equals(normalized));
    return revoked;
  }
}
