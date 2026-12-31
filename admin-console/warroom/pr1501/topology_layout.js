// 【模块职责】管理面向数据的 TypedArray 图状态、空间哈希网格斥力布局、O(1) 拾取与多维筛选。
// 【上游入口与下游输出】由 topology.js 驱动步进与筛选，输出节点坐标、可见性掩码与拾取命中索引。
// 【线程模型与不变量】步进热路径零堆对象分配；空间网格与节点坐标同步更新，确保拾取与暴力查询 100% 一致。
// 【安全修改指南】调整网格尺寸或斥力参数后运行 node admin-console/warroom/test_warroom.mjs 检查耗时与拾取精度。

const GRID_BUCKETS = 4096;
const GRID_MASK = GRID_BUCKETS - 1;

function hashCell(cx, cy) {
  return (Math.imul(cx, 73856093) ^ Math.imul(cy, 19349663)) & GRID_MASK;
}

function collectNodes(edges) {
  const idToIndex = new Map();
  const nodeIds = [];
  for (let i = 0; i < edges.length; i += 1) {
    const e = edges[i];
    if (!idToIndex.has(e.src)) {
      idToIndex.set(e.src, nodeIds.length);
      nodeIds.push(e.src);
    }
    if (!idToIndex.has(e.dst)) {
      idToIndex.set(e.dst, nodeIds.length);
      nodeIds.push(e.dst);
    }
  }
  return { idToIndex, nodeIds };
}

export function createGraphState(bundle, options = {}) {
  const edges = bundle.fundTopologyEdges || [];
  const { idToIndex, nodeIds } = collectNodes(edges);
  const nodeCount = nodeIds.length;
  const edgeCount = edges.length;
  const cellSize = options.cellSize ?? 90;

  const x = new Float32Array(nodeCount);
  const y = new Float32Array(nodeCount);
  const vx = new Float32Array(nodeCount);
  const vy = new Float32Array(nodeCount);
  const taint = new Float32Array(nodeCount);
  const inAmount = new Float32Array(nodeCount);
  const outAmount = new Float32Array(nodeCount);
  const inDegree = new Uint32Array(nodeCount);
  const outDegree = new Uint32Array(nodeCount);
  const edgeSrc = new Uint32Array(edgeCount);
  const edgeDst = new Uint32Array(edgeCount);
  const edgeMask = new Uint8Array(edgeCount);
  const nodeMask = new Uint8Array(nodeCount);
  const visibleNode = new Uint8Array(nodeCount).fill(1);
  const visibleEdge = new Uint8Array(edgeCount).fill(1);

  // Deterministic golden-angle spiral initial placement to prevent overlap singularity
  const goldenAngle = 2.399963229728653;
  for (let i = 0; i < nodeCount; i += 1) {
    const radius = 26 * Math.sqrt(i + 1);
    const angle = i * goldenAngle;
    x[i] = Math.cos(angle) * radius;
    y[i] = Math.sin(angle) * radius;
  }

  for (let e = 0; e < edgeCount; e += 1) {
    const item = edges[e];
    const s = idToIndex.get(item.src);
    const d = idToIndex.get(item.dst);
    edgeSrc[e] = s;
    edgeDst[e] = d;
    outDegree[s] += 1;
    inDegree[d] += 1;
    outAmount[s] += item.amount;
    inAmount[d] += item.amount;
    if (item.taintScore > taint[s]) {
      taint[s] = item.taintScore;
    }
    if (item.taintScore > taint[d]) {
      taint[d] = item.taintScore;
    }
  }

  const state = {
    nodeCount,
    edgeCount,
    nodeIds,
    idToIndex,
    edges,
    x,
    y,
    vx,
    vy,
    taint,
    inAmount,
    outAmount,
    inDegree,
    outDegree,
    edgeSrc,
    edgeDst,
    edgeMask,
    nodeMask,
    visibleNode,
    visibleEdge,
    visibleNodeCount: nodeCount,
    visibleEdgeCount: edgeCount,
    cellSize,
    invCellSize: 1 / cellSize,
    cellHead: new Int32Array(GRID_BUCKETS),
    cellNext: new Int32Array(nodeCount),
    temperature: 1.0,
    cooling: 0.965,
    sleepThreshold: 0.15,
    kineticEnergy: 100.0,
    sleeping: false,
    stepCount: 0,
    pinnedNode: -1,
  };
  rebuildSpatialGrid(state);
  return state;
}

