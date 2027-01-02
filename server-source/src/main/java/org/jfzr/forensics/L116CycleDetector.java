/* 【模块职责】实现迭代式 Tarjan 强连通分量分解与有界时间窗口简单洗金环检测算子，避免深图递归栈溢出。
 * 【上游入口与下游输出】上游接收 L116FlowGraph 与 ForensicsConfig；下游输出非平凡 SCC 计数与确定性 WashCycleHit 列表。
 * 【线程模型与不变量】每次调用仅使用局部原始数组栈，无共享状态；仅在 |SCC|>=2 子图内按时间单调与金额留存率剪枝枚举。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁改回递归 Tarjan，修改后运行 python3 server-source/build.py 与 L116RmtFlowGraphEngineTest。
 */

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.forensics.L116ForensicsModels.ForensicsConfig;
import org.jfzr.forensics.L116ForensicsModels.WashCycleHit;

final class L116CycleDetector {
  private static final int MAX_VISITS_PER_SCC = 60_000;
  private static final int MAX_EDGES_PER_NEIGHBOR = 4;

  private L116CycleDetector() {}

  record CycleDetectionResult(int nonTrivialSccCount, List<WashCycleHit> cycles) {}

  static CycleDetectionResult detect(L116FlowGraph g, ForensicsConfig config) {
    if (g.nodeCount == 0 || g.edgeCount == 0) {
      return new CycleDetectionResult(0, List.of());
    }
    SccResult scc = tarjanIterative(g);
    Map<String, WashCycleHit> canonicalHits = new LinkedHashMap<>();
    boolean[] inPath = new boolean[g.nodeCount];
    int[] pathNodes = new int[config.maxCycleHops() + 1];
    int[] pathEdges = new int[config.maxCycleHops()];

    for (int sccIdx = 0; sccIdx < scc.nonTrivialSccs.size(); sccIdx++) {
      int[] members = scc.nonTrivialSccs.get(sccIdx);
      int targetSccId = scc.sccId[members[0]];
      SearchContext ctx = new SearchContext(
          g, config, scc.sccId, targetSccId, inPath, pathNodes, pathEdges, canonicalHits);
      searchSccCycles(ctx, members);
    }

    List<WashCycleHit> sorted = new ArrayList<>(canonicalHits.values());
    sorted.sort(Comparator.comparingDouble(WashCycleHit::riskScore).reversed()
        .thenComparing(h -> String.join("->", h.accounts())));
    return new CycleDetectionResult(scc.nonTrivialSccs.size(), sorted);
  }

  private static SccResult tarjanIterative(L116FlowGraph g) {
    int n = g.nodeCount;
    int[] index = new int[n];
    Arrays.fill(index, -1);
    int[] lowlink = new int[n];
    boolean[] onStack = new boolean[n];
    int[] sccId = new int[n];
    Arrays.fill(sccId, -1);

    int[] tarjanStack = new int[n];
    int[] dfsNode = new int[n];
    int[] dfsEdgePos = new int[n];
    TarjanState st = new TarjanState(index, lowlink, onStack, sccId, tarjanStack, dfsNode, dfsEdgePos);

    for (int start = 0; start < n; start++) {
      if (index[start] == -1) {
        runTarjanFrom(g, start, st);
      }
    }
    return new SccResult(sccId, st.nonTrivialSccs);
  }

  private static void runTarjanFrom(L116FlowGraph g, int start, TarjanState st) {
    st.pushDfs(g, start);
    while (st.dfsTop > 0) {
      int u = st.dfsNode[st.dfsTop - 1];
      int edgePos = st.dfsEdgePos[st.dfsTop - 1];
      if (edgePos < g.uniqueOutHead[u + 1]) {
        st.dfsEdgePos[st.dfsTop - 1] = edgePos + 1;
        advanceTarjanNeighbor(g, u, g.uniqueOutDst[edgePos], st);
      } else {
        finishTarjanNode(u, st);
      }
    }
  }

  private static void advanceTarjanNeighbor(L116FlowGraph g, int u, int v, TarjanState st) {
    if (st.index[v] == -1) {
      st.pushDfs(g, v);
    } else if (st.onStack[v]) {
      st.lowlink[u] = Math.min(st.lowlink[u], st.index[v]);
    }
  }

