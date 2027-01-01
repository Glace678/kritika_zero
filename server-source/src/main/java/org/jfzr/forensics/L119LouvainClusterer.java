// 【模块职责】在稀疏无向加权图上提取连通分量并执行确定性加权 Louvain 社区聚类。
// 【上游入口与下游输出】由 L119BotClusterCorrelator 传入硬门控建边后的图，输出规模达标的有序社区列表。
// 【线程模型与不变量】纯函数无共享状态；固定节点升序与社区号升序遍历，保证 100% 确定性复现。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持确定性遍历顺序与最多 maxRounds 轮收敛保护，改后运行 L119BotClusterCorrelatorTest_PR1439。

package org.jfzr.forensics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

final class L119LouvainClusterer {
  private static final double GAIN_EPSILON = 1e-12;
  private static final double MERGE_CONDUCTANCE_THRESHOLD = 0.20;
  private static final int MAX_COARSEN_LEVELS = 4;

  private L119LouvainClusterer() {}

  record WeightedEdge(int target, double weight) {}

  private record SparseGraph(
      int nodeCount, int[][] neighbors, double[][] weights, double[] degree, double twoM) {}

  private static final class Workspace {
    final double[] commWeightAcc;
    final int[] touchedComms;
    final boolean[] touchedMark;

    Workspace(int size) {
      this.commWeightAcc = new double[size];
      this.touchedComms = new int[size];
      this.touchedMark = new boolean[size];
    }
  }

  static List<List<Integer>> cluster(
      int nodeCount, List<List<WeightedEdge>> adjacency, int minClusterSize, int maxRounds) {
    List<List<Integer>> components = extractComponents(nodeCount, adjacency, minClusterSize);
    List<List<Integer>> communities = new ArrayList<>();
    for (List<Integer> component : components) {
      List<List<Integer>> split = runDeterministicLouvain(component, adjacency, maxRounds);
      for (List<Integer> group : split) {
        if (group.size() >= minClusterSize) {
          Collections.sort(group);
          communities.add(group);
        }
      }
    }
    return communities;
  }

  private static List<List<Integer>> extractComponents(
      int nodeCount, List<List<WeightedEdge>> adjacency, int minClusterSize) {
    boolean[] visited = new boolean[nodeCount];
    List<List<Integer>> components = new ArrayList<>();
    for (int start = 0; start < nodeCount; start++) {
      if (visited[start] || adjacency.get(start).isEmpty()) {
        continue;
      }
      List<Integer> comp = bfsComponent(start, adjacency, visited);
      if (comp.size() >= minClusterSize) {
        Collections.sort(comp);
        components.add(comp);
      }
    }
    return components;
  }

  private static List<Integer> bfsComponent(
      int start, List<List<WeightedEdge>> adjacency, boolean[] visited) {
    List<Integer> comp = new ArrayList<>();
    ArrayDeque<Integer> queue = new ArrayDeque<>();
    visited[start] = true;
    queue.addLast(start);
    while (!queue.isEmpty()) {
      int u = queue.removeFirst();
      comp.add(u);
      for (WeightedEdge edge : adjacency.get(u)) {
        if (!visited[edge.target()]) {
          visited[edge.target()] = true;
          queue.addLast(edge.target());
        }
      }
    }
    return comp;
  }

  private static List<List<Integer>> runDeterministicLouvain(
      List<Integer> component, List<List<WeightedEdge>> globalAdj, int maxRounds) {
    int n = component.size();
    int[] globalToLocal = buildLocalIndexMap(component, globalAdj.size());
    SparseGraph baseGraph = buildSubgraph(component, globalAdj, globalToLocal);
    SparseGraph curGraph = baseGraph;
    int[] curMembers = new int[n];
    for (int i = 0; i < n; i++) {
      curMembers[i] = i;
    }
    int uniqueCount = n;
    for (int level = 0; level < MAX_COARSEN_LEVELS; level++) {
      int[] comm = optimizeModularityPass(curGraph, maxRounds);
      uniqueCount = relabelCompact(comm);
      remapOriginalMembers(curMembers, comm);
      if (uniqueCount == curGraph.nodeCount() || uniqueCount <= 1) {
        break;
      }
      curGraph = coarsenGraph(curGraph, comm, uniqueCount);
    }
    if (uniqueCount > 1) {
      mergeHighConductanceCommunities(baseGraph, curMembers, uniqueCount);
    }
    return collectCommunities(component, curMembers);
  }

