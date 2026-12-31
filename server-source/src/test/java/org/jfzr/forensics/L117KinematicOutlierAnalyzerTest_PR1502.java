// 【模块职责】以固定随机种子离线验证 L117 运动学取证流水线的检出率、误报率、确定性与万点性能预算。
// 【上游入口与下游输出】独立回归测试入口 main()，构建 200 条蒙特卡洛轨迹与导航网格/障碍物场景并断言指标。
// 【线程模型与不变量】纯内存离线测试，无数据库或网络副作用；全部随机序列由固定种子决定，结果可复现。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿放宽 98%/100%/0.5%/20ms 验收门槛；修改检测器后必须全绿通过。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.Point2;

public final class L117KinematicOutlierAnalyzerTest_PR1502 {
  private static final int TRIALS = 200;
  private static final double BASE_SPEED_CAP = 600.0;
  private static final long TICK_MS = 50L;
  private static final double BASE_RTT_MS = 150.0;
  private static final double LOSS_RATE = 0.05;

  public static void main(String[] args) {
    NavigationMesh arenaMesh = buildArenaNavMesh();
    List<Box> arenaBoxes = buildArenaObstacles();

    testSampleValidation();
    testDeterminism(arenaMesh, arenaBoxes);
    testClockDriftDetection();
    testMicroSpeedDetectionRate();
    testTeleportDetectionRate();
    testWallPenetrationDetectionRate(arenaMesh, arenaBoxes);
    testBenignFalsePositiveRate(arenaMesh, arenaBoxes);
    testTenThousandPointPerformance(arenaMesh, arenaBoxes);

    System.out.println("PASS L117KinematicOutlierAnalyzerTest_PR1502 (all acceptance gates green)");
  }

  private static void testSampleValidation() {
    expectIllegal(() -> new L117TrajectorySample_PR1502(-1L, 0L, 0, 0, 0, 600, 0, 50), "负服务端时间戳");
    expectIllegal(() -> new L117TrajectorySample_PR1502(0L, -1L, 0, 0, 0, 600, 0, 50), "负客户端时间戳");
    expectIllegal(() -> new L117TrajectorySample_PR1502(0L, 0L, Double.NaN, 0, 0, 600, 0, 50), "NaN 坐标");
    expectIllegal(() -> new L117TrajectorySample_PR1502(0L, 0L, 0, Double.POSITIVE_INFINITY, 0, 600, 0, 50), "无穷大坐标");
    expectIllegal(() -> new L117TrajectorySample_PR1502(0L, 0L, 0, 0, 0, -10.0, 0, 50), "负移速上限");
    expectIllegal(() -> new L117TrajectorySample_PR1502(0L, 0L, 0, 0, 0, Double.NaN, 0, 50), "NaN 移速上限");
    expectIllegal(() -> new L117TrajectorySample_PR1502(0L, 0L, 0, 0, 0, 600, 0, -5), "负 RTT");
  }

  private static void testDeterminism(NavigationMesh mesh, List<Box> boxes) {
    List<L117TrajectorySample_PR1502> samples = generateMicroSpeedTrajectory(new Random(117_001L), 1.15);
    L117ForensicConfig config = L117ForensicConfig.defaults();
    L117ForensicReport first = L117KinematicOutlierAnalyzer.analyze(samples, config, mesh, boxes);
    L117ForensicReport second = L117KinematicOutlierAnalyzer.analyze(samples, config, mesh, boxes);
    assertTrue(first.equals(second), "相同输入两次分析报告必须 equals() 为 true");
    assertTrue(first.hashCode() == second.hashCode(), "相同输入两次分析报告 hashCode 必须一致");
  }

  private static void testClockDriftDetection() {
    Random rng = new Random(117_002L);
    List<L117TrajectorySample_PR1502> samples = new ArrayList<>(360);
    double x = 100.0;
    long serverClock = 10_000L;
    double clientClock = 10_000.0;
    for (int i = 0; i < 360; i++) {
      long jitter = Math.round(rng.nextGaussian() * 20.0);
      long tsServer = Math.max(serverClock, 10_000L + i * TICK_MS + 75L + jitter);
      serverClock = tsServer;
      clientClock += TICK_MS * 1.12;
      x += BASE_SPEED_CAP * 0.04;
      samples.add(new L117TrajectorySample_PR1502(tsServer, Math.round(clientClock), x, 0.0, 100.0, BASE_SPEED_CAP, 0, 150));
    }
    L117ForensicReport report = L117KinematicOutlierAnalyzer.analyze(samples, null, List.of());
    assertTrue(report.hasAnomaly(AnomalyType.CLOCK_DRIFT_ACCELERATION), "应检出 1.12x 双时钟漂移");
    assertTrue(
        report.clockDriftSlope() > 1.09 && report.clockDriftSlope() < 1.15,
        "双时钟斜率应接近 1.12，实测: " + report.clockDriftSlope());
  }

