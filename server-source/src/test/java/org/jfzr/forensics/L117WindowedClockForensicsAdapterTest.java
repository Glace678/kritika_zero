// 【模块职责】以固定随机种子验证 L117WindowedClockForensicsAdapter 的局部变速检出率、高抖动误报率、U32 回绕、确定性与万点耗时。
// 【上游入口与下游输出】独立 Java 21 回归测试入口 main()，覆盖 L117TrajectorySample_PR1502 与 L117TrajectorySample 双适配器路径。
// 【线程模型与不变量】纯内存离线测试，无数据库或网络副作用；全部随机序列由固定种子决定，结果可复现。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿弱化 98%/100%/0.5%/20ms 验收门槛；修改适配器后必须全绿通过。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.jfzr.forensics.L117DualClockDriftRegressor.ClockSample;
import org.jfzr.forensics.L117DualClockDriftRegressor.Config;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.Point2;

public final class L117WindowedClockForensicsAdapterTest {
  private static final int TRIALS = 200;
  private static final long BASE_SEED = 20261231L;
  private static final long TICK_MS = 50L;
  private static final double BASE_SPEED_CAP = 600.0;
  private static final double BASE_RTT_MS = 150.0;
  private static final double LOSS_RATE = 0.05;
  private static final long U32_WRAP_MOD = 1L << 32;

  private record LocalDriftSpec(
      long durationMs,
      long burstStartMs,
      long burstEndMs,
      double burstSlope,
      double baseRttMs,
      double rttJitterMs,
      double dropRate,
      int tcpStallCount,
      long tcpStallMs,
      long initialClientMs,
      boolean withRebound) {}

  public static void main(String[] args) {
    NavigationMesh mesh = buildArenaNavMesh();
    List<Box> boxes = buildArenaObstacles();

    testSampleAdaptersAndReadOnly();
    testDeterminism(mesh, boxes);
    testDegenerateAndInsufficientGuards();
    testCustomConfigAndSliceCap();
    testLocalSpeedhackDetectionSuite(1.15, TRIALS, 0.98, 1000L, true);
    testLocalSpeedhackDetectionSuite(1.12, 60, 0.98, 2000L, false);
    testLocalSpeedhackDetectionSuite(1.05, 60, 0.95, 3000L, false);
    testFullDurationSpeedhackRegression();
    testU32ClockRollover();
    testNormalHighJitterTcpBacklogFpr(mesh, boxes);
    testTenThousandPointLatency(mesh, boxes);

    System.out.println("PASS L117WindowedClockForensicsAdapterTest (all acceptance gates green)");
  }

  private static void testSampleAdaptersAndReadOnly() {
    LocalDriftSpec spec =
        new LocalDriftSpec(100_000L, 40_000L, 60_000L, 1.15, BASE_RTT_MS, 12.0, LOSS_RATE, 2, 650L, 10_000L, false);
    List<L117TrajectorySample_PR1502> pr1502 = generatePr1502Trajectory(new Random(BASE_SEED + 1L), spec);
    List<L117TrajectorySample> std = toStandardSamples(pr1502);
    List<L117TrajectorySample_PR1502> prSnapshot = List.copyOf(pr1502);
    List<L117TrajectorySample> stdSnapshot = List.copyOf(std);

    List<ClockSample> c1 = L117WindowedClockForensicsAdapter.toClockSamplesFromPr1502(Collections.unmodifiableList(pr1502));
    List<ClockSample> c2 = L117WindowedClockForensicsAdapter.toClockSamples(Collections.unmodifiableList(std));
    assertTrue(c1.size() == pr1502.size() && c2.size() == std.size(), "转换后样本数必须一致");
    assertTrue(c1.equals(c2), "两种样本类型转换后的 ClockSample 序列必须一致");
    assertTrue(pr1502.equals(prSnapshot) && std.equals(stdSnapshot), "适配过程不得修改原始输入列表");

    L117ForensicReport r1 = L117WindowedClockForensicsAdapter.analyzeClockPr1502(Collections.unmodifiableList(pr1502));
    L117ForensicReport r2 = L117WindowedClockForensicsAdapter.analyzeClock(Collections.unmodifiableList(std));
    assertTrue(r1.equals(r2), "两种样本类型的滑窗时钟取证报告必须逐字段一致");
    assertTrue(r1.hasAnomaly(AnomalyType.CLOCK_DRIFT_ACCELERATION), "应检出局部 +15% 变速齿轮");
  }

