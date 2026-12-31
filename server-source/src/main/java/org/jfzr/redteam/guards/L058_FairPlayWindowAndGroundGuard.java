// 【模块职责】提供 L058 真实地面锚定状态机与固定时间桶防淘汰恢复窗口，阻断斜坡平步飞天与 64 样本冲刷绕过。
// 【上游入口与下游输出】供 FairPlayReportBridge 的 updateGroundedY、RecoveryWindow 与切图复位调用；输出 GroundUpdateResult 与窗口聚合总量。
// 【线程模型与不变量】每个 SessionState 独占实例并由外层会话锁保护；地面预算仅在触及真实物理地面时清零，时间桶恒定 64 格 O(1) 内存且永不按条数淘汰未过期样本。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或时间桶算法后须运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L058_FairPlayWindowAndGroundTest。

package org.jfzr.redteam.guards;

import java.util.Arrays;
import org.jfzr.physics.Vec;

/**
 * Authoritative ground-anchor state machine and fixed-bucket recovery window capsule closing the
 * L058 staircase air-climb bypass and 64-sample recovery eviction bypass in FairPlayReportBridge.
 */
public final class L058_FairPlayWindowAndGroundGuard {
  public static final double GROUND_CONTACT_EPSILON = 0.3;
  public static final double GROUND_CONFIRM_DY_EPSILON = 0.05;
  public static final double MAX_SLOPE_STEP_Y = 2.0;
  public static final double MAX_CONTINUOUS_SLOPE_GAIN_Y = 6.0;
  public static final double MIN_SLOPE_PLANAR_RATIO = 2.0;

  public static final int DEFAULT_BUCKET_COUNT = 64;
  public static final long BUCKET_DURATION_MS = 1_000L;
  public static final long DEFAULT_BURST_WINDOW_MS = 1_000L;
  public static final long DEFAULT_LONG_WINDOW_MS = 5_000L;

  private L058_FairPlayWindowAndGroundGuard() {}

  /**
   * Immutable outcome of a ground-anchor update step.
   *
   * @param nextGroundedY updated grounded Y reference to feed into MovementConsistencyValidator
   * @param netClimbAboveFloorY cumulative vertical climb above the authoritative physical floor
   * @param climbBudgetExhausted true once cumulative climb exceeds {@value
   *     #MAX_CONTINUOUS_SLOPE_GAIN_Y}
   */
  public record GroundUpdateResult(
      double nextGroundedY, double netClimbAboveFloorY, boolean climbBudgetExhausted) {
    public GroundUpdateResult {
      if (!Double.isFinite(nextGroundedY) || !Double.isFinite(netClimbAboveFloorY)) {
        throw new IllegalArgumentException("ground update values must be finite");
      }
      if (netClimbAboveFloorY < 0.0) {
        throw new IllegalArgumentException("netClimbAboveFloorY must be non-negative");
      }
    }
  }

  /**
   * Per-session ground-anchor state machine anchored to the authoritative physical floor height.
   *
   * <p>Unlike {@code FairPlayReportBridge.updateGroundedY}, flat steps ({@code stepDy <=
   * GROUND_CONFIRM_DY_EPSILON}) performed above the real physical floor never reset {@code
   * netClimbAboveFloorY}. Once cumulative climb exceeds {@value #MAX_CONTINUOUS_SLOPE_GAIN_Y},
   * {@code nextGroundedY} is frozen at or below {@code authoritativeFloorY + 6.0}.
   */
  public static final class GroundAnchorState {
    private double authoritativeGroundY = Double.NaN;
    private double lastGroundedY = Double.NaN;
    private double netClimbAboveFloorY;
    private boolean climbBudgetExhausted;

    public GroundUpdateResult updateGroundedY(
        double currentLastGroundedY, double authoritativeFloorY, Vec prevAccepted, Vec current) {
      validateInputs(authoritativeFloorY, current);
      this.authoritativeGroundY = authoritativeFloorY;

      if (!Double.isFinite(currentLastGroundedY) || prevAccepted == null) {
        return handleInitialObservation(authoritativeFloorY, current);
      }

      if (isOnAuthoritativeFloor(current.y(), authoritativeFloorY)) {
        return commitGroundedOnFloor(current.y());
      }

      return handleElevatedStep(currentLastGroundedY, authoritativeFloorY, prevAccepted, current);
    }

    public void reset() {
      this.authoritativeGroundY = Double.NaN;
      this.lastGroundedY = Double.NaN;
      this.netClimbAboveFloorY = 0.0;
      this.climbBudgetExhausted = false;
    }

