// 【模块职责】解析 StageGraph 房门拓扑，使用 Dijkstra 与 BFS 求解最短物理跑图下界、最小跳数与必经扇区集合。
// 【上游入口与下游输出】仅由 L118StageTransitPhysicsBound 缓存未命中时调用；输出不可变 PhysicsBound 或 UNAVAILABLE 退化结果。
// 【线程模型与不变量】纯无状态静态方法，线程安全；缺门坐标、非法半径或断图显式返回 UNAVAILABLE，绝不猜测距离。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持扣减双门半径与向下取整保守语义；修改后运行 build.py 与 L118StageClearOutlierDetectorTest。

package org.jfzr.forensics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import org.jfzr.forensics.L118StageTransitPhysicsBound.PhysicsBound;
import org.jfzr.forensics.L118StageTransitPhysicsBound.Status;
import org.jfzr.forensics.L118StageTransitPhysicsBound.TransitConfig;
import org.jfzr.forensics.L118StageTransitPhysicsBound.UnavailableReason;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageGraph.Endpoint;
import org.jfzr.world.stage.StageGraph.Gate;
import org.jfzr.world.stage.StageGraph.Link;
import org.jfzr.world.stage.StageGraph.Point;
import org.jfzr.world.stage.StageGraph.Sector;

final class L118StageGraphTopologySolver {

  private record GateNode(String sectorId, String gateId) {}

  private record SearchState(
      GateNode node,
      boolean arrivedByWarp,
      long timeMs,
      double distance,
      int hops,
      SearchState parent) {}

  private record StateKey(GateNode node, boolean arrivedByWarp) {}

  private L118StageGraphTopologySolver() {}

  static PhysicsBound solve(
      StageGraph stage, String stageId, double maxSpeed, TransitConfig config) {
    UnavailableReason precheck = validateStageStructure(stage);
    if (precheck != UnavailableReason.NONE) {
      return PhysicsBound.unavailable(stageId, precheck);
    }
    Sector startSector = stage.sectors().get(stage.start());
    if (startSector.boss()) {
      return new PhysicsBound(
          stageId,
          Status.AVAILABLE,
          UnavailableReason.NONE,
          0.0,
          0,
          config.minSpawnAnimationMs(),
          Map.of(),
          Set.of(),
          List.of(startSector.id()));
    }
    Map<GateNode, List<GateNode>> warpAdj = buildWarpAdjacency(stage);
    double effectiveSpeed = maxSpeed * config.speedToleranceFactor();
    SearchState goal = runDijkstra(stage, warpAdj, effectiveSpeed, config);
    if (goal == null) {
      return PhysicsBound.unavailable(stageId, UnavailableReason.DISCONNECTED_GRAPH);
    }
    Map<String, Set<String>> sectorAdj = buildSectorAdjacency(warpAdj);
    int minHops = findMinSectorHops(stage, sectorAdj);
    Set<String> mandatory = findMandatoryIntermediateSectors(stage, sectorAdj);
    Map<String, Long> segmentBounds = computeMinSegmentBounds(stage, warpAdj, effectiveSpeed, config);
    long minClearMs = Math.addExact(goal.timeMs(), config.minSpawnAnimationMs());
    return new PhysicsBound(
        stageId,
        Status.AVAILABLE,
        UnavailableReason.NONE,
        goal.distance(),
        minHops,
        minClearMs,
        segmentBounds,
        mandatory,
        reconstructSectorPath(goal));
  }

  private static UnavailableReason validateStageStructure(StageGraph stage) {
    Map<String, Sector> sectors = stage.sectors();
    if (sectors == null || sectors.isEmpty()) {
      return UnavailableReason.EMPTY_SECTORS;
    }
    if (stage.start() == null || !sectors.containsKey(stage.start())) {
      return UnavailableReason.MISSING_START_SECTOR;
    }
    boolean hasBoss = false;
    for (Sector sector : sectors.values()) {
      if (sector.boss()) {
        hasBoss = true;
      }
      UnavailableReason gateError = validateSectorGates(sector);
      if (gateError != UnavailableReason.NONE) {
        return gateError;
      }
    }
    return hasBoss ? UnavailableReason.NONE : UnavailableReason.NO_BOSS_SECTOR;
  }

  private static UnavailableReason validateSectorGates(Sector sector) {
    for (Gate gate : sector.gates().values()) {
      if (gate == null) {
        return UnavailableReason.MISSING_GATE_POSITION;
      }
      Point pos = gate.position();
      if (pos == null || !Double.isFinite(pos.x()) || !Double.isFinite(pos.z())) {
        return UnavailableReason.MISSING_GATE_POSITION;
      }
      Double radius = gate.radius();
      if (radius != null && (!Double.isFinite(radius) || radius < 0.0)) {
        return UnavailableReason.INVALID_GATE_RADIUS;
      }
    }
    return UnavailableReason.NONE;
  }

