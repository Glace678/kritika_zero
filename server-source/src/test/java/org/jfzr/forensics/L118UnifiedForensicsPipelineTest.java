// 【模块职责】验证 L118UnifiedForensicsPipeline 的只读 SQLite 降级路径、零写库边界、经验分桶、物理/伤害退化与万条混合基准。
// 【上游入口与下游输出】独立 main 入口构造临时 SQLite 快照与 10,000 条混合遥测样本；断言召回率 >= 97%、误报率 <= 0.5%、耗时 <= 100 ms。
// 【线程模型与不变量】单线程隔离回归测试；临时目录退出自动清理，不修改仓库任何存量文件或数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L118Unified* 任意类后必须编译并跑通本测试及原有三套 L118 单测。

package org.jfzr.forensics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.forensics.L118DamageConservationChecker.Status;
import org.jfzr.forensics.L118StageClearSample.TelemetryCompleteness;
import org.jfzr.forensics.L118StageTransitPhysicsBound.UnavailableReason;
import org.jfzr.forensics.L118UnifiedAuditReport.AccountEvidenceRow;
import org.jfzr.forensics.L118UnifiedAuditReport.SampleVerdict;
import org.jfzr.forensics.L118UnifiedAuditReport.SignalReason;
import org.jfzr.forensics.L118UnifiedAuditReport.VerdictSeverity;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageGraph.Endpoint;
import org.jfzr.world.stage.StageGraph.Gate;
import org.jfzr.world.stage.StageGraph.Link;
import org.jfzr.world.stage.StageGraph.Point;
import org.jfzr.world.stage.StageGraph.Sector;
import org.jfzr.world.stage.StageGraph.Vector;
import org.jfzr.world.stage.WaveDependencies;

