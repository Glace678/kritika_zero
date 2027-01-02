// 【模块职责】维护按会话隔离的水平与垂直消耗型拾取移动令牌桶，拦截 0ms 连发微步推进。
// 【上游入口与下游输出】供 MonsterLootSync 与 L016AuthoritativePositionGate 校验步进、预览拾取位置与执行权威瞬移重置。
// 【线程模型与不变量】纯内存 ConcurrentHashMap 按会话锁隔离，无 SQLite I/O，不阻塞 Netty 事件循环；时间增量严格钳位单调递增。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整突发上限或速率后复跑 L016LootPickupGuardTest 与 MovementValidationIsolationTest。

package org.jfzr.expansion.l016;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.session.Session;

public final class L016LootMotionTokenBucket {
  public static final double DEFAULT_MAX_BURST_HORIZONTAL = 450.0;
  public static final double DEFAULT_MAX_SPEED_HORIZONTAL = 1280.0;
  public static final double DEFAULT_MAX_BURST_VERTICAL = 300.0;
  public static final double DEFAULT_MAX_SPEED_VERTICAL = 600.0;
  public static final double MAX_REFILL_DT = 2.0;
  public static final int DEFAULT_MAX_TRACKED_SESSIONS = 8192;
  public static final long DEFAULT_SESSION_TTL_MS = 30L * 60_000L;
  public static final boolean DEFAULT_ALLOW_UNSEEDED_PREVIEW = false;
  private static final long MAX_SWEEP_INTERVAL_MS = 60_000L;

  private static final L016LootMotionTokenBucket SHARED = new L016LootMotionTokenBucket();

  private final double maxBurstHorizontal;
  private final double maxSpeedHorizontal;
  private final double maxBurstVertical;
  private final double maxSpeedVertical;
  private final double maxRefillDt;
  private final int maxTrackedSessions;
  private final long sessionTtlMs;
  private final long sweepIntervalMs;
  private final boolean allowUnseededPreview;
  private final ConcurrentHashMap<Long, SessionBucket> buckets = new ConcurrentHashMap<>();
  private final AtomicLong lastSweepMs = new AtomicLong(Long.MIN_VALUE);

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
    long lastTouchedMs;
    double horizontalTokens;
    double verticalTokens;
    long rejectedSteps;

