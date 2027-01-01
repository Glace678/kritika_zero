// 【模块职责】验证 L118StrictFisherAccountAggregator 单局软信号零误报、多局 Fisher 门控触发、硬违规即刻拦截与万条重聚合性能。
// 【上游入口与下游输出】独立 Java 主入口单测，消费构造判定与万条模拟样本判定，校验账号级输出与耗时。
// 【线程模型与不变量】纯内存隔离测试，零数据库写入与零网络依赖，固定随机种子可稳定复现。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L118StrictFisherAccountAggregator 后必须编译并运行本测试确认全部断言通过。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.world.stage.StageGraph;

public final class L118StrictFisherAccountAggregatorTest {
  private static final long FIXED_SEED = 2026118L;
  private static final String[] STAGES = {"STAGE_ABYSS_01", "STAGE_CITADEL_02", "STAGE_SANCTUM_03"};
  private static final String[] DIFFICULTIES = {"MASTER", "MYTH"};
  private static final String[] CLASSES = {"WARRIOR", "ROGUE", "MAGE"};
  private static final double MOVE_SPEED = 12.0;
  private static final L118StageClearSample_PR1487.BucketKey DEFAULT_BUCKET =
      new L118StageClearSample_PR1487.BucketKey("STAGE_ABYSS_01", "MYTH", "WARRIOR", 10);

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

  private L118StrictFisherAccountAggregatorTest() {}

  public static void main(String[] args) {
    verifySingleRunPureP01LowCastZeroFalsePositive();
    verifyMultiRunFisherTrigger();
    verifySingleRunHardViolationsImmediateFlag();
    verifyConfigValidationAndOrdering();
    verifyTenThousandVerdictBenchmark();
    System.out.println(
        "L118StrictFisherAccountAggregatorTest PASSED (" + assertions + " assertions)");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }

  private static void verifySingleRunPureP01LowCastZeroFalsePositive() {
    List<L118OutlierVerdict> verdicts = new ArrayList<>();
    verdicts.add(softP01Verdict("run-1", 1001L, 0.0004));
    for (int i = 2; i <= 5; i++) {
      verdicts.add(cleanVerdict("run-" + i, 1001L));
    }

    // minFisherRuns = 2, threshold = 1e-4
    L118StrictFisherAccountAggregator gate2 =
        new L118StrictFisherAccountAggregator(
            new L118StrictFisherAccountAggregator.GateConfig(2, 1.0e-4));
    List<L118AccountAuditRow> rows2 = gate2.aggregate(verdicts);
    check(rows2.size() == 1, "single account aggregated for minFisherRuns=2");
    L118AccountAuditRow row2 = rows2.get(0);
    check(!row2.accountFlagged(), "single pure P0.1+LowCast must not flag (minFisherRuns=2)");
    check("CLEAN".equals(row2.primarySuspectCategory()), "category must be CLEAN");
    check(row2.flaggedRuns() == 0, "hardFlaggedRuns must be 0");
    check(row2.p01LowCastRuns() == 1, "p01LowCastRuns audit trail retained == 1");
    check(row2.fisherDegreesOfFreedom() == 2, "df == 2 for 1 soft run");
    check(row2.triggeredReasons().isEmpty(), "soft reason must not enter triggeredReasons");

    // L118AuditProbe exact reproduction: minFisherRuns = 3, threshold = 1e-6
    L118StrictFisherAccountAggregator gate3 =
        new L118StrictFisherAccountAggregator(
            new L118StrictFisherAccountAggregator.GateConfig(3, 1.0e-6));
    L118AccountAuditRow row3 = gate3.aggregate(verdicts).get(0);
    check(!row3.accountFlagged(), "single pure P0.1+LowCast must not flag (minFisherRuns=3)");
    check("CLEAN".equals(row3.primarySuspectCategory()), "category CLEAN under minFisherRuns=3");
    check(row3.p01LowCastRuns() == 1, "p01LowCastRuns == 1 under minFisherRuns=3");

    // 2 soft runs under minFisherRuns = 3 must still remain CLEAN
    List<L118OutlierVerdict> twoSoftRuns = new ArrayList<>(verdicts);
    twoSoftRuns.set(1, softP01Verdict("run-2", 1001L, 0.0003));
    L118AccountAuditRow rowTwoUnderGate3 = gate3.aggregate(twoSoftRuns).get(0);
    check(!rowTwoUnderGate3.accountFlagged(), "2 soft runs under minFisherRuns=3 stays CLEAN");
    check("CLEAN".equals(rowTwoUnderGate3.primarySuspectCategory()), "2 soft runs -> CLEAN");
    check(rowTwoUnderGate3.p01LowCastRuns() == 2, "p01LowCastRuns == 2");

    // 2 soft runs with weak p-values (combined p > 1e-4) must remain CLEAN
    List<L118OutlierVerdict> weakSoftRuns =
        List.of(
            softP01Verdict("w-1", 1002L, 0.05),
            softP01Verdict("w-2", 1002L, 0.05),
            cleanVerdict("w-3", 1002L));
    L118AccountAuditRow weakRow = gate2.aggregate(weakSoftRuns).get(0);
    check(!weakRow.accountFlagged(), "weak combined p-value must not trigger Fisher gate");
    check("CLEAN".equals(weakRow.primarySuspectCategory()), "weak combined p-value -> CLEAN");
  }

