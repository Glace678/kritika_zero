// 【模块职责】验证 L118 账号去重代表值与紧邻十分位回退基线引擎的全部稀疏安全、顶配保护与稠密基准指标。
// 【上游入口与下游输出】纯内存 JDK 21 独立主入口测试，输出核心场景验证与 10,000 样本基准指标。
// 【线程模型与不变量】无数据库、无网络依赖、固定随机种子可复现；不修改任何存量 L118 测试或业务文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更稀疏安全引擎任意实现后须重新编译并运行本类确认全部断言通过。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.world.stage.StageGraph;

public final class L118SparseSafeOutlierDetectorTest {
  private static final long FIXED_SEED = 2026118L;
  private static final String[] STAGES = {"STAGE_ABYSS_01", "STAGE_CITADEL_02", "STAGE_SANCTUM_03"};
  private static final String[] DIFFICULTIES = {"MASTER", "MYTH"};
  private static final String[] CLASSES = {"WARRIOR", "ROGUE", "MAGE"};
  private static final double MOVE_SPEED = 12.0;

  private enum GroundTruth {
    LEGIT_REGULAR,
    LEGIT_TOP_SPEEDRUNNER,
    CHEAT_DAMAGE_MULTIPLIER,
    CHEAT_NO_CD_INSTANT_KILL,
    CHEAT_CROSS_ROOM_SKIP
  }

  private record StageSpec(
      String stageId,
      StageGraph graph,
      double shortestDistance,
      int roomCount,
      double baseMonsterHp) {}

  private static int assertions;

  private L118SparseSafeOutlierDetectorTest() {}

  public static void main(String[] args) {
    verifyEmptyAndImmutabilityContract();
    verifyCase1AAdjacentFallbackAndDenseWeightCap();
    verifyTopDecileProtectionAndDecile9Exclusion();
    verifyCase1BColdStartAndDeterministicHardRules();
    verifyCase1CMadCollapseProtection();
    verifyTenThousandDenseBenchmark();
    System.out.println("L118SparseSafeOutlierDetectorTest PASSED (" + assertions + " assertions)");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }

  private static void expectUnsupported(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (UnsupportedOperationException expected) {
      return;
    }
    throw new AssertionError("Expected UnsupportedOperationException: " + label);
  }

  private static void verifyEmptyAndImmutabilityContract() {
    L118SparseSafeOutlierDetector detector = new L118SparseSafeOutlierDetector();
    L118SparseSafeOutlierDetector.SparseSafeAuditReport empty =
        detector.analyze(List.of(), Map.of());
    check(empty.hierarchicalBaselines().isEmpty(), "empty input -> empty baselines");
    check(empty.verdicts().isEmpty(), "empty input -> empty verdicts");
    check(empty.accountAuditRows().isEmpty(), "empty input -> empty account rows");
    check(empty.insufficientBaselineBuckets().isEmpty(), "empty input -> empty insufficient list");

    StageSpec spec = buildStageSpecs().get(STAGES[0]);
    List<L118StageClearSample_PR1487> single =
        List.of(makeSample("S1", 101L, spec, "MASTER", "WARRIOR", 5, 65000L, 12_200_000.0, 500_000.0, 45));
    L118SparseSafeOutlierDetector.SparseSafeAuditReport report =
        detector.analyze(single, Map.of(spec.stageId(), spec.graph()));
    L118StageClearSample_PR1487.BucketKey key = single.get(0).bucketKey();
    L118BaselineTier.L118HierarchicalBaseline hb = report.hierarchicalBaselines().get(key);

    expectUnsupported(
        () -> report.hierarchicalBaselines().put(key, hb), "hierarchicalBaselines unmodifiable");
    expectUnsupported(() -> report.verdicts().add(report.verdicts().get(0)), "verdicts unmodifiable");
    expectUnsupported(
        () -> report.accountAuditRows().add(report.accountAuditRows().get(0)),
        "accountAuditRows unmodifiable");
    expectUnsupported(
        () -> report.insufficientBaselineBuckets().add(key),
        "insufficientBaselineBuckets unmodifiable");
    expectUnsupported(() -> hb.includedDeciles().add(6), "includedDeciles unmodifiable");
  }