  private static void testDeterminism(NavigationMesh mesh, List<Box> boxes) {
    LocalDriftSpec spec =
        new LocalDriftSpec(100_000L, 35_000L, 55_000L, 1.15, BASE_RTT_MS, 12.0, LOSS_RATE, 2, 650L, 50_000L, false);
    List<L117TrajectorySample_PR1502> samples =
        Collections.unmodifiableList(generatePr1502Trajectory(new Random(BASE_SEED + 2L), spec));
    L117ForensicReport first = L117WindowedClockForensicsAdapter.analyze(samples, mesh, boxes);
    L117ForensicReport second = L117WindowedClockForensicsAdapter.analyze(samples, mesh, boxes);
    assertTrue(first.equals(second), "相同输入两次分析报告必须 equals() 为 true");
    assertTrue(first.hashCode() == second.hashCode(), "相同输入两次分析报告 hashCode 必须一致");
    assertFiniteReport(first, "determinism");
  }

  private static void testDegenerateAndInsufficientGuards() {
    L117ForensicReport empty = L117WindowedClockForensicsAdapter.analyze(List.of(), null, List.of());
    assertTrue(!empty.hasAnomalies(), "空轨迹必须返回空异常列表");
    assertFiniteReport(empty, "empty");

    L117ForensicReport emptyStd = L117WindowedClockForensicsAdapter.analyzeClock(List.of());
    assertTrue(!emptyStd.hasAnomalies(), "空标准样本必须返回空异常列表");
    assertFiniteReport(emptyStd, "empty-std");

    List<L117TrajectorySample_PR1502> tooFew = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      tooFew.add(new L117TrajectorySample_PR1502(1_000L + i * 1_000L, 1_000L + i * 1_150L, 500 + i * 10, 0, 500, BASE_SPEED_CAP, 0, 120));
    }
    L117ForensicReport fewRep = L117WindowedClockForensicsAdapter.analyzeClockPr1502(tooFew);
    assertTrue(!fewRep.hasAnomalies(), "样本不足必须返回空异常列表");
    assertFiniteReport(fewRep, "too-few");

