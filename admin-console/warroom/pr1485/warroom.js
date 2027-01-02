// 【职责】协调四视口状态机、mock/live-readonly 双模式切换、增量渲染与 L120 证据链抽屉。
// 【上下游】挂载 topology.js，消费 mock_feed.js 或 l121_live_adapter.js，经 l121_dom_safe.js 渲染。
// 【线程/不变量】切换模式必先清理定时器或关闭 SSE；全量只读隔离，严禁任何写操作入口。
// 【修改验证入口】本地静态 HTTP 打开 /admin-console/warroom/ 并运行 node admin-console/warroom/test_warroom.mjs。

import {
  IncrementalList,
  RafBatcher,
  clearNode,
  createEl,
  on,
  setAttrs,
  setText,
} from './l121_dom_safe.js';
import {
  FAIRPLAY_LATENCY_NA_LABEL,
  LiveReadOnlyAdapter,
  verifyEvidenceChain,
} from './l121_live_adapter.js';
import { MockFeedController, parseForensicsBundle } from './mock_feed.js';
import { mountTopology } from './topology.js';

const GRADES = ['PASS', 'OBSERVE', 'CORRECT', 'QUARANTINE', 'AUTO_SUSPEND'];
const $ = id => document.getElementById(id);

function formatBytesPerSec(val) {
  const num = Number(val || 0);
  if (num >= 1048576) {
    return `${(num / 1048576).toFixed(1)} MB/s`;
  }
  if (num >= 1024) {
    return `${(num / 1024).toFixed(1)} KB/s`;
  }
  return `${num} B/s`;
}

function formatEpoch(sec) {
  if (!sec) {
    return '--:--:--';
  }
  return new Date(Number(sec) * 1000).toLocaleTimeString('zh-CN', { hour12: false });
}

export function riskLevelForCount(count, stageHighRiskCount = 0) {
  if (stageHighRiskCount >= 3 || count >= 30) {
    return 'suspend';
  }
  if (stageHighRiskCount >= 2 || count >= 22) {
    return 'quarantine';
  }
  if (stageHighRiskCount >= 1 || count >= 15) {
    return 'correct';
  }
  return count >= 8 ? 'observe' : 'pass';
}

export function buildHeatmapStages(worldRows, fairplayRows = []) {
  const grouped = new Map();
  const ownerToStage = new Map();
  for (const row of Array.isArray(worldRows) ? worldRows : []) {
    if (!row) {
      continue;
    }
    const stage = String(row.stage || '未知场景');
    const cur = grouped.get(stage) || { stage, count: 0, frames: 0, highRisk: 0 };
    cur.count += 1;
    cur.frames += Number(row.frames) || 0;
    grouped.set(stage, cur);
    if (row.id !== undefined && row.id !== null) {
      ownerToStage.set(String(row.id), stage);
    }
  }
  for (const alert of Array.isArray(fairplayRows) ? fairplayRows : []) {
    if (!alert || (alert.verdict !== 'QUARANTINE' && alert.verdict !== 'AUTO_SUSPEND')) {
      continue;
    }
    const explicitStage = alert.stage !== undefined && alert.stage !== null ? String(alert.stage).trim() : '';
    const targetStage = explicitStage || (alert.owner != null ? ownerToStage.get(String(alert.owner)) : '');
    const target = targetStage ? grouped.get(targetStage) : null;
    if (target) {
      target.highRisk += 1;
    }
  }
  return Array.from(grouped.values())
    .sort((a, b) => b.count - a.count)
    .map(item => ({ ...item, level: riskLevelForCount(item.count, item.highRisk) }));
}

