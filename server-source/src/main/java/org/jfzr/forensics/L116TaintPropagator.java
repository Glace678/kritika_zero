/* 【模块职责】实现按时间戳顺序推进的资金源头污点传播算子（带衰减与上限保护）与最小可解释证据子图构造。
 * 【上游入口与下游输出】上游接收 L116FlowGraph 与前三类算子命中；下游输出 AccountTaintResult 与 EvidenceSubgraph。
 * 【线程模型与不变量】纯内存只读遍历，按确定性排序输出账号污点占比与证据节点/边，不修改图或外部存储。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁引入写库或封号调用，修改后运行 python3 server-source/build.py 与 L116RmtFlowGraphEngineTest。
 */

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.forensics.L116ForensicsModels.AccountTaintResult;
import org.jfzr.forensics.L116ForensicsModels.AuctionOutlierHit;
import org.jfzr.forensics.L116ForensicsModels.EvidenceEdge;
import org.jfzr.forensics.L116ForensicsModels.EvidenceNode;
import org.jfzr.forensics.L116ForensicsModels.EvidenceSubgraph;
import org.jfzr.forensics.L116ForensicsModels.ForensicsConfig;
import org.jfzr.forensics.L116ForensicsModels.StarHubHit;
import org.jfzr.forensics.L116ForensicsModels.WashCycleHit;

final class L116TaintPropagator {
  private static final int UNREACHED_HOP = Integer.MAX_VALUE / 4;

  private L116TaintPropagator() {}

  record TaintOutcome(List<AccountTaintResult> taintedAccounts, EvidenceSubgraph evidenceSubgraph) {}

  static TaintOutcome propagate(
      L116FlowGraph g,
      ForensicsConfig config,
      List<StarHubHit> starHubs,
      List<WashCycleHit> washCycles,
      List<AuctionOutlierHit> auctionOutliers) {
    return propagate(g, config, starHubs, washCycles, auctionOutliers, Map.of());
  }

  static TaintOutcome propagate(
      L116FlowGraph g,
      ForensicsConfig config,
      List<StarHubHit> starHubs,
      List<WashCycleHit> washCycles,
      List<AuctionOutlierHit> auctionOutliers,
      Map<String, Long> legitimateGoldByAccount) {
    if (g.nodeCount == 0) {
      return new TaintOutcome(List.of(), new EvidenceSubgraph(List.of(), List.of()));
    }
    TaintState st = new TaintState(g.nodeCount);
    HashMap<String, Integer> idMap = accountIndexMap(g);
    preloadLegitimateGold(g, st, legitimateGoldByAccount);
    seedTaintSources(g, idMap, st, starHubs, washCycles, auctionOutliers);
    runChronologicalPropagation(g, config, st);
    List<AccountTaintResult> results = collectTaintResults(g, config, st);
    EvidenceSubgraph subgraph = buildEvidenceSubgraph(
        g, config, st, results, starHubs, washCycles, auctionOutliers);
    return new TaintOutcome(results, subgraph);
  }

  private static void preloadLegitimateGold(
      L116FlowGraph g, TaintState st, Map<String, Long> legitimateGoldByAccount) {
    if (legitimateGoldByAccount == null || legitimateGoldByAccount.isEmpty()) {
      return;
    }
    for (int i = 0; i < g.nodeCount; i++) {
      Long legit = legitimateGoldByAccount.get(g.accounts[i]);
      if (legit != null && legit > 0L) {
        st.totalVolume[i] += (double) legit;
      }
    }
  }

  private static void seedTaintSources(
      L116FlowGraph g,
      HashMap<String, Integer> idMap,
      TaintState st,
      List<StarHubHit> starHubs,
      List<WashCycleHit> washCycles,
      List<AuctionOutlierHit> auctionOutliers) {
    for (StarHubHit hit : starHubs) {
      seedAccount(g, idMap, st, hit.hubAccount(), "STAR_HUB");
    }
    for (WashCycleHit cycle : washCycles) {
      for (String acc : cycle.accounts()) {
        seedAccount(g, idMap, st, acc, "WASH_CYCLE");
      }
    }
    for (AuctionOutlierHit outlier : auctionOutliers) {
      seedAccount(g, idMap, st, outlier.buyerAccount(), "AUCTION_OUTLIER");
      seedAccount(g, idMap, st, outlier.sellerAccount(), "AUCTION_OUTLIER");
    }
  }

