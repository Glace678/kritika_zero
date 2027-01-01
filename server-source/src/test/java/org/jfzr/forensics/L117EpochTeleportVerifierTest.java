// 【模块职责】离线回归验证 L117EpochTeleportVerifier 的断层抗误报、三维瞬移检出、合法垂直动作保护与万点性能。
// 【上游入口与下游输出】独立回归入口 main()，以固定随机种子执行蒙特卡洛与边界断言，零外部依赖。
// 【线程模型与不变量】纯内存只读测试；全部随机轨迹由固定种子生成，确保多次运行逐字段一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿放宽 0%/0.5% 误报率、100% 检出率与 <=5ms 性能验收门槛。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.jfzr.forensics.L117EpochTeleportVerifier.EpochBoundary;
import org.jfzr.forensics.L117EpochTeleportVerifier.TeleportDetail;
import org.jfzr.forensics.L117EpochTeleportVerifier.VerificationReport;
import org.jfzr.forensics.L117EpochTeleportVerifier.VerifierConfig;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;

public final class L117EpochTeleportVerifierTest {
  private static final int TRIALS = 200;
  private static final double BASE_SPEED_CAP = 600.0;
  private static final long TICK_MS = 50L;
  private static final double BASE_RTT_MS = 150.0;
  private static final double LOSS_RATE = 0.05;

  public static void main(String[] args) {
    testConfigAndInputValidation();
    testDeterminismAndEdgeCases();
    testPacketLossGapAntiFalsePositive(600L, 40);
    testPacketLossGapAntiFalsePositive(1_000L, 40);
    testPacketLossGapAntiFalsePositive(1_600L, TRIALS);
    testPacketLossGapAntiFalsePositive(2_500L, TRIALS);
    testHorizontalTeleportDetectionRate();
    testPureVerticalTeleportDetectionRate();
    testDiagonal3dTeleportDetection();
    testLegitimateVerticalMotionAndTerrainDrop();
    testBenignSprintDashReboundFalsePositiveRate();
    testTenThousandPointPerformance();

    System.out.println("PASS L117EpochTeleportVerifierTest (all acceptance gates green)");
  }

  private static void testConfigAndInputValidation() {
    expectIllegal(() -> new VerifierConfig(0L, 0.05, 0.015, 0.5, 1.0), "maxGapMs <= 0");
    expectIllegal(() -> new VerifierConfig(2_000L, 0.0, 0.015, 0.5, 1.0), "minStepDtSec <= 0");
    expectIllegal(() -> new VerifierConfig(2_000L, 2.5, 0.015, 0.5, 1.0), "minStepDtSec > maxGapMs");
    expectIllegal(() -> new VerifierConfig(2_000L, 0.05, 0.0, 0.5, 1.0), "minClientDtSec <= 0");
    expectIllegal(() -> new VerifierConfig(2_000L, 0.05, 0.015, -0.1, 1.0), "clientDtLeadToleranceSec < 0");
    expectIllegal(() -> new VerifierConfig(2_000L, 0.05, 0.015, 0.5, 0.0), "verticalSpeedMultiplier <= 0");

    VerificationReport empty = L117EpochTeleportVerifier.verify(List.of());
    assertTrue(empty.totalSamples() == 0 && empty.epochCount() == 0 && !empty.hasTeleport(), "空轨迹报告应为空");

    List<L117TrajectorySample_PR1502> single = List.of(
        new L117TrajectorySample_PR1502(1_000L, 1_000L, 0.0, 0.0, 0.0, BASE_SPEED_CAP, 0, 50));
    VerificationReport singleReport = L117EpochTeleportVerifier.verify(single);
    assertTrue(singleReport.validSamples() == 1 && singleReport.epochCount() == 1 && !singleReport.hasTeleport(),
        "单帧轨迹不应误报瞬移");
  }