function renderStatusBar(state) {
  const banner = $('status-banner');
  banner.className = 'status-banner';
  if (state.status.level === 'warn') {
    banner.className = 'status-banner is-warn';
  } else if (state.status.level === 'error') {
    banner.className = 'status-banner is-error';
  }
  setText($('status-text'), state.status.message);
  setText($('status-clock'), `刷新 ${new Date().toLocaleTimeString('zh-CN', { hour12: false })}`);

  const isLive = state.mode === 'live-readonly';
  $('mode-badge').className = isLive ? 'badge badge-live' : 'badge badge-mock';
  setText($('mode-badge'), isLive ? 'LIVE-READONLY 实盘只读' : 'MOCK 离线演示');
  setText($('btn-toggle-mode'), isLive ? '切回模拟模式' : '切换实盘只读');
  $('mock-controls').hidden = isLive;
}

function renderHeatmap(state) {
  const heatRoot = $('heatmap-grid');
  clearNode(heatRoot);
  const stages = buildHeatmapStages(state.world, state.fairplay);
  if (stages.length === 0) {
    heatRoot.appendChild(createEl('div', 'metric-note', '暂无在线场景分布数据'));
    return;
  }

  const maxCount = Math.max(1, stages[0].count);
  for (const item of stages) {
    const cell = createEl('div', 'heat-cell');
    setAttrs(cell, { 'data-level': item.level });
    const head = createEl('div', 'heat-head');
    head.appendChild(createEl('span', 'heat-name', item.stage));
    head.appendChild(createEl('span', 'heat-score', `${item.count} 人`));
    cell.appendChild(head);
    const track = createEl('div', 'heat-bar-track');
    const fill = createEl('div', 'heat-bar-fill');
    fill.style.width = `${Math.round((item.count / maxCount) * 100)}%`;
    track.appendChild(fill);
    cell.appendChild(track);
    cell.appendChild(createEl('div', 'kpi-sub', `累计帧 ${item.frames}`));
    heatRoot.appendChild(cell);
  }
}

function renderViewport1(state) {
  const live = state.live || {};
  setText($('kpi-online'), live.online !== undefined ? String(live.online) : 'N/A');
  setText($('kpi-conn'), `连接 ${live.connections !== undefined ? live.connections : 'N/A'}`);
  setText($('kpi-throughput'), `${live.framesPerSec || 0} fps`);
  setText($('kpi-net'), `RX ${formatBytesPerSec(live.rxPerSec)} / TX ${formatBytesPerSec(live.txPerSec)}`);
  setText($('kpi-mem'), `${live.heapMiB || 0} MiB`);
  setText($('kpi-rss'), `RSS ${live.rssMiB !== undefined ? live.rssMiB : 'N/A'} MiB`);
  setText($('kpi-queue'), String(live.queue || 0));
  setText($('kpi-commits'), `提交 ${live.commits || 0} · 错 ${live.errors || 0}`);
  $('world-cap-badge').hidden = !state.worldCapped;
  setText($('world-cap-badge'), '抽样上限 200 角色');
  renderHeatmap(state);
}

function filterAlerts(state) {
  return state.fairplay.filter(item => {
    if (state.filterFamily !== 'ALL' && item.family !== state.filterFamily) {
      return false;
    }
    if (state.filterGrade !== 'ALL' && item.verdict !== state.filterGrade) {
      return false;
    }
    if (state.linkedOwner && String(item.owner) !== String(state.linkedOwner)) {
      return false;
    }
    return true;
  });
}

function renderViewport2(state, alertList) {
  const filtered = filterAlerts(state);
  setText($('alert-count-badge'), `${filtered.length} / 上限 200`);
  const linkBadge = $('linked-owner-badge');
  linkBadge.hidden = !state.linkedOwner;
  if (state.linkedOwner) {
    setText(linkBadge, `拓扑联动: ${state.linkedOwner} (点击清除)`);
  }
  if (state.fairplayDenied) {
    alertList.clear();
    setText($('alert-empty-note'), '当前身份（VIEWER）无权读取 view=fairplay，已保持降级只读状态。');
    $('alert-empty-note').hidden = false;
    return;
  }
  $('alert-empty-note').hidden = filtered.length > 0;
  if (filtered.length === 0) {
    setText($('alert-empty-note'), '当前筛选条件下暂无告警记录。');
  }
  alertList.sync(filtered);
}