  private static void seedAccount(
      L116FlowGraph g, HashMap<String, Integer> idMap, TaintState st, String acc, String tag) {
    Integer u = idMap.get(acc);
    if (u == null) {
      return;
    }
    st.isSeed[u] = true;
    st.hop[u] = 0;
    st.ratio[u] = 1.0;
    st.tags.computeIfAbsent(u, k -> new LinkedHashSet<>()).add(tag);
    long totalIn = sumIncoming(g, u);
    double base = Math.max(1.0, Math.max((double) totalIn, st.totalVolume[u]));
    st.taintedVolume[u] = Math.max(st.taintedVolume[u], base);
    st.totalVolume[u] = Math.max(st.totalVolume[u], base);
  }

  private static long sumIncoming(L116FlowGraph g, int u) {
    long sum = 0L;
    for (int p = g.inHead[u]; p < g.inHead[u + 1]; p++) {
      sum += g.amount[g.inEdgeIdx[p]];
    }
    return sum;
  }

  private static void runChronologicalPropagation(
      L116FlowGraph g, ForensicsConfig config, TaintState st) {
    for (int e = 0; e < g.edgeCount; e++) {
      int u = g.src[e];
      int v = g.dst[e];
      double amt = g.amount[e];
      st.totalVolume[v] += amt;
      if (st.ratio[u] > 0.0 && st.hop[u] < config.maxTaintHops()) {
        double flow = amt * st.ratio[u] * config.taintDecayFactor();
        st.taintedVolume[v] += flow;
        st.hop[v] = Math.min(st.hop[v], st.hop[u] + 1);
        st.receivedTaint[v] = true;
        st.candidateTaintEdges.add(e);
      }
      if (!st.isSeed[v]) {
        st.ratio[v] = Math.min(1.0, st.taintedVolume[v] / Math.max(1.0, st.totalVolume[v]));
      }
    }
  }

  private static List<AccountTaintResult> collectTaintResults(
      L116FlowGraph g, ForensicsConfig config, TaintState st) {
    List<AccountTaintResult> results = new ArrayList<>();
    for (int u = 0; u < g.nodeCount; u++) {
      if (st.ratio[u] < config.taintReportThreshold()) {
        continue;
      }
      if (st.receivedTaint[u]) {
        st.tags.computeIfAbsent(u, k -> new LinkedHashSet<>()).add("TAINT_DOWNSTREAM");
      }
      List<String> reasons = new ArrayList<>(st.tags.getOrDefault(u, Set.of()));
      reasons.sort(String::compareTo);
      results.add(new AccountTaintResult(
          g.accounts[u], st.ratio[u], st.taintedVolume[u], st.totalVolume[u], st.hop[u], reasons));
    }
    for (int e : st.candidateTaintEdges) {
      if (st.ratio[g.dst[e]] >= config.taintReportThreshold()) {
        st.taintEdges.add(e);
      }
    }
    results.sort(Comparator.comparingDouble(AccountTaintResult::taintRatio).reversed()
        .thenComparingInt(AccountTaintResult::hopDistance)
        .thenComparing(AccountTaintResult::accountId));
    return results;
  }

  private static EvidenceSubgraph buildEvidenceSubgraph(
      L116FlowGraph g,
      ForensicsConfig config,
      TaintState st,
      List<AccountTaintResult> results,
      List<StarHubHit> starHubs,
      List<WashCycleHit> washCycles,
      List<AuctionOutlierHit> auctionOutliers) {
    List<EvidenceNode> nodes = new ArrayList<>();
    Set<String> includedAccounts = new LinkedHashSet<>();
    int maxNodes = Math.min(results.size(), config.maxEvidenceNodes());
    for (int i = 0; i < maxNodes; i++) {
      AccountTaintResult r = results.get(i);
      includedAccounts.add(r.accountId());
      nodes.add(new EvidenceNode(r.accountId(), r.taintRatio(), r.hopDistance(), r.seedReasons()));
    }
    Map<Long, EvidenceEdge> edgeMap = new LinkedHashMap<>();
    collectCoreEvidenceEdges(g, starHubs, washCycles, auctionOutliers, edgeMap, config.maxEvidenceEdges());
    collectTaintEvidenceEdges(g, st.taintEdges, includedAccounts, edgeMap, config.maxEvidenceEdges());
    List<EvidenceEdge> edges = new ArrayList<>(edgeMap.values());
    edges.sort(Comparator.comparingLong(EvidenceEdge::timestampMs)
        .thenComparingLong(EvidenceEdge::txId));
    return new EvidenceSubgraph(nodes, edges);
  }

