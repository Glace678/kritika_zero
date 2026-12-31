// 【模块职责】验证 L118 只读分层稳健统计学副本取证引擎的数值精度、物理下界、三类外挂召回率、顶配误报率与扫描性能。
// 【上游入口与下游输出】独立 Java 主入口单测，输入固定随机种子 10,000 条模拟样本，输出指标与审计证据表样例。
// 【线程模型与不变量】纯内存隔离测试，零数据库写入与零网络依赖，可重复稳定复现。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L118 任意类后编译并运行本类确认全部断言通过。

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

public final class L118StageClearOutlierDetectorTest_PR1487 {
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

  private L118StageClearOutlierDetectorTest_PR1487() {}

  public static void main(String[] args) {
    verifyMathPrimitives();
    verifyStageTraversalBounds();
    verifyZeroVarianceAndEmptyInputs();
    verifyTenThousandSampleSimulation();
    System.out.println("L118StageClearOutlierDetectorTest_PR1487 PASSED (" + assertions + " assertions)");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }

  private static void verifyMathPrimitives() {
    double[] vals = {10.0, 12.0, 11.0, 1000.0, 11.5};
    double med = L118ForensicsMath.median(vals);
    check(Math.abs(med - 11.5) < 1e-9, "median ignores extreme outlier");

    double mad = L118ForensicsMath.scaledMad(vals, med, 0.01);
    check(mad > 0.5 && mad < 2.0, "scaled MAD remains robust despite outlier: " + mad);

    double cdfZero = L118ForensicsMath.standardNormalCdf(0.0);
    check(Math.abs(cdfZero - 0.5) < 1e-6, "Phi(0) == 0.5: " + cdfZero);

    double cdfP01 = L118ForensicsMath.standardNormalCdf(-L118ForensicsMath.NORMAL_P01_Z);
    check(Math.abs(cdfP01 - 0.001) < 1e-5, "Phi(-3.0902) ~= 0.001: " + cdfP01);

    // Exact Fisher identity for k = 1 (df = 2): P(X^2_2 >= -2 ln(p)) == p
    double pSingle = 0.0025;
    double chi1 = L118ForensicsMath.fisherStatistic(new double[] {pSingle}, 1);
    double combined1 = L118ForensicsMath.chiSquareUpperTailEvenDf(chi1, 1);
    check(Math.abs(combined1 - pSingle) < 1e-12, "Fisher k=1 exact identity: " + combined1);

    // Exact Fisher identity for k = 2 (df = 4): P(X^2_4 >= x) = exp(-x/2) * (1 + x/2)
    double[] pTwo = {0.001, 0.001};
    double chi2 = L118ForensicsMath.fisherStatistic(pTwo, 2);
    double expected2 = Math.exp(-0.5 * chi2) * (1.0 + 0.5 * chi2);
    double combined2 = L118ForensicsMath.chiSquareUpperTailEvenDf(chi2, 2);
    check(Math.abs(combined2 - expected2) < 1e-12, "Fisher k=2 exact identity: " + combined2);
    check(combined2 < 1e-4, "Fisher k=2 with two P0.1 runs is highly significant: " + combined2);
  }

  private static void verifyStageTraversalBounds() {
    StageGraph graph = buildLinearStageGraph("TEST_LINEAR", 4, 100.0);
    double dist = L118StageTraversalBounds.shortestTraversalDistance(graph);
    check(Math.abs(dist - 300.0) < 1e-6, "4-room linear graph distance == 300.0, got " + dist);

    long minMs = L118StageTraversalBounds.minPhysicalTraversalMs(dist, 12.0, 0.92);
    check(minMs == 23000L, "min physical traversal ms == 23000, got " + minMs);

    check(L118StageTraversalBounds.shortestTraversalDistance(null) == 0.0, "null graph -> 0.0");
  }

