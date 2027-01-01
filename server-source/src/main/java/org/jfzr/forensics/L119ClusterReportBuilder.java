// 【模块职责】汇总 Louvain 社区聚类结果，生成按置信度排序的 BotClusterReport 与可解释特征字典。
// 【上游入口与下游输出】由 L119BotClusterCorrelator 调用，输出不可变 BotClusterReport 列表。
// 【线程模型与不变量】纯函数无共享状态；成员按账号序、簇按置信度降序与首成员升序确定性输出。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持可解释特征键名稳定，改后运行 L119BotClusterCorrelatorTest_PR1439。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.forensics.L119AccountProfileExtractor.AccountProfile;
import org.jfzr.forensics.L119ForensicsModels.BotClusterReport;
import org.jfzr.forensics.L119ForensicsModels.SyncEvidencePair;
import org.jfzr.forensics.L119ForensicsModels.TransferEdge;
import org.jfzr.forensics.L119LouvainClusterer.WeightedEdge;

final class L119ClusterReportBuilder {
  private static final Comparator<SyncEvidencePair> PAIR_ORDER =
      Comparator.comparingDouble(SyncEvidencePair::edgeWeight)
          .reversed()
          .thenComparing(Comparator.comparingInt(SyncEvidencePair::alignedBursts).reversed())
          .thenComparing(SyncEvidencePair::accountA)
          .thenComparing(SyncEvidencePair::accountB);

  private L119ClusterReportBuilder() {}

  static List<BotClusterReport> buildReports(
      List<AccountProfile> profiles,
      List<List<WeightedEdge>> adjacency,
      Map<Long, SyncEvidencePair> evidenceMap,
      List<TransferEdge> transfers,
      List<List<Integer>> communities,
      int topEvidenceLimit,
      int broadcastBucketCap,
      int sparsePairsPerNode) {
    boolean[] inCommunity = new boolean[profiles.size()];
    List<ClusterDraft> drafts = new ArrayList<>(communities.size());
    for (List<Integer> community : communities) {
      drafts.add(
          summarizeCluster(
              profiles,
              adjacency,
              evidenceMap,
              transfers,
              community,
              topEvidenceLimit,
              broadcastBucketCap,
              sparsePairsPerNode,
              inCommunity));
    }
    drafts.sort(
        Comparator.comparingDouble(ClusterDraft::confidence)
            .reversed()
            .thenComparing(d -> d.members().getFirst()));
    List<BotClusterReport> reports = new ArrayList<>(drafts.size());
    for (int i = 0; i < drafts.size(); i++) {
      ClusterDraft draft = drafts.get(i);
      String clusterId = String.format(Locale.ROOT, "L119-CLUSTER-%03d", i + 1);
      reports.add(
          new BotClusterReport(
              clusterId, draft.members(), draft.confidence(), draft.topPairs(), draft.features()));
    }
    return Collections.unmodifiableList(reports);
  }

  private static ClusterDraft summarizeCluster(
      List<AccountProfile> profiles,
      List<List<WeightedEdge>> adjacency,
      Map<Long, SyncEvidencePair> evidenceMap,
      List<TransferEdge> transfers,
      List<Integer> community,
      int topEvidenceLimit,
      int broadcastBucketCap,
      int sparsePairsPerNode,
      boolean[] inCommunity) {
    List<String> members = new ArrayList<>(community.size());
    Set<String> memberSet = new HashSet<>(community.size() * 2);
    double sumEntropy = 0.0;
    double sumFft = 0.0;
    double sumHours = 0.0;
    double sumBot = 0.0;
    for (int idx : community) {
      AccountProfile p = profiles.get(idx);
      members.add(p.accountId());
      memberSet.add(p.accountId());
      sumEntropy += p.iaiEntropy();
      sumFft += p.fftPeakRatio();
      sumHours += p.activeHours24();
      sumBot += p.botLikelihood();
    }
    List<SyncEvidencePair> intraPairs =
        collectIntraPairs(community, adjacency, evidenceMap, inCommunity);
    double density =
        computeEdgeDensity(
            community.size(), intraPairs.size(), broadcastBucketCap, sparsePairsPerNode);
    double avgWeight = computeMeanEdgeWeight(intraPairs);
    double medianDelta = computeMedianOfPairs(intraPairs);
    double goldAggregation = computeGoldAggregation(memberSet, transfers);
    double avgBot = sumBot / community.size();
    double confidence =
        L119AccountProfileExtractor.clamp01(
            0.45 * avgWeight + 0.25 * density + 0.20 * avgBot + 0.10 * goldAggregation);
    Map<String, Double> features =
        buildFeatureMap(
            sumEntropy / community.size(),
            sumFft / community.size(),
            sumHours / community.size(),
            density,
            medianDelta,
            goldAggregation,
            avgBot,
            avgWeight);
    int limit = Math.min(topEvidenceLimit, intraPairs.size());
    return new ClusterDraft(
        List.copyOf(members), confidence, List.copyOf(intraPairs.subList(0, limit)), features);
  }

