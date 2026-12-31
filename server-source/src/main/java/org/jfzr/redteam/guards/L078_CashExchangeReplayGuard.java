// 【模块职责】提供金钻交易所部分购买的稳定幂等键、并发防重放守卫与协议错误码归一化胶囊（L078）。
// 【上游入口与下游输出】供 P12CashExchange 买单路径接入；输出稳定幂等键、放行租约及非零协议错误码。
// 【线程模型与不变量】基于 ConcurrentHashMap 原子 compute 维护飞行锁与冷却窗，同一请求并发仅放行 1 路，严禁吞错返 0。
// 【安全修改指南】修改后运行 build.py 及 CashExchangePointRaceTest，保持 200 路零冲突硬锁与原版错误语义。

package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jfzr.feature.P12StockSaveBridge;

public final class L078_CashExchangeReplayGuard {
  public static final int RESULT_OK = 0;
  public static final int ERR_EXCHANGE_REJECTED = 1;
  public static final int ERR_EXCHANGE_ARBITRAGE_BLOCKED = 2;
  public static final int ERR_EXCHANGE_NOT_APPLICABLE = 3;
  public static final int ERR_EXCHANGE_DUPLICATE_REQUEST = 4;

  public static final String STATUS_OK = "OK";
  public static final String STATUS_COMMITTED = "COMMITTED";
  public static final String STATUS_REJECTED = "REJECTED";
  public static final String STATUS_NOT_APPLICABLE = "NOT_APPLICABLE";
  public static final String STATUS_REPLAY_REJECTED = "REPLAY_REJECTED";
  public static final String STATUS_ARBITRAGE_BLOCKED = "ARBITRAGE_BLOCKED";

  public static final long DEFAULT_COOLDOWN_MS = 1_500L;
  private static final long NONCE_RETENTION_MS = 600_000L;
  private static final int EVICT_THRESHOLD = 4_096;

  private static final L078_CashExchangeReplayGuard DEFAULT_INSTANCE =
      new L078_CashExchangeReplayGuard();

  private final long cooldownMs;
  private final LongSupplier clockMillis;
  private final ConcurrentHashMap<String, GuardEntry> entries = new ConcurrentHashMap<>();

  private record GuardEntry(boolean inFlight, long committedAtMillis, boolean nonceScoped) {}

  public record GuardLease(
      boolean allowed,
      String idempotencyKey,
      boolean nonceScoped,
      String status,
      int resultCode) {}

  public L078_CashExchangeReplayGuard() {
    this(DEFAULT_COOLDOWN_MS, System::currentTimeMillis);
  }

  public L078_CashExchangeReplayGuard(long cooldownMs, LongSupplier clockMillis) {
    if (cooldownMs < 0L) {
      throw new IllegalArgumentException("cooldownMs must be >= 0");
    }
    this.cooldownMs = cooldownMs;
    this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
  }

  public static L078_CashExchangeReplayGuard shared() {
    return DEFAULT_INSTANCE;
  }

  public static String buildPartialBuyKey(
      long buyerAccountId, long orderId, long requestedGold, String requestNonce) {
    if (buyerAccountId <= 0L || orderId <= 0L || requestedGold <= 0L) {
      throw new IllegalArgumentException("buyerAccountId, orderId and requestedGold must be > 0");
    }
    String base = "partial:exchange:" + orderId + ":" + buyerAccountId + ":" + requestedGold;
    String normalized = normalizeNonce(requestNonce);
    if (normalized == null) {
      return base;
    }
    return base + ":nonce:" + normalized;
  }

