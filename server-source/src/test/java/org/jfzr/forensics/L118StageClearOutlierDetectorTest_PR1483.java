// 【模块职责】验证 L118StageTransitPhysicsBound 的多扇区最短路、跨房瞬清外挂 100% 召回、满配竞速 0 误报、断图/缺坐标安全退化与缓存性能。
// 【上游入口与下游输出】构造内存不可变 StageGraph 与 Authority 夹具，调用只读取证计算器并断言物理下界与违规证据。
// 【线程模型与不变量】纯内存单线程确定性回归，不触碰数据库、网络或排行榜写入路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更下界公式或缓存键后重跑本测试，确认 0 误报与万次查询 <= 5ms 指标。

package org.jfzr.forensics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.forensics.L118StageTransitPhysicsBound.AuditVerdict;
import org.jfzr.forensics.L118StageTransitPhysicsBound.ClearSample;
import org.jfzr.forensics.L118StageTransitPhysicsBound.PhysicsBound;
import org.jfzr.forensics.L118StageTransitPhysicsBound.Status;
import org.jfzr.forensics.L118StageTransitPhysicsBound.TransitConfig;
import org.jfzr.forensics.L118StageTransitPhysicsBound.UnavailableReason;
import org.jfzr.forensics.L118StageTransitPhysicsBound.ViolationReason;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageGraph.Endpoint;
import org.jfzr.world.stage.StageGraph.Gate;
import org.jfzr.world.stage.StageGraph.Link;
import org.jfzr.world.stage.StageGraph.Point;
import org.jfzr.world.stage.StageGraph.Sector;
import org.jfzr.world.stage.StageGraph.Vector;
import org.jfzr.world.stage.WaveDependencies;

