// 【模块职责】验证 L117SequentialSpeedDetector 的万点断层切分、+15% 微加速检出率、合法冲刺误报率、单帧越界与边界场景。
// 【上游入口与下游输出】直接构造含 150ms RTT、5% 丢包、TCP 积压回包与技能窗口的合成轨迹，断言检测报告各项硬指标。
// 【线程模型与不变量】单线程确定性随机种子蒙特卡洛回归；所有断言均以原版 450 u/s 移速上限为基准，不修改任何存量文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在需求指标变更时调整阈值，不得为了掩盖算法退化放宽检出率、误报率或耗时断言。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.jfzr.forensics.L117SequentialSpeedDetector.AnomalySegment;
import org.jfzr.forensics.L117SequentialSpeedDetector.DetectionReport;
import org.jfzr.forensics.L117SequentialSpeedDetector.TrajectorySample;

public final class L117KinematicOutlierAnalyzerTest_PR1495 {
  private static final double MOVE_SPEED_CAP = 450.0;
  private static final int TRIALS = 200;
  private static final long TICK_MS = 50L;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  public static void main(String[] args) {
    L117SequentialSpeedDetector detector = new L117SequentialSpeedDetector();
    testLongTrajectoryWithGapsAndLatency(detector);
    testStealthMicroSpeedupDetection200Trials(detector);
    testNormalSprintDashAndReboundFalsePositiveRate200Trials(detector);
    testSkillTeleportExploitGuard(detector);
    testBoundaryAndEdgeCases(detector);
    System.out.println("PASS L117KinematicOutlierAnalyzerTest_PR1495: 所有验收项与边界断言全部通过");
  }

  private static void testLongTrajectoryWithGapsAndLatency(L117SequentialSpeedDetector detector) {
    int totalPoints = 10_500;
    List<TrajectorySample> samples = new ArrayList<>(totalPoints);
    long serverTimeMs = 1_000L;
    double x = 0.0;
    int gapCount = 0;

    for (int i = 0; i < totalPoints; i++) {
      if (i > 0 && (i == 2_000 || i == 4_500 || i == 7_000 || i == 9_000)) {
        serverTimeMs += 2_500L;
        gapCount++;
      } else if (i > 0) {
        serverTimeMs += TICK_MS;
      }
      boolean inHack = (i >= 5_000 && i < 5_400);
      double speed = inHack ? MOVE_SPEED_CAP * 1.15 : MOVE_SPEED_CAP;
      if (i > 0 && !(i == 2_000 || i == 4_500 || i == 7_000 || i == 9_000)) {
        x += speed * (TICK_MS * 1e-3);
      }
      samples.add(TrajectorySample.of2d(serverTimeMs, x, 0.0, MOVE_SPEED_CAP, 0));
    }

    // JIT 预热后测量单次 10,500 点分析耗时
    DetectionReport report = null;
    for (int w = 0; w < 20; w++) {
      report = detector.analyze(samples);
    }
    long startNanos = System.nanoTime();
    int benchmarkRuns = 20;
    for (int r = 0; r < benchmarkRuns; r++) {
      report = detector.analyze(samples);
    }
    double avgMs = (System.nanoTime() - startNanos) / 1e6 / benchmarkRuns;

    check(report.totalSamples() == totalPoints, "样本总数应为 " + totalPoints);
    check(report.epochCount() == gapCount + 1, "应平滑切分为 5 个 epoch，实际=" + report.epochCount());
    check(report.epochBoundaries().size() == gapCount, "断层边界记录数应为 4");
    for (var boundary : report.epochBoundaries()) {
      check(boundary.gapDurationMs() == 2_500L, "断层时长应为 2500ms，实际=" + boundary.gapDurationMs());
    }
    check(report.anomalies().size() == 1, "应精准检出 1 段微加速异常，实际=" + report.anomalies().size());
    AnomalySegment seg = report.anomalies().get(0);
    check(seg.epochIndex() == 2, "异常应落在第 2 号 epoch，实际=" + seg.epochIndex());
    check(Math.abs(seg.meanSpeedRatio() - 1.15) < 0.02, "加速倍率估计偏差过大: " + seg.meanSpeedRatio());
    check(avgMs <= 3.0, "10,500 点单次分析耗时超标: " + avgMs + " ms (> 3.0 ms)");
    System.out.printf(
        "[OK] 万点断层与性能测试: points=%d, epochs=%d, avgLatency=%.3f ms, meanRatio=%.4f%n",
        totalPoints, report.epochCount(), avgMs, seg.meanSpeedRatio());
  }

