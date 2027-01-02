// 【模块职责】验证 L118MultipleTestingMath 与 L118CalibratedFisherAccountAggregator 的数学精度、误报红线与多模式作弊召回。
// 【上游入口与下游输出】独立纯内存 Java 主入口回归单测，使用固定随机种子输出各场景误报率、召回率与耗时。
// 【线程模型与不变量】纯内存隔离只读测试，零数据库写入与零网络依赖，可稳定复现。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更双轨校准聚合器或多重检验数学工具后编译并运行本类确认全部断言通过。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

public final class L118CalibratedFisherAccountAggregatorTest {
  private static final long FIXED_SEED = 202611801L;
  private static final L118StageClearSample_PR1487.BucketKey TEST_BUCKET =
      new L118StageClearSample_PR1487.BucketKey("STAGE_ABYSS_01", "MYTH", "ROGUE", 10);

  private static int assertions;

  private L118CalibratedFisherAccountAggregatorTest() {}

  public static void main(String[] args) {
    verifyMathPrimitives();
    verifyTautologyElimination();
    verifyHighFrequencyLegitFalsePositiveRates();
    verifyMultiModeSoftCheatRecalls();
    verifyHardBreachSingleRunPassThrough();
    verifyEdgeCasesAndEndToEndAnalyze();
    verifyTenThousandSampleAnalyzeLatency();
    System.out.println(
        "L118CalibratedFisherAccountAggregatorTest PASSED (" + assertions + " assertions)");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }

  private static void verifyMathPrimitives() {
    double uMid = L118MultipleTestingMath.conditionalTruncatedPValue(0.0005, 0.001);
    check(Math.abs(uMid - 0.5) < 1e-12, "conditionalTruncatedPValue(0.0005, 0.001) == 0.5");

    double uOvershoot = L118MultipleTestingMath.conditionalTruncatedPValue(0.0010001, 0.001);
    check(uOvershoot == 1.0, "conditionalTruncatedPValue clamps erfc overshoot to 1.0");

    double uFloor = L118MultipleTestingMath.conditionalTruncatedPValue(0.0, 0.001);
    check(uFloor == L118ForensicsMath.MIN_P_VALUE, "conditionalTruncatedPValue floors at MIN_P_VALUE");

    double pBinom200 = L118MultipleTestingMath.binomialUpperTail(200, 2, 0.001);
    double exact200 = 1.0 - (Math.pow(0.999, 200) + 200.0 * 0.001 * Math.pow(0.999, 199));
    check(
        Math.abs(pBinom200 - exact200) < 1e-9,
        "binomialUpperTail(200, 2, 0.001) matches exact within 1e-9: got "
            + pBinom200
            + " vs "
            + exact200);

    double pBinom500 = L118MultipleTestingMath.binomialUpperTail(500, 2, 0.001);
    double exact500 = 1.0 - (Math.pow(0.999, 500) + 500.0 * 0.001 * Math.pow(0.999, 499));
    check(
        Math.abs(pBinom500 - exact500) < 1e-9,
        "binomialUpperTail(500, 2, 0.001) matches exact within 1e-9");

    check(L118MultipleTestingMath.binomialUpperTail(200, 0, 0.001) == 1.0, "k=0 -> 1.0");
    check(L118MultipleTestingMath.binomialUpperTail(10, 11, 0.001) == 0.0, "k>N -> 0.0");

    double pLarge1 = L118MultipleTestingMath.binomialUpperTail(10_000, 2, 0.001);
    double pLarge2 = L118MultipleTestingMath.binomialUpperTail(10_000, 25, 0.001);
    double pLargeMid = L118MultipleTestingMath.binomialUpperTail(10_000, 5_000, 0.5);
    double pLargeExtreme = L118MultipleTestingMath.binomialUpperTail(10_000, 9_999, 0.001);
    check(Double.isFinite(pLarge1) && pLarge1 > 0.99, "N=10000, k=2 finite and > 0.99");
    check(Double.isFinite(pLarge2) && pLarge2 > 0.0 && pLarge2 < 1e-4, "N=10000, k=25 finite");
    check(
        Double.isFinite(pLargeMid) && Math.abs(pLargeMid - 0.503989) < 1e-4,
        "N=10000, k=5000, p=0.5 ~= 0.503989: got " + pLargeMid);
    check(Double.isFinite(pLargeExtreme) && pLargeExtreme >= 0.0, "N=10000 extreme tail finite");

    double win200 = L118MultipleTestingMath.consecutiveWindowUpperBound(200, 2, 0.001);
    check(Math.abs(win200 - 199.0e-6) < 1e-12, "consecutiveWindowUpperBound(200, 2, 0.001)");
    double winLarge = L118MultipleTestingMath.consecutiveWindowUpperBound(10_000, 10, 0.001);
    check(Double.isFinite(winLarge) && winLarge > 0.0, "consecutiveWindowUpperBound N=10000 finite");
  }