public final class L118StageClearOutlierDetectorTest_PR1483 {
  private static final Vector FORWARD = new Vector(1.0, 0.0, 0.0);
  private static final WaveDependencies EMPTY_DEPS =
      new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of());
  // Maxed-out speedrun build: base=8.0, buff=1.5, sprint=1.4, skill=4.0 => limit() = 20.8 u/s
  private static final Authority MAX_SPEEDRUN_AUTHORITY =
      new Authority(8.0, 1.5, 1.4, 4.0, 6.0, 0L);

  private static int assertions;

  private L118StageClearOutlierDetectorTest_PR1483() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L118StageClearOutlierDetectorTest_PR1483 failed: " + label);
    }
  }

  private static Gate gate(String id, double x, double z, Double radius) {
    return new Gate(id, new Point(x, z), FORWARD, radius);
  }

  private static Sector sector(String id, boolean boss, Gate... gates) {
    var gateMap = new LinkedHashMap<String, Gate>();
    for (Gate g : gates) {
      gateMap.put(g.id(), g);
    }
    return new Sector(id, "map_" + id, boss, 0.0, null, gateMap, List.of(), Map.of(), EMPTY_DEPS);
  }

  private static Link link(String stageId, String s1, String g1, String s2, String g2) {
    return new Link(List.of(new Endpoint(stageId, s1, g1), new Endpoint(stageId, s2, g2)));
  }

  private static StageGraph graph(String id, String start, List<Sector> sectors, List<Link> links) {
    var sectorMap = new LinkedHashMap<String, Sector>();
    for (Sector s : sectors) {
      sectorMap.put(s.id(), s);
    }
    return new StageGraph(
        "fixture", id, "STAGE", "", 70, start, 0, -1, 0, 0.0, 0,
        Set.of(), Map.of(), Map.of(), Set.of("NORMAL", "MASTER"), sectorMap, links);
  }

  private static StageGraph buildLinearFourSectorStage(String stageId) {
    // S0 -> S1 (hypot(60, 80)=100, r=3+3 => eff=94) -> S2 (hypot(120, 0)=120, r=4+4 => eff=112) -> S3_BOSS
    Sector s0 = sector("S0", false, gate("G0_OUT", 10, 0, 2.0));
    Sector s1 = sector("S1", false, gate("G1_IN", 0, 0, 3.0), gate("G1_OUT", 60, 80, 3.0));
    Sector s2 = sector("S2", false, gate("G2_IN", 0, 0, 4.0), gate("G2_OUT", 120, 0, 4.0));
    Sector s3 = sector("S3_BOSS", true, gate("G3_IN", 0, 0, 2.5));
    List<Link> links = List.of(
        link(stageId, "S0", "G0_OUT", "S1", "G1_IN"),
        link(stageId, "S1", "G1_OUT", "S2", "G2_IN"),
        link(stageId, "S2", "G2_OUT", "S3_BOSS", "G3_IN"));
    return graph(stageId, "S0", List.of(s0, s1, s2, s3), links);
  }

  private static StageGraph buildBranchingStage(String stageId) {
    // S0 -> S1_SHORT (eff=50) -> S3_MID (eff=80) -> S4_BOSS
    // S0 -> S2_LONG  (eff=160) -> S3_MID (eff=80) -> S4_BOSS
    Sector s0 = sector("S0", false, gate("G0_A", 0, 0, 2.0), gate("G0_B", 5, 0, 2.0));
    Sector s1 = sector("S1_SHORT", false, gate("IN", 0, 0, 2.0), gate("OUT", 54, 0, 2.0));
    Sector s2 = sector("S2_LONG", false, gate("IN", 0, 0, 2.0), gate("OUT", 164, 0, 2.0));
    Sector s3 = sector("S3_MID", false,
        gate("IN_A", 0, 0, 2.0), gate("IN_B", 0, 10, 2.0), gate("OUT", 84, 0, 2.0));
    Sector s4 = sector("S4_BOSS", true, gate("IN", 0, 0, 2.0));
    List<Link> links = List.of(
        link(stageId, "S0", "G0_A", "S1_SHORT", "IN"),
        link(stageId, "S0", "G0_B", "S2_LONG", "IN"),
        link(stageId, "S1_SHORT", "OUT", "S3_MID", "IN_A"),
        link(stageId, "S2_LONG", "OUT", "S3_MID", "IN_B"),
        link(stageId, "S3_MID", "OUT", "S4_BOSS", "IN"));
    return graph(stageId, "S0", List.of(s0, s1, s2, s3, s4), links);
  }

  private static void verifyLinearShortestPath() {
    var calc = new L118StageTransitPhysicsBound();
    StageGraph stage = buildLinearFourSectorStage("STG_LINEAR_01");
    TransitConfig cfg = new TransitConfig(4.0, 1.0, 250L, 200L);
    PhysicsBound bound = calc.computeBound(stage, MAX_SPEEDRUN_AUTHORITY, cfg);

    check(bound.available(), "linear stage bound should be AVAILABLE");
    check(Math.abs(bound.minDistanceUnits() - 206.0) < 1e-9, "effective distance 94 + 112 = 206");
    check(bound.minSectorHops() == 3, "min sector hops should be 3");
    check(bound.mandatorySectors().equals(Set.of("S1", "S2")), "S1 and S2 are mandatory");
    check(bound.shortestSectorPath().equals(List.of("S0", "S1", "S2", "S3_BOSS")), "path order");

    long expectedS1 = (long) Math.floor(((94.0 - 4.0) / 20.8) * 1000.0);
    long expectedS2 = (long) Math.floor(((112.0 - 4.0) / 20.8) * 1000.0);
    long expectedTotal = expectedS1 + expectedS2 + 3 * 250L + 200L;
    check(bound.minSegmentTransitMs().get("S1") == expectedS1, "S1 segment bound");
    check(bound.minSegmentTransitMs().get("S2") == expectedS2, "S2 segment bound");
    check(bound.minClearTimeMs() == expectedTotal, "total minClearTimeMs");
  }

  private static void verifyBranchingShortestPathAndAltBranchLegit() {
    var calc = new L118StageTransitPhysicsBound();
    StageGraph stage = buildBranchingStage("STG_BRANCH_01");
    TransitConfig cfg = new TransitConfig(0.0, 1.0, 200L, 150L);
    PhysicsBound bound = calc.computeBound(stage, MAX_SPEEDRUN_AUTHORITY, cfg);

    check(bound.available(), "branching stage should be AVAILABLE");
    check(bound.shortestSectorPath().equals(List.of("S0", "S1_SHORT", "S3_MID", "S4_BOSS")),
        "Dijkstra must pick shorter S1_SHORT branch");
    check(Math.abs(bound.minDistanceUnits() - 130.0) < 1e-9, "50 + 80 = 130");
    check(bound.mandatorySectors().equals(Set.of("S3_MID")), "only S3_MID is mandatory");

    // Legitimate player taking the longer S2_LONG branch must NOT be falsely flagged.
    long s2Min = bound.minSegmentTransitMs().get("S2_LONG");
    long s3Min = bound.minSegmentTransitMs().get("S3_MID");
    ClearSample altLegit = new ClearSample(
        "STG_BRANCH_01",
        s2Min + s3Min + 3 * 200L + 150L + 500L,
        3,
        Map.of("S2_LONG", s2Min + 200L, "S3_MID", s3Min + 300L));
    AuditVerdict verdict = calc.evaluate(bound, altLegit);
    check(!verdict.physicsViolated(), "alternate branch legitimate clear must have 0 false positive");
    check(verdict.violations().isEmpty(), "no violations on alternate branch");
  }

  private static void verifyCheatRecallAndLegitZeroFalsePositive() {
    var calc = new L118StageTransitPhysicsBound();
    StageGraph stage = buildLinearFourSectorStage("STG_AUDIT_01");
    TransitConfig cfg = new TransitConfig(6.0, 1.02, 250L, 200L);
    PhysicsBound bound = calc.computeBound(stage, MAX_SPEEDRUN_AUTHORITY, cfg);
    long s1Min = bound.minSegmentTransitMs().get("S1");
    long s2Min = bound.minSegmentTransitMs().get("S2");

    // 120 simulated room-skip / instant-clear / teleport cheat samples -> 100% recall
    int cheatTotal = 120;
    int cheatDetected = 0;
    for (int i = 0; i < cheatTotal; i++) {
      ClearSample cheat;
      if (i % 3 == 0) {
        // Direct boss teleport (1 hop, instant clear 1200ms that bypassed StageRankingStore's 1000ms check)
        cheat = new ClearSample("STG_AUDIT_01", 1_200L + i, 1, Map.of());
      } else if (i % 3 == 1) {
        // Skipped mandatory sector S1 even if total time is padded
        cheat = new ClearSample(
            "STG_AUDIT_01", bound.minClearTimeMs() + 5_000L, 2, Map.of("S2", s2Min + 500L));
      } else {
        // Speedhacked inside S2 (segment transit below physics bound)
        cheat = new ClearSample(
            "STG_AUDIT_01",
            bound.minClearTimeMs() + 500L,
            3,
            Map.of("S1", s1Min + 400L, "S2", Math.max(10L, s2Min - 500L - i)));
      }
      AuditVerdict verdict = calc.evaluate(bound, cheat);
      if (verdict.physicsViolated() && !verdict.violations().isEmpty()) {
        cheatDetected++;
      }
    }
    check(cheatDetected == cheatTotal, "cheat recall must be 100% (" + cheatDetected + "/" + cheatTotal + ")");

    // Verify detailed evidence fields on a specific boss-teleport sample
    AuditVerdict detailCheck = calc.evaluate(bound, new ClearSample("STG_AUDIT_01", 1_500L, 1, Map.of()));
    check(detailCheck.physicsViolated(), "boss teleport must violate physics");
    check(detailCheck.clearTimeDeficitMs() == bound.minClearTimeMs() - 1_500L, "exact deficit");
    check(detailCheck.violations().stream()
        .anyMatch(v -> v.reason() == ViolationReason.CLEAR_TIME_BELOW_PHYSICS_BOUND),
        "must report CLEAR_TIME_BELOW_PHYSICS_BOUND");
    check(detailCheck.violations().stream()
        .anyMatch(v -> v.reason() == ViolationReason.SECTOR_HOPS_BELOW_MINIMUM),
        "must report SECTOR_HOPS_BELOW_MINIMUM");

    // 200 simulated maxed-out speedrun legitimate samples (including exact lower boundary) -> 0% FP
    int legitTotal = 200;
    int falsePositives = 0;
    for (int i = 0; i < legitTotal; i++) {
      long extraS1 = i * 5L;
      long extraS2 = (i % 17) * 10L;
      long clearMs = bound.minClearTimeMs() + extraS1 + extraS2;
      ClearSample legit = new ClearSample(
          "STG_AUDIT_01", clearMs, 3, Map.of("S1", s1Min + extraS1, "S2", s2Min + extraS2));
      AuditVerdict verdict = calc.evaluate(bound, legit);
      if (verdict.physicsViolated()) {
        falsePositives++;
      }
    }
    check(falsePositives == 0, "legitimate maxed speedrun false positives must be 0, got " + falsePositives);
  }

  private static void verifyDegradationOnMissingGateAndDisconnectedGraph() {
    var calc = new L118StageTransitPhysicsBound();

    // 1. Missing Gate.position (null)
    Sector s0 = sector("S0", false, new Gate("G0", null, FORWARD, 2.0));
    Sector s1 = sector("S1", true, gate("G1", 50, 0, 2.0));
    StageGraph missingPos = graph("STG_NULL_POS", "S0", List.of(s0, s1),
        List.of(link("STG_NULL_POS", "S0", "G0", "S1", "G1")));
    AuditVerdict vNull = calc.evaluate(missingPos, MAX_SPEEDRUN_AUTHORITY,
        new ClearSample("STG_NULL_POS", 1_000L, 1, Map.of()));
    check(vNull.boundStatus() == Status.UNAVAILABLE, "null gate pos -> UNAVAILABLE");
    check(vNull.unavailableReason() == UnavailableReason.MISSING_GATE_POSITION, "reason MISSING_GATE_POSITION");
    check(vNull.fallbackToStatisticalBaseline(), "must degrade to statistical baseline");
    check(!vNull.physicsViolated(), "must not false-flag when UNAVAILABLE");

    // 2. Disconnected graph (boss sector unreachable)
    Sector d0 = sector("S0", false, gate("G0", 0, 0, 2.0));
    Sector d1 = sector("S1", false, gate("G1", 50, 0, 2.0));
    Sector dBoss = sector("S_BOSS", true, gate("G_BOSS", 100, 0, 2.0));
    StageGraph disconnected = graph("STG_DISCONN", "S0", List.of(d0, d1, dBoss),
        List.of(link("STG_DISCONN", "S0", "G0", "S1", "G1")));
    AuditVerdict vDisconn = calc.evaluate(disconnected, MAX_SPEEDRUN_AUTHORITY,
        new ClearSample("STG_DISCONN", 1_000L, 1, Map.of()));
    check(vDisconn.boundStatus() == Status.UNAVAILABLE, "disconnected -> UNAVAILABLE");
    check(vDisconn.unavailableReason() == UnavailableReason.DISCONNECTED_GRAPH, "reason DISCONNECTED_GRAPH");
    check(vDisconn.fallbackToStatisticalBaseline(), "disconnected must fallback");
    check(!vDisconn.physicsViolated(), "disconnected must not false-flag");

    // 3. Invalid negative gate radius
    Sector badRad0 = sector("S0", false, gate("G0", 0, 0, -1.0));
    Sector badRad1 = sector("S1", true, gate("G1", 30, 0, 2.0));
    StageGraph badRadius = graph("STG_BAD_RAD", "S0", List.of(badRad0, badRad1),
        List.of(link("STG_BAD_RAD", "S0", "G0", "S1", "G1")));
    PhysicsBound bRad = calc.computeBound(badRadius, MAX_SPEEDRUN_AUTHORITY);
    check(!bRad.available() && bRad.unavailableReason() == UnavailableReason.INVALID_GATE_RADIUS,
        "negative radius -> INVALID_GATE_RADIUS");

    // 4. Null stage and single-room boss stage
    PhysicsBound bNullStage = calc.computeBound(null, MAX_SPEEDRUN_AUTHORITY);
    check(!bNullStage.available() && bNullStage.unavailableReason() == UnavailableReason.NULL_STAGE,
        "null stage -> NULL_STAGE");

    StageGraph singleBoss = graph("STG_SINGLE_BOSS", "S0",
        List.of(sector("S0", true, gate("G0", 0, 0, 2.0))), List.of());
    PhysicsBound bSingle = calc.computeBound(singleBoss, MAX_SPEEDRUN_AUTHORITY);
    check(bSingle.available() && bSingle.minSectorHops() == 0 && bSingle.minDistanceUnits() == 0.0,
        "single-room boss stage should be AVAILABLE with 0 hops");
  }

  private static void verifyCachePerformance10kQueries() {
    var calc = new L118StageTransitPhysicsBound();
    StageGraph stage = buildLinearFourSectorStage("STG_CACHE_PERF");
    ClearSample sample = new ClearSample("STG_CACHE_PERF", 25_000L, 3, Map.of());

    // Warmup JIT
    for (int i = 0; i < 20_000; i++) {
      calc.evaluate(stage, MAX_SPEEDRUN_AUTHORITY, sample);
    }
    check(calc.cachedStageCount() == 1, "stageId cache must hold exactly 1 entry");

    long startNs = System.nanoTime();
    int violations = 0;
    for (int i = 0; i < 10_000; i++) {
      AuditVerdict verdict = calc.evaluate(stage, MAX_SPEEDRUN_AUTHORITY, sample);
      if (verdict.physicsViolated()) {
        violations++;
      }
    }
    long elapsedNs = System.nanoTime() - startNs;
    double elapsedMs = elapsedNs / 1_000_000.0;
    check(violations == 0, "cached legit evaluations must have 0 violations");
    check(elapsedMs <= 5.0,
        String.format("10,000 cached queries must complete <= 5 ms, actual=%.3f ms", elapsedMs));
    System.out.printf("L118 cache benchmark: 10,000 queries in %.3f ms%n", elapsedMs);
  }

  public static void main(String[] args) {
    verifyLinearShortestPath();
    verifyBranchingShortestPathAndAltBranchLegit();
    verifyCheatRecallAndLegitZeroFalsePositive();
    verifyDegradationOnMissingGateAndDisconnectedGraph();
    verifyCachePerformance10kQueries();
    System.out.println("L118StageClearOutlierDetectorTest_PR1483 PASSED (" + assertions + " assertions)");
  }
}