function renderBanLedger(bans) {
  const banRoot = $('ban-list');
  clearNode(banRoot);
  if (bans.length === 0) {
    banRoot.appendChild(createEl('div', 'metric-note', '暂无封禁账本记录或无读取权限'));
    return;
  }
  for (const ban of bans.slice(0, 12)) {
    const row = createEl('div', 'ban-row');
    row.appendChild(createEl('span', 'mono', `${ban.target_type || 'ACCOUNT'}:${ban.target_value || '-'}`));
    row.appendChild(createEl('span', '', ban.reason || '策略停权'));
    const active = Number(ban.active) === 1 || ban.active === true;
    row.appendChild(createEl('span', active ? 'badge badge-live' : 'badge', active ? '生效中' : '已解除'));
    banRoot.appendChild(row);
  }
}

function renderViewport4(state) {
  const counts = { PASS: 0, OBSERVE: 0, CORRECT: 0, QUARANTINE: 0, AUTO_SUSPEND: 0 };
  for (const item of state.fairplay) {
    if (counts[item.verdict] !== undefined) {
      counts[item.verdict] += 1;
    }
  }
  const total = Math.max(1, state.fairplay.length);
  const barRoot = $('grade-bars');
  clearNode(barRoot);
  for (const grade of GRADES) {
    const row = createEl('div', 'grade-row');
    row.appendChild(createEl('span', 'mono', grade));
    const track = createEl('div', 'grade-track');
    const fill = createEl('div', `grade-fill fill-${grade}`);
    fill.style.width = `${Math.round((counts[grade] / total) * 100)}%`;
    track.appendChild(fill);
    row.appendChild(track);
    row.appendChild(createEl('span', 'mono', String(counts[grade])));
    barRoot.appendChild(row);
  }

  const thRoot = $('threshold-list');
  clearNode(thRoot);
  for (const [k, label] of [
    ['observe', 'OBSERVE 观察'],
    ['correct', 'CORRECT 纠偏'],
    ['quarantine', 'QUARANTINE 隔离'],
    ['suspend', 'SUSPEND 停权'],
  ]) {
    const box = createEl('div', 'threshold-item');
    box.appendChild(createEl('span', '', label));
    box.appendChild(createEl('span', '', String(state.tuning[k])));
    thRoot.appendChild(box);
  }

  setText($('fairplay-latency-note'), `FairPlay 触发延迟 P50/P99：${state.telemetry.fairplayLatencyNote || FAIRPLAY_LATENCY_NA_LABEL}`);
  setText($('jvm-gc-note'), `独立 JVM 遥测（非反外挂延迟）：${state.telemetry.gcPauseLabel || 'unavailable'}`);
  renderBanLedger(state.bans);
}

async function openEvidenceDrawer(state, alertList, id) {
  const entry = state.fairplay.find(item => String(item.id) === String(id));
  if (!entry) {
    return;
  }
  state.selectedAlertId = entry.id;
  state.drawerOpen = true;
  $('drawer-backdrop').className = 'drawer-backdrop is-open';
  renderViewport2(state, alertList);

  const kv = $('drawer-kv');
  clearNode(kv);
  const fields = [
    ['证据编号', `#${entry.id}`],
    ['发生时间', formatEpoch(entry.at)],
    ['归属账号', String(entry.owner)],
    ['检测类别', `${entry.category} (${entry.family})`],
    ['观测 / 阈值', `${entry.observed ?? 'N/A'} / ${entry.allowance ?? 'N/A'}`],
    ['风险分值', `${Number(entry.score || 0).toFixed(2)} (${entry.verdict})`],
    ['数据形态', entry.sourceShape],
    ['链连续性', entry.chainContinuity],
  ];
  for (const [k, v] of fields) {
    kv.appendChild(createEl('div', 'kv-key', k));
    kv.appendChild(createEl('div', 'kv-val', v));
  }

  setText($('drawer-prev-hash'), entry.previous || '缺失（SQLite p9_fairplay_evidence 回退视图未返回 previous）');
  setText($('drawer-curr-hash'), entry.digest || 'N/A');
  setText($('drawer-verify-status'), '正在执行浏览器端 WebCrypto SHA-256 校验…');
  const result = await verifyEvidenceChain(entry, state.fairplay);
  setText($('drawer-verify-status'), `[${result.status}] ${result.label}`);
}

