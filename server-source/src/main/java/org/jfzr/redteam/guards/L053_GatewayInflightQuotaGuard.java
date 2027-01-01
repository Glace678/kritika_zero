// 【模块职责】提供网关异步登录在途并发配额守卫胶囊，按单账号与单源 IP 在 EventLoop 入口 O(1) 截断突发连接洪泛。
// 【上游入口与下游输出】供 GatewayHandler.submitAsyncLogOn / executeAsyncLogOn 1 行接入，输入账号与源 IP，输出可释放 Permit 句柄。
// 【线程模型与不变量】全并发线程安全；单键计数通过 ConcurrentHashMap.compute 原子增减且归零即删键，活跃键数严格 <= maxTrackedKeys。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 L053_LoginBruteforceFuzzTest 全量验证。
package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class L053_GatewayInflightQuotaGuard {
  public static final int DEFAULT_MAX_PER_ACCOUNT = 1;
  public static final int DEFAULT_MAX_PER_IP = 4;
  public static final int DEFAULT_MAX_TRACKED_KEYS = 8_192;

  private static final L053_GatewayInflightQuotaGuard SHARED =
      new L053_GatewayInflightQuotaGuard();

  private final Config config;
  private final ConcurrentHashMap<String, Integer> accountInFlight = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Integer> ipInFlight = new ConcurrentHashMap<>();
  private final AtomicInteger activeAccountKeys = new AtomicInteger();
  private final AtomicInteger activeIpKeys = new AtomicInteger();

  private enum AcquireStatus {
    SKIPPED,
    ACQUIRED,
    LIMIT_EXCEEDED,
    CAPACITY_EXCEEDED
  }

  public record Config(int maxPerAccount, int maxPerIp, int maxTrackedKeys) {
    public Config {
      requirePositive(maxPerAccount, "maxPerAccount");
      requirePositive(maxPerIp, "maxPerIp");
      requirePositive(maxTrackedKeys, "maxTrackedKeys");
    }

    public static Config defaults() {
      return new Config(DEFAULT_MAX_PER_ACCOUNT, DEFAULT_MAX_PER_IP, DEFAULT_MAX_TRACKED_KEYS);
    }
  }

  public record Decision(boolean allowed, String reason, Permit permit) {
    public static Decision allow(Permit permit) {
      return new Decision(true, "ok", Objects.requireNonNull(permit, "permit"));
    }

    public static Decision deny(String reason) {
      return new Decision(false, reason == null ? "denied" : reason, null);
    }
  }

  public static final class Permit implements AutoCloseable {
    private final L053_GatewayInflightQuotaGuard owner;
    private final String accountKey;
    private final String ipKey;
    private final AtomicBoolean released = new AtomicBoolean(false);

    private Permit(L053_GatewayInflightQuotaGuard owner, String accountKey, String ipKey) {
      this.owner = owner;
      this.accountKey = accountKey;
      this.ipKey = ipKey;
    }

    public String accountKey() {
      return accountKey;
    }

    public String ipKey() {
      return ipKey;
    }

    public boolean isReleased() {
      return released.get();
    }

    public void release() {
      if (released.compareAndSet(false, true)) {
        owner.releaseKeys(accountKey, ipKey);
      }
    }

    @Override
    public void close() {
      release();
    }
  }

  public L053_GatewayInflightQuotaGuard() {
    this(Config.defaults());
  }

  public L053_GatewayInflightQuotaGuard(Config config) {
    this.config = Objects.requireNonNull(config, "config");
  }

  public static L053_GatewayInflightQuotaGuard shared() {
    return SHARED;
  }

  public Config config() {
    return config;
  }

  public Permit tryAcquireInFlight(String account, String remoteIp) {
    return tryAcquireWithReason(account, remoteIp).permit();
  }

  public Decision tryAcquireWithReason(String account, String remoteIp) {
    String normAccount = normalizeAccount(account);
    String normIp = normalizeIp(remoteIp);
    AcquireStatus accountStatus =
        tryIncrement(accountInFlight, activeAccountKeys, normAccount, config.maxPerAccount());
    if (accountStatus == AcquireStatus.LIMIT_EXCEEDED) {
      return Decision.deny("account_inflight_limit");
    }
    if (accountStatus == AcquireStatus.CAPACITY_EXCEEDED) {
      return Decision.deny("account_map_capacity_exceeded");
    }

    AcquireStatus ipStatus = tryIncrement(ipInFlight, activeIpKeys, normIp, config.maxPerIp());
    if (ipStatus == AcquireStatus.LIMIT_EXCEEDED || ipStatus == AcquireStatus.CAPACITY_EXCEEDED) {
      if (accountStatus == AcquireStatus.ACQUIRED) {
        decrementAndRemove(accountInFlight, activeAccountKeys, normAccount);
      }
      String reason =
          ipStatus == AcquireStatus.LIMIT_EXCEEDED
              ? "ip_inflight_limit"
              : "ip_map_capacity_exceeded";
      return Decision.deny(reason);
    }

    String acquiredAccount = accountStatus == AcquireStatus.ACQUIRED ? normAccount : "";
    String acquiredIp = ipStatus == AcquireStatus.ACQUIRED ? normIp : "";
    return Decision.allow(new Permit(this, acquiredAccount, acquiredIp));
  }

  public static void releaseInFlight(Permit permit) {
    if (permit != null) {
      permit.release();
    }
  }

  public int inFlightForAccount(String account) {
    String normAccount = normalizeAccount(account);
    if (normAccount.isEmpty()) {
      return 0;
    }
    return accountInFlight.getOrDefault(normAccount, 0);
  }

  public int inFlightForIp(String remoteIp) {
    String normIp = normalizeIp(remoteIp);
    if (normIp.isEmpty()) {
      return 0;
    }
    return ipInFlight.getOrDefault(normIp, 0);
  }

  public int trackedAccountCount() {
    return accountInFlight.size();
  }

  public int trackedIpCount() {
    return ipInFlight.size();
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

  private void releaseKeys(String accountKey, String ipKey) {
    if (!accountKey.isEmpty()) {
      decrementAndRemove(accountInFlight, activeAccountKeys, accountKey);
    }
    if (!ipKey.isEmpty()) {
      decrementAndRemove(ipInFlight, activeIpKeys, ipKey);
    }
  }

  private AcquireStatus tryIncrement(
      ConcurrentHashMap<String, Integer> map, AtomicInteger activeKeys, String key, int limit) {
    if (key.isEmpty()) {
      return AcquireStatus.SKIPPED;
    }
    AcquireStatus[] holder = new AcquireStatus[] {AcquireStatus.LIMIT_EXCEEDED};
    map.compute(
        key,
        (k, current) -> {
          if (current == null) {
            if (!tryClaimKeySlot(activeKeys)) {
              holder[0] = AcquireStatus.CAPACITY_EXCEEDED;
              return null;
            }
            holder[0] = AcquireStatus.ACQUIRED;
            return 1;
          }
          if (current >= limit) {
            holder[0] = AcquireStatus.LIMIT_EXCEEDED;
            return current;
          }
          holder[0] = AcquireStatus.ACQUIRED;
          return current + 1;
        });
    return holder[0];
  }

  private void decrementAndRemove(
      ConcurrentHashMap<String, Integer> map, AtomicInteger activeKeys, String key) {
    map.compute(
        key,
        (k, current) -> {
          if (current == null) {
            return null;
          }
          if (current <= 1) {
            activeKeys.decrementAndGet();
            return null;
          }
          return current - 1;
        });
  }

  private boolean tryClaimKeySlot(AtomicInteger activeKeys) {
    int current = activeKeys.get();
    while (current < config.maxTrackedKeys()) {
      if (activeKeys.compareAndSet(current, current + 1)) {
        return true;
      }
      current = activeKeys.get();
    }
    return false;
  }

  private static void requirePositive(int value, String name) {
    if (value <= 0) {
      throw new IllegalArgumentException(name + " must be > 0");
    }
  }
}
