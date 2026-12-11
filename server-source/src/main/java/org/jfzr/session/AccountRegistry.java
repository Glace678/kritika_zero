package org.jfzr.session;

import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Gateway-to-Game handoff token registry with O(1) ordered TTL expiration,
 * global pending cap, and per-account anti-DoS cap.
 */
public final class AccountRegistry {
  public record TransferGrant(
      String channelId, String accountLogin, String transferKey, long issuedNanos, long expiresAtNanos) {
    public boolean isExpired(long nowNanos) {
      return nowNanos - expiresAtNanos >= 0L;
    }
  }

  private final Map<String, TransferGrant> awaiting = new LinkedHashMap<>();
  private final Map<String, Integer> outstanding = new HashMap<>();
  private final long ttlNanos;
  private final int maxPending;
  private final int perAccount;
  private final LongSupplier clock;

  public AccountRegistry() {
    this(Duration.ofMinutes(2), 4096, System::nanoTime);
  }

  public AccountRegistry(long ttlMillis) {
    this(Duration.ofMillis(Math.max(5_000L, ttlMillis)), 4096, System::nanoTime);
  }

  public AccountRegistry(Duration ttl, int bound, LongSupplier clock) {
    if (ttl == null || ttl.isNegative() || ttl.isZero() || bound < 1) {
      throw new IllegalArgumentException("invalid ticket policy");
    }
    this.ttlNanos = ttl.toNanos();
    this.maxPending = bound;
    this.clock = Objects.requireNonNull(clock, "clock");
    this.perAccount =
        Math.max(1, Math.min(Math.max(1, bound - 1), Integer.getInteger("jfzr.gateway.pendingPerAccount", 8)));
  }

  private int expireLocked(long nowNanos) {
    int removed = 0;
    Iterator<Map.Entry<String, TransferGrant>> it = awaiting.entrySet().iterator();
    while (it.hasNext()) {
      TransferGrant grant = it.next().getValue();
      if (!grant.isExpired(nowNanos)) {
        break;
      }
      releaseAccountLocked(grant.accountLogin());
      it.remove();
      removed++;
    }
    return removed;
  }

  private void releaseAccountLocked(String account) {
    outstanding.computeIfPresent(account, (key, count) -> count <= 1 ? null : count - 1);
  }

  public synchronized String issue(String channel, String account) {
    if (channel == null || channel.isBlank() || account == null || account.isBlank()) {
      throw new IllegalStateException("Cannot transfer an unauthenticated session");
    }
    long now = clock.getAsLong();
    expireLocked(now);
    if (awaiting.size() >= maxPending) {
      throw new IllegalStateException("Too many pending channel transfers");
    }
    if (outstanding.getOrDefault(account, 0) >= perAccount) {
      throw new IllegalStateException("Account already has pending channel transfers");
    }
    String token = UUID.randomUUID().toString();
    awaiting.put(token, new TransferGrant(channel, account, token, now, now + ttlNanos));
    outstanding.merge(account, 1, Integer::sum);
    return token;
  }

  public synchronized boolean claim(String channel, String account, String token) {
    if (token == null || token.length() != 36) {
      return false;
    }
    long now = clock.getAsLong();
    expireLocked(now);
    TransferGrant grant = awaiting.get(token);
    if (grant == null || grant.isExpired(now)
        || !grant.channelId().equals(channel)
        || !grant.accountLogin().equals(account)) {
      return false;
    }
    awaiting.remove(token);
    releaseAccountLocked(grant.accountLogin());
    return true;
  }

  public String issueTransfer(String channelId, String accountLogin) {
    String safeChannel = (channelId == null || channelId.isBlank()) ? "local-game" : channelId;
    return issue(safeChannel, Objects.requireNonNull(accountLogin, "accountLogin"));
  }

  public synchronized void registerTransfer(String channelId, String accountLogin, String transferKey) {
    Objects.requireNonNull(accountLogin, "accountLogin");
    Objects.requireNonNull(transferKey, "transferKey");
    long now = clock.getAsLong();
    expireLocked(now);
    if (awaiting.size() >= maxPending) {
      throw new IllegalStateException("Too many pending channel transfers");
    }
    String safeChannel = (channelId == null || channelId.isBlank()) ? "local-game" : channelId;
    TransferGrant prev = awaiting.put(transferKey, new TransferGrant(safeChannel, accountLogin, transferKey, now, now + ttlNanos));
    if (prev != null) {
      releaseAccountLocked(prev.accountLogin());
    }
    outstanding.merge(accountLogin, 1, Integer::sum);
  }

  public synchronized TransferGrant consumeTransfer(String channelId, String accountLogin, String transferKey) {
    if (accountLogin == null || transferKey == null) {
      return null;
    }
    long now = clock.getAsLong();
    expireLocked(now);
    TransferGrant grant = awaiting.get(transferKey);
    if (grant == null || grant.isExpired(now)) {
      return null;
    }
    if (!grant.accountLogin().equals(accountLogin)) {
      return null;
    }
    if (channelId != null && !channelId.isEmpty() && !grant.channelId().equals(channelId)) {
      return null;
    }
    awaiting.remove(transferKey);
    releaseAccountLocked(grant.accountLogin());
    return grant;
  }

  public synchronized int pruneExpired() {
    return expireLocked(clock.getAsLong());
  }

  public synchronized int pendingCount() {
    expireLocked(clock.getAsLong());
    return awaiting.size();
  }

  public synchronized void clear() {
    awaiting.clear();
    outstanding.clear();
  }
}