  private static void testStealthMicroSpeedupDetection200Trials(
      L117SequentialSpeedDetector detector) {
    Random rng = new Random(2026123001L);
    int detected = 0;
    double maxStartErrMs = 0.0;
    double maxEndErrMs = 0.0;
    double sumStartErrMs = 0.0;
    double sumEndErrMs = 0.0;
    double sumMeanRatio = 0.0;
    int phConfirmed = 0;

    long hackStartClientMs = 15_000L;
    long hackEndClientMs = 31_000L; // 16s >= 15s

    for (int trial = 0; trial < TRIALS; trial++) {
      List<TrajectorySample> trace =
          simulateNetworkedTrajectory(rng, 50_000L, true, hackStartClientMs, hackEndClientMs, 1.15);
      DetectionReport report = detector.analyze(trace);
      if (!report.hasSpeedAnomaly()) {
        continue;
      }
      AnomalySegment best = findBestMatchingSegment(report.anomalies(), hackStartClientMs, hackEndClientMs);
      if (best != null) {
        detected++;
        double startErr = Math.abs(best.startServerTimeMs() - (hackStartClientMs + 75L));
        double endErr = Math.abs(best.endServerTimeMs() - (hackEndClientMs + 75L));
        maxStartErrMs = Math.max(maxStartErrMs, startErr);
        maxEndErrMs = Math.max(maxEndErrMs, endErr);
        sumStartErrMs += startErr;
        sumEndErrMs += endErr;
        sumMeanRatio += best.meanSpeedRatio();
        if (best.peakPageHinkley() > 0.0) {
          phConfirmed++;
        }
      }
    }

    double detectionRate = detected * 100.0 / TRIALS;
    double avgStartErrMs = detected > 0 ? sumStartErrMs / detected : Double.POSITIVE_INFINITY;
    double avgEndErrMs = detected > 0 ? sumEndErrMs / detected : Double.POSITIVE_INFINITY;
    double avgRatio = detected > 0 ? sumMeanRatio / detected : 0.0;

    System.out.printf(
        "[OK] +15%% 微加速 200 路实测: detected=%d/%d (%.2f%%), avgStartErr=%.1fms, avgEndErr=%.1fms, maxStartErr=%.1fms, maxEndErr=%.1fms, avgRatio=%.4f, phConfirmed=%d%n",
        detected, TRIALS, detectionRate, avgStartErrMs, avgEndErrMs, maxStartErrMs, maxEndErrMs, avgRatio, phConfirmed);

    check(detectionRate >= 98.0, "+15% 微加速检出率低于 98%: " + detectionRate + "%");
    check(avgStartErrMs <= 1_500.0, "变点起始定位平均误差超 1.5s: " + avgStartErrMs + " ms");
    check(avgEndErrMs <= 1_500.0, "变点结束定位平均误差超 1.5s: " + avgEndErrMs + " ms");
    check(Math.abs(avgRatio - 1.15) < 0.03, "平均加速倍率偏离 1.15: " + avgRatio);
  }

  private static void testNormalSprintDashAndReboundFalsePositiveRate200Trials(
      L117SequentialSpeedDetector detector) {
    Random rng = new Random(2026123002L);
    int falsePositives = 0;
    int totalMasked = 0;
    int totalMergedBursts = 0;
    int totalSingleFrameViolations = 0;

    for (int trial = 0; trial < TRIALS; trial++) {
      List<TrajectorySample> trace =
          simulateNetworkedTrajectory(rng, 60_000L, false, -1L, -1L, 1.0);
      DetectionReport report = detector.analyze(trace);
      if (report.hasSpeedAnomaly()) {
        falsePositives++;
      }
      totalMasked += report.maskedSkillSteps();
      totalMergedBursts += report.mergedBurstWindows();
      totalSingleFrameViolations += report.singleFrameViolations().size();
    }

    double fpr = falsePositives * 100.0 / TRIALS;
    System.out.printf(
        "[OK] 正常疾跑+周期冲刺+瞬卡回弹 200 路实测: fp=%d/%d (%.2f%%), maskedSteps=%d, mergedBursts=%d, singleFrameViolations=%d%n",
        falsePositives, TRIALS, fpr, totalMasked, totalMergedBursts, totalSingleFrameViolations);

    check(fpr <= 0.5, "正常疾跑+冲刺+瞬卡回弹误报率超过 0.5%: " + fpr + "%");
    check(totalMasked > 0, "技能掩码未生效");
    check(totalMergedBursts > 0, "TCP 积压回包滑动聚合未触发");
    check(totalSingleFrameViolations == 0, "合法 2.4x 冲刺不应触发单帧 3x 越界告警");
  }