  private static void verifyCase1AAdjacentFallbackAndDenseWeightCap() {
    StageSpec spec = buildStageSpecs().get(STAGES[0]);
    Map<String, StageGraph> graphs = Map.of(spec.stageId(), spec.graph());
    Random rng = new Random(1001L);
    List<L118StageClearSample_PR1487> samples = new ArrayList<>();

    // Sparse decile=5: 2 legit accounts (1 run each) + 1 cheater 9001 (2.0x dmg mult, 4 runs).
    samples.add(generateLegitSample(rng, "D5-L1", 2001L, spec, "MASTER", "WARRIOR", 5, false));
    samples.add(generateLegitSample(rng, "D5-L2", 2002L, spec, "MASTER", "WARRIOR", 5, false));
    for (int r = 0; r < 4; r++) {
      samples.add(
          generateSubtleDamageMultCheat(rng, "D5-C" + r, 9001L, spec, "MASTER", "WARRIOR", 5, 2.0));
    }
    // Adjacent decile=4 and decile=6: 12 legit accounts each.
    for (int i = 0; i < 12; i++) {
      samples.add(generateLegitSample(rng, "D4-L" + i, 3000L + i, spec, "MASTER", "WARRIOR", 4, false));
      samples.add(generateLegitSample(rng, "D6-L" + i, 4000L + i, spec, "MASTER", "WARRIOR", 6, false));
    }

    L118SparseSafeOutlierDetector detector = new L118SparseSafeOutlierDetector();
    L118SparseSafeOutlierDetector.SparseSafeAuditReport report = detector.analyze(samples, graphs);

    L118StageClearSample_PR1487.BucketKey d5Key =
        new L118StageClearSample_PR1487.BucketKey(spec.stageId(), "MASTER", "WARRIOR", 5);
    L118BaselineTier.L118HierarchicalBaseline d5Baseline = report.hierarchicalBaselines().get(d5Key);
    check(d5Baseline != null, "decile=5 baseline exists");
    check(
        d5Baseline.tier() == L118BaselineTier.ADJACENT_DECILE_BUCKET,
        "Case 1A decile=5 uses ADJACENT_DECILE_BUCKET, got " + d5Baseline.tier());
    check(
        d5Baseline.includedDeciles().equals(Set.of(4, 5, 6)),
        "Case 1A includedDeciles == {4, 5, 6}, got " + d5Baseline.includedDeciles());

    int cheaterFlagged = 0;
    int legitD5Flagged = 0;
    for (L118OutlierVerdict v : report.verdicts()) {
      if (v.accountId() == 9001L && v.flagged()) {
        cheaterFlagged++;
      }
      if ((v.accountId() == 2001L || v.accountId() == 2002L) && v.flagged()) {
        legitD5Flagged++;
      }
    }
    check(cheaterFlagged == 4, "Case 1A cheater 9001 flagged 4/4 runs, got " + cheaterFlagged);
    check(legitD5Flagged == 0, "Case 1A decile=5 legit accounts 0 FP, got " + legitD5Flagged);

    verifyDenseExactBucketSingleAccountWeightCap(spec, graphs);
  }

  private static void verifyDenseExactBucketSingleAccountWeightCap(
      StageSpec spec, Map<String, StageGraph> graphs) {
    Random rng = new Random(1002L);
    List<L118StageClearSample_PR1487> samples = new ArrayList<>();
    // 10 legit accounts (1 run each) + 1 cheater spamming 20 runs = 11 accounts, 30 raw samples.
    for (int i = 0; i < 10; i++) {
      samples.add(generateLegitSample(rng, "EX-L" + i, 5000L + i, spec, "MASTER", "WARRIOR", 5, false));
    }
    for (int r = 0; r < 20; r++) {
      samples.add(
          generateSubtleDamageMultCheat(rng, "EX-C" + r, 9101L, spec, "MASTER", "WARRIOR", 5, 2.0));
    }

    L118SparseSafeOutlierDetector detector = new L118SparseSafeOutlierDetector();
    L118SparseSafeOutlierDetector.SparseSafeAuditReport report = detector.analyze(samples, graphs);
    L118StageClearSample_PR1487.BucketKey d5Key =
        new L118StageClearSample_PR1487.BucketKey(spec.stageId(), "MASTER", "WARRIOR", 5);
    L118BaselineTier.L118HierarchicalBaseline hb = report.hierarchicalBaselines().get(d5Key);
    check(hb.tier() == L118BaselineTier.EXACT_BUCKET, "dense exact bucket stays EXACT_BUCKET");
    check(hb.distinctAccountCount() == 11, "distinctAccountCount == 11");
    check(hb.rawSampleCount() == 30, "rawSampleCount == 30");

    int cheaterFlagged = 0;
    int legitFlagged = 0;
    for (L118OutlierVerdict v : report.verdicts()) {
      if (v.accountId() == 9101L && v.flagged()) {
        cheaterFlagged++;
      }
      if (v.accountId() >= 5000L && v.accountId() < 5010L && v.flagged()) {
        legitFlagged++;
      }
    }
    check(cheaterFlagged == 20, "dense exact bucket cheater flagged 20/20, got " + cheaterFlagged);
    check(legitFlagged == 0, "dense exact bucket legit 0 FP, got " + legitFlagged);
  }

