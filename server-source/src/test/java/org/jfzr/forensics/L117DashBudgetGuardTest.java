// 【模块职责】离线验证 L117DashBudgetGuard 对冲刺掩码绕过用例的检出率、正常轨迹误报率、确定性与万点增量性能。
// 【上游入口与下游输出】独立回归测试入口 main()，覆盖 [1a]/[1b]/[1c] 复现用例、seed=117003 200 条正常对照与 10,000 点基准。
// 【线程模型与不变量】纯内存只读测试，固定随机种子保证结果 100% 可复现，无数据库或网络副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽 100% 检出率、<=0.5% 误报率与 <2ms 预算守卫增量耗时门槛。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.jfzr.forensics.L117DashBudgetGuard.BudgetAuditReport;
import org.jfzr.forensics.L117DashBudgetGuard.BudgetConfig;
import org.jfzr.forensics.L117DashBudgetGuard.ViolationReason;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;

public final class L117DashBudgetGuardTest {
  private static final long TICK_MS = 50L;
  private static final double NORMAL_SPEED_CAP = 450.0;
  private static final int BENIGN_TRIALS = 200;
  private static final long BENIGN_SEED = 117_003L;

  public static void main(String[] args) {
    testConfigValidationAndImmutability();
    testCase1aPulsed200msDashBypass();
    testCase1bContinuousDashBypass();
    testCase1cSequentialBridge150msPulseBypass();
    testDutyRatioOnlyBypassAndOutOfOrderStability();
    testBenignControlFalsePositiveRate();
    testDeterminismAndTenThousandPointPerformance();

    System.out.println("PASS L117DashBudgetGuardTest (all acceptance gates green)");
  }

  private static void testConfigValidationAndImmutability() {
    expectIllegal(() -> new BudgetConfig(0L, 200L, 10_000L, 0.35, 2.6, 2), "非正 maxContinuousDashMs");
    expectIllegal(() -> new BudgetConfig(600L, -1L, 10_000L, 0.35, 2.6, 2), "负 graceMs");
    expectIllegal(() -> new BudgetConfig(600L, 200L, 0L, 0.35, 2.6, 2), "非正 dutyWindowMs");
    expectIllegal(() -> new BudgetConfig(600L, 200L, 10_000L, 0.0, 2.6, 2), "非正 maxDutyRatio");
    expectIllegal(() -> new BudgetConfig(600L, 200L, 10_000L, 1.1, 2.6, 2), "越界 maxDutyRatio");
    expectIllegal(() -> new BudgetConfig(600L, 200L, 10_000L, 0.35, 1.0, 2), "非法 maxDashSpeedMultiplier");
    expectIllegal(() -> new BudgetConfig(600L, 200L, 10_000L, 0.35, 2.6, 0), "非法连续超速帧阈值");

    BudgetAuditReport empty = L117DashBudgetGuard.audit(List.of());
    assertTrue(!empty.hasViolation(), "空轨迹不应触发违规");
    assertTrue(empty.strippedFrameCount() == 0, "空轨迹剥离帧数应为 0");

    List<L117TrajectorySample_PR1502> input = buildPulsedDashTrajectory(200L, 2.0, 30_000L);
    List<L117TrajectorySample_PR1502> snapshot = List.copyOf(input);
    L117DashBudgetGuard.audit(input);
    assertTrue(input.equals(snapshot), "audit() 严禁修改输入轨迹列表");
  }

