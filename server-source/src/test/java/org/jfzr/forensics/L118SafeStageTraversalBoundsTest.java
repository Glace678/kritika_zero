// 【模块职责】验证 L118SafeStageTraversalBounds 在分叉起始扇区、跨关卡连接注入、缺坐标/断图退化、线性 4 扇区一致性及非法参数校验下的正确性。
// 【上游入口与下游输出】独立内存回归测试，构造不可变 StageGraph 夹具调用 L118SafeStageTraversalBounds 并对照 L118StageTransitPhysicsBound 断言结果。
// 【线程模型与不变量】纯内存单线程确定性测试，无数据库或网络依赖，不修改任何存量源码与测试。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L118SafeStageTraversalBounds 或拓扑求解器后重新编译并运行本测试确认全部断言通过。

package org.jfzr.forensics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.forensics.L118StageTransitPhysicsBound.PhysicsBound;
import org.jfzr.forensics.L118StageTransitPhysicsBound.TransitConfig;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageGraph.Endpoint;
import org.jfzr.world.stage.StageGraph.Gate;
import org.jfzr.world.stage.StageGraph.Link;
import org.jfzr.world.stage.StageGraph.Point;
import org.jfzr.world.stage.StageGraph.Sector;
import org.jfzr.world.stage.StageGraph.Vector;
import org.jfzr.world.stage.WaveDependencies;