  private static void testMicroSpeedDetectionRate() {
    int detected = 0;
    double sumEstRatio = 0.0;
    for (int t = 0; t < TRIALS; t++) {
      List<L117TrajectorySample_PR1502> samples = generateMicroSpeedTrajectory(new Random(20_000L + t), 1.15);
      L117ForensicReport report = L117KinematicOutlierAnalyzer.analyze(samples, null, List.of());
      List<AnomalySegment> hits = report.anomaliesOfType(AnomalyType.MICRO_SPEED_HACK);
      if (!hits.isEmpty()) {
        detected++;
        AnomalySegment seg = hits.get(0);
        sumEstRatio += seg.estimatedSpeedMultiplier();
        assertTrue(seg.confidenceIntervalLow() < seg.confidenceIntervalHigh(), "95% CI 上下界应有效");
        assertTrue(!seg.reproducibleSliceIndices().isEmpty(), "可复现切片索引不可为空");
      }
    }
    double rate = (double) detected / TRIALS;
    double avgRatio = detected > 0 ? sumEstRatio / detected : 0.0;
    System.out.printf("Micro-speed (+15%%, 150ms RTT, 5%% loss): %d/%d (%.2f%%), avgEst=%.4f%n",
        detected, TRIALS, rate * 100.0, avgRatio);
    assertTrue(rate >= 0.98, "+15% 微加速检出率必须 >= 98%，实测: " + (rate * 100.0) + "%");
    assertTrue(avgRatio >= 1.10 && avgRatio <= 1.20, "平均加速倍率估计应接近 1.15，实测: " + avgRatio);
  }

  private static void testTeleportDetectionRate() {
    int detected = 0;
    for (int t = 0; t < TRIALS; t++) {
      boolean duringDash = (t & 1) == 1;
      List<L117TrajectorySample_PR1502> samples = generateTeleportTrajectory(new Random(30_000L + t), duringDash);
      L117ForensicReport report = L117KinematicOutlierAnalyzer.analyze(samples, null, List.of());
      if (report.hasAnomaly(AnomalyType.TELEPORT_DISCONTINUITY)) {
        detected++;
      }
    }
    double rate = (double) detected / TRIALS;
    System.out.printf("Teleport (>3x skill cap): %d/%d (%.2f%%)%n", detected, TRIALS, rate * 100.0);
    assertTrue(detected == TRIALS, "单帧 >3x 技能上限瞬移检出率必须为 100%，实测: " + detected + "/" + TRIALS);
  }

  private static void testWallPenetrationDetectionRate(NavigationMesh mesh, List<Box> boxes) {
    int detected = 0;
    for (int t = 0; t < TRIALS; t++) {
      boolean navHoleCase = t < TRIALS / 2;
      List<L117TrajectorySample_PR1502> samples = navHoleCase
          ? generateNavHoleClipTrajectory(new Random(40_000L + t))
          : generateBoxWallClipTrajectory(new Random(40_000L + t));
      L117ForensicReport report = L117KinematicOutlierAnalyzer.analyze(samples, mesh, boxes);
      if (report.hasAnomaly(AnomalyType.OBSTACLE_PENETRATION) && report.maxPenetrationDistance() > 0.5) {
        detected++;
      }
    }
    double rate = (double) detected / TRIALS;
    System.out.printf("Obstacle/NavMesh wall-clip: %d/%d (%.2f%%)%n", detected, TRIALS, rate * 100.0);
    assertTrue(detected == TRIALS, "导航网格与障碍物穿墙检出率必须为 100%，实测: " + detected + "/" + TRIALS);
  }

  private static void testBenignFalsePositiveRate(NavigationMesh mesh, List<Box> boxes) {
    int falsePositives = 0;
    for (int t = 0; t < TRIALS; t++) {
      List<L117TrajectorySample_PR1502> samples = generateBenignSprintDashReboundTrajectory(new Random(50_000L + t));
      L117ForensicReport report = L117KinematicOutlierAnalyzer.analyze(samples, mesh, boxes);
      if (report.hasAnomalies()) {
        falsePositives++;
        if (falsePositives <= 3) {
          System.out.println("  FP sample #" + t + ": " + report.anomalies());
        }
      }
    }
    double fpr = (double) falsePositives / TRIALS;
    System.out.printf("Benign (sprint + consecutive dashes + lag rebound): %d/%d FP (%.2f%%)%n",
        falsePositives, TRIALS, fpr * 100.0);
    assertTrue(fpr <= 0.005, "正常疾跑+连续冲刺+瞬卡回弹误报率必须 <= 0.5%，实测: " + (fpr * 100.0) + "%");
  }