  private static void finishTarjanNode(int u, TarjanState st) {
    st.dfsTop--;
    if (st.dfsTop > 0) {
      int parent = st.dfsNode[st.dfsTop - 1];
      st.lowlink[parent] = Math.min(st.lowlink[parent], st.lowlink[u]);
    }
    if (st.lowlink[u] != st.index[u]) {
      return;
    }
    int compId = st.nextSccId++;
    int count = 0;
    int top = st.tarjanTop;
    while (true) {
      int w = st.tarjanStack[--top];
      st.onStack[w] = false;
      st.sccId[w] = compId;
      count++;
      if (w == u) {
        break;
      }
    }
    if (count >= 2) {
      int[] members = Arrays.copyOfRange(st.tarjanStack, top, st.tarjanTop);
      Arrays.sort(members);
      st.nonTrivialSccs.add(members);
    }
    st.tarjanTop = top;
  }

  private static void searchSccCycles(SearchContext ctx, int[] members) {
    int foundBefore = ctx.canonicalHits.size();
    for (int startNode : members) {
      if (ctx.limitReached(foundBefore)) {
        return;
      }
      exploreFromStart(ctx, startNode, foundBefore);
    }
  }

  private static void exploreFromStart(SearchContext ctx, int startNode, int foundBefore) {
    L116FlowGraph g = ctx.graph;
    long minAmt = ctx.config.cycleMinAmount();
    ctx.inPath[startNode] = true;
    ctx.pathNodes[0] = startNode;

    for (int p = g.outHead[startNode]; p < g.outHead[startNode + 1]; p++) {
      if (ctx.limitReached(foundBefore)) {
        break;
      }
      int e = g.outEdgeIdx[p];
      int next = g.dst[e];
      if (ctx.sccId[next] != ctx.targetSccId || next == startNode || g.amount[e] < minAmt) {
        continue;
      }
      ctx.pathEdges[0] = e;
      ctx.pathNodes[1] = next;
      ctx.inPath[next] = true;
      dfsCycle(ctx, startNode, next, 1, g.timestampMs[e], g.timestampMs[e],
          g.amount[e], g.amount[e], foundBefore);
      ctx.inPath[next] = false;
    }
    ctx.inPath[startNode] = false;
  }

  private static boolean dfsCycle(
      SearchContext ctx, int startNode, int current, int depth,
      long firstTs, long prevTs, long minAmt, long maxAmt, int foundBefore) {
    if (ctx.limitReached(foundBefore) || depth >= ctx.config.maxCycleHops()) {
      return false;
    }
    ctx.visits++;
    Map<Integer, NeighborCandidates> byNeighbor = collectNeighborCandidates(
        ctx, startNode, current, depth, firstTs, prevTs, minAmt, maxAmt);
    if (byNeighbor == null) {
      return false;
    }
    boolean anyHit = false;
    for (Map.Entry<Integer, NeighborCandidates> entry : byNeighbor.entrySet()) {
      if (ctx.limitReached(foundBefore)) {
        break;
      }
      if (exploreNeighborCandidates(ctx, startNode, entry.getKey(), entry.getValue(),
          depth, firstTs, minAmt, maxAmt, foundBefore)) {
        anyHit = true;
      }
    }
    return anyHit;
  }

  private static Map<Integer, NeighborCandidates> collectNeighborCandidates(
      SearchContext ctx, int startNode, int current, int depth,
      long firstTs, long prevTs, long minAmt, long maxAmt) {
    L116FlowGraph g = ctx.graph;
    long maxTs = firstTs + ctx.config.cycleMaxWindowMs();
    int startPos = lowerBoundTime(g, current, prevTs);
    int endPos = g.outHead[current + 1];
    boolean lastHopOnly = depth + 1 >= ctx.config.maxCycleHops();
    Map<Integer, NeighborCandidates> byNeighbor = null;

    for (int p = startPos; p < endPos; p++) {
      int e = g.outEdgeIdx[p];
      if (g.timestampMs[e] > maxTs) {
        break;
      }
      int next = g.dst[e];
      if (!isCandidateReachable(ctx, startNode, next, lastHopOnly)) {
        continue;
      }
      long amt = g.amount[e];
      if (!isAmountCompatible(ctx, amt, minAmt, maxAmt)) {
        continue;
      }
      if (byNeighbor == null) {
        byNeighbor = new LinkedHashMap<>();
      }
      byNeighbor.computeIfAbsent(next, k -> new NeighborCandidates())
          .offer(e, amt, minAmt, maxAmt);
    }
    return byNeighbor;
  }