  private static void testSkillTeleportExploitGuard(L117SequentialSpeedDetector detector) {
    List<TrajectorySample> samples = new ArrayList<>();
    double x = 0.0;
    for (int i = 0; i < 40; i++) {
      long t = i * TICK_MS;
      int skillId = (i == 20) ? 1001 : 0;
      if (i > 0) {
        double mult = (i == 20) ? 18.0 : 1.0;
        x += MOVE_SPEED_CAP * mult * (TICK_MS * 1e-3);
      }
      samples.add(TrajectorySample.of2d(t, x, 0.0, MOVE_SPEED_CAP, skillId));
    }
    DetectionReport report = detector.analyze(samples);
    check(!report.hasSpeedAnomaly(), "单帧技能瞬移不应污染持续超速 CUSUM");
    check(report.singleFrameViolations().size() == 1, "应捕获 1 次借技能瞬移越界");
    var v = report.singleFrameViolations().get(0);
    check(v.dashSkillId() == 1001, "越界记录应保留 dashSkillId=1001");
    check(v.observedSpeedRatio() > 3.0, "滑动窗口越界倍率应大于 3.0x，实际=" + v.observedSpeedRatio());
    System.out.printf(
        "[OK] 借技能瞬移防线测试: skillId=%d, observedRatio=%.2fx > limit=%.1fx%n",
        v.dashSkillId(), v.observedSpeedRatio(), v.limitMultiplier());
  }

  private static void testBoundaryAndEdgeCases(L117SequentialSpeedDetector detector) {
    DetectionReport empty = detector.analyze(List.of());
    check(empty.totalSamples() == 0 && empty.epochCount() == 0 && !empty.hasSpeedAnomaly(), "空轨迹处理异常");

    DetectionReport single = detector.analyze(List.of(TrajectorySample.of2d(100L, 0, 0, MOVE_SPEED_CAP, 0)));
    check(single.totalSamples() == 1 && single.epochCount() == 1 && !single.hasSpeedAnomaly(), "单点轨迹处理异常");

    // 乱序包 + dt<15ms TCP 积压回包
    List<TrajectorySample> burstAndOutOfOrder = new ArrayList<>();
    double x = 0.0;
    long t = 1_000L;
    burstAndOutOfOrder.add(TrajectorySample.of2d(t, x, 0, MOVE_SPEED_CAP, 0));
    // 模拟 150ms 瞬卡后连续 4 个 4ms 积压回包（总位移对应 200ms 正常移动）
    t += 188L;
    x += MOVE_SPEED_CAP * 0.05;
    burstAndOutOfOrder.add(TrajectorySample.of2d(t, x, 0, MOVE_SPEED_CAP, 0));
    // 插入一个乱序旧包，验证不会抛异常
    burstAndOutOfOrder.add(TrajectorySample.of2d(t - 50L, x - 10.0, 0, MOVE_SPEED_CAP, 0));
    for (int k = 0; k < 4; k++) {
      t += 4L;
      x += MOVE_SPEED_CAP * 0.05;
      burstAndOutOfOrder.add(TrajectorySample.of2d(t, x, 0, MOVE_SPEED_CAP, 0));
    }
    for (int k = 0; k < 20; k++) {
      t += TICK_MS;
      x += MOVE_SPEED_CAP * (TICK_MS * 1e-3);
      burstAndOutOfOrder.add(TrajectorySample.of2d(t, x, 0, MOVE_SPEED_CAP, 0));
    }
    DetectionReport burstReport = detector.analyze(burstAndOutOfOrder);
    check(!burstReport.hasSpeedAnomaly(), "合法瞬卡积压回包不应误报");
    check(burstReport.mergedBurstWindows() >= 1, "dt<15ms 积压回包应触发滑动窗口合并");

    // +12% 与 +25% 持续微加速均应准确检出并给出置信区间
    for (double mult : new double[] {1.12, 1.25}) {
      List<TrajectorySample> speedupTrace = new ArrayList<>();
      double hx = 0.0;
      for (int i = 0; i < 600; i++) {
        long ht = i * TICK_MS;
        boolean active = i >= 100 && i < 460;
        if (i > 0) {
          hx += MOVE_SPEED_CAP * (active ? mult : 1.0) * (TICK_MS * 1e-3);
        }
        speedupTrace.add(TrajectorySample.of2d(ht, hx, 0, MOVE_SPEED_CAP, 0));
      }
      DetectionReport r = detector.analyze(speedupTrace);
      check(r.anomalies().size() == 1, "倍率 " + mult + " 应检出 1 段异常");
      AnomalySegment seg = r.anomalies().get(0);
      check(Math.abs(seg.meanSpeedRatio() - mult) < 0.01, "倍率估计误差过大: " + seg.meanSpeedRatio());
      check(seg.confidenceLower95() <= seg.meanSpeedRatio() && seg.meanSpeedRatio() <= seg.confidenceUpper95(),
          "95% 置信区间应包含均值");
    }
    System.out.println("[OK] 边界与极端场景测试（空/单点/乱序/积压合并/+12%/+25%）全部通过");
  }

