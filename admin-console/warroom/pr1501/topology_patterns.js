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

function collectBoundedCycleEdges(sccs, adj, maxCycleLen, edgeMask, nodeMask) {
  const cycleNodeSet = new Set();
  const cycleEdgeSet = new Set();

  for (const comp of sccs) {
    const memberSet = new Set(comp);
    for (const start of comp) {
      const visited = new Set([start]);
      const pathEdges = [];
      const dfs = (u, depth) => {
        if (depth > maxCycleLen) {
          return;
        }
        for (const step of adj[u]) {
          if (!memberSet.has(step.to)) {
            continue;
          }
          if (step.to === start && depth >= 3) {
            for (const idx of pathEdges) {
              cycleEdgeSet.add(idx);
              edgeMask[idx] |= EDGE_CYCLE;
            }
            cycleEdgeSet.add(step.edgeIdx);
            edgeMask[step.edgeIdx] |= EDGE_CYCLE;
            for (const n of visited) {
              cycleNodeSet.add(n);
              nodeMask[n] |= EDGE_CYCLE;
            }
            continue;
          }
          if (step.to > start && !visited.has(step.to) && depth < maxCycleLen) {
            visited.add(step.to);
            pathEdges.push(step.edgeIdx);
            dfs(step.to, depth + 1);
            pathEdges.pop();
            visited.delete(step.to);
          }
        }
      };
      dfs(start, 1);
    }
  }
  return { cycleNodeSet, cycleEdgeSet };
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
  const maxCycleLen = options.maxCycleLen ?? 6;
  const auctionMinRatio = options.auctionMinRatio ?? 5.0;

  state.edgeMask.fill(0);
  state.nodeMask.fill(0);

  // 1. Star aggregation detection
  const starHubIndices = new Set();
  for (let i = 0; i < state.nodeCount; i += 1) {
    if (state.inDegree[i] >= starMinInDegree && state.inAmount[i] >= starMinAmount) {
      starHubIndices.add(i);
      state.nodeMask[i] |= EDGE_STAR;
    }
  }
  const starEdgeIds = [];
  for (let e = 0; e < state.edgeCount; e += 1) {
    const dst = state.edgeDst[e];
    if (starHubIndices.has(dst)) {
      state.edgeMask[e] |= EDGE_STAR;
      state.nodeMask[state.edgeSrc[e]] |= EDGE_STAR;
      starEdgeIds.push(state.edges[e].edgeId);
    }
  }

  // 2. Laundering cycle detection (Tarjan SCC + bounded cycle length 3..6)
  const adj = buildAdjacency(state.nodeCount, state.edgeSrc, state.edgeDst);
  const sccs = findStronglyConnectedComponents(state.nodeCount, adj);
  const { cycleNodeSet, cycleEdgeSet } = collectBoundedCycleEdges(
    sccs,
    adj,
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
