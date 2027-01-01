// 【模块职责】离线关联分析脚本工作室集群，基于毫秒级动作同步与星型资金归集建边并输出可解释审计报告。
// 【上游入口与下游输出】接收只读账号画像、动作事件与金币流转快照，经 L119CybercafeGuardPolicy 门控输出 CorrelationSummary。
// 【线程模型与不变量】无共享可变状态，线程安全；绝不执行纯 IP 建边，绝不调用封禁接口或修改在线准入。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持只读取证边界与审计指标完整性，变更后运行 L119BotClusterCorrelator_PR1440Test。

package org.jfzr.forensics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.forensics.L119ForensicModels.AccountProfile;
import org.jfzr.forensics.L119ForensicModels.ActionEvent;
import org.jfzr.forensics.L119ForensicModels.BehaviorFingerprint;
import org.jfzr.forensics.L119ForensicModels.BotClusterReport;
import org.jfzr.forensics.L119ForensicModels.CandidateEdge;
import org.jfzr.forensics.L119ForensicModels.CorrelationSummary;
import org.jfzr.forensics.L119ForensicModels.EdgeGateDecision;
import org.jfzr.forensics.L119ForensicModels.GoldTransfer;

/**
 * Offline read-only bot cluster correlator enforcing behavior-entropy gating and low-weight IP
 * auxiliary scoring.
 */
public final class L119BotClusterCorrelator_PR1440 {
  private static final Set<String> SERVER_BROADCAST_ACTIONS =
      Set.of(
          "ENTER_STAGE",
          "EXIT_STAGE",
          "COMPLETE_QUEST",
          "DUNGEON_ENTER",
          "DUNGEON_EXIT",
          "QUEST_COMPLETE",
          "STAGE_ENTER",
          "STAGE_EXIT",
          "STAGE_CLEAR",
          "PARTY_ENTER",
          "PARTY_EXIT");
  private final L119CybercafeGuardPolicy policy;

  public L119BotClusterCorrelator_PR1440() {
    this(L119CybercafeGuardPolicy.defaults());
  }

  public L119BotClusterCorrelator_PR1440(L119CybercafeGuardPolicy policy) {
    this.policy = Objects.requireNonNull(policy, "policy");
  }

  public L119CybercafeGuardPolicy policy() {
    return policy;
  }

  public CorrelationSummary correlate(
      List<AccountProfile> profiles, List<ActionEvent> actions, List<GoldTransfer> transfers) {
    Objects.requireNonNull(profiles, "profiles");
    Objects.requireNonNull(actions, "actions");
    Objects.requireNonNull(transfers, "transfers");

    Map<String, AccountProfile> profileByAccount = indexProfiles(profiles);
    Map<String, BehaviorFingerprint> fingerprints = extractFingerprints(profileByAccount, actions);
    Map<String, Integer> actionCounts = countActionsByAccount(actions, false);
    Map<String, Integer> activeActionCounts = countActionsByAccount(actions, true);
    Map<PairKey, SyncHitStats> syncHits = detectSyncBurstHits(actions);
    FunnelAnalysis funnel = detectUnidirectionalGoldFunnels(transfers);

    Set<PairKey> candidatePairs = collectBehavioralCandidates(syncHits, funnel.edges());
    EdgeBuildResult edgeBuild =
        buildGuardedEdges(
            candidatePairs,
            profileByAccount,
            fingerprints,
            actionCounts,
            activeActionCounts,
            syncHits,
            funnel.edges());

    List<BotClusterReport> clusters =
        assembleClusterReports(edgeBuild.acceptedEdges(), profileByAccount, fingerprints, funnel);
    return new CorrelationSummary(
        clusters,
        fingerprints,
        candidatePairs.size(),
        edgeBuild.blockedByEntropyGate(),
        edgeBuild.blockedByNoBehavioralTrigger());
  }

  private Map<String, AccountProfile> indexProfiles(List<AccountProfile> profiles) {
    Map<String, AccountProfile> map = new LinkedHashMap<>();
    for (AccountProfile profile : profiles) {
      map.put(profile.accountId(), profile);
    }
    return map;
  }

