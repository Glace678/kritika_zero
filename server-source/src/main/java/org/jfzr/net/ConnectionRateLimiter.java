// 【模块职责】维护按 (Stage, remoteIp) 维度的单 IP 建连速率令牌桶，封杀高频短连接轮转。
// 【上游入口与下游输出】TcpService 在申请并发配额与构建管线前调用，超速时直接拒绝并关闭通道。
// 【线程模型与不变量】桶读写与淘汰在实例锁内原子完成；时钟回拨不补桶，桶表条目数严格不超过上限。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或令牌桶逻辑后执行 ConnectionRateLimiterRegression 与 Phase4TransportRegression。
package org.jfzr.net;

import io.netty.channel.Channel;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class ConnectionRateLimiter {
  private static final Logger log = LoggerFactory.getLogger(ConnectionRateLimiter.class);

  static final String PROP_MAX_CPS = "jfzr.net.maxConnectsPerSecPerIp";
  static final String PROP_MAX_BURST = "jfzr.net.maxConnectBurstPerIp";
  static final String PROP_MAX_CPS_WORLD_STATUS = "jfzr.net.maxConnectsPerSecPerIp.worldstatus";
  static final String PROP_MAX_CPS_GATEWAY = "jfzr.net.maxConnectsPerSecPerIp.gateway";
  static final String PROP_MAX_CPS_GAME = "jfzr.net.maxConnectsPerSecPerIp.game";
  static final String PROP_MAX_BURST_WORLD_STATUS = "jfzr.net.maxConnectBurstPerIp.worldstatus";
  static final String PROP_MAX_BURST_GATEWAY = "jfzr.net.maxConnectBurstPerIp.gateway";
  static final String PROP_MAX_BURST_GAME = "jfzr.net.maxConnectBurstPerIp.game";
  static final String PROP_MAX_ENTRIES = "jfzr.net.connectRateMaxEntries";
  static final String PROP_IDLE_TTL_SECONDS = "jfzr.net.connectRateIdleTtlSeconds";
  static final String PROP_MAX_GLOBAL_CPS = "jfzr.net.maxGlobalConnectsPerSec";
  static final String PROP_MAX_GLOBAL_BURST = "jfzr.net.maxGlobalConnectBurst";

  static final int DEFAULT_CPS_WORLD_STATUS = 10;
  static final int DEFAULT_BURST_WORLD_STATUS = 20;
  static final int DEFAULT_CPS_GATEWAY = 10;
  static final int DEFAULT_BURST_GATEWAY = 20;
  static final int DEFAULT_CPS_GAME = 16;
  static final int DEFAULT_BURST_GAME = 32;
  static final int DEFAULT_GLOBAL_CPS = 200;
  static final int DEFAULT_GLOBAL_BURST = 400;
  static final int DEFAULT_MAX_ENTRIES = 16_384;
  static final int DEFAULT_IDLE_TTL_SECONDS = 60;

  static final String REASON_OK = "ok";
  static final String REASON_DISABLED = "disabled";
  static final String REASON_RATE_LIMITED = "connect_rate_limit";
  static final String REASON_GLOBAL_RATE_LIMITED = "global_connect_rate_limit";

  private static final long NANOS_PER_SEC = TimeUnit.SECONDS.toNanos(1L);
  private static final ConnectionRateLimiter SHARED =
      new ConnectionRateLimiter(true, 0, 0, 0, 0, DEFAULT_MAX_ENTRIES, 0L, System::nanoTime);

  private final boolean dynamicLimits;
  private final int fixedCps;
  private final int fixedBurst;
  private final int fixedGlobalCps;
  private final int fixedGlobalBurst;
  private final int fixedMaxEntries;
  private final long fixedIdleTtlNanos;
  private final LongSupplier clock;
  private final LinkedHashMap<BucketKey, BucketState> buckets = new LinkedHashMap<>(64, 0.75f, true);
  private final EnumMap<Stage, BucketState> globalBuckets = new EnumMap<>(Stage.class);

  ConnectionRateLimiter(int maxCps, int maxBurst) {
    this(maxCps, maxBurst, DEFAULT_MAX_ENTRIES, TimeUnit.SECONDS.toNanos(DEFAULT_IDLE_TTL_SECONDS), System::nanoTime);
  }

  ConnectionRateLimiter(int maxCps, int maxBurst, LongSupplier clock) {
    this(maxCps, maxBurst, DEFAULT_MAX_ENTRIES, TimeUnit.SECONDS.toNanos(DEFAULT_IDLE_TTL_SECONDS), clock);
  }

  ConnectionRateLimiter(
      int maxCps, int maxBurst, int maxEntries, long idleTtlNanos, LongSupplier clock) {
    this(false, maxCps, maxBurst, 0, 0, maxEntries, idleTtlNanos, clock);
  }

  ConnectionRateLimiter(
      int maxCps,
      int maxBurst,
      int maxGlobalCps,
      int maxGlobalBurst,
      int maxEntries,
      long idleTtlNanos,
      LongSupplier clock) {
    this(false, maxCps, maxBurst, maxGlobalCps, maxGlobalBurst, maxEntries, idleTtlNanos, clock);
  }

  private ConnectionRateLimiter(
      boolean dynamicLimits,
      int fixedCps,
      int fixedBurst,
      int fixedGlobalCps,
      int fixedGlobalBurst,
      int fixedMaxEntries,
      long fixedIdleTtlNanos,
      LongSupplier clock) {
    this.dynamicLimits = dynamicLimits;
    this.fixedCps = fixedCps;
    this.fixedBurst = fixedBurst;
    this.fixedGlobalCps = fixedGlobalCps;
    this.fixedGlobalBurst = fixedGlobalBurst;
    this.fixedMaxEntries = fixedMaxEntries > 0 ? fixedMaxEntries : DEFAULT_MAX_ENTRIES;
    this.fixedIdleTtlNanos = fixedIdleTtlNanos;
    this.clock = clock == null ? System::nanoTime : clock;
  }

  static ConnectionRateLimiter shared() {
    return SHARED;
  }

  Decision tryAcquire(Stage stage, Channel channel) {
    String ip = ConnectionQuota.extractRemoteIp(channel == null ? null : channel.remoteAddress());
    return tryAcquire(stage, ip);
  }

  synchronized Decision tryAcquire(Stage stage, String remoteIp) {
    Stage targetStage = stage == null ? Stage.GATEWAY : stage;
    String ip = normalizeIp(remoteIp);
    int cps = resolveCps(targetStage);
    int burst = resolveBurst(targetStage);
    if (cps <= 0 || burst <= 0) {
      return new Decision(true, REASON_DISABLED, targetStage, ip, cps, burst);
    }

    long nowNanos = clock.getAsLong();
    evictExpired(nowNanos, currentIdleTtlNanos());

    int globalCps = resolveGlobalCps();
    int globalBurst = resolveGlobalBurst();
    BucketState globalBucket = null;
    if (globalCps > 0 && globalBurst > 0) {
      globalBucket = getOrRefillGlobalBucket(targetStage, nowNanos, globalCps, globalBurst);
      if (globalBucket.nanoTokens < NANOS_PER_SEC) {
        return new Decision(
            false, REASON_GLOBAL_RATE_LIMITED, targetStage, ip, globalCps, globalBurst);
      }
    }

    long maxNanoTokens = (long) burst * NANOS_PER_SEC;
    BucketKey key = new BucketKey(targetStage, bucketKeyIp(ip));
    BucketState bucket = buckets.get(key);
    if (bucket == null) {
      evictToCapacity(currentMaxEntries() - 1);
      bucket = new BucketState(maxNanoTokens, nowNanos);
      buckets.put(key, bucket);
    } else {
      refillBucket(bucket, nowNanos, cps, maxNanoTokens);
      if (elapsedNanos(nowNanos, bucket.lastSeenNanos) > 0L) {
        bucket.lastSeenNanos = nowNanos;
      }
    }

    if (bucket.nanoTokens < NANOS_PER_SEC) {
      return new Decision(false, REASON_RATE_LIMITED, targetStage, ip, cps, burst);
    }
    bucket.nanoTokens -= NANOS_PER_SEC;
    if (globalBucket != null) {
      globalBucket.nanoTokens -= NANOS_PER_SEC;
    }
    return new Decision(true, REASON_OK, targetStage, ip, cps, burst);
  }

  private BucketState getOrRefillGlobalBucket(
      Stage stage, long nowNanos, int globalCps, int globalBurst) {
    long maxGlobalNanoTokens = (long) globalBurst * NANOS_PER_SEC;
    BucketState globalBucket = globalBuckets.get(stage);
    if (globalBucket == null) {
      globalBucket = new BucketState(maxGlobalNanoTokens, nowNanos);
      globalBuckets.put(stage, globalBucket);
      return globalBucket;
    }
    refillBucket(globalBucket, nowNanos, globalCps, maxGlobalNanoTokens);
    if (elapsedNanos(nowNanos, globalBucket.lastSeenNanos) > 0L) {
      globalBucket.lastSeenNanos = nowNanos;
    }
    return globalBucket;
  }

  synchronized int trackedEntries() {
    return buckets.size();
  }

  synchronized void clear() {
    buckets.clear();
    globalBuckets.clear();
  }

  private void evictExpired(long nowNanos, long idleTtlNanos) {
    if (idleTtlNanos <= 0L || buckets.isEmpty()) {
      return;
    }
    Iterator<Map.Entry<BucketKey, BucketState>> it = buckets.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<BucketKey, BucketState> entry = it.next();
      if (elapsedNanos(nowNanos, entry.getValue().lastSeenNanos) < idleTtlNanos) {
        break;
      }
      it.remove();
    }
  }

  private void evictToCapacity(int targetSize) {
    int limit = Math.max(targetSize, 0);
    if (buckets.size() <= limit) {
      return;
    }
    Iterator<Map.Entry<BucketKey, BucketState>> it = buckets.entrySet().iterator();
    while (buckets.size() > limit && it.hasNext()) {
      it.next();
      it.remove();
    }
  }

  private static void refillBucket(
      BucketState bucket, long nowNanos, int cps, long maxNanoTokens) {
    if (bucket.nanoTokens > maxNanoTokens) {
      bucket.nanoTokens = maxNanoTokens;
    }
    long delta = elapsedNanos(nowNanos, bucket.lastNanos);
    if (delta <= 0L) {
      return;
    }
    bucket.lastNanos = nowNanos;
    long needed = maxNanoTokens - bucket.nanoTokens;
    if (needed <= 0L) {
      return;
    }
    if (delta > needed / cps) {
      bucket.nanoTokens = maxNanoTokens;
      return;
    }
    bucket.nanoTokens += delta * cps;
  }

  private static long elapsedNanos(long nowNanos, long previousNanos) {
    if (nowNanos <= previousNanos) {
      return 0L;
    }
    long diff = nowNanos - previousNanos;
    return diff < 0L ? Long.MAX_VALUE : diff;
  }

  private int resolveCps(Stage stage) {
    if (!dynamicLimits) {
      return fixedCps;
    }
    String stageProp = switch (stage) {
      case WORLD_STATUS -> PROP_MAX_CPS_WORLD_STATUS;
      case GATEWAY -> PROP_MAX_CPS_GATEWAY;
      case GAME -> PROP_MAX_CPS_GAME;
    };
    int fallback = switch (stage) {
      case WORLD_STATUS -> DEFAULT_CPS_WORLD_STATUS;
      case GATEWAY -> DEFAULT_CPS_GATEWAY;
      case GAME -> DEFAULT_CPS_GAME;
    };
    return readLimitInt(stageProp, PROP_MAX_CPS, fallback);
  }

  private int resolveBurst(Stage stage) {
    if (!dynamicLimits) {
      return fixedBurst;
    }
    String stageProp = switch (stage) {
      case WORLD_STATUS -> PROP_MAX_BURST_WORLD_STATUS;
      case GATEWAY -> PROP_MAX_BURST_GATEWAY;
      case GAME -> PROP_MAX_BURST_GAME;
    };
    int fallback = switch (stage) {
      case WORLD_STATUS -> DEFAULT_BURST_WORLD_STATUS;
      case GATEWAY -> DEFAULT_BURST_GATEWAY;
      case GAME -> DEFAULT_BURST_GAME;
    };
    return readLimitInt(stageProp, PROP_MAX_BURST, fallback);
  }

  private int resolveGlobalCps() {
    if (!dynamicLimits) {
      return fixedGlobalCps;
    }
    Integer parsed = parseIntProperty(PROP_MAX_GLOBAL_CPS);
    return parsed != null ? parsed : DEFAULT_GLOBAL_CPS;
  }

  private int resolveGlobalBurst() {
    if (!dynamicLimits) {
      return fixedGlobalBurst;
    }
    Integer parsed = parseIntProperty(PROP_MAX_GLOBAL_BURST);
    return parsed != null ? parsed : DEFAULT_GLOBAL_BURST;
  }

  private int currentMaxEntries() {
    if (!dynamicLimits) {
      return fixedMaxEntries;
    }
    return readPositiveInt(PROP_MAX_ENTRIES, DEFAULT_MAX_ENTRIES);
  }

  private long currentIdleTtlNanos() {
    if (!dynamicLimits) {
      return fixedIdleTtlNanos;
    }
    int seconds = readPositiveInt(PROP_IDLE_TTL_SECONDS, DEFAULT_IDLE_TTL_SECONDS);
    return TimeUnit.SECONDS.toNanos(seconds);
  }

  private static int readLimitInt(String stageProp, String globalProp, int fallback) {
    Integer stageValue = parseIntProperty(stageProp);
    if (stageValue != null) {
      return stageValue;
    }
    Integer globalValue = parseIntProperty(globalProp);
    if (globalValue != null) {
      return globalValue;
    }
    return fallback;
  }

  private static int readPositiveInt(String property, int fallback) {
    Integer parsed = parseIntProperty(property);
    if (parsed == null || parsed <= 0) {
      return fallback;
    }
    return parsed;
  }

  private static Integer parseIntProperty(String property) {
    String raw = System.getProperty(property);
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return Integer.parseInt(raw.trim());
    } catch (NumberFormatException ex) {
      log.warn("Invalid integer property {}='{}', ignoring override", property, raw);
      return null;
    }
  }

  private static String normalizeIp(String remoteIp) {
    return ConnectionQuota.normalizeIp(remoteIp);
  }

  static String bucketKeyIp(String normalizedIp) {
    if (normalizedIp == null || normalizedIp.isBlank()) {
      return "unknown";
    }
    if (normalizedIp.indexOf(':') < 0) {
      return normalizedIp;
    }
    String[] groups = normalizedIp.split(":", -1);
    if (groups.length != 8) {
      String canonical = ConnectionQuota.normalizeIp(normalizedIp);
      if (canonical.indexOf(':') < 0) {
        return canonical;
      }
      groups = canonical.split(":", -1);
      if (groups.length != 8) {
        return canonical;
      }
    }
    return formatIpv6Prefix64(groups, normalizedIp);
  }

  private static String formatIpv6Prefix64(String[] groups, String fallback) {
    int[] parsed = new int[8];
    for (int i = 0; i < 8; i++) {
      int value = parseHex16(groups[i]);
      if (value < 0) {
        return fallback;
      }
      parsed[i] = value;
    }
    if (parsed[0] == 0
        && parsed[1] == 0
        && parsed[2] == 0
        && parsed[3] == 0
        && parsed[4] == 0
        && parsed[5] == 0xFFFF) {
      return ConnectionQuota.normalizeIp(fallback);
    }
    return Integer.toHexString(parsed[0])
        + ":"
        + Integer.toHexString(parsed[1])
        + ":"
        + Integer.toHexString(parsed[2])
        + ":"
        + Integer.toHexString(parsed[3])
        + "::/64";
  }

  private static int parseHex16(String token) {
    if (token.isEmpty() || token.length() > 4) {
      return -1;
    }
    try {
      int val = Integer.parseInt(token, 16);
      return (val >= 0 && val <= 0xFFFF) ? val : -1;
    } catch (NumberFormatException ignored) {
      return -1;
    }
  }

  private record BucketKey(Stage stage, String remoteIp) {}

  private static final class BucketState {
    private long nanoTokens;
    private long lastNanos;
    private long lastSeenNanos;

    private BucketState(long nanoTokens, long nowNanos) {
      this.nanoTokens = nanoTokens;
      this.lastNanos = nowNanos;
      this.lastSeenNanos = nowNanos;
    }
  }

  record Decision(
      boolean allowed,
      String reason,
      Stage stage,
      String remoteIp,
      int maxCps,
      int maxBurst) {}
}
