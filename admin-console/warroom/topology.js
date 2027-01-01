// 【职责】纯 Canvas 2D 分层批渲染黑金资金拓扑引擎，支持拖拽平移、光标缩放与空闲 rAF 休眠。
// 【上下游】对外暴露 createTopologyEngine 与 mountTopology，消费契约包并回调选中节点与指标。
// 【线程/不变量】每帧 beginPath <= 10 次；休眠且非脏时停止 rAF 空转；ResizeObserver 缓存尺寸。
// 【修改验证入口】运行 node --test admin-console/warroom/test_warroom.mjs 及无头 Chrome 帧率验收。

import { CONTRACT_VERSION, normalizeForensicsBundle } from './l121_forensics_contract.js';
import {
  EDGE_AUCTION,
  EDGE_CYCLE,
  EDGE_STAR,
  detectBlackGoldPatterns,
} from './topology_patterns.js';
import {
  applyGraphFilter,
  createGraphState,
  pickNodeInGrid,
  rebuildSpatialGrid,
  stepForceLayout,
  wakeLayout,
} from './topology_layout.js';

const COLORS = {
  bg: '#09101d',
  edgeNormal: 'rgba(116, 152, 166, 0.22)',
  edgeStar: 'rgba(255, 184, 77, 0.88)',
  edgeCycle: 'rgba(255, 77, 141, 0.92)',
  edgeAuction: 'rgba(44, 230, 255, 0.92)',
  nodeLow: '#537784',
  nodeMid: '#e5a93c',
  nodeHigh: '#ff5c72',
  nodeSelected: '#acf6a5',
  labelText: '#eef6f8',
};

const EMPTY_BUNDLE = Object.freeze({
  schemaVersion: CONTRACT_VERSION,
  evidenceChain: [],
  marketAuditEvents: [],
  fundTopologyEdges: [],
  bans: [],
});

function drawEdgeBatch(ctx, state, indices, strokeStyle, lineWidth, bounds, drawArrows, stride = 1) {
  if (indices.length === 0) {
    return;
  }
  const { x, y, edgeSrc, edgeDst } = state;
  ctx.beginPath();
  ctx.strokeStyle = strokeStyle;
  ctx.lineWidth = lineWidth;

  for (let k = 0; k < indices.length; k += stride) {
    const e = indices[k];
    const s = edgeSrc[e];
    const d = edgeDst[e];
    const x1 = x[s];
    const y1 = y[s];
    const x2 = x[d];
    const y2 = y[d];
    if (
      (x1 < bounds.minX && x2 < bounds.minX) ||
      (x1 > bounds.maxX && x2 > bounds.maxX) ||
      (y1 < bounds.minY && y2 < bounds.minY) ||
      (y1 > bounds.maxY && y2 > bounds.maxY)
    ) {
      continue;
    }
    ctx.moveTo(x1, y1);
    ctx.lineTo(x2, y2);
    if (drawArrows) {
      const angle = Math.atan2(y2 - y1, x2 - x1);
      const ax = x2 - Math.cos(angle) * 7;
      const ay = y2 - Math.sin(angle) * 7;
      ctx.moveTo(ax, ay);
      ctx.lineTo(ax - Math.cos(angle - 0.45) * 6, ay - Math.sin(angle - 0.45) * 6);
      ctx.moveTo(ax, ay);
      ctx.lineTo(ax - Math.cos(angle + 0.45) * 6, ay - Math.sin(angle + 0.45) * 6);
    }
  }
  ctx.stroke();
}