  private static void testCase1aPulsed200msDashBypass() {
    List<L117TrajectorySample_PR1502> samples = buildPulsedDashTrajectory(200L, 2.0, 30_000L);
    L117ForensicReport baseline = L117KinematicOutlierAnalyzer.analyze(samples, null, List.of());
    assertTrue(!baseline.hasAnomalies(), "基线对照组 [1a] 在未加守卫时应呈现 0 告警绕过");

    BudgetAuditReport report = L117DashBudgetGuard.audit(samples);
    System.out.printf(
        "[1a] 200ms pulse 2.0x: hasViolation=%s, stripped=%d, abuseSegments=%d, forensicAnomalies=%d%n",
        report.hasViolation(),
        report.strippedFrameCount(),
        report.abuseSegments().size(),
        report.forensicReport().anomalies().size());
    assertTrue(report.hasViolation(), "[1a] 必须检出超速/掩码滥用");
    assertTrue(report.strippedFrameCount() > 0, "[1a] 必须剥离超预算脉冲冲刺帧");
    assertTrue(!report.abuseSegments().isEmpty(), "[1a] 必须输出 DASH_MASK_ABUSE 片段");
    assertTrue(
        report.hasAbuseReason(ViolationReason.CONTINUOUS_DURATION_EXCEEDED)
            || report.hasAbuseReason(ViolationReason.DUTY_RATIO_EXCEEDED),
        "[1a] 必须检出连续时长或占空比超限");
    assertTrue(
        report.hasForensicAnomaly(AnomalyType.MICRO_SPEED_HACK),
        "[1a] 清洗后轨迹必须在 L117KinematicOutlierAnalyzer 触发 MICRO_SPEED_HACK");
  }

  private static void testCase1bContinuousDashBypass() {
    List<L117TrajectorySample_PR1502> samples = buildContinuousDashTrajectory(3.5, 30_000L);
    L117ForensicReport baseline = L117KinematicOutlierAnalyzer.analyze(samples, null, List.of());
    assertTrue(!baseline.hasAnomalies(), "基线对照组 [1b] 在未加守卫时应呈现 0 告警绕过");

    BudgetAuditReport report = L117DashBudgetGuard.audit(samples);
    System.out.printf(
        "[1b] continuous 3.5x: hasViolation=%s, stripped=%d, abuseSegments=%d, forensicAnomalies=%d%n",
        report.hasViolation(),
        report.strippedFrameCount(),
        report.abuseSegments().size(),
        report.forensicReport().anomalies().size());
    assertTrue(report.hasViolation(), "[1b] 必须检出违规");
    assertTrue(
        report.hasAbuseReason(ViolationReason.CONTINUOUS_DURATION_EXCEEDED),
        "[1b] 必须检出单次连续冲刺时长超限");
    assertTrue(
        report.hasAbuseReason(ViolationReason.DASH_SPEED_CAP_EXCEEDED),
        "[1b] 必须检出冲刺瞬时速率硬上限超限");
    assertTrue(
        report.hasForensicAnomaly(AnomalyType.MICRO_SPEED_HACK),
        "[1b] 清洗后轨迹必须触发 MICRO_SPEED_HACK");
  }

  private static void testCase1cSequentialBridge150msPulseBypass() {
    List<L117SequentialSpeedDetector.TrajectorySample> seqSamples =
        buildSequentialPulsedDashTrajectory(150L, 2.8, 30_000L);
    L117SequentialSpeedDetector.DetectionReport baseline =
        new L117SequentialSpeedDetector().analyze(seqSamples);
    assertTrue(!baseline.hasSpeedAnomaly(), "基线对照组 [1c] 在独立检测器上应呈现 0 速度告警绕过");

    BudgetAuditReport report = L117DashBudgetGuard.auditSequential(seqSamples);
    System.out.printf(
        "[1c] 150ms pulse 2.8x (sequential bridge): hasViolation=%s, stripped=%d, abuseSegments=%d, forensicAnomalies=%d%n",
        report.hasViolation(),
        report.strippedFrameCount(),
        report.abuseSegments().size(),
        report.forensicReport().anomalies().size());
    assertTrue(report.hasViolation(), "[1c] 必须检出违规");
    assertTrue(
        report.hasAbuseReason(ViolationReason.DUTY_RATIO_EXCEEDED),
        "[1c] 必须检出滑窗占空比超限");
    assertTrue(
        report.hasAbuseReason(ViolationReason.DASH_SPEED_CAP_EXCEEDED),
        "[1c] 必须检出冲刺瞬时速率超限");
    assertTrue(
        report.hasForensicAnomaly(AnomalyType.MICRO_SPEED_HACK),
        "[1c] 清洗后轨迹必须触发 MICRO_SPEED_HACK");
  }

