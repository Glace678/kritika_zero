// 【模块职责】验证 L117RobustClockUnwrapper 在尖峰隔离、非回绕回退分段、合法 U32 回绕、NTP 对照与性能上的达标情况。
// 【上游入口与下游输出】独立 Java 21 回归测试入口，使用固定随机种子构造复现场景与对照轨迹并断言全部验收指标。
// 【线程模型与不变量】单线程确定性仿真，输入集合不可变，不触碰数据库、磁盘资产或任何存量业务类。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持随机种子与验收阈值不弱化；若扩展新边界用例须保留原有 [3a]/[3b]/U32/NTP 断言。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.jfzr.forensics.L117DualClockDriftRegressor.AnomalySegment;
import org.jfzr.forensics.L117DualClockDriftRegressor.ClockSample;
import org.jfzr.forensics.L117DualClockDriftRegressor.Status;
import org.jfzr.forensics.L117RobustClockUnwrapper.BoundaryReason;
import org.jfzr.forensics.L117RobustClockUnwrapper.EpochAnalysis;
import org.jfzr.forensics.L117RobustClockUnwrapper.RobustAnalysisReport;
import org.jfzr.forensics.L117RobustClockUnwrapper.UnwrapResult;

public final class L117RobustClockUnwrapperTest {
  private static final long U32_WRAP_MOD = 1L << 32;
  private static final long BASE_SEED = 20270101L;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static List<ClockSample> buildRegularSeries(
      int frameCount, long tickMs, double slope, long startServerMs, long startClientMs, double rttMs) {
    List<ClockSample> samples = new ArrayList<>(frameCount);
    for (int i = 0; i < frameCount; i++) {
      long elapsed = i * tickMs;
      long serverMs = startServerMs + elapsed;
      long clientMs = (startClientMs + Math.round(elapsed * slope)) % U32_WRAP_MOD;
      samples.add(new ClockSample(serverMs, clientMs, rttMs));
    }
    return samples;
  }

  /** [3a] 30s 600 frames 1.20x speedhack + single forward spike at index 2 (tsClientMs=1e9). */
  private static void testCase3aForwardSpikeIsolation(L117RobustClockUnwrapper unwrapper) {
    List<ClockSample> mutable = buildRegularSeries(600, 50L, 1.20, 1_000_000L, 10_000L, 40.0);
    ClockSample orig = mutable.get(2);
    mutable.set(2, new ClockSample(orig.tsServerMs(), 1_000_000_000L, orig.pingRttMs()));
    List<ClockSample> samples = Collections.unmodifiableList(mutable);

    RobustAnalysisReport report = unwrapper.analyze(samples);
    System.out.printf(
        "[3a] status=%s droppedFwd=%d valid=%d epochs=%d anomalies=%d maxSlope=%.4f%n",
        report.status(),
        report.droppedForwardSpikes(),
        report.validSamples(),
        report.epochCount(),
        report.anomalySegments().size(),
        report.maxDetectedSlope());

    check(report.droppedForwardSpikes() == 1, "[3a] expected droppedForwardSpikes == 1, got " + report.droppedForwardSpikes());
    check(report.validSamples() >= 595, "[3a] expected validSamples >= 595, got " + report.validSamples());
    check(report.epochCount() == 1, "[3a] expected epochCount == 1, got " + report.epochCount());
    check(report.status() == Status.SPEEDHACK, "[3a] expected SPEEDHACK, got " + report.status());
    check(!report.anomalySegments().isEmpty(), "[3a] expected at least 1 anomaly segment");
    double slope = report.anomalySegments().get(0).maxSlope();
    check(slope >= 1.17 && slope <= 1.23, "[3a] expected slope in [1.17, 1.23], got " + slope);
  }