function drawNodesBatched(ctx, state, bounds, zoom, selectedIdx, hoveredIdx) {
  const { nodeCount, x, y, taint, visibleNode, nodeMask } = state;
  const rBase = zoom < 0.45 ? 2.4 : 3.6;
  const tiers = [[], [], []];

  for (let i = 0; i < nodeCount; i += 1) {
    if (visibleNode[i] === 0) {
      continue;
    }
    const xi = x[i];
    const yi = y[i];
    if (xi < bounds.minX || xi > bounds.maxX || yi < bounds.minY || yi > bounds.maxY) {
      continue;
    }
    if (taint[i] >= 0.8 || nodeMask[i] !== 0) {
      tiers[2].push(i);
    } else if (taint[i] >= 0.45) {
      tiers[1].push(i);
    } else {
      tiers[0].push(i);
    }
  }

  const tierColors = [COLORS.nodeLow, COLORS.nodeMid, COLORS.nodeHigh];
  const tierRadii = [rBase, rBase * 1.25, rBase * 1.55];
  for (let t = 0; t < 3; t += 1) {
    const list = tiers[t];
    if (list.length === 0) {
      continue;
    }
    const r = tierRadii[t];
    const useRect = (t === 0 && zoom < 1.8) || zoom < 0.85;
    ctx.beginPath();
    ctx.fillStyle = tierColors[t];
    for (let k = 0; k < list.length; k += 1) {
      const idx = list[k];
      if (useRect) {
        ctx.rect(x[idx] - r, y[idx] - r, r * 2, r * 2);
      } else {
        ctx.moveTo(x[idx] + r, y[idx]);
        ctx.arc(x[idx], y[idx], r, 0, Math.PI * 2);
      }
    }
    ctx.fill();
  }

  for (const special of [hoveredIdx, selectedIdx]) {
    if (special < 0 || visibleNode[special] === 0) {
      continue;
    }
    ctx.beginPath();
    ctx.strokeStyle = COLORS.nodeSelected;
    ctx.lineWidth = 2.2 / Math.max(zoom, 0.4);
    ctx.arc(x[special], y[special], rBase * 2.4, 0, Math.PI * 2);
    ctx.stroke();
  }
}

function drawLodLabels(ctx, state, bounds, zoom, selectedIdx, hoveredIdx) {
  const showAll = zoom >= 1.45;
  ctx.font = `${Math.max(10, Math.min(13, 12 / zoom))}px ui-monospace, monospace`;
  ctx.fillStyle = COLORS.labelText;
  ctx.textBaseline = 'middle';

  if (showAll) {
    let drawn = 0;
    for (let i = 0; i < state.nodeCount && drawn < 120; i += 1) {
      if (state.visibleNode[i] === 0) {
        continue;
      }
      const xi = state.x[i];
      const yi = state.y[i];
      if (xi < bounds.minX || xi > bounds.maxX || yi < bounds.minY || yi > bounds.maxY) {
        continue;
      }
      ctx.fillText(state.nodeIds[i], xi + 7, yi);
      drawn += 1;
    }
    return;
  }

  for (const idx of [hoveredIdx, selectedIdx]) {
    if (idx >= 0 && state.visibleNode[idx] === 1) {
      ctx.fillText(`ACC:${state.nodeIds[idx]}`, state.x[idx] + 9, state.y[idx]);
    }
  }
}

