// 【模块职责】基于 StageGraph 扇区传送门坐标与跨区连接计算起始扇区到 Boss 扇区的物理最短跑图距离与耗时下界。
// 【上游入口与下游输出】由 L118StageClearOutlierDetector 只读调用，输出单关卡物理最短距离与最小合法耗时（毫秒）。
// 【线程模型与不变量】纯静态无状态工具类；对空图、缺坐标或断连图返回 0.0 保守下界，不抛出运行期空指针。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整路径权重或门半径扣减后需运行 L118StageClearOutlierDetectorTest_PR1487 校验物理下界。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import org.jfzr.world.stage.StageGraph;

public final class L118StageTraversalBounds {
  private record NodeId(String sectorId, String gateId) {}

  private record Edge(NodeId target, double distance) {}

  private record PathStep(NodeId node, double distance) {}

  private L118StageTraversalBounds() {}

  public static long minPhysicalTraversalMs(
      double shortestDistance, double maxLegitimateMoveSpeed, double safetyFactor) {
    if (!Double.isFinite(shortestDistance) || shortestDistance <= 0.0) {
      return 0L;
    }
    if (!Double.isFinite(maxLegitimateMoveSpeed) || maxLegitimateMoveSpeed <= 0.0) {
      throw new IllegalArgumentException(
          "maxLegitimateMoveSpeed must be positive: " + maxLegitimateMoveSpeed);
    }
    if (!Double.isFinite(safetyFactor) || safetyFactor <= 0.0 || safetyFactor > 1.0) {
      throw new IllegalArgumentException("safetyFactor must be in (0, 1]: " + safetyFactor);
    }
    double minSeconds = (shortestDistance / maxLegitimateMoveSpeed) * safetyFactor;
    return Math.max(0L, (long) Math.floor(minSeconds * 1000.0));
  }

  public static double shortestTraversalDistance(StageGraph graph) {
    if (graph == null || graph.sectors().isEmpty() || graph.start() == null) {
      return 0.0;
    }
    StageGraph.Sector startSector = graph.sectors().get(graph.start());
    if (startSector == null || startSector.gates().isEmpty()) {
      return 0.0;
    }
    Set<String> bossSectors = findBossSectors(graph);
    if (bossSectors.isEmpty() || bossSectors.contains(graph.start())) {
      return 0.0;
    }
    Map<NodeId, List<Edge>> adjacency = buildAdjacency(graph);
    Set<NodeId> linkedNodes = collectLinkedNodes(graph);
    List<NodeId> startNodes = selectStartNodes(startSector, linkedNodes);
    return runDijkstra(adjacency, startNodes, bossSectors);
  }

  private static Set<String> findBossSectors(StageGraph graph) {
    Set<String> bossSectors = new HashSet<>();
    for (StageGraph.Sector sector : graph.sectors().values()) {
      if (sector.boss()) {
        bossSectors.add(sector.id());
      }
    }
    return bossSectors;
  }

  private static Map<NodeId, List<Edge>> buildAdjacency(StageGraph graph) {
    Map<NodeId, List<Edge>> adjacency = new HashMap<>();
    for (StageGraph.Sector sector : graph.sectors().values()) {
      addIntraSectorEdges(sector, adjacency);
    }
    for (StageGraph.Link link : graph.links()) {
      addPortalEdges(link, graph, adjacency);
    }
    return adjacency;
  }

  private static void addIntraSectorEdges(
      StageGraph.Sector sector, Map<NodeId, List<Edge>> adjacency) {
    List<StageGraph.Gate> gates = new ArrayList<>(sector.gates().values());
    for (int i = 0; i < gates.size(); i++) {
      StageGraph.Gate a = gates.get(i);
      NodeId idA = new NodeId(sector.id(), a.id());
      adjacency.computeIfAbsent(idA, ignored -> new ArrayList<>());
      for (int j = i + 1; j < gates.size(); j++) {
        StageGraph.Gate b = gates.get(j);
        NodeId idB = new NodeId(sector.id(), b.id());
        double dist = gateDistance(a, b);
        adjacency.computeIfAbsent(idA, ignored -> new ArrayList<>()).add(new Edge(idB, dist));
        adjacency.computeIfAbsent(idB, ignored -> new ArrayList<>()).add(new Edge(idA, dist));
      }
    }
  }

