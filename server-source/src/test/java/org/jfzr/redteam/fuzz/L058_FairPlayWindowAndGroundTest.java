// 【模块职责】独立验证 L058_FairPlayWindowAndGroundGuard 的地面锚定防阶梯飞天与时间桶防 64 样本冲刷能力。
// 【上游入口与下游输出】独立 main 入口红队回归与模糊测试，调用 GroundAnchorState、TimeBucketRecoveryWindow 与 MovementConsistencyValidator 输出断言结果。
// 【线程模型与不变量】单线程确定性种子执行，不依赖外部数据库或私有 XML 资产，所有场景均须零误报且 100% 拦截已知绕过。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L058_FairPlayWindowAndGroundGuard 后须重新编译并运行本测试确认退出码为 0。

package org.jfzr.redteam.fuzz;

import java.util.List;
import java.util.Random;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.fairplay.Signal;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.redteam.guards.L058_FairPlayWindowAndGroundGuard;
import org.jfzr.redteam.guards.L058_FairPlayWindowAndGroundGuard.GroundAnchorState;
import org.jfzr.redteam.guards.L058_FairPlayWindowAndGroundGuard.GroundUpdateResult;
import org.jfzr.redteam.guards.L058_FairPlayWindowAndGroundGuard.TimeBucketRecoveryWindow;

public final class L058_FairPlayWindowAndGroundTest {
  private static int assertions;

  public static void main(String[] args) {
    testStaircase600StepAirClimbBlocked();
    testRecoveryWindow5Rounds4000Plus64x1FlushBlocked();
    testRecoveryWindow10000UnitFloodConstantMemory();
    testRecoveryWindowRollingExpiryAndClockRollback();
    testRecoveryWindowNegativeAndOverflowSafety();
    testLegitimateRealTerrainSlopeAndMapSwitchZeroFalsePositive();
    testDeterministicFuzzGroundAndRecoveryInvariants();
    System.out.println("PASS L058_FairPlayWindowAndGroundTest (" + assertions + " assertions)");
  }