  /** [3b] 30s 600 frames 1.25x speedhack + -10_000ms backward step at index 300. */
  private static void testCase3bBackwardStepEpochSplit(L117RobustClockUnwrapper unwrapper) {
    List<ClockSample> mutable = new ArrayList<>(600);
    long startServer = 2_000_000L;
    long startClient = 50_000L;
    for (int i = 0; i < 600; i++) {
      long elapsed = i * 50L;
      long offset = i >= 300 ? -10_000L : 0L;
      long clientMs = startClient + Math.round(elapsed * 1.25) + offset;
      mutable.add(new ClockSample(startServer + elapsed, clientMs, 45.0));
    }
    List<ClockSample> samples = Collections.unmodifiableList(mutable);

    RobustAnalysisReport report = unwrapper.analyze(samples);
    System.out.printf(
        "[3b] status=%s epochs=%d boundaries=%d anomalies=%d maxSlope=%.4f%n",
        report.status(),
        report.epochCount(),
        report.clockEpochBoundaries().size(),
        report.anomalySegments().size(),
        report.maxDetectedSlope());

    check(report.epochCount() == 2, "[3b] expected epochCount == 2, got " + report.epochCount());
    check(report.clockEpochBoundaries().size() == 1, "[3b] expected 1 epoch boundary");
    check(report.clockEpochBoundaries().get(0).reason() == BoundaryReason.BACKWARD_STEP,
        "[3b] expected BACKWARD_STEP boundary");
    check(report.clockEpochBoundaries().get(0).sampleIndex() == 300,
        "[3b] expected boundary at index 300, got " + report.clockEpochBoundaries().get(0).sampleIndex());
    check(report.status() == Status.SPEEDHACK, "[3b] expected SPEEDHACK");
    check(report.anomalySegments().size() >= 2, "[3b] expected >= 2 anomaly segments (one per epoch)");
    for (EpochAnalysis ea : report.epochAnalyses()) {
      check(!ea.report().anomalySegments().isEmpty(),
          "[3b] expected anomaly in epoch " + ea.epoch().epochIndex());
      double s = ea.report().anomalySegments().get(0).maxSlope();
      check(s >= 1.22 && s <= 1.28, "[3b] expected epoch slope in [1.22, 1.28], got " + s);
    }
  }

  /** Legal U32 rollover crossing 0xFFFF_FFF0L -> 0x0000_0030L for both 1.0x and 1.15x. */
  private static void testLegalU32WrapPreservesSingleEpoch(L117RobustClockUnwrapper unwrapper) {
    // 1.0x normal trajectory crossing exact 0xFFFF_FFF0L -> 0x0000_0030L at frame 100 -> 101
    List<ClockSample> exactNormal = new ArrayList<>(400);
    for (int i = 0; i < 400; i++) {
      long clientMs = (0xFFFF_FFF0L - 100L * 64L + i * 64L) & 0xFFFF_FFFFL;
      exactNormal.add(new ClockSample(3_000_000L + i * 64L, clientMs, 50.0));
    }
    check(exactNormal.get(100).tsClientMs() == 0xFFFF_FFF0L, "normal pre-wrap must be 0xFFFF_FFF0L");
    check(exactNormal.get(101).tsClientMs() == 0x0000_0030L, "normal post-wrap must be 0x0000_0030L");

    RobustAnalysisReport normalReport = unwrapper.analyze(Collections.unmodifiableList(exactNormal));
    System.out.printf(
        "[U32-1.0x] status=%s epochs=%d wraps=%d anomalies=%d slope=%.4f%n",
        normalReport.status(),
        normalReport.epochCount(),
        normalReport.u32WrapCount(),
        normalReport.anomalySegments().size(),
        normalReport.maxDetectedSlope());
    check(normalReport.epochCount() == 1, "U32 1.0x expected epochCount == 1");
    check(normalReport.u32WrapCount() == 1, "U32 1.0x expected u32WrapCount == 1");
    check(normalReport.anomalySegments().isEmpty(), "U32 1.0x expected 0 anomalies");
    check(normalReport.status() == Status.NORMAL, "U32 1.0x expected NORMAL");

    // 1.15x speedhack trajectory crossing exact 0xFFFF_FFF0L -> 0x0000_0030L at frame 100 -> 101
    List<ClockSample> speedSamples = new ArrayList<>(400);
    for (int i = 0; i < 400; i++) {
      long serverMs = 4_000_000L + i * 56L;
      long clientMs = (0xFFFF_FFF0L - Math.round(100 * 56.0 * 1.15) + Math.round(i * 56.0 * 1.15)) & 0xFFFF_FFFFL;
      speedSamples.add(new ClockSample(serverMs, clientMs, 50.0));
    }
    check(speedSamples.get(100).tsClientMs() == 0xFFFF_FFF0L, "speed pre-wrap must be 0xFFFF_FFF0L");
    check(speedSamples.get(101).tsClientMs() == 0x0000_0030L, "speed post-wrap must be 0x0000_0030L");

    RobustAnalysisReport speedReport = unwrapper.analyze(Collections.unmodifiableList(speedSamples));
    System.out.printf(
        "[U32-1.15x] status=%s epochs=%d wraps=%d anomalies=%d maxSlope=%.4f%n",
        speedReport.status(),
        speedReport.epochCount(),
        speedReport.u32WrapCount(),
        speedReport.anomalySegments().size(),
        speedReport.maxDetectedSlope());
    check(speedReport.epochCount() == 1, "U32 1.15x expected epochCount == 1");
    check(speedReport.u32WrapCount() == 1, "U32 1.15x expected u32WrapCount == 1");
    check(speedReport.status() == Status.SPEEDHACK, "U32 1.15x expected SPEEDHACK");
    check(!speedReport.anomalySegments().isEmpty(), "U32 1.15x expected anomaly");
    double slope = speedReport.anomalySegments().get(0).maxSlope();
    check(slope >= 1.12 && slope <= 1.18, "U32 1.15x expected slope in [1.12, 1.18], got " + slope);
  }