  private Map<String, BehaviorFingerprint> extractFingerprints(
      Map<String, AccountProfile> profiles, List<ActionEvent> actions) {
    Map<String, List<Long>> timestampsByAccount = new HashMap<>();
    for (ActionEvent event : actions) {
      timestampsByAccount
          .computeIfAbsent(event.accountId(), unused -> new ArrayList<>())
          .add(event.timestampMs());
    }
    Set<String> allAccounts = new HashSet<>(profiles.keySet());
    allAccounts.addAll(timestampsByAccount.keySet());

    Map<String, BehaviorFingerprint> result = new LinkedHashMap<>();
    for (String accountId : allAccounts) {
      AccountProfile profile = profiles.get(accountId);
      double onlineRatio = profile == null ? 0.0 : profile.onlineRatio24h();
      long[] ts = toLongArray(timestampsByAccount.get(accountId));
      result.put(accountId, L119BehaviorSignalExtractor.extract(accountId, ts, onlineRatio));
    }
    return result;
  }

  private Map<String, Integer> countActionsByAccount(List<ActionEvent> actions, boolean activeOnly) {
    Map<String, Integer> counts = new HashMap<>();
    for (ActionEvent event : actions) {
      if (!activeOnly || !isServerBroadcastAction(event.actionType())) {
        counts.merge(event.accountId(), 1, Integer::sum);
      }
    }
    return counts;
  }

  private Map<PairKey, SyncHitStats> detectSyncBurstHits(List<ActionEvent> actions) {
    if (actions.size() < 2) {
      return Map.of();
    }
    List<ActionEvent> sorted = new ArrayList<>(actions);
    sorted.sort(Comparator.comparingLong(ActionEvent::timestampMs));
    Map<PairKey, SyncMatchTracker> trackers = new HashMap<>();
    long windowMs = policy.syncWindowMs();

    for (int i = 0; i < sorted.size(); i++) {
      ActionEvent first = sorted.get(i);
      scanSyncWindow(sorted, i, first, windowMs, trackers);
    }

    Map<PairKey, SyncHitStats> hits = new HashMap<>();
    for (Map.Entry<PairKey, SyncMatchTracker> entry : trackers.entrySet()) {
      SyncMatchTracker tracker = entry.getValue();
      if (tracker.hits >= policy.minSyncHits()) {
        hits.put(entry.getKey(), new SyncHitStats(tracker.hits, tracker.activeHits));
      }
    }
    return hits;
  }

  private void scanSyncWindow(
      List<ActionEvent> sorted,
      int firstIdx,
      ActionEvent first,
      long windowMs,
      Map<PairKey, SyncMatchTracker> trackers) {
    boolean firstClientActive = !isServerBroadcastAction(first.actionType());
    for (int j = firstIdx + 1; j < sorted.size(); j++) {
      ActionEvent second = sorted.get(j);
      if (second.timestampMs() - first.timestampMs() >= windowMs) {
        break;
      }
      if (first.accountId().equals(second.accountId())) {
        continue;
      }
      boolean bothClientActive = firstClientActive && !isServerBroadcastAction(second.actionType());
      recordSyncMatch(first.accountId(), firstIdx, second.accountId(), j, bothClientActive, trackers);
    }
  }

  private void recordSyncMatch(
      String acc1,
      int idx1,
      String acc2,
      int idx2,
      boolean clientActive,
      Map<PairKey, SyncMatchTracker> trackers) {
    boolean ordered = acc1.compareTo(acc2) < 0;
    PairKey key = ordered ? new PairKey(acc1, acc2) : new PairKey(acc2, acc1);
    int idxA = ordered ? idx1 : idx2;
    int idxB = ordered ? idx2 : idx1;
    SyncMatchTracker tracker = trackers.computeIfAbsent(key, unused -> new SyncMatchTracker());
    if (idxA > tracker.lastIdxA && idxB > tracker.lastIdxB) {
      tracker.hits++;
      tracker.lastIdxA = idxA;
      tracker.lastIdxB = idxB;
    }
    if (clientActive && idxA > tracker.lastActiveIdxA && idxB > tracker.lastActiveIdxB) {
      tracker.activeHits++;
      tracker.lastActiveIdxA = idxA;
      tracker.lastActiveIdxB = idxB;
    }
  }

  private static boolean isServerBroadcastAction(String actionType) {
    return actionType != null && SERVER_BROADCAST_ACTIONS.contains(actionType.trim().toUpperCase(java.util.Locale.ROOT));
  }

