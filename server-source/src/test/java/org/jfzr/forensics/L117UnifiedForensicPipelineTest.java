// 【模块职责】端到端验证 L117UnifiedForensicPipeline 双契约重载、局部/全段变速、断层抗误报、穿障瞬移与万点性能门槛。
// 【上游入口与下游输出】独立 Java 21 回归测试入口 main()，以固定随机种子生成蒙特卡洛轨迹并断言全部验收指标。
// 【线程模型与不变量】纯内存单线程离线测试，不触碰数据库、网络或存量在线状态；所有断言满足 98%/100%/0.5%/20ms 硬指标。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿弱化随机种子或验收门槛；调整门面编排后须全绿通过本测试。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.Point2;

public final class L117UnifiedForensicPipelineTest {
  private static final int TRIALS = 200;
  private static final double BASE_SPEED_CAP = 600.0;
  private static final long TICK_MS = 50L;
  private static final double BASE_RTT_MS = 150.0;
  private static final double LOSS_RATE = 0.05;

  public static void main(String[] args) {
    NavigationMesh arenaMesh = buildArenaNavMesh();
    List<Box> arenaBoxes = buildArenaObstacles();

    testDualContractOverloadsAndDeterminism(arenaMesh, arenaBoxes);
    testGlobalSpeedhackDetectionRate();
    testLocal20sSpeedhackDetectionRate();
    testBenignDashReboundAndGapsFalsePositiveRate(arenaMesh, arenaBoxes);
    testTeleportDetectionRate();
    testWallPenetrationDetectionRate(arenaMesh, arenaBoxes);
    testTenThousandPointPerformance(arenaMesh, arenaBoxes);

    System.out.println("PASS L117UnifiedForensicPipelineTest (all acceptance gates green)");
  }

  private static void testDualContractOverloadsAndDeterminism(
      NavigationMesh mesh, List<Box> boxes) {
    L117ForensicReport emptyCanonical =
        L117UnifiedForensicPipeline.analyze(List.<L117TrajectorySample>of(), mesh, boxes);
    L117ForensicReport emptyPr1502 =
        L117UnifiedForensicPipeline.analyze(List.<L117TrajectorySample_PR1502>of(), mesh, boxes);
    assertTrue(emptyCanonical.equals(emptyPr1502), "空轨迹双契约报告必须一致");
    assertTrue(!emptyCanonical.hasAnomalies(), "空轨迹不应包含异常");

    List<L117TrajectorySample> canonical = generateSpeedhackTrajectory(new Random(70_001L), 1.15, true);
    List<L117TrajectorySample_PR1502> pr1502 = toPr1502(canonical);
    List<L117TrajectorySample> unmodCanonical = Collections.unmodifiableList(new ArrayList<>(canonical));
    List<L117TrajectorySample_PR1502> unmodPr1502 = Collections.unmodifiableList(new ArrayList<>(pr1502));

    L117ForensicReport first = L117UnifiedForensicPipeline.analyze(unmodCanonical, mesh, boxes);
    L117ForensicReport second = L117UnifiedForensicPipeline.analyze(unmodCanonical, mesh, boxes);
    L117ForensicReport fromPr1502 = L117UnifiedForensicPipeline.analyze(unmodPr1502, mesh, boxes);

    assertTrue(first.equals(second), "相同输入双次调用 equals() 必须为 true");
    assertTrue(first.hashCode() == second.hashCode(), "相同输入双次调用 hashCode() 必须一致");
    assertTrue(first.equals(fromPr1502), "双契约重载输入等价轨迹应输出逐字段一致报告");
    assertTrue(first.hasAnomaly(AnomalyType.CLOCK_DRIFT_ACCELERATION), "应检出时钟漂移");
    assertTrue(first.hasAnomaly(AnomalyType.MICRO_SPEED_HACK), "应检出微加速");
    System.out.println("[OK] Dual-contract overload parity & determinism passed");
  }