  private static void verifyTautologyElimination() {
    L118CalibratedFisherAccountAggregator aggregator = new L118CalibratedFisherAccountAggregator();

    for (int totalRuns : new int[] {200, 500}) {
      List<L118OutlierVerdict> nonConsec = buildBoundaryTwoHitRuns(1001L, totalRuns, 10, 150, 0.001);
      L118AccountAuditRow rowNonConsec = aggregator.aggregate(nonConsec).get(0);
      check(
          !rowNonConsec.accountFlagged(),
          "2 boundary p=0.001 non-consecutive runs at N=" + totalRuns + " must not flag");
      check(
          rowNonConsec.fisherCombinedPValue() > 1.0e-4,
          "calibratedP > 1e-4 for N=" + totalRuns + ": " + rowNonConsec.fisherCombinedPValue());
      check(
          "CLEAN".equals(rowNonConsec.primarySuspectCategory()),
          "category is CLEAN for calibrated-away boundary runs");
      check(
          rowNonConsec.evidenceSummary().contains("binomP=")
              && rowNonConsec.evidenceSummary().contains("condP=")
              && rowNonConsec.evidenceSummary().contains("maxStreak=")
              && rowNonConsec.evidenceSummary().contains("calibratedP="),
          "evidenceSummary contains required calibration fields");

      List<L118OutlierVerdict> consec = buildBoundaryTwoHitRuns(1002L, totalRuns, 50, 51, 0.001);
      L118AccountAuditRow rowConsec = aggregator.aggregate(consec).get(0);
      check(
          !rowConsec.accountFlagged(),
          "2 boundary p=0.001 consecutive runs at N=" + totalRuns + " must not flag");
      check(
          rowConsec.fisherCombinedPValue() > 1.0e-4,
          "consecutive boundary calibratedP > 1e-4 for N=" + totalRuns);
    }
  }

  private static void verifyHighFrequencyLegitFalsePositiveRates() {
    L118CalibratedFisherAccountAggregator aggregator = new L118CalibratedFisherAccountAggregator();
    Random rng = new Random(FIXED_SEED);

    double fpr200 = simulateLegitFpr(aggregator, rng, 200, 200, 0.0, 10_000L, false);
    double fpr500 = simulateLegitFpr(aggregator, rng, 200, 500, 0.0, 20_000L, false);
    double fprSpeedrunner = simulateLegitFpr(aggregator, rng, 200, 200, -0.25, 30_000L, false);
    double fprWorstCase200 = simulateLegitFpr(aggregator, rng, 200, 200, 0.0, 35_000L, true);
    double fprWorstCase500 = simulateLegitFpr(aggregator, rng, 200, 500, 0.0, 36_000L, true);

    System.out.printf(
        Locale.US,
        "High-Freq Legit FPR -> 200x200: %.2f%% | 200x500: %.2f%% | -0.25sigma: %.2f%% | WorstCaseNull(200/500): %.2f%%/%.2f%%%n",
        fpr200 * 100.0,
        fpr500 * 100.0,
        fprSpeedrunner * 100.0,
        fprWorstCase200 * 100.0,
        fprWorstCase500 * 100.0);

    check(fpr200 <= 0.005, "200 accounts x 200 runs legit FPR <= 0.5%, got " + fpr200);
    check(fpr500 <= 0.005, "200 accounts x 500 runs legit FPR <= 0.5%, got " + fpr500);
    check(
        fprSpeedrunner <= 0.005,
        "-0.25 sigma top speedrunner FPR <= 0.5%, got " + fprSpeedrunner);
    check(fprWorstCase200 <= 0.005, "worst-case p0=0.001 200x200 FPR <= 0.5%, got " + fprWorstCase200);
    check(fprWorstCase500 <= 0.005, "worst-case p0=0.001 200x500 FPR <= 0.5%, got " + fprWorstCase500);
  }