  private FunnelAnalysis detectUnidirectionalGoldFunnels(List<GoldTransfer> transfers) {
    Map<String, Map<String, Long>> directedGold = new HashMap<>();
    for (GoldTransfer transfer : transfers) {
      if (transfer.fromAccountId().equals(transfer.toAccountId()) || transfer.goldAmount() <= 0L) {
        continue;
      }
      directedGold
          .computeIfAbsent(transfer.fromAccountId(), unused -> new HashMap<>())
          .merge(transfer.toAccountId(), transfer.goldAmount(), Long::sum);
    }

    Map<String, Set<String>> qualifyingSendersByHub = new HashMap<>();
    for (Map.Entry<String, Map<String, Long>> fromEntry : directedGold.entrySet()) {
      String sender = fromEntry.getKey();
      collectOneWayRecipients(sender, fromEntry.getValue(), directedGold, qualifyingSendersByHub);
    }

    Set<PairKey> funnelEdges = new HashSet<>();
    Map<String, Set<String>> verifiedHubSenders = new HashMap<>();
    for (Map.Entry<String, Set<String>> hubEntry : qualifyingSendersByHub.entrySet()) {
      if (hubEntry.getValue().size() >= policy.funnelMinSenders()) {
        String hub = hubEntry.getKey();
        verifiedHubSenders.put(hub, hubEntry.getValue());
        for (String sender : hubEntry.getValue()) {
          funnelEdges.add(PairKey.of(sender, hub));
        }
      }
    }
    return new FunnelAnalysis(funnelEdges, verifiedHubSenders);
  }

  private void collectOneWayRecipients(
      String sender,
      Map<String, Long> outboundMap,
      Map<String, Map<String, Long>> directedGold,
      Map<String, Set<String>> qualifyingSendersByHub) {
    for (Map.Entry<String, Long> toEntry : outboundMap.entrySet()) {
      String hub = toEntry.getKey();
      long outbound = toEntry.getValue();
      if (outbound < policy.funnelLargeGoldThreshold()) {
        continue;
      }
      long reverse = directedGold.getOrDefault(hub, Map.of()).getOrDefault(sender, 0L);
      double oneWayShare = (double) outbound / (outbound + reverse);
      if (oneWayShare >= policy.funnelOneWayRatio()) {
        qualifyingSendersByHub.computeIfAbsent(hub, unused -> new HashSet<>()).add(sender);
      }
    }
  }

  private Set<PairKey> collectBehavioralCandidates(
      Map<PairKey, SyncHitStats> syncHits, Set<PairKey> funnelEdges) {
    Set<PairKey> candidates = new HashSet<>(syncHits.keySet());
    candidates.addAll(funnelEdges);
    return candidates;
  }

  private EdgeBuildResult buildGuardedEdges(
      Set<PairKey> candidatePairs,
      Map<String, AccountProfile> profiles,
      Map<String, BehaviorFingerprint> fingerprints,
      Map<String, Integer> actionCounts,
      Map<String, Integer> activeActionCounts,
      Map<PairKey, SyncHitStats> syncHits,
      Set<PairKey> funnelEdges) {
    List<CandidateEdge> accepted = new ArrayList<>();
    int blockedByEntropyGate = 0;
    int blockedByNoTrigger = 0;

    for (PairKey pair : candidatePairs) {
      SyncHitStats stats = syncHits.get(pair);
      int hits = stats == null ? 0 : stats.totalHits();
      int activeHits = stats == null ? 0 : stats.activeHits();
      boolean hasSyncBurst = hits >= policy.minSyncHits();
      boolean hasFunnel = funnelEdges.contains(pair);
      double syncRatio = computeSyncRatio(pair, hits, actionCounts);
      double activeSyncRatio = computeSyncRatio(pair, activeHits, activeActionCounts);
      boolean strongActiveSync =
          activeHits >= policy.minSyncHits()
              && activeSyncRatio >= L119CybercafeGuardPolicy.DEFAULT_STRONG_SYNC_OVERRIDE_RATIO;
      double networkBonus =
          policy.computeNetworkBonus(profiles.get(pair.a()), profiles.get(pair.b()));
      EdgeGateDecision decision =
          policy.evaluateEdgeGate(
              fingerprints.get(pair.a()),
              fingerprints.get(pair.b()),
              syncRatio,
              hasSyncBurst,
              hasFunnel,
              networkBonus,
              strongActiveSync);
      if (!decision.accepted()) {
        if ("NO_BEHAVIORAL_TRIGGER".equals(decision.rejectReason())) {
          blockedByNoTrigger++;
        } else {
          blockedByEntropyGate++;
        }
        continue;
      }
      accepted.add(toCandidateEdge(pair, hasSyncBurst, hasFunnel, hits, decision));
    }
    return new EdgeBuildResult(accepted, blockedByEntropyGate, blockedByNoTrigger);
  }