  private static void testGlobalSpeedhackDetectionRate() {
    int clockDetected = 0;
    int speedDetected = 0;
    for (int t = 0; t < TRIALS; t++) {
      List<L117TrajectorySample> samples = generateSpeedhackTrajectory(new Random(80_000L + t), 1.15, false);
      L117ForensicReport report = L117UnifiedForensicPipeline.analyze(samples, null, List.of());
      if (report.hasAnomaly(AnomalyType.CLOCK_DRIFT_ACCELERATION)) {
        clockDetected++;
      }
      if (report.hasAnomaly(AnomalyType.MICRO_SPEED_HACK)) {
        speedDetected++;
      }
    }
    double clockRate = (double) clockDetected / TRIALS;
    double speedRate = (double) speedDetected / TRIALS;
    System.out.printf(
        "Global +15%% speedhack: clock=%d/%d (%.2f%%), microSpeed=%d/%d (%.2f%%)%n",
        clockDetected, TRIALS, clockRate * 100.0, speedDetected, TRIALS, speedRate * 100.0);
    assertTrue(clockRate >= 0.98, "全段 +15% 时钟漂移检出率必须 >= 98%，实测: " + clockRate);
    assertTrue(speedRate >= 0.98, "全段 +15% 序贯微加速检出率必须 >= 98%，实测: " + speedRate);
  }

  private static void testLocal20sSpeedhackDetectionRate() {
    int clockDetected = 0;
    int speedDetected = 0;
    for (int t = 0; t < TRIALS; t++) {
      List<L117TrajectorySample> samples = generateSpeedhackTrajectory(new Random(90_000L + t), 1.15, true);
      L117ForensicReport report = L117UnifiedForensicPipeline.analyze(samples, null, List.of());
      if (report.hasAnomaly(AnomalyType.CLOCK_DRIFT_ACCELERATION)) {
        clockDetected++;
      }
      if (report.hasAnomaly(AnomalyType.MICRO_SPEED_HACK)) {
        speedDetected++;
      }
    }
    double clockRate = (double) clockDetected / TRIALS;
    double speedRate = (double) speedDetected / TRIALS;
    System.out.printf(
        "Local 20s +15%% speedhack (60s trace): clock=%d/%d (%.2f%%), microSpeed=%d/%d (%.2f%%)%n",
        clockDetected, TRIALS, clockRate * 100.0, speedDetected, TRIALS, speedRate * 100.0);
    assertTrue(clockRate >= 0.98, "局部 20s +15% 滑窗时钟检出率必须 >= 98%，实测: " + clockRate);
    assertTrue(speedRate >= 0.98, "局部 20s +15% 序贯微加速检出率必须 >= 98%，实测: " + speedRate);
  }

  private static void testBenignDashReboundAndGapsFalsePositiveRate(
      NavigationMesh mesh, List<Box> boxes) {
    int falsePositives = 0;
    for (int t = 0; t < TRIALS; t++) {
      List<L117TrajectorySample> samples =
          generateBenignSprintDashReboundWithGaps(new Random(100_000L + t));
      L117ForensicReport report = L117UnifiedForensicPipeline.analyze(samples, mesh, boxes);
      if (report.hasAnomalies()) {
        falsePositives++;
        if (falsePositives <= 3) {
          System.out.println("  FP trial #" + t + ": " + report.anomalies());
        }
      }
    }
    double fpr = (double) falsePositives / TRIALS;
    System.out.printf(
        "Benign (sprint + dashes + rebound + 1.6s/2.5s gaps): %d/%d FP (%.2f%%)%n",
        falsePositives, TRIALS, fpr * 100.0);
    assertTrue(fpr <= 0.005, "正常冲刺+回弹+1.6s/2.5s断层误报率必须 <= 0.5%，实测: " + (fpr * 100.0) + "%");
  }

  private static void testTeleportDetectionRate() {
    int detected = 0;
    for (int t = 0; t < TRIALS; t++) {
      boolean duringDash = (t & 1) == 1;
      List<L117TrajectorySample_PR1502> samples =
          generateTeleportTrajectory(new Random(110_000L + t), duringDash);
      L117ForensicReport report = L117UnifiedForensicPipeline.analyze(samples, null, List.of());
      if (report.hasAnomaly(AnomalyType.TELEPORT_DISCONTINUITY)) {
        detected++;
      }
    }
    System.out.printf("Teleport (>3x skill cap): %d/%d (%.2f%%)%n", detected, TRIALS, detected * 100.0 / TRIALS);
    assertTrue(detected == TRIALS, "瞬移检出率必须为 100%，实测: " + detected + "/" + TRIALS);
  }

