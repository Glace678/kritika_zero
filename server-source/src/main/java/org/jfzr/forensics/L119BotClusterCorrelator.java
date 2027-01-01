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

/** Pure read-only offline correlator for detecting synchronized bot studios. */
public final class L119BotClusterCorrelator {
  private static final int BROADCAST_SKIP_MULTIPLIER = 4;
  private static final int SPARSE_PAIRS_PER_NODE = 16;
  private static final long MIN_EVENT_ADVANCE_MS = 10L;
  private static final long MAX_STAGGER_DELTA_MS = 400L;
  private static final long STAGGER_BIN_MS = 40L;
  private static final int STAGGER_BIN_COUNT = (int) ((2L * MAX_STAGGER_DELTA_MS) / STAGGER_BIN_MS) + 1;
  private static final double STAGGER_MIN_MODE_RATIO = 0.70;
  private static final double STAGGER_MAX_RESIDUAL_STD_MS = 20.0;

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
    Set<Long> transferPairs = indexTransferPairs(safeTransfers, buildIdIndex(profiles));
    PairTable pairMatches = collectSyncMatches(profiles);
    GraphBuildResult graph = buildGatedGraph(profiles, pairMatches, transferPairs);
    List<List<Integer>> communities =
        L119LouvainClusterer.cluster(
            profiles.size(), graph.adjacency(), config.minClusterSize(), config.maxLouvainRounds());
    return L119ClusterReportBuilder.buildReports(
        profiles, graph.adjacency(), graph.edgeEvidence(), safeTransfers, communities,
        config.topEvidenceLimit(), config.broadcastBucketCap(), SPARSE_PAIRS_PER_NODE);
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
    Set<Long> pairs = new HashSet<>();
    for (TransferEdge edge : transfers) {
      Integer from = idToIndex.get(edge.fromAccountId());
      Integer to = idToIndex.get(edge.toAccountId());
      if (from != null && to != null && !from.equals(to) && edge.transferCount() > 0) {
        pairs.add(pairKey(from, to));
      }
    }
    return pairs;
  }

  private PairTable collectSyncMatches(List<AccountProfile> profiles) {
    ActionType[] types = ActionType.values();
    List<Map<Long, List<BucketHit>>> indexByType = createBucketIndex(types.length);
    List<Map<Long, List<BucketHit>>> highBotByType = createBucketIndex(types.length);
    double botThreshold = config.minAvgBotLikelihood();
    for (AccountProfile profile : profiles) {
      indexAccountEvents(profile, indexByType, profile.botLikelihood() >= botThreshold ? highBotByType : null);
    }
    PairTable accumulators = new PairTable(Math.max(256, profiles.size() * 16));
    int bucketSpan = (int) Math.ceil((double) config.maxSyncDeltaMs() / config.bucketSizeMs());
    for (int t = 0; t < types.length; t++) {
      scanActionBuckets(types[t], indexByType.get(t), bucketSpan, accumulators);
    }
    mergeStaggerPhaseMatches(types, highBotByType, accumulators);
    return accumulators;
  }

  private static List<Map<Long, List<BucketHit>>> createBucketIndex(int typeCount) {
    List<Map<Long, List<BucketHit>>> list = new ArrayList<>(typeCount);
    for (int t = 0; t < typeCount; t++) {
      list.add(new HashMap<>());
    }
    return list;
  }

  private void indexAccountEvents(
      AccountProfile profile,
      List<Map<Long, List<BucketHit>>> indexByType,
      List<Map<Long, List<BucketHit>>> highBotByType) {
    int accountIdx = profile.index();
    long bucketSize = config.bucketSizeMs();
    for (ActionEvent event : profile.sortedEvents()) {
      long bucket = Math.floorDiv(event.timestampMs(), bucketSize);
      BucketHit hit = new BucketHit(accountIdx, event.timestampMs());
      int ordinal = event.type().ordinal();
      indexByType.get(ordinal).computeIfAbsent(bucket, unused -> new ArrayList<>(4)).add(hit);
      if (highBotByType != null && event.type() != ActionType.LOGIN) {
        highBotByType.get(ordinal).computeIfAbsent(bucket, unused -> new ArrayList<>(4)).add(hit);
      }
    }
  }

  private void scanActionBuckets(
      ActionType actionType,
      Map<Long, List<BucketHit>> bucketMap,
      int bucketSpan,
      PairTable accumulators) {
    if (bucketMap.isEmpty()) {
      return;
    }
    accumulators.resetAllAnchors();
    for (long bucket : sortedKeys(bucketMap)) {
      scanSingleBucket(actionType, bucket, bucketMap, bucketSpan, accumulators);
    }
  }

  private void scanSingleBucket(
      ActionType actionType, long bucket, Map<Long, List<BucketHit>> bucketMap,
      int bucketSpan, PairTable accumulators) {
    List<BucketHit> current = bucketMap.get(bucket);
    double currentScale = computeBucketScale(actionType, current);
    if (currentScale <= 0.0) {
      return;
    }
    int cap = config.broadcastBucketCap();
    if (current.size() > cap) {
      accumulateSameBucketSparse(current, currentScale, accumulators);
    } else {
      accumulateSameBucketDense(current, currentScale, accumulators);
    }
    for (int offset = 1; offset <= bucketSpan; offset++) {
      List<BucketHit> neighbor = bucketMap.get(bucket + offset);
      if (neighbor == null) {
        continue;
      }
      double pairScale = Math.min(currentScale, computeBucketScale(actionType, neighbor));
      if (pairScale > 0.0) {
        accumulateCrossBucket(current, neighbor, pairScale, cap, accumulators);
      }
    }
  }

  private double computeBucketScale(ActionType actionType, List<BucketHit> hits) {
    if (actionType != ActionType.LOGIN || hits.size() <= config.broadcastBucketCap()) {
      return 1.0;
    }
    int cap = config.broadcastBucketCap();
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

  private void accumulateSameBucketDense(
      List<BucketHit> hits, double scale, PairTable accumulators) {
    int size = hits.size();
    long maxDelta = config.maxSyncDeltaMs();
    for (int i = 0; i < size; i++) {
      BucketHit a = hits.get(i);
      for (int j = i + 1; j < size; j++) {
        tryRecordPair(a, hits.get(j), maxDelta, scale, accumulators);
      }
    }
  }

  private void accumulateSameBucketSparse(
      List<BucketHit> hits, double scale, PairTable accumulators) {
    int size = hits.size();
    long maxDelta = config.maxSyncDeltaMs();
    int[] offsets = buildExpanderOffsets(size);
    for (int i = 0; i < size; i++) {
      BucketHit a = hits.get(i);
      for (int offset : offsets) {
        int j = i + offset;
        tryRecordPair(a, hits.get(j >= size ? j - size : j), maxDelta, scale, accumulators);
      }
    }
  }

  private static int[] buildExpanderOffsets(int size) {
    int[] unique = new int[SPARSE_PAIRS_PER_NODE];
    int count = 0;
    unique[count++] = 1;
    unique[count++] = 2;
    int half = size / 2;
    int quarter = Math.max(3, size / 4);
    int steps = SPARSE_PAIRS_PER_NODE - 2;
    for (int m = 0; m < steps; m++) {
      int off = quarter + (int) (((long) (half - quarter) * m) / (steps - 1L));
      if (off > 0 && off < size && !containsInt(unique, count, off)) {
        unique[count++] = off;
      }
    }
    return Arrays.copyOf(unique, count);
  }

  private static boolean containsInt(int[] arr, int len, int target) {
    for (int i = 0; i < len; i++) {
      if (arr[i] == target) {
        return true;
      }
    }
    return false;
  }

  private void accumulateCrossBucket(
      List<BucketHit> current, List<BucketHit> neighbor, double scale, int cap, PairTable accumulators) {
    long maxDelta = config.maxSyncDeltaMs();
    if (current.size() + neighbor.size() <= cap) {
      for (BucketHit a : current) {
        for (BucketHit b : neighbor) {
          tryRecordPair(a, b, maxDelta, scale, accumulators);
        }
      }
      return;
    }
    int m = neighbor.size();
    int p = 0;
    for (BucketHit a : current) {
      while (p < m && neighbor.get(p).accountIdx() < a.accountIdx()) {
        p++;
      }
      pairCrossSparse(a, neighbor, p, m, maxDelta, scale, accumulators);
    }
  }

  private void pairCrossSparse(
      BucketHit a, List<BucketHit> neighbor, int p, int m, long maxDelta, double scale,
      PairTable accumulators) {
    int localSpan = Math.min(m, 4);
    int start = p - (localSpan / 2);
    for (int k = 0; k < localSpan; k++) {
      tryRecordPair(a, neighbor.get(Math.floorMod(start + k, m)), maxDelta, scale, accumulators);
    }
    if (m >= 8) {
      int half = m / 2;
      int quarter = Math.max(2, m / 4);
      for (int step = 0; step < 8; step++) {
        int off = quarter + (int) (((long) (half - quarter) * step) / 7L);
        tryRecordPair(a, neighbor.get((p + off) % m), maxDelta, scale, accumulators);
      }
    }
  }

  private void tryRecordPair(
      BucketHit a, BucketHit b, long maxDelta, double scale, PairTable accumulators) {
    if (a.accountIdx() == b.accountIdx()) {
      return;
    }
    long delta = Math.abs(a.timestampMs() - b.timestampMs());
    if (delta >= maxDelta) {
      return;
    }
    boolean aIsLo = a.accountIdx() < b.accountIdx();
    long key = pairKey(a.accountIdx(), b.accountIdx());
    long tsLo = aIsLo ? a.timestampMs() : b.timestampMs();
    long tsHi = aIsLo ? b.timestampMs() : a.timestampMs();
    accumulators.getOrCreate(key).addMatch(tsLo, tsHi, delta, scale);
  }

  private void mergeStaggerPhaseMatches(
      ActionType[] types, List<Map<Long, List<BucketHit>>> highBotByType, PairTable accumulators) {
    int staggerSpan = (int) Math.ceil((double) MAX_STAGGER_DELTA_MS / config.bucketSizeMs());
    Map<Long, StaggerAccumulator> staggerMap = new HashMap<>();
    for (int t = 0; t < types.length; t++) {
      if (types[t] != ActionType.LOGIN && !highBotByType.get(t).isEmpty()) {
        scanStaggerBuckets(highBotByType.get(t), staggerSpan, staggerMap);
      }
    }
    int minBursts = config.minAlignedBursts();
    for (Map.Entry<Long, StaggerAccumulator> entry : staggerMap.entrySet()) {
      long key = entry.getKey();
      PairAccumulator existing = accumulators.get(key);
      if (existing != null && existing.weightedBursts >= entry.getValue().count) {
        continue;
      }
      StaggerResult res = entry.getValue().evaluate(minBursts);
      if (res != null && (existing == null || res.inlierCount() > existing.weightedBursts)) {
        (existing != null ? existing : accumulators.getOrCreate(key))
            .applyStaggerOverride(res.inlierCount(), res.medianResidualMs());
      }
    }
  }

  private void scanStaggerBuckets(
      Map<Long, List<BucketHit>> bucketMap, int staggerSpan, Map<Long, StaggerAccumulator> staggerMap) {
    for (StaggerAccumulator acc : staggerMap.values()) {
      acc.resetActionAnchor();
    }
    int cap = config.broadcastBucketCap();
    for (long bucket : sortedKeys(bucketMap)) {
      List<BucketHit> current = bucketMap.get(bucket);
      for (int offset = 1; offset <= staggerSpan; offset++) {
        List<BucketHit> neighbor = bucketMap.get(bucket + offset);
        if (neighbor == null || (offset == 1 && current.size() + neighbor.size() > cap)) {
          continue;
        }
        recordStaggerCrossBucket(current, neighbor, cap, staggerMap);
      }
    }
  }

  private static void recordStaggerCrossBucket(
      List<BucketHit> current, List<BucketHit> neighbor, int cap, Map<Long, StaggerAccumulator> staggerMap) {
    if (current.size() + neighbor.size() <= cap) {
      for (BucketHit a : current) {
        for (BucketHit b : neighbor) {
          tryRecordStaggerPair(a, b, staggerMap);
        }
      }
      return;
    }
    int m = neighbor.size();
    int p = 0;
    for (BucketHit a : current) {
      while (p < m && neighbor.get(p).accountIdx() < a.accountIdx()) {
        p++;
      }
      int localSpan = Math.min(m, 8);
      int start = p - (localSpan / 2);
      for (int k = 0; k < localSpan; k++) {
        tryRecordStaggerPair(a, neighbor.get(Math.floorMod(start + k, m)), staggerMap);
      }
    }
  }

  private static void tryRecordStaggerPair(
      BucketHit a, BucketHit b, Map<Long, StaggerAccumulator> staggerMap) {
    if (a.accountIdx() == b.accountIdx()) {
      return;
    }
    boolean aIsLo = a.accountIdx() < b.accountIdx();
    long tsLo = aIsLo ? a.timestampMs() : b.timestampMs();
    long tsHi = aIsLo ? b.timestampMs() : a.timestampMs();
    long signedDelta = tsHi - tsLo;
    if (Math.abs(signedDelta) > MAX_STAGGER_DELTA_MS) {
      return;
    }
    staggerMap.computeIfAbsent(pairKey(a.accountIdx(), b.accountIdx()), u -> new StaggerAccumulator())
        .add(tsLo, tsHi, (int) signedDelta);
  }

  private GraphBuildResult buildGatedGraph(
      List<AccountProfile> profiles, PairTable pairMatches, Set<Long> transferPairs) {
    int n = profiles.size();
    List<List<WeightedEdge>> adjacency = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      adjacency.add(new ArrayList<>());
    }
    Map<Long, SyncEvidencePair> evidenceMap = new HashMap<>();
    for (int i = 0; i < pairMatches.keys.length; i++) {
      if (pairMatches.keys[i] >= 0L) {
        evaluateCandidatePair(
            pairMatches.keys[i], pairMatches.vals[i], profiles, transferPairs, adjacency, evidenceMap);
      }
    }
    for (List<WeightedEdge> edges : adjacency) {
      edges.sort(Comparator.comparingInt(WeightedEdge::target));
    }
    return new GraphBuildResult(adjacency, evidenceMap);
  }

  private void evaluateCandidatePair(
      long key, PairAccumulator acc, List<AccountProfile> profiles, Set<Long> transferPairs,
      List<List<WeightedEdge>> adjacency, Map<Long, SyncEvidencePair> evidenceMap) {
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
    double avgBot = 0.5 * (pu.botLikelihood() + pv.botLikelihood());
    if (syncRatio < config.minSyncRatio() || avgBot < config.minAvgBotLikelihood()) {
      return;
    }
    double ngram = L119AccountProfileExtractor.sparseCosine(pu.ngramNorm(), pv.ngramNorm());
    double hourly = L119AccountProfileExtractor.denseCosine(pu.hourlyNorm24(), pv.hourlyNorm24());
    double weight = computeEdgeWeight(syncRatio, ngram, avgBot, hourly, pu, pv, transferPairs.contains(key));
    if (weight < config.minEdgeWeight()) {
      return;
    }
    adjacency.get(u).add(new WeightedEdge(v, weight));
    adjacency.get(v).add(new WeightedEdge(u, weight));
    evidenceMap.put(key, new SyncEvidencePair(pu.accountId(), pv.accountId(), alignedBursts, acc.medianDeltaMs(), ngram, weight));
  }

  private static double computeEdgeWeight(
      double syncRatio, double ngramCosine, double avgBotLikelihood, double hourlyCosine,
      AccountProfile pu, AccountProfile pv, boolean hasTransfer) {
    double sameSubnet = !pu.subnetCidr().isEmpty() && pu.subnetCidr().equals(pv.subnetCidr()) ? 1.0 : 0.0;
    double sameDevice = !pu.deviceHash().isEmpty() && pu.deviceHash().equals(pv.deviceHash()) ? 1.0 : 0.0;
    double transferFlag = hasTransfer ? 1.0 : 0.0;
    return L119AccountProfileExtractor.clamp01(
        0.40 * syncRatio + 0.20 * ngramCosine + 0.15 * avgBotLikelihood + 0.10 * hourlyCosine
            + 0.05 * sameSubnet + 0.05 * sameDevice + 0.05 * transferFlag);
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
  private record GraphBuildResult(List<List<WeightedEdge>> adjacency, Map<Long, SyncEvidencePair> edgeEvidence) {}
  private record StaggerResult(int inlierCount, double medianResidualMs) {}

  private static final class PairTable {
    long[] keys;
    PairAccumulator[] vals;
    int mask;
    int size;
    int threshold;

    PairTable(int initialCap) {
      int cap = Integer.highestOneBit(Math.max(16, initialCap) - 1) << 1;
      keys = new long[cap];
      Arrays.fill(keys, -1L);
      vals = new PairAccumulator[cap];
      mask = cap - 1;
      threshold = cap >>> 1;
    }

    PairAccumulator get(long key) {
      int slot = mix(key) & mask;
      while (true) {
        long k = keys[slot];
        if (k == key) {
          return vals[slot];
        }
        if (k < 0L) {
          return null;
        }
        slot = (slot + 1) & mask;
      }
    }

    PairAccumulator getOrCreate(long key) {
      if (size >= threshold) {
        rehash();
      }
      int slot = mix(key) & mask;
      while (true) {
        long k = keys[slot];
        if (k == key) {
          return vals[slot];
        }
        if (k < 0L) {
          keys[slot] = key;
          PairAccumulator acc = new PairAccumulator();
          vals[slot] = acc;
          size++;
          return acc;
        }
        slot = (slot + 1) & mask;
      }
    }

    void resetAllAnchors() {
      for (PairAccumulator acc : vals) {
        if (acc != null) {
          acc.resetActionAnchor();
        }
      }
    }

    private void rehash() {
      long[] oldK = keys;
      PairAccumulator[] oldV = vals;
      int newCap = oldK.length << 1;
      keys = new long[newCap];
      Arrays.fill(keys, -1L);
      vals = new PairAccumulator[newCap];
      mask = newCap - 1;
      threshold = newCap >>> 1;
      for (int i = 0; i < oldK.length; i++) {
        if (oldK[i] >= 0L) {
          int slot = mix(oldK[i]) & mask;
          while (keys[slot] >= 0L) {
            slot = (slot + 1) & mask;
          }
          keys[slot] = oldK[i];
          vals[slot] = oldV[i];
        }
      }
    }

    private static int mix(long key) {
      long h = key ^ (key >>> 33);
      h *= 0xff51afd7ed558ccdL;
      return (int) (h ^ (h >>> 33));
    }
  }

  private static final class PairAccumulator {
    double weightedBursts;
    long lastTsLo = Long.MIN_VALUE;
    long lastTsHi = Long.MIN_VALUE;
    long[] deltas = new long[16];
    int deltaCount;
    double staggerMedianMs = Double.NaN;

    void resetActionAnchor() {
      lastTsLo = Long.MIN_VALUE;
      lastTsHi = Long.MIN_VALUE;
    }

    void addMatch(long tsLo, long tsHi, long deltaMs, double scale) {
      if (lastTsLo != Long.MIN_VALUE) {
        long advLo = tsLo - lastTsLo;
        long advHi = tsHi - lastTsHi;
        if (advLo <= 0L || advHi <= 0L || (advLo < MIN_EVENT_ADVANCE_MS && advHi < MIN_EVENT_ADVANCE_MS)) {
          return;
        }
      }
      lastTsLo = tsLo;
      lastTsHi = tsHi;
      weightedBursts += scale;
      if (deltaCount == deltas.length) {
        deltas = Arrays.copyOf(deltas, deltas.length * 2);
      }
      deltas[deltaCount++] = deltaMs;
    }

    void applyStaggerOverride(int inlierCount, double medianResidualMs) {
      weightedBursts = inlierCount;
      staggerMedianMs = medianResidualMs;
    }

    double medianDeltaMs() {
      if (!Double.isNaN(staggerMedianMs)) {
        return staggerMedianMs;
      }
      if (deltaCount == 0) {
        return 0.0;
      }
      long[] copy = Arrays.copyOf(deltas, deltaCount);
      Arrays.sort(copy);
      int mid = copy.length / 2;
      return (copy.length & 1) == 1 ? copy[mid] : 0.5 * (copy[mid - 1] + copy[mid]);
    }
  }

  private static final class StaggerAccumulator {
    long lastTsLo = Long.MIN_VALUE;
    long lastTsHi = Long.MIN_VALUE;
    int[] signedDeltas = new int[16];
    int count;

    void resetActionAnchor() {
      lastTsLo = Long.MIN_VALUE;
      lastTsHi = Long.MIN_VALUE;
    }

    void add(long tsLo, long tsHi, int signedDelta) {
      if (lastTsLo != Long.MIN_VALUE && (tsLo <= lastTsLo || tsHi <= lastTsHi)) {
        return;
      }
      lastTsLo = tsLo;
      lastTsHi = tsHi;
      if (count == signedDeltas.length) {
        signedDeltas = Arrays.copyOf(signedDeltas, signedDeltas.length * 2);
      }
      signedDeltas[count++] = signedDelta;
    }

    StaggerResult evaluate(int minBursts) {
      if (count < minBursts) {
        return null;
      }
      int[] hist = new int[STAGGER_BIN_COUNT];
      for (int i = 0; i < count; i++) {
        hist[(int) Math.floorDiv(signedDeltas[i] + MAX_STAGGER_DELTA_MS, STAGGER_BIN_MS)]++;
      }
      int bestBin = 0;
      int bestCount = -1;
      for (int b = 0; b < STAGGER_BIN_COUNT - 1; b++) {
        int pairSum = hist[b] + hist[b + 1];
        if (pairSum > bestCount) {
          bestCount = pairSum;
          bestBin = b;
        }
      }
      if (bestCount < minBursts || (double) bestCount / count < STAGGER_MIN_MODE_RATIO) {
        return null;
      }
      return computeResidualStats(bestBin, bestCount);
    }

    private StaggerResult computeResidualStats(int bestBin, int inlierCount) {
      double sum = 0.0;
      for (int i = 0; i < count; i++) {
        int bin = (int) Math.floorDiv(signedDeltas[i] + MAX_STAGGER_DELTA_MS, STAGGER_BIN_MS);
        if (bin == bestBin || bin == bestBin + 1) {
          sum += signedDeltas[i];
        }
      }
      double mean = sum / inlierCount;
      double[] absResiduals = new double[inlierCount];
      double sumSq = 0.0;
      int pos = 0;
      for (int i = 0; i < count; i++) {
        int bin = (int) Math.floorDiv(signedDeltas[i] + MAX_STAGGER_DELTA_MS, STAGGER_BIN_MS);
        if (bin == bestBin || bin == bestBin + 1) {
          double diff = signedDeltas[i] - mean;
          sumSq += diff * diff;
          absResiduals[pos++] = Math.abs(diff);
        }
      }
      if (Math.sqrt(sumSq / inlierCount) > STAGGER_MAX_RESIDUAL_STD_MS) {
        return null;
      }
      Arrays.sort(absResiduals);
      int mid = inlierCount / 2;
      double median = (inlierCount & 1) == 1 ? absResiduals[mid] : 0.5 * (absResiduals[mid - 1] + absResiduals[mid]);
      return new StaggerResult(inlierCount, median);
    }
  }
}