  private static void verifyMultiRunFisherTrigger() {
    List<L118OutlierVerdict> twoRunCheat =
        List.of(
            softP01Verdict("c-1", 2001L, 0.0008),
            softP01Verdict("c-2", 2001L, 0.0009),
            cleanVerdict("c-3", 2001L),
            cleanVerdict("c-4", 2001L),
            cleanVerdict("c-5", 2001L));

    L118StrictFisherAccountAggregator gate2 =
        new L118StrictFisherAccountAggregator(L118StageClearOutlierDetector.Config.defaults());
    L118AccountAuditRow row2 = gate2.aggregate(twoRunCheat).get(0);
    check(row2.accountFlagged(), "2 P0.1+LowCast runs with p<=1e-4 must flag");
    check(
        "DAMAGE_MULTIPLIER".equals(row2.primarySuspectCategory()),
        "multi-run Fisher trigger classified as DAMAGE_MULTIPLIER");
    check(row2.flaggedRuns() == 0, "no hard violation -> flaggedRuns == 0");
    check(row2.p01LowCastRuns() == 2, "p01LowCastRuns == 2");
    check(row2.fisherDegreesOfFreedom() == 4, "df == 4");
    check(row2.fisherCombinedPValue() <= 1.0e-4, "combined p <= 1e-4: " + row2.fisherCombinedPValue());
    check(row2.fisherChiSquare() > 25.0, "chi2 populated: " + row2.fisherChiSquare());
    check(
        row2.triggeredReasons()
            .equals(Set.of(L118OutlierVerdict.FlagReason.ROBUST_CLEAR_TIME_P01_LOW_CASTS)),
        "ROBUST_CLEAR_TIME_P01_LOW_CASTS included only when fisherTriggered");

    List<L118OutlierVerdict> threeRunCheat =
        List.of(
            softP01Verdict("c3-1", 2002L, 0.0005),
            softP01Verdict("c3-2", 2002L, 0.0006),
            softP01Verdict("c3-3", 2002L, 0.0004),
            cleanVerdict("c3-4", 2002L),
            cleanVerdict("c3-5", 2002L));
    L118StrictFisherAccountAggregator gate3 =
        new L118StrictFisherAccountAggregator(
            new L118StrictFisherAccountAggregator.GateConfig(3, 1.0e-6));
    L118AccountAuditRow row3 = gate3.aggregate(threeRunCheat).get(0);
    check(row3.accountFlagged(), "3 P0.1+LowCast runs under minFisherRuns=3 must flag");
    check("DAMAGE_MULTIPLIER".equals(row3.primarySuspectCategory()), "3-run -> DAMAGE_MULTIPLIER");
    check(row3.fisherDegreesOfFreedom() == 6, "df == 6");
    check(row3.fisherCombinedPValue() <= 1.0e-6, "combined p <= 1e-6");
  }