  public static int mapExchangeResultCode(String internalStatus) {
    if (internalStatus == null || internalStatus.isBlank()) {
      return ERR_EXCHANGE_REJECTED;
    }
    String normalized = internalStatus.trim().toUpperCase(Locale.ROOT);
    return switch (normalized) {
      case STATUS_OK, STATUS_COMMITTED -> RESULT_OK;
      case STATUS_NOT_APPLICABLE -> ERR_EXCHANGE_NOT_APPLICABLE;
      case STATUS_REPLAY_REJECTED, "DUPLICATE_REQUEST" -> ERR_EXCHANGE_DUPLICATE_REQUEST;
      case STATUS_ARBITRAGE_BLOCKED -> ERR_EXCHANGE_ARBITRAGE_BLOCKED;
      default -> ERR_EXCHANGE_REJECTED;
    };
  }

  public static int mapOutcome(P12StockSaveBridge.Outcome outcome) {
    if (outcome == null) {
      return ERR_EXCHANGE_REJECTED;
    }
    return mapExchangeResultCode(outcome.name());
  }

  public GuardLease tryAcquire(
      long buyerAccountId, long orderId, long requestedGold, String requestNonce) {
    String normalizedNonce = normalizeNonce(requestNonce);
    boolean nonceScoped = normalizedNonce != null;
    String key = buildPartialBuyKey(buyerAccountId, orderId, requestedGold, normalizedNonce);
    long now = clockMillis.getAsLong();
    maybeEvictExpired(now);

    boolean[] acquired = new boolean[1];
    entries.compute(
        key,
        (ignoredKey, existing) -> {
          if (isBlocked(existing, now)) {
            return existing;
          }
          acquired[0] = true;
          return new GuardEntry(true, 0L, nonceScoped);
        });

    if (!acquired[0]) {
      return new GuardLease(
          false,
          key,
          nonceScoped,
          STATUS_REPLAY_REJECTED,
          ERR_EXCHANGE_DUPLICATE_REQUEST);
    }
    return new GuardLease(true, key, nonceScoped, STATUS_OK, RESULT_OK);
  }

  public void complete(GuardLease lease, boolean committed) {
    if (lease == null || !lease.allowed()) {
      return;
    }
    if (!committed) {
      entries.remove(lease.idempotencyKey());
      return;
    }
    long committedAt = clockMillis.getAsLong();
    entries.compute(
        lease.idempotencyKey(),
        (ignoredKey, existing) -> new GuardEntry(false, committedAt, lease.nonceScoped()));
  }

  public int executeBuyGuarded(
      long buyerAccountId,
      long orderId,
      long requestedGold,
      String requestNonce,
      Supplier<String> txAction) {
    Objects.requireNonNull(txAction, "txAction");
    GuardLease lease = tryAcquire(buyerAccountId, orderId, requestedGold, requestNonce);
    if (!lease.allowed()) {
      return lease.resultCode();
    }
    boolean committed = false;
    try {
      String internalStatus = txAction.get();
      int resultCode = mapExchangeResultCode(internalStatus);
      committed = resultCode == RESULT_OK;
      return resultCode;
    } finally {
      complete(lease, committed);
    }
  }

  public void clear() {
    entries.clear();
  }

  public int trackedKeyCount() {
    return entries.size();
  }

  private boolean isBlocked(GuardEntry existing, long now) {
    if (existing == null) {
      return false;
    }
    if (existing.inFlight()) {
      return true;
    }
    long elapsed = now - existing.committedAtMillis();
    if (existing.nonceScoped()) {
      return elapsed < NONCE_RETENTION_MS;
    }
    return elapsed < cooldownMs;
  }

  private void maybeEvictExpired(long now) {
    if (entries.size() < EVICT_THRESHOLD) {
      return;
    }
    entries.entrySet().removeIf(entry -> isExpired(entry.getValue(), now));
  }

  private boolean isExpired(GuardEntry entry, long now) {
    if (entry == null || entry.inFlight()) {
      return false;
    }
    long elapsed = now - entry.committedAtMillis();
    long ttl = entry.nonceScoped() ? NONCE_RETENTION_MS : cooldownMs;
    return elapsed >= ttl;
  }

  private static String normalizeNonce(String requestNonce) {
    if (requestNonce == null) {
      return null;
    }
    String trimmed = requestNonce.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }
}