  private static void testTenThousandPointPerformance(NavigationMesh mesh, List<Box> boxes) {
    List<L117TrajectorySample_PR1502> trajectory = generateTenThousandPointTrajectory(new Random(60_000L));
    L117ForensicConfig config = L117ForensicConfig.defaults();
    for (int w = 0; w < 15; w++) {
      L117KinematicOutlierAnalyzer.analyze(trajectory, config, mesh, boxes);
    }
    double[] timesMs = new double[21];
    for (int r = 0; r < timesMs.length; r++) {
      long t0 = System.nanoTime();
      L117ForensicReport report = L117KinematicOutlierAnalyzer.analyze(trajectory, config, mesh, boxes);
      long t1 = System.nanoTime();
      assertTrue(report.totalSamples() == 10_000, "万点轨迹样本数必须为 10000");
      timesMs[r] = (t1 - t0) / 1_000_000.0;
    }
    Arrays.sort(timesMs);
    double medianMs = timesMs[timesMs.length / 2];
    System.out.printf("10,000-point trajectory median analysis time: %.3f ms%n", medianMs);
    assertTrue(medianMs <= 20.0, "10,000 点轨迹中位耗时必须 <= 20 ms，实测: " + medianMs + " ms");
  }

  private static NavigationMesh buildArenaNavMesh() {
    List<Point2> outside = List.of(
        new Point2(0.0, 0.0),
        new Point2(20_000.0, 0.0),
        new Point2(20_000.0, 20_000.0),
        new Point2(0.0, 20_000.0));
    List<Point2> centerPillarHole = List.of(
        new Point2(4_000.0, 4_000.0),
        new Point2(4_000.0, 4_400.0),
        new Point2(4_400.0, 4_400.0),
        new Point2(4_400.0, 4_000.0));
    return ConstrainedDelaunay.build(outside, List.of(centerPillarHole), List.of());
  }

  private static List<Box> buildArenaObstacles() {
    List<Box> boxes = new ArrayList<>(24);
    boxes.add(new Box(1, new Vec(8_000.0, -5.0, 7_500.0), new Vec(8_200.0, 100.0, 8_500.0)));
    for (int i = 1; i < 24; i++) {
      double ox = 10_000.0 + (i % 6) * 800.0;
      double oz = 10_000.0 + (i / 6) * 800.0;
      boxes.add(new Box(i + 1, new Vec(ox, -5.0, oz), new Vec(ox + 150.0, 100.0, oz + 150.0)));
    }
    return List.copyOf(boxes);
  }