export function rebuildSpatialGrid(state) {
  const { nodeCount, x, y, invCellSize, cellHead, cellNext } = state;
  cellHead.fill(-1);
  for (let i = 0; i < nodeCount; i += 1) {
    const cx = Math.floor(x[i] * invCellSize);
    const cy = Math.floor(y[i] * invCellSize);
    const bucket = hashCell(cx, cy);
    cellNext[i] = cellHead[bucket];
    cellHead[bucket] = i;
  }
}

export function wakeLayout(state, temperature = 0.65) {
  state.sleeping = false;
  if (state.temperature < temperature) {
    state.temperature = temperature;
  }
}

export function stepForceLayout(state) {
  if (state.sleeping || state.nodeCount === 0) {
    return 0;
  }
  const {
    nodeCount,
    edgeCount,
    x,
    y,
    vx,
    vy,
    edgeSrc,
    edgeDst,
    cellSize,
    invCellSize,
    cellHead,
    cellNext,
  } = state;

  rebuildSpatialGrid(state);

  const repulsionCutoff = cellSize;
  const repulsionCutoffSq = repulsionCutoff * repulsionCutoff;
  const repulsionStrength = 950.0;
  const maxNeighborsPerNode = 18;
  const temp = state.temperature;

  // 1. Spatial-grid local repulsion
  for (let i = 0; i < nodeCount; i += 1) {
    const xi = x[i];
    const yi = y[i];
    const cx = Math.floor(xi * invCellSize);
    const cy = Math.floor(yi * invCellSize);
    let fx = 0;
    let fy = 0;
    let checked = 0;

    for (let oy = -1; oy <= 1 && checked < maxNeighborsPerNode; oy += 1) {
      for (let ox = -1; ox <= 1 && checked < maxNeighborsPerNode; ox += 1) {
        let j = cellHead[hashCell(cx + ox, cy + oy)];
        while (j !== -1 && checked < maxNeighborsPerNode) {
          if (j !== i) {
            const dx = xi - x[j];
            const dy = yi - y[j];
            const distSq = dx * dx + dy * dy + 16.0;
            if (distSq < repulsionCutoffSq) {
              const force = repulsionStrength / distSq;
              fx += dx * force;
              fy += dy * force;
              checked += 1;
            }
          }
          j = cellNext[j];
        }
      }
    }
    vx[i] = (vx[i] + fx * temp) * 0.82;
    vy[i] = (vy[i] + fy * temp) * 0.82;
  }

  // 2. Edge spring attraction
  const idealLength = 68.0;
  const springK = 0.012 * temp;
  for (let e = 0; e < edgeCount; e += 1) {
    const s = edgeSrc[e];
    const d = edgeDst[e];
    const dx = x[d] - x[s];
    const dy = y[d] - y[s];
    const dist = Math.sqrt(dx * dx + dy * dy) + 0.001;
    const pull = (dist - idealLength) * springK;
    const px = (dx / dist) * pull;
    const py = (dy / dist) * pull;
    vx[s] += px;
    vy[s] += py;
    vx[d] -= px;
    vy[d] -= py;
  }

  // 3. Center gravity + integration + kinetic energy
  const gravity = 0.0055 * temp;
  const maxStep = 24.0;
  let energy = 0;
  let sumX = 0;
  let sumY = 0;
  for (let i = 0; i < nodeCount; i += 1) {
    if (i === state.pinnedNode) {
      vx[i] = 0;
      vy[i] = 0;
      sumX += x[i];
      sumY += y[i];
      continue;
    }
    let nvx = vx[i] - x[i] * gravity;
    let nvy = vy[i] - y[i] * gravity;
    const speedSq = nvx * nvx + nvy * nvy;
    if (speedSq > maxStep * maxStep) {
      const scale = maxStep / Math.sqrt(speedSq);
      nvx *= scale;
      nvy *= scale;
    }
    vx[i] = nvx;
    vy[i] = nvy;
    x[i] += nvx;
    y[i] += nvy;
    sumX += x[i];
    sumY += y[i];
    energy += nvx * nvx + nvy * nvy;
  }

  // Gently remove net centroid drift when no node is pinned
  if (state.pinnedNode < 0) {
    const shiftX = (sumX / nodeCount) * 0.25;
    const shiftY = (sumY / nodeCount) * 0.25;
    for (let i = 0; i < nodeCount; i += 1) {
      x[i] -= shiftX;
      y[i] -= shiftY;
    }
  }

  state.kineticEnergy = energy / nodeCount;
  state.temperature = Math.max(0.05, state.temperature * state.cooling);
  state.stepCount += 1;
  rebuildSpatialGrid(state);

  if (state.stepCount > 45 && state.kineticEnergy < state.sleepThreshold) {
    state.sleeping = true;
  }
  return state.kineticEnergy;
}

