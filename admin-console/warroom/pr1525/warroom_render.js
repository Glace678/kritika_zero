// 【职责】负责大屏全部视口 DOM 渲染：KPI、走势图、World 截断热力仪与 VIEWER 权限降级占位卡。
// 【上下游】接收 warroom.js 传入的只读快照与历史采样，更新 index.html 中对应容器。
// 【不变量】严禁使用 innerHTML 拼接不可信文本；所有动态值通过 textContent 安全渲染。
// 【验证入口】通过无头 Chrome 访问本地只读代理并检查 LIVE/VIEWER/MOCK 截图渲染效果。

const KPI_SPECS = [
  ['online', '在线角色', '人'],
  ['connections', '活跃连接', '条'],
  ['framesPerSec', '报文速率', '帧/s'],
  ['heapMiB', 'JVM 堆内存', 'MiB'],
  ['rssMiB', '常驻内存', 'MiB'],
  ['rxPerSec', '入站流量', 'B/s'],
  ['txPerSec', '出站流量', 'B/s'],
  ['queue', '写批队列', '项'],
  ['errors', '写入错误', '次'],
];

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) {
    node.className = className;
  }
  if (text !== undefined && text !== null) {
    node.textContent = String(text);
  }
  return node;
}

export function formatRemaining(sec) {
  if (sec === null || sec === undefined) {
    return '会话倒计时：--';
  }
  const mins = Math.floor(sec / 60);
  const rem = sec % 60;
  const padded = rem < 10 ? '0' + rem : String(rem);
  return '会话剩余 ' + mins + ':' + padded;
}

export function renderKpis(container, live) {
  container.replaceChildren();
  for (const [key, label, unit] of KPI_SPECS) {
    const card = el('div', 'kpi-card');
    const val = live && live[key] !== undefined && live[key] !== null
      ? Number(live[key]).toLocaleString()
      : '—';
    card.append(
      el('div', 'kpi-label', label),
      el('div', 'kpi-value', val),
      el('div', 'kpi-unit', unit),
    );
    container.append(card);
  }
}

export function renderSparkline(canvas, samples) {
  const ctx = canvas.getContext('2d');
  const w = canvas.width;
  const h = canvas.height;
  ctx.clearRect(0, 0, w, h);
  ctx.strokeStyle = '#1f3240';
  ctx.lineWidth = 1;
  for (let y = 24; y < h; y += 36) {
    ctx.beginPath();
    ctx.moveTo(0, y);
    ctx.lineTo(w, y);
    ctx.stroke();
  }
  if (!samples || samples.length < 2) {
    return;
  }
  drawSeries(ctx, samples, 'online', '#34d399', w, h);
  drawSeries(ctx, samples, 'heapMiB', '#60a5fa', w, h);
}

function drawSeries(ctx, samples, key, color, w, h) {
  const values = samples.map((s) => Number(s[key] || 0));
  const max = Math.max(1, ...values) * 1.15;
  ctx.strokeStyle = color;
  ctx.lineWidth = 2.5;
  ctx.beginPath();
  samples.forEach((sample, idx) => {
    const x = (idx / (samples.length - 1)) * (w - 16) + 8;
    const y = h - 12 - ((Number(sample[key] || 0) / max) * (h - 24));
    if (idx === 0) {
      ctx.moveTo(x, y);
    } else {
      ctx.lineTo(x, y);
    }
  });
  ctx.stroke();
}

export function renderWorldHeatmap(
  container,
  badgeEl,
  worldRows,
  worldTruncated,
  emptyText = '暂无在线场景分布样本',
) {
  container.replaceChildren();
  badgeEl.hidden = !worldTruncated;
  if (worldTruncated) {
    badgeEl.textContent = '当前后端上限 200 人截断样本（仅展示前 200 名在线角色）';
  }
  const rows = Array.isArray(worldRows) ? worldRows : [];
  if (rows.length === 0) {
    container.append(el('div', 'empty-note', emptyText));
    return;
  }
  const buckets = new Map();
  for (const row of rows) {
    const stage = row.stage || 'village';
    const item = buckets.get(stage) || { stage, count: 0, frames: 0 };
    item.count += 1;
    item.frames += Number(row.frames || 0);
    buckets.set(stage, item);
  }
  const sorted = Array.from(buckets.values()).sort((a, b) => b.count - a.count);
  const maxCount = Math.max(1, sorted[0].count);
  for (const item of sorted.slice(0, 8)) {
    const rowEl = el('div', 'heat-row');
    const barWrap = el('div', 'heat-bar-wrap');
    const bar = el('div', 'heat-bar');
    bar.style.width = Math.max(6, Math.round((item.count / maxCount) * 100)) + '%';
    barWrap.append(bar);
    rowEl.append(
      el('span', 'heat-stage', item.stage),
      barWrap,
      el('span', 'heat-meta', item.count + ' 人 · ' + item.frames + ' 帧'),
    );
    container.append(rowEl);
  }
}

export function renderRestrictedOrTable(container, viewState, rows, columns, emptyText) {
  container.replaceChildren();
  if (viewState && viewState.status === 'FORBIDDEN') {
    const card = el('div', 'degraded-card');
    card.append(
      el('div', 'degraded-title', '权限降级占位（只读受限）'),
      el('div', 'degraded-desc', viewState.reason || '当前角色无权访问该视图，已停止重复请求以避免 403 噪音。'),
    );
    container.append(card);
    return;
  }
  const list = Array.isArray(rows) ? rows : [];
  if (list.length === 0) {
    container.append(el('div', 'empty-note', emptyText));
    return;
  }
  const table = el('table', 'data-table');
  const thead = el('thead');
  const headRow = el('tr');
  for (const [, title] of columns) {
    headRow.append(el('th', null, title));
  }
  thead.append(headRow);
  table.append(thead);
  const tbody = el('tbody');
  for (const item of list.slice(0, 12)) {
    const tr = el('tr');
    for (const [key] of columns) {
      const val = item && item[key] !== undefined && item[key] !== null ? item[key] : '—';
      tr.append(el('td', null, val));
    }
    tbody.append(tr);
  }
  table.append(tbody);
  container.append(table);
}

export function renderTelemetry(container, viewState, rows, emptyText = '暂无运行时遥测快照') {
  container.replaceChildren();
  if (viewState && viewState.status === 'FORBIDDEN') {
    const card = el('div', 'degraded-card');
    card.append(
      el('div', 'degraded-title', '运行时遥测受限（VIEWER 降级）'),
      el('div', 'degraded-desc', viewState.reason || 'VIEWER 角色不可读取 runtime telemetry，已本地降级。'),
    );
    container.append(card);
    return;
  }
  const entry = Array.isArray(rows) && rows[0] ? rows[0] : null;
  if (!entry) {
    container.append(el('div', 'empty-note', emptyText));
    return;
  }
  const grid = el('div', 'telemetry-grid');
  for (const [k, v] of Object.entries(entry)) {
    const cell = el('div', 'telemetry-item');
    cell.append(el('span', 'telemetry-key', k), el('strong', 'telemetry-val', String(v)));
    grid.append(cell);
  }
  container.append(grid);
}