  private static List<L117TrajectorySample_PR1502> generateMicroSpeedTrajectory(Random rng, double mult) {
    int totalTicks = 560; // 28s at 20Hz: 5s normal + 18s micro-speed + 5s normal
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(totalTicks);
    double x = 500.0;
    double z = 500.0;
    long serverPrev = 1_000L;
    int stallRemaining = 0;
    for (int i = 0; i < totalTicks; i++) {
      long tsClient = 1_000L + i * TICK_MS;
      double speedMult = (i >= 100 && i < 460) ? mult : 0.98;
      x += BASE_SPEED_CAP * speedMult * (TICK_MS * 0.001);
      long tsServer = simulateNetworkArrival(rng, tsClient, serverPrev, stallRemaining);
      if (stallRemaining > 0) {
        stallRemaining--;
      } else if (rng.nextDouble() < LOSS_RATE) {
        stallRemaining = 2 + rng.nextInt(3);
      }
      serverPrev = tsServer;
      int rtt = (int) Math.max(40, Math.round(BASE_RTT_MS + rng.nextGaussian() * 25.0));
      out.add(new L117TrajectorySample_PR1502(tsServer, tsClient, x, 0.0, z, BASE_SPEED_CAP, 0, rtt));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> generateTeleportTrajectory(Random rng, boolean duringDash) {
    int totalTicks = 120;
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(totalTicks);
    double x = 500.0;
    double z = 1_000.0;
    long serverPrev = 1_000L;
    int teleportTick = 40 + rng.nextInt(40);
    for (int i = 0; i < totalTicks; i++) {
      long tsClient = 1_000L + i * TICK_MS;
      int dashId = (duringDash && i >= teleportTick - 2 && i <= teleportTick + 2) ? 101 : 0;
      double step = BASE_SPEED_CAP * (TICK_MS * 0.001);
      if (i == teleportTick) {
        double skillCap = dashId != 0 ? BASE_SPEED_CAP * 2.6 : BASE_SPEED_CAP;
        step = skillCap * (TICK_MS * 0.001) * 4.5 + 150.0;
      }
      x += step;
      long tsServer = Math.max(serverPrev + 1L, tsClient + 75L + Math.round(rng.nextGaussian() * 18.0));
      serverPrev = tsServer;
      out.add(new L117TrajectorySample_PR1502(tsServer, tsClient, x, 0.0, z, BASE_SPEED_CAP, dashId, 150));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> generateNavHoleClipTrajectory(Random rng) {
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(80);
    double z = 4_050.0 + rng.nextDouble() * 300.0;
    double x = 3_800.0;
    for (int i = 0; i < 80; i++) {
      long ts = 1_000L + i * TICK_MS;
      x += 12.0; // Walks straight across centerPillarHole [4000..4400]
      out.add(new L117TrajectorySample_PR1502(ts + 75L, ts, x, 0.0, z, BASE_SPEED_CAP, 0, 150));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> generateBoxWallClipTrajectory(Random rng) {
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(80);
    double z = 7_600.0 + rng.nextDouble() * 800.0;
    double x = 7_850.0;
    for (int i = 0; i < 80; i++) {
      long ts = 1_000L + i * TICK_MS;
      x += 10.0; // Walks straight through Box 1 [8000..8200]
      out.add(new L117TrajectorySample_PR1502(ts + 75L, ts, x, 0.0, z, BASE_SPEED_CAP, 0, 150));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> generateBenignSprintDashReboundTrajectory(Random rng) {
    int totalTicks = 600; // 30s at 20Hz inside safe lane z=2000 (clear of hole & boxes)
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(totalTicks);
    double x = 500.0;
    double z = 2_000.0;
    double dir = 1.0;
    long serverPrev = 1_000L;
    int stallRemaining = 0;
    int reboundTick = 220 + rng.nextInt(150);
    for (int i = 0; i < totalTicks; i++) {
      long tsClient = 1_000L + i * TICK_MS;
      if (x > 18_000.0) {
        dir = -1.0;
      } else if (x < 500.0) {
        dir = 1.0;
      }
      boolean isDash = (i % 100 >= 20 && i % 100 < 25) || (i % 100 >= 28 && i % 100 < 33);
      int dashId = isDash ? 202 : 0;
      double speed = isDash ? BASE_SPEED_CAP * 2.2 : BASE_SPEED_CAP;
      double nextX = x + dir * speed * (TICK_MS * 0.001);
      double emitX = nextX;
      if (i == reboundTick) {
        emitX = nextX + dir * 260.0; // Lag spike misprediction, snaps back on next frame
      } else {
        x = nextX;
      }
      long tsServer = simulateNetworkArrival(rng, tsClient, serverPrev, stallRemaining);
      if (stallRemaining > 0) {
        stallRemaining--;
      } else if (rng.nextDouble() < LOSS_RATE) {
        stallRemaining = 2 + rng.nextInt(3);
      }
      serverPrev = tsServer;
      int rtt = (int) Math.max(40, Math.round(BASE_RTT_MS + rng.nextGaussian() * 25.0));
      out.add(new L117TrajectorySample_PR1502(tsServer, tsClient, emitX, 0.0, z, BASE_SPEED_CAP, dashId, rtt));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> generateTenThousandPointTrajectory(Random rng) {
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(10_000);
    double x = 500.0;
    double z = 1_500.0;
    double dir = 1.0;
    long serverPrev = 1_000L;
    for (int i = 0; i < 10_000; i++) {
      long tsClient = 1_000L + i * TICK_MS;
      if (x > 18_000.0) {
        dir = -1.0;
      } else if (x < 500.0) {
        dir = 1.0;
      }
      x += dir * BASE_SPEED_CAP * (TICK_MS * 0.001);
      long tsServer = Math.max(serverPrev + 1L, tsClient + 75L + Math.round(rng.nextGaussian() * 15.0));
      serverPrev = tsServer;
      out.add(new L117TrajectorySample_PR1502(tsServer, tsClient, x, 0.0, z, BASE_SPEED_CAP, 0, 150));
    }
    return out;
  }

  private static long simulateNetworkArrival(
      Random rng, long tsClient, long serverPrev, int stallRemaining) {
    if (stallRemaining > 0) {
      return serverPrev + 1L + rng.nextInt(3);
    }
    long jitter = Math.round(rng.nextGaussian() * 25.0);
    long candidate = tsClient + Math.round(BASE_RTT_MS * 0.5) + jitter;
    return Math.max(serverPrev + 1L, candidate);
  }

  private static void expectIllegal(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException: " + label);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }
}