  private static void verifyZeroVarianceAndEmptyInputs() {
    L118StageClearOutlierDetector detector = new L118StageClearOutlierDetector();
    L118StageClearOutlierDetector.AuditReport empty = detector.analyze(List.of(), Map.of());
    check(empty.baselines().isEmpty() && empty.verdicts().isEmpty(), "empty input returns empty");

    List<L118StageClearSample_PR1487> identical = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      identical.add(
          new L118StageClearSample_PR1487(
              "flat-" + i,
              1000L + i,
              "STAGE_FLAT",
              "MASTER",
              "WARRIOR",
              5,
              60000L,
              5_000_000.0,
              5_000_000.0,
              400_000.0,
              500_000.0,
              40,
              MOVE_SPEED,
              4));
    }
    L118StageClearOutlierDetector.AuditReport flatReport = detector.analyze(identical, Map.of());
    check(flatReport.baselines().size() == 1, "single bucket baseline created");
    L118BucketBaseline baseline = flatReport.baselines().values().iterator().next();
    check(
        baseline.madLogClearTime() >= detector.config().minMadLogClearTime(),
        "zero-variance MAD floored");
    for (L118OutlierVerdict v : flatReport.verdicts()) {
      check(!v.flagged(), "identical legitimate runs not flagged");
      check(Double.isFinite(v.modifiedZLogClearTime()), "Z-score is finite");
    }
  }

  private static void verifyTenThousandSampleSimulation() {
    Map<String, StageSpec> specs = buildStageSpecs();
    Map<String, StageGraph> graphs = new LinkedHashMap<>();
    for (StageSpec spec : specs.values()) {
      graphs.put(spec.stageId(), spec.graph());
    }

    List<L118StageClearSample_PR1487> samples = new ArrayList<>(10_000);
    Map<String, GroundTruth> runTruth = new HashMap<>(16_384);
    Map<Long, GroundTruth> accountTruth = new HashMap<>(4096);
    generateTenThousandDataset(specs, samples, runTruth, accountTruth);
    check(samples.size() == 10_000, "dataset size == 10,000, got " + samples.size());

    L118StageClearOutlierDetector detector = new L118StageClearOutlierDetector();
    // Single warmup pass for JIT stability, then timed full 10,000-sample scan.
    detector.analyze(samples, graphs);
    L118StageClearOutlierDetector.AuditReport report = detector.analyze(samples, graphs);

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
        "=== L118 10,000-Sample Forensic Benchmark ===%n"
            + "Buckets: %d | Samples: %d | Accounts: %d | Scan Time: %.2f ms%n"
            + "Run Recall  -> 1.8x-3x DmgMult: %.2f%% | No-CD InstantKill: %.2f%% | CrossRoomSkip: %.2f%%%n"
            + "Acct Recall -> 1.8x-3x DmgMult: %.2f%% | No-CD InstantKill: %.2f%% | CrossRoomSkip: %.2f%%%n"
            + "Run FPR     -> Top-Geared Speedrunner: %.3f%% | Regular Legit: %.3f%%%n"
            + "Acct FPR    -> Top-Geared Speedrunner: %.3f%%%n%n",
        report.baselines().size(),
        report.verdicts().size(),
        report.accountAuditRows().size(),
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

    System.out.println("=== Top 10 Auditable Account Evidence Rows ===");
    System.out.println(report.formatEvidenceTable(10));

    check(recallDmgMult >= 0.97, "1.8x-3x damage multiplier run recall >= 97%: " + recallDmgMult);
    check(recallNoCd >= 0.97, "no-CD instant-kill run recall >= 97%: " + recallNoCd);
    check(recallCrossRoom >= 0.97, "cross-room skip run recall >= 97%: " + recallCrossRoom);
    check(acctRecallDmgMult >= 0.97, "1.8x-3x damage multiplier account recall >= 97%");
    check(acctRecallNoCd >= 0.97, "no-CD instant-kill account recall >= 97%");
    check(acctRecallCrossRoom >= 0.97, "cross-room skip account recall >= 97%");
    check(fprTopSpeed <= 0.005, "top-geared speedrunner run FPR <= 0.5%: " + fprTopSpeed);
    check(acctFprTopSpeed <= 0.005, "top-geared speedrunner account FPR <= 0.5%: " + acctFprTopSpeed);
    check(fprRegular <= 0.005, "regular legit run FPR <= 0.5%: " + fprRegular);
    check(elapsedMs <= 100.0, "10,000-sample scan time <= 100 ms, got " + elapsedMs);

    verifyFisherRows(report.accountAuditRows(), accountTruth);
  }

  private static void verifyFisherRows(
      List<L118AccountAuditRow> rows, Map<Long, GroundTruth> accountTruth) {
    int fisherVerified = 0;
    for (L118AccountAuditRow row : rows) {
      GroundTruth truth = accountTruth.get(row.accountId());
      if (truth == GroundTruth.CHEAT_DAMAGE_MULTIPLIER && row.p01LowCastRuns() >= 2) {
        check(row.fisherDegreesOfFreedom() == 2 * row.p01LowCastRuns(), "df == 2k");
        check(row.fisherCombinedPValue() < 1e-4, "Fisher combined p-value < 1e-4 for multi-run cheat");
        fisherVerified++;
      }
    }
    check(fisherVerified >= 50, "verified >= 50 multi-run Fisher cheat accounts: " + fisherVerified);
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
              sectorId,
              stageId + "_MAP_" + i,
              isBoss,
              0.0,
              null,
              gates,
              List.of(),
              Map.of(),
              null));
    }
    return new StageGraph(
        "synthetic",
        stageId,
        "DUNGEON",
        "NORMAL",
        70,
        "S0",
        0,
        32,
        300,
        0.0,
        0,
        Set.of(),
        Map.of(),
        Map.of(),
        Set.of("MASTER", "MYTH"),
        sectors,
        links);
  }

  private static void generateTenThousandDataset(
      Map<String, StageSpec> specs,
      List<L118StageClearSample_PR1487> samples,
      Map<String, GroundTruth> runTruth,
      Map<Long, GroundTruth> accountTruth) {
    Random rng = new Random(FIXED_SEED);
    long nextAccountId = 10_000L;
    int runSeq = 0;

    // 1. 7,600 regular legit runs (1,520 accounts x 5 runs, deciles 1..9)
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

    // 2. 1,500 top-geared legitimate speedrunner runs (300 accounts x 5 runs, decile 10)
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

    // 3. 300 subtle 1.8x-3.0x damage multiplier cheat runs (60 accounts x 5 runs)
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

    // 4. 300 no-CD instant-kill cheat runs (60 accounts x 5 runs)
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

    // 5. 300 cross-room skip cheat runs (60 accounts x 5 runs)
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
    // Half of subtle multiplier cheaters keep single-hit below critCap via multi-hit skills.
    double hitRatio = rng.nextBoolean() ? (0.90 + rng.nextDouble() * 0.12) : (1.12 + rng.nextDouble() * 0.65);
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
    double totalDmg = rng.nextBoolean() ? hp * (1.01 + rng.nextDouble() * 0.04) : hp * (0.55 + rng.nextDouble() * 0.30);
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