  private CandidateEdge toCandidateEdge(
      PairKey pair,
      boolean hasSyncBurst,
      boolean hasFunnel,
      int hits,
      EdgeGateDecision decision) {
    String triggerKind = resolveTriggerKind(hasSyncBurst, hasFunnel);
    double funnelWeight = hasFunnel ? 0.10 : 0.0;
    double rawWeight =
        0.55 * decision.syncRatio()
            + 0.35 * decision.avgBotLikelihood()
            + funnelWeight
            + decision.networkBonus();
    return new CandidateEdge(
        pair.a(),
        pair.b(),
        triggerKind,
        decision.syncRatio(),
        hits,
        hasFunnel,
        decision.avgBotLikelihood(),
        decision.networkBonus(),
        Math.min(1.0, rawWeight));
  }

  private List<BotClusterReport> assembleClusterReports(
      List<CandidateEdge> acceptedEdges,
      Map<String, AccountProfile> profiles,
      Map<String, BehaviorFingerprint> fingerprints,
      FunnelAnalysis funnel) {
    Map<String, List<CandidateEdge>> adjacency = buildAdjacency(acceptedEdges);
    Set<String> visited = new HashSet<>();
    List<List<String>> components = new ArrayList<>();

    for (String accountId : adjacency.keySet()) {
      if (visited.contains(accountId)) {
        continue;
      }
      List<String> component = bfsComponent(accountId, adjacency, visited);
      if (component.size() >= policy.minClusterSize()) {
        component.sort(String::compareTo);
        components.add(component);
      }
    }
    components.sort(
        Comparator.<List<String>>comparingInt(List::size)
            .reversed()
            .thenComparing(list -> list.get(0)));

    List<BotClusterReport> reports = new ArrayList<>(components.size());
    for (int idx = 0; idx < components.size(); idx++) {
      String clusterId = String.format("L119-CLUSTER-%03d", idx + 1);
      reports.add(buildClusterReport(clusterId, components.get(idx), acceptedEdges, profiles, fingerprints, funnel));
    }
    return reports;
  }

  private BotClusterReport buildClusterReport(
      String clusterId,
      List<String> members,
      List<CandidateEdge> allAcceptedEdges,
      Map<String, AccountProfile> profiles,
      Map<String, BehaviorFingerprint> fingerprints,
      FunnelAnalysis funnel) {
    Set<String> memberSet = new HashSet<>(members);
    List<CandidateEdge> clusterEdges = filterClusterEdges(allAcceptedEdges, memberSet);

    double sumEntropy = 0.0;
    double sumFft = 0.0;
    double sumLikelihood = 0.0;
    for (String member : members) {
      BehaviorFingerprint fp = fingerprints.get(member);
      sumEntropy += fp.iaiEntropyBits();
      sumFft += fp.fftPeakRatio();
      sumLikelihood += fp.botLikelihood();
    }

    int syncPairCount = 0;
    int sameSubnetEdges = 0;
    for (CandidateEdge edge : clusterEdges) {
      if (edge.syncHitCount() >= policy.minSyncHits()) {
        syncPairCount++;
      }
      AccountProfile pa = profiles.get(edge.accountA());
      AccountProfile pb = profiles.get(edge.accountB());
      if (pa != null && pb != null && L119CybercafeGuardPolicy.isSameSubnet24(pa.remoteIp(), pb.remoteIp())) {
        sameSubnetEdges++;
      }
    }

    double sameSubnetRatio =
        clusterEdges.isEmpty() ? 0.0 : (double) sameSubnetEdges / clusterEdges.size();
    double goldFunnelHubRatio = computeGoldFunnelHubRatio(memberSet, funnel.hubSenders());
    int n = members.size();
    return new BotClusterReport(
        clusterId,
        members,
        sumEntropy / n,
        sumFft / n,
        syncPairCount,
        sameSubnetRatio,
        goldFunnelHubRatio,
        sumLikelihood / n,
        clusterEdges);
  }