  private static void collectCoreEvidenceEdges(
      L116FlowGraph g,
      List<StarHubHit> starHubs,
      List<WashCycleHit> washCycles,
      List<AuctionOutlierHit> auctionOutliers,
      Map<Long, EvidenceEdge> edgeMap,
      int maxEdges) {
    Set<Long> cycleTxIds = new LinkedHashSet<>();
    for (WashCycleHit cycle : washCycles) {
      cycleTxIds.addAll(cycle.txIds());
    }
    Set<Long> auctionTxIds = new LinkedHashSet<>();
    for (AuctionOutlierHit outlier : auctionOutliers) {
      auctionTxIds.add(outlier.txId());
    }
    Set<String> hubAccounts = new LinkedHashSet<>();
    for (StarHubHit hub : starHubs) {
      hubAccounts.add(hub.hubAccount());
    }
    for (int e = 0; e < g.edgeCount && edgeMap.size() < maxEdges; e++) {
      if (cycleTxIds.contains(g.txId[e])) {
        putEvidenceEdge(g, e, "WASH_CYCLE", edgeMap);
      } else if (auctionTxIds.contains(g.txId[e])) {
        putEvidenceEdge(g, e, "AUCTION_OUTLIER", edgeMap);
      } else if (hubAccounts.contains(g.accounts[g.dst[e]])) {
        putEvidenceEdge(g, e, "STAR_INFLOW", edgeMap);
      }
    }
  }

  private static void collectTaintEvidenceEdges(
      L116FlowGraph g,
      List<Integer> taintEdges,
      Set<String> includedAccounts,
      Map<Long, EvidenceEdge> edgeMap,
      int maxEdges) {
    for (int e : taintEdges) {
      if (edgeMap.size() >= maxEdges) {
        break;
      }
      if (includedAccounts.contains(g.accounts[g.src[e]])
          && includedAccounts.contains(g.accounts[g.dst[e]])) {
        putEvidenceEdge(g, e, "TAINT_FLOW", edgeMap);
      }
    }
  }

  private static void putEvidenceEdge(
      L116FlowGraph g, int e, String type, Map<Long, EvidenceEdge> edgeMap) {
    edgeMap.putIfAbsent(g.txId[e], new EvidenceEdge(
        g.txId[e], g.timestampMs[e], g.accounts[g.src[e]],
        g.accounts[g.dst[e]], g.amount[e], g.itemId[e], type));
  }

  private static HashMap<String, Integer> accountIndexMap(L116FlowGraph g) {
    HashMap<String, Integer> map = new HashMap<>(g.nodeCount * 2);
    for (int i = 0; i < g.nodeCount; i++) {
      map.put(g.accounts[i], i);
    }
    return map;
  }

  private static final class TaintState {
    final double[] taintedVolume;
    final double[] totalVolume;
    final double[] ratio;
    final int[] hop;
    final boolean[] isSeed;
    final boolean[] receivedTaint;
    final HashMap<Integer, Set<String>> tags = new HashMap<>();
    final List<Integer> candidateTaintEdges = new ArrayList<>();
    final List<Integer> taintEdges = new ArrayList<>();

    TaintState(int n) {
      this.taintedVolume = new double[n];
      this.totalVolume = new double[n];
      this.ratio = new double[n];
      this.hop = new int[n];
      this.isSeed = new boolean[n];
      this.receivedTaint = new boolean[n];
      Arrays.fill(this.hop, UNREACHED_HOP);
    }
  }
}
