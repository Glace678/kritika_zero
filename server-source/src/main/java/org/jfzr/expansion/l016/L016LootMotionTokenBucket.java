// 【模块职责】维护按会话稳定标识隔离的有界水平与垂直消耗型拾取移动令牌桶，拦截 0ms 连发微步推进并支持系统属性参数校准。
// 【上游入口与下游输出】供 MonsterLootSync 与 L016AuthoritativePositionGate 校验步进、预览拾取位置与执行权威瞬移重置。
// 【线程模型与不变量】纯内存有界 ConcurrentHashMap + 单调时钟 TTL 惰性淘汰，按会话锁隔离，无 SQLite I/O，不阻塞 Netty 事件循环。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整突发上限、速率或系统属性键后复跑 L016LootPickupGuardTest 与 MovementValidationIsolationTest。

package org.jfzr.expansion.l016;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.session.Session;

public final class L016LootMotionTokenBucket {
  public static final double DEFAULT_MAX_BURST_HORIZONTAL = 450.0;
  public static final double DEFAULT_MAX_SPEED_HORIZONTAL = 1280.0;
  public static final double DEFAULT_MAX_BURST_VERTICAL = 300.0;
  public static final double DEFAULT_MAX_SPEED_VERTICAL = 600.0;
  public static final double MAX_REFILL_DT = 2.0;
  public static final int DEFAULT_MAX_SESSIONS = 8_192;
  public static final long DEFAULT_ENTRY_TTL_MS = 30L * 60_000L;

  public static final String PROP_MAX_BURST_HORIZONTAL = "jfzr.l016.bucket.maxBurstHorizontal";
  public static final String PROP_MAX_SPEED_HORIZONTAL = "jfzr.l016.bucket.maxSpeedHorizontal";
  public static final String PROP_MAX_BURST_VERTICAL = "jfzr.l016.bucket.maxBurstVertical";
  public static final String PROP_MAX_SPEED_VERTICAL = "jfzr.l016.bucket.maxSpeedVertical";
  public static final String PROP_MAX_REFILL_DT = "jfzr.l016.bucket.maxRefillDt";

  private static final WeakHashMap<Session, Long> FALLBACK_SESSION_KEYS = new WeakHashMap<>();
  private static final AtomicLong FALLBACK_KEY_SEQ = new AtomicLong((1L << 62) + 1L);

  private static final L016LootMotionTokenBucket SHARED = new L016LootMotionTokenBucket();

  private final double maxBurstHorizontal;
  private final double maxSpeedHorizontal;
  private final double maxBurstVertical;
  private final double maxSpeedVertical;
  private final double maxRefillDt;
  private final int maxSessions;
  private final long entryTtlNanos;
  private final LongSupplier monotonicNanosSource;
  private final ConcurrentHashMap<Long, SessionBucket> buckets = new ConcurrentHashMap<>();

  public record StepVerdict(
      boolean accepted,
      String reason,
      double horizontalDist,
      double verticalDist,
      double remainingHorizontalTokens,
      double remainingVerticalTokens) {}

  public record BucketSnapshot(
      float[] lastAcceptedPos,
      long lastAcceptedMs,
      double horizontalTokens,
      double verticalTokens,
      long rejectedSteps) {}

  private static final class SessionBucket {
    float[] lastAcceptedPos;
    long lastAcceptedMs;
    double horizontalTokens;
    double verticalTokens;
    long rejectedSteps;
    volatile long lastAccessMonoNanos;

    SessionBucket(double initialHorizontal, double initialVertical, long nowMonoNanos) {
      this.horizontalTokens = initialHorizontal;
      this.verticalTokens = initialVertical;
      this.lastAccessMonoNanos = nowMonoNanos;
    }
  }