  /**
   * 复现 600 步“斜坡（dy=+0.2, planar=0.5）+ 平步（dy=0.0, planar=0.1）”交替攀升至 y=60.0 的实弹探针，
   * 验证 nextGroundedY 始终 <= floorY + 6.0，并在集成 MovementConsistencyValidator 后触发 FLIGHT 违规。
   */
  private static void testStaircase600StepAirClimbBlocked() {
    double floorY = 0.0;
    GroundAnchorState groundState = new GroundAnchorState();
    ServerPhysicsWorld flatWorld =
        new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {});
    MovementConsistencyValidator.Bounds bounds =
        new MovementConsistencyValidator.Bounds(
            new Vec(-100_000.0, -10_000.0, -100_000.0), new Vec(100_000.0, 10_000.0, 100_000.0));
    MovementConsistencyValidator.Authority authority =
        new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, 981.0);
    MovementConsistencyValidator validator = new MovementConsistencyValidator(flatWorld, bounds);

    Vec current = new Vec(0.0, floorY, 0.0);
    long nowMs = 1_000L;
    GroundUpdateResult init = groundState.updateGroundedY(Double.NaN, floorY, null, current);
    check(init.nextGroundedY() == floorY, "initial groundedY must equal floorY");
    check(!init.climbBudgetExhausted(), "initial climb budget must not be exhausted");

    Signal initSig =
        validator.observe(
            nowMs,
            nowMs,
            current,
            init.nextGroundedY(),
            authority,
            MovementConsistencyValidator.Transition.STAGE_ENTRY);
    check(initSig.allowedEvent(), "initial stage entry position must be allowed");

    double lastGroundedY = init.nextGroundedY();
    Vec prev = current;
    int exhaustedStep = -1;
    int flightViolations = 0;

    for (int step = 1; step <= 600; step++) {
      nowMs += 50L;
      boolean slopeStep = (step % 2) == 1;
      double dx = slopeStep ? 0.5 : 0.1;
      double dy = slopeStep ? 0.2 : 0.0;
      current = new Vec(prev.x() + dx, prev.y() + dy, prev.z());

      GroundUpdateResult res = groundState.updateGroundedY(lastGroundedY, floorY, prev, current);
      check(
          res.nextGroundedY() <= floorY + L058_FairPlayWindowAndGroundGuard.MAX_CONTINUOUS_SLOPE_GAIN_Y + 1e-9,
          "nextGroundedY must never exceed floorY + 6.0 at step " + step);

      if (res.climbBudgetExhausted() && exhaustedStep < 0) {
        exhaustedStep = step;
      }

      Signal sig =
          validator.observe(
              nowMs,
              nowMs,
              current,
              res.nextGroundedY(),
              authority,
              MovementConsistencyValidator.Transition.NONE);
      if (!sig.allowedEvent() && sig.kind() == Signal.Kind.FLIGHT) {
        flightViolations++;
      }

      lastGroundedY = res.nextGroundedY();
      prev = current;
    }

    check(Math.abs(current.y() - 60.0) < 1e-6, "probe must reach y=60.0 over 600 alternating steps");
    check(
        exhaustedStep > 0 && exhaustedStep <= 65,
        "climb budget must exhaust immediately after exceeding 6.0, got step=" + exhaustedStep);
    check(
        lastGroundedY <= floorY + L058_FairPlayWindowAndGroundGuard.MAX_CONTINUOUS_SLOPE_GAIN_Y + 1e-9,
        "final nextGroundedY must stay locked <= floorY + 6.0");
    check(
        groundState.climbBudgetExhausted(),
        "groundState must remain climbBudgetExhausted at end of 600-step air climb");
    check(
        flightViolations > 0,
        "MovementConsistencyValidator must trigger FLIGHT violations once groundedY is frozen");
  }

  /**
   * 复现 5 轮 “4000 HP + 64×1 HP” 样本冲刷攻击，验证时间桶完整保留窗口内恢复总额，
   * 并在超阈值首轮（第 2 轮即超 8000 HP 上限）精准触发告警。
   */
  private static void testRecoveryWindow5Rounds4000Plus64x1FlushBlocked() {
    TimeBucketRecoveryWindow window = new TimeBucketRecoveryWindow();
    long maxPool = 8_000L;
    long longCap = maxPool; // MAX_LONG_RECOVERY_RATIO = 1.00
    long baseMs = 100_000L;
    int firstViolationRound = -1;
    int violationCount = 0;

    for (int round = 0; round < 5; round++) {
      long roundStartMs = baseMs + round * 400L;
      long projectedLong =
          L058_FairPlayWindowAndGroundGuard.saturatingAdd(
              window.longSum(roundStartMs, 5_000L), 4_000L);
      if (projectedLong > longCap) {
        violationCount++;
        if (firstViolationRound < 0) {
          firstViolationRound = round + 1;
        }
      }
      window.record(roundStartMs, 4_000L);

      for (int i = 0; i < 64; i++) {
        long microMs = roundStartMs + i;
        window.record(microMs, 1L);
      }
    }

    long finalMs = baseMs + 4 * 400L + 63L;
    long expectedTotal = 5L * (4_000L + 64L); // 20,320 HP
    check(
        window.longSum(finalMs, 5_000L) == expectedTotal,
        "longSum must retain exact 20,320 HP without sample-count eviction, got="
            + window.longSum(finalMs, 5_000L));
    check(
        firstViolationRound == 2,
        "must trigger long-window violation on first exceeding round (round 2), got="
            + firstViolationRound);
    check(
        violationCount == 4,
        "rounds 2..5 must all exceed longCap=8000, got violations=" + violationCount);
  }

  /** 验证 10,000 条高频 1 单位洪水冲刷下总量精确保留且桶数恒定为 64（O(1) 堆内存）。 */
  private static void testRecoveryWindow10000UnitFloodConstantMemory() {
    TimeBucketRecoveryWindow window = new TimeBucketRecoveryWindow();
    long t0 = 50_000L;
    window.record(t0, 4_000L);
    for (int i = 0; i < 10_000; i++) {
      window.record(t0 + (i % 900), 1L);
    }

    long expected = 14_000L;
    check(window.bucketCount() == 64, "bucket count must remain constant at 64");
    check(
        window.burstSum(t0 + 900L, 1_000L) == expected,
        "burstSum must equal 14,000 after 10,000 micro-reports");
    check(
        window.longSum(t0 + 900L, 5_000L) == expected,
        "longSum must equal 14,000 after 10,000 micro-reports");
  }

  /** 验证跨秒滚动过期与时钟回拨钳位防御。 */
  private static void testRecoveryWindowRollingExpiryAndClockRollback() {
    TimeBucketRecoveryWindow window = new TimeBucketRecoveryWindow();
    window.record(10_000L, 1_000L);
    window.record(12_000L, 2_000L);

    // At t=12s: burst(1s) sees sec 11..12 -> 2000; long(5s) sees sec 7..12 -> 3000.
    check(window.burstSum(12_000L, 1_000L) == 2_000L, "burstSum at 12s must be 2000");
    check(window.longSum(12_000L, 5_000L) == 3_000L, "longSum at 12s must be 3000");

    // Clock rollback to t=5s must be clamped to monotonic sec=12 and merged into sec 12.
    window.record(5_000L, 500L);
    check(window.lastMonotonicSec() == 12L, "clock rollback must clamp monotonic sec to 12");
    check(window.burstSum(5_000L, 1_000L) == 2_500L, "rollback query must still see 2500 burst");
    check(window.longSum(5_000L, 5_000L) == 3_500L, "rollback query must still see 3500 long");

    // At t=16s: sec 10 expired (age=6 > 5), sec 12 still valid (age=4 <= 5).
    check(window.longSum(16_000L, 5_000L) == 2_500L, "at 16s sec 10 must expire, leaving 2500");
    check(window.burstSum(16_000L, 1_000L) == 0L, "at 16s burst window must be 0");

    // At t=18s: both sec 10 and sec 12 expired.
    check(window.longSum(18_000L, 5_000L) == 0L, "at 18s all previous buckets must expire");

    // Full ring wraparound (>64s later) must cleanly reuse slots without stale bleed.
    window.record(100_000L, 777L);
    check(window.longSum(100_000L, 5_000L) == 777L, "ring wraparound must cleanly overwrite slot");
  }

  /** 验证负数注入拒绝、Long.MAX_VALUE 饱和加法以及 clear() 重置。 */
  private static void testRecoveryWindowNegativeAndOverflowSafety() {
    TimeBucketRecoveryWindow window = new TimeBucketRecoveryWindow();
    long nowMs = 20_000L;
    window.record(nowMs, 5_000L);
    window.record(nowMs, -4_000L);
    window.record(nowMs, 0L);
    check(window.longSum(nowMs, 5_000L) == 5_000L, "negative and zero amounts must be ignored");

    window.record(nowMs, Long.MAX_VALUE - 1_000L);
    check(
        window.longSum(nowMs, 5_000L) == Long.MAX_VALUE,
        "overflow injection must saturate to Long.MAX_VALUE");
    check(
        window.burstSum(nowMs, 1_000L) == Long.MAX_VALUE,
        "burstSum must saturate to Long.MAX_VALUE");

    window.clear();
    check(window.longSum(nowMs, 5_000L) == 0L, "clear() must zero longSum");
    check(window.burstSum(nowMs, 1_000L) == 0L, "clear() must zero burstSum");
  }

  /** 验证合法多阶台阶地形攀升与切图切换 ServerPhysicsWorld 零误报。 */
  private static void testLegitimateRealTerrainSlopeAndMapSwitchZeroFalsePositive() {
    GroundAnchorState groundState = new GroundAnchorState();
    TimeBucketRecoveryWindow healWindow = new TimeBucketRecoveryWindow();

    // Legitimate climb along a real 25-unit tall staircase where authoritativeFloorY rises with player.
    Vec prev = new Vec(0.0, 0.0, 0.0);
    GroundUpdateResult res = groundState.updateGroundedY(Double.NaN, 0.0, null, prev);
    double lastGround = res.nextGroundedY();
    for (int step = 1; step <= 100; step++) {
      double terrainY = step * 0.25;
      Vec next = new Vec(step * 0.6, terrainY, 0.0);
      res = groundState.updateGroundedY(lastGround, terrainY, prev, next);
      check(!res.climbBudgetExhausted(), "real terrain climb must never exhaust climb budget");
      check(
          Math.abs(res.nextGroundedY() - terrainY) < 1e-9,
          "real terrain climb must track authoritative terrain height");
      check(res.netClimbAboveFloorY() == 0.0, "real terrain contact must keep netClimb at 0.0");
      lastGround = res.nextGroundedY();
      prev = next;
    }

    // Legitimate map switch to a new ServerPhysicsWorld at floorY = -50.0.
    healWindow.record(30_000L, 3_500L);
    groundState.reset(-50.0);
    healWindow.clear();
    check(groundState.authoritativeGroundY() == -50.0, "reset must anchor new floorY");
    check(groundState.netClimbAboveFloorY() == 0.0, "reset must zero netClimb");
    check(!groundState.climbBudgetExhausted(), "reset must clear exhausted flag");
    check(healWindow.longSum(30_000L, 5_000L) == 0L, "map switch clear must zero recovery window");

    GroundUpdateResult afterSwitch =
        groundState.updateGroundedY(
            groundState.lastGroundedY(), -50.0, new Vec(0.0, -50.0, 0.0), new Vec(1.0, -50.0, 0.0));
    check(!afterSwitch.climbBudgetExhausted(), "post-switch flat movement must have zero false positives");
    check(afterSwitch.nextGroundedY() == -50.0, "post-switch groundedY must stay at -50.0");
  }

  /** 确定性种子模糊测试：验证地面高度上界与时间桶单调无淘汰不变量。 */
  private static void testDeterministicFuzzGroundAndRecoveryInvariants() {
    Random rng = new Random(2026058L);
    GroundAnchorState groundState = new GroundAnchorState();
    double floorY = 10.0;
    Vec prev = new Vec(0.0, floorY, 0.0);
    double lastGround = groundState.updateGroundedY(Double.NaN, floorY, null, prev).nextGroundedY();

    for (int i = 0; i < 500; i++) {
      double dx = 0.05 + rng.nextDouble() * 1.5;
      double dy = rng.nextBoolean() ? rng.nextDouble() * 0.5 : 0.0;
      Vec next = new Vec(prev.x() + dx, prev.y() + dy, prev.z());
      GroundUpdateResult res = groundState.updateGroundedY(lastGround, floorY, prev, next);
      check(
          res.nextGroundedY() <= floorY + L058_FairPlayWindowAndGroundGuard.MAX_CONTINUOUS_SLOPE_GAIN_Y + 1e-9,
          "fuzz ground invariant violated at iter " + i);
      lastGround = res.nextGroundedY();
      prev = next;
    }

    TimeBucketRecoveryWindow window = new TimeBucketRecoveryWindow();
    long t = 1_000_000L;
    long expectedSameSecondSum = 0L;
    for (int i = 0; i < 500; i++) {
      long delta = 1L + rng.nextInt(500);
      expectedSameSecondSum += delta;
      window.record(t + (i % 999), delta);
    }
    check(
        window.longSum(t + 999L, 5_000L) == expectedSameSecondSum,
        "fuzz recovery window must conserve 100% of same-second samples");
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }
}
