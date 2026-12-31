// 【模块职责】维护按会话隔离的水平与垂直消耗型拾取移动令牌桶，拦截 0ms 连发微步推进。
// 【上游入口与下游输出】供 MonsterLootSync 与 L016AuthoritativePositionGate 校验步进、预览拾取位置与执行权威瞬移重置。
// 【线程模型与不变量】纯内存 ConcurrentHashMap 按会话锁隔离，无 SQLite I/O，不阻塞 Netty 事件循环；时间增量严格钳位单调递增。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整突发上限或速率后复跑 L016LootPickupGuardTest 与 MovementValidationIsolationTest。

package org.jfzr.expansion.l016;

import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.session.Session;

public final class L016LootMotionTokenBucket {
  public static final double DEFAULT_MAX_BURST_HORIZONTAL = 450.0;
  public static final double DEFAULT_MAX_SPEED_HORIZONTAL = 1280.0;
  public static final double DEFAULT_MAX_BURST_VERTICAL = 300.0;
  public static final double DEFAULT_MAX_SPEED_VERTICAL = 600.0;
  public static final double MAX_REFILL_DT = 2.0;

  private static final L016LootMotionTokenBucket SHARED = new L016LootMotionTokenBucket();

  private final double maxBurstHorizontal;
  private final double maxSpeedHorizontal;
  private final double maxBurstVertical;
  private final double maxSpeedVertical;
  private final double maxRefillDt;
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

    SessionBucket(double initialHorizontal, double initialVertical) {
      this.horizontalTokens = initialHorizontal;
      this.verticalTokens = initialVertical;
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
    requirePositiveFinite(maxBurstHorizontal, "maxBurstHorizontal");
    requirePositiveFinite(maxSpeedHorizontal, "maxSpeedHorizontal");
    requirePositiveFinite(maxBurstVertical, "maxBurstVertical");
    requirePositiveFinite(maxSpeedVertical, "maxSpeedVertical");
    requirePositiveFinite(maxRefillDt, "maxRefillDt");
    this.maxBurstHorizontal = maxBurstHorizontal;
    this.maxSpeedHorizontal = maxSpeedHorizontal;
    this.maxBurstVertical = maxBurstVertical;
    this.maxSpeedVertical = maxSpeedVertical;
    this.maxRefillDt = maxRefillDt;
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
    SessionBucket bucket =
        buckets.computeIfAbsent(
            sessionKey, ignored -> new SessionBucket(maxBurstHorizontal, maxBurstVertical));
    synchronized (bucket) {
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
    synchronized (bucket) {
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
    SessionBucket bucket =
        buckets.computeIfAbsent(
            sessionKey, ignored -> new SessionBucket(maxBurstHorizontal, maxBurstVertical));
    synchronized (bucket) {
      bucket.lastAcceptedPos = copyPoint(pos);
      bucket.lastAcceptedMs = nowMs;
      bucket.horizontalTokens = maxBurstHorizontal;
      bucket.verticalTokens = maxBurstVertical;
    }
  }

  public void clearSession(long sessionKey) {
    buckets.remove(sessionKey);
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
