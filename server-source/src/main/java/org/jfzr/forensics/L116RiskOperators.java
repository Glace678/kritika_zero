/* 【模块职责】实现星型归集中心检测（唯一入度、入出比、净流入集中度与基尼系数）与拍卖行 MAD 溢价离群评分算子。
 * 【上游入口与下游输出】上游接收 L116FlowGraph 与洗金环命中；下游输出确定性排序的 StarHubHit 与 AuctionOutlierHit 列表。
 * 【线程模型与不变量】纯函数式只读计算，无共享可变状态，不触碰任何写库或封号接口。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁引入写库或封号调用，修改后运行 python3 server-source/build.py 与 L116RmtFlowGraphEngineTest。
 */

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.forensics.L116ForensicsModels.AuctionOutlierHit;
import org.jfzr.forensics.L116ForensicsModels.ForensicsConfig;
import org.jfzr.forensics.L116ForensicsModels.StarHubHit;
import org.jfzr.forensics.L116ForensicsModels.WashCycleHit;

final class L116RiskOperators {
  private L116RiskOperators() {}

  static List<StarHubHit> detectStarHubs(L116FlowGraph g, ForensicsConfig config) {
    List<StarHubHit> hits = new ArrayList<>();
    for (int u = 0; u < g.nodeCount; u++) {
      int uniqueIn = g.uniqueInDegree(u);
      if (uniqueIn < config.starMinUniqueSources()) {
        continue;
      }
      int uniqueOut = g.uniqueOutDegree(u);
      double inOutRatio = (double) uniqueIn / Math.max(1, uniqueOut);
      if (inOutRatio < config.starMinInOutRatio()) {
        continue;
      }
      StarHubHit hit = evaluateStarCandidate(g, u, uniqueIn, uniqueOut, inOutRatio, config);
      if (hit != null) {
        hits.add(hit);
      }
    }
    hits.sort(Comparator.comparingDouble(StarHubHit::riskScore).reversed()
        .thenComparing(StarHubHit::hubAccount));
    return hits;
  }

  private static StarHubHit evaluateStarCandidate(
      L116FlowGraph g, int u, int uniqueIn, int uniqueOut, double inOutRatio, ForensicsConfig cfg) {
    long totalIn = 0L;
    long totalOut = 0L;
    HashMap<Integer, Long> perSource = new HashMap<>(uniqueIn * 2);
    for (int p = g.inHead[u]; p < g.inHead[u + 1]; p++) {
      int e = g.inEdgeIdx[p];
      long amt = g.amount[e];
      totalIn += amt;
      perSource.merge(g.src[e], amt, Long::sum);
    }
    for (int p = g.outHead[u]; p < g.outHead[u + 1]; p++) {
      totalOut += g.amount[g.outEdgeIdx[p]];
    }
    if (totalIn <= 0L) {
      return null;
    }
    double netInflowRatio = Math.max(0.0, (double) (totalIn - totalOut) / (double) totalIn);
    if (netInflowRatio < cfg.starMinNetInflowRatio()) {
      return null;
    }
    double gini = computeGini(perSource);
    if (gini > cfg.starMaxInflowGini()) {
      return null;
    }
    List<String> feeders = new ArrayList<>(uniqueIn);
    for (int p = g.uniqueInHead[u]; p < g.uniqueInHead[u + 1]; p++) {
      feeders.add(g.accounts[g.uniqueInSrc[p]]);
    }
    double degreeScore = Math.min(1.0, (double) uniqueIn / (cfg.starMinUniqueSources() * 2.0));
    double risk = Math.min(1.0, 0.45 * degreeScore + 0.35 * netInflowRatio + 0.20 * (1.0 - gini));
    return new StarHubHit(
        g.accounts[u], uniqueIn, uniqueOut, inOutRatio, netInflowRatio,
        gini, totalIn, totalOut, risk, feeders);
  }

  private static double computeGini(HashMap<Integer, Long> perSource) {
    int m = perSource.size();
    if (m <= 1) {
      return 0.0;
    }
    long[] vals = new long[m];
    int idx = 0;
    double sum = 0.0;
    for (long v : perSource.values()) {
      vals[idx++] = v;
      sum += v;
    }
    if (sum <= 0.0) {
      return 0.0;
    }
    Arrays.sort(vals);
    double weighted = 0.0;
    for (int i = 0; i < m; i++) {
      weighted += (2.0 * (i + 1) - m - 1.0) * vals[i];
    }
    return Math.max(0.0, Math.min(1.0, weighted / (m * sum)));
  }

  static List<AuctionOutlierHit> detectAuctionOutliers(
      L116FlowGraph g,
      ForensicsConfig config,
      List<StarHubHit> starHubs,
      List<WashCycleHit> washCycles) {
    boolean[] priorFlagged = markPriorFlagged(g, starHubs, washCycles);
    TreeMap<String, List<Integer>> byItem = groupAuctionEdges(g);
    List<AuctionOutlierHit> hits = new ArrayList<>();

    for (Map.Entry<String, List<Integer>> entry : byItem.entrySet()) {
      List<Integer> edgeIds = entry.getValue();
      if (edgeIds.size() < config.auctionMinItemSamples()) {
        continue;
      }
      scoreAuctionItem(g, entry.getKey(), edgeIds, config, priorFlagged, hits);
    }
    hits.sort(Comparator.comparingDouble(AuctionOutlierHit::madScore).reversed()
        .thenComparingLong(AuctionOutlierHit::txId));
    return hits;
  }

