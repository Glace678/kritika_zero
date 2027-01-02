// 【模块职责】验证 MotionFilter 前向时钟与序号护栏、ObservationStream 窗口保活及零产出默认校准。
// 【上游入口与下游输出】独立回归入口 main；覆盖 MotionFilter、ObservationStream、SequentialMonitor、ReviewFamily 与 FairPlayReportBridge。
// 【线程模型与不变量】纯内存单线程确定性回放，不触碰数据库或网络，保持零误报与正向外挂检出率。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整护栏阈值或默认校准曲线后必须重跑本回归及全部 FairPlay 测试。

package org.jfzr.fairplay;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.MotionFilter.Dynamics;
import org.jfzr.fairplay.telemetry.MotionFilter.Frame;
import org.jfzr.fairplay.telemetry.MotionFilter.Innovation;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.ObservationStream.Window;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SequentialMonitor.Trace;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.fairplay.telemetry.SplitCalibration.Metric;
import org.jfzr.physics.Vec;

/**
 * Adversarial regression suite for MotionFilter forward-clock/sequence guardrails,
 * ObservationStream window preservation, and zero-output lower-tail calibration.
 */
public final class MotionFilterGuardrailAndCalibrationRegression {
  private static final long STEP_NANOS = 16_666_667L;
  private static final long ONE_HOUR_NANOS = 3_600_000_000_000L;
  private static final Dynamics DYNAMICS = new Dynamics(32.0, 0.002, 1.0);
  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) {
    verifyCase1aFutureEventNanosBlindingBlocked();
    verifyCase1bFutureReceiptNanosBlindingBlocked();
    verifyCase1cSequenceJumpBlindingBlockedAndSmallSkipAllowed();
    verifyStaleDuplicateStillDoesNotConsumeBudget();
    verifyCase2aZeroOutputIdleWindowsNoFalsePositive();
    verifyCase2bCombatThenIdleNoFalsePositive();
    verifyCase2cTwoThousandPlayerFamilyZeroFalseReviews();
    verifyPositiveUpperTailDetectionRetained();
    System.out.println(
        "MotionFilterGuardrailAndCalibrationRegression PASS assertions=" + assertions);
  }

  private static void verifyCase1aFutureEventNanosBlindingBlocked() {
    SplitCalibration cal = FairPlayReportBridge.defaultCalibration();
    ObservationStream stream = new ObservationStream(cal, DYNAMICS, Vec.ZERO, Vec.ZERO, 0L);
    Window normalWin = new Window(0.5, 400.0, 80.0);

    Frame seed = new Frame(1L, STEP_NANOS, STEP_NANOS + 20_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
    check(stream.add(seed, normalWin).isPresent(), "Case 1a seed frame accepted");

    long forgedEvent = STEP_NANOS + ONE_HOUR_NANOS;
    Frame forged =
        new Frame(2L, forgedEvent, forgedEvent + 20_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
    Window cheatWin = new Window(0.5, 6000.0, 1500.0);
    check(stream.add(forged, cheatWin).isEmpty(), "Case 1a +3600s eventNanos rejected");
    check(stream.monitor().observations() == 2, "Case 1a window preserved on rejected motion");

    int acceptedAfter = submitNormalFrames(stream, 2L, 2L, 20, normalWin);
    check(acceptedAfter == 20, "Case 1a acceptedAfter==20/20, got " + acceptedAfter);
    check(stream.monitor().observations() == 22, "Case 1a all 22 windows counted");
  }

  private static void verifyCase1bFutureReceiptNanosBlindingBlocked() {
    SplitCalibration cal = FairPlayReportBridge.defaultCalibration();
    ObservationStream stream = new ObservationStream(cal, DYNAMICS, Vec.ZERO, Vec.ZERO, 0L);
    Window normalWin = new Window(0.5, 400.0, 80.0);

    Frame seed = new Frame(1L, STEP_NANOS, STEP_NANOS + 20_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
    check(stream.add(seed, normalWin).isPresent(), "Case 1b seed frame accepted");

    long nextEvent = 2L * STEP_NANOS;
    Frame forged =
        new Frame(2L, nextEvent, nextEvent + ONE_HOUR_NANOS, 20.0, Vec.ZERO, Vec.ZERO);
    Window cheatWin = new Window(0.5, 6000.0, 1500.0);
    check(stream.add(forged, cheatWin).isEmpty(), "Case 1b +3600s receiptNanos rejected");
    check(stream.monitor().observations() == 2, "Case 1b window preserved on rejected motion");

    int acceptedAfter = submitNormalFrames(stream, 2L, 2L, 20, normalWin);
    check(acceptedAfter == 20, "Case 1b acceptedAfter==20/20, got " + acceptedAfter);
    check(stream.monitor().observations() == 22, "Case 1b all 22 windows counted");
  }

  private static void verifyCase1cSequenceJumpBlindingBlockedAndSmallSkipAllowed() {
    SplitCalibration cal = FairPlayReportBridge.defaultCalibration();
    ObservationStream stream = new ObservationStream(cal, DYNAMICS, Vec.ZERO, Vec.ZERO, 0L);
    Window normalWin = new Window(0.5, 400.0, 80.0);

    Frame seed = new Frame(1L, STEP_NANOS, STEP_NANOS + 20_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
    check(stream.add(seed, normalWin).isPresent(), "Case 1c seed frame accepted");

    long t2 = 2L * STEP_NANOS;
    Frame seqJump = new Frame(50_000L, t2, t2 + 20_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
    Window cheatWin = new Window(0.5, 6000.0, 1500.0);
    check(stream.add(seqJump, cheatWin).isEmpty(), "Case 1c seq=50000 rejected");
    check(stream.monitor().observations() == 2, "Case 1c window preserved on seq jump");

    int acceptedAfter = submitNormalFrames(stream, 2L, 2L, 20, normalWin);
    check(acceptedAfter == 20, "Case 1c acceptedAfter==20/20, got " + acceptedAfter);
    check(stream.monitor().observations() == 22, "Case 1c all 22 windows counted");

    // Verify small legitimate packet drop still succeeds with missing > 0 variance scaling.
    long tSkip = 28L * STEP_NANOS;
    Frame smallSkip = new Frame(27L, tSkip, tSkip + 20_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
    Optional<Innovation> skipUpdate = stream.add(smallSkip, normalWin);
    check(
        skipUpdate.isPresent() && skipUpdate.get().missing() == 5L,
        "Small legitimate sequence skip (5) remains accepted");
  }

  private static void verifyStaleDuplicateStillDoesNotConsumeBudget() {
    SplitCalibration cal = FairPlayReportBridge.defaultCalibration();
    ObservationStream stream = new ObservationStream(cal, DYNAMICS, Vec.ZERO, Vec.ZERO, 0L);
    Frame seed = new Frame(10L, 100_000_000L, 120_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
    check(stream.add(seed, new Window(0.5, 400.0, 80.0)).isPresent(), "Stale seed accepted");

    Frame stale = new Frame(5L, 50_000_000L, 120_000_001L, 20.0, Vec.ZERO, Vec.ZERO);
    Window extreme = new Window(0.5, 1e9, 1e6);
    check(stream.add(stale, extreme).isEmpty(), "Stale frame rejected");
    check(stream.monitor().observations() == 1, "Stale frame must not increment observations");
    check(!stream.monitor().review(), "Stale frame must not trigger review");
  }

  private static void verifyCase2aZeroOutputIdleWindowsNoFalsePositive() {
    SplitCalibration cal = FairPlayReportBridge.defaultCalibration();
    check(cal.interval(Metric.DPS).low() == 0.0, "defaultCalibration DPS.low must be 0.0");
    check(cal.interval(Metric.YIELD).low() == 0.0, "defaultCalibration YIELD.low must be 0.0");
    check(cal.interval(Metric.DPS).high() == 5000.0, "defaultCalibration DPS.high must be 5000.0");
    check(
        cal.interval(Metric.YIELD).high() == 1000.0, "defaultCalibration YIELD.high must be 1000.0");

    SequentialMonitor idle10 = new SequentialMonitor(cal);
    for (int i = 0; i < 10; i++) {
      idle10.addWindowOnly(cal.profession(), 0.5, 0.0, 0.0);
    }
    check(!idle10.review(), "Case 2a 10 idle zero-output windows must not trigger review");

    SequentialMonitor idle50 = new SequentialMonitor(cal);
    for (int i = 0; i < 50; i++) {
      idle50.addWindowOnly(cal.profession(), 0.5, 0.0, 0.0);
    }
    check(!idle50.review(), "Case 2a 50 idle zero-output windows must not trigger review");
  }

  private static void verifyCase2bCombatThenIdleNoFalsePositive() {
    SplitCalibration cal = FairPlayReportBridge.defaultCalibration();
    SequentialMonitor monitor = new SequentialMonitor(cal);
    for (int i = 0; i < 20; i++) {
      monitor.addWindowOnly(cal.profession(), 0.5, 1200.0, 200.0);
    }
    for (int i = 0; i < 13; i++) {
      monitor.addWindowOnly(cal.profession(), 0.5, 0.0, 0.0);
    }
    check(
        !monitor.review(),
        "Case 2b 20 combat + 13 idle windows must not trigger review");
  }

  private static void verifyCase2cTwoThousandPlayerFamilyZeroFalseReviews() {
    SplitCalibration cal = FairPlayReportBridge.defaultCalibration();
    List<SequentialMonitor> cohort = new ArrayList<>(SequentialMonitor.MAX_PLAYERS);

    SequentialMonitor idlePlayer = new SequentialMonitor(cal);
    for (int i = 0; i < 50; i++) {
      idlePlayer.addWindowOnly(cal.profession(), 0.5, 0.0, 0.0);
    }
    cohort.add(idlePlayer);

    for (int p = 1; p < SequentialMonitor.MAX_PLAYERS; p++) {
      SequentialMonitor normal = new SequentialMonitor(cal);
      for (int i = 0; i < 20; i++) {
        normal.addWindowOnly(cal.profession(), 0.5, 800.0 + (p % 200), 150.0 + (p % 50));
      }
      cohort.add(normal);
    }

    ReviewFamily.Report report = ReviewFamily.inspect(cohort);
    check(
        report.streams() == SequentialMonitor.MAX_PLAYERS && report.reviewStreams() == 0,
        "Case 2c 2000-player family (1 idle + 1999 normal) must have reviewStreams==0, got "
            + report);
  }

  private static void verifyPositiveUpperTailDetectionRetained() {
    SplitCalibration cal = FairPlayReportBridge.defaultCalibration();

    SequentialMonitor highDps = new SequentialMonitor(cal);
    for (int i = 0; i < 12; i++) {
      highDps.addWindowOnly(cal.profession(), 0.5, 5500.0, 100.0);
    }
    Trace dpsUpper = findTrace(highDps, Metric.DPS, true);
    check(
        highDps.review() && dpsUpper.review(),
        "Positive detection: DPS > 5000 must still trigger upper=true review");

    SequentialMonitor highYield = new SequentialMonitor(cal);
    for (int i = 0; i < 12; i++) {
      highYield.addWindowOnly(cal.profession(), 0.5, 500.0, 1200.0);
    }
    Trace yieldUpper = findTrace(highYield, Metric.YIELD, true);
    check(
        highYield.review() && yieldUpper.review(),
        "Positive detection: YIELD > 1000 must still trigger upper=true review");
  }

  private static int submitNormalFrames(
      ObservationStream stream, long startSeq, long startTick, int count, Window win) {
    int accepted = 0;
    for (int i = 0; i < count; i++) {
      long seq = startSeq + i;
      long t = (startTick + i) * STEP_NANOS;
      Frame frame = new Frame(seq, t, t + 20_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
      if (stream.add(frame, win).isPresent()) {
        accepted++;
      }
    }
    return accepted;
  }

  private static Trace findTrace(SequentialMonitor monitor, Metric metric, boolean upper) {
    for (Trace trace : monitor.traces()) {
      if (trace.metric() == metric && trace.upper() == upper) {
        return trace;
      }
    }
    throw new AssertionError("Missing trace for " + metric + " upper=" + upper);
  }
}