  private static void testWallPenetrationDetectionRate(NavigationMesh mesh, List<Box> boxes) {
    int detected = 0;
    for (int t = 0; t < TRIALS; t++) {
      List<L117TrajectorySample> samples =
          t < TRIALS / 2
              ? generateNavHoleClipTrajectory(new Random(120_000L + t))
              : generateBoxWallClipTrajectory(new Random(120_000L + t));
      L117ForensicReport report = L117UnifiedForensicPipeline.analyze(samples, mesh, boxes);
      if (report.hasAnomaly(AnomalyType.OBSTACLE_PENETRATION) && report.maxPenetrationDistance() > 0.5) {
        detected++;
      }
    }
    System.out.printf("Obstacle/NavMesh wall-clip: %d/%d (%.2f%%)%n", detected, TRIALS, detected * 100.0 / TRIALS);
    assertTrue(detected == TRIALS, "穿障/穿墙检出率必须为 100%，实测: " + detected + "/" + TRIALS);
  }

  private static void testTenThousandPointPerformance(NavigationMesh mesh, List<Box> boxes) {
    List<L117TrajectorySample> trajectory = generateTenThousandPointTrajectory(new Random(130_000L));
    L117ForensicConfig config = L117ForensicConfig.defaults();
    for (int w = 0; w < 15; w++) {
      L117UnifiedForensicPipeline.analyze(trajectory, config, mesh, boxes);
    }
    double[] timesMs = new double[21];
    for (int r = 0; r < timesMs.length; r++) {
      long t0 = System.nanoTime();
      L117ForensicReport report = L117UnifiedForensicPipeline.analyze(trajectory, config, mesh, boxes);
      long t1 = System.nanoTime();
      assertTrue(report.totalSamples() == 10_000, "万点轨迹样本数必须为 10000");
      timesMs[r] = (t1 - t0) / 1_000_000.0;
    }
    Arrays.sort(timesMs);
    double medianMs = timesMs[timesMs.length / 2];
    System.out.printf("10,000-point unified pipeline median time: %.3f ms%n", medianMs);
    assertTrue(medianMs <= 20.0, "10,000 点中位耗时必须 <= 20 ms，实测: " + medianMs + " ms");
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

  private static List<L117TrajectorySample> generateSpeedhackTrajectory(
      Random rng, double mult, boolean local20sOnly) {
    int totalTicks = local20sOnly ? 1_200 : 500;
    List<L117TrajectorySample> out = new ArrayList<>(totalTicks);
    double x = 500.0;
    double clientClock = 10_000.0;
    long serverPrev = 10_000L;
    int stallRemaining = 0;
    for (int i = 0; i < totalTicks; i++) {
      boolean active = !local20sOnly || (i >= 400 && i < 800);
      double stepMult = active ? mult : 0.99;
      double clockMult = active ? mult : 1.00;
      if (i > 0) {
        x += BASE_SPEED_CAP * stepMult * (TICK_MS * 0.001);
        clientClock += TICK_MS * clockMult;
      }
      long idealServer = 10_000L + i * TICK_MS;
      long tsServer = simulateNetworkArrival(rng, idealServer, serverPrev, stallRemaining);
      stallRemaining = advanceStall(rng, stallRemaining);
      serverPrev = tsServer;
      double rtt = Math.max(40.0, Math.round(BASE_RTT_MS + rng.nextGaussian() * 20.0));
      out.add(
          new L117TrajectorySample(
              tsServer, Math.round(clientClock), x, 0.0, 1_500.0, BASE_SPEED_CAP, 0, rtt));
    }
    return out;
  }

  private static List<L117TrajectorySample> generateBenignSprintDashReboundWithGaps(Random rng) {
    int totalTicks = 600;
    List<L117TrajectorySample> out = new ArrayList<>(totalTicks);
    double x = 500.0;
    double dir = 1.0;
    long serverPrev = 1_000L;
    long clockOffsetMs = 0L;
    int stallRemaining = 0;
    int reboundTick = 220 + rng.nextInt(120);
    for (int i = 0; i < totalTicks; i++) {
      long extraGapMs = gapForTick(i);
      if (extraGapMs > 0L) {
        stallRemaining = 0;
      }
      clockOffsetMs += extraGapMs;
      long tsClient = 1_000L + i * TICK_MS + clockOffsetMs;
      dir = bounceDirection(x, dir);
      boolean isDash = isDashTick(i);
      double speed = isDash ? BASE_SPEED_CAP * 2.2 : BASE_SPEED_CAP;
      double stepDtSec = (TICK_MS + extraGapMs) * 0.001;
      double nextX = x + dir * speed * stepDtSec;
      double emitX = i == reboundTick ? nextX + dir * 260.0 : nextX;
      if (i != reboundTick) {
        x = nextX;
      }
      long tsServer = simulateNetworkArrival(rng, tsClient, serverPrev, stallRemaining);
      stallRemaining = advanceStall(rng, stallRemaining);
      serverPrev = tsServer;
      double rtt = Math.max(40.0, Math.round(BASE_RTT_MS + rng.nextGaussian() * 20.0));
      out.add(
          new L117TrajectorySample(
              tsServer, tsClient, emitX, 0.0, 2_000.0, BASE_SPEED_CAP, isDash ? 202 : 0, rtt));
    }
    return out;
  }

  private static long gapForTick(int tick) {
    if (tick == 150) {
      return 1_600L;
    }
    if (tick == 420) {
      return 2_500L;
    }
    return 0L;
  }

  private static boolean isDashTick(int tick) {
    int phase = tick % 100;
    return (phase >= 20 && phase < 25) || (phase >= 28 && phase < 33);
  }

  private static double bounceDirection(double x, double currentDir) {
    if (x > 16_000.0) {
      return -1.0;
    }
    if (x < 1_000.0) {
      return 1.0;
    }
    return currentDir;
  }

  private static List<L117TrajectorySample_PR1502> generateTeleportTrajectory(
      Random rng, boolean duringDash) {
    int totalTicks = 120;
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(totalTicks);
    double x = 500.0;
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
      out.add(new L117TrajectorySample_PR1502(tsServer, tsClient, x, 0.0, 1_000.0, BASE_SPEED_CAP, dashId, 150));
    }
    return out;
  }