  private static void mergeHighConductanceCommunities(
      SparseGraph baseGraph, int[] memberToComm, int commCount) {
    SparseGraph coarsened = coarsenGraph(baseGraph, memberToComm, commCount);
    int curCount = commCount;
    while (curCount > 1) {
      int[] bestPair = findHighestConductancePair(coarsened);
      if (bestPair == null) {
        break;
      }
      int keep = bestPair[0];
      int drop = bestPair[1];
      int[] mergeMap = new int[curCount];
      for (int c = 0; c < curCount; c++) {
        mergeMap[c] = c == drop ? keep : c;
      }
      int nextCount = relabelCompact(mergeMap);
      remapOriginalMembers(memberToComm, mergeMap);
      if (nextCount == curCount) {
        break;
      }
      curCount = nextCount;
      if (curCount > 1) {
        coarsened = coarsenGraph(coarsened, mergeMap, curCount);
      }
    }
  }

  private static int[] findHighestConductancePair(SparseGraph coarsened) {
    int n = coarsened.nodeCount();
    double[] degree = coarsened.degree();
    int bestA = -1;
    int bestB = -1;
    double bestRatio = MERGE_CONDUCTANCE_THRESHOLD;
    for (int a = 0; a < n; a++) {
      int[] nbrs = coarsened.neighbors()[a];
      double[] wts = coarsened.weights()[a];
      for (int i = 0; i < nbrs.length; i++) {
        int b = nbrs[i];
        if (b <= a) {
          continue;
        }
        double minDeg = Math.min(degree[a], degree[b]);
        double ratio = minDeg > GAIN_EPSILON ? wts[i] / minDeg : 0.0;
        if (ratio >= bestRatio + GAIN_EPSILON || (bestA < 0 && ratio >= MERGE_CONDUCTANCE_THRESHOLD)) {
          bestRatio = ratio;
          bestA = a;
          bestB = b;
        }
      }
    }
    return bestA < 0 ? null : new int[] {bestA, bestB};
  }

  private static int[] buildLocalIndexMap(List<Integer> component, int globalSize) {
    int[] map = new int[globalSize];
    Arrays.fill(map, -1);
    for (int i = 0; i < component.size(); i++) {
      map[component.get(i)] = i;
    }
    return map;
  }

  private static SparseGraph buildSubgraph(
      List<Integer> component, List<List<WeightedEdge>> globalAdj, int[] globalToLocal) {
    int n = component.size();
    int[][] neighbors = new int[n][];
    double[][] weights = new double[n][];
    double[] degree = new double[n];
    double twoM = 0.0;
    for (int uLocal = 0; uLocal < n; uLocal++) {
      List<WeightedEdge> edges = globalAdj.get(component.get(uLocal));
      int count = countLocalEdges(edges, globalToLocal);
      int[] nbrs = new int[count];
      double[] wts = new double[count];
      double deg = fillLocalEdges(edges, globalToLocal, nbrs, wts);
      neighbors[uLocal] = nbrs;
      weights[uLocal] = wts;
      degree[uLocal] = deg;
      twoM += deg;
    }
    return new SparseGraph(n, neighbors, weights, degree, twoM);
  }

  private static int countLocalEdges(List<WeightedEdge> edges, int[] globalToLocal) {
    int count = 0;
    for (WeightedEdge edge : edges) {
      if (globalToLocal[edge.target()] >= 0) {
        count++;
      }
    }
    return count;
  }