  private static void testDeterminismAndEdgeCases() {
    List<L117TrajectorySample_PR1502> samples = generatePureVerticalTeleportTrajectory(new Random(70_001L), false);
    VerificationReport first = L117EpochTeleportVerifier.verify(samples);
    VerificationReport second = L117EpochTeleportVerifier.verify(samples);
    assertTrue(first.equals(second), "相同输入两次校验报告必须 equals() 相等");
    assertTrue(first.hashCode() == second.hashCode(), "相同输入两次校验报告 hashCode 必须一致");

    // Out-of-order input with vertical teleport must remain deterministic and never throw
    List<L117TrajectorySample_PR1502> outOfOrder = List.of(
        new L117TrajectorySample_PR1502(1_100L, 1_100L, 0.0, 500.0, 0.0, 450.0, 0, 50),
        new L117TrajectorySample_PR1502(1_050L, 1_050L, 0.0, 0.0, 0.0, 450.0, 0, 50),
        new L117TrajectorySample_PR1502(1_000L, 1_000L, 0.0, 0.0, 0.0, 450.0, 0, 50));
    VerificationReport oooReport = L117EpochTeleportVerifier.verify(outOfOrder);
    assertTrue(oooReport.hasTeleport(), "乱序输入中的 500u 纯垂直瞬移应被检出");
    TeleportDetail detail = oooReport.details().get(0);
    assertTrue(Math.abs(detail.ratio3d() - (500.0 / (450.0 * 0.05))) < 1e-6, "500u/450cap 垂直瞬移倍率应约为 22.22x");

    // Client timestamp spoofing (+1.8s on a 50ms server step) should still catch large teleport
    List<L117TrajectorySample_PR1502> spoofedClient = List.of(
        new L117TrajectorySample_PR1502(1_000L, 1_000L, 0.0, 0.0, 0.0, BASE_SPEED_CAP, 0, 50),
        new L117TrajectorySample_PR1502(1_050L, 2_800L, 1_200.0, 0.0, 0.0, BASE_SPEED_CAP, 0, 50));
    VerificationReport spoofReport = L117EpochTeleportVerifier.verify(spoofedClient);
    assertTrue(spoofReport.hasTeleport(), "客户端时钟伪造超前不应绕过单帧大跨度瞬移校验");
  }

  private static void testPacketLossGapAntiFalsePositive(long gapMs, int trials) {
    int falsePositives = 0;
    boolean expectSplit = gapMs > L117EpochTeleportVerifier.DEFAULT_MAX_GAP_MS;
    for (int t = 0; t < trials; t++) {
      List<L117TrajectorySample_PR1502> samples =
          generateNormalSprintWithGap(new Random(10_000L + gapMs + t), gapMs);
      VerificationReport report = L117EpochTeleportVerifier.verify(samples);
      if (report.hasTeleport()) {
        falsePositives++;
      }
      if (expectSplit) {
        assertTrue(report.epochCount() == 2, gapMs + "ms 断层应切分为 2 个 epoch，实测: " + report.epochCount());
        assertTrue(report.epochBoundaries().size() == 1, gapMs + "ms 断层应记录 1 个断层边界");
        EpochBoundary boundary = report.epochBoundaries().get(0);
        assertTrue(boundary.gapDurationMs() > L117EpochTeleportVerifier.DEFAULT_MAX_GAP_MS, "断层时长应大于 maxGapMs");
      } else {
        assertTrue(report.epochCount() == 1, gapMs + "ms 丢包应在单 epoch 内处理，实测: " + report.epochCount());
      }
    }
    double fpr = (double) falsePositives / trials;
    System.out.printf("Normal 1.0x sprint with %dms gap: %d/%d FP (%.2f%%)%n",
        gapMs, falsePositives, trials, fpr * 100.0);
    assertTrue(falsePositives == 0, gapMs + "ms 正常 1.0x 断层误报率必须为 0%，实测: " + falsePositives + "/" + trials);
  }

  private static void testHorizontalTeleportDetectionRate() {
    int detected = 0;
    for (int t = 0; t < TRIALS; t++) {
      boolean duringDash = (t & 1) == 1;
      List<L117TrajectorySample_PR1502> samples =
          generateHorizontalTeleportTrajectory(new Random(30_000L + t), duringDash);
      VerificationReport report = L117EpochTeleportVerifier.verify(samples);
      if (report.hasTeleport()) {
        AnomalySegment seg = report.anomalies().get(0);
        assertTrue(seg.type() == AnomalyType.TELEPORT_DISCONTINUITY, "异常类型必须为 TELEPORT_DISCONTINUITY");
        assertTrue(seg.reproducibleSliceIndices().size() == 2, "瞬移片段应包含可复现起止索引切片");
        detected++;
      }
    }
    System.out.printf("Horizontal teleport (>3x skill cap): %d/%d (%.2f%%)%n",
        detected, TRIALS, (double) detected * 100.0 / TRIALS);
    assertTrue(detected == TRIALS, "水平单帧 >3x 瞬移检出率必须为 100%，实测: " + detected + "/" + TRIALS);
  }