  private static Map<GateNode, List<GateNode>> buildWarpAdjacency(StageGraph stage) {
    var adj = new HashMap<GateNode, List<GateNode>>();
    for (Link link : stage.links()) {
      if (link.endpoints().size() != 2) {
        continue;
      }
      Endpoint a = link.endpoints().get(0);
      Endpoint b = link.endpoints().get(1);
      if (!isLocalValidEndpoint(stage, a) || !isLocalValidEndpoint(stage, b) || a.equals(b)) {
        continue;
      }
      var nodeA = new GateNode(a.sector(), a.gate());
      var nodeB = new GateNode(b.sector(), b.gate());
      adj.computeIfAbsent(nodeA, ignored -> new ArrayList<>()).add(nodeB);
      adj.computeIfAbsent(nodeB, ignored -> new ArrayList<>()).add(nodeA);
    }
    return adj;
  }

  private static boolean isLocalValidEndpoint(StageGraph stage, Endpoint ep) {
    if (ep == null || !stage.id().equals(ep.stage())) {
      return false;
    }
    Sector sector = stage.sectors().get(ep.sector());
    return sector != null && sector.gates().containsKey(ep.gate());
  }

  private static SearchState runDijkstra(
      StageGraph stage,
      Map<GateNode, List<GateNode>> warpAdj,
      double effectiveSpeed,
      TransitConfig config) {
    Comparator<SearchState> order =
        Comparator.comparingLong(SearchState::timeMs)
            .thenComparingDouble(SearchState::distance)
            .thenComparingInt(SearchState::hops);
    var queue = new PriorityQueue<>(order);
    var best = new HashMap<StateKey, SearchState>();
    seedStartStates(stage, warpAdj, queue, best);
    while (!queue.isEmpty()) {
      SearchState cur = queue.poll();
      var key = new StateKey(cur.node(), cur.arrivedByWarp());
      if (best.get(key) != cur) {
        continue;
      }
      Sector sector = stage.sectors().get(cur.node().sectorId());
      if (cur.arrivedByWarp() && sector.boss()) {
        return cur;
      }
      expandState(cur, sector, warpAdj, effectiveSpeed, config, queue, best);
    }
    return null;
  }

  private static void seedStartStates(
      StageGraph stage,
      Map<GateNode, List<GateNode>> warpAdj,
      PriorityQueue<SearchState> queue,
      Map<StateKey, SearchState> best) {
    Sector start = stage.sectors().get(stage.start());
    for (String gateId : start.gates().keySet()) {
      var node = new GateNode(start.id(), gateId);
      if (!warpAdj.containsKey(node)) {
        continue;
      }
      var state = new SearchState(node, false, 0L, 0.0, 0, null);
      best.put(new StateKey(node, false), state);
      queue.add(state);
    }
  }

  private static void expandState(
      SearchState cur,
      Sector sector,
      Map<GateNode, List<GateNode>> warpAdj,
      double effectiveSpeed,
      TransitConfig config,
      PriorityQueue<SearchState> queue,
      Map<StateKey, SearchState> best) {
    if (!cur.arrivedByWarp()) {
      for (GateNode target : warpAdj.getOrDefault(cur.node(), List.of())) {
        long nextTime = Math.addExact(cur.timeMs(), config.minGateTransitionMs());
        var next = new SearchState(target, true, nextTime, cur.distance(), cur.hops() + 1, cur);
        offerIfBetter(next, queue, best);
      }
      return;
    }
    Gate inGate = sector.gates().get(cur.node().gateId());
    for (Gate outGate : sector.gates().values()) {
      if (outGate.id().equals(inGate.id())) {
        continue;
      }
      var outNode = new GateNode(sector.id(), outGate.id());
      if (!warpAdj.containsKey(outNode)) {
        continue;
      }
      double effDist = effectiveGateDistance(inGate, outGate);
      long segMs = segmentRunTimeMs(effDist, effectiveSpeed, config.skillDisplacementAllowance());
      var next =
          new SearchState(
              outNode,
              false,
              Math.addExact(cur.timeMs(), segMs),
              cur.distance() + effDist,
              cur.hops(),
              cur);
      offerIfBetter(next, queue, best);
    }
  }

  private static void offerIfBetter(
      SearchState candidate,
      PriorityQueue<SearchState> queue,
      Map<StateKey, SearchState> best) {
    var key = new StateKey(candidate.node(), candidate.arrivedByWarp());
    SearchState prev = best.get(key);
    if (prev == null || isStrictlyBetter(candidate, prev)) {
      best.put(key, candidate);
      queue.add(candidate);
    }
  }

  private static boolean isStrictlyBetter(SearchState a, SearchState b) {
    if (a.timeMs() != b.timeMs()) {
      return a.timeMs() < b.timeMs();
    }
    if (Double.compare(a.distance(), b.distance()) != 0) {
      return a.distance() < b.distance();
    }
    return a.hops() < b.hops();
  }

