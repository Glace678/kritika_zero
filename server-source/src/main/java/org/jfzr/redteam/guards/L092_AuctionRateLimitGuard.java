// 【模块职责】提供拍卖行操作码级分层令牌桶限流胶囊，覆盖账号维度、同 IP 多连接聚合维度与经济货币语义校验。
// 【上游入口与下游输出】供 Phase9GameplayRouter 入口调用；输出限流判定结果与可对接 FairPlayEnforcementEngine 的违约遥测事件。
// 【线程模型与不变量】基于 ConcurrentHashMap 与单状态细粒度同步保证线程安全且无嵌套锁死锁；空闲桶按 TTL 与容量上限惰性回收防堆泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认速率、突发配额或回收阈值后构建服务端并运行 L092_AuctionSniperBotWarfareTest。

package org.jfzr.redteam.guards;

import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;

/**
 * 独立拍卖行操作码级令牌桶与账号/IP 联动限流防御胶囊（L092）。
 */
public final class L092_AuctionRateLimitGuard {
  public enum AuctionOp {
    SEARCH,
    LIST,
    BUYOUT,
    CANCEL
  }

  public enum DenyReason {
    NONE,
    ACCOUNT_OP_LIMIT,
    IP_OP_LIMIT,
    IP_AGGREGATE_LIMIT,
    CURRENCY_VALIDATION
  }

  public record RateSpec(double tokensPerSec, double burstCapacity) {
    public RateSpec {
      if (!Double.isFinite(tokensPerSec)
          || tokensPerSec <= 0.0
          || !Double.isFinite(burstCapacity)
          || burstCapacity < 1.0) {
        throw new IllegalArgumentException("Invalid rate spec");
      }
    }
  }

  public record Config(
      Map<AuctionOp, RateSpec> accountLimits,
      Map<AuctionOp, RateSpec> ipOpLimits,
      RateSpec ipAggregateLimit,
      long idleTtlMs,
      int maxAccounts,
      int maxIps,
      int cleanupIntervalOps) {
    public Config {
      Objects.requireNonNull(accountLimits, "accountLimits");
      Objects.requireNonNull(ipOpLimits, "ipOpLimits");
      Objects.requireNonNull(ipAggregateLimit, "ipAggregateLimit");
      validateOpMap(accountLimits, "accountLimits");
      validateOpMap(ipOpLimits, "ipOpLimits");
      if (idleTtlMs <= 0L || maxAccounts <= 0 || maxIps <= 0 || cleanupIntervalOps <= 0) {
        throw new IllegalArgumentException("Invalid guard capacity or TTL config");
      }
      accountLimits = copyOpMap(accountLimits);
      ipOpLimits = copyOpMap(ipOpLimits);
    }

    public static Config standard() {
      EnumMap<AuctionOp, RateSpec> account = new EnumMap<>(AuctionOp.class);
      account.put(AuctionOp.SEARCH, new RateSpec(4.0, 6.0));
      account.put(AuctionOp.LIST, new RateSpec(2.0, 4.0));
      account.put(AuctionOp.BUYOUT, new RateSpec(2.0, 4.0));
      account.put(AuctionOp.CANCEL, new RateSpec(3.0, 5.0));

      EnumMap<AuctionOp, RateSpec> ipOp = new EnumMap<>(AuctionOp.class);
      ipOp.put(AuctionOp.SEARCH, new RateSpec(12.0, 16.0));
      ipOp.put(AuctionOp.LIST, new RateSpec(6.0, 8.0));
      ipOp.put(AuctionOp.BUYOUT, new RateSpec(6.0, 8.0));
      ipOp.put(AuctionOp.CANCEL, new RateSpec(8.0, 10.0));

      return new Config(account, ipOp, new RateSpec(20.0, 24.0), 60_000L, 16_384, 8_192, 256);
    }

    private static void validateOpMap(Map<AuctionOp, RateSpec> map, String name) {
      for (AuctionOp op : AuctionOp.values()) {
        if (map.get(op) == null) {
          throw new IllegalArgumentException("Missing RateSpec for " + op + " in " + name);
        }
      }
    }

    private static Map<AuctionOp, RateSpec> copyOpMap(Map<AuctionOp, RateSpec> source) {
      EnumMap<AuctionOp, RateSpec> copy = new EnumMap<>(AuctionOp.class);
      copy.putAll(source);
      return Map.copyOf(copy);
    }
  }