  private static void testPureVerticalTeleportDetectionRate() {
    int detected = 0;
    for (int t = 0; t < TRIALS; t++) {
      boolean duringDash = (t & 1) == 1;
      List<L117TrajectorySample_PR1502> samples =
          generatePureVerticalTeleportTrajectory(new Random(40_000L + t), duringDash);
      VerificationReport report = L117EpochTeleportVerifier.verify(samples);
      if (report.hasTeleport()) {
        AnomalySegment seg = report.anomalies().get(0);
        TeleportDetail detail = report.details().get(0);
        assertTrue(seg.type() == AnomalyType.TELEPORT_DISCONTINUITY, "纯垂直瞬移必须触发 TELEPORT_DISCONTINUITY");
        assertTrue(detail.planarDistance() < 1e-9, "纯 Y 轴瞬移水平位移应为 0");
        assertTrue(detail.verticalDistance() > 0.0 && detail.ratio3d() > 3.0, "应记录三维位移倍率 > 3.0");
        assertTrue(seg.reproducibleSliceIndices().size() == 2, "纯垂直瞬移应输出可复现索引切片");
        detected++;
      }
    }
    System.out.printf("Pure vertical Y-axis teleport (>3x skill cap): %d/%d (%.2f%%)%n",
        detected, TRIALS, (double) detected * 100.0 / TRIALS);
    assertTrue(detected == TRIALS, "纯垂直 Y 轴瞬移检出率必须为 100%，实测: " + detected + "/" + TRIALS);
  }

  private static void testDiagonal3dTeleportDetection() {
    // Horizontal ~2.4x (72u) and vertical ~2.4x (72u) -> combined 3D ~3.39x (101.8u);
    // scale to 150u 3D (dx=106, dy=106) so dist3d >= 120 and ratio3d = 5.0x > 3.0x
    List<L117TrajectorySample_PR1502> samples = List.of(
        new L117TrajectorySample_PR1502(1_000L, 1_000L, 100.0, 0.0, 100.0, BASE_SPEED_CAP, 0, 60),
        new L117TrajectorySample_PR1502(1_050L, 1_050L, 206.0, 106.0, 100.0, BASE_SPEED_CAP, 0, 60));
    VerificationReport report = L117EpochTeleportVerifier.verify(samples);
    assertTrue(report.hasTeleport(), "斜向三维超限瞬移应被检出");
    TeleportDetail detail = report.details().get(0);
    assertTrue(detail.distance3d() > 149.0 && detail.ratio3d() > 4.9, "三维位移与倍率应准确记录");
  }

  private static void testLegitimateVerticalMotionAndTerrainDrop() {
    // Simulate normal jump arc, gravity fall (up to 1.8x base speed), and dash-assisted high jump
    List<L117TrajectorySample_PR1502> samples = new ArrayList<>(120);
    double x = 500.0;
    double y = 0.0;
    long ts = 1_000L;
    for (int i = 0; i < 120; i++) {
      ts += TICK_MS;
      x += BASE_SPEED_CAP * 0.6 * (TICK_MS * 0.001);
      int dashId = 0;
      if (i >= 20 && i < 30) {
        y += BASE_SPEED_CAP * 0.9 * (TICK_MS * 0.001); // Normal jump ascent
      } else if (i >= 30 && i < 45) {
        y = Math.max(0.0, y - BASE_SPEED_CAP * 1.6 * (TICK_MS * 0.001)); // Steep terrain fall
      } else if (i >= 70 && i < 75) {
        dashId = 303; // Air dash / leap skill
        y += BASE_SPEED_CAP * 2.0 * (TICK_MS * 0.001);
      } else if (i >= 75 && i < 95) {
        y = Math.max(0.0, y - BASE_SPEED_CAP * 1.8 * (TICK_MS * 0.001)); // Landing descent
      }
      samples.add(new L117TrajectorySample_PR1502(ts + 70L, ts, x, y, 500.0, BASE_SPEED_CAP, dashId, 140));
    }
    VerificationReport report = L117EpochTeleportVerifier.verify(samples);
    assertTrue(!report.hasTeleport(), "合法跳跃、高低落差下落与技能跃迁不应触发瞬移误报");
  }

  private static void testBenignSprintDashReboundFalsePositiveRate() {
    int falsePositives = 0;
    for (int t = 0; t < TRIALS; t++) {
      List<L117TrajectorySample_PR1502> samples =
          generateBenignSprintDashReboundTrajectory(new Random(50_000L + t));
      VerificationReport report = L117EpochTeleportVerifier.verify(samples);
      if (report.hasTeleport()) {
        falsePositives++;
      }
    }
    double fpr = (double) falsePositives / TRIALS;
    System.out.printf("Benign (sprint + consecutive dashes + lag rebound): %d/%d FP (%.2f%%)%n",
        falsePositives, TRIALS, fpr * 100.0);
    assertTrue(fpr <= 0.005, "正常疾跑+连续冲刺+瞬卡回弹误报率必须 <= 0.5%，实测: " + (fpr * 100.0) + "%");
  }