  public L016LootMotionTokenBucket() {
    this(
        readPositiveProperty(PROP_MAX_BURST_HORIZONTAL, DEFAULT_MAX_BURST_HORIZONTAL),
        readPositiveProperty(PROP_MAX_SPEED_HORIZONTAL, DEFAULT_MAX_SPEED_HORIZONTAL),
        readPositiveProperty(PROP_MAX_BURST_VERTICAL, DEFAULT_MAX_BURST_VERTICAL),
        readPositiveProperty(PROP_MAX_SPEED_VERTICAL, DEFAULT_MAX_SPEED_VERTICAL),
        readPositiveProperty(PROP_MAX_REFILL_DT, MAX_REFILL_DT),
        DEFAULT_MAX_SESSIONS,
        DEFAULT_ENTRY_TTL_MS,
        System::nanoTime);
  }

  public L016LootMotionTokenBucket(
      double maxBurstHorizontal,
      double maxSpeedHorizontal,
      double maxBurstVertical,
      double maxSpeedVertical,
      double maxRefillDt) {
    this(
        maxBurstHorizontal,
        maxSpeedHorizontal,
        maxBurstVertical,
        maxSpeedVertical,
        maxRefillDt,
        DEFAULT_MAX_SESSIONS,
        DEFAULT_ENTRY_TTL_MS,
        System::nanoTime);
  }

  public L016LootMotionTokenBucket(
      double maxBurstHorizontal,
      double maxSpeedHorizontal,
      double maxBurstVertical,
      double maxSpeedVertical,
      double maxRefillDt,
      int maxSessions,
      long entryTtlMs,
      LongSupplier monotonicNanosSource) {
    requirePositiveFinite(maxBurstHorizontal, "maxBurstHorizontal");
    requirePositiveFinite(maxSpeedHorizontal, "maxSpeedHorizontal");
    requirePositiveFinite(maxBurstVertical, "maxBurstVertical");
    requirePositiveFinite(maxSpeedVertical, "maxSpeedVertical");
    requirePositiveFinite(maxRefillDt, "maxRefillDt");
    if (maxSessions <= 0) {
      throw new IllegalArgumentException("maxSessions must be positive");
    }
    if (entryTtlMs <= 0L) {
      throw new IllegalArgumentException("entryTtlMs must be positive");
    }
    this.maxBurstHorizontal = maxBurstHorizontal;
    this.maxSpeedHorizontal = maxSpeedHorizontal;
    this.maxBurstVertical = maxBurstVertical;
    this.maxSpeedVertical = maxSpeedVertical;
    this.maxRefillDt = maxRefillDt;
    this.maxSessions = maxSessions;
    this.entryTtlNanos = Math.multiplyExact(entryTtlMs, 1_000_000L);
    this.monotonicNanosSource =
        monotonicNanosSource == null ? System::nanoTime : monotonicNanosSource;
  }

  public static L016LootMotionTokenBucket shared() {
    return SHARED;
  }

  /**
   * Derives a stable per-connection isolation key from {@link Session#id()} so keys never split
   * before/after character load and reconnect/kick evictions never clear the new connection's
   * state.
   */
  public static long sessionKeyOf(Session session) {
    if (session == null) {
      return 0L;
    }
    String sessionId = session.id();
    if (sessionId != null && !sessionId.isBlank()) {
      return hashSessionId(sessionId);
    }
    synchronized (FALLBACK_SESSION_KEYS) {
      return FALLBACK_SESSION_KEYS.computeIfAbsent(
          session, ignored -> FALLBACK_KEY_SEQ.getAndIncrement());
    }
  }

  public StepVerdict verifyAndConsumeStep(long sessionKey, float[] candidate, long nowMs) {
    if (!isValidPoint(candidate)) {
      return new StepVerdict(false, "INVALID_POSITION", Double.NaN, Double.NaN, 0.0, 0.0);
    }
    long nowMono = monotonicNanosSource.getAsLong();
    SessionBucket bucket = bucketFor(sessionKey, nowMono);
    synchronized (bucket) {
      bucket.lastAccessMonoNanos = nowMono;
      if (bucket.lastAcceptedPos == null) {
        bucket.lastAcceptedPos = copyPoint(candidate);
        bucket.lastAcceptedMs = nowMs;
        bucket.horizontalTokens = maxBurstHorizontal;
        bucket.verticalTokens = maxBurstVertical;
        return new StepVerdict(true, "INITIAL_SEED", 0.0, 0.0, maxBurstHorizontal, maxBurstVertical);
      }
      return evaluateLocked(bucket, candidate, nowMs, true);
    }
  }