  /**
   * 模拟 150ms RTT（单向 75ms）+ 5% 丢包 + TCP 积压回包 + 每 3 秒 250ms 合法冲刺（2.4x）的真实网络轨迹。
   */
  private static List<TrajectorySample> simulateNetworkedTrajectory(
      Random rng,
      long durationMs,
      boolean enableHack,
      long hackStartMs,
      long hackEndMs,
      double hackMultiplier) {
    int ticks = (int) (durationMs / TICK_MS);
    List<TrajectorySample> samples = new ArrayList<>(ticks);
    double x = 0.0;
    long lastServerTimeMs = 0L;
    long stallUntilClientMs = -1L;

    for (int i = 0; i <= ticks; i++) {
      long clientTimeMs = i * TICK_MS;
      boolean inDash = (clientTimeMs % 3_000L) < 250L && clientTimeMs >= 3_000L;
      int dashSkillId = inDash ? 1001 : 0;
      boolean inHack = enableHack && clientTimeMs >= hackStartMs && clientTimeMs < hackEndMs;

      if (i > 0) {
        double mult = 1.0;
        if (inDash) {
          mult = 2.4;
        } else if (inHack) {
          mult = hackMultiplier;
        }
        x += MOVE_SPEED_CAP * mult * (TICK_MS * 1e-3);
      }

      // 5% 丢包/TCP 队头阻塞模拟：丢包后触发 ~150ms RTT 重传停顿，随后积压包以 3~8ms 间隔回弹抵达
      if (i > 0 && stallUntilClientMs < 0 && rng.nextDouble() < 0.05) {
        stallUntilClientMs = clientTimeMs + 150L;
      }

      long oneWayDelayMs = Math.max(20L, Math.round(75.0 + rng.nextGaussian() * 12.0));
      long arrivalMs;
      if (stallUntilClientMs >= 0) {
        if (clientTimeMs < stallUntilClientMs) {
          // 积压在 TCP 缓冲中，等重传完成后以 3~8ms 间距连续抵达
          arrivalMs = Math.max(lastServerTimeMs + 3L + rng.nextInt(6), stallUntilClientMs + 75L);
        } else {
          stallUntilClientMs = -1L;
          arrivalMs = Math.max(lastServerTimeMs + 3L + rng.nextInt(6), clientTimeMs + oneWayDelayMs);
        }
      } else {
        arrivalMs = Math.max(lastServerTimeMs + 1L, clientTimeMs + oneWayDelayMs);
      }
      lastServerTimeMs = arrivalMs;
      samples.add(TrajectorySample.of2d(arrivalMs, x, 0.0, MOVE_SPEED_CAP, dashSkillId));
    }
    return samples;
  }

  private static AnomalySegment findBestMatchingSegment(
      List<AnomalySegment> anomalies, long targetStartMs, long targetEndMs) {
    AnomalySegment best = null;
    long bestOverlap = -1L;
    for (AnomalySegment seg : anomalies) {
      long overlap = Math.min(seg.endServerTimeMs(), targetEndMs + 1_500L)
          - Math.max(seg.startServerTimeMs(), targetStartMs - 1_500L);
      if (overlap > bestOverlap) {
        bestOverlap = overlap;
        best = seg;
      }
    }
    return bestOverlap > 0 ? best : null;
  }
}
