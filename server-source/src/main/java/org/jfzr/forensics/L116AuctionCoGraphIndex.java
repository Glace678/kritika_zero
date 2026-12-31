// 【模块职责】维护 L116 拍卖离群评分所需的有向/无向资金图邻接索引，判定买卖双方共图关联证据。
// 【上游入口与下游输出】由 L116RmtFlowGraphEngine 共享邻接或由离线资金边构建，向 L116AuctionMadScorer 输出只读共图证据。
// 【线程模型与不变量】构建后所有邻接数组与索引不可变且线程安全；只读查询不修改任何图谱状态或数据库。
// 【安全修改指南】修改共图判定或 SCC 逻辑后，以 L116AuctionMadScorerTest 复测 4 类共图关系与 50,000 笔基准耗时。

package org.jfzr.forensics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class L116AuctionCoGraphIndex {
  public static final int DEFAULT_HUB_DEGREE_THRESHOLD = 8;
  private static final long[] EMPTY_LONG = new long[0];

  public enum CoGraphRelation {
    SHARED_WAREHOUSE_HUB,
    SAME_SCC_CYCLE,
    NON_AUCTION_DIRECT,
    NON_AUCTION_TWO_HOP,
    REPEATED_DIRECTIONAL_DEAL
  }

  public record FlowEdge(long fromAccountId, long toAccountId, long amount, String channel) {}

  public record CoGraphEvidence(
      boolean linked,
      Set<CoGraphRelation> relations,
      long anchorAccountId,
      int directionalDealCount) {
    public static CoGraphEvidence unlinked(int directionalDealCount) {
      return new CoGraphEvidence(false, Set.of(), 0L, directionalDealCount);
    }
  }

  private static final L116AuctionCoGraphIndex EMPTY =
      new L116AuctionCoGraphIndex(Map.of(), Map.of(), Map.of(), Map.of(), Set.of());

  private final Map<Long, long[]> directedAdj;
  private final Map<Long, long[]> undirectedAdj;
  private final Map<Long, long[]> hubNeighborAdj;
  private final Map<Long, Integer> sccIds;
  private final Set<Long> warehouseHubs;

  private L116AuctionCoGraphIndex(
      Map<Long, long[]> directedAdj,
      Map<Long, long[]> undirectedAdj,
      Map<Long, long[]> hubNeighborAdj,
      Map<Long, Integer> sccIds,
      Set<Long> warehouseHubs) {
    this.directedAdj = directedAdj;
    this.undirectedAdj = undirectedAdj;
    this.hubNeighborAdj = hubNeighborAdj;
    this.sccIds = sccIds;
    this.warehouseHubs = warehouseHubs;
  }

  public static L116AuctionCoGraphIndex empty() {
    return EMPTY;
  }

  public static L116AuctionCoGraphIndex fromFlowEdges(List<FlowEdge> edges) {
    return fromFlowEdges(edges, DEFAULT_HUB_DEGREE_THRESHOLD);
  }

  public static L116AuctionCoGraphIndex fromFlowEdges(
      List<FlowEdge> edges, int hubDegreeThreshold) {
    if (edges == null || edges.isEmpty()) {
      return EMPTY;
    }
    int safeHubDegree = Math.max(2, hubDegreeThreshold);
    Map<Long, Set<Long>> dirSets = new HashMap<>();
    Map<Long, Set<Long>> undirSets = new HashMap<>();
    for (FlowEdge edge : edges) {
      if (edge == null || edge.fromAccountId() <= 0L || edge.toAccountId() <= 0L) {
        continue;
      }
      long u = edge.fromAccountId();
      long v = edge.toAccountId();
      if (u == v) {
        continue;
      }
      dirSets.computeIfAbsent(u, k -> new HashSet<>()).add(v);
      undirSets.computeIfAbsent(u, k -> new HashSet<>()).add(v);
      undirSets.computeIfAbsent(v, k -> new HashSet<>()).add(u);
    }
    return buildFromSets(dirSets, undirSets, null, null, safeHubDegree);
  }

  public static L116AuctionCoGraphIndex fromSharedIndex(
      Map<Long, ? extends Iterable<Long>> directedAdjacency,
      Map<Long, ? extends Iterable<Long>> undirectedAdjacency,
      Map<Long, Integer> precomputedSccIds,
      Set<Long> precomputedWarehouseHubs,
      int hubDegreeThreshold) {
    int safeHubDegree = Math.max(2, hubDegreeThreshold);
    Map<Long, Set<Long>> dirSets = copyAdjacencySets(directedAdjacency);
    Map<Long, Set<Long>> undirSets = copyAdjacencySets(undirectedAdjacency);
    if (undirSets.isEmpty() && !dirSets.isEmpty()) {
      mirrorDirectedIntoUndirected(dirSets, undirSets);
    }
    return buildFromSets(dirSets, undirSets, precomputedSccIds, precomputedWarehouseHubs, safeHubDegree);
  }

  public CoGraphEvidence verify(
      long sellerId, long buyerId, int directionalDealCount, int minRepeatedDirectionalDeals) {
    if (sellerId <= 0L || buyerId <= 0L) {
      return CoGraphEvidence.unlinked(directionalDealCount);
    }
    EnumSet<CoGraphRelation> relations = EnumSet.noneOf(CoGraphRelation.class);
    long anchor = 0L;
    if (directionalDealCount >= Math.max(2, minRepeatedDirectionalDeals)) {
      relations.add(CoGraphRelation.REPEATED_DIRECTIONAL_DEAL);
    }
    if (isSameCycleScc(sellerId, buyerId)) {
      relations.add(CoGraphRelation.SAME_SCC_CYCLE);
    }
    long sharedHub = findSharedHub(sellerId, buyerId);
    if (sharedHub > 0L) {
      relations.add(CoGraphRelation.SHARED_WAREHOUSE_HUB);
      anchor = sharedHub;
    }
    if (hasDirectEdge(sellerId, buyerId)) {
      relations.add(CoGraphRelation.NON_AUCTION_DIRECT);
    } else {
      long relay = findTwoHopRelay(sellerId, buyerId);
      if (relay > 0L) {
        relations.add(CoGraphRelation.NON_AUCTION_TWO_HOP);
        if (anchor == 0L) {
          anchor = relay;
        }
      }
    }
    if (relations.isEmpty()) {
      return CoGraphEvidence.unlinked(directionalDealCount);
    }
    return new CoGraphEvidence(true, Collections.unmodifiableSet(relations), anchor, directionalDealCount);
  }

  public int nodeCount() {
    return undirectedAdj.size();
  }

  public int warehouseHubCount() {
    return warehouseHubs.size();
  }

  public int cycleSccNodeCount() {
    return sccIds.size();
  }

  public long[] directedNeighbors(long accountId) {
    long[] arr = directedAdj.get(accountId);
    return arr == null ? EMPTY_LONG : Arrays.copyOf(arr, arr.length);
  }

  public long[] undirectedNeighbors(long accountId) {
    long[] arr = undirectedAdj.get(accountId);
    return arr == null ? EMPTY_LONG : Arrays.copyOf(arr, arr.length);
  }

  private boolean isSameCycleScc(long sellerId, long buyerId) {
    if (sellerId == buyerId) {
      return false;
    }
    Integer sScc = sccIds.get(sellerId);
    if (sScc == null || sScc <= 0) {
      return false;
    }
    Integer bScc = sccIds.get(buyerId);
    return bScc != null && sScc.intValue() == bScc.intValue();
  }

  private long findSharedHub(long sellerId, long buyerId) {
    if (warehouseHubs.isEmpty()) {
      return 0L;
    }
    if (warehouseHubs.contains(sellerId) && hasDirectEdge(sellerId, buyerId)) {
      return sellerId;
    }
    if (warehouseHubs.contains(buyerId) && hasDirectEdge(sellerId, buyerId)) {
      return buyerId;
    }
    long[] sHubs = hubNeighborAdj.get(sellerId);
    long[] bHubs = hubNeighborAdj.get(buyerId);
    return firstCommonElement(sHubs, bHubs, sellerId, buyerId);
  }

  private boolean hasDirectEdge(long sellerId, long buyerId) {
    long[] neighbors = undirectedAdj.get(sellerId);
    return neighbors != null && Arrays.binarySearch(neighbors, buyerId) >= 0;
  }

  private long findTwoHopRelay(long sellerId, long buyerId) {
    long[] sAdj = undirectedAdj.get(sellerId);
    long[] bAdj = undirectedAdj.get(buyerId);
    return firstCommonElement(sAdj, bAdj, sellerId, buyerId);
  }

  private static long firstCommonElement(long[] left, long[] right, long excludeA, long excludeB) {
    if (left == null || right == null || left.length == 0 || right.length == 0) {
      return 0L;
    }
    int i = 0;
    int j = 0;
    while (i < left.length && j < right.length) {
      long a = left[i];
      long b = right[j];
      if (a == b) {
        if (a != excludeA && a != excludeB) {
          return a;
        }
        i++;
        j++;
      } else if (a < b) {
        i++;
      } else {
        j++;
      }
    }
    return 0L;
  }

  private static L116AuctionCoGraphIndex buildFromSets(
      Map<Long, Set<Long>> dirSets,
      Map<Long, Set<Long>> undirSets,
      Map<Long, Integer> precomputedSccIds,
      Set<Long> precomputedHubs,
      int hubDegreeThreshold) {
    Map<Long, long[]> dirAdj = toSortedArrays(dirSets);
    Map<Long, long[]> undirAdj = toSortedArrays(undirSets);
    Set<Long> hubs = resolveWarehouseHubs(undirAdj, precomputedHubs, hubDegreeThreshold);
    Map<Long, long[]> hubNeighbors = buildHubNeighborIndex(undirAdj, hubs);
    Map<Long, Integer> sccs = precomputedSccIds != null
        ? copyPositiveSccMap(precomputedSccIds)
        : computeCycleSccIds(dirAdj);
    return new L116AuctionCoGraphIndex(dirAdj, undirAdj, hubNeighbors, sccs, hubs);
  }

  private static Map<Long, Set<Long>> copyAdjacencySets(
      Map<Long, ? extends Iterable<Long>> raw) {
    Map<Long, Set<Long>> result = new HashMap<>();
    if (raw == null || raw.isEmpty()) {
      return result;
    }
    for (Map.Entry<Long, ? extends Iterable<Long>> entry : raw.entrySet()) {
      Long key = entry.getKey();
      Iterable<Long> values = entry.getValue();
      if (key == null || key <= 0L || values == null) {
        continue;
      }
      Set<Long> targets = result.computeIfAbsent(key, k -> new HashSet<>());
      addValidTargets(key, values, targets);
    }
    return result;
  }

  private static void addValidTargets(long source, Iterable<Long> values, Set<Long> targets) {
    for (Long target : values) {
      if (target != null && target > 0L && target != source) {
        targets.add(target);
      }
    }
  }

  private static void mirrorDirectedIntoUndirected(
      Map<Long, Set<Long>> dirSets, Map<Long, Set<Long>> undirSets) {
    for (Map.Entry<Long, Set<Long>> entry : dirSets.entrySet()) {
      long u = entry.getKey();
      for (long v : entry.getValue()) {
        undirSets.computeIfAbsent(u, k -> new HashSet<>()).add(v);
        undirSets.computeIfAbsent(v, k -> new HashSet<>()).add(u);
      }
    }
  }

  private static Map<Long, long[]> toSortedArrays(Map<Long, Set<Long>> sets) {
    Map<Long, long[]> map = new HashMap<>(sets.size() * 2);
    for (Map.Entry<Long, Set<Long>> entry : sets.entrySet()) {
      Set<Long> set = entry.getValue();
      if (set.isEmpty()) {
        continue;
      }
      long[] arr = new long[set.size()];
      int idx = 0;
      for (long value : set) {
        arr[idx++] = value;
      }
      Arrays.sort(arr);
      map.put(entry.getKey(), arr);
    }
    return map;
  }

  private static Set<Long> resolveWarehouseHubs(
      Map<Long, long[]> undirAdj, Set<Long> precomputedHubs, int hubDegreeThreshold) {
    Set<Long> hubs = new HashSet<>();
    if (precomputedHubs != null) {
      for (Long hub : precomputedHubs) {
        if (hub != null && hub > 0L) {
          hubs.add(hub);
        }
      }
      return Collections.unmodifiableSet(hubs);
    }
    for (Map.Entry<Long, long[]> entry : undirAdj.entrySet()) {
      if (entry.getValue().length >= hubDegreeThreshold) {
        hubs.add(entry.getKey());
      }
    }
    return Collections.unmodifiableSet(hubs);
  }

  private static Map<Long, long[]> buildHubNeighborIndex(
      Map<Long, long[]> undirAdj, Set<Long> hubs) {
    if (hubs.isEmpty()) {
      return Map.of();
    }
    Map<Long, long[]> index = new HashMap<>();
    for (Map.Entry<Long, long[]> entry : undirAdj.entrySet()) {
      long[] neighbors = entry.getValue();
      long[] matched = extractHubNeighbors(neighbors, hubs);
      if (matched.length > 0) {
        index.put(entry.getKey(), matched);
      }
    }
    return index;
  }

  private static long[] extractHubNeighbors(long[] neighbors, Set<Long> hubs) {
    int count = 0;
    for (long n : neighbors) {
      if (hubs.contains(n)) {
        count++;
      }
    }
    if (count == 0) {
      return EMPTY_LONG;
    }
    long[] out = new long[count];
    int pos = 0;
    for (long n : neighbors) {
      if (hubs.contains(n)) {
        out[pos++] = n;
      }
    }
    return out;
  }

  private static Map<Long, Integer> copyPositiveSccMap(Map<Long, Integer> raw) {
    Map<Long, Integer> copy = new HashMap<>(raw.size() * 2);
    for (Map.Entry<Long, Integer> entry : raw.entrySet()) {
      if (entry.getKey() != null && entry.getValue() != null && entry.getValue() > 0) {
        copy.put(entry.getKey(), entry.getValue());
      }
    }
    return copy;
  }

  private static Map<Long, Integer> computeCycleSccIds(Map<Long, long[]> dirAdj) {
    if (dirAdj.isEmpty()) {
      return Map.of();
    }
    TarjanState state = new TarjanState(dirAdj);
    for (long start : dirAdj.keySet()) {
      if (!state.disc.containsKey(start)) {
        state.runFrom(start);
      }
    }
    return state.cycleSccIds;
  }

  private static final class TarjanState {
    private final Map<Long, long[]> dirAdj;
    private final Map<Long, Integer> disc = new HashMap<>();
    private final Map<Long, Integer> low = new HashMap<>();
    private final Set<Long> onStack = new HashSet<>();
    private final ArrayDeque<Long> tarjanStack = new ArrayDeque<>();
    private final Map<Long, Integer> cycleSccIds = new HashMap<>();
    private int timer = 0;
    private int nextSccId = 1;

    private TarjanState(Map<Long, long[]> dirAdj) {
      this.dirAdj = dirAdj;
    }

    private void runFrom(long start) {
      ArrayDeque<Frame> callStack = new ArrayDeque<>();
      enterNode(start, callStack);
      while (!callStack.isEmpty()) {
        Frame frame = callStack.peek();
        if (frame.index < frame.neighbors.length) {
          advanceEdge(frame, callStack);
          continue;
        }
        callStack.pop();
        finishNode(frame, callStack);
      }
    }

    private void enterNode(long node, ArrayDeque<Frame> callStack) {
      int order = ++timer;
      disc.put(node, order);
      low.put(node, order);
      tarjanStack.push(node);
      onStack.add(node);
      long[] neighbors = dirAdj.getOrDefault(node, EMPTY_LONG);
      callStack.push(new Frame(node, neighbors));
    }

    private void advanceEdge(Frame frame, ArrayDeque<Frame> callStack) {
      long next = frame.neighbors[frame.index++];
      if (!disc.containsKey(next)) {
        enterNode(next, callStack);
        return;
      }
      if (onStack.contains(next)) {
        int currentLow = low.get(frame.node);
        int nextDisc = disc.get(next);
        if (nextDisc < currentLow) {
          low.put(frame.node, nextDisc);
        }
      }
    }

    private void finishNode(Frame frame, ArrayDeque<Frame> callStack) {
      if (!callStack.isEmpty()) {
        long parent = callStack.peek().node;
        int childLow = low.get(frame.node);
        if (childLow < low.get(parent)) {
          low.put(parent, childLow);
        }
      }
      if (low.get(frame.node).intValue() != disc.get(frame.node).intValue()) {
        return;
      }
      popComponent(frame.node);
    }

    private void popComponent(long root) {
      List<Long> members = new ArrayList<>();
      while (!tarjanStack.isEmpty()) {
        long member = tarjanStack.pop();
        onStack.remove(member);
        members.add(member);
        if (member == root) {
          break;
        }
      }
      if (members.size() >= 2) {
        int id = nextSccId++;
        for (long member : members) {
          cycleSccIds.put(member, id);
        }
      }
    }
  }

  private static final class Frame {
    private final long node;
    private final long[] neighbors;
    private int index;

    private Frame(long node, long[] neighbors) {
      this.node = node;
      this.neighbors = neighbors;
    }
  }
}