  private static void verifySingleRunHardViolationsImmediateFlag() {
    L118StrictFisherAccountAggregator aggregator = new L118StrictFisherAccountAggregator();

    L118AccountAuditRow traversal =
        aggregator
            .aggregate(
                List.of(
                    hardVerdict(
                        "h-1",
                        3001L,
                        EnumSet.of(L118OutlierVerdict.FlagReason.PHYSICAL_TRAVERSAL_BREACH),
                        false),
                    cleanVerdict("h-2", 3001L)))
            .get(0);
    check(traversal.accountFlagged(), "single PHYSICAL_TRAVERSAL_BREACH flags immediately");
    check(traversal.flaggedRuns() == 1, "traversal hardFlaggedRuns == 1");
    check("CROSS_ROOM_SKIP".equals(traversal.primarySuspectCategory()), "CROSS_ROOM_SKIP");

    L118AccountAuditRow conservation =
        aggregator
            .aggregate(
                List.of(
                    hardVerdict(
                        "h-3",
                        3002L,
                        EnumSet.of(L118OutlierVerdict.FlagReason.DAMAGE_CONSERVATION_BREACH),
                        false)))
            .get(0);
    check(conservation.accountFlagged(), "single DAMAGE_CONSERVATION_BREACH flags immediately");
    check(
        "DAMAGE_CONSERVATION_ANOMALY".equals(conservation.primarySuspectCategory()),
        "DAMAGE_CONSERVATION_ANOMALY");

    L118AccountAuditRow crit =
        aggregator
            .aggregate(
                List.of(
                    hardVerdict(
                        "h-4",
                        3003L,
                        EnumSet.of(L118OutlierVerdict.FlagReason.THEORETICAL_CRIT_CEILING_BREACH),
                        false)))
            .get(0);
    check(crit.accountFlagged(), "single THEORETICAL_CRIT_CEILING_BREACH flags immediately");
    check("DAMAGE_MULTIPLIER".equals(crit.primarySuspectCategory()), "crit -> DAMAGE_MULTIPLIER");

    L118AccountAuditRow dps =
        aggregator
            .aggregate(
                List.of(
                    hardVerdict(
                        "h-5",
                        3004L,
                        EnumSet.of(L118OutlierVerdict.FlagReason.ROBUST_DPS_OUTLIER),
                        false)))
            .get(0);
    check(dps.accountFlagged(), "single ROBUST_DPS_OUTLIER flags immediately");
    check("DAMAGE_MULTIPLIER".equals(dps.primarySuspectCategory()), "dps -> DAMAGE_MULTIPLIER");

    // Hard violation + single soft P0.1+LowCast below Fisher gate: soft reason stays excluded
    L118AccountAuditRow mixed =
        aggregator
            .aggregate(
                List.of(
                    hardVerdict(
                        "h-6",
                        3005L,
                        EnumSet.of(
                            L118OutlierVerdict.FlagReason.DAMAGE_CONSERVATION_BREACH,
                            L118OutlierVerdict.FlagReason.ROBUST_CLEAR_TIME_P01_LOW_CASTS),
                        true)))
            .get(0);
    check(mixed.accountFlagged(), "hard+soft single run flags immediately");
    check(mixed.flaggedRuns() == 1 && mixed.p01LowCastRuns() == 1, "counts tracked separately");
    check(
        mixed.triggeredReasons()
            .equals(Set.of(L118OutlierVerdict.FlagReason.DAMAGE_CONSERVATION_BREACH)),
        "soft reason excluded when fisherTriggered is false");
    check(
        "DAMAGE_CONSERVATION_ANOMALY".equals(mixed.primarySuspectCategory()),
        "category uses only triggered reasons when fisherTriggered is false");
  }