  public record ViolationEvent(
      long timestampMs,
      String accountId,
      String remoteIp,
      AuctionOp op,
      DenyReason reason,
      Signal signal,
      double observed,
      double allowed) {}

  public record Decision(
      boolean allowed, DenyReason reason, Signal signal, double remainingTokens) {
    static Decision allow(double remaining) {
      return new Decision(true, DenyReason.NONE, Signal.OK, remaining);
    }

    static Decision deny(DenyReason reason, Signal signal, double remaining) {
      return new Decision(false, reason, signal, remaining);
    }
  }

  private static final class TokenBucket {
    private final double tokensPerMs;
    private final double burstCapacity;
    private double tokens;
    private long lastRefillMs;

    private TokenBucket(RateSpec spec, long nowMs) {
      this.tokensPerMs = spec.tokensPerSec() / 1000.0;
      this.burstCapacity = spec.burstCapacity();
      this.tokens = spec.burstCapacity();
      this.lastRefillMs = nowMs;
    }

    private void refill(long nowMs) {
      long elapsedMs = nowMs - lastRefillMs;
      if (elapsedMs <= 0L) {
        return;
      }
      tokens = Math.min(burstCapacity, tokens + elapsedMs * tokensPerMs);
      lastRefillMs = nowMs;
    }

    private boolean tryConsume(long nowMs) {
      refill(nowMs);
      if (tokens < 1.0) {
        return false;
      }
      tokens -= 1.0;
      return true;
    }

    private void refundOne() {
      tokens = Math.min(burstCapacity, tokens + 1.0);
    }
  }

  private abstract static class ExpiringState {
    volatile long lastAccessMs;

    ExpiringState(long nowMs) {
      this.lastAccessMs = nowMs;
    }
  }

  private static final class AccountState extends ExpiringState {
    private final EnumMap<AuctionOp, TokenBucket> opBuckets = new EnumMap<>(AuctionOp.class);
    private final EconomyAndProtocolValidator currencyValidator = new EconomyAndProtocolValidator();

    private AccountState(Config config, long nowMs) {
      super(nowMs);
      for (AuctionOp op : AuctionOp.values()) {
        opBuckets.put(op, new TokenBucket(config.accountLimits().get(op), nowMs));
      }
    }
  }

  private static final class IpState extends ExpiringState {
    private final EnumMap<AuctionOp, TokenBucket> opBuckets = new EnumMap<>(AuctionOp.class);
    private final TokenBucket aggregateBucket;

    private IpState(Config config, long nowMs) {
      super(nowMs);
      for (AuctionOp op : AuctionOp.values()) {
        opBuckets.put(op, new TokenBucket(config.ipOpLimits().get(op), nowMs));
      }
      this.aggregateBucket = new TokenBucket(config.ipAggregateLimit(), nowMs);
    }
  }

  private static final int RATE_SIGNAL_WEIGHT = 30;
  private static final L092_AuctionRateLimitGuard SHARED =
      new L092_AuctionRateLimitGuard(Config.standard(), null);

  private final Config config;
  private volatile Consumer<ViolationEvent> violationListener;
  private final ConcurrentHashMap<String, AccountState> accounts = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, IpState> ips = new ConcurrentHashMap<>();
  private final AtomicLong opCounter = new AtomicLong();
  private final AtomicBoolean cleanupRunning = new AtomicBoolean();

  public L092_AuctionRateLimitGuard() {
    this(Config.standard(), null);
  }

  public L092_AuctionRateLimitGuard(Config config, Consumer<ViolationEvent> violationListener) {
    this.config = Objects.requireNonNull(config, "config");
    this.violationListener = violationListener;
  }

  public static L092_AuctionRateLimitGuard shared() {
    return SHARED;
  }

  public void setViolationListener(Consumer<ViolationEvent> listener) {
    this.violationListener = listener;
  }

  public static Optional<AuctionOp> resolveOpcode(int opcode) {
    return switch (opcode) {
      case 0x4498, 0x5D37, 0xB1CA, 0x3894 -> Optional.of(AuctionOp.SEARCH);
      case 0x7373 -> Optional.of(AuctionOp.LIST);
      case 0x3356 -> Optional.of(AuctionOp.BUYOUT);
      case 0x9E6C, 0x16B4 -> Optional.of(AuctionOp.CANCEL);
      default -> Optional.empty();
    };
  }