  private static double simulateLegitFpr(
      L118CalibratedFisherAccountAggregator aggregator,
      Random rng,
      int accountCount,
      int runsPerAccount,
      double zShift,
      long accountIdBase,
      boolean ignoreCastFilter) {
    List<L118OutlierVerdict> verdicts = new ArrayList<>(accountCount * runsPerAccount);
    for (int a = 0; a < accountCount; a++) {
      long acct = accountIdBase + a;
      for (int r = 0; r < runsPerAccount; r++) {
        double zTime = zShift + rng.nextGaussian();
        double zCasts = 0.5 * zShift + rng.nextGaussian();
        double pTime = L118ForensicsMath.standardNormalCdf(zTime);
        boolean castLow = ignoreCastFilter || zCasts <= -1.8;
        boolean inZone = zTime <= -L118ForensicsMath.NORMAL_P01_Z && castLow;
        verdicts.add(makeSoftVerdict("L-" + acct + "-" + r, acct, zTime, zCasts, pTime, inZone));
      }
    }
    List<L118AccountAuditRow> rows = aggregator.aggregate(verdicts);
    int flagged = 0;
    for (L118AccountAuditRow row : rows) {
      if (row.accountFlagged()) {
        flagged++;
      }
    }
    return (double) flagged / accountCount;
  }

  private static void verifyMultiModeSoftCheatRecalls() {
    L118CalibratedFisherAccountAggregator aggregator = new L118CalibratedFisherAccountAggregator();
    Random rng = new Random(FIXED_SEED + 7L);

    double consecRecall = simulateSoftCheatRecall(aggregator, rng, 100, 50, new int[] {20, 21, 22}, 40_000L);
    double intermittentRecall =
        simulateSoftCheatRecall(aggregator, rng, 100, 100, new int[] {5, 22, 39, 56, 73, 90}, 50_000L);
    double veteranBurstRecall =
        simulateSoftCheatRecall(aggregator, rng, 100, 203, new int[] {200, 201, 202}, 60_000L);

    System.out.printf(
        Locale.US,
        "Soft Cheat Recall -> Consecutive(3/50): %.2f%% | Intermittent(6/100): %.2f%% | VeteranBurst(3/203): %.2f%%%n",
        consecRecall * 100.0,
        intermittentRecall * 100.0,
        veteranBurstRecall * 100.0);

    check(consecRecall >= 0.95, "consecutive soft cheat recall >= 95%, got " + consecRecall);
    check(
        intermittentRecall >= 0.95,
        "intermittent adversarial soft cheat recall >= 95%, got " + intermittentRecall);
    check(
        veteranBurstRecall >= 0.95,
        "veteran sudden-onset soft cheat recall >= 95%, got " + veteranBurstRecall);
  }