  private static List<L117TrajectorySample> generateNavHoleClipTrajectory(Random rng) {
    List<L117TrajectorySample> out = new ArrayList<>(80);
    double z = 4_050.0 + rng.nextDouble() * 300.0;
    double x = 3_800.0;
    for (int i = 0; i < 80; i++) {
      long ts = 1_000L + i * TICK_MS;
      x += 12.0;
      out.add(new L117TrajectorySample(ts + 75L, ts, x, 0.0, z, BASE_SPEED_CAP, 0, 150.0));
    }
    return out;
  }

  private static List<L117TrajectorySample> generateBoxWallClipTrajectory(Random rng) {
    List<L117TrajectorySample> out = new ArrayList<>(80);
    double z = 7_600.0 + rng.nextDouble() * 800.0;
    double x = 7_850.0;
    for (int i = 0; i < 80; i++) {
      long ts = 1_000L + i * TICK_MS;
      x += 10.0;
      out.add(new L117TrajectorySample(ts + 75L, ts, x, 0.0, z, BASE_SPEED_CAP, 0, 150.0));
    }
    return out;
  }

  private static List<L117TrajectorySample> generateTenThousandPointTrajectory(Random rng) {
    List<L117TrajectorySample> out = new ArrayList<>(10_000);
    double x = 500.0;
    double dir = 1.0;
    long serverPrev = 1_000L;
    for (int i = 0; i < 10_000; i++) {
      long tsClient = 1_000L + i * TICK_MS;
      dir = bounceDirection(x, dir);
      x += dir * BASE_SPEED_CAP * (TICK_MS * 0.001);
      long tsServer = Math.max(serverPrev + 1L, tsClient + 75L + Math.round(rng.nextGaussian() * 15.0));
      serverPrev = tsServer;
      out.add(new L117TrajectorySample(tsServer, tsClient, x, 0.0, 1_500.0, BASE_SPEED_CAP, 0, 150.0));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> toPr1502(List<L117TrajectorySample> samples) {
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(samples.size());
    for (L117TrajectorySample s : samples) {
      out.add(
          new L117TrajectorySample_PR1502(
              s.tsServerMs(),
              s.tsClientMs(),
              s.x(),
              s.y(),
              s.z(),
              s.moveSpeedCap(),
              s.dashSkillId(),
              (int) Math.round(s.pingRttMs())));
    }
    return out;
  }

  private static long simulateNetworkArrival(
      Random rng, long tsIdeal, long serverPrev, int stallRemaining) {
    if (stallRemaining > 0) {
      return serverPrev + 1L + rng.nextInt(3);
    }
    long jitter = Math.round(rng.nextGaussian() * 20.0);
    long candidate = tsIdeal + Math.round(BASE_RTT_MS * 0.5) + jitter;
    return Math.max(serverPrev + 1L, candidate);
  }

  private static int advanceStall(Random rng, int stallRemaining) {
    if (stallRemaining > 0) {
      return stallRemaining - 1;
    }
    return rng.nextDouble() < LOSS_RATE ? 2 + rng.nextInt(3) : 0;
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }
}