  public boolean allowPacket(Session session, int opcode) {
    return allowPacket(session, opcode, System.currentTimeMillis());
  }

  public boolean allowPacket(Session session, int opcode, long nowMs) {
    Optional<AuctionOp> op = resolveOpcode(opcode);
    if (op.isEmpty()) {
      return true;
    }
    String accountId = resolveAccountId(session);
    String remoteIp = FairPlayReportBridge.extractRemoteIp(session);
    return tryAcquire(accountId, remoteIp, op.get(), nowMs).allowed();
  }

  public Decision tryAcquire(String accountId, String remoteIp, AuctionOp op, long nowMs) {
    Objects.requireNonNull(op, "op");
    String safeAccount = normalizeKey(accountId, "unknown-account");
    String safeIp = normalizeKey(remoteIp, "unknown-ip");
    long safeNow = Math.max(0L, nowMs);

    AccountState accountState =
        accounts.computeIfAbsent(safeAccount, ignored -> new AccountState(config, safeNow));
    IpState ipState = ips.computeIfAbsent(safeIp, ignored -> new IpState(config, safeNow));

    Decision accountDecision = consumeAccountBucket(accountState, safeAccount, safeIp, op, safeNow);
    if (!accountDecision.allowed()) {
      maybeCleanup(safeNow);
      return accountDecision;
    }

    Decision ipDecision = consumeIpBuckets(ipState, safeAccount, safeIp, op, safeNow);
    if (!ipDecision.allowed()) {
      refundAccountBucket(accountState, op);
      maybeCleanup(safeNow);
      return ipDecision;
    }

    maybeCleanup(safeNow);
    double minRemaining = Math.min(accountDecision.remainingTokens(), ipDecision.remainingTokens());
    return Decision.allow(minRemaining);
  }

  public Decision tryAcquireWithCurrency(
      String accountId,
      String remoteIp,
      AuctionOp op,
      long nowMs,
      long beforeGold,
      long deltaGold,
      long afterGold) {
    Decision rateDecision = tryAcquire(accountId, remoteIp, op, nowMs);
    if (!rateDecision.allowed()) {
      return rateDecision;
    }
    String safeAccount = normalizeKey(accountId, "unknown-account");
    String safeIp = normalizeKey(remoteIp, "unknown-ip");
    AccountState accountState = accounts.get(safeAccount);
    if (accountState == null) {
      return rateDecision;
    }
    Signal currencySignal;
    synchronized (accountState) {
      currencySignal =
          accountState.currencyValidator.currency(
              nowMs, EconomyAndProtocolValidator.Source.MARKET, beforeGold, deltaGold, afterGold);
    }
    if (!currencySignal.allowedEvent()) {
      emitViolation(
          Math.max(0L, nowMs),
          safeAccount,
          safeIp,
          op,
          DenyReason.CURRENCY_VALIDATION,
          currencySignal,
          currencySignal.observed(),
          currencySignal.allowed());
      return Decision.deny(DenyReason.CURRENCY_VALIDATION, currencySignal, 0.0);
    }
    return rateDecision;
  }

  public int evictIdle(long nowMs) {
    long safeNow = Math.max(0L, nowMs);
    return sweepMap(accounts, config.maxAccounts(), safeNow)
        + sweepMap(ips, config.maxIps(), safeNow);
  }

  public int trackedAccountCount() {
    return accounts.size();
  }

  public int trackedIpCount() {
    return ips.size();
  }

  private Decision consumeAccountBucket(
      AccountState state, String accountId, String remoteIp, AuctionOp op, long nowMs) {
    double remaining;
    boolean ok;
    synchronized (state) {
      state.lastAccessMs = Math.max(state.lastAccessMs, nowMs);
      TokenBucket bucket = state.opBuckets.get(op);
      ok = bucket.tryConsume(nowMs);
      remaining = bucket.tokens;
    }
    if (ok) {
      return Decision.allow(remaining);
    }
    RateSpec spec = config.accountLimits().get(op);
    Signal signal = new Signal(Signal.Kind.RATE, RATE_SIGNAL_WEIGHT, 1.0, remaining, false);
    emitViolation(
        nowMs, accountId, remoteIp, op, DenyReason.ACCOUNT_OP_LIMIT, signal, 1.0, spec.tokensPerSec());
    return Decision.deny(DenyReason.ACCOUNT_OP_LIMIT, signal, remaining);
  }

