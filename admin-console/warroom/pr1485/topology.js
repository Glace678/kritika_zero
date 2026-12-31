// 【职责】提供第三视口黑金资金拓扑画布挂载接口，支持污点过滤、边类型开关、缩放与节点联动。
// 【上下游】被 warroom.js 挂载到拓扑容器，点击节点通过回调反向联动告警流过滤与证据链高亮。
// 【线程/不变量】纯 HTML5 Canvas 渲染，零外链与零 HTML 字符串拼接；destroy() 释放全部监听。
// 【修改验证入口】运行 node admin-console/warroom/test_warroom.mjs 及本地 HTTP 页面点击拓扑节点验证。

import { createEl, on, setText } from './l121_dom_safe.js';

const EDGE_COLORS = {
  STAR_AGGREGATION: '#f43f5e',
  CYCLE_LAUNDERING: '#fb923c',
  INFLATED_AUCTION: '#38bdf8',
};

const ROLE_COLORS = {
  HUB: '#f43f5e',
  BOT: '#fb923c',
  MULE: '#facc15',
  BUYER: '#38bdf8',
  NORMAL: '#22c55e',
};

function computeNodePositions(nodes) {
  const positions = new Map();
  const hubNodes = nodes.filter(n => n.role === 'HUB');
  const outerNodes = nodes.filter(n => n.role !== 'HUB');

  hubNodes.forEach((node, idx) => {
    const angle = (idx / Math.max(1, hubNodes.length)) * Math.PI * 2;
    const radius = hubNodes.length > 1 ? 0.08 : 0;
    positions.set(node.id, { x: 0.5 + Math.cos(angle) * radius, y: 0.5 + Math.sin(angle) * radius });
  });

  outerNodes.forEach((node, idx) => {
    const angle = (idx / Math.max(1, outerNodes.length)) * Math.PI * 2 - Math.PI / 2;
    const ring = node.role === 'MULE' ? 0.25 : 0.39;
    positions.set(node.id, { x: 0.5 + Math.cos(angle) * ring, y: 0.5 + Math.sin(angle) * ring });
  });
  return positions;
}

function toScreen(state, normPos, width, height) {
  return {
    x: (normPos.x - 0.5) * width * state.zoom + width / 2 + state.offsetX,
    y: (normPos.y - 0.5) * height * state.zoom + height / 2 + state.offsetY,
  };
}

function getVisibleNodes(state) {
  const q = state.filter.query.trim().toLowerCase();
  return state.graph.nodes.filter(node => {
    if (Number(node.taint || 0) < state.filter.minTaint) {
      return false;
    }
    if (!q) {
      return true;
    }
    return String(node.id).toLowerCase().includes(q)
      || String(node.label || '').toLowerCase().includes(q);
  });
}

function drawArrow(ctx, x1, y1, x2, y2, color) {
  const dx = x2 - x1;
  const dy = y2 - y1;
  const dist = Math.hypot(dx, dy);
  if (dist < 1) {
    return;
  }
  const ux = dx / dist;
  const uy = dy / dist;
  const endX = x2 - ux * 16;
  const endY = y2 - uy * 16;

  ctx.strokeStyle = color;
  ctx.lineWidth = 1.6;
  ctx.beginPath();
  ctx.moveTo(x1 + ux * 14, y1 + uy * 14);
  ctx.lineTo(endX, endY);
  ctx.stroke();

  const head = 7;
  ctx.fillStyle = color;
  ctx.beginPath();
  ctx.moveTo(endX, endY);
  ctx.lineTo(endX - ux * head - uy * 4, endY - uy * head + ux * 4);
  ctx.lineTo(endX - ux * head + uy * 4, endY - uy * head - ux * 4);
  ctx.closePath();
  ctx.fill();
}

function drawNodes(ctx, state, visibleNodes, width, height) {
  for (const node of visibleNodes) {
    const p = state.positions.get(node.id);
    if (!p) {
      continue;
    }
    const pos = toScreen(state, p, width, height);
    const radius = node.role === 'HUB' ? 14 : 10;
    const isSelected = state.selectedId === node.id;

    ctx.beginPath();
    ctx.arc(pos.x, pos.y, radius, 0, Math.PI * 2);
    ctx.fillStyle = ROLE_COLORS[node.role] || '#38bdf8';
    ctx.fill();
    ctx.lineWidth = isSelected ? 3 : 1.5;
    ctx.strokeStyle = isSelected ? '#ffffff' : '#0b1220';
    ctx.stroke();

    ctx.fillStyle = '#e6eefb';
    ctx.font = '11px ui-monospace, monospace';
    ctx.textAlign = 'center';
    ctx.fillText(node.id, pos.x, pos.y + radius + 13);
  }
}