function createAlertList(state) {
  let listRef = null;
  listRef = new IncrementalList($('alert-list'), {
    maxItems: 200,
    getKey: item => String(item.id),
    createRow: () => {
      const btn = createEl('button', 'alert-row');
      setAttrs(btn, { type: 'button' });
      btn.appendChild(createEl('span', 'mono'));
      btn.appendChild(createEl('span', 'sev-pill'));
      btn.appendChild(createEl('span', 'mono'));
      btn.appendChild(createEl('span', 'mono'));
      btn.appendChild(createEl('span', 'mono'));
      on(btn, 'click', () => openEvidenceDrawer(state, listRef, btn.getAttribute('data-alert-id')));
      return btn;
    },
    updateRow: (node, item) => {
      setAttrs(node, { 'data-alert-id': String(item.id) });
      const selected = String(item.id) === String(state.selectedAlertId);
      const linked = state.linkedOwner && String(item.owner) === String(state.linkedOwner);
      node.className = 'alert-row' + (selected ? ' is-selected' : '') + (linked ? ' is-linked' : '');
      const cells = node.childNodes;
      setText(cells[0], formatEpoch(item.at));
      cells[1].className = `sev-pill sev-${item.verdict}`;
      setText(cells[1], item.verdict);
      setText(cells[2], `${item.category} · 账号 ${item.owner}`);
      setText(cells[3], `分 ${Number(item.score || 0).toFixed(1)}`);
      setText(cells[4], item.chainContinuity === 'PARTIAL_DB_FALLBACK' ? 'DB回退' : '链式环');
    },
  });
  return listRef;
}

function bindTopologyToolbar(ctx) {
  on($('topo-search'), 'input', ev => ctx.topo.setFilter({ query: ev.target.value }));
  on($('topo-taint'), 'input', ev => {
    const v = Number(ev.target.value);
    setText($('topo-taint-val'), v.toFixed(2));
    ctx.topo.setFilter({ minTaint: v });
  });
  on($('btn-topo-reset'), 'click', () => {
    $('topo-search').value = '';
    $('topo-taint').value = '0';
    setText($('topo-taint-val'), '0.00');
    ctx.state.linkedOwner = null;
    ctx.topo.setFilter({ query: '', minTaint: 0 });
    ctx.topo.resetView();
    ctx.batcher.request();
  });
  for (const [id, key] of [
    ['legend-star', 'STAR_AGGREGATION'],
    ['legend-cycle', 'CYCLE_LAUNDERING'],
    ['legend-auction', 'INFLATED_AUCTION'],
  ]) {
    on($(id), 'change', ev => ctx.topo.setFilter({ edgeTypes: { [key]: ev.target.checked } }));
  }
}