  private static void testDutyRatioOnlyBypassAndOutOfOrderStability() {
    // 400ms dash + 500ms non-dash cycle (900ms period) at 2.0x speed:
    // continuous <= 400ms (OK), speed 2.0x <= 2.6x (OK), duty ~66.7% > 35% (EXCEEDED).
    int ticks = 600; // 30s
    List<L117TrajectorySample_PR1502> ordered = new ArrayList<>(ticks);
    double x = 100.0;
    for (int i = 0; i < ticks; i++) {
      long ts = 1_000L + i * TICK_MS;
      long phaseMs = (i * TICK_MS) % 900L;
      int dashId = phaseMs < 400L ? 101 : 0;
      x += NORMAL_SPEED_CAP * 2.0 * (TICK_MS * 0.001);
      ordered.add(new L117TrajectorySample_PR1502(ts, ts, x, 0.0, 100.0, NORMAL_SPEED_CAP, dashId, 60));
    }
    BudgetAuditReport orderedReport = L117DashBudgetGuard.audit(ordered);
    assertTrue(orderedReport.hasViolation(), "占空比超限绕过必须检出违规");
    assertTrue(
        orderedReport.hasAbuseReason(ViolationReason.DUTY_RATIO_EXCEEDED),
        "必须检出 DUTY_RATIO_EXCEEDED");
    assertTrue(
        !orderedReport.hasAbuseReason(ViolationReason.CONTINUOUS_DURATION_EXCEEDED),
        "单次 400ms 冲刺不应误报 CONTINUOUS_DURATION_EXCEEDED");
    assertTrue(
        orderedReport.hasForensicAnomaly(AnomalyType.MICRO_SPEED_HACK),
        "占空比超限剥离后必须触发 MICRO_SPEED_HACK");

    // Swap a few adjacent frames to verify out-of-order handling preserves stability.
    List<L117TrajectorySample_PR1502> shuffled = new ArrayList<>(ordered);
    for (int i = 10; i < 40; i += 4) {
      L117TrajectorySample_PR1502 tmp = shuffled.get(i);
      shuffled.set(i, shuffled.get(i + 1));
      shuffled.set(i + 1, tmp);
    }
    BudgetAuditReport shuffledReport = L117DashBudgetGuard.audit(shuffled);
    assertTrue(shuffledReport.hasViolation(), "乱序输入必须检出违规");
    assertTrue(
        shuffledReport.strippedFrameCount() == orderedReport.strippedFrameCount(),
        "乱序输入剥离帧数应与有序输入一致");
    assertTrue(
        shuffledReport.hasForensicAnomaly(AnomalyType.MICRO_SPEED_HACK),
        "乱序输入清洗后必须触发 MICRO_SPEED_HACK");
  }

  private static void testBenignControlFalsePositiveRate() {
    Random masterRng = new Random(BENIGN_SEED);
    int falsePositives = 0;
    int totalStripped = 0;
    for (int t = 0; t < BENIGN_TRIALS; t++) {
      Random trialRng = new Random(masterRng.nextLong());
      List<L117TrajectorySample_PR1502> samples = buildBenignTrajectory(trialRng);
      BudgetAuditReport report = L117DashBudgetGuard.audit(samples);
      totalStripped += report.strippedFrameCount();
      if (report.hasViolation()) {
        falsePositives++;
        if (falsePositives <= 3) {
          System.out.println(
              "  Benign FP #" + t + ": abuse=" + report.abuseSegments()
                  + ", forensic=" + report.forensicReport().anomalies());
        }
      }
    }
    double fpr = (double) falsePositives / BENIGN_TRIALS;
    System.out.printf(
        "Benign control (seed=%d, N=%d, 450u/s + 250ms 900u/s dash/3s + 700ms rebound): %d/%d FP (%.2f%%), stripped=%d%n",
        BENIGN_SEED, BENIGN_TRIALS, falsePositives, BENIGN_TRIALS, fpr * 100.0, totalStripped);
    assertTrue(fpr <= 0.005, "正常对照误报率必须 <= 0.5%，实测: " + (fpr * 100.0) + "%");
    assertTrue(totalStripped == 0, "正常合法冲刺不应被剥离任何帧，实测 stripped=" + totalStripped);
  }

