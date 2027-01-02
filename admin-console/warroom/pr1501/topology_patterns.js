// 【模块职责】识别黑金资金拓扑中的星型归集、闭环洗金（Tarjan SCC + 有界环）与溢价拍卖边。
// 【上游入口与下游输出】接收 topology_layout 构建的图状态与市场审计事件，写入边/节点模式位掩码与识别汇总。
// 【线程模型与不变量】纯确定性同步算法，采用迭代式 Tarjan 避免深图栈溢出，零外部依赖。
// 【安全修改指南】调整模式阈值后运行 node admin-console/warroom/test_warroom.mjs 验证 100% 召回与精度。

export const EDGE_NORMAL = 0;
export const EDGE_STAR = 1;
export const EDGE_CYCLE = 2;
export const EDGE_AUCTION = 4;

function buildAdjacency(nodeCount, edgeSrc, edgeDst) {
  const adj = Array.from({ length: nodeCount }, () => []);
  for (let e = 0; e < edgeSrc.length; e += 1) {
    adj[edgeSrc[e]].push({ to: edgeDst[e], edgeIdx: e });
  }
  return adj;
}

function findStronglyConnectedComponents(nodeCount, adj) {
  const index = new Int32Array(nodeCount).fill(-1);
  const lowlink = new Int32Array(nodeCount);
  const onStack = new Uint8Array(nodeCount);
  const stack = [];
  const sccs = [];
  let currentIndex = 0;

  for (let start = 0; start < nodeCount; start += 1) {
    if (index[start] !== -1) {
      continue;
    }
    const callStack = [{ v: start, edgePos: 0 }];
    index[start] = currentIndex;
    lowlink[start] = currentIndex;
    currentIndex += 1;
    stack.push(start);
    onStack[start] = 1;

    while (callStack.length > 0) {
      const frame = callStack[callStack.length - 1];
      const neighbors = adj[frame.v];
      if (frame.edgePos < neighbors.length) {
        const w = neighbors[frame.edgePos].to;
        frame.edgePos += 1;
        if (index[w] === -1) {
          index[w] = currentIndex;
          lowlink[w] = currentIndex;
          currentIndex += 1;
          stack.push(w);
          onStack[w] = 1;
          callStack.push({ v: w, edgePos: 0 });
        } else if (onStack[w] === 1) {
          lowlink[frame.v] = Math.min(lowlink[frame.v], index[w]);
        }
        continue;
      }

      callStack.pop();
      if (callStack.length > 0) {
        const parent = callStack[callStack.length - 1].v;
        lowlink[parent] = Math.min(lowlink[parent], lowlink[frame.v]);
      }
      if (lowlink[frame.v] === index[frame.v]) {
        const comp = [];
        while (stack.length > 0) {
          const member = stack.pop();
          onStack[member] = 0;
          comp.push(member);
          if (member === frame.v) {
            break;
          }
        }
        if (comp.length >= 2) {
          sccs.push(comp);
        }
      }
    }
  }
  return sccs;
}

function buildSccSimpleGraph(comp, adj, localIndex) {
  const k = comp.length;
  for (let i = 0; i < k; i += 1) {
    localIndex[comp[i]] = i;
  }

  const outAdj = Array.from({ length: k }, () => []);
  const inAdj = Array.from({ length: k }, () => []);

  for (let uLocal = 0; uLocal < k; uLocal += 1) {
    const pairMap = new Map();
    const neighbors = adj[comp[uLocal]];
    for (let i = 0; i < neighbors.length; i += 1) {
      const step = neighbors[i];
      const vLocal = localIndex[step.to];
      if (vLocal === -1 || vLocal === uLocal) {
        continue;
      }
      let entry = pairMap.get(vLocal);
      if (entry === undefined) {
        entry = { from: uLocal, edgeIndices: [step.edgeIdx] };
        pairMap.set(vLocal, entry);
        outAdj[uLocal].push(vLocal);
        inAdj[vLocal].push(entry);
      } else {
        entry.edgeIndices.push(step.edgeIdx);
      }
    }
  }

  for (let i = 0; i < k; i += 1) {
    localIndex[comp[i]] = -1;
  }
  return { outAdj, inAdj };
}