function renderTopologyCanvas(container, canvas, statusEl, state) {
  const rect = container.getBoundingClientRect ? container.getBoundingClientRect() : { width: 640, height: 320 };
  const width = Math.max(240, Math.floor(rect.width || 640));
  const height = Math.max(180, Math.floor(rect.height || 320));
  const dpr = Math.min(2, globalThis.devicePixelRatio || 1);
  canvas.width = Math.floor(width * dpr);
  canvas.height = Math.floor(height * dpr);

  const ctx = canvas.getContext ? canvas.getContext('2d') : null;
  if (!ctx) {
    return;
  }
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, width, height);

  const visibleNodes = getVisibleNodes(state);
  const visibleSet = new Set(visibleNodes.map(n => n.id));
  const visibleEdges = state.graph.edges.filter(edge => (
    visibleSet.has(edge.source)
    && visibleSet.has(edge.target)
    && state.filter.edgeTypes[edge.type] !== false
  ));

  for (const edge of visibleEdges) {
    const p1 = state.positions.get(edge.source);
    const p2 = state.positions.get(edge.target);
    if (!p1 || !p2) {
      continue;
    }
    const s1 = toScreen(state, p1, width, height);
    const s2 = toScreen(state, p2, width, height);
    drawArrow(ctx, s1.x, s1.y, s2.x, s2.y, EDGE_COLORS[edge.type] || '#64748b');
  }

  drawNodes(ctx, state, visibleNodes, width, height);
  setText(
    statusEl,
    `节点 ${visibleNodes.length}/${state.graph.nodes.length} · 边 ${visibleEdges.length} · 缩放 ${Math.round(state.zoom * 100)}%`
  );
}

function hitTestNode(canvas, state, clientX, clientY) {
  const rect = canvas.getBoundingClientRect();
  const x = clientX - rect.left;
  const y = clientY - rect.top;
  const width = Math.max(240, Math.floor(rect.width || 640));
  const height = Math.max(180, Math.floor(rect.height || 320));
  for (const node of getVisibleNodes(state)) {
    const p = state.positions.get(node.id);
    if (!p) {
      continue;
    }
    const pos = toScreen(state, p, width, height);
    if (Math.hypot(x - pos.x, y - pos.y) <= 16) {
      return node;
    }
  }
  return null;
}

export function mountTopology(container, callbacks = {}) {
  const canvas = createEl('canvas', 'topo-canvas');
  const statusEl = createEl('div', 'topo-status', '等待拓扑图数据…');
  container.appendChild(canvas);
  container.appendChild(statusEl);

  const state = {
    graph: { nodes: [], edges: [] },
    positions: new Map(),
    filter: {
      query: '',
      minTaint: 0,
      edgeTypes: { STAR_AGGREGATION: true, CYCLE_LAUNDERING: true, INFLATED_AUCTION: true },
    },
    selectedId: null,
    zoom: 1,
    offsetX: 0,
    offsetY: 0,
  };

  const draw = () => renderTopologyCanvas(container, canvas, statusEl, state);
  const offClick = on(canvas, 'click', ev => {
    const hit = hitTestNode(canvas, state, ev.clientX, ev.clientY);
    state.selectedId = hit ? hit.id : null;
    draw();
    if (typeof callbacks.onSelectNode === 'function') {
      callbacks.onSelectNode(hit);
    }
  });
  const offWheel = on(canvas, 'wheel', ev => {
    ev.preventDefault();
    state.zoom = Math.max(0.6, Math.min(2.2, state.zoom * (ev.deltaY < 0 ? 1.1 : 0.9)));
    draw();
  }, { passive: false });
  const offResize = on(globalThis, 'resize', draw);

  return {
    updateGraph(graphData) {
      const safe = graphData && Array.isArray(graphData.nodes) ? graphData : { nodes: [], edges: [] };
      state.graph = safe;
      state.positions = computeNodePositions(safe.nodes);
      draw();
    },
    setFilter(partialFilter) {
      if (!partialFilter) {
        return;
      }
      if (partialFilter.query !== undefined) {
        state.filter.query = String(partialFilter.query);
      }
      if (partialFilter.minTaint !== undefined) {
        state.filter.minTaint = Number(partialFilter.minTaint);
      }
      if (partialFilter.edgeTypes) {
        state.filter.edgeTypes = { ...state.filter.edgeTypes, ...partialFilter.edgeTypes };
      }
      draw();
    },
    resetView() {
      state.zoom = 1;
      state.offsetX = 0;
      state.offsetY = 0;
      state.selectedId = null;
      draw();
    },
    destroy() {
      offClick();
      offWheel();
      offResize();
      if (canvas.parentNode === container) {
        container.removeChild(canvas);
      }
      if (statusEl.parentNode === container) {
        container.removeChild(statusEl);
      }
    },
  };
}