  private static double fillLocalEdges(
      List<WeightedEdge> edges, int[] globalToLocal, int[] nbrs, double[] wts) {
    int pos = 0;
    double deg = 0.0;
    for (WeightedEdge edge : edges) {
      int vLocal = globalToLocal[edge.target()];
      if (vLocal >= 0) {
        nbrs[pos] = vLocal;
        wts[pos] = edge.weight();
        deg += edge.weight();
        pos++;
      }
    }
    return deg;
  }

  private static int[] optimizeModularityPass(SparseGraph graph, int maxRounds) {
    int n = graph.nodeCount();
    int[] comm = new int[n];
    double[] sigmaTot = new double[n];
    double[] degree = graph.degree();
    for (int i = 0; i < n; i++) {
      comm[i] = i;
      sigmaTot[i] = degree[i];
    }
    if (graph.twoM() <= GAIN_EPSILON) {
      return comm;
    }
    Workspace ws = new Workspace(n);
    for (int round = 0; round < maxRounds; round++) {
      boolean moved = runSingleLocalRound(graph, comm, sigmaTot, ws);
      if (!moved) {
        break;
      }
    }
    return comm;
  }

  private static boolean runSingleLocalRound(
      SparseGraph graph, int[] comm, double[] sigmaTot, Workspace ws) {
    boolean movedAny = false;
    int n = graph.nodeCount();
    double[] degree = graph.degree();
    for (int node = 0; node < n; node++) {
      int oldComm = comm[node];
      double ki = degree[node];
      sigmaTot[oldComm] -= ki;
      int bestComm = findBestCommunity(node, oldComm, ki, graph, comm, sigmaTot, ws);
      sigmaTot[bestComm] += ki;
      if (bestComm != oldComm) {
        comm[node] = bestComm;
        movedAny = true;
      }
    }
    return movedAny;
  }

  private static int findBestCommunity(
      int node,
      int oldComm,
      double ki,
      SparseGraph graph,
      int[] comm,
      double[] sigmaTot,
      Workspace ws) {
    int touchedCount = collectNeighborCommunities(node, oldComm, graph, comm, ws);
    Arrays.sort(ws.touchedComms, 0, touchedCount);
    double twoM = graph.twoM();
    int bestComm = oldComm;
    double bestScore = modularityScore(ws.commWeightAcc[oldComm], sigmaTot[oldComm], ki, twoM);
    for (int i = 0; i < touchedCount; i++) {
      int candidate = ws.touchedComms[i];
      double score = modularityScore(ws.commWeightAcc[candidate], sigmaTot[candidate], ki, twoM);
      if (score > bestScore + GAIN_EPSILON) {
        bestScore = score;
        bestComm = candidate;
      }
    }
    clearWorkspace(ws, touchedCount);
    return bestComm;
  }

  private static int collectNeighborCommunities(
      int node, int oldComm, SparseGraph graph, int[] comm, Workspace ws) {
    int touchedCount = 0;
    ws.touchedMark[oldComm] = true;
    ws.commWeightAcc[oldComm] = 0.0;
    ws.touchedComms[touchedCount++] = oldComm;
    int[] nbrs = graph.neighbors()[node];
    double[] wts = graph.weights()[node];
    for (int i = 0; i < nbrs.length; i++) {
      int neighbor = nbrs[i];
      if (neighbor == node || wts[i] <= 0.0) {
        continue;
      }
      int c = comm[neighbor];
      if (!ws.touchedMark[c]) {
        ws.touchedMark[c] = true;
        ws.commWeightAcc[c] = wts[i];
        ws.touchedComms[touchedCount++] = c;
      } else {
        ws.commWeightAcc[c] += wts[i];
      }
    }
    return touchedCount;
  }

  private static void clearWorkspace(Workspace ws, int touchedCount) {
    for (int i = 0; i < touchedCount; i++) {
      int c = ws.touchedComms[i];
      ws.touchedMark[c] = false;
      ws.commWeightAcc[c] = 0.0;
    }
  }