  private static boolean isCandidateReachable(
      SearchContext ctx, int startNode, int next, boolean lastHopOnly) {
    if (ctx.sccId[next] != ctx.targetSccId) {
      return false;
    }
    return next == startNode || (!lastHopOnly && !ctx.inPath[next]);
  }

  private static boolean exploreNeighborCandidates(
      SearchContext ctx, int startNode, int next, NeighborCandidates cands,
      int depth, long firstTs, long minAmt, long maxAmt, int foundBefore) {
    L116FlowGraph g = ctx.graph;
    for (int i = 0; i < cands.count; i++) {
      if (ctx.limitReached(foundBefore)) {
        return false;
      }
      int e = cands.edgeIdx[i];
      long amt = g.amount[e];
      if (stepCycleEdge(ctx, startNode, e, next, depth, firstTs, g.timestampMs[e],
          Math.min(minAmt, amt), Math.max(maxAmt, amt), foundBefore)) {
        return true;
      }
    }
    return false;
  }

  private static boolean stepCycleEdge(
      SearchContext ctx, int startNode, int edgeIdx, int next, int depth,
      long firstTs, long ts, long nextMinAmt, long nextMaxAmt, int foundBefore) {
    ctx.pathEdges[depth] = edgeIdx;
    if (next == startNode) {
      recordCycle(ctx, depth + 1, ts - firstTs, nextMinAmt, nextMaxAmt);
      return true;
    }
    if (ctx.inPath[next] || depth + 1 >= ctx.config.maxCycleHops()) {
      return false;
    }
    ctx.inPath[next] = true;
    ctx.pathNodes[depth + 1] = next;
    boolean hit = dfsCycle(
        ctx, startNode, next, depth + 1, firstTs, ts, nextMinAmt, nextMaxAmt, foundBefore);
    ctx.inPath[next] = false;
    return hit;
  }

  private static boolean isAmountCompatible(SearchContext ctx, long amt, long minAmt, long maxAmt) {
    if (amt < ctx.config.cycleMinAmount()) {
      return false;
    }
    long newMin = Math.min(minAmt, amt);
    long newMax = Math.max(maxAmt, amt);
    return (double) newMin / (double) newMax >= ctx.config.cycleMinRetentionRatio();
  }