  private static void verifyConfigValidationAndOrdering() {
    check(
        L118StrictFisherAccountAggregator.aggregate(
                List.of(), L118StageClearOutlierDetector.Config.defaults())
            .isEmpty(),
        "empty verdicts returns empty list");
    check(
        L118StrictFisherAccountAggregator.isHardViolation(
            L118OutlierVerdict.FlagReason.PHYSICAL_TRAVERSAL_BREACH),
        "PHYSICAL_TRAVERSAL_BREACH is hard");
    check(
        !L118StrictFisherAccountAggregator.isHardViolation(
            L118OutlierVerdict.FlagReason.ROBUST_CLEAR_TIME_P01_LOW_CASTS),
        "ROBUST_CLEAR_TIME_P01_LOW_CASTS is soft");

    boolean threwMinRuns = false;
    try {
      new L118StrictFisherAccountAggregator.GateConfig(0, 1.0e-4);
    } catch (IllegalArgumentException expected) {
      threwMinRuns = true;
    }
    check(threwMinRuns, "minFisherRuns < 1 rejected");

    boolean threwThreshold = false;
    try {
      new L118StrictFisherAccountAggregator.GateConfig(2, 1.0);
    } catch (IllegalArgumentException expected) {
      threwThreshold = true;
    }
    check(threwThreshold, "fisherPValueThreshold >= 1 rejected");

    List<L118OutlierVerdict> unsorted =
        List.of(
            cleanVerdict("o-1", 5003L),
            hardVerdict(
                "o-2", 5002L, EnumSet.of(L118OutlierVerdict.FlagReason.ROBUST_DPS_OUTLIER), false),
            softP01Verdict("o-3", 5001L, 0.0005),
            softP01Verdict("o-4", 5001L, 0.0005));
    List<L118AccountAuditRow> ordered = new L118StrictFisherAccountAggregator().aggregate(unsorted);
    check(ordered.get(0).accountId() == 5001L, "flagged with smaller fisherP sorts first");
    check(ordered.get(1).accountId() == 5002L, "flagged hard violation sorts second");
    check(ordered.get(2).accountId() == 5003L, "clean account sorts last");
  }

  private static void verifyTenThousandVerdictBenchmark() {
    Map<String, StageSpec> specs = buildStageSpecs();
    Map<String, StageGraph> graphs = new LinkedHashMap<>();
    for (StageSpec spec : specs.values()) {
      graphs.put(spec.stageId(), spec.graph());
    }
    List<L118StageClearSample_PR1487> samples = new ArrayList<>(10_000);
    Map<Long, GroundTruth> accountTruth = new HashMap<>(4096);
    generateTenThousandDataset(specs, samples, accountTruth);
    check(samples.size() == 10_000, "benchmark dataset size == 10,000");

    L118StageClearOutlierDetector detector = new L118StageClearOutlierDetector();
    L118StageClearOutlierDetector.AuditReport report = detector.analyze(samples, graphs);
    List<L118OutlierVerdict> verdicts = report.verdicts();

    L118StrictFisherAccountAggregator aggregator =
        new L118StrictFisherAccountAggregator(detector.config());
    // Warmup JIT before timing 10,000-verdict re-aggregation.
    for (int i = 0; i < 5; i++) {
      aggregator.aggregate(verdicts);
    }
    long startNanos = System.nanoTime();
    List<L118AccountAuditRow> strictRows = aggregator.aggregate(verdicts);
    double elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0;

    Map<GroundTruth, int[]> counts = tallyAccountConfusion(strictRows, accountTruth);
    double recallDmgMult = rate(counts.get(GroundTruth.CHEAT_DAMAGE_MULTIPLIER));
    double recallNoCd = rate(counts.get(GroundTruth.CHEAT_NO_CD_INSTANT_KILL));
    double recallCrossRoom = rate(counts.get(GroundTruth.CHEAT_CROSS_ROOM_SKIP));
    double fprTopSpeed = rate(counts.get(GroundTruth.LEGIT_TOP_SPEEDRUNNER));
    double fprRegular = rate(counts.get(GroundTruth.LEGIT_REGULAR));

    System.out.printf(
        Locale.US,
        "=== L118StrictFisherAccountAggregator 10,000-Verdict Benchmark ===%n"
            + "Verdicts: %d | Accounts: %d | Re-aggregate Time: %.3f ms%n"
            + "Acct Recall -> DmgMult: %.2f%% | No-CD: %.2f%% | CrossRoom: %.2f%%%n"
            + "Acct FPR    -> Top-Speedrunner: %.3f%% | Regular: %.3f%%%n",
        verdicts.size(),
        strictRows.size(),
        elapsedMs,
        recallDmgMult * 100.0,
        recallNoCd * 100.0,
        recallCrossRoom * 100.0,
        fprTopSpeed * 100.0,
        fprRegular * 100.0);

    check(recallDmgMult >= 0.97, "strict aggregator DmgMult recall >= 97%: " + recallDmgMult);
    check(recallNoCd >= 0.97, "strict aggregator No-CD recall >= 97%: " + recallNoCd);
    check(recallCrossRoom >= 0.97, "strict aggregator CrossRoom recall >= 97%: " + recallCrossRoom);
    check(fprTopSpeed <= 0.005, "strict aggregator top-speedrunner FPR <= 0.5%: " + fprTopSpeed);
    check(fprRegular <= 0.005, "strict aggregator regular FPR <= 0.5%: " + fprRegular);
    check(elapsedMs < 5.0, "10,000-verdict re-aggregation overhead < 5 ms, got " + elapsedMs);
  }