    SessionBucket(double initialHorizontal, double initialVertical, long nowMs) {
      this.horizontalTokens = initialHorizontal;
      this.verticalTokens = initialVertical;
      this.lastTouchedMs = nowMs;
    }
  }

  public L016LootMotionTokenBucket() {
    this(
        DEFAULT_MAX_BURST_HORIZONTAL,
        DEFAULT_MAX_SPEED_HORIZONTAL,
        DEFAULT_MAX_BURST_VERTICAL,
        DEFAULT_MAX_SPEED_VERTICAL,
        MAX_REFILL_DT);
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
        DEFAULT_MAX_TRACKED_SESSIONS,
        DEFAULT_SESSION_TTL_MS,
        DEFAULT_ALLOW_UNSEEDED_PREVIEW);
  }

  public L016LootMotionTokenBucket(
      double maxBurstHorizontal,
      double maxSpeedHorizontal,
      double maxBurstVertical,
      double maxSpeedVertical,
      double maxRefillDt,
      int maxTrackedSessions,
      long sessionTtlMs,
      boolean allowUnseededPreview) {
    requirePositiveFinite(maxBurstHorizontal, "maxBurstHorizontal");
    requirePositiveFinite(maxSpeedHorizontal, "maxSpeedHorizontal");
    requirePositiveFinite(maxBurstVertical, "maxBurstVertical");
    requirePositiveFinite(maxSpeedVertical, "maxSpeedVertical");
    requirePositiveFinite(maxRefillDt, "maxRefillDt");
    if (maxTrackedSessions <= 0) {
      throw new IllegalArgumentException("maxTrackedSessions must be positive");
    }
    if (sessionTtlMs <= 0L) {
      throw new IllegalArgumentException("sessionTtlMs must be positive");
    }
    this.maxBurstHorizontal = maxBurstHorizontal;
    this.maxSpeedHorizontal = maxSpeedHorizontal;
    this.maxBurstVertical = maxBurstVertical;
    this.maxSpeedVertical = maxSpeedVertical;
    this.maxRefillDt = maxRefillDt;
    this.maxTrackedSessions = maxTrackedSessions;
    this.sessionTtlMs = sessionTtlMs;
    this.sweepIntervalMs = Math.min(MAX_SWEEP_INTERVAL_MS, Math.max(1L, sessionTtlMs / 2L));
    this.allowUnseededPreview = allowUnseededPreview;
  }

  public static L016LootMotionTokenBucket shared() {
    return SHARED;
  }

  public static long sessionKeyOf(Session session) {
    if (session == null) {
      return 0L;
    }
    int charId = session.characterId();
    if (charId > 0) {
      return charId;
    }
    return Integer.toUnsignedLong(System.identityHashCode(session)) | (1L << 62);
  }

  public StepVerdict verifyAndConsumeStep(long sessionKey, float[] candidate, long nowMs) {
    if (!isValidPoint(candidate)) {
      return new StepVerdict(false, "INVALID_POSITION", Double.NaN, Double.NaN, 0.0, 0.0);
    }
    prepareForInsert(sessionKey, nowMs);
    AtomicReference<StepVerdict> verdictRef = new AtomicReference<>();
    buckets.compute(
        sessionKey,
        (key, existing) -> {
          SessionBucket bucket = existing;
          if (bucket == null || bucket.lastAcceptedPos == null) {
            bucket = new SessionBucket(maxBurstHorizontal, maxBurstVertical, nowMs);
            bucket.lastAcceptedPos = copyPoint(candidate);
            bucket.lastAcceptedMs = nowMs;
            bucket.lastTouchedMs = nowMs;
            verdictRef.set(
                new StepVerdict(true, "INITIAL_SEED", 0.0, 0.0, maxBurstHorizontal, maxBurstVertical));
            return bucket;
          }
          bucket.lastTouchedMs = Math.max(bucket.lastTouchedMs, nowMs);
          verdictRef.set(evaluateLocked(bucket, candidate, nowMs, true));
          return bucket;
        });
    evictOverflow(sessionKey);
    return verdictRef.get();
  }

  public StepVerdict previewStep(long sessionKey, float[] candidate, long nowMs) {
    if (!isValidPoint(candidate)) {
      return new StepVerdict(false, "INVALID_POSITION", Double.NaN, Double.NaN, 0.0, 0.0);
    }
    AtomicReference<StepVerdict> verdictRef = new AtomicReference<>();
    buckets.computeIfPresent(
        sessionKey,
        (key, bucket) -> {
          if (bucket.lastAcceptedPos != null) {
            bucket.lastTouchedMs = Math.max(bucket.lastTouchedMs, nowMs);
            verdictRef.set(evaluateLocked(bucket, candidate, nowMs, false));
          }
          return bucket;
        });
    StepVerdict verdict = verdictRef.get();
    if (verdict != null) {
      return verdict;
    }
    if (allowUnseededPreview) {
      return new StepVerdict(true, "NO_BASELINE", 0.0, 0.0, maxBurstHorizontal, maxBurstVertical);
    }
    return new StepVerdict(false, "NO_BASELINE", 0.0, 0.0, 0.0, 0.0);
  }

  public void resetAuthoritativePosition(long sessionKey, float[] pos, long nowMs) {
    if (!isValidPoint(pos)) {
      return;
    }
    prepareForInsert(sessionKey, nowMs);
    buckets.compute(
        sessionKey,
        (key, existing) -> {
          SessionBucket bucket =
              existing == null ? new SessionBucket(maxBurstHorizontal, maxBurstVertical, nowMs) : existing;
          bucket.lastAcceptedPos = copyPoint(pos);
          bucket.lastAcceptedMs = nowMs;
          bucket.lastTouchedMs = Math.max(bucket.lastTouchedMs, nowMs);
          bucket.horizontalTokens = maxBurstHorizontal;
          bucket.verticalTokens = maxBurstVertical;
          return bucket;
        });
    evictOverflow(sessionKey);
  }

  public void clearSession(long sessionKey) {
    buckets.computeIfPresent(sessionKey, (key, bucket) -> null);
  }

  public float[] lastAcceptedPosition(long sessionKey) {
    AtomicReference<float[]> posRef = new AtomicReference<>();
    buckets.computeIfPresent(
        sessionKey,
        (key, bucket) -> {
          if (bucket.lastAcceptedPos != null) {
            posRef.set(copyPoint(bucket.lastAcceptedPos));
          }
          return bucket;
        });
    return posRef.get();
  }

  public BucketSnapshot snapshot(long sessionKey) {
    AtomicReference<BucketSnapshot> snapRef = new AtomicReference<>();
    buckets.computeIfPresent(
        sessionKey,
        (key, bucket) -> {
          float[] pos = bucket.lastAcceptedPos == null ? null : copyPoint(bucket.lastAcceptedPos);
          snapRef.set(
              new BucketSnapshot(
                  pos,
                  bucket.lastAcceptedMs,
                  bucket.horizontalTokens,
                  bucket.verticalTokens,
                  bucket.rejectedSteps));
          return bucket;
        });
    return snapRef.get();
  }

  public int trackedSessionCount() {
    return buckets.size();
  }

  private void prepareForInsert(long sessionKey, long nowMs) {
    maybeSweepExpired(nowMs);
    if (!buckets.containsKey(sessionKey) && buckets.size() >= maxTrackedSessions) {
      sweepExpired(nowMs);
      evictUntilBelow(maxTrackedSessions, sessionKey);
    }
  }

  private void maybeSweepExpired(long nowMs) {
    long previous = lastSweepMs.get();
    if (previous == Long.MIN_VALUE) {
      lastSweepMs.compareAndSet(Long.MIN_VALUE, nowMs);
      return;
    }
    if (nowMs - previous < sweepIntervalMs) {
      return;
    }
    if (lastSweepMs.compareAndSet(previous, nowMs)) {
      sweepExpired(nowMs);
    }
  }

  private void sweepExpired(long nowMs) {
    for (Map.Entry<Long, SessionBucket> entry : buckets.entrySet()) {
      Long key = entry.getKey();
      buckets.computeIfPresent(
          key, (k, bucket) -> nowMs - bucket.lastTouchedMs >= sessionTtlMs ? null : bucket);
    }
  }

  private void evictOverflow(long protectedKey) {
    if (buckets.size() > maxTrackedSessions) {
      evictUntilBelow(maxTrackedSessions + 1, protectedKey);
    }
  }

  private void evictUntilBelow(int targetExclusive, long protectedKey) {
    L016BoundedMapSupport.evictOldestUntilBelow(
        buckets, maxTrackedSessions, targetExclusive, protectedKey, b -> b.lastTouchedMs);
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