function bindWarroomControls(ctx) {
  on($('btn-toggle-mode'), 'click', () => {
    ctx.switchMode(ctx.state.mode === 'mock' ? 'live-readonly' : 'mock');
  });
  on($('btn-mock-pause'), 'click', () => {
    const next = !ctx.mockFeed.paused;
    ctx.mockFeed.setPaused(next);
    setText($('btn-mock-pause'), next ? '继续回放' : '暂停回放');
  });
  on($('select-mock-speed'), 'change', ev => ctx.mockFeed.setSpeed(Number(ev.target.value)));
  on($('btn-mock-reset'), 'click', () => {
    ctx.mockFeed.reset();
    ctx.mockFeed.start();
  });
  on($('btn-import-json'), 'click', () => $('file-import-json').click());
  on($('file-import-json'), 'change', async ev => {
    const file = ev.target.files && ev.target.files[0];
    if (!file) {
      return;
    }
    try {
      const bundle = parseForensicsBundle(await file.text());
      ctx.liveAdapter.stop();
      ctx.mockFeed.setPaused(true);
      setText($('btn-mock-pause'), '继续回放');
      ctx.state.mode = 'mock';
      ctx.applySnapshot(bundle);
      ctx.setStatus({ level: 'info', message: `已加载离线取证包：${file.name}（${bundle.fairplay.length} 条证据）` });
    } catch (err) {
      ctx.setStatus({ level: 'error', message: `离线取证包解析失败：${err.message}` });
    }
  });
  on($('filter-family'), 'change', ev => {
    ctx.state.filterFamily = ev.target.value;
    ctx.batcher.request();
  });
  on($('filter-grade'), 'change', ev => {
    ctx.state.filterGrade = ev.target.value;
    ctx.batcher.request();
  });
  on($('linked-owner-badge'), 'click', () => {
    ctx.state.linkedOwner = null;
    ctx.topo.resetView();
    ctx.batcher.request();
  });
  on($('btn-close-drawer'), 'click', () => {
    ctx.state.drawerOpen = false;
    $('drawer-backdrop').className = 'drawer-backdrop';
  });
  on($('drawer-backdrop'), 'click', ev => {
    if (ev.target === $('drawer-backdrop')) {
      ctx.state.drawerOpen = false;
      $('drawer-backdrop').className = 'drawer-backdrop';
    }
  });
}

function bootstrapWarroom() {
  const state = {
    mode: 'mock',
    live: null,
    world: [],
    worldCapped: false,
    fairplay: [],
    fairplayDenied: false,
    bans: [],
    tuning: { observe: 30, correct: 60, quarantine: 85, suspend: 100, enforce: 1 },
    telemetry: { gcPauseLabel: 'unavailable', fairplayLatencyNote: FAIRPLAY_LATENCY_NA_LABEL },
    topology: { nodes: [], edges: [] },
    filterFamily: 'ALL',
    filterGrade: 'ALL',
    linkedOwner: null,
    selectedAlertId: null,
    drawerOpen: false,
    status: { level: 'info', message: '离线模拟演示模式运行中（只读零外链）' },
  };
  const alertList = createAlertList(state);
  const batcher = new RafBatcher(() => {
    renderStatusBar(state);
    renderViewport1(state);
    renderViewport2(state, alertList);
    renderViewport4(state);
  });
  const topo = mountTopology($('topo-stage'), {
    onSelectNode: node => {
      state.linkedOwner = node ? node.id : null;
      batcher.request();
    },
  });
  const applySnapshot = patch => {
    Object.assign(state, patch);
    if (patch.topology) {
      topo.updateGraph(state.topology);
    }
    batcher.request();
  };
  const setStatus = nextStatus => {
    state.status = nextStatus;
    batcher.request();
  };
  const mockFeed = new MockFeedController({ onUpdate: applySnapshot });
  const liveAdapter = new LiveReadOnlyAdapter({ onData: applySnapshot, onStatus: setStatus });
  const switchMode = nextMode => {
    mockFeed.stop();
    liveAdapter.stop();
    state.mode = nextMode;
    state.linkedOwner = null;
    state.fairplayDenied = false;
    if (nextMode === 'mock') {
      setStatus({ level: 'info', message: '离线模拟演示模式运行中（零外链、零写操作、确定性种子回放）' });
      mockFeed.start();
    } else {
      setStatus({ level: 'info', message: '已切换至实盘只读模式，正在探测同源 AdminControlPlane…' });
      liveAdapter.start();
    }
  };
  const ctx = { state, topo, batcher, mockFeed, liveAdapter, applySnapshot, setStatus, switchMode };
  bindWarroomControls(ctx);
  bindTopologyToolbar(ctx);
  switchMode('mock');
}

if (typeof document !== 'undefined' && $('warroom-app')) {
  bootstrapWarroom();
}