  /** Normal 1.0x trajectory with 150ms RTT, 5% packet loss, and single NTP -10_000ms rollback. */
  private static void testNormalNtpRollbackControl(L117RobustClockUnwrapper unwrapper) {
    Random rng = new Random(BASE_SEED + 42L);
    int trials = 50;
    int falsePositives = 0;

    for (int t = 0; t < trials; t++) {
      List<ClockSample> samples = new ArrayList<>(600);
      long baseServer = 5_000_000L + t * 100_000L;
      long baseClient = 80_000L;
      for (int i = 0; i < 600; i++) {
        if (rng.nextDouble() < 0.05) {
          continue;
        }
        long elapsed = i * 50L;
        double rtt = Math.max(20.0, 150.0 + rng.nextGaussian() * 12.0);
        long arrivalServer = baseServer + elapsed + Math.round(rtt * 0.5);
        long ntpOffset = i >= 300 ? -10_000L : 0L;
        long clientMs = baseClient + elapsed + ntpOffset;
        samples.add(new ClockSample(arrivalServer, clientMs, rtt));
      }
      RobustAnalysisReport report = unwrapper.analyze(Collections.unmodifiableList(samples));
      check(report.epochCount() == 2, "NTP control trial " + t + " expected epochCount == 2, got " + report.epochCount());
      if (!report.anomalySegments().isEmpty() || report.status() == Status.SPEEDHACK) {
        falsePositives++;
      }
    }
    System.out.printf("[NTP-Control] trials=%d falsePositives=%d%n", trials, falsePositives);
    check(falsePositives == 0, "NTP control expected 0 false positives, got " + falsePositives);
  }