    public void reset(double newAuthoritativeFloorY) {
      if (!Double.isFinite(newAuthoritativeFloorY)) {
        throw new IllegalArgumentException("authoritativeFloorY must be finite");
      }
      this.authoritativeGroundY = newAuthoritativeFloorY;
      this.lastGroundedY = newAuthoritativeFloorY;
      this.netClimbAboveFloorY = 0.0;
      this.climbBudgetExhausted = false;
    }

    public double authoritativeGroundY() {
      return authoritativeGroundY;
    }

    public double lastGroundedY() {
      return lastGroundedY;
    }

    public double netClimbAboveFloorY() {
      return netClimbAboveFloorY;
    }

    public boolean climbBudgetExhausted() {
      return climbBudgetExhausted;
    }

    private GroundUpdateResult handleInitialObservation(double floorY, Vec current) {
      if (isOnAuthoritativeFloor(current.y(), floorY)) {
        return commitGroundedOnFloor(current.y());
      }
      double initialClimb = Math.max(0.0, current.y() - floorY);
      boolean exhausted = initialClimb > MAX_CONTINUOUS_SLOPE_GAIN_Y;
      double anchoredGround = exhausted ? floorY + MAX_CONTINUOUS_SLOPE_GAIN_Y : floorY;
      this.lastGroundedY = anchoredGround;
      this.netClimbAboveFloorY = initialClimb;
      this.climbBudgetExhausted = exhausted;
      return new GroundUpdateResult(anchoredGround, initialClimb, exhausted);
    }

    private GroundUpdateResult commitGroundedOnFloor(double currentY) {
      this.lastGroundedY = currentY;
      this.netClimbAboveFloorY = 0.0;
      this.climbBudgetExhausted = false;
      return new GroundUpdateResult(currentY, 0.0, false);
    }

    private GroundUpdateResult handleElevatedStep(
        double currentLastGroundedY, double floorY, Vec prevAccepted, Vec current) {
      double stepDy = current.y() - prevAccepted.y();
      double maxGroundedCap = floorY + MAX_CONTINUOUS_SLOPE_GAIN_Y;
      double clampedPrevGround = Math.min(currentLastGroundedY, maxGroundedCap);
      double elevationAboveFloor = Math.max(0.0, current.y() - floorY);

      if (stepDy <= GROUND_CONFIRM_DY_EPSILON) {
        double retainedClimb = Math.max(this.netClimbAboveFloorY, elevationAboveFloor);
        boolean exhausted =
            this.climbBudgetExhausted || retainedClimb > MAX_CONTINUOUS_SLOPE_GAIN_Y;
        this.lastGroundedY = clampedPrevGround;
        this.netClimbAboveFloorY = retainedClimb;
        this.climbBudgetExhausted = exhausted;
        return new GroundUpdateResult(clampedPrevGround, retainedClimb, exhausted);
      }

      double projectedClimb = Math.max(this.netClimbAboveFloorY + stepDy, elevationAboveFloor);
      if (projectedClimb > MAX_CONTINUOUS_SLOPE_GAIN_Y) {
        this.lastGroundedY = clampedPrevGround;
        this.netClimbAboveFloorY = projectedClimb;
        this.climbBudgetExhausted = true;
        return new GroundUpdateResult(clampedPrevGround, projectedClimb, true);
      }

      double dyAboveGround = current.y() - clampedPrevGround;
      double planar = current.minus(prevAccepted).planar();
      boolean validSlopeStep =
          dyAboveGround > 0.0
              && dyAboveGround <= MAX_SLOPE_STEP_Y
              && planar >= dyAboveGround * MIN_SLOPE_PLANAR_RATIO;
      double nextGround = validSlopeStep ? Math.min(current.y(), maxGroundedCap) : clampedPrevGround;
      this.lastGroundedY = nextGround;
      this.netClimbAboveFloorY = projectedClimb;
      this.climbBudgetExhausted = false;
      return new GroundUpdateResult(nextGround, projectedClimb, false);
    }

    private static boolean isOnAuthoritativeFloor(double currentY, double floorY) {
      return currentY <= floorY + GROUND_CONTACT_EPSILON;
    }

    private static void validateInputs(double authoritativeFloorY, Vec current) {
      if (current == null) {
        throw new IllegalArgumentException("current position must not be null");
      }
      if (!Double.isFinite(authoritativeFloorY)) {
        throw new IllegalArgumentException("authoritativeFloorY must be finite");
      }
    }
  }