  private double computeGoldFunnelHubRatio(
      Set<String> memberSet, Map<String, Set<String>> hubSenders) {
    if (memberSet.size() <= 1) {
      return 0.0;
    }
    int maxSendersInCluster = 0;
    for (Map.Entry<String, Set<String>> entry : hubSenders.entrySet()) {
      if (!memberSet.contains(entry.getKey())) {
        continue;
      }
      int count = 0;
      for (String sender : entry.getValue()) {
        if (memberSet.contains(sender)) {
          count++;
        }
      }
      maxSendersInCluster = Math.max(maxSendersInCluster, count);
    }
    return Math.min(1.0, (double) maxSendersInCluster / (memberSet.size() - 1));
  }

  private static List<CandidateEdge> filterClusterEdges(
      List<CandidateEdge> allEdges, Set<String> memberSet) {
    List<CandidateEdge> filtered = new ArrayList<>();
    for (CandidateEdge edge : allEdges) {
      if (memberSet.contains(edge.accountA()) && memberSet.contains(edge.accountB())) {
        filtered.add(edge);
      }
    }
    return filtered;
  }

  private static Map<String, List<CandidateEdge>> buildAdjacency(List<CandidateEdge> edges) {
    Map<String, List<CandidateEdge>> adjacency = new HashMap<>();
    for (CandidateEdge edge : edges) {
      adjacency.computeIfAbsent(edge.accountA(), unused -> new ArrayList<>()).add(edge);
      adjacency.computeIfAbsent(edge.accountB(), unused -> new ArrayList<>()).add(edge);
    }
    return adjacency;
  }

  private static List<String> bfsComponent(
      String start, Map<String, List<CandidateEdge>> adjacency, Set<String> visited) {
    List<String> component = new ArrayList<>();
    ArrayDeque<String> queue = new ArrayDeque<>();
    visited.add(start);
    queue.add(start);
    while (!queue.isEmpty()) {
      String current = queue.poll();
      component.add(current);
      for (CandidateEdge edge : adjacency.getOrDefault(current, List.of())) {
        String next = edge.accountA().equals(current) ? edge.accountB() : edge.accountA();
        if (visited.add(next)) {
          queue.add(next);
        }
      }
    }
    return component;
  }

  private static double computeSyncRatio(
      PairKey pair, int hits, Map<String, Integer> actionCounts) {
    int countA = actionCounts.getOrDefault(pair.a(), 0);
    int countB = actionCounts.getOrDefault(pair.b(), 0);
    int minCount = Math.min(countA, countB);
    return minCount <= 0 ? 0.0 : Math.min(1.0, (double) hits / minCount);
  }

  private static String resolveTriggerKind(boolean hasSyncBurst, boolean hasFunnel) {
    if (hasSyncBurst && hasFunnel) {
      return "SYNC_AND_FUNNEL";
    }
    return hasSyncBurst ? "SYNC_BURST" : "GOLD_FUNNEL";
  }

  private static long[] toLongArray(List<Long> values) {
    if (values == null || values.isEmpty()) {
      return new long[0];
    }
    long[] array = new long[values.size()];
    for (int i = 0; i < values.size(); i++) {
      array[i] = values.get(i);
    }
    return array;
  }

  private record PairKey(String a, String b) {
    static PairKey of(String first, String second) {
      return first.compareTo(second) < 0 ? new PairKey(first, second) : new PairKey(second, first);
    }
  }

  private record SyncHitStats(int totalHits, int activeHits) {}

  private static final class SyncMatchTracker {
    int hits;
    int lastIdxA = -1;
    int lastIdxB = -1;
    int activeHits;
    int lastActiveIdxA = -1;
    int lastActiveIdxB = -1;
  }

  private record FunnelAnalysis(Set<PairKey> edges, Map<String, Set<String>> hubSenders) {}

  private record EdgeBuildResult(
      List<CandidateEdge> acceptedEdges,
      int blockedByEntropyGate,
      int blockedByNoBehavioralTrigger) {}
}