  private static Map<String, Set<String>> buildSectorAdjacency(
      Map<GateNode, List<GateNode>> warpAdj) {
    var sectorAdj = new HashMap<String, Set<String>>();
    for (var entry : warpAdj.entrySet()) {
      String from = entry.getKey().sectorId();
      var neighbors = sectorAdj.computeIfAbsent(from, ignored -> new LinkedHashSet<>());
      for (GateNode target : entry.getValue()) {
        if (!from.equals(target.sectorId())) {
          neighbors.add(target.sectorId());
        }
      }
    }
    return sectorAdj;
  }

  private static int findMinSectorHops(StageGraph stage, Map<String, Set<String>> sectorAdj) {
    var dist = new HashMap<String, Integer>();
    var queue = new ArrayDeque<String>();
    dist.put(stage.start(), 0);
    queue.add(stage.start());
    while (!queue.isEmpty()) {
      String cur = queue.poll();
      int curHops = dist.get(cur);
      if (stage.sectors().get(cur).boss()) {
        return curHops;
      }
      for (String next : sectorAdj.getOrDefault(cur, Set.of())) {
        if (dist.putIfAbsent(next, curHops + 1) == null) {
          queue.add(next);
        }
      }
    }
    return 0;
  }

  private static Set<String> findMandatoryIntermediateSectors(
      StageGraph stage, Map<String, Set<String>> sectorAdj) {
    var mandatory = new LinkedHashSet<String>();
    for (Sector candidate : stage.sectors().values()) {
      String id = candidate.id();
      if (id.equals(stage.start()) || candidate.boss()) {
        continue;
      }
      if (!canReachBossWithout(stage, sectorAdj, id)) {
        mandatory.add(id);
      }
    }
    return mandatory;
  }

  private static boolean canReachBossWithout(
      StageGraph stage, Map<String, Set<String>> sectorAdj, String excludedSector) {
    var visited = new HashSet<String>();
    var queue = new ArrayDeque<String>();
    visited.add(stage.start());
    queue.add(stage.start());
    while (!queue.isEmpty()) {
      String cur = queue.poll();
      if (stage.sectors().get(cur).boss()) {
        return true;
      }
      for (String next : sectorAdj.getOrDefault(cur, Set.of())) {
        if (!next.equals(excludedSector) && visited.add(next)) {
          queue.add(next);
        }
      }
    }
    return false;
  }

  private static Map<String, Long> computeMinSegmentBounds(
      StageGraph stage,
      Map<GateNode, List<GateNode>> warpAdj,
      double effectiveSpeed,
      TransitConfig config) {
    var bounds = new LinkedHashMap<String, Long>();
    for (Sector sector : stage.sectors().values()) {
      if (sector.id().equals(stage.start()) || sector.boss()) {
        continue;
      }
      Long minMs = computeSectorMinTransitMs(sector, warpAdj, effectiveSpeed, config);
      if (minMs != null) {
        bounds.put(sector.id(), minMs);
      }
    }
    return bounds;
  }

  private static Long computeSectorMinTransitMs(
      Sector sector,
      Map<GateNode, List<GateNode>> warpAdj,
      double effectiveSpeed,
      TransitConfig config) {
    var linkedGates = new ArrayList<Gate>();
    for (Gate gate : sector.gates().values()) {
      if (warpAdj.containsKey(new GateNode(sector.id(), gate.id()))) {
        linkedGates.add(gate);
      }
    }
    if (linkedGates.size() < 2) {
      return null;
    }
    long minMs = Long.MAX_VALUE;
    for (int i = 0; i < linkedGates.size(); i++) {
      for (int j = i + 1; j < linkedGates.size(); j++) {
        double dist = effectiveGateDistance(linkedGates.get(i), linkedGates.get(j));
        long segMs = segmentRunTimeMs(dist, effectiveSpeed, config.skillDisplacementAllowance());
        if (segMs < minMs) {
          minMs = segMs;
        }
      }
    }
    return minMs;
  }

  private static List<String> reconstructSectorPath(SearchState goal) {
    var reversed = new ArrayList<String>();
    for (SearchState cur = goal; cur != null; cur = cur.parent()) {
      String sectorId = cur.node().sectorId();
      if (reversed.isEmpty() || !reversed.getLast().equals(sectorId)) {
        reversed.add(sectorId);
      }
    }
    Collections.reverse(reversed);
    return reversed;
  }

  private static double effectiveGateDistance(Gate inGate, Gate outGate) {
    double dx = outGate.position().x() - inGate.position().x();
    double dz = outGate.position().z() - inGate.position().z();
    double rIn = inGate.radius() == null ? 0.0 : inGate.radius();
    double rOut = outGate.radius() == null ? 0.0 : outGate.radius();
    return Math.max(0.0, Math.hypot(dx, dz) - rIn - rOut);
  }

  private static long segmentRunTimeMs(
      double effectiveDistance, double effectiveSpeed, double skillDisplacementAllowance) {
    double runnable = Math.max(0.0, effectiveDistance - skillDisplacementAllowance);
    if (runnable <= 0.0) {
      return 0L;
    }
    return (long) Math.floor((runnable / effectiveSpeed) * 1000.0);
  }
}
