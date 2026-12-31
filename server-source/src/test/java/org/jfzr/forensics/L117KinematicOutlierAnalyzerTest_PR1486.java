// 【模块职责】验证双时钟漂移回归器在变速齿轮检出率、TCP 积压误报率、U32 回绕、退化保护与万点耗时上的达标情况。
// 【上游入口与下游输出】独立 Java 21 回归测试入口，使用固定随机种子构造网络仿真轨迹并断言所有验收指标。
// 【线程模型与不变量】单线程确定性仿真，不触碰数据库、磁盘资产或 MovementConsistencyValidator。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持随机种子与验收阈值不弱化；若调参需同时复跑全量 +5%~+30% 与正常突发用例。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.jfzr.forensics.L117DualClockDriftRegressor.AnalysisReport;
import org.jfzr.forensics.L117DualClockDriftRegressor.AnomalySegment;
import org.jfzr.forensics.L117DualClockDriftRegressor.ClockSample;
import org.jfzr.forensics.L117DualClockDriftRegressor.RegressionResult;
import org.jfzr.forensics.L117DualClockDriftRegressor.Status;

public final class L117KinematicOutlierAnalyzerTest_PR1486 {
  private static final int TRIALS = 200;
  private static final long BASE_SEED = 20261230L;
  private static final long U32_WRAP_MOD = 1L << 32;