  private static void testDeterminismAndTenThousandPointPerformance() {
    List<L117TrajectorySample_PR1502> trajectory = buildTenThousandPointTrajectory(new Random(117_009L));
    BudgetConfig budgetConfig = BudgetConfig.defaults();
    L117ForensicConfig forensicConfig = L117ForensicConfig.defaults();

    BudgetAuditReport first =
        L117DashBudgetGuard.audit(trajectory, budgetConfig, forensicConfig, null, List.of());
    BudgetAuditReport second =
        L117DashBudgetGuard.audit(trajectory, budgetConfig, forensicConfig, null, List.of());
    assertTrue(first.equals(second), "10,000 点轨迹连续运行 2 次结果必须完全一致");
    assertTrue(first.hashCode() == second.hashCode(), "10,000 点轨迹连续运行 2 次 hashCode 必须一致");

    for (int w = 0; w < 15; w++) {
      L117KinematicOutlierAnalyzer.analyze(trajectory, forensicConfig, null, List.of());
      L117DashBudgetGuard.audit(trajectory, budgetConfig, forensicConfig, null, List.of());
    }

    int runs = 21;
    double[] baseMs = new double[runs];
    double[] guardMs = new double[runs];
    for (int r = 0; r < runs; r++) {
      long b0 = System.nanoTime();
      L117KinematicOutlierAnalyzer.analyze(trajectory, forensicConfig, null, List.of());
      long b1 = System.nanoTime();
      baseMs[r] = (b1 - b0) / 1_000_000.0;

      long g0 = System.nanoTime();
      BudgetAuditReport rep =
          L117DashBudgetGuard.audit(trajectory, budgetConfig, forensicConfig, null, List.of());
      long g1 = System.nanoTime();
      assertTrue(rep.forensicReport().totalSamples() == 10_000, "样本总数必须为 10,000");
      guardMs[r] = (g1 - g0) / 1_000_000.0;
    }
    Arrays.sort(baseMs);
    Arrays.sort(guardMs);
    double medianBase = baseMs[runs / 2];
    double medianGuard = guardMs[runs / 2];
    double incremental = Math.max(0.0, medianGuard - medianBase);
    System.out.printf(
        "10,000-point perf: baseline=%.3f ms, guardTotal=%.3f ms, incremental=%.3f ms%n",
        medianBase, medianGuard, incremental);
    assertTrue(incremental < 2.0, "预算守卫增量耗时必须 < 2 ms，实测: " + incremental + " ms");
    assertTrue(medianGuard <= 20.0, "10,000 点总耗时必须 <= 20 ms，实测: " + medianGuard + " ms");
  }