  private static void verifyTopDecileProtectionAndDecile9Exclusion() {
    StageSpec spec = buildStageSpecs().get(STAGES[0]);
    Map<String, StageGraph> graphs = Map.of(spec.stageId(), spec.graph());
    Random rng = new Random(2002L);
    List<L118StageClearSample_PR1487> samples = new ArrayList<>();

    // Heavy mid-tier deciles 4..6 (20 legit accounts each) + decile 9 (20 legit accounts).
    long acct = 6000L;
    for (int d : new int[] {4, 5, 6, 9}) {
      for (int i = 0; i < 20; i++) {
        samples.add(generateLegitSample(rng, "MID-D" + d + "-" + i, acct++, spec, "MASTER", "ROGUE", d, false));
      }
    }
    // Sparse top-geared decile=10: 3 legit speedrunners.
    for (int i = 0; i < 3; i++) {
      samples.add(generateLegitSample(rng, "TOP-" + i, 7000L + i, spec, "MASTER", "ROGUE", 10, true));
    }

    L118SparseSafeOutlierDetector detector = new L118SparseSafeOutlierDetector();
    L118SparseSafeOutlierDetector.SparseSafeAuditReport report = detector.analyze(samples, graphs);
    L118StageClearSample_PR1487.BucketKey d10Key =
        new L118StageClearSample_PR1487.BucketKey(spec.stageId(), "MASTER", "ROGUE", 10);
    L118BaselineTier.L118HierarchicalBaseline d10Hb = report.hierarchicalBaselines().get(d10Key);

    check(
        d10Hb.tier() == L118BaselineTier.INSUFFICIENT_BASELINE,
        "sparse decile=10 defaults to INSUFFICIENT_BASELINE");
    check(d10Hb.baseline() == null, "sparse decile=10 baseline is null");
    check(
        report.insufficientBaselineBuckets().contains(d10Key),
        "sparse decile=10 recorded in insufficientBaselineBuckets");
    check(
        report.formatAuditSummary(5).contains("MANUAL_REVIEW_HINT"),
        "audit summary includes low-confidence manual review hint");

    for (L118OutlierVerdict v : report.verdicts()) {
      if (v.accountId() >= 7000L && v.accountId() < 7003L) {
        check(!v.flagged(), "sparse decile=10 legit top player not flagged: " + v.runId());
        check(v.modifiedZLogClearTime() == 0.0, "insufficient baseline zLogTime == 0.0");
        check(v.clearTimePValue() == 1.0, "insufficient baseline clearTimePValue == 1.0");
        check(!v.inP01LowCastZone(), "insufficient baseline inP01LowCastZone == false");
      }
    }

    verifyDecile9ExcludesTopDecileByDefault(spec, graphs);
    verifyOptInTopDecileDownwardFallback(spec, graphs);
  }

  private static void verifyDecile9ExcludesTopDecileByDefault(
      StageSpec spec, Map<String, StageGraph> graphs) {
    Random rng = new Random(2003L);
    List<L118StageClearSample_PR1487> samples = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      samples.add(generateLegitSample(rng, "D8-" + i, 7100L + i, spec, "MASTER", "MAGE", 8, false));
    }
    for (int i = 0; i < 3; i++) {
      samples.add(generateLegitSample(rng, "D9-" + i, 7200L + i, spec, "MASTER", "MAGE", 9, false));
    }
    for (int i = 0; i < 15; i++) {
      samples.add(generateLegitSample(rng, "D10-" + i, 7300L + i, spec, "MASTER", "MAGE", 10, true));
    }