export function createTopologyEngine(rawBundle, options = {}) {
  const bundle = normalizeForensicsBundle(rawBundle || EMPTY_BUNDLE);
  const state = createGraphState(bundle, options);
  const patterns = detectBlackGoldPatterns(state, bundle.marketAuditEvents, options);

  const camera = { x: 0, y: 0, zoom: 0.42 };
  const highlightFlags = { star: true, cycle: true, auction: true };
  let filter = { taintThreshold: 0, accountId: '', hops: 1, onlyPatterns: false };
  let selectedIdx = -1;
  let hoveredIdx = -1;
  let degraded = false;
  let slowFrameStreak = 0;
  let totalFrames = 0;
  let fps = 60;
  let avgFrameMs = 8;
  const frameSamples = [];
  const batches = { normal: [], star: [], cycle: [], auction: [] };

  function rebuildBatches() {
    batches.normal.length = 0;
    batches.star.length = 0;
    batches.cycle.length = 0;
    batches.auction.length = 0;
    for (let e = 0; e < state.edgeCount; e += 1) {
      if (state.visibleEdge[e] === 0) {
        continue;
      }
      const m = state.edgeMask[e];
      if (highlightFlags.auction && (m & EDGE_AUCTION) !== 0) {
        batches.auction.push(e);
      } else if (highlightFlags.cycle && (m & EDGE_CYCLE) !== 0) {
        batches.cycle.push(e);
      } else if (highlightFlags.star && (m & EDGE_STAR) !== 0) {
        batches.star.push(e);
      } else {
        batches.normal.push(e);
      }
    }
  }

  function currentActiveMask() {
    let mask = 0;
    if (highlightFlags.star) {
      mask |= EDGE_STAR;
    }
    if (highlightFlags.cycle) {
      mask |= EDGE_CYCLE;
    }
    if (highlightFlags.auction) {
      mask |= EDGE_AUCTION;
    }
    return mask;
  }

  function setFilter(nextFilter) {
    filter = { ...filter, ...nextFilter, activePatternMask: currentActiveMask() };
    const result = applyGraphFilter(state, filter);
    rebuildBatches();
    if (result.matchedAccountIndex >= 0) {
      selectedIdx = result.matchedAccountIndex;
      camera.x = state.x[selectedIdx];
      camera.y = state.y[selectedIdx];
      camera.zoom = Math.max(camera.zoom, 1.15);
    }
    wakeLayout(state, 0.35);
    return result;
  }

  function setHighlights(nextFlags) {
    Object.assign(highlightFlags, nextFlags);
    filter.activePatternMask = currentActiveMask();
    applyGraphFilter(state, filter);
    rebuildBatches();
  }

  function getNodeDetails(nodeIndex) {
    if (nodeIndex < 0 || nodeIndex >= state.nodeCount) {
      return null;
    }
    const accountId = state.nodeIds[nodeIndex];
    const evidence = bundle.evidenceChain.filter((item) => String(item.owner) === accountId);
    const bans = bundle.bans.filter((item) => String(item.target_value ?? item.targetValue) === accountId);
    const relatedEdges = [];
    for (let e = 0; e < state.edgeCount; e += 1) {
      if (state.edgeSrc[e] === nodeIndex || state.edgeDst[e] === nodeIndex) {
        relatedEdges.push({ ...state.edges[e], patternMask: state.edgeMask[e] });
      }
    }
    return {
      index: nodeIndex,
      accountId,
      taint: Number(state.taint[nodeIndex].toFixed(3)),
      inDegree: state.inDegree[nodeIndex],
      outDegree: state.outDegree[nodeIndex],
      inAmount: Math.round(state.inAmount[nodeIndex]),
      outAmount: Math.round(state.outAmount[nodeIndex]),
      patternMask: state.nodeMask[nodeIndex],
      evidence,
      bans,
      relatedEdges: relatedEdges.slice(0, 40),
    };
  }

  function recordFrameDuration(frameMs, workMs = frameMs) {
    totalFrames += 1;
    const effective = Math.max(1, Math.min(100, Math.max(frameMs, workMs)));
    frameSamples.push(effective);
    if (frameSamples.length > 36) {
      frameSamples.shift();
    }
    let sum = 0;
    for (let i = 0; i < frameSamples.length; i += 1) {
      sum += frameSamples[i];
    }
    avgFrameMs = sum / frameSamples.length;
    fps = avgFrameMs > 0 ? Math.min(120, Math.round(1000 / Math.max(avgFrameMs, 8.33))) : 60;
    if (totalFrames > 10 && effective > 20) {
      slowFrameStreak += 1;
      if (slowFrameStreak >= 10 && !degraded) {
        degraded = true;
        state.sleepThreshold = 0.25;
      }
    } else if (effective <= 20) {
      slowFrameStreak = 0;
    }
  }

  function render(ctx, width, height, dpr = 1) {
    const invZoom = 1 / camera.zoom;
    const halfW = width * 0.5 * invZoom + 40;
    const halfH = height * 0.5 * invZoom + 40;
    const bounds = {
      minX: camera.x - halfW,
      maxX: camera.x + halfW,
      minY: camera.y - halfH,
      maxY: camera.y + halfH,
    };

    ctx.save();
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.fillStyle = COLORS.bg;
    ctx.fillRect(0, 0, width, height);

    ctx.translate(width * 0.5, height * 0.5);
    ctx.scale(camera.zoom, camera.zoom);
    ctx.translate(-camera.x, -camera.y);

    const showArrows = !degraded && camera.zoom >= 1.25;
    const normalStride = degraded && batches.normal.length > 2000 ? 2 : 1;
    drawEdgeBatch(ctx, state, batches.normal, COLORS.edgeNormal, invZoom, bounds, false, normalStride);
    drawEdgeBatch(ctx, state, batches.star, COLORS.edgeStar, Math.max(1.3, 1.8 * invZoom), bounds, showArrows, 1);
    drawEdgeBatch(ctx, state, batches.cycle, COLORS.edgeCycle, Math.max(1.5, 2.0 * invZoom), bounds, showArrows, 1);
    drawEdgeBatch(ctx, state, batches.auction, COLORS.edgeAuction, Math.max(1.5, 2.1 * invZoom), bounds, showArrows, 1);

    drawNodesBatched(ctx, state, bounds, camera.zoom, selectedIdx, hoveredIdx);
    drawLodLabels(ctx, state, bounds, camera.zoom, selectedIdx, hoveredIdx);
    ctx.restore();
  }

  rebuildBatches();

  return {
    bundle,
    state,
    patterns,
    camera,
    step: () => stepForceLayout(state),
    wake: (temp) => wakeLayout(state, temp),
    pick: (worldX, worldY, hitRadius = 18) => pickNodeInGrid(state, worldX, worldY, hitRadius),
    setFilter,
    setHighlights,
    getNodeDetails,
    getHoveredNode: () => hoveredIdx,
    selectNode(idx) {
      selectedIdx = idx;
      return getNodeDetails(idx);
    },
    setHoveredNode(idx) {
      hoveredIdx = idx;
    },
    moveNode(idx, wx, wy) {
      if (idx >= 0 && idx < state.nodeCount) {
        state.x[idx] = wx;
        state.y[idx] = wy;
        rebuildSpatialGrid(state);
        wakeLayout(state, 0.45);
      }
    },
    render,
    recordFrameDuration,
    getMetrics() {
      return {
        fps,
        avgFrameMs: Number(avgFrameMs.toFixed(2)),
        degraded,
        sleeping: state.sleeping,
        totalNodes: state.nodeCount,
        totalEdges: state.edgeCount,
        visibleNodes: state.visibleNodeCount,
        visibleEdges: state.visibleEdgeCount,
        starHubs: patterns.starHubIds.length,
        cycleEdges: patterns.cycleEdgeIds.length,
        auctionEdges: patterns.auctionEdgeIds.length,
      };
    },
  };
}