function runBoundedBfs(outAdj, start, maxDepth, dist, queue, skipTarget) {
  let head = 0;
  let tail = 0;
  dist[start] = 0;
  queue[tail] = start;
  tail += 1;

  while (head < tail) {
    const cur = queue[head];
    head += 1;
    const nextDist = dist[cur] + 1;
    if (nextDist > maxDepth) {
      continue;
    }
    const neighbors = outAdj[cur];
    for (let i = 0; i < neighbors.length; i += 1) {
      const nxt = neighbors[i];
      if (dist[nxt] !== -1 || (cur === start && nxt === skipTarget)) {
        continue;
      }
      dist[nxt] = nextDist;
      queue[tail] = nxt;
      tail += 1;
    }
  }
  return tail;
}

function resetBfsDistances(dist, queue, count) {
  for (let i = 0; i < count; i += 1) {
    dist[queue[i]] = -1;
  }
}

function markCycleEdgeGroup(uNode, vNode, edgeIndices, edgeMask, nodeMask, cycleNodeSet, cycleEdgeSet) {
  cycleNodeSet.add(uNode);
  cycleNodeSet.add(vNode);
  nodeMask[uNode] |= EDGE_CYCLE;
  nodeMask[vNode] |= EDGE_CYCLE;
  for (let i = 0; i < edgeIndices.length; i += 1) {
    const idx = edgeIndices[i];
    cycleEdgeSet.add(idx);
    edgeMask[idx] |= EDGE_CYCLE;
  }
}

function collectSccCycleEdges(comp, adj, localIndex, minDepth, maxDepth, edgeMask, nodeMask, cycleNodeSet, cycleEdgeSet) {
  const k = comp.length;
  const { outAdj, inAdj } = buildSccSimpleGraph(comp, adj, localIndex);
  const dist = new Int32Array(k).fill(-1);
  const queue = new Int32Array(k);
  const altDist = minDepth > 1 ? new Int32Array(k).fill(-1) : null;
  const altQueue = minDepth > 1 ? new Int32Array(k) : null;

  for (let v = 0; v < k; v += 1) {
    const incoming = inAdj[v];
    if (incoming.length === 0) {
      continue;
    }
    const visitedCount = runBoundedBfs(outAdj, v, maxDepth, dist, queue, -1);
    for (let j = 0; j < incoming.length; j += 1) {
      const { from: u, edgeIndices } = incoming[j];
      let d = dist[u];
      if (d !== -1 && d < minDepth) {
        const altCount = runBoundedBfs(outAdj, v, maxDepth, altDist, altQueue, u);
        d = altDist[u];
        resetBfsDistances(altDist, altQueue, altCount);
      }
      if (d >= minDepth && d <= maxDepth) {
        markCycleEdgeGroup(comp[u], comp[v], edgeIndices, edgeMask, nodeMask, cycleNodeSet, cycleEdgeSet);
      }
    }
    resetBfsDistances(dist, queue, visitedCount);
  }
}

function collectBoundedCycleEdges(sccs, adj, nodeCount, minCycleLen, maxCycleLen, edgeMask, nodeMask) {
  const cycleNodeSet = new Set();
  const cycleEdgeSet = new Set();
  const minLen = Math.max(2, Math.trunc(minCycleLen));
  const maxLen = Math.trunc(maxCycleLen);
  if (maxLen < minLen || sccs.length === 0) {
    return { cycleNodeSet, cycleEdgeSet };
  }

  const localIndex = new Int32Array(nodeCount).fill(-1);
  const minDepth = minLen - 1;
  const maxDepth = maxLen - 1;
  for (let i = 0; i < sccs.length; i += 1) {
    collectSccCycleEdges(
      sccs[i],
      adj,
      localIndex,
      minDepth,
      maxDepth,
      edgeMask,
      nodeMask,
      cycleNodeSet,
      cycleEdgeSet
    );
  }
  return { cycleNodeSet, cycleEdgeSet };
}

function detectStarHubs(state, starMinInDegree, starMinAmount) {
  const inSourceSets = Array.from({ length: state.nodeCount }, () => null);
  for (let e = 0; e < state.edgeCount; e += 1) {
    const src = state.edgeSrc[e];
    const dst = state.edgeDst[e];
    if (src === dst) {
      continue;
    }
    let sources = inSourceSets[dst];
    if (sources === null) {
      sources = new Set();
      inSourceSets[dst] = sources;
    }
    sources.add(src);
  }

  const starHubIndices = new Set();
  for (let i = 0; i < state.nodeCount; i += 1) {
    const distinctCount = inSourceSets[i] === null ? 0 : inSourceSets[i].size;
    if (distinctCount >= starMinInDegree && state.inAmount[i] >= starMinAmount) {
      starHubIndices.add(i);
      state.nodeMask[i] |= EDGE_STAR;
    }
  }

  const starEdgeIds = [];
  for (let e = 0; e < state.edgeCount; e += 1) {
    const src = state.edgeSrc[e];
    const dst = state.edgeDst[e];
    if (src !== dst && starHubIndices.has(dst)) {
      state.edgeMask[e] |= EDGE_STAR;
      state.nodeMask[src] |= EDGE_STAR;
      starEdgeIds.push(state.edges[e].edgeId);
    }
  }
  return { starHubIndices, starEdgeIds };
}