  private static Map<String, Double> buildFeatureMap(
      double avgEntropy,
      double avgFft,
      double avgHours,
      double density,
      double medianDelta,
      double goldAggregation,
      double avgBot,
      double avgWeight) {
    Map<String, Double> features = new LinkedHashMap<>();
    features.put("avgIaiEntropy", avgEntropy);
    features.put("avgFftPeakRatio", avgFft);
    features.put("avgActiveHours24", avgHours);
    features.put("intraClusterEdgeDensity", density);
    features.put("medianSyncDeltaMs", medianDelta);
    features.put("goldAggregationRatio", goldAggregation);
    features.put("avgBotLikelihood", avgBot);
    features.put("avgEdgeWeight", avgWeight);
    return features;
  }

  private static List<SyncEvidencePair> collectIntraPairs(
      List<Integer> community,
      List<List<WeightedEdge>> adjacency,
      Map<Long, SyncEvidencePair> evidenceMap,
      boolean[] inCommunity) {
    for (int idx : community) {
      inCommunity[idx] = true;
    }
    List<SyncEvidencePair> pairs = new ArrayList<>();
    for (int u : community) {
      collectNodeIntraPairs(u, adjacency.get(u), evidenceMap, inCommunity, pairs);
    }
    for (int idx : community) {
      inCommunity[idx] = false;
    }
    pairs.sort(PAIR_ORDER);
    return pairs;
  }

  private static void collectNodeIntraPairs(
      int u,
      List<WeightedEdge> edges,
      Map<Long, SyncEvidencePair> evidenceMap,
      boolean[] inCommunity,
      List<SyncEvidencePair> pairs) {
    for (WeightedEdge edge : edges) {
      int v = edge.target();
      if (v <= u || !inCommunity[v]) {
        continue;
      }
      SyncEvidencePair pair = evidenceMap.get(L119BotClusterCorrelator.pairKey(u, v));
      if (pair != null) {
        pairs.add(pair);
      }
    }
  }

  private static double computeEdgeDensity(
      int nodeCount, int edgeCount, int broadcastBucketCap, int sparsePairsPerNode) {
    if (nodeCount < 2) {
      return 0.0;
    }
    double fullMaxEdges = (double) nodeCount * (nodeCount - 1) / 2.0;
    double effectiveMaxEdges =
        nodeCount <= broadcastBucketCap
            ? fullMaxEdges
            : Math.min(fullMaxEdges, (double) nodeCount * sparsePairsPerNode);
    return L119AccountProfileExtractor.clamp01(edgeCount / effectiveMaxEdges);
  }

  private static double computeMeanEdgeWeight(List<SyncEvidencePair> pairs) {
    if (pairs.isEmpty()) {
      return 0.0;
    }
    double sum = 0.0;
    for (SyncEvidencePair pair : pairs) {
      sum += pair.edgeWeight();
    }
    return sum / pairs.size();
  }

  private static double computeMedianOfPairs(List<SyncEvidencePair> pairs) {
    if (pairs.isEmpty()) {
      return 0.0;
    }
    double[] deltas = new double[pairs.size()];
    for (int i = 0; i < pairs.size(); i++) {
      deltas[i] = pairs.get(i).medianDeltaMs();
    }
    Arrays.sort(deltas);
    int mid = deltas.length / 2;
    if ((deltas.length & 1) == 1) {
      return deltas[mid];
    }
    return 0.5 * (deltas[mid - 1] + deltas[mid]);
  }

  private static double computeGoldAggregation(Set<String> members, List<TransferEdge> transfers) {
    long totalGold = 0L;
    Map<String, Long> inbound = new HashMap<>();
    for (TransferEdge edge : transfers) {
      if (members.contains(edge.fromAccountId()) && edge.goldAmount() > 0L) {
        totalGold += edge.goldAmount();
        inbound.merge(edge.toAccountId(), edge.goldAmount(), Long::sum);
      }
    }
    if (totalGold <= 0L) {
      return 0.0;
    }
    long maxInbound = 0L;
    for (long value : inbound.values()) {
      if (value > maxInbound) {
        maxInbound = value;
      }
    }
    return L119AccountProfileExtractor.clamp01((double) maxInbound / totalGold);
  }

  private record ClusterDraft(
      List<String> members,
      double confidence,
      List<SyncEvidencePair> topPairs,
      Map<String, Double> features) {}
}