    List<L117TrajectorySample_PR1502> shortSpan = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      shortSpan.add(new L117TrajectorySample_PR1502(1_000L + i * 50L, 1_000L + Math.round(i * 57.5), 500 + i * 5, 0, 500, BASE_SPEED_CAP, 0, 120));
    }
    L117ForensicReport shortRep = L117WindowedClockForensicsAdapter.analyzeClockPr1502(shortSpan);
    assertTrue(!shortRep.hasAnomalies(), "时间跨度不足必须返回空异常列表");
    assertFiniteReport(shortRep, "short-span");

    List<L117TrajectorySample_PR1502> sameTs = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      sameTs.add(new L117TrajectorySample_PR1502(5_000L, 5_000L + i * 10L, 500, 0, 500, BASE_SPEED_CAP, 0, 100));
    }
    L117ForensicReport sameRep = L117WindowedClockForensicsAdapter.analyzeClockPr1502(sameTs);
    assertTrue(!sameRep.hasAnomalies(), "退化方差(零时间跨度)必须返回空异常列表");
    assertFiniteReport(sameRep, "same-ts");
  }

  private static void testCustomConfigAndSliceCap() {
    LocalDriftSpec spec =
        new LocalDriftSpec(100_000L, 40_000L, 60_000L, 1.15, BASE_RTT_MS, 10.0, LOSS_RATE, 1, 500L, 20_000L, false);
    List<L117TrajectorySample_PR1502> samples = generatePr1502Trajectory(new Random(BASE_SEED + 3L), spec);
    Config customCfg = new Config(20, 8_000L, 1.035, 1.345, 3, 3.0, 0.35, 12_000L, 4_000L);
    L117ForensicReport report = L117WindowedClockForensicsAdapter.analyzeClockPr1502(samples, customCfg, 32);
    List<AnomalySegment> hits = report.anomaliesOfType(AnomalyType.CLOCK_DRIFT_ACCELERATION);
    assertTrue(!hits.isEmpty(), "自定义滑窗配置应检出局部 +15% 变速");
    for (AnomalySegment seg : hits) {
      assertTrue(seg.reproducibleSliceIndices().size() <= 32, "切片长度必须受限于 maxSlicePoints=32");
      assertTrue(!seg.reproducibleSliceIndices().isEmpty(), "切片索引不可为空");
    }
  }

  private static void testLocalSpeedhackDetectionSuite(
      double burstSlope, int trials, double minDetectRate, long seedOffset, boolean verifyStandardPath) {
    int detectedPr1502 = 0;
    int detectedStd = 0;
    double slopeSum = 0.0;
    LocalDriftSpec spec =
        new LocalDriftSpec(100_000L, 40_000L, 60_000L, burstSlope, BASE_RTT_MS, 12.0, LOSS_RATE, 2, 600L, 10_000L, false);

    for (int t = 0; t < trials; t++) {
      List<L117TrajectorySample_PR1502> samples =
          generatePr1502Trajectory(new Random(BASE_SEED + seedOffset + t), spec);
      L117ForensicReport report = L117WindowedClockForensicsAdapter.analyze(samples, null, List.of());
      assertFiniteReport(report, "local-" + burstSlope + "-" + t);
      List<AnomalySegment> clockHits = report.anomaliesOfType(AnomalyType.CLOCK_DRIFT_ACCELERATION);
      if (!clockHits.isEmpty()) {
        detectedPr1502++;
        AnomalySegment seg = clockHits.get(0);
        slopeSum += seg.estimatedSpeedMultiplier();
        assertTrue(seg.confidenceIntervalLow() > 1.035, "置信下界应超过阈值: " + seg);
        assertTrue(seg.confidenceIntervalHigh() >= seg.confidenceIntervalLow(), "CI 上界应 >= 下界");
        assertTrue(seg.startSampleIndex() <= seg.endSampleIndex(), "样本索引范围应合法");
        assertTrue(
            !seg.reproducibleSliceIndices().isEmpty() && seg.reproducibleSliceIndices().size() <= 128,
            "可复现切片长度应合法");
      }
      if (verifyStandardPath) {
        L117ForensicReport stdReport =
            L117WindowedClockForensicsAdapter.analyzeClock(toStandardSamples(samples));
        if (stdReport.hasAnomaly(AnomalyType.CLOCK_DRIFT_ACCELERATION)) {
          detectedStd++;
        }
      }
    }
    double rate = (double) detectedPr1502 / trials;
    double avgPeak = detectedPr1502 > 0 ? slopeSum / detectedPr1502 : 0.0;
    System.out.printf(
        "LOCAL_SPEEDHACK 100s(20s @ %.2fx): detected=%d/%d (%.2f%%) avgPeakSlope=%.4f%n",
        burstSlope, detectedPr1502, trials, rate * 100.0, avgPeak);
    assertTrue(
        rate >= minDetectRate,
        String.format("局部 %.2fx 检出率 %.2f%% < %.2f%%", burstSlope, rate * 100.0, minDetectRate * 100.0));
    if (verifyStandardPath) {
      double stdRate = (double) detectedStd / trials;
      assertTrue(stdRate >= minDetectRate, "标准样本路径局部 +15% 检出率不足: " + (stdRate * 100.0) + "%");
    }
  }

  private static void testFullDurationSpeedhackRegression() {
    int trials = 50;
    int detected = 0;
    LocalDriftSpec spec =
        new LocalDriftSpec(30_000L, 0L, 30_000L, 1.15, BASE_RTT_MS, 12.0, LOSS_RATE, 1, 500L, 10_000L, false);
    for (int t = 0; t < trials; t++) {
      List<L117TrajectorySample_PR1502> samples =
          generatePr1502Trajectory(new Random(BASE_SEED + 4000L + t), spec);
      L117ForensicReport report = L117WindowedClockForensicsAdapter.analyze(samples, null, List.of());
      assertFiniteReport(report, "full-1.15-" + t);
      if (report.hasAnomaly(AnomalyType.CLOCK_DRIFT_ACCELERATION)) {
        detected++;
      }
    }
    System.out.printf("FULL_DURATION_SPEEDHACK (+15%%): detected=%d/%d (%.2f%%)%n",
        detected, trials, (100.0 * detected) / trials);
    assertTrue(detected == trials, "全段 +15% 变速齿轮必须维持 100% 检出，实测: " + detected + "/" + trials);
  }

  private static void testU32ClockRollover() {
    long nearWrap = U32_WRAP_MOD - 45_000L;
    LocalDriftSpec speedSpec =
        new LocalDriftSpec(100_000L, 35_000L, 55_000L, 1.15, BASE_RTT_MS, 10.0, LOSS_RATE, 1, 500L, nearWrap, false);
    List<L117TrajectorySample_PR1502> speedSamples =
        generatePr1502Trajectory(new Random(BASE_SEED + 5001L), speedSpec);
    L117ForensicReport speedRep = L117WindowedClockForensicsAdapter.analyze(speedSamples, null, List.of());
    assertFiniteReport(speedRep, "u32-speed");
    assertTrue(speedRep.hasAnomaly(AnomalyType.CLOCK_DRIFT_ACCELERATION), "跨 U32 回绕的局部 +15% 变速必须检出");

    LocalDriftSpec normalSpec =
        new LocalDriftSpec(100_000L, 0L, 0L, 1.00, BASE_RTT_MS, 10.0, LOSS_RATE, 3, 650L, nearWrap, false);
    List<L117TrajectorySample_PR1502> normalSamples =
        generatePr1502Trajectory(new Random(BASE_SEED + 5002L), normalSpec);
    L117ForensicReport normalRep = L117WindowedClockForensicsAdapter.analyzeClockPr1502(normalSamples);
    assertFiniteReport(normalRep, "u32-normal");
    assertTrue(!normalRep.hasAnomaly(AnomalyType.CLOCK_DRIFT_ACCELERATION), "跨 U32 回绕的正常轨迹不得误报");
    System.out.println("U32_ROLLOVER ok (speedhack detected, normal clean)");
  }

  private static void testNormalHighJitterTcpBacklogFpr(NavigationMesh mesh, List<Box> boxes) {
    int clockFp = 0;
    int anyFp = 0;
    LocalDriftSpec spec =
        new LocalDriftSpec(100_000L, 0L, 0L, 1.00, BASE_RTT_MS, 14.0, LOSS_RATE, 4, 650L, 50_000L, true);
    for (int t = 0; t < TRIALS; t++) {
      List<L117TrajectorySample_PR1502> samples =
          generatePr1502Trajectory(new Random(BASE_SEED + 6000L + t), spec);
      L117ForensicReport report = L117WindowedClockForensicsAdapter.analyze(samples, mesh, boxes);
      assertFiniteReport(report, "normal-" + t);
      if (report.hasAnomaly(AnomalyType.CLOCK_DRIFT_ACCELERATION)) {
        clockFp++;
      }
      if (report.hasAnomalies()) {
        anyFp++;
      }
    }
    double clockFpr = (double) clockFp / TRIALS;
    double anyFpr = (double) anyFp / TRIALS;
    System.out.printf(
        "NORMAL_HIGH_JITTER_TCP_BACKLOG (100s, 650ms stalls, rebound): clockFP=%d/%d (%.2f%%) anyFP=%d/%d (%.2f%%)%n",
        clockFp, TRIALS, clockFpr * 100.0, anyFp, TRIALS, anyFpr * 100.0);
    assertTrue(clockFpr <= 0.005, "正常高抖动+TCP 积压时钟误报率必须 <= 0.5%，实测: " + (clockFpr * 100.0) + "%");
    assertTrue(anyFpr <= 0.005, "正常高抖动+回弹全链路误报率必须 <= 0.5%，实测: " + (anyFpr * 100.0) + "%");
  }

  private static void testTenThousandPointLatency(NavigationMesh mesh, List<Box> boxes) {
    List<L117TrajectorySample_PR1502> trajectory = generateTenThousandPointTrajectory(new Random(BASE_SEED + 9000L));
    L117ForensicConfig forensicCfg = L117ForensicConfig.defaults();
    Config driftCfg = Config.defaults();

    for (int w = 0; w < 15; w++) {
      L117WindowedClockForensicsAdapter.analyze(trajectory, forensicCfg, driftCfg, mesh, boxes);
    }
    double[] timesMs = new double[21];
    for (int r = 0; r < timesMs.length; r++) {
      long t0 = System.nanoTime();
      L117ForensicReport report =
          L117WindowedClockForensicsAdapter.analyze(trajectory, forensicCfg, driftCfg, mesh, boxes);
      long t1 = System.nanoTime();
      assertTrue(report.totalSamples() == 10_000, "万点轨迹样本数必须为 10000");
      assertTrue(report.hasAnomaly(AnomalyType.CLOCK_DRIFT_ACCELERATION), "万点轨迹中的局部变速段必须检出");
      timesMs[r] = (t1 - t0) / 1_000_000.0;
    }
    Arrays.sort(timesMs);
    double medianMs = timesMs[timesMs.length / 2];
    System.out.printf("LATENCY_10K_FULL_PIPELINE median=%.3f ms%n", medianMs);
    assertTrue(medianMs <= 20.0, "10,000 点轨迹中位分析耗时必须 <= 20 ms，实测: " + medianMs + " ms");
  }

  private static List<L117TrajectorySample_PR1502> generatePr1502Trajectory(
      Random rng, LocalDriftSpec spec) {
    int totalTicks = (int) (spec.durationMs() / TICK_MS);
    int[] stallTicks = pickStallTicks(rng, totalTicks, spec.tcpStallCount());
    int reboundTick = spec.withRebound() ? 300 + rng.nextInt(Math.max(1, totalTicks - 600)) : -1;
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(totalTicks);
    long baseServer = 1_000_000L;
    double clientAccum = spec.initialClientMs();
    double x = 500.0;
    double z = 2_000.0;
    double dir = 1.0;
    long stallReleaseAt = -1L;
    int stallIdx = 0;
    long prevServer = baseServer - 1L;

    for (int i = 0; i <= totalTicks; i++) {
      long elapsed = i * TICK_MS;
      double slope = (elapsed >= spec.burstStartMs() && elapsed < spec.burstEndMs()) ? spec.burstSlope() : 1.0;
      if (i > 0) {
        clientAccum += TICK_MS * slope;
      }
      if (x > 18_000.0) {
        dir = -1.0;
      } else if (x < 500.0) {
        dir = 1.0;
      }
      double nextX = x + dir * (BASE_SPEED_CAP * 0.92) * (TICK_MS * 0.001);
      double emitX = nextX;
      if (i == reboundTick) {
        emitX = nextX + dir * 240.0;
      } else {
        x = nextX;
      }
      if (rng.nextDouble() < spec.dropRate() && i != reboundTick && i != reboundTick + 1) {
        continue;
      }
      double rtt = Math.max(30.0, spec.baseRttMs() + rng.nextGaussian() * spec.rttJitterMs());
      long arrival = baseServer + elapsed + Math.round(rtt * 0.5);
      if (stallIdx < stallTicks.length && i == stallTicks[stallIdx]) {
        stallReleaseAt = arrival + spec.tcpStallMs();
        stallIdx++;
      }
      if (stallReleaseAt > 0L && arrival < stallReleaseAt) {
        arrival = stallReleaseAt + Math.min(25L, (i % 8) * 3L);
        rtt += spec.tcpStallMs();
      } else if (stallReleaseAt > 0L && arrival >= stallReleaseAt) {
        stallReleaseAt = -1L;
      }
      long tsServer = Math.max(prevServer + 1L, arrival);
      prevServer = tsServer;
      long tsClient = Math.floorMod(Math.round(clientAccum), U32_WRAP_MOD);
      out.add(
          new L117TrajectorySample_PR1502(
              tsServer, tsClient, emitX, 0.0, z, BASE_SPEED_CAP, 0, (int) Math.round(rtt)));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> generateTenThousandPointTrajectory(Random rng) {
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(10_000);
    double x = 500.0;
    double z = 1_500.0;
    double dir = 1.0;
    long baseServer = 500_000L;
    long prevServer = baseServer - 1L;
    double clientAccum = 10_000.0;
    for (int i = 0; i < 10_000; i++) {
      long elapsed = i * TICK_MS;
      double slope = (elapsed >= 200_000L && elapsed < 220_000L) ? 1.15 : 1.0;
      if (i > 0) {
        clientAccum += TICK_MS * slope;
      }
      if (x > 18_000.0) {
        dir = -1.0;
      } else if (x < 500.0) {
        dir = 1.0;
      }
      x += dir * (BASE_SPEED_CAP * 0.90) * (TICK_MS * 0.001);
      double rtt = Math.max(30.0, BASE_RTT_MS + rng.nextGaussian() * 12.0);
      long tsServer = Math.max(prevServer + 1L, baseServer + elapsed + Math.round(rtt * 0.5));
      prevServer = tsServer;
      out.add(
          new L117TrajectorySample_PR1502(
              tsServer, Math.round(clientAccum), x, 0.0, z, BASE_SPEED_CAP, 0, (int) Math.round(rtt)));
    }
    return out;
  }

  private static List<L117TrajectorySample> toStandardSamples(List<L117TrajectorySample_PR1502> pr1502) {
    List<L117TrajectorySample> out = new ArrayList<>(pr1502.size());
    for (L117TrajectorySample_PR1502 s : pr1502) {
      out.add(
          new L117TrajectorySample(
              s.tsServerMs(), s.tsClientMs(), s.x(), s.y(), s.z(), s.moveSpeedCap(), s.dashSkillId(), s.pingRttMs()));
    }
    return out;
  }

  private static int[] pickStallTicks(Random rng, int totalTicks, int count) {
    int[] ticks = new int[count];
    if (count <= 0) {
      return ticks;
    }
    int seg = Math.max(20, (totalTicks - 60) / count);
    for (int i = 0; i < count; i++) {
      int start = 30 + i * seg;
      ticks[i] = Math.min(totalTicks - 20, start + rng.nextInt(Math.max(1, seg / 2)));
    }
    return ticks;
  }

  private static NavigationMesh buildArenaNavMesh() {
    List<Point2> outside = List.of(
        new Point2(0.0, 0.0),
        new Point2(20_000.0, 0.0),
        new Point2(20_000.0, 20_000.0),
        new Point2(0.0, 20_000.0));
    List<Point2> hole = List.of(
        new Point2(4_000.0, 4_000.0),
        new Point2(4_000.0, 4_400.0),
        new Point2(4_400.0, 4_400.0),
        new Point2(4_400.0, 4_000.0));
    return ConstrainedDelaunay.build(outside, List.of(hole), List.of());
  }

  private static List<Box> buildArenaObstacles() {
    List<Box> boxes = new ArrayList<>(8);
    boxes.add(new Box(1, new Vec(8_000.0, -5.0, 7_500.0), new Vec(8_200.0, 100.0, 8_500.0)));
    for (int i = 1; i < 8; i++) {
      double ox = 10_000.0 + i * 800.0;
      boxes.add(new Box(i + 1, new Vec(ox, -5.0, 10_000.0), new Vec(ox + 150.0, 100.0, 10_150.0)));
    }
    return List.copyOf(boxes);
  }

  private static void assertFiniteReport(L117ForensicReport report, String tag) {
    assertTrue(
        Double.isFinite(report.clockDriftSlope())
            && Double.isFinite(report.clockDriftConfidenceLow())
            && Double.isFinite(report.clockDriftConfidenceHigh())
            && Double.isFinite(report.maxPenetrationDistance()),
        tag + ": 报告汇总字段包含非有限数: " + report);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }
}