  private void refundAccountBucket(AccountState state, AuctionOp op) {
    synchronized (state) {
      state.opBuckets.get(op).refundOne();
    }
  }

  private Decision consumeIpBuckets(
      IpState state, String accountId, String remoteIp, AuctionOp op, long nowMs) {
    DenyReason denyReason = DenyReason.NONE;
    double remaining = 0.0;
    synchronized (state) {
      state.lastAccessMs = Math.max(state.lastAccessMs, nowMs);
      TokenBucket opBucket = state.opBuckets.get(op);
      TokenBucket aggBucket = state.aggregateBucket;
      opBucket.refill(nowMs);
      aggBucket.refill(nowMs);
      if (opBucket.tokens < 1.0) {
        denyReason = DenyReason.IP_OP_LIMIT;
        remaining = opBucket.tokens;
      } else if (aggBucket.tokens < 1.0) {
        denyReason = DenyReason.IP_AGGREGATE_LIMIT;
        remaining = aggBucket.tokens;
      } else {
        opBucket.tokens -= 1.0;
        aggBucket.tokens -= 1.0;
        remaining = Math.min(opBucket.tokens, aggBucket.tokens);
      }
    }
    if (denyReason == DenyReason.NONE) {
      return Decision.allow(remaining);
    }
    double allowedLimit =
        denyReason == DenyReason.IP_OP_LIMIT
            ? config.ipOpLimits().get(op).tokensPerSec()
            : config.ipAggregateLimit().tokensPerSec();
    Signal signal = new Signal(Signal.Kind.RATE, RATE_SIGNAL_WEIGHT, 1.0, remaining, false);
    emitViolation(nowMs, accountId, remoteIp, op, denyReason, signal, 1.0, allowedLimit);
    return Decision.deny(denyReason, signal, remaining);
  }

  private void emitViolation(
      long timestampMs,
      String accountId,
      String remoteIp,
      AuctionOp op,
      DenyReason reason,
      Signal signal,
      double observed,
      double allowed) {
    Consumer<ViolationEvent> listener = this.violationListener;
    if (listener == null) {
      return;
    }
    listener.accept(
        new ViolationEvent(timestampMs, accountId, remoteIp, op, reason, signal, observed, allowed));
  }

  private void maybeCleanup(long nowMs) {
    boolean periodic = opCounter.incrementAndGet() % config.cleanupIntervalOps() == 0L;
    boolean overCap = accounts.size() > config.maxAccounts() || ips.size() > config.maxIps();
    if (!periodic && !overCap) {
      return;
    }
    if (!cleanupRunning.compareAndSet(false, true)) {
      return;
    }
    try {
      evictIdle(nowMs);
    } finally {
      cleanupRunning.set(false);
    }
  }

  private <T extends ExpiringState> int sweepMap(
      ConcurrentHashMap<String, T> map, int maxEntries, long nowMs) {
    int removed = 0;
    long cutoff = nowMs - config.idleTtlMs();
    for (Map.Entry<String, T> entry : map.entrySet()) {
      if (entry.getValue().lastAccessMs <= cutoff && map.remove(entry.getKey(), entry.getValue())) {
        removed++;
      }
    }
    int excess = map.size() - maxEntries;
    if (excess <= 0) {
      return removed;
    }
    List<Map.Entry<String, T>> oldest =
        map.entrySet().stream()
            .sorted(Comparator.comparingLong(e -> e.getValue().lastAccessMs))
            .limit(excess)
            .toList();
    for (Map.Entry<String, T> entry : oldest) {
      if (map.remove(entry.getKey(), entry.getValue())) {
        removed++;
      }
    }
    return removed;
  }

  private static String resolveAccountId(Session session) {
    if (session == null) {
      return "unknown-account";
    }
    String account = session.account();
    if (account != null && !account.isBlank()) {
      return account;
    }
    return session.characterId() > 0 ? "char:" + session.characterId() : "unknown-account";
  }

  private static String normalizeKey(String raw, String fallback) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    return raw.trim();
  }
}
