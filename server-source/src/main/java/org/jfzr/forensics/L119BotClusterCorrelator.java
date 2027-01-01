// 【模块职责】基于 40ms 时间分桶倒排索引与加权 Louvain 社区发现，离线识别跨账号毫秒级同步打金工作室团伙。
// 【上游入口与下游输出】公开 correlate(accounts, transfers) 纯只读入口，输出按置信度排序的 BotClusterReport 列表。
// 【线程模型与不变量】无状态线程安全；强制硬门控(weight>=0.65 && syncRatio>=0.25 && avgBotLikelihood>=0.45)，零写库零拦截。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽硬门控或引入在线状态；改后运行 L119BotClusterCorrelatorTest_PR1439 验证 500 号基准。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.forensics.L119AccountProfileExtractor.AccountProfile;
import org.jfzr.forensics.L119ForensicsModels.AccountTelemetry;
import org.jfzr.forensics.L119ForensicsModels.ActionEvent;
import org.jfzr.forensics.L119ForensicsModels.ActionType;
import org.jfzr.forensics.L119ForensicsModels.BotClusterReport;
import org.jfzr.forensics.L119ForensicsModels.CorrelatorConfig;
import org.jfzr.forensics.L119ForensicsModels.SyncEvidencePair;
import org.jfzr.forensics.L119ForensicsModels.TransferEdge;
import org.jfzr.forensics.L119LouvainClusterer.WeightedEdge;

/**
 * Pure read-only offline correlator for detecting synchronized bot studios.
 */
public final class L119BotClusterCorrelator {
  private static final int BROADCAST_SKIP_MULTIPLIER = 4;
  private static final long MIN_FUNNEL_GOLD_PER_EDGE = 100_000L;
  private static final int MIN_FUNNEL_SENDERS = 3;
  private static final double MIN_FUNNEL_ONE_WAY_RATIO = 0.85;
  private static final int MIN_ACTIVE_SYNC_BURSTS = 3;
  private static final double MIN_ACTIVE_SYNC_SHARE = 0.10;
  private static final double BROADCAST_ONLY_MAX_ENTROPY = 1.2;
  private static final double BROADCAST_ONLY_MIN_BOT_LIKELIHOOD = 0.75;
  private final CorrelatorConfig config;

  public L119BotClusterCorrelator() {
    this(CorrelatorConfig.defaults());
  }

  public L119BotClusterCorrelator(CorrelatorConfig config) {
    this.config = Objects.requireNonNull(config, "config");
  }

  public CorrelatorConfig config() {
    return config;
  }

  public List<BotClusterReport> correlate(
      List<AccountTelemetry> accounts, List<TransferEdge> transfers) {
    Objects.requireNonNull(accounts, "accounts");
    List<TransferEdge> safeTransfers = transfers == null ? List.of() : transfers;
    if (accounts.size() < config.minClusterSize()) {
      return List.of();
    }
    List<AccountProfile> profiles = buildSortedProfiles(accounts);
    Map<String, Integer> idToIndex = buildIdIndex(profiles);
    Set<Long> transferPairs = indexTransferPairs(safeTransfers, idToIndex);
    Map<Long, PairAccumulator> pairMatches = collectSyncMatches(profiles);
    GraphBuildResult graph = buildGatedGraph(profiles, pairMatches, transferPairs);
    List<List<Integer>> communities =
        L119LouvainClusterer.cluster(
            profiles.size(), graph.adjacency(), config.minClusterSize(), config.maxLouvainRounds());
    return L119ClusterReportBuilder.buildReports(
        profiles, graph.edgeEvidence(), safeTransfers, communities, config.topEvidenceLimit());
  }