  private static int lowerBoundTime(L116FlowGraph g, int node, long targetTs) {
    int lo = g.outHead[node];
    int hi = g.outHead[node + 1];
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (g.timestampMs[g.outEdgeIdx[mid]] < targetTs) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  private static void recordCycle(
      SearchContext ctx, int hopCount, long windowMs, long minAmt, long maxAmt) {
    int minPos = 0;
    for (int i = 1; i < hopCount; i++) {
      if (ctx.pathNodes[i] < ctx.pathNodes[minPos]) {
        minPos = i;
      }
    }
    List<String> accounts = new ArrayList<>(hopCount);
    List<Long> txIds = new ArrayList<>(hopCount);
    StringBuilder key = new StringBuilder(hopCount * 16);
    for (int i = 0; i < hopCount; i++) {
      int idx = (minPos + i) % hopCount;
      String acc = ctx.graph.accounts[ctx.pathNodes[idx]];
      accounts.add(acc);
      txIds.add(ctx.graph.txId[ctx.pathEdges[idx]]);
      if (i > 0) {
        key.append('|');
      }
      key.append(acc);
    }
    double retention = (double) minAmt / (double) maxAmt;
    double speedFactor = 1.0 - Math.min(1.0, (double) windowMs / ctx.config.cycleMaxWindowMs());
    double risk = Math.min(1.0, 0.55 + 0.30 * retention + 0.15 * speedFactor);
    WashCycleHit hit = new WashCycleHit(
        accounts, txIds, hopCount, windowMs, minAmt, maxAmt, retention, risk);
    ctx.canonicalHits.merge(key.toString(), hit,
        (a, b) -> a.riskScore() >= b.riskScore() ? a : b);
  }

  private record SccResult(int[] sccId, List<int[]> nonTrivialSccs) {}

  private static final class TarjanState {
    final int[] index;
    final int[] lowlink;
    final boolean[] onStack;
    final int[] sccId;
    final int[] tarjanStack;
    final int[] dfsNode;
    final int[] dfsEdgePos;
    final List<int[]> nonTrivialSccs = new ArrayList<>();
    int nextIndex;
    int nextSccId;
    int tarjanTop;
    int dfsTop;

    TarjanState(
        int[] index, int[] lowlink, boolean[] onStack, int[] sccId,
        int[] tarjanStack, int[] dfsNode, int[] dfsEdgePos) {
      this.index = index;
      this.lowlink = lowlink;
      this.onStack = onStack;
      this.sccId = sccId;
      this.tarjanStack = tarjanStack;
      this.dfsNode = dfsNode;
      this.dfsEdgePos = dfsEdgePos;
    }

    void pushDfs(L116FlowGraph g, int node) {
      index[node] = nextIndex;
      lowlink[node] = nextIndex;
      nextIndex++;
      tarjanStack[tarjanTop++] = node;
      onStack[node] = true;
      dfsNode[dfsTop] = node;
      dfsEdgePos[dfsTop] = g.uniqueOutHead[node];
      dfsTop++;
    }
  }

  private static final class SearchContext {
    final L116FlowGraph graph;
    final ForensicsConfig config;
    final int[] sccId;
    final int targetSccId;
    final boolean[] inPath;
    final int[] pathNodes;
    final int[] pathEdges;
    final Map<String, WashCycleHit> canonicalHits;
    int visits;

    SearchContext(
        L116FlowGraph graph,
        ForensicsConfig config,
        int[] sccId,
        int targetSccId,
        boolean[] inPath,
        int[] pathNodes,
        int[] pathEdges,
        Map<String, WashCycleHit> canonicalHits) {
      this.graph = graph;
      this.config = config;
      this.sccId = sccId;
      this.targetSccId = targetSccId;
      this.inPath = inPath;
      this.pathNodes = pathNodes;
      this.pathEdges = pathEdges;
      this.canonicalHits = canonicalHits;
    }

    boolean limitReached(int foundBefore) {
      return visits >= MAX_VISITS_PER_SCC
          || (canonicalHits.size() - foundBefore) >= config.maxCyclesPerScc();
    }
  }

  private static final class NeighborCandidates {
    final int[] edgeIdx = new int[MAX_EDGES_PER_NEIGHBOR];
    final double[] retention = new double[MAX_EDGES_PER_NEIGHBOR];
    int count;
    boolean hasInside;
    long bestLowAmt = Long.MIN_VALUE;
    long bestHighAmt = Long.MAX_VALUE;

    void offer(int edge, long amt, long minAmt, long maxAmt) {
      if (isDominated(amt, minAmt, maxAmt)) {
        return;
      }
      double nextRet = (double) Math.min(minAmt, amt) / (double) Math.max(maxAmt, amt);
      if (count == MAX_EDGES_PER_NEIGHBOR && nextRet <= retention[MAX_EDGES_PER_NEIGHBOR - 1]) {
        return;
      }
      int pos = Math.min(count, MAX_EDGES_PER_NEIGHBOR - 1);
      while (pos > 0 && nextRet > retention[pos - 1]) {
        pos--;
      }
      for (int i = Math.min(count, MAX_EDGES_PER_NEIGHBOR - 1); i > pos; i--) {
        edgeIdx[i] = edgeIdx[i - 1];
        retention[i] = retention[i - 1];
      }
      edgeIdx[pos] = edge;
      retention[pos] = nextRet;
      if (count < MAX_EDGES_PER_NEIGHBOR) {
        count++;
      }
    }

    private boolean isDominated(long amt, long minAmt, long maxAmt) {
      if (hasInside) {
        return true;
      }
      if (amt >= minAmt && amt <= maxAmt) {
        hasInside = true;
        return false;
      }
      if (amt < minAmt) {
        if (amt <= bestLowAmt) {
          return true;
        }
        bestLowAmt = amt;
        return false;
      }
      if (amt >= bestHighAmt) {
        return true;
      }
      bestHighAmt = amt;
      return false;
    }
  }
}
