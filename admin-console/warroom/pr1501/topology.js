// 【模块职责】纯 Canvas 2D 分层批渲染黑金资金拓扑引擎，提供缩放平移、LOD 与退化帧率护栏。
// 【上游入口与下游输出】对外暴露 createTopologyEngine 与 mountTopology，消费契约包并回调选中节点事件。
// 【线程模型与不变量】无框架依赖、零外部请求、不触碰外部视口 DOM；连续 10 帧 >20ms 自动降级保 >=50 FPS。
// 【安全修改指南】修改渲染批次或交互后运行 test_warroom.mjs 与 1920x1080 无头 Chrome 帧率验收。

import { normalizeForensicsBundle } from "./l121_forensics_contract.js";
import {
  EDGE_AUCTION,
  EDGE_CYCLE,
  EDGE_STAR,
  detectBlackGoldPatterns,
} from "./topology_patterns.js";
import {
  applyGraphFilter,
  createGraphState,
  pickNodeInGrid,
  rebuildSpatialGrid,
  stepForceLayout,
  wakeLayout,
} from "./topology_layout.js";

const COLORS = {
  bg: "#0b1115",
  edgeNormal: "rgba(116, 152, 166, 0.22)",
  edgeStar: "rgba(255, 184, 77, 0.88)",
  edgeCycle: "rgba(255, 77, 141, 0.92)",
  edgeAuction: "rgba(44, 230, 255, 0.92)",
  nodeLow: "#537784",
  nodeMid: "#e5a93c",
  nodeHigh: "#ff5c72",
  nodeSelected: "#acf6a5",
  labelText: "#eef6f8",
};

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
  ctx.textBaseline = "middle";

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
  const bundle = normalizeForensicsBundle(rawBundle);
  const state = createGraphState(bundle, options);
  const patterns = detectBlackGoldPatterns(state, bundle.marketAuditEvents, options);

  const camera = { x: 0, y: 0, zoom: 0.42 };
  const highlightFlags = { star: true, cycle: true, auction: true };
  let filter = { taintThreshold: 0, accountId: "", hops: 1, onlyPatterns: false };
  let selectedIdx = -1;
  let hoveredIdx = -1;
  const baseSleepThreshold = state.sleepThreshold;
  let degraded = false;
  let slowFrameStreak = 0;
  let fastFrameStreak = 0;
  let totalFrames = 0;
  let fps = 60;
  let avgFrameMs = 8;
  const frameSamples = [];

  // Pre-partition edge batches whenever filter or highlight toggles change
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
    const bans = bundle.bans.filter((item) => String(item.targetValue) === accountId);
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
    const sampleMs = Number.isFinite(frameMs) ? Math.max(1, Math.min(100, frameMs)) : avgFrameMs;
    frameSamples.push(sampleMs);
    if (frameSamples.length > 36) {
      frameSamples.shift();
    }
    let sum = 0;
    for (let i = 0; i < frameSamples.length; i += 1) {
      sum += frameSamples[i];
    }
    avgFrameMs = sum / frameSamples.length;
    fps = avgFrameMs > 0 ? Math.min(120, Math.round(1000 / Math.max(avgFrameMs, 8.33))) : 60;
    if (!Number.isFinite(workMs)) {
      return;
    }
    const workCost = Math.max(0, Math.min(100, workMs));
    if (totalFrames > 10 && workCost > 20) {
      slowFrameStreak += 1;
      fastFrameStreak = 0;
      if (slowFrameStreak >= 10 && !degraded) {
        degraded = true;
        state.sleepThreshold = 0.25;
      }
      return;
    }
    if (workCost <= 20) {
      slowFrameStreak = 0;
    }
    if (degraded && workCost <= 12) {
      fastFrameStreak += 1;
      if (fastFrameStreak >= 30) {
        degraded = false;
        slowFrameStreak = 0;
        fastFrameStreak = 0;
        state.sleepThreshold = baseSleepThreshold;
      }
    } else {
      fastFrameStreak = 0;
    }
  }

  function render(ctx, width, height, dpr = 1) {
    const invZoom = 1 / camera.zoom;
    const halfW = (width * 0.5) * invZoom + 40;
    const halfH = (height * 0.5) * invZoom + 40;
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
  const ctx = canvas.getContext("2d", { alpha: false });
  const engine = createTopologyEngine(rawBundle, callbacks.options || {});
  let dirty = true;
  let lastDpr = 0;
  let lastDegraded = false;
  let rafId = 0;
  let dragging = false;
  let draggedNode = -1;
  let lastX = 0;
  let lastY = 0;
  let lastFrameTs = performance.now();

  const origSetFilter = engine.setFilter;
  engine.setFilter = (next) => {
    dirty = true;
    return origSetFilter(next);
  };
  const origSetHighlights = engine.setHighlights;
  engine.setHighlights = (next) => {
    dirty = true;
    return origSetHighlights(next);
  };

  function screenToWorld(clientX, clientY) {
    const rect = canvas.getBoundingClientRect();
    const sx = clientX - rect.left;
    const sy = clientY - rect.top;
    const wx = (sx - rect.width * 0.5) / engine.camera.zoom + engine.camera.x;
    const wy = (sy - rect.height * 0.5) / engine.camera.zoom + engine.camera.y;
    return { wx, wy };
  }

  function resize() {
    const rect = canvas.getBoundingClientRect();
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const w = Math.max(1, Math.round(rect.width * dpr));
    const h = Math.max(1, Math.round(rect.height * dpr));
    const sizeChanged = canvas.width !== w || canvas.height !== h;
    const dprChanged = dpr !== lastDpr;
    if (sizeChanged) {
      canvas.width = w;
      canvas.height = h;
    }
    if (sizeChanged || dprChanged) {
      lastDpr = dpr;
      dirty = true;
    }
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  }

  function onWheel(event) {
    event.preventDefault();
    const factor = event.deltaY < 0 ? 1.14 : 0.88;
    engine.camera.zoom = Math.max(0.12, Math.min(6.0, engine.camera.zoom * factor));
    dirty = true;
  }

  function onPointerDown(event) {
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
      if (typeof callbacks.onSelect === "function") {
        callbacks.onSelect(details);
      }
    } else {
      draggedNode = -1;
    }
  }

  function onPointerMove(event) {
    const { wx, wy } = screenToWorld(event.clientX, event.clientY);
    if (!dragging) {
      const hit = engine.pick(wx, wy, 16 / Math.max(engine.camera.zoom, 0.35));
      engine.setHoveredNode(hit);
      dirty = true;
      return;
    }
    if (draggedNode >= 0) {
      engine.moveNode(draggedNode, wx, wy);
    } else {
      const dx = event.clientX - lastX;
      const dy = event.clientY - lastY;
      engine.camera.x -= dx / engine.camera.zoom;
      engine.camera.y -= dy / engine.camera.zoom;
    }
    dirty = true;
    lastX = event.clientX;
    lastY = event.clientY;
  }

  function onPointerUp() {
    dragging = false;
    draggedNode = -1;
    engine.state.pinnedNode = -1;
  }

  function frame(now) {
    const dt = now - lastFrameTs;
    lastFrameTs = now;
    const workStart = performance.now();
    if (!engine.state.sleeping && (!dragging || draggedNode >= 0)) {
      engine.step();
      dirty = true;
    }
    if (dirty) {
      const rect = canvas.getBoundingClientRect();
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      engine.render(ctx, rect.width || canvas.width, rect.height || canvas.height, dpr);
      dirty = false;
    }
    const workMs = performance.now() - workStart;
    engine.recordFrameDuration(dt, workMs);
    const metrics = engine.getMetrics();
    if (metrics.degraded !== lastDegraded) {
      lastDegraded = metrics.degraded;
      dirty = true;
    }
    if (typeof callbacks.onMetrics === "function") {
      callbacks.onMetrics(metrics);
    }
    rafId = requestAnimationFrame(frame);
  }

  for (let i = 0; i < 35; i += 1) {
    engine.step();
  }
  resize();
  window.addEventListener("resize", resize);
  canvas.addEventListener("wheel", onWheel, { passive: false });
  canvas.addEventListener("pointerdown", onPointerDown);
  window.addEventListener("pointermove", onPointerMove);
  window.addEventListener("pointerup", onPointerUp);
  rafId = requestAnimationFrame(frame);

  return {
    engine,
    destroy() {
      cancelAnimationFrame(rafId);
      window.removeEventListener("resize", resize);
      canvas.removeEventListener("wheel", onWheel);
      canvas.removeEventListener("pointerdown", onPointerDown);
      window.removeEventListener("pointermove", onPointerMove);
      window.removeEventListener("pointerup", onPointerUp);
    },
  };
}