  private record SimulationSpec(
      double trueSlope,
      long durationMs,
      long tickMs,
      double baseRttMs,
      double rttJitterMs,
      double dropRate,
      int burstCount,
      long burstStallMs,
      long initialClientMs) {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void checkFinite(RegressionResult r, String tag) {
    boolean ok =
        Double.isFinite(r.slope())
            && Double.isFinite(r.interceptSec())
            && Double.isFinite(r.residualVariance())
            && Double.isFinite(r.slopeStdError())
            && Double.isFinite(r.ciLower())
            && Double.isFinite(r.ciUpper());
    check(ok, tag + ": non-finite regression field in " + r);
  }

  private static List<ClockSample> simulateTrajectory(Random rng, SimulationSpec spec) {
    int totalTicks = (int) (spec.durationMs() / spec.tickMs());
    int[] burstTicks = pickBurstTicks(rng, totalTicks, spec.burstCount());
    List<ClockSample> samples = new ArrayList<>(totalTicks);
    long baseServer = 1_000_000L;
    long burstReleaseAt = -1L;
    int burstIdx = 0;

    for (int i = 0; i <= totalTicks; i++) {
      long idealElapsed = i * spec.tickMs();
      if (rng.nextDouble() < spec.dropRate()) {
        continue;
      }
      long clientMs = (spec.initialClientMs() + Math.round(idealElapsed * spec.trueSlope())) % U32_WRAP_MOD;
      double jitter = rng.nextGaussian() * spec.rttJitterMs();
      double rtt = Math.max(20.0, spec.baseRttMs() + jitter);
      long oneWayDelay = Math.round(rtt * 0.5);
      long arrivalServer = baseServer + idealElapsed + oneWayDelay;

      if (burstIdx < burstTicks.length && i == burstTicks[burstIdx]) {
        burstReleaseAt = arrivalServer + spec.burstStallMs();
        burstIdx++;
      }
      if (burstReleaseAt > 0L && arrivalServer < burstReleaseAt) {
        long compressedOffset = Math.min(25L, (i % 8) * 3L);
        arrivalServer = burstReleaseAt + compressedOffset;
        rtt += spec.burstStallMs();
      } else if (burstReleaseAt > 0L && arrivalServer >= burstReleaseAt) {
        burstReleaseAt = -1L;
      }
      samples.add(new ClockSample(arrivalServer, clientMs, rtt));
    }
    return samples;
  }

  private static int[] pickBurstTicks(Random rng, int totalTicks, int burstCount) {
    int[] ticks = new int[burstCount];
    if (burstCount <= 0) {
      return ticks;
    }
    int segment = Math.max(10, (totalTicks - 40) / burstCount);
    for (int b = 0; b < burstCount; b++) {
      int start = 20 + b * segment;
      int offset = rng.nextInt(Math.max(1, segment / 2));
      ticks[b] = Math.min(totalTicks - 15, start + offset);
    }
    return ticks;
  }

  private static void verifySpeedhackSuite(
      L117DualClockDriftRegressor regressor,
      double trueSlope,
      double minDetectRate,
      long seedOffset) {
    Random rng = new Random(BASE_SEED + seedOffset);
    SimulationSpec spec =
        new SimulationSpec(trueSlope, 18_000L, 50L, 150.0, 12.0, 0.05, 1, 400L, 10_000L);
    int detected = 0;
    double absErrSum = 0.0;
    double maxSe = 0.0;

    for (int t = 0; t < TRIALS; t++) {
      List<ClockSample> traj = simulateTrajectory(rng, spec);
      RegressionResult r = regressor.regress(traj);
      checkFinite(r, "speedhack-" + trueSlope);
      if (r.status() == Status.SPEEDHACK) {
        detected++;
      }
      absErrSum += Math.abs(r.slope() - trueSlope);
      maxSe = Math.max(maxSe, r.slopeStdError());
    }
    double detectRate = (double) detected / TRIALS;
    double mae = absErrSum / TRIALS;
    System.out.printf(
        "SPEEDHACK slope=%.2f detected=%d/%d (%.2f%%) mae=%.5f maxSE=%.5f%n",
        trueSlope, detected, TRIALS, detectRate * 100.0, mae, maxSe);
    check(
        detectRate >= minDetectRate,
        String.format("slope=%.2f detectRate=%.4f < %.4f", trueSlope, detectRate, minDetectRate));
    check(mae <= 0.015, String.format("slope=%.2f mae=%.5f > 0.015", trueSlope, mae));
    check(maxSe < 0.005, String.format("slope=%.2f maxSE=%.5f >= 0.005", trueSlope, maxSe));
  }

  private static void verifyNormalBurstSuite(L117DualClockDriftRegressor regressor) {
    Random rng = new Random(BASE_SEED + 999L);
    SimulationSpec spec =
        new SimulationSpec(1.00, 20_000L, 50L, 150.0, 12.0, 0.05, 3, 600L, 50_000L);
    int falsePositives = 0;
    double maxAbsErr = 0.0;

    for (int t = 0; t < TRIALS; t++) {
      List<ClockSample> traj = simulateTrajectory(rng, spec);
      RegressionResult r = regressor.regress(traj);
      checkFinite(r, "normal-burst");
      check(r.status() != Status.INSUFFICIENT_DATA, "normal trajectory should have sufficient data");
      if (r.status() == Status.SPEEDHACK) {
        falsePositives++;
      }
      maxAbsErr = Math.max(maxAbsErr, Math.abs(r.slope() - 1.0));
    }
    double fpr = (double) falsePositives / TRIALS;
    System.out.printf(
        "NORMAL_BURST fp=%d/%d (%.2f%%) maxAbsSlopeErr=%.5f%n",
        falsePositives, TRIALS, fpr * 100.0, maxAbsErr);
    check(fpr <= 0.002, String.format("false positive rate %.4f > 0.002", fpr));
    check(maxAbsErr <= 0.015, String.format("normal maxAbsSlopeErr %.5f > 0.015", maxAbsErr));
  }

  private static void verifyHiddenBurstWithoutRttSuite(L117DualClockDriftRegressor regressor) {
    Random rng = new Random(BASE_SEED + 1999L);
    SimulationSpec spec =
        new SimulationSpec(1.00, 20_000L, 50L, 150.0, 30.0, 0.05, 3, 600L, 50_000L);
    int falsePositives = 0;
    double maxAbsErr = 0.0;

    for (int t = 0; t < TRIALS; t++) {
      List<ClockSample> raw = simulateTrajectory(rng, spec);
      List<ClockSample> noRtt = new ArrayList<>(raw.size());
      for (ClockSample s : raw) {
        noRtt.add(new ClockSample(s.tsServerMs(), s.tsClientMs(), Double.NaN));
      }
      RegressionResult r = regressor.regress(noRtt);
      checkFinite(r, "hidden-burst-no-rtt");
      if (r.status() == Status.SPEEDHACK) {
        falsePositives++;
      }
      maxAbsErr = Math.max(maxAbsErr, Math.abs(r.slope() - 1.0));
    }
    double fpr = (double) falsePositives / TRIALS;
    System.out.printf(
        "HIDDEN_BURST_NO_RTT fp=%d/%d (%.2f%%) maxAbsSlopeErr=%.5f%n",
        falsePositives, TRIALS, fpr * 100.0, maxAbsErr);
    check(fpr <= 0.002, String.format("hidden-burst FPR %.4f > 0.002", fpr));
    check(maxAbsErr <= 0.015, String.format("hidden-burst maxAbsSlopeErr %.5f > 0.015", maxAbsErr));
  }

  private static void verifyU32WrapAndReadOnly(L117DualClockDriftRegressor regressor) {
    Random rng = new Random(BASE_SEED + 4242L);
    long nearWrap = U32_WRAP_MOD - 8_000L;
    SimulationSpec speedSpec =
        new SimulationSpec(1.15, 18_000L, 50L, 150.0, 10.0, 0.05, 1, 400L, nearWrap);
    List<ClockSample> raw = simulateTrajectory(rng, speedSpec);
    // Inject duplicate and out-of-order server timestamps to verify sanitization.
    raw.add(20, raw.get(19));
    raw.add(40, new ClockSample(raw.get(38).tsServerMs() - 10L, raw.get(38).tsClientMs(), 150.0));
    List<ClockSample> snapshot = List.copyOf(raw);
    List<ClockSample> unmodifiable = Collections.unmodifiableList(raw);

    RegressionResult r = regressor.regress(unmodifiable);
    checkFinite(r, "u32-wrap");
    check(raw.equals(snapshot), "input list was mutated");
    check(r.status() == Status.SPEEDHACK, "U32 wrap +15% speedhack not detected: " + r);
    check(r.ciLower() > 1.045, "U32 wrap +15% ciLower <= 1.045: " + r.ciLower());
    check(Math.abs(r.slope() - 1.15) <= 0.015, "U32 wrap slope error too large: " + r.slope());

    SimulationSpec normalSpec =
        new SimulationSpec(1.00, 18_000L, 50L, 150.0, 10.0, 0.05, 1, 600L, nearWrap);
    RegressionResult normalRes = regressor.regress(simulateTrajectory(rng, normalSpec));
    checkFinite(normalRes, "u32-wrap-normal");
    check(normalRes.status() == Status.NORMAL, "U32 wrap normal misclassified: " + normalRes);
    System.out.printf("U32_WRAP speedSlope=%.4f ciLow=%.4f normalSlope=%.4f%n",
        r.slope(), r.ciLower(), normalRes.slope());
  }

  private static void verifyDegenerateGuards(L117DualClockDriftRegressor regressor) {
    RegressionResult empty = regressor.regress(List.of());
    check(empty.status() == Status.INSUFFICIENT_DATA, "empty must be INSUFFICIENT_DATA");
    checkFinite(empty, "empty");

    RegressionResult nullRes = regressor.regress(null);
    check(nullRes.status() == Status.INSUFFICIENT_DATA, "null must be INSUFFICIENT_DATA");
    checkFinite(nullRes, "null");

    List<ClockSample> tooFew = new ArrayList<>();
    for (int i = 0; i < 15; i++) {
      tooFew.add(new ClockSample(1_000L + i * 1_000L, 1_000L + i * 1_150L, 100.0));
    }
    RegressionResult fewRes = regressor.regress(tooFew);
    check(fewRes.status() == Status.INSUFFICIENT_DATA, "<20 samples must be INSUFFICIENT_DATA");
    checkFinite(fewRes, "too-few");

    List<ClockSample> sameTs = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      sameTs.add(new ClockSample(5_000L, 5_000L + i * 10L, 80.0));
    }
    RegressionResult sameRes = regressor.regress(sameTs);
    check(sameRes.status() == Status.INSUFFICIENT_DATA, "zero span must be INSUFFICIENT_DATA");
    checkFinite(sameRes, "zero-span");

    List<ClockSample> shortSpan = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      shortSpan.add(new ClockSample(1_000L + i * 50L, 1_000L + Math.round(i * 57.5), 100.0));
    }
    RegressionResult shortRes = regressor.regress(shortSpan);
    check(shortRes.status() == Status.INSUFFICIENT_DATA, "<10s span must be INSUFFICIENT_DATA");
    checkFinite(shortRes, "short-span");
    System.out.println("DEGENERATE_GUARDS ok=5");
  }

  private static void verifySlidingWindowSegmentation(L117DualClockDriftRegressor regressor) {
    Random rng = new Random(BASE_SEED + 7777L);
    List<ClockSample> samples = new ArrayList<>();
    long server = 100_000L;
    double client = 100_000.0;
    for (int i = 0; i < 900; i++) {
      long elapsed = i * 50L;
      double slope = (elapsed >= 15_000L && elapsed < 33_000L) ? 1.15 : 1.00;
      double rtt = 150.0 + rng.nextGaussian() * 10.0;
      samples.add(new ClockSample(server + elapsed + Math.round(rtt * 0.5), Math.round(client), rtt));
      client += 50.0 * slope;
    }
    AnalysisReport report = regressor.analyze(samples);
    check(!report.windows().isEmpty(), "sliding windows must not be empty");
    check(report.anomalySegments().size() == 1, "expected 1 anomaly segment, got " + report.anomalySegments());
    AnomalySegment seg = report.anomalySegments().get(0);
    check(seg.startServerMs() >= 110_000L && seg.startServerMs() <= 125_000L, "bad seg start: " + seg);
    check(seg.endServerMs() >= 130_000L && seg.endServerMs() <= 145_000L, "bad seg end: " + seg);
    check(seg.maxSlope() >= 1.12, "bad seg maxSlope: " + seg);
    System.out.printf("SEGMENTATION windows=%d segments=%d range=[%d,%d] maxSlope=%.4f%n",
        report.windows().size(), report.anomalySegments().size(),
        seg.startServerMs(), seg.endServerMs(), seg.maxSlope());
  }

  private static void verifyTenThousandPointLatency(L117DualClockDriftRegressor regressor) {
    Random rng = new Random(BASE_SEED + 10_000L);
    List<ClockSample> samples = new ArrayList<>(10_000);
    long baseServer = 500_000L;
    for (int i = 0; i < 10_000; i++) {
      long elapsed = i * 50L;
      double rtt = 150.0 + rng.nextGaussian() * 12.0;
      long sv = baseServer + elapsed + Math.round(rtt * 0.5);
      long cl = 10_000L + Math.round(elapsed * 1.12);
      samples.add(new ClockSample(sv, cl, rtt));
    }
    // Warm up JIT before measuring latency.
    for (int w = 0; w < 25; w++) {
      RegressionResult warm = regressor.regress(samples);
      check(warm.status() == Status.SPEEDHACK, "warmup regression failed");
    }
    int runs = 20;
    long bestNs = Long.MAX_VALUE;
    long totalNs = 0L;
    for (int r = 0; r < runs; r++) {
      long start = System.nanoTime();
      RegressionResult res = regressor.regress(samples);
      long elapsed = System.nanoTime() - start;
      check(res.status() == Status.SPEEDHACK, "benchmark regression failed");
      bestNs = Math.min(bestNs, elapsed);
      totalNs += elapsed;
    }
    double avgMs = (totalNs / (double) runs) / 1_000_000.0;
    double bestMs = bestNs / 1_000_000.0;
    System.out.printf("LATENCY_10K avgMs=%.3f bestMs=%.3f%n", avgMs, bestMs);
    check(avgMs <= 3.0, String.format("10k-point avg latency %.3f ms > 3.0 ms", avgMs));
  }

  public static void main(String[] args) {
    L117DualClockDriftRegressor regressor = new L117DualClockDriftRegressor();
    verifySpeedhackSuite(regressor, 1.05, 0.98, 105L);
    verifySpeedhackSuite(regressor, 1.08, 0.95, 108L);
    verifySpeedhackSuite(regressor, 1.12, 0.99, 112L);
    verifySpeedhackSuite(regressor, 1.15, 0.99, 115L);
    verifySpeedhackSuite(regressor, 1.30, 0.98, 130L);
    verifyNormalBurstSuite(regressor);
    verifyHiddenBurstWithoutRttSuite(regressor);
    verifyU32WrapAndReadOnly(regressor);
    verifyDegenerateGuards(regressor);
    verifySlidingWindowSegmentation(regressor);
    verifyTenThousandPointLatency(regressor);
    System.out.println("L117_DUAL_CLOCK_DRIFT_REGRESSOR_TEST PASS");
  }
}