function indexAbnormalAuditEvents(auditEvents, minRatio) {
  const byRef = new Set();
  const byTriple = new Set();
  for (const evt of auditEvents || []) {
    const isAbnormal = evt.eventType === "ABNORMAL_PRICE" || Number(evt.deviationRatio) >= minRatio;
    if (!isAbnormal) {
      continue;
    }
    const ch = String(evt.channel || "").toUpperCase();
    if (evt.refId > 0) {
      byRef.add(`${ch}#${evt.refId}`);
    }
    if (evt.sellerId && evt.buyerId && evt.itemId) {
      byTriple.add(`${evt.buyerId}->${evt.sellerId}:${evt.itemId}`);
    }
  }
  return { byRef, byTriple };
}

export function detectBlackGoldPatterns(state, marketAuditEvents = [], options = {}) {
  const starMinInDegree = options.starMinInDegree ?? 15;
  const starMinAmount = options.starMinAmount ?? 1000000;
  const minCycleLen = options.minCycleLen ?? 2;
  const maxCycleLen = options.maxCycleLen ?? 6;
  const auctionMinRatio = options.auctionMinRatio ?? 5.0;

  state.edgeMask.fill(0);
  state.nodeMask.fill(0);

  // 1. Star aggregation detection (distinct source accounts, excluding self-loops)
  const { starHubIndices, starEdgeIds } = detectStarHubs(state, starMinInDegree, starMinAmount);

  // 2. Laundering cycle detection (Tarjan SCC + simple-graph bounded BFS)
  const adj = buildAdjacency(state.nodeCount, state.edgeSrc, state.edgeDst);
  const sccs = findStronglyConnectedComponents(state.nodeCount, adj);
  const { cycleNodeSet, cycleEdgeSet } = collectBoundedCycleEdges(
    sccs,
    adj,
    state.nodeCount,
    minCycleLen,
    maxCycleLen,
    state.edgeMask,
    state.nodeMask
  );

  // 3. Overpriced auction edge detection
  const auditIdx = indexAbnormalAuditEvents(marketAuditEvents, auctionMinRatio);
  const auctionEdgeIds = [];
  for (let e = 0; e < state.edgeCount; e += 1) {
    const meta = state.edges[e];
    const ch = String(meta.channel || "").toUpperCase();
    const refKey = `${ch}#${meta.refId}`;
    const tripleKey = `${meta.src}->${meta.dst}:${meta.itemId}`;
    const ratioHit = Number(meta.deviationRatio) >= auctionMinRatio;
    const matched = meta.abnormalPrice || ratioHit || auditIdx.byRef.has(refKey) || auditIdx.byTriple.has(tripleKey);
    if (ch === "AUCTION" && matched) {
      state.edgeMask[e] |= EDGE_AUCTION;
      state.nodeMask[state.edgeSrc[e]] |= EDGE_AUCTION;
      state.nodeMask[state.edgeDst[e]] |= EDGE_AUCTION;
      auctionEdgeIds.push(meta.edgeId);
    }
  }

  // Elevate node taint for pattern-flagged accounts
  for (let i = 0; i < state.nodeCount; i += 1) {
    if (starHubIndices.has(i)) {
      state.taint[i] = Math.max(state.taint[i], 0.95);
    } else if ((state.nodeMask[i] & EDGE_AUCTION) !== 0) {
      state.taint[i] = Math.max(state.taint[i], 0.88);
    } else if ((state.nodeMask[i] & EDGE_CYCLE) !== 0) {
      state.taint[i] = Math.max(state.taint[i], 0.85);
    }
  }

  return {
    starHubIds: [...starHubIndices].map((idx) => state.nodeIds[idx]),
    starEdgeIds,
    cycleNodeIds: [...cycleNodeSet].map((idx) => state.nodeIds[idx]),
    cycleEdgeIds: [...cycleEdgeSet].map((idx) => state.edges[idx].edgeId),
    auctionEdgeIds,
  };
}