  private static double simulateSoftCheatRecall(
      L118CalibratedFisherAccountAggregator aggregator,
      Random rng,
      int accountCount,
      int runsPerAccount,
      int[] cheatIndices,
      long accountIdBase) {
    List<L118OutlierVerdict> verdicts = new ArrayList<>(accountCount * runsPerAccount);
    for (int a = 0; a < accountCount; a++) {
      long acct = accountIdBase + a;
      for (int r = 0; r < runsPerAccount; r++) {
        boolean isCheat = containsIndex(cheatIndices, r);
        double zTime = isCheat ? (-4.5 + rng.nextGaussian() * 0.35) : rng.nextGaussian();
        double zCasts = isCheat ? (-3.0 + rng.nextGaussian() * 0.3) : rng.nextGaussian();
        double pTime = L118ForensicsMath.standardNormalCdf(zTime);
        boolean inZone = zTime <= -L118ForensicsMath.NORMAL_P01_Z && zCasts <= -1.8;
        verdicts.add(makeSoftVerdict("C-" + acct + "-" + r, acct, zTime, zCasts, pTime, inZone));
      }
    }
    List<L118AccountAuditRow> rows = aggregator.aggregate(verdicts);
    int flagged = 0;
    for (L118AccountAuditRow row : rows) {
      if (row.accountFlagged()) {
        flagged++;
      }
    }
    return (double) flagged / accountCount;
  }

  private static void verifyHardBreachSingleRunPassThrough() {
    L118CalibratedFisherAccountAggregator aggregator = new L118CalibratedFisherAccountAggregator();
    L118OutlierVerdict.FlagReason[] hardReasons = {
      L118OutlierVerdict.FlagReason.PHYSICAL_TRAVERSAL_BREACH,
      L118OutlierVerdict.FlagReason.DAMAGE_CONSERVATION_BREACH,
      L118OutlierVerdict.FlagReason.THEORETICAL_CRIT_CEILING_BREACH
    };
    String[] expectedCategories = {
      "CROSS_ROOM_SKIP", "DAMAGE_CONSERVATION_ANOMALY", "DAMAGE_MULTIPLIER"
    };

    for (int i = 0; i < hardReasons.length; i++) {
      long acct = 70_000L + i;
      List<L118OutlierVerdict> runs = new ArrayList<>(201);
      for (int r = 0; r < 200; r++) {
        runs.add(makeSoftVerdict("HC-" + i + "-" + r, acct, 0.0, 0.0, 0.5, false));
      }
      runs.add(
          new L118OutlierVerdict(
              "HB-" + i,
              acct,
              TEST_BUCKET,
              10_000L,
              20_000L,
              -1.0,
              0.0,
              0.0,
              0.158,
              0.5,
              1.5,
              false,
              true,
              EnumSet.of(hardReasons[i])));
      L118AccountAuditRow row = aggregator.aggregate(runs).get(0);
      check(row.accountFlagged(), "hard breach " + hardReasons[i] + " triggers single-run flag");
      check(
          expectedCategories[i].equals(row.primarySuspectCategory()),
          "hard breach category matches " + expectedCategories[i] + ", got " + row.primarySuspectCategory());
    }
  }