  /**
   * Fixed-size 1-second time-bucket ring buffer for HP/MP recovery accounting.
   *
   * <p>Occupies O(1) heap (~1 KiB for 64 buckets), merges same-second reports via saturating
   * addition, clamps clock rollbacks to monotonic non-decreasing seconds, and only recycles buckets
   * when expired by time — never evicting unexpired samples by sample count.
   */
  public static final class TimeBucketRecoveryWindow {
    private static final long EMPTY_EPOCH = Long.MIN_VALUE;

    private final int bucketCount;
    private final long[] bucketEpochSec;
    private final long[] bucketSum;
    private boolean clockInitialized;
    private long lastMonotonicSec;

    public TimeBucketRecoveryWindow() {
      this(DEFAULT_BUCKET_COUNT);
    }

    public TimeBucketRecoveryWindow(int bucketCount) {
      if (bucketCount < 8 || bucketCount > DEFAULT_BUCKET_COUNT) {
        throw new IllegalArgumentException("bucketCount must be in [8, 64]");
      }
      this.bucketCount = bucketCount;
      this.bucketEpochSec = new long[bucketCount];
      this.bucketSum = new long[bucketCount];
      Arrays.fill(this.bucketEpochSec, EMPTY_EPOCH);
    }

    public void record(long nowMs, long amount) {
      if (amount <= 0L) {
        return;
      }
      long sec = advanceMonotonicSec(nowMs);
      int idx = Math.floorMod(sec, bucketCount);
      if (bucketEpochSec[idx] == sec) {
        bucketSum[idx] = saturatingAdd(bucketSum[idx], amount);
      } else {
        bucketEpochSec[idx] = sec;
        bucketSum[idx] = amount;
      }
    }

    public long burstSum(long nowMs, long burstWindowMs) {
      return sumWithinWindow(nowMs, burstWindowMs);
    }

    public long burstSum(long nowMs) {
      return sumWithinWindow(nowMs, DEFAULT_BURST_WINDOW_MS);
    }

    public long longSum(long nowMs, long longWindowMs) {
      return sumWithinWindow(nowMs, longWindowMs);
    }

    public long longSum(long nowMs) {
      return sumWithinWindow(nowMs, DEFAULT_LONG_WINDOW_MS);
    }

    public void clear() {
      Arrays.fill(bucketEpochSec, EMPTY_EPOCH);
      Arrays.fill(bucketSum, 0L);
      clockInitialized = false;
      lastMonotonicSec = 0L;
    }

    public int bucketCount() {
      return bucketCount;
    }

    public long lastMonotonicSec() {
      return lastMonotonicSec;
    }

    private long sumWithinWindow(long nowMs, long windowMs) {
      if (windowMs < 0L || !clockInitialized) {
        return 0L;
      }
      long effectiveSec = resolveQuerySec(nowMs);
      long windowSec = ceilDivSeconds(windowMs);
      int maxOffset = (int) Math.min(bucketCount - 1L, windowSec);
      long total = 0L;
      for (int offset = 0; offset <= maxOffset; offset++) {
        long targetSec = effectiveSec - offset;
        if (targetSec < 0L) {
          break;
        }
        int idx = Math.floorMod(targetSec, bucketCount);
        if (bucketEpochSec[idx] == targetSec) {
          total = saturatingAdd(total, bucketSum[idx]);
        }
      }
      return total;
    }

    private long advanceMonotonicSec(long nowMs) {
      long rawSec = Math.floorDiv(Math.max(0L, nowMs), BUCKET_DURATION_MS);
      if (!clockInitialized) {
        clockInitialized = true;
        lastMonotonicSec = rawSec;
        return rawSec;
      }
      if (rawSec > lastMonotonicSec) {
        lastMonotonicSec = rawSec;
      }
      return lastMonotonicSec;
    }

    private long resolveQuerySec(long nowMs) {
      long rawSec = Math.floorDiv(Math.max(0L, nowMs), BUCKET_DURATION_MS);
      return Math.max(lastMonotonicSec, rawSec);
    }

    private static long ceilDivSeconds(long windowMs) {
      if (windowMs <= 0L) {
        return 0L;
      }
      if (windowMs > Long.MAX_VALUE - (BUCKET_DURATION_MS - 1L)) {
        return Long.MAX_VALUE / BUCKET_DURATION_MS;
      }
      return (windowMs + BUCKET_DURATION_MS - 1L) / BUCKET_DURATION_MS;
    }
  }

  /** Overflow-safe saturating addition for non-negative longs. */
  public static long saturatingAdd(long a, long b) {
    if (a < 0L || b < 0L) {
      throw new IllegalArgumentException("operands must be non-negative");
    }
    if (a > Long.MAX_VALUE - b) {
      return Long.MAX_VALUE;
    }
    return a + b;
  }
}