  private static void testTenThousandPointPerformance() {
    List<L117TrajectorySample_PR1502> trajectory = generateTenThousandPointTrajectory(new Random(60_000L));
    L117ForensicConfig forensicConfig = L117ForensicConfig.defaults();
    VerifierConfig verifierConfig = VerifierConfig.defaults();
    for (int w = 0; w < 15; w++) {
      L117EpochTeleportVerifier.verify(trajectory, forensicConfig, verifierConfig);
    }
    double[] timesMs = new double[21];
    for (int r = 0; r < timesMs.length; r++) {
      long t0 = System.nanoTime();
      VerificationReport report =
          L117EpochTeleportVerifier.verify(trajectory, forensicConfig, verifierConfig);
      long t1 = System.nanoTime();
      assertTrue(report.totalSamples() == 10_000 && !report.hasTeleport(), "万点正常轨迹不应误报");
      timesMs[r] = (t1 - t0) / 1_000_000.0;
    }
    Arrays.sort(timesMs);
    double medianMs = timesMs[timesMs.length / 2];
    System.out.printf("10,000-point trajectory median teleport verification time: %.3f ms%n", medianMs);
    assertTrue(medianMs <= 5.0, "10,000 点轨迹中位执行耗时必须 <= 5 ms，实测: " + medianMs + " ms");
  }

  private static List<L117TrajectorySample_PR1502> generateNormalSprintWithGap(Random rng, long gapMs) {
    int totalTicks = 120;
    int gapStartTick = 40 + rng.nextInt(30);
    int droppedTicks = (int) Math.max(1L, Math.round((double) gapMs / TICK_MS)) - 1;
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(totalTicks);
    double x = 500.0;
    double z = 1_000.0;
    long serverPrev = 1_000L;
    for (int i = 0; i < totalTicks; i++) {
      long tsClient = 1_000L + i * TICK_MS;
      x += BASE_SPEED_CAP * (TICK_MS * 0.001);
      if (i > gapStartTick && i <= gapStartTick + droppedTicks) {
        continue;
      }
      long jitter = Math.round(rng.nextGaussian() * 15.0);
      long tsServer = Math.max(serverPrev + 1L, tsClient + 75L + jitter);
      if (i == gapStartTick + droppedTicks + 1 && gapMs > L117EpochTeleportVerifier.DEFAULT_MAX_GAP_MS) {
        tsServer = Math.max(tsServer, serverPrev + gapMs);
      }
      serverPrev = tsServer;
      out.add(new L117TrajectorySample_PR1502(tsServer, tsClient, x, 0.0, z, BASE_SPEED_CAP, 0, 150));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> generateHorizontalTeleportTrajectory(
      Random rng, boolean duringDash) {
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

  private static List<L117TrajectorySample_PR1502> generatePureVerticalTeleportTrajectory(
      Random rng, boolean duringDash) {
    int totalTicks = 100;
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(totalTicks);
    double x = 500.0;
    double y = 0.0;
    double z = 1_000.0;
    long serverPrev = 1_000L;
    int teleportTick = 30 + rng.nextInt(40);
    double direction = rng.nextBoolean() ? 1.0 : -1.0;
    for (int i = 0; i < totalTicks; i++) {
      long tsClient = 1_000L + i * TICK_MS;
      int dashId = (duringDash && i >= teleportTick - 2 && i <= teleportTick + 2) ? 105 : 0;
      if (i == teleportTick) {
        double skillCap = dashId != 0 ? BASE_SPEED_CAP * 2.6 : BASE_SPEED_CAP;
        double verticalJump = Math.max(500.0, skillCap * (TICK_MS * 0.001) * 4.0 + 150.0);
        y += direction * verticalJump;
      } else {
        x += BASE_SPEED_CAP * 0.8 * (TICK_MS * 0.001);
      }
      long tsServer = Math.max(serverPrev + 1L, tsClient + 75L + Math.round(rng.nextGaussian() * 15.0));
      serverPrev = tsServer;
      out.add(new L117TrajectorySample_PR1502(tsServer, tsClient, x, y, z, BASE_SPEED_CAP, dashId, 150));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> generateBenignSprintDashReboundTrajectory(Random rng) {
    int totalTicks = 600;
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
        emitX = nextX + dir * 260.0;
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