  public StepVerdict previewStep(long sessionKey, float[] candidate, long nowMs) {
    if (!isValidPoint(candidate)) {
      return new StepVerdict(false, "INVALID_POSITION", Double.NaN, Double.NaN, 0.0, 0.0);
    }
    SessionBucket bucket = buckets.get(sessionKey);
    if (bucket == null) {
      return new StepVerdict(true, "NO_BASELINE", 0.0, 0.0, maxBurstHorizontal, maxBurstVertical);
    }
    long nowMono = monotonicNanosSource.getAsLong();
    synchronized (bucket) {
      bucket.lastAccessMonoNanos = nowMono;
      if (bucket.lastAcceptedPos == null) {
        return new StepVerdict(true, "NO_BASELINE", 0.0, 0.0, maxBurstHorizontal, maxBurstVertical);
      }
      return evaluateLocked(bucket, candidate, nowMs, false);
    }
  }

  public void resetAuthoritativePosition(long sessionKey, float[] pos, long nowMs) {
    if (!isValidPoint(pos)) {
      return;
    }
    long nowMono = monotonicNanosSource.getAsLong();
    SessionBucket bucket = bucketFor(sessionKey, nowMono);
    synchronized (bucket) {
      bucket.lastAccessMonoNanos = nowMono;
      bucket.lastAcceptedPos = copyPoint(pos);
      bucket.lastAcceptedMs = nowMs;
      bucket.horizontalTokens = maxBurstHorizontal;
      bucket.verticalTokens = maxBurstVertical;
    }
  }

  public void clearSession(long sessionKey) {
    buckets.remove(sessionKey);
  }

  public void clearSession(Session session) {
    if (session != null) {
      buckets.remove(sessionKeyOf(session));
    }
  }

  public float[] lastAcceptedPosition(long sessionKey) {
    SessionBucket bucket = buckets.get(sessionKey);
    if (bucket == null) {
      return null;
    }
    synchronized (bucket) {
      return bucket.lastAcceptedPos == null ? null : copyPoint(bucket.lastAcceptedPos);
    }
  }

  public BucketSnapshot snapshot(long sessionKey) {
    SessionBucket bucket = buckets.get(sessionKey);
    if (bucket == null) {
      return null;
    }
    synchronized (bucket) {
      float[] pos = bucket.lastAcceptedPos == null ? null : copyPoint(bucket.lastAcceptedPos);
      return new BucketSnapshot(
          pos,
          bucket.lastAcceptedMs,
          bucket.horizontalTokens,
          bucket.verticalTokens,
          bucket.rejectedSteps);
    }
  }

  public int trackedSessionCount() {
    return buckets.size();
  }

  private SessionBucket bucketFor(long sessionKey, long nowMonoNanos) {
    SessionBucket existing = buckets.get(sessionKey);
    if (existing != null) {
      existing.lastAccessMonoNanos = nowMonoNanos;
      return existing;
    }
    if (buckets.size() >= maxSessions) {
      evictBuckets(nowMonoNanos);
    }
    return buckets.computeIfAbsent(
        sessionKey, ignored -> new SessionBucket(maxBurstHorizontal, maxBurstVertical, nowMonoNanos));
  }

  private void evictBuckets(long nowMonoNanos) {
    buckets
        .entrySet()
        .removeIf(e -> (nowMonoNanos - e.getValue().lastAccessMonoNanos) >= entryTtlNanos);
    int excess = buckets.size() - maxSessions + 1;
    if (excess <= 0) {
      return;
    }
    List<Map.Entry<Long, Long>> snapshot = new ArrayList<>(buckets.size());
    for (Map.Entry<Long, SessionBucket> entry : buckets.entrySet()) {
      snapshot.add(Map.entry(entry.getKey(), entry.getValue().lastAccessMonoNanos));
    }
    snapshot.sort(Comparator.comparingLong(Map.Entry::getValue));
    int toRemove = Math.min(excess, snapshot.size());
    for (int i = 0; i < toRemove; i++) {
      buckets.remove(snapshot.get(i).getKey());
    }
  }