  /** Edge cases: single backward spike, sustained forward step, empty/degenerate inputs. */
  private static void testEdgeCases(L117RobustClockUnwrapper unwrapper) {
    // 1. Single-frame backward glitch should be dropped without splitting epoch
    List<ClockSample> backGlitch = buildRegularSeries(400, 50L, 1.00, 6_000_000L, 50_000L, 40.0);
    ClockSample at150 = backGlitch.get(150);
    backGlitch.set(150, new ClockSample(at150.tsServerMs(), at150.tsClientMs() - 10_000L, at150.pingRttMs()));
    RobustAnalysisReport backReport = unwrapper.analyze(Collections.unmodifiableList(backGlitch));
    check(backReport.epochCount() == 1, "single backward glitch should not split epoch");
    check(backReport.droppedBackwardSpikes() == 1, "expected droppedBackwardSpikes == 1");
    check(backReport.anomalySegments().isEmpty(), "single backward glitch on 1.0x should not false-positive");

    // 2. Sustained forward step (+20_000ms) on 1.0x should split into 2 epochs with 0 anomalies
    List<ClockSample> fwdStep = new ArrayList<>(600);
    for (int i = 0; i < 600; i++) {
      long elapsed = i * 50L;
      long step = i >= 300 ? 20_000L : 0L;
      fwdStep.add(new ClockSample(7_000_000L + elapsed, 50_000L + elapsed + step, 40.0));
    }
    RobustAnalysisReport fwdReport = unwrapper.analyze(Collections.unmodifiableList(fwdStep));
    check(fwdReport.epochCount() == 2, "sustained forward step expected epochCount == 2");
    check(fwdReport.droppedForwardSpikes() == 0, "sustained forward step expected droppedForwardSpikes == 0");
    check(fwdReport.clockEpochBoundaries().get(0).reason() == BoundaryReason.FORWARD_STEP,
        "expected FORWARD_STEP boundary");
    check(fwdReport.anomalySegments().isEmpty(), "sustained forward step on 1.0x should have 0 anomalies");

    // 3. Empty and null inputs
    RobustAnalysisReport nullReport = unwrapper.analyze(null);
    check(nullReport.status() == Status.INSUFFICIENT_DATA && nullReport.epochCount() == 0,
        "null input should return INSUFFICIENT_DATA");
    RobustAnalysisReport emptyReport = unwrapper.analyze(List.of());
    check(emptyReport.status() == Status.INSUFFICIENT_DATA && emptyReport.epochCount() == 0,
        "empty input should return INSUFFICIENT_DATA");
  }

  /** Performance guardrail: 10,000-point unwrap must complete in < 1 ms (warmed). */
  private static void testPerformance10k(L117RobustClockUnwrapper unwrapper) {
    List<ClockSample> samples = buildRegularSeries(10_000, 50L, 1.00, 8_000_000L, 10_000L, 40.0);
    samples.set(100, new ClockSample(samples.get(100).tsServerMs(), 1_000_000_000L, 40.0));
    List<ClockSample> immutable = Collections.unmodifiableList(samples);

    for (int w = 0; w < 20; w++) {
      unwrapper.unwrap(immutable);
    }
    long bestNs = Long.MAX_VALUE;
    for (int r = 0; r < 10; r++) {
      long start = System.nanoTime();
      UnwrapResult res = unwrapper.unwrap(immutable);
      long elapsed = System.nanoTime() - start;
      check(res.droppedForwardSpikes() == 1 && res.validSamples() == 9_999, "10k unwrap sanity");
      bestNs = Math.min(bestNs, elapsed);
    }
    double bestMs = bestNs / 1_000_000.0;
    System.out.printf("[Perf-10k] unwrap best=%.4f ms%n", bestMs);
    check(bestMs < 1.0, String.format("10k unwrap expected < 1.0 ms, got %.4f ms", bestMs));
  }

  public static void main(String[] args) {
    L117RobustClockUnwrapper unwrapper = new L117RobustClockUnwrapper();
    testCase3aForwardSpikeIsolation(unwrapper);
    testCase3bBackwardStepEpochSplit(unwrapper);
    testLegalU32WrapPreservesSingleEpoch(unwrapper);
    testNormalNtpRollbackControl(unwrapper);
    testEdgeCases(unwrapper);
    testPerformance10k(unwrapper);
    System.out.println("ALL L117RobustClockUnwrapperTest ASSERTIONS PASSED");
  }
}