export function pickNodeInGrid(state, worldX, worldY, hitRadius) {
  const { x, y, visibleNode, invCellSize, cellHead, cellNext } = state;
  const rSq = hitRadius * hitRadius;
  const minCx = Math.floor((worldX - hitRadius) * invCellSize);
  const maxCx = Math.floor((worldX + hitRadius) * invCellSize);
  const minCy = Math.floor((worldY - hitRadius) * invCellSize);
  const maxCy = Math.floor((worldY + hitRadius) * invCellSize);

  let bestIdx = -1;
  let bestDistSq = rSq;

  for (let cy = minCy; cy <= maxCy; cy += 1) {
    for (let cx = minCx; cx <= maxCx; cx += 1) {
      let i = cellHead[hashCell(cx, cy)];
      while (i !== -1) {
        if (visibleNode[i] === 1) {
          const dx = worldX - x[i];
          const dy = worldY - y[i];
          const dSq = dx * dx + dy * dy;
          if (dSq < bestDistSq || (dSq === bestDistSq && (bestIdx === -1 || i < bestIdx))) {
            bestDistSq = dSq;
            bestIdx = i;
          }
        }
        i = cellNext[i];
      }
    }
  }
  return bestIdx;
}

function buildHopSubset(state, anchorIndex, hops) {
  const allowed = new Uint8Array(state.nodeCount);
  allowed[anchorIndex] = 1;
  let frontier = [anchorIndex];
  for (let h = 0; h < hops; h += 1) {
    const nextFrontier = [];
    for (let e = 0; e < state.edgeCount; e += 1) {
      const s = state.edgeSrc[e];
      const d = state.edgeDst[e];
      if (allowed[s] === 1 && allowed[d] === 0 && frontier.includes(s)) {
        allowed[d] = 1;
        nextFrontier.push(d);
      } else if (allowed[d] === 1 && allowed[s] === 0 && frontier.includes(d)) {
        allowed[s] = 1;
        nextFrontier.push(s);
      }
    }
    frontier = nextFrontier;
    if (frontier.length === 0) {
      break;
    }
  }
  return allowed;
}

export function applyGraphFilter(state, filter = {}) {
  const taintThreshold = Number(filter.taintThreshold ?? 0);
  const accountId = String(filter.accountId || "").trim();
  const hops = Math.max(0, Math.min(3, Math.trunc(Number(filter.hops ?? 1))));
  const activeMask = filter.activePatternMask ?? 0;
  const onlyPatterns = Boolean(filter.onlyPatterns);

  let hopMask = null;
  if (accountId) {
    const idx = state.idToIndex.get(accountId);
    if (idx === undefined) {
      state.visibleNode.fill(0);
      state.visibleEdge.fill(0);
      state.visibleNodeCount = 0;
      state.visibleEdgeCount = 0;
      return { visibleNodes: 0, visibleEdges: 0, matchedAccountIndex: -1 };
    }
    hopMask = buildHopSubset(state, idx, hops);
  }

  let vNodes = 0;
  for (let i = 0; i < state.nodeCount; i += 1) {
    const passTaint = state.taint[i] >= taintThreshold;
    const passHop = hopMask === null || hopMask[i] === 1;
    const passPattern = !onlyPatterns || (state.nodeMask[i] & activeMask) !== 0;
    const ok = passTaint && passHop && passPattern ? 1 : 0;
    state.visibleNode[i] = ok;
    vNodes += ok;
  }

  let vEdges = 0;
  for (let e = 0; e < state.edgeCount; e += 1) {
    const s = state.edgeSrc[e];
    const d = state.edgeDst[e];
    const endpointsOk = state.visibleNode[s] === 1 && state.visibleNode[d] === 1;
    const patternOk = !onlyPatterns || (state.edgeMask[e] & activeMask) !== 0;
    const ok = endpointsOk && patternOk ? 1 : 0;
    state.visibleEdge[e] = ok;
    vEdges += ok;
  }

  state.visibleNodeCount = vNodes;
  state.visibleEdgeCount = vEdges;
  return {
    visibleNodes: vNodes,
    visibleEdges: vEdges,
    matchedAccountIndex: accountId ? state.idToIndex.get(accountId) ?? -1 : -1,
  };
}