  private static boolean[] markPriorFlagged(
      L116FlowGraph g, List<StarHubHit> starHubs, List<WashCycleHit> washCycles) {
    boolean[] flagged = new boolean[g.nodeCount];
    HashMap<String, Integer> idMap = accountIndexMap(g);
    for (StarHubHit hit : starHubs) {
      markAccount(idMap, flagged, hit.hubAccount());
      for (String feeder : hit.feederAccounts()) {
        markAccount(idMap, flagged, feeder);
      }
    }
    for (WashCycleHit cycle : washCycles) {
      for (String acc : cycle.accounts()) {
        markAccount(idMap, flagged, acc);
      }
    }
    return flagged;
  }

  private static void markAccount(HashMap<String, Integer> idMap, boolean[] flagged, String account) {
    Integer idx = idMap.get(account);
    if (idx != null) {
      flagged[idx] = true;
    }
  }

  private static TreeMap<String, List<Integer>> groupAuctionEdges(L116FlowGraph g) {
    TreeMap<String, List<Integer>> byItem = new TreeMap<>();
    for (int e = 0; e < g.edgeCount; e++) {
      if (g.reasonOpcode[e] == L116ForensicsModels.REASON_AUCTION && !g.itemId[e].isEmpty()) {
        byItem.computeIfAbsent(g.itemId[e], k -> new ArrayList<>()).add(e);
      }
    }
    return byItem;
  }

  private static void scoreAuctionItem(
      L116FlowGraph g,
      String itemId,
      List<Integer> edgeIds,
      ForensicsConfig config,
      boolean[] priorFlagged,
      List<AuctionOutlierHit> out) {
    int count = edgeIds.size();
    double[] prices = new double[count];
    for (int i = 0; i < count; i++) {
      prices[i] = g.unitPrice[edgeIds.get(i)];
    }
    double median = medianOf(prices);
    double[] devs = new double[count];
    for (int i = 0; i < count; i++) {
      devs[i] = Math.abs(prices[i] - median);
    }
    double mad = medianOf(devs);
    double effectiveMad = Math.max(mad, Math.max(1.0, median * 0.05));

    for (int e : edgeIds) {
      AuctionOutlierHit hit = evaluateAuctionEdge(
          g, e, itemId, median, mad, effectiveMad, config, priorFlagged);
      if (hit != null) {
        out.add(hit);
      }
    }
  }

  private static AuctionOutlierHit evaluateAuctionEdge(
      L116FlowGraph g,
      int e,
      String itemId,
      double median,
      double mad,
      double effectiveMad,
      ForensicsConfig config,
      boolean[] priorFlagged) {
    double unitPrice = g.unitPrice[e];
    double ratio = median > 0.0 ? unitPrice / median : unitPrice;
    double madScore = (unitPrice - median) / effectiveMad;
    if (madScore < config.auctionMadMultiplier() || ratio < config.auctionMinPriceRatio()) {
      return null;
    }
    boolean isJunkOrExtreme = median <= config.auctionJunkMaxMedianPrice()
        || ratio >= config.auctionMinPriceRatio() * 2.0;
    if (!isJunkOrExtreme) {
      return null;
    }
    int buyer = g.src[e];
    int seller = g.dst[e];
    if (!isCoGraphLinked(g, buyer, seller, e, priorFlagged)) {
      return null;
    }
    double risk = Math.min(1.0, 0.50 + 0.25 * Math.min(1.0, ratio / 10.0)
        + 0.25 * Math.min(1.0, madScore / 20.0));
    return new AuctionOutlierHit(
        g.txId[e], g.timestampMs[e], g.accounts[buyer], g.accounts[seller],
        itemId, g.itemUid[e], g.amount[e], median, mad, ratio, madScore, true, risk);
  }

  private static boolean isCoGraphLinked(
      L116FlowGraph g, int buyer, int seller, int edgeIdx, boolean[] priorFlagged) {
    if (priorFlagged[buyer] || priorFlagged[seller]) {
      return true;
    }
    if (g.hasOtherEdgeBetween(buyer, seller, edgeIdx)) {
      return true;
    }
    return g.hasSharedUndirectedNeighbor(buyer, seller);
  }

  private static double medianOf(double[] values) {
    double[] sorted = Arrays.copyOf(values, values.length);
    Arrays.sort(sorted);
    int mid = sorted.length / 2;
    if ((sorted.length & 1) == 1) {
      return sorted[mid];
    }
    return (sorted[mid - 1] + sorted[mid]) * 0.5;
  }

  private static HashMap<String, Integer> accountIndexMap(L116FlowGraph g) {
    HashMap<String, Integer> map = new HashMap<>(g.nodeCount * 2);
    for (int i = 0; i < g.nodeCount; i++) {
      map.put(g.accounts[i], i);
    }
    return map;
  }
}