  private List<AccountProfile> buildSortedProfiles(List<AccountTelemetry> accounts) {
    List<AccountTelemetry> sorted = new ArrayList<>(accounts);
    sorted.sort(Comparator.comparing(AccountTelemetry::accountId));
    List<AccountProfile> profiles = new ArrayList<>(sorted.size());
    for (int i = 0; i < sorted.size(); i++) {
      if (i > 0 && sorted.get(i).accountId().equals(sorted.get(i - 1).accountId())) {
        throw new IllegalArgumentException("duplicate accountId: " + sorted.get(i).accountId());
      }
      profiles.add(L119AccountProfileExtractor.extract(i, sorted.get(i)));
    }
    return profiles;
  }

  private static Map<String, Integer> buildIdIndex(List<AccountProfile> profiles) {
    Map<String, Integer> index = new HashMap<>(profiles.size() * 2);
    for (AccountProfile profile : profiles) {
      index.put(profile.accountId(), profile.index());
    }
    return index;
  }

  private static Set<Long> indexTransferPairs(
      List<TransferEdge> transfers, Map<String, Integer> idToIndex) {
    Map<Integer, Map<Integer, Long>> directedGold = new HashMap<>();
    for (TransferEdge edge : transfers) {
      Integer from = idToIndex.get(edge.fromAccountId());
      Integer to = idToIndex.get(edge.toAccountId());
      if (from != null
          && to != null
          && !from.equals(to)
          && edge.transferCount() > 0
          && edge.goldAmount() > 0L) {
        directedGold
            .computeIfAbsent(from, unused -> new HashMap<>())
            .merge(to, edge.goldAmount(), Long::sum);
      }
    }
    Map<Integer, Set<Integer>> qualifyingSendersByHub = new HashMap<>();
    for (Map.Entry<Integer, Map<Integer, Long>> fromEntry : directedGold.entrySet()) {
      int sender = fromEntry.getKey();
      collectQualifyingFunnelRecipients(
          sender, fromEntry.getValue(), directedGold, qualifyingSendersByHub);
    }
    Set<Long> pairs = new HashSet<>();
    for (Map.Entry<Integer, Set<Integer>> hubEntry : qualifyingSendersByHub.entrySet()) {
      if (hubEntry.getValue().size() >= MIN_FUNNEL_SENDERS) {
        int hub = hubEntry.getKey();
        for (int sender : hubEntry.getValue()) {
          pairs.add(pairKey(sender, hub));
        }
      }
    }
    return pairs;
  }

  private static void collectQualifyingFunnelRecipients(
      int sender,
      Map<Integer, Long> outboundMap,
      Map<Integer, Map<Integer, Long>> directedGold,
      Map<Integer, Set<Integer>> qualifyingSendersByHub) {
    for (Map.Entry<Integer, Long> toEntry : outboundMap.entrySet()) {
      int hub = toEntry.getKey();
      long outbound = toEntry.getValue();
      if (outbound < MIN_FUNNEL_GOLD_PER_EDGE) {
        continue;
      }
      long reverse = directedGold.getOrDefault(hub, Map.of()).getOrDefault(sender, 0L);
      double oneWayShare = (double) outbound / (outbound + reverse);
      if (oneWayShare >= MIN_FUNNEL_ONE_WAY_RATIO) {
        qualifyingSendersByHub.computeIfAbsent(hub, unused -> new HashSet<>()).add(sender);
      }
    }
  }

  private Map<Long, PairAccumulator> collectSyncMatches(List<AccountProfile> profiles) {
    ActionType[] actionTypes = ActionType.values();
    int typeCount = actionTypes.length;
    List<Map<Long, List<BucketHit>>> indexByType = new ArrayList<>(typeCount);
    for (int t = 0; t < typeCount; t++) {
      indexByType.add(new HashMap<>());
    }
    for (AccountProfile profile : profiles) {
      indexAccountEvents(profile, indexByType);
    }
    Map<Long, PairAccumulator> accumulators = new HashMap<>();
    int bucketSpan = (int) Math.ceil((double) config.maxSyncDeltaMs() / config.bucketSizeMs());
    for (int t = 0; t < typeCount; t++) {
      boolean clientActive = isClientActiveAction(actionTypes[t]);
      scanActionBuckets(indexByType.get(t), bucketSpan, clientActive, accumulators);
    }
    return accumulators;
  }

