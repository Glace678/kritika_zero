package org.jfzr.session;

import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Lock-free Gateway-to-Game handoff token registry with bounded TTL expiration pruning.
 */
public final class AccountRegistry {
  public record TransferGrant(
      String channelId, String accountLogin, String transferKey, long expiresAtNanos) {
    public boolean isExpired(long nowNanos) {
      return nowNanos - expiresAtNanos >= 0L;
    }
  }

  private final ConcurrentHashMap<String, TransferGrant> awaitingByToken = new ConcurrentHashMap<>();
  private final long ttlNanos;
  private final int maxPending;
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
  }

  public String issue(String channel, String account) {
    if (channel == null || channel.isBlank() || account == null || account.isBlank()) {
      throw new IllegalStateException("Cannot transfer an unauthenticated session");
    }
    long now = clock.getAsLong();
    pruneExpiredNanos(now);
    if (awaitingByToken.size() >= maxPending) {
      throw new IllegalStateException("Too many pending channel transfers");
    }
    String token = UUID.randomUUID().toString();
    awaitingByToken.put(token, new TransferGrant(channel, account, token, now + ttlNanos));
    return token;
  }

  public boolean claim(String channel, String account, String token) {
    if (token == null || token.length() != 36) return false;
    long now = clock.getAsLong();
    pruneExpiredNanos(now);
    TransferGrant grant = awaitingByToken.remove(token);
    if (grant == null || grant.isExpired(now)) return false;
    if (!grant.channelId().equals(channel) || !grant.accountLogin().equals(account)) {
      awaitingByToken.putIfAbsent(token, grant);
      return false;
    }
    return true;
  }

  public String issueTransfer(String channelId, String accountLogin) {
    String safeChannel = (channelId == null || channelId.isBlank()) ? "local-game" : channelId;
    return issue(safeChannel, Objects.requireNonNull(accountLogin, "accountLogin"));
  }

  public void registerTransfer(String channelId, String accountLogin, String transferKey) {
    Objects.requireNonNull(accountLogin, "accountLogin");
    Objects.requireNonNull(transferKey, "transferKey");
    long now = clock.getAsLong();
    if (awaitingByToken.size() >= 256) pruneExpiredNanos(now);
    String safeChannel = (channelId == null || channelId.isBlank()) ? "local-game" : channelId;
    awaitingByToken.put(
        transferKey, new TransferGrant(safeChannel, accountLogin, transferKey, now + ttlNanos));
  }

  public TransferGrant consumeTransfer(String channelId, String accountLogin, String transferKey) {
    if (accountLogin == null || transferKey == null) return null;
    long now = clock.getAsLong();
    TransferGrant grant = awaitingByToken.remove(transferKey);
    if (grant == null || grant.isExpired(now)) return null;
    if (!grant.accountLogin().equals(accountLogin)) return null;
    if (channelId != null && !channelId.isEmpty() && !grant.channelId().equals(channelId)) {
      return null;
    }
    return grant;
  }

  public int pruneExpired() {
    return pruneExpiredNanos(clock.getAsLong());
  }

  public int pruneExpired(long nowMillis) {
    return pruneExpiredNanos(TimeUnit.MILLISECONDS.toNanos(nowMillis));
  }

  private int pruneExpiredNanos(long nowNanos) {
    int removed = 0;
    Iterator<Map.Entry<String, TransferGrant>> it = awaitingByToken.entrySet().iterator();
    while (it.hasNext()) {
      if (it.next().getValue().isExpired(nowNanos)) {
        it.remove();
        removed++;
      }
    }
    return removed;
  }

  public int pendingCount() {
    pruneExpired();
    return awaitingByToken.size();
  }

  public void clear() {
    awaitingByToken.clear();
  }
}