export function mountTopology(canvas, rawBundle, callbacks = {}) {
  const ctx = canvas.getContext('2d', { alpha: false });
  const win = typeof window !== 'undefined' ? window : globalThis;
  const reqRaf = typeof win.requestAnimationFrame === 'function' ? win.requestAnimationFrame.bind(win) : (fn) => setTimeout(() => fn(performance.now()), 16);
  const cancelRaf = typeof win.cancelAnimationFrame === 'function' ? win.cancelAnimationFrame.bind(win) : clearTimeout;

  let engine = createTopologyEngine(rawBundle || EMPTY_BUNDLE, callbacks.options || {});
  let dirty = true;
  let rafId = 0;
  let rafRunning = false;
  let destroyed = false;
  let dragging = false;
  let draggedNode = -1;
  let lastX = 0;
  let lastY = 0;
  let lastFrameTs = performance.now();
  let cachedWidth = canvas.width || 640;
  let cachedHeight = canvas.height || 360;
  let cachedLeft = 0;
  let cachedTop = 0;
  let cachedDpr = 1;

  function ensureRunning() {
    if (destroyed || rafRunning) {
      return;
    }
    rafRunning = true;
    lastFrameTs = performance.now();
    rafId = reqRaf(frame);
  }

  function updateCachedRect() {
    const rect = typeof canvas.getBoundingClientRect === 'function'
      ? canvas.getBoundingClientRect()
      : { width: canvas.width || 640, height: canvas.height || 360, left: 0, top: 0 };
    cachedDpr = Math.min(win.devicePixelRatio || 1, 2);
    cachedWidth = Math.max(1, rect.width || canvas.width || 640);
    cachedHeight = Math.max(1, rect.height || canvas.height || 360);
    cachedLeft = rect.left || 0;
    cachedTop = rect.top || 0;
    const pixelW = Math.max(1, Math.round(cachedWidth * cachedDpr));
    const pixelH = Math.max(1, Math.round(cachedHeight * cachedDpr));
    if (canvas.width !== pixelW || canvas.height !== pixelH) {
      canvas.width = pixelW;
      canvas.height = pixelH;
    }
    if (ctx && typeof ctx.setTransform === 'function') {
      ctx.setTransform(cachedDpr, 0, 0, cachedDpr, 0, 0);
    }
    dirty = true;
    ensureRunning();
  }

  function screenToWorld(clientX, clientY) {
    const sx = clientX - cachedLeft;
    const sy = clientY - cachedTop;
    const wx = (sx - cachedWidth * 0.5) / engine.camera.zoom + engine.camera.x;
    const wy = (sy - cachedHeight * 0.5) / engine.camera.zoom + engine.camera.y;
    return { wx, wy, sx, sy };
  }

  function onWheel(event) {
    event.preventDefault();
    const before = screenToWorld(event.clientX, event.clientY);
    const factor = event.deltaY < 0 ? 1.14 : 0.88;
    const nextZoom = Math.max(0.12, Math.min(6.0, engine.camera.zoom * factor));
    engine.camera.zoom = nextZoom;
    engine.camera.x = before.wx - (before.sx - cachedWidth * 0.5) / nextZoom;
    engine.camera.y = before.wy - (before.sy - cachedHeight * 0.5) / nextZoom;
    dirty = true;
    ensureRunning();
  }

  function onPointerDown(event) {
    if (typeof canvas.getBoundingClientRect === 'function') {
      const rect = canvas.getBoundingClientRect();
      cachedLeft = rect.left || 0;
      cachedTop = rect.top || 0;
    }
    const { wx, wy } = screenToWorld(event.clientX, event.clientY);
    const hit = engine.pick(wx, wy, 18 / Math.max(engine.camera.zoom, 0.35));
    dragging = true;
    lastX = event.clientX;
    lastY = event.clientY;
    if (hit >= 0) {
      draggedNode = hit;
      engine.state.pinnedNode = hit;
      const details = engine.selectNode(hit);
      dirty = true;
      ensureRunning();
      if (typeof callbacks.onSelect === 'function') {
        callbacks.onSelect(details);
      }
    } else {
      draggedNode = -1;
    }
  }

  function onCanvasPointerMove(event) {
    if (dragging) {
      return;
    }
    const { wx, wy, sx, sy } = screenToWorld(event.clientX, event.clientY);
    if (sx < 0 || sy < 0 || sx > cachedWidth || sy > cachedHeight) {
      return;
    }
    const hit = engine.pick(wx, wy, 16 / Math.max(engine.camera.zoom, 0.35));
    if (hit !== engine.getHoveredNode()) {
      engine.setHoveredNode(hit);
      dirty = true;
      ensureRunning();
    }
  }

  function onCanvasPointerLeave() {
    if (!dragging && engine.getHoveredNode() !== -1) {
      engine.setHoveredNode(-1);
      dirty = true;
      ensureRunning();
    }
  }

  function onWindowPointerMove(event) {
    if (!dragging) {
      return;
    }
    if (draggedNode >= 0) {
      const { wx, wy } = screenToWorld(event.clientX, event.clientY);
      engine.moveNode(draggedNode, wx, wy);
    } else {
      const dx = event.clientX - lastX;
      const dy = event.clientY - lastY;
      engine.camera.x -= dx / engine.camera.zoom;
      engine.camera.y -= dy / engine.camera.zoom;
    }
    lastX = event.clientX;
    lastY = event.clientY;
    dirty = true;
    ensureRunning();
  }

  function onPointerUp() {
    dragging = false;
    draggedNode = -1;
    engine.state.pinnedNode = -1;
  }

  function frame(now) {
    if (destroyed) {
      rafRunning = false;
      return;
    }
    const dt = now - lastFrameTs;
    lastFrameTs = now;
    const workStart = performance.now();
    if (!engine.state.sleeping && (!dragging || draggedNode >= 0)) {
      engine.step();
      dirty = true;
    }
    if (dirty && ctx) {
      engine.render(ctx, cachedWidth, cachedHeight, cachedDpr);
      dirty = false;
    }
    const workMs = performance.now() - workStart;
    engine.recordFrameDuration(dt, workMs);
    if (typeof callbacks.onMetrics === 'function') {
      callbacks.onMetrics(engine.getMetrics());
    }
    if (engine.state.sleeping && !dirty) {
      rafRunning = false;
      rafId = 0;
      return;
    }
    rafId = reqRaf(frame);
  }

  function initBundle(nextBundle) {
    engine = createTopologyEngine(nextBundle || EMPTY_BUNDLE, callbacks.options || {});
    for (let i = 0; i < 35 && !engine.state.sleeping; i += 1) {
      engine.step();
    }
    dirty = true;
    ensureRunning();
    return engine;
  }

  let resizeObserver = null;
  if (typeof win.ResizeObserver === 'function') {
    resizeObserver = new win.ResizeObserver(() => updateCachedRect());
    resizeObserver.observe(canvas);
  } else if (typeof win.addEventListener === 'function') {
    win.addEventListener('resize', updateCachedRect);
  }

  if (typeof canvas.addEventListener === 'function') {
    canvas.addEventListener('wheel', onWheel, { passive: false });
    canvas.addEventListener('pointerdown', onPointerDown);
    canvas.addEventListener('pointermove', onCanvasPointerMove);
    canvas.addEventListener('pointerleave', onCanvasPointerLeave);
  }
  if (typeof win.addEventListener === 'function') {
    win.addEventListener('pointermove', onWindowPointerMove);
    win.addEventListener('pointerup', onPointerUp);
  }

  initBundle(rawBundle || EMPTY_BUNDLE);
  updateCachedRect();

  return {
    get engine() {
      return engine;
    },
    setBundle(nextBundle) {
      return initBundle(nextBundle);
    },
    clear() {
      return initBundle(EMPTY_BUNDLE);
    },
    setFilter(next) {
      const res = engine.setFilter(next);
      dirty = true;
      ensureRunning();
      return res;
    },
    setHighlights(next) {
      engine.setHighlights(next);
      dirty = true;
      ensureRunning();
    },
    resetView() {
      engine.camera.x = 0;
      engine.camera.y = 0;
      engine.camera.zoom = 0.42;
      engine.selectNode(-1);
      dirty = true;
      ensureRunning();
    },
    isRafRunning: () => rafRunning,
    destroy() {
      destroyed = true;
      rafRunning = false;
      cancelRaf(rafId);
      if (resizeObserver) {
        resizeObserver.disconnect();
      } else if (typeof win.removeEventListener === 'function') {
        win.removeEventListener('resize', updateCachedRect);
      }
      if (typeof canvas.removeEventListener === 'function') {
        canvas.removeEventListener('wheel', onWheel);
        canvas.removeEventListener('pointerdown', onPointerDown);
        canvas.removeEventListener('pointermove', onCanvasPointerMove);
        canvas.removeEventListener('pointerleave', onCanvasPointerLeave);
      }
      if (typeof win.removeEventListener === 'function') {
        win.removeEventListener('pointermove', onWindowPointerMove);
        win.removeEventListener('pointerup', onPointerUp);
      }
    },
  };
}