  static boolean isClientActiveAction(ActionType type) {
    return type != ActionType.ENTER_STAGE
        && type != ActionType.EXIT_STAGE
        && type != ActionType.COMPLETE_QUEST;
  }

  private void indexAccountEvents(
      AccountProfile profile, List<Map<Long, List<BucketHit>>> indexByType) {
    int accountIdx = profile.index();
    long bucketSize = config.bucketSizeMs();
    for (ActionEvent event : profile.sortedEvents()) {
      long bucket = Math.floorDiv(event.timestampMs(), bucketSize);
      Map<Long, List<BucketHit>> bucketMap = indexByType.get(event.type().ordinal());
      bucketMap.computeIfAbsent(bucket, unused -> new ArrayList<>(4))
          .add(new BucketHit(accountIdx, event.timestampMs()));
    }
  }

  private void scanActionBuckets(
      Map<Long, List<BucketHit>> bucketMap,
      int bucketSpan,
      boolean clientActive,
      Map<Long, PairAccumulator> accumulators) {
    if (bucketMap.isEmpty()) {
      return;
    }
    for (PairAccumulator acc : accumulators.values()) {
      acc.resetActionAnchor();
    }
    long[] sortedBuckets = sortedKeys(bucketMap);
    for (long bucket : sortedBuckets) {
      scanSingleBucket(bucket, bucketMap, bucketSpan, clientActive, accumulators);
    }
  }

  private void scanSingleBucket(
      long bucket,
      Map<Long, List<BucketHit>> bucketMap,
      int bucketSpan,
      boolean clientActive,
      Map<Long, PairAccumulator> accumulators) {
    List<BucketHit> current = bucketMap.get(bucket);
    double currentScale = computeBucketScale(current);
    if (currentScale <= 0.0) {
      return;
    }
    accumulateSameBucket(current, currentScale, clientActive, accumulators);
    for (int offset = 1; offset <= bucketSpan; offset++) {
      List<BucketHit> neighbor = bucketMap.get(bucket + offset);
      if (neighbor == null) {
        continue;
      }
      double pairScale = Math.min(currentScale, computeBucketScale(neighbor));
      if (pairScale > 0.0) {
        accumulateCrossBucket(current, neighbor, pairScale, clientActive, accumulators);
      }
    }
  }

  private double computeBucketScale(List<BucketHit> hits) {
    int cap = config.broadcastBucketCap();
    if (hits.size() <= cap) {
      return 1.0;
    }
    int distinct = countDistinctAccounts(hits);
    if (distinct <= cap) {
      return 1.0;
    }
    if (distinct > cap * BROADCAST_SKIP_MULTIPLIER) {
      return 0.0;
    }
    double ratio = (double) cap / distinct;
    return ratio * ratio;
  }

  private static int countDistinctAccounts(List<BucketHit> hits) {
    Set<Integer> seen = new HashSet<>(hits.size() * 2);
    for (BucketHit hit : hits) {
      seen.add(hit.accountIdx());
    }
    return seen.size();
  }

  private void accumulateSameBucket(
      List<BucketHit> hits,
      double scale,
      boolean clientActive,
      Map<Long, PairAccumulator> accumulators) {
    int size = hits.size();
    long maxDelta = config.maxSyncDeltaMs();
    for (int i = 0; i < size; i++) {
      BucketHit a = hits.get(i);
      for (int j = i + 1; j < size; j++) {
        tryRecordPair(a, hits.get(j), maxDelta, scale, clientActive, accumulators);
      }
    }
  }

  private void accumulateCrossBucket(
      List<BucketHit> current,
      List<BucketHit> neighbor,
      double scale,
      boolean clientActive,
      Map<Long, PairAccumulator> accumulators) {
    long maxDelta = config.maxSyncDeltaMs();
    for (BucketHit a : current) {
      for (BucketHit b : neighbor) {
        tryRecordPair(a, b, maxDelta, scale, clientActive, accumulators);
      }
    }
  }

