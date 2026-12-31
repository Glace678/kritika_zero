// 【模块职责】验证 org.jfzr.forensics 八元组轨迹样本校验与轨迹清洗器的边界、回绕与分 epoch 契约。
// 【上游入口与下游输出】独立单测入口，直接调用 L117TrajectorySample 与 L117TrajectorySanitizer 并断言全部契约。
// 【线程模型与不变量】纯内存单线程确定性测试，不依赖数据库、网络或存量在线反作弊状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留 NaN/Inf 拦截、重复帧去重、u32 回绕展开、2.5s 断层分 epoch 与全零 RTT 断言。
package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.forensics.L117TrajectorySanitizer.OrderPolicy;
import org.jfzr.forensics.L117TrajectorySanitizer.SanitizedFrame;
import org.jfzr.forensics.L117TrajectorySanitizer.SanitizedTrajectory;

public final class L117KinematicOutlierAnalyzerTest {
  private static int assertions;

  public static void main(String[] args) {
    testSampleRejectsNaNAndInfinity();
    testSampleRejectsInvalidBoundsAndAcceptsZeroBoundaries();
    testEmptyAndSinglePointReturnDeterministicEmptyReport();
    testStableSortDuplicateDeduplicationAndReadOnlyCopy();
    testDropOutOfOrderPolicyDropsStrictlyOutOfOrderAndDuplicates();
    testU32ClientTimestampWrapUnwrapping();
    testEpochSplitOn2500MsGapAndNoSplitAt2000Ms();
    testAllZeroPingRttDegradesSafelyWithoutDivideByZero();
    System.out.println("PASS L117KinematicOutlierAnalyzerTest (" + assertions + " assertions)");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }

  private static void requireThrowsIae(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void requireThrowsUnsupported(Runnable action, String label) {
    try {
      action.run();
    } catch (UnsupportedOperationException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected UnsupportedOperationException for: " + label);
  }

  private static void testSampleRejectsNaNAndInfinity() {
    double[] badValues = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    for (double bad : badValues) {
      requireThrowsIae(() -> new L117TrajectorySample(100, 100, bad, 0, 0, 6.0, 0, 15.0), "x=" + bad);
      requireThrowsIae(() -> new L117TrajectorySample(100, 100, 0, bad, 0, 6.0, 0, 15.0), "y=" + bad);
      requireThrowsIae(() -> new L117TrajectorySample(100, 100, 0, 0, bad, 6.0, 0, 15.0), "z=" + bad);
      requireThrowsIae(
          () -> new L117TrajectorySample(100, 100, 0, 0, 0, bad, 0, 15.0), "moveSpeedCap=" + bad);
      requireThrowsIae(
          () -> new L117TrajectorySample(100, 100, 0, 0, 0, 6.0, 0, bad), "pingRttMs=" + bad);
    }
  }

  private static void testSampleRejectsInvalidBoundsAndAcceptsZeroBoundaries() {
    requireThrowsIae(
        () -> new L117TrajectorySample(-1L, 100L, 0, 0, 0, 6.0, 0, 10.0), "negative tsServerMs");
    requireThrowsIae(
        () -> new L117TrajectorySample(100L, -1L, 0, 0, 0, 6.0, 0, 10.0), "negative tsClientMs");
    requireThrowsIae(
        () -> new L117TrajectorySample(100L, 100L, 0, 0, 0, 0.0, 0, 10.0), "zero moveSpeedCap");
    requireThrowsIae(
        () -> new L117TrajectorySample(100L, 100L, 0, 0, 0, -3.5, 0, 10.0), "negative moveSpeedCap");
    requireThrowsIae(
        () -> new L117TrajectorySample(100L, 100L, 0, 0, 0, 6.0, 0, -0.01), "negative pingRttMs");

    L117TrajectorySample boundary = new L117TrajectorySample(0L, 0L, -1.5, 0.0, 2.5, 0.001, 0, 0.0);
    require(boundary.tsServerMs() == 0L, "tsServerMs=0 allowed");
    require(boundary.tsClientMs() == 0L, "tsClientMs=0 allowed");
    require(boundary.pingRttMs() == 0.0, "pingRttMs=0.0 allowed");
  }

  private static void testEmptyAndSinglePointReturnDeterministicEmptyReport() {
    SanitizedTrajectory fromNull = L117TrajectorySanitizer.sanitize(null);
    SanitizedTrajectory fromEmpty = L117TrajectorySanitizer.sanitize(List.of());
    require(fromNull.isEmpty() && fromEmpty.isEmpty(), "null/empty inputs yield empty trajectory");
    require(fromNull.equals(fromEmpty), "null and empty reports are deterministic and equal");
    require(!fromEmpty.hasAnalysisIntervals(), "empty trajectory has no analysis intervals");
    require(fromEmpty.intervalCount() == 0, "empty trajectory intervalCount is 0");
    require(fromEmpty.epochs().isEmpty(), "empty trajectory has 0 epochs");

    L117TrajectorySample single = new L117TrajectorySample(1_000L, 500L, 1.0, 0.0, 2.0, 6.0, 0, 20.0);
    SanitizedTrajectory fromSingle = L117TrajectorySanitizer.sanitize(List.of(single));
    require(fromSingle.frames().size() == 1, "single point retained");
    require(fromSingle.epochs().size() == 1, "single point forms 1 epoch");
    require(fromSingle.intervalCount() == 0, "single point has 0 intervals");
    require(!fromSingle.hasAnalysisIntervals(), "single point has no analysis intervals");
    require(fromSingle.frames().get(0).unwrappedClientMs() == 500L, "single point client time intact");
  }

  private static void testStableSortDuplicateDeduplicationAndReadOnlyCopy() {
    List<L117TrajectorySample> mutableInput = new ArrayList<>();
    mutableInput.add(new L117TrajectorySample(300L, 300L, 3.0, 0.0, 0.0, 6.0, 0, 12.0));
    mutableInput.add(new L117TrajectorySample(100L, 100L, 1.0, 0.0, 0.0, 6.0, 0, 10.0));
    mutableInput.add(new L117TrajectorySample(200L, 200L, 2.0, 0.0, 0.0, 6.0, 101, 11.0));
    mutableInput.add(new L117TrajectorySample(200L, 205L, 99.0, 0.0, 0.0, 6.0, 102, 11.0));

    SanitizedTrajectory result = L117TrajectorySanitizer.sanitize(mutableInput);
    mutableInput.clear();

    require(result.frames().size() == 3, "duplicate tsServerMs=200 must be deduplicated");
    require(result.droppedDuplicateCount() == 1, "droppedDuplicateCount must be 1");
    require(result.droppedOutOfOrderCount() == 0, "stable sort drops 0 out-of-order frames");
    require(result.frames().get(0).sample().tsServerMs() == 100L, "frame 0 sorted to 100ms");
    require(result.frames().get(1).sample().x() == 2.0, "stable sort keeps first duplicate frame");
    require(result.frames().get(2).sample().tsServerMs() == 300L, "frame 2 sorted to 300ms");
    require(result.intervalCount() == 2, "3 frames in 1 epoch produce 2 intervals");

    requireThrowsUnsupported(
        () -> result.frames().add(result.frames().get(0)), "result.frames() is unmodifiable");
    requireThrowsUnsupported(
        () -> result.epochs().add(result.epochs().get(0)), "result.epochs() is unmodifiable");
    requireThrowsUnsupported(
        () -> result.epochs().get(0).frames().add(result.frames().get(0)),
        "epoch.frames() is unmodifiable");

    List<L117TrajectorySample> withNull = new ArrayList<>();
    withNull.add(new L117TrajectorySample(100L, 100L, 0.0, 0.0, 0.0, 6.0, 0, 10.0));
    withNull.add(null);
    requireThrowsIae(() -> L117TrajectorySanitizer.sanitize(withNull), "null element in list");
  }

  private static void testDropOutOfOrderPolicyDropsStrictlyOutOfOrderAndDuplicates() {
    List<L117TrajectorySample> input =
        List.of(
            new L117TrajectorySample(100L, 100L, 1.0, 0.0, 0.0, 6.0, 0, 10.0),
            new L117TrajectorySample(200L, 200L, 2.0, 0.0, 0.0, 6.0, 0, 10.0),
            new L117TrajectorySample(150L, 150L, 1.5, 0.0, 0.0, 6.0, 0, 10.0),
            new L117TrajectorySample(200L, 201L, 2.1, 0.0, 0.0, 6.0, 0, 10.0),
            new L117TrajectorySample(300L, 300L, 3.0, 0.0, 0.0, 6.0, 0, 10.0));

    SanitizedTrajectory result =
        L117TrajectorySanitizer.sanitize(
            input, OrderPolicy.DROP_OUT_OF_ORDER, L117TrajectorySanitizer.DEFAULT_EPOCH_GAP_MS);

    require(result.frames().size() == 3, "only strictly increasing frames retained");
    require(result.droppedOutOfOrderCount() == 1, "1 strictly out-of-order frame dropped");
    require(result.droppedDuplicateCount() == 1, "1 duplicate frame dropped");
    require(result.frames().get(2).dtServerMs() == 100L, "dtServerMs computed between retained frames");
  }

  private static void testU32ClientTimestampWrapUnwrapping() {
    long nearMaxU32 = 0xFFFF_FFFFL;
    long afterWrap = 0x0000_0010L;
    long followUp = 0x0000_0050L;

    List<L117TrajectorySample> wrapped =
        List.of(
            new L117TrajectorySample(1_000L, nearMaxU32, 0.0, 0.0, 0.0, 6.0, 0, 18.0),
            new L117TrajectorySample(1_017L, afterWrap, 0.1, 0.0, 0.0, 6.0, 0, 18.0),
            new L117TrajectorySample(1_081L, followUp, 0.4, 0.0, 0.0, 6.0, 0, 18.0));

    SanitizedTrajectory result = L117TrajectorySanitizer.sanitize(wrapped);
    require(result.u32WrapCount() == 1, "exactly 1 u32 wrap detected");
    require(result.clientRollbackCount() == 0, "valid u32 wrap must not be flagged as clock rollback");

    SanitizedFrame f0 = result.frames().get(0);
    SanitizedFrame f1 = result.frames().get(1);
    SanitizedFrame f2 = result.frames().get(2);
    require(f0.unwrappedClientMs() == nearMaxU32, "f0 unwrappedClientMs matches raw");
    require(f1.unwrappedClientMs() == nearMaxU32 + 17L, "f1 unwrappedClientMs advances by 17ms");
    require(f1.dtClientMs() == 17L, "f1 dtClientMs is 17ms across 0xFFFFFFFF -> 0x00000010");
    require(f1.clientWrapped() && !f1.clientRollback(), "f1 marked wrapped and not rollback");
    require(f2.unwrappedClientMs() == nearMaxU32 + 17L + 64L, "f2 stays monotonic after wrap");
    require(f2.dtClientMs() == 64L && !f2.clientWrapped(), "f2 dtClientMs is 64ms");

    List<L117TrajectorySample> rollback =
        List.of(
            new L117TrajectorySample(1_000L, 50_000L, 0.0, 0.0, 0.0, 6.0, 0, 18.0),
            new L117TrajectorySample(1_050L, 10_000L, 0.2, 0.0, 0.0, 6.0, 0, 18.0));
    SanitizedTrajectory rollbackResult = L117TrajectorySanitizer.sanitize(rollback);
    require(rollbackResult.u32WrapCount() == 0, "non-wrap rollback is not treated as u32 wrap");
    require(rollbackResult.clientRollbackCount() == 1, "non-wrap rollback is counted");
    require(rollbackResult.frames().get(1).clientRollback(), "frame flagged as clientRollback");
  }

  private static void testEpochSplitOn2500MsGapAndNoSplitAt2000Ms() {
    List<L117TrajectorySample> input =
        List.of(
            new L117TrajectorySample(1_000L, 1_000L, 0.0, 0.0, 0.0, 6.0, 0, 20.0),
            new L117TrajectorySample(3_000L, 3_000L, 2.0, 0.0, 0.0, 6.0, 0, 20.0),
            new L117TrajectorySample(5_500L, 5_500L, 5.0, 0.0, 0.0, 6.0, 0, 20.0),
            new L117TrajectorySample(5_600L, 5_600L, 5.5, 0.0, 0.0, 6.0, 0, 20.0));

    SanitizedTrajectory result = L117TrajectorySanitizer.sanitize(input);
    require(result.epochGapCount() == 1, "only 2500ms gap (>2000ms) splits epoch");
    require(result.epochs().size() == 2, "trajectory smoothly split into 2 epochs");
    require(result.epochs().get(0).frames().size() == 2, "epoch 0 contains 1000ms and 3000ms frames");
    require(result.epochs().get(1).frames().size() == 2, "epoch 1 contains 5500ms and 5600ms frames");
    require(!result.frames().get(1).epochBoundary(), "exact 2000ms dtServerMs is not an epoch gap");
    require(result.frames().get(2).epochBoundary(), "2500ms dtServerMs is marked as epochBoundary");
    require(result.frames().get(2).epochIndex() == 1, "post-gap frame starts epoch 1");
    require(result.frames().get(2).dtServerMs() == 2_500L, "gap duration preserved on boundary frame");
    require(result.intervalCount() == 2, "2 intra-epoch intervals across 2 epochs");
  }

  private static void testAllZeroPingRttDegradesSafelyWithoutDivideByZero() {
    List<L117TrajectorySample> input =
        List.of(
            new L117TrajectorySample(1_000L, 1_000L, 0.0, 0.0, 0.0, 6.0, 0, 0.0),
            new L117TrajectorySample(1_100L, 1_100L, 0.6, 0.0, 0.0, 6.0, 0, 0.0),
            new L117TrajectorySample(1_200L, 1_200L, 1.2, 0.0, 0.0, 6.0, 0, 0.0));

    SanitizedTrajectory result = L117TrajectorySanitizer.sanitize(input);
    require(result.allZeroPingRtt(), "all-zero pingRttMs must be flagged for MAD-only degradation");
    require(result.frames().size() == 3, "all-zero pingRttMs frames retained without error");
    require(result.hasAnalysisIntervals(), "all-zero pingRttMs still produces usable intervals");
  }
}