    L118SparseSafeOutlierDetector detector = new L118SparseSafeOutlierDetector();
    L118SparseSafeOutlierDetector.SparseSafeAuditReport report = detector.analyze(samples, graphs);
    L118StageClearSample_PR1487.BucketKey d9Key =
        new L118StageClearSample_PR1487.BucketKey(spec.stageId(), "MASTER", "MAGE", 9);
    L118BaselineTier.L118HierarchicalBaseline d9Hb = report.hierarchicalBaselines().get(d9Key);
    check(
        d9Hb.tier() == L118BaselineTier.ADJACENT_DECILE_BUCKET,
        "sparse decile=9 uses ADJACENT_DECILE_BUCKET");
    check(
        d9Hb.includedDeciles().equals(Set.of(8, 9)),
        "decile=9 adjacent fallback excludes decile=10 by default, got " + d9Hb.includedDeciles());
  }

  private static void verifyOptInTopDecileDownwardFallback(
      StageSpec spec, Map<String, StageGraph> graphs) {
    Random rng = new Random(2004L);
    List<L118StageClearSample_PR1487> samples = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      samples.add(generateLegitSample(rng, "OPT-D9-" + i, 7400L + i, spec, "MASTER", "MAGE", 9, false));
    }
    for (int i = 0; i < 3; i++) {
      samples.add(generateLegitSample(rng, "OPT-D10-" + i, 7500L + i, spec, "MASTER", "MAGE", 10, true));
    }
    L118HierarchicalBaselineBuilder.Config optInBaseline =
        new L118HierarchicalBaselineBuilder.Config(10, 15, 10, 15, true, true, 0.03, 1.0, 0.5);
    L118SparseSafeOutlierDetector detector =
        new L118SparseSafeOutlierDetector(
            L118SparseSafeOutlierDetector.Config.defaults().withBaselineConfig(optInBaseline));
    L118SparseSafeOutlierDetector.SparseSafeAuditReport report = detector.analyze(samples, graphs);
    L118StageClearSample_PR1487.BucketKey d10Key =
        new L118StageClearSample_PR1487.BucketKey(spec.stageId(), "MASTER", "MAGE", 10);
    L118BaselineTier.L118HierarchicalBaseline d10Hb = report.hierarchicalBaselines().get(d10Key);
    check(
        d10Hb.tier() == L118BaselineTier.ADJACENT_DECILE_BUCKET,
        "opt-in decile=10 allows downward fallback to decile=9");
    check(
        d10Hb.includedDeciles().equals(Set.of(9, 10)),
        "opt-in decile=10 includedDeciles == {9, 10}");
  }

  private static void verifyCase1BColdStartAndDeterministicHardRules() {
    StageSpec spec = buildStageSpecs().get(STAGES[0]);
    Map<String, StageGraph> graphs = Map.of(spec.stageId(), spec.graph());
    Random rng = new Random(3001L);

    // Subcase A: 1 cheater account 9002 with 3 runs, no hard-rule breach, no adjacent buckets.
    List<L118StageClearSample_PR1487> softRuns = new ArrayList<>();
    for (int r = 0; r < 3; r++) {
      softRuns.add(
          generateSubtleDamageMultCheat(rng, "CS-SOFT-" + r, 9002L, spec, "MYTH", "WARRIOR", 7, 2.0));
    }
    L118SparseSafeOutlierDetector detector = new L118SparseSafeOutlierDetector();
    L118SparseSafeOutlierDetector.SparseSafeAuditReport softReport =
        detector.analyze(softRuns, graphs);
    L118StageClearSample_PR1487.BucketKey key = softRuns.get(0).bucketKey();
    check(
        softReport.hierarchicalBaselines().get(key).tier()
            == L118BaselineTier.INSUFFICIENT_BASELINE,
        "Case 1B cold-start tier is INSUFFICIENT_BASELINE");
    check(
        softReport.insufficientBaselineBuckets().contains(key),
        "Case 1B bucket appears in insufficientBaselineBuckets");
    for (L118OutlierVerdict v : softReport.verdicts()) {
      check(!v.flagged(), "Case 1B no hard-rule breach -> no fabricated statistical flag");
      check(v.clearTimePValue() == 1.0, "Case 1B clearTimePValue == 1.0");
    }

    // Subcase B: cold-start runs breaching deterministic hard rules MUST still be flagged.
    double hp = stageHp(spec, "MYTH");
    double critCap = theoreticalCritCeiling(7, "WARRIOR");
    List<L118StageClearSample_PR1487> hardBreachRuns =
        List.of(
            makeSample("CS-CONS", 9002L, spec, "MYTH", "WARRIOR", 7, 50_000L, hp * 0.60, critCap * 0.8, 12),
            makeSample("CS-TRAV", 9002L, spec, "MYTH", "WARRIOR", 7, 10_000L, hp * 1.02, critCap * 0.8, 12),
            makeSample("CS-CRIT", 9002L, spec, "MYTH", "WARRIOR", 7, 50_000L, hp * 1.02, critCap * 1.5, 12));
    L118SparseSafeOutlierDetector.SparseSafeAuditReport hardReport =
        detector.analyze(hardBreachRuns, graphs);
    check(
        hardReport.insufficientBaselineBuckets().contains(key),
        "Case 1B hard-breach bucket still marked INSUFFICIENT_BASELINE");
    check(
        hardReport.verdicts().get(0).reasons()
            .contains(L118OutlierVerdict.FlagReason.DAMAGE_CONSERVATION_BREACH),
        "Case 1B detects DAMAGE_CONSERVATION_BREACH");
    check(
        hardReport.verdicts().get(1).reasons()
            .contains(L118OutlierVerdict.FlagReason.PHYSICAL_TRAVERSAL_BREACH),
        "Case 1B detects PHYSICAL_TRAVERSAL_BREACH");
    check(
        hardReport.verdicts().get(2).reasons()
            .contains(L118OutlierVerdict.FlagReason.THEORETICAL_CRIT_CEILING_BREACH),
        "Case 1B detects THEORETICAL_CRIT_CEILING_BREACH");
  }

  private static void verifyCase1CMadCollapseProtection() {
    StageSpec spec = buildStageSpecs().get(STAGES[0]);
    double hp = 5_000_000.0;
    double critCap = 900_000.0;
    List<L118StageClearSample_PR1487> sparseLegit =
        List.of(
            new L118StageClearSample_PR1487(
                "C1C-1", 2001L, "STAGE_CASE1C", "MASTER", "WARRIOR", 5, 22_000L, hp * 1.02, hp, 650_000.0, critCap, 20, MOVE_SPEED, 4),
            new L118StageClearSample_PR1487(
                "C1C-2", 2002L, "STAGE_CASE1C", "MASTER", "WARRIOR", 5, 22_100L, hp * 1.02, hp, 660_000.0, critCap, 20, MOVE_SPEED, 4),
            new L118StageClearSample_PR1487(
                "C1C-3", 2003L, "STAGE_CASE1C", "MASTER", "WARRIOR", 5, 19_600L, hp * 1.02, hp, 680_000.0, critCap, 17, MOVE_SPEED, 4));

    L118SparseSafeOutlierDetector detector = new L118SparseSafeOutlierDetector();
    L118SparseSafeOutlierDetector.SparseSafeAuditReport noAdjReport =
        detector.analyze(sparseLegit, Map.of());
    check(!findVerdict(noAdjReport, "C1C-3").flagged(), "Case 1C without adjacent -> acct 2003 not flagged");

    // Add same-tier adjacent decile=4 and decile=6 legitimate samples around 22s / 20 casts.
    List<L118StageClearSample_PR1487> withAdjacent = new ArrayList<>(sparseLegit);
    Random rng = new Random(4001L);
    for (int i = 0; i < 8; i++) {
      long d4Ms = Math.round(23_500L * Math.exp(rng.nextGaussian() * 0.055));
      long d6Ms = Math.round(20_600L * Math.exp(rng.nextGaussian() * 0.055));
      withAdjacent.add(
          new L118StageClearSample_PR1487(
              "C1C-D4-" + i, 2100L + i, "STAGE_CASE1C", "MASTER", "WARRIOR", 4, d4Ms, hp * 1.02, hp, 640_000.0, critCap, 21, MOVE_SPEED, 4));
      withAdjacent.add(
          new L118StageClearSample_PR1487(
              "C1C-D6-" + i, 2200L + i, "STAGE_CASE1C", "MASTER", "WARRIOR", 6, d6Ms, hp * 1.02, hp, 670_000.0, critCap, 19, MOVE_SPEED, 4));
    }
    L118SparseSafeOutlierDetector.SparseSafeAuditReport withAdjReport =
        detector.analyze(withAdjacent, Map.of());
    L118StageClearSample_PR1487.BucketKey d5Key = sparseLegit.get(0).bucketKey();
    check(
        withAdjReport.hierarchicalBaselines().get(d5Key).tier()
            == L118BaselineTier.ADJACENT_DECILE_BUCKET,
        "Case 1C with adjacent resolves to ADJACENT_DECILE_BUCKET");
    check(
        !findVerdict(withAdjReport, "C1C-3").flagged(),
        "Case 1C with adjacent -> acct 2003 still not flagged");
  }

  private static void verifyTenThousandDenseBenchmark() {
    Map<String, StageSpec> specs = buildStageSpecs();
    Map<String, StageGraph> graphs = new LinkedHashMap<>();
    for (StageSpec spec : specs.values()) {
      graphs.put(spec.stageId(), spec.graph());
    }
    List<L118StageClearSample_PR1487> samples = new ArrayList<>(10_000);
    Map<String, GroundTruth> runTruth = new HashMap<>(16_384);
    Map<Long, GroundTruth> accountTruth = new HashMap<>(4096);
    generateTenThousandDataset(specs, samples, runTruth, accountTruth);
    check(samples.size() == 10_000, "dense benchmark dataset size == 10,000");

    L118SparseSafeOutlierDetector detector = new L118SparseSafeOutlierDetector();
    detector.analyze(samples, graphs);
    L118SparseSafeOutlierDetector.SparseSafeAuditReport report = detector.analyze(samples, graphs);

    Map<GroundTruth, int[]> runCounts = tallyRunConfusion(report.verdicts(), runTruth);
    Map<GroundTruth, int[]> acctCounts = tallyAccountConfusion(report.accountAuditRows(), accountTruth);

    double recallDmgMult = rate(runCounts.get(GroundTruth.CHEAT_DAMAGE_MULTIPLIER));
    double recallNoCd = rate(runCounts.get(GroundTruth.CHEAT_NO_CD_INSTANT_KILL));
    double recallCrossRoom = rate(runCounts.get(GroundTruth.CHEAT_CROSS_ROOM_SKIP));
    double fprTopSpeed = rate(runCounts.get(GroundTruth.LEGIT_TOP_SPEEDRUNNER));
    double fprRegular = rate(runCounts.get(GroundTruth.LEGIT_REGULAR));
    double acctRecallDmgMult = rate(acctCounts.get(GroundTruth.CHEAT_DAMAGE_MULTIPLIER));
    double acctRecallNoCd = rate(acctCounts.get(GroundTruth.CHEAT_NO_CD_INSTANT_KILL));
    double acctRecallCrossRoom = rate(acctCounts.get(GroundTruth.CHEAT_CROSS_ROOM_SKIP));
    double acctFprTopSpeed = rate(acctCounts.get(GroundTruth.LEGIT_TOP_SPEEDRUNNER));
    double elapsedMs = report.scanElapsedMs();

    System.out.printf(
        Locale.US,
        "=== L118 Sparse-Safe 10,000-Sample Benchmark ===%n"
            + "Buckets: %d | Insufficient: %d | Scan Time: %.2f ms%n"
            + "Run Recall  -> DmgMult: %.2f%% | No-CD: %.2f%% | CrossRoom: %.2f%%%n"
            + "Acct Recall -> DmgMult: %.2f%% | No-CD: %.2f%% | CrossRoom: %.2f%%%n"
            + "Run FPR     -> TopSpeed: %.3f%% | Regular: %.3f%% | Acct TopSpeed FPR: %.3f%%%n",
        report.hierarchicalBaselines().size(),
        report.insufficientBaselineBuckets().size(),
        elapsedMs,
        recallDmgMult * 100.0,
        recallNoCd * 100.0,
        recallCrossRoom * 100.0,
        acctRecallDmgMult * 100.0,
        acctRecallNoCd * 100.0,
        acctRecallCrossRoom * 100.0,
        fprTopSpeed * 100.0,
        fprRegular * 100.0,
        acctFprTopSpeed * 100.0);

    check(recallDmgMult >= 0.97, "dense 1.8x-3x DmgMult run recall >= 97%: " + recallDmgMult);
    check(recallNoCd >= 0.97, "dense No-CD run recall >= 97%: " + recallNoCd);
    check(recallCrossRoom >= 0.97, "dense CrossRoom run recall >= 97%: " + recallCrossRoom);
    check(acctRecallDmgMult >= 0.97, "dense DmgMult account recall >= 97%");
    check(acctRecallNoCd >= 0.97, "dense No-CD account recall >= 97%");
    check(acctRecallCrossRoom >= 0.97, "dense CrossRoom account recall >= 97%");
    check(fprTopSpeed <= 0.005, "dense TopSpeed run FPR <= 0.5%: " + fprTopSpeed);
    check(acctFprTopSpeed <= 0.005, "dense TopSpeed account FPR <= 0.5%: " + acctFprTopSpeed);
    check(fprRegular <= 0.005, "dense Regular run FPR <= 0.5%: " + fprRegular);
    check(elapsedMs <= 100.0, "dense 10,000-sample scan time <= 100ms, got " + elapsedMs);
  }

  private static L118OutlierVerdict findVerdict(
      L118SparseSafeOutlierDetector.SparseSafeAuditReport report, String runId) {
    for (L118OutlierVerdict v : report.verdicts()) {
      if (v.runId().equals(runId)) {
        return v;
      }
    }
    throw new AssertionError("Verdict not found for runId=" + runId);
  }

  private static L118StageClearSample_PR1487 makeSample(
      String runId,
      long acct,
      StageSpec spec,
      String diff,
      String classType,
      int decile,
      long clearMs,
      double totalDmg,
      double maxHit,
      int casts) {
    double hp = stageHp(spec, diff);
    double critCap = theoreticalCritCeiling(decile, classType);
    return new L118StageClearSample_PR1487(
        runId, acct, spec.stageId(), diff, classType, decile, clearMs, totalDmg, hp, maxHit,
        critCap, casts, MOVE_SPEED, spec.roomCount());
  }

  private static Map<String, StageSpec> buildStageSpecs() {
    Map<String, StageSpec> map = new LinkedHashMap<>();
    addStageSpec(map, STAGES[0], 4, 90.0, 12_000_000.0);
    addStageSpec(map, STAGES[1], 5, 85.0, 18_000_000.0);
    addStageSpec(map, STAGES[2], 4, 110.0, 24_000_000.0);
    return map;
  }

  private static void addStageSpec(
      Map<String, StageSpec> map, String stageId, int rooms, double roomSpan, double baseHp) {
    StageGraph graph = buildLinearStageGraph(stageId, rooms, roomSpan);
    double dist = L118StageTraversalBounds.shortestTraversalDistance(graph);
    map.put(stageId, new StageSpec(stageId, graph, dist, rooms, baseHp));
  }

  private static StageGraph buildLinearStageGraph(String stageId, int roomCount, double roomSpan) {
    Map<String, StageGraph.Sector> sectors = new LinkedHashMap<>();
    List<StageGraph.Link> links = new ArrayList<>();
    for (int i = 0; i < roomCount; i++) {
      String sectorId = "S" + i;
      Map<String, StageGraph.Gate> gates = new LinkedHashMap<>();
      gates.put("IN", new StageGraph.Gate("IN", new StageGraph.Point(0.0, 0.0), null, 0.0));
      if (i < roomCount - 1) {
        gates.put("OUT", new StageGraph.Gate("OUT", new StageGraph.Point(roomSpan, 0.0), null, 0.0));
        links.add(
            new StageGraph.Link(
                List.of(
                    new StageGraph.Endpoint(stageId, sectorId, "OUT"),
                    new StageGraph.Endpoint(stageId, "S" + (i + 1), "IN"))));
      }
      boolean isBoss = (i == roomCount - 1);
      sectors.put(
          sectorId,
          new StageGraph.Sector(
              sectorId, stageId + "_MAP_" + i, isBoss, 0.0, null, gates, List.of(), Map.of(), null));
    }
    return new StageGraph(
        "synthetic", stageId, "DUNGEON", "NORMAL", 70, "S0", 0, 32, 300, 0.0, 0,
        Set.of(), Map.of(), Map.of(), Set.of("MASTER", "MYTH"), sectors, links);
  }

  private static void generateTenThousandDataset(
      Map<String, StageSpec> specs,
      List<L118StageClearSample_PR1487> samples,
      Map<String, GroundTruth> runTruth,
      Map<Long, GroundTruth> accountTruth) {
    Random rng = new Random(FIXED_SEED);
    long nextAccountId = 10_000L;
    int runSeq = 0;
    for (int a = 0; a < 1520; a++) {
      long acct = nextAccountId++;
      accountTruth.put(acct, GroundTruth.LEGIT_REGULAR);
      int decile = 1 + (a % 9);
      String classType = CLASSES[(a / 9) % CLASSES.length];
      for (int r = 0; r < 5; r++) {
        StageSpec spec = specs.get(STAGES[(a + r) % STAGES.length]);
        String diff = DIFFICULTIES[(a / 27 + r) % DIFFICULTIES.length];
        String runId = "R" + (++runSeq);
        samples.add(generateLegitSample(rng, runId, acct, spec, diff, classType, decile, false));
        runTruth.put(runId, GroundTruth.LEGIT_REGULAR);
      }
    }
    for (int a = 0; a < 300; a++) {
      long acct = nextAccountId++;
      accountTruth.put(acct, GroundTruth.LEGIT_TOP_SPEEDRUNNER);
      String classType = CLASSES[a % CLASSES.length];
      for (int r = 0; r < 5; r++) {
        StageSpec spec = specs.get(STAGES[(a + r) % STAGES.length]);
        String diff = DIFFICULTIES[(a + r) % DIFFICULTIES.length];
        String runId = "R" + (++runSeq);
        samples.add(generateLegitSample(rng, runId, acct, spec, diff, classType, 10, true));
        runTruth.put(runId, GroundTruth.LEGIT_TOP_SPEEDRUNNER);
      }
    }
    for (int a = 0; a < 60; a++) {
      long acct = nextAccountId++;
      accountTruth.put(acct, GroundTruth.CHEAT_DAMAGE_MULTIPLIER);
      int decile = 3 + (a % 7);
      String classType = CLASSES[a % CLASSES.length];
      double mult = 1.8 + rng.nextDouble() * 1.2;
      for (int r = 0; r < 5; r++) {
        StageSpec spec = specs.get(STAGES[(a + r) % STAGES.length]);
        String diff = DIFFICULTIES[(a + r) % DIFFICULTIES.length];
        String runId = "R" + (++runSeq);
        samples.add(generateDamageMultCheat(rng, runId, acct, spec, diff, classType, decile, mult));
        runTruth.put(runId, GroundTruth.CHEAT_DAMAGE_MULTIPLIER);
      }
    }
    for (int a = 0; a < 60; a++) {
      long acct = nextAccountId++;
      accountTruth.put(acct, GroundTruth.CHEAT_NO_CD_INSTANT_KILL);
      int decile = 2 + (a % 9);
      String classType = CLASSES[a % CLASSES.length];
      for (int r = 0; r < 5; r++) {
        StageSpec spec = specs.get(STAGES[(a + r) % STAGES.length]);
        String diff = DIFFICULTIES[(a + r) % DIFFICULTIES.length];
        String runId = "R" + (++runSeq);
        samples.add(generateNoCdCheat(rng, runId, acct, spec, diff, classType, decile));
        runTruth.put(runId, GroundTruth.CHEAT_NO_CD_INSTANT_KILL);
      }
    }
    for (int a = 0; a < 60; a++) {
      long acct = nextAccountId++;
      accountTruth.put(acct, GroundTruth.CHEAT_CROSS_ROOM_SKIP);
      int decile = 1 + (a % 10);
      String classType = CLASSES[a % CLASSES.length];
      for (int r = 0; r < 5; r++) {
        StageSpec spec = specs.get(STAGES[(a + r) % STAGES.length]);
        String diff = DIFFICULTIES[(a + r) % DIFFICULTIES.length];
        String runId = "R" + (++runSeq);
        samples.add(generateCrossRoomSkipCheat(rng, runId, acct, spec, diff, classType, decile));
        runTruth.put(runId, GroundTruth.CHEAT_CROSS_ROOM_SKIP);
      }
    }
  }

  private static double stageHp(StageSpec spec, String difficulty) {
    return difficulty.equals("MYTH") ? spec.baseMonsterHp() * 1.45 : spec.baseMonsterHp();
  }

  private static double baseCombatDps(int decile, String classType) {
    double decileFactor = 0.45 + 0.14 * decile + (decile == 10 ? 0.35 : 0.0);
    double classFactor =
        switch (classType) {
          case "ROGUE" -> 1.08;
          case "MAGE" -> 1.04;
          default -> 1.00;
        };
    return 180_000.0 * decileFactor * classFactor;
  }

  private static double theoreticalCritCeiling(int decile, String classType) {
    return baseCombatDps(decile, classType) * 2.8;
  }

  private static L118StageClearSample_PR1487 generateLegitSample(
      Random rng,
      String runId,
      long acct,
      StageSpec spec,
      String diff,
      String classType,
      int decile,
      boolean topSpeedrunner) {
    double hp = stageHp(spec, diff);
    double dps = baseCombatDps(decile, classType);
    double critCap = theoreticalCritCeiling(decile, classType);
    double traversalSec = (spec.shortestDistance() / MOVE_SPEED) * (topSpeedrunner ? 1.04 : 1.15);
    double fightSec = hp / dps;
    double noise = Math.exp(rng.nextGaussian() * 0.055);
    long clearMs = Math.max(1000L, Math.round((traversalSec + fightSec) * noise * 1000.0));
    double totalDmg = hp * (1.01 + rng.nextDouble() * 0.06);
    double maxHit = critCap * (0.72 + rng.nextDouble() * 0.26);
    int baseCasts = Math.max(12, (int) Math.round(fightSec * 1.25));
    int casts = Math.max(8, (int) Math.round(baseCasts * (0.92 + rng.nextDouble() * 0.16)));
    return new L118StageClearSample_PR1487(
        runId, acct, spec.stageId(), diff, classType, decile, clearMs, totalDmg, hp, maxHit,
        critCap, casts, MOVE_SPEED, spec.roomCount());
  }

  /** Single-hit kept below critCap so detection relies strictly on statistical baseline. */
  private static L118StageClearSample_PR1487 generateSubtleDamageMultCheat(
      Random rng,
      String runId,
      long acct,
      StageSpec spec,
      String diff,
      String classType,
      int decile,
      double mult) {
    double hp = stageHp(spec, diff);
    double dps = baseCombatDps(decile, classType);
    double critCap = theoreticalCritCeiling(decile, classType);
    double traversalSec = (spec.shortestDistance() / MOVE_SPEED) * (1.05 + rng.nextDouble() * 0.06);
    double fightSec = hp / (dps * mult);
    double noise = Math.exp(rng.nextGaussian() * 0.03);
    long clearMs = Math.max(1000L, Math.round((traversalSec + fightSec) * noise * 1000.0));
    double totalDmg = hp * (1.01 + rng.nextDouble() * 0.04);
    double maxHit = critCap * (0.88 + rng.nextDouble() * 0.10);
    int legitCasts = Math.max(12, (int) Math.round((hp / dps) * 1.25));
    int casts = Math.max(4, (int) Math.round((legitCasts / mult) * (0.90 + rng.nextDouble() * 0.12)));
    return new L118StageClearSample_PR1487(
        runId, acct, spec.stageId(), diff, classType, decile, clearMs, totalDmg, hp, maxHit,
        critCap, casts, MOVE_SPEED, spec.roomCount());
  }

  private static L118StageClearSample_PR1487 generateDamageMultCheat(
      Random rng,
      String runId,
      long acct,
      StageSpec spec,
      String diff,
      String classType,
      int decile,
      double mult) {
    double hp = stageHp(spec, diff);
    double dps = baseCombatDps(decile, classType);
    double critCap = theoreticalCritCeiling(decile, classType);
    double traversalSec = (spec.shortestDistance() / MOVE_SPEED) * (1.05 + rng.nextDouble() * 0.08);
    double fightSec = hp / (dps * mult);
    double noise = Math.exp(rng.nextGaussian() * 0.04);
    long clearMs = Math.max(1000L, Math.round((traversalSec + fightSec) * noise * 1000.0));
    double totalDmg = hp * (1.01 + rng.nextDouble() * 0.05);
    double hitRatio =
        rng.nextBoolean() ? (0.90 + rng.nextDouble() * 0.12) : (1.12 + rng.nextDouble() * 0.65);
    double maxHit = critCap * hitRatio;
    int legitCasts = Math.max(12, (int) Math.round((hp / dps) * 1.25));
    int casts = Math.max(4, (int) Math.round((legitCasts / mult) * (0.88 + rng.nextDouble() * 0.16)));
    return new L118StageClearSample_PR1487(
        runId, acct, spec.stageId(), diff, classType, decile, clearMs, totalDmg, hp, maxHit,
        critCap, casts, MOVE_SPEED, spec.roomCount());
  }

  private static L118StageClearSample_PR1487 generateNoCdCheat(
      Random rng,
      String runId,
      long acct,
      StageSpec spec,
      String diff,
      String classType,
      int decile) {
    double hp = stageHp(spec, diff);
    double critCap = theoreticalCritCeiling(decile, classType);
    double traversalSec = (spec.shortestDistance() / MOVE_SPEED) * (1.02 + rng.nextDouble() * 0.08);
    double fightSec = 1.5 + rng.nextDouble() * 2.5;
    long clearMs = Math.round((traversalSec + fightSec) * 1000.0);
    double totalDmg =
        rng.nextBoolean() ? hp * (1.01 + rng.nextDouble() * 0.04) : hp * (0.55 + rng.nextDouble() * 0.30);
    double maxHit = critCap * (1.6 + rng.nextDouble() * 3.5);
    int casts = 3 + rng.nextInt(5);
    return new L118StageClearSample_PR1487(
        runId, acct, spec.stageId(), diff, classType, decile, clearMs, totalDmg, hp, maxHit,
        critCap, casts, MOVE_SPEED, spec.roomCount());
  }

  private static L118StageClearSample_PR1487 generateCrossRoomSkipCheat(
      Random rng,
      String runId,
      long acct,
      StageSpec spec,
      String diff,
      String classType,
      int decile) {
    double hp = stageHp(spec, diff);
    double critCap = theoreticalCritCeiling(decile, classType);
    double minPhysicalSec = (spec.shortestDistance() / MOVE_SPEED) * 0.92;
    long clearMs = Math.max(1500L, Math.round(minPhysicalSec * (0.35 + rng.nextDouble() * 0.45) * 1000.0));
    double totalDmg = hp * (0.32 + rng.nextDouble() * 0.38);
    double maxHit = critCap * (0.75 + rng.nextDouble() * 0.20);
    int casts = 6 + rng.nextInt(8);
    return new L118StageClearSample_PR1487(
        runId, acct, spec.stageId(), diff, classType, decile, clearMs, totalDmg, hp, maxHit,
        critCap, casts, MOVE_SPEED, 1);
  }

  private static Map<GroundTruth, int[]> tallyRunConfusion(
      List<L118OutlierVerdict> verdicts, Map<String, GroundTruth> truthMap) {
    Map<GroundTruth, int[]> counts = new HashMap<>();
    for (GroundTruth gt : GroundTruth.values()) {
      counts.put(gt, new int[2]);
    }
    for (L118OutlierVerdict v : verdicts) {
      int[] pair = counts.get(truthMap.get(v.runId()));
      pair[1]++;
      if (v.flagged()) {
        pair[0]++;
      }
    }
    return counts;
  }

  private static Map<GroundTruth, int[]> tallyAccountConfusion(
      List<L118AccountAuditRow> rows, Map<Long, GroundTruth> truthMap) {
    Map<GroundTruth, int[]> counts = new HashMap<>();
    for (GroundTruth gt : GroundTruth.values()) {
      counts.put(gt, new int[2]);
    }
    for (L118AccountAuditRow row : rows) {
      int[] pair = counts.get(truthMap.get(row.accountId()));
      pair[1]++;
      if (row.accountFlagged()) {
        pair[0]++;
      }
    }
    return counts;
  }

  private static double rate(int[] pair) {
    return pair[1] == 0 ? 0.0 : (double) pair[0] / pair[1];
  }
}