  private StepVerdict evaluateLocked(
      SessionBucket bucket, float[] candidate, long nowMs, boolean consume) {
    double dtSec = clampElapsedSeconds(bucket.lastAcceptedMs, nowMs);
    double availHoriz = bucket.horizontalTokens + maxSpeedHorizontal * dtSec;
    double availVert = bucket.verticalTokens + maxSpeedVertical * dtSec;
    double horizDist = planarDistance(bucket.lastAcceptedPos, candidate);
    double vertDist = Math.abs((double) candidate[1] - bucket.lastAcceptedPos[1]);

    if (!Double.isFinite(horizDist) || !Double.isFinite(vertDist)) {
      if (consume) {
        bucket.rejectedSteps++;
      }
      return new StepVerdict(
          false, "NON_FINITE_DELTA", horizDist, vertDist, bucket.horizontalTokens, bucket.verticalTokens);
    }
    if (horizDist > availHoriz || vertDist > availVert) {
      if (consume) {
        bucket.rejectedSteps++;
      }
      String reason = horizDist > availHoriz ? "HORIZONTAL_BUCKET_EXHAUSTED" : "VERTICAL_BUCKET_EXHAUSTED";
      return new StepVerdict(
          false, reason, horizDist, vertDist, bucket.horizontalTokens, bucket.verticalTokens);
    }

    double nextHoriz = Math.min(maxBurstHorizontal, availHoriz - horizDist);
    double nextVert = Math.min(maxBurstVertical, availVert - vertDist);
    if (consume) {
      bucket.horizontalTokens = nextHoriz;
      bucket.verticalTokens = nextVert;
      bucket.lastAcceptedPos = copyPoint(candidate);
      bucket.lastAcceptedMs = Math.max(bucket.lastAcceptedMs, nowMs);
    }
    return new StepVerdict(true, "OK", horizDist, vertDist, nextHoriz, nextVert);
  }

  private double clampElapsedSeconds(long previousMs, long nowMs) {
    if (nowMs <= previousMs) {
      return 0.0;
    }
    double dtSec = (nowMs - previousMs) / 1000.0;
    return Math.min(maxRefillDt, Math.max(0.0, dtSec));
  }

  private static long hashSessionId(String sessionId) {
    byte[] bytes = sessionId.getBytes(StandardCharsets.UTF_8);
    long h = 0xcbf29ce484222325L;
    for (byte b : bytes) {
      h ^= (b & 0xffL);
      h *= 0x100000001b3L;
    }
    // SplitMix64 finalizer for strong avalanche across short/similar session IDs.
    h ^= (h >>> 30);
    h *= 0xbf58476d1ce4e5b9L;
    h ^= (h >>> 27);
    h *= 0x94d049bb133111ebL;
    h ^= (h >>> 31);
    return h == 0L ? 1L : h;
  }

  private static double readPositiveProperty(String key, double fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      return Double.isFinite(parsed) && parsed > 0.0 ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  private static boolean isValidPoint(float[] pos) {
    return pos != null && pos.length >= 3 && FairPlayReportBridge.isWithinBounds(pos);
  }

  private static float[] copyPoint(float[] pos) {
    return new float[] {pos[0], pos[1], pos[2]};
  }

  private static double planarDistance(float[] a, float[] b) {
    return Math.hypot((double) b[0] - a[0], (double) b[2] - a[2]);
  }

  private static void requirePositiveFinite(double value, String name) {
    if (!Double.isFinite(value) || value <= 0.0) {
      throw new IllegalArgumentException(name + " must be positive and finite");
    }
  }
}