public final class L118UnifiedForensicsPipelineTest {
  private static final long FIXED_SEED = 202611801L;
  private static final String[] STAGES = {"STAGE_ABYSS_01", "STAGE_CITADEL_02", "STAGE_SANCTUM_03"};
  private static final String[] DIFFICULTIES = {"MASTER", "MYTH"};
  private static final int[] CLASSES = {1, 2, 3};
  private static final Vector FORWARD = new Vector(1.0, 0.0, 0.0);
  private static final WaveDependencies EMPTY_DEPS =
      new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of());
  // limit() = 8.0 * 1.5 * 1.4 + 4.0 = 20.8 u/s
  private static final Authority MAX_AUTHORITY = new Authority(8.0, 1.5, 1.4, 4.0, 6.0, 0L);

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
      int roomCount,
      double roomSpan,
      double baseMonsterHp,
      long minClearMs,
      List<Long> minIntermediateSegMs) {}

  private static int assertions;

  private L118UnifiedForensicsPipelineTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l118-unified-pipeline-test-");
    try {
      verifyReadOnlySqliteSnapshotDegradationAndZeroWrite(tempDir);
      verifyPhysicsAndDamageFallbackAndMandatorySectorChecks();
      verifyEmpiricalDecileBucketingAndLegacyIsolation();
      verifyTenThousandMixedBenchmark();
      System.out.println("L118UnifiedForensicsPipelineTest PASSED (" + assertions + " assertions)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyReadOnlySqliteSnapshotDegradationAndZeroWrite(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("legacy_unified.db");
    seedLegacySqlite(dbPath);
    String shaBefore = sha256File(dbPath);

    StageGraph stg01 = buildLinearStageGraph("STG_01", 4, 100.0);
    L118UnifiedForensicsPipeline pipeline = new L118UnifiedForensicsPipeline();
    L118UnifiedAuditReport report =
        pipeline.analyzeSnapshot(dbPath, 100, Map.of("STG_01", stg01), MAX_AUTHORITY);

    String shaAfter = sha256File(dbPath);
    check(shaBefore.equals(shaAfter), "只读快照扫描前后 SQLite 文件 SHA-256 必须完全一致");
    check(report.verdicts().size() == 4, "应加载 3 条 commit + 1 条 wave_rank 共 4 条样本");
    check(report.fullTelemetryCount() == 0, "旧表快照不应包含 FULL_TELEMETRY");
    check(report.partialTelemetryCount() == 4, "旧表快照全部样本应为 PARTIAL_TELEMETRY");
    check(report.damageSkippedPartialCount() == 4, "所有旧表样本伤害校验均应 SKIPPED_PARTIAL_TELEMETRY");

    int physicsHardCount = 0;
    for (SampleVerdict v : report.verdicts()) {
      check(v.bucketKey().isUnbucketedLegacy(), "缺失战力的旧表样本必须归入 UNBUCKETED_LEGACY(0)");
      check(v.damageResult().status() == Status.SKIPPED_PARTIAL_TELEMETRY, "伤害校验应显式跳过");
      check(!v.damageResult().flagged(), "PARTIAL_TELEMETRY 不应触发任何伤害误报");
      check(v.zEffectiveDps().isEmpty(), "绝不可为旧表伪造 effectiveDps Z 值");
      check(v.zSkillCasts().isEmpty(), "绝不可为旧表伪造 skillCastCount Z 值");
      if (v.accountId() == 5002L) {
        check(v.hardViolation(), "1.2s 极速旧表记录应被物理拓扑下界捕获为硬违规");
        check(v.reasons().contains(SignalReason.PHYSICS_CLEAR_TIME_BREACH), "应报告物理总耗时违规");
        physicsHardCount++;
      } else {
        check(!v.flagged(), "正常旧表通关与含伪 DPS 的 wave_rank 均不应误报: acct=" + v.accountId());
      }
    }
    check(physicsHardCount == 1, "应精确捕获 1 条物理违规旧表记录");
    check(report.physicsDegradedCount() == 1, "无图谱的 MONSTER_WAVE 应显式记录物理降级");
  }

  private static void verifyPhysicsAndDamageFallbackAndMandatorySectorChecks() {
    L118UnifiedForensicsPipeline pipeline = new L118UnifiedForensicsPipeline();
    StageGraph validStage = buildLinearStageGraph("STG_VALID", 4, 100.0);
    StageGraph disconnected = buildDisconnectedStage("STG_BROKEN");

    // 1. Disconnected graph -> UNAVAILABLE fallback, no physics false positive; missing damage ref -> SKIPPED_MISSING_REFERENCE
    L118StageClearSample degradedSample =
        L118StageClearSample.full(
            2001L, "STG_BROKEN", "MASTER", 1, 50_000L, 45_000L, 1_000_000L, 50_000L, 30,
            List.of(10_000L, 10_000L), 0, null, null);
    // 2. Mandatory sector skip + segment speedhack even with padded clearTimeMs
    L118StageClearSample skipMandatory =
        L118StageClearSample.full(
            2002L, "STG_VALID", "MASTER", 1, 50_000L, 60_000L, 1_000_000L, 50_000L, 30,
            List.of(12_000L), 0, 1_000_000L, 100_000.0);
    L118StageClearSample segmentSpeedhack =
        L118StageClearSample.full(
            2003L, "STG_VALID", "MASTER", 1, 50_000L, 60_000L, 1_000_000L, 50_000L, 30,
            List.of(12_000L, 500L), 0, 1_000_000L, 100_000.0);

    L118UnifiedAuditReport report =
        pipeline.analyze(
            List.of(degradedSample, skipMandatory, segmentSpeedhack),
            Map.of("STG_VALID", validStage, "STG_BROKEN", disconnected),
            MAX_AUTHORITY);

    SampleVerdict v0 = report.verdicts().get(0);
    check(v0.physicsDegraded(), "断图应显式标记 physicsDegraded=true");
    check(
        v0.physicsVerdict().unavailableReason() == UnavailableReason.DISCONNECTED_GRAPH,
        "断图原因应为 DISCONNECTED_GRAPH");
    check(
        v0.damageResult().status() == Status.SKIPPED_MISSING_REFERENCE,
        "缺怪物 HP 与暴击上限参考值应返回 SKIPPED_MISSING_REFERENCE");
    check(!v0.flagged(), "双降级正常样本不应误报");
    check(report.damageSkippedMissingRefCount() == 1, "应统计 1 条 SKIPPED_MISSING_REFERENCE");

    SampleVerdict v1 = report.verdicts().get(1);
    check(v1.hardViolation(), "跳过必经扇区应为硬违规");
    check(v1.reasons().contains(SignalReason.PHYSICS_MANDATORY_SECTOR_MISSING), "应报必经扇区缺失");
    check(v1.reasons().contains(SignalReason.PHYSICS_SECTOR_HOPS_BREACH), "应报最小跳数不足");

    SampleVerdict v2 = report.verdicts().get(2);
    check(v2.hardViolation(), "单段跑图超速应为硬违规");
    check(v2.reasons().contains(SignalReason.PHYSICS_SEGMENT_TRANSIT_BREACH), "应报分段耗时违规");
  }

  private static void verifyEmpiricalDecileBucketingAndLegacyIsolation() {
    L118UnifiedForensicsPipeline pipeline = new L118UnifiedForensicsPipeline();
    List<L118StageClearSample> mixed = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      long cp = 10_000L + i * 5_000L;
      mixed.add(
          L118StageClearSample.full(
              3000L + i, "STG_DEC", "MASTER", 2, cp, 50_000L, 1_000_000L, 50_000L, 30,
              List.of(10_000L, 10_000L), 0, 1_000_000L, 100_000.0));
    }
    mixed.add(L118StageClearSample.partialLegacy(3999L, "STG_DEC", "MASTER", 2, 50_000L, "legacy"));

    L118UnifiedAuditReport report = pipeline.analyze(mixed, Map.of(), null);
    check(report.verdicts().get(0).bucketKey().combatPowerDecile() == 1, "最低战力应落入十分位 1");
    check(report.verdicts().get(19).bucketKey().combatPowerDecile() == 10, "最高战力应落入十分位 10");
    check(report.verdicts().get(20).bucketKey().isUnbucketedLegacy(), "无战力样本应隔离在分桶 0");
    check(report.baselines().size() == 11, "20 条战力样本产生 10 个十分位桶 + 1 个旧表桶共 11 桶");
  }

  private static void verifyTenThousandMixedBenchmark() {
    L118UnifiedForensicsPipeline pipeline = new L118UnifiedForensicsPipeline();
    Map<String, StageSpec> specs = buildStageSpecs();
    Map<String, StageGraph> graphs = new LinkedHashMap<>();
    for (StageSpec spec : specs.values()) {
      graphs.put(spec.stageId(), spec.graph());
    }

    List<L118StageClearSample> samples = new ArrayList<>(10_000);
    List<GroundTruth> runTruth = new ArrayList<>(10_000);
    Map<Long, GroundTruth> accountTruth = new HashMap<>(4096);
    generateTenThousandDataset(specs, samples, runTruth, accountTruth);
    check(samples.size() == 10_000, "基准样本数应为 10,000");

    // Warmup JIT for steady-state measurement, then timed full 10,000-sample scan
    for (int w = 0; w < 4; w++) {
      pipeline.analyze(samples, graphs, MAX_AUTHORITY);
    }
    L118UnifiedAuditReport report = pipeline.analyze(samples, graphs, MAX_AUTHORITY);

    Map<GroundTruth, int[]> runCounts = tallyRuns(report.verdicts(), runTruth);
    Map<GroundTruth, int[]> acctCounts = tallyAccounts(report.accountRows(), accountTruth);
    double recallDmg = rate(runCounts.get(GroundTruth.CHEAT_DAMAGE_MULTIPLIER));
    double recallNoCd = rate(runCounts.get(GroundTruth.CHEAT_NO_CD_INSTANT_KILL));
    double recallSkip = rate(runCounts.get(GroundTruth.CHEAT_CROSS_ROOM_SKIP));
    double acctRecallDmg = rate(acctCounts.get(GroundTruth.CHEAT_DAMAGE_MULTIPLIER));
    double acctRecallNoCd = rate(acctCounts.get(GroundTruth.CHEAT_NO_CD_INSTANT_KILL));
    double acctRecallSkip = rate(acctCounts.get(GroundTruth.CHEAT_CROSS_ROOM_SKIP));
    double fprTop = rate(runCounts.get(GroundTruth.LEGIT_TOP_SPEEDRUNNER));
    double acctFprTop = rate(acctCounts.get(GroundTruth.LEGIT_TOP_SPEEDRUNNER));
    double fprReg = rate(runCounts.get(GroundTruth.LEGIT_REGULAR));
    double elapsedMs = report.scanElapsedMs();

    System.out.printf(
        Locale.US,
        "=== L118 Unified 10,000-Sample Benchmark ===%n"
            + "Buckets: %d | Samples: %d | Accounts: %d | Scan Time: %.2f ms%n"
            + "Run Recall  -> 1.8x-3x DmgMult: %.2f%% | No-CD InstantKill: %.2f%% | CrossRoomSkip: %.2f%%%n"
            + "Acct Recall -> 1.8x-3x DmgMult: %.2f%% | No-CD InstantKill: %.2f%% | CrossRoomSkip: %.2f%%%n"
            + "Run FPR     -> Top-Geared Speedrunner: %.3f%% | Regular Legit: %.3f%%%n"
            + "Acct FPR    -> Top-Geared Speedrunner: %.3f%%%n%n",
        report.baselines().size(), report.verdicts().size(), report.accountRows().size(), elapsedMs,
        recallDmg * 100.0, recallNoCd * 100.0, recallSkip * 100.0,
        acctRecallDmg * 100.0, acctRecallNoCd * 100.0, acctRecallSkip * 100.0,
        fprTop * 100.0, fprReg * 100.0, acctFprTop * 100.0);
    String table = report.formatEvidenceTable(8);
    System.out.println(table);

    check(table.contains("Severity") && table.contains("HARD_VIOLATION"), "证据表应区分硬/软违规等级");
    check(recallDmg >= 0.97, "1.8x-3x 倍攻单局召回率 >= 97%: " + recallDmg);
    check(recallNoCd >= 0.97, "无 CD 秒杀单局召回率 >= 97%: " + recallNoCd);
    check(recallSkip >= 0.97, "跨房跳过单局召回率 >= 97%: " + recallSkip);
    check(acctRecallDmg >= 0.97, "1.8x-3x 倍攻账号召回率 >= 97%: " + acctRecallDmg);
    check(acctRecallNoCd >= 0.97, "无 CD 秒杀账号召回率 >= 97%: " + acctRecallNoCd);
    check(acctRecallSkip >= 0.97, "跨房跳过账号召回率 >= 97%: " + acctRecallSkip);
    check(fprTop <= 0.005, "满配手打竞速单局误报率 <= 0.5%: " + fprTop);
    check(acctFprTop <= 0.005, "满配手打竞速账号误报率 <= 0.5%: " + acctFprTop);
    check(fprReg <= 0.005, "普通正常玩家单局误报率 <= 0.5%: " + fprReg);
    check(elapsedMs <= 100.0, "万条全桶扫描耗时 <= 100 ms, actual=" + elapsedMs);
  }

  private static Map<String, StageSpec> buildStageSpecs() {
    L118StageTransitPhysicsBound calc = new L118StageTransitPhysicsBound();
    Map<String, StageSpec> map = new LinkedHashMap<>();
    addStageSpec(map, calc, STAGES[0], 4, 110.0, 12_000_000.0);
    addStageSpec(map, calc, STAGES[1], 5, 100.0, 18_000_000.0);
    addStageSpec(map, calc, STAGES[2], 4, 130.0, 24_000_000.0);
    return map;
  }

  private static void addStageSpec(
      Map<String, StageSpec> map,
      L118StageTransitPhysicsBound calc,
      String stageId,
      int rooms,
      double roomSpan,
      double baseHp) {
    StageGraph graph = buildLinearStageGraph(stageId, rooms, roomSpan);
    var bound = calc.computeBound(graph, MAX_AUTHORITY);
    List<Long> segs = new ArrayList<>();
    for (int i = 1; i < rooms - 1; i++) {
      segs.add(bound.minSegmentTransitMs().get("S" + i));
    }
    map.put(stageId, new StageSpec(stageId, graph, rooms, roomSpan, baseHp, bound.minClearTimeMs(), segs));
  }

  private static StageGraph buildLinearStageGraph(String stageId, int roomCount, double roomSpan) {
    Map<String, Sector> sectors = new LinkedHashMap<>();
    List<Link> links = new ArrayList<>();
    for (int i = 0; i < roomCount; i++) {
      String sectorId = "S" + i;
      Map<String, Gate> gates = new LinkedHashMap<>();
      gates.put("IN", new Gate("IN", new Point(0.0, 0.0), FORWARD, 2.0));
      if (i < roomCount - 1) {
        gates.put("OUT", new Gate("OUT", new Point(roomSpan, 0.0), FORWARD, 2.0));
        links.add(
            new Link(
                List.of(
                    new Endpoint(stageId, sectorId, "OUT"),
                    new Endpoint(stageId, "S" + (i + 1), "IN"))));
      }
      boolean isBoss = (i == roomCount - 1);
      sectors.put(
          sectorId,
          new Sector(sectorId, stageId + "_MAP_" + i, isBoss, 0.0, null, gates, List.of(), Map.of(), EMPTY_DEPS));
    }
    return new StageGraph(
        "synthetic", stageId, "DUNGEON", "", 70, "S0", 0, 32, 300, 0.0, 0,
        Set.of(), Map.of(), Map.of(), Set.of("MASTER", "MYTH"), sectors, links);
  }

  private static StageGraph buildDisconnectedStage(String stageId) {
    Sector s0 = new Sector("S0", "m0", false, 0.0, null,
        Map.of("OUT", new Gate("OUT", new Point(0, 0), FORWARD, 2.0)), List.of(), Map.of(), EMPTY_DEPS);
    Sector s1 = new Sector("S1", "m1", true, 0.0, null,
        Map.of("IN", new Gate("IN", new Point(80, 0), FORWARD, 2.0)), List.of(), Map.of(), EMPTY_DEPS);
    return new StageGraph(
        "synthetic", stageId, "DUNGEON", "", 70, "S0", 0, 32, 300, 0.0, 0,
        Set.of(), Map.of(), Map.of(), Set.of("MASTER"), Map.of("S0", s0, "S1", s1), List.of());
  }

  private static void generateTenThousandDataset(
      Map<String, StageSpec> specs,
      List<L118StageClearSample> samples,
      List<GroundTruth> runTruth,
      Map<Long, GroundTruth> accountTruth) {
    Random rng = new Random(FIXED_SEED);
    long nextAcct = 10_000L;
    for (int a = 0; a < 1640; a++) {
      long acct = nextAcct++;
      accountTruth.put(acct, GroundTruth.LEGIT_REGULAR);
      int tier = 1 + (a % 9);
      int cls = CLASSES[(a / 9) % CLASSES.length];
      for (int r = 0; r < 5; r++) {
        StageSpec spec = specs.get(STAGES[(a / 27 + r) % STAGES.length]);
        String diff = DIFFICULTIES[(a / 81 + r) % DIFFICULTIES.length];
        samples.add(makeLegitSample(rng, acct, spec, diff, cls, tier, false));
        runTruth.add(GroundTruth.LEGIT_REGULAR);
      }
    }
    for (int a = 0; a < 180; a++) {
      long acct = nextAcct++;
      accountTruth.put(acct, GroundTruth.LEGIT_TOP_SPEEDRUNNER);
      int cls = CLASSES[a % CLASSES.length];
      for (int r = 0; r < 5; r++) {
        StageSpec spec = specs.get(STAGES[(a / 3 + r) % STAGES.length]);
        String diff = DIFFICULTIES[(a / 9 + r) % DIFFICULTIES.length];
        samples.add(makeLegitSample(rng, acct, spec, diff, cls, 10, true));
        runTruth.add(GroundTruth.LEGIT_TOP_SPEEDRUNNER);
      }
    }
    generateCheatGroups(rng, specs, samples, runTruth, accountTruth, nextAcct);
  }

  private static void generateCheatGroups(
      Random rng,
      Map<String, StageSpec> specs,
      List<L118StageClearSample> samples,
      List<GroundTruth> runTruth,
      Map<Long, GroundTruth> accountTruth,
      long startAcct) {
    long nextAcct = startAcct;
    for (int a = 0; a < 60; a++) {
      long acct = nextAcct++;
      accountTruth.put(acct, GroundTruth.CHEAT_DAMAGE_MULTIPLIER);
      int tier = 3 + (a % 7);
      int cls = CLASSES[a % CLASSES.length];
      double mult = 1.8 + rng.nextDouble() * 1.2;
      for (int r = 0; r < 5; r++) {
        StageSpec spec = specs.get(STAGES[(a + r) % STAGES.length]);
        String diff = DIFFICULTIES[(a + r) % DIFFICULTIES.length];
        samples.add(makeDamageMultCheat(rng, acct, spec, diff, cls, tier, mult));
        runTruth.add(GroundTruth.CHEAT_DAMAGE_MULTIPLIER);
      }
    }
    for (int a = 0; a < 60; a++) {
      long acct = nextAcct++;
      accountTruth.put(acct, GroundTruth.CHEAT_NO_CD_INSTANT_KILL);
      int tier = 2 + (a % 9);
      int cls = CLASSES[a % CLASSES.length];
      for (int r = 0; r < 5; r++) {
        StageSpec spec = specs.get(STAGES[(a + r) % STAGES.length]);
        String diff = DIFFICULTIES[(a + r) % DIFFICULTIES.length];
        samples.add(makeNoCdCheat(rng, acct, spec, diff, cls, tier));
        runTruth.add(GroundTruth.CHEAT_NO_CD_INSTANT_KILL);
      }
    }
    for (int a = 0; a < 60; a++) {
      long acct = nextAcct++;
      accountTruth.put(acct, GroundTruth.CHEAT_CROSS_ROOM_SKIP);
      int tier = 1 + (a % 10);
      int cls = CLASSES[a % CLASSES.length];
      for (int r = 0; r < 5; r++) {
        StageSpec spec = specs.get(STAGES[(a + r) % STAGES.length]);
        String diff = DIFFICULTIES[(a + r) % DIFFICULTIES.length];
        samples.add(makeCrossRoomSkipCheat(rng, acct, spec, diff, cls, tier, r));
        runTruth.add(GroundTruth.CHEAT_CROSS_ROOM_SKIP);
      }
    }
  }

  private static long combatPowerForTier(Random rng, int tier) {
    if (tier == 10) {
      return 100_000L + rng.nextInt(10_000);
    }
    return tier * 10_000L + rng.nextInt(10_000);
  }

  private static double stageHp(StageSpec spec, String difficulty) {
    return difficulty.equals("MYTH") ? spec.baseMonsterHp() * 1.45 : spec.baseMonsterHp();
  }

  private static double baseCombatDps(long combatPower, int classType) {
    double powerUnits = combatPower / 10_000.0;
    double powerFactor = 0.45 + 0.14 * powerUnits;
    double classFactor = classType == 2 ? 1.08 : (classType == 3 ? 1.04 : 1.00);
    return 180_000.0 * powerFactor * classFactor;
  }

  private static L118StageClearSample makeLegitSample(
      Random rng, long acct, StageSpec spec, String diff, int cls, int tier, boolean topSpeed) {
    long cp = combatPowerForTier(rng, tier);
    long hp = Math.round(stageHp(spec, diff));
    double dps = baseCombatDps(cp, cls);
    double critCap = dps * 2.8;
    double transitSec = (spec.minClearMs() / 1000.0) * (topSpeed ? 1.06 : 1.18);
    double fightSec = hp / dps;
    double noise = Math.exp(rng.nextGaussian() * 0.05);
    List<Long> segs = makeLegitSegments(spec, topSpeed ? 1.05 : 1.18, rng);
    long segSum = segs.stream().mapToLong(Long::longValue).sum();
    long clearMs = Math.max(Math.max(spec.minClearMs() + 500L, segSum + 1000L),
        Math.round((transitSec + fightSec) * noise * 1000.0));
    long totalDmg = Math.round(hp * (1.01 + rng.nextDouble() * 0.06));
    long maxHit = Math.min(totalDmg, Math.round(critCap * (0.72 + rng.nextDouble() * 0.25)));
    int baseCasts = Math.max(12, (int) Math.round(fightSec * 1.25));
    int casts = Math.max(8, (int) Math.round(baseCasts * (0.92 + rng.nextDouble() * 0.16)));
    return L118StageClearSample.full(
        acct, spec.stageId(), diff, cls, cp, clearMs, totalDmg, maxHit, casts, segs, 0, hp, critCap);
  }

  private static L118StageClearSample makeDamageMultCheat(
      Random rng, long acct, StageSpec spec, String diff, int cls, int tier, double mult) {
    long cp = combatPowerForTier(rng, tier);
    long hp = Math.round(stageHp(spec, diff));
    double dps = baseCombatDps(cp, cls);
    double critCap = dps * 2.8;
    double transitSec = (spec.minClearMs() / 1000.0) * (1.06 + rng.nextDouble() * 0.08);
    double fightSec = hp / (dps * mult);
    List<Long> segs = makeLegitSegments(spec, 1.06, rng);
    long segSum = segs.stream().mapToLong(Long::longValue).sum();
    long clearMs = Math.max(Math.max(spec.minClearMs() + 300L, segSum + 800L),
        Math.round((transitSec + fightSec) * Math.exp(rng.nextGaussian() * 0.04) * 1000.0));
    long totalDmg = Math.round(hp * (1.01 + rng.nextDouble() * 0.05));
    double hitRatio = rng.nextBoolean() ? (0.90 + rng.nextDouble() * 0.12) : (1.12 + rng.nextDouble() * 0.65);
    long maxHit = Math.min(totalDmg, Math.round(critCap * hitRatio));
    int legitCasts = Math.max(12, (int) Math.round((hp / dps) * 1.25));
    int casts = Math.max(4, (int) Math.round((legitCasts / mult) * (0.88 + rng.nextDouble() * 0.16)));
    return L118StageClearSample.full(
        acct, spec.stageId(), diff, cls, cp, clearMs, totalDmg, maxHit, casts, segs, 0, hp, critCap);
  }

  private static L118StageClearSample makeNoCdCheat(
      Random rng, long acct, StageSpec spec, String diff, int cls, int tier) {
    long cp = combatPowerForTier(rng, tier);
    long hp = Math.round(stageHp(spec, diff));
    double critCap = baseCombatDps(cp, cls) * 2.8;
    List<Long> segs = makeLegitSegments(spec, 1.04, rng);
    long segSum = segs.stream().mapToLong(Long::longValue).sum();
    long clearMs = Math.max(spec.minClearMs() + 1500L, segSum + 1500L + rng.nextInt(2000));
    long totalDmg = rng.nextBoolean()
        ? Math.round(hp * (1.01 + rng.nextDouble() * 0.04))
        : Math.round(hp * (0.40 + rng.nextDouble() * 0.35));
    long maxHit = Math.min(totalDmg, Math.round(critCap * (1.6 + rng.nextDouble() * 3.0)));
    int casts = 3 + rng.nextInt(5);
    return L118StageClearSample.full(
        acct, spec.stageId(), diff, cls, cp, clearMs, totalDmg, maxHit, casts, segs, 0, hp, critCap);
  }

  private static L118StageClearSample makeCrossRoomSkipCheat(
      Random rng, long acct, StageSpec spec, String diff, int cls, int tier, int variant) {
    long cp = combatPowerForTier(rng, tier);
    long hp = Math.round(stageHp(spec, diff));
    double critCap = baseCombatDps(cp, cls) * 2.8;
    long clearMs;
    List<Long> segs;
    if (variant % 3 == 0) {
      // Direct boss teleport: clearTime below physics bound + missing sectors
      clearMs = Math.max(1500L, Math.round(spec.minClearMs() * (0.35 + rng.nextDouble() * 0.40)));
      segs = List.of(Math.min(1000L, clearMs / 2));
    } else if (variant % 3 == 1) {
      // Padded total time, but skipped mandatory intermediate sectors
      clearMs = spec.minClearMs() + 8_000L;
      segs = List.of(spec.minIntermediateSegMs().get(0) + 500L);
    } else {
      // Segment transit speedhack inside one intermediate sector
      clearMs = spec.minClearMs() + 4_000L;
      segs = new ArrayList<>(spec.minIntermediateSegMs());
      segs.set(0, Math.max(100L, segs.get(0) / 3));
    }
    long totalDmg = Math.round(hp * (0.95 + rng.nextDouble() * 0.08));
    long maxHit = Math.min(totalDmg, Math.round(critCap * (0.75 + rng.nextDouble() * 0.18)));
    return L118StageClearSample.full(
        acct, spec.stageId(), diff, cls, cp, clearMs, totalDmg, maxHit, 18, segs, 0, hp, critCap);
  }

  private static List<Long> makeLegitSegments(StageSpec spec, double factor, Random rng) {
    List<Long> segs = new ArrayList<>(spec.minIntermediateSegMs().size());
    for (long minSeg : spec.minIntermediateSegMs()) {
      segs.add(Math.max(minSeg + 50L, Math.round(minSeg * (factor + rng.nextDouble() * 0.08))));
    }
    return segs;
  }

  private static void seedLegacySqlite(Path dbPath) throws Exception {
    Class.forName("org.sqlite.JDBC");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, class_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE stage_clear_commit(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, "
              + "stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL, "
              + "clear_exp INTEGER NOT NULL, clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL, "
              + "committed_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id))");
      st.execute(
          "CREATE TABLE g12_stage_wave_rank(board_type TEXT NOT NULL, character_id INTEGER NOT NULL, "
              + "player_name TEXT NOT NULL, class_type INTEGER NOT NULL, level INTEGER NOT NULL, "
              + "clear_sector_count INTEGER NOT NULL, score_point INTEGER NOT NULL, "
              + "clear_time_ms INTEGER NOT NULL, dps INTEGER NOT NULL, is_overcome INTEGER NOT NULL, "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY(board_type, character_id))");
      st.execute("INSERT INTO game_character VALUES(101, 5001, 1)");
      st.execute("INSERT INTO game_character VALUES(102, 5002, 1)");
      st.execute("INSERT INTO stage_clear_commit(character_id,run_id,stage_id,difficulty,clear_time_sec,clear_exp,clear_gold,body_hash) VALUES(101,'r1','STG_01','EXPERT',58.5,1000,500,'h1')");
      st.execute("INSERT INTO stage_clear_commit(character_id,run_id,stage_id,difficulty,clear_time_sec,clear_exp,clear_gold,body_hash) VALUES(101,'r2','STG_01','EXPERT',62.0,1000,500,'h2')");
      st.execute("INSERT INTO stage_clear_commit(character_id,run_id,stage_id,difficulty,clear_time_sec,clear_exp,clear_gold,body_hash) VALUES(102,'r3','STG_01','EXPERT',1.2,1000,500,'h3')");
      st.execute("INSERT INTO g12_stage_wave_rank VALUES('MONSTER_WAVE',101,'Hero',1,60,12,99999999,45000,999999999,1,1700000000)");
    }
  }

  private static Map<GroundTruth, int[]> tallyRuns(
      List<SampleVerdict> verdicts, List<GroundTruth> truthList) {
    Map<GroundTruth, int[]> counts = new HashMap<>();
    for (GroundTruth gt : GroundTruth.values()) {
      counts.put(gt, new int[2]);
    }
    for (SampleVerdict v : verdicts) {
      int[] pair = counts.get(truthList.get(v.sampleIndex()));
      pair[1]++;
      if (v.flagged()) {
        pair[0]++;
      }
    }
    return counts;
  }

  private static Map<GroundTruth, int[]> tallyAccounts(
      List<AccountEvidenceRow> rows, Map<Long, GroundTruth> truthMap) {
    Map<GroundTruth, int[]> counts = new HashMap<>();
    for (GroundTruth gt : GroundTruth.values()) {
      counts.put(gt, new int[2]);
    }
    for (AccountEvidenceRow row : rows) {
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

  private static String sha256File(Path path) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    return HexFormat.of().formatHex(md.digest(Files.readAllBytes(path)));
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L118UnifiedForensicsPipelineTest failed: " + label);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ex) {
          System.err.println("Cleanup warning for " + path + ": " + ex.getMessage());
        }
      });
    }
  }
}