  private static L118OutlierVerdict cleanVerdict(String runId, long accountId) {
    return new L118OutlierVerdict(
        runId, accountId, DEFAULT_BUCKET, 60_000L, 25_000L, 0.1, 0.2, 0.0, 0.54, 1.02, 0.85,
        false, false, Set.of());
  }

  private static L118OutlierVerdict softP01Verdict(String runId, long accountId, double pValue) {
    return new L118OutlierVerdict(
        runId,
        accountId,
        DEFAULT_BUCKET,
        42_000L,
        25_000L,
        -3.4,
        2.1,
        -2.2,
        pValue,
        1.02,
        0.92,
        true,
        true,
        EnumSet.of(L118OutlierVerdict.FlagReason.ROBUST_CLEAR_TIME_P01_LOW_CASTS));
  }

  private static L118OutlierVerdict hardVerdict(
      String runId,
      long accountId,
      Set<L118OutlierVerdict.FlagReason> reasons,
      boolean inP01LowCast) {
    double pValue = inP01LowCast ? 0.0005 : 0.40;
    return new L118OutlierVerdict(
        runId, accountId, DEFAULT_BUCKET, 20_000L, 25_000L, -3.5, 5.0, -2.5, pValue, 0.60, 1.50,
        inP01LowCast, true, reasons);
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
        "synthetic", stageId, "DUNGEON", "NORMAL", 70, "S0", 0, 32, 300, 0.0, 0, Set.of(),
        Map.of(), Map.of(), Set.of("MASTER", "MYTH"), sectors, links);
  }

  private static void generateTenThousandDataset(
      Map<String, StageSpec> specs,
      List<L118StageClearSample_PR1487> samples,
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
        samples.add(generateLegitSample(rng, "R" + (++runSeq), acct, spec, diff, classType, decile, false));
      }
    }
    for (int a = 0; a < 300; a++) {
      long acct = nextAccountId++;
      accountTruth.put(acct, GroundTruth.LEGIT_TOP_SPEEDRUNNER);
      String classType = CLASSES[a % CLASSES.length];
      for (int r = 0; r < 5; r++) {
        StageSpec spec = specs.get(STAGES[(a + r) % STAGES.length]);
        String diff = DIFFICULTIES[(a + r) % DIFFICULTIES.length];
        samples.add(generateLegitSample(rng, "R" + (++runSeq), acct, spec, diff, classType, 10, true));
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
        samples.add(generateDamageMultCheat(rng, "R" + (++runSeq), acct, spec, diff, classType, decile, mult));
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
        samples.add(generateNoCdCheat(rng, "R" + (++runSeq), acct, spec, diff, classType, decile));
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
        samples.add(generateCrossRoomSkipCheat(rng, "R" + (++runSeq), acct, spec, diff, classType, decile));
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

  private static L118StageClearSample_PR1487 generateLegitSample(
      Random rng, String runId, long acct, StageSpec spec, String diff,
      String classType, int decile, boolean topSpeedrunner) {
    double hp = stageHp(spec, diff);
    double dps = baseCombatDps(decile, classType);
    double critCap = dps * 2.8;
    double traversalSec = (spec.shortestDistance() / MOVE_SPEED) * (topSpeedrunner ? 1.04 : 1.15);
    double fightSec = hp / dps;
    long clearMs = Math.max(1000L, Math.round((traversalSec + fightSec) * Math.exp(rng.nextGaussian() * 0.055) * 1000.0));
    double totalDmg = hp * (1.01 + rng.nextDouble() * 0.06);
    double maxHit = critCap * (0.72 + rng.nextDouble() * 0.26);
    int baseCasts = Math.max(12, (int) Math.round(fightSec * 1.25));
    int casts = Math.max(8, (int) Math.round(baseCasts * (0.92 + rng.nextDouble() * 0.16)));
    return new L118StageClearSample_PR1487(
        runId, acct, spec.stageId(), diff, classType, decile, clearMs, totalDmg, hp, maxHit,
        critCap, casts, MOVE_SPEED, spec.roomCount());
  }

  private static L118StageClearSample_PR1487 generateDamageMultCheat(
      Random rng, String runId, long acct, StageSpec spec, String diff,
      String classType, int decile, double mult) {
    double hp = stageHp(spec, diff);
    double dps = baseCombatDps(decile, classType);
    double critCap = dps * 2.8;
    double traversalSec = (spec.shortestDistance() / MOVE_SPEED) * (1.05 + rng.nextDouble() * 0.08);
    double fightSec = hp / (dps * mult);
    long clearMs = Math.max(1000L, Math.round((traversalSec + fightSec) * Math.exp(rng.nextGaussian() * 0.04) * 1000.0));
    double totalDmg = hp * (1.01 + rng.nextDouble() * 0.05);
    double hitRatio = rng.nextBoolean() ? (0.90 + rng.nextDouble() * 0.12) : (1.12 + rng.nextDouble() * 0.65);
    int legitCasts = Math.max(12, (int) Math.round((hp / dps) * 1.25));
    int casts = Math.max(4, (int) Math.round((legitCasts / mult) * (0.88 + rng.nextDouble() * 0.16)));
    return new L118StageClearSample_PR1487(
        runId, acct, spec.stageId(), diff, classType, decile, clearMs, totalDmg, hp,
        critCap * hitRatio, critCap, casts, MOVE_SPEED, spec.roomCount());
  }

  private static L118StageClearSample_PR1487 generateNoCdCheat(
      Random rng, String runId, long acct, StageSpec spec, String diff, String classType, int decile) {
    double hp = stageHp(spec, diff);
    double critCap = baseCombatDps(decile, classType) * 2.8;
    double traversalSec = (spec.shortestDistance() / MOVE_SPEED) * (1.02 + rng.nextDouble() * 0.08);
    long clearMs = Math.round((traversalSec + 1.5 + rng.nextDouble() * 2.5) * 1000.0);
    double totalDmg = rng.nextBoolean() ? hp * (1.01 + rng.nextDouble() * 0.04) : hp * (0.55 + rng.nextDouble() * 0.30);
    return new L118StageClearSample_PR1487(
        runId, acct, spec.stageId(), diff, classType, decile, clearMs, totalDmg, hp,
        critCap * (1.6 + rng.nextDouble() * 3.5), critCap, 3 + rng.nextInt(5), MOVE_SPEED, spec.roomCount());
  }

  private static L118StageClearSample_PR1487 generateCrossRoomSkipCheat(
      Random rng, String runId, long acct, StageSpec spec, String diff, String classType, int decile) {
    double hp = stageHp(spec, diff);
    double critCap = baseCombatDps(decile, classType) * 2.8;
    double minPhysicalSec = (spec.shortestDistance() / MOVE_SPEED) * 0.92;
    long clearMs = Math.max(1500L, Math.round(minPhysicalSec * (0.35 + rng.nextDouble() * 0.45) * 1000.0));
    return new L118StageClearSample_PR1487(
        runId, acct, spec.stageId(), diff, classType, decile, clearMs,
        hp * (0.32 + rng.nextDouble() * 0.38), hp, critCap * (0.75 + rng.nextDouble() * 0.20),
        critCap, 6 + rng.nextInt(8), MOVE_SPEED, 1);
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