public final class L118SafeStageTraversalBoundsTest {
  private static final Vector FORWARD = new Vector(1.0, 0.0, 0.0);
  private static final WaveDependencies EMPTY_DEPS =
      new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of());

  private static int assertions;

  private L118SafeStageTraversalBoundsTest() {}

  public static void main(String[] args) {
    verifyBranchingStartSectorWithLongGateFirst();
    verifyCrossStageLinkIsIgnored();
    verifyUnavailableGraphsAndStartIsBossDistinction();
    verifyLinearFourSectorConsistencyWithPhysicsBound();
    verifyInvalidArgumentsThrowFast();
    System.out.println("L118SafeStageTraversalBoundsTest PASSED (" + assertions + " assertions)");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L118SafeStageTraversalBoundsTest failed: " + label);
    }
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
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

  private static void verifyBranchingStartSectorWithLongGateFirst() {
    String stageId = "STG_BRANCH_START";
    // Start sector has two linked exit gates: G_LONG ordered before G_SHORT, separated by 300 u.
    // S_LONG requires 380.0 u; S_SHORT requires 90.0 u.
    Sector s0 = sector("S0", false, gate("G_LONG", 0, 0, 0.0), gate("G_SHORT", 300, 0, 0.0));
    Sector sLong = sector("S_LONG", false, gate("IN", 0, 0, 0.0), gate("OUT", 380, 0, 0.0));
    Sector sShort = sector("S_SHORT", false, gate("IN", 0, 0, 0.0), gate("OUT", 90, 0, 0.0));
    Sector sBoss = sector("S_BOSS", true, gate("IN_LONG", 0, 0, 0.0), gate("IN_SHORT", 10, 0, 0.0));
    List<Link> links = List.of(
        link(stageId, "S0", "G_LONG", "S_LONG", "IN"),
        link(stageId, "S0", "G_SHORT", "S_SHORT", "IN"),
        link(stageId, "S_LONG", "OUT", "S_BOSS", "IN_LONG"),
        link(stageId, "S_SHORT", "OUT", "S_BOSS", "IN_SHORT"));
    StageGraph stage = graph(stageId, "S0", List.of(s0, sLong, sShort, sBoss), links);

    double legacyDist = L118StageTraversalBounds.shortestTraversalDistance(stage);
    check(Math.abs(legacyDist - 380.0) < 1e-9, "legacy class reproduces inflated 380.0 u");

    OptionalDouble safeDist = L118SafeStageTraversalBounds.shortestTraversalDistance(stage);
    check(safeDist.isPresent(), "branching start stage should be AVAILABLE");
    check(Math.abs(safeDist.getAsDouble() - 90.0) < 1e-9,
        "branching start stage shortest distance must be 90.0 u, got " + safeDist.getAsDouble());

    OptionalLong minMs = L118SafeStageTraversalBounds.minPhysicalTraversalMs(stage, 10.0, 0.9);
    check(minMs.isPresent() && minMs.getAsLong() == 8100L,
        "branching start minPhysicalTraversalMs must be 8100 ms, got " + minMs);
  }

  private static void verifyCrossStageLinkIsIgnored() {
    String stageId = "STG_LOCAL";
    Sector s0 = sector("S0", false, gate("OUT", 0, 0, 0.0));
    Sector s1 = sector("S1", false, gate("IN", 0, 0, 0.0), gate("OUT", 200, 0, 0.0));
    Sector sBoss = sector("S_BOSS", true, gate("IN", 0, 0, 0.0));
    Link foreignShortcut = new Link(List.of(
        new Endpoint("STG_FOREIGN", "S0", "OUT"),
        new Endpoint("STG_FOREIGN", "S_BOSS", "IN")));
    List<Link> links = List.of(
        link(stageId, "S0", "OUT", "S1", "IN"),
        link(stageId, "S1", "OUT", "S_BOSS", "IN"),
        foreignShortcut);
    StageGraph stage = graph(stageId, "S0", List.of(s0, s1, sBoss), links);

    double legacyDist = L118StageTraversalBounds.shortestTraversalDistance(stage);
    check(Math.abs(legacyDist - 0.0) < 1e-9, "legacy class collapses to 0.0 u on foreign link");

    OptionalDouble safeDist = L118SafeStageTraversalBounds.shortestTraversalDistance(stage);
    check(safeDist.isPresent(), "stage with foreign link should still be AVAILABLE");
    check(Math.abs(safeDist.getAsDouble() - 200.0) < 1e-9,
        "foreign cross-stage link must be ignored, expected 200.0 u, got " + safeDist.getAsDouble());

    OptionalLong minMs = L118SafeStageTraversalBounds.minPhysicalTraversalMs(stage, 10.0, 1.0);
    check(minMs.isPresent() && minMs.getAsLong() == 20_000L,
        "minPhysicalTraversalMs with ignored foreign link must be 20000 ms, got " + minMs);
  }

  private static void verifyUnavailableGraphsAndStartIsBossDistinction() {
    // 1. Null graph -> Optional.empty()
    check(L118SafeStageTraversalBounds.shortestTraversalDistance(null).isEmpty(), "null graph -> empty");
    check(L118SafeStageTraversalBounds.minPhysicalTraversalMs(null, 10.0, 1.0).isEmpty(),
        "null graph ms -> empty");

    // 2. Empty sectors -> Optional.empty()
    StageGraph emptySectors = graph("STG_EMPTY", null, List.of(), List.of());
    check(L118SafeStageTraversalBounds.shortestTraversalDistance(emptySectors).isEmpty(),
        "empty sectors -> empty");
    check(L118SafeStageTraversalBounds.minPhysicalTraversalMs(emptySectors, 10.0, 1.0).isEmpty(),
        "empty sectors ms -> empty");

    // 3. Missing gate position -> Optional.empty()
    Sector nullPosStart = sector("S0", false, new Gate("G0", null, FORWARD, 2.0));
    Sector nullPosBoss = sector("S1", true, gate("G1", 50, 0, 2.0));
    StageGraph missingPos = graph("STG_NULL_POS", "S0", List.of(nullPosStart, nullPosBoss),
        List.of(link("STG_NULL_POS", "S0", "G0", "S1", "G1")));
    check(L118SafeStageTraversalBounds.shortestTraversalDistance(missingPos).isEmpty(),
        "missing gate position -> empty");
    check(L118SafeStageTraversalBounds.minPhysicalTraversalMs(missingPos, 10.0, 1.0).isEmpty(),
        "missing gate position ms -> empty");

    // 4. Invalid negative gate radius -> Optional.empty()
    Sector badRadStart = sector("S0", false, gate("G0", 0, 0, -1.0));
    Sector badRadBoss = sector("S1", true, gate("G1", 50, 0, 2.0));
    StageGraph badRadius = graph("STG_BAD_RAD", "S0", List.of(badRadStart, badRadBoss),
        List.of(link("STG_BAD_RAD", "S0", "G0", "S1", "G1")));
    check(L118SafeStageTraversalBounds.shortestTraversalDistance(badRadius).isEmpty(),
        "negative gate radius -> empty");

    // 5. Disconnected graph -> Optional.empty()
    Sector d0 = sector("S0", false, gate("G0", 0, 0, 2.0));
    Sector d1 = sector("S1", false, gate("G1", 50, 0, 2.0));
    Sector dBoss = sector("S_BOSS", true, gate("G_BOSS", 100, 0, 2.0));
    StageGraph disconnected = graph("STG_DISCONN", "S0", List.of(d0, d1, dBoss),
        List.of(link("STG_DISCONN", "S0", "G0", "S1", "G1")));
    check(L118SafeStageTraversalBounds.shortestTraversalDistance(disconnected).isEmpty(),
        "disconnected graph -> empty");
    check(L118SafeStageTraversalBounds.minPhysicalTraversalMs(disconnected, 10.0, 1.0).isEmpty(),
        "disconnected graph ms -> empty");

    // 6. Single-room boss stage (start == boss) -> 0.0 and 0L (NOT empty)
    StageGraph singleBoss = graph("STG_SINGLE_BOSS", "S0",
        List.of(sector("S0", true, gate("G0", 0, 0, 2.0))), List.of());
    OptionalDouble singleDist = L118SafeStageTraversalBounds.shortestTraversalDistance(singleBoss);
    OptionalLong singleMs = L118SafeStageTraversalBounds.minPhysicalTraversalMs(singleBoss, 12.0, 0.92);
    check(singleDist.isPresent() && singleDist.getAsDouble() == 0.0,
        "start-is-boss stage must return OptionalDouble.of(0.0)");
    check(singleMs.isPresent() && singleMs.getAsLong() == 0L,
        "start-is-boss stage must return OptionalLong.of(0L)");
  }

  private static void verifyLinearFourSectorConsistencyWithPhysicsBound() {
    String stageId = "STG_LINEAR_4";
    // S0 -> S1 (hypot(60,80)=100, r=3+3 => eff=94) -> S2 (hypot(120,0)=120, r=4+4 => eff=112) -> S3_BOSS
    Sector s0 = sector("S0", false, gate("G0_OUT", 10, 0, 2.0));
    Sector s1 = sector("S1", false, gate("G1_IN", 0, 0, 3.0), gate("G1_OUT", 60, 80, 3.0));
    Sector s2 = sector("S2", false, gate("G2_IN", 0, 0, 4.0), gate("G2_OUT", 120, 0, 4.0));
    Sector s3 = sector("S3_BOSS", true, gate("G3_IN", 0, 0, 2.5));
    List<Link> links = List.of(
        link(stageId, "S0", "G0_OUT", "S1", "G1_IN"),
        link(stageId, "S1", "G1_OUT", "S2", "G2_IN"),
        link(stageId, "S2", "G2_OUT", "S3_BOSS", "G3_IN"));
    StageGraph stage = graph(stageId, "S0", List.of(s0, s1, s2, s3), links);

    double speed = 20.8;
    Authority authority = new Authority(8.0, 1.5, 1.4, 4.0, 6.0, 0L);
    TransitConfig zeroBufferCfg = new TransitConfig(0.0, 1.0, 0L, 0L);
    PhysicsBound authoritativeBound =
        new L118StageTransitPhysicsBound().computeBound(stage, authority, zeroBufferCfg);

    OptionalDouble safeDist = L118SafeStageTraversalBounds.shortestTraversalDistance(stage);
    check(safeDist.isPresent(), "linear 4-sector stage must be AVAILABLE");
    check(Math.abs(safeDist.getAsDouble() - 206.0) < 1e-9, "linear 4-sector distance == 206.0");
    check(Math.abs(safeDist.getAsDouble() - authoritativeBound.minDistanceUnits()) < 1e-9,
        "distance matches L118StageTransitPhysicsBound");

    OptionalLong safeMsFull = L118SafeStageTraversalBounds.minPhysicalTraversalMs(stage, speed, 1.0);
    check(safeMsFull.isPresent() && safeMsFull.getAsLong() == authoritativeBound.minClearTimeMs(),
        "minPhysicalTraversalMs matches L118StageTransitPhysicsBound at safetyFactor=1.0: "
            + safeMsFull + " vs " + authoritativeBound.minClearTimeMs());

    long expectedScaledMs = (long) Math.floor((206.0 / speed) * 0.9 * 1000.0);
    OptionalLong safeMsScaled = L118SafeStageTraversalBounds.minPhysicalTraversalMs(stage, speed, 0.9);
    check(safeMsScaled.isPresent() && safeMsScaled.getAsLong() == expectedScaledMs,
        "minPhysicalTraversalMs at safetyFactor=0.9 matches expected " + expectedScaledMs);
  }

  private static void verifyInvalidArgumentsThrowFast() {
    expectIllegalArgument(
        () -> L118SafeStageTraversalBounds.minPhysicalTraversalMs(null, 0.0, 0.9),
        "speed == 0.0");
    expectIllegalArgument(
        () -> L118SafeStageTraversalBounds.minPhysicalTraversalMs(null, -5.0, 0.9),
        "speed < 0");
    expectIllegalArgument(
        () -> L118SafeStageTraversalBounds.minPhysicalTraversalMs(null, Double.NaN, 0.9),
        "speed == NaN");
    expectIllegalArgument(
        () -> L118SafeStageTraversalBounds.minPhysicalTraversalMs(null, Double.POSITIVE_INFINITY, 0.9),
        "speed == +Inf");
    expectIllegalArgument(
        () -> L118SafeStageTraversalBounds.minPhysicalTraversalMs(null, 10.0, 0.0),
        "safetyFactor == 0.0");
    expectIllegalArgument(
        () -> L118SafeStageTraversalBounds.minPhysicalTraversalMs(null, 10.0, -0.5),
        "safetyFactor < 0");
    expectIllegalArgument(
        () -> L118SafeStageTraversalBounds.minPhysicalTraversalMs(null, 10.0, 1.01),
        "safetyFactor > 1.0");
    expectIllegalArgument(
        () -> L118SafeStageTraversalBounds.minPhysicalTraversalMs(null, 10.0, Double.NaN),
        "safetyFactor == NaN");
    expectIllegalArgument(
        () -> L118SafeStageTraversalBounds.minPhysicalTraversalMs(null, 10.0, Double.POSITIVE_INFINITY),
        "safetyFactor == +Inf");
  }
}