  private static List<L117TrajectorySample_PR1502> buildPulsedDashTrajectory(
      long pulsePeriodMs, double speedMultiplier, long durationMs) {
    int ticks = (int) (durationMs / TICK_MS);
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(ticks);
    double x = 100.0;
    for (int i = 0; i < ticks; i++) {
      long ts = 1_000L + i * TICK_MS;
      int dashId = ((i * TICK_MS) % pulsePeriodMs == 0L) ? 101 : 0;
      x += NORMAL_SPEED_CAP * speedMultiplier * (TICK_MS * 0.001);
      out.add(new L117TrajectorySample_PR1502(ts, ts, x, 0.0, 100.0, NORMAL_SPEED_CAP, dashId, 60));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> buildContinuousDashTrajectory(
      double speedMultiplier, long durationMs) {
    int ticks = (int) (durationMs / TICK_MS);
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(ticks);
    double x = 100.0;
    for (int i = 0; i < ticks; i++) {
      long ts = 1_000L + i * TICK_MS;
      x += NORMAL_SPEED_CAP * speedMultiplier * (TICK_MS * 0.001);
      out.add(new L117TrajectorySample_PR1502(ts, ts, x, 0.0, 100.0, NORMAL_SPEED_CAP, 101, 60));
    }
    return out;
  }

  private static List<L117SequentialSpeedDetector.TrajectorySample>
      buildSequentialPulsedDashTrajectory(
          long pulsePeriodMs, double speedMultiplier, long durationMs) {
    int ticks = (int) (durationMs / TICK_MS);
    List<L117SequentialSpeedDetector.TrajectorySample> out = new ArrayList<>(ticks);
    double x = 100.0;
    for (int i = 0; i < ticks; i++) {
      long ts = 1_000L + i * TICK_MS;
      int dashId = ((i * TICK_MS) % pulsePeriodMs == 0L) ? 101 : 0;
      x += NORMAL_SPEED_CAP * speedMultiplier * (TICK_MS * 0.001);
      out.add(L117SequentialSpeedDetector.TrajectorySample.of2d(ts, x, 100.0, NORMAL_SPEED_CAP, dashId));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> buildBenignTrajectory(Random rng) {
    int totalTicks = 400; // 20s at 20Hz
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(totalTicks);
    double x = 500.0;
    long serverPrev = 1_000L;
    int reboundStartTick = 120 + rng.nextInt(140);
    int reboundDurationTicks = 14; // 700ms lag freeze + snapback
    double frozenX = x;

    for (int i = 0; i < totalTicks; i++) {
      long tsClient = 1_000L + i * TICK_MS;
      long offsetIn3s = (i * TICK_MS) % 3_000L;
      boolean isDash = offsetIn3s >= 500L && offsetIn3s < 750L; // 250ms dash every 3s
      int dashId = isDash ? 202 : 0;
      double speed = isDash ? 900.0 : NORMAL_SPEED_CAP;

      boolean inLagFreeze = i >= reboundStartTick && i < reboundStartTick + reboundDurationTicks;
      if (i == reboundStartTick) {
        frozenX = x;
      }
      double emitX;
      if (inLagFreeze) {
        emitX = frozenX;
      } else {
        x += speed * (TICK_MS * 0.001);
        emitX = x;
      }

      long jitter = Math.round(rng.nextGaussian() * 15.0);
      long tsServer = Math.max(serverPrev + 1L, tsClient + 50L + jitter);
      serverPrev = tsServer;
      int rtt = (int) Math.max(30L, Math.round(100.0 + rng.nextGaussian() * 20.0));
      out.add(
          new L117TrajectorySample_PR1502(
              tsServer, tsClient, emitX, 0.0, 500.0, NORMAL_SPEED_CAP, dashId, rtt));
    }
    return out;
  }

  private static List<L117TrajectorySample_PR1502> buildTenThousandPointTrajectory(Random rng) {
    List<L117TrajectorySample_PR1502> out = new ArrayList<>(10_000);
    double x = 500.0;
    long serverPrev = 1_000L;
    for (int i = 0; i < 10_000; i++) {
      long tsClient = 1_000L + i * TICK_MS;
      long offsetIn3s = (i * TICK_MS) % 3_000L;
      boolean isDash = offsetIn3s >= 500L && offsetIn3s < 750L;
      int dashId = isDash ? 202 : 0;
      double speed = isDash ? 900.0 : NORMAL_SPEED_CAP;
      x += speed * (TICK_MS * 0.001);
      long tsServer = Math.max(serverPrev + 1L, tsClient + 50L + Math.round(rng.nextGaussian() * 10.0));
      serverPrev = tsServer;
      out.add(
          new L117TrajectorySample_PR1502(
              tsServer, tsClient, x, 0.0, 500.0, NORMAL_SPEED_CAP, dashId, 100));
    }
    return out;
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