  private static double modularityScore(double kIn, double sigmaTot, double ki, double twoM) {
    return kIn - (sigmaTot * ki) / twoM;
  }

  private static int relabelCompact(int[] comm) {
    int[] remap = new int[comm.length];
    Arrays.fill(remap, -1);
    int nextId = 0;
    for (int i = 0; i < comm.length; i++) {
      int old = comm[i];
      if (remap[old] < 0) {
        remap[old] = nextId++;
      }
      comm[i] = remap[old];
    }
    return nextId;
  }

  private static void remapOriginalMembers(int[] originalMembers, int[] comm) {
    for (int i = 0; i < originalMembers.length; i++) {
      originalMembers[i] = comm[originalMembers[i]];
    }
  }

  private static SparseGraph coarsenGraph(SparseGraph graph, int[] comm, int uniqueCount) {
    int[][] commMembers = groupByCommunity(comm, uniqueCount);
    int[][] nextNeighbors = new int[uniqueCount][];
    double[][] nextWeights = new double[uniqueCount][];
    double[] nextDegree = new double[uniqueCount];
    double twoM = 0.0;
    Workspace ws = new Workspace(uniqueCount);
    for (int ci = 0; ci < uniqueCount; ci++) {
      int touchedCount = accumulateCoarsenedEdges(commMembers[ci], graph, comm, ws);
      Arrays.sort(ws.touchedComms, 0, touchedCount);
      int[] nbrs = new int[touchedCount];
      double[] wts = new double[touchedCount];
      double deg = 0.0;
      for (int i = 0; i < touchedCount; i++) {
        int cj = ws.touchedComms[i];
        double w = ws.commWeightAcc[cj];
        nbrs[i] = cj;
        wts[i] = w;
        deg += w;
      }
      clearWorkspace(ws, touchedCount);
      nextNeighbors[ci] = nbrs;
      nextWeights[ci] = wts;
      nextDegree[ci] = deg;
      twoM += deg;
    }
    return new SparseGraph(uniqueCount, nextNeighbors, nextWeights, nextDegree, twoM);
  }

  private static int[][] groupByCommunity(int[] comm, int uniqueCount) {
    int[] counts = new int[uniqueCount];
    for (int c : comm) {
      counts[c]++;
    }
    int[][] members = new int[uniqueCount][];
    for (int c = 0; c < uniqueCount; c++) {
      members[c] = new int[counts[c]];
    }
    int[] cursor = new int[uniqueCount];
    for (int u = 0; u < comm.length; u++) {
      int c = comm[u];
      members[c][cursor[c]++] = u;
    }
    return members;
  }

  private static int accumulateCoarsenedEdges(
      int[] members, SparseGraph graph, int[] comm, Workspace ws) {
    int touchedCount = 0;
    for (int u : members) {
      int[] nbrs = graph.neighbors()[u];
      double[] wts = graph.weights()[u];
      for (int i = 0; i < nbrs.length; i++) {
        double w = wts[i];
        if (w <= 0.0) {
          continue;
        }
        int cj = comm[nbrs[i]];
        if (!ws.touchedMark[cj]) {
          ws.touchedMark[cj] = true;
          ws.commWeightAcc[cj] = w;
          ws.touchedComms[touchedCount++] = cj;
        } else {
          ws.commWeightAcc[cj] += w;
        }
      }
    }
    return touchedCount;
  }

  private static List<List<Integer>> collectCommunities(
      List<Integer> component, int[] memberToComm) {
    TreeMap<Integer, List<Integer>> grouped = new TreeMap<>();
    for (int i = 0; i < component.size(); i++) {
      grouped.computeIfAbsent(memberToComm[i], unused -> new ArrayList<>()).add(component.get(i));
    }
    return new ArrayList<>(grouped.values());
  }
}
