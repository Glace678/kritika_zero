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
import java.util.Map;
import java.util.TreeMap;

final class L119LouvainClusterer {
  private static final double GAIN_EPSILON = 1e-12;
  private static final int MAX_COARSEN_LEVELS = 4;

  private L119LouvainClusterer() {}

  record WeightedEdge(int target, double weight) {}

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
    double[][] weights = buildSubgraphWeights(component, globalAdj, globalToLocal);
    int curN = n;
    double[][] curWeights = weights;
    int[] curMembers = new int[n];
    for (int i = 0; i < n; i++) {
      curMembers[i] = i;
    }

    for (int level = 0; level < MAX_COARSEN_LEVELS; level++) {
      int[] comm = optimizeModularityPass(curN, curWeights, maxRounds);
      int uniqueCount = relabelCompact(comm);
      remapOriginalMembers(curMembers, comm);
      if (uniqueCount == curN || uniqueCount <= 1) {
        break;
      }
      curWeights = coarsenGraph(curN, curWeights, comm, uniqueCount);
      curN = uniqueCount;
    }
    return collectCommunities(component, curMembers);
  }

  private static int[] buildLocalIndexMap(List<Integer> component, int globalSize) {
    int[] map = new int[globalSize];
    Arrays.fill(map, -1);
    for (int i = 0; i < component.size(); i++) {
      map[component.get(i)] = i;
    }
    return map;
  }

  private static double[][] buildSubgraphWeights(
      List<Integer> component, List<List<WeightedEdge>> globalAdj, int[] globalToLocal) {
    int n = component.size();
    double[][] matrix = new double[n][n];
    for (int uLocal = 0; uLocal < n; uLocal++) {
      int uGlobal = component.get(uLocal);
      for (WeightedEdge edge : globalAdj.get(uGlobal)) {
        int vLocal = globalToLocal[edge.target()];
        if (vLocal >= 0) {
          matrix[uLocal][vLocal] = edge.weight();
        }
      }
    }
    return matrix;
  }

  private static int[] optimizeModularityPass(int n, double[][] weights, int maxRounds) {
    double[] degree = new double[n];
    double twoM = 0.0;
    for (int i = 0; i < n; i++) {
      for (int j = 0; j < n; j++) {
        degree[i] += weights[i][j];
      }
      twoM += degree[i];
    }
    int[] comm = new int[n];
    double[] sigmaTot = new double[n];
    for (int i = 0; i < n; i++) {
      comm[i] = i;
      sigmaTot[i] = degree[i];
    }
    if (twoM <= GAIN_EPSILON) {
      return comm;
    }
    for (int round = 0; round < maxRounds; round++) {
      boolean moved = runSingleLocalRound(n, weights, degree, twoM, comm, sigmaTot);
      if (!moved) {
        break;
      }
    }
    return comm;
  }

  private static boolean runSingleLocalRound(
      int n, double[][] weights, double[] degree, double twoM, int[] comm, double[] sigmaTot) {
    boolean movedAny = false;
    for (int node = 0; node < n; node++) {
      int oldComm = comm[node];
      double ki = degree[node];
      sigmaTot[oldComm] -= ki;
      int bestComm = findBestCommunity(node, oldComm, ki, twoM, n, weights, comm, sigmaTot);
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
      double twoM,
      int n,
      double[][] weights,
      int[] comm,
      double[] sigmaTot) {
    TreeMap<Integer, Double> commWeights = new TreeMap<>();
    commWeights.put(oldComm, 0.0);
    for (int neighbor = 0; neighbor < n; neighbor++) {
      if (neighbor != node && weights[node][neighbor] > 0.0) {
        commWeights.merge(comm[neighbor], weights[node][neighbor], Double::sum);
      }
    }
    int bestComm = oldComm;
    double bestScore = modularityScore(commWeights.get(oldComm), sigmaTot[oldComm], ki, twoM);
    for (Map.Entry<Integer, Double> entry : commWeights.entrySet()) {
      int candidate = entry.getKey();
      double score = modularityScore(entry.getValue(), sigmaTot[candidate], ki, twoM);
      if (score > bestScore + GAIN_EPSILON) {
        bestScore = score;
        bestComm = candidate;
      }
    }
    return bestComm;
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

  private static double[][] coarsenGraph(int n, double[][] weights, int[] comm, int uniqueCount) {
    double[][] next = new double[uniqueCount][uniqueCount];
    for (int i = 0; i < n; i++) {
      int ci = comm[i];
      for (int j = 0; j < n; j++) {
        if (weights[i][j] > 0.0) {
          next[ci][comm[j]] += weights[i][j];
        }
      }
    }
    return next;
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