  private void tryRecordPair(
      BucketHit a,
      BucketHit b,
      long maxDelta,
      double scale,
      boolean clientActive,
      Map<Long, PairAccumulator> accumulators) {
    if (a.accountIdx() == b.accountIdx()) {
      return;
    }
    long delta = Math.abs(a.timestampMs() - b.timestampMs());
    if (delta >= maxDelta) {
      return;
    }
    long key = pairKey(a.accountIdx(), b.accountIdx());
    long anchorTs = Math.min(a.timestampMs(), b.timestampMs());
    PairAccumulator acc = accumulators.computeIfAbsent(key, unused -> new PairAccumulator());
    acc.addMatch(anchorTs, delta, scale, maxDelta, clientActive);
  }

  private GraphBuildResult buildGatedGraph(
      List<AccountProfile> profiles,
      Map<Long, PairAccumulator> pairMatches,
      Set<Long> transferPairs) {
    int n = profiles.size();
    List<List<WeightedEdge>> adjacency = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      adjacency.add(new ArrayList<>());
    }
    Map<Long, SyncEvidencePair> evidenceMap = new HashMap<>();
    for (Map.Entry<Long, PairAccumulator> entry : pairMatches.entrySet()) {
      evaluateCandidatePair(
          entry.getKey(), entry.getValue(), profiles, transferPairs, adjacency, evidenceMap);
    }
    for (List<WeightedEdge> edges : adjacency) {
      edges.sort(Comparator.comparingInt(WeightedEdge::target));
    }
    return new GraphBuildResult(adjacency, evidenceMap);
  }

  private void evaluateCandidatePair(
      long key,
      PairAccumulator acc,
      List<AccountProfile> profiles,
      Set<Long> transferPairs,
      List<List<WeightedEdge>> adjacency,
      Map<Long, SyncEvidencePair> evidenceMap) {
    int alignedBursts = (int) Math.floor(acc.weightedBursts + 1e-9);
    if (alignedBursts < config.minAlignedBursts()) {
      return;
    }
    int u = (int) (key >>> 32);
    int v = (int) key;
    AccountProfile pu = profiles.get(u);
    AccountProfile pv = profiles.get(v);
    int minEvents = Math.max(1, Math.min(pu.sortedEvents().size(), pv.sortedEvents().size()));
    double syncRatio = L119AccountProfileExtractor.clamp01(acc.weightedBursts / minEvents);
    double avgBotLikelihood = 0.5 * (pu.botLikelihood() + pv.botLikelihood());
    if (syncRatio < config.minSyncRatio() || avgBotLikelihood < config.minAvgBotLikelihood()) {
      return;
    }
    if (isRejectedBroadcastOnlySync(acc, pu, pv, avgBotLikelihood)) {
      return;
    }
    double ngramCosine = L119AccountProfileExtractor.sparseCosine(pu.ngramNorm(), pv.ngramNorm());
    double hourlyCosine =
        L119AccountProfileExtractor.denseCosine(pu.hourlyNorm24(), pv.hourlyNorm24());
    double weight =
        computeEdgeWeight(
            syncRatio,
            ngramCosine,
            avgBotLikelihood,
            hourlyCosine,
            pu,
            pv,
            transferPairs.contains(key));
    if (weight < config.minEdgeWeight()) {
      return;
    }
    adjacency.get(u).add(new WeightedEdge(v, weight));
    adjacency.get(v).add(new WeightedEdge(u, weight));
    SyncEvidencePair evidence =
        new SyncEvidencePair(
            pu.accountId(), pv.accountId(), alignedBursts, acc.medianDeltaMs(), ngramCosine, weight);
    evidenceMap.put(key, evidence);
  }

  private static boolean isRejectedBroadcastOnlySync(
      PairAccumulator acc, AccountProfile pu, AccountProfile pv, double avgBotLikelihood) {
    double activeShare =
        acc.weightedBursts <= 1e-9 ? 0.0 : acc.activeWeightedBursts / acc.weightedBursts;
    boolean lacksActiveSync =
        acc.activeWeightedBursts + 1e-9 < MIN_ACTIVE_SYNC_BURSTS
            || activeShare < MIN_ACTIVE_SYNC_SHARE;
    if (!lacksActiveSync) {
      return false;
    }
    boolean sameDevice =
        !pu.deviceHash().isEmpty() && pu.deviceHash().equals(pv.deviceHash());
    boolean extremeMacroPair =
        sameDevice
            && pu.iaiEntropy() < BROADCAST_ONLY_MAX_ENTROPY
            && pv.iaiEntropy() < BROADCAST_ONLY_MAX_ENTROPY
            && avgBotLikelihood >= BROADCAST_ONLY_MIN_BOT_LIKELIHOOD;
    return !extremeMacroPair;
  }

  private static double computeEdgeWeight(
      double syncRatio,
      double ngramCosine,
      double avgBotLikelihood,
      double hourlyCosine,
      AccountProfile pu,
      AccountProfile pv,
      boolean hasTransfer) {
    double sameSubnet =
        !pu.subnetCidr().isEmpty() && pu.subnetCidr().equals(pv.subnetCidr()) ? 1.0 : 0.0;
    double sameDevice =
        !pu.deviceHash().isEmpty() && pu.deviceHash().equals(pv.deviceHash()) ? 1.0 : 0.0;
    double transferFlag = hasTransfer ? 1.0 : 0.0;
    double raw =
        0.40 * syncRatio
            + 0.20 * ngramCosine
            + 0.15 * avgBotLikelihood
            + 0.10 * hourlyCosine
            + 0.05 * sameSubnet
            + 0.05 * sameDevice
            + 0.05 * transferFlag;
    return L119AccountProfileExtractor.clamp01(raw);
  }

  private static long[] sortedKeys(Map<Long, List<BucketHit>> bucketMap) {
    long[] keys = new long[bucketMap.size()];
    int i = 0;
    for (Long key : bucketMap.keySet()) {
      keys[i++] = key;
    }
    Arrays.sort(keys);
    return keys;
  }

  static long pairKey(int a, int b) {
    int lo = Math.min(a, b);
    int hi = Math.max(a, b);
    return (((long) lo) << 32) | (hi & 0xffffffffL);
  }

  private record BucketHit(int accountIdx, long timestampMs) {}

  private record GraphBuildResult(
      List<List<WeightedEdge>> adjacency, Map<Long, SyncEvidencePair> edgeEvidence) {}

  private static final class PairAccumulator {
    double weightedBursts;
    double activeWeightedBursts;
    long lastAnchorTs = Long.MIN_VALUE;
    long[] deltas = new long[16];
    int deltaCount;

    void resetActionAnchor() {
      lastAnchorTs = Long.MIN_VALUE;
    }

    void addMatch(
        long anchorTs, long deltaMs, double scale, long minSpacingMs, boolean clientActive) {
      if (lastAnchorTs != Long.MIN_VALUE && Math.abs(anchorTs - lastAnchorTs) < minSpacingMs) {
        return;
      }
      lastAnchorTs = anchorTs;
      weightedBursts += scale;
      if (clientActive) {
        activeWeightedBursts += scale;
      }
      if (deltaCount == deltas.length) {
        deltas = Arrays.copyOf(deltas, deltas.length * 2);
      }
      deltas[deltaCount++] = deltaMs;
    }

    double medianDeltaMs() {
      if (deltaCount == 0) {
        return 0.0;
      }
      long[] copy = Arrays.copyOf(deltas, deltaCount);
      Arrays.sort(copy);
      int mid = copy.length / 2;
      if ((copy.length & 1) == 1) {
        return copy[mid];
      }
      return 0.5 * (copy[mid - 1] + copy[mid]);
    }
  }
}