  private static void addPortalEdges(
      StageGraph.Link link, StageGraph graph, Map<NodeId, List<Edge>> adjacency) {
    List<StageGraph.Endpoint> endpoints = link.endpoints();
    for (int i = 0; i < endpoints.size(); i++) {
      StageGraph.Endpoint epA = endpoints.get(i);
      if (!hasGate(graph, epA)) {
        continue;
      }
      NodeId idA = new NodeId(epA.sector(), epA.gate());
      for (int j = i + 1; j < endpoints.size(); j++) {
        StageGraph.Endpoint epB = endpoints.get(j);
        if (!hasGate(graph, epB)) {
          continue;
        }
        NodeId idB = new NodeId(epB.sector(), epB.gate());
        adjacency.computeIfAbsent(idA, ignored -> new ArrayList<>()).add(new Edge(idB, 0.0));
        adjacency.computeIfAbsent(idB, ignored -> new ArrayList<>()).add(new Edge(idA, 0.0));
      }
    }
  }

  private static boolean hasGate(StageGraph graph, StageGraph.Endpoint endpoint) {
    StageGraph.Sector sector = graph.sectors().get(endpoint.sector());
    return sector != null && sector.gates().containsKey(endpoint.gate());
  }

  private static Set<NodeId> collectLinkedNodes(StageGraph graph) {
    Set<NodeId> linked = new HashSet<>();
    for (StageGraph.Link link : graph.links()) {
      for (StageGraph.Endpoint endpoint : link.endpoints()) {
        linked.add(new NodeId(endpoint.sector(), endpoint.gate()));
      }
    }
    return linked;
  }

  private static List<NodeId> selectStartNodes(
      StageGraph.Sector startSector, Set<NodeId> linkedNodes) {
    List<NodeId> unlinked = new ArrayList<>();
    List<NodeId> all = new ArrayList<>();
    for (String gateId : startSector.gates().keySet()) {
      NodeId node = new NodeId(startSector.id(), gateId);
      all.add(node);
      if (!linkedNodes.contains(node)) {
        unlinked.add(node);
      }
    }
    return unlinked.isEmpty() ? List.of(all.get(0)) : unlinked;
  }

  private static double runDijkstra(
      Map<NodeId, List<Edge>> adjacency, List<NodeId> startNodes, Set<String> bossSectors) {
    Map<NodeId, Double> dist = new HashMap<>();
    PriorityQueue<PathStep> pq = new PriorityQueue<>(Comparator.comparingDouble(PathStep::distance));
    for (NodeId start : startNodes) {
      dist.put(start, 0.0);
      pq.add(new PathStep(start, 0.0));
    }
    while (!pq.isEmpty()) {
      PathStep current = pq.poll();
      double known = dist.getOrDefault(current.node(), Double.POSITIVE_INFINITY);
      if (current.distance() > known) {
        continue;
      }
      if (bossSectors.contains(current.node().sectorId())) {
        return current.distance();
      }
      relaxNeighbors(current, adjacency, dist, pq);
    }
    return 0.0;
  }

  private static void relaxNeighbors(
      PathStep current,
      Map<NodeId, List<Edge>> adjacency,
      Map<NodeId, Double> dist,
      PriorityQueue<PathStep> pq) {
    List<Edge> edges = adjacency.get(current.node());
    if (edges == null) {
      return;
    }
    for (Edge edge : edges) {
      double nextDist = current.distance() + edge.distance();
      if (nextDist < dist.getOrDefault(edge.target(), Double.POSITIVE_INFINITY)) {
        dist.put(edge.target(), nextDist);
        pq.add(new PathStep(edge.target(), nextDist));
      }
    }
  }

  private static double gateDistance(StageGraph.Gate a, StageGraph.Gate b) {
    if (a.position() == null || b.position() == null) {
      return 0.0;
    }
    double dx = a.position().x() - b.position().x();
    double dz = a.position().z() - b.position().z();
    double raw = Math.hypot(dx, dz);
    double rA = a.radius() == null ? 0.0 : Math.max(0.0, a.radius());
    double rB = b.radius() == null ? 0.0 : Math.max(0.0, b.radius());
    return Math.max(0.0, raw - rA - rB);
  }
}