  private static void verifyEdgeCasesAndEndToEndAnalyze() {
    L118CalibratedFisherAccountAggregator aggregator = new L118CalibratedFisherAccountAggregator();
    check(aggregator.aggregate(List.of()).isEmpty(), "empty verdicts -> empty rows");

    L118StageClearOutlierDetector.AuditReport emptyReport = aggregator.analyze(List.of(), Map.of());
    check(
        emptyReport.baselines().isEmpty()
            && emptyReport.verdicts().isEmpty()
            && emptyReport.accountAuditRows().isEmpty(),
        "empty samples analyze returns empty AuditReport");

    L118OutlierVerdict singleSoft = makeSoftVerdict("S-1", 80_001L, -3.5, -2.5, 0.0002, true);
    L118AccountAuditRow singleRow = aggregator.aggregate(List.of(singleSoft)).get(0);
    check(!singleRow.accountFlagged(), "single soft P0.1+LowCast run does not flag account");
    check(singleRow.fisherCombinedPValue() == 1.0, "unqualified tracks report calibratedP == 1.0");
    check(singleRow.fisherDegreesOfFreedom() == 0, "unqualified tracks report df == 0");

    List<L118StageClearSample_PR1487> flatSamples = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      flatSamples.add(
          new L118StageClearSample_PR1487(
              "flat-" + i,
              90_000L + (i % 3),
              "STAGE_FLAT",
              "MASTER",
              "WARRIOR",
              5,
              60_000L,
              5_000_000.0,
              5_000_000.0,
              400_000.0,
              500_000.0,
              40,
              12.0,
              4));
    }
    L118StageClearOutlierDetector.AuditReport flatReport =
        aggregator.analyze(flatSamples, Map.of());
    check(flatReport.accountAuditRows().size() == 3, "3 accounts aggregated in zero-variance test");
    for (L118AccountAuditRow row : flatReport.accountAuditRows()) {
      check(!row.accountFlagged(), "zero-variance legit account not flagged");
      check("CLEAN".equals(row.primarySuspectCategory()), "zero-variance legit category is CLEAN");
    }
  }

  private static void verifyTenThousandSampleAnalyzeLatency() {
    L118CalibratedFisherAccountAggregator aggregator = new L118CalibratedFisherAccountAggregator();
    Random rng = new Random(FIXED_SEED + 99L);
    List<L118StageClearSample_PR1487> samples = new ArrayList<>(10_000);
    for (int a = 0; a < 100; a++) {
      long acct = 100_000L + a;
      for (int r = 0; r < 100; r++) {
        long clearMs = Math.max(10_000L, Math.round(60_000.0 * Math.exp(rng.nextGaussian() * 0.05)));
        int casts = Math.max(10, (int) Math.round(40.0 + rng.nextGaussian() * 3.0));
        samples.add(
            new L118StageClearSample_PR1487(
                "T-" + a + "-" + r,
                acct,
                "STAGE_BENCH",
                "MYTH",
                "ROGUE",
                10,
                clearMs,
                10_200_000.0,
                10_000_000.0,
                400_000.0,
                500_000.0,
                casts,
                12.0,
                4));
      }
    }
    aggregator.analyze(samples, Map.of());
    L118StageClearOutlierDetector.AuditReport report = aggregator.analyze(samples, Map.of());
    System.out.printf(
        Locale.US,
        "10,000-Sample End-to-End Calibrated Analyze Time: %.2f ms%n",
        report.scanElapsedMs());
    check(report.verdicts().size() == 10_000, "10,000 verdicts produced");
    check(report.accountAuditRows().size() == 100, "100 accounts aggregated");
    check(
        report.scanElapsedMs() <= 200.0,
        "10,000-sample calibrated scan time <= 200 ms, got " + report.scanElapsedMs());
  }

  private static List<L118OutlierVerdict> buildBoundaryTwoHitRuns(
      long accountId, int totalRuns, int hitIdx1, int hitIdx2, double boundaryP) {
    List<L118OutlierVerdict> verdicts = new ArrayList<>(totalRuns);
    for (int r = 0; r < totalRuns; r++) {
      boolean isHit = (r == hitIdx1 || r == hitIdx2);
      double zTime = isHit ? -L118ForensicsMath.NORMAL_P01_Z : 0.0;
      double zCasts = isHit ? -2.0 : 0.0;
      double p = isHit ? boundaryP : 0.5;
      verdicts.add(makeSoftVerdict("B-" + accountId + "-" + r, accountId, zTime, zCasts, p, isHit));
    }
    return verdicts;
  }

  private static L118OutlierVerdict makeSoftVerdict(
      String runId,
      long accountId,
      double zTime,
      double zCasts,
      double pTime,
      boolean inP01LowCast) {
    Set<L118OutlierVerdict.FlagReason> reasons =
        inP01LowCast
            ? EnumSet.of(L118OutlierVerdict.FlagReason.ROBUST_CLEAR_TIME_P01_LOW_CASTS)
            : Set.of();
    return new L118OutlierVerdict(
        runId,
        accountId,
        TEST_BUCKET,
        45_000L,
        20_000L,
        zTime,
        0.0,
        zCasts,
        pTime,
        1.02,
        0.85,
        inP01LowCast,
        inP01LowCast,
        reasons);
  }

  private static boolean containsIndex(int[] indices, int target) {
    for (int idx : indices) {
      if (idx == target) {
        return true;
      }
    }
    return false;
  }
}
